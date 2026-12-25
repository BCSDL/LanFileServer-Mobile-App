@file:JvmName("AndroidManualPairingKt")

package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Request
import org.bouncycastle.crypto.agreement.srp.SRP6Client
import org.bouncycastle.crypto.agreement.srp.SRP6StandardGroups
import org.bouncycastle.crypto.digests.SHA256Digest
import java.math.BigInteger
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal actual fun manualSrp(): ManualSrp = AndroidSrp()

internal class AndroidSrp : ManualSrp {
    private val client = SRP6Client()
    private val group = SRP6StandardGroups.rfc5054_3072

    override fun start(identity: String, code: String, salt: String): String {
        client.init(group, SHA256Digest(), SecureRandom())
        return client.generateClientCredentials(salt.hexToByteArray(), identity.encodeToByteArray(),
            code.encodeToByteArray()).toString(16).padStart(768, '0')
    }

    override fun answer(serverKey: String): String {
        val b = BigInteger(serverKey, 16)
        require(b.signum() > 0 && b < group.n)
        client.calculateSecret(b)
        return client.calculateClientEvidenceMessage().toString(16).padStart(64, '0')
    }

    override fun verify(serverProof: String): Boolean =
        client.verifyServerEvidenceMessage(BigInteger(serverProof, 16))
}

internal actual fun bootstrapClient(base: String, pin: String): HttpClient = lanTransports(Json)(base, pin)

internal actual suspend fun observeLeaf(base: String): String = withContext(Dispatchers.IO) {
    val observed = AtomicReference<String>()
    val probe = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val leaf = chain.firstOrNull() ?: throw CertificateException()
            leaf.checkValidity()
            observed.compareAndSet(null, leaf.sha256Fingerprint())
            throw CertificateException("Probe only")
        }
    }
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(probe), SecureRandom()) }
    val client = okhttp3.OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, probe)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(5, TimeUnit.SECONDS).build()
    try {
        client.newCall(Request.Builder().url("$base/api/device").head().build()).execute().close()
    } catch (_: java.io.IOException) {
        // The probe must reject the connection before sending application data.
    }
    checkNotNull(observed.get())
}
