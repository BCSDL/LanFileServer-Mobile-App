package com.jetbrains.kmpapp.screens

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import com.jetbrains.kmpapp.data.PreviewContent
import com.jetbrains.kmpapp.data.secureLanClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.TimeUnit
import java.io.IOException
import javax.net.ssl.SSLException

/** 仅按文件流读取，清单中的外部地址不能继承配对凭据。监听器必须在 prepare 前注册。 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun createStreamPlayer(context: Context, preview: PreviewContent, preferSoftware: Boolean = false): ExoPlayer {
    val url = preview.streamUrl.toHttpUrl()
    require(url.isHttps && preview.bearerToken.isNotBlank())
    val origin = url.newBuilder().encodedPath("/").query(null).build().toString()
    val client = secureLanClient(origin, preview.certificateFingerprint).newBuilder()
        .readTimeout(15L, TimeUnit.SECONDS).build()
    val source = OkHttpDataSource.Factory(client)
        .setDefaultRequestProperties(mapOf("Authorization" to "Bearer ${preview.bearerToken}"))
    // ADTS 裸 AAC 没有 MP4 的时间索引，允许按平均码率近似定位。
    val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
    val factory = ProgressiveMediaSource.Factory(source, extractors)
    if (preview.kind == com.jetbrains.kmpapp.data.PreviewKind.Video) {
        // 大码率视频减少跨线程重新请求装载的次数；不提高首帧或拖动后的起播门槛。
        factory.setContinueLoadingCheckIntervalBytes(4 * 1024 * 1024)
    }
    val media = factory.createMediaSource(MediaItem.fromUri(preview.streamUrl))
    val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
    if (preferSoftware) {
        renderers.setMediaCodecSelector { mime, secure, tunneling ->
            MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling).sortedByDescending { it.softwareOnly }
        }
    }
    return ExoPlayer.Builder(context, renderers).build().apply { setMediaSource(media) }
}

internal fun playbackMessage(error: Throwable): String {
    val causes = generateSequence(error) { it.cause }.take(12).toList()
    val http = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
    return when {
        http != null -> when (http.responseCode) {
            401 -> "配对已失效，请重新配对"
            403 -> "没有此文件的读取权限"
            400, 404, 416 -> "文件或共享路径已变化，请刷新目录"
            429 -> "当前传输任务较多，请稍后重试"
            else -> "服务器无法提供媒体（HTTP ${http.responseCode}）"
        }
        causes.any { it is SSLException } -> "HTTPS 证书验证或连接失败，请核对已配对的设备"
        error is PlaybackException && error.errorCode in 3000..4999 ->
            "无法解码此媒体，请下载后用其他播放器打开"
        causes.any { it is IOException } -> "读取中断，请检查局域网和服务器连接"
        else -> "无法播放此媒体，请下载后用其他播放器打开"
    }
}
