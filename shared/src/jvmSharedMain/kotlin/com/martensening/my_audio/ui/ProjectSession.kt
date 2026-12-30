package com.martensening.my_audio.ui

import com.martensening.my_audio.audio.SoundCraftExport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import com.martensening.my_audio.data.VolumePoint
import com.martensening.my_audio.data.VolumeEnvelope
import com.martensening.my_audio.platform.Log
import com.martensening.my_audio.platform.elapsedRealtimeMillis
import com.martensening.my_audio.platform.uptimeMillis
import com.martensening.my_audio.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import com.martensening.my_audio.audio.AudioEngine
import com.martensening.my_audio.audio.TransportRoute
import com.martensening.my_audio.audio.NativeAudio
import com.martensening.my_audio.audio.TransportLog
import kotlinx.coroutines.CancellationException
import com.martensening.my_audio.audio.Waveform
import com.martensening.my_audio.data.Metronome
import com.martensening.my_audio.data.NotesScroll
import com.martensening.my_audio.data.PreRoll
import com.martensening.my_audio.data.ProjectArchive
import com.martensening.my_audio.data.EffectSlot
import com.martensening.my_audio.data.Project
import com.martensening.my_audio.data.ProjectHistory
import com.martensening.my_audio.data.ProjectRepository
import com.martensening.my_audio.data.RecordTrack
import com.martensening.my_audio.data.settingsEditKey
import com.martensening.my_audio.data.Track
import com.martensening.my_audio.data.TrackEffects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class TransportMode { Loading, Idle, Playing, Recording }

/**
 * Why Play or Record stopped, as written to the [TransportLog]. A stop nobody asked for shows its [message] until it
 * is tapped or replaced, so it is noticed even when nobody looked at the screen at that moment.
 */
enum class StopReason(val log: String, val message: StringResource?) {
    Requested("requested", null),
    End("end of project", null),
    Dropouts("dropouts", Res.string.audio_recording_dropouts),
    StreamLost("stream lost", Res.string.audio_stream_lost),
    DevicesChanged("devices changed", Res.string.audio_route_changed),
    AudioFocus("audio focus lost", Res.string.audio_focus_lost),
    System("ended by the system", Res.string.audio_stopped_by_system);

    companion object {
        /** Messages of unrequested stops, which stay on screen until tapped. */
        fun isStopMessage(message: StringResource?) = message != null && entries.any { it.message == message }
    }
}

/** A finished export to hand out (Android share sheet, desktop save dialog). */
data class ShareRequest(val file: File, val mimeType: String)

data class ProjectUiState(
    val project: Project? = null,
    val mode: TransportMode = TransportMode.Loading,
    val positionFrames: Long = 0,
    val inputLevel: Float = 0f,
    /** Live peaks of the running take, one per monitor interval; replaced by the file waveform afterwards. */
    val recordingPeaks: List<Float> = emptyList(),
    val waveforms: Map<Long, FloatArray> = emptyMap(),
    /** Calibrated latency in project frames; null until the current device pair is calibrated. */
    val latencyFrames: Long? = null,
    /** Count-in of the running take; the position runs from -countInFrames to 0 while counting in. */
    val countInFrames: Long = 0,
    val errorMessage: StringResource? = null,
    /** True while the shared audio file is being rendered and encoded. */
    val exporting: Boolean = false,
    val preparingTransport: Boolean = false,
    /** True while a stopped take is being saved and the mix rendered again. */
    val finishingTransport: Boolean = false,
    /** Remaining silent pre-roll before a take starts; null when no countdown runs. */
    val preRollMillis: Long? = null,
    /** True while an MP3/Ogg file is being converted into a new track. */
    val importing: Boolean = false,
    /** Counts Play and Record starts (Record from its pre-roll on); the notes restart at the top for each run. */
    val runId: Int = 0,
    /** Uptime at which the notes of the current run start moving: Play start, or project frame 0 of a take. */
    val motionStartMillis: Long? = null,
    val tunerOpen: Boolean = false,
    val tunerBusy: Boolean = false,
    val tunerFrequency: Double? = null,
    val tunerLevel: Float = 0f,
    val tunerListening: Boolean = false,
    val tunerDeviceName: String = "",
    val tunerTracking: Boolean = false,
    val tunerError: Boolean = false,
    /** Where Play and Record start and Stop returns to; set by a tap on the stopped timeline, not saved. */
    val startMarkerFrames: Long = 0,
    /** Project frame where the running take started (its count-in lies before it). */
    val takeStartFrames: Long = 0,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    /** Counts undo and redo; an open editor then shows the settings they brought back. */
    val historyRevision: Int = 0,
    /** From preparing a take until it is saved, apart from the recording itself. */
    val takeBusy: Boolean = false,
    /** The envelope editor plays its track alone. */
    val previewingEnvelope: Boolean = false
) {
    /**
     * Whether the sound settings of tracks and master may change: also while playing, never around a take, whose
     * reference must match what was played.
     */
    val adjustable: Boolean get() = project != null && (mode == TransportMode.Idle || mode == TransportMode.Playing) &&
        !takeBusy && !previewingEnvelope && !exporting && !importing
}

/** Transport state survives Activity recreation; the foreground service retains a running session. */
class ProjectSession(private val platform: ProjectPlatform, val projectId: Long) {
    /** The device's effect selection, offered by "Add effect" in the track and master dialogs. */
    val effectLibrary get() = platform.effectLibrary

    /** The device's saved effect chain presets, offered in the track and master dialogs. */
    val chainPresets get() = platform.chainPresets

    private val viewModelScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stopRequested = false
    private val repository = platform.repository
    private var transportRoute: TransportRoute? = null
    /** Name of the running take, resolved at its start because finishing may not suspend. */
    private var recordingTrackName: String? = null
    private var recordingLatencyFrames = 0L
    /** False when the running take's device pair had no calibration; its offset then lacks the latency. */
    private var recordingCalibrated = true
    /** Background track changes are written one after another, so the last tap wins on disk too. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val saveDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val _state = MutableStateFlow(ProjectUiState())
    private val _shareRequests = Channel<ShareRequest>(Channel.BUFFERED)

    /** Finished export files the screen hands to the Android share sheet. */
    val shareRequests: Flow<ShareRequest> = _shareRequests.receiveAsFlow()
    val state: StateFlow<ProjectUiState> = _state.asStateFlow()

    private var monitor: Job? = null
    /** Live waveform of the running take, bounded however long the take runs. */
    private val livePeaks = PeakStrip()
    /** When the running Play or Record started, for the transport log. */
    private var transportStartedMillis = 0L
    private var tunerJob: Job? = null
    private var recordingFile: File? = null
    private var recordingMetronome: Metronome? = null
    private var recordingCountIn = 0L
    private var recordingStart = 0L
    private var autoRecordHandled = false
    // Transport changes suspend; these main-thread flags ignore taps while one is in progress.
    private var starting = false
    private var stopping = false
    /** Record was tapped while the previous take was still being saved and rendered; start right after. */
    private var queuedRecord = false

    /**
     * Set while the project plays as a song of a setlist: the setlist to return to from the notification, and what
     * happens after each stop (the next song gets ready at the end). Cleared when the setlist is left.
     */
    var setlistId: Long? = null
    var onStopped: ((StopReason) -> Unit)? = null

    /** A transport is starting or still finishing (saving the take, rendering the mix); new actions are refused. */
    val transportBusy: Boolean get() = starting || stopping
    private var finishingPreview = false
    /** Settings shown but not stored yet; [unsavedWhole] after undo or redo, which may bring tracks back or remove them. */
    private var unsaved = false
    private var unsavedWhole = false
    /** Stores and renders edited settings; one run at a time, always ending with the newest state. */
    private var applying: Job? = null
    private var renderWanted = false
    /** Where the audible tracks ended when the running playback started. */
    private var playbackEnd = 0L
    /** Undo and redo while the project is open; cleared when it is closed. */
    private val history = ProjectHistory()

    init {
        viewModelScope.launch {
            val project = withContext(Dispatchers.IO) {
                // A take interrupted by process death leaves files without a project entry.
                repository.deleteOrphanedFiles(projectId)
                repository.load(projectId)
            }
            if (project == null) {
                _state.update { it.copy(errorMessage = Res.string.project_error_missing) }
                return@launch
            }
            _state.update { it.copy(project = project, mode = TransportMode.Idle, latencyFrames = loadLatencyFrames()) }
            loadWaveforms(project)
            renderSoon()
        }
    }

    /**
     * Called whenever the screen is shown again: picks up a new calibration and changes made on
     * the home screen (the view model outlives the screen).
     */
    fun onEnter() {
        _state.update { it.copy(latencyFrames = loadLatencyFrames()) }
        if (_state.value.mode != TransportMode.Idle) return
        viewModelScope.launch {
            saveEdits()
            val project = withContext(saveDispatcher) { repository.load(projectId) } ?: return@launch
            _state.update { it.copy(project = project) }
            renderSoon()
        }
    }

    fun refreshAudioDevices() {
        if (_state.value.mode == TransportMode.Idle) {
            _state.update { it.copy(latencyFrames = loadLatencyFrames()) }
        }
    }

    fun openTuner() {
        val state = _state.value
        if (state.mode != TransportMode.Idle || starting || stopping || state.exporting || state.tunerBusy) return
        _state.update { it.copy(tunerOpen = true, tunerBusy = true, tunerFrequency = null, tunerError = false,
            tunerListening = false, tunerLevel = 0f, tunerTracking = false) }
        tunerJob = viewModelScope.launch {
            try {
                platform.runTuner(onInterrupted = ::closeTuner,
                    onReady = { name -> _state.update { it.copy(tunerListening = true, tunerDeviceName = name) } }
                ) { frequency, level, tracking ->
                    _state.update { it.copy(tunerFrequency = frequency, tunerLevel = level, tunerTracking = tracking) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Tuner capture failed", error)
                _state.update { it.copy(tunerError = true, tunerFrequency = null) }
            } finally {
                _state.update { it.copy(tunerBusy = false, tunerFrequency = null, tunerListening = false, tunerLevel = 0f, tunerTracking = false) }
            }
        }
    }

    fun closeTuner() {
        _state.update { it.copy(tunerOpen = false) }
        tunerJob?.cancel()
    }

    /** Shows at once and is stored in the background in tap order; also while playing or recording. */
    fun setNotesTextSize(size: Int) {
        val clamped = size.coerceIn(Project.MIN_NOTES_TEXT_SIZE, Project.MAX_NOTES_TEXT_SIZE)
        _state.update { state -> state.copy(project = state.project?.copy(notesTextSize = clamped)) }
        viewModelScope.launch(saveDispatcher) { repository.setNotesTextSize(projectId, clamped) }
    }

    /** Auto-scroll of the notes; applies at once, also while playing, so the speed can be tuned by ear. */
    fun setNotesScroll(scroll: NotesScroll) {
        val value = scroll.copy(secondsPerLine = scroll.secondsPerLine
            .coerceIn(NotesScroll.MIN_SECONDS_PER_LINE, NotesScroll.MAX_SECONDS_PER_LINE))
        recordUndo(_state.value.project, key = "notesScroll")
        _state.update { state -> state.copy(project = state.project?.copy(notesScroll = value)) }
        viewModelScope.launch(saveDispatcher) { repository.setNotesScroll(projectId, value) }
    }

    /** Silent countdown before each take; used from the next Record on. */
    fun setPreRoll(preRoll: PreRoll) {
        val value = preRoll.copy(seconds = preRoll.seconds.coerceIn(PreRoll.MIN_SECONDS, PreRoll.MAX_SECONDS))
        recordUndo(_state.value.project, key = "preRoll")
        _state.update { state -> state.copy(project = state.project?.copy(preRoll = value)) }
        viewModelScope.launch(saveDispatcher) { repository.setPreRoll(projectId, value) }
    }

    /**
     * Converts an MP3 or Ogg file into a new track (mono, 16 bit, 48 kHz) at project frame 0. It
     * has no latency, click or bleed to correct; volume, effects and envelope work as for takes.
     */
    fun importTrack(source: ImportSource) {
        val state = _state.value
        if (state.mode != TransportMode.Idle || starting || stopping || state.exporting || state.importing ||
            state.tunerOpen || state.tunerBusy) return
        _state.update { it.copy(importing = true, errorMessage = null) }
        viewModelScope.launch {
            try {
                saveEdits()
                val project = withContext(Dispatchers.Default) {
                    val file = repository.newTrackFile(projectId, System.currentTimeMillis())
                    try {
                        val frames = source.decodeTo(file, NativeAudio.SAMPLE_RATE)
                        val current = checkNotNull(repository.load(projectId))
                        val name = source.displayName
                            ?: getString(Res.string.track_default_name, current.nextTrackNumber)
                        val track = Track(
                            id = file.nameWithoutExtension.toLong(),
                            name = name,
                            fileName = file.name,
                            offsetFrames = 0,
                            lengthFrames = frames,
                            channels = com.martensening.my_audio.audio.PcmWavInfo.read(file).channels,
                            createdAtMillis = System.currentTimeMillis(),
                            effects = TrackEffects.IMPORTED
                        )
                        Log.i(TAG, "Imported ${track.name}: $frames frames")
                        checkNotNull(repository.addTrack(projectId, track))
                    } catch (error: Throwable) {
                        file.delete()
                        throw error
                    }
                }
                recordUndo(_state.value.project)
                _state.update { it.copy(project = withLocalSettings(project)) }
                loadWaveforms(project)
                renderSoon()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Track import failed", error)
                _state.update { it.copy(errorMessage = Res.string.import_track_failed) }
            } finally {
                _state.update { it.copy(importing = false) }
            }
        }
    }

    /** Keeps settings that may still be on their way to disk when a project comes back from storage. */
    private fun withLocalSettings(project: Project): Project {
        val local = _state.value.project ?: return project
        return project.copy(notes = local.notes, notesTextSize = local.notesTextSize,
            notesScroll = local.notesScroll, preRoll = local.preRoll)
    }

    /** Save only the shared text; never replace tracks or rebuild/stop a running mix. */
    suspend fun saveNotes(notes: String): Boolean = try {
        saveEdits()
        val before = _state.value.project
        checkNotNull(withContext(saveDispatcher) { repository.setNotes(projectId, notes) })
        if (before?.notes != notes) recordUndo(before)
        _state.update { state -> state.copy(project = state.project?.copy(notes = notes)) }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.e(TAG, "Notes save failed", error)
        false
    }

    /** Starts the first take of a project created from the home screen, exactly once. */
    fun startAutoRecord() {
        if (autoRecordHandled) return
        autoRecordHandled = true
        toggleRecording()
    }

    fun togglePlayback() {
        when (_state.value.mode) {
            TransportMode.Playing -> viewModelScope.launch { stopTransport() }
            TransportMode.Idle -> startTransport(recording = false) {
                val project = _state.value.project ?: return@startTransport
                if (project.audibleTracks.isEmpty()) return@startTransport
                val start = playbackStart(project)
                // Heard at once; the complete mix follows in the background.
                AudioEngine.stream(project, repository, start, again = true)
                AudioEngine.applyMetronome(project.metronome, recording = false)
                playbackEnd = project.audibleTracks.maxOf { it.endFrames }
                transportRoute = platform.route()
                if (AudioEngine.startPlayback(transportRoute!!, start)) {
                    // The notes follow project time: they start at the line belonging to the start.
                    _state.update { it.copy(mode = TransportMode.Playing, positionFrames = start, errorMessage = null,
                        runId = it.runId + 1, motionStartMillis = uptimeMillis() - framesToMillis(start)) }
                    logStart("Play from $start", null)
                    startMonitor()
                    renderSoon()
                } else {
                    _state.update { it.copy(errorMessage = Res.string.project_error_audio) }
                }
            }
            else -> Unit
        }
    }

    fun toggleRecording() {
        // A tap during the pre-roll cancels it; nothing has been recorded yet.
        if (_state.value.preRollMillis != null) {
            stopRequested = true
            return
        }
        when (_state.value.mode) {
            TransportMode.Recording -> viewModelScope.launch { stopTransport() }
            TransportMode.Idle, TransportMode.Loading -> startTake()
            TransportMode.Playing -> Unit
        }
    }

    private fun startTake() {
        if (stopping) {
            val state = _state.value
            if (state.mode == TransportMode.Idle && !queuedRecord &&
                !state.tunerOpen && !state.tunerBusy && !state.importing && !state.exporting) {
                queuedRecord = true
                _state.update { it.copy(preparingTransport = true) }
            }
            return
        }
        startTransport(recording = true) {
            // A take started right after creation may arrive before the initial load finished.
            saveEdits()
            val project = awaitProject() ?: return@startTransport
            var route = platform.route()
            recordingTrackName = project.nextTake.name ?: getString(Res.string.track_default_name, project.nextTrackNumber)
            transportRoute = route
            // The complete mix: a gap in a stream would shift the take. Leaving the project gives up.
            if (!AudioEngine.prepare(project, repository)) return@startTransport
            val file = withContext(Dispatchers.IO) { repository.newTrackFile(project.id, System.currentTimeMillis()) }
            AudioEngine.applyMetronome(project.metronome, recording = true)
            // With the metronome, one bar is counted in; its clicks double as removal templates.
            val countIn = if (project.metronome.enabled) project.metronome.countInFrames(NativeAudio.SAMPLE_RATE) else 0L
            // A take starts at the start marker; the existing tracks play from there.
            val takeStart = _state.value.startMarkerFrames.coerceAtLeast(0)
            // The silent pre-roll runs once everything is prepared, so the take starts right at zero.
            // A new run: the notes go to the top already for the pre-roll, to read the first line.
            _state.update { it.copy(runId = it.runId + 1, motionStartMillis = null) }
            val preRoll = _state.value.project?.preRoll ?: project.preRoll
            if (preRoll.enabled && !countDown(preRoll.seconds)) {
                file.delete()
                return@startTransport
            }
            // Devices may change during the pre-roll; the take uses what is connected now.
            val current = platform.route()
            if (!route.samePorts(current)) {
                route = current
                transportRoute = current
                if (!platform.startRouting(current)) {
                    file.delete()
                    _state.update { it.copy(errorMessage = Res.string.project_error_audio) }
                    return@startTransport
                }
            }
            // A missing calibration never prevents a take: it is stored without latency compensation and
            // marked, while the banner and a warning say so.
            val latency = platform.latencyFrames(route)
            recordingLatencyFrames = latency ?: 0L
            recordingCalibrated = latency != null
            // An unmuted record track monitors the microphone through its chain; the take itself stays dry.
            val take = project.nextTake
            AudioEngine.setMonitor(take.effects.chain.takeUnless { take.muted }, take.volume, take.pan)
            // A calibrated take must open on the path its latency was measured on.
            val streamPath = if (latency != null) platform.streamPath(route) else 0
            if (AudioEngine.startRecording(file, ProjectRepository.referenceFileFor(file), takeStart, countIn, route, streamPath)) {
                recordingFile = file
                recordingMetronome = project.metronome.takeIf { it.enabled }
                recordingCountIn = countIn
                recordingStart = takeStart
                livePeaks.clear()
                logStart("Record from $takeStart, count-in $countIn, latency ${latency ?: "none"}, " +
                    "monitoring ${if (take.muted) "off" else "on"}", route)
                _state.update {
                    it.copy(
                        mode = TransportMode.Recording,
                        preRollMillis = null,
                        // The notes follow project time from the take's start on, after the count-in.
                        motionStartMillis = uptimeMillis() + framesToMillis(countIn) - framesToMillis(takeStart),
                        positionFrames = takeStart - countIn,
                        takeStartFrames = takeStart,
                        countInFrames = countIn,
                        recordingPeaks = emptyList(),
                        latencyFrames = latency,
                        errorMessage = if (latency == null) Res.string.audio_recording_uncalibrated else null
                    )
                }
                startMonitor()
            } else {
                AudioEngine.setMonitor(null)
                file.delete()
                ProjectRepository.referenceFileFor(file).delete()
                val busy = NativeAudio.lastStartError() == NativeAudio.START_PATH_DIFFERS
                _state.update { it.copy(errorMessage = if (busy) Res.string.audio_device_busy else Res.string.project_error_audio) }
            }
        }
    }

    fun setMuted(track: Track, muted: Boolean) = editTrack(track.id) { it.copy(muted = muted) }

    /** Several tracks can be soloed; mute flags stay as they are. */
    fun setSolo(track: Track, solo: Boolean) = editTrack(track.id) { it.copy(solo = solo) }

    /**
     * Changes the settings of one track; they are rendered into the mix, never written to the take itself. Like
     * [setMasterChain] and [setMasterVolume] it applies at once, also while playing.
     */
    fun editTrack(id: Long, change: (Track) -> Track) = edit { project ->
        project.copy(tracks = project.tracks.map { if (it.id == id) change(it) else it })
    }

    fun setMasterChain(chain: List<EffectSlot>) = edit { it.copy(masterChain = chain.take(EffectSlot.MAX_PER_CHAIN)) }

    /** The playback level after the master chain. */
    fun setMasterVolume(volume: Float) = edit { it.copy(masterVolume = volume.coerceIn(0f, Project.MAX_VOLUME)) }

    /**
     * Shows [change] at once, remembers it for undo and stores and renders it in the background. Consecutive changes
     * of one control form one undo step.
     */
    private fun edit(change: (Project) -> Project) {
        val before = _state.value.takeIf { it.adjustable }?.project ?: return
        val after = change(before)
        if (after == before) return
        recordUndo(before, settingsEditKey(before, after))
        show(after)
    }

    /** Shows [project] with changed settings; [whole] when tracks may have come back or gone. */
    private fun show(project: Project, whole: Boolean = false) {
        _state.update { it.copy(project = project, historyRevision = it.historyRevision + if (whole) 1 else 0) }
        AudioEngine.setMasterVolume(project.masterVolume)
        unsaved = true
        unsavedWhole = unsavedWhole || whole
        // Work on the previous mix is outdated.
        AudioEngine.announce(project)
        renderSoon()
    }

    /**
     * Stores and renders the shown project until nothing newer is left. While playing, the running playback crossfades
     * to a stream with the new settings at once and to the complete mix later; while stopped, rendering waits until
     * the user pauses.
     */
    private fun renderSoon() {
        renderWanted = true
        if (applying?.isActive == true) return
        applying = viewModelScope.launch {
            try {
                do {
                    renderWanted = false
                    saveEdits()
                    // The complete mix is only worth its effort once the user pauses.
                    var shown: Project?
                    do {
                        shown = _state.value.project
                        if (_state.value.mode == TransportMode.Playing && !_state.value.previewingEnvelope && shown != null) {
                            AudioEngine.stream(shown, repository, 0, again = false)
                        }
                        var waited = 0L
                        while (waited < EDIT_PAUSE_MILLIS && _state.value.project === shown && !starting) {
                            delay(EDIT_POLL_MILLIS)
                            waited += EDIT_POLL_MILLIS
                        }
                        saveEdits()
                    } while (_state.value.project !== shown)
                    val state = _state.value
                    if (state.takeBusy || state.previewingEnvelope || state.mode == TransportMode.Recording) break
                    shown?.let { AudioEngine.prepare(it, repository) }
                } while (unsaved || renderWanted)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Settings update failed", error)
                _state.update { it.copy(errorMessage = Res.string.project_error_audio) }
            }
        }
    }

    /** Stores edited settings; everything that reads the project from storage calls this first. */
    private suspend fun saveEdits() {
        val project = _state.value.project
        if (!unsaved || project == null) return
        val whole = unsavedWhole
        unsaved = false
        unsavedWhole = false
        withContext(NonCancellable + saveDispatcher) { storeEdits(project, whole) }
    }

    /** [saveEdits] for teardown paths that cannot suspend. */
    private fun saveEditsNow() {
        val project = _state.value.project
        if (!unsaved || project == null) return
        storeEdits(project, unsavedWhole)
        unsaved = false
        unsavedWhole = false
    }

    private fun storeEdits(project: Project, whole: Boolean) {
        if (whole) repository.restore(project) else repository.saveSettings(project)
    }

    fun deleteTrack(track: Track) = changeProject { repository.deleteTrack(projectId, track.id) }

    /** Saves the edited [track] and adds a copy with its own audio right below it, as one undoable step. */
    fun duplicateTrack(track: Track) {
        viewModelScope.launch {
            val name = getString(Res.string.track_copy_name, track.name)
            changeProject { repository.duplicateTrack(projectId, track, name) }
        }
    }

    /** Deletes only the audio of the last take; its settings stay as the empty record track for a retake. */
    fun deleteRecording(track: Track) = changeProject { repository.deleteRecording(projectId, track.id) }

    /** Removes the prepared empty track and its settings, preserving all recordings. */
    fun deleteRecordTrack() = changeProject { repository.deleteRecordTrack(projectId) }

    /** An empty record track after the last take, to prepare the next instrument. */
    fun addEmptyTrack() = changeProject { repository.addEmptyTrack(projectId) }

    /** Mute (which also decides whether its input is monitored) and solo of the empty record track. */
    fun setRecordTrackMuted(muted: Boolean) = editRecordTrack { it.copy(muted = muted) }

    fun setRecordTrackSolo(solo: Boolean) = editRecordTrack { it.copy(solo = solo) }

    /** Like [editTrack], for the empty record track. */
    fun editRecordTrack(change: (RecordTrack) -> RecordTrack) = edit { project ->
        if (project.recordTrack == null && project.tracks.isNotEmpty()) project
        else project.copy(recordTrack = change(project.nextTake))
    }

    /**
     * A tap on the timeline: while playing, playback continues there; while stopped, it sets the start marker
     * where Play and Record begin. Takes are never moved by tapping.
     */
    fun seekTo(frame: Long) {
        when (_state.value.mode) {
            TransportMode.Playing -> AudioEngine.seekPlayback(frame)
            TransportMode.Idle -> {
                if (starting || stopping) return
                val marker = frame.coerceAtLeast(0)
                _state.update { it.copy(startMarkerFrames = marker, positionFrames = marker) }
            }
            else -> Unit
        }
    }

    /** Where Play starts: the marker, or the beginning once the marker lies after the end. */
    private fun playbackStart(project: Project): Long =
        _state.value.startMarkerFrames.takeIf { it < project.lengthFrames }?.coerceAtLeast(0) ?: 0

    fun undo() = travel(history::undo)

    fun redo() = travel(history::redo)

    /** Shows the state [step] returns, also while playing; the notes' text size is a view setting and stays as it is. */
    private fun travel(step: (Project) -> Project?) {
        val state = _state.value
        val current = state.takeIf { it.adjustable }?.project ?: return
        val target = step(current)?.copy(notesTextSize = current.notesTextSize) ?: return
        publishHistory()
        show(target, whole = true)
        viewModelScope.launch { loadWaveforms(target) }
        if (state.mode == TransportMode.Playing) {
            AudioEngine.applyMetronome(target.metronome, recording = false)
            // Nothing is left to hear, for example after undoing the only take.
            if (target.audibleTracks.isEmpty()) viewModelScope.launch { stopTransport() }
        }
    }

    /** Remembers [before], the state a change leaves; see [ProjectHistory.record]. */
    private fun recordUndo(before: Project?, key: String? = null) {
        before ?: return
        history.record(before, key)
        publishHistory()
    }

    private fun publishHistory() = _state.update { it.copy(canUndo = history.canUndo, canRedo = history.canRedo) }

    /**
     * Exports and requests the share sheet: the mix exactly as Play outputs it (Ogg/Opus or MP3), the
     * cleaned stems (ZIP of WAVs), a project backup (ZIP) or a SoundCraft session (ZIP).
     */
    fun share(kind: ProjectArchive.Kind) {
        val project = _state.value.project ?: return
        val mix = kind == ProjectArchive.Kind.Mix || kind == ProjectArchive.Kind.Mp3
        val content = if (mix) project.audibleTracks else project.tracks
        if (_state.value.mode != TransportMode.Idle || _state.value.exporting || _state.value.importing ||
            (kind != ProjectArchive.Kind.Backup && content.isEmpty())) return
        _state.update { it.copy(exporting = true, errorMessage = null) }
        viewModelScope.launch {
            saveEdits()
            val file = withContext(Dispatchers.IO) {
                // Only the latest export is kept; the share target copies what it needs.
                val dir = File(platform.cacheDir, EXPORT_DIR).apply {
                    deleteRecursively()
                    mkdirs()
                }
                File(dir, ProjectArchive.fileName(project.name, kind))
            }
            val exported = runCatching {
                when (kind) {
                    ProjectArchive.Kind.Mix -> AudioEngine.exportPlayback(project, repository, file, platform::encodeMix)
                    ProjectArchive.Kind.Mp3 -> AudioEngine.exportPlayback(project, repository, file, AudioEngine::encodeMp3)
                    ProjectArchive.Kind.Stems -> exportStems(project, file)
                    ProjectArchive.Kind.Backup -> withContext(Dispatchers.IO) { repository.exportBackup(project.id, file) }
                    ProjectArchive.Kind.SoundCraft -> SoundCraftExport.export(project, repository, file)
                }
            }.onFailure { Log.e(TAG, "Export failed", it) }.getOrDefault(false)
            _state.update {
                it.copy(exporting = false, errorMessage = if (exported) null else Res.string.project_error_export)
            }
            if (exported) _shareRequests.send(ShareRequest(file, kind.mimeType))
        }
    }

    private suspend fun exportStems(project: Project, target: File): Boolean {
        val dir = File(target.parentFile, STEMS_DIR).apply { mkdirs() }
        val names = ProjectArchive.stemNames(project.tracks)
        val files = names.map { File(dir, it) }
        if (!AudioEngine.exportStems(project, repository, files)) return false
        withContext(Dispatchers.IO) {
            ProjectArchive.writeZip(target, names.zip(files))
            dir.deleteRecursively()
        }
        return true
    }

    /** Applies immediately, also while playing or recording; [saveMetronome] stores it with the project. */
    fun setMetronome(metronome: Metronome) {
        val project = _state.value.project ?: return
        if (project.metronome == metronome) return
        recordUndo(project, key = "metronome")
        _state.update { it.copy(project = project.copy(metronome = metronome)) }
        AudioEngine.applyMetronome(metronome, recording = _state.value.mode == TransportMode.Recording)
    }

    fun saveMetronome() {
        val metronome = _state.value.project?.metronome ?: return
        viewModelScope.launch(Dispatchers.IO) { repository.setMetronome(projectId, metronome) }
    }

    /** Stops playback or saves a running take from the UI, notification or audio-focus callback. */
    fun stopTransportAsync(reason: StopReason = StopReason.Requested) {
        stopRequested = true
        queuedRecord = false
        if (_state.value.mode == TransportMode.Playing || _state.value.mode == TransportMode.Recording) {
            viewModelScope.launch { stopTransport(reason) }
        }
    }

    /** Another app took over audio for good (its playback, a call): stops and says why. */
    fun stopForAudioFocus() {
        if (_state.value.mode == TransportMode.Idle) return
        stopTransportAsync(StopReason.AudioFocus)
    }

    /** A shown message was tapped away or timed out; the same message can then show again. */
    fun dismissError(message: StringResource) {
        _state.update { if (it.errorMessage == message) it.copy(errorMessage = null) else it }
    }

    private fun logStart(event: String, route: TransportRoute?) {
        transportStartedMillis = elapsedRealtimeMillis()
        val routeText = route?.let { ", route $it" } ?: ""
        TransportLog.write("$event$routeText: ${NativeAudio.transportReport()}")
    }

    private fun logStop(mode: TransportMode, reason: StopReason, report: String) {
        val seconds = (elapsedRealtimeMillis() - transportStartedMillis) / 1000.0
        val what = if (mode == TransportMode.Recording) "Record" else "Play"
        TransportLog.write("$what stop (${reason.log}) after ${"%.1f".format(java.util.Locale.ROOT, seconds)} s: $report")
    }

    /**
     * Emergency teardown (the system ends the service, the window closes) still finalises the WAV and registers the
     * take; [reason] says why in the log and, if unrequested, on screen.
     */
    fun stopNow(reason: StopReason = StopReason.Requested) {
        stopRequested = true
        queuedRecord = false
        monitor?.cancel()
        val mode = _state.value.mode
        val report = NativeAudio.transportReport()
        val frames = AudioEngine.stopNow()
        if (mode == TransportMode.Playing || mode == TransportMode.Recording) {
            logStop(mode, reason, report)
            reason.message?.let { message -> _state.update { it.copy(errorMessage = message) } }
        }
        NativeAudio.setMonitorChain(FloatArray(0), 1f, 0f, false)
        platform.stopRouting()
        saveEditsNow()
        val before = _state.value.project
        val project = recordingFile?.let { finishTake(it, frames) }
        recordingFile = null
        if (project != null) recordUndo(before)
        _state.update { it.copy(project = project ?: it.project, mode = TransportMode.Idle, previewingEnvelope = false,
            positionFrames = it.startMarkerFrames) }
    }

    fun close() {
        queuedRecord = false
        closeTuner()
        saveEditsNow()
        viewModelScope.cancel()
        clearHistory()
        deleteUnusedFiles()
    }

    /**
     * Stops the transport and runs [onLeft]. With [closing] (back to the projects) the project is closed: its undo
     * history ends, and the audio of deleted takes, kept for undo until now, is removed.
     */
    fun leave(onLeft: () -> Unit, closing: Boolean = true) {
        closeTuner()
        stopRequested = true
        queuedRecord = false
        viewModelScope.launch {
            tunerJob?.join()
            // A take that still waits for its mix gives up.
            if (starting) AudioEngine.abandon()
            while (starting || stopping) delay(20)
            stopTransport()
            saveEdits()
            if (closing) {
                clearHistory()
                withContext(saveDispatcher) { deleteUnusedFiles() }
                AudioEngine.abandon()
                NativeAudio.releaseRenderedTracks()
                _state.update { it.copy(startMarkerFrames = 0, positionFrames = 0) }
            }
            onLeft()
        }
    }

    private fun clearHistory() {
        history.clear()
        publishHistory()
    }

    /** Takes deleted while the project was open were kept for undo; once it is closed they go. */
    private fun deleteUnusedFiles() {
        runCatching { repository.deleteOrphanedFiles(projectId) }.onFailure { Log.e(TAG, "Cleanup failed", it) }
    }

    /** Auditions only this track with the unsaved curve; project settings and files stay intact. */
    fun previewEnvelope(track: Track, points: List<VolumePoint>, frame: Long) {
        if (_state.value.mode != TransportMode.Idle || _state.value.exporting) return
        startTransport(recording = false) {
            // A mix still being rendered must not replace the preview.
            _state.update { it.copy(previewingEnvelope = true) }
            saveEdits()
            applying?.join()
            val project = _state.value.project ?: return@startTransport
            playbackEnd = track.endFrames
            val solo = track.copy(muted = false, volumeEnvelope = VolumeEnvelope.sanitize(points, track.endFrames))
            val from = frame.coerceIn(0, (track.endFrames - 1).coerceAtLeast(0))
            AudioEngine.stream(project.copy(tracks = listOf(solo), recordTrack = null), repository, from, again = true)
            AudioEngine.applyMetronome(project.metronome.copy(enabled = false), recording = false)
            transportRoute = platform.route()
            if (AudioEngine.startPlayback(transportRoute!!, from)) {
                _state.update { it.copy(mode = TransportMode.Playing, positionFrames = frame, errorMessage = null) }
                startMonitor()
            } else _state.update { it.copy(errorMessage = Res.string.project_error_audio) }
        }
    }

    /** Close/save can arrive during render or audition; finish that first, then restore the mix. */
    fun finishPreview(track: Track, points: List<VolumePoint>?, onDone: () -> Unit) {
        if (finishingPreview) return
        finishingPreview = true
        stopRequested = true
        queuedRecord = false
        viewModelScope.launch {
            while (starting || stopping) delay(20)
            stopTransport()
            _state.update { it.copy(mode = TransportMode.Loading) }
            try {
                if (points != null) {
                    saveEdits()
                    val before = _state.value.project
                    val project = withContext(saveDispatcher) {
                        repository.updateTrack(projectId, track.copy(volumeEnvelope = VolumeEnvelope.sanitize(points, track.endFrames)))
                    }
                    if (project != null && project != before) recordUndo(before)
                    if (project != null) _state.update { it.copy(project = project) }
                }
                _state.value.project?.let(AudioEngine::announce)
                renderSoon()
                onDone()
            } catch (error: Exception) {
                Log.e(TAG, "Cannot finish envelope editor", error)
                _state.update { it.copy(errorMessage = Res.string.project_error_audio) }
            } finally {
                finishingPreview = false
                _state.update { it.copy(mode = TransportMode.Idle) }
            }
        }
    }

    /** Counts [seconds] down in the UI; false if Stop, Record or leaving cancelled it. */
    private suspend fun countDown(seconds: Int): Boolean {
        val end = elapsedRealtimeMillis() + seconds * 1000L
        while (!stopRequested) {
            val remaining = end - elapsedRealtimeMillis()
            if (remaining <= 0) break
            _state.update { it.copy(preRollMillis = remaining) }
            delay(minOf(remaining, PRE_ROLL_TICK_MILLIS))
        }
        return !stopRequested
    }

    private fun startTransport(recording: Boolean, start: suspend () -> Unit) {
        if (_state.value.tunerOpen || _state.value.tunerBusy || _state.value.importing) return
        if (starting || stopping || _state.value.exporting) return
        starting = true
        _state.update { it.copy(preparingTransport = true, takeBusy = recording) }
        stopRequested = false
        viewModelScope.launch {
            try {
                // Start while the Activity is visible, before rendering or opening the microphone.
                if (!platform.beginTransport(this@ProjectSession, recording)) {
                    _state.update { it.copy(errorMessage = Res.string.project_error_background) }
                    return@launch
                }
                // Playback alone never opens a hands-free microphone link.
                val route = platform.route().let { if (recording) it else it.withoutInput() }
                if (!platform.startRouting(route)) {
                    _state.update { it.copy(errorMessage = Res.string.project_error_audio) }
                    return@launch
                }
                if (!stopRequested) start()
                if (stopRequested) stopTransport()
            } catch (error: Exception) {
                Log.e(TAG, "Transport start failed", error)
                if (AudioEngine.isActive) stopTransport()
                _state.update { it.copy(errorMessage = Res.string.project_error_audio) }
            } finally {
                starting = false
                _state.update { it.copy(preparingTransport = false, takeBusy = false, preRollMillis = null) }
                if (_state.value.mode != TransportMode.Playing && _state.value.mode != TransportMode.Recording) {
                    _state.update { it.copy(previewingEnvelope = false) }
                    platform.stopRouting()
                    platform.endTransport()
                }
            }
        }
    }

    private suspend fun awaitProject(): Project? {
        repeat(50) {
            _state.value.project?.let { return it }
            delay(20)
        }
        return _state.value.project
    }

    private fun startMonitor() {
        monitor?.cancel()
        monitor = viewModelScope.launch {
            while (isActive) {
                // Give the native callback the first block after start/seek. Every playhead uses
                // these actual engine positions, never a competing UI timer or optimistic value.
                delay(MONITOR_INTERVAL_MILLIS)
                val route = transportRoute
                val ports = NativeAudio.currentDeviceIds()
                val recording = _state.value.mode == TransportMode.Recording
                if (recording && NativeAudio.transportXruns() > 0) {
                    viewModelScope.launch { stopTransport(StopReason.Dropouts) }
                    break
                }
                val current = platform.route()
                // Playback only depends on its output; a take also on the calibrated microphone.
                val devicesChanged = route != null && (
                    (if (recording) !route.samePorts(current) else !route.sameOutput(current)) ||
                        (route.hasOutput && route.outputId != ports[0]) ||
                        (recording && (!route.hasInput || route.inputId != ports[1])))
                if (devicesChanged) {
                    _state.update { it.copy(latencyFrames = null) }
                    viewModelScope.launch { stopTransport(StopReason.DevicesChanged) }
                    break
                }
                if (!AudioEngine.isActive) {
                    // Playback reached the end or a stream error ended the transport. Stop in a separate
                    // coroutine, because stopTransport() cancels this monitor.
                    val ended = !recording && AudioEngine.positionFrames >= playbackEnd
                    val reason = when {
                        ended -> StopReason.End
                        stopRequested -> StopReason.Requested
                        else -> StopReason.StreamLost
                    }
                    viewModelScope.launch { stopTransport(reason) }
                    break
                }
                val level = if (recording) AudioEngine.takeInputPeak() else 0f
                val position = AudioEngine.positionFrames
                // The live waveform starts at the take's start, after the count-in.
                val peaks = if (recording && position >= _state.value.takeStartFrames && livePeaks.add(level)) {
                    livePeaks.values
                } else null
                _state.update {
                    it.copy(positionFrames = position, inputLevel = level, recordingPeaks = peaks ?: it.recordingPeaks)
                }
            }
        }
    }

    /**
     * Auditioning the effects of [trackId] uses the track itself as its chain receives it: from the
     * position when the dialog opened, else from the track's start.
     */
    fun trackAuditionSource(trackId: Long): AuditionSource {
        val position = _state.value.positionFrames
        return object : AuditionSource {
            override suspend fun prepare(): AuditionSourceKind? {
                val project = _state.value.project ?: return null
                val track = project.tracks.firstOrNull { it.id == trackId } ?: return null
                val (start, frames) = auditionRange(project, track.offsetFrames.coerceAtLeast(0), track.endFrames, position)
                if (frames <= 0) return null
                return if (AudioEngine.previewTrack(project, track, repository, start, frames)) AuditionSourceKind.Track else null
            }

            override fun onStart() = stopPlaybackForAudition()
        }
    }

    /** The empty record track has no sound of its own yet: its effects are auditioned with the bundled sample. */
    fun recordTrackAuditionSource(): AuditionSource = object : AuditionSource {
        override suspend fun prepare(): AuditionSourceKind? = null
        override fun onStart() = stopPlaybackForAudition()
    }

    /** Auditioning the master chain uses the sum of the audible tracks before it, chosen like [trackAuditionSource]. */
    fun masterAuditionSource(): AuditionSource {
        val position = _state.value.positionFrames
        return object : AuditionSource {
            override suspend fun prepare(): AuditionSourceKind? {
                val project = _state.value.project ?: return null
                val (start, frames) = auditionRange(project, 0, project.lengthFrames, position)
                if (frames <= 0) return null
                return if (AudioEngine.previewMix(project, repository, start, frames)) AuditionSourceKind.Mix else null
            }

            override fun onStart() = stopPlaybackForAudition()
        }
    }

    /** Start and length of the audition excerpt within [first, end) of the project. */
    private fun auditionRange(project: Project, first: Long, end: Long, position: Long): Pair<Long, Long> {
        val start = if (position >= first && position < end - AUDITION_FRAMES / 2) position else first
        return start to minOf(AUDITION_FRAMES, end - start)
    }

    /** The project playback and an audition would sound on top of each other. */
    private fun stopPlaybackForAudition() {
        if (_state.value.mode == TransportMode.Playing) viewModelScope.launch { stopTransport() }
    }

    private suspend fun stopTransport(reason: StopReason = StopReason.Requested) {
        val mode = _state.value.mode
        if (stopping || (mode != TransportMode.Playing && mode != TransportMode.Recording)) return
        stopping = true
        _state.update { it.copy(finishingTransport = true, takeBusy = mode == TransportMode.Recording) }
        var startNextTake = false
        try {
            monitor?.cancel()
            monitor = null
            // Shown at once, while the take is still being saved.
            reason.message?.let { message -> _state.update { it.copy(errorMessage = message) } }
            // Read while the streams are still open: their path and counters end with them.
            val report = NativeAudio.transportReport()
            val frames = AudioEngine.stop()
            logStop(mode, reason, report)
            if (mode == TransportMode.Recording) AudioEngine.setMonitor(null)
            val file = recordingFile
            recordingFile = null
            val before = _state.value.project
            val project = if (mode == TransportMode.Recording && file != null) {
                withContext(saveDispatcher) { finishTake(file, frames) }
            } else null
            if (project != null) recordUndo(before)
            _state.update { state ->
                state.copy(
                    project = project?.let(::withLocalSettings) ?: state.project,
                    mode = TransportMode.Idle,
                    previewingEnvelope = false,
                    // Stop returns to the start marker, so the same part can be played or recorded again.
                    positionFrames = state.startMarkerFrames,
                    inputLevel = 0f,
                    latencyFrames = loadLatencyFrames(),
                    recordingPeaks = emptyList()
                )
            }
            project?.let {
                loadWaveforms(it)
                renderSoon()
            }
        } finally {
            stopping = false
            startNextTake = queuedRecord
            queuedRecord = false
            platform.stopRouting()
            platform.endTransport()
            _state.update { it.copy(finishingTransport = false, takeBusy = false, preparingTransport = starting) }
        }
        onStopped?.invoke(reason)
        if (startNextTake) startTake()
    }

    /** Turns a finished recording into a track, or discards it when it is too short to be useful. */
    private fun finishTake(file: File, frames: Long): Project? {
        val countIn = recordingCountIn
        val metronome = recordingMetronome
        recordingCountIn = 0
        recordingMetronome = null
        val reference = ProjectRepository.referenceFileFor(file)
        if (frames - countIn < MIN_TAKE_FRAMES) {
            file.delete()
            reference.delete()
            return null
        }
        val project = repository.load(projectId) ?: return null
        val latency = recordingLatencyFrames
        val track = Track(
            id = file.nameWithoutExtension.toLong(),
            name = recordingTrackName ?: "Track " + project.nextTrackNumber,
            fileName = file.name,
            // The file starts with the count-in, then the round-trip latency, then the start marker.
            offsetFrames = recordingStart - latency - countIn,
            latencyFrames = latency,
            lengthFrames = frames,
            createdAtMillis = System.currentTimeMillis(),
            recordedMetronome = metronome,
            countInFrames = countIn,
            // Only written when something was played; a WAV header alone means silence.
            referenceFileName = reference.takeIf { it.length() > WAV_HEADER_BYTES }?.name,
            latencyCalibrated = recordingCalibrated
        )
        Log.i(TAG, "Saved take ${track.name}: $frames frames, offset ${track.offsetFrames}, calibrated $recordingCalibrated")
        // The record track's settings (or the defaults) come with it; it is unmuted.
        return repository.addTake(projectId, track)
    }

    /**
     * Runs [change] to the tracks of the project while idle; the mix follows in the background and the change can be undone. Writes go through the
     * same queue as the background saves, so they land in tap order. False if refused.
     */
    private fun changeProject(change: () -> Project?): Boolean {
        if (_state.value.mode != TransportMode.Idle || starting || stopping || _state.value.exporting) return false
        val before = _state.value.project
        _state.update { it.copy(mode = TransportMode.Loading) }
        viewModelScope.launch {
            try {
                saveEdits()
                val project = withContext(saveDispatcher) { change() } ?: return@launch
                if (project != before) recordUndo(before)
                _state.update { it.copy(project = project) }
                loadWaveforms(project)
                renderSoon()
            } catch (error: Exception) {
                Log.e(TAG, "Project update failed", error)
                _state.update { it.copy(errorMessage = Res.string.project_error_audio) }
            } finally {
                _state.update { it.copy(mode = TransportMode.Idle) }
            }
        }
        return true
    }

    private suspend fun loadWaveforms(project: Project) {
        val known = _state.value.waveforms
        val waveforms = withContext(Dispatchers.IO) {
            project.tracks.associate { track ->
                track.id to (known[track.id] ?: Waveform.peaks(repository.trackFile(project.id, track), WAVEFORM_BINS))
            }
        }
        // Those of deleted tracks stay, so undo shows them at once.
        _state.update { it.copy(waveforms = it.waveforms + waveforms) }
    }

    private fun loadLatencyFrames(): Long? = platform.latencyFrames(platform.route())

    private fun framesToMillis(frames: Long) = frames * 1000 / NativeAudio.SAMPLE_RATE

    companion object {
        private const val TAG = "MyAudioProject"
        private const val MONITOR_INTERVAL_MILLIS = 50L
        private const val PRE_ROLL_TICK_MILLIS = 50L
        /** Pause after the last change before the complete mix is rendered. */
        private const val EDIT_PAUSE_MILLIS = 400L
        private const val EDIT_POLL_MILLIS = 40L
        private const val MIN_TAKE_FRAMES = NativeAudio.SAMPLE_RATE / 2L
        /** Effect audition: excerpt length. */
        private const val AUDITION_FRAMES = NativeAudio.SAMPLE_RATE * 6L
        private const val WAV_HEADER_BYTES = 44L
        private const val EXPORT_DIR = "exports"
        private const val STEMS_DIR = "stems"
        const val WAVEFORM_BINS = 240
    }
}

/** A single prepared project; switching projects only happens after leaving the old transport. */
object ProjectSessions {
    private var current: ProjectSession? = null

    /** The open session, if any; the desktop stops it when the window closes. */
    val active: ProjectSession? get() = current

    fun get(platform: ProjectPlatform, projectId: Long): ProjectSession {
        current?.takeIf { it.projectId == projectId }?.let { return it }
        current?.close()
        return ProjectSession(platform, projectId).also { current = it }
    }
}
