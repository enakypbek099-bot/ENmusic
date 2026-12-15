package com.enmusic.app.player

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Правило Hi-Res и Dolby Atmos: пока Hi-Res включён, Dolby выключен и не включается; после выключения Hi-Res он снова доступен. */
class AudioFxDolbyHiResTest {

    private fun reset() {
        // Два прохода: первый выходит из возможного Hi-Res, второй обнуляет остаток.
        AudioFx.update { FxState() }
        AudioFx.update { FxState() }
    }

    @Before
    fun setUp() = reset()

    @After
    fun tearDown() = reset()

    @Test
    fun hiResOn_turnsDolbyOff() {
        AudioFx.update { it.copy(dolbyAtmos = true) }
        assertTrue(AudioFx.state.dolbyAtmos)

        AudioFx.update { it.copy(hr = true) }

        assertTrue(AudioFx.state.hr)
        assertFalse(AudioFx.state.dolbyAtmos)
        assertFalse(AudioFx.state.dolbyActive)
    }

    @Test
    fun hiResOn_rejectsAttemptToEnableDolby() {
        AudioFx.update { it.copy(hr = true) }

        AudioFx.update { it.copy(dolbyAtmos = true) }

        assertTrue(AudioFx.state.hr)
        assertFalse(AudioFx.state.dolbyAtmos)
        assertFalse(AudioFx.state.dolbyActive)
    }

    @Test
    fun hiResOff_dolbyAvailableAgain() {
        AudioFx.update { it.copy(hr = true) }
        AudioFx.update { it.copy(hr = false) }

        assertFalse(AudioFx.state.hr)
        AudioFx.update { it.copy(dolbyAtmos = true) }
        assertTrue(AudioFx.state.dolbyAtmos)
        assertTrue(AudioFx.state.dolbyActive)
    }

    @Test
    fun hiResOff_restoresDolbyThatWasOnBeforeHiRes() {
        AudioFx.update { it.copy(dolbyAtmos = true) }
        AudioFx.update { it.copy(hr = true) }
        AudioFx.update { it.copy(hr = false) }

        assertTrue(AudioFx.state.dolbyAtmos)
        assertTrue(AudioFx.state.dolbyActive)
    }

    @Test
    fun hiResOff_doesNotInventDolby() {
        AudioFx.update { it.copy(hr = true) }
        AudioFx.update { it.copy(hr = false) }

        assertFalse(AudioFx.state.dolbyAtmos)
    }
}
