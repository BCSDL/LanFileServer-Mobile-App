package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json

expect class KeyValueStore() {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

expect class FileDownloadStore() {
    internal suspend fun download(
        api: LanFileServerApi, server: PairedServer, items: List<FileItem>, fileName: String, zip: Boolean, directory: String?,
    ): DownloadedFile
}

internal expect fun transferSha256(read: ((ByteArray, Int) -> Unit) -> Unit): String

expect fun defaultClientName(): String

expect fun lanTransports(json: Json): (String, String?) -> HttpClient
