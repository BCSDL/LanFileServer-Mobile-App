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
import com.jetbrains.kmpapp.screens.CompatibleSession
import com.jetbrains.kmpapp.screens.mediaCover
import kotlinx.coroutines.runBlocking
import com.jetbrains.kmpapp.screens.playbackMessage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 仅访问 adb reverse 映射的临时 HTTPS 样片服务，不访问真实用户配对或下载。 */
internal fun Instrumentation.checkMedia(pin: String, server: Boolean): String {
    val videos = listOf("mp4", "mov", "3gp", "mkv", "webm", "avi")
    val formats = videos + listOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "aiff")
    val results = mutableListOf<String>()
    val hls = listOf("hls-mkv", "hls-aiff")
    val cases = if (server) hls + listOf("force-mkv", "tracks-mkv", "external-mkv", "bitmap-mkv")
        else formats + hls + listOf("cover", "forbidden", "redirect", "badpin", "expired")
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
        val selected = ext in listOf("tracks-mkv", "external-mkv", "bitmap-mkv")
        val session = if (selected) {
            val tracks = CompatibleSession(preview, 0, false).use { it.tracks() }
            check(tracks.audio.map { it.id } == listOf("0", "1"))
            check(tracks.subtitleOffsetLimitMs == 30000)
            val subtitle = tracks.subtitles.single {
                when (ext) {
                    "tracks-mkv" -> it.id == "s0"
                    "bitmap-mkv" -> it.id == "s1" && it.label.contains("PGS")
                    else -> it.id.startsWith("f")
                }
            }
            CompatibleSession(preview, 0, false, 1, subtitle.id, tracks.revision,
                when (ext) { "bitmap-mkv" -> 1200; "external-mkv" -> -2000; else -> 0 })
        } else if (ext in hls || server) CompatibleSession(preview, 0, ext.startsWith("force")) else null
        val seekTime = if (server) 9500L else 3500L
        try {
            val playlist = session?.open()
            if (selected) check(session?.mode == "video")
            runOnMainSync {
                player = createStreamPlayer(targetContext, preview, playlist)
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
            session?.close()
        }
        val expected = mapOf("expired" to "配对", "badpin" to "HTTPS", "forbidden" to "权限", "redirect" to "302")[ext]
        val ok = if (expected == null) problem == null else problem?.contains(expected) == true
        val outcome = "$ext=" + if (ok) "PASS" else problem ?: "unexpected success"
        sendStatus(1, Bundle().apply { putString("stream", outcome + "\n") })
        results.add(outcome)
    }
    val required = setOf("mp4", "mov", "mp3", "wav", "m4a", "aac", "forbidden", "redirect", "badpin", "expired", "hls-mkv", "hls-aiff")
    if (server) {
        check(cases.all { "$it=PASS" in results }) { results.joinToString() }
        return "PASS: server segments; " + results.joinToString()
    }
    check(required.all { "$it=PASS" in results }) { results.joinToString() }
    return "PASS: required playback and rejections; " + results.joinToString()
}
