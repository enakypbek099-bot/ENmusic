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
import kotlin.math.pow
import kotlin.math.sin

/**
 * Эквалайзер наушников внутри PCM-цепочки: 10 октавных пиковых фильтров (биквады в Double) и общий запас по громкости.
 * Целевые уровни приходят из интерфейса (setCurve), а сам процессор сглаживает их по звуковому потоку:
 * каждые 64 сэмпла уровни полос догоняют цель по экспоненте (около 30 мс), коэффициенты пересчитываются,
 * запас по громкости меняется линейно внутри блока. Binder-вызовов нет, скачков коэффициентов нет, треска нет.
 * Работает с 16-битным PCM и 32-битным float, 1–8 каналов. Когда всё на нуле, звук проходит без обработки.
 * Внутри обработка идёт в диапазоне -1..1. Пики на выходе мягко ограничиваются потолком -1 dBFS,
 * при выводе в 16 бит добавляется TPDF-дизеринг.
 */
@OptIn(UnstableApi::class)
class HeadphoneEqProcessor : BaseAudioProcessor() {
    private class Req(val db: DoubleArray, val pre: Double)

    @Volatile
    private var req: Req? = null
    private var seen: Req? = null

    private var rate = 44100.0
    private var ch = 2
    private var isFloat = false
    private var smoothK = 0.05
    private val tgt = DoubleArray(BANDS)
    private val cur = DoubleArray(BANDS)
    private var tgtPre = 0.0
    private var curPre = 0.0
    private var preLin = 1.0
    private val b0 = DoubleArray(BANDS) { 1.0 }
    private val b1 = DoubleArray(BANDS)
    private val b2 = DoubleArray(BANDS)
    private val a1 = DoubleArray(BANDS)
    private val a2 = DoubleArray(BANDS)
    private var st = DoubleArray(0)

    /** Состояние генератора случайных чисел для дизеринга. */
    private var rng = 0x2F6E2B1

    /** Целевая кривая: уровни полос FREQS в дБ и общий запас по громкости в дБ. null выключает эквалайзер плавно. */
    fun setCurve(db: DoubleArray?, preDb: Double) {
        req = if (db == null) null else Req(db.copyOf(), preDb)
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val enc = inputAudioFormat.encoding
        return if ((enc == C.ENCODING_PCM_16BIT || enc == C.ENCODING_PCM_FLOAT) &&
            inputAudioFormat.channelCount in 1..8
        ) {
            rate = inputAudioFormat.sampleRate.toDouble()
            ch = inputAudioFormat.channelCount
            isFloat = enc == C.ENCODING_PCM_FLOAT
            smoothK = 1.0 - exp(-BLOCK / (rate * 0.03))
            st = DoubleArray(ch * BANDS * 2)
            computeAll()
            inputAudioFormat
        } else {
            AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun onFlush() {
        java.util.Arrays.fill(st, 0.0)
        computeAll()
        preLin = 10.0.pow(curPre / 20.0)
    }

    override fun onReset() {
        java.util.Arrays.fill(st, 0.0)
    }

    private fun computeAll() {
        for (i in 0 until BANDS) coefs(i)
    }

    private fun coefs(i: Int) {
        val f = FREQS[i]
        val g = cur[i]
        if (g == 0.0 || f >= rate * 0.45) {
            b0[i] = 1.0
            b1[i] = 0.0
            b2[i] = 0.0
            a1[i] = 0.0
            a2[i] = 0.0
            return
        }
        val a = 10.0.pow(g / 40.0)
        val w = 2.0 * PI * f / rate
        val al = sin(w) / (2.0 * Q)
        val c = cos(w)
        val a0 = 1.0 + al / a
        b0[i] = (1.0 + al * a) / a0
        b1[i] = -2.0 * c / a0
        b2[i] = (1.0 - al * a) / a0
        a1[i] = -2.0 * c / a0
        a2[i] = (1.0 - al / a) / a0
    }

    /** Один шаг сглаживания на блок. Возвращает true, если эквалайзер что-то меняет в звуке. */
    private fun advance(): Boolean {
        val r = req
        if (r !== seen) {
            seen = r
            if (r == null) {
                java.util.Arrays.fill(tgt, 0.0)
                tgtPre = 0.0
            } else {
                for (i in 0 until BANDS) {
                    tgt[i] = if (i < r.db.size) r.db[i].coerceIn(-MAX_DB, MAX_DB) else 0.0
                }
                tgtPre = r.pre.coerceIn(-MAX_DB, MAX_DB)
            }
        }
        var any = false
        for (i in 0 until BANDS) {
            val d = tgt[i] - cur[i]
            if (d != 0.0) {
                cur[i] = if (abs(d) < 0.002) tgt[i] else cur[i] + d * smoothK
                coefs(i)
            }
            if (cur[i] != 0.0 || tgt[i] != 0.0) any = true
        }
        val dp = tgtPre - curPre
        if (dp != 0.0) curPre = if (abs(dp) < 0.002) tgtPre else curPre + dp * smoothK
        if (curPre != 0.0 || tgtPre != 0.0) any = true
        return any
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // Вход читается getShort()/getFloat(): порядок байт обязан быть native. Иначе 16-бит поток читается задом наперёд
        // и даёт цифровой шум на полной шкале (24-бит поток в эти процессоры не попадает, поэтому он чистый).
        inputBuffer.order(java.nio.ByteOrder.nativeOrder())
        val fl = isFloat
        val sampleBytes = if (fl) 4 else 2
        val frames = inputBuffer.remaining() / (sampleBytes * ch)
        val out = replaceOutputBuffer(frames * sampleBytes * ch)
        var done = 0
        while (done < frames) {
            val n = minOf(BLOCK, frames - done)
            if (!advance()) {
                // всё на нуле: звук проходит как есть (без дизеринга), состояния фильтров чистые
                java.util.Arrays.fill(st, 0.0)
                preLin = 1.0
                if (fl) {
                    for (k in 0 until n * ch) out.putInt(inputBuffer.getInt())
                } else {
                    for (k in 0 until n * ch) out.putShort(inputBuffer.getShort())
                }
            } else {
                val from = preLin
                val to = 10.0.pow(curPre / 20.0)
                val step = (to - from) / n
                for (f in 0 until n) {
                    val p = from + step * (f + 1)
                    var base = 0
                    for (c in 0 until ch) {
                        val s = if (fl) inputBuffer.getFloat().toDouble() else inputBuffer.getShort() * INV_16
                        var x = s * p
                        for (i in 0 until BANDS) {
                            if (g0(i)) {
                                base += 2
                                continue
                            }
                            val y = b0[i] * x + st[base]
                            st[base] = b1[i] * x - a1[i] * y + st[base + 1]
                            st[base + 1] = b2[i] * x - a2[i] * y
                            base += 2
                            x = y
                        }
                        val lx = soft(x)
                        if (fl) out.putFloat(lx.toFloat()) else out.putShort(toShort(lx))
                    }
                }
                preLin = to
            }
            done += n
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    /** Полоса на нуле: фильтр равен единице, пропускаем его целиком. */
    private fun g0(i: Int): Boolean = cur[i] == 0.0

    /**
     * Мягкое колено: до KNEE сигнал не меняется, выше плавно сжимается и никогда не превышает CEIL.
     * Функция без памяти и непрерывна по производной, поэтому без щелчков и хрипа.
     */
    private fun soft(v: Double): Double {
        val x = if (v < 0.0) -v else v
        if (x <= KNEE) return v
        val t = (x - KNEE) / (CEIL - KNEE)
        val y = KNEE + (CEIL - KNEE) * (t / (1.0 + t))
        return if (v < 0.0) -y else y
    }

    /** Случайное число в диапазоне [-0.5, 0.5) (xorshift32). */
    private fun rnd(): Double {
        var x = rng
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rng = x
        return (x ushr 8) * (1.0 / 16777216.0) - 0.5
    }

    /** Перевод в 16 бит с TPDF-дизерингом (разность двух равномерных шумов, ±1 LSB). */
    private fun toShort(v: Double): Short {
        val d = rnd() - rnd()
        val x = Math.round(v * 32768.0 + d)
        return (if (x > 32767L) 32767L else if (x < -32768L) -32768L else x).toShort()
    }

    companion object {
        /** Центры полос, Гц. */
        val FREQS = doubleArrayOf(32.0, 64.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
        private const val BANDS = 10
        private const val BLOCK = 64
        private const val Q = 1.4
        private const val MAX_DB = 18.0
        private const val INV_16 = 1.0 / 32768.0

        /** Потолок -1.0 dBFS. */
        private const val CEIL = 0.891

        /** Начало мягкого колена, около -3 dBFS. */
        private const val KNEE = 0.7
    }
}
