package com.martensening.my_audio.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class VolumeScaleTest {
    @Test
    fun theSliderReachesMinusSixtyDbBeforeSilence() {
        assertEquals(0f, VolumeScale.gain(VolumeScale.range.start))
        assertEquals(0.001f, VolumeScale.gain(-60f), 1e-6f)
        assertEquals(0.001f, VolumeScale.gain(-60.4f), 1e-6f)
        assertEquals("−60 dB", formatGainDb(VolumeScale.gain(-60f)))
        assertEquals("−∞ dB", formatGainDb(0f))
        assertEquals(VolumeScale.range.start, VolumeScale.position(0f))
    }

    @Test
    fun positionsRoundToWholeDbAndHitUnityExactly() {
        assertEquals(1f, VolumeScale.gain(0.3f))
        assertEquals(1f, VolumeScale.gain(-0.4f))
        assertEquals("−40 dB", formatGainDb(VolumeScale.gain(-39.6f)))
        assertEquals("+6 dB", formatGainDb(VolumeScale.gain(VolumeScale.range.endInclusive)))
    }

    @Test
    fun storedGainsMapBackToTheirPosition() {
        assertEquals(0f, VolumeScale.position(1f), 1e-4f)
        assertEquals(-6.02f, VolumeScale.position(0.5f), 0.01f)
        assertEquals(6f, VolumeScale.position(2f), 0.03f)
        // Gains outside the slider (from older versions or imports) sit at its ends.
        assertEquals(-60f, VolumeScale.position(0.0001f))
        assertEquals(6f, VolumeScale.position(4f))
    }
}
