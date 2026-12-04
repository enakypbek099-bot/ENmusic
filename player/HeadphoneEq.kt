package com.enmusic.app.player

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** Готовый набор для эквалайзера наушников: усиление трёх зон в дБ (НЧ, СЧ, ВЧ). */
data class HpPreset(val id: String, val title: String, val lo: Float, val mid: Float, val hi: Float)

/**
 * Эквалайзер наушников из трёх зон: НЧ (около 60 Гц), СЧ (около 600 Гц), ВЧ (около 6 кГц).
 * Между зонами кривая плавная, за крайними зонами ровная.
 * «AirPods Pro 3» — приблизительный профиль по обзорам: плотный бас, ровная середина, лёгкий воздух сверху.
 */
object HeadphoneEq {
    const val RANGE = 12f

    val PODS = HpPreset("pods3", "AirPods Pro 3", 4.5f, -0.5f, 1.5f)

    val PRESETS = listOf(
        PODS,
        HpPreset("bass", "Больше басов", 7f, -1f, 0f),
        HpPreset("rock", "Рок", 4f, -2f, 4f),
        HpPreset("pop", "Поп", 2f, 2f, 1f),
        HpPreset("jazz", "Джаз", 3f, 1f, 2f),
        HpPreset("hiphop", "Хип-хоп", 6f, 0f, 2f),
        HpPreset("electro", "Электроника", 5f, -2f, 5f),
        HpPreset("acoustic", "Акустика", 2f, 1f, 3f),
        HpPreset("lounge", "Лаунж", 3f, 0f, -2f),
        HpPreset("vocal", "Усиление вокала", -1f, 4f, 1f)
    )

    /** Усиление трёх зон, которое действует сейчас: пресет или пользовательские значения. */
    fun values(s: FxState): FloatArray {
        if (s.hpMode == 1) return floatArrayOf(s.hpLo, s.hpMid, s.hpHi)
        val p = PRESETS.firstOrNull { it.id == s.hpPreset } ?: PODS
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

    /** Усиление в дБ на частоте f для движка. Если режим не действует, возвращает 0. */
    fun gainDb(f: Double, s: FxState): Double {
        if (!s.hpLive) return 0.0
        val v = values(s)
        val u = (ln(f / 20.0) / ln(1000.0)).coerceIn(0.0, 1.0).toFloat()
        val g = curveAt(u, v[0], v[1], v[2]).toDouble()
        // небольшой запас по громкости, чтобы подъём не уходил в клиппинг
        val head = max(0f, max(v[0], max(v[1], v[2]))) * 0.5
        return g - head
    }
}

/**
 * Живой спектр играющей песни для экрана «Эквалайзер наушников».
 * Звук не меняется: StereoProcessor только отдаёт сюда копию сэмплов, пока экран открыт.
 */
object SpectrumTap {
    const val BARS = 42
    private const val N = 1024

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

    private fun compute() {
        for (i in 0 until N) {
            re[i] = buf[i] * win[i]
            im[i] = 0f
        }
        fft()
        val r = rate.toDouble()
        for (b in 0 until BARS) {
            val f0 = 28.0 * (17000.0 / 28.0).pow(b.toDouble() / BARS)
            val f1 = 28.0 * (17000.0 / 28.0).pow((b + 1).toDouble() / BARS)
            val k0 = (f0 * N / r).toInt().coerceIn(1, N / 2 - 1)
            var k1 = (f1 * N / r).toInt().coerceIn(1, N / 2 - 1)
            if (k1 < k0) k1 = k0
            var m = 0f
            for (k in k0..k1) {
                val a = sqrt(re[k] * re[k] + im[k] * im[k])
                if (a > m) m = a
            }
            val db = 20.0 * log10((m / (N / 4f)).toDouble() + 1e-9)
            // верхние полосы тише по природе музыки: небольшой наклон, чтобы они были видны
            val tilt = 12.0 * b / BARS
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
