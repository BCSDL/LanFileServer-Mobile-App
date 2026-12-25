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

fun FileItem.fileKey(): String = listOf(rootId, path, name, type, etag).joinToString("|")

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
    val parentPage: Int = 1,
)

/** 服务端先排序再分页。关闭分页时用同一结构封装原有的完整列表。 */
@Serializable
data class FilePage(
    val items: List<FileItem>,
    val total: Int,
    val page: Int = 1,
    val pageSize: Int = 0,
    val totalPages: Int = 1,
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
    val etag: String = "",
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
    val etag: String = "",
)

@Serializable
data class FileMutationResult(
    val rootId: String,
    val path: String,
    val status: String,
    val message: String = "",
)

@Serializable
data class FileMutationResponse(
    val message: String = "",
    val count: Int = 0,
    val deletedCount: Int = 0,
    val missingCount: Int = 0,
    val results: List<FileMutationResult> = emptyList(),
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
