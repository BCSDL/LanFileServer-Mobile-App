package com.jetbrains.kmpapp.data

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** 三端共用的配对码解析。证书信任与保存由各平台在用户确认后处理。 */
internal fun Json.decodePairingPayload(text: String): PairingPayload {
    val raw = text.trim().removePrefix("\uFEFF")
    require(!raw.startsWith("WIFI:", ignoreCase = true)) { "这是入网码，请扫描管理页的「设备配对二维码」" }
    require(!raw.startsWith("http://", true) && !raw.startsWith("https://", true)) {
        "这是网页链接，请扫描管理页的「设备配对二维码」"
    }
    val payload = try {
        decodeFromString<PairingPayload>(raw)
    } catch (_: SerializationException) {
        // 序列化异常可能包含原始二维码，不能直接展示。
        throw IllegalArgumentException("无法解析配对码，请在管理页重新生成并扫描")
    }
    require(payload.scheme == "lan-file-access") { "不是 LanFileServer 配对二维码" }
    require(payload.host.isNotBlank()) { "二维码缺少服务器地址" }
    require(payload.port in 1..65535) { "二维码端口无效" }
    require(LanConnectionPolicy.isValidPairCode(payload.pairCode)) { "二维码配对码无效" }
    return payload
}

/** 旧设备可能没有到期时间；服务端仍负责最终的过期和一次性校验。 */
fun PairingPayload.validateForScan(nowMillis: Long) {
    require(expiresAt == 0L || expiresAt > nowMillis) { "配对码已过期，请在管理页重新生成" }
    val pins = listOfNotNull(certificateFingerprint, https?.certificateFingerprint)
        .filter { it.isNotBlank() }.map { it.replace(":", "").replace(" ", "").lowercase() }.distinct()
    require(pins.size <= 1) { "二维码中的证书指纹不一致，请重新生成" }
    require(https?.mode != "selfsigned" || pins.isNotEmpty()) { "自签名配对码缺少证书指纹" }
}
