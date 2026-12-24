package com.jetbrains.kmpapp.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.SystemClock
import androidx.core.graphics.scale
import com.jetbrains.kmpapp.data.PreviewContent
import com.jetbrains.kmpapp.data.PreviewKind
import com.jetbrains.kmpapp.data.secureLanClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val MAX_BYTES = 2 * 1024 * 1024
private const val BLOCK = 128 * 1024
private const val EDGE = 192
private val slots = Semaphore(2)

/** 视频取首个关键帧，音频只读内嵌封面。超预算、解码或网络失败时保留文件类型图标。 */
internal suspend fun mediaCover(preview: PreviewContent): Bitmap? = slots.withPermit {
    withContext(Dispatchers.IO) {
        try {
            CoverSource(preview, currentCoroutineContext().job).use { source ->
                val reader = MediaMetadataRetriever()
                try {
                    reader.setDataSource(source)
                    when (preview.kind) {
                        PreviewKind.Video -> reader.videoFrame()
                        PreviewKind.Audio -> reader.embeddedPicture?.let(::decodeCover)
                        else -> null
                    }
                } finally {
                    reader.release()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}

private fun MediaMetadataRetriever.videoFrame(): Bitmap? {
    if (Build.VERSION.SDK_INT >= 27) {
        return getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, EDGE, EDGE)
    }
    val width = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
    val height = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
    if (width <= 0 || height <= 0 || width.toLong() * height > 4_000_000) return null
    val frame = getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
    val scale = maxOf(frame.width, frame.height, EDGE)
    return frame.scale(maxOf(1, frame.width * EDGE / scale), maxOf(1, frame.height * EDGE / scale))
}

private fun decodeCover(bytes: ByteArray): Bitmap? {
    if (bytes.size > MAX_BYTES) return null
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    options.inJustDecodeBounds = false
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > EDGE) options.inSampleSize *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

/** 只在内存中保留最近一块；不接受整文件响应或跨版本拼接，读取总量与播放无关。 */
private class CoverSource(private val preview: PreviewContent, private val job: Job) : MediaDataSource() {
    private val url = preview.streamUrl.toHttpUrl().also { require(it.isHttps && preview.bearerToken.isNotBlank()) }
    private val client = secureLanClient(
        url.newBuilder().encodedPath("/").query(null).build().toString(), preview.certificateFingerprint,
    )
    private val deadline = SystemClock.elapsedRealtime() + 7000
    private var requests = MAX_BYTES / BLOCK
    private var length = preview.size
    private var tag: String? = null
    private var start = 0L
    private var data = ByteArray(0)

    @Synchronized
    override fun getSize(): Long {
        if (length <= 0) fetch(0L)
        return length
    }

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (position < 0 || !job.isActive || position >= getSize()) return -1
        if (position < start || position - start >= data.size) fetch(position / BLOCK * BLOCK)
        val index = (position - start).toInt()
        val count = minOf(size, data.size - index)
        data.copyInto(buffer, offset, index, index + count)
        return count
    }

    private fun fetch(first: Long) {
        val time = deadline - SystemClock.elapsedRealtime()
        if (!job.isActive || time <= 0 || requests-- <= 0) throw IOException("Cover budget exhausted")
        val last = first + minOf(BLOCK.toLong(), Long.MAX_VALUE - first) - 1
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer ${preview.bearerToken}")
            .header("Range", "bytes=$first-$last")
            .header("Accept-Encoding", "identity")
            .apply { tag?.let { header("If-Range", it) } }
            .build()
        val call = client.newCall(request)
        call.timeout().timeout(minOf(time, 4000L), TimeUnit.MILLISECONDS)
        call.execute().use { response ->
            if (response.code != 206) throw IOException("Range not available")
            val range = response.header("Content-Range").orEmpty()
            val total = range.substringAfterLast('/').toLongOrNull() ?: throw IOException("Missing length")
            val end = minOf(last, total - 1)
            if (total <= first || (length > 0 && total != length) || range != "bytes $first-$end/$total" ||
                (tag != null && tag != response.header("ETag"))
            ) throw IOException("Inconsistent media range")
            tag = response.header("ETag")
            length = total
            data = ByteArray((end - first + 1).toInt()).also {
                DataInputStream(response.body.byteStream()).readFully(it)
            }
            start = first
        }
    }

    @Synchronized
    override fun close() {
        requests = 0
        data = ByteArray(0)
    }
}
