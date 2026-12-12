package com.jetbrains.kmpapp.downloads

import com.jetbrains.kmpapp.data.LanApiException
import com.jetbrains.kmpapp.data.PairedServer
import com.jetbrains.kmpapp.data.baseUrl
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

@Serializable
private data class UploadStart(val rootId: String, val path: String, val name: String, val size: Long)

@Serializable
private data class DirectoryRequest(val rootId: String, val path: String, val relativePath: String)

@Serializable
private data class UploadState(val offset: Long, val done: Boolean, val chunkBytes: Int)

internal class SourceChanged : Exception()

/** 只把系统文档 URI 和源文件摘要存入本地队列，传输时始终使用当前配对。 */
internal class UploadEngine(
    private val client: Call.Factory,
    private val server: PairedServer,
    private val bandwidth: Bandwidth? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun request(task: Transfer, suffix: String = "") = Request.Builder()
        .url(server.baseUrl() + "/api/uploads/" + task.id + suffix)
        .header("Authorization", "Bearer ${server.token}")

    private fun chunkBody(buffer: ByteArray, length: Int, active: () -> Unit) = object : RequestBody() {
        override fun contentType() = "application/octet-stream".toMediaType()
        override fun contentLength() = length.toLong()
        override fun writeTo(sink: BufferedSink) {
            var position = 0
            while (position < length) {
                val size = minOf(length - position, 32 * 1024)
                bandwidth?.pace(size, active)
                sink.write(buffer, position, size)
                position += size
            }
        }
    }

    private fun createDirectory(task: Transfer, relative: String, register: (Call) -> Unit) {
        val item = task.items.single()
        val data = DirectoryRequest(item.rootId, item.path, relative)
        val request = request(task).url(server.baseUrl() + "/api/files/directories")
            .post(json.encodeToString(data).toRequestBody("application/json".toMediaType())).build()
        val call = client.newCall(request)
        register(call)
        call.execute().use {
            if (!it.isSuccessful) throw LanApiException(it.code, "无法创建目录")
        }
    }

    fun cancel(task: Transfer) {
        client.newCall(request(task).delete().build()).execute().close()
    }

    private fun execute(builder: Request.Builder, register: (Call) -> Unit, verifying: Boolean = false): UploadState {
        // 服务端需要顺序读取整个文件计算最终摘要，慢速磁盘可能超过普通请求的超时。
        val transport = if (verifying && client is OkHttpClient) {
            client.newBuilder().readTimeout(15, TimeUnit.MINUTES).build()
        } else client
        val call = transport.newCall(builder.build())
        register(call)
        return call.execute().use { response ->
            if (!response.isSuccessful) throw LanApiException(response.code, "上传请求失败")
            json.decodeFromString<UploadState>(response.body.string())
        }
    }

    /** 首次读取计算完整摘要；恢复时跳到服务器已确认的位置，不重新传输前缀。 */
    fun send(
        task: Transfer,
        source: () -> InputStream,
        register: (Call) -> Unit,
        checkActive: () -> Unit,
        update: (Transfer, Boolean) -> Unit,
    ): Transfer {
        var current = task
        val item = task.items.single()
        val destination = task.folder?.let { relative ->
            createDirectory(task, relative, register)
            if (task.directoryOnly) return task.copy(stage = Stage.Done, message = "目录已创建", sourceTree = null)
            item.path.trimEnd('/') + "/" + relative
        } ?: item.path
        if (current.sourceHash == null) {
            val hash = MessageDigest.getInstance("SHA-256")
            var size = 0L
            update(current.copy(message = "正在校验源文件"), false)
            source().use { input ->
                val block = ByteArray(128 * 1024)
                while (true) {
                    checkActive()
                    val count = input.read(block)
                    if (count < 0) break
                    hash.update(block, 0, count)
                    size += count
                }
            }
            if (current.total >= 0 && current.total != size) throw SourceChanged()
            current = current.copy(sourceHash = hash.digest().hex(), total = size, message = "准备上传")
            update(current, true)
        }
        val body = UploadStart(item.rootId, destination, item.name, current.total)
        val start = execute(request(current).post(json.encodeToString(body).toRequestBody("application/json".toMediaType())), register)
        if (start.offset !in 0..current.total || start.chunkBytes !in 1..(8 * 1024 * 1024) ||
            (start.done && start.offset != current.total)
        ) throw IOException("无效的续传位置")
        current = current.copy(bytes = start.offset, message = "上传中")
        update(current, true)
        if (!start.done && current.bytes < current.total) {
            source().use { input ->
                val buffer = ByteArray(start.chunkBytes)
                var skip = start.offset
                while (skip > 0) {
                    checkActive()
                    val skipped = input.skip(skip)
                    if (skipped > 0) skip -= skipped else {
                        val n = input.read(buffer, 0, minOf(skip, buffer.size.toLong()).toInt())
                        if (n <= 0) throw SourceChanged()
                        skip -= n
                    }
                }
                while (current.bytes < current.total) {
                    val length = minOf(current.total - current.bytes, buffer.size.toLong()).toInt()
                    var pos = 0
                    while (pos < length) {
                        checkActive()
                        val count = input.read(buffer, pos, length - pos)
                        if (count <= 0) throw SourceChanged()
                        pos += count
                    }
                    if (current.bytes + length == current.total && input.read() != -1) throw SourceChanged()
                    val digest = MessageDigest.getInstance("SHA-256").apply { update(buffer, 0, length) }
                    val ack = execute(request(current)
                        .header("Upload-Offset", current.bytes.toString())
                        .header("X-Content-SHA256", digest.digest().hex())
                        .put(chunkBody(buffer, length, checkActive)), register)
                    if (ack.offset != current.bytes + length || ack.done) throw IOException("服务器未确认当前分块")
                    // 连续失败才消耗重试额度，正常推进的大文件不累计早先的网络抖动。
                    current = current.copy(bytes = ack.offset, failures = 0)
                    update(current, false)
                }
            }
        }
        if (!start.done) {
            current = current.copy(message = "服务端校验中")
            update(current, true)
            val result = execute(request(current, "/complete")
                .header("X-Content-SHA256", requireNotNull(current.sourceHash))
                .post(ByteArray(0).toRequestBody()), register, verifying = true)
            if (!result.done || result.offset != current.total) throw IOException("服务器未确认上传完成")
        }
        return current.copy(stage = Stage.Done, message = "已上传", sourceHash = null, sourceUri = null, sourceTree = null)
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
