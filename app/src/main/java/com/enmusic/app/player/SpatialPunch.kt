package com.enmusic.app.player

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.Spatializer
import android.media.audiofx.AudioEffect
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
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
import kotlin.math.tanh

/**
 * Куда сейчас идёт звук. От этого зависит набор параметров скрытого режима.
 * PHONE: динамик смартфона (Galaxy S23 / S24), BLUETOOTH: беспроводные наушники (Realme Buds Air 6 Pro),
 * USB: проводные / USB-C наушники, OTHER: авто, CarPlay, внешние и Bluetooth-колонки.
 */
enum class PunchRoute { PHONE, BLUETOOTH, USB, OTHER }

/** shelf = true: полка (ниже 1 кГц это низкочастотная полка, выше 1 кГц высокочастотная), иначе колокол. */
private class Band(val shelf: Boolean, val f: Double, val gain: Double, val q: Double)

private data class Profile(
    val pre: Double,
    val hpf: Double,
    val bassMono: Double,
    val xover: Double,
    val compThr: Double,
    val lpf: Double,
    val harm: Double,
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

/** Потолок лимитера, когда активен Dolby Atmos / системный Spatializer, dBFS. */
private const val SPATIAL_CEILING = -2.0

/** Auto-Leveler: целевой RMS (dBFS), максимальный подъём и ослабление (dB), окно усреднения (с), порог тишины (dBFS). */
private const val LEV_TARGET = -13.5
private const val LEV_MAX_UP = 4.0
private const val LEV_MAX_DOWN = 3.5
private const val LEV_WINDOW_S = 1.75
private const val LEV_GATE_DB = -48.0

/** Harmonic Bass: сила насыщения и асимметрия (даёт чётные гармоники). */
private const val HARM_DRIVE = 3.0
private const val HARM_BIAS = 0.3

/**
 * Четыре набора параметров. Цепочка у всех одна, меняются только числа.
 * Все расчёты ведутся в Double с учётом реальной частоты дискретизации (fs),
 * поэтому тембр одинаков для 44.1 кГц (AAC/MP3) и 48 кГц (Opus).
 */
private object Profiles {

    // Динамик Samsung Galaxy S23 / S24: жирный внутренний бас в стиле iPhone, кино-объём без «ц-с».
    val phone = Profile(
        pre = -0.8,
        hpf = 60.0,
        bassMono = 135.0,
        xover = 145.0,
        compThr = -16.5,
        lpf = 17500.0,
        harm = 0.22,
        bands = listOf(
            Band(false, 95.0, 3.2, 1.3),
            Band(false, 195.0, -1.4, 1.2),
            Band(false, 360.0, 0.8, 1.0),
            Band(false, 1250.0, 1.4, 1.0),
            Band(false, 4500.0, -2.2, 1.2),
            Band(true, 6800.0, -3.5, 0.9)
        ),
        deF = 6200.0,
        deQ = 1.1,
        deThr = -30.0,
        deMax = 5.5,
        mid = 0.0,
        side = 1.8,
        roomMs = 9.5,
        room = 0.08,
        ceiling = -0.7
    )

    // Realme Buds Air 6 Pro: кинематографичный стиль AirPods Pro 3, глубокий саббас, мягкий планарный твитер.
    val bluetooth = Profile(
        pre = -0.5,
        hpf = 26.0,
        bassMono = 125.0,
        xover = 120.0,
        compThr = -17.5,
        lpf = 17500.0,
        harm = 0.0,
        bands = listOf(
            Band(true, 55.0, 2.5, 0.8),
            Band(false, 165.0, -1.8, 1.1),
            Band(false, 380.0, 0.8, 0.9),
            Band(false, 1100.0, 1.2, 0.9),
            Band(false, 4800.0, -2.8, 1.3),
            Band(true, 7600.0, -2.5, 0.9)
        ),
        deF = 6200.0,
        deQ = 1.2,
        deThr = -29.0,
        deMax = 4.5,
        mid = 0.0,
        side = 2.0,
        roomMs = 9.0,
        room = 0.07,
        ceiling = -0.6
    )

    // Проводные / USB-C DAC наушники: глубокий студийно-кинематографичный стиль AirPods Max.
    val usb = Profile(
        pre = -0.5,
        hpf = 22.0,
        bassMono = 110.0,
        xover = 115.0,
        compThr = -17.5,
        lpf = 20000.0,
        harm = 0.0,
        bands = listOf(
            Band(true, 48.0, 2.8, 0.75),
            Band(false, 175.0, -1.5, 1.1),
            Band(false, 420.0, 0.6, 0.9),
            Band(false, 3200.0, 0.8, 1.1),
            Band(true, 8000.0, -1.2, 0.8)
        ),
        deF = 6800.0,
        deQ = 1.2,
        deThr = -27.0,
        deMax = 3.0,
        mid = 0.0,
        side = 1.2,
        roomMs = 7.0,
        room = 0.04,
        ceiling = -0.5
    )

    // Авто / CarPlay / Bluetooth-колонки.
    val other = Profile(
        pre = -0.8,
        hpf = 42.0,
        bassMono = 120.0,
        xover = 120.0,
        compThr = -16.5,
        lpf = 17500.0,
        harm = 0.0,
        bands = listOf(
            Band(false, 85.0, 2.5, 1.1),
            Band(false, 200.0, -1.5, 1.1),
            Band(false, 2000.0, 1.4, 1.0),
            Band(true, 7500.0, -1.8, 0.9)
        ),
        deF = 6500.0,
        deQ = 1.2,
        deThr = -28.0,
        deMax = 3.5,
        mid = 0.0,
        side = 1.0,
        roomMs = 0.0,
        room = 0.0,
        ceiling = -0.9
    )

    fun of(r: PunchRoute): Profile = when (r) {
        PunchRoute.PHONE -> phone
        PunchRoute.BLUETOOTH -> bluetooth
        PunchRoute.USB -> usb
        PunchRoute.OTHER -> other
    }

    /** Без системного Dolby и без расширения: сцена не расширяется, комнаты нет. */
    private fun plain(base: Profile): Profile = base.copy(side = 0.0, room = 0.0, roomMs = 0.0)

    /** «Пространственный звук»: side +1.5…2.2 дБ и лёгкая комната (если системный Spatializer не активен). */
    private fun spatialWide(r: PunchRoute, base: Profile, sys: Boolean): Profile {
        val side = when (r) {
            PunchRoute.PHONE -> 2.0
            PunchRoute.BLUETOOTH -> 2.2
            PunchRoute.USB -> 1.5
            PunchRoute.OTHER -> 1.8
        }
        val ms = when (r) {
            PunchRoute.PHONE -> 9.5
            PunchRoute.BLUETOOTH -> 9.0
            PunchRoute.USB -> 7.0
            PunchRoute.OTHER -> 8.0
        }
        return base.copy(
            side = side,
            room = if (sys) 0.0 else 0.06,
            roomMs = ms,
            ceiling = if (sys) min(base.ceiling, SPATIAL_CEILING) else base.ceiling
        )
    }

    /**
     * Фирменный пресет «Dolby-style Music» поверх профиля выхода: тёплый глубокий бас (+1.5…2.5 дБ),
     * чёткий вокал (+1 дБ около 2.5 кГц), воздушный верх (+1.5 дБ, полка 10…12 кГц),
     * шире сцена (side +1.8…2.4 дБ) и мягкие ранние отражения (room 0.09…0.11, 11…13 мс).
     */
    private fun dolbyStyle(r: PunchRoute, base: Profile): Profile {
        val t = when (r) {
            PunchRoute.PHONE -> Tune(90.0, 1.5, 10500.0, 2.2, 0.10, 12.0)
            PunchRoute.BLUETOOTH -> Tune(55.0, 2.2, 11000.0, 2.4, 0.11, 13.0)
            PunchRoute.USB -> Tune(50.0, 2.5, 12000.0, 1.8, 0.09, 11.0)
            PunchRoute.OTHER -> Tune(75.0, 2.0, 10500.0, 2.0, 0.09, 11.0)
        }
        return base.copy(
            pre = base.pre - 1.0,
            bands = base.bands + listOf(
                Band(true, t.bassF, t.bassG, 0.8),
                Band(false, 2500.0, 1.0, 0.9),
                Band(true, t.airF, 1.5, 0.8)
            ),
            side = t.side,
            room = t.room,
            roomMs = t.roomMs
        )
    }

    /**
     * Выбор набора параметров.
     * Dolby Atmos + системный Dolby/Spatializer: чистый профиль, side и room = 0, потолок -2 dBFS.
     * Dolby Atmos без системного: пресет Dolby-style Music.
     * Пространственный звук: расширение стерео. Оба выключены: без расширения.
     */
    fun resolve(r: PunchRoute, sys: Boolean, wide: Boolean, dolby: Boolean): Resolved {
        val base = of(r)
        return when {
            dolby && sys -> Resolved(base, true)
            dolby -> Resolved(dolbyStyle(r, base), false)
            wide -> Resolved(spatialWide(r, base, sys), false)
            sys -> Resolved(base, true)
            else -> Resolved(plain(base), false)
        }
    }
}

/** Параметры пресета Dolby-style Music для одного типа выхода. */
private class Tune(
    val bassF: Double,
    val bassG: Double,
    val airF: Double,
    val side: Double,
    val room: Double,
    val roomMs: Double
)

/** Результат выбора: профиль и флаг spatial для Chain (true: side/room обнулены, потолок -2 dBFS). */
private class Resolved(val profile: Profile, val spatial: Boolean)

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

    fun lowShelf(f: Double, gainDb: Double, q: Double, fs: Double): Bq {
        val a = 10.0.pow(gainDb / 40.0)
        val w = w0(f, fs)
        val c = cos(w)
        val sq = 2.0 * sqrt(a) * (sin(w) / (2.0 * q))
        return set(
            a * ((a + 1) - (a - 1) * c + sq),
            2 * a * ((a - 1) - (a + 1) * c),
            a * ((a + 1) - (a - 1) * c - sq),
            (a + 1) + (a - 1) * c + sq,
            -2 * ((a - 1) + (a + 1) * c),
            (a + 1) + (a - 1) * c - sq
        )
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
 * Порядок: усиление запаса, HPF, анти-кодек LPF, Bass Mono (боковой канал выше fc), басовый компрессор до PEQ,
 * Harmonic Bass (только низкая полоса), PEQ, динамический De-Esser на Mid, матрица Mid/Side с лёгкой комнатой,
 * Auto-Leveler, True Peak лимитер.
 * spatial = true: потолок не выше -2 dBFS, side и room обнуляются (нет фазовых конфликтов с системным
 * Dolby Atmos / Spatializer); EQ, Harmonic Bass, Auto-Leveler и лимитер продолжают работать.
 */
private class Chain(p: Profile, private val fs: Double, spatial: Boolean) {
    var outL = 0.0
    var outR = 0.0

    private val pre = db(p.pre)
    private val hpM = Bq().hp(p.hpf, 0.70, fs)
    private val hpS = Bq().hp(p.hpf, 0.70, fs)

    // Мягкий анти-кодек фильтр: убирает ВЧ-песок сжатых MP3 / AAC 128k (12 дБ/окт).
    private val lpM = Bq().lp(p.lpf, BUTT, fs)
    private val lpS = Bq().lp(p.lpf, BUTT, fs)

    private val sHp1 = Bq().hp(p.bassMono, BUTT, fs)
    private val sHp2 = Bq().hp(p.bassMono, BUTT, fs)

    // Басовый компрессор: LR4 делит Mid, сжимается только низ (до xover), верх = Mid минус низ.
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

    // Harmonic Bass: мягкая tanh-сатурация только низкой полосы (< xover). Небольшое смещение даёт
    // чётные гармоники, нечётные дают сама tanh. Высокочастотный фильтр убирает постоянную составляющую.
    private val harm = p.harm
    private val harmNorm = 1.0 / HARM_DRIVE
    private val harmDc = tanh(HARM_BIAS)
    private val harmHp1 = Bq().hp(max(40.0, p.hpf * 1.2), BUTT, fs)
    private val harmHp2 = Bq().hp(max(40.0, p.hpf * 1.2), BUTT, fs)

    private val peqM = Array(p.bands.size) { i -> band(p.bands[i]) }
    private val peqS = Array(p.bands.size) { i -> band(p.bands[i]) }

    // De-Esser: полоса около 6-7 кГц, работает только когда полоса выше порога.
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

    // При активном системном Spatializer: side = 0 dB (без расширения стерео), комната выключена.
    private val sideG = db(if (spatial) 0.0 else p.side)
    private val room = if (spatial) 0.0 else p.room

    // Комната 250 Гц - 4 кГц: задержанная копия Mid уходит в Side, поэтому в моно она сокращается.
    private val roomLen = if (room > 0.0) max(1, Math.round(p.roomMs * fs / 1000.0).toInt()) else 0
    private val roomBuf = DoubleArray(max(1, roomLen))
    private var roomPos = 0
    private val rHp = Bq().hp(250.0, BUTT, fs)
    private val rLp = Bq().lp(4000.0, BUTT, fs)

    // Auto-Leveler (RMS, окно ~1.75 с): целевой уровень -13.5 dBFS, подъём тихих до +4.0 dB, ослабление громких до -3.5 dB.
    // Пока уровень ниже порога тишины (-48 dBFS), оценка и целевое усиление заморожены (нет «накачки» в паузах).
    private val lvGate = 10.0.pow(LEV_GATE_DB / 10.0)
    private val lvGateC = 1.0 - exp(-1.0 / (fs * 0.100))
    private val lvSlowK = 1.0 / (fs * LEV_WINDOW_S)
    private val lvMinCount = (fs * 0.25).toLong()
    private val lvAtk = 1.0 - exp(-1.0 / (fs * 0.8))
    private val lvRel = 1.0 - exp(-1.0 / (fs * 2.5))
    private var lvGateEnv = 0.0
    private var lvPw = 0.0
    private var lvCount = 0L
    private var lvTick = 0
    private var lvTgt = 1.0
    private var lvG = 1.0

    // True Peak лимитер: опережение 5 мс, оценка межсэмпловых пиков (4x), релиз 80 мс.
    private val look = max(8, (fs * 0.005).toInt())
    private val delay = look + 7
    val tailFrames = delay
    private val ceil = db(if (spatial) min(p.ceiling, SPATIAL_CEILING) else p.ceiling)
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

    private fun band(b: Band): Bq = when {
        !b.shelf -> Bq().peak(b.f, b.gain, b.q, fs)
        b.f < 1000.0 -> Bq().lowShelf(b.f, b.gain, b.q, fs)
        else -> Bq().highShelf(b.f, b.gain, b.q, fs)
    }

    fun process(inL: Double, inR: Double) {
        var m = (inL + inR) * 0.5 * pre
        var s = (inL - inR) * 0.5 * pre

        m = hpM.run(m)
        s = hpS.run(s)

        m = lpM.run(m)
        s = lpS.run(s)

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
        val lowC = low * db(gr)
        m = high + lowC

        // Harmonic Bass: гармоники только из низкой полосы, подмешиваются с коэффициентом harm.
        if (harm > 0.0) {
            val sat = (tanh(HARM_DRIVE * lowC + HARM_BIAS) - harmDc) * harmNorm
            m += harm * harmHp2.run(harmHp1.run(sat))
        }

        for (b in peqM) m = b.run(m)
        for (b in peqS) s = b.run(s)

        // Динамический De-Esser (при deMax = 0 выключен: сигнал не трогается).
        if (deMax > 0.0) {
            val bnd = deBp.run(m)
            val a = abs(bnd)
            deEnv = if (a > deEnv) a else deEnv * deEnvRel
            val dOver = 20.0 * log10(deEnv + 1e-9) - deThr
            val dRed = if (dOver > 0.0) min(deMax, dOver * (1.0 - 1.0 / deRatio)) else 0.0
            val dc = if (dRed > deGr) deAtk else deRel
            deGr = dRed + (deGr - dRed) * dc
            m -= (1.0 - db(-deGr)) * bnd
        }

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

        // Auto-Leveler: средняя мощность на канал равна m^2 + s^2 (синус полной шкалы даёт -3 dBFS).
        val pw = m * m + s * s
        lvGateEnv += (pw - lvGateEnv) * lvGateC
        if (lvGateEnv > lvGate) {
            lvCount++
            val k = max(1.0 / lvCount, lvSlowK)
            lvPw += (pw - lvPw) * k
            if (++lvTick >= 64) {
                lvTick = 0
                if (lvCount >= lvMinCount) {
                    val lv = 10.0 * log10(lvPw + 1e-12)
                    val diff = LEV_TARGET - lv
                    lvTgt = db(min(LEV_MAX_UP, max(-LEV_MAX_DOWN, diff)))
                }
            }
        }
        lvG += (lvTgt - lvG) * (if (lvTgt < lvG) lvAtk else lvRel)
        m *= lvG
        s *= lvG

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

        // Скользящее среднее даёт плавную атаку (soft-knee), затем медленный релиз.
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
 * Режим «Spatial Punch». Работает всегда, когда идёт воспроизведение; сцена и тембр зависят от переключателей
 * «Пространственный звук» и «Dolby Atmos» (AudioFx.state) и от наличия системного Dolby / Spatializer.
 * Работает со стерео 16 бит и 32-бит float (вход и выход в том же формате), для остальных форматов неактивен.
 * Внутри всё считается в Double, True Peak лимитер держит потолок профиля, поэтому float-выход не клиппуется.
 * При выводе в 16 бит добавляется TPDF-дизеринг.
 * Обработка идёт после декодера, поэтому одинаково работает для Opus / M4A / AAC / MP3 / FLAC.
 */
@OptIn(UnstableApi::class)
class SpatialPunchProcessor : BaseAudioProcessor() {
    @Volatile
    var route: PunchRoute = PunchRoute.PHONE

    /**
     * true: активен системный Dolby Atmos / Spatializer на текущем выходе. Учитывается только при включённом
     * «Dolby Atmos» (ceiling -2 dBFS, side и room обнулены, остаются EQ, Harmonic Bass, Auto-Leveler и True Peak лимитер).
     * Если системного Dolby нет, при включённом «Dolby Atmos» работает встроенный пресет Dolby-style Music.
     */
    @Volatile
    var systemSpatialActive: Boolean = false

    /** Прежнее имя флага, оставлено для совместимости с PlaybackService. */
    var dolbyActive: Boolean
        get() = systemSpatialActive
        set(value) {
            systemSpatialActive = value
        }

    private var rate = 44100.0
    private var isFloat = false
    private var chain: Chain? = null
    private var curRoute = PunchRoute.PHONE
    private var curSpatial = false
    private var curWide = false
    private var curDolby = false

    // 0 = норма, 1 = плавное затухание перед сменой набора, 2 = плавный возврат.
    private var swap = 0
    private var fade = 0.0
    private var fadeTarget = 1.0
    private var fadeStep = 0.0
    private var seed = 12345

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val enc = inputAudioFormat.encoding
        return if (ENABLED &&
            (enc == C.ENCODING_PCM_16BIT || enc == C.ENCODING_PCM_FLOAT) &&
            inputAudioFormat.channelCount == 2
        ) {
            rate = inputAudioFormat.sampleRate.toDouble()
            isFloat = enc == C.ENCODING_PCM_FLOAT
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
        curSpatial = systemSpatialActive && AudioFx.state.dolbyActive
        curWide = AudioFx.state.spatialAudio
        curDolby = AudioFx.state.dolbyActive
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

    /** Цепочка под текущий выход, настройки «Пространственный звук» и «Dolby Atmos» и системный Spatializer. */
    private fun newChain(): Chain {
        val r = Profiles.resolve(curRoute, curSpatial, curWide, curDolby)
        return Chain(r.profile, rate, r.spatial)
    }

    override fun onFlush() {
        resetStream(true)
    }

    override fun onReset() {
        chain = null
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // Вход читается getShort()/getFloat(): порядок байт обязан быть native. Иначе 16-бит поток читается задом наперёд
        // и даёт цифровой шум на полной шкале (24-бит поток в эти процессоры не попадает, поэтому он чистый).
        inputBuffer.order(java.nio.ByteOrder.nativeOrder())
        val fl = isFloat
        val frameBytes = if (fl) 8 else 4
        val frames = inputBuffer.remaining() / frameBytes
        val out = replaceOutputBuffer(frames * frameBytes)
        val want = route
        val st = AudioFx.state
        // Системный Dolby влияет на звук только при включённом тумблере: при выключенном PlaybackService
        // запрещает его для потока (SPATIALIZATION_BEHAVIOR_NEVER), поэтому «чистый» режим не нужен.
        val wantSpatial = systemSpatialActive && st.dolbyActive
        val wantWide = st.spatialAudio
        val wantDolby = st.dolbyActive
        // Защита от «залипшего» состояния: fade вне диапазона или NaN даёт тишину при живом потоке.
        if (!(fade in 0.0..1.0) || !(fadeTarget in 0.0..1.0)) resetStream(false)
        var c = chain ?: newChain().also { chain = it }
        for (i in 0 until frames) {
            if (swap != 1 && (want != curRoute || wantSpatial != curSpatial || wantWide != curWide || wantDolby != curDolby)) {
                swap = 1
                fadeTarget = 0.0
                fadeStep = -1.0 / (rate * 0.015)
            }
            if (swap == 1 && fade <= 0.0) {
                curRoute = want
                curSpatial = wantSpatial
                curWide = wantWide
                curDolby = wantDolby
                c = newChain()
                chain = c
                swap = 2
                fadeTarget = 1.0
                fadeStep = 1.0 / (rate * 0.060)
            }
            if (fade != fadeTarget) {
                fade += fadeStep
                if ((fadeStep > 0.0 && fade >= fadeTarget) || (fadeStep < 0.0 && fade <= fadeTarget)) {
                    fade = fadeTarget
                    if (swap == 2) swap = 0
                }
            }
            val l: Double
            val r: Double
            if (fl) {
                // NaN и бесконечности из декодера не должны попасть в рекурсивные фильтры.
                val fl0 = inputBuffer.getFloat().toDouble()
                val fr0 = inputBuffer.getFloat().toDouble()
                l = if (fl0 != fl0) 0.0 else fl0.coerceIn(-4.0, 4.0)
                r = if (fr0 != fr0) 0.0 else fr0.coerceIn(-4.0, 4.0)
            } else {
                l = inputBuffer.getShort() / 32768.0
                r = inputBuffer.getShort() / 32768.0
            }
            c.process(l, r)
            if (!(abs(c.outL) < 4.0) || !(abs(c.outR) < 4.0)) {
                c = newChain()
                chain = c
            }
            putSample(out, c.outL * fade, c.outR * fade)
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
        val out = replaceOutputBuffer(c.tailFrames * (if (isFloat) 8 else 4))
        for (i in 0 until c.tailFrames) {
            c.process(0.0, 0.0)
            putSample(out, c.outL * fade, c.outR * fade)
        }
        out.flip()
        // Конец потока: состояние не должно переходить в следующий трек, даже если DefaultAudioSink
        // не вызовет flush() (одинаковый формат, AudioTrack переиспользуется).
        resetStream(false)
    }

    /** Записать пару отсчётов в формате выхода: float без изменений, 16 бит с дизерингом. */
    private fun putSample(out: ByteBuffer, l: Double, r: Double) {
        if (isFloat) {
            // Лимитер держит потолок профиля ниже 0 dBFS; clamp здесь только страховка от NaN/выбросов.
            out.putFloat(l.coerceIn(-1.0, 1.0).toFloat())
            out.putFloat(r.coerceIn(-1.0, 1.0).toFloat())
        } else {
            out.putShort(toShort(l))
            out.putShort(toShort(r))
        }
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

private val DAP_RE = Regex("(^|[^a-z])dap([^a-z]|$)")

@Volatile
private var dolbyEffectCache: Boolean? = null

private fun isDolbyName(raw: String?): Boolean {
    val n = raw?.lowercase() ?: return false
    return n.contains("dolby") || n.contains("atmos") || DAP_RE.containsMatchIn(n)
}

/** В списке аудиоэффектов системы есть Dolby / Atmos / DAP (результат запоминается, список эффектов не меняется). */
private fun hasDolbyEffect(): Boolean {
    dolbyEffectCache?.let { return it }
    val found = try {
        val list = AudioEffect.queryEffects()
        list != null && list.any { isDolbyName(it.name) || isDolbyName(it.implementor) }
    } catch (t: Throwable) {
        false
    }
    dolbyEffectCache = found
    return found
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun spatializerCapable(am: AudioManager?): Boolean {
    val sp = am?.spatializer ?: return false
    return sp.immersiveAudioLevel != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE
}

/**
 * На устройстве есть системный Dolby Atmos / Spatializer: Spatializer Android 13+ или аудиоэффект
 * Dolby / Atmos / DAP. Нужен и экрану настроек, чтобы подсказать пользователю, что будет использоваться.
 */
fun hasSystemDolbyOrSpatial(ctx: Context): Boolean {
    if (hasDolbyEffect()) return true
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
    return try {
        spatializerCapable(ctx.getSystemService(AudioManager::class.java))
    } catch (t: Throwable) {
        false
    }
}

/**
 * Следит за выходным устройством и системным Spatializer и выбирает набор параметров:
 * смартфон / Bluetooth наушники / USB и проводные наушники / «Другое устройство» (авто, колонки).
 * Определение то же, что показывает экран «Сейчас играет» (AudioRoute).
 */
class SpatialPunchRoute(private val ctx: Context, private val punch: SpatialPunchProcessor) {
    private val am: AudioManager? = ctx.getSystemService(AudioManager::class.java)
    private var spListener: Any? = null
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                registerSpatializer()
            } catch (t: Throwable) {
            }
        }
    }

    fun stop() {
        try {
            am?.unregisterAudioDeviceCallback(cb)
        } catch (t: Throwable) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                unregisterSpatializer()
            } catch (t: Throwable) {
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun registerSpatializer() {
        val sp = am?.spatializer ?: return
        val l = object : Spatializer.OnSpatializerStateChangedListener {
            override fun onSpatializerEnabledChanged(spatializer: Spatializer, enabled: Boolean) {
                refresh()
            }

            override fun onSpatializerAvailableChanged(spatializer: Spatializer, available: Boolean) {
                refresh()
            }
        }
        sp.addOnSpatializerStateChangedListener(ctx.mainExecutor, l)
        spListener = l
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun unregisterSpatializer() {
        val sp = am?.spatializer ?: return
        val l = spListener as? Spatializer.OnSpatializerStateChangedListener ?: return
        sp.removeOnSpatializerStateChangedListener(l)
        spListener = null
    }

    /** Системный Dolby Atmos / Spatializer: эффект Dolby в системе или включённый и доступный Spatializer (Android 13+). */
    private fun spatializerActive(): Boolean {
        if (hasDolbyEffect()) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return try {
            val sp = am?.spatializer ?: return false
            sp.isEnabled && sp.isAvailable
        } catch (t: Throwable) {
            false
        }
    }

    private fun refresh() {
        val d = AudioRoute.detect(ctx)
        punch.route = when {
            d == null -> PunchRoute.PHONE
            d.spkr || d.car -> PunchRoute.OTHER
            d.bt -> PunchRoute.BLUETOOTH
            else -> PunchRoute.USB
        }
        punch.systemSpatialActive = spatializerActive()
    }
}
