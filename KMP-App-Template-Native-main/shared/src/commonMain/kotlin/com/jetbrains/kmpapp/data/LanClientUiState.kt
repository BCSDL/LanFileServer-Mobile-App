package com.jetbrains.kmpapp.data

data class LanClientUiState(
    val updates: UpdateSettings = UpdateSettings(),
    val updateMessage: String = "",
    val checkingUpdates: Boolean = false,
    val clientId: String = "",
    val clientName: String = "",
    val manualHost: String = "",
    val manualPort: String = "",
    val pairCode: String = "",
    val scannedTicket: PairingPayload? = null,
    val discoveredDevice: DeviceInfo? = null,
    val servers: List<PairedServer> = emptyList(),
    val selectedServerId: String? = null,
    val files: List<FileItem> = emptyList(),
    val pageSize: Int = 0,
    val filePage: Int = 1,
    val pageCount: Int = 1,
    val totalFiles: Int = 0,
    val breadcrumbs: List<Breadcrumb> = listOf(Breadcrumb("共享目录", null, "/")),
    val pendingBaseUrl: String? = null,
    val pendingRequestId: String? = null,
    val pendingStatus: String? = null,
    val isLoading: Boolean = false,
    val isSyncing: Boolean = false,
    val retryUploadCount: Int = 0,
    val themeMode: ThemeMode = ThemeMode.System,
    val sortKey: FileSortKey = FileSortKey.Name,
    val sortDirection: SortDirection = SortDirection.Asc,
    val message: String = "",
    val error: String? = null,
    val preview: PreviewContent? = null,
    val previewableFileKeys: Set<String> = emptySet(),
    val selectedFileKeys: Set<String> = emptySet(),
    val downloadQueue: List<DownloadTask> = emptyList(),
    val downloadHistory: List<DownloadHistoryItem> = emptyList(),
    val lastDownloadedPath: String? = null,
    val lastDownloadedUri: String? = null,
    val lastDownloadedRevision: String? = null,
) {
    val selectedServer: PairedServer?
        get() = servers.firstOrNull { it.serverId == selectedServerId }

    internal fun ownsSession(server: PairedServer): Boolean =
        servers.any { it.serverId == server.serverId && it.token == server.token }

    internal fun sameListing(other: LanClientUiState): Boolean =
        selectedServer == other.selectedServer && breadcrumbs == other.breadcrumbs &&
            filePage == other.filePage && pageSize == other.pageSize &&
            sortKey == other.sortKey && sortDirection == other.sortDirection

    /** 后台任务只能使原配对失效，不能清空其他服务器的页面或队列。 */
    fun withoutSession(server: PairedServer, message: String): LanClientUiState {
        if (!ownsSession(server)) return this
        val remaining = servers.filterNot { it.serverId == server.serverId }
        val next = copy(servers = remaining, downloadQueue = downloadQueue.map {
            if (it.serverId == server.serverId && it.status in setOf(DownloadTaskStatus.Running, DownloadTaskStatus.Queued))
                it.copy(status = DownloadTaskStatus.Failed, message = message)
            else it
        })
        if (selectedServerId != server.serverId) return next
        return next.enteringFolder(listOf(Breadcrumb("共享目录", null, "/"))).copy(
            selectedServerId = remaining.firstOrNull()?.serverId, error = message,
            retryUploadCount = 0, isLoading = false, isSyncing = false,
        )
    }

    val canBrowse: Boolean
        get() = selectedServer != null

    val canGoBack: Boolean get() = canBrowse && breadcrumbs.size > 1
    val hasPreviousPage: Boolean get() = pageSize > 0 && filePage > 1
    val hasNextPage: Boolean get() = pageSize > 0 && filePage < pageCount

    /** 目录切换或翻页后，旧的勾选和预览不得应用于新一页。 */
    fun enteringFolder(trail: List<Breadcrumb>, page: Int = 1): LanClientUiState = copy(
        breadcrumbs = trail,
        filePage = if (pageSize > 0) page else 1,
        pageCount = 1,
        totalFiles = 0,
        files = emptyList(),
        retryUploadCount = 0,
        selectedFileKeys = emptySet(),
        previewableFileKeys = emptySet(),
        preview = null,
        message = "",
        error = null,
    )

    fun parentFolder(index: Int): LanClientUiState {
        if (index !in 0 until breadcrumbs.lastIndex) return this
        return enteringFolder(breadcrumbs.take(index + 1), breadcrumbs[index + 1].parentPage)
    }

    val canWrite: Boolean
        get() = selectedServer?.permission?.lowercase() in setOf("readwrite", "admin")

    val currentRootId: String?
        get() = breadcrumbs.lastOrNull()?.rootId

    val canMutateCurrentFolder: Boolean
        get() {
            val rootPermission = breadcrumbs.lastOrNull()?.permission.orEmpty().lowercase()
            val rootAllowsWrite = rootPermission.isBlank() || rootPermission in setOf("readwrite", "admin")
            return canWrite && currentRootId != null && rootAllowsWrite
        }

    val canUpload: Boolean get() = canMutateCurrentFolder && breadcrumbs.last().rights.upload
    val canCreateFolder: Boolean get() = canUpload && breadcrumbs.last().rights.createFolder
    val canDeleteSelected: Boolean get() = canMutateCurrentFolder && selectedItems.isNotEmpty() &&
        selectedItems.all { it.path != "/" && it.rights.delete }
    val canDownloadZip: Boolean get() = canDownloadSelected && selectedItems.none { it.rights.requireApproval }
    val protectedView: Boolean get() = files.any { it.rights.protectScreen }
    val viewerLabel: String get() = files.firstOrNull { it.rights.protectScreen }?.rights?.watermark.orEmpty()
    val canDownloadSelected: Boolean get() = selectedItems.all { it.rights.download }

    val selectedItems: List<FileItem>
        get() = files.filter { selectedFileKeys.contains(it.fileKey()) }

    val selectedFiles: List<FileItem>
        get() = selectedItems.filterNot { it.isFolder }

    val selectedFolders: List<FileItem>
        get() = selectedItems.filter { it.isFolder }

    val activeDownloadCount: Int
        get() = downloadQueue.count { it.status == DownloadTaskStatus.Queued || it.status == DownloadTaskStatus.Running }

    val sortKeyLabel: String
        get() = when (sortKey) {
            FileSortKey.Name -> "文件名"
            FileSortKey.Modified -> "时间"
            FileSortKey.Size -> "大小"
            FileSortKey.Type -> "类型"
        }

    val sortDirectionLabel: String
        get() = when (sortDirection) {
            SortDirection.Asc -> "升序"
            SortDirection.Desc -> "降序"
        }
}

fun LanClientUiState.withoutLocalCopy(path: String, revision: String): LanClientUiState {
    require(path.isNotBlank() && revision.isNotBlank())
    val latest = lastDownloadedPath == path && lastDownloadedRevision == revision
    return copy(
        downloadQueue = downloadQueue.map {
            if (it.localPath == path && it.localRevision == revision) {
                it.copy(localPath = null, contentUri = null, localRevision = null, message = "本地副本已删除")
            } else it
        },
        downloadHistory = downloadHistory.filterNot { it.localPath == path && it.localRevision == revision },
        lastDownloadedPath = if (latest) null else lastDownloadedPath,
        lastDownloadedUri = if (latest) null else lastDownloadedUri,
        lastDownloadedRevision = if (latest) null else lastDownloadedRevision,
        message = "本地副本已删除",
    )
}
