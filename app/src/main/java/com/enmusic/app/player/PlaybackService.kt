package com.enmusic.app.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.enmusic.app.MainActivity
import com.enmusic.app.R
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val stereo = StereoProcessor()
    private var fx: FxEngine? = null
    private var mix: MixEngine? = null
    private val shuffleCmd = SessionCommand(ACTION_SHUFFLE, Bundle.EMPTY)
    private val closeCmd = SessionCommand(ACTION_CLOSE, Bundle.EMPTY)

    private fun layout(player: Player): ImmutableList<CommandButton> {
        val shuffle = CommandButton.Builder()
            .setDisplayName("Перемешать")
            .setIconResId(if (player.shuffleModeEnabled) R.drawable.ic_notif_shuffle_on else R.drawable.ic_notif_shuffle_off)
            .setSessionCommand(shuffleCmd)
            .build()
        val close = CommandButton.Builder()
            .setDisplayName("Закрыть")
            .setIconResId(R.drawable.ic_notif_close)
            .setSessionCommand(closeCmd)
            .build()
        return ImmutableList.of(shuffle, close)
    }

    private inner class Callback : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(shuffleCmd)
                .add(closeCmd)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .setCustomLayout(layout(session.player))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            val p = session.player
            when (customCommand.customAction) {
                ACTION_SHUFFLE -> p.shuffleModeEnabled = !p.shuffleModeEnabled
                ACTION_CLOSE -> {
                    p.pause()
                    p.stop()
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        AudioFx.init(this)
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink? {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf<AudioProcessor>(stereo))
                    .build()
            }
        }
        val player = ExoPlayer.Builder(this, renderers)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()

        val guarded = object : ForwardingPlayer(player) {
            override fun play() {
                if (playbackState == Player.STATE_IDLE && mediaItemCount > 0) prepare()
                super.play()
            }

            override fun setPlayWhenReady(playWhenReady: Boolean) {
                if (playWhenReady && playbackState == Player.STATE_IDLE && mediaItemCount > 0) prepare()
                super.setPlayWhenReady(playWhenReady)
            }
        }

        val open = Intent(this, MainActivity::class.java).apply {
            putExtra("open_np", true)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val s = MediaSession.Builder(this, guarded)
            .setSessionActivity(pi)
            .setCallback(Callback())
            .build()
        s.setCustomLayout(layout(guarded))
        player.addListener(object : Player.Listener {
            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                s.setCustomLayout(layout(guarded))
            }

            override fun onPlayerError(error: PlaybackException) {
                val st = AudioFx.state
                if (st.sp != 0f || st.vo != 0f) {
                    AudioFx.update { it.copy(sp = 0f, vo = 0f) }
                    player.prepare()
                }
            }
        })
        session = s
        fx = FxEngine(player, stereo).also { it.start() }
        mix = MixEngine(this, player).also { it.start() }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val keep = session.player.mediaItemCount > 0
        super.onUpdateNotification(session, if (keep) true else startInForegroundRequired)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || p.mediaItemCount == 0 || p.playbackState == Player.STATE_IDLE) stopSelf()
    }

    override fun onDestroy() {
        mix?.release()
        mix = null
        fx?.release()
        fx = null
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_SHUFFLE = "com.enmusic.app.SHUFFLE"
        const val ACTION_CLOSE = "com.enmusic.app.CLOSE"
    }
}
