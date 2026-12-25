package com.jetbrains.kmpapp.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

class LanClientRepository(
    private val api: LanFileServerApi,
    private val storage: LanClientStorage,
    private val downloads: FileDownloadStore,
    private val json: Json,
) {
    private enum class ThumbnailSource { Server, Local, None }

    private val thumbnailSupport = MutableStateFlow<Map<String, ThumbnailSource>>(emptyMap())
    private val capabilityLookup = Mutex()

    private fun PairedServer.capabilityKey() = "$serverId|${baseUrl()}"

    fun forgetCapabilities(server: PairedServer) {
        thumbnailSupport.update { it - server.capabilityKey() }
    }

    // 恢复历史配对时不一定会经过设备发现；只在首次需要图片时查询，不改动已有证书固定信息。
    private suspend fun thumbnailSource(server: PairedServer): ThumbnailSource {
        val key = server.capabilityKey()
        thumbnailSupport.value[key]?.let { return it }
        return capabilityLookup.withLock {
            thumbnailSupport.value[key]?.let { return@withLock it }
            val supported = try {
                val device = api.getDevice(server.baseUrl())
                when {
                    device.deviceId.isNotBlank() && device.deviceId != server.serverId -> ThumbnailSource.None
                    device.capabilities.thumbnails -> ThumbnailSource.Server
                    device.deviceId == server.serverId && device.capabilities.validatedRanges -> ThumbnailSource.Local
                    else -> ThumbnailSource.None
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 设备元数据读取失败不影响旧接口；501 仍能明确关闭缩略图请求。
                ThumbnailSource.Server
            }
            thumbnailSupport.update { it + (key to supported) }
            supported
        }
    }

    private suspend fun imageThumbnail(server: PairedServer, item: FileItem, size: Int): ByteArray? {
        when (thumbnailSource(server)) {
            ThumbnailSource.None -> return null
            ThumbnailSource.Local -> return api.imageSample(server, item)
            ThumbnailSource.Server -> Unit
        }
        return try {
            api.thumbnail(server, item, size)
        } catch (e: LanApiException) {
            if (e.statusCode != 501) throw e
            thumbnailSupport.update { it + (server.capabilityKey() to ThumbnailSource.None) }
            null
        }
    }

    /** 读取本地保存的服务器、主题和排序设置，组装界面的初始状态。 */
    fun initialState(): LanClientUiState {
        val saved = runCatching { storage.servers() }
        val servers = saved.getOrDefault(emptyList()).filter { runCatching { it.baseUrl() }.isSuccess }
        servers.forEach { LanCertificatePins.remember(it) }
        return LanClientUiState(
            clientId = storage.getOrCreateClientId(),
            clientName = storage.clientName(),
            servers = servers,
            error = if (saved.isFailure) "无法解密本机配对，请检查设备密钥；无法恢复时清除应用数据并重新配对" else if (servers.size != saved.getOrNull()?.size) "旧 HTTP 配对已停用，请扫描设备 HTTPS 配对码" else null,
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

    /** 判断当前地址是否使用 HTTPS。 */
    fun isHttps(baseUrl: String): Boolean {
        return baseUrl.startsWith("https://", ignoreCase = true)
    }

    /** 只有配对码、设备身份和证书全部通过检查后，才更新本次握手使用的指纹。 */
    fun parsePairingPayload(text: String): PairingPayload {
        val payload = json.decodePairingPayload(text)
        payload.validateForScan(kotlin.time.Clock.System.now().toEpochMilliseconds())
        val base = LanConnectionPolicy.secureBase(payload.preferredBaseUrl())
        val pin = payload.bestCertificateFingerprint()
        val addresses = payload.pairingAddresses()
        val known = storage.servers().filter { it.baseUrl.trimEnd('/') in addresses || it.serverId == payload.serverId }
        require(known.none { it.serverId == payload.serverId && it.fingerprint.isNotBlank() &&
            payload.fingerprint.isNotBlank() && it.fingerprint != payload.fingerprint }) {
            "服务器指纹与已保存记录不一致，请确认是否更换过服务器后再重新配对"
        }
        require(known.none { it.certificateFingerprint.isNotBlank() &&
            LanCertificatePins.normalizeFingerprint(it.certificateFingerprint) != LanCertificatePins.normalizeFingerprint(pin) }) {
            "设备证书已改变，请先核对设备身份并移除旧配对"
        }
        if (addresses.size == 1) rememberCertificatePin(base, pin)
        return payload
    }

    /** 在发送任何配对信息前验证候选地址。手动输入和旧二维码不触发多地址探测。 */
    suspend fun pairingEndpoint(state: LanClientUiState): String {
        val base = normalizeBaseUrl(state.manualHost, state.manualPort)
        val ticket = state.scannedTicket ?: return base
        ticket.validateForScan(kotlin.time.Clock.System.now().toEpochMilliseconds())
        val addresses = ticket.pairingAddresses()
        require(base in addresses) { "配对地址已改变，请重新扫码" }
        if (addresses.size == 1) return base
        val selected = api.findPairingEndpoint(ticket)
        rememberCertificatePin(selected, ticket.bestCertificateFingerprint())
        return selected
    }

    /** 只读取元数据。设备响应不能修改扫码或历史配对建立的信任。 */
    suspend fun getDevice(baseUrl: String): DeviceInfo {
        return api.getDevice(baseUrl)
    }

    internal suspend fun manualClaim(base: String, code: String): String {
        val verified = verifyManualPairing(base, code)
        val expected = LanCertificatePins.expected(base)
        require(expected == null || expected == verified.pin) { "配对期间服务器证书发生变化" }
        val device = api.probeDevice(base, verified.pin)
        require(device.deviceId.isNotBlank() && device.certificateFingerprint?.lowercase() == verified.pin) {
            "设备身份不匹配"
        }
        require(storage.servers().none { (it.serverId == device.deviceId || it.baseUrl.trimEnd('/') == base) &&
            (it.serverId != device.deviceId || LanCertificatePins.normalizeFingerprint(it.certificateFingerprint) != verified.pin) }) {
            "服务器证书已变化，请核对设备身份后再配对"
        }
        rememberCertificatePin(base, verified.pin)
        return verified.claim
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
        val actualBaseUrl = LanConnectionPolicy.secureBase(baseUrlOverride?.takeIf { it.isNotBlank() } ?: server.preferredBaseUrl())
        val pairedServer = PairedServer(
            serverId = server.serverId,
            serverName = server.serverName,
            host = server.host,
            port = server.port,
            fingerprint = server.fingerprint,
            baseUrl = actualBaseUrl,
            certificateFingerprint = server.bestCertificateFingerprint(),
            token = token,
            tokenExpiresAt = response.clientTokenExpiresAt.orEmpty(),
            permission = response.permission,
        )
        require(LanCertificatePins.normalizeFingerprint(pairedServer.certificateFingerprint) == LanCertificatePins.expected(actualBaseUrl) &&
            (pairedServer.certificateFingerprint.isBlank() || LanCertificatePins.normalizeFingerprint(pairedServer.certificateFingerprint) != null)) {
            "审批返回的证书指纹与实际配对端点不一致，请重新扫描配对码"
        }
        rememberCertificatePin(pairedServer.baseUrl(), pairedServer.certificateFingerprint)
        return storage.upsertServer(pairedServer).filter { runCatching { it.baseUrl() }.isSuccess }
    }

    /** 移除本地保存的服务器，通常用于用户手动删除或 token 被服务端撤销。 */
    fun removeServer(serverId: String): List<PairedServer> {
        val removed = storage.servers().firstOrNull { it.serverId == serverId }
        val kept = storage.removeServer(serverId)
        if (removed != null && runCatching { removed.baseUrl() }.isSuccess && kept.none { it.baseUrl == removed.baseUrl }) {
            LanCertificatePins.synchronize(removed.baseUrl, null)
        }
        return kept.filter { runCatching { it.baseUrl() }.isSuccess }
    }

    /** 服务端推送权限变化后，只更新本地权限字段，不影响 token 和指纹。 */
    fun updateServerPermission(serverId: String, permission: String): List<PairedServer> {
        return storage.updateServer(serverId) { server ->
            server.copy(permission = permission.ifBlank { server.permission })
        }.filter { runCatching { it.baseUrl() }.isSuccess }
    }

    fun saveThemeMode(mode: ThemeMode) {
        storage.saveThemeMode(mode)
    }

    fun saveSort(sortKey: FileSortKey, direction: SortDirection) {
        storage.saveSort(sortKey, direction)
    }

    /** 记住服务端证书指纹，供平台网络层建立 HTTPS 连接时使用。 */
    fun rememberCertificatePin(baseUrl: String, fingerprint: String?) {
        LanCertificatePins.synchronize(baseUrl, fingerprint)
    }

    suspend fun listFiles(
        server: PairedServer,
        rootId: String?,
        path: String,
        sortKey: FileSortKey,
        direction: SortDirection,
    ): List<FileItem> {
        return api.listPage(server, rootId, path, sortKey, direction, 1, 0).items
    }

    suspend fun listPage(server: PairedServer, rootId: String?, path: String, state: LanClientUiState, page: Int) =
        api.listPage(server, rootId, path, state.sortKey, state.sortDirection, page, state.pageSize)

    suspend fun download(server: PairedServer, item: FileItem, directory: String? = null): DownloadedFile {
        require(!item.isFolder) { "请选择文件下载" }
        return downloads.download(api, server, listOf(item), item.name, false, directory)
    }

    suspend fun downloadBytes(server: PairedServer, item: FileItem): ByteArray {
        require(!item.isFolder) { "请选择文件下载" }
        return api.download(server, item)
    }

    suspend fun downloadMany(server: PairedServer, items: List<FileItem>): List<DownloadedFile> {
        require(items.isNotEmpty()) { "请选择要下载的文件" }
        return items.map { download(server, it) }
    }

    suspend fun downloadZip(server: PairedServer, items: List<FileItem>, directory: String? = null): DownloadedFile {
        require(items.isNotEmpty()) { "请选择要打包下载的内容" }
        return downloads.download(api, server, items, zipFileName(items), true, directory)
    }

    suspend fun downloadZipBytes(server: PairedServer, items: List<FileItem>): ByteArray {
        require(items.isNotEmpty()) { "请选择要打包另存的内容" }
        return api.downloadZip(server, items)
    }

    fun canWrite(server: PairedServer): Boolean {
        return server.permission.lowercase() in setOf("readwrite", "admin")
    }

    suspend fun uploadFiles(
        server: PairedServer,
        rootId: String,
        path: String,
        files: List<UploadFile>,
    ): FileMutationResponse {
        require(canWrite(server)) { "当前客户端只有只读权限，不能上传文件" }
        return api.uploadFiles(server, rootId, path, files)
    }

    suspend fun deleteFiles(server: PairedServer, items: List<FileItem>): FileMutationResponse {
        require(canWrite(server)) { "当前客户端只有只读权限，不能删除文件" }
        require(items.all { rootAllowsWrite(it) && it.rights.delete }) { "当前目录没有删除权限" }
        return api.deleteFiles(server, items)
    }

    suspend fun renameFile(server: PairedServer, item: FileItem, newName: String): FileMutationResponse {
        require(canWrite(server)) { "当前客户端只有只读权限，不能重命名文件" }
        require(rootAllowsWrite(item) && item.canRename) { "未获得重命名权限" }
        val normalizedName = newName.trim()
        require(normalizedName.isNotBlank()) { "新名称不能为空" }
        require('/' !in normalizedName && '\\' !in normalizedName) { "名称不能包含路径分隔符" }
        return api.renameFile(server, item, normalizedName)
    }

    fun suggestedZipFileName(items: List<FileItem>): String {
        return zipFileName(items)
    }

    fun canPreview(item: FileItem): Boolean {
        return item.rights.preview && !item.isFolder && previewKind(item) != null
    }

    fun isPhoto(item: FileItem): Boolean = canPreview(item) && previewKind(item) == PreviewKind.Image

    /** 仅在当前排序、当前目录中浏览获准预览的图片，不跨越共享根。 */
    fun adjacentPhoto(files: List<FileItem>, preview: PreviewContent, step: Int): FileItem? {
        if (preview.kind != PreviewKind.Image || step !in listOf(-1, 1)) return null
        val index = files.indexOfFirst { it.rootId == preview.rootId && it.path == preview.path && isPhoto(it) }
        if (index < 0) return null
        var i = index + step
        while (i in files.indices) {
            val file = files[i]
            if (file.rootId == preview.rootId && isPhoto(file)) return file
            i += step
        }
        return null
    }

    fun canAutoThumbnail(server: PairedServer, item: FileItem): Boolean {
        if (item.isFolder || !item.rights.preview) return false
        return when (previewKind(item)) {
            PreviewKind.Image -> thumbnailSupport.value[server.capabilityKey()] != ThumbnailSource.None
            PreviewKind.Text -> true
            else -> false
        }
    }

    suspend fun preview(server: PairedServer, item: FileItem): PreviewContent {
        require(item.rights.preview) { "没有预览权限" }
        require(!item.isFolder) { "请选择文件预览" }
        val previewKind = previewKind(item)
            ?: throw IllegalStateException("该文件类型暂不支持在线预览，请下载后打开")

        return when (previewKind) {
            PreviewKind.Image -> systemPreview(server, item, PreviewKind.Image)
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
            PreviewKind.Office -> systemPreview(server, item, previewKind)
        }
    }

    private fun systemPreview(server: PairedServer, item: FileItem, kind: PreviewKind) =
        PreviewContent(
            fileName = item.name,
            kind = kind,
            rootId = item.rootId,
            path = item.path,
            size = item.size,
            streamUrl = api.streamUrl(server, item),
            bearerToken = server.token,
            certificateFingerprint = server.certificateFingerprint,
        )

    /** 媒体仅构造已配对的流描述，绝不为缩略图调用整文件下载。 */
    suspend fun rowThumbnail(server: PairedServer, item: FileItem): PreviewContent? {
        if (item.isFolder || !item.rights.preview) return null
        return when (val kind = previewKind(item)) {
            PreviewKind.Video, PreviewKind.Audio -> systemPreview(server, item, kind)
            else -> thumbnail(server, item)
        }
    }

    suspend fun thumbnail(server: PairedServer, item: FileItem): PreviewContent? {
        if (!canAutoThumbnail(server, item)) return null
        return try {
            when (val kind = previewKind(item) ?: return null) {
                PreviewKind.Image -> PreviewContent(
                    fileName = item.name,
                    kind = kind,
                    rootId = item.rootId,
                    path = item.path,
                    size = item.size,
                    coverBytes = imageThumbnail(server, item, 256) ?: return null,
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
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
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
            "jpg", "jpeg", "png", "gif", "bmp", "webp", "heic", "heif", "avif", "tif", "tiff" -> PreviewKind.Image
            "pdf" -> PreviewKind.Pdf
            "mp4", "m4v", "mov", "qt", "webm", "mkv", "avi", "3gp", "3gpp", "3g2",
            "mpg", "mpeg", "m2ts", "mts", "flv", "wmv", "ogv" -> PreviewKind.Video
            "mp3", "m4a", "m4b", "aac", "wav", "wave", "flac", "ogg", "oga", "opus",
            "aif", "aiff", "aifc", "caf", "amr", "ac3", "eac3", "mka", "weba", "wma", "ape" -> PreviewKind.Audio
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "rtf" -> PreviewKind.Office
            "txt", "md", "json", "xml", "csv", "log", "kt", "kts", "java", "cs",
            "js", "ts", "html", "css", "py", "rs", "go", "yaml", "yml", "ini" -> PreviewKind.Text
            else -> null
        }
    }

    private fun rootAllowsWrite(item: FileItem): Boolean {
        return item.permission.isBlank() || item.permission.lowercase() in setOf("readwrite", "admin")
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

/** 在一次状态发布中同步地址、端口、配对码与身份信息，防止表单字段相互清空。 */
fun LanClientUiState.withScannedPairing(payload: PairingPayload): LanClientUiState {
    val base = LanConnectionPolicy.secureBase(payload.preferredBaseUrl())
    return copy(
        manualHost = base,
        manualPort = io.ktor.http.Url(base).port.toString(),
        pairCode = payload.pairCode,
        scannedTicket = payload,
        discoveredDevice = DeviceInfo(
            scheme = payload.scheme,
            version = payload.version,
            deviceId = payload.serverId,
            deviceName = payload.serverName,
            host = payload.host,
            port = payload.port,
            http = payload.http,
            https = payload.https,
            preferredAppBaseUrl = base,
            tempShareBaseUrl = payload.tempShareBaseUrl,
            certificateFingerprint = payload.bestCertificateFingerprint(),
        ),
        message = "已读取 ${payload.serverName.ifBlank { payload.serverId }} 的配对码，请核对地址后点「提交配对」",
        error = null,
    )
}

internal fun PairingPayload.preferredBaseUrl(): String {
    return preferredAppBaseUrl
        .ifBlank { https?.baseUrl.takeIf { https?.enabled == true }.orEmpty() }
        .ifBlank { error("此设备未提供 HTTPS 配对地址，请先启用 HTTPS") }
}

internal fun PairingPayload.bestCertificateFingerprint(): String {
    return certificateFingerprint.orEmpty().ifBlank { https?.certificateFingerprint.orEmpty() }
}

private fun ApprovedServerInfo.preferredBaseUrl(): String {
    return preferredAppBaseUrl
        .ifBlank { https?.baseUrl.takeIf { https?.enabled == true }.orEmpty() }
        .ifBlank { error("此设备未提供 HTTPS 配对地址，请先启用 HTTPS") }
}

private fun ApprovedServerInfo.bestCertificateFingerprint(): String {
    return certificateFingerprint.orEmpty().ifBlank { https?.certificateFingerprint.orEmpty() }
}
