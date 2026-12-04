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
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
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
 * Mixing в духе AutoMix: переход считается по анализу треков (BeatAnalyzer) и плану MixPlanner.
 *
 * Два режима:
 * - DJ: темпы близки (plan.dj) и гармония совместима (plan.harm >= HARM_MIN). Сведение идёт по сетке ударов:
 *   второй плеер стартует с позиции plan.bPre, его скорость на время сведения равна скорости основного плеера
 *   на plan.q (тональность не меняется), бас и середина входящего трека открываются только когда уходящий уже спадает.
 *   После передачи управления main темп плавно возвращается к исходному за 7 секунд.
 * - Короткий чистый переход (2–3,5 с): сетка ещё не готова, темп или гармония не совпадают.
 *   Тишина в конце текущего (plan.aEnd) и в начале следующего (audStart / bPre) обрезается, биты не накладываются.
 *
 * При перемотке сведение отменяется, громкость и скорость основного плеера всегда возвращаются в норму.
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
    private var lastPos = 0L
    private var lastWall = 0L
    private var handoffAt = 0L
    private var readyAt = 0L
    private var secFailed = false
    private var seeked = false
    private var lastSeekAt = 0L

    // План текущего сведения (секунды по шкале трека).
    private var dj = false
    private var tStart = 0.0
    private var tEnd = 0.0
    private var bAtStart = 0.0
    private var mainRate = 1.0
    private var secRate = 1.0
    private var secStarted = false
    private var lastSyncAt = 0L
    private var handoffLat = 400L
    private var seekAt = 0L
    private var fixes = 0

    // Возврат темпа main после передачи управления.
    private var speedTouched = false
    private var rampOn = false
    private var rampFrom = 1.0
    private var rampAt = 0L
    private var lastRampSet = 0L

    private class Decision(
        val dj: Boolean,
        val tStart: Double,
        val tEnd: Double,
        val bStart: Double,
        val bAtStart: Double,
        val secRate: Double,
        val prep: Double
    )

    /**
     * Перемотку и смену трека main-плеера ловим событиями, а не догадкой по позиции.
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
            // Трек сменился сам или пользователем: сведение отменяется, темп возвращается сразу.
            if (phase == 1) abort() else if (phase == 0) endRamp()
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
        endRamp()
        restoreVolume()
    }

    /** Громкость main-плеера принадлежит MixEngine: вне сведения она всегда 1. */
    private fun restoreVolume() {
        if (phase == 0 && main.volume != 1f) main.volume = 1f
    }

    private fun baseSpeed(): Double = 3.0.pow(AudioFx.state.sp / 3.0)

    private fun setMainSpeed(sp: Double) {
        val cur = main.playbackParameters
        if (abs(cur.speed - sp) > 0.0005) main.playbackParameters = PlaybackParameters(sp.toFloat(), cur.pitch)
    }

    /** Немедленно вернуть исходный темп main (если MixEngine его менял). */
    private fun endRamp() {
        rampOn = false
        if (!speedTouched) return
        speedTouched = false
        if (!AudioFx.state.hr) setMainSpeed(baseSpeed())
    }

    private fun tickRamp() {
        if (!rampOn) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRampSet < RAMP_STEP_MS) return
        lastRampSet = now
        val base = baseSpeed()
        val t = ((now - rampAt) / RAMP_MS.toDouble()).coerceIn(0.0, 1.0)
        val k = t * t * (3.0 - 2.0 * t)
        setMainSpeed(rampFrom + (base - rampFrom) * k)
        if (t >= 1.0) {
            rampOn = false
            speedTouched = false
            setMainSpeed(base)
        }
    }

    private fun step() {
        if (!Mixing.on || AudioFx.state.hr) {
            if (phase != 0) abort()
            endRamp()
            restoreVolume()
            return
        }
        when (phase) {
            0 -> {
                restoreVolume()
                tickRamp()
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
        val durMs = main.duration
        if (durMs == C.TIME_UNSET || durMs <= 0L) return
        val posMs = main.currentPosition
        var r = main.playbackParameters.speed.toDouble().coerceAtLeast(0.1)
        val remS = (durMs - posMs) / 1000.0 / r
        val blocked = blockedId
        if (blocked != null) {
            if (blocked != id || remS > ARM_S) blockedId = null else return
        }
        if (!main.isPlaying || main.mediaItemCount < 2 || posMs < 4000L) return
        if (SystemClock.elapsedRealtime() - lastSeekAt < SEEK_SETTLE_MS) return
        val next = main.nextMediaItemIndex
        if (next == C.INDEX_UNSET || next == main.currentMediaItemIndex) return
        if (remS > ARM_S) return
        if (rampOn || speedTouched) {
            endRamp()
            r = main.playbackParameters.speed.toDouble().coerceAtLeast(0.1)
        }
        val posS = posMs / 1000.0
        val d = decide(id, main.getMediaItemAt(next), durMs / 1000.0, posS, r) ?: return
        if (posS < d.tStart - d.prep * r) return
        if (posS >= d.tEnd - 0.5) return
        begin(id, next, d, r)
    }

    private fun analyze(item: MediaItem?) {
        val uri = item?.localConfiguration?.uri?.toString() ?: return
        BeatAnalyzer.request(ctx, item.mediaId, uri)
    }

    /**
     * Выбор режима и времён перехода. null: переход не нужен (слишком мало времени), трек доиграет сам.
     */
    private fun decide(id: String, next: MediaItem, durS: Double, posS: Double, r: Double): Decision? {
        val a = BeatAnalyzer.get(id)
        val b = BeatAnalyzer.get(next.mediaId)
        val p = MixPlanner.plan(a, b, durS, posS, r)
        val ready = a != null && b != null

        if (ready && p.dj && p.harm >= HARM_MIN) {
            val rt = r * p.q
            MixPlanner.target(p, rt, MixPlanner.LEAD)
            if (p.aEnd <= durS + 0.5 && p.aEnd - p.aStart >= 2.0) {
                return Decision(true, p.aStart, p.aEnd, p.bPre, p.bT, rt, MixPlanner.LEAD)
            }
        }

        // Короткий чистый переход: конец A обрезан по plan.aEnd, начало B по audStart.
        val tEnd = min(p.aEnd, durS)
        var len = if (ready) SHORT_MIN_S + (SHORT_MAX_S - SHORT_MIN_S) * p.harm.coerceIn(0.0, 1.0) else SHORT_DEF_S
        val maxLen = (tEnd - (posS + SHORT_PREP_S * r)) / r
        if (len > maxLen) len = maxLen
        if (len < SHORT_VIABLE_S) return null
        val bPre = if (b != null && b.audStart > 0.15) max(0.0, b.audStart - 0.05)
        else if (b != null && b.beat0 > 0 && b.beat0 < 2) b.beat0
        else 0.0
        return Decision(false, tEnd - len * r, tEnd, bPre, bPre, r, SHORT_PREP_S)
    }

    private fun begin(id: String, next: Int, d: Decision, r: Double) {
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
        p.playbackParameters = PlaybackParameters(d.secRate.toFloat(), main.playbackParameters.pitch)
        p.setMediaItem(item, (d.bStart * 1000.0).toLong())
        p.prepare()
        // DJ: второй плеер играет в тишине заранее (запас LEAD), короткий режим: ждёт готовым и стартует в начале перехода.
        p.playWhenReady = d.dj
        sec = p
        setupEq(p)
        nextIdx = next
        fromId = id
        dj = d.dj
        tStart = d.tStart
        tEnd = d.tEnd
        bAtStart = d.bAtStart
        mainRate = r
        secRate = d.secRate
        secStarted = d.dj
        lastPos = main.currentPosition
        lastWall = SystemClock.elapsedRealtime()
        lastSyncAt = 0L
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
            // Пользователь перемотал: сведение отменяется, трек доигрывает сам.
            abort()
            return
        }
        val id = main.currentMediaItem?.mediaId
        if (id == null || id != fromId || main.playbackState == Player.STATE_IDLE) {
            abort()
            return
        }
        val durMs = main.duration
        if (durMs == C.TIME_UNSET || durMs <= 0L) {
            abort()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val posMs = main.currentPosition
        val speed = main.playbackParameters.speed.toDouble().coerceAtLeast(0.1)
        if (!main.playWhenReady || main.playbackState == Player.STATE_BUFFERING) {
            if (s.playWhenReady) s.playWhenReady = false
            lastPos = posMs
            lastWall = now
            return
        }
        val expected = lastPos + ((now - lastWall) * speed).toLong()
        if (abs(posMs - expected) > 1500L) {
            abort()
            return
        }
        lastPos = posMs
        lastWall = now

        val posS = posMs / 1000.0
        val tw = max(0.1, tEnd - tStart)
        val p = (posS - tStart) / tw
        if (p >= 0.97 || main.playbackState == Player.STATE_ENDED) {
            startHandoff(s)
            return
        }
        if (secStarted && !s.playWhenReady) s.playWhenReady = true
        if (p < 0.0) {
            // Подготовка: звучит только main. Короткий режим: sec стартует за 0,1 с до начала перехода.
            if (!dj && !secStarted && posS >= tStart - 0.1 * speed && s.playbackState == Player.STATE_READY) {
                s.playWhenReady = true
                secStarted = true
            }
            // Пока sec беззвучен, его можно перематывать без риска для слуха.
            if (dj) syncSec(s, posS, now, false)
            return
        }
        if (!secStarted) {
            s.playWhenReady = true
            secStarted = true
        }
        if (p > READY_DEADLINE_P && s.playbackState != Player.STATE_READY) {
            // Второй плеер так и не готов, а main ещё не затихал: отказываемся от перехода без рывка громкости.
            if (p < FADE_OUT_FROM_P) {
                abort()
                return
            }
        }
        if (dj) syncSec(s, posS, now, true)
        applyCurves(s, p)
    }

    /**
     * Тихая фаза (audible = false): при расхождении > SYNC_SEEK_MS можно сделать seekTo.
     * Слышимая фаза (audible = true): seekTo запрещён, расхождение гасится мягкой подстройкой
     * скорости sec (до ±3%, тональность не меняется).
     */
    private fun syncSec(s: ExoPlayer, posS: Double, now: Long, audible: Boolean) {
        if (s.playbackState != Player.STATE_READY || !s.playWhenReady) return
        val want = (bAtStart + (posS - tStart) / mainRate * secRate) * 1000.0
        val err = want - s.currentPosition
        if (!audible) {
            if (now - lastSyncAt < 1200L) return
            lastSyncAt = now
            if (abs(err) > SYNC_SEEK_MS) s.seekTo((want + 40.0).toLong().coerceAtLeast(0L))
            return
        }
        if (now - lastSyncAt < 400L) return
        lastSyncAt = now
        val trim = if (abs(err) < SYNC_DEADBAND_MS) 0.0
        else (err / 1500.0).coerceIn(-SYNC_MAX_TRIM, SYNC_MAX_TRIM)
        setSecSpeed(s, secRate * (1.0 + trim))
    }

    private fun setSecSpeed(s: ExoPlayer, sp: Double) {
        val cur = s.playbackParameters
        if (abs(cur.speed - sp) > 0.001) s.playbackParameters = PlaybackParameters(sp.toFloat(), cur.pitch)
    }

    /** Кривые громкости: уходящий держится дольше, входящий нарастает, его бас и середина открываются позже. */
    private fun applyCurves(s: ExoPlayer, p: Double) {
        if (dj) {
            main.volume = cos(clamp01((p - 0.25) / 0.75) * PI / 2.0).toFloat()
            s.volume = sin(clamp01(p / 0.75) * PI / 2.0).toFloat()
        } else {
            main.volume = cos(clamp01((p - FADE_OUT_FROM_P) / (1.0 - FADE_OUT_FROM_P)) * PI / 2.0).toFloat()
            s.volume = sin(clamp01(p / 0.80) * PI / 2.0).toFloat()
        }
        stepEq(p)
    }

    private fun startHandoff(s: ExoPlayer) {
        val rt = secRate
        setSecSpeed(s, rt) // убрать подстройку, дальше sec идёт с номинальным темпом
        val target = s.currentPosition + (handoffLat * rt).toLong()
        // Сначала фаза и флаги, потом seek: событие SEEK от собственного перехода не должно отменять сведение.
        Mixing.active = false
        Mixing.activeId = null
        val now = SystemClock.elapsedRealtime()
        handoffAt = now
        seekAt = now
        readyAt = 0L
        fixes = 0
        phase = 2
        main.volume = 0f
        if (abs(rt - main.playbackParameters.speed) > 0.0005) {
            speedTouched = true
            setMainSpeed(rt)
        }
        main.seekTo(nextIdx, target)
        if (!main.playWhenReady) main.playWhenReady = true
    }

    /**
     * main грузится в тишине, sec играет. Когда main готов, сверяем позиции. Если main отстал/убежал
     * больше чем на HANDOFF_TOL_MS, подтягиваем его (до 2 раз), пока он ещё беззвучен.
     * Кроссфейд начинается только после совпадения. Громкость main гарантированно возвращается
     * в 1 по таймауту HANDOFF_MAX_MS (finish()) или при любой ошибке (abort() в tick).
     */
    private fun handoff() {
        val s = sec
        if (s == null) {
            finish()
            return
        }
        val st = main.playbackState
        if (main.currentMediaItemIndex != nextIdx || st == Player.STATE_IDLE || st == Player.STATE_ENDED) {
            finish()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!main.playWhenReady) {
            if (s.playWhenReady) s.playWhenReady = false
            handoffAt = now
            seekAt = now
            return
        }
        if (!s.playWhenReady) s.playWhenReady = true
        val rt = secRate
        if (readyAt == 0L && st == Player.STATE_READY && now - seekAt > 40L) {
            handoffLat = (handoffLat + (now - seekAt).coerceIn(80L, 1500L)) / 2
            val drift = s.currentPosition - main.currentPosition
            if (abs(drift) > HANDOFF_TOL_MS && fixes < 2 &&
                s.playbackState == Player.STATE_READY &&
                now - handoffAt < HANDOFF_MAX_MS - 1200L
            ) {
                fixes++
                seekAt = now
                main.seekTo(s.currentPosition + (handoffLat * rt).toLong().coerceAtLeast(0L))
                return
            }
            readyAt = now
        }
        if (readyAt != 0L) {
            val f = ((now - readyAt) / XFADE_MS).coerceIn(0.0, 1.0).toFloat()
            main.volume = f
            s.volume = 1f - f
            if (f >= 1f) {
                finish()
                return
            }
        }
        if (now - handoffAt > HANDOFF_MAX_MS) finish()
    }

    private fun finish() {
        main.volume = 1f
        freeSec()
        phase = 0
        blockedId = null
        Mixing.active = false
        Mixing.activeId = null
        if (speedTouched) {
            val base = baseSpeed()
            if (abs(secRate - base) > 0.004) {
                // Темп main плавно возвращается к исходному за RAMP_MS.
                rampOn = true
                rampFrom = secRate
                rampAt = SystemClock.elapsedRealtime()
                lastRampSet = 0L
            } else {
                speedTouched = false
                setMainSpeed(base)
            }
        }
    }

    private fun abort() {
        if (phase == 0 && sec == null) return
        val id = main.currentMediaItem?.mediaId
        try {
            main.volume = 1f
        } catch (t: Throwable) {
        }
        try {
            endRamp()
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

    /**
     * Частотное разделение входящего трека: бас закрыт, пока уходящий не начал спадать, середина (вокал) открывается
     * позже, верх приходит первым. Закрытые уровни ограничены диапазоном Equalizer.
     */
    private fun stepEq(p: Double) {
        val e = eq ?: return
        try {
            val lo0 = if (dj) 0.40 else 0.35
            val lo1 = if (dj) 0.70 else 0.75
            val mi0 = if (dj) 0.30 else 0.20
            val mi1 = if (dj) 0.70 else 0.70
            val hi1 = if (dj) 0.35 else 0.30
            val floorDb = eqLo / 100.0
            val gl = floorDb * (1.0 - smooth((p - lo0) / (lo1 - lo0)))
            val gm = max(floorDb, -10.0) * (1.0 - smooth((p - mi0) / (mi1 - mi0)))
            val gh = max(floorDb, -8.0) * (1.0 - smooth(p / hi1))
            for (b in eqFreqs.indices) {
                val f = eqFreqs[b]
                val lw = 1.0 / (1.0 + (f / 220.0).pow(4))
                val hw = 1.0 / (1.0 + (3500.0 / f).pow(4))
                val mw = max(0.0, 1.0 - lw - hw)
                val db = (lw * gl + mw * gm + hw * gh) / (lw + mw + hw)
                val mb = (db * 100.0).roundToInt().coerceIn(eqLo, 0)
                if (abs(eqLevels[b] - mb) >= 100 || (mb == 0 && eqLevels[b].toInt() != 0)) {
                    e.setBandLevel(b.toShort(), mb.toShort())
                    eqLevels[b] = mb.toShort()
                }
            }
        } catch (t: Throwable) {
        }
    }

    private fun clamp01(v: Double): Double = v.coerceIn(0.0, 1.0)

    private fun smooth(x: Double): Double {
        val c = clamp01(x)
        return c * c * (3.0 - 2.0 * c)
    }

    companion object {
        private const val SEEK_SETTLE_MS = 2000L

        /** За сколько секунд до конца трека начинается расчёт перехода. */
        private const val ARM_S = 45.0

        /** Минимальная гармоническая близость для длинного DJ-сведения (косинус хроматических профилей, 0..1). */
        private const val HARM_MIN = 0.72

        private const val SHORT_MIN_S = 2.0
        private const val SHORT_MAX_S = 3.5
        private const val SHORT_DEF_S = 3.0
        private const val SHORT_VIABLE_S = 1.2
        private const val SHORT_PREP_S = 1.0

        /** До этой доли перехода второй плеер обязан быть готов, иначе переход отменяется. */
        private const val READY_DEADLINE_P = 0.08
        private const val FADE_OUT_FROM_P = 0.10

        /** Тихая фаза: порог для seekTo у sec. */
        private const val SYNC_SEEK_MS = 120.0

        /** Слышимая фаза: мёртвая зона и предел подстройки скорости (без seekTo). */
        private const val SYNC_DEADBAND_MS = 25.0
        private const val SYNC_MAX_TRIM = 0.03

        /** Допустимое расхождение main и sec перед кроссфейдом при передаче. */
        private const val HANDOFF_TOL_MS = 70L
        private const val HANDOFF_MAX_MS = 4000L
        private const val XFADE_MS = 160.0

        private const val RAMP_MS = 7000L
        private const val RAMP_STEP_MS = 250L
    }
}
