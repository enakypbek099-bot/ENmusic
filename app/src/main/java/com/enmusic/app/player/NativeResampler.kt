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
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Мост к нативному ресемплеру Oboe (app/src/main/cpp/resampler_jni.cpp, библиотека enmresampler).
 * Имя объекта и пакет совпадают с JNI-функциями Java_com_enmusic_app_player_NativeResampler_*.
 * available = false, если библиотека не загрузилась: тогда NativeResamplerProcessor работает на чистом Kotlin.
 */
internal object NativeResampler {
    val available: Boolean

    init {
        available = try {
            System.loadLibrary("enmresampler")
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** quality: 0 = Fast/Medium, 1 = High, 2 = Best (Oboe MultiChannelResampler::Quality). */
    @JvmStatic
    external fun nativeCreate(channels: Int, inRate: Int, outRate: Int, quality: Int): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    /** Возвращает число выходных кадров (float, interleaved) или -1 при ошибке. Буферы только прямые. */
    @JvmStatic
    external fun nativeProcess(
        handle: Long,
        inBuf: ByteBuffer,
        inOff: Int,
        inFrames: Int,
        isInt16: Boolean,
        outBuf: ByteBuffer,
        outCap: Int
    ): Int
}

/**
 * Алгоритм ресемплера (как в Poweramp).
 *  - OBOE: нативный Oboe Quality::Best (быстрый, низкая нагрузка), срез задаёт сам Oboe;
 *  - SW:   Kotlin полифазный фильтр Кайзера, HALF = 28, TAPS = 56, BETA = 9.0, настраиваемый срез;
 *  - SOX:  Kotlin полифазный фильтр Кайзера высокой крутизны, HALF = 56, TAPS = 112, BETA = 10.5, настраиваемый срез.
 */
enum class ResamplerMode(val id: String, val label: String) {
    OBOE("oboe", "Oboe (Best)"),
    SW("sw", "SW (Sinc 56)"),
    SOX("sox", "SoX-Ultra (Sinc 112)");

    companion object {
        fun fromId(id: String?): ResamplerMode = entries.firstOrNull { it.id == id } ?: OBOE
    }
}

/**
 * Ресемплер Float 32: апсемплинг и даунсемплинг.
 *
 * targetRate: целевая частота, 0 = обход. Читается при настройке процессора (HiResEngine после смены
 * частоты перезапускает плеер). Процессор активен (isActive() == true), только если:
 *  - на входе ENCODING_PCM_FLOAT, от 1 до 8 каналов;
 *  - targetRate больше нуля и не равна частоте входа;
 *  - отношение частот сводится к дроби с числителем не больше 2048 (все стандартные пары 44.1/48 кГц и 88.2…384 кГц).
 * Иначе процессор неактивен, и звук идёт мимо него без изменений.
 *
 * Алгоритм задаёт mode:
 *  - OBOE: нативный ресемплер Oboe (Quality.Best) через JNI, новый экземпляр на каждый flush. Если библиотека
 *    не загрузилась или nativeCreate вернул 0, работает фильтр SW;
 *  - SW / SOX: Oboe не вызывается, сразу работает Kotlin-фильтр на окне Кайзера (56 или 112 отсчётов на фазу)
 *    со срезом cutoffRatio (0,80..0,99 от Найквиста входа). При понижении частоты срез уменьшается пропорционально,
 *    чтобы не было алиасинга.
 * Коэффициенты считаются один раз для набора (up, down, фильтр, срез) и кэшируются. Фаза считается целыми числами,
 * длина потока точная. Выход Kotlin-пути: мягкое колено у 0,985 (как guardOut в нативном коде), NaN на входе заменяется нулём.
 * mode и cutoffRatio читаются при настройке процессора (после смены нужен перезапуск плеера, как и для targetRate).
 *
 * Данные запасного пути накапливаются в одном массиве, выходной буфер переиспользуется (replaceOutputBuffer).
 */
@OptIn(UnstableApi::class)
class NativeResamplerProcessor : BaseAudioProcessor() {

    /** Целевая частота, Гц. 0 = обход. */
    @Volatile
    var targetRate: Int = 0

    /** Алгоритм ресемплера. */
    @Volatile
    var mode: ResamplerMode = ResamplerMode.OBOE

    /** Срез Kotlin-фильтров (SW / SOX) относительно Найквиста входа, 0,80..0,99. Для OBOE не используется. */
    @Volatile
    var cutoffRatio: Float = 0.96f

    /** Готовая таблица фаз для нового среза: считается вне потока плеера, подменяется в queueInput без сброса потока. */
    private class CoefSwap(val up: Int, val down: Int, val half: Int, val beta: Double, val cutoff: Float, val coef: FloatArray)

    @Volatile
    private var pendingSwap: CoefSwap? = null

    @Volatile
    private var retuneGen = 0

    private var ch = 2
    private var up = 0
    private var down = 0
    private var coefUp = 0
    private var coefDown = 0
    private var coefMode: ResamplerMode? = null
    private var coefCutoff = 0f

    // Параметры активного Kotlin-фильтра.
    private var half = SW_HALF
    private var taps = SW_HALF * 2
    private var beta = SW_BETA
    private var curCutoff = DEFAULT_CUTOFF
    @Volatile
    private var handle = 0L

    /** true, пока работает нативный ресемплер Oboe; false: Kotlin-фильтр (библиотека не загрузилась или нативный вызов дал сбой). */
    val isNativeOboe: Boolean
        get() = handle != 0L
    private var inDirect: ByteBuffer? = null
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
            rin <= 0 || target <= 0 || target == rin || c < 1 || c > MAX_CH
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val g = gcd(rin, target)
        if (target / g > MAX_PHASES) return AudioProcessor.AudioFormat.NOT_SET
        return AudioProcessor.AudioFormat(target, c, C.ENCODING_PCM_FLOAT)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onFlush() {
        destroyHandle()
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
        up = ao.sampleRate / g
        down = ai.sampleRate / g
        totalIn = 0L
        outCount = 0L
        val m = mode
        val cut = cutoffRatio.coerceIn(CUTOFF_MIN, CUTOFF_MAX)
        if (m == ResamplerMode.OBOE && NativeResampler.available) {
            handle = try {
                NativeResampler.nativeCreate(ch, ai.sampleRate, ao.sampleRate, 2)
            } catch (t: Throwable) {
                0L
            }
        }
        // SW и SOX: Oboe не вызывается. OBOE без нативной библиотеки: запасной фильтр SW.
        if (handle == 0L) enterFallback(m, cut)
    }

    override fun onReset() {
        destroyHandle()
        up = 0
        down = 0
        coefUp = 0
        coefDown = 0
        coefMode = null
        coefCutoff = 0f
        coef = FloatArray(0)
        buf = FloatArray(0)
        inDirect = null
        bufFrames = 0
        ri = 0
        phase = 0
        totalIn = 0L
        outCount = 0L
    }

    private fun destroyHandle() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            try {
                NativeResampler.nativeDestroy(h)
            } catch (t: Throwable) {
            }
        }
    }

    /** Запасной путь на чистом Kotlin: таблица фаз для текущей пары частот и чистое начало потока. */
    private fun enterFallback(m: ResamplerMode, cutoff: Float) {
        val eff = if (m == ResamplerMode.SOX) ResamplerMode.SOX else ResamplerMode.SW
        if (eff == ResamplerMode.SOX) {
            half = SOX_HALF
            beta = SOX_BETA
        } else {
            half = SW_HALF
            beta = SW_BETA
        }
        taps = half * 2
        curCutoff = cutoff.coerceIn(CUTOFF_MIN, CUTOFF_MAX)
        if (coefUp != up || coefDown != down || coefMode != eff ||
            abs(coefCutoff - curCutoff) > 1e-4f || coef.isEmpty()
        ) {
            buildCoef()
            coefUp = up
            coefDown = down
            coefMode = eff
            coefCutoff = curCutoff
        }
        resetStream()
    }

    /**
     * Меняет срез Kotlin-фильтра (SW / SOX) на лету: поток не сбрасывается, число отсчётов окна не меняется.
     * Возвращает false, если подменить нельзя (процессор не настроен или работает нативный Oboe): тогда
     * значение cutoffRatio применится при следующей настройке, а перезапуск решает вызывающий.
     */
    fun retuneCutoff(c: Float): Boolean {
        val u = up
        val d = down
        val hf = half
        val bt = beta
        if (u == 0 || d == 0 || handle != 0L || !isActive) return false
        val cut = c.coerceIn(CUTOFF_MIN, CUTOFF_MAX)
        val gen = ++retuneGen
        Thread({
            val table = buildCoefTable(u, d, hf, bt, cut)
            // Если за время расчёта срез менялся снова, эта таблица устарела.
            if (gen == retuneGen) pendingSwap = CoefSwap(u, d, hf, bt, cut, table)
        }, "rs-cutoff").start()
        return true
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // Float читается относительными getFloat(): порядок байт обязан быть native.
        inputBuffer.order(ByteOrder.nativeOrder())
        val sw = pendingSwap
        if (sw != null) {
            pendingSwap = null
            // Подмена только при той же паре частот и том же фильтре: размер таблицы совпадает с текущей.
            if (handle == 0L && sw.up == up && sw.down == down && sw.half == half && sw.beta == beta) {
                coef = sw.coef
                curCutoff = sw.cutoff
                coefCutoff = sw.cutoff
            }
        }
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
        if (handle != 0L && queueNative(inputBuffer, frames)) return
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

    /** Нативный путь. false: вызов не удался, нативный ресемплер выключен и поток продолжает запасной Kotlin-путь. */
    private fun queueNative(inputBuffer: ByteBuffer, frames: Int): Boolean {
        val start = inputBuffer.position()
        val bytes = frames * ch * 4
        var src: ByteBuffer = inputBuffer
        var off = start
        if (!inputBuffer.isDirect || (start and 3) != 0) {
            // Нативной части нужен прямой буфер и выровненные float: копируем один раз во внутренний буфер.
            var d = inDirect
            if (d == null || d.capacity() < bytes) {
                d = ByteBuffer.allocateDirect(max(bytes, 32768) * 2).order(ByteOrder.nativeOrder())
                inDirect = d
            }
            d.clear()
            val lim = inputBuffer.limit()
            inputBuffer.limit(start + bytes)
            d.put(inputBuffer)
            inputBuffer.limit(lim)
            inputBuffer.position(start)
            src = d
            off = 0
        }
        val cap = ((frames.toLong() * up + down - 1) / down + 128).toInt()
        val ob = replaceOutputBuffer(cap * ch * 4)
        val n = try {
            NativeResampler.nativeProcess(handle, src, off, frames, false, ob, cap)
        } catch (t: Throwable) {
            -1
        }
        if (n < 0) {
            destroyHandle()
            enterFallback(mode, cutoffRatio.coerceIn(CUTOFF_MIN, CUTOFF_MAX))
            ob.position(0)
            ob.limit(0)
            return false
        }
        inputBuffer.position(start + bytes)
        ob.position(0)
        ob.limit(n * ch * 4)
        totalIn += frames
        outCount += n
        return true
    }

    private fun endNative() {
        // Хвост фильтра: подаём тишину и дописываем остаток, но не дальше длины входа × коэффициент.
        val zeros = TAIL_FRAMES
        val bytes = zeros * ch * 4
        var d = inDirect
        if (d == null || d.capacity() < bytes) {
            d = ByteBuffer.allocateDirect(max(bytes, 32768) * 2).order(ByteOrder.nativeOrder())
            inDirect = d
        }
        d.clear()
        for (i in 0 until bytes step 4) d.putFloat(i, 0f)
        val cap = ((zeros.toLong() * up + down - 1) / down + 128).toInt()
        val ob = replaceOutputBuffer(cap * ch * 4)
        val n = try {
            NativeResampler.nativeProcess(handle, d, 0, zeros, false, ob, cap)
        } catch (t: Throwable) {
            -1
        }
        val maxTotal = (totalIn * up + down - 1) / down
        val room = max(0L, maxTotal - outCount)
        val w = if (n < 0) 0 else min(n.toLong(), room).toInt()
        ob.position(0)
        ob.limit(w * ch * 4)
        outCount += w
    }

    override fun onQueueEndOfStream() {
        if (up == 0) return
        if (handle != 0L) {
            endNative()
            return
        }
        // Хвост фильтра: дополняем нулями и дописываем остаток, но не дальше длины входа × коэффициент.
        ensure(bufFrames + half)
        java.util.Arrays.fill(buf, bufFrames * ch, (bufFrames + half) * ch, 0f)
        bufFrames += half
        val maxTotal = (totalIn * up + down - 1) / down
        val maxOut = (half.toLong() * up + down - 1) / down + 3
        val out = replaceOutputBuffer((maxOut * ch * 4).toInt())
        produce(out, maxTotal)
        out.flip()
    }

    /** Считает выходные кадры, пока хватает входных данных и не достигнут предел cap. */
    private fun produce(out: ByteBuffer, cap: Long) {
        val b = buf
        val c = coef
        val chn = ch
        val hf = half
        val tp = taps
        while (outCount < cap && ri + hf < bufFrames) {
            val cb = phase * tp
            var s = (ri - (hf - 1)) * chn
            when (chn) {
                1 -> {
                    var a = 0f
                    for (j in 0 until tp) {
                        a += c[cb + j] * b[s]
                        s++
                    }
                    out.putFloat(lim(a))
                }
                2 -> {
                    var a0 = 0f
                    var a1 = 0f
                    for (j in 0 until tp) {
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
                    for (j in 0 until tp) {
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
        val keep = ri - (half - 1)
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
        ensure(half + 1)
        java.util.Arrays.fill(buf, 0, (half - 1) * ch, 0f)
        bufFrames = half - 1
        ri = half - 1
        phase = 0
        totalIn = 0L
        outCount = 0L
    }

    /** Мягкое колено: до KNEE сигнал не меняется, выше плавно прижимается к 1,0 и не достигает его. NaN даёт 0. */
    private fun lim(v: Float): Float {
        if (v != v) return 0f
        var a = abs(v)
        if (a <= KNEE) return v
        if (a > 64f) a = 64f
        val t = (a - KNEE) / (1f - KNEE)
        val y = KNEE + (1f - KNEE) * (t / (1f + t))
        return if (v < 0f) -y else y
    }

    /** Таблица фаз: up × TAPS коэффициентов, каждая фаза нормирована на сумму 1 (единичное усиление). */
    private fun buildCoef() {
        coef = buildCoefTable(up, down, half, beta, curCutoff)
    }

    private fun buildCoefTable(upN: Int, downN: Int, hf: Int, bt: Double, cutoff: Float): FloatArray {
        val tp = hf * 2
        val c = FloatArray(upN * tp)
        val tmp = DoubleArray(tp)
        val i0b = i0(bt)
        // Понижение частоты: срез уменьшается пропорционально, чтобы выше нового Найквиста ничего не осталось.
        val fc = cutoff.toDouble() * min(1.0, upN.toDouble() / downN.toDouble())
        for (p in 0 until upN) {
            val frac = p.toDouble() / upN
            var sum = 0.0
            for (j in 0 until tp) {
                val d = (j - hf + 1) - frac
                val x = fc * d
                val sinc = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)
                val u = d / hf
                val w = if (abs(u) >= 1.0) 0.0 else i0(bt * sqrt(1.0 - u * u)) / i0b
                val v = fc * sinc * w
                tmp[j] = v
                sum += v
            }
            val base = p * tp
            for (j in 0 until tp) c[base + j] = (tmp[j] / sum).toFloat()
        }
        return c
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
        /** SW: половина длины фильтра в отсчётах входа (56 отсчётов на фазу) и параметр окна Кайзера. */
        const val SW_HALF = 28
        const val SW_BETA = 9.0

        /** SoX-Ultra: половина длины фильтра (112 отсчётов на фазу) и параметр окна Кайзера. */
        const val SOX_HALF = 56
        const val SOX_BETA = 10.5

        /** Предел числа фаз: 44,1 кГц → 384 кГц даёт 1280. */
        const val MAX_PHASES = 2048

        const val MAX_CH = 8

        /** Нулевых кадров для вытеснения хвоста из нативного ресемплера. */
        const val TAIL_FRAMES = 128

        /** Колено мягкого ограничения выхода. */
        const val KNEE = 0.985f

        /** Срез относительно Найквиста входа: допустимый диапазон и значение по умолчанию. */
        const val CUTOFF_MIN = 0.80f
        const val CUTOFF_MAX = 0.99f
        const val DEFAULT_CUTOFF = 0.96f
    }
}
