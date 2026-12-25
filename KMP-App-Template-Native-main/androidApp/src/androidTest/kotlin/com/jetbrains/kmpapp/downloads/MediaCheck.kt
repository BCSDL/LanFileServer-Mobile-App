package com.jetbrains.kmpapp.downloads

import android.app.Instrumentation
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Surface
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.jetbrains.kmpapp.data.PreviewContent
import com.jetbrains.kmpapp.data.PreviewKind
import com.jetbrains.kmpapp.screens.createStreamPlayer
import com.jetbrains.kmpapp.screens.mediaCover
import kotlinx.coroutines.runBlocking
import com.jetbrains.kmpapp.screens.playbackMessage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 用相同音视频码流对比分轨和交错布局。无界面、无音量，不申请解锁。 */
internal fun Instrumentation.checkSeparatedTracks(pin: String): String {
    check(targetContext.packageName == "com.jetbrains.kmpapp.queuecheck")
    val report = StringBuilder()
    for (variant in listOf("normal", "split")) {
        val clip = PreviewContent(
            fileName = "test.mp4", kind = PreviewKind.Video,
            streamUrl = "https://127.0.0.1:19847/api/stream?rootId=test&path=%2F%E6%A0%B7%E7%89%87%20%231%2B2.$variant",
            bearerToken = "sample-only", certificateFingerprint = pin,
        )
        val ready = CountDownLatch(1)
        lateinit var player: ExoPlayer
        var problem: String? = null
        var stalls = 0
        try {
            runOnMainSync {
                player = createStreamPlayer(targetContext, clip)
                player.volume = 0f
                player.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) ready.countDown()
                    }
                    override fun onPlaybackStateChanged(state: Int) {
                        if (ready.count == 0L && state == Player.STATE_BUFFERING) stalls++
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        problem = playbackMessage(error)
                        ready.countDown()
                    }
                })
                player.prepare()
                player.play()
            }
            check(ready.await(15, TimeUnit.SECONDS)) { "$variant startup timeout" }
            var before = 0L
            runOnMainSync {
                before = player.currentPosition
                player.setPlaybackSpeed(2f)
            }
            Thread.sleep(4000)
            runOnMainSync {
                report.append("$variant: ${player.currentPosition - before} ms/4000ms; stalls=$stalls; error=$problem\n")
            }
            check(problem == null) { report.toString() }
        } finally {
            runOnMainSync { player.release() }
        }
    }
    return report.toString()
}

/** 仅访问 adb reverse 映射的临时 HTTPS 样片服务，不访问真实用户配对或下载。 */
internal fun Instrumentation.checkMedia(pin: String): String {
    val videos = listOf("mp4", "mov", "3gp", "mkv", "webm", "avi")
    val formats = videos + listOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "aiff")
    val results = mutableListOf<String>()
    val cases = formats + listOf("cover", "forbidden", "redirect", "badpin", "expired")
    for (ext in cases) {
        val actual = if (ext == "expired" || ext == "badpin") "mp4" else ext.substringAfter('-')
        val preview = PreviewContent(
            fileName = if (ext == "cover") "样片 #1+2.mp3" else "样片 #1+2.$actual",
            kind = if (actual in videos) PreviewKind.Video else PreviewKind.Audio,
            streamUrl = "https://127.0.0.1:19847/api/stream?rootId=test&path=%2F%E6%A0%B7%E7%89%87%20%231%2B2.$actual",
            bearerToken = if (ext == "expired") "invalid" else "sample-only",
            certificateFingerprint = if (ext == "badpin") "0".repeat(64) else pin,
        )
        if (ext in listOf("mp4", "mov", "mp3", "cover", "forbidden", "redirect", "badpin", "expired")) {
            val image = runBlocking { mediaCover(preview) }
            val expected = ext in listOf("mp4", "mov", "cover")
            check((image != null) == expected && (image == null || maxOf(image.width, image.height) <= 192)) {
                "Thumbnail mismatch for $ext"
            }
            sendStatus(1, Bundle().apply { putString("stream", "THUMB $ext PASS\n") })
            if (ext == "cover") continue
        }
        val first = CountDownLatch(1)
        val afterSeek = CountDownLatch(1)
        var problem: String? = null
        var seeking = false
        lateinit var player: ExoPlayer
        var texture: SurfaceTexture? = null
        var surface: Surface? = null
        val seekTime = 3500L
        try {
            runOnMainSync {
                player = createStreamPlayer(targetContext, preview)
                player.volume = 0f
                if (actual in videos) {
                    texture = SurfaceTexture(false)
                    surface = Surface(texture)
                    player.setVideoSurface(surface)
                }
                player.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        if (seeking) afterSeek.countDown() else first.countDown()
                    }
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (actual !in videos && isPlaying) {
                            if (seeking) afterSeek.countDown() else first.countDown()
                        }
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        problem = playbackMessage(error)
                        first.countDown()
                        afterSeek.countDown()
                    }
                })
                player.prepare()
                player.play()
            }
            if (!first.await(12, TimeUnit.SECONDS)) problem = "startup timeout"
            if (problem == null) {
                runOnMainSync {
                    player.pause()
                    seeking = true
                    if (actual == "mp4") player.setPlaybackSpeed(2f)
                    player.seekTo(seekTime)
                    player.play()
                }
                if (!afterSeek.await(8, TimeUnit.SECONDS)) problem = "seek timeout"
                var position = 0L
                var seekable = false
                for (sample in 1..20) {
                    Thread.sleep(100)
                    runOnMainSync {
                        position = player.currentPosition
                        seekable = player.isCurrentMediaItemSeekable
                    }
                    if (position > seekTime || problem != null) break
                }
                if (problem == null && (!seekable || position <= seekTime)) problem = "seekable=$seekable position=$position"
            }
        } finally {
            runOnMainSync {
                player.release()
                surface?.release()
                texture?.release()
            }
        }
        val expected = mapOf("expired" to "配对", "badpin" to "HTTPS", "forbidden" to "权限", "redirect" to "302")[ext]
        val ok = if (expected == null) problem == null else problem?.contains(expected) == true
        val outcome = "$ext=" + if (ok) "PASS" else problem ?: "unexpected success"
        sendStatus(1, Bundle().apply { putString("stream", outcome + "\n") })
        results.add(outcome)
    }
    val required = setOf("mp4", "mov", "mp3", "wav", "m4a", "aac", "forbidden", "redirect", "badpin", "expired")
    check(required.all { "$it=PASS" in results }) { results.joinToString() }
    return "PASS: required playback and rejections; " + results.joinToString()
}
