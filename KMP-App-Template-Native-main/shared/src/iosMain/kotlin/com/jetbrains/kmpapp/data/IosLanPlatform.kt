package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.serialization.kotlinx.json.json
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.UnsafeNumber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import platform.Foundation.NSFileManager
import platform.Foundation.NSLock
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLSessionAuthChallengeCancelAuthenticationChallenge
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionAuthChallengeUseCredential
import platform.Foundation.credentialForTrust
import platform.Foundation.serverTrust
import platform.UIKit.UIDevice
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFRelease
import platform.Security.SecCertificateCopyData
import platform.Security.SecTrustGetCertificateAtIndex
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.ensureActive
import platform.CoreCrypto.CC_SHA256_CTX
import platform.CoreCrypto.CC_SHA256_Init
import platform.CoreCrypto.CC_SHA256_Update
import platform.CoreCrypto.CC_SHA256_Final
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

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

@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class, ExperimentalUnsignedTypes::class)
internal actual fun transferSha256(read: ((ByteArray, Int) -> Unit) -> Unit): String = memScoped {
    val context = alloc<CC_SHA256_CTX>()
    check(CC_SHA256_Init(context.ptr) == 1)
    read { block, n ->
        block.usePinned { check(CC_SHA256_Update(context.ptr, it.addressOf(0), n.convert()) == 1) }
    }
    val result = UByteArray(CC_SHA256_DIGEST_LENGTH)
    result.usePinned { check(CC_SHA256_Final(it.addressOf(0), context.ptr) == 1) }
    result.joinToString("") { it.toString(16).padStart(2, '0') }
}

@OptIn(ExperimentalForeignApi::class)
actual class FileDownloadStore actual constructor() {
    internal actual suspend fun download(
        api: LanFileServerApi, server: PairedServer, items: List<FileItem>, fileName: String, zip: Boolean, directory: String?,
    ): DownloadedFile = withContext(Dispatchers.Default) {
        val destination = directory ?: documentsDirectory()
        val stage = NSTemporaryDirectory().trimEnd('/') + "/lfs-" + NSUUID().UUIDString + ".part"
        val manager = NSFileManager.defaultManager
        try {
            val size = api.downloadTo(server, items, zip, stage)
            ensureActive()
            val target = uniquePath(destination, fileName.toSafeFileName())
            check(manager.moveItemAtPath(stage, target, error = null)) { "无法保存下载文件，请检查可用空间" }
            DownloadedFile(fileName = target.substringAfterLast('/'), localPath = target, size = size)
        } finally {
            manager.removeItemAtPath(stage, error = null)
        }
    }

    private fun documentsDirectory(): String {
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

        return directory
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

actual fun lanTransports(json: Json): (String, String?) -> HttpClient {
    // 每个地址和预期指纹独立建会话，避免复用另一个配对或系统证书的 TLS 连接。
    val clients = mutableMapOf<Triple<String, Int, String?>, HttpClient>()
    val lock = NSLock()
    return { base, fingerprint ->
        val endpoint = Url(LanConnectionPolicy.secureBase(base))
        val pin = fingerprint?.takeIf { it.isNotBlank() }?.let {
            requireNotNull(LanCertificatePins.normalizeFingerprint(it)) { "配对证书指纹格式错误" }
        }
        val key = Triple(endpoint.host.lowercase(), endpoint.port, pin)
        lock.lock()
        try {
            clients.getOrPut(key) { lanClient(json, key.first, key.second, pin) }
        } finally {
            lock.unlock()
        }
    }
}

private fun lanClient(json: Json, expectedHost: String, expectedPort: Int, expectedFingerprint: String?): HttpClient =
    HttpClient(Darwin) {
        followRedirects = false
        engine {
            handleChallenge { _, _, challenge, completionHandler ->
                if (expectedFingerprint == null) {
                    completionHandler(NSURLSessionAuthChallengePerformDefaultHandling, null)
                    return@handleChallenge
                }

                // 自签名证书必须与扫码记录一致，首次连接不一定有 proposedCredential。
                val trust = challenge.protectionSpace.serverTrust
                if (challenge.protectionSpace.host.lowercase() == expectedHost &&
                    challenge.protectionSpace.port.toInt() == expectedPort &&
                    trust != null && challenge.leafCertificateSha256() == expectedFingerprint) {
                    completionHandler(NSURLSessionAuthChallengeUseCredential, NSURLCredential.credentialForTrust(trust))
                } else {
                    completionHandler(NSURLSessionAuthChallengeCancelAuthenticationChallenge, null)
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

@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class, ExperimentalUnsignedTypes::class)
private fun platform.Foundation.NSURLAuthenticationChallenge.leafCertificateSha256(): String? {
    if (protectionSpace.authenticationMethod != NSURLAuthenticationMethodServerTrust) return null
    val trust = protectionSpace.serverTrust ?: return null
    val certificate = SecTrustGetCertificateAtIndex(trust, 0) ?: return null
    val data = SecCertificateCopyData(certificate) ?: return null

    return try {
        val length = CFDataGetLength(data)
        val bytes = CFDataGetBytePtr(data) ?: return null
        if (length <= 0) return null

        val digest = UByteArray(CC_SHA256_DIGEST_LENGTH)
        digest.usePinned { pinned ->
            CC_SHA256(bytes, length.convert(), pinned.addressOf(0))
        }
        digest.joinToString("") { byte -> byte.toString(16).padStart(2, '0') }
    } finally {
        CFRelease(data)
    }
}

private fun String.toSafeFileName(): String {
    val cleaned = trim().ifBlank { "download.bin" }
    return cleaned.map { char ->
        if (char in arrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')) '-' else char
    }.joinToString("")
}
