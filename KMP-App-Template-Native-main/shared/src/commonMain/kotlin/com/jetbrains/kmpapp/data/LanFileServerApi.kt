package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readLine
import kotlinx.serialization.json.Json

class LanFileServerApi(
    private val client: HttpClient,
    private val json: Json,
) {
    suspend fun getDevice(baseUrl: String): DeviceInfo {
        return client.get("$baseUrl/api/device").checkedBody()
    }

    suspend fun requestPairing(
        baseUrl: String,
        pairCode: String,
        clientId: String,
        clientName: String,
    ): PairRequestResponse {
        return client.post("$baseUrl/api/pair/request") {
            contentType(ContentType.Application.Json)
            setBody(PairRequestBody(pairCode, clientId, clientName))
        }.checkedBody()
    }

    suspend fun pairStatus(baseUrl: String, requestId: String): PairStatusResponse {
        return client.get("$baseUrl/api/pair/status") {
            parameter("requestId", requestId)
        }.checkedBody()
    }

    suspend fun listFiles(
        server: PairedServer,
        rootId: String?,
        path: String,
        sortKey: FileSortKey,
        direction: SortDirection,
    ): List<FileItem> {
        return client.get("${server.baseUrl()}/api/files") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            if (!rootId.isNullOrBlank()) {
                parameter("rootId", rootId)
            }
            parameter("path", path)
            parameter("sort", sortKey.apiValue)
            parameter("direction", direction.apiValue)
        }.checkedBody()
    }

    suspend fun download(server: PairedServer, item: FileItem): ByteArray {
        val response = client.get("${server.baseUrl()}/api/download") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            parameter("rootId", item.rootId)
            parameter("path", item.path)
        }
        if (!response.status.isSuccess()) {
            response.throwApiException("下载失败")
        }
        return response.bodyAsBytes()
    }

    suspend fun downloadZip(server: PairedServer, items: List<FileItem>): ByteArray {
        val response = client.post("${server.baseUrl()}/api/download-zip") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            contentType(ContentType.Application.Json)
            setBody(BatchFileRequest(items.map { FileSelection(rootId = it.rootId, path = it.path) }))
        }
        if (!response.status.isSuccess()) {
            response.throwApiException("打包下载失败")
        }
        return response.bodyAsBytes()
    }

    suspend fun view(server: PairedServer, item: FileItem): ByteArray {
        val response = client.get("${server.baseUrl()}/api/view") {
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
        return client.get("${server.baseUrl()}/api/preview/text") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
            parameter("rootId", item.rootId)
            parameter("path", item.path)
            parameter("maxChars", maxChars)
        }.checkedBody()
    }

    suspend fun thumbnail(server: PairedServer, item: FileItem, size: Int): ByteArray {
        val response = client.get("${server.baseUrl()}/api/thumbnail") {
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

    fun streamUrl(server: PairedServer, item: FileItem): String {
        return "${server.baseUrl()}/api/stream?rootId=${item.rootId.urlEncode()}&path=${item.path.urlEncode()}"
    }

    suspend fun listenPairEvents(baseUrl: String, requestId: String, onEvent: suspend (ServerEvent) -> Unit) {
        client.prepareGet("$baseUrl/api/pair/events") {
            parameter("requestId", requestId)
        }.executeSse(onEvent)
    }

    suspend fun listenServerEvents(server: PairedServer, onEvent: suspend (ServerEvent) -> Unit) {
        client.prepareGet("${server.baseUrl()}/api/events") {
            header(HttpHeaders.Authorization, "Bearer ${server.token}")
        }.executeSse(onEvent)
    }

    fun normalizeBaseUrl(address: String, port: String): String {
        val trimmedAddress = address.trim().trimEnd('/')
        require(trimmedAddress.isNotBlank()) { "服务器地址不能为空" }

        val withScheme = if (trimmedAddress.startsWith("http://") || trimmedAddress.startsWith("https://")) {
            trimmedAddress
        } else {
            "http://$trimmedAddress"
        }

        val hostPart = withScheme.substringAfter("://")
        val hasPort = hostPart.substringBefore("/").contains(":")
        if (hasPort) {
            return withScheme
        }

        val normalizedPort = port.trim().ifBlank { "5000" }
        require(normalizedPort.toIntOrNull() in 1..65535) { "端口号无效" }
        return "$withScheme:$normalizedPort"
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

fun PairedServer.baseUrl(): String = baseUrl.ifBlank { "http://$host:$port" }.trimEnd('/')

private fun String.urlEncode(): String {
    return encodeToByteArray().joinToString("") { byte ->
        val value = byte.toInt() and 0xff
        when (value.toChar()) {
            in 'A'..'Z', in 'a'..'z', in '0'..'9', '-', '_', '.', '~' -> value.toChar().toString()
            else -> "%${value.toString(16).uppercase().padStart(2, '0')}"
        }
    }
}
