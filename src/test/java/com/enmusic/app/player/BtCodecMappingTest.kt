package com.enmusic.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** mapBtCodec (его вызывает HiResEngine.mapCodec): только LDAC, AAC, SBC, LC3, всё остальное это null (Unknown). */
class BtCodecMappingTest {
    private val allowed = setOf("LDAC", "AAC", "SBC", "LC3")

    @Test
    fun knownNames() {
        assertEquals("LDAC", mapBtCodec("LDAC", -1))
        assertEquals("AAC", mapBtCodec("AAC", -1))
        assertEquals("SBC", mapBtCodec("SBC", -1))
        assertEquals("LC3", mapBtCodec("LC3", -1))
        assertEquals("LDAC", mapBtCodec("  l-d.a.c ", -1))
    }

    @Test
    fun knownTypeIds() {
        assertEquals("SBC", mapBtCodec("", 0))
        assertEquals("AAC", mapBtCodec("", 1))
        assertEquals("LDAC", mapBtCodec("", 4))
        assertEquals("LC3", mapBtCodec("", 5))
    }

    @Test
    fun lhdcAndAptxAreNeverReturned() {
        val names = listOf("LHDC", "LHDC V", "LHDC-V 5.0", "aptX", "aptX HD", "aptX Adaptive", "aptX LL", "Opus", "", "unknown")
        // 2 aptX, 3 aptX HD, 6 Opus, 7+ производители, -1 нет значения
        val types = listOf(-1, 2, 3, 6, 7, 8, 9, 1000, 1000000)
        for (n in names) for (t in types) {
            assertNull("$n / $t", mapBtCodec(n, t))
        }
    }

    @Test
    fun resultIsAlwaysInAllowedSetOrNull() {
        val names = listOf("LDAC", "AAC", "SBC", "LC3", "LHDC", "aptX", "aptX HD", "Opus", "", "x")
        for (n in names) for (t in -2..12) {
            val r = mapBtCodec(n, t)
            assertTrue("$n / $t -> $r", r == null || r in allowed)
        }
    }
}
