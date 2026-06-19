package com.jetbrains.kmpapp.data

/**
 * 运行期证书指纹缓存。
 *
 * 配对二维码和 `/api/device` 会返回服务端自签名证书的 SHA-256 指纹。
 * Android 端创建 HTTPS 连接时会读取这里的指纹，只信任和当前服务器地址匹配的证书。
 */
object LanCertificatePins {
    private val pinsByHost = mutableMapOf<String, String>()

    /**
     * 记住一个服务器地址对应的证书指纹。
     *
     * 指纹会被规范化为 64 位十六进制字符串；空值、格式不合法的值会被忽略。
     */
    fun remember(baseUrl: String, fingerprint: String) {
        val host = hostFromBaseUrl(baseUrl) ?: return
        val normalized = normalizeFingerprint(fingerprint) ?: return
        pinsByHost[host] = normalized
    }

    /** 记住已配对服务器的证书指纹，供后续 HTTPS 请求校验。 */
    fun remember(server: PairedServer) {
        remember(server.baseUrl(), server.certificateFingerprint)
    }

    /** 返回指定主机名当前保存的期望证书指纹。 */
    fun expectedForHost(host: String): String? {
        return pinsByHost[host.lowercase()]
    }

    /** 判断某个指纹是否已经被配对流程信任。 */
    fun containsFingerprint(fingerprint: String): Boolean {
        val normalized = normalizeFingerprint(fingerprint) ?: return false
        return pinsByHost.values.contains(normalized)
    }

    /** 将服务端返回的指纹统一成无冒号、无空格的小写十六进制格式。 */
    fun normalizeFingerprint(fingerprint: String): String? {
        val normalized = fingerprint
            .trim()
            .lowercase()
            .replace(":", "")
            .replace(" ", "")
        return normalized.takeIf { it.length == 64 && it.all { char -> char in '0'..'9' || char in 'a'..'f' } }
    }

    private fun hostFromBaseUrl(baseUrl: String): String? {
        val hostPort = baseUrl
            .trim()
            .substringAfter("://", "")
            .substringBefore("/")
            .takeIf { it.isNotBlank() }
            ?: return null
        return hostPort
            .removePrefix("[")
            .substringBefore("]")
            .substringBefore(":")
            .lowercase()
            .takeIf { it.isNotBlank() }
    }
}
