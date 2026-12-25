package com.jetbrains.kmpapp.screens

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import com.jetbrains.kmpapp.data.PreviewContent

/** 旋转只替换显示窗口，不重启媒体流。会话不持有 Activity，也不把凭据写进保存状态。 */
internal class PlaybackSession : ViewModel(), Player.Listener {
    var allowLockedPlayback by mutableStateOf(false)
    var speed by mutableStateOf(1f)
        private set
    private var source: PreviewContent? = null
    var player by mutableStateOf<ExoPlayer?>(null)
        private set
    var software by mutableStateOf(false)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    var waiting by mutableStateOf(false)
        private set

    fun attach(context: Context, preview: PreviewContent) {
        if (source == preview) return
        close()
        source = preview
        restart(context)
    }

    /** 仅主动重试或切换解码器时新建播放器，保留用户的播放意图。 */
    fun restart(context: Context, preferSoftware: Boolean = software) {
        val preview = source ?: return
        val position = player?.currentPosition?.coerceAtLeast(0) ?: 0L
        val play = player?.playWhenReady ?: true
        val speed = player?.playbackParameters?.speed ?: 1f
        releasePlayer()
        software = preferSoftware
        failure = null
        waiting = true
        try {
            val next = createStreamPlayer(context.applicationContext, preview, software)
            player = next
            next.addListener(this)
            if (position > 0) next.seekTo(position)
            next.setPlaybackSpeed(speed)
            next.playWhenReady = play
            next.prepare()
        } catch (error: Exception) {
            releasePlayer()
            failure = playbackMessage(error)
        }
    }

    fun screenLocked() {
        if (!allowLockedPlayback) player?.pause()
    }

    override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
        speed = playbackParameters.speed
    }

    override fun onPlayerError(error: PlaybackException) {
        failure = playbackMessage(error)
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        waiting = playbackState == Player.STATE_BUFFERING
    }

    override fun onTracksChanged(tracks: Tracks) {
        if (listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO).any { tracks.containsType(it) && !tracks.isTypeSelected(it) }) {
            failure = "此设备无法解码原件"
            player?.stop()
        }
    }

    fun checkTimeout(expected: Player) {
        if (player === expected && expected.playbackState == Player.STATE_BUFFERING && failure == null) {
            failure = "缓冲超时，请检查局域网连接"
            expected.stop()
        }
    }

    private fun releasePlayer() {
        player?.removeListener(this)
        player?.release()
        player = null
        waiting = false
    }

    fun close() {
        releasePlayer()
        source = null
        allowLockedPlayback = false
        speed = 1f
        software = false
        failure = null
    }

    override fun onCleared() = close()
}
