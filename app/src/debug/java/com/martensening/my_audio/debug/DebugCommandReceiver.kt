package com.martensening.my_audio.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.martensening.my_audio.ui.ProjectSessions
import com.martensening.my_audio.ui.TransportMode

/**
 * Commands for automated device tests, only in the debug app (#58). They act on the open project like the
 * matching taps and answer under the logcat tag [TAG]:
 *
 * ```
 * adb shell am broadcast -n com.martensening.my_audio_debug/com.martensening.my_audio.debug.DebugCommandReceiver --es cmd state
 * ```
 *
 * `state`, `play`, `seek` (`--ei seconds <n>`), `mute` (`--ei track <index>`), `record`, `stop`, `live` (with `--ez on true|false`), `new-track` and `delete-take`. Every command answers
 * `<cmd> -> <result>` followed by the state line, so a script needs no screen reading. Open a project with the launch
 * extra `debugScreen project/<id>`.
 */
class DebugCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.getStringExtra("cmd") ?: "state"
        val session = ProjectSessions.active
        if (session == null) {
            Log.i(TAG, "$command -> no-project")
            return
        }
        val state = session.state.value
        val project = state.project
        val idle = state.mode == TransportMode.Idle && !state.preparingTransport && !session.transportBusy
        val result = when (command) {
            "state" -> "ok"
            "record" -> if (idle) { session.toggleRecording(); "ok" } else "busy"
            "stop" -> when (state.mode) {
                TransportMode.Recording -> { session.toggleRecording(); "ok" }
                TransportMode.Playing -> { session.stopTransportAsync(); "ok" }
                else -> "idle"
            }
            "play" -> if (state.mode == TransportMode.Idle) { session.togglePlayback(); "ok" } else "busy"
            "seek" -> { session.seekTo(intent.getIntExtra("seconds", 0) * 48_000L); "ok" }
            "mute" -> project?.tracks?.getOrNull(intent.getIntExtra("track", 0))
                ?.let { session.setMuted(it, !it.muted); "ok" } ?: "no-track"
            "live" -> when {
                !idle -> "busy"
                project?.recordTrack == null && project?.tracks?.isNotEmpty() == true -> "no-record-track"
                else -> { session.setRecordTrackMuted(!intent.getBooleanExtra("on", true)); "ok" }
            }
            "new-track" -> when {
                !idle -> "busy"
                project?.recordTrack != null -> "exists"
                else -> if (session.addEmptyTrack()) "ok" else "refused"
            }
            "delete-take" -> {
                val last = project?.tracks?.lastOrNull()
                when {
                    !idle -> "busy"
                    project?.recordTrack != null || last == null -> "no-take"
                    else -> if (session.deleteRecording(last)) "ok" else "refused"
                }
            }
            else -> "unknown"
        }
        Log.i(TAG, "$command -> $result")
        Log.i(TAG, stateLine())
    }

    /** One line a script can parse: transport, tracks, the record track and the last message. */
    private fun stateLine(): String {
        val state = ProjectSessions.active?.state?.value ?: return "State: no-project"
        val project = state.project
        val record = project?.recordTrack
        val busy = ProjectSessions.active?.transportBusy == true
        return "State: mode=${state.mode} position=${state.positionFrames} preparing=${state.preparingTransport} busy=$busy tracks=${project?.tracks?.size ?: 0} " +
            "record=${if (record == null) "none" else if (record.muted) "muted" else "live"} " +
            "effects=${record?.effects?.chain?.size ?: 0} marker=${state.startMarkerFrames} " +
            "message=${state.errorMessage?.key ?: "none"}"
    }

    private companion object {
        const val TAG = "MyAudioDebug"
    }
}
