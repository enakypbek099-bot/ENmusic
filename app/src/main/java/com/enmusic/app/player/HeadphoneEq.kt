package com.enmusic.app.player

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Готовый стиль для эквалайзера наушников: поправка трёх зон в дБ (НЧ, СЧ, ВЧ).
 * air = true: к зонам добавляется кривая AirPods Pro 3 (только у стиля с этим флагом).
 */
data class HpPreset(
    val id: String,
    val title: String,
    val lo: Float,
    val mid: Float,
    val hi: Float,
    val air: Boolean = false
)

/**
 * Эквалайзер наушников из трёх зон: НЧ (около 60 Гц), СЧ (около 600 Гц), ВЧ (около 6 кГц).
 * Между зонами кривая плавная, за крайними зонами ровная.
 *
 * Кривая AirPods Pro 3 (плотный сухой бас, ровная середина, чёткая верхняя середина, лёгкий воздух сверху)
 * больше не действует скрыто: она включается только отдельным стилем «AirPods Pro 3».
 * «Ровный» и свои точки дают чистые 0 дБ плюс то, что выбрал пользователь.
 */
object HeadphoneEq {
    const val RANGE = 12f

    val FLAT = HpPreset("flat", "Ровный", 0f, 0f, 0f)

    /** Прежняя скрытая кривая, теперь отдельный именованный стиль. Идентификатор совпадает со старым значением по умолчанию. */
    val AIRPODS = HpPreset("pods3", "AirPods Pro 3", 0f, 0f, 0f, air = true)

    val PRESETS = listOf(
        FLAT,
        AIRPODS,
        HpPreset("bass", "Больше басов", 5.5f, -0.5f, 0f),
        HpPreset("rock", "Рок", 4f, -2f, 3.5f),
        HpPreset("pop", "Поп", -1f, 3f, -0.5f),
        HpPreset("jazz", "Джаз", 3.5f, -1f, 2.5f),
        HpPreset("hiphop", "Хип-хоп", 4.5f, 0.5f, 1.5f),
        HpPreset("electro", "Электроника", 4.5f, -1.5f, 3.5f),
        HpPreset("dance", "Танцевальная", 5f, 1f, 3f),
        HpPreset("classic", "Классика", 3.5f, -1f, 3f),
        HpPreset("acoustic", "Акустика", 4f, 1.5f, 3f),
        HpPreset("lounge", "Лаунж", -2f, 1.5f, -1.5f),
        HpPreset("vocal", "Усиление вокала", -2.5f, 3f, 1f)
    )

    /** Выбранный стиль. Если сохранён старый или неизвестный, берётся «Ровный». */
    fun presetOf(s: FxState): HpPreset = PRESETS.firstOrNull { it.id == s.hpPreset } ?: FLAT

    /** Поправка трёх зон, которая видна на экране: стиль или пользовательские значения. */
    fun values(s: FxState): FloatArray {
        if (s.hpMode == 1) return floatArrayOf(s.hpLo, s.hpMid, s.hpHi)
        val p = presetOf(s)
        return floatArrayOf(p.lo, p.mid, p.hi)
    }

    private fun smooth(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    /** Кривая по горизонтали от 0 до 1: НЧ на 1/6, СЧ на 3/6, ВЧ на 5/6. */
    fun curveAt(u: Float, lo: Float, mid: Float, hi: Float): Float {
        val a = 1f / 6f
        val b = 0.5f
        val c = 5f / 6f
        return when {
            u <= a -> lo
            u < b -> lo + (mid - lo) * smooth((u - a) / (b - a))
            u < c -> mid + (hi - mid) * smooth((u - b) / (c - b))
            else -> hi
        }
    }

    // Кривая AirPods Pro 3: опорные точки (Гц) и усиление в дБ, между ними плавно по логарифму частоты.
    private val BASE_F = doubleArrayOf(40.0, 100.0, 250.0, 600.0, 1500.0, 3000.0, 6000.0, 12000.0)
    private val BASE_G = doubleArrayOf(4.5, 4.0, 1.0, -0.5, 0.0, 1.5, 1.5, 2.0)

    // Частоты, на которых ищется самый большой подъём для запаса по громкости.
    private val PEAK_F = doubleArrayOf(40.0, 63.0, 100.0, 250.0, 632.0, 1500.0, 3000.0, 6300.0, 12000.0)

    /**
     * Базовая кривая на частоте f для состояния s: у стиля «AirPods Pro 3» это его кривая, у «Ровный», остальных стилей
     * и пользовательских точек ровно 0 дБ.
     */
    fun baseDb(f: Double, s: FxState): Double =
        if (s.hpMode == 0 && presetOf(s).air) airDb(f) else 0.0

    /** То же для текущего состояния AudioFx (экран рисует спектр по этой кривой). */
    fun baseDb(f: Double): Double = baseDb(f, AudioFx.state)

    private fun airDb(f: Double): Double {
        if (f <= BASE_F[0]) return BASE_G[0]
        val last = BASE_F.size - 1
        if (f >= BASE_F[last]) return BASE_G[last]
        var i = 0
        while (i < last - 1 && f > BASE_F[i + 1]) i++
        val t = ln(f / BASE_F[i]) / ln(BASE_F[i + 1] / BASE_F[i])
        val k = t * t * (3.0 - 2.0 * t)
        return BASE_G[i] + (BASE_G[i + 1] - BASE_G[i]) * k
    }

    private fun userDb(f: Double, v: FloatArray): Double {
        val u = (ln(f / 20.0) / ln(1000.0)).coerceIn(0.0, 1.0).toFloat()
        return curveAt(u, v[0], v[1], v[2]).toDouble()
    }

    private fun totalDb(f: Double, v: FloatArray, s: FxState): Double = baseDb(f, s) + userDb(f, v)

    /** Уровни кривой (базовая кривая стиля плюс выбор пользователя) на заданных частотах, без запаса по громкости. Нули, если режим не действует. */
    fun curveDb(freqs: DoubleArray, s: FxState): DoubleArray {
        if (!s.hpLive) return DoubleArray(freqs.size)
        val v = values(s)
        return DoubleArray(freqs.size) { totalDb(freqs[it], v, s) }
    }

    /** Общий запас по громкости в дБ (ноль или отрицательный): один сглаживаемый множитель, а не сдвиг каждой полосы. */
    fun headroomDb(s: FxState): Double {
        if (!s.hpLive) return 0.0
        val v = values(s)
        var peak = 0.0
        for (a in PEAK_F) peak = max(peak, totalDb(a, v, s))
        return -peak * 0.5
    }

    /** Усиление в дБ на частоте f для движка: базовая кривая стиля плюс выбор пользователя. Если режим не действует, возвращает 0. */
    fun gainDb(f: Double, s: FxState): Double {
        if (!s.hpLive) return 0.0
        val v = values(s)
        var peak = 0.0
        for (a in PEAK_F) peak = max(peak, totalDb(a, v, s))
        // небольшой запас по громкости, чтобы подъём не уходил в клиппинг
        return totalDb(f, v, s) - peak * 0.5
    }
}

/**
 * Живой спектр играющей песни для экрана «Эквалайзер наушников».
 * Звук не меняется: StereoProcessor только отдаёт сюда копию сэмплов, пока экран открыт.
 * Полосы идут по логарифму от 20 Гц до 20 кГц, так же как ось кривой эквалайзера.
 */
object SpectrumTap {
    const val BARS = 60
    private const val N = 2048

    @Volatile
    var enabled = false

    @Volatile
    var rate = 44100

    /** Значения от 0 до 1 для каждой полосы. Пишет аудио-поток, читает интерфейс. */
    val bars = FloatArray(BARS)

    private val buf = FloatArray(N)
    private var pos = 0
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val win = FloatArray(N) { (0.5 - 0.5 * cos(2.0 * PI * it / (N - 1))).toFloat() }

    fun push(x: Float) {
        buf[pos++] = x
        if (pos >= N) {
            pos = 0
            compute()
        }
    }

    fun clear() {
        for (i in bars.indices) bars[i] = 0f
        pos = 0
    }

    private fun mag(k: Int): Float = sqrt(re[k] * re[k] + im[k] * im[k])

    private fun compute() {
        for (i in 0 until N) {
            re[i] = buf[i] * win[i]
            im[i] = 0f
        }
        fft()
        val r = rate.toDouble()
        val maxK = N / 2 - 1
        for (b in 0 until BARS) {
            val p0 = 20.0 * 1000.0.pow(b.toDouble() / BARS) * N / r
            val p1 = 20.0 * 1000.0.pow((b + 1).toDouble() / BARS) * N / r
            var m: Float
            if (p1 - p0 < 1.0) {
                // полоса уже одного бина: плавно между соседними бинами
                val pc = ((p0 + p1) * 0.5).coerceIn(1.0, maxK.toDouble())
                val k = pc.toInt().coerceAtMost(maxK - 1)
                val fr = (pc - k).toFloat()
                m = mag(k) * (1f - fr) + mag(k + 1) * fr
            } else {
                val k0 = p0.toInt().coerceIn(1, maxK)
                val k1 = p1.toInt().coerceIn(k0, maxK)
                m = 0f
                for (k in k0..k1) {
                    val a = mag(k)
                    if (a > m) m = a
                }
            }
            val db = 20.0 * log10((m / (N / 4f)).toDouble() + 1e-9)
            // верхние полосы тише по природе музыки: небольшой наклон, чтобы они были видны
            val tilt = 14.0 * b / BARS
            val v = ((db + 66.0 + tilt) / 58.0).coerceIn(0.0, 1.0).toFloat()
            val old = bars[b]
            bars[b] = if (v > old) v else old * 0.82f + v * 0.18f
        }
    }

    private fun fft() {
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]
                re[i] = re[j]
                re[j] = tr
                val ti = im[i]
                im[i] = im[j]
                im[j] = ti
            }
        }
        var len = 2
        while (len <= N) {
            val ang = -2.0 * PI / len
            val wr = cos(ang).toFloat()
            val wi = kotlin.math.sin(ang).toFloat()
            var i = 0
            while (i < N) {
                var cr = 1f
                var ci = 0f
                for (k in 0 until len / 2) {
                    val a = i + k
                    val b = i + k + len / 2
                    val xr = re[b] * cr - im[b] * ci
                    val xi = re[b] * ci + im[b] * cr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    val nr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }
}
