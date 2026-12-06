package com.martensening.my_audio.ui

import com.martensening.my_audio.data.Project
import com.martensening.my_audio.data.Setlist
import com.martensening.my_audio.data.SetlistSong
import com.martensening.my_audio.platform.Log
import com.martensening.my_audio.platform.uptimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One song of the open setlist; [key] stays with the entry while it moves, also for a project listed twice. */
data class SetlistEntry(val key: Int, val song: SetlistSong, val project: Project?)

data class SetlistUiState(
    val setlist: Setlist? = null,
    val entries: List<SetlistEntry> = emptyList(),
    /** Index of the current song in [entries]. */
    val current: Int = 0,
    /** All projects, newest first, for "Add project". */
    val projects: List<Project> = emptyList(),
    /** True while a song without audible tracks runs its notes only. */
    val notesRunning: Boolean = false,
    /** Counts the notes-only runs, like [ProjectUiState.runId]. */
    val notesRunId: Int = 0,
    val notesMotionStartMillis: Long? = null
) {
    val currentEntry: SetlistEntry? get() = entries.getOrNull(current)
}

/**
 * The open setlist: its songs, the current one and its [ProjectSession], which plays the song with its own mix, master
 * volume and metronome. After a song ends, the next one becomes current and its mix is rendered, so one tap starts it.
 * A song without audible tracks runs its notes only; stopping it moves on to the next song.
 */
class SetlistSession(private val platform: ProjectPlatform, val setlistId: Long) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val projects = platform.repository
    private val setlists = projects.setlists
    @OptIn(ExperimentalCoroutinesApi::class)
    private val saveDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var nextKey = 0

    private val _state = MutableStateFlow(SetlistUiState())
    val state: StateFlow<SetlistUiState> = _state.asStateFlow()

    private val _song = MutableStateFlow<ProjectSession?>(null)

    /** The session of the current song; null while the setlist is empty or loading. */
    val song: StateFlow<ProjectSession?> = _song.asStateFlow()

    /** Playing or about to: the current song cannot change meanwhile. */
    val running: Boolean
        get() = _state.value.notesRunning || _song.value?.let { song ->
            song.transportBusy || song.state.value.mode == TransportMode.Playing ||
                song.state.value.mode == TransportMode.Recording || song.state.value.preparingTransport
        } == true

    /** Loads the setlist and its projects again; called whenever the screen is shown (projects may have changed). */
    fun onEnter() {
        scope.launch {
            val (setlist, all) = withContext(Dispatchers.IO) { setlists.load(setlistId) to projects.list() }
            if (setlist == null) {
                _state.update { it.copy(setlist = null, entries = emptyList(), projects = all) }
                return@launch
            }
            val byId = all.associateBy { it.id }
            val old = _state.value.entries
            // Keys survive a reload, so the current song and the notes position stay where they were.
            val entries = setlist.songs.mapIndexed { index, song ->
                val key = old.getOrNull(index)?.takeIf { it.song.projectId == song.projectId }?.key ?: nextKey++
                SetlistEntry(key, song, byId[song.projectId])
            }
            _state.update {
                it.copy(setlist = setlist, entries = entries, projects = all,
                    current = it.current.coerceIn(0, (entries.size - 1).coerceAtLeast(0)))
            }
            openSong()
        }
    }

    /** Makes the song at [index] current; only while stopped. */
    fun select(index: Int) {
        if (running || index !in _state.value.entries.indices) return
        _state.update { it.copy(current = index) }
        openSong()
    }

    fun togglePlayback() {
        val state = _state.value
        if (state.notesRunning) {
            _state.update { it.copy(notesRunning = false) }
            advance()
            return
        }
        val song = _song.value ?: return
        val project = song.state.value.project ?: return
        if (song.state.value.mode == TransportMode.Idle && project.audibleTracks.isEmpty()) {
            if (song.transportBusy) return
            _state.update {
                it.copy(notesRunning = true, notesRunId = it.notesRunId + 1, notesMotionStartMillis = uptimeMillis())
            }
            return
        }
        song.togglePlayback()
    }

    fun rename(name: String) = change { setlists.rename(setlistId, name) }

    fun add(projectId: Long) {
        val project = _state.value.projects.firstOrNull { it.id == projectId } ?: return
        val entry = SetlistEntry(nextKey++, SetlistSong(projectId), project)
        val wasEmpty = _state.value.entries.isEmpty()
        _state.update { it.copy(entries = it.entries + entry) }
        saveSongs()
        if (wasEmpty) openSong()
    }

    /** Removes one entry; the project itself stays. */
    fun remove(key: Int) {
        val state = _state.value
        val index = state.entries.indexOfFirst { it.key == key }
        if (index < 0 || (running && index == state.current)) return
        val currentKey = state.currentEntry?.key
        val entries = state.entries.filterNot { it.key == key }
        val current = entries.indexOfFirst { it.key == currentKey }.takeIf { it >= 0 }
            ?: index.coerceAtMost(entries.size - 1).coerceAtLeast(0)
        _state.update { it.copy(entries = entries, current = current) }
        saveSongs()
        if (currentKey == key) openSong()
    }

    /** The order after dragging; the current song stays current wherever it moved. */
    fun reorder(keys: List<Int>) {
        val state = _state.value
        val byKey = state.entries.associateBy { it.key }
        val entries = keys.mapNotNull(byKey::get)
        if (entries.size != state.entries.size || entries == state.entries) return
        val currentKey = state.currentEntry?.key
        _state.update { it.copy(entries = entries, current = entries.indexOfFirst { e -> e.key == currentKey }.coerceAtLeast(0)) }
        saveSongs()
    }

    /** Stops the song and runs [onLeft]; the song's project is closed like when leaving it. */
    fun leave(onLeft: () -> Unit) {
        _state.update { it.copy(notesRunning = false) }
        val song = _song.value
        detach(song)
        _song.value = null
        if (song == null) onLeft() else song.leave(onLeft)
    }

    fun close() {
        detach(_song.value)
        scope.cancel()
    }

    private fun advance() {
        val state = _state.value
        if (state.current >= state.entries.lastIndex) return
        _state.update { it.copy(current = it.current + 1) }
        openSong()
    }

    /** Opens the current song's project; its mix is rendered right away, so Play starts without delay. */
    private fun openSong() {
        val entry = _state.value.currentEntry
        val previous = _song.value
        if (entry == null || entry.project == null) {
            detach(previous)
            _song.value = null
            return
        }
        val session = ProjectSessions.get(platform, entry.song.projectId)
        if (previous !== session) detach(previous)
        session.setlistId = setlistId
        session.onStopped = { reason -> if (reason == StopReason.End) advance() }
        // A project kept from earlier may have changed or still stand at a start marker; every song starts at its
        // beginning.
        session.onEnter()
        session.seekTo(0)
        _song.value = session
    }

    private fun detach(song: ProjectSession?) {
        song ?: return
        song.setlistId = null
        song.onStopped = null
    }

    private fun saveSongs() {
        val songs = _state.value.entries.map { it.song }
        scope.launch(saveDispatcher) {
            runCatching { setlists.setSongs(setlistId, songs) }.onFailure { Log.e(TAG, "Setlist save failed", it) }
        }
    }

    private fun change(update: () -> Setlist?) {
        scope.launch {
            val setlist = withContext(saveDispatcher) { runCatching(update).getOrNull() } ?: return@launch
            _state.update { it.copy(setlist = setlist) }
        }
    }

    private companion object {
        const val TAG = "MyAudioSetlist"
    }
}

/** The open setlist; like [ProjectSessions], it outlives the screen (rotation, Activity recreation). */
object SetlistSessions {
    private var current: SetlistSession? = null

    fun get(platform: ProjectPlatform, setlistId: Long): SetlistSession {
        current?.takeIf { it.setlistId == setlistId }?.let { return it }
        current?.close()
        return SetlistSession(platform, setlistId).also { current = it }
    }
}
