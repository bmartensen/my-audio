package com.martensening.my_audio.ui

import android.app.Application
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.martensening.my_audio.data.SharedNotes
import com.martensening.my_audio.share.SetlistHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Android host of the shared [SetlistContent], with sharing the notes to nearby phones. */
@Composable
fun SetlistScreen(setlistId: Long, onBack: () -> Unit) {
    val application = LocalContext.current.applicationContext as Application
    val session = remember(setlistId) { SetlistSessions.get(AndroidProjectPlatform(application), setlistId) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val state by session.state.collectAsState()
    val sharedId by SetlistHost.setlistId.collectAsState()
    val participants by SetlistHost.participants.collectAsState()
    var pendingLeave by remember { mutableStateOf<(() -> Unit)?>(null) }
    var notesShown by remember { mutableStateOf(false) }
    if (sharedId == setlistId) SharePublisher(session, notesShown)
    SetlistContent(
        session = session,
        snackbarHostState = snackbarHostState,
        // Leaving the setlist ends sharing and sends participants to Home, so it is confirmed while anyone follows.
        onBack = {
            if (SetlistHost.setlistId.value == setlistId) SetlistHost.stop()
            onBack()
        },
        confirmLeave = { leave -> if (sharedId == setlistId && participants.isNotEmpty()) pendingLeave = leave else leave() },
        confirmRemove = sharedId == setlistId && participants.isNotEmpty(),
        onNotesShown = { notesShown = it },
        actions = {
            HostShareAction(setlistId, state.setlist?.name.orEmpty()) { message ->
                scope.launch { snackbarHostState.showInstead(message) }
            }
        },
        onNotesLine = { entry, line ->
            if (SetlistHost.setlistId.value == setlistId) SetlistHost.publishLine(entry.key, line)
        }
    )
    pendingLeave?.let { leave -> StopSharingDialog(onConfirm = leave, onDismiss = { pendingLeave = null }) }
}

/**
 * Sends the song titles and the current song's notes to the participants whenever they change; participants show
 * the notes while the host does, otherwise the song list.
 */
@Composable
private fun SharePublisher(session: SetlistSession, notesShown: Boolean) {
    val state by session.state.collectAsState()
    val song by session.song.collectAsState()
    val songState by (song?.state ?: remember { MutableStateFlow(ProjectUiState()) }).collectAsState()
    val titles = state.entries.map { it.project?.name.orEmpty() }
    LaunchedEffect(titles, state.current, notesShown) { SetlistHost.publishSongs(titles, state.current, notesShown) }
    val entry = state.currentEntry
    val project = songState.project?.takeIf { it.id == entry?.song?.projectId }
    LaunchedEffect(entry?.key, project?.name, project?.notes, project?.notesTextSize) {
        if (entry != null && project != null) {
            SetlistHost.publishNotes(SharedNotes(entry.key, project.name, project.notes, project.notesTextSize))
        }
    }
}
