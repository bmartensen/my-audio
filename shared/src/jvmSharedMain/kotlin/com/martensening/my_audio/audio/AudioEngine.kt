package com.martensening.my_audio.audio

import com.martensening.my_audio.data.ChainEffect
import com.martensening.my_audio.data.ToneLibrary
import com.martensening.my_audio.data.EffectSlot
import com.martensening.my_audio.data.Metronome
import com.martensening.my_audio.data.Project
import com.martensening.my_audio.data.ProjectRepository
import com.martensening.my_audio.data.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Kotlin facade of the native multitrack engine. Serialises engine calls and renders the project
 * mix (including all track effects) ahead of playback or recording, so stream start only needs
 * a prepared mix and the takes heard while recording already sound like the final mix.
 */
object AudioEngine {
    /** Opening and closing streams; never held while something renders, so Stop answers at once. */
    private val lock = Mutex()
    /** Everything that renders the project's tracks; they share the cleaned takes on disk. */
    private val renderLock = Mutex()
    /** Excerpts for auditions are short and do not wait for the mix. */
    private val previewLock = Mutex()
    /** The state of the project the engine should play; each different one gets the next version. */
    private var wanted: Any? = null
    private var version = 0L
    /** Version whose complete mix the engine holds, and the one it was given a stream for. */
    @Volatile private var complete = -1L
    @Volatile private var streamed = -1L

    /**
     * Makes [project] the state to play and returns its version: work on the mix of an older state ends. Call it in the
     * order of the changes.
     */
    @Synchronized
    fun announce(project: Project): Long {
        val state = Triple(project.id, project.audibleTracks.map(::rendered), project.masterChain)
        if (state != wanted) {
            wanted = state
            NativeAudio.announceVersion(++version)
        }
        return version
    }

    /** Ends all work on the mix, for example when the project is closed. */
    @Synchronized
    fun abandon() {
        wanted = null
        NativeAudio.announceVersion(++version)
    }

    @Synchronized
    private fun isWanted(candidate: Long) = candidate == version

    /** Whether the complete mix of [project] is ready, so that Play and Record need no preparation. */
    fun isComplete(project: Project) = announce(project) == complete

    /**
     * Renders the complete mix of the audible tracks (solo, else unmuted) unless it is there already, and sets the
     * project's master volume for playback. A running playback crossfades to the new mix. False if the project changed
     * meanwhile; then the mix of the newer state is wanted.
     */
    suspend fun prepare(project: Project, repository: ProjectRepository): Boolean {
        val own = announce(project)
        return renderLock.withLock {
            if (!isWanted(own)) return@withLock false
            setMasterVolume(project.masterVolume)
            if (complete == own) return@withLock true
            val done = withContext(Dispatchers.Default) {
                val tracks = TrackArguments(project, project.audibleTracks, repository)
                NativeAudio.setTracks(own, tracks.paths, tracks.frames, tracks.parameters, tracks.chains,
                    tracks.envelopes, tracks.gains, encodeChain(project.masterChain))
                    .also { repository.dropOutdatedCaches(project) }
            }
            if (done) complete = own
            check(done || !isWanted(own)) { "Could not prepare project mix" }
            done
        }
    }

    /**
     * Makes the engine play [project] within moments: with the complete mix if it is ready, else with a stream that is
     * computed while it is heard. [startFrame] is where the next playback starts; a running one goes on where it is.
     * [again] gives a new stream also for a state that had one, which ended with its playback.
     */
    suspend fun stream(project: Project, repository: ProjectRepository, startFrame: Long, again: Boolean): Boolean {
        val own = announce(project)
        setMasterVolume(project.masterVolume)
        if (complete == own || (streamed == own && !again)) return true
        streamed = own
        return withContext(Dispatchers.Default) {
            val tracks = TrackArguments(project, project.audibleTracks, repository)
            NativeAudio.streamTracks(own, tracks.paths, tracks.frames, tracks.parameters, tracks.chains,
                tracks.envelopes, tracks.gains, encodeChain(project.masterChain), startFrame)
        }
    }

    /** Only what the mix depends on, so renaming a track renders nothing. */
    private fun rendered(track: Track) = track.copy(name = "", muted = false, solo = false)

    /** Playback level of the mix; heard at once, also while playing. */
    fun setMasterVolume(volume: Float) = NativeAudio.setMasterVolume(volume)

    /**
     * Writes every track (also muted ones) to [targets] as a mono/stereo WAV from the project start:
     * click and bleed removed as set for the track, latency compensated, no effects, volume or pan.
     */
    suspend fun exportStems(project: Project, repository: ProjectRepository, targets: List<File>): Boolean =
        renderLock.withLock {
            withContext(Dispatchers.Default) {
                val tracks = TrackArguments(project, project.tracks, repository)
                NativeAudio.exportStems(tracks.paths, tracks.frames, tracks.parameters, tracks.chains, tracks.envelopes,
                    tracks.gains, project.lengthFrames, targets.map { it.absolutePath }.toTypedArray())
            }
        }

    /**
     * DAW session export of all tracks: dry takes to [dry], takes through [renderChains] to [wet] where a chain is
     * not empty. Per track start frame, dry frames, rendered frames and channels; null on a write error.
     */
    suspend fun exportDawTracks(project: Project, repository: ProjectRepository, renderChains: List<List<EffectSlot>>,
                                dry: List<File>, wet: List<File>): LongArray? =
        renderLock.withLock {
            withContext(Dispatchers.Default) {
                val tracks = TrackArguments(project, project.tracks, repository)
                NativeAudio.exportDawTracks(tracks.paths, tracks.frames, tracks.parameters, tracks.chains, tracks.envelopes,
                    tracks.gains, renderChains.map(::encodeChain).toTypedArray(),
                    dry.map { it.absolutePath }.toTypedArray(), wet.map { it.absolutePath }.toTypedArray())
            }
        }

    /** Loudness (LUFS) of the audible mix through the master chain, before the fixed master stage. */
    suspend fun mixLoudness(project: Project, repository: ProjectRepository): Double =
        renderLock.withLock {
            if (project.audibleTracks.isEmpty()) return@withLock Double.NEGATIVE_INFINITY
            withContext(Dispatchers.Default) {
                val tracks = TrackArguments(project, project.audibleTracks, repository)
                NativeAudio.mixLoudness(tracks.paths, tracks.frames, tracks.parameters, tracks.chains, tracks.envelopes,
                    tracks.gains, encodeChain(project.masterChain))
            }
        }

    /**
     * Effect preview source: [frames] of [track] from project frame [startFrame], cleaned and
     * normalised as the mix does, before its effects. False if the take cannot be read.
     */
    suspend fun previewTrack(project: Project, track: Track, repository: ProjectRepository, startFrame: Long, frames: Long): Boolean =
        previewLock.withLock {
            withContext(Dispatchers.Default) {
                val tracks = TrackArguments(project, listOf(track), repository)
                NativeAudio.previewTrack(tracks.paths, tracks.frames, tracks.parameters, tracks.chains, tracks.envelopes,
                    tracks.gains, startFrame, frames)
            }
        }

    /** Effect preview source for the master chain: the audible tracks summed, from [startFrame]. */
    suspend fun previewMix(project: Project, repository: ProjectRepository, startFrame: Long, frames: Long): Boolean =
        previewLock.withLock {
            if (project.audibleTracks.isEmpty()) return@withLock false
            withContext(Dispatchers.Default) {
                val tracks = TrackArguments(project, project.audibleTracks, repository)
                NativeAudio.previewMix(tracks.paths, tracks.frames, tracks.parameters, tracks.chains, tracks.envelopes,
                    tracks.gains, startFrame, frames)
            }
        }

    /** Effect preview source: interleaved samples at [NativeAudio.SAMPLE_RATE]. */
    suspend fun previewSamples(samples: FloatArray, channels: Int): Boolean =
        withContext(Dispatchers.Default) { NativeAudio.previewSamples(samples, channels) }

    /** The preview source through [chain] as a seamless interleaved stereo loop; empty without a source. */
    suspend fun previewRender(chain: List<EffectSlot>): FloatArray =
        withContext(Dispatchers.Default) { NativeAudio.previewRender(encodeChain(chain)) }

    /** Native arguments for [tracks]; layout must match `readSources` in `JniBridge.cpp`. */
    private class TrackArguments(project: Project, tracks: List<Track>, repository: ProjectRepository) {
        val paths = tracks.flatMap { trackPaths(project, it, repository) }.toTypedArray()
        val frames = tracks.flatMap { listOf(it.offsetFrames, it.countInFrames, it.shiftFrames, it.latency) }.toLongArray()
        val parameters = tracks.flatMap(::processingParameters).toFloatArray()
        val chains = tracks.map { encodeChain(it.effects.chain) }.toTypedArray()
        val envelopes = tracks.map { track -> track.volumeEnvelope.map { it.frame }.toLongArray() }.toTypedArray()
        val gains = tracks.map { track -> track.volumeEnvelope.map { it.gain }.toFloatArray() }.toTypedArray()
    }

    /** Effect type codes of the native chain; must match `EffectType` in `ProjectMix.h`. */
    private const val EFFECT_TONE = 1f
    private const val EFFECT_REVERB = 2f
    private const val EFFECT_AIRWINDOWS = 3f
    private const val EFFECT_AIRWINDOWS_LEVEL_MATCHED = 4f
    private const val EFFECT_AMP_MODEL = 5f
    private const val EFFECT_AMP_MODEL_LEVEL_MATCHED = 6f
    private const val EFFECT_CABINET = 7f
    private const val EFFECT_CABINET_LEVEL_MATCHED = 8f

    /**
     * The audible slots of [chain] in order, each as type code, parameter count and parameters. Switched-off
     * slots and switched-off parts are left out, so they cost no rendering time; so are Airwindows effects this
     * build does not know and tones missing from the tone library. Layout see `ProjectMix.h`.
     */
    internal fun encodeChain(chain: List<EffectSlot>): FloatArray = chain.filter { it.audible }.flatMap { slot ->
        val (type, values) = when (val effect = slot.effect) {
            is ChainEffect.Tone -> EFFECT_TONE to listOf(
                if (effect.eq.enabled) effect.eq.lowDb else Float.NaN,
                effect.eq.presenceDb,
                effect.eq.highDb,
                if (effect.compressor.enabled) effect.compressor.amount else Float.NaN
            )
            is ChainEffect.Reverb -> EFFECT_REVERB to effect.reverb.let { listOf(it.seconds, it.preDelayMs, it.damping, it.mix) }
            is ChainEffect.Airwindows -> {
                val known = AirwindowsCatalog.find(effect.name) ?: return@flatMap emptyList()
                (if (effect.levelMatch) EFFECT_AIRWINDOWS_LEVEL_MATCHED else EFFECT_AIRWINDOWS) to
                    listOf(known.index.toFloat()) + AirwindowsCatalog.complete(effect.name, effect.values)
            }
            is ChainEffect.AmpModel -> {
                val handle = ToneLibrary.current?.handle(effect.tone) ?: return@flatMap emptyList()
                (if (effect.levelMatch) EFFECT_AMP_MODEL_LEVEL_MATCHED else EFFECT_AMP_MODEL) to
                    listOf(handle.toFloat(), effect.inputDb, effect.outputDb)
            }
            is ChainEffect.Cabinet -> {
                val handle = ToneLibrary.current?.handle(effect.tone) ?: return@flatMap emptyList()
                (if (effect.levelMatch) EFFECT_CABINET_LEVEL_MATCHED else EFFECT_CABINET) to listOf(handle.toFloat())
            }
            // Never audible; filtered above, listed for completeness.
            is ChainEffect.Unknown -> return@flatMap emptyList()
        }
        listOf(type, values.size.toFloat()) + values
    }.toFloatArray()

    /** Take, reference ("" = keep the bleed) and clean cache ("" = none); see `JniBridge.cpp`. */
    private fun trackPaths(project: Project, track: Track, repository: ProjectRepository): List<String> {
        val reference = repository.referenceFile(project.id, track)
            ?.takeIf { track.effects.removeBleed && it.isFile }
        // The cache holds click and bleed removed together, so it only fits when both apply.
        val clickRemovalApplies = track.recordedMetronome?.enabled != true || track.effects.removeMetronome
        val cache = repository.cleanCacheFile(project.id, track).takeIf { reference != null && clickRemovalApplies }
        return listOf(
            repository.trackFile(project.id, track).absolutePath,
            reference?.absolutePath.orEmpty(),
            cache?.absolutePath.orEmpty()
        )
    }

    /** Five values per track; layout must match `JniBridge.cpp` / `TrackSource`. */
    private fun processingParameters(track: Track): List<Float> {
        val effects = track.effects
        val click = track.recordedMetronome?.takeIf { effects.removeMetronome && it.enabled }
        return listOf(
            track.volume,
            click?.bpm?.toFloat() ?: 0f,
            click?.volume ?: 0f,
            if (effects.normalize.enabled) effects.normalize.targetDb else Float.NaN,
            track.pan
        )
    }

    /**
     * The click sounds while [recording]; during playback only if the project asks for it.
     * Takes effect immediately, also while a stream runs.
     */
    fun applyMetronome(metronome: Metronome, recording: Boolean) {
        val audible = metronome.enabled && (recording || metronome.duringPlayback)
        NativeAudio.setMetronome(audible, metronome.bpm.toFloat(), metronome.volume)
    }

    /** Plays from [startFrame]. */
    suspend fun startPlayback(route: TransportRoute, startFrame: Long = 0): Boolean = lock.withLock {
        withContext(Dispatchers.Default) {
            NativeAudio.startPlayback(startFrame, route.outputId, route.outputBluetooth)
        }
    }

    /** Continues a running playback at [frame]. */
    fun seekPlayback(frame: Long) = NativeAudio.seekPlayback(frame)

    /**
     * Writes exactly what Play would output (audible tracks with their effects, plus the click if
     * the metronome is audible during playback) to [target], encoded by [encode] (Ogg/Opus or MP3).
     */
    suspend fun exportPlayback(
        project: Project, repository: ProjectRepository, target: File,
        encode: suspend (samples: FloatArray, sampleRate: Int, channels: Int, target: File) -> Unit
    ): Boolean {
        if (!prepare(project, repository)) return false
        val output = renderLock.withLock {
            applyMetronome(project.metronome, recording = false)
            withContext(Dispatchers.Default) { NativeAudio.renderedMix() }
        }
        if (output.isEmpty()) return false
        // The Opus encoder drops the last partial frame; 100 ms of silence keep the true ending.
        val padded = output.copyOf(output.size + NativeAudio.SAMPLE_RATE / 10 * MIX_CHANNELS)
        withContext(Dispatchers.Default) { encode(padded, NativeAudio.SAMPLE_RATE, MIX_CHANNELS, target) }
        return true
    }

    /** "Mix as MP3" on both platforms: LAME in the shared native code, see [NativeAudio.encodeMp3]. */
    suspend fun encodeMp3(samples: FloatArray, sampleRate: Int, channels: Int, target: File) {
        val mp3 = checkNotNull(NativeAudio.encodeMp3(samples, channels, sampleRate)) { "MP3 encoding failed" }
        withContext(Dispatchers.IO) { target.writeBytes(mp3) }
    }

    /**
     * Records [file] from project frame [startFrame] after [countInFrames]; if something is played, it is captured to
     * [referenceFile] for the bleed removal.
     */
    suspend fun startRecording(file: File, referenceFile: File, startFrame: Long, countInFrames: Long,
                               route: TransportRoute, streamPath: Int = 0): Boolean =
        lock.withLock {
            if (!route.ready) return@withLock false
            withContext(Dispatchers.Default) {
                NativeAudio.startRecording(file.absolutePath, referenceFile.absolutePath, startFrame, countInFrames,
                    route.outputId, route.inputId, route.communication, route.bluetooth,
                    route.inputChannel?.code ?: InputChannel.DEVICE_CODE, streamPath)
            }
        }

    private val monitorLock = Mutex()

    /**
     * What the microphone is monitored through while recording or in live audition: [chain] (empty = dry),
     * then [volume] and [pan]; null monitors nothing. Never changes what is recorded: takes stay dry.
     */
    suspend fun setMonitor(chain: List<EffectSlot>?, volume: Float = 1f, pan: Float = 0f) = monitorLock.withLock {
        withContext(Dispatchers.Default) {
            NativeAudio.setMonitorChain(encodeChain(chain.orEmpty()), volume, pan, chain != null)
        }
    }

    /** Live audition on [route]: microphone through the monitor chain to the output; [stop] ends it. */
    suspend fun startMonitoring(route: TransportRoute): Boolean = lock.withLock {
        if (!route.ready) return@withLock false
        withContext(Dispatchers.Default) {
            NativeAudio.startMonitoring(route.outputId, route.inputId, route.communication, route.bluetooth,
                route.inputChannel?.code ?: InputChannel.DEVICE_CODE)
        }
    }

    /** Stops the running stream; returns the recorded frames, or -1 when nothing was recorded. */
    suspend fun stop(): Long = lock.withLock { withContext(Dispatchers.Default) { NativeAudio.stop() } }

    /** Blocking stop for teardown paths that cannot suspend. */
    fun stopNow(): Long = NativeAudio.stop()

    val isActive get() = NativeAudio.isActive()

    /** The rendered mix is interleaved stereo. */
    private const val MIX_CHANNELS = 2
    val positionFrames get() = NativeAudio.positionFrames()
    fun takeInputPeak() = NativeAudio.takeInputPeak()
}
