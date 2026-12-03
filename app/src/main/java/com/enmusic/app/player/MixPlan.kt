package com.enmusic.app.player

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * План перехода между треками (порт mxPlan из HTML).
 * dj = true: переход считается в ударах, конец A ложится на начало B по одной сетке.
 * dj = false: запасной режим «эхо» на 7 секунд.
 * Все времена в секундах по шкале трека.
 */
class MixPlan {
    var dj = false
    var q = 1.0          // отношение темпов A / B (с поправкой на x2 и x0.5)
    var harm = 1.0       // гармоническая близость треков, 0..1
    var bpm = 120.0
    var k = 1.0          // множитель темпа B: 1, 2 или 0.5
    var bBe = 0.0        // эффективный темп B
    var nB = 0           // длина перехода в ударах
    var dur = 6.0        // длина перехода в секундах реального времени
    var aStart = 0.0
    var aEnd = 0.0
    var end = 0.0
    var perA = 0.0
    var gA = 0.0
    var nA = 0
    var perB = 0.0
    var gB = 0.0
    var par = false      // можно ли совмещать сильные доли тактов
    var jB = 0
    var bT = 0.0
    var bPre = 0.0       // позиция B, с которой его надо запустить
    var mA: BeatGrid? = null
    var mB: BeatGrid? = null
}

object MixPlanner {
    /** Сколько секунд до начала перехода второй плеер уже играет в тишине. */
    const val LEAD = 1.3

    /** Порт mxHarm: ищет лучшее совпадение хроматических профилей (прямо, квинта, кварта). */
    fun harm(a: DoubleArray?, b: DoubleArray?): Double {
        if (a == null || b == null) return 1.0
        var best = 0.0
        for (s in intArrayOf(0, 7, 5)) {
            var dot = 0.0
            for (i in 0 until 12) dot += a[i] * b[(i + s) % 12]
            if (dot > best) best = dot
        }
        return best
    }

    private fun mod4(v: Int): Int = ((v % 4) + 4) % 4

    /**
     * @param dur длина трека A
     * @param pos текущая позиция A
     * @param r текущая скорость воспроизведения
     */
    fun plan(a: BeatGrid?, b: BeatGrid?, dur: Double, pos: Double, r: Double): MixPlan {
        val p = MixPlan()
        p.mA = a
        p.mB = b
        p.bpm = a?.bpm ?: 120.0
        val end = if (a != null && a.outro > 24) min(dur, a.outro) else dur

        if (a != null && b != null && a.bpm > 0 && b.bpm > 0) {
            val bA = a.bpm
            val bBase = b.bpm
            var k = 1.0
            var best = abs(ln(bA / bBase))
            for (kk in doubleArrayOf(2.0, 0.5)) {
                val e = abs(ln(bA / (bBase * kk)))
                if (e < best - 0.03) {
                    best = e
                    k = kk
                }
            }
            p.k = k
            p.bBe = bBase * k
            p.q = bA / p.bBe
            p.harm = harm(a.chroma, b.chroma)
            if (p.q >= 0.86 && p.q <= 1.16) p.dj = true
        }

        if (p.dj && a != null && b != null) {
            val per = 60.0 / a.bpm
            var nB = if (per * 32 <= 16) 32 else if (per * 16 <= 16) 16 else 8
            var iEnd = floor((end - a.gOut) / per + 1e-6).toInt()
            if (a.cOut >= 1.15) while (mod4(iEnd - a.dOut) != 0) iEnd--
            val aEnd = a.gOut + iEnd * per
            var aStart = aEnd - nB * per
            val ld = LEAD * r
            while (nB > 8 && aStart < max(6.0, dur * 0.25)) {
                nB -= 4
                aStart = aEnd - nB * per
            }
            if (pos > 0 && aStart < pos + ld - 0.3) {
                val kb = (ceil((pos + ld - 0.3 - aStart) / (4 * per)) * 4).toInt()
                nB -= kb
                aStart += kb * per
            }
            if (nB < 8 || aStart < 4) {
                p.dj = false
            } else {
                p.nB = nB
                p.aStart = aStart
                p.aEnd = aEnd
                p.perA = per
                p.gA = a.gOut
                p.nA = iEnd - nB
                p.perB = 60.0 / p.bBe
                p.gB = b.gIn
                p.par = p.k == 1.0 && a.cOut >= 1.15 && b.cIn >= 1.15
                p.dur = nB * per / r
            }
        }

        if (!p.dj) {
            var ed = end
            val cd = 7.0
            if (a != null && a.bpm > 0) {
                val pr = 60.0 / a.bpm
                var ie = floor((ed - a.gOut) / pr + 1e-6).toInt()
                if (a.cOut >= 1.15) while (mod4(ie - a.dOut) != 0) ie--
                val ae = a.gOut + ie * pr
                if (ae > ed - 6 && ae <= ed) ed = ae
            }
            p.dur = cd
            p.aEnd = ed
            p.aStart = max(4.0, ed - cd * r)
            p.bPre = if (b != null && b.audStart > 0.15) max(0.0, b.audStart - 0.05)
            else if (b != null && b.beat0 > 0 && b.beat0 < 2) b.beat0
            else 0.0
        }
        p.end = p.aEnd
        return p
    }

    /**
     * Порт mxBTarget: на какой удар B ставится старт, чтобы он лёг на сетку A.
     * @param rt скорость B во время перехода
     * @param lead за сколько секунд до начала перехода B уже запускается
     */
    fun target(p: MixPlan, rt: Double, lead: Double) {
        val b = p.mB ?: return
        val per = p.perB
        val cueMin = if (b.intro > 2) max(b.audStart, b.intro - 2 * per) else b.audStart
        var j = ceil((max(cueMin, lead * rt + 0.05) - p.gB) / per - 1e-6).toInt()
        val a = p.mA
        if (p.par && a != null) {
            val want = mod4(p.nA - a.dOut)
            var g = 0
            while (mod4(j - b.dIn) != want && g++ < 4) j++
        }
        p.jB = j
        p.bT = p.gB + j * per
        p.bPre = max(0.0, p.bT - lead * rt)
    }
}
