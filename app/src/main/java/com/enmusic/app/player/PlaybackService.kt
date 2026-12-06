package com.enmusic.app.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.enmusic.app.MainActivity
import com.enmusic.app.R
import com.enmusic.app.data.AudioCache
import com.enmusic.app.data.OnlineApi
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private var player: ExoPlayer? = null
    private var guarded: Player? = null
    private val stereo = StereoProcessor()
    private val punch = SpatialPunchProcessor()
    private val hpEq = HeadphoneEqProcessor()
    private var punchRoute: SpatialPunchRoute? = null
    private var fx: FxEngine? = null
    private var hrSink: HiResAudioSink? = null
    private var hrEngine: HiResEngine? = null
    private var hrMode = false
    private val handler = Handler(Looper.getMainLooper())
    private val shuffleCmd = SessionCommand(ACTION_SHUFFLE, Bundle.EMPTY)
    private val closeCmd = SessionCommand(ACTION_CLOSE, Bundle.EMPTY)

    // Сколько раз подряд не открылся поток онлайн-трека (обнуляется при переходе к треку).
    private val onlineTries = ConcurrentHashMap<String, Int>()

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
     * Ссылки enmusic-online://t?id=..&a=..&t=..&d=..&pv=.. превращаются в настоящий адрес аудиопотока.
     * Играет только полный трек, который ищет OnlineStreams; 30-секундный фрагмент (pv) больше не используется.
     * Вызывается в потоке загрузки ExoPlayer, блокировать можно.
     */
    @OptIn(UnstableApi::class)
    private val onlineResolver = object : ResolvingDataSource.Resolver {
        @Throws(IOException::class)
        override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
            val u = dataSpec.uri
            if (u.scheme != OnlineApi.SCHEME) return dataSpec
            val id = u.getQueryParameter("id").orEmpty()
            try {
                val r = OnlineStreams.resolve(
                    id,
                    u.getQueryParameter("a").orEmpty(),
                    u.getQueryParameter("t").orEmpty(),
                    u.getQueryParameter("d")?.toIntOrNull() ?: 0
                )
                // формат потока запоминается: по нему «Скачать» копирует трек из кэша с правильным расширением
                AudioCache.noteExt(this@PlaybackService, id, OnlineStreams.quality, r.ext)
                return dataSpec.withUri(Uri.parse(r.url))
            } catch (e: Exception) {
                throw IOException("Нет аудиопотока", e)
            }
        }
    }

    /** Полный поток не найден: сообщаем приложению (оно покажет подсказку). */
    private fun markMissing(id: String) {
        OnlineStreams.fallbackId = id
        OnlineStreams.fallbackTick++
    }

    /** Пока играет текущий трек, заранее находим ссылки двух следующих онлайн-треков очереди (с учётом shuffle и повтора). */
    private fun prefetchNext(p: Player) {
        val tl = p.currentTimeline
        if (tl.isEmpty) return
        val cur = p.currentMediaItemIndex
        var i = p.nextMediaItemIndex
        val q = OnlineStreams.quality
        for (k in 0 until PREFETCH_AHEAD) {
            if (i == C.INDEX_UNSET || i < 0 || i >= p.mediaItemCount || i == cur) return
            val u = p.getMediaItemAt(i).localConfiguration?.uri
            if (u != null && u.scheme == OnlineApi.SCHEME) {
                val id = u.getQueryParameter("id").orEmpty()
                OnlineStreams.prefetch(
                    id,
                    u.getQueryParameter("a").orEmpty(),
                    u.getQueryParameter("t").orEmpty(),
                    u.getQueryParameter("d")?.toIntOrNull() ?: 0
                ) { AudioCache.fullExt(this@PlaybackService, id, q) != null }
            }
            i = tl.getNextWindowIndex(i, p.repeatMode, p.shuffleModeEnabled)
        }
    }

    @OptIn(UnstableApi::class)
    private fun mediaSourceFactory(): DefaultMediaSourceFactory {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(NpDownloader.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(12_000)
        val upstream = DefaultDataSource.Factory(this, http)
        val resolving = ResolvingDataSource.Factory(upstream, onlineResolver)
        // онлайн-треки идут через общий SimpleCache (до 1.5 ГБ), локальные и скачанные файлы напрямую, мимо кэша
        return DefaultMediaSourceFactory(this).setDataSourceFactory(AudioCache.dataSourceFactory(this, resolving, upstream))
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
                if (!hr) b.setAudioProcessors(arrayOf<AudioProcessor>(stereo, hpEq, punch))
                val inner: AudioSink = RearmAudioSink(b.build())
                if (!hr) return inner
                return HiResAudioSink(inner).also { hrSink = it }
            }
        }
        // Малый порог старта: песня начинает играть после первых 0.5 с, остальное догружается в фоне.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 500, 1_000)
            .build()
        val p = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory())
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
                mediaItem?.mediaId?.let { onlineTries.remove(it) }
                prefetchNext(p)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) prefetchNext(p)
            }

            override fun onPlayerError(error: PlaybackException) {
                // Онлайн-трек: ссылка могла устареть или поток не открылся. Дважды ищем заново, затем пропускаем трек.
                val cur = p.currentMediaItem
                if (cur != null && cur.localConfiguration?.uri?.scheme == OnlineApi.SCHEME && error.errorCode / 1000 == 2) {
                    val id = cur.mediaId
                    val n = onlineTries[id] ?: 0
                    if (n < 2) {
                        onlineTries[id] = n + 1
                        OnlineStreams.invalidate(id)
                        p.prepare()
                        return
                    }
                    onlineTries.remove(id)
                    markMissing(id)
                    if (p.hasNextMediaItem()) {
                        p.seekToNextMediaItem()
                        p.prepare()
                        p.play()
                    }
                    return
                }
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
        fx = if (hr) null else FxEngine(p, stereo, hpEq).also { it.start() }
        p.volume = 1f
        val sink = hrSink
        hrEngine = if (hr && sink != null) HiResEngine(this, p, sink).also { it.start() } else null
    }

    private fun unbindEngines() {
        fx?.release()
        fx = null
        hrEngine?.release()
        hrEngine = null
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        OnlineStreams.attach(this)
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
        // фоновая докачка кэша не должна жить дольше сервиса
        AudioCache.cancelFill()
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
        private const val PREFETCH_AHEAD = 2
    }
}
