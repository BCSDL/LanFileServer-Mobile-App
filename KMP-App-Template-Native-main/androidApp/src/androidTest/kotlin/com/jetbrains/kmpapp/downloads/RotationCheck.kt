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

    fun show(activity: MainActivity, pin: String) {
        check(activity.packageName == "com.jetbrains.kmpapp.queuecheck")
        current = activity
        val clip = PreviewContent(
            fileName = "rotation.mp4", kind = PreviewKind.Video,
            streamUrl = "https://127.0.0.1:19847/api/stream?rootId=test&path=%2F%E6%A0%B7%E7%89%87%20%231%2B2.mp4",
            bearerToken = "sample-only", certificateFingerprint = pin,
        )
        activity.setContent {
            MediaWindow(clip, "", null, false, false, {}, null, activity::finish)
        }
    }

    fun run(runner: Instrumentation): String {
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
                val previous = ui { current }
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
                await("rotation to $expected") { current !== previous && current.resources.configuration.orientation == expected }
                await("new surface") { frames > 0 || model.player !== player }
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
            val paused = rotate(true)
            ui { current.finish() }
            await("release") { model.player == null }
            return "PASS: $playing; $paused; released"
        } finally {
            ui { if (!current.isFinishing) current.finish() }
        }
    }
}
