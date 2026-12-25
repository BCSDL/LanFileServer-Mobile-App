package com.jetbrains.kmpapp.downloads

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import androidx.core.net.toUri
import com.jetbrains.kmpapp.data.DownloadedFile
import java.io.File
import java.io.OutputStream
import java.net.URLConnection

/** 只在传输完整后发布；失败时只能删除本次新建的目标，不能删除用户提供的 URI。 */
internal fun publish(context: Context, source: File, task: Transfer, check: () -> Unit): DownloadedFile {
    val name = task.name.map { if (it in "\\/:*?\"<>|" || it.isISOControl()) '-' else it }
        .joinToString("").trim().trim('.').ifBlank { "download.bin" }
    val mime = URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
    val resolver = context.contentResolver
    fun copy(output: OutputStream) {
        output.use {
            source.inputStream().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    check()
                    val length = input.read(buffer)
                    if (length < 0) break
                    output.write(buffer, 0, length)
                }
            }
        }
    }
    check()
    val destination = task.destination?.let(Uri::parse)
    val uri = when {
        destination != null && task.tree -> {
            val parent = DocumentsContract.buildDocumentUriUsingTree(destination, DocumentsContract.getTreeDocumentId(destination))
            DocumentsContract.createDocument(resolver, parent, mime, name) ?: error("无法在所选目录创建文件")
        }
        destination != null -> destination
        Build.VERSION.SDK_INT >= 29 -> {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/LanFileServer")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("无法创建下载文件")
        }
        else -> {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LanFileServer")
            dir.mkdirs()
            var output = File(dir, name)
            var index = 1
            while (!output.createNewFile()) output = File(dir, "${index++}-$name")
            try {
                copy(output.outputStream())
                val saved = Uri.fromFile(output)
                return DownloadedFile(output.name, output.absolutePath, output.length(), saved.toString(),
                    localRevision(context, saved))
            } catch (e: Exception) {
                output.delete()
                throw e
            }
        }
    }
    try {
        copy(resolver.openOutputStream(uri, "wt") ?: error("无法写入文件"))
        if (destination == null && Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            check(resolver.update(uri, values, null, null) == 1)
        }
        val savedName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: name
        val parent = when {
            destination == null -> "${Environment.DIRECTORY_DOWNLOADS}/LanFileServer/"
            task.tree -> DocumentsContract.getTreeDocumentId(destination)
                .removePrefix("raw:/storage/emulated/0/").removePrefix("primary:").trimEnd('/') + "/"
            else -> ""
        }
        return DownloadedFile(savedName, parent + savedName, source.length(), uri.toString(),
            localRevision(context, uri))
    } catch (e: Exception) {
        runCatching {
            if (task.tree) DocumentsContract.deleteDocument(resolver, uri)
            else if (destination == null) resolver.delete(uri, null, null)
        }
        throw e
    }
}

/** 只记录本地普通文件的标识。云盘和不提供稳定文件描述符的提供方由系统管理。 */
internal fun localRevision(context: Context, uri: Uri): String? = runCatching {
    if (uri.scheme == "file") {
        val file = File(checkNotNull(uri.path))
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LanFileServer")
        if (!file.isFile || file.canonicalFile.parentFile != folder.canonicalFile || file.canonicalFile != file.absoluteFile) return null
    } else if (uri.scheme != "content" || uri.authority !in setOf(
            "media", "com.android.externalstorage.documents", "com.android.providers.downloads.documents",
        )
    ) return null
    context.contentResolver.openFileDescriptor(uri, "r")?.use {
        val info = Os.fstat(it.fileDescriptor)
        if (!OsConstants.S_ISREG(info.st_mode)) return null
        val nanos = if (Build.VERSION.SDK_INT >= 27) ":${info.st_mtim.tv_nsec}:${info.st_ctim.tv_nsec}" else ""
        "${info.st_dev}:${info.st_ino}:${info.st_size}:${info.st_mtime}:${info.st_ctime}$nanos"
    }
}.getOrNull()

/** 不按文件名查找，不接受目录、上传任务或未知来源的 URI。 */
internal fun deletePublishedCopy(context: Context, task: Transfer): Boolean {
    val uri = task.output?.toUri() ?: return false
    if (task.upload || task.stage != Stage.Done || task.localRevision.isNullOrBlank() ||
        localRevision(context, uri) != task.localRevision
    ) return false
    val resolver = context.contentResolver
    return when {
        uri.scheme == "file" && task.destination == null && uri.path == task.localPath ->
            File(checkNotNull(uri.path)).delete()
        task.destination == null && uri.authority == "media" &&
            uri.pathSegments.let { it.size == 3 && it[1] == "downloads" && it[2].toLongOrNull() != null } ->
            resolver.delete(uri, null, null) == 1
        task.tree && task.destination != null && DocumentsContract.isTreeUri(uri) &&
            uri.authority == task.destination.toUri().authority &&
            DocumentsContract.getTreeDocumentId(uri) == DocumentsContract.getTreeDocumentId(task.destination.toUri()) &&
            DocumentsContract.getDocumentId(uri) != DocumentsContract.getTreeDocumentId(uri) ->
            DocumentsContract.deleteDocument(resolver, uri)
        !task.tree && task.destination == uri.toString() && DocumentsContract.isDocumentUri(context, uri) ->
            DocumentsContract.deleteDocument(resolver, uri)
        else -> false
    }
}
