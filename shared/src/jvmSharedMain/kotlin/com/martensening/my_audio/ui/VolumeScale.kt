package com.martensening.my_audio.ui

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Volume sliders for tracks and the master move in dB, so quiet levels get as much travel as loud ones. The
 * project keeps storing linear gain; the slider's left end, one step below [MIN_DB], is silence.
 */
internal object VolumeScale {
    const val MIN_DB = -60f
    const val MAX_DB = 6f

    /** Slider range in dB; its lowest step stands for −∞. */
    val range = (MIN_DB - 1f)..MAX_DB

    /** Slider position of a linear [gain]. */
    fun position(gain: Float): Float =
        if (gain <= 0f) range.start else (20f * log10(gain)).coerceIn(MIN_DB, MAX_DB)

    /** Linear gain of a slider [position], rounded to whole dB so 0 dB is easy to hit again. */
    fun gain(position: Float): Float {
        if (position < MIN_DB - 0.5f) return 0f
        val db = position.roundToInt().toFloat().coerceIn(MIN_DB, MAX_DB)
        return if (db == 0f) 1f else 10f.pow(db / 20f)
    }
}
