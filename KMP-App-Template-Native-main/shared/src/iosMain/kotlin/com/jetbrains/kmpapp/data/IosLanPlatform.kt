package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import platform.Foundation.NSFileManager
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.UIKit.UIDevice
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite

actual class KeyValueStore actual constructor() {
    private val defaults = NSUserDefaults.standardUserDefaults

    actual fun getString(key: String): String? {
        return defaults.stringForKey(key)
    }

    actual fun putString(key: String, value: String) {
        defaults.setObject(value, forKey = key)
    }

    actual fun remove(key: String) {
        defaults.removeObjectForKey(key)
    }
}

actual class FileDownloadStore actual constructor() {
    actual suspend fun saveDefault(fileName: String, bytes: ByteArray): DownloadedFile = withContext(Dispatchers.Default) {
        val safeName = fileName.toSafeFileName()
        val documents = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
            .firstOrNull() as? String
            ?: error("无法定位 Documents 目录")
        val directory = documents.trimEnd('/') + "/LanFileServer"
        NSFileManager.defaultManager.createDirectoryAtPath(
            path = directory,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )

        val target = uniquePath(directory, safeName)
        writeBytes(target, bytes)
        DownloadedFile(
            fileName = target.substringAfterLast('/'),
            localPath = target,
            size = bytes.size.toLong(),
        )
    }

    private fun uniquePath(directory: String, fileName: String): String {
        val base = fileName.substringBeforeLast('.', fileName)
        val extension = fileName.substringAfterLast('.', "")
        var candidate = "$directory/$fileName"
        var index = 1
        while (NSFileManager.defaultManager.fileExistsAtPath(candidate)) {
            val nextName = if (extension.isBlank()) {
                "$base-$index"
            } else {
                "$base-$index.$extension"
            }
            candidate = "$directory/$nextName"
            index += 1
        }
        return candidate
    }
}

actual fun defaultClientName(): String {
    return UIDevice.currentDevice.name.ifBlank { "iOS Client" }
}

actual fun createLanHttpClient(json: Json): HttpClient {
    return HttpClient(Darwin) {
        install(ContentNegotiation) {
            json(json, contentType = ContentType.Any)
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 3500
            requestTimeoutMillis = 15000
            socketTimeoutMillis = 15000
        }
    }
}

private fun writeBytes(path: String, bytes: ByteArray) {
    val handle = fopen(path, "wb") ?: error("无法写入下载文件")
    try {
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1u, bytes.size.toULong(), handle)
            }
        }
    } finally {
        fclose(handle)
    }
}

private fun String.toSafeFileName(): String {
    val cleaned = trim().ifBlank { "download.bin" }
    return cleaned.map { char ->
        if (char in arrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')) '-' else char
    }.joinToString("")
}
