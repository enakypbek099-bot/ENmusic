package com.enmusic.app.player

import android.content.Context
import android.content.SharedPreferences
import android.media.audiofx.Equalizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** Состояние функции Mixing: переключатель в настройках и признак идущего сведения. */
object Mixing {
    var on by mutableStateOf(false)
        private set
    var active by mutableStateOf(false)
        internal set
    var activeId by mutableStateOf<String?>(null)
        internal set

    private var prefs: SharedPreferences? = null

    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences("enmusic_fx", Context.MODE_PRIVATE)
        prefs = p
        on = p.getBoolean("mx_on", false)
    }

    fun toggle() {
        on = !on
        prefs?.edit()?.putBoolean("mx_on", on)?.apply()
    }
}

/**
 * Mixing: за последние 15 секунд песня сводится со следующей.
 * Следующий трек стартует на втором ExoPlayer, громкости меняются по кривым из HTML
 * (уходящая: cos, приходящая: sin), у приходящей фильтр открывается через Equalizer.
 * В конце основной плеер переходит на следующий трек в той же позиции, и второй плеер освобождается.
 */
@OptIn(UnstableApi::class)
class MixEngine(private val ctx: Context, private val main: ExoPlayer) {
    private val handler = Handler(Looper.getMainLooper())
    private var sec: ExoPlayer? = null
    private var eq: Equalizer? = null
    private var eqLevels = ShortArray(0)
    private var eqFreqs = DoubleArray(0)
    private var eqLo = 0
    private var phase = 0
    private var nextIdx = C.INDEX_UNSET
    private var fromId: String? = null
    private var blockedId: String? = null
    private var mixLen = MIX_MS
    private var lastPos = 0L
    private var lastWall = 0L
    private var handoffAt = 0L
    private var readyAt = 0L
    private var secFailed = false
    private var seeked = false
    private var lastSeekAt = 0L

    /**
     * Перемотку и автопереход main-плеера ловим событиями, а не догадкой по позиции.
     * Собственный seek в startHandoff сюда не попадает: к этому моменту phase уже 2.
     */
    private val mainListener = object : Player.Listener {
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            ) {
                lastSeekAt = SystemClock.elapsedRealtime()
                if (phase == 1) seeked = true
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // Трек сменился сам или пользователем, пока шло сведение: сразу вернуть громкость.
            if (phase == 1) abort()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            try {
                step()
            } catch (t: Throwable) {
                abort()
            }
            handler.postDelayed(this, 50L)
        }
    }

    fun start() {
        Mixing.init(ctx)
        main.addListener(mainListener)
        handler.post(tick)
    }

    fun release() {
        handler.removeCallbacks(tick)
        main.removeListener(mainListener)
        abort()
        restoreVolume()
    }

    /** Громкость main-плеера принадлежит MixEngine: вне сведения она всегда 1. */
    private fun restoreVolume() {
        if (phase == 0 && main.volume != 1f) main.volume = 1f
    }

    private fun step() {
        if (!Mixing.on || AudioFx.state.hr) {
            if (phase != 0) abort()
            restoreVolume()
            return
        }
        when (phase) {
            0 -> {
                restoreVolume()
                idle()
            }
            1 -> mixing()
            2 -> handoff()
        }
    }

    private fun idle() {
        val id = main.currentMediaItem?.mediaId ?: return
        analyze(main.currentMediaItem)
        val nxt = main.nextMediaItemIndex
        if (nxt != C.INDEX_UNSET && nxt != main.currentMediaItemIndex) {
            analyze(main.getMediaItemAt(nxt))
        }
        val dur = main.duration
        if (dur == C.TIME_UNSET || dur <= 0L) return
        val pos = main.currentPosition
        val speed = main.playbackParameters.speed.coerceAtLeast(0.1f)
        val rem = ((dur - pos) / speed).toLong()
        val blocked = blockedId
        if (blocked != null) {
            if (blocked != id || rem > MIX_MS + 2000L) blockedId = null else return
        }
        if (!main.isPlaying || main.mediaItemCount < 2 || pos < 4000L) return
        if (SystemClock.elapsedRealtime() - lastSeekAt < SEEK_SETTLE_MS) return
        val next = main.nextMediaItemIndex
        if (next == C.INDEX_UNSET || next == main.currentMediaItemIndex) return
        if (rem > MIX_MS || rem <= 3000L) return
        begin(id, next, rem)
    }

    private fun analyze(item: MediaItem?) {
        val uri = item?.localConfiguration?.uri?.toString() ?: return
        BeatAnalyzer.request(ctx, item.mediaId, uri)
    }

    private fun begin(id: String, next: Int, rem: Long) {
        val item = main.getMediaItemAt(next)
        val p = ExoPlayer.Builder(ctx)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                false
            )
            .build()
        secFailed = false
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                secFailed = true
            }
        })
        p.volume = 0f
        p.playbackParameters = main.playbackParameters
        p.setMediaItem(item)
        p.prepare()
        p.playWhenReady = true
        sec = p
        setupEq(p)
        nextIdx = next
        fromId = id
        mixLen = minOf(MIX_MS, rem).coerceAtLeast(1L)
        lastPos = main.currentPosition
        lastWall = SystemClock.elapsedRealtime()
        seeked = false
        phase = 1
        Mixing.activeId = id
        Mixing.active = true
    }

    private fun mixing() {
        val s = sec
        if (s == null || secFailed) {
            abort()
            return
        }
        if (seeked) {
            // Пользователь перемотал внутри окна сведения: сведение отменяется, трек доигрывает сам.
            abort()
            return
        }
        val id = main.currentMediaItem?.mediaId
        if (id == null || id != fromId || main.playbackState == Player.STATE_IDLE) {
            abort()
            return
        }
        val dur = main.duration
        if (dur == C.TIME_UNSET || dur <= 0L) {
            abort()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val pos = main.currentPosition
        val speed = main.playbackParameters.speed.coerceAtLeast(0.1f)
        if (!main.playWhenReady || main.playbackState == Player.STATE_BUFFERING) {
            if (s.playWhenReady) s.playWhenReady = false
            lastPos = pos
            lastWall = now
            return
        }
        if (!s.playWhenReady) s.playWhenReady = true
        val expected = lastPos + ((now - lastWall) * speed).toLong()
        if (abs(pos - expected) > 1500L) {
            abort()
            return
        }
        lastPos = pos
        lastWall = now

        val rem = (dur - pos) / speed
        val p = (1.0 - rem / mixLen).coerceIn(0.0, 1.0)
        if (p >= 0.97 || main.playbackState == Player.STATE_ENDED) {
            startHandoff(s)
            return
        }
        main.volume = cos(clamp01((p - 0.08) / 0.92) * PI / 2.0).toFloat()
        s.volume = sin(clamp01(p / 0.75) * PI / 2.0).toFloat()
        stepEq(p)
    }

    private fun startHandoff(s: ExoPlayer) {
        val target = s.currentPosition + 150L
        // Сначала фаза и флаги, потом seek: событие SEEK от собственного перехода не должно отменять сведение.
        Mixing.active = false
        Mixing.activeId = null
        handoffAt = SystemClock.elapsedRealtime()
        readyAt = 0L
        phase = 2
        main.volume = 0f
        main.seekTo(nextIdx, target)
        if (!main.playWhenReady) main.playWhenReady = true
    }

    private fun handoff() {
        val s = sec
        if (s == null) {
            finish()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!main.playWhenReady) {
            if (s.playWhenReady) s.playWhenReady = false
            return
        }
        if (!s.playWhenReady) s.playWhenReady = true
        if (readyAt == 0L && main.playbackState == Player.STATE_READY) {
            readyAt = now
        }
        if (readyAt != 0L) {
            val f = ((now - readyAt) / 160.0).coerceIn(0.0, 1.0).toFloat()
            main.volume = f
            s.volume = 1f - f
            if (f >= 1f) {
                finish()
                return
            }
        }
        if (now - handoffAt > 3000L) finish()
    }

    private fun finish() {
        main.volume = 1f
        freeSec()
        phase = 0
        blockedId = null
        Mixing.active = false
        Mixing.activeId = null
    }

    private fun abort() {
        if (phase == 0 && sec == null) return
        val id = main.currentMediaItem?.mediaId
        try {
            main.volume = 1f
        } catch (t: Throwable) {
        }
        freeSec()
        blockedId = if (phase == 1) id else null
        phase = 0
        Mixing.active = false
        Mixing.activeId = null
    }

    private fun freeSec() {
        try {
            eq?.release()
        } catch (t: Throwable) {
        }
        eq = null
        try {
            sec?.release()
        } catch (t: Throwable) {
        }
        sec = null
    }

    private fun setupEq(p: ExoPlayer) {
        eq = null
        try {
            val e = Equalizer(0, p.audioSessionId)
            val n = e.numberOfBands.toInt()
            eqLo = e.bandLevelRange[0].toInt()
            eqFreqs = DoubleArray(n) { e.getCenterFreq(it.toShort()) / 1000.0 }
            eqLevels = ShortArray(n) { Short.MIN_VALUE }
            e.setEnabled(true)
            eq = e
            stepEq(0.0)
        } catch (t: Throwable) {
            eq = null
        }
    }

    /** Фильтр приходящей песни: lowpass 600 Гц открывается до 22 кГц, highpass 280 Гц закрывается до 10 Гц. */
    private fun stepEq(p: Double) {
        val e = eq ?: return
        try {
            val lp = 600.0 * (22000.0 / 600.0).pow(clamp01(p / 0.7))
            val hp = 280.0 * (10.0 / 280.0).pow(clamp01((p - 0.38) / 0.37))
            for (b in eqFreqs.indices) {
                val f = eqFreqs[b]
                var db = 0.0
                if (f > lp) db -= 12.0 * ln(f / lp) / ln(2.0)
                if (f < hp) db -= 12.0 * ln(hp / f) / ln(2.0)
                val mb = (db * 100.0).roundToInt().coerceIn(eqLo, 0)
                if (abs(eqLevels[b] - mb) >= 100) {
                    e.setBandLevel(b.toShort(), mb.toShort())
                    eqLevels[b] = mb.toShort()
                }
            }
        } catch (t: Throwable) {
        }
    }

    private fun clamp01(v: Double): Double = v.coerceIn(0.0, 1.0)

    companion object {
        private const val MIX_MS = 15000L
        private const val SEEK_SETTLE_MS = 2000L
    }
}
