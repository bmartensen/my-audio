package com.martensening.my_audio.share

import android.Manifest
import android.content.Context
import android.os.Build
import android.util.Log
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.martensening.my_audio.data.SetlistShare
import com.martensening.my_audio.data.SharedNotes
import com.martensening.my_audio.data.SharedSetlistReceiver
import com.martensening.my_audio.data.SharedSetlistView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/** Both apps (release and debug) use the same service, so they find each other. */
private const val SERVICE_ID = "com.martensening.my_audio.setlist"
private const val TAG = "MyAudioShare"
private val STRATEGY = Strategy.P2P_STAR

/** The runtime permissions Nearby Connections needs on this Android version. */
fun nearbyPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 33 -> arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.NEARBY_WIFI_DEVICES
    )
    Build.VERSION.SDK_INT >= 31 -> arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.ACCESS_FINE_LOCATION
    )
    else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
}

/**
 * What the host advertises: a random [room] id, so participants find the same host again after a lost connection,
 * the setlist [name] and whether new participants may still join. Endpoint info is small; the name is shortened.
 */
internal data class HostInfo(val room: String, val name: String, val open: Boolean) {
    fun encode(): ByteArray = JSONObject().put("r", room).put("n", name.take(MAX_NAME)).put("o", open).toString().toByteArray()

    companion object {
        const val MAX_NAME = 40

        fun decode(bytes: ByteArray?): HostInfo? = runCatching {
            val json = JSONObject(String(checkNotNull(bytes)))
            HostInfo(json.getString("r"), json.getString("n"), json.getBoolean("o"))
        }.getOrNull()
    }
}

/** What a participant sends with its connection request: its name and a [token] that lets it reconnect. */
internal data class GuestInfo(val token: String, val name: String) {
    fun encode(): ByteArray = JSONObject().put("k", token).put("n", name.take(HostInfo.MAX_NAME)).toString().toByteArray()

    companion object {
        fun decode(bytes: ByteArray?): GuestInfo? = runCatching {
            val json = JSONObject(String(checkNotNull(bytes)))
            GuestInfo(json.getString("k"), json.getString("n"))
        }.getOrNull()
    }
}

/**
 * The host side of a shared setlist: advertises it, accepts participants while joining is open (afterwards only
 * those who were there, to reconnect) and sends them the song titles, the current song's notes and the line.
 * Lives as long as the process, like the setlist session; nothing is stored.
 */
object SetlistHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var client: ConnectionsClient? = null
    private var room = ""
    private var name = ""

    /** The setlist that is shared, or null. */
    private val _setlistId = MutableStateFlow<Long?>(null)
    val setlistId: StateFlow<Long?> = _setlistId.asStateFlow()

    private val _joining = MutableStateFlow(false)
    val joining: StateFlow<Boolean> = _joining.asStateFlow()

    /** Everyone who joined and has not left on purpose, by token; [Participant.connected] is false while lost. */
    private val _participants = MutableStateFlow<Map<String, Participant>>(emptyMap())
    val participants: StateFlow<Map<String, Participant>> = _participants.asStateFlow()

    private val _failed = MutableStateFlow(false)
    /** True when advertising could not start (no Google Play services, radios off, permissions). */
    val failed: StateFlow<Boolean> = _failed.asStateFlow()

    private val tokens = mutableMapOf<String, String>()  // endpoint -> token while connecting
    private val connected = mutableMapOf<String, String>()  // endpoint -> token of connected participants
    private val known = mutableSetOf<String>()  // tokens of participants who joined
    private var songs: ByteArray? = null
    private var notes: List<ByteArray> = emptyList()
    private var line: ByteArray? = null
    private var lineJob: Job? = null
    private var lastLineMillis = 0L

    fun start(context: Context, setlistId: Long, setlistName: String) {
        if (_setlistId.value == setlistId) return
        stop()
        val connections = Nearby.getConnectionsClient(context.applicationContext)
        client = connections
        room = UUID.randomUUID().toString().take(8)
        name = setlistName
        known.clear()
        _failed.value = false
        _setlistId.value = setlistId
        _joining.value = true
        advertise(open = true)
    }

    /** No new participants from now on; those who lose the connection still come back. */
    fun closeJoining() {
        if (!_joining.value) return
        _joining.value = false
        client?.stopAdvertising()
        advertise(open = false)
    }

    fun publishSongs(titles: List<String>, current: Int, notesShown: Boolean) {
        val bytes = SetlistShare.songs(name, titles, current, notesShown)
        if (songs?.contentEquals(bytes) == true) return
        songs = bytes
        send(listOf(bytes))
    }

    fun publishNotes(shared: SharedNotes) {
        val parts = SetlistShare.notes(shared)
        if (parts.size == notes.size && parts.zip(notes).all { (a, b) -> a.contentEquals(b) }) return
        notes = parts
        send(parts)
    }

    /** The host's line; sent at most every [LINE_INTERVAL_MILLIS], always ending with the latest. */
    fun publishLine(key: Int, value: Float) {
        line = SetlistShare.line(key, value)
        if (lineJob?.isActive == true) return
        lineJob = scope.launch {
            val wait = LINE_INTERVAL_MILLIS - (System.currentTimeMillis() - lastLineMillis)
            if (wait > 0) delay(wait)
            lastLineMillis = System.currentTimeMillis()
            line?.let { send(listOf(it)) }
        }
    }

    /** Ends sharing: participants return to Home with a message. */
    fun stop() {
        val connections = client ?: return
        val endpoints = connected.keys.toList()
        client = null
        _setlistId.value = null
        _joining.value = false
        _participants.value = emptyMap()
        connected.clear()
        songs = null
        notes = emptyList()
        line = null
        lineJob?.cancel()
        connections.stopAdvertising()
        if (endpoints.isEmpty()) {
            connections.stopAllEndpoints()
            return
        }
        // The end message goes out before the connections close.
        connections.sendPayload(endpoints, Payload.fromBytes(SetlistShare.end()))
            .addOnCompleteListener { scope.launch { delay(END_GRACE_MILLIS); connections.stopAllEndpoints() } }
    }

    private fun advertise(open: Boolean) {
        val connections = client ?: return
        connections.startAdvertising(HostInfo(room, name, open).encode(), SERVICE_ID, lifecycle,
            AdvertisingOptions.Builder().setStrategy(STRATEGY).build())
            .addOnFailureListener { error ->
                Log.w(TAG, "Advertising failed", error)
                // Restarting while still advertising reports this; anything else means sharing is not possible.
                if ((error as? com.google.android.gms.common.api.ApiException)?.statusCode != ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING) {
                    _failed.value = true
                }
            }
    }

    private fun send(payloads: List<ByteArray>) {
        val connections = client ?: return
        val endpoints = connected.keys.toList()
        if (endpoints.isEmpty()) return
        for (bytes in payloads) connections.sendPayload(endpoints, Payload.fromBytes(bytes))
    }

    /** Everything a participant needs right after joining or reconnecting. */
    private fun sendState(endpoint: String) {
        val connections = client ?: return
        (listOfNotNull(songs) + notes + listOfNotNull(line)).forEach {
            connections.sendPayload(endpoint, Payload.fromBytes(it))
        }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            val connections = client ?: return
            val guest = GuestInfo.decode(info.endpointInfo)
            if (guest == null || (!_joining.value && guest.token !in known)) {
                connections.rejectConnection(endpointId)
                return
            }
            tokens[endpointId] = guest.token
            tokenNames[guest.token] = guest.name
            connections.acceptConnection(endpointId, ignoreIncoming)
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            val token = tokens.remove(endpointId) ?: return
            if (!result.status.isSuccess) return
            known += token
            // A participant that comes back over a new connection replaces its old one, which may not have closed yet.
            connected.entries.removeAll { it.value == token && it.key != endpointId }
            connected[endpointId] = token
            _participants.value = _participants.value + (token to Participant(tokenNames[token] ?: "", connected = true))
            sendState(endpointId)
        }

        override fun onDisconnected(endpointId: String) {
            val token = connected.remove(endpointId) ?: return
            if (token in connected.values) return
            val participant = _participants.value[token] ?: return
            _participants.value = _participants.value + (token to participant.copy(connected = false))
        }
    }

    private val tokenNames = mutableMapOf<String, String>()

    /** Participants only say when they leave on purpose; they are then no longer missed. */
    private val ignoreIncoming = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (!SetlistShare.isLeave(payload.asBytes() ?: return)) return
            // Still known: someone who left can join again after joining was closed.
            val token = connected.remove(endpointId) ?: return
            _participants.value = _participants.value - token
        }
        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) = Unit
    }

    private const val LINE_INTERVAL_MILLIS = 80L
    private const val END_GRACE_MILLIS = 500L
}

/** Someone who joined the shared setlist. */
data class Participant(val name: String, val connected: Boolean)

/** A setlist host found nearby. */
data class FoundHost(val endpointId: String, val room: String, val name: String, val open: Boolean)

enum class GuestStatus { Idle, Searching, Connecting, Connected, Reconnecting }

/**
 * The participant side: finds hosts that are open for joining, joins one with a name and follows what it sends.
 * After a lost connection it looks for the same host again and reconnects by itself. Nothing is stored.
 */
object SetlistGuest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var client: ConnectionsClient? = null
    /** Identifies this phone to hosts for the life of the process, so a host takes it back after leaving. */
    private val token = UUID.randomUUID().toString()
    private val joinedRooms = mutableSetOf<String>()
    private var guestName = ""
    private var leaving: Job? = null
    private var leavingHost: (() -> Unit)? = null
    private var timeout: Job? = null
    private var room: String? = null
    private var endpoint: String? = null
    private var receiver = SharedSetlistReceiver()

    private val _hosts = MutableStateFlow<List<FoundHost>>(emptyList())
    val hosts: StateFlow<List<FoundHost>> = _hosts.asStateFlow()

    private val _status = MutableStateFlow(GuestStatus.Idle)
    val status: StateFlow<GuestStatus> = _status.asStateFlow()

    private val _view = MutableStateFlow(SharedSetlistView())
    val view: StateFlow<SharedSetlistView> = _view.asStateFlow()

    private val _failed = MutableStateFlow(false)
    val failed: StateFlow<Boolean> = _failed.asStateFlow()

    /** Set when the host ended the setlist; Home shows the message once. */
    var endedMessagePending = false

    fun search(context: Context) {
        if (_status.value != GuestStatus.Idle) return
        // A connection that is still being closed after leaving would block joining the same host again.
        finishLeaving()
        client = Nearby.getConnectionsClient(context.applicationContext)
        room = null
        _hosts.value = emptyList()
        _view.value = SharedSetlistView()
        _failed.value = false
        discover(GuestStatus.Searching)
    }

    /** Open hosts, and those this phone joined before, which still take it back. */
    fun canJoin(host: FoundHost) = host.open || host.room in joinedRooms

    fun join(host: FoundHost, name: String) {
        val connections = client ?: return
        if (_status.value != GuestStatus.Searching) return
        guestName = name.trim()
        room = host.room
        receiver = SharedSetlistReceiver()
        _view.value = SharedSetlistView(name = host.name)
        request(connections, host.endpointId, GuestStatus.Connecting)
    }

    fun leave() {
        val connections = client
        val host = endpoint?.takeUnless { _view.value.ended }
        timeout?.cancel()
        client = null
        room = null
        endpoint = null
        _status.value = GuestStatus.Idle
        _hosts.value = emptyList()
        _view.value = SharedSetlistView()
        connections ?: return
        connections.stopDiscovery()
        if (host == null) {
            connections.stopAllEndpoints()
            return
        }
        // Tell the host first, so it does not count this phone as lost, then close the connection.
        val close = { connections.disconnectFromEndpoint(host) }
        leavingHost = close
        connections.sendPayload(host, Payload.fromBytes(SetlistShare.leave()))
        leaving = scope.launch { delay(LEAVE_GRACE_MILLIS); finishLeaving() }
    }

    private fun finishLeaving() {
        leaving?.cancel()
        leaving = null
        leavingHost?.invoke()
        leavingHost = null
    }

    private fun discover(status: GuestStatus) {
        val connections = client ?: return
        _status.value = status
        connections.startDiscovery(SERVICE_ID, discovery, DiscoveryOptions.Builder().setStrategy(STRATEGY).build())
            .addOnFailureListener { error ->
                Log.w(TAG, "Discovery failed", error)
                if ((error as? com.google.android.gms.common.api.ApiException)?.statusCode != ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING) {
                    _failed.value = true
                }
            }
    }

    private fun request(connections: ConnectionsClient, endpointId: String, status: GuestStatus) {
        _status.value = status
        connections.requestConnection(GuestInfo(token, guestName).encode(), endpointId, lifecycle)
            .addOnFailureListener { error ->
                Log.w(TAG, "Connection request failed", error)
                timeout?.cancel()
                // Back to the list (joining) or keep looking for the host (reconnecting).
                if (_status.value == GuestStatus.Connecting) _status.value = GuestStatus.Searching
                else retryReconnect(connections)
            }
        // A request that gets no answer must not leave "Connecting" on screen.
        timeout?.cancel()
        timeout = scope.launch {
            delay(CONNECT_TIMEOUT_MILLIS)
            if (client !== connections || _status.value == GuestStatus.Connected) return@launch
            connections.disconnectFromEndpoint(endpointId)
            if (_status.value == GuestStatus.Connecting) _status.value = GuestStatus.Searching
            else retryReconnect(connections)
        }
    }

    /** Nearby reports a host only once per discovery, so a failed attempt to reconnect starts looking anew. */
    private fun retryReconnect(connections: ConnectionsClient) {
        if (_status.value != GuestStatus.Reconnecting) return
        scope.launch {
            delay(RETRY_DELAY_MILLIS)
            if (client !== connections || _status.value != GuestStatus.Reconnecting) return@launch
            connections.stopDiscovery()
            discover(GuestStatus.Reconnecting)
        }
    }

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            val host = HostInfo.decode(info.endpointInfo) ?: return
            val found = FoundHost(endpointId, host.room, host.name, host.open)
            _hosts.value = _hosts.value.filterNot { it.endpointId == endpointId || it.room == host.room } + found
            val connections = client ?: return
            if (_status.value == GuestStatus.Reconnecting && host.room == room) {
                request(connections, endpointId, GuestStatus.Reconnecting)
            }
        }

        override fun onEndpointLost(endpointId: String) {
            _hosts.value = _hosts.value.filterNot { it.endpointId == endpointId }
        }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            client?.acceptConnection(endpointId, payloads)
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            timeout?.cancel()
            if (result.status.isSuccess) {
                endpoint = endpointId
                room?.let { joinedRooms += it }
                _status.value = GuestStatus.Connected
                client?.stopDiscovery()
            } else if (_status.value == GuestStatus.Connecting) {
                _status.value = GuestStatus.Searching
            } else {
                client?.let { retryReconnect(it) }
            }
        }

        override fun onDisconnected(endpointId: String) {
            if (endpointId != endpoint || client == null) return
            endpoint = null
            if (_view.value.ended) return
            // Lost on the way: look for the same host again, which takes participants back without asking.
            scope.launch { discover(GuestStatus.Reconnecting) }
        }
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            val bytes = payload.asBytes() ?: return
            val view = receiver.receive(bytes)
            _view.value = view
            if (view.ended) {
                endedMessagePending = true
                leave()
                _view.value = view
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) = Unit
    }

    private const val LEAVE_GRACE_MILLIS = 300L
    private const val CONNECT_TIMEOUT_MILLIS = 20_000L
    private const val RETRY_DELAY_MILLIS = 2_000L
}
