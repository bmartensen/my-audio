package com.martensening.my_audio.data

/**
 * Names the one control that turns [before] into [after], such as a volume slider or one parameter of an effect, so
 * that its consecutive changes form one undo step. Null for everything that is a step of its own: switches, presets,
 * adding, removing or moving effects, and changes of several controls at once.
 */
fun settingsEditKey(before: Project, after: Project): String? {
    val keys = mutableListOf<String?>()
    if (before.masterVolume != after.masterVolume) keys += "master/volume"
    if (before.masterChain != after.masterChain) keys += chainEditKey(before.masterChain, after.masterChain)?.let { "master/$it" }
    if (before.tracks.size != after.tracks.size) return null
    before.tracks.zip(after.tracks).forEach { (old, new) ->
        if (old.id != new.id) return null
        if (old != new) keys += trackEditKey(old, new)?.let { "track${new.id}/$it" }
    }
    if (before.recordTrack != after.recordTrack) {
        val old = before.recordTrack ?: return null
        val new = after.recordTrack ?: return null
        keys += recordTrackEditKey(old, new)?.let { "record/$it" }
    }
    return keys.singleOrNull()
}

private fun trackEditKey(old: Track, new: Track): String? = when (new) {
    old.copy(name = new.name) -> "name"
    old.copy(volume = new.volume) -> "volume"
    old.copy(pan = new.pan) -> "pan"
    old.copy(effects = new.effects) -> effectsEditKey(old.effects, new.effects)
    // The effective position follows both values.
    old.withTiming(latency = new.latency) -> "latency"
    old.withTiming(shift = new.shiftFrames) -> "offset"
    else -> null
}

private fun recordTrackEditKey(old: RecordTrack, new: RecordTrack): String? = when (new) {
    old.copy(name = new.name) -> "name"
    old.copy(volume = new.volume) -> "volume"
    old.copy(pan = new.pan) -> "pan"
    old.copy(effects = new.effects) -> effectsEditKey(old.effects, new.effects)
    else -> null
}

private fun effectsEditKey(old: TrackEffects, new: TrackEffects): String? = when (new) {
    old.copy(normalize = old.normalize.copy(targetDb = new.normalize.targetDb)) -> "normalize"
    old.copy(chain = new.chain) -> chainEditKey(old.chain, new.chain)
    else -> null
}

private fun chainEditKey(old: List<EffectSlot>, new: List<EffectSlot>): String? {
    if (old.size != new.size) return null
    val index = old.indices.singleOrNull { old[it] != new[it] } ?: return null
    if (old[index].copy(effect = new[index].effect) != new[index]) return null
    return parameterKey(old[index].effect, new[index].effect)?.let { "slot$index/$it" }
}

private fun parameterKey(old: ChainEffect, new: ChainEffect): String? = when {
    old is ChainEffect.Tone && new is ChainEffect.Tone -> when (new) {
        old.copy(eq = old.eq.copy(lowDb = new.eq.lowDb)) -> "low"
        old.copy(eq = old.eq.copy(presenceDb = new.eq.presenceDb)) -> "presence"
        old.copy(eq = old.eq.copy(highDb = new.eq.highDb)) -> "high"
        old.copy(compressor = old.compressor.copy(amount = new.compressor.amount)) -> "compressor"
        else -> null
    }
    old is ChainEffect.Reverb && new is ChainEffect.Reverb -> when (new.reverb) {
        old.reverb.copy(seconds = new.reverb.seconds) -> "seconds"
        old.reverb.copy(preDelayMs = new.reverb.preDelayMs) -> "preDelay"
        old.reverb.copy(damping = new.reverb.damping) -> "damping"
        old.reverb.copy(mix = new.reverb.mix) -> "mix"
        else -> null
    }
    old is ChainEffect.Airwindows && new is ChainEffect.Airwindows ->
        if (old.copy(values = new.values) != new || old.values.size != new.values.size) null
        else old.values.indices.singleOrNull { old.values[it] != new.values[it] }?.let { "value$it" }
    old is ChainEffect.AmpModel && new is ChainEffect.AmpModel -> when (new) {
        old.copy(inputDb = new.inputDb) -> "input"
        old.copy(outputDb = new.outputDb) -> "output"
        else -> null
    }
    else -> null
}
