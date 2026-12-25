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
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

object AndroidLanContext {
    lateinit var appContext: Context
}

actual class KeyValueStore actual constructor() {
    private val pairings by lazy { PairingVault(AndroidLanContext.appContext) }
    private val preferences by lazy {
        AndroidLanContext.appContext.getSharedPreferences("lan_file_server_client", Context.MODE_PRIVATE)
    }

    actual fun getString(key: String): String? {
        if (key == PairingVault.KEY) return pairings.read()
        return preferences.getString(key, null)
    }

    actual fun putString(key: String, value: String) {
        if (key == PairingVault.KEY) return pairings.write(value)
        preferences.edit().putString(key, value).apply()
    }

    actual fun remove(key: String) {
        if (key == PairingVault.KEY) return pairings.write("{\"servers\":[]}")
        preferences.edit().remove(key).apply()
    }
}

internal actual fun transferSha256(read: ((ByteArray, Int) -> Unit) -> Unit): String {
    val hash = MessageDigest.getInstance("SHA-256")
    read { bytes, count -> hash.update(bytes, 0, count) }
    return hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

actual class FileDownloadStore actual constructor() {
    internal actual suspend fun download(
        api: LanFileServerApi, server: PairedServer, items: List<FileItem>, fileName: String, zip: Boolean, directory: String?,
    ): DownloadedFile = withContext(Dispatchers.IO) {
        require(directory == null)
        val bytes = if (zip) api.downloadZip(server, items) else api.download(server, items.single())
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
            localPath = "${Environment.DIRECTORY_DOWNLOADS}/LanFileServer/$fileName",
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

/** 缓存隔离的连接池；每个池只接受绑定的 HTTPS 源站及其固定叶证书。 */
actual fun lanTransports(json: Json): (String, String?) -> HttpClient {
    val cache = mutableMapOf<Pair<String, String?>, HttpClient>()
    return { base, pin ->
        val endpoint = okhttp3.HttpUrl.Companion.run { LanConnectionPolicy.secureBase(base).toHttpUrl() }
        val origin = endpoint.newBuilder().encodedPath("/").build().toString()
        val key = origin to pin?.takeIf { it.isNotEmpty() }
        synchronized(cache) {
            cache.getOrPut(key) { HttpClient(OkHttp) {
                followRedirects = false
                engine { preconfigured = secureLanClient(origin, key.second) }
                install(ContentNegotiation) { json(json, contentType = ContentType.Any) }
                install(HttpTimeout) {
                    connectTimeoutMillis = 3500
                    requestTimeoutMillis = 15000
                    socketTimeoutMillis = 15000
                }
            } }
        }
    }
}

/** 共享 API、后台传输与媒体预览使用同一套 TLS 校验；公共 CA 使用系统验证。 */
fun secureLanClient(base: String, fingerprint: String?): okhttp3.OkHttpClient {
    val endpoint = okhttp3.HttpUrl.Companion.run { LanConnectionPolicy.secureBase(base).toHttpUrl() }
    val builder = okhttp3.OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .addInterceptor { chain ->
            val url = chain.request().url
            require(url.isHttps && url.host == endpoint.host && url.port == endpoint.port) { "拒绝跨源发送配对凭据" }
            chain.proceed(chain.request())
        }
    if (!fingerprint.isNullOrBlank()) {
        val pin = requireNotNull(LanCertificatePins.normalizeFingerprint(fingerprint))
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw java.security.cert.CertificateException()
            }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val leaf = chain.firstOrNull() ?: throw java.security.cert.CertificateException()
                leaf.checkValidity()
                if (leaf.sha256Fingerprint() != pin) throw java.security.cert.CertificateException("配对证书不匹配")
            }
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
        builder.sslSocketFactory(tls.socketFactory, trust).hostnameVerifier { host, _ -> host == endpoint.host }
    }
    return builder.build()
}

internal fun X509Certificate.sha256Fingerprint(): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(encoded)
    return digest.joinToString("") { byte -> "%02x".format(byte) }
}

private fun String.toSafeFileName(): String {
    val cleaned = trim().ifBlank { "download.bin" }
    return cleaned.map { char ->
        if (char in arrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')) '-' else char
    }.joinToString("")
}
