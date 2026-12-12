package com.jetbrains.kmpapp.data

/**
 * 新旧服务端通用的移动端连接策略。
 *
 * 局域网配对码仍可使用六位数字；公网模式使用区分大小写的高熵字符串。
 * 公共 CA 证书不返回固定指纹，此时必须依赖系统证书链和域名校验，不能回退 HTTP。
 */
object LanConnectionPolicy {
    const val MaxPairCodeLength = 128

    /** 移除控制字符并限制长度，同时保留公网安全码的大小写和 URL 安全字符。 */
    fun sanitizePairCode(value: String): String {
        return value
            .filter { char -> char >= ' ' && char != '\u007f' }
            .take(MaxPairCodeLength)
    }

    /** 返回提交给服务端的配对码；首尾空白不属于配对码内容。 */
    fun normalizedPairCode(value: String): String = sanitizePairCode(value).trim()

    fun isValidPairCode(value: String): Boolean = normalizedPairCode(value).isNotEmpty()

    /** 普通 IP 默认使用 5443；显式 HTTPS 域名不带端口时使用标准 443。 */
    fun secureBase(value: String): String {
        val base = value.trim().trimEnd('/')
        require(base.startsWith("https://", ignoreCase = true) &&
            base.substringAfter("://").isNotBlank() && base.none { it.isWhitespace() || it == '\\' || it == '@' || it == '?' || it == '#' }) {
            "长期配对必须使用 HTTPS，请扫描新的设备配对码或输入 HTTPS 地址"
        }
        return base
    }
}
