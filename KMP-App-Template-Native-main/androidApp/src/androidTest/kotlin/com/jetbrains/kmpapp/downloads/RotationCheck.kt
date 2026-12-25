package com.jetbrains.kmpapp.downloads

import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import com.jetbrains.kmpapp.MainActivity
import com.jetbrains.kmpapp.data.PreviewContent
import com.jetbrains.kmpapp.data.PreviewKind
import com.jetbrains.kmpapp.screens.MediaWindow
import com.jetbrains.kmpapp.screens.PlaybackSession
import java.util.concurrent.FutureTask

/** Runs only in the isolated instrumentation process, against scripts/media-fixtures.mjs. */
internal class RotationCheck {
    private lateinit var current: MainActivity

    fun show(activity: MainActivity, pin: String, picture: Boolean) {
        check(activity.packageName == "com.jetbrains.kmpapp.queuecheck")
        current = activity
        val clip = PreviewContent(
            fileName = "rotation.mp4", kind = PreviewKind.Video,
            streamUrl = "https://127.0.0.1:19847/api/stream?rootId=test&path=%2F%E6%A0%B7%E7%89%87%20%231%2B2." +
                if (picture) "black" else "mp4",
            bearerToken = "sample-only", certificateFingerprint = pin,
        )
        activity.setContent {
            MediaWindow(clip, "", null, false, false, {}, null, activity::finish, protectedVideo = false)
        }
    }

    fun run(runner: Instrumentation, checkLock: Boolean = false, picture: Boolean = false): String {
        fun <T> ui(block: () -> T): T {
            val task = FutureTask { block() }
            runner.runOnMainSync(task)
            return task.get()
        }
        fun await(stage: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 12000
            while (!ui(condition)) {
                check(SystemClock.elapsedRealtime() < deadline) { "Timed out: $stage" }
                Thread.sleep(40)
            }
        }
        fun session() = ViewModelProvider(current)[PlaybackSession::class.java]
        runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            await("playback") { session().player?.isPlaying == true }
            val model = ui { session() }
            val player = ui { checkNotNull(model.player) }
            var speedReport = ""
            if (picture) {
                ui { player.volume = 0f }
                for (rate in listOf(1f, 2f)) {
                    ui {
                        player.setPlaybackSpeed(rate)
                        player.seekTo(19000)
                    }
                    await("black start") { player.isPlaying && player.currentPosition in 20000..23500 }
                    val before = ui { player.currentPosition }
                    if (rate == 2f) {
                        check(ui { current.startPicture(640, 360) }) { "System denied picture in picture" }
                        await("pip") { current.inPicture }
                    }
                    val start = SystemClock.elapsedRealtime()
                    while (ui { player.currentPosition } < 35000) {
                        check(SystemClock.elapsedRealtime() - start < 21000) { "Stuck at ${ui { player.currentPosition }}" }
                        Thread.sleep(100)
                    }
                    val elapsed = SystemClock.elapsedRealtime() - start
                    check(ui { player === session().player && player.playbackParameters.speed == rate })
                    check(elapsed * rate < 19000) { "Slow black interval: $elapsed ms" }
                    speedReport += "$rate x $before -> ${ui { player.currentPosition }} in $elapsed ms; "
                }
                ui { player.pause() }
                Thread.sleep(400)
                val paused = ui { player.currentPosition }
                Thread.sleep(750)
                check(ui { current.inPicture && !player.isPlaying && player.currentPosition == paused })
                return "PASS: black seek >5GB; PiP + pause; $speedReport"
            }
            if (ui { player.duration >= 19000 }) {
                var stalls = 0
                ui {
                    player.addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState == Player.STATE_BUFFERING) stalls++
                        }
                    })
                }
                for (speed in listOf(1f, 2f)) {
                    val before = ui { player.setPlaybackSpeed(speed); player.currentPosition }
                    Thread.sleep(4000)
                    val progress = ui { player.currentPosition - before }
                    speedReport += "${speed}x ${progress}ms/4000ms; "
                    check(progress > speed * 3600) { "Slow playback: $speedReport" }
                }
                speedReport += ui { "rebuffer=$stalls; " }
                check(ui { stalls } == 0) { speedReport }
            }
            var frames = 0
            ui {
                player.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { frames++ }
                })
                player.setPlaybackSpeed(1.5f)
                player.seekTo(1250)
            }
            await("seek") { player.isPlaying && player.currentPosition >= 1400 && frames > 0 }
            fun rotate(paused: Boolean): String {
                val landscape = ui { current.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE }
                val expected = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                if (paused) {
                    ui { player.pause() }
                    // Wait for the playback thread to apply the pause before sampling the exact position.
                    var last = -1L
                    await("pause settled") {
                        val position = player.currentPosition
                        val stable = !player.isPlaying && position == last
                        last = position
                        stable
                    }
                }
                val before = ui {
                    frames = 0
                    val position = player.currentPosition
                    current.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    position
                }
                await("rotation to $expected") { current.resources.configuration.orientation == expected }
                await("surface") { current.window.decorView.isShown && (player.isPlaying || paused) }
                Thread.sleep(180)
                return ui {
                    check(model === session() && model.player === player) { "Player replaced" }
                    val after = player.currentPosition
                    check(player.playbackParameters.speed == 1.5f)
                    check(player.playWhenReady != paused && player.isPlaying != paused)
                    check(if (paused) before == after else after > before) { "Position: $before -> $after" }
                    "paused=$paused ${before}->${after}ms 1.5x frames=$frames"
                }
            }
            val playing = rotate(false)
            if (checkLock) {
                fun clickVisible(label: String) {
                    val deadline = SystemClock.elapsedRealtime() + 4500
                    while (SystemClock.elapsedRealtime() < deadline) {
                        val root = runner.uiAutomation.rootInActiveWindow
                        if (root?.packageName == runner.targetContext.packageName) {
                            // Compose 文本可能是带样式的 CharSequence，且按文本查询不一定遍历虚拟节点。
                            fun descendants(item: android.view.accessibility.AccessibilityNodeInfo): Sequence<android.view.accessibility.AccessibilityNodeInfo> = sequence {
                                yield(item)
                                for (index in 0 until item.childCount) item.getChild(index)?.let { yieldAll(descendants(it)) }
                            }
                            val node = descendants(root).firstOrNull {
                                it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label)
                            }
                            if (node != null) {
                                val bounds = android.graphics.Rect()
                                node.getBoundsInScreen(bounds)
                                val metrics = current.resources.displayMetrics
                                check(bounds.top >= 0 && bounds.bottom <= metrics.heightPixels &&
                                    bounds.width() > 0 && bounds.height() > 0) { "Clipped control $label $bounds" }
                                var target: android.view.accessibility.AccessibilityNodeInfo? = node
                                while (target != null && !target.isClickable) target = target.parent
                                if (target?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) return
                            }
                        }
                        Thread.sleep(80)
                    }
                    error("Missing visible playback control: $label")
                }
                check(ui { current.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE })
                ui { player.pause() }
                clickVisible("选择播放倍速")
                clickVisible("2×")
                await("speed applied") { player.playbackParameters.speed == 2f }
                ui {
                    player.setPlaybackSpeed(1.5f)
                    check(!model.allowLockedPlayback)
                    player.play()
                    model.allowLockedPlayback = true
                    model.screenLocked()
                    check(player.playWhenReady)
                    model.allowLockedPlayback = false
                }
                speedReport += "landscape 2x visible and selected; lock opt-in preserves play; "
            }
            val paused = rotate(true)
            if (checkLock) {
                ui { player.seekTo(1000); player.play() }
                await("playing before lock") { player.isPlaying }
                runner.uiAutomation.executeShellCommand("input keyevent KEYCODE_SLEEP").use {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { input -> input.readBytes() }
                }
                await("lock pause") { !player.playWhenReady }
                check(!runner.targetContext.getSystemService(android.os.PowerManager::class.java).isInteractive)
                speedReport += "screen-off paused; "
            }
            ui { current.finish() }
            await("release") { model.player == null }
            return "PASS: $speedReport$playing; $paused; released"
        } finally {
            ui { if (!current.isFinishing) current.finish() }
        }
    }
}
