package com.enmusic.app.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** Режим «Ровный» (FLAT): 0.0 дБ на любой частоте. */
class HeadphoneEqFlatTest {
    private val flat = FxState(hpOn = true, hpHere = true, hpMode = 0, hpPreset = HeadphoneEq.FLAT.id)

    private fun freqs(): DoubleArray {
        // От 20 Гц до 20 кГц по логарифмической сетке плюс опорные точки кривой AirPods.
        val grid = DoubleArray(241) { 20.0 * Math.pow(1000.0, it / 240.0) }
        return grid + doubleArrayOf(40.0, 100.0, 250.0, 600.0, 1500.0, 3000.0, 6000.0, 12000.0, 5.0, 40000.0)
    }

    @Test
    fun flatPresetIsZero() {
        assertEquals(0f, HeadphoneEq.FLAT.lo, 0f)
        assertEquals(0f, HeadphoneEq.FLAT.mid, 0f)
        assertEquals(0f, HeadphoneEq.FLAT.hi, 0f)
    }

    @Test
    fun curveIsZeroAtEveryFrequency() {
        val f = freqs()
        val out = HeadphoneEq.curveDb(f, flat)
        for (i in f.indices) assertEquals("f=" + f[i], 0.0, out[i], 0.0)
    }

    @Test
    fun baseCurveIsZeroAtEveryFrequency() {
        for (f in freqs()) assertEquals("f=$f", 0.0, HeadphoneEq.baseDb(f, flat), 0.0)
    }

    @Test
    fun valuesAreZero() {
        val v = HeadphoneEq.values(flat)
        for (x in v) assertEquals(0f, x, 0f)
    }
}
