package com.martensening.my_audio.ui

import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.martensening.my_audio.R
import com.martensening.my_audio.data.SharedNotes
import com.martensening.my_audio.data.SharedSetlistView
import com.martensening.my_audio.share.FoundHost
import com.martensening.my_audio.share.GuestStatus
import com.martensening.my_audio.share.SetlistGuest
import com.martensening.my_audio.share.ParticipantName
import com.martensening.my_audio.share.SetlistHost
import com.martensening.my_audio.share.nearbyPermissions
import kotlin.math.abs

/** Runs [onGranted] once the permissions for nearby connections are granted, asking for them first if needed. */
@Composable
fun rememberNearbyAccess(onGranted: () -> Unit, onDenied: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val granted by rememberUpdatedState(onGranted)
    val denied by rememberUpdatedState(onDenied)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        if (results.values.all { it }) granted() else denied()
    }
    return remember(context, launcher) {
        {
            val missing = nearbyPermissions().filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) granted() else launcher.launch(missing.toTypedArray())
        }
    }
}

/**
 * Host action in the setlist's top bar: opens the setlist for joining, then shows who joined. The symbol is
 * highlighted while joining is open; a badge counts the connected participants and turns red while someone is lost.
 */
@Composable
fun HostShareAction(setlistId: Long, setlistName: String, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val sharedId by SetlistHost.setlistId.collectAsState()
    val joining by SetlistHost.joining.collectAsState()
    val participants by SetlistHost.participants.collectAsState()
    val active = sharedId == setlistId
    var dialog by rememberSaveable { mutableStateOf(false) }
    val permissionMessage = stringResource(R.string.share_permission)
    val start = rememberNearbyAccess(
        onGranted = {
            SetlistHost.start(context, setlistId, setlistName)
            dialog = true
        },
        onDenied = { onMessage(permissionMessage) }
    )
    val failed by SetlistHost.failed.collectAsState()
    val unavailable = stringResource(R.string.share_unavailable)
    LaunchedEffect(failed, active) {
        if (failed && active) {
            SetlistHost.stop()
            dialog = false
            onMessage(unavailable)
        }
    }
    val connected = participants.values.count { it.connected }
    val lost = participants.values.any { !it.connected }
    IconButton(onClick = { if (active) dialog = true else start() }) {
        BadgedBox(badge = {
            if (active && participants.isNotEmpty()) {
                Badge(
                    containerColor = if (lost) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                    contentColor = if (lost) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onSecondary
                ) { Text(connected.toString()) }
            }
        }) {
            Icon(
                painterResource(R.drawable.ic_group),
                contentDescription = stringResource(R.string.share_open),
                tint = if (active && joining) MaterialTheme.colorScheme.primary else LocalContentColor.current
            )
        }
    }
    var confirmStop by rememberSaveable { mutableStateOf(false) }
    if (dialog && active) {
        HostShareDialog(
            onStop = { if (participants.isEmpty()) SetlistHost.stop() else confirmStop = true },
            onDismiss = { dialog = false }
        )
    }
    if (confirmStop) StopSharingDialog(onConfirm = { SetlistHost.stop() }, onDismiss = { confirmStop = false })
}

@Composable
private fun HostShareDialog(onStop: () -> Unit, onDismiss: () -> Unit) {
    val participants by SetlistHost.participants.collectAsState()
    val joining by SetlistHost.joining.collectAsState()
    val people = participants.values.sortedBy { it.name }
    val connected = people.count { it.connected }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (joining && people.isEmpty()) stringResource(R.string.share_open)
            else pluralStringResource(R.plurals.share_participants, connected, connected))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (people.isEmpty()) {
                    Text(stringResource(R.string.share_nobody), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // Someone who lost the connection stays listed in red until they are back.
                people.forEach {
                    Text(it.name, style = MaterialTheme.typography.bodyLarge,
                        color = if (it.connected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (joining) TextButton(onClick = { SetlistHost.closeJoining(); onDismiss() }) {
                Text(stringResource(R.string.share_everyone_in))
            } else TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_done)) }
        },
        dismissButton = {
            TextButton(onClick = { onDismiss(); onStop() }) {
                Text(stringResource(R.string.share_stop), color = MaterialTheme.colorScheme.error)
            }
        }
    )
}

/** Asks before leaving a setlist that participants follow, since leaving ends sharing for all of them. */
@Composable
fun StopSharingDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.share_stop_question)) },
        text = { Text(stringResource(R.string.share_stop_info)) },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm() }) {
                Text(stringResource(R.string.share_stop_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}

/**
 * "Join setlist": a name and the setlists nearby that are open for joining; once joined, the song titles until the
 * host starts, then the current song's notes at the host's line. [onLeave] returns to Home.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JoinScreen(onLeave: () -> Unit) {
    val context = LocalContext.current
    val status by SetlistGuest.status.collectAsState()
    val hosts by SetlistGuest.hosts.collectAsState()
    val view by SetlistGuest.view.collectAsState()
    val failed by SetlistGuest.failed.collectAsState()
    var name by rememberSaveable { mutableStateOf(ParticipantName.get(context)) }
    var message by remember { mutableStateOf<Int?>(null) }
    val search = rememberNearbyAccess(
        onGranted = { SetlistGuest.search(context) },
        onDenied = { message = R.string.share_permission }
    )
    LaunchedEffect(Unit) { if (SetlistGuest.status.value == GuestStatus.Idle) search() }
    LaunchedEffect(failed) { if (failed) message = R.string.share_unavailable }
    // The host ended the setlist: back to Home, which shows the message.
    LaunchedEffect(view.ended) { if (view.ended) onLeave() }
    val leave = {
        SetlistGuest.leave()
        onLeave()
    }
    val joined = status == GuestStatus.Connected || status == GuestStatus.Reconnecting
    // The participant's own font size (0: the host's); kept while the notes close and open between songs.
    var ownTextSize by rememberSaveable { mutableIntStateOf(0) }
    // Once joined, leaving is confirmed: during a gig a stray tap must not drop the notes.
    var confirmLeave by rememberSaveable { mutableStateOf(false) }
    val requestLeave = { if (joined) confirmLeave = true else leave() }
    BackHandler(onBack = requestLeave)
    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(stringResource(R.string.share_leave_question)) },
            confirmButton = {
                TextButton(onClick = { confirmLeave = false; leave() }) {
                    Text(stringResource(R.string.share_leave), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmLeave = false }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
    KeepScreenOn(joined)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (joined) view.name else stringResource(R.string.join_setlist), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (!joined) IconButton(onClick = leave) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.action_back))
                    }
                },
                actions = { if (joined) TextButton(onClick = requestLeave) { Text(stringResource(R.string.share_leave)) } }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            if (status == GuestStatus.Reconnecting) {
                Text(stringResource(R.string.share_reconnecting), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(8.dp))
            }
            when {
                joined && view.notesShown && view.notes != null ->
                    FollowedNotes(view, ownTextSize, { ownTextSize = it }, Modifier.weight(1f))
                joined -> SongTitles(view, Modifier.weight(1f))
                else -> HostList(
                    name = name,
                    onName = { name = it },
                    hosts = hosts.filter { SetlistGuest.canJoin(it) },
                    connecting = status == GuestStatus.Connecting,
                    message = message?.let { stringResource(it) },
                    onJoin = { if (name.isNotBlank()) SetlistGuest.join(it, name) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun HostList(
    name: String,
    onName: (String) -> Unit,
    hosts: List<FoundHost>,
    connecting: Boolean,
    message: String?,
    onJoin: (FoundHost) -> Unit,
    modifier: Modifier
) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { onName(it.take(40)) },
            label = { Text(stringResource(R.string.share_your_name)) },
            singleLine = true,
            enabled = !connecting,
            modifier = Modifier.fillMaxWidth().widthIn(max = PanelMaxWidth)
        )
        hosts.forEach { host ->
            PanelCard(Modifier.clickable(enabled = !connecting && name.isNotBlank()) { onJoin(host) }) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(16.dp)) {
                    Icon(painterResource(R.drawable.ic_setlist), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(host.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 12.dp).weight(1f))
                }
            }
        }
        if (message != null) {
            Text(message, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(stringResource(if (connecting) R.string.share_connecting else R.string.share_searching),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}

/** While the host shows no notes: the songs, the current one marked. */
@Composable
private fun SongTitles(view: SharedSetlistView, modifier: Modifier) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        view.titles.forEachIndexed { index, title ->
            val current = index == view.current
            PanelCard(
                border = if (current) BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                containerColor = if (current) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(16.dp)) {
                    Text("${index + 1}", style = MaterialTheme.typography.titleMedium,
                        color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 12.dp))
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * The current song's notes at the host's line, with the participant's own font size. Scrolling by hand is possible;
 * a moment after the finger lets go, the notes glide back to the host's line.
 */
@Composable
private fun FollowedNotes(view: SharedSetlistView, textSize: Int, onTextSize: (Int) -> Unit, modifier: Modifier) {
    val notes: SharedNotes = view.notes ?: return
    val size = if (textSize > 0) textSize else notes.textSize
    key(notes.key) {
        val scroll = rememberScrollState()
        val lineHeight = notesLineHeightPx(size)
        val line by rememberUpdatedState(view.line)
        var touchedMillis by remember { mutableLongStateOf(0L) }
        LaunchedEffect(scroll, lineHeight) {
            while (true) {
                withFrameNanos { }
                val now = System.currentTimeMillis()
                if (scroll.isScrollInProgress) {
                    touchedMillis = now
                    continue
                }
                if (now - touchedMillis < FOLLOW_PAUSE_MILLIS) continue
                val delta = line * lineHeight - scroll.value
                // Glide towards the host's line; far jumps (a new position by hand on the host) go at once.
                if (abs(delta) > JUMP_LINES * lineHeight) scroll.dispatchRawDelta(delta)
                else if (abs(delta) >= 1f) scroll.dispatchRawDelta(delta * FOLLOW_FACTOR)
            }
        }
        ProjectNotes(
            notes.text, size, onTextSize = onTextSize, onEdit = null, onClose = null,
            // Nothing follows below, so the bottom gap matches the 16 dp at the sides (notes add 8 dp).
            modifier = modifier.padding(bottom = 8.dp), title = notes.title, verticalScroll = scroll
        )
    }
}

private const val FOLLOW_PAUSE_MILLIS = 3000L
private const val FOLLOW_FACTOR = 0.2f
private const val JUMP_LINES = 12
