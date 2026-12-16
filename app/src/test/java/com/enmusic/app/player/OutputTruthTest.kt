package com.enmusic.app.player

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Интерфейс не должен обещать больше, чем открыто на самом деле. */
class OutputTruthTest {
    @Test
    fun driverFollowsOpenedStream() {
        assertEquals(OutputDriver.AUDIOTRACK, reportedDriver(true, false, false, false))
        assertEquals(OutputDriver.AAUDIO, reportedDriver(true, true, false, true))
        assertEquals(OutputDriver.AAUDIO, reportedDriver(true, true, true, false))
        assertEquals(OutputDriver.USB_DIRECT, reportedDriver(true, true, true, true))
    }

    @Test
    fun truncatedStreamIsNotBitPerfect() {
        val p16 = C.ENCODING_PCM_16BIT
        val p24 = C.ENCODING_PCM_24BIT
        assertTrue(bitPerfectHolds(p24, 96000, p24, 96000, p24))
        assertFalse(bitPerfectHolds(p24, 96000, p16, 96000, p24))
        assertFalse(bitPerfectHolds(p16, 96000, p16, 96000, p24))
        assertFalse(bitPerfectHolds(p24, 96000, p24, 48000, p24))
    }
}
