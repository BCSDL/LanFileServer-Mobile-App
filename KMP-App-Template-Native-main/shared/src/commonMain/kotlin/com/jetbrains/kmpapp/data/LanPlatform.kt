package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json

expect class KeyValueStore() {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

expect class FileDownloadStore() {
    suspend fun saveDefault(fileName: String, bytes: ByteArray): DownloadedFile
}

expect fun defaultClientName(): String

expect fun lanTransports(json: Json): (String, String?) -> HttpClient
