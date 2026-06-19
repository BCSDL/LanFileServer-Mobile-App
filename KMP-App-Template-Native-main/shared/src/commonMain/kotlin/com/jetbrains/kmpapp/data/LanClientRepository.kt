package com.jetbrains.kmpapp.data

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.Json

class LanClientRepository(
    private val api: LanFileServerApi,
    private val storage: LanClientStorage,
    private val downloads: FileDownloadStore,
    private val json: Json,
) {
    /** 读取本地保存的服务器、主题和排序设置，组装界面的初始状态。 */
    fun initialState(): LanClientUiState {
        val servers = storage.servers()
        servers.forEach { LanCertificatePins.remember(it) }
        return LanClientUiState(
            clientId = storage.getOrCreateClientId(),
            clientName = storage.clientName(),
            servers = servers,
            selectedServerId = servers.firstOrNull()?.serverId,
            themeMode = storage.themeMode(),
            sortKey = storage.fileSortKey(),
            sortDirection = storage.sortDirection(),
        )
    }

    /** 将用户输入的主机和端口整理成 API 可直接使用的基础地址。 */
    fun normalizeBaseUrl(address: String, port: String): String {
        return api.normalizeBaseUrl(address, port)
    }

    /**
     * 根据手动输入、二维码和服务端发现信息生成连接候选地址。
     *
     * HTTPS 优先，HTTP 仅作为局域网兼容回退，避免自签名证书端口暂时不可达时完全无法配对。
     */
    fun connectionCandidates(
        manualHost: String,
        manualPort: String,
        device: DeviceInfo?,
    ): List<String> {
        val manual = runCatching { normalizeBaseUrl(manualHost, manualPort) }.getOrNull()
        return buildList {
            addIfNotBlank(manual)
            addIfNotBlank(device?.preferredAppBaseUrl)
            addIfNotBlank(device?.https?.baseUrl.takeIf { device?.https?.enabled == true })
            addIfNotBlank(device?.http?.baseUrl)
            if (device != null && device.host.isNotBlank() && device.port in 1..65535) {
                addIfNotBlank("http://${device.host}:${device.port}")
            }
        }
            .map { it.trimEnd('/') }
            .distinct()
    }

    /** 判断当前地址是否使用 HTTPS。 */
    fun isHttps(baseUrl: String): Boolean {
        return baseUrl.startsWith("https://", ignoreCase = true)
    }

    /** 解析配对二维码，并提前保存二维码里携带的证书指纹。 */
    fun parsePairingPayload(text: String): PairingPayload {
        val payload = json.decodeFromString<PairingPayload>(text.trim())
        require(payload.scheme == "lan-file-access") { "不是 LanFileServer 配对二维码" }
        require(payload.host.isNotBlank()) { "二维码缺少服务器地址" }
        require(payload.port in 1..65535) { "二维码端口无效" }
        require(payload.pairCode.length == 6) { "二维码配对码无效" }
        rememberCertificatePin(payload.preferredBaseUrl(), payload.bestCertificateFingerprint())
        return payload
    }

    /** 读取服务端设备信息，同时记录服务端声明的 HTTPS 证书指纹。 */
    suspend fun getDevice(baseUrl: String): DeviceInfo {
        return api.getDevice(baseUrl).also { device ->
            rememberCertificatePin(device.preferredBaseUrl(), device.bestCertificateFingerprint())
        }
    }

    /** 提交配对请求，并保存用户当前设置的客户端名称。 */
    suspend fun requestPairing(
        baseUrl: String,
        pairCode: String,
        clientId: String,
        clientName: String,
    ): PairRequestResponse {
        storage.saveClientName(clientName)
        return api.requestPairing(baseUrl, pairCode, clientId, clientName)
    }

    /** 查询某个配对请求的审批状态。 */
    suspend fun pairStatus(baseUrl: String, requestId: String): PairStatusResponse {
        return api.pairStatus(baseUrl, requestId)
    }

    /** 保存审批通过后的服务器信息和 token，并记录指纹用于后续 HTTPS 校验。 */
    fun saveApprovedServer(response: PairStatusResponse, baseUrlOverride: String? = null): List<PairedServer> {
        val server = response.server ?: error("服务器信息为空")
        val token = response.token ?: error("服务器未返回访问 token")
        val preferredBaseUrl = server.preferredBaseUrl()
        val actualBaseUrl = baseUrlOverride?.takeIf { it.isNotBlank() }?.trimEnd('/') ?: preferredBaseUrl
        val pairedServer = PairedServer(
            serverId = server.serverId,
            serverName = server.serverName,
            host = server.host,
            port = server.port,
            fingerprint = server.fingerprint,
            baseUrl = actualBaseUrl,
            certificateFingerprint = server.bestCertificateFingerprint(),
            token = token,
            permission = response.permission,
        )
        rememberCertificatePin(preferredBaseUrl, pairedServer.certificateFingerprint)
        rememberCertificatePin(pairedServer.baseUrl(), pairedServer.certificateFingerprint)
        return storage.upsertServer(pairedServer)
    }

    /** 移除本地保存的服务器，通常用于用户手动删除或 token 被服务端撤销。 */
    fun removeServer(serverId: String): List<PairedServer> {
        return storage.removeServer(serverId)
    }

    /** 服务端推送权限变化后，只更新本地权限字段，不影响 token 和指纹。 */
    fun updateServerPermission(serverId: String, permission: String): List<PairedServer> {
        return storage.updateServer(serverId) { server ->
            server.copy(permission = permission.ifBlank { server.permission })
        }
    }

    fun saveThemeMode(mode: ThemeMode) {
        storage.saveThemeMode(mode)
    }

    fun saveSort(sortKey: FileSortKey, direction: SortDirection) {
        storage.saveSort(sortKey, direction)
    }

    /** 记住服务端证书指纹，供平台网络层建立 HTTPS 连接时使用。 */
    fun rememberCertificatePin(baseUrl: String, fingerprint: String) {
        LanCertificatePins.remember(baseUrl, fingerprint)
    }

    suspend fun listFiles(
        server: PairedServer,
        rootId: String?,
        path: String,
        sortKey: FileSortKey,
        direction: SortDirection,
    ): List<FileItem> {
        return api.listFiles(server, rootId, path, sortKey, direction)
    }

    suspend fun download(server: PairedServer, item: FileItem): DownloadedFile {
        require(!item.isFolder) { "请选择文件下载" }
        val bytes = api.download(server, item)
        return downloads.saveDefault(item.name, bytes)
    }

    suspend fun downloadBytes(server: PairedServer, item: FileItem): ByteArray {
        require(!item.isFolder) { "请选择文件下载" }
        return api.download(server, item)
    }

    suspend fun downloadMany(server: PairedServer, items: List<FileItem>): List<DownloadedFile> {
        require(items.isNotEmpty()) { "请选择要下载的文件" }
        return items.map { download(server, it) }
    }

    suspend fun downloadZip(server: PairedServer, items: List<FileItem>): DownloadedFile {
        require(items.isNotEmpty()) { "请选择要打包下载的内容" }
        val bytes = api.downloadZip(server, items)
        return downloads.saveDefault(zipFileName(items), bytes)
    }

    suspend fun downloadZipBytes(server: PairedServer, items: List<FileItem>): ByteArray {
        require(items.isNotEmpty()) { "请选择要打包另存的内容" }
        return api.downloadZip(server, items)
    }

    fun suggestedZipFileName(items: List<FileItem>): String {
        return zipFileName(items)
    }

    fun canPreview(item: FileItem): Boolean {
        return !item.isFolder && previewKind(item) != null
    }

    fun canAutoThumbnail(item: FileItem): Boolean {
        return !item.isFolder && previewKind(item) != null
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun preview(server: PairedServer, item: FileItem): PreviewContent {
        require(!item.isFolder) { "请选择文件预览" }
        val previewKind = previewKind(item)
            ?: throw IllegalStateException("该文件类型暂不支持在线预览，请下载后打开")

        return when (previewKind) {
            PreviewKind.Image -> PreviewContent(
                fileName = item.name,
                kind = PreviewKind.Image,
                rootId = item.rootId,
                path = item.path,
                size = item.size,
                imageBase64 = Base64.encode(api.thumbnail(server, item, 1200)),
            )
            PreviewKind.Text -> PreviewContent(
                fileName = item.name,
                kind = PreviewKind.Text,
                rootId = item.rootId,
                path = item.path,
                size = item.size,
                text = api.textPreview(server, item, 20000).text,
            )
            PreviewKind.Pdf,
            PreviewKind.Video,
            PreviewKind.Audio,
            PreviewKind.Office -> PreviewContent(
                fileName = item.name,
                kind = previewKind,
                rootId = item.rootId,
                path = item.path,
                size = item.size,
                streamUrl = api.streamUrl(server, item),
                bearerToken = server.token,
            )
        }
    }

    suspend fun thumbnail(server: PairedServer, item: FileItem): PreviewContent? {
        if (!canAutoThumbnail(item)) return null
        return runCatching {
            when (val kind = previewKind(item) ?: return null) {
                PreviewKind.Image -> PreviewContent(
                    fileName = item.name,
                    kind = kind,
                    rootId = item.rootId,
                    path = item.path,
                    size = item.size,
                    imageBase64 = Base64.encode(api.thumbnail(server, item, 256)),
                )
                PreviewKind.Text -> PreviewContent(
                    fileName = item.name,
                    kind = kind,
                    rootId = item.rootId,
                    path = item.path,
                    size = item.size,
                    text = api.textPreview(server, item, 400).text,
                )
                PreviewKind.Pdf,
                PreviewKind.Video,
                PreviewKind.Audio,
                PreviewKind.Office -> return null
            }
        }.getOrNull()
    }

    suspend fun listenPairEvents(baseUrl: String, requestId: String, onEvent: suspend (ServerEvent) -> Unit) {
        api.listenPairEvents(baseUrl, requestId, onEvent)
    }

    suspend fun listenServerEvents(server: PairedServer, onEvent: suspend (ServerEvent) -> Unit) {
        api.listenServerEvents(server, onEvent)
    }

    private fun previewKind(item: FileItem): PreviewKind? {
        val extension = item.name.substringAfterLast('.', "").lowercase()
        return when (extension) {
            "jpg", "jpeg", "png", "gif", "bmp" -> PreviewKind.Image
            "pdf" -> PreviewKind.Pdf
            "mp4", "m4v", "mov", "webm", "mkv", "avi" -> PreviewKind.Video
            "mp3", "m4a", "aac", "wav", "flac", "ogg" -> PreviewKind.Audio
            "doc", "docx", "xls", "xlsx", "ppt", "pptx" -> PreviewKind.Office
            "txt", "md", "json", "xml", "csv", "log", "kt", "kts", "java", "cs",
            "js", "ts", "html", "css", "py", "rs", "go", "yaml", "yml", "ini" -> PreviewKind.Text
            else -> null
        }
    }

    private fun zipFileName(items: List<FileItem>): String {
        val singleName = items.singleOrNull()?.name?.substringBeforeLast('.', items.single().name)
        val base = singleName?.ifBlank { null } ?: "LanFileServer-selected"
        return "${base.toSafeZipBase()}.zip"
    }

    private fun String.toSafeZipBase(): String {
        return trim()
            .ifBlank { "LanFileServer-selected" }
            .map { char -> if (char in arrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')) '-' else char }
            .joinToString("")
            .take(80)
            .ifBlank { "LanFileServer-selected" }
    }

}

private fun PairingPayload.preferredBaseUrl(): String {
    return preferredAppBaseUrl
        .ifBlank { https?.baseUrl.takeIf { https?.enabled == true }.orEmpty() }
        .ifBlank { http?.baseUrl.orEmpty() }
        .ifBlank { "http://$host:$port" }
}

private fun PairingPayload.bestCertificateFingerprint(): String {
    return certificateFingerprint.ifBlank { https?.certificateFingerprint.orEmpty() }
}

private fun DeviceInfo.preferredBaseUrl(): String {
    return preferredAppBaseUrl
        .ifBlank { https?.baseUrl.takeIf { https?.enabled == true }.orEmpty() }
        .ifBlank { http?.baseUrl.orEmpty() }
        .ifBlank { "http://$host:$port" }
}

private fun DeviceInfo.bestCertificateFingerprint(): String {
    return certificateFingerprint.ifBlank { https?.certificateFingerprint.orEmpty() }
}

private fun ApprovedServerInfo.preferredBaseUrl(): String {
    return preferredAppBaseUrl
        .ifBlank { https?.baseUrl.takeIf { https?.enabled == true }.orEmpty() }
        .ifBlank { http?.baseUrl.orEmpty() }
        .ifBlank { "http://$host:$port" }
}

private fun ApprovedServerInfo.bestCertificateFingerprint(): String {
    return certificateFingerprint.ifBlank { https?.certificateFingerprint.orEmpty() }
}

private fun MutableList<String>.addIfNotBlank(value: String?) {
    if (!value.isNullOrBlank()) {
        add(value)
    }
}
