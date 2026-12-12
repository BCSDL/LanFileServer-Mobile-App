package com.jetbrains.kmpapp.screens

import com.jetbrains.kmpapp.data.Breadcrumb
import com.jetbrains.kmpapp.data.DeviceInfo
import com.jetbrains.kmpapp.data.DownloadHistoryItem
import com.jetbrains.kmpapp.data.DownloadTask
import com.jetbrains.kmpapp.data.DownloadTaskKind
import com.jetbrains.kmpapp.data.DownloadTaskStatus
import com.jetbrains.kmpapp.data.DownloadedFile
import com.jetbrains.kmpapp.data.FileSortKey
import com.jetbrains.kmpapp.data.FileItem
import com.jetbrains.kmpapp.data.LanApiException
import com.jetbrains.kmpapp.data.LanClientRepository
import com.jetbrains.kmpapp.data.LanClientUiState
import com.jetbrains.kmpapp.data.LanConnectionPolicy
import com.jetbrains.kmpapp.data.PairedServer
import com.jetbrains.kmpapp.data.ServerEvent
import com.jetbrains.kmpapp.data.SortDirection
import com.jetbrains.kmpapp.data.ThemeMode
import com.jetbrains.kmpapp.data.UploadFile
import com.jetbrains.kmpapp.data.fileKey
import com.rickclephas.kmp.nativecoroutines.NativeCoroutinesState
import com.rickclephas.kmp.observableviewmodel.ViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

class LanFileClientViewModel(
    private val repository: LanClientRepository,
) : ViewModel() {
    private val actionScope = CoroutineScope(SupervisorJob())
    private val _state = MutableStateFlow(repository.initialState())
    private var thumbnailJob: Job? = null
    private var pairEventsJob: Job? = null
    private var serverEventsJob: Job? = null
    private var downloadWorkerJob: Job? = null
    private var thumbnailGeneration = 0
    private var downloadTaskSeed = 0

    @NativeCoroutinesState
    val state: StateFlow<LanClientUiState> = _state

    init {
        if (_state.value.selectedServer != null) {
            loadCurrentFolder()
            restartServerEvents()
        }
        startAutoRefresh()
    }

    fun updateManualHost(value: String) {
        _state.update { it.copy(manualHost = value, discoveredDevice = null, pairCode = "", error = null) }
    }

    fun updateManualPort(value: String) {
        _state.update { it.copy(manualPort = value.filter { char -> char.isDigit() }.take(5), discoveredDevice = null, pairCode = "", error = null) }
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
                selectedFileKeys = emptySet(),
                thumbnailPreviews = emptyMap(),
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
                selectedFileKeys = emptySet(),
                thumbnailPreviews = emptyMap(),
                message = "",
                error = null,
            )
        }
        loadCurrentFolder()
    }

    fun applyPairingPayload(text: String) {
        try {
            val payload = repository.parsePairingPayload(text)
            val knownServer = _state.value.servers.firstOrNull { it.serverId == payload.serverId }
            if (
                knownServer != null &&
                payload.fingerprint.isNotBlank() &&
                knownServer.fingerprint.isNotBlank() &&
                knownServer.fingerprint != payload.fingerprint
            ) {
                _state.update {
                    it.copy(error = "服务器指纹与已保存记录不一致，请确认是否更换过服务器后再重新配对")
                }
                return
            }
            val preferredBaseUrl = payload.preferredAppBaseUrl
                .ifBlank { payload.https?.baseUrl.takeIf { payload.https?.enabled == true }.orEmpty() }
            _state.update {
                it.copy(
                    manualHost = preferredBaseUrl.ifBlank { payload.host },
                    manualPort = (payload.https?.port.takeIf { preferredBaseUrl.isNotBlank() } ?: payload.port).toString(),
                    pairCode = payload.pairCode,
                    discoveredDevice = DeviceInfo(
                        scheme = payload.scheme,
                        version = payload.version,
                        deviceId = payload.serverId,
                        deviceName = payload.serverName,
                        host = payload.host,
                        port = payload.port,
                        http = payload.http,
                        https = payload.https,
                        preferredAppBaseUrl = payload.preferredAppBaseUrl,
                        tempShareBaseUrl = payload.tempShareBaseUrl,
                        certificateFingerprint = payload.certificateFingerprint,
                    ),
                    message = "已读取 ${payload.serverName.ifBlank { payload.serverId }} 的配对二维码",
                    error = null,
                )
            }
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: "无法识别二维码") }
        }
    }

    fun reportError(message: String) {
        _state.update { it.copy(error = message) }
    }

    fun checkServer() = launchAction {
        val snapshot = _state.value
        val candidates = repository.connectionCandidates(snapshot.manualHost, snapshot.manualPort, snapshot.discoveredDevice)
        require(candidates.isNotEmpty()) { "服务器地址不能为空" }
        val result = firstSuccessful(candidates) { baseUrl -> repository.getDevice(baseUrl) }
        val baseUrl = result.baseUrl
        val device = result.value
        val preferredBaseUrl = device.preferredAppBaseUrl
            .ifBlank { device.https?.baseUrl.takeIf { device.https?.enabled == true }.orEmpty() }
        val displayBaseUrl = if (baseUrl != preferredBaseUrl && baseUrl.isNotBlank()) baseUrl else preferredBaseUrl
        _state.update {
            it.copy(
                discoveredDevice = device,
                manualHost = displayBaseUrl.ifBlank { device.host.ifBlank { it.manualHost } },
                manualPort = baseUrl.portFromBaseUrl()
                    ?: (device.https?.port.takeIf { displayBaseUrl.isNotBlank() && repository.isHttps(displayBaseUrl) } ?: device.port).toString(),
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
        val candidates = repository.connectionCandidates(snapshot.manualHost, snapshot.manualPort, snapshot.discoveredDevice)
        require(candidates.isNotEmpty()) { "服务器地址不能为空" }
        val result = firstSuccessful(candidates) { baseUrl ->
            repository.requestPairing(
                baseUrl = baseUrl,
                pairCode = pairCode,
                clientId = snapshot.clientId,
                clientName = snapshot.clientName,
            )
        }
        val baseUrl = result.baseUrl
        val response = result.value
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
                breadcrumbs = rootBreadcrumbs(),
                selectedFileKeys = emptySet(),
                thumbnailPreviews = emptyMap(),
                message = "",
                error = null,
            )
        }
        restartServerEvents()
        loadFiles(server, null, "/")
    }

    fun removeServer(serverId: String) = launchAction {
        val servers = repository.removeServer(serverId)
        val selected = servers.firstOrNull()
        _state.update {
            it.copy(
                servers = servers,
                selectedServerId = selected?.serverId,
                files = emptyList(),
                breadcrumbs = rootBreadcrumbs(),
                selectedFileKeys = emptySet(),
                previewableFileKeys = emptySet(),
                thumbnailPreviews = emptyMap(),
                message = "已移除服务器",
                error = null,
            )
        }
        if (selected != null) {
            restartServerEvents()
            loadFilesNow(selected, null, "/", showEmptyMessage = true)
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

    fun openFolder(item: FileItem) {
        if (!item.isFolder) return
        val server = _state.value.selectedServer ?: return
        _state.update {
            it.copy(
                breadcrumbs = it.breadcrumbs + Breadcrumb(
                    label = item.name,
                    rootId = item.rootId,
                    path = item.path,
                    permission = item.permission.ifBlank { it.breadcrumbs.lastOrNull()?.permission.orEmpty() },
                ),
                selectedFileKeys = emptySet(),
                message = "",
                error = null,
            )
        }
        loadFiles(server, item.rootId, item.path)
    }

    fun goBack() {
        val snapshot = _state.value
        if (snapshot.breadcrumbs.size <= 1) return
        val server = snapshot.selectedServer ?: return
        val nextBreadcrumbs = snapshot.breadcrumbs.dropLast(1)
        val target = nextBreadcrumbs.last()
        _state.update { it.copy(breadcrumbs = nextBreadcrumbs, selectedFileKeys = emptySet(), message = "", error = null) }
        loadFiles(server, target.rootId, target.path)
    }

    fun goToBreadcrumb(index: Int) {
        val snapshot = _state.value
        if (index !in snapshot.breadcrumbs.indices) return
        val server = snapshot.selectedServer ?: return
        val nextBreadcrumbs = snapshot.breadcrumbs.take(index + 1)
        val target = nextBreadcrumbs.last()
        _state.update { it.copy(breadcrumbs = nextBreadcrumbs, selectedFileKeys = emptySet(), message = "", error = null) }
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
        val response = repository.renameFile(server, item, newName)
        loadFilesNow(server, current.rootId, current.path, showEmptyMessage = false)
        _state.update {
            it.copy(
                selectedFileKeys = emptySet(),
                message = response.message.ifBlank { "已重命名为 ${newName.trim()}" },
                error = null,
            )
        }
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
                message = "已另存 ZIP：${downloaded.fileName}",
                error = null,
            )
        }
    }

    fun retryDownload(taskId: String) {
        _state.update { state ->
            state.copy(
                downloadQueue = state.downloadQueue.map { task ->
                    if (task.id == taskId && task.status == DownloadTaskStatus.Failed) {
                        task.copy(
                            status = DownloadTaskStatus.Queued,
                            completedItems = 0,
                            message = "等待重试",
                            localPath = null,
                            contentUri = null,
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

    fun clearDownloadHistory() {
        _state.update { it.copy(downloadHistory = emptyList()) }
    }

    fun previewFile(item: FileItem) = launchAction(showLoading = false) {
        val server = _state.value.selectedServer ?: error("请先选择服务器")
        val preview = repository.preview(server, item)
        _state.update {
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
        _state.update { it.copy(message = "", error = null) }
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
                    completedItems = 0,
                    attempts = it.attempts + 1,
                    message = if (task.kind == DownloadTaskKind.Zip) "正在打包 ZIP" else "正在准备下载",
                    localPath = null,
                    contentUri = null,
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
            updateDownloadTask(task.id) {
                it.copy(completedItems = index, message = "正在下载 ${item.name}")
            }
            val downloaded = repository.download(server, item)
            lastDownloaded = downloaded
            updateDownloadTask(task.id) {
                it.copy(
                    completedItems = index + 1,
                    localPath = downloaded.localPath,
                    contentUri = downloaded.contentUri,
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
        val downloaded = repository.downloadZip(server, task.items)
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
                        localPath = downloaded.localPath,
                        contentUri = downloaded.contentUri,
                    )
                } else {
                    current
                }
            }
            state.copy(
                downloadQueue = finished,
                downloadHistory = (listOf(downloaded.toHistoryItem(summary)) + state.downloadHistory).take(MaxDownloadHistory),
                lastDownloadedPath = downloaded.localPath,
                lastDownloadedUri = downloaded.contentUri,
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

    private fun loadFiles(server: PairedServer, rootId: String?, path: String) = launchAction {
        loadFilesNow(server, rootId, path, showEmptyMessage = true)
    }

    private suspend fun refreshPairingStatusNow(showMessages: Boolean) {
        val snapshot = _state.value
        val baseUrl = snapshot.pendingBaseUrl ?: error("没有待确认的配对请求")
        val requestId = snapshot.pendingRequestId ?: error("没有待确认的配对请求")
        val status = repository.pairStatus(baseUrl, requestId)

        if (status.status == "approved") {
            val approvedServer = status.server ?: error("服务器信息为空")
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
                    selectedFileKeys = emptySet(),
                    thumbnailPreviews = emptyMap(),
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
            loadFilesNow(selected, null, "/", showEmptyMessage = true)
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
    ) {
        val snapshot = _state.value
        val files = repository.listFiles(server, rootId, path, snapshot.sortKey, snapshot.sortDirection)
        val singleRoot = files.singleOrNull()
        if (rootId == null && path == "/" && singleRoot?.isSharedRootShortcut() == true) {
            val rootFiles = repository.listFiles(
                server = server,
                rootId = singleRoot.rootId,
                path = singleRoot.path,
                sortKey = snapshot.sortKey,
                direction = snapshot.sortDirection,
            )
            applyFileList(
                server = server,
                files = rootFiles,
                breadcrumbs = rootBreadcrumbs() + Breadcrumb(
                    singleRoot.name,
                    singleRoot.rootId,
                    singleRoot.path,
                    singleRoot.permission,
                ),
                showEmptyMessage = showEmptyMessage,
            )
            return
        }

        applyFileList(
            server = server,
            files = files,
            breadcrumbs = if (rootId == null && path == "/") rootBreadcrumbs() else null,
            showEmptyMessage = showEmptyMessage,
        )
    }

    private fun applyFileList(
        server: PairedServer,
        files: List<FileItem>,
        breadcrumbs: List<Breadcrumb>?,
        showEmptyMessage: Boolean,
    ) {
        val fileKeys = files.map { it.fileKey() }.toSet()
        val previewableKeys = files.filter { repository.canPreview(it) }.map { it.fileKey() }.toSet()
        _state.update { current ->
            current.copy(
                files = files,
                breadcrumbs = breadcrumbs ?: current.breadcrumbs,
                selectedFileKeys = current.selectedFileKeys.intersect(fileKeys),
                previewableFileKeys = previewableKeys,
                thumbnailPreviews = current.thumbnailPreviews.filterKeys { key -> fileKeys.contains(key) },
                message = if (showEmptyMessage) {
                    if (files.isEmpty()) "当前文件夹为空" else ""
                } else {
                    current.message
                },
                error = null,
            )
        }
        loadThumbnails(server, files)
    }

    private fun loadThumbnails(server: PairedServer, files: List<FileItem>) {
        thumbnailJob?.cancel()
        val generation = ++thumbnailGeneration
        val candidates = files
            .filter { repository.canAutoThumbnail(server, it) }
            .take(MaxAutoPreviewCount)
        if (candidates.isEmpty()) return

        thumbnailJob = actionScope.launch {
            candidates.forEach { item ->
                val key = item.fileKey()
                if (_state.value.thumbnailPreviews.containsKey(key)) return@forEach
                val thumbnail = repository.thumbnail(server, item) ?: return@forEach
                if (generation != thumbnailGeneration) return@launch
                _state.update { state ->
                    state.copy(thumbnailPreviews = state.thumbnailPreviews + (key to thumbnail))
                }
            }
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
                    selectedFileKeys = emptySet(),
                    previewableFileKeys = emptySet(),
                    thumbnailPreviews = emptyMap(),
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
                loadFilesNow(server, rootId = null, path = "/", showEmptyMessage = false)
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
        thumbnailJob?.cancel()
        _state.update { state ->
            state.copy(
                servers = servers,
                selectedServerId = servers.firstOrNull()?.serverId,
                files = emptyList(),
                breadcrumbs = rootBreadcrumbs(),
                preview = null,
                previewableFileKeys = emptySet(),
                thumbnailPreviews = emptyMap(),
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

    private suspend fun <T> firstSuccessful(
        candidates: List<String>,
        block: suspend (String) -> T,
    ): ConnectionResult<T> {
        var lastError: Throwable? = null
        candidates.forEach { baseUrl ->
            try {
                return ConnectionResult(baseUrl, block(baseUrl))
            } catch (e: CancellationException) {
                throw e
            } catch (e: LanApiException) {
                // 服务端已经响应；切换协议重试可能重复写操作，也会掩盖真实接口错误。
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }

        val tried = candidates.joinToString("、")
        val message = lastError?.message ?: "连接失败"
        throw IllegalStateException("无法连接服务器（已尝试：$tried）：$message")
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
        )
    }

    private companion object {
        const val PairingPollMs = 30000L
        const val EventReconnectMs = 2500L
        const val MaxAutoPreviewCount = 32
        const val MaxDownloadHistory = 30
    }

    private data class ConnectionResult<T>(
        val baseUrl: String,
        val value: T,
    )
}
