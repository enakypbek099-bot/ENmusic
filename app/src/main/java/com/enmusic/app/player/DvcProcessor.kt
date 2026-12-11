package com.enmusic.app.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * DVC (Direct Volume Control): громкостью управляет приложение, а не системный микшер.
 *
 * Вход и выход: Float 32. Все расчёты внутри в Double (64 бит).
 * Порядок обработки на каждый кадр:
 * 1) тонкомпенсация на малых шагах (две полки RBJ: НЧ 110 Гц и ВЧ 7,5 кГц, плавно уходят в ноль к шагу 12);
 * 2) цифровое усиление по шагу 0..30 (сглаживается 15 мс, без щелчков);
 * 3) медленный подъём тихих деталей на шагах 1..6 (RMS 300 мс, без нелинейных искажений);
 * 4) Lookahead True Peak лимитер -0.3 dBFS: оценка пика с 4x передискретизацией (12 отводов),
 *    скользящий минимум + скользящее среднее (плавная атака 4 мс), двойной релиз 60 и 600 мс;
 * 5) мягкое колено у потолка и жёсткая страховка 0.99.
 *
 * Задержка лимитера компенсируется: первые кадры не выдаются, хвост выдаётся при конце потока,
 * поэтому длина потока на выходе равна длине на входе.
 *
 * enabled читается при настройке цепочки: false значит, что процессор неактивен и звук идёт мимо него.
 */
@OptIn(UnstableApi::class)
class DvcProcessor : BaseAudioProcessor() {

    /** Читается при настройке цепочки. Смена требует перезапуска плеера. */
    @Volatile
    var enabled = false

    /** Шаг 0..30, меняется на лету. */
    @Volatile
    var step = DEFAULT_STEP

    /** Заглушка без потери шага. */
    @Volatile
    var muted = false

    private var ready = false
    private var ch = 2
    private var rate = 44100
    private var frameBytes = 8

    // Лимитер: окно атаки, полная задержка, ёмкость очереди минимума.
    private var look = 1
    private var dly = 1
    private var qCap = 2

    private var gainK = 0.0
    private var envK = 0.0
    private var liftK = 0.0
    private var relF = 0.0
    private var relS = 0.0

    // Усиление и подъём тихих деталей.
    private var gt = 0.0
    private var gl = 0.0
    private var env = 0.0
    private var liftG = 1.0
    private var liftTgt = 1.0
    private var liftMax = 0.0
    private var liftCnt = 0

    // Тонкомпенсация.
    private var lo = Shelf(2)
    private var hi = Shelf(2)
    private var curBass = 0.0
    private var curTreb = 0.0
    private var setBass = Double.NaN
    private var setTreb = Double.NaN
    private var toneOn = false

    // Рабочие буферы кадра, история для оценки True Peak и линия задержки.
    private var xs = DoubleArray(2)
    private var ys = DoubleArray(2)
    private var fh = Array(2) { DoubleArray(TP_TAPS * 2) }
    private var fp = 0
    private var dl = Array(2) { DoubleArray(1) }
    private var dp = 0

    // Скользящий минимум (монотонная очередь) и скользящее среднее.
    private var qv = DoubleArray(2)
    private var qi = LongArray(2)
    private var qh = 0
    private var qn = 0
    private var tickN = 0L
    private var ma = DoubleArray(1)
    private var mp = 0
    private var msum = 1.0
    private var gF = 1.0
    private var gS = 1.0

    private var primeLeft = 0
    private var inFlight = 0L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (!enabled) {
            ready = false
            return AudioFormat.NOT_SET
        }
        if (inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        ch = max(1, inputAudioFormat.channelCount)
        rate = if (inputAudioFormat.sampleRate > 0) inputAudioFormat.sampleRate else 44100
        frameBytes = 4 * ch
        look = max(16, round(rate * LOOKAHEAD_S).toInt())
        dly = TP_HALF + look - 1
        qCap = look + 1
        gainK = 1.0 - exp(-1.0 / (rate * 0.015))
        envK = 1.0 - exp(-1.0 / (rate * 0.300))
        liftK = 1.0 - exp(-1.0 / (rate * 0.250))
        relF = 1.0 - exp(-1.0 / (rate * 0.060))
        relS = 1.0 - exp(-1.0 / (rate * 0.600))
        xs = DoubleArray(ch)
        ys = DoubleArray(ch)
        fh = Array(ch) { DoubleArray(TP_TAPS * 2) }
        dl = Array(ch) { DoubleArray(dly) }
        qv = DoubleArray(qCap)
        qi = LongArray(qCap)
        ma = DoubleArray(look)
        lo = Shelf(ch)
        hi = Shelf(ch)
        ready = true
        return inputAudioFormat
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onFlush() {
        if (ready) resetState()
    }

    override fun onReset() {
        ready = false
    }

    private fun effStep(): Int = if (muted) 0 else step.coerceIn(0, MAX_STEP)

    private fun resetState() {
        primeLeft = dly
        inFlight = 0L
        tickN = 0L
        qh = 0
        qn = 0
        mp = 0
        msum = look.toDouble()
        java.util.Arrays.fill(ma, 1.0)
        fp = 0
        dp = 0
        for (c in 0 until ch) {
            java.util.Arrays.fill(fh[c], 0.0)
            java.util.Arrays.fill(dl[c], 0.0)
        }
        gF = 1.0
        gS = 1.0
        env = 0.0
        liftG = 1.0
        liftTgt = 1.0
        liftCnt = 0
        val st = effStep()
        gt = STEP_GAIN[st]
        gl = gt
        liftMax = liftFor(st)
        val w = toneW(st)
        curBass = BASS_MAX_DB * w
        curTreb = TREB_MAX_DB * w
        setBass = Double.NaN
        setTreb = Double.NaN
        toneOn = false
        applyTone()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frames = inputBuffer.remaining() / frameBytes
        if (!ready || frames == 0) {
            inputBuffer.position(inputBuffer.limit())
            return
        }
        inputBuffer.order(ByteOrder.nativeOrder())
        prepareBlock()
        val out = replaceOutputBuffer(frames * frameBytes)
        for (i in 0 until frames) {
            for (c in 0 until ch) {
                val f = inputBuffer.getFloat()
                xs[c] = if (f.isFinite()) f.toDouble() else 0.0
            }
            inFlight++
            if (tick()) {
                for (c in 0 until ch) out.putFloat(ys[c].toFloat())
                inFlight--
            }
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    /** Конец потока: выдаём хвост, который ещё лежит в линии задержки лимитера. */
    override fun onQueueEndOfStream() {
        if (!ready || inFlight <= 0L) return
        prepareBlock()
        val out = replaceOutputBuffer(inFlight.toInt() * frameBytes)
        while (inFlight > 0L) {
            java.util.Arrays.fill(xs, 0.0)
            if (tick()) {
                for (c in 0 until ch) out.putFloat(ys[c].toFloat())
                inFlight--
            }
        }
        out.flip()
    }

    /** Параметры, которые меняются раз на блок: цель усиления, подъём деталей, тонкомпенсация. */
    private fun prepareBlock() {
        val st = effStep()
        gt = STEP_GAIN[st]
        liftMax = liftFor(st)
        val w = toneW(st)
        curBass = approach(curBass, BASS_MAX_DB * w)
        curTreb = approach(curTreb, TREB_MAX_DB * w)
        applyTone()
    }

    private fun approach(cur: Double, tgt: Double): Double = when {
        abs(tgt - cur) <= TONE_SLEW_DB -> tgt
        tgt > cur -> cur + TONE_SLEW_DB
        else -> cur - TONE_SLEW_DB
    }

    private fun applyTone() {
        val fs = rate.toDouble()
        if (curBass != setBass) {
            lo.set(true, BASS_FC, curBass, fs)
            setBass = curBass
        }
        if (curTreb != setTreb) {
            hi.set(false, TREB_FC, curTreb, fs)
            setTreb = curTreb
        }
        val on = abs(curBass) > 0.01 || abs(curTreb) > 0.01
        if (on && !toneOn) {
            lo.reset()
            hi.reset()
        }
        toneOn = on
    }

    /** Один кадр. Вход в xs, выход в ys. true, если кадр выдан (false, пока заполняется задержка). */
    private fun tick(): Boolean {
        val n = ch

        // 1) тонкомпенсация
        if (toneOn) {
            for (c in 0 until n) xs[c] = hi.process(c, lo.process(c, xs[c]))
        }

        // 2) цифровое усиление шага
        gl += (gt - gl) * gainK
        if (gt == 0.0 && gl < 1e-9) gl = 0.0

        // 3) медленный подъём тихих деталей (по RMS сигнала после усиления)
        var sq = 0.0
        for (c in 0 until n) {
            val v = xs[c] * gl
            sq += v * v
        }
        env += (sq / n - env) * envK
        if (env < 1e-20) env = 0.0
        if (--liftCnt <= 0) {
            liftCnt = LIFT_EVERY
            liftTgt = if (liftMax > 0.0) {
                val db = 10.0 * log10(env + 1e-12)
                val k = ((LIFT_THR_DB - db) / LIFT_RANGE_DB).coerceIn(0.0, 1.0)
                10.0.pow(liftMax * k / 20.0)
            } else {
                1.0
            }
        }
        liftG += (liftTgt - liftG) * liftK
        val g0 = gl * liftG
        for (c in 0 until n) xs[c] *= g0

        // 4) True Peak: история 12 отсчётов, 3 промежуточные точки между центральными отсчётами
        for (c in 0 until n) {
            val h = fh[c]
            val v = xs[c]
            h[fp] = v
            h[fp + TP_TAPS] = v
        }
        fp = if (fp + 1 == TP_TAPS) 0 else fp + 1
        var pk = 0.0
        for (c in 0 until n) {
            val h = fh[c]
            pk = max(pk, max(abs(h[fp + 5]), abs(h[fp + 6])))
            for (ph in 0 until 3) {
                val k = TP[ph]
                var s = 0.0
                for (i in 0 until TP_TAPS) s += h[fp + i] * k[i]
                val a = abs(s)
                if (a > pk) pk = a
            }
        }
        val r = if (pk > THR) THR / pk else 1.0

        // скользящий минимум за look кадров
        while (qn > 0 && qv[wrap(qh + qn - 1)] >= r) qn--
        val tail = wrap(qh + qn)
        qv[tail] = r
        qi[tail] = tickN
        qn++
        if (qi[qh] <= tickN - look) {
            qh = wrap(qh + 1)
            qn--
        }
        val m = qv[qh]
        tickN++

        // скользящее среднее: плавная атака
        msum += m - ma[mp]
        ma[mp] = m
        mp++
        if (mp == look) {
            mp = 0
            var s = 0.0
            for (v in ma) s += v
            msum = s
        }
        val ga = min(1.0, msum / look)

        // двойной релиз; оба значения не выше ga, потолок гарантирован
        gF = if (ga < gF) ga else gF + (ga - gF) * relF
        gS = if (ga < gS) ga else gS + (ga - gS) * relS
        val g = 0.5 * (gF + gS)

        // 5) линия задержки, применение усиления лимитера, мягкое колено
        for (c in 0 until n) {
            val d = dl[c]
            val old = d[dp]
            d[dp] = xs[c]
            ys[c] = softCeil(old * g)
        }
        dp++
        if (dp == dly) dp = 0

        if (primeLeft > 0) {
            primeLeft--
            return false
        }
        return true
    }

    private fun wrap(i: Int): Int = if (i >= qCap) i - qCap else i

    /** Ниже KNEE сигнал не меняется, выше плавно прижимается к HARD и никогда его не пересекает. */
    private fun softCeil(v: Double): Double {
        if (!v.isFinite()) return 0.0
        val a = abs(v)
        if (a <= KNEE) return v
        val y = KNEE + (HARD - KNEE) * tanh((a - KNEE) / (HARD - KNEE))
        return if (v < 0.0) -y else y
    }

    /** Полка RBJ (S = 1), Double, Transposed Direct Form II. */
    private class Shelf(ch: Int) {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private val z1 = DoubleArray(ch)
        private val z2 = DoubleArray(ch)

        fun process(c: Int, x: Double): Double {
            val y = b0 * x + z1[c]
            z1[c] = b1 * x - a1 * y + z2[c]
            z2[c] = b2 * x - a2 * y
            return y
        }

        fun reset() {
            java.util.Arrays.fill(z1, 0.0)
            java.util.Arrays.fill(z2, 0.0)
        }

        fun set(low: Boolean, fc: Double, gainDb: Double, fs: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * min(fc, fs * 0.45) / fs
            val cs = cos(w0)
            val sa = 2.0 * sqrt(a) * (sin(w0) / sqrt(2.0))
            val n0: Double
            val n1: Double
            val n2: Double
            val d0: Double
            val d1: Double
            val d2: Double
            if (low) {
                n0 = a * ((a + 1.0) - (a - 1.0) * cs + sa)
                n1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cs)
                n2 = a * ((a + 1.0) - (a - 1.0) * cs - sa)
                d0 = (a + 1.0) + (a - 1.0) * cs + sa
                d1 = -2.0 * ((a - 1.0) + (a + 1.0) * cs)
                d2 = (a + 1.0) + (a - 1.0) * cs - sa
            } else {
                n0 = a * ((a + 1.0) + (a - 1.0) * cs + sa)
                n1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cs)
                n2 = a * ((a + 1.0) + (a - 1.0) * cs - sa)
                d0 = (a + 1.0) - (a - 1.0) * cs + sa
                d1 = 2.0 * ((a - 1.0) - (a + 1.0) * cs)
                d2 = (a + 1.0) - (a - 1.0) * cs - sa
            }
            b0 = n0 / d0
            b1 = n1 / d0
            b2 = n2 / d0
            a1 = d1 / d0
            a2 = d2 / d0
        }
    }

    companion object {
        const val MAX_STEP = 30
        const val DEFAULT_STEP = 15

        /** Усиление на шаге 1 и на шаге 30, дБ (между ними выпуклая перцептивная кривая). */
        private const val MIN_DB = -30.0
        private const val MAX_DB = 10.0

        /** Тонкомпенсация: максимум на шаге 1, к шагу TONE_END_STEP плавно уходит в ноль. */
        private const val BASS_MAX_DB = 3.5
        private const val BASS_FC = 110.0
        private const val TREB_MAX_DB = 2.0
        private const val TREB_FC = 7500.0
        private const val TONE_END_STEP = 12
        private const val TONE_SLEW_DB = 0.5

        /** Подъём тихих деталей: максимум на шаге 1, на шаге LIFT_END_STEP и выше выключен. */
        private const val LIFT_MAX_DB = 4.0
        private const val LIFT_END_STEP = 7
        private const val LIFT_THR_DB = -38.0
        private const val LIFT_RANGE_DB = 12.0
        private const val LIFT_EVERY = 64

        /** Лимитер: потолок -0.3 dBFS, колено и жёсткая страховка. */
        private const val LOOKAHEAD_S = 0.004
        private const val TP_TAPS = 12
        private const val TP_HALF = 6
        private const val THR = 0.96605
        private const val KNEE = 0.93
        private const val HARD = 0.99

        private val STEP_GAIN = DoubleArray(MAX_STEP + 1) { s ->
            if (s == 0) 0.0 else 10.0.pow(stepDb(s) / 20.0)
        }

        private val TP: Array<DoubleArray> = buildTp()

        private fun stepDb(s: Int): Double {
            val x = (s - 1) / (MAX_STEP - 1).toDouble()
            return MIN_DB + (MAX_DB - MIN_DB) * (0.62 * x + 0.38 * x * x)
        }

        private fun liftFor(st: Int): Double =
            if (st in 1 until LIFT_END_STEP) LIFT_MAX_DB * (LIFT_END_STEP - st) / (LIFT_END_STEP - 1.0) else 0.0

        private fun toneW(st: Int): Double {
            val s = max(st, 1)
            if (s >= TONE_END_STEP) return 0.0
            val t = (TONE_END_STEP - s) / (TONE_END_STEP - 1.0)
            return t * t * (3.0 - 2.0 * t)
        }

        /** Три фазы 4x интерполятора (окно Блэкмана, 12 отводов), центр между отсчётами 5 и 6. */
        private fun buildTp(): Array<DoubleArray> = Array(3) { p ->
            val pos = 5.0 + (p + 1) / 4.0
            val k = DoubleArray(TP_TAPS)
            var sum = 0.0
            for (i in 0 until TP_TAPS) {
                val t = i - pos
                val s = if (abs(t) < 1e-12) 1.0 else sin(PI * t) / (PI * t)
                val u = t / 6.0
                val w = 0.42 + 0.5 * cos(PI * u) + 0.08 * cos(2.0 * PI * u)
                k[i] = s * w
                sum += k[i]
            }
            for (i in 0 until TP_TAPS) k[i] /= sum
            k
        }
    }
}
