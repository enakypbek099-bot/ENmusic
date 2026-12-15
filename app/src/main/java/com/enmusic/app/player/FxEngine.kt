package com.enmusic.app.player

import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.EnvironmentalReverb
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

private interface Leveler {
    fun release()
}

@RequiresApi(28)
private class DynLeveler(sessionId: Int) : Leveler {
    private val dp: DynamicsProcessing

    init {
        val cfg = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            2,
            false, 0,
            false, 0,
            false, 0,
            true
        ).build()
        dp = DynamicsProcessing(0, sessionId, cfg)
        val lim = DynamicsProcessing.Limiter(true, true, 0, 8f, 300f, 4f, -26f, 4f)
        dp.setLimiterAllChannelsTo(lim)
        dp.setEnabled(true)
    }

    override fun release() {
        try {
            dp.release()
        } catch (t: Throwable) {
        }
    }
}

private class LoudLeveler(sessionId: Int) : Leveler {
    private val le = LoudnessEnhancer(sessionId)

    init {
        le.setTargetGain(500)
        le.setEnabled(true)
    }

    override fun release() {
        try {
            le.release()
        } catch (t: Throwable) {
        }
    }
}

/**
 * Нативные эффекты Android поверх ExoPlayer:
 * Equalizer (тональность и тон), Virtualizer (виртуализатор), DynamicsProcessing / LoudnessEnhancer
 * (коррекция громкости), EnvironmentalReverb (реверберация), PlaybackParameters (скорость и тембр голоса).
 * Баланс, моно и ширину сцены делает StereoProcessor внутри аудио-цепочки ExoPlayer.
 */
@OptIn(UnstableApi::class)
class FxEngine(
    private val player: ExoPlayer,
    private val stereo: StereoProcessor,
    private val hpEq: HeadphoneEqProcessor
) {
    private var sid = 0
    private var eq: Equalizer? = null
    private var virt: Virtualizer? = null
    private var leveler: Leveler? = null
    private var rev: EnvironmentalReverb? = null
    private var auxOn = false
    private var last: FxState? = null
    private var bands: IntArray = IntArray(0)
    private var target: IntArray = IntArray(0)
    private var ramping = false
    private var releasing = false
    private val handler = Handler(Looper.getMainLooper())

    /** Уровни полос меняются плавно, малыми шагами: резкий скачок слышен как треск. */
    private val ramp = object : Runnable {
        override fun run() {
            val e = eq
            if (e == null) {
                ramping = false
                return
            }
            var moving = false
            try {
                for (b in bands.indices) {
                    if (b >= target.size) break
                    val cur = bands[b]
                    val tg = target[b]
                    if (cur == tg) continue
                    val next = cur + (tg - cur).coerceIn(-RAMP_STEP, RAMP_STEP)
                    e.setBandLevel(b.toShort(), next.toShort())
                    bands[b] = next
                    if (next != tg) moving = true
                }
            } catch (t: Throwable) {
            }
            if (moving) {
                handler.postDelayed(this, RAMP_MS)
            } else {
                ramping = false
                if (releasing) {
                    releasing = false
                    releaseEq()
                }
            }
        }
    }

    private fun startRamp() {
        if (!ramping) {
            ramping = true
            handler.post(ramp)
        }
    }

    private fun releaseEq() {
        try {
            eq?.release()
        } catch (t: Throwable) {
        }
        eq = null
        bands = IntArray(0)
        target = IntArray(0)
    }
    private var lastSpeed = 1f
    private var lastPitch = 1f

    private val listener = object : Player.Listener {
        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            bind(audioSessionId)
        }
    }

    fun start() {
        player.addListener(listener)
        bind(player.audioSessionId)
        AudioFx.attach(this)
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        ramping = false
        releasing = false
        AudioFx.attach(null)
        hpEq.setCurve(null, 0.0)
        player.removeListener(listener)
        freeSession()
        try {
            player.setAuxEffectInfo(AuxEffectInfo(AuxEffectInfo.NO_AUX_EFFECT_ID, 0f))
        } catch (t: Throwable) {
        }
        try {
            rev?.release()
        } catch (t: Throwable) {
        }
        rev = null
    }

    private fun freeSession() {
        try {
            eq?.release()
        } catch (t: Throwable) {
        }
        try {
            virt?.release()
        } catch (t: Throwable) {
        }
        leveler?.release()
        eq = null
        virt = null
        leveler = null
        bands = IntArray(0)
        target = IntArray(0)
        releasing = false
    }

    private fun bind(id: Int) {
        freeSession()
        sid = id
        if (id != 0) {
            virt = try {
                Virtualizer(0, id)
            } catch (t: Throwable) {
                null
            }
        }
        val s = last ?: AudioFx.state
        last = null
        apply(s)
    }

    fun apply(s: FxState) {
        val old = last
        last = s
        applyHp(s)
        // Быстрый путь: двигают точки эквалайзера наушников, меняется только кривая, остальное не трогаем.
        if (old != null && s.hpLive && old.hpLive &&
            old.copy(hpMode = s.hpMode, hpPreset = s.hpPreset, hpLo = s.hpLo, hpMid = s.hpMid, hpHi = s.hpHi) == s
        ) return
        applyEq(s)
        applyStereo(s)
        applyLeveler(s)
        applyReverb(s)
        applySpeed(s)
    }

    /** Эквалайзер наушников считает PCM-цепочка: цели уходят в процессор, он сам сглаживает их по сэмплам. */
    private fun applyHp(s: FxState) {
        if (s.hpLive && !HiRes.eqBypassed()) {
            hpEq.setCurve(HeadphoneEq.curveDb(HeadphoneEqProcessor.FREQS, s), if (HiRes.headroomOff()) 0.0 else HeadphoneEq.headroomDb(s))
        } else {
            hpEq.setCurve(null, 0.0)
        }
    }

    /** Профиль выхода сменился («Без экв./тона», «Без запаса Headroom»): пересчитать всё заново. */
    fun reapply() {
        val s = last ?: AudioFx.state
        last = null
        apply(s)
    }

    private fun applyEq(s: FxState) {
        if (!s.eqUser || HiRes.eqBypassed()) {
            if (eq != null) {
                // сначала плавно возвращаем полосы в ноль, потом освобождаем эффект
                releasing = true
                for (b in target.indices) target[b] = 0
                startRamp()
            }
            return
        }
        releasing = false
        if (eq == null && sid != 0) {
            eq = try {
                Equalizer(0, sid)
            } catch (t: Throwable) {
                null
            }
            bands = IntArray(0)
            target = IntArray(0)
        }
        val e = eq ?: return
        try {
            val n = e.numberOfBands.toInt()
            val range = e.bandLevelRange
            val lo = range[0].toInt()
            val hi = range[1].toInt()
            if (bands.size != n) {
                // новый эффект начинает с ровной линии и плавно доходит до нужных значений
                bands = IntArray(n)
                target = IntArray(n)
            }
            for (b in 0 until n) {
                val f = e.getCenterFreq(b.toShort()) / 1000.0
                val g = bandGain(f, s)
                target[b] = (g * 100.0).roundToInt().coerceIn(lo, hi)
            }
            e.setEnabled(true)
            startRamp()
        } catch (t: Throwable) {
        }
    }

    private fun applyStereo(s: FxState) {
        stereo.balance = s.bal / 100f
        stereo.mono = s.mono
        stereo.vocal = s.vocal
        stereo.width = when (s.vol) {
            1 -> 1.7f
            2 -> 0.35f
            else -> 1f
        }
    }

    private fun applyLeveler(s: FxState) {
        if (s.vc) {
            if (leveler == null && sid != 0) {
                leveler = try {
                    if (Build.VERSION.SDK_INT >= 28) DynLeveler(sid) else LoudLeveler(sid)
                } catch (t: Throwable) {
                    try {
                        LoudLeveler(sid)
                    } catch (t2: Throwable) {
                        null
                    }
                }
            }
        } else if (leveler != null) {
            leveler?.release()
            leveler = null
        }
    }

    private fun applyReverb(s: FxState) {
        val v = virt
        if (v != null) {
            try {
                val st = if (s.rvOn) (s.virt * 10f).roundToInt().coerceIn(0, 1000) else 0
                if (st > 0) {
                    v.setStrength(st.toShort())
                    v.setEnabled(true)
                } else {
                    v.setEnabled(false)
                }
            } catch (t: Throwable) {
            }
        }
        if (!s.rvOn) {
            if (auxOn) {
                try {
                    player.setAuxEffectInfo(AuxEffectInfo(AuxEffectInfo.NO_AUX_EFFECT_ID, 0f))
                } catch (t: Throwable) {
                }
                try {
                    rev?.setEnabled(false)
                } catch (t: Throwable) {
                }
                auxOn = false
            }
            return
        }
        var r = rev
        if (r == null) {
            r = try {
                EnvironmentalReverb(0, 0)
            } catch (t: Throwable) {
                null
            }
            rev = r
        }
        if (r == null) return
        try {
            val wet = sin(s.mix / 100.0 * PI / 2.0) * 10.0.pow(s.gain / 20.0) * 1.4
            val lvl = if (wet < 0.001) -9000 else (2000.0 * log10(wet)).roundToInt().coerceIn(-9000, 2000)
            r.setRoomLevel(0)
            r.setRoomHFLevel((if (s.tone < 0f) s.tone * 10f else 0f).roundToInt().coerceIn(-9000, 0).toShort())
            r.setDecayTime((s.decay * 1000f).roundToInt().coerceIn(100, 20000))
            r.setDecayHFRatio((1000f + s.tone * 6f).roundToInt().coerceIn(100, 2000).toShort())
            r.setReflectionsLevel((lvl - 300).coerceIn(-9000, 1000).toShort())
            r.setReflectionsDelay(s.pre.roundToInt().coerceIn(0, 300))
            r.setReverbLevel(lvl.toShort())
            r.setReverbDelay((s.size * 0.4f).roundToInt().coerceIn(0, 100))
            r.setDiffusion((400f + s.width * 6f).roundToInt().coerceIn(0, 1000).toShort())
            r.setDensity((300f + s.size * 7f).roundToInt().coerceIn(0, 1000).toShort())
            r.setEnabled(true)
            if (!auxOn) {
                player.setAuxEffectInfo(AuxEffectInfo(r.id, 1f))
                auxOn = true
            }
        } catch (t: Throwable) {
        }
    }

    private fun applySpeed(s: FxState) {
        val speed = 3.0.pow(s.sp / 3.0).toFloat()
        val pitch = 2.0.pow(s.vo * 1.2 / 12.0).toFloat()
        if (abs(speed - lastSpeed) > 1e-4f || abs(pitch - lastPitch) > 1e-4f) {
            lastSpeed = speed
            lastPitch = pitch
            player.playbackParameters = PlaybackParameters(speed, pitch)
        }
    }

    private fun bandGain(f: Double, s: FxState): Double {
        val l = ln(f) / ln(2.0)
        val sh = (ln(f / 1000.0) / ln(2.0) / 4.5).coerceIn(-1.0, 1.0)
        val tx = s.tx.toDouble()
        val ty = s.ty.toDouble()
        val up = ty * 7.0 * smooth((l - 11.0) / 2.0)
        val down = -ty * 7.0 * (1.0 - smooth((l - 5.9) / 2.1))
        val kc = if (s.vol == 1) 0.47 else 0.32
        val pad = (tx * 7.0 * sh + (if (ty > 0.0) up else down)) * kc * NATIVE_K
        val wl = 1.0 / (1.0 + (f / 180.0) * (f / 180.0))
        val wh = 1.0 / (1.0 + (5000.0 / f) * (5000.0 / f))
        return pad + s.tl / 100.0 * 9.0 * wl + s.th / 100.0 * 9.0 * wh
    }

    private fun smooth(x: Double): Double {
        val c = x.coerceIn(0.0, 1.0)
        return c * c * (3.0 - 2.0 * c)
    }

    companion object {
        // В HTML тональность строится из 64 узких перекрывающихся полос, в Android их обычно 5:
        // коэффициент возвращает общую силу эффекта примерно к исходной.
        private const val NATIVE_K = 2.2
        private const val RAMP_STEP = 40
        private const val RAMP_MS = 10L
    }
}
