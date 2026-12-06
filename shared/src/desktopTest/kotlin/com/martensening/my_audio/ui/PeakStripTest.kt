package com.martensening.my_audio.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeakStripTest {
    @Test
    fun keepsEveryLevelUntilFull() {
        val strip = PeakStrip(capacity = 8)
        listOf(0.1f, 0.2f, 0.3f).forEach { assertTrue(strip.add(it)) }
        assertEquals(listOf(0.1f, 0.2f, 0.3f), strip.values)
    }

    @Test
    fun mergesPairsWhenFullAndStaysBounded() {
        val strip = PeakStrip(capacity = 4)
        (1..4).forEach { strip.add(it / 10f) }
        // Full: pairs merge to their louder level, and each later peak covers two levels.
        assertEquals(listOf(0.2f, 0.4f), strip.values)
        assertFalse(strip.add(0.9f))
        assertTrue(strip.add(0.5f))
        assertEquals(listOf(0.2f, 0.4f, 0.9f), strip.values)
        repeat(10_000) { strip.add(0.1f) }
        assertTrue(strip.values.size < 4)
    }

    @Test
    fun clearStartsAnewWithSinglePeaks() {
        val strip = PeakStrip(capacity = 2)
        repeat(5) { strip.add(0.5f) }
        strip.clear()
        assertTrue(strip.add(0.7f))
        assertEquals(listOf(0.7f), strip.values)
    }
}
