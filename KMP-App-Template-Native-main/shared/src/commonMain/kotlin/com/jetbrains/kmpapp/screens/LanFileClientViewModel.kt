package com.jetbrains.kmpapp.screens

import com.jetbrains.kmpapp.data.Breadcrumb
import com.jetbrains.kmpapp.data.DownloadHistoryItem
import com.jetbrains.kmpapp.data.DownloadTask
import com.jetbrains.kmpapp.data.DownloadTaskKind
import com.jetbrains.kmpapp.data.DownloadTaskStatus
import com.jetbrains.kmpapp.data.DownloadedFile
import com.jetbrains.kmpapp.data.FileSortKey
import com.jetbrains.kmpapp.data.FileItem
import com.jetbrains.kmpapp.data.FilePage
import com.jetbrains.kmpapp.data.LanApiException
import com.jetbrains.kmpapp.data.LanClientRepository
import com.jetbrains.kmpapp.data.LanClientUiState
import com.jetbrains.kmpapp.data.LanConnectionPolicy
import com.jetbrains.kmpapp.data.PairedServer
import com.jetbrains.kmpapp.data.PreviewContent
import com.jetbrains.kmpapp.data.ServerEvent
import com.jetbrains.kmpapp.data.SortDirection
import com.jetbrains.kmpapp.data.ThemeMode
import com.jetbrains.kmpapp.data.UploadFile
import com.jetbrains.kmpapp.data.UpdateSettings
import com.jetbrains.kmpapp.data.KeyValueStore
import com.jetbrains.kmpapp.data.lanTransports
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import com.jetbrains.kmpapp.data.fileKey
import com.jetbrains.kmpapp.data.manualDigits
import com.jetbrains.kmpapp.data.withScannedPairing
import com.jetbrains.kmpapp.data.withoutLocalCopy
import com.rickclephas.kmp.nativecoroutines.NativeCoroutinesState
import com.rickclephas.kmp.observableviewmodel.MutableStateFlow
import com.rickclephas.kmp.observableviewmodel.ViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

class LanFileClientViewModel(
    private val repository: LanClientRepository,
) : ViewModel() {
    private val actionScope = CoroutineScope(SupervisorJob())
    // SwiftUI 的 @StateViewModel 依赖此作用域接收状态变更，包括扫码后的表单回填。
    private val preferences = KeyValueStore()
    private val savedUpdates = runCatching {
        Json.decodeFromString<UpdateSettings>(preferences.getString("lan.updates") ?: "{}")
    }.getOrDefault(UpdateSettings()).let { if (it.enabled) it else it.copy(latest = "", page = "") }
    private val pageSizes = setOf(0, 20, 50, 100)
    private val _state = MutableStateFlow(viewModelScope, repository.initialState().copy(
        updates = savedUpdates,
        pageSize = preferences.getString("lan.pageSize")?.toIntOrNull()?.takeIf { it in pageSizes } ?: 0,
    ))
    private val thumbnailSlots = Semaphore(3)
    private val largeImageSlot = Semaphore(1)
    private var updateJob: Job? = null
    private var pairEventsJob: Job? = null
    private var serverEventsJob: Job? = null
    private var downloadWorkerJob: Job? = null
    private var downloadTaskSeed = 0

    @NativeCoroutinesState
    val state: StateFlow<LanClientUiState> = _state

    init {
        _state.value.selectedServer?.let {
            loadFiles(it, null, "/", autoOpen = true)
            restartServerEvents()
        }
        startAutoRefresh()
        checkUpdates(false)
    }

    private fun persistUpdates(value: UpdateSettings, message: String = "") {
        preferences.putString("lan.updates", Json.encodeToString(value))
        _state.update { it.copy(updates = value, updateMessage = message, checkingUpdates = false) }
    }

    fun saveUpdates(enabled: Boolean, channel: String) {
        val current = _state.value.updates
        val next = try {
            current.withChannel(channel).copy(enabled = enabled)
        } catch (e: IllegalArgumentException) {
            _state.update { it.copy(updateMessage = e.message.orEmpty()) }
            return
        }
        updateJob?.cancel()
        persistUpdates(if (!enabled) next.copy(latest = "", page = "") else next, "已保存")
        if (enabled) checkUpdates(false)
    }

    fun skipUpdate() {
        val value = _state.value.updates
        if (value.available) persistUpdates(value.copy(skipped = value.latest), "已跳过此版本")
    }

    fun checkUpdates(manual: Boolean) {
        val now = Clock.System.now().toEpochMilliseconds()
        val current = _state.value.updates
        if (_state.value.checkingUpdates || (!manual && !current.due(now))) return
        val start = current.copy(lastCheck = now)
        persistUpdates(start)
        _state.update { it.copy(checkingUpdates = true) }
        updateJob = actionScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            try {
                val result = lanTransports(Json)(start.channel.ifEmpty { "https://api.github.com" }, null).use { client -> start.fetch(client) }
                currentCoroutineContext().ensureActive()
                val next = if (manual) result.copy(skipped = "") else result
                persistUpdates(next, if (next.available) "发现新版本" else if (next.skipped == next.latest) "已跳过此版本" else "已是最新版本")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (_state.value.updates == start) persistUpdates(start, "更新源暂不可用，文件访问不受影响")
            }
        }
    }

    fun updateManualHost(value: String) {
        _state.update { it.copy(manualHost = value, discoveredDevice = null, scannedTicket = null, pairCode = "", error = null) }
    }

    fun updateManualPort(value: String) {
        _state.update { it.copy(manualPort = value.filter { char -> char.isDigit() }.take(5), discoveredDevice = null, scannedTicket = null, pairCode = "", error = null) }
    }

    fun updatePairCode(value: String) {
        _state.update { it.copy(pairCode = LanConnectionPolicy.sanitizePairCode(value), error = null) }
    }

    fun updateClientName(value: String) {
        _state.update { it.copy(clientName = value, error = null) }
    }

    fun updateThemeMode(mode: ThemeMode) {
        repository.saveThemeMode(mode)
        _state.update { it.copy(themeMode = mode) }
    }

    fun updateSortKey(sortKey: FileSortKey) {
        val snapshot = _state.value
        val nextDirection = if (snapshot.sortKey == sortKey) snapshot.sortDirection.flipped() else SortDirection.Asc
        repository.saveSort(sortKey, nextDirection)
        _state.update {
            it.copy(
                sortKey = sortKey,
                sortDirection = nextDirection,
                filePage = 1,
                selectedFileKeys = emptySet(),
                message = "",
                error = null,
            )
        }
        loadCurrentFolder()
    }

    fun sortByName() = updateSortKey(FileSortKey.Name)

    fun sortByModified() = updateSortKey(FileSortKey.Modified)

    fun sortBySize() = updateSortKey(FileSortKey.Size)

    fun sortByType() = updateSortKey(FileSortKey.Type)

    fun toggleSortDirection() {
        val snapshot = _state.value
        val nextDirection = snapshot.sortDirection.flipped()
        repository.saveSort(snapshot.sortKey, nextDirection)
        _state.update {
            it.copy(
                sortDirection = nextDirection,
                filePage = 1,
                selectedFileKeys = emptySet(),
                message = "",
                error = null,
            )
        }
        loadCurrentFolder()
    }

    fun applyPairingPayload(text: String) {
        try {
            val payload = repository.parsePairingPayload(text)
            _state.update { it.withScannedPairing(payload) }
        } catch (e: Exception) {
            _state.update { it.copy(pairCode = "", scannedTicket = null, discoveredDevice = null, message = "", error = e.message ?: "无法识别二维码") }
        }
    }

    fun reportError(message: String) {
        _state.update { it.copy(error = message) }
    }

    fun checkServer() = launchAction {
        val snapshot = _state.value
        val baseUrl = repository.pairingEndpoint(snapshot)
        if (snapshot.scannedTicket == null && snapshot.pairCode.manualDigits() != null) {
            error("手动配对请直接点「提交配对」，提交时将自动校验设备身份")
        }
        val device = repository.getDevice(baseUrl)
        _state.update {
            if (it.scannedTicket != snapshot.scannedTicket || it.manualHost != snapshot.manualHost) return@update it
            it.copy(
                discoveredDevice = device,
                manualHost = baseUrl,
                manualPort = baseUrl.portFromBaseUrl() ?: "443",
                message = "已连接到 ${device.deviceName.ifBlank { device.deviceId }}",
                error = null,
            )
        }
        restartPairEvents()
    }

    fun requestPairing() = launchAction {
        val snapshot = _state.value
        val pairCode = LanConnectionPolicy.normalizedPairCode(snapshot.pairCode)
        require(LanConnectionPolicy.isValidPairCode(pairCode)) { "请输入配对码或公网安全码" }
        require(snapshot.pendingRequestId == null || snapshot.pendingStatus != "pending") {
            "已有待审批的配对请求，请等待 Windows 端处理或刷新审批状态"
        }
        val baseUrl = repository.pairingEndpoint(snapshot)
        val manual = if (snapshot.scannedTicket == null) pairCode.manualDigits() else null
        val credential = if (manual != null) repository.manualClaim(baseUrl, manual) else pairCode
        val current = _state.value
        require(current.scannedTicket == snapshot.scannedTicket && current.manualHost == snapshot.manualHost &&
            current.manualPort == snapshot.manualPort && current.pairCode == snapshot.pairCode) {
            "配对信息已更改，请重新提交"
        }
        val response = repository.requestPairing(baseUrl, credential, snapshot.clientId, snapshot.clientName)
        _state.update {
            it.copy(
                pendingBaseUrl = baseUrl,
                pendingRequestId = response.requestId,
                pendingStatus = response.status,
                manualHost = baseUrl,
                manualPort = baseUrl.portFromBaseUrl() ?: it.manualPort,
                message = "配对请求已提交，正在等待 Windows 端审批",
                error = null,
            )
        }
        restartPairEvents()
    }

    fun refreshPairingStatus() = launchAction {
        refreshPairingStatusNow(showMessages = true)
    }

    fun selectServer(serverId: String) {
        val server = _state.value.servers.firstOrNull { it.serverId == serverId } ?: return
        _state.update {
            it.copy(
                selectedServerId = serverId,
                files = emptyList(),
                filePage = 1, pageCount = 1, totalFiles = 0,
                breadcrumbs = rootBreadcrumbs(),
                selectedFileKeys = emptySet(),
                preview = null,
                message = "",
                error = null,
            )
        }
        restartServerEvents()
        loadFiles(server, null, "/", autoOpen = true)
    }

    fun removeServer(serverId: String) = launchAction {
        val servers = repository.removeServer(serverId)
        val selected = servers.firstOrNull()
        _state.update {
            it.copy(
                servers = servers,
                selectedServerId = selected?.serverId,
                files = emptyList(),
                filePage = 1, pageCount = 1, totalFiles = 0,
                breadcrumbs = rootBreadcrumbs(),
                selectedFileKeys = emptySet(),
                previewableFileKeys = emptySet(),
                preview = null,
                message = "已移除服务器",
                error = null,
            )
        }
        if (selected != null) {
            restartServerEvents()
            loadFilesNow(selected, null, "/", showEmptyMessage = true, autoOpen = true)
        } else {
            serverEventsJob?.cancel()
            serverEventsJob = null
        }
    }

    fun loadCurrentFolder() {
        val snapshot = _state.value
        val server = snapshot.selectedServer ?: return
        val current = snapshot.breadcrumbs.lastOrNull() ?: Breadcrumb("共享目录", null, "/")
        loadFiles(server, current.rootId, current.path)
    }

    fun updatePageSize(size: Int) {
        if (size !in pageSizes || size == _state.value.pageSize) return
        preferences.putString("lan.pageSize", size.toString())
        _state.update { state ->
            val trail = state.breadcrumbs.map { it.copy(parentPage = 1) }
            state.copy(pageSize = size).enteringFolder(trail)
        }
        loadCurrentFolder()
    }

    fun goToPage(page: Int) {
        val snapshot = _state.value
        val server = snapshot.selectedServer ?: return
        if (snapshot.isLoading || snapshot.pageSize == 0 || page !in 1..snapshot.pageCount ||
            page == snapshot.filePage) return
        val dir = snapshot.breadcrumbs.last()
        launchAction {
            // 请求失败时保留原页；只在成功后切换页码并清空选择。
            loadFilesNow(server, dir.rootId, dir.path, true, snapshot = snapshot, requestedPage = page)
        }
    }

    fun openFolder(item: FileItem) {
        if (!item.isFolder) return
        val server = _state.value.selectedServer ?: return
        _state.update {
            it.enteringFolder(it.breadcrumbs + Breadcrumb(
                label = item.name,
                rootId = item.rootId,
                path = item.path,
                permission = item.permission.ifBlank { it.breadcrumbs.lastOrNull()?.permission.orEmpty() },
                rights = item.rights,
                parentPage = it.filePage,
            ))
        }
        loadFiles(server, item.rootId, item.path)
    }

    fun goBack() = goToBreadcrumb(_state.value.breadcrumbs.lastIndex - 1)

    fun goToBreadcrumb(index: Int) {
        val snapshot = _state.value
        if (index !in snapshot.breadcrumbs.indices) return
        if (index == snapshot.breadcrumbs.lastIndex) return loadCurrentFolder()
        val server = snapshot.selectedServer ?: return
        val target = snapshot.breadcrumbs[index]
        _state.update { it.parentFolder(index) }
        loadFiles(server, target.rootId, target.path)
    }

    fun toggleFileSelection(item: FileItem) {
        val key = item.fileKey()
        _state.update {
            val next = if (it.selectedFileKeys.contains(key)) {
                it.selectedFileKeys - key
            } else {
                it.selectedFileKeys + key
            }
            it.copy(selectedFileKeys = next, error = null)
        }
    }

    fun selectAllFiles() {
        _state.update {
            it.copy(
                selectedFileKeys = it.files.map { item -> item.fileKey() }.toSet(),
                error = null,
            )
        }
    }

    fun clearSelection() {
        _state.update { it.copy(selectedFileKeys = emptySet(), error = null) }
    }

    fun uploadFiles(files: List<UploadFile>) = launchAction {
        val snapshot = _state.value
        val server = snapshot.selectedServer ?: error("请先选择服务器")
        val current = snapshot.breadcrumbs.lastOrNull() ?: error("请先进入共享文件夹")
        val rootId = current.rootId ?: error("请先进入一个共享文件夹再上传")
        require(files.isNotEmpty()) { "请选择要上传的文件" }
        val response = repository.uploadFiles(server, rootId, current.path, files)
        loadFilesNow(server, rootId, current.path, showEmptyMessage = false)
        _state.update {
            it.copy(
                message = response.message.ifBlank { "已上传 ${files.size} 个文件" },
                error = null,
            )
        }
    }

    fun deleteFiles(items: List<FileItem>) = launchAction {
        val snapshot = _state.value
        val server = snapshot.selectedServer ?: error("请先选择服务器")
        val current = snapshot.breadcrumbs.lastOrNull() ?: error("当前目录无效")
        require(items.isNotEmpty()) { "请选择要删除的文件或文件夹" }
        require(items.none { it.path == "/" }) { "不能删除共享根目录" }
        val response = repository.deleteFiles(server, items)
        loadFilesNow(server, current.rootId, current.path, showEmptyMessage = false)
        _state.update {
            it.copy(
                selectedFileKeys = emptySet(),
                message = response.message.ifBlank { "已删除 ${items.size} 项" },
                error = null,
            )
        }
    }

    fun deleteSelectedFiles() {
        deleteFiles(_state.value.selectedItems)
    }

    fun renameFile(item: FileItem, newName: String) = launchAction {
        val snapshot = _state.value
        val server = snapshot.selectedServer ?: error("请先选择服务器")
        val current = snapshot.breadcrumbs.lastOrNull() ?: error("当前目录无效")
        require(item.path != "/") { "不能重命名共享根目录" }
        val target = item.renameTarget(newName)
        val response = repository.renameFile(server, item, target)
        loadFilesNow(server, current.rootId, current.path, showEmptyMessage = false)
        _state.update {
            it.copy(
                selectedFileKeys = emptySet(),
                message = response.message.ifBlank { "已重命名为 $target" },
                error = null,
            )
        }
    }

    private var downloadDirectory: String? = null

    fun setDestination(path: String?) {
        downloadDirectory = path
    }

    fun downloadFile(item: FileItem) {
        enqueueDownloadAction {
            require(!item.isFolder) { "文件夹请使用打包 ZIP 下载" }
            val server = _state.value.selectedServer ?: error("请先选择服务器")
            enqueueDownloadTask(
                DownloadTask(
                    id = nextDownloadTaskId(),
                    serverId = server.serverId,
                    title = item.name,
                    items = listOf(item),
                    kind = DownloadTaskKind.Files,
                )
            )
        }
    }

    fun downloadSelectedFiles() {
        enqueueDownloadAction {
            val snapshot = _state.value
            val server = snapshot.selectedServer ?: error("请先选择服务器")
            val selected = snapshot.selectedFiles
            require(selected.isNotEmpty()) { "请选择要下载的文件" }
            enqueueDownloadTask(
                DownloadTask(
                    id = nextDownloadTaskId(),
                    serverId = server.serverId,
                    title = if (selected.size == 1) selected.first().name else "批量下载 ${selected.size} 个文件",
                    items = selected,
                    kind = DownloadTaskKind.Files,
                    totalItems = selected.size,
                )
            )
            _state.update { it.copy(selectedFileKeys = it.selectedFileKeys - selected.map { item -> item.fileKey() }.toSet()) }
        }
    }

    fun downloadSelectedZip() {
        enqueueDownloadAction {
            val snapshot = _state.value
            val server = snapshot.selectedServer ?: error("请先选择服务器")
            val selected = snapshot.selectedItems
            require(selected.isNotEmpty()) { "请选择要打包下载的内容" }
            enqueueDownloadTask(
                DownloadTask(
                    id = nextDownloadTaskId(),
                    serverId = server.serverId,
                    title = repository.suggestedZipFileName(selected),
                    items = selected,
                    kind = DownloadTaskKind.Zip,
                    totalItems = 1,
                )
            )
            _state.update { it.copy(selectedFileKeys = emptySet()) }
        }
    }

    fun saveFileAs(
        item: FileItem,
        writer: suspend (fileName: String, bytes: ByteArray) -> DownloadedFile,
    ) = launchAction {
        val server = _state.value.selectedServer ?: error("请先选择服务器")
        val bytes = repository.downloadBytes(server, item)
        val downloaded = writer(item.name, bytes)
        _state.update {
            it.copy(
                lastDownloadedPath = downloaded.localPath,
                lastDownloadedUri = downloaded.contentUri,
                lastDownloadedRevision = downloaded.localRevision,
                message = "已保存 ${downloaded.fileName}",
                error = null,
            )
        }
    }

    fun saveSelectedFilesAs(
        writer: suspend (item: FileItem, bytes: ByteArray) -> DownloadedFile,
    ) = launchAction {
        val snapshot = _state.value
        val server = snapshot.selectedServer ?: error("请先选择服务器")
        val selected = snapshot.selectedFiles
        require(selected.isNotEmpty()) { "请选择要另存为的文件" }
        var last: DownloadedFile? = null
        selected.forEach { item ->
            val bytes = repository.downloadBytes(server, item)
            last = writer(item, bytes)
        }
        _state.update {
            it.copy(
                selectedFileKeys = emptySet(),
                lastDownloadedPath = last?.localPath,
                lastDownloadedUri = last?.contentUri,
                lastDownloadedRevision = last?.localRevision,
                message = "已另存 ${selected.size} 个文件",
                error = null,
            )
        }
    }

    fun saveSelectedZipAs(
        writer: suspend (fileName: String, bytes: ByteArray) -> DownloadedFile,
    ) = launchAction {
        val snapshot = _state.value
        val server = snapshot.selectedServer ?: error("请先选择服务器")
        val selected = snapshot.selectedItems
        require(selected.isNotEmpty()) { "请选择要打包另存的内容" }
        val fileName = repository.suggestedZipFileName(selected)
        val downloaded = writer(fileName, repository.downloadZipBytes(server, selected))
        _state.update {
            it.copy(
                selectedFileKeys = emptySet(),
                downloadHistory = (listOf(downloaded.toHistoryItem("另存 ZIP：$fileName")) + it.downloadHistory).take(MaxDownloadHistory),
                lastDownloadedPath = downloaded.localPath,
                lastDownloadedUri = downloaded.contentUri,
                lastDownloadedRevision = downloaded.localRevision,
                message = "已另存 ZIP：${downloaded.fileName}",
                error = null,
            )
        }
    }

    /** iOS 批量导出也走配对下载校验，不复用预览流。 */
    @Throws(Exception::class)
    suspend fun exportFile(server: PairedServer, item: FileItem, directory: String): String =
        requireNotNull(repository.download(server, item, directory).localPath)

    fun retryDownload(taskId: String) {
        _state.update { state ->
            state.copy(
                downloadQueue = state.downloadQueue.map { task ->
                    if (task.id == taskId && task.status == DownloadTaskStatus.Failed) {
                        task.copy(
                            status = DownloadTaskStatus.Queued,
                            message = "等待重试",
                        )
                    } else {
                        task
                    }
                },
                error = null,
            )
        }
        startDownloadWorker()
    }

    fun dismissDownloadTask(taskId: String) {
        _state.update { state ->
            state.copy(downloadQueue = state.downloadQueue.filterNot { task ->
                task.id == taskId && task.status != DownloadTaskStatus.Running
            })
        }
    }

    /** 本机文件已成功删除后才清除对应入口，保留传输结果和其他同名文件。 */
    fun localCopyRemoved(path: String, revision: String) {
        _state.update { it.withoutLocalCopy(path, revision) }
    }

    fun clearDownloadHistory() {
        _state.update { it.copy(downloadHistory = emptyList()) }
    }

    /** 只为当前目录的可见行取缩略图；媒体描述仅交给原生解码器，不进入列表或持久化缓存。 */
    suspend fun rowThumbnail(item: FileItem): PreviewContent? {
        val server = _state.value.selectedServer ?: return null
        if (item.isFolder) return null
        fun current() = _state.value.let { it.selectedServer == server && item in it.files }
        return thumbnailSlots.withPermit {
            if (!current()) return@withPermit null
            suspend fun load() = if (current()) repository.rowThumbnail(server, item)?.takeIf { current() } else null
            if (item.size > 2_097_152L && repository.isPhoto(item)) largeImageSlot.withPermit { load() }
            else load()
        }
    }

    fun adjacentPhoto(step: Int): FileItem? {
        val state = _state.value
        return repository.adjacentPhoto(state.files, state.preview ?: return null, step)
    }

    fun previewFile(item: FileItem) = launchAction(showLoading = false) {
        val server = _state.value.selectedServer ?: error("请先选择服务器")
        val preview = repository.preview(server, item)
        _state.update {
            if (it.selectedServer != server || item !in it.files) return@update it
            it.copy(
                preview = preview,
                message = "",
                error = null,
            )
        }
    }

    fun closePreview() {
        _state.update { it.copy(preview = null) }
    }

    fun clearMessage() {
        _state.update { it.copy(message = "", error = null, lastDownloadedPath = null,
            lastDownloadedUri = null, lastDownloadedRevision = null) }
    }

    private fun enqueueDownloadAction(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: "无法创建下载任务") }
        }
    }

    private fun enqueueDownloadTask(task: DownloadTask) {
        _state.update {
            it.copy(
                downloadQueue = it.downloadQueue + task,
                message = "已加入下载队列：${task.title}",
                error = null,
            )
        }
        startDownloadWorker()
    }

    private fun startDownloadWorker() {
        if (downloadWorkerJob?.isActive == true) return
        downloadWorkerJob = actionScope.launch {
            while (true) {
                val task = _state.value.downloadQueue.firstOrNull { it.status == DownloadTaskStatus.Queued }
                    ?: break
                runDownloadTask(task)
            }
        }
    }

    private suspend fun runDownloadTask(task: DownloadTask) {
        try {
            val server = _state.value.servers.firstOrNull { it.serverId == task.serverId }
                ?: error("服务器已不存在，请重新配对")
            updateDownloadTask(task.id) {
                it.copy(
                    status = DownloadTaskStatus.Running,
                    attempts = it.attempts + 1,
                    message = if (task.kind == DownloadTaskKind.Zip) "正在打包 ZIP" else "正在准备下载",
                )
            }

            when (task.kind) {
                DownloadTaskKind.Files -> runFileDownloadTask(server, task)
                DownloadTaskKind.Zip -> runZipDownloadTask(server, task)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LanApiException) {
            if (e.isAuthorizationFailure) {
                handleAuthorizationFailure("服务器已撤销或禁用此客户端，请重新配对")
            } else {
                updateDownloadTask(task.id) {
                    it.copy(status = DownloadTaskStatus.Failed, message = e.message ?: "下载失败")
                }
                _state.update { it.copy(error = e.message ?: "下载失败") }
            }
        } catch (e: Exception) {
            val message = e.message ?: "下载失败"
            updateDownloadTask(task.id) {
                it.copy(status = DownloadTaskStatus.Failed, message = message)
            }
            _state.update { it.copy(error = message) }
        }
    }

    private suspend fun runFileDownloadTask(server: PairedServer, task: DownloadTask) {
        var lastDownloaded: DownloadedFile? = null
        task.items.forEachIndexed { index, item ->
            if (index < task.completedItems) return@forEachIndexed
            updateDownloadTask(task.id) {
                it.copy(completedItems = index, message = "正在下载 ${item.name}")
            }
            val downloaded = repository.download(server, item, downloadDirectory)
            lastDownloaded = downloaded
            if (task.items.size > 1) {
                val entry = downloaded.toHistoryItem("已下载 ${downloaded.fileName}")
                _state.update { it.copy(downloadHistory = (listOf(entry) + it.downloadHistory).take(MaxDownloadHistory)) }
            }
            updateDownloadTask(task.id) {
                it.copy(
                    completedItems = index + 1,
                )
            }
        }

        val last = lastDownloaded ?: error("没有下载任何文件")
        val summary = if (task.items.size == 1) {
            "已下载 ${last.fileName}"
        } else {
            "已下载 ${task.items.size} 个文件"
        }
        completeDownloadTask(task, last, summary)
    }

    private suspend fun runZipDownloadTask(server: PairedServer, task: DownloadTask) {
        updateDownloadTask(task.id) {
            it.copy(message = "正在让服务器打包 ${task.items.size} 项")
        }
        val downloaded = repository.downloadZip(server, task.items, downloadDirectory)
        val summary = "已下载 ZIP：${downloaded.fileName}"
        completeDownloadTask(task, downloaded, summary)
    }

    private fun completeDownloadTask(task: DownloadTask, downloaded: DownloadedFile, summary: String) {
        _state.update { state ->
            val finished = state.downloadQueue.map { current ->
                if (current.id == task.id) {
                    current.copy(
                        status = DownloadTaskStatus.Succeeded,
                        completedItems = current.totalItems,
                        message = summary,
                        localPath = downloaded.localPath.takeUnless { task.kind == DownloadTaskKind.Files && task.items.size > 1 },
                        contentUri = downloaded.contentUri,
                        localRevision = downloaded.localRevision,
                    )
                } else {
                    current
                }
            }
            state.copy(
                downloadQueue = finished,
                downloadHistory = if (task.kind == DownloadTaskKind.Files && task.items.size > 1) state.downloadHistory
                    else (listOf(downloaded.toHistoryItem(summary)) + state.downloadHistory).take(MaxDownloadHistory),
                lastDownloadedPath = downloaded.localPath,
                lastDownloadedUri = downloaded.contentUri,
                lastDownloadedRevision = downloaded.localRevision,
                message = summary,
                error = null,
            )
        }
    }

    private fun updateDownloadTask(taskId: String, transform: (DownloadTask) -> DownloadTask) {
        _state.update { state ->
            state.copy(downloadQueue = state.downloadQueue.map { task ->
                if (task.id == taskId) transform(task) else task
            })
        }
    }

    private fun loadFiles(server: PairedServer, rootId: String?, path: String, autoOpen: Boolean = false) {
        val snapshot = _state.value
        launchAction {
            loadFilesNow(server, rootId, path, showEmptyMessage = true, autoOpen = autoOpen, snapshot = snapshot)
        }
    }

    private suspend fun refreshPairingStatusNow(showMessages: Boolean) {
        val snapshot = _state.value
        val baseUrl = snapshot.pendingBaseUrl ?: error("没有待确认的配对请求")
        val requestId = snapshot.pendingRequestId ?: error("没有待确认的配对请求")
        val status = repository.pairStatus(baseUrl, requestId)

        if (status.status == "approved") {
            val approvedServer = status.server ?: error("服务器信息为空")
            snapshot.scannedTicket?.let {
                require(it.serverId.isBlank() || approvedServer.serverId == it.serverId) { "审批设备与二维码不一致" }
            }
            val knownServer = _state.value.servers.firstOrNull { it.serverId == approvedServer.serverId }
            if (
                knownServer != null &&
                approvedServer.fingerprint.isNotBlank() &&
                knownServer.fingerprint.isNotBlank() &&
                knownServer.fingerprint != approvedServer.fingerprint
            ) {
                _state.update {
                    it.copy(
                        pendingBaseUrl = null,
                        pendingRequestId = null,
                        pendingStatus = null,
                        error = "服务器指纹与已保存记录不一致，请确认服务器身份后重新配对",
                    )
                }
                pairEventsJob?.cancel()
                pairEventsJob = null
                return
            }
            val servers = repository.saveApprovedServer(status, baseUrlOverride = baseUrl)
            val selected = servers.first()
            _state.update {
                it.copy(
                    servers = servers,
                    selectedServerId = selected.serverId,
                    pendingBaseUrl = null,
                    pendingRequestId = null,
                    pendingStatus = null,
                    pairCode = "",
                    scannedTicket = null,
                    selectedFileKeys = emptySet(),
                    files = emptyList(),
                    filePage = 1, pageCount = 1, totalFiles = 0,
                    preview = null,
                    previewableFileKeys = emptySet(),
                    message = "配对成功",
                    error = null,
                    breadcrumbs = rootBreadcrumbs(),
                )
            }
            val currentJob = currentCoroutineContext()[Job]
            if (pairEventsJob != currentJob) {
                pairEventsJob?.cancel()
            }
            pairEventsJob = null
            restartServerEvents()
            loadFilesNow(selected, null, "/", showEmptyMessage = true, autoOpen = true)
            return
        }

        if (status.status == "denied" || status.status == "expired") {
            _state.update {
                it.copy(
                    pendingBaseUrl = null,
                    pendingRequestId = null,
                    pendingStatus = status.status,
                    message = pairingStatusMessage(status.status),
                    error = null,
                )
            }
            pairEventsJob?.cancel()
            pairEventsJob = null
            return
        }

        _state.update {
            it.copy(
                pendingStatus = status.status,
                message = if (showMessages) {
                    pairingStatusMessage(status.status)
                } else {
                    it.message
                },
                error = null,
            )
        }
    }

    private suspend fun loadFilesNow(
        server: PairedServer,
        rootId: String?,
        path: String,
        showEmptyMessage: Boolean,
        autoOpen: Boolean = false,
        snapshot: LanClientUiState = _state.value,
        requestedPage: Int = snapshot.filePage,
    ) {
        val result = repository.listPage(server, rootId, path, snapshot, requestedPage)
        val singleRoot = result.items.singleOrNull()
        // 仅首次连接可直达唯一共享目录，显式返回和轮询必须停留在根列表。
        if (autoOpen && rootId == null && result.total == 1 && singleRoot?.isSharedRootShortcut() == true) {
            val rootFiles = repository.listPage(server, singleRoot.rootId, singleRoot.path, snapshot, 1)
            applyFileList(
                server = server,
                snapshot = snapshot,
                result = rootFiles,
                breadcrumbs = rootBreadcrumbs() + Breadcrumb(
                    singleRoot.name,
                    singleRoot.rootId,
                    singleRoot.path,
                    singleRoot.permission,
                    singleRoot.rights,
                ),
                showEmptyMessage = showEmptyMessage,
            )
            return
        }

        applyFileList(
            server = server,
            snapshot = snapshot,
            result = result,
            breadcrumbs = if (rootId == null && path == "/") rootBreadcrumbs() else null,
            showEmptyMessage = showEmptyMessage,
        )
    }

    private fun applyFileList(
        server: PairedServer,
        snapshot: LanClientUiState,
        result: FilePage,
        breadcrumbs: List<Breadcrumb>?,
        showEmptyMessage: Boolean,
    ) {
        val files = result.items
        val fileKeys = files.map { it.fileKey() }.toSet()
        val previewableKeys = files.filter { repository.canPreview(it) }.map { it.fileKey() }.toSet()
        _state.update { current ->
            if (current.selectedServer != server || current.breadcrumbs != snapshot.breadcrumbs ||
                current.filePage != snapshot.filePage || current.pageSize != snapshot.pageSize ||
                current.sortKey != snapshot.sortKey || current.sortDirection != snapshot.sortDirection) return@update current
            current.copy(
                files = files,
                filePage = result.page,
                pageCount = result.totalPages,
                totalFiles = result.total,
                breadcrumbs = breadcrumbs ?: current.breadcrumbs.map { crumb ->
                    val entry = files.firstOrNull()
                    if (entry == null || crumb.rootId != entry.rootId) crumb
                    else crumb.copy(permission = entry.permission.ifBlank { crumb.permission }, rights = entry.rights)
                },
                selectedFileKeys = if (current.filePage == result.page) current.selectedFileKeys.intersect(fileKeys) else emptySet(),
                previewableFileKeys = previewableKeys,
                preview = current.preview?.takeIf { preview ->
                    files.any { it.rootId == preview.rootId && it.path == preview.path && it in current.files }
                },
                message = if (showEmptyMessage) {
                    if (files.isEmpty()) "当前文件夹为空" else ""
                } else {
                    current.message
                },
                error = null,
            )
        }
    }

    private fun startAutoRefresh() {
        actionScope.launch {
            while (true) {
                delay(PairingPollMs)
                pollPairingStatus()
                pollCurrentFolder()
            }
        }
    }

    private fun restartPairEvents() {
        pairEventsJob?.cancel()
        val snapshot = _state.value
        val baseUrl = snapshot.pendingBaseUrl ?: return
        val requestId = snapshot.pendingRequestId ?: return

        pairEventsJob = actionScope.launch {
            while (true) {
                try {
                    repository.listenPairEvents(baseUrl, requestId) { event ->
                        if (event.type == "pair.status") {
                            refreshPairingStatusNow(showMessages = true)
                            if (_state.value.pendingRequestId == null) {
                                throw CancellationException("Pairing completed")
                            }
                        }
                    }
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    delay(EventReconnectMs)
                }
            }
        }
    }

    private fun restartServerEvents() {
        serverEventsJob?.cancel()
        val server = _state.value.selectedServer ?: return
        repository.forgetCapabilities(server)

        serverEventsJob = actionScope.launch {
            while (true) {
                try {
                    repository.listenServerEvents(server) { event ->
                        handleServerEvent(event)
                    }
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: LanApiException) {
                    if (e.isAuthorizationFailure) {
                        handleAuthorizationFailure("服务器授权已失效，请重新配对")
                        return@launch
                    }
                    delay(EventReconnectMs)
                } catch (_: Exception) {
                    delay(EventReconnectMs)
                }
            }
        }
    }

    private suspend fun handleServerEvent(event: ServerEvent) {
        if (event.type == "device.updated") {
            _state.value.selectedServer?.let(repository::forgetCapabilities)
        }
        if (event.type == "clients.changed") {
            handleClientChangedEvent(event)
            _state.update { it.copy(preview = null) }
        }
        if (event.type == "roots.changed") {
            handleRootChangedEvent(event)
        }
        if (event.shouldRefreshFiles()) {
            refreshCurrentFolderFromEvent()
        }
    }

    private fun handleRootChangedEvent(event: ServerEvent) {
        val rootId = event.data["rootId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return
        val action = event.data["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val rootName = event.data["rootName"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val permission = event.data["permission"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val currentUsesRoot = _state.value.breadcrumbs.any { it.rootId == rootId }
        if (!currentUsesRoot) return

        if (action == "removed") {
            _state.update {
                it.copy(
                    breadcrumbs = rootBreadcrumbs(),
                    files = emptyList(),
                    filePage = 1, pageCount = 1, totalFiles = 0,
                    selectedFileKeys = emptySet(),
                    previewableFileKeys = emptySet(),
                    preview = null,
                    message = "当前共享目录已被服务器移除",
                    error = null,
                )
            }
            return
        }

        if (permission.isNotBlank() || rootName.isNotBlank()) {
            _state.update { state ->
                state.copy(
                    breadcrumbs = state.breadcrumbs.map { breadcrumb ->
                        if (breadcrumb.rootId != rootId) {
                            breadcrumb
                        } else {
                            breadcrumb.copy(
                                label = rootName.takeIf { breadcrumb.path == "/" && it.isNotBlank() }
                                    ?: breadcrumb.label,
                                permission = permission.ifBlank { breadcrumb.permission },
                            )
                        }
                    },
                    message = if (permission.isNotBlank()) {
                        "服务器已更新共享目录权限：${permissionLabel(permission)}"
                    } else {
                        "服务器已更新共享目录名称"
                    },
                    error = null,
                )
            }
        }
    }

    private fun handleClientChangedEvent(event: ServerEvent) {
        val eventClientId = event.data["clientId"]?.jsonPrimitive?.contentOrNull
        if (eventClientId != null && eventClientId != _state.value.clientId) return

        val action = event.data["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val enabled = event.data["enabled"]?.jsonPrimitive?.booleanOrNull
        if (action == "removed" || enabled == false) {
            handleAuthorizationFailure("服务器已撤销或禁用此客户端，请重新配对")
            return
        }

        val permission = event.data["permission"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val selectedServerId = _state.value.selectedServerId
        if (permission != null && selectedServerId != null) {
            val servers = repository.updateServerPermission(selectedServerId, permission)
            _state.update {
                it.copy(
                    servers = servers,
                    message = "服务器已更新客户端权限：${permissionLabel(permission)}",
                    error = null,
                )
            }
        }
    }

    private suspend fun refreshCurrentFolderFromEvent() {
        val snapshot = _state.value
        val server = snapshot.selectedServer ?: return
        val current = snapshot.breadcrumbs.lastOrNull() ?: Breadcrumb("共享目录", null, "/")
        _state.update { it.copy(isSyncing = true) }
        try {
            loadFilesNow(server, current.rootId, current.path, showEmptyMessage = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LanApiException) {
            if (e.isAuthorizationFailure) {
                handleAuthorizationFailure("服务器授权已失效，请重新配对")
            } else if (e.isPermissionDenied) {
                loadFilesNow(server, rootId = null, path = "/", showEmptyMessage = false, requestedPage = 1)
                _state.update {
                    it.copy(
                        message = "服务器已更新目录授权，已返回可访问目录",
                        error = null,
                    )
                }
            }
        } catch (_: Exception) {
            // Explicit refresh still reports errors; event refresh should stay quiet.
        } finally {
            _state.update { it.copy(isSyncing = false) }
        }
    }

    private suspend fun pollPairingStatus() {
        val snapshot = _state.value
        if (snapshot.pendingBaseUrl == null || snapshot.pendingRequestId == null) return
        runCatching { refreshPairingStatusNow(showMessages = false) }
            .onFailure { error -> _state.update { it.copy(error = error.message ?: "配对状态刷新失败") } }
    }

    private suspend fun pollCurrentFolder() {
        val snapshot = _state.value
        val server = snapshot.selectedServer ?: return
        if (snapshot.isLoading) return
        val current = snapshot.breadcrumbs.lastOrNull() ?: Breadcrumb("共享目录", null, "/")
        _state.update { it.copy(isSyncing = true) }
        try {
            loadFilesNow(server, current.rootId, current.path, showEmptyMessage = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LanApiException) {
            if (e.isAuthorizationFailure) {
                handleAuthorizationFailure("服务器授权已失效，请重新配对")
            }
        } catch (_: Exception) {
            // Keep background polling quiet; explicit refresh still reports errors.
        } finally {
            _state.update { it.copy(isSyncing = false) }
        }
    }

    private fun launchAction(
        showLoading: Boolean = true,
        block: suspend () -> Unit,
    ) {
        actionScope.launch {
            if (showLoading) {
                _state.update { it.copy(isLoading = true, error = null) }
            } else {
                _state.update { it.copy(error = null) }
            }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: LanApiException) {
                if (e.isAuthorizationFailure) {
                    handleAuthorizationFailure("服务器授权已失效，请重新配对")
                } else if (e.isPermissionDenied) {
                    _state.update { it.copy(error = "当前客户端或共享目录没有执行此操作的权限") }
                } else {
                    _state.update { it.copy(error = e.message ?: "操作失败") }
                }
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: "操作失败") }
            } finally {
                if (showLoading) {
                    _state.update { it.copy(isLoading = false) }
                }
            }
        }
    }

    private fun rootBreadcrumbs(): List<Breadcrumb> = listOf(Breadcrumb("共享目录", null, "/"))

    private fun ServerEvent.shouldRefreshFiles(): Boolean {
        return when (type) {
            "events.connected",
            "roots.changed",
            "files.changed",
            "clients.changed",
            "device.updated" -> true
            else -> false
        }
    }

    private fun pairingStatusMessage(status: String): String {
        return when (status) {
            "pending" -> "等待 Windows 端审批"
            "denied" -> "配对已被拒绝"
            "expired" -> "配对请求已过期"
            "approved" -> "配对成功"
            else -> "配对状态：$status"
        }
    }

    private fun handleAuthorizationFailure(message: String) {
        val selectedServerId = _state.value.selectedServerId
        val servers = if (selectedServerId == null) {
            _state.value.servers
        } else {
            repository.removeServer(selectedServerId)
        }
        serverEventsJob?.cancel()
        serverEventsJob = null
        _state.update { state ->
            state.copy(
                servers = servers,
                selectedServerId = servers.firstOrNull()?.serverId,
                files = emptyList(),
                filePage = 1, pageCount = 1, totalFiles = 0,
                breadcrumbs = rootBreadcrumbs(),
                preview = null,
                previewableFileKeys = emptySet(),
                selectedFileKeys = emptySet(),
                downloadQueue = state.downloadQueue.map { task ->
                    if (task.status == DownloadTaskStatus.Running || task.status == DownloadTaskStatus.Queued) {
                        task.copy(status = DownloadTaskStatus.Failed, message = message)
                    } else {
                        task
                    }
                },
                message = "",
                error = message,
            )
        }
    }

    private fun permissionLabel(permission: String): String {
        return when (permission.lowercase()) {
            "readonly" -> "只读"
            "readwrite" -> "可读写"
            "admin" -> "管理员"
            else -> permission
        }
    }

    private fun FileItem.isSharedRootShortcut(): Boolean = isFolder && rootId.isNotBlank() && path == "/"

    private fun SortDirection.flipped(): SortDirection {
        return if (this == SortDirection.Asc) SortDirection.Desc else SortDirection.Asc
    }

    private fun String.portFromBaseUrl(): String? {
        val authority = trim()
            .substringAfter("://", "")
            .substringBefore("/")
        val hostPart = if (authority.startsWith("[")) {
            authority.substringAfter("]", "")
        } else {
            authority
        }
        val port = hostPart.substringAfterLast(":", missingDelimiterValue = "")
        return port.takeIf { it.toIntOrNull() in 1..65535 }
    }

    private fun nextDownloadTaskId(): String {
        downloadTaskSeed += 1
        return "download-$downloadTaskSeed"
    }

    private fun DownloadedFile.toHistoryItem(summary: String): DownloadHistoryItem {
        return DownloadHistoryItem(
            id = nextDownloadTaskId(),
            title = fileName,
            summary = summary,
            localPath = localPath,
            contentUri = contentUri,
            size = size,
            localRevision = localRevision,
        )
    }

    private companion object {
        const val PairingPollMs = 30000L
        const val EventReconnectMs = 2500L
        const val MaxDownloadHistory = 30
    }

}
