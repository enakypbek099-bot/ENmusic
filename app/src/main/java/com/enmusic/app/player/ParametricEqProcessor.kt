package com.enmusic.app.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

enum class PeqType { PEAKING, LOW_SHELF, HIGH_SHELF }

data class PeqBand(
    val enabled: Boolean = true,
    val type: PeqType = PeqType.PEAKING,
    val freqHz: Float = 1000f,
    val gainDb: Float = 0f,
    val q: Float = 1.41f
)

/** Максимум полос, которые обрабатывает процессор. Лишние полосы списка игнорируются. */
const val PEQ_MAX_BANDS = 16

/** Полосы по умолчанию: все на нуле. */
fun defaultPeqBands(): List<PeqBand> = listOf(
    PeqBand(type = PeqType.LOW_SHELF, freqHz = 60f),
    PeqBand(freqHz = 150f),
    PeqBand(freqHz = 400f),
    PeqBand(freqHz = 1000f),
    PeqBand(freqHz = 2500f),
    PeqBand(freqHz = 6000f),
    PeqBand(type = PeqType.HIGH_SHELF, freqHz = 12000f)
)

/**
 * Параметрический эквалайзер внутри Float 32 цепочки: до [PEQ_MAX_BANDS] полос (Peaking, LowShelf, HighShelf),
 * биквады RBJ Audio EQ Cookbook в Double (Direct Form II Transposed), 1–8 каналов.
 *
 * Цели (включение, полосы, предусиление) приходят из интерфейса через [setBands] и читаются через @Volatile.
 * Сглаживание идёт по звуковому потоку, блоками по 64 кадра: усиление, частота (в логарифмическом масштабе)
 * и Q полосы догоняют цель по экспоненте (около 30 мс), предусиление внутри блока меняется линейно.
 * Скачков коэффициентов и щелчков нет. Состояния фильтров обнуляются в [onFlush] и [onReset].
 *
 * Процессор всегда принимает Float 32, чтобы включение и правка полос не требовали перенастройки цепочки.
 * Если PEQ выключен или нет полос с |усиление| > 0,05 дБ, звук проходит без обработки, байт в байт.
 * Пока PEQ работает, пики мягко ограничиваются потолком 1,0, чтобы буст не уходил в клиппинг.
 * В Bit-Perfect цепочка целиком обходится (FloatChainAudioSink.bypass), а HiResEngine дополнительно выключает PEQ.
 */
@OptIn(UnstableApi::class)
class ParametricEqProcessor : BaseAudioProcessor() {

    private class Req(val on: Boolean, val bands: List<PeqBand>, val pre: Double)

    @Volatile
    private var req: Req? = null
    private var seen: Req? = null

    private var rate = 44100.0
    private var ch = 2
    private var smoothK = 0.05

    // Целевые и текущие значения полос. Частота хранится как ln(Гц).
    private val tgtG = DoubleArray(PEQ_MAX_BANDS)
    private val curG = DoubleArray(PEQ_MAX_BANDS)
    private val tgtLf = DoubleArray(PEQ_MAX_BANDS) { ln(1000.0) }
    private val curLf = DoubleArray(PEQ_MAX_BANDS) { ln(1000.0) }
    private val tgtQ = DoubleArray(PEQ_MAX_BANDS) { 1.41 }
    private val curQ = DoubleArray(PEQ_MAX_BANDS) { 1.41 }
    private val types = IntArray(PEQ_MAX_BANDS)

    private var tgtPre = 0.0
    private var curPre = 0.0
    private var preLin = 1.0

    private val b0 = DoubleArray(PEQ_MAX_BANDS) { 1.0 }
    private val b1 = DoubleArray(PEQ_MAX_BANDS)
    private val b2 = DoubleArray(PEQ_MAX_BANDS)
    private val a1 = DoubleArray(PEQ_MAX_BANDS)
    private val a2 = DoubleArray(PEQ_MAX_BANDS)

    // Состояния z1, z2: индекс (канал * PEQ_MAX_BANDS + полоса) * 2.
    private var st = DoubleArray(0)

    // Полосы, которые в текущем блоке реально меняют звук.
    private val act = IntArray(PEQ_MAX_BANDS)
    private var nAct = 0
    private var force = true

    /**
     * Целевые параметры. enabled = false или отсутствие полос с |gainDb| > 0,05 дБ: звук проходит без обработки.
     * Потокобезопасно: значения публикуются одним @Volatile объектом.
     */
    fun setBands(enabled: Boolean, bands: List<PeqBand>, preampDb: Float) {
        val pre = if (preampDb.isNaN()) 0.0 else preampDb.toDouble()
        req = Req(enabled, bands.take(PEQ_MAX_BANDS).toList(), pre)
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT || inputAudioFormat.channelCount !in 1..8) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        rate = inputAudioFormat.sampleRate.toDouble()
        ch = inputAudioFormat.channelCount
        smoothK = 1.0 - exp(-BLOCK / (rate * 0.03))
        st = DoubleArray(ch * PEQ_MAX_BANDS * 2)
        // Новый поток: берём цели сразу, без плавного подъёма.
        loadReq()
        for (i in 0 until PEQ_MAX_BANDS) {
            curG[i] = tgtG[i]
            curLf[i] = tgtLf[i]
            curQ[i] = tgtQ[i]
        }
        curPre = tgtPre
        preLin = 10.0.pow(curPre / 20.0)
        force = true
        return inputAudioFormat
    }

    override fun onFlush() {
        java.util.Arrays.fill(st, 0.0)
        preLin = 10.0.pow(curPre / 20.0)
        force = true
    }

    override fun onReset() {
        java.util.Arrays.fill(st, 0.0)
    }

    /** Читает req в целевые значения. Частота ограничивается по текущей частоте дискретизации. */
    private fun loadReq() {
        val r = req
        seen = r
        val maxF = rate * 0.45
        var anyActive = false
        for (i in 0 until PEQ_MAX_BANDS) {
            val b = if (r != null && r.on) r.bands.getOrNull(i) else null
            if (b == null) {
                tgtG[i] = 0.0
                continue
            }
            val gRaw = b.gainDb
            val g = if (b.enabled && !gRaw.isNaN() && abs(gRaw) > ACTIVE_DB) gRaw.coerceIn(-MAX_DB, MAX_DB).toDouble() else 0.0
            val fRaw = if (b.freqHz.isNaN()) 1000f else b.freqHz
            val qRaw = if (b.q.isNaN()) 1.41f else b.q
            tgtG[i] = g
            tgtLf[i] = ln(fRaw.coerceIn(MIN_HZ, maxF.toFloat().coerceAtLeast(MIN_HZ)).toDouble())
            tgtQ[i] = qRaw.coerceIn(MIN_Q, MAX_Q).toDouble()
            types[i] = b.type.ordinal
            if (g != 0.0) anyActive = true
        }
        tgtPre = if (r != null && r.on && anyActive) r.pre.coerceIn(MIN_PRE_DB, MAX_PRE_DB) else 0.0
        force = true
    }

    /** RBJ Audio EQ Cookbook, всё в Double. */
    private fun coefs(i: Int) {
        val g = curG[i]
        if (g == 0.0) {
            b0[i] = 1.0
            b1[i] = 0.0
            b2[i] = 0.0
            a1[i] = 0.0
            a2[i] = 0.0
            return
        }
        val f = exp(curLf[i])
        val q = curQ[i]
        val a = 10.0.pow(g / 40.0)
        val w = 2.0 * PI * f / rate
        val c = cos(w)
        val al = sin(w) / (2.0 * q)
        val nb0: Double
        val nb1: Double
        val nb2: Double
        val na0: Double
        val na1: Double
        val na2: Double
        when (types[i]) {
            PeqType.LOW_SHELF.ordinal -> {
                val beta = 2.0 * sqrt(a) * al
                nb0 = a * ((a + 1.0) - (a - 1.0) * c + beta)
                nb1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * c)
                nb2 = a * ((a + 1.0) - (a - 1.0) * c - beta)
                na0 = (a + 1.0) + (a - 1.0) * c + beta
                na1 = -2.0 * ((a - 1.0) + (a + 1.0) * c)
                na2 = (a + 1.0) + (a - 1.0) * c - beta
            }
            PeqType.HIGH_SHELF.ordinal -> {
                val beta = 2.0 * sqrt(a) * al
                nb0 = a * ((a + 1.0) + (a - 1.0) * c + beta)
                nb1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * c)
                nb2 = a * ((a + 1.0) + (a - 1.0) * c - beta)
                na0 = (a + 1.0) - (a - 1.0) * c + beta
                na1 = 2.0 * ((a - 1.0) - (a + 1.0) * c)
                na2 = (a + 1.0) - (a - 1.0) * c - beta
            }
            else -> {
                nb0 = 1.0 + al * a
                nb1 = -2.0 * c
                nb2 = 1.0 - al * a
                na0 = 1.0 + al / a
                na1 = -2.0 * c
                na2 = 1.0 - al / a
            }
        }
        b0[i] = nb0 / na0
        b1[i] = nb1 / na0
        b2[i] = nb2 / na0
        a1[i] = na1 / na0
        a2[i] = na2 / na0
    }

    private fun zeroBand(i: Int) {
        for (c in 0 until ch) {
            val k = (c * PEQ_MAX_BANDS + i) * 2
            st[k] = 0.0
            st[k + 1] = 0.0
        }
    }

    /** Один шаг сглаживания на блок. Возвращает true, если PEQ что-то меняет в звуке. */
    private fun advance(): Boolean {
        if (req !== seen) loadReq()
        val k = smoothK
        var any = false
        nAct = 0
        for (i in 0 until PEQ_MAX_BANDS) {
            val wasIdle = curG[i] == 0.0
            if (wasIdle) {
                // Полоса молчала: частота и Q встают сразу, чтобы не было «свиста» при включении.
                if (curLf[i] != tgtLf[i] || curQ[i] != tgtQ[i]) force = true
                curLf[i] = tgtLf[i]
                curQ[i] = tgtQ[i]
            }
            var dirty = force
            val dg = tgtG[i] - curG[i]
            if (dg != 0.0) {
                curG[i] = if (abs(dg) < 0.002) tgtG[i] else curG[i] + dg * k
                dirty = true
            }
            val df = tgtLf[i] - curLf[i]
            if (df != 0.0) {
                curLf[i] = if (abs(df) < 0.0005) tgtLf[i] else curLf[i] + df * k
                dirty = true
            }
            val dq = tgtQ[i] - curQ[i]
            if (dq != 0.0) {
                curQ[i] = if (abs(dq) < 0.002) tgtQ[i] else curQ[i] + dq * k
                dirty = true
            }
            if (dirty) coefs(i)
            if (curG[i] != 0.0) {
                act[nAct++] = i
                any = true
            } else if (!wasIdle) {
                // Полоса только что стала нейтральной: состояния чистые для следующего включения.
                zeroBand(i)
            }
        }
        force = false
        val dp = tgtPre - curPre
        if (dp != 0.0) curPre = if (abs(dp) < 0.002) tgtPre else curPre + dp * k
        if (curPre != 0.0 || tgtPre != 0.0) any = true
        return any
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val c = ch
        val frames = inputBuffer.remaining() / (4 * c)
        val out = replaceOutputBuffer(frames * 4 * c)
        var done = 0
        while (done < frames) {
            val n = minOf(BLOCK, frames - done)
            if (!advance()) {
                // Нет активных полос: звук проходит как есть.
                preLin = 1.0
                for (k in 0 until n * c) out.putInt(inputBuffer.getInt())
            } else {
                val from = preLin
                val to = 10.0.pow(curPre / 20.0)
                val step = (to - from) / n
                for (f in 0 until n) {
                    val p = from + step * (f + 1)
                    for (ci in 0 until c) {
                        var x = inputBuffer.getFloat().toDouble()
                        if (x != x || x > BAD || x < -BAD) x = 0.0
                        x *= p
                        for (j in 0 until nAct) {
                            val i = act[j]
                            val k = (ci * PEQ_MAX_BANDS + i) * 2
                            val y = b0[i] * x + st[k]
                            st[k] = b1[i] * x - a1[i] * y + st[k + 1]
                            st[k + 1] = b2[i] * x - a2[i] * y
                            x = y
                        }
                        out.putFloat(soft(x).toFloat())
                    }
                }
                preLin = to
                // Против денормалей в хвосте тишины.
                for (k in st.indices) if (abs(st[k]) < TINY) st[k] = 0.0
            }
            done += n
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    /** Ниже KNEE сигнал не меняется, выше плавно сжимается и никогда не превышает 1,0. */
    private fun soft(v: Double): Double {
        val x = if (v < 0.0) -v else v
        if (x <= KNEE) return v
        val t = (x - KNEE) / (1.0 - KNEE)
        val y = KNEE + (1.0 - KNEE) * (t / (1.0 + t))
        return if (v < 0.0) -y else y
    }

    private companion object {
        const val BLOCK = 64
        const val ACTIVE_DB = 0.05f
        const val MAX_DB = 15f
        const val MIN_HZ = 20f
        const val MIN_Q = 0.2f
        const val MAX_Q = 12f
        const val MIN_PRE_DB = -24.0
        const val MAX_PRE_DB = 12.0
        const val KNEE = 0.89
        const val TINY = 1e-25
        const val BAD = 1e6
    }
}
