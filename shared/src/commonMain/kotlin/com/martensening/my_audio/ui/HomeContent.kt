package com.martensening.my_audio.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.TextButton
import com.martensening.my_audio.data.Project
import com.martensening.my_audio.data.Setlist
import com.martensening.my_audio.resources.Res
import com.martensening.my_audio.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The start page, shared by Android and desktop: project and setlist cards with rename/delete, newest first, and a
 * "New" action below them that offers a project, a setlist, joining one or an import; the library and settings at the top, the big
 * Record button (quick start: new project and take at once) at the bottom, or in a right-side rail in landscape when
 * [landscapeRail] is enabled (Android). The platform supplies data and actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeContent(
    /** Null until the first load finished. */
    projects: List<Project>?,
    importing: Boolean,
    snackbarHostState: SnackbarHostState,
    onOpenLibrary: () -> Unit,
    onImport: () -> Unit,
    onOpenSettings: () -> Unit,
    onRecord: () -> Unit,
    /** Creates an empty project and opens it without recording. */
    onNewProject: () -> Unit,
    onOpenProject: (Project) -> Unit,
    onRename: (Project, String) -> Unit,
    onDelete: (Project) -> Unit,
    /** Null until the first load finished. */
    setlists: List<Setlist>?,
    /** Creates an empty setlist and opens it. */
    onNewSetlist: () -> Unit,
    onOpenSetlist: (Setlist) -> Unit,
    onRenameSetlist: (Setlist, String) -> Unit,
    onDeleteSetlist: (Setlist) -> Unit,
    /** Null where setlists cannot be joined (Windows). */
    onJoinSetlist: (() -> Unit)? = null,
    /** Moves Record into a right-side rail in landscape (phone); desktop keeps it centred at the bottom. */
    landscapeRail: Boolean = true,
    modifier: Modifier = Modifier
) {
    // Keys "p<id>" for projects and "s<id>" for setlists.
    var renaming by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    var choosingNew by rememberSaveable { mutableStateOf(false) }
    val onNew = { choosingNew = true }
    val rightRail = landscapeRail && LocalWindowInfo.current.containerSize.let { it.width > it.height }
    val safeTop = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.app_name)) },
                actions = {
                    IconButton(onClick = onOpenLibrary) {
                        Icon(
                            painter = painterResource(Res.drawable.ic_graphic_eq),
                            contentDescription = stringResource(Res.string.library_title)
                        )
                    }
                    if (importing) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            painter = painterResource(Res.drawable.ic_settings),
                            contentDescription = stringResource(Res.string.settings_title)
                        )
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            if (!rightRail) Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 32.dp, top = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                RecordButton(recording = false, onClick = onRecord)
            }
        }
    ) { innerPadding ->
        Row(Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding)) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                val loadedProjects = projects
                val loadedSetlists = setlists
                when {
                    loadedProjects == null || loadedSetlists == null -> Unit
                    loadedProjects.isEmpty() && loadedSetlists.isEmpty() -> EmptyState(onNew, Modifier)
                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        val items = (loadedProjects.map { HomeItem.OfProject(it) } + loadedSetlists.map { HomeItem.OfSetlist(it) })
                            .sortedByDescending { it.createdAtMillis }
                        val byId = loadedProjects.associateBy { it.id }
                        items(items, key = { it.key }) { item ->
                            when (item) {
                                is HomeItem.OfProject -> ProjectCard(
                                    project = item.project,
                                    onOpen = { onOpenProject(item.project) },
                                    onRename = { renaming = item.key },
                                    onDelete = { deleting = item.key }
                                )
                                is HomeItem.OfSetlist -> SetlistCard(
                                    setlist = item.setlist,
                                    projects = byId,
                                    onOpen = { onOpenSetlist(item.setlist) },
                                    onRename = { renaming = item.key },
                                    onDelete = { deleting = item.key }
                                )
                            }
                        }
                        item(key = "new") {
                            AddItemButton(stringResource(Res.string.home_new), onNew)
                        }
                    }
                }
            }
            if (rightRail) {
                TransportPanel(vertical = true) {
                    LandscapeTransportRail(
                        topBarHeight = (innerPadding.calculateTopPadding() - safeTop).coerceAtLeast(0.dp)
                    ) {
                        RecordButton(recording = false, onClick = onRecord)
                    }
                }
            }
        }
    }

    if (choosingNew) {
        NewItemDialog(
            onProject = onNewProject,
            onSetlist = onNewSetlist,
            onJoin = onJoinSetlist,
            onImport = onImport.takeUnless { importing },
            onDismiss = { choosingNew = false }
        )
    }
    setlists?.firstOrNull { "s${it.id}" == renaming }?.let { setlist ->
        RenameDialog(
            title = stringResource(Res.string.setlist_rename_title),
            initialName = setlist.name,
            onSave = { onRenameSetlist(setlist, it) },
            onDismiss = { renaming = null }
        )
    }
    setlists?.firstOrNull { "s${it.id}" == deleting }?.let { setlist ->
        ConfirmDeleteDialog(
            title = stringResource(Res.string.setlist_delete_question),
            message = stringResource(Res.string.setlist_delete_info, setlist.name),
            onConfirm = { onDeleteSetlist(setlist) },
            onDismiss = { deleting = null }
        )
    }
    projects?.firstOrNull { "p${it.id}" == renaming }?.let { project ->
        RenameDialog(
            title = stringResource(Res.string.project_rename_title),
            initialName = project.name,
            onSave = { onRename(project, it) },
            onDismiss = { renaming = null }
        )
    }
    projects?.firstOrNull { "p${it.id}" == deleting }?.let { project ->
        ConfirmDeleteDialog(
            title = stringResource(Res.string.project_delete_question),
            message = stringResource(Res.string.project_delete_info, project.name),
            onConfirm = { onDelete(project) },
            onDismiss = { deleting = null }
        )
    }
}

@Composable
private fun EmptyState(onNew: () -> Unit, modifier: Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(Res.string.home_empty_title),
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center
        )
        Text(
            text = stringResource(Res.string.home_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp)
        )
        Box(Modifier.padding(top = 24.dp)) {
            AddItemButton(stringResource(Res.string.home_new), onNew)
        }
    }
}

/** Project card used by the shared home screen. */
@Composable
private fun ProjectCard(project: Project, onOpen: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    Card(
        onClick = onOpen,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 720.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 8.dp, bottom = 8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = project.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = pluralStringResource(
                        Res.plurals.project_summary,
                        project.tracks.size,
                        project.tracks.size,
                        formatDuration(project.lengthFrames, project.sampleRate)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onRename) {
                Icon(
                    painterResource(Res.drawable.ic_edit),
                    contentDescription = stringResource(Res.string.project_rename_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    painterResource(Res.drawable.ic_delete),
                    contentDescription = stringResource(Res.string.project_delete_question),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}


/** One card of the start page: projects and setlists share the list, newest first. */
private sealed interface HomeItem {
    val key: String
    val createdAtMillis: Long

    data class OfProject(val project: Project) : HomeItem {
        override val key get() = "p${project.id}"
        override val createdAtMillis get() = project.createdAtMillis
    }

    data class OfSetlist(val setlist: Setlist) : HomeItem {
        override val key get() = "s${setlist.id}"
        override val createdAtMillis get() = setlist.createdAtMillis
    }
}

/** "New": a project (the recording workflow), a setlist, joining a nearby host's setlist where possible, or importing. */
@Composable
private fun NewItemDialog(onProject: () -> Unit, onSetlist: () -> Unit, onJoin: (() -> Unit)?, onImport: (() -> Unit)?,
                          onDismiss: () -> Unit) {
    @Composable
    fun Choice(icon: org.jetbrains.compose.resources.DrawableResource, title: String, summary: String, onClick: () -> Unit) {
        ListItem(
            headlineContent = { Text(title) },
            supportingContent = { Text(summary) },
            leadingContent = { Icon(painterResource(icon), contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
            modifier = Modifier.fillMaxWidth().clickableRow {
                onDismiss()
                onClick()
            }
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.home_new)) },
        text = {
            Column {
                Choice(Res.drawable.ic_mic, stringResource(Res.string.new_project),
                    stringResource(Res.string.new_project_summary), onProject)
                Choice(Res.drawable.ic_setlist, stringResource(Res.string.new_setlist),
                    stringResource(Res.string.new_setlist_summary), onSetlist)
                if (onJoin != null) {
                    Choice(Res.drawable.ic_group, stringResource(Res.string.join_setlist),
                        stringResource(Res.string.join_setlist_summary), onJoin)
                }
                // Null while an import is running.
                if (onImport != null) {
                    Choice(Res.drawable.ic_import, stringResource(Res.string.new_import),
                        stringResource(Res.string.new_import_summary), onImport)
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) } }
    )
}

private fun Modifier.clickableRow(onClick: () -> Unit) =
    this.then(Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick))

/** Setlist card: its own symbol, the number of songs and their total length. */
@Composable
private fun SetlistCard(setlist: Setlist, projects: Map<Long, Project>, onOpen: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    val songs = setlist.songs.mapNotNull { projects[it.projectId] }
    val seconds = songs.sumOf { it.lengthFrames / it.sampleRate.coerceAtLeast(1) }
    Card(
        onClick = onOpen,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 720.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 8.dp, bottom = 8.dp)
        ) {
            Icon(
                painterResource(Res.drawable.ic_setlist),
                contentDescription = stringResource(Res.string.new_setlist),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(end = 12.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = setlist.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = pluralStringResource(Res.plurals.setlist_summary, songs.size, songs.size,
                        formatDuration(seconds, 1)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onRename) {
                Icon(
                    painterResource(Res.drawable.ic_edit),
                    contentDescription = stringResource(Res.string.setlist_rename_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    painterResource(Res.drawable.ic_delete),
                    contentDescription = stringResource(Res.string.setlist_delete_question),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
