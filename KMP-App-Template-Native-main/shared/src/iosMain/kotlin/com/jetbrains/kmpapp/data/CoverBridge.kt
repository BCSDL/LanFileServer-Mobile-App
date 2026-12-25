package com.jetbrains.kmpapp.data

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create

/** 一次复制压缩图片，避免 Swift 逐字节访问或在主线程进行 Base64 编解码。 */
class CoverBridge {
    fun data(preview: PreviewContent): NSData? {
        val bytes = preview.coverBytes ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_COVER_INPUT) return null
        return bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.convert()) }
    }
}
