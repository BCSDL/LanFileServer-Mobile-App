package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.ChannelProvider
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import io.ktor.utils.io.readLine
import kotlinx.serialization.json.Json

// Compressed input only. Native decoders subsample directly to a 192px cover.
const val MAX_COVER_INPUT = 16 * 1024 * 1024

class LanFileServerApi(
    private val json: Json,
    private val transport: (String, String?) -> HttpClient,
) {
    constructor(client: HttpClient, json: Json) : this(json, { _, _ -> client })

    private fun pairing(base: String) = transport(LanConnectionPolicy.secureBase(base), LanCertificatePins.expected(base))
    private fun paired(server: PairedServer) = transport(server.baseUrl(), server.certificateFingerprint)

    suspend fun getDevice(baseUrl: String): DeviceInfo {
        return pairing(baseUrl).get("$baseUrl/api/device").checkedBody()
    }

    internal suspend fun probeDevice(baseUrl: String, pin: String): DeviceInfo =
        transport(LanConnectionPolicy.secureBase(baseUrl), pin).get("$baseUrl/api/device").checkedBody()

    suspend fun requestPairing(
        baseUrl: String,
        pairCode: String,
        clientId: String,
        clientName: String,
    ): PairRequestResponse {
        return pairing(baseUrl).post("$baseUrl/api/pair/request") {
            contentType(ContentType.Application.Json)
            setBody(PairRequestBody(pairCode, clientId, clientName))
        }.checkedBody()
    }

    suspend fun pairStatus(baseUrl: String, requestId: String): PairStatusResponse {
        return pairing(baseUrl).get("$baseUrl/api/pair/status") {
            parameter("requestId", requestId)
        }.checkedBody()
    }

    suspend fun listPage(
        server: PairedServer,
        rootId: String?,
        path: String,
        sortKey: FileSortKey,
        direction: SortDirection,
        page: Int,
        pageSize: Int,
    ): FilePage {
        require(pageSize in listOf(0, 20, 50, 100) && page > 0)
        suspend fun fetch(number: Int): FilePage {
            val response = paired(server).get("${server.baseUrl()}/api/files") {
                header(HttpHeaders.Authorization, "Bearer ${server.token}")
                if (!rootId.isNullOrBlank()) parameter("rootId", rootId)
                parameter("path", path)
                parameter("sort", sortKey.apiValue)
                parameter("direction", direction.apiValue)
                if (pageSize > 0) {
                    parameter("paged", true)
                    parameter("page", number)
                    parameter("pageSize", pageSize)
                }
            }
            if (pageSize == 0) {
                val files = response.checkedBody<List<FileItem>>()
                return FilePage(files, files.size)
            }
            val result = response.checkedBody<FilePage>()
            require(result.page == number && result.pageSize == pageSize &&
                result.totalPages > 0 && result.total >= 0 && result.items.size <= pageSize) { "分页响应无效" }
            return result
        }
        val result = fetch(page)
        // 末页文件被删除后回退一次，避免在持续删改的目录里无限重试。
        return if (result.page > result.totalPages) fetch(result.totalPages) else result
    }

    private fun HttpRequestBuilder.transfer(server: PairedServer, item: FileItem? = null) {
        header(HttpHeaders.Authorization, "Bearer ${server.token}")
        header(HttpHeaders.AcceptEncoding, "identity")
        if (item != null) {
            parameter("rootId", item.rootId)
            parameter("path", item.path)
        }
        timeout {
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            socketTimeoutMillis = 60_000
        }
    }

    private suspend fun hashFile(path: String): String = withContext(Dispatchers.Default) {
        val context = currentCoroutineContext()
        transferSha256 { feed ->
            SystemFileSystem.source(Path(path)).buffered().use { source ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    context.ensureActive()
                    val size = source.readAtMostTo(buffer)
                    if (size < 0) break
                    if (size > 0) feed(buffer, size)
                }
            }
        }
    }

    private suspend fun requestApproval(server: PairedServer, item: FileItem): String? {
        if (!item.rights.requireApproval) return null
        var ticket: String? = null
        repeat(151) {
            val result = paired(server).post(server.baseUrl() + "/api/download-requests") {
                header(HttpHeaders.Authorization, "Bearer " + server.token)
                parameter("rootId", item.rootId)
                parameter("path", item.path)
                ticket?.let { header("X-LFS-Approval", it) }
            }
            when (result.status.value) {
                204 -> return checkNotNull(ticket)
                202 -> ticket = checkNotNull(result.headers["X-LFS-Approval"])
                401 -> throw LanApiException(401, "配对已失效")
                403 -> throw LanApiException(403, "下载未获批准")
                else -> error("审批已过期或文件已改变，请刷新后重试")
            }
            kotlinx.coroutines.delay(2000)
        }
        error("等待下载审批超时")
    }

    private suspend fun verify(
        server: PairedServer, item: FileItem, headers: Headers, ticket: String?, hash: suspend () -> String,
    ) {
        // 旧服务没有声明校验；一旦声明，任何异常都不能降级成成功。
        val method = headers["X-LFS-Verify"] ?: return
        val tag = headers[HttpHeaders.ETag]
        check(method == "sha256" && tag != null && tag.matches(Regex("\"[^\"\\s]+\""))) { "下载校验信息无效" }
        val digest = hash()
        val result = paired(server).post("${server.baseUrl()}/api/download/verify") {
            transfer(server, item)
            timeout { requestTimeoutMillis = 320_000; socketTimeoutMillis = 315_000 }
            ticket?.let { header("X-LFS-Approval", it) }
            header(HttpHeaders.IfMatch, tag)
            header("X-Content-SHA256", digest)
        }
        when (val code = result.status.value) {
            204 -> return
            401 -> throw LanApiException(code, "配对已失效")
            403 -> throw LanApiException(code, "没有该文件的读取权限")
            404, 412 -> throw LanApiException(code, "源文件已变更，请刷新后重试")
            422 -> throw LanApiException(code, "校验失败，未保存文件，请重新下载")
            else -> throw LanApiException(code, "文件校验未完成 ($code)，请重试")
        }
    }

    /** 由调用方管理私有暂存文件；仅在完整读取并通过协商校验后才能移至目标目录。 */
    suspend fun downloadTo(server: PairedServer, items: List<FileItem>, zip: Boolean, stage: String): Long {
        require(!zip || items.none { it.rights.requireApproval }) { "需审批的文件请逐个下载" }
        val ticket = if (!zip) requestApproval(server, items.single()) else null
        val request = if (zip) paired(server).preparePost("${server.baseUrl()}/api/download-zip") {
            transfer(server)
            contentType(ContentType.Application.Json)
            setBody(BatchFileRequest(items.map { FileSelection(it.rootId, it.path) }))
        } else paired(server).prepareGet("${server.baseUrl()}/api/download") {
            transfer(server, items.single())
            ticket?.let { header("X-LFS-Approval", it) }
        }
        var count = 0L
        val headers = request.execute { response ->
            if (response.status.value != 200) response.throwApiException("下载失败")
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(128 * 1024)
            SystemFileSystem.sink(Path(stage)).buffered().use { out ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = channel.readAvailable(buffer, 0, buffer.size)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    count += n
                }
            }
            checkLength(response.headers, count)
            response.headers
        }
        if (!zip) verify(server, items.single(), headers, ticket) { hashFile(stage) }
        return count
    }

    private fun checkLength(headers: Headers, size: Long) {
        headers[HttpHeaders.ContentLength]?.let { check(it.toLongOrNull() == size) { "文件传输不完整" } }
    }

    suspend fun download(server: PairedServer, item: FileItem): ByteArray {
        val ticket = requestApproval(server, item)
        val response = paired(server).get(server.baseUrl() + "/api/download") {
            transfer(server, item)
            ticket?.let { header("X-LFS-Approval", it) }
        }
        if (response.status.value != 200) response.throwApiException("下载失败")
        val bytes = response.bodyAsBytes()
        checkLength(response.headers, bytes.size.toLong())
        verify(server, item, response.headers, ticket) {
            withContext(Dispatchers.Default) { transferSha256 { feed -> if (bytes.isNotEmpty()) feed(bytes, bytes.size) } }
        }
        return bytes
    }

    suspend fun downloadZip(server: PairedServer, items: List<FileItem>): ByteArray {
        val response = paired(server).post("${server.baseUrl()}/api/download-zip") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            contentType(ContentType.Application.Json)
            setBody(BatchFileRequest(items.map { FileSelection(rootId = it.rootId, path = it.path) }))
        }
        if (!response.status.isSuccess()) {
            response.throwApiException("打包下载失败")
        }
        return response.bodyAsBytes()
    }

    /** 上传文件到当前共享目录；文件名由系统文件选择器提供。 */
    suspend fun uploadFiles(
        server: PairedServer,
        rootId: String,
        path: String,
        files: List<UploadFile>,
    ): FileMutationResponse {
        require(files.isNotEmpty()) { "请选择要上传的文件" }
        return try {
            val hashes = files.map { hashFile(it.localPath) }
            paired(server).post("${server.baseUrl()}/api/upload") {
                transfer(server)
                parameter("rootId", rootId)
                parameter("path", path)
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            files.forEachIndexed { index, file ->
                                append(
                                    key = "files",
                                    value = ChannelProvider(file.size) {
                                        ByteReadChannel(SystemFileSystem.source(Path(file.localPath)).buffered())
                                    },
                                    headers = Headers.build {
                                        append("X-Content-SHA256", hashes[index])
                                        append(HttpHeaders.ContentDisposition, "filename=\"${file.name.toMultipartFileName()}\"")
                                        append(HttpHeaders.ContentType, file.contentType.ifBlank { "application/octet-stream" })
                                    },
                                )
                            }
                        }
                    )
                )
            }.checkedBody()
        } finally {
            files.forEach { file ->
                runCatching { SystemFileSystem.delete(Path(file.localPath), mustExist = false) }
            }
        }
    }

    /** 删除一个或多个文件/文件夹。 */
    suspend fun deleteFiles(server: PairedServer, items: List<FileItem>): FileMutationResponse {
        require(items.isNotEmpty()) { "请选择要删除的文件或文件夹" }
        return paired(server).post("${server.baseUrl()}/api/files/delete") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            contentType(ContentType.Application.Json)
            setBody(BatchFileRequest(items.map { FileSelection(rootId = it.rootId, path = it.path) }))
        }.checkedBody()
    }

    /** 重命名一个文件或文件夹，不允许移动到其他目录。 */
    suspend fun renameFile(server: PairedServer, item: FileItem, newName: String): FileMutationResponse {
        return paired(server).post("${server.baseUrl()}/api/files/rename") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            contentType(ContentType.Application.Json)
            setBody(FileRenameRequest(rootId = item.rootId, path = item.path, newName = newName))
        }.checkedBody()
    }

    suspend fun view(server: PairedServer, item: FileItem): ByteArray {
        val response = paired(server).get("${server.baseUrl()}/api/view") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            parameter("rootId", item.rootId)
            parameter("path", item.path)
        }
        if (!response.status.isSuccess()) {
            response.throwApiException("预览失败")
        }
        return response.bodyAsBytes()
    }

    suspend fun textPreview(server: PairedServer, item: FileItem, maxChars: Int): TextPreviewResponse {
        return paired(server).get("${server.baseUrl()}/api/preview/text") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            parameter("rootId", item.rootId)
            parameter("path", item.path)
            parameter("maxChars", maxChars)
        }.checkedBody()
    }

    suspend fun thumbnail(server: PairedServer, item: FileItem, size: Int): ByteArray {
        val response = paired(server).get("${server.baseUrl()}/api/thumbnail") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            parameter("rootId", item.rootId)
            parameter("path", item.path)
            parameter("size", size)
        }
        if (!response.status.isSuccess()) {
            response.throwApiException("缩略图生成失败")
        }
        return response.bodyAsBytes()
    }

    /** 仅在有预览权时按范围读取小图，拒绝超预算、版本变化或退回整文件的响应。 */
    internal suspend fun imageSample(server: PairedServer, item: FileItem): ByteArray? {
        if (!item.rights.preview || item.isFolder || item.size !in 1L..MAX_COVER_INPUT.toLong()) return null
        val range = "0-${item.size - 1}"
        return paired(server).prepareGet(streamUrl(server, item)) {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            header(HttpHeaders.Range, "bytes=$range")
            header(HttpHeaders.AcceptEncoding, "identity")
            if (item.etag.isNotBlank()) header(HttpHeaders.IfRange, "\"${item.etag.trim('"')}\"")
            timeout { requestTimeoutMillis = if (item.size > 2_097_152L) 15_000 else 7_000 }
        }.execute { response ->
            if (response.status.value != 206 ||
                response.headers[HttpHeaders.ContentRange] != "bytes $range/${item.size}" ||
                response.headers[HttpHeaders.ContentLength]?.toLongOrNull() != item.size
            ) return@execute null
            val bytes = ByteArray(item.size.toInt())
            val channel = response.bodyAsChannel()
            var offset = 0
            while (offset < bytes.size) {
                val n = channel.readAvailable(bytes, offset, bytes.size - offset)
                if (n < 0) return@execute null
                offset += n
            }
            bytes
        }
    }

    fun streamUrl(server: PairedServer, item: FileItem): String {
        return "${server.baseUrl()}/api/stream?rootId=${item.rootId.urlEncode()}&path=${item.path.urlEncode()}"
    }

    suspend fun listenPairEvents(baseUrl: String, requestId: String, onEvent: suspend (ServerEvent) -> Unit) {
        pairing(baseUrl).prepareGet("$baseUrl/api/pair/events") {
            parameter("requestId", requestId)
            configureSseTimeout()
        }.executeSse(onEvent)
    }

    suspend fun listenServerEvents(server: PairedServer, onEvent: suspend (ServerEvent) -> Unit) {
        paired(server).prepareGet("${server.baseUrl()}/api/events") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            configureSseTimeout()
        }.executeSse(onEvent)
    }

    /** SSE 请求允许长期保持连接；45 秒无数据才由客户端重连。 */
    private fun io.ktor.client.request.HttpRequestBuilder.configureSseTimeout() {
        timeout {
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            socketTimeoutMillis = 45_000
        }
    }

    fun normalizeBaseUrl(address: String, port: String): String {
        val trimmedAddress = address.trim().trimEnd('/')
        require(trimmedAddress.isNotBlank()) { "服务器地址不能为空" }

        if (trimmedAddress.contains("://")) return LanConnectionPolicy.secureBase(trimmedAddress)
        val host = trimmedAddress.substringBefore('/')
        val hasPort = if (host.startsWith("[")) host.substringAfter(']').startsWith(':') else ':' in host
        val normalizedPort = port.trim().ifBlank { "5443" }
        require(normalizedPort.toIntOrNull() in 1..65535) { "端口号无效" }
        return LanConnectionPolicy.secureBase("https://" + if (hasPort) trimmedAddress else "$trimmedAddress:$normalizedPort")
    }

    private suspend inline fun <reified T> HttpResponse.checkedBody(): T {
        if (!status.isSuccess()) {
            throwApiException("请求失败")
        }
        return body()
    }

    private suspend fun HttpResponse.throwApiException(prefix: String): Nothing {
        val body = bodyAsText().trim()
        val message = body.ifBlank { "$prefix：${status.value}" }
        throw LanApiException(status.value, message)
    }

    private suspend fun io.ktor.client.statement.HttpStatement.executeSse(onEvent: suspend (ServerEvent) -> Unit) {
        execute { response ->
            if (!response.status.isSuccess()) {
                response.throwApiException("事件订阅失败")
            }

            val channel = response.bodyAsChannel()
            val dataLines = mutableListOf<String>()
            while (true) {
                val line = channel.readLine() ?: break
                if (line.isBlank()) {
                    if (dataLines.isNotEmpty()) {
                        val payload = dataLines.joinToString("\n")
                        onEvent(json.decodeFromString<ServerEvent>(payload))
                        dataLines.clear()
                    }
                    continue
                }

                if (line.startsWith("data:")) {
                    dataLines += line.removePrefix("data:").trimStart()
                }
            }
        }
    }
}

fun PairedServer.baseUrl(): String = LanConnectionPolicy.secureBase(baseUrl)

private fun String.urlEncode(): String {
    return encodeToByteArray().joinToString("") { byte ->
        val value = byte.toInt() and 0xff
        when (value.toChar()) {
            in 'A'..'Z', in 'a'..'z', in '0'..'9', '-', '_', '.', '~' -> value.toChar().toString()
            else -> "%${value.toString(16).uppercase().padStart(2, '0')}"
        }
    }
}

private fun String.toMultipartFileName(): String {
    return trim()
        .ifBlank { "upload.bin" }
        .replace("\\", "-")
        .replace("/", "-")
        .replace("\"", "'")
        .replace("\r", "")
        .replace("\n", "")
}
