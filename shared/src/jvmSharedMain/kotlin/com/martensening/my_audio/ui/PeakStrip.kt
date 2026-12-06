package com.martensening.my_audio.ui

/**
 * Peaks of a running take for its live waveform, at most [capacity]: when full, neighbouring peaks merge in pairs and
 * each later peak covers twice as many levels, so copying and drawing stay bounded however long the take runs.
 * Every peak covers the same number of levels, so they spread evenly over the recorded time.
 */
class PeakStrip(private val capacity: Int = 512) {
    init {
        require(capacity >= 2 && capacity % 2 == 0)
    }

    private val peaks = ArrayList<Float>(capacity)
    private var levelsPerPeak = 1
    private var pending = 0f
    private var pendingLevels = 0

    /** The completed peaks. */
    val values: List<Float> get() = peaks.toList()

    /** Adds one level; true when a peak was completed, so [values] changed. */
    fun add(level: Float): Boolean {
        pending = maxOf(pending, level)
        if (++pendingLevels < levelsPerPeak) return false
        peaks += pending
        pending = 0f
        pendingLevels = 0
        if (peaks.size == capacity) {
            for (i in 0 until capacity / 2) peaks[i] = maxOf(peaks[2 * i], peaks[2 * i + 1])
            peaks.subList(capacity / 2, capacity).clear()
            levelsPerPeak *= 2
        }
        return true
    }

    fun clear() {
        peaks.clear()
        levelsPerPeak = 1
        pending = 0f
        pendingLevels = 0
    }
}
