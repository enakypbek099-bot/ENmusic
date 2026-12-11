package com.enmusic.app.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Апсемплер Float 32 на чистом Kotlin (без NDK и JNI, собирается в GitHub Actions без нативной части).
 * Имя класса сохранено, чтобы HiRes.kt и PlaybackService.kt работали без правок.
 *
 * targetRate: целевая частота, 0 = обход. Читается при настройке процессора (HiResEngine после смены
 * частоты перезапускает плеер). Процессор активен (isActive() == true), только если:
 *  - на входе ENCODING_PCM_FLOAT, от 1 до 8 каналов;
 *  - targetRate выше частоты входа;
 *  - отношение частот сводится к дроби с числителем не больше 2048 (все стандартные пары 44.1/48 кГц → 88.2…384 кГц).
 * Иначе процессор неактивен, и звук идёт мимо него без изменений.
 *
 * Алгоритм: полифазный фильтр на окне Кайзера (β = 8, около −80 дБ подавления зеркал), 128 отсчётов на фазу,
 * частота среза 0,96 от Найквиста входа. Коэффициенты считаются один раз для пары частот и кэшируются.
 * Фаза считается целыми числами, поэтому длина потока и тайминг точные, без дрейфа.
 * Задержка по времени нулевая: выходной поток совпадает по времени с входным, длина на выходе равна
 * длине входа × (целевая / входная частота) с округлением вверх.
 * Выход ограничен диапазоном −1…+1, NaN на входе заменяется нулём.
 *
 * Данные накапливаются в одном массиве, выходной буфер переиспользуется (replaceOutputBuffer),
 * новые массивы создаются только при росте размера входных кусков.
 */
@OptIn(UnstableApi::class)
class NativeResamplerProcessor : BaseAudioProcessor() {

    /** Целевая частота, Гц. 0 = обход. */
    @Volatile
    var targetRate: Int = 0

    private var ch = 2
    private var up = 0
    private var down = 0
    private var coef = FloatArray(0)
    private var buf = FloatArray(0)
    private var bufFrames = 0
    private var ri = 0
    private var phase = 0
    private var totalIn = 0L
    private var outCount = 0L
    private val acc = FloatArray(MAX_CH)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val target = targetRate
        val rin = inputAudioFormat.sampleRate
        val c = inputAudioFormat.channelCount
        if (inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT ||
            rin <= 0 || target <= rin || c < 1 || c > MAX_CH
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val g = gcd(rin, target)
        if (target / g > MAX_PHASES) return AudioProcessor.AudioFormat.NOT_SET
        return AudioProcessor.AudioFormat(target, c, C.ENCODING_PCM_FLOAT)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onFlush() {
        val ai = inputAudioFormat
        val ao = outputAudioFormat
        if (ao == AudioProcessor.AudioFormat.NOT_SET || ai.sampleRate <= 0 || ai.channelCount < 1) {
            up = 0
            down = 0
            bufFrames = 0
            ri = 0
            phase = 0
            totalIn = 0L
            outCount = 0L
            return
        }
        ch = ai.channelCount
        val g = gcd(ai.sampleRate, ao.sampleRate)
        val nu = ao.sampleRate / g
        val nd = ai.sampleRate / g
        if (nu != up || nd != down || coef.isEmpty()) {
            up = nu
            down = nd
            buildCoef()
        }
        resetStream()
    }

    override fun onReset() {
        up = 0
        down = 0
        coef = FloatArray(0)
        buf = FloatArray(0)
        bufFrames = 0
        ri = 0
        phase = 0
        totalIn = 0L
        outCount = 0L
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // Float читается относительными getFloat(): порядок байт обязан быть native.
        inputBuffer.order(ByteOrder.nativeOrder())
        if (up == 0) {
            // Не настроен: отдаём данные как есть, чтобы звук не пропал.
            val n = inputBuffer.remaining()
            if (n > 0) {
                val ob = replaceOutputBuffer(n)
                ob.put(inputBuffer)
                ob.flip()
            }
            return
        }
        val frames = inputBuffer.remaining() / (4 * ch)
        if (frames <= 0) {
            inputBuffer.position(inputBuffer.limit())
            return
        }
        ensure(bufFrames + frames)
        var o = bufFrames * ch
        val n = frames * ch
        for (k in 0 until n) {
            val f = inputBuffer.getFloat()
            buf[o++] = if (f.isFinite()) f else 0f
        }
        inputBuffer.position(inputBuffer.limit())
        bufFrames += frames
        totalIn += frames

        val maxOut = (frames.toLong() * up + down - 1) / down + 3
        val out = replaceOutputBuffer((maxOut * ch * 4).toInt())
        produce(out, Long.MAX_VALUE)
        out.flip()
        compact()
    }

    override fun onQueueEndOfStream() {
        if (up == 0) return
        // Хвост фильтра: дополняем нулями и дописываем остаток, но не дальше длины входа × коэффициент.
        ensure(bufFrames + HALF)
        java.util.Arrays.fill(buf, bufFrames * ch, (bufFrames + HALF) * ch, 0f)
        bufFrames += HALF
        val maxTotal = (totalIn * up + down - 1) / down
        val maxOut = (HALF.toLong() * up + down - 1) / down + 3
        val out = replaceOutputBuffer((maxOut * ch * 4).toInt())
        produce(out, maxTotal)
        out.flip()
    }

    /** Считает выходные кадры, пока хватает входных данных и не достигнут предел cap. */
    private fun produce(out: ByteBuffer, cap: Long) {
        val b = buf
        val c = coef
        val chn = ch
        while (outCount < cap && ri + HALF < bufFrames) {
            val cb = phase * TAPS
            var s = (ri - (HALF - 1)) * chn
            when (chn) {
                1 -> {
                    var a = 0f
                    for (j in 0 until TAPS) {
                        a += c[cb + j] * b[s]
                        s++
                    }
                    out.putFloat(lim(a))
                }
                2 -> {
                    var a0 = 0f
                    var a1 = 0f
                    for (j in 0 until TAPS) {
                        val cv = c[cb + j]
                        a0 += cv * b[s]
                        a1 += cv * b[s + 1]
                        s += 2
                    }
                    out.putFloat(lim(a0))
                    out.putFloat(lim(a1))
                }
                else -> {
                    for (k in 0 until chn) acc[k] = 0f
                    for (j in 0 until TAPS) {
                        val cv = c[cb + j]
                        for (k in 0 until chn) acc[k] += cv * b[s + k]
                        s += chn
                    }
                    for (k in 0 until chn) out.putFloat(lim(acc[k]))
                }
            }
            outCount++
            phase += down
            if (phase >= up) {
                ri += phase / up
                phase %= up
            }
        }
    }

    /** Выбрасывает кадры, которые фильтру больше не нужны. */
    private fun compact() {
        val keep = ri - (HALF - 1)
        if (keep > 0) {
            System.arraycopy(buf, keep * ch, buf, 0, (bufFrames - keep) * ch)
            bufFrames -= keep
            ri -= keep
        }
    }

    private fun ensure(frames: Int) {
        val need = frames * ch
        if (buf.size < need) buf = buf.copyOf(max(need, buf.size * 2))
    }

    /** Начало потока: перед первым отсчётом идёт тишина, поэтому первая выходная точка совпадает с первым входным кадром. */
    private fun resetStream() {
        ensure(HALF + 1)
        java.util.Arrays.fill(buf, 0, (HALF - 1) * ch, 0f)
        bufFrames = HALF - 1
        ri = HALF - 1
        phase = 0
        totalIn = 0L
        outCount = 0L
    }

    private fun lim(v: Float): Float = if (v != v) 0f else if (v > 1f) 1f else if (v < -1f) -1f else v

    /** Таблица фаз: up × TAPS коэффициентов, каждая фаза нормирована на сумму 1 (единичное усиление). */
    private fun buildCoef() {
        val c = FloatArray(up * TAPS)
        val tmp = DoubleArray(TAPS)
        val i0b = i0(BETA)
        for (p in 0 until up) {
            val frac = p.toDouble() / up
            var sum = 0.0
            for (j in 0 until TAPS) {
                val d = (j - HALF + 1) - frac
                val x = FC * d
                val sinc = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)
                val u = d / HALF
                val w = if (abs(u) >= 1.0) 0.0 else i0(BETA * sqrt(1.0 - u * u)) / i0b
                val v = FC * sinc * w
                tmp[j] = v
                sum += v
            }
            val base = p * TAPS
            for (j in 0 until TAPS) c[base + j] = (tmp[j] / sum).toFloat()
        }
        coef = c
    }

    /** Модифицированная функция Бесселя нулевого порядка (рядом). */
    private fun i0(x: Double): Double {
        var sum = 1.0
        var term = 1.0
        val q = x * x / 4.0
        var k = 1
        while (term > 1e-12 * sum && k < 200) {
            term *= q / (k.toDouble() * k)
            sum += term
            k++
        }
        return sum
    }

    private fun gcd(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) {
            val t = x % y
            x = y
            y = t
        }
        return max(1, x)
    }

    private companion object {
        /** Половина длины фильтра в отсчётах входа. */
        const val HALF = 64

        /** Отсчётов на одну фазу. */
        const val TAPS = HALF * 2

        /** Предел числа фаз: 44,1 кГц → 384 кГц даёт 1280. */
        const val MAX_PHASES = 2048

        const val MAX_CH = 8

        /** Параметр окна Кайзера, около −80 дБ. */
        const val BETA = 8.0

        /** Срез относительно Найквиста входа. */
        const val FC = 0.96
    }
}
