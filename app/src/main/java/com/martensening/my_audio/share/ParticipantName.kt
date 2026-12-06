package com.martensening.my_audio.share

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit

/** The name others see when this phone joins a setlist: set once in Settings, otherwise the device name. */
object ParticipantName {
    private const val PREFS = "setlists"
    private const val KEY = "participantName"

    fun get(context: Context): String =
        prefs(context).getString(KEY, null)?.takeIf { it.isNotBlank() } ?: deviceName(context)

    /** Stores [name]; an empty name or the device name itself returns to following the device name. */
    fun set(context: Context, name: String) {
        val trimmed = name.trim()
        prefs(context).edit {
            if (trimmed.isEmpty() || trimmed == deviceName(context)) remove(KEY) else putString(KEY, trimmed)
        }
    }

    private fun deviceName(context: Context): String =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
            ?: Build.MODEL

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
