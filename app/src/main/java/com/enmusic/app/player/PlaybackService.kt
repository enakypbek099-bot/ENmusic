package com.enmusic.app.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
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
    private var player: ExoPlayer? = null
    private var guarded: Player? = null
    private val stereo = StereoProcessor()
    private val punch = SpatialPunchProcessor()
    private var punchRoute: SpatialPunchRoute? = null
    private var fx: FxEngine? = null
    private var mix: MixEngine? = null
    private var hrSink: HiResAudioSink? = null
    private var hrEngine: HiResEngine? = null
    private var hrMode = false
    private val handler = Handler(Looper.getMainLooper())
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

    /**
     * Обычный режим: sink с обработчиками (эквалайзер, баланс, скорость), 24/32-битные файлы режутся до 16 бит.
     * Hi-Res режим: sink с float-выходом без обработчиков, 24/32 бит и float идут в систему как Float 32.
     */
    @OptIn(UnstableApi::class)
    private fun buildPlayer(hr: Boolean): ExoPlayer {
        hrSink = null
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink? {
                val b = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(hr || enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                if (!hr) b.setAudioProcessors(arrayOf<AudioProcessor>(stereo, punch))
                val inner = b.build()
                if (!hr) return inner
                return HiResAudioSink(inner).also { hrSink = it }
            }
        }
        val p = ExoPlayer.Builder(this, renderers)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        p.addListener(object : Player.Listener {
            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                val g = guarded ?: return
                session?.setCustomLayout(layout(g))
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // Автопереход на следующий трек: сбрасываем аудио-цепочку, иначе новый трек иногда идёт без звука
                // (перемотка в начало это лечит). Лечение ждёт, пока трек реально начнёт играть.
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
                healPending = true
                healTries = 0
                handler.removeCallbacks(healRun)
                handler.postDelayed(healRun, HEAL_DELAY_MS)
            }

            override fun onPlayerError(error: PlaybackException) {
                val st = AudioFx.state
                if (st.sp != 0f || st.vo != 0f) {
                    AudioFx.update { it.copy(sp = 0f, vo = 0f) }
                    p.prepare()
                } else if (hrMode && hrEngine?.recover() == true) {
                    p.prepare()
                }
            }
        })
        return p
    }

    private var healPending = false
    private var healTries = 0

    /**
     * Лечение «немого» трека после автоперехода: тот же сброс очереди декодера, звукового конвейера и AudioTrack,
     * что происходит при перемотке. Если трек ещё грузится, проверка повторяется каждые 250 мс (до 5 секунд).
     * Позиция сохраняется, пауза около 50 мс в самом начале трека.
     */
    private val healRun: Runnable = object : Runnable {
        override fun run() {
            if (!healPending) return
            val p = player ?: return
            if (!p.playWhenReady || Mixing.active) {
                healPending = false
                return
            }
            if (p.playbackState != Player.STATE_READY) {
                healTries++
                if (healTries <= HEAL_MAX_TRIES) handler.postDelayed(this, HEAL_RETRY_MS) else healPending = false
                return
            }
            healPending = false
            if (p.currentPosition > HEAL_MAX_POS_MS) return
            p.volume = 1f
            p.seekTo(p.currentPosition)
        }
    }

    private fun guard(player: ExoPlayer): Player = object : ForwardingPlayer(player) {
        override fun play() {
            if (playbackState == Player.STATE_IDLE && mediaItemCount > 0) prepare()
            super.play()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady && playbackState == Player.STATE_IDLE && mediaItemCount > 0) prepare()
            super.setPlayWhenReady(playWhenReady)
        }
    }

    @OptIn(UnstableApi::class)
    private fun bindEngines(p: ExoPlayer, hr: Boolean) {
        fx = if (hr) null else FxEngine(p, stereo).also { it.start() }
        mix = MixEngine(this, p).also { it.start() }
        val sink = hrSink
        hrEngine = if (hr && sink != null) HiResEngine(this, p, sink).also { it.start() } else null
    }

    private fun unbindEngines() {
        mix?.release()
        mix = null
        fx?.release()
        fx = null
        hrEngine?.release()
        hrEngine = null
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        AudioFx.init(this)
        HiRes.init(this)
        punchRoute = SpatialPunchRoute(this, punch).also { it.start() }
        val hr = AudioFx.state.hr
        hrMode = hr
        HiResEngine.clearPreferred(this)
        val p = buildPlayer(hr)
        player = p
        val g = guard(p)
        guarded = g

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
        val s = MediaSession.Builder(this, g)
            .setSessionActivity(pi)
            .setCallback(Callback())
            .build()
        s.setCustomLayout(layout(g))
        session = s
        bindEngines(p, hr)
        HiRes.rebuild = { on -> handler.post { rebuild(on) } }
    }

    /**
     * Переключение Hi-Res движка: sink нельзя поменять у работающего плеера, поэтому собирается новый плеер,
     * а очередь, позиция, повтор и перемешивание переносятся в него.
     */
    private fun rebuild(on: Boolean) {
        if (on == hrMode) return
        val old = player ?: return
        val s = session ?: return
        val items = List(old.mediaItemCount) { old.getMediaItemAt(it) }
        val idx = old.currentMediaItemIndex
        val pos = old.currentPosition
        val play = old.playWhenReady
        val rep = old.repeatMode
        val shuf = old.shuffleModeEnabled

        unbindEngines()
        HiResEngine.clearPreferred(this)
        hrMode = on
        val np = buildPlayer(on)
        val ng = guard(np)
        player = np
        guarded = ng
        s.setPlayer(ng)
        old.release()
        if (items.isNotEmpty()) {
            np.setMediaItems(items, idx, pos)
            np.repeatMode = rep
            np.shuffleModeEnabled = shuf
            np.prepare()
            np.playWhenReady = play
        }
        s.setCustomLayout(layout(ng))
        bindEngines(np, on)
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
        HiRes.rebuild = null
        punchRoute?.stop()
        punchRoute = null
        handler.removeCallbacksAndMessages(null)
        unbindEngines()
        HiResEngine.clearPreferred(this)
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
        private const val HEAL_DELAY_MS = 300L
        private const val HEAL_MAX_POS_MS = 6000L
        private const val HEAL_RETRY_MS = 250L
        private const val HEAL_MAX_TRIES = 20
    }
}
