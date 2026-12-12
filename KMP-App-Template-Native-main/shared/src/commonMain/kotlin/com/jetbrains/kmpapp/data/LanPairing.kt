package com.jetbrains.kmpapp.data

import kotlinx.serialization.json.Json

/** 三端共用的配对码解析。证书信任与保存由各平台在用户确认后处理。 */
internal fun Json.decodePairingPayload(text: String): PairingPayload {
    val payload = decodeFromString<PairingPayload>(text.trim())
    require(payload.scheme == "lan-file-access") { "不是 LanFileServer 配对二维码" }
    require(payload.host.isNotBlank()) { "二维码缺少服务器地址" }
    require(payload.port in 1..65535) { "二维码端口无效" }
    require(LanConnectionPolicy.isValidPairCode(payload.pairCode)) { "二维码配对码无效" }
    return payload
}
