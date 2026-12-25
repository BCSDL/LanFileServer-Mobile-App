package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 平台库完成 SRP-6a；共享层只负责握手顺序和状态隔离。 */
interface ManualSrp {
    fun start(identity: String, code: String, salt: String): String
    fun answer(serverKey: String): String
    fun verify(serverProof: String): Boolean
}

internal expect fun manualSrp(): ManualSrp
internal expect suspend fun observeLeaf(base: String): String
internal expect fun bootstrapClient(base: String, pin: String): HttpClient

@Serializable private data class Info(val salt: String)
@Serializable private data class Hello(val a: String)
@Serializable private data class Challenge(val id: String, val b: String)
@Serializable private data class Proof(val id: String, val m1: String)
@Serializable private data class Completion(val m2: String, val claim: String)
internal data class VerifiedPairing(val pin: String, val claim: String)

private suspend inline fun <reified T> HttpStatement.readSmall(): T = execute {
    require(it.status.isSuccess())
    val bytes = it.bodyAsChannel().readRemaining(2049L).readByteArray()
    require(bytes.size <= 2048)
    Json.decodeFromString<T>(bytes.decodeToString())
}

internal fun String.manualDigits(): String? =
    replace(" ", "").takeIf { it.length == 8 && it.all { c -> c in '0'..'9' } }

private fun String.hex(length: Int) = this.length == length && all { it in "0123456789ABCDEFabcdef" }

/** 首次探测仅取叶证书并中止 TLS。临时连接只传公开参数和证明，不携带短码、设备信息或令牌。 */
internal suspend fun verifyManualPairing(base: String, code: String): VerifiedPairing = withContext(Dispatchers.Default) {
    try {
        require(code.manualDigits() == code)
        val url = Url(LanConnectionPolicy.secureBase(base))
        require(url.encodedPath in listOf("", "/") && url.host.isNotEmpty())
        val pin = LanCertificatePins.expected(base) ?: requireNotNull(LanCertificatePins.normalizeFingerprint(observeLeaf(base)))
        val root = "$base/api/pair/manual"
        bootstrapClient(base, pin).use { client ->
            val info = client.prepareGet("$root/info").readSmall<Info>()
            require(info.salt.hex(64))
            val srp = manualSrp()
            val a = srp.start("LFS-3.1:$pin", code, info.salt)
            require(a.hex(768))
            val challenge = client.preparePost("$root/start") {
                contentType(ContentType.Application.Json)
                setBody(Hello(a))
            }.readSmall<Challenge>()
            require(challenge.b.hex(768) && challenge.id.length in 16..64)
            val m1 = srp.answer(challenge.b)
            require(m1.hex(64))
            val result = client.preparePost("$root/finish") {
                contentType(ContentType.Application.Json)
                setBody(Proof(challenge.id, m1))
            }.readSmall<Completion>()
            require(result.m2.hex(64) && srp.verify(result.m2) && result.claim.length in 32..96)
            VerifiedPairing(pin, result.claim)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        error("手动配对未通过。请核对 HTTPS 地址和 8 位码，或在 3.1 及以上管理页重新生成配对码。")
    }
}
