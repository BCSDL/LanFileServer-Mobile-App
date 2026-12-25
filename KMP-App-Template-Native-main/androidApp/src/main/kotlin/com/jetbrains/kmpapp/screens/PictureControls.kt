package com.jetbrains.kmpapp.screens

import android.media.session.MediaSession
import android.media.session.PlaybackState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.Player

/** 只在画中画期间提供系统播放控制，不传递服务器、文件名或配对信息。 */
@Composable
internal fun PictureControls(player: Player) {
    val app = LocalContext.current.applicationContext
    DisposableEffect(player) {
        val session = MediaSession(app, "LanFileServer-PiP")
        fun update() {
            val playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
            val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
            session.setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or
                    (if (playing) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY))
                .setState(state, player.currentPosition, if (playing) player.playbackParameters.speed else 0f)
                .build())
        }
        session.setCallback(object : MediaSession.Callback() {
            override fun onPause() = player.pause()
            override fun onPlay() {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                player.play()
            }
        })
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = update()
        }
        player.addListener(listener)
        update()
        session.isActive = true
        onDispose {
            player.removeListener(listener)
            session.isActive = false
            session.release()
        }
    }
}
