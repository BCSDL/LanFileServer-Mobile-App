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
    val breadcrumbs: List<Breadcrumb> = listOf(Breadcrumb("共享目录", null, "/")),
    val pendingBaseUrl: String? = null,
    val pendingRequestId: String? = null,
    val pendingStatus: String? = null,
    val isLoading: Boolean = false,
    val isSyncing: Boolean = false,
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

    val canBrowse: Boolean
        get() = selectedServer != null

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
