package com.jetbrains.kmpapp.screens

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import com.jetbrains.kmpapp.data.PreviewContent
import com.jetbrains.kmpapp.data.secureLanClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import androidx.media3.exoplayer.hls.HlsMediaSource
import java.io.IOException
import javax.net.ssl.SSLException

/** 仅按文件流读取，清单中的外部地址不能继承配对凭据。监听器必须在 prepare 前注册。 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun createStreamPlayer(context: Context, preview: PreviewContent, hls: String? = null): ExoPlayer {
    val url = preview.streamUrl.toHttpUrl()
    require(url.isHttps && preview.bearerToken.isNotBlank())
    val origin = url.newBuilder().encodedPath("/").query(null).build().toString()
    val client = secureLanClient(origin, preview.certificateFingerprint).newBuilder()
        .readTimeout(if (hls == null) 15L else 55L, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            if (hls != null) {
                val base = hls.toHttpUrl().encodedPath.substringBeforeLast('/') + "/"
                if (!path.startsWith(base) || !path.removePrefix(base).matches(Regex("index\\.m3u8|[0-9]{1,7}\\.ts"))) {
                    throw IOException("不允许请求会话外的媒体")
                }
            }
            chain.proceed(chain.request())
        }.build()
    val source = OkHttpDataSource.Factory(client)
        .setDefaultRequestProperties(mapOf("Authorization" to "Bearer ${preview.bearerToken}"))
    // ADTS 裸 AAC 没有 MP4 的时间索引，允许按平均码率近似定位。
    val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
    val media = if (hls != null) {
        HlsMediaSource.Factory(source).createMediaSource(MediaItem.fromUri(hls))
    } else {
        ProgressiveMediaSource.Factory(source, extractors).createMediaSource(MediaItem.fromUri(preview.streamUrl))
    }
    return ExoPlayer.Builder(context).build().apply { setMediaSource(media) }
}

/** 服务端只返回会话号，不接受可改变配对凭据目的地的播放地址。 */
internal class MediaStartException(message: String) : IOException(message)

internal class CompatibleSession(preview: PreviewContent, height: Int, force: Boolean) : AutoCloseable {
    private val url = preview.streamUrl.toHttpUrl().also {
        require(it.isHttps && it.encodedPath.endsWith("/api/stream") && preview.bearerToken.isNotBlank())
    }
    private val client = secureLanClient(url.newBuilder().encodedPath("/").query(null).build().toString(),
        preview.certificateFingerprint).newBuilder().callTimeout(25, TimeUnit.SECONDS).build()
    private val base = url.newBuilder().query(null).removePathSegment(url.pathSize - 1).addPathSegment("media").build()
    private val request = Request.Builder().header("Authorization", "Bearer ${preview.bearerToken}")
    private val start = client.newCall(request.url(base.newBuilder().addPathSegment("start").encodedQuery(url.encodedQuery)
        .addQueryParameter("height", height.toString()).addQueryParameter("force", force.toString()).build())
        .post(ByteArray(0).toRequestBody()).build())
    @Volatile private var resource: String? = null
    @Volatile private var stopped = false
    var mode = ""
        private set

    fun open(): String = start.execute().use { response ->
        if (response.code != 200) {
            throw MediaStartException(when (response.code) {
                401, 403 -> "配对已失效或没有读取权限"
                404, 503 -> "服务器未启用兼容播放"
                429 -> "服务器正在处理其他媒体，请稍后重试"
                else -> "无法转换此媒体（HTTP ${response.code}）"
            })
        }
        val data = JSONObject(response.body.string())
        val id = data.getString("id")
        require(id.matches(Regex("[a-f0-9]{32}")))
        mode = data.getString("mode")
        val location = "$base/$id"
        resource = location
        if (stopped) close()
        "$location/index.m3u8"
    }

    override fun close() {
        stopped = true
        start.cancel()
        val target = resource ?: return
        resource = null
        client.newCall(request.url(target).delete().build()).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) = response.close()
            override fun onFailure(call: Call, e: IOException) = Unit
        })
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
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
