package com.enmusic.app.player

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioDiagnosticsTest {
    private fun value(i: DiagInput, label: String) =
        buildDiagnostics(i).flatMap { it.rows }.first { it.label == label }.value

    @Test
    fun missingDataIsUnknown() {
        val labels = buildDiagnostics(DiagInput()).flatMap { it.rows }
        assertEquals(emptyList<DiagRow>(), labels.filter { it.value != DIAG_UNKNOWN })
    }

    @Test
    fun requestAndCapabilitiesDoNotBecomeActual() {
        val i = DiagInput(
            selectedDriver = "AAudio", activeDriver = "AudioTrack", requestedDepth = "32 бит",
            declaredRates = listOf(192000), declaredEncodings = listOf(C.ENCODING_PCM_32BIT)
        )
        assertEquals(DIAG_UNKNOWN, value(i, "Driver (active)"))
        assertEquals(DIAG_UNKNOWN, value(i, "Stream rate"))
        assertEquals(DIAG_UNKNOWN, value(i, "Stream format"))
        assertEquals(DIAG_UNKNOWN, value(i, "HAL rate"))
    }

    @Test
    fun openStreamShowsMeasuredValues() {
        val i = DiagInput(streamRate = 44100, streamEncoding = C.ENCODING_PCM_FLOAT, underruns = 0)
        assertEquals("44.1 kHz", value(i, "Stream rate"))
        assertEquals("Float32", value(i, "Stream format"))
        assertEquals("0", value(i, "Underruns"))
    }
}
