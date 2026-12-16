
package com.enmusic.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Динамик получает звук через системный микшер: 192 кГц не может стать целевой частотой ресемплера. */
class SpeakerRateTest {
    private val spk192 = HrProfile(rate = 192000)

    @Test
    fun speakerRatesNeverExceedMixer() {
        val rates = speakerRatesOf(listOf(44100, 48000, 96000, 192000, 384000), mixer = 48000)
        assertEquals(listOf(44100, 48000), rates)
        assertFalse(192000 in rates)
    }

    @Test
    fun emptySystemAnswerFallsBackTo48k() {
        assertEquals(listOf(48000), speakerRatesOf(emptyList(), mixer = 48000))
    }

    @Test
    fun speaker192kIsNotAssignedAsTarget() {
        val rates = speakerRatesOf(listOf(44100, 48000, 96000, 192000), mixer = 48000)
        assertEquals(0, planResampleTarget(spk192, 44100, rates, hasResampler = true))
        assertEquals(0, planResampleTarget(spk192, 96000, rates, hasResampler = true))
    }

    @Test
    fun speakerWithEmptyCapsGetsNoTarget() {
        assertEquals(0, planResampleTarget(spk192, 44100, emptyList(), hasResampler = true))
    }

    @Test
    fun confirmedSpeakerRateIsStillAllowed() {
        val rates = speakerRatesOf(listOf(44100, 48000), mixer = 48000)
        assertEquals(48000, planResampleTarget(HrProfile(rate = 48000), 44100, rates, hasResampler = true))
    }

    @Test
    fun targetOnlyWhenOutputConfirmsIt() {
        // Контроль: функция не отдаёт 0 всегда. Выход, подтвердивший 192 кГц, получает его.
        assertEquals(192000, planResampleTarget(spk192, 44100, listOf(44100, 192000), hasResampler = true))
    }

    @Test
    fun bitPerfectAndNoResamplerGiveNoTarget() {
        val caps = listOf(44100, 192000)
        assertEquals(0, planResampleTarget(HrProfile(rate = 192000, perfect = true), 44100, caps, true))
        assertEquals(0, planResampleTarget(spk192, 44100, caps, hasResampler = false))
    }
}
