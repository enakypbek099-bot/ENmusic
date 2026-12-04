package com.enmusic.app.player

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Куда сейчас идёт звук. От этого зависит набор параметров скрытого режима. */
enum class PunchRoute { PHONE, USB, BLUETOOTH }

private class Band(val shelf: Boolean, val f: Double, val gain: Double, val q: Double)

private class Profile(
    val pre: Double,
    val hpf: Double,
    val bassMono: Double,
    val xover: Double,
    val compThr: Double,
    val bands: List<Band>,
    val deF: Double,
    val deQ: Double,
    val deThr: Double,
    val deMax: Double,
    val mid: Double,
    val side: Double,
    val roomMs: Double,
    val room: Double,
    val ceiling: Double
)

/**
 * Три набора параметров. Цепочка у всех одна, меняются только числа.
 * Для ярких наушников (твитер Realme Buds Air6 Pro): мягкая тональность, без подъёма верхней середины,
 * широкий спад 5-10 кГц, сибилянты гасит динамический De-Esser, бас плотный и сухой, без гула.
 * Стартовые значения, их можно подстроить на слух.
 */
private object Profiles {
    private val head = listOf(
        Band(false, 55.0, 1.0, 1.3),
        Band(false, 160.0, 1.0, 1.0),
        Band(false, 330.0, -2.0, 1.2),
        Band(false, 6000.0, -2.0, 1.0),
        Band(true, 10000.0, -1.5, 0.7)
    )
    private val speaker = listOf(
        Band(false, 100.0, 1.0, 1.8),
        Band(false, 330.0, -1.5, 1.2),
        Band(false, 6000.0, -1.5, 1.0)
    )

    // Проводные и USB наушники.
    val usb = Profile(-2.0, 30.0, 110.0, 120.0, -18.0, head, 6500.0, 1.2, -27.0, 4.0, 0.0, 0.0, 0.0, 0.0, -0.5)

    // Bluetooth: потолок ниже, у кодеков (SBC/AAC/LDAC) после сжатия бывают межсэмпловые выбросы.
    val bluetooth = Profile(-2.0, 30.0, 110.0, 120.0, -18.0, head, 6500.0, 1.2, -27.0, 4.0, 0.0, 0.0, 0.0, 0.0, -1.0)

    // «Этот смартфон», Bluetooth колонки и автомобиль: динамик не играет ниже ~100 Гц, бас не поднимаем.
    val phone = Profile(-3.0, 60.0, 120.0, 120.0, -18.0, speaker, 6500.0, 1.2, -27.0, 3.0, 0.0, 0.0, 0.0, 0.0, -1.0)

    fun of(r: PunchRoute): Profile = when (r) {
        PunchRoute.USB -> usb
        PunchRoute.BLUETOOTH -> bluetooth
        PunchRoute.PHONE -> phone
    }
}

/** Биквад в двойной точности (transposed DF2): на низких частотах float даёт шум и хрип. */
private class Bq {
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var z1 = 0.0
    private var z2 = 0.0

    fun run(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }

    private fun set(nb0: Double, nb1: Double, nb2: Double, a0: Double, na1: Double, na2: Double): Bq {
        b0 = nb0 / a0
        b1 = nb1 / a0
        b2 = nb2 / a0
        a1 = na1 / a0
        a2 = na2 / a0
        return this
    }

    private fun w0(f: Double, fs: Double): Double = 2.0 * PI * min(f, fs * 0.45) / fs

    fun lp(f: Double, q: Double, fs: Double): Bq {
        val w = w0(f, fs)
        val c = cos(w)
        val al = sin(w) / (2.0 * q)
        return set((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al)
    }

    fun hp(f: Double, q: Double, fs: Double): Bq {
        val w = w0(f, fs)
        val c = cos(w)
        val al = sin(w) / (2.0 * q)
        return set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al)
    }

    fun bp(f: Double, q: Double, fs: Double): Bq {
        val w = w0(f, fs)
        val c = cos(w)
        val al = sin(w) / (2.0 * q)
        return set(al, 0.0, -al, 1 + al, -2 * c, 1 - al)
    }

    fun peak(f: Double, gainDb: Double, q: Double, fs: Double): Bq {
        val a = 10.0.pow(gainDb / 40.0)
        val w = w0(f, fs)
        val c = cos(w)
        val al = sin(w) / (2.0 * q)
        return set(1 + al * a, -2 * c, 1 - al * a, 1 + al / a, -2 * c, 1 - al / a)
    }

    fun highShelf(f: Double, gainDb: Double, q: Double, fs: Double): Bq {
        val a = 10.0.pow(gainDb / 40.0)
        val w = w0(f, fs)
        val c = cos(w)
        val sq = 2.0 * sqrt(a) * (sin(w) / (2.0 * q))
        return set(
            a * ((a + 1) + (a - 1) * c + sq),
            -2 * a * ((a - 1) + (a + 1) * c),
            a * ((a + 1) + (a - 1) * c - sq),
            (a + 1) - (a - 1) * c + sq,
            2 * ((a - 1) - (a + 1) * c),
            (a + 1) - (a - 1) * c - sq
        )
    }
}

private const val BUTT = 0.70710678118

private fun db(x: Double): Double = 10.0.pow(x / 20.0)

/**
 * Вся цепочка для одного набора параметров.
 * Порядок: усиление запаса, HPF, Bass Mono (боковой канал выше fc), басовый компрессор до PEQ,
 * PEQ, динамический De-Esser на Mid, матрица Mid/Side с лёгкой комнатой, True Peak лимитер.
 */
private class Chain(p: Profile, private val fs: Double) {
    var outL = 0.0
    var outR = 0.0

    private val pre = db(p.pre)
    private val hpM = Bq().hp(p.hpf, 0.70, fs)
    private val hpS = Bq().hp(p.hpf, 0.70, fs)
    private val sHp1 = Bq().hp(p.bassMono, BUTT, fs)
    private val sHp2 = Bq().hp(p.bassMono, BUTT, fs)

    // Басовый компрессор: LR4 делит Mid, сжимается только низ (до 120 Гц), верх = Mid минус низ.
    private val xl1 = Bq().lp(p.xover, BUTT, fs)
    private val xl2 = Bq().lp(p.xover, BUTT, fs)
    private val compThr = p.compThr
    private val ratio = 3.5
    private val knee = 6.0
    private val msCoef = 1.0 - exp(-1.0 / (fs * 0.010))
    private val atkC = exp(-1.0 / (fs * 0.020))
    private val relC = exp(-1.0 / (fs * 0.075))
    private var ms = 0.0
    private var gr = 0.0

    private val peqM = Array(p.bands.size) { i -> band(p.bands[i]) }
    private val peqS = Array(p.bands.size) { i -> band(p.bands[i]) }

    // De-Esser: полоса около 6.5 кГц, работает только когда полоса выше порога.
    private val deBp = Bq().bp(p.deF, p.deQ, fs)
    private val deThr = p.deThr
    private val deRatio = 4.0
    private val deMax = p.deMax
    private val deEnvRel = exp(-1.0 / (fs * 0.030))
    private val deAtk = exp(-1.0 / (fs * 0.001))
    private val deRel = exp(-1.0 / (fs * 0.040))
    private var deEnv = 0.0
    private var deGr = 0.0

    private val midG = db(p.mid)
    private val sideG = db(p.side)

    // Комната 250 Гц - 4 кГц: задержанная копия Mid уходит в Side, поэтому в моно она сокращается.
    private val roomLen = if (p.room > 0.0) max(1, Math.round(p.roomMs * fs / 1000.0).toInt()) else 0
    private val roomBuf = DoubleArray(max(1, roomLen))
    private var roomPos = 0
    private val room = p.room
    private val rHp = Bq().hp(250.0, BUTT, fs)
    private val rLp = Bq().lp(4000.0, BUTT, fs)

    // True Peak лимитер: опережение 5 мс, оценка межсэмпловых пиков (4x), релиз 80 мс.
    private val look = max(8, (fs * 0.005).toInt())
    private val delay = look + 7
    val tailFrames = delay
    private val ceil = db(p.ceiling)
    private val limRel = exp(-1.0 / (fs * 0.080))
    private val dlL = DoubleArray(delay)
    private val dlR = DoubleArray(delay)
    private var dPos = 0
    private val hL = DoubleArray(16)
    private val hR = DoubleArray(16)
    private val cap = look + 1
    private val qv = DoubleArray(cap)
    private val qi = LongArray(cap)
    private var qHead = 0
    private var qCount = 0
    private var n = 0L
    private val mr = DoubleArray(look) { 1.0 }
    private var mp = 0
    private var mSum = look.toDouble()
    private var gs = 1.0

    private fun band(b: Band): Bq =
        if (b.shelf) Bq().highShelf(b.f, b.gain, b.q, fs) else Bq().peak(b.f, b.gain, b.q, fs)

    fun process(inL: Double, inR: Double) {
        var m = (inL + inR) * 0.5 * pre
        var s = (inL - inR) * 0.5 * pre

        m = hpM.run(m)
        s = hpS.run(s)

        // Bass Mono: ниже частоты среза стерео-разница убирается, бас остаётся строго по центру.
        s = sHp2.run(sHp1.run(s))

        // Басовый компрессор (RMS-детектор без пульсации на частоте баса).
        val low = xl2.run(xl1.run(m))
        val high = m - low
        ms += (low * low - ms) * msCoef
        val lvl = 10.0 * log10(ms + 1e-12) + 3.0103
        val over = lvl - compThr
        val red = when {
            2.0 * over < -knee -> 0.0
            2.0 * abs(over) <= knee -> (1.0 / ratio - 1.0) * (over + knee / 2.0).pow(2) / (2.0 * knee)
            else -> (1.0 / ratio - 1.0) * over
        }
        val c = if (red < gr) atkC else relC
        gr = red + (gr - red) * c
        m = high + low * db(gr)

        for (b in peqM) m = b.run(m)
        for (b in peqS) s = b.run(s)

        // Динамический De-Esser.
        val bnd = deBp.run(m)
        val a = abs(bnd)
        deEnv = if (a > deEnv) a else deEnv * deEnvRel
        val dOver = 20.0 * log10(deEnv + 1e-9) - deThr
        val dRed = if (dOver > 0.0) min(deMax, dOver * (1.0 - 1.0 / deRatio)) else 0.0
        val dc = if (dRed > deGr) deAtk else deRel
        deGr = dRed + (deGr - dRed) * dc
        m -= (1.0 - db(-deGr)) * bnd

        // Комната и Mid/Side.
        if (roomLen > 0) {
            val send = rLp.run(rHp.run(m))
            val back = roomBuf[roomPos]
            roomBuf[roomPos] = send
            roomPos = (roomPos + 1) % roomLen
            s = s * sideG + back * room
        } else {
            s *= sideG
        }
        m *= midG

        limit(m + s, m - s)
    }

    private fun limit(l: Double, r: Double) {
        // Межсэмпловый пик между отсчётами h[7] и h[8] (окно 16 отсчётов).
        System.arraycopy(hL, 1, hL, 0, 15)
        System.arraycopy(hR, 1, hR, 0, 15)
        hL[15] = l
        hR[15] = r
        var pk = max(abs(hL[7]), abs(hR[7]))
        for (p in 0..2) {
            val k = ISP[p]
            var yl = 0.0
            var yr = 0.0
            for (i in 0..15) {
                yl += k[i] * hL[i]
                yr += k[i] * hR[i]
            }
            pk = max(pk, max(abs(yl), abs(yr)))
        }
        val d = if (pk > ceil) ceil / pk else 1.0

        // Минимум по окну опережения.
        while (qCount > 0 && qv[(qHead + qCount - 1) % cap] >= d) qCount--
        val tail = (qHead + qCount) % cap
        qv[tail] = d
        qi[tail] = n
        qCount++
        while (qi[qHead] <= n - look) {
            qHead = (qHead + 1) % cap
            qCount--
        }
        val mn = qv[qHead]
        n++

        // Скользящее среднее даёт плавную атаку, затем медленный релиз.
        mSum += mn - mr[mp]
        mr[mp] = mn
        mp = (mp + 1) % look
        val g = min(1.0, mSum / look)
        gs = if (g < gs) g else g + (gs - g) * limRel

        val oL = dlL[dPos]
        val oR = dlR[dPos]
        dlL[dPos] = l
        dlR[dPos] = r
        dPos = (dPos + 1) % delay
        outL = oL * gs
        outR = oR * gs
    }

    companion object {
        private val ISP: Array<DoubleArray> = Array(3) { p ->
            val f = (p + 1) / 4.0
            val c = DoubleArray(16) { k ->
                val t = (k - 7) - f
                val sinc = if (abs(t) < 1e-9) 1.0 else sin(PI * t) / (PI * t)
                sinc * 0.5 * (1.0 + cos(PI * t / 8.0))
            }
            val sum = c.sum()
            DoubleArray(16) { c[it] / sum }
        }
    }
}

/**
 * Скрытый режим «Spatial Punch». Включается сам, когда идёт воспроизведение, никакого интерфейса нет.
 * Работает с 16-битным стерео (как StereoProcessor), для остальных форматов неактивен.
 */
@OptIn(UnstableApi::class)
class SpatialPunchProcessor : BaseAudioProcessor() {
    @Volatile
    var route: PunchRoute = PunchRoute.PHONE

    private var rate = 44100.0
    private var chain: Chain? = null
    private var curRoute = PunchRoute.PHONE

    // 0 = норма, 1 = плавное затухание перед сменой набора, 2 = плавный возврат.
    private var swap = 0
    private var fade = 0.0
    private var fadeTarget = 1.0
    private var fadeStep = 0.0
    private var seed = 12345

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return if (ENABLED && inputAudioFormat.encoding == C.ENCODING_PCM_16BIT && inputAudioFormat.channelCount == 2) {
            rate = inputAudioFormat.sampleRate.toDouble()
            inputAudioFormat
        } else {
            AudioProcessor.AudioFormat.NOT_SET
        }
    }

    /**
     * Новый поток: чистая цепочка и актуальный маршрут.
     * ramp = true: короткий выход из тишины (после перемотки), false: сразу единичное усиление (смена трека).
     */
    private fun resetStream(ramp: Boolean) {
        chain = null
        swap = 0
        curRoute = route
        if (ramp) {
            fade = 0.0
            fadeTarget = 1.0
            fadeStep = 1.0 / (rate * 0.004)
        } else {
            fade = 1.0
            fadeTarget = 1.0
            fadeStep = 0.0
        }
    }

    override fun onFlush() {
        resetStream(true)
    }

    override fun onReset() {
        chain = null
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frames = inputBuffer.remaining() / 4
        val out = replaceOutputBuffer(frames * 4)
        val want = route
        // Защита от «залипшего» состояния: fade вне диапазона или NaN даёт тишину при живом потоке.
        if (!(fade in 0.0..1.0) || !(fadeTarget in 0.0..1.0)) resetStream(false)
        var c = chain ?: Chain(Profiles.of(curRoute), rate).also { chain = it }
        for (i in 0 until frames) {
            if (swap != 1 && want != curRoute) {
                swap = 1
                fadeTarget = 0.0
                fadeStep = -1.0 / (rate * 0.012)
            }
            if (swap == 1 && fade <= 0.0) {
                curRoute = want
                c = Chain(Profiles.of(curRoute), rate)
                chain = c
                swap = 2
                fadeTarget = 1.0
                fadeStep = 1.0 / (rate * 0.040)
            }
            if (fade != fadeTarget) {
                fade += fadeStep
                if ((fadeStep > 0.0 && fade >= fadeTarget) || (fadeStep < 0.0 && fade <= fadeTarget)) {
                    fade = fadeTarget
                    if (swap == 2) swap = 0
                }
            }
            val l = inputBuffer.getShort() / 32768.0
            val r = inputBuffer.getShort() / 32768.0
            c.process(l, r)
            if (!(abs(c.outL) < 4.0) || !(abs(c.outR) < 4.0)) {
                c = Chain(Profiles.of(curRoute), rate)
                chain = c
            }
            out.putShort(toShort(c.outL * fade))
            out.putShort(toShort(c.outR * fade))
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    /** Хвост задержки лимитера в конце трека, чтобы последние 5 мс не терялись. */
    override fun onQueueEndOfStream() {
        val c = chain
        if (c == null) {
            resetStream(false)
            return
        }
        val out = replaceOutputBuffer(c.tailFrames * 4)
        for (i in 0 until c.tailFrames) {
            c.process(0.0, 0.0)
            out.putShort(toShort(c.outL * fade))
            out.putShort(toShort(c.outR * fade))
        }
        out.flip()
        // Конец потока: состояние не должно переходить в следующий трек, даже если DefaultAudioSink
        // не вызовет flush() (одинаковый формат, AudioTrack переиспользуется).
        resetStream(false)
    }

    private fun rnd(): Double {
        seed = seed * 1664525 + 1013904223
        return (seed ushr 8) / 16777216.0
    }

    /** Округление до 16 бит с треугольным дизерингом, в полной тишине дизеринг выключен. */
    private fun toShort(v: Double): Short {
        val d = if (abs(v) < 3.0e-6) 0.0 else rnd() - rnd()
        val x = Math.round(v * 32768.0 + d)
        return (if (x > 32767L) 32767L else if (x < -32768L) -32768L else x).toShort()
    }

    companion object {
        /** Аварийный выключатель: false убирает скрытый режим целиком. */
        const val ENABLED = true
    }
}

/**
 * Следит за выходным устройством и выбирает набор параметров:
 * «Этот смартфон» (и колонки, автомобиль) / USB и проводные наушники / Bluetooth наушники.
 * Определение то же, что показывает экран «Сейчас играет» (AudioRoute).
 */
class SpatialPunchRoute(private val ctx: Context, private val punch: SpatialPunchProcessor) {
    private val am: AudioManager? = ctx.getSystemService(AudioManager::class.java)
    private val cb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refresh()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refresh()
        }
    }

    fun start() {
        refresh()
        am?.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
    }

    fun stop() {
        try {
            am?.unregisterAudioDeviceCallback(cb)
        } catch (t: Throwable) {
        }
    }

    private fun refresh() {
        val d = AudioRoute.detect(ctx)
        punch.route = when {
            d == null -> PunchRoute.PHONE
            d.spkr || d.car -> PunchRoute.PHONE
            d.bt -> PunchRoute.BLUETOOTH
            else -> PunchRoute.USB
        }
    }
}
