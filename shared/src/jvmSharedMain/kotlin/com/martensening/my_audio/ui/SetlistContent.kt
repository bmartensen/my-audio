package com.martensening.my_audio.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.martensening.my_audio.data.Project
import com.martensening.my_audio.resources.Res
import com.martensening.my_audio.resources.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The setlist view shared by Android and desktop: like a project, but the songs of the setlist in place of the
 * tracks, and the notes of the current song. Only Play: a setlist records nothing.
 */
@Composable
fun SetlistContent(
    session: SetlistSession,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    /** Further top bar actions of the platform (Android: open the setlist for joining). */
    actions: @Composable () -> Unit = {},
    /** The position in the current song's notes, in text lines from the top, while they are shown (for sharing). */
    onNotesLine: (SetlistEntry, Float) -> Unit = { _, _ -> },
    /** Asked before leaving the setlist; calls the given action to leave (Android confirms while others follow). */
    confirmLeave: (leave: () -> Unit) -> Unit = { it() },
    /** Whether removing a song asks first (Android, while participants follow). */
    confirmRemove: Boolean = false,
    /** Whether the notes or the song list are shown (participants follow it). */
    onNotesShown: (Boolean) -> Unit = {}
) {
    val state by session.state.collectAsState()
    val song by session.song.collectAsState()
    val songState by (song?.state ?: remember { MutableStateFlow(ProjectUiState()) }).collectAsState()
    val entry = state.currentEntry
    val project = songState.project?.takeIf { it.id == entry?.song?.projectId }
    val playing = songState.mode == TransportMode.Playing
    val running = state.notesRunning || playing || songState.preparingTransport
    var notesVisible by rememberSaveable(session.setlistId) { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var removing by remember { mutableStateOf<SetlistEntry?>(null) }
    KeepScreenOn(notesVisible || running)
    val notesShown = notesVisible && project != null && entry != null
    LaunchedEffect(notesShown) { onNotesShown(notesShown) }

    LaunchedEffect(session) { session.onEnter() }
    // A song that ends or is stopped closes the notes and shows the list with the song that is next.
    var wasRunning by remember { mutableStateOf(false) }
    LaunchedEffect(running) {
        if (wasRunning && !running) notesVisible = false
        wasRunning = running
    }
    val leave: () -> Unit = {
        if (notesVisible) notesVisible = false else confirmLeave { session.leave(onBack) }
    }
    PlatformBackHandler(onBack = leave)

    val errorMessage = songState.errorMessage
    val errorText = errorMessage?.let { stringResource(it) }
    LaunchedEffect(errorText) {
        if (errorMessage == null || errorText == null) return@LaunchedEffect
        val duration = if (StopReason.isStopMessage(errorMessage)) SnackbarDuration.Indefinite else SnackbarDuration.Short
        snackbarHostState.showSnackbar(errorText, duration = duration)
        song?.dismissError(errorMessage)
    }

    val landscape = LocalWindowInfo.current.containerSize.let { it.width > it.height }
    val safeTop = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()
    val canPlay = project != null && !songState.preparingTransport && !songState.finishingTransport &&
        !(song?.transportBusy ?: true) &&
        (songState.mode == TransportMode.Idle || playing || state.notesRunning)
    val transport = @Composable { vertical: Boolean, topBarHeight: Dp ->
        TransportPanel(vertical) {
            SetlistTransport(
                position = state.current,
                count = state.entries.size,
                timeText = when {
                    project == null -> ""
                    playing -> formatTime(songState.positionFrames, project.sampleRate)
                    else -> formatTime(project.lengthFrames, project.sampleRate)
                },
                playing = playing || state.notesRunning,
                enabled = canPlay,
                vertical = vertical,
                topBarHeight = topBarHeight,
                onPlay = {
                    // On stage the notes matter: Play shows them (and so the position participants follow).
                    if (!playing && !state.notesRunning) notesVisible = true
                    session.togglePlayback()
                }
            )
        }
    }
    Scaffold(
        topBar = {
            BackTopAppBar(title = state.setlist?.name.orEmpty(), onBack = leave) {
                actions()
                NotesButton(enabled = project != null, notesVisible = notesVisible, onNotes = { notesVisible = !notesVisible })
            }
        },
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                Snackbar(data, modifier = Modifier.clickable { data.dismiss() })
            }
        },
        bottomBar = { if (!landscape) transport(false, 0.dp) }
    ) { innerPadding ->
        Row(Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding)) {
            if (notesVisible && project != null && entry != null) {
                // Each song is its own view: the next song starts at the top of its notes, also a project listed twice.
                key(entry.key) {
                    val scroll = rememberScrollState()
                    val lineHeight = notesLineHeightPx(project.notesTextSize)
                    val reportLine by rememberUpdatedState(onNotesLine)
                    LaunchedEffect(scroll, lineHeight) {
                        snapshotFlow { scroll.value / lineHeight }.collect { reportLine(entry, it) }
                    }
                    ProjectNotes(
                        project.notes, project.notesTextSize, onTextSize = { song?.setNotesTextSize(it) },
                        onEdit = null, onClose = { notesVisible = false }, modifier = Modifier.weight(1f),
                        title = project.name,
                        verticalScroll = scroll,
                        scrollSecondsPerLine = project.notesScroll.secondsPerLine.takeIf { project.notesScroll.enabled },
                        scrolling = playing || state.notesRunning,
                        runId = if (state.notesRunning) -state.notesRunId else songState.runId,
                        runActive = playing || state.notesRunning,
                        motionStartMillis = if (state.notesRunning) state.notesMotionStartMillis else songState.motionStartMillis
                    )
                }
            } else {
                SongList(
                    entries = state.entries,
                    current = state.current,
                    selectable = !running,
                    onSelect = session::select,
                    onRemove = { key ->
                        if (confirmRemove) removing = state.entries.firstOrNull { it.key == key } else session.remove(key)
                    },
                    onReorder = session::reorder,
                    onAdd = { adding = true },
                    modifier = Modifier.weight(1f)
                )
            }
            if (landscape) transport(true, (innerPadding.calculateTopPadding() - safeTop).coerceAtLeast(0.dp))
        }
    }

    removing?.let { entry ->
        ConfirmDeleteDialog(
            title = stringResource(Res.string.setlist_remove_question),
            message = stringResource(Res.string.setlist_remove_info,
                entry.project?.name ?: stringResource(Res.string.setlist_missing_project)),
            onConfirm = { session.remove(entry.key) },
            onDismiss = { removing = null },
            confirmLabel = Res.string.setlist_remove_confirm
        )
    }
    if (adding) {
        AddProjectDialog(
            projects = state.projects,
            onAdd = { session.add(it.id) },
            onDismiss = { adding = false }
        )
    }
}

@Composable
private fun SongList(
    entries: List<SetlistEntry>,
    current: Int,
    selectable: Boolean,
    onSelect: (Int) -> Unit,
    onRemove: (Int) -> Unit,
    onReorder: (List<Int>) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier
) {
    // The order while dragging; it follows the setlist otherwise.
    val order = remember(entries) { entries.toMutableStateList() }
    var dragging by remember { mutableStateOf<Int?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val heights = remember { mutableStateMapOf<Int, Int>() }
    val currentKey = entries.getOrNull(current)?.key
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (order.isEmpty()) {
            Text(
                stringResource(Res.string.setlist_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 16.dp)
            )
        }
        for (entry in order) key(entry.key) {
            val isDragged = dragging == entry.key
            Box(
                modifier = Modifier
                    .onSizeChanged { heights[entry.key] = it.height }
                    .zIndex(if (isDragged) 1f else 0f)
                    .graphicsLayer {
                        translationY = if (isDragged) dragOffset else 0f
                        shadowElevation = if (isDragged) 8f else 0f
                    }
            ) {
                SongRow(
                    entry = entry,
                    number = order.indexOf(entry) + 1,
                    isCurrent = entry.key == currentKey,
                    onSelect = if (selectable) ({ onSelect(entries.indexOfFirst { it.key == entry.key }) }) else null,
                    onRemove = if (selectable || entry.key != currentKey) ({ onRemove(entry.key) }) else null,
                    handle = Modifier.pointerInput(entry.key) {
                        detectDragGestures(
                            onDragStart = {
                                dragging = entry.key
                                dragOffset = 0f
                            },
                            onDragEnd = {
                                dragging = null
                                dragOffset = 0f
                                onReorder(order.map { it.key })
                            },
                            onDragCancel = {
                                dragging = null
                                dragOffset = 0f
                                onReorder(order.map { it.key })
                            },
                            onDrag = { change, amount ->
                                change.consume()
                                dragOffset += amount.y
                                // Swap with a neighbour once the row passed half of it, as in effect chains.
                                val index = order.indexOfFirst { it.key == entry.key }
                                val below = order.getOrNull(index + 1)
                                val above = order.getOrNull(index - 1)
                                val spacing = 8.dp.toPx()
                                if (below != null && dragOffset > ((heights[below.key] ?: 0) + spacing) / 2f) {
                                    order.add(index + 1, order.removeAt(index))
                                    dragOffset -= (heights[below.key] ?: 0) + spacing
                                } else if (above != null && -dragOffset > ((heights[above.key] ?: 0) + spacing) / 2f) {
                                    order.add(index - 1, order.removeAt(index))
                                    dragOffset += (heights[above.key] ?: 0) + spacing
                                }
                            }
                        )
                    }
                )
            }
        }
        AddItemButton(stringResource(Res.string.setlist_add_project), onAdd)
    }
}

@Composable
private fun SongRow(
    entry: SetlistEntry,
    number: Int,
    isCurrent: Boolean,
    onSelect: (() -> Unit)?,
    onRemove: (() -> Unit)?,
    handle: Modifier
) {
    val project = entry.project
    PanelCard(
        border = if (isCurrent) BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        containerColor = if (isCurrent) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(end = 4.dp)) {
            Box(modifier = handle.padding(start = 12.dp, end = 8.dp, top = 16.dp, bottom = 16.dp)) {
                Icon(
                    painterResource(Res.drawable.ic_drag_handle),
                    contentDescription = stringResource(Res.string.effect_move),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .then(if (onSelect != null) Modifier.clickable(onClick = onSelect) else Modifier)
                    .padding(vertical = 8.dp)
            ) {
                Text(
                    "$number",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 12.dp)
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        project?.name ?: stringResource(Res.string.setlist_missing_project),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (project != null) {
                        Text(
                            pluralStringResource(Res.plurals.project_summary, project.tracks.size, project.tracks.size,
                                formatDuration(project.lengthFrames, project.sampleRate)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            IconButton(onClick = { onRemove?.invoke() }, enabled = onRemove != null) {
                Icon(
                    painterResource(Res.drawable.ic_close),
                    contentDescription = stringResource(Res.string.setlist_remove_song),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** Song number, time and the large Play button; in landscape a column at the right edge, like a project's transport. */
@Composable
private fun SetlistTransport(
    position: Int,
    count: Int,
    timeText: String,
    playing: Boolean,
    enabled: Boolean,
    vertical: Boolean,
    topBarHeight: Dp,
    onPlay: () -> Unit
) {
    val status = @Composable {
        Text(
            timeText,
            style = (if (vertical) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineMedium)
                .copy(fontFeatureSettings = "tnum")
        )
        Text(
            if (count > 0) "${position + 1} / $count" else "",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    if (vertical) {
        LandscapeTransportRail(
            topBarHeight = topBarHeight,
            above = { Column(horizontalAlignment = Alignment.CenterHorizontally) { status() } }
        ) { PlayControl(playing, enabled, onPlay) }
    } else {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 24.dp)
        ) {
            status()
            Box(Modifier.padding(top = 8.dp)) { PlayControl(playing, enabled, onPlay) }
        }
    }
}

/** Large round Play/Stop in the place where a project has Record. */
@Composable
private fun PlayControl(playing: Boolean, enabled: Boolean, onPlay: () -> Unit) {
    val description = stringResource(if (playing) Res.string.action_stop else Res.string.action_play)
    Surface(
        onClick = onPlay,
        enabled = enabled,
        shape = CircleShape,
        color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primary.copy(alpha = 0.38f),
        contentColor = MaterialTheme.colorScheme.onPrimary,
        modifier = Modifier.size(84.dp).semantics { contentDescription = description }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(painterResource(if (playing) Res.drawable.ic_stop else Res.drawable.ic_play), contentDescription = null,
                modifier = Modifier.size(40.dp))
        }
    }
}

/** "Add project": every project, newest first; a project may be added more than once. */
@Composable
private fun AddProjectDialog(projects: List<Project>, onAdd: (Project) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.setlist_add_project)) },
        text = {
            if (projects.isEmpty()) {
                Text(stringResource(Res.string.home_empty_title))
            } else {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(projects, key = { it.id }) { project ->
                        ListItem(
                            headlineContent = { Text(project.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            supportingContent = {
                                Text(pluralStringResource(Res.plurals.project_summary, project.tracks.size,
                                    project.tracks.size, formatDuration(project.lengthFrames, project.sampleRate)))
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable {
                                onDismiss()
                                onAdd(project)
                            }
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } }
    )
}
