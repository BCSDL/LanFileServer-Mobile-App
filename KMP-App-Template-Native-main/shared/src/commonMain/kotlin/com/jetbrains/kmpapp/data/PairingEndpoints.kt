package com.jetbrains.kmpapp.data

import io.ktor.http.Url
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 候选项只能是同端口的局域网 IPv4，不能通过二维码注入其他协议、端口或路径。 */
private fun String.isLanAddress(): Boolean {
    val parts = split('.').map {
        val n = it.toIntOrNull() ?: return false
        if (n !in 0..255 || it != n.toString()) return false
        n
    }
    if (parts.size != 4) return false
    return parts[0] == 10 || (parts[0] == 172 && parts[1] in 16..31) ||
        (parts[0] == 192 && parts[1] == 168) || (parts[0] == 100 && parts[1] in 64..127)
}

internal fun PairingPayload.pairingAddresses(): List<String> {
    val base = LanConnectionPolicy.secureBase(preferredBaseUrl())
    if (pairingHosts.isEmpty()) return listOf(base)
    val endpoint = Url(base)
    require(https?.enabled == true && https.mode == "selfsigned" &&
        serverId.isNotBlank() && LanCertificatePins.normalizeFingerprint(bestCertificateFingerprint()) != null &&
        base == "https://$host:${endpoint.port}" && https.baseUrl.trimEnd('/') == base &&
        pairingHosts.size <= 5 && pairingHosts.all { it.isLanAddress() }) { "配对码的候选地址或证书无效" }
    return (listOf(base) + pairingHosts.map { "https://$it:${endpoint.port}" }).distinct()
}

/** 同时探测二维码内的有限地址，仅发送匿名 GET；首个通过双重核验的地址胜出。 */
suspend fun LanFileServerApi.findPairingEndpoint(ticket: PairingPayload): String = coroutineScope {
    val addresses = ticket.pairingAddresses()
    val pin = requireNotNull(LanCertificatePins.normalizeFingerprint(ticket.bestCertificateFingerprint()))
    val results = Channel<String?>(addresses.size)
    val probes = addresses.map { base ->
        launch {
            val verified = try {
                withTimeoutOrNull(5000) {
                    val info = probeDevice(base, pin)
                    val serverPin = info.certificateFingerprint.orEmpty().ifBlank { info.https?.certificateFingerprint.orEmpty() }
                    info.deviceId == ticket.serverId && info.scheme == ticket.scheme &&
                        LanCertificatePins.normalizeFingerprint(serverPin) == pin
                } == true
            } catch (_: Exception) {
                // TLS 拒绝可能仅取消某个请求；父协程取消则立即结束整组探测。
                currentCoroutineContext().ensureActive()
                false
            }
            results.trySend(base.takeIf { verified })
        }
    }
    try {
        repeat(addresses.size) {
            results.receive()?.let { return@coroutineScope it }
        }
        error("没有地址通过服务器身份验证，请检查本地网络权限、连接和配对二维码")
    } finally {
        probes.forEach { it.cancel() }
        results.cancel()
    }
}
