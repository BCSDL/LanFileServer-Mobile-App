package com.jetbrains.kmpapp.data

import io.ktor.http.Url
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** 配对握手按 HTTPS 主机和端口隔离；Android 已配对请求直接使用其保存的指纹。 */
object LanCertificatePins {
    private val pins = MutableStateFlow<Map<Pair<String, Int>, String>>(emptyMap())
    private fun key(base: String) = Url(LanConnectionPolicy.secureBase(base)).let { it.host.lowercase() to it.port }
    fun expected(base: String): String? = pins.value[key(base)]
    fun expected(host: String, port: Int): String? = pins.value[host.lowercase() to port]
    fun synchronize(base: String, fingerprint: String?) {
        val endpoint = key(base)
        val pin = fingerprint?.takeIf { it.isNotBlank() }?.let {
            requireNotNull(normalizeFingerprint(it)) { "配对证书指纹格式错误" }
        }
        pins.update { if (pin == null) it - endpoint else it + (endpoint to pin) }
    }
    fun remember(server: PairedServer) = synchronize(server.baseUrl(), server.certificateFingerprint)

    /** 将服务端返回的指纹统一成无冒号、无空格的小写十六进制格式。 */
    fun normalizeFingerprint(fingerprint: String): String? {
        val normalized = fingerprint
            .trim()
            .lowercase()
            .replace(":", "")
            .replace(" ", "")
        return normalized.takeIf { it.length == 64 && it.all { char -> char in '0'..'9' || char in 'a'..'f' } }
    }
}
