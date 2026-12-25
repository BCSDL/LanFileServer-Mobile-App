package com.jetbrains.kmpapp.downloads

import com.jetbrains.kmpapp.data.BatchFileRequest
import com.jetbrains.kmpapp.data.FileItem
import com.jetbrains.kmpapp.data.FileSelection
import com.jetbrains.kmpapp.data.LanApiException
import com.jetbrains.kmpapp.data.PairedServer
import com.jetbrains.kmpapp.data.baseUrl
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

@Serializable
enum class Stage { Queued, Running, Paused, Failed, Done }

@Serializable
data class Transfer(
    val id: String,
    val serverId: String,
    val items: List<FileItem>,
    val zip: Boolean = false,
    val destination: String? = null,
    val tree: Boolean = false,
    val stage: Stage = Stage.Queued,
    val bytes: Long = 0,
    val total: Long = -1,
    val tag: String? = null,
    val attempts: Int = 0,
    val failures: Int = 0,
    val message: String = "",
    val output: String? = null,
    val localPath: String? = null,
    val localRevision: String? = null,
    val upload: Boolean = false,
    val sourceUri: String? = null,
    val sourceHash: String? = null,
    val sourceTree: String? = null,
    val folder: String? = null,
    val directoryOnly: Boolean = false,
    val lastError: String = "",
    val lastErrorAt: Long = 0,
    val finishedAt: Long = 0,
    val failureCategory: String? = null,
    val verifyDownload: Boolean = false,
) {
    val name: String get() = if (zip) "LanFileServer-selected.zip" else items.single().name
    val active: Boolean get() = stage == Stage.Running || stage == Stage.Queued
}

internal data class ResponsePlan(val append: Boolean, val total: Long, val tag: String?)

/** 仅相同强 ETag、同一长度且覆盖直到文件末尾的 206 允许追加。 */
internal fun responsePlan(
    task: Transfer, offset: Long, status: Int, length: Long, etag: String?, range: String?,
): ResponsePlan {
    if (status !in 200..299) throw LanApiException(status, "服务器返回 $status")
    val tag = etag?.takeIf { it.matches(Regex("\"[^\"\\s]+\"")) && !task.zip }
    if (status == 200) return ResponsePlan(false, length, tag)
    val parts = range?.let { Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(it)?.groupValues }
    val end = parts?.get(2)?.toLongOrNull()
    val full = parts?.get(3)?.toLongOrNull()
    if (status != 206 || offset <= 0L || tag == null || tag != task.tag ||
        parts?.get(1)?.toLongOrNull() != offset || full != task.total || full <= offset ||
        end != full - 1 || (length >= 0 && length != full - offset)
    ) throw IOException("服务器返回的续传范围不匹配")
    return ResponsePlan(true, full, tag)
}

/** 一个下载仅信任该配对保存的叶证书，公共证书继续由系统验证。 */
internal fun transferClient(server: PairedServer): OkHttpClient =
    com.jetbrains.kmpapp.data.secureLanClient(server.baseUrl(), server.certificateFingerprint).newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath.endsWith("/api/download/verify")) {
                chain.withReadTimeout(315, TimeUnit.SECONDS).proceed(request)
            } else chain.proceed(request)
        }.build()

internal class InterruptedTask : Exception()

/** 每次恢复重新读取临时文件长度，不能把进度通知中的字节数当作磁盘已落盘长度。 */
internal class TransferEngine(
    private val client: Call.Factory,
    private val server: PairedServer,
    private val bandwidth: Bandwidth? = null,
    private val verifying: (Long) -> Unit = {},
) {
    /** 校验完整暂存文件（包括之前连接写入的部分），网络故障只重试校验。 */
    private fun verify(base: Request, file: File, tag: String, active: Call, register: (Call) -> Unit) {
        verifying(file.length())
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val block = ByteArray(128 * 1024)
            while (true) {
                if (active.isCanceled()) throw InterruptedTask()
                val count = input.read(block)
                if (count < 0) break
                hash.update(block, 0, count)
            }
        }
        val request = base.newBuilder().url(base.url.newBuilder().addPathSegment("verify").build())
            .header("If-Match", tag)
            .header("X-Content-SHA256", hash.digest().joinToString("") { "%02x".format(it) })
            .post(ByteArray(0).toRequestBody()).build()
        val call = client.newCall(request)
        register(call)
        call.execute().use {
            if (it.code == 204) return
            if (it.code == 422 || it.code == 412) {
                // 不让下次重试重复验证同一份坏数据。
                FileOutputStream(file, false).close()
            }
            throw LanApiException(it.code, "下载校验未完成 (${it.code})")
        }
    }

    private fun awaitApproval(base: Request, register: (Call) -> Unit): String {
        val path = base.url.newBuilder().encodedPath("/api/download-requests").build()
        val request = base.newBuilder().url(path).post(ByteArray(0).toRequestBody())
            .removeHeader("X-Transfer-Id")
        repeat(151) {
            val call = client.newCall(request.build())
            register(call)
            call.execute().use { response ->
                when (response.code) {
                    204 -> return checkNotNull(request.build().header("X-LFS-Approval"))
                    202 -> request.header("X-LFS-Approval", checkNotNull(response.header("X-LFS-Approval")))
                    401 -> throw LanApiException(401, "配对已失效")
                    403 -> throw LanApiException(403, "下载未获批准")
                    else -> throw LanApiException(response.code, "审批已过期或文件已改变，请刷新后重试")
                }
            }
            Thread.sleep(2000)
            if (call.isCanceled()) throw InterruptedTask()
        }
        throw IOException("等待下载审批超时")
    }

    fun fetch(
        task: Transfer,
        file: File,
        register: (Call) -> Unit,
        checkpoint: (Transfer) -> Unit,
        progress: (Long) -> Unit,
    ): Long {
        val endpoint = server.baseUrl() + if (task.zip) "/api/download-zip" else "/api/download"
        val url = endpoint.toHttpUrl().newBuilder()
        val request = Request.Builder()
            .header("X-Transfer-Id", task.id)
            .header("Authorization", "Bearer ${server.token}")
            .header("Accept-Encoding", "identity")
        if (task.zip) {
            val batch = BatchFileRequest(task.items.map { FileSelection(it.rootId, it.path) })
            request.post(Json.encodeToString(batch).toRequestBody("application/json".toMediaType()))
        } else {
            val item = task.items.single()
            url.addQueryParameter("rootId", item.rootId).addQueryParameter("path", item.path)
        }
        request.url(url.build())
        if (task.items.any { it.rights.requireApproval }) {
            require(!task.zip) { "需审批的文件请逐个下载" }
            request.header("X-LFS-Approval", awaitApproval(request.build(), register))
        }
        var required = task.verifyDownload
        fun negotiate(method: String?, tag: String?) {
            if (method == null && !required) return
            if (method != "sha256" || tag == null) throw IOException("下载校验信息无效")
            required = true
        }
        var offset = file.length().takeIf { !task.zip && task.tag != null && it > 0 && it <= task.total } ?: 0L
        if (offset > 0) {
            // HEAD 只做预检；GET 仍须 If-Range，避免两次请求之间文件被替换。
            val probe = client.newCall(request.build().newBuilder().head().build())
            register(probe)
            probe.execute().use { response ->
                val code = response.code
                if (code !in listOf(200, 404, 405, 501)) throw LanApiException(code, "服务器返回 $code")
                if (code == 200) negotiate(response.header("X-LFS-Verify"), response.header("ETag"))
                if (code == 200 && (response.header("ETag") != task.tag ||
                        response.header("Content-Length")?.toLongOrNull() != task.total)) {
                    offset = 0
                } else if (code == 200 && offset == task.total) {
                    if (required) {
                        checkpoint(task.copy(bytes = offset, verifyDownload = true))
                        verify(request.build(), file, requireNotNull(task.tag), probe, register)
                    }
                    return offset
                }
            }
        }
        while (true) {
            val next = request.build().newBuilder()
            if (offset > 0) {
                next.header("Range", "bytes=$offset-").header("If-Range", requireNotNull(task.tag))
            }
            val call = client.newCall(next.build())
            register(call)
            val response = call.execute()
            if (offset > 0 && response.code == 416) {
                response.close()
                offset = 0
                continue
            }
            response.use {
                val plan = responsePlan(task, offset, it.code, it.body.contentLength(), it.header("ETag"), it.header("Content-Range"))
                if (!task.zip) negotiate(it.header("X-LFS-Verify"), plan.tag)
                var count = if (plan.append) offset else 0L
                FileOutputStream(file, plan.append).use { output ->
                    // 必须先截断旧内容，再持久化新版本标识。
                    checkpoint(task.copy(bytes = count, total = plan.total, tag = plan.tag, verifyDownload = required))
                    val input = it.body.byteStream()
                    val sink = output.buffered(128 * 1024)
                    val chunk = ByteArray(128 * 1024)
                    try {
                        while (true) {
                            val read = input.read(chunk)
                            if (read < 0) break
                            if (plan.total >= 0 && count + read > plan.total) throw IOException("响应长度超出预期")
                            bandwidth?.pace(read) { if (call.isCanceled()) throw InterruptedTask() }
                            sink.write(chunk, 0, read)
                            count += read
                            progress(count)
                        }
                    } finally {
                        // 暂停或断线也保留已经接收的尾块，续传以磁盘长度为准。
                        sink.flush()
                    }
                    if (plan.total >= 0 && count != plan.total) throw IOException("文件传输中断")
                    output.fd.sync()
                }
                if (required) verify(request.build(), file, requireNotNull(plan.tag), call, register)
                return count
            }
        }
    }
}
