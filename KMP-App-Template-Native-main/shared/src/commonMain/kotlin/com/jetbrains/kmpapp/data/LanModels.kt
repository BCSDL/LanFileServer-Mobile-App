package com.jetbrains.kmpapp.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** 不声明能力的旧版服务端仍按原有接口请求缩略图。 */
@Serializable
data class ServerCapabilities(
    val thumbnails: Boolean = true,
    val validatedRanges: Boolean = false,
)

@Serializable
data class DeviceInfo(
    val scheme: String = "",
    val version: Int = 1,
    val deviceId: String = "",
    val deviceName: String = "",
    val host: String = "",
    val port: Int = 5000,
    val discoveryPort: Int = 0,
    val http: NetworkEndpointInfo? = null,
    val https: NetworkEndpointInfo? = null,
    val preferredAppBaseUrl: String = "",
    val tempShareBaseUrl: String = "",
    val serverFingerprint: String = "",
    val certificateFingerprint: String? = null,
    val capabilities: ServerCapabilities = ServerCapabilities(),
)

@Serializable
data class PairingPayload(
    val scheme: String = "",
    val version: Int = 1,
    val serverId: String = "",
    val serverName: String = "",
    val host: String = "",
    val port: Int = 5000,
    val fingerprint: String = "",
    val http: NetworkEndpointInfo? = null,
    val https: NetworkEndpointInfo? = null,
    val preferredAppBaseUrl: String = "",
    val tempShareBaseUrl: String = "",
    val certificateFingerprint: String? = null,
    val pairCode: String = "",
    val expiresAt: Long = 0,
    val pairingHosts: List<String> = emptyList(),
)

@Serializable
data class NetworkEndpointInfo(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 0,
    val mode: String = "",
    val baseUrl: String = "",
    val certificateFingerprint: String? = null,
)

@Serializable
data class PairedServer(
    val serverId: String,
    val serverName: String,
    val host: String,
    val port: Int,
    val fingerprint: String = "",
    val baseUrl: String = "",
    val certificateFingerprint: String = "",
    val token: String,
    val tokenExpiresAt: String = "",
    val permission: String = "readonly",
)

@Serializable
data class FileRights(
    val preview: Boolean = true,
    val download: Boolean = true,
    val upload: Boolean = true,
    val createFolder: Boolean = true,
    val delete: Boolean = false,
    val renameFile: Boolean = false,
    val renameFolder: Boolean = false,
    val overwrite: Boolean = false,
    val requireApproval: Boolean = false,
    val protectScreen: Boolean = false,
    val watermark: String = "",
)

@Serializable
data class FileItem(
    val rootId: String = "",
    val name: String = "",
    val path: String = "/",
    val type: String = "file",
    val size: Long = 0,
    val modifiedTime: Long = 0,
    val etag: String = "",
    val permission: String = "",
    val rights: FileRights = FileRights(),
) {
    val isFolder: Boolean
        get() = type == "folder"

    val canRename: Boolean
        get() = path != "/" && if (isFolder) rights.renameFolder else rights.renameFile

    val canDelete: Boolean get() = path != "/" && rights.delete

    val lockedExtension: String
        get() = if (isFolder || '.' !in name) "" else "." + name.substringAfterLast('.')

    val editableName: String get() = name.removeSuffix(lockedExtension)

    fun renameTarget(input: String): String {
        val stem = input.trim()
        require(stem.isNotEmpty() && !stem.endsWith('.')) { "名称无效" }
        require(isFolder || lockedExtension.isNotEmpty() || '.' !in stem) { "不能为无扩展名的文件添加后缀" }
        return stem + lockedExtension
    }
}

fun FileItem.fileKey(): String = listOf(rootId, path, name, type).joinToString("|")

enum class FileSortKey(val apiValue: String) {
    Name("name"),
    Modified("modified"),
    Size("size"),
    Type("type"),
}

enum class SortDirection(val apiValue: String) {
    Asc("asc"),
    Desc("desc"),
}

@Serializable
data class PairRequestBody(
    val pairCode: String,
    val clientId: String,
    val clientName: String,
)

@Serializable
data class PairRequestResponse(
    val requestId: String = "",
    val status: String = "",
    val expiresAt: String = "",
)

@Serializable
data class PairStatusResponse(
    val requestId: String = "",
    val status: String = "",
    val permission: String = "readonly",
    val expiresAt: String = "",
    val clientTokenExpiresAt: String? = null,
    val token: String? = null,
    val server: ApprovedServerInfo? = null,
)

@Serializable
data class ApprovedServerInfo(
    val serverId: String = "",
    val serverName: String = "",
    val host: String = "",
    val port: Int = 5000,
    val fingerprint: String = "",
    val http: NetworkEndpointInfo? = null,
    val https: NetworkEndpointInfo? = null,
    val preferredAppBaseUrl: String = "",
    val certificateFingerprint: String? = null,
)

@Serializable
data class StoredServers(
    val servers: List<PairedServer> = emptyList(),
)

data class Breadcrumb(
    val label: String,
    val rootId: String?,
    val path: String,
    val permission: String = "",
    val rights: FileRights = FileRights(),
)

enum class PreviewKind {
    Image,
    Text,
    Pdf,
    Video,
    Audio,
    Office,
}

enum class ThemeMode {
    System,
    Light,
    Dark,
}

data class PreviewContent(
    val fileName: String,
    val kind: PreviewKind,
    val rootId: String = "",
    val path: String = "",
    val size: Long = 0,
    val text: String = "",
    val coverBytes: ByteArray? = null,
    val streamUrl: String = "",
    val bearerToken: String = "",
    val certificateFingerprint: String = "",
)

data class DownloadedFile(
    val fileName: String,
    val localPath: String,
    val size: Long,
    val contentUri: String? = null,
    val localRevision: String? = null,
)

@Serializable
data class FileSelection(
    val rootId: String = "",
    val path: String = "",
)

/** 从系统文件选择器复制到应用临时目录后准备流式上传的文件。 */
data class UploadFile(
    val name: String,
    val localPath: String,
    val size: Long,
    val contentType: String = "application/octet-stream",
)

@Serializable
data class FileRenameRequest(
    val rootId: String,
    val path: String,
    val newName: String,
)

@Serializable
data class FileMutationResponse(
    val message: String = "",
    val count: Int = 0,
    val deletedCount: Int = 0,
    val missingCount: Int = 0,
    val item: FileItem? = null,
)

@Serializable
data class BatchFileRequest(
    val items: List<FileSelection> = emptyList(),
)

enum class DownloadTaskStatus {
    Queued,
    Running,
    Succeeded,
    Failed,
}

enum class DownloadTaskKind {
    Files,
    Zip,
}

data class DownloadTask(
    val id: String,
    val serverId: String,
    val title: String,
    val items: List<FileItem>,
    val kind: DownloadTaskKind,
    val status: DownloadTaskStatus = DownloadTaskStatus.Queued,
    val completedItems: Int = 0,
    val totalItems: Int = items.size.coerceAtLeast(1),
    val attempts: Int = 0,
    val message: String = "",
    val localPath: String? = null,
    val contentUri: String? = null,
    val localRevision: String? = null,
) {
    val progress: Float
        get() = if (totalItems <= 0) 0f else completedItems.toFloat() / totalItems.toFloat()

    val canRetry: Boolean
        get() = status == DownloadTaskStatus.Failed
}

data class DownloadHistoryItem(
    val id: String,
    val title: String,
    val summary: String,
    val localPath: String? = null,
    val contentUri: String? = null,
    val size: Long = 0,
    val localRevision: String? = null,
)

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

@Serializable
data class ServerEvent(
    val id: Long = 0,
    val type: String = "",
    val createdAt: String = "",
    val data: Map<String, JsonElement> = emptyMap(),
)

@Serializable
data class TextPreviewResponse(
    val name: String = "",
    val size: Long = 0,
    val encoding: String = "",
    val text: String = "",
    val truncated: Boolean = false,
)

data class LanClientUiState(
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
