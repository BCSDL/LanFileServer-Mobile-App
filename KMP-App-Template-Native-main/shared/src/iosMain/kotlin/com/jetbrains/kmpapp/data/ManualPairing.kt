package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.head
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import platform.Foundation.NSURLSessionAuthChallengeCancelAuthenticationChallenge

object ApplePairing {
    var factory: (() -> ManualSrp)? = null
}

internal actual fun manualSrp(): ManualSrp = checkNotNull(ApplePairing.factory).invoke()
internal actual fun bootstrapClient(base: String, pin: String): HttpClient = lanTransports(Json)(base, pin)

internal actual suspend fun observeLeaf(base: String): String {
    val url = Url(base)
    val observed = MutableStateFlow<String?>(null)
    HttpClient(Darwin) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 5000 }
        engine {
            handleChallenge { _, _, challenge, complete ->
                val space = challenge.protectionSpace
                if (space.host.equals(url.host, ignoreCase = true) && space.port.toInt() == url.port) {
                    observed.value = challenge.leafCertificateSha256()
                }
                complete(NSURLSessionAuthChallengeCancelAuthenticationChallenge, null)
            }
        }
    }.use { client ->
        try {
            client.head("$base/api/device")
        } catch (e: CancellationException) {
            if (observed.value == null) throw e
        } catch (_: Exception) {
            // Probe intentionally aborts before application data is sent.
        }
    }
    return checkNotNull(observed.value)
}
