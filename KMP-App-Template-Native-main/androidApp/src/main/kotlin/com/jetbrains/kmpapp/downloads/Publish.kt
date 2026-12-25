package com.jetbrains.kmpapp.downloads

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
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
                return DownloadedFile(output.name, output.absolutePath, output.length(), Uri.fromFile(output).toString())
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
        return DownloadedFile(name, if (destination == null) "${Environment.DIRECTORY_DOWNLOADS}/LanFileServer/$name" else name,
            source.length(), uri.toString())
    } catch (e: Exception) {
        runCatching {
            if (task.tree) DocumentsContract.deleteDocument(resolver, uri)
            else if (destination == null) resolver.delete(uri, null, null)
        }
        throw e
    }
}
