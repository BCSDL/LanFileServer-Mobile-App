package com.jetbrains.kmpapp.data

import android.content.Context
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URLConnection
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import javax.net.ssl.TrustManagerFactory

object AndroidLanContext {
    lateinit var appContext: Context
}

actual class KeyValueStore actual constructor() {
    private val preferences by lazy {
        AndroidLanContext.appContext.getSharedPreferences("lan_file_server_client", Context.MODE_PRIVATE)
    }

    actual fun getString(key: String): String? {
        return preferences.getString(key, null)
    }

    actual fun putString(key: String, value: String) {
        preferences.edit().putString(key, value).apply()
    }

    actual fun remove(key: String) {
        preferences.edit().remove(key).apply()
    }
}

actual class FileDownloadStore actual constructor() {
    actual suspend fun saveDefault(fileName: String, bytes: ByteArray): DownloadedFile = withContext(Dispatchers.IO) {
        val safeName = fileName.toSafeFileName()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveWithMediaStore(safeName, bytes)
        } else {
            saveLegacyDownload(safeName, bytes)
        }
    }

    private fun saveWithMediaStore(fileName: String, bytes: ByteArray): DownloadedFile {
        val resolver = AndroidLanContext.appContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, URLConnection.guessContentTypeFromName(fileName) ?: "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/LanFileServer")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("无法创建下载文件")
        resolver.openOutputStream(uri)?.use { it.write(bytes) }
            ?: error("无法写入下载文件")
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return DownloadedFile(
            fileName = fileName,
            localPath = "Downloads/LanFileServer/$fileName",
            size = bytes.size.toLong(),
            contentUri = uri.toString(),
        )
    }

    private fun saveLegacyDownload(fileName: String, bytes: ByteArray): DownloadedFile {
        val directory = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LanFileServer")
        directory.mkdirs()
        val target = uniqueFile(directory, fileName)
        target.writeBytes(bytes)
        return DownloadedFile(
            fileName = target.name,
            localPath = target.absolutePath,
            size = target.length(),
            contentUri = Uri.fromFile(target).toString(),
        )
    }

    private fun uniqueFile(directory: File, fileName: String): File {
        val base = fileName.substringBeforeLast('.', fileName)
        val extension = fileName.substringAfterLast('.', "")
        var candidate = File(directory, fileName)
        var index = 1
        while (candidate.exists()) {
            val nextName = if (extension.isBlank()) {
                "$base-$index"
            } else {
                "$base-$index.$extension"
            }
            candidate = File(directory, nextName)
            index += 1
        }
        return candidate
    }
}

actual fun defaultClientName(): String {
    return listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { it.isNotBlank() }
        .joinToString(" ")
        .ifBlank { "Android Client" }
}

actual fun createLanHttpClient(json: Json): HttpClient {
    val defaultTrustManager = systemTrustManager()
    val pinnedTrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            defaultTrustManager.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val certificates = chain ?: emptyArray()
            try {
                defaultTrustManager.checkServerTrusted(chain, authType)
            } catch (systemFailure: Exception) {
                val hasPinnedCertificate = certificates.any { certificate ->
                    LanCertificatePins.containsFingerprint(certificate.sha256Fingerprint())
                }
                if (!hasPinnedCertificate) {
                    throw systemFailure
                }
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = defaultTrustManager.acceptedIssuers
    }

    val sslContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(pinnedTrustManager), SecureRandom())
    }
    val defaultHostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()

    return HttpClient(OkHttp) {
        engine {
            config {
                sslSocketFactory(sslContext.socketFactory, pinnedTrustManager)
                hostnameVerifier { host, session ->
                    val expected = LanCertificatePins.expectedForHost(host)
                    if (expected != null) {
                        session.peerCertificates.any { certificate ->
                            (certificate as? X509Certificate)?.sha256Fingerprint() == expected
                        }
                    } else {
                        defaultHostnameVerifier.verify(host, session)
                    }
                }
            }
        }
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

private fun systemTrustManager(): X509TrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(null as java.security.KeyStore?)
    }
    return factory.trustManagers.filterIsInstance<X509TrustManager>().single()
}

private fun X509Certificate.sha256Fingerprint(): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(encoded)
    return digest.joinToString("") { byte -> "%02x".format(byte) }
}

private fun String.toSafeFileName(): String {
    val cleaned = trim().ifBlank { "download.bin" }
    return cleaned.map { char ->
        if (char in arrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')) '-' else char
    }.joinToString("")
}
