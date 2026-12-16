package com.enmusic.app.player

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Hi-Res не меняет тумблер Dolby Atmos; Dolby блокируется только на прямом треке PCM32. */
class AudioFxDolbyHiResTest {

    private fun reset() {
        AudioFx.update { FxState() }
    }

    @Before
    fun setUp() = reset()

    @After
    fun tearDown() = reset()

    @Test
    fun hiResOn_keepsDolby() {
        AudioFx.update { it.copy(dolbyAtmos = true) }
        AudioFx.update { it.copy(hr = true) }

        assertTrue(AudioFx.state.dolbyAtmos)
        assertTrue(AudioFx.state.dolbyActive)
    }

    @Test
    fun hiResOn_allowsEnablingDolby() {
        AudioFx.update { it.copy(hr = true) }
        AudioFx.update { it.copy(dolbyAtmos = true) }

        assertTrue(AudioFx.state.dolbyAtmos)
        assertTrue(AudioFx.state.dolbyActive)
    }

    @Test
    fun direct32_blocksDolbyButKeepsChoice() {
        AudioFx.update { it.copy(hr = true, dolbyAtmos = true) }

        AudioFx.setDirect32(true)

        assertTrue(AudioFx.state.dolbyAtmos)
        assertFalse(AudioFx.state.dolbyActive)
    }

    @Test
    fun direct32Closed_dolbyActiveAgain() {
        AudioFx.update { it.copy(hr = true, dolbyAtmos = true) }
        AudioFx.setDirect32(true)

        AudioFx.setDirect32(false)

        assertTrue(AudioFx.state.dolbyActive)
    }

    @Test
    fun hiResOff_doesNotInventDolby() {
        AudioFx.update { it.copy(hr = true) }
        AudioFx.update { it.copy(hr = false) }

        assertFalse(AudioFx.state.dolbyAtmos)
        assertFalse(AudioFx.state.dolbyActive)
    }
}
