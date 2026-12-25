package com.jetbrains.kmpapp.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.core.graphics.createBitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jetbrains.kmpapp.data.PreviewContent
import com.jetbrains.kmpapp.data.PreviewKind
import com.jetbrains.kmpapp.data.secureLanClient
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.File

private const val PREVIEW_LIMIT = 128L * 1024 * 1024

internal suspend fun fetchDocument(preview: PreviewContent, file: File) {
    require(preview.size <= PREVIEW_LIMIT) { "文件过大，请使用下载功能" }
    val url = preview.streamUrl.toHttpUrl()
    val origin = url.newBuilder().encodedPath("/").query(null).build().toString()
    val client = secureLanClient(origin, preview.certificateFingerprint)
    val request = Request.Builder().url(url).header("Authorization", "Bearer " + preview.bearerToken).build()
    client.newCall(request).execute().use { response ->
        check(response.code == 200) { "读取失败 (HTTP " + response.code + ")" }
        val stream = checkNotNull(response.body).byteStream()
        val buffer = ByteArray(65536)
        var total = 0L
        file.outputStream().use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = stream.read(buffer)
                if (n < 0) break
                total += n
                check(total <= PREVIEW_LIMIT) { "超出本机预览大小上限" }
                out.write(buffer, 0, n)
            }
        }
        check(total == preview.size) { "文件已变化，请刷新" }
    }
}

internal fun renderPage(file: File, index: Int, pdf: Boolean): Pair<Bitmap, Int> {
    if (!pdf) {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        options.inJustDecodeBounds = false
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 3072) {
            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        }
        return checkNotNull(BitmapFactory.decodeFile(file.path, options)) { "设备无法解码此图片" } to 1
    }
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
        PdfRenderer(descriptor).use { renderer ->
            renderer.openPage(index).use { page ->
                val scale = 2048f / maxOf(page.width, page.height)
                val output = createBitmap((page.width * scale).toInt().coerceAtLeast(1),
                    (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                output.eraseColor(Color.WHITE)
                page.render(output, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return output to renderer.pageCount
            }
        }
    }
}

@Composable
internal fun DocumentPreview(
    preview: PreviewContent,
    onTap: () -> Unit = {},
    onStep: (Int) -> Unit = {},
    placeholder: androidx.compose.ui.graphics.ImageBitmap? = null,
) {
    val cache = LocalContext.current.cacheDir
    var index by remember(preview) { mutableIntStateOf(0) }
    var page by remember(preview) { mutableStateOf<Pair<Bitmap, Int>?>(null) }
    var text by remember(preview) { mutableStateOf<String?>(null) }
    var error by remember(preview) { mutableStateOf<String?>(null) }
    LaunchedEffect(preview) {
        try {
            withContext(Dispatchers.IO) {
                val file = File.createTempFile("lfs-view", ".tmp", cache)
                try {
                    fetchDocument(preview, file)
                    if (preview.kind == PreviewKind.Office) {
                        text = OfficeText.read(file, preview.fileName.substringAfterLast('.').lowercase())
                        return@withContext
                    }
                    snapshotFlow { index }.collect { current ->
                        page = renderPage(file, current, preview.kind == PreviewKind.Pdf)
                    }
                } finally {
                    file.delete()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = if (e is java.io.IOException) "无法读取预览文件" else "此设备无法预览该文件"
        }
    }
    val current = page
    when {
        error != null -> Text(error.orEmpty())
        text != null -> Text(text.orEmpty(), Modifier.fillMaxWidth().heightIn(max = 280.dp)
            .verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall)
        current == null -> Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
            if (placeholder != null) Image(placeholder, null, Modifier.fillMaxSize())
            CircularProgressIndicator()
        }
        else -> {
            var scale by remember(current) { mutableFloatStateOf(1f) }
            var offset by remember(current) { mutableStateOf(Offset.Zero) }
            var bounds by remember { mutableStateOf(IntSize.Zero) }
            val photo = preview.kind == PreviewKind.Image
            val transform = rememberTransformableState { zoom, pan, _ ->
                scale = (scale * zoom).coerceIn(1f, 6f)
                val x = bounds.width * (scale - 1f) / 2
                val y = bounds.height * (scale - 1f) / 2
                offset = Offset((offset.x + pan.x).coerceIn(-x, x), (offset.y + pan.y).coerceIn(-y, y))
            }
            val latestStep by rememberUpdatedState(onStep)
            val latestTap by rememberUpdatedState(onTap)
            val area = if (photo) Modifier.fillMaxSize() else Modifier.fillMaxWidth().fillMaxHeight(.5f)
            Image(current.first.asImageBitmap(), preview.fileName,
                area.clipToBounds().onSizeChanged { bounds = it }
                    .pointerInput(current) {
                        detectTapGestures(onDoubleTap = {
                            scale = if (scale > 1f) 1f else 2.5f
                            offset = Offset.Zero
                        }, onTap = { latestTap() })
                    }
                    .pointerInput(current, scale == 1f) {
                        if (!photo || scale != 1f) return@pointerInput
                        var dx = 0f
                        detectHorizontalDragGestures(onDragStart = { dx = 0f }, onDragEnd = {
                            if (scale == 1f && kotlin.math.abs(dx) >= 56.dp.toPx()) latestStep(if (dx < 0) 1 else -1)
                        }) { _, distance -> dx += distance }
                    }
                    .transformable(state = transform, canPan = { scale > 1f })
                    .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y))
            if (current.second > 1) Row {
                TextButton(enabled = index > 0, onClick = { index-- }) { Text("上一页") }
                Text(" " + (index + 1) + " / " + current.second + " ")
                TextButton(enabled = index + 1 < current.second, onClick = { index++ }) { Text("下一页") }
            }
        }
    }
}
