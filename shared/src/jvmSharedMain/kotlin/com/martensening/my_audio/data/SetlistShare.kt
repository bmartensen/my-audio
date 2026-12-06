package com.martensening.my_audio.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What a participant of a shared setlist sees: the song titles with the current one, or, while the host shows them,
 * the current song's notes at the host's line. Nothing of it is stored; it lives as long as the connection.
 */
data class SharedSetlistView(
    val name: String = "",
    val titles: List<String> = emptyList(),
    val current: Int = 0,
    /** Whether the host shows the notes; otherwise participants see the titles with the current song. */
    val notesShown: Boolean = false,
    val notes: SharedNotes? = null,
    /** The host's position in [notes], in text lines from the top (fractions for the part of a line). */
    val line: Float = 0f,
    val ended: Boolean = false
)

/** The notes of one song; [key] tells songs apart, also a project that appears twice. */
data class SharedNotes(val key: Int, val title: String, val text: String, val textSize: Int)

/**
 * Messages between host and participants, as UTF-8 JSON in Nearby byte payloads. Byte payloads are limited
 * (32 KB), so long notes travel in parts. Payloads of one kind arrive in the order they were sent.
 *
 * - `{"t":"songs","name":…,"titles":[…],"current":i,"shown":b}` (`shown`: the host shows the notes)
 * - `{"t":"notes","key":k,"title":…,"size":s,"part":i,"parts":n,"text":…}`
 * - `{"t":"line","key":k,"line":f}`
 * - `{"t":"end"}`
 *
 * The only message from a participant to the host is `{"t":"leave"}`: it left on purpose and is no longer missed.
 */
object SetlistShare {
    /** Characters per notes part: at most 3 UTF-8 bytes each (4 per surrogate pair), so a part stays far below 32 KB. */
    const val NOTES_PART_CHARS = 8000

    fun songs(name: String, titles: List<String>, current: Int, notesShown: Boolean): ByteArray = bytes(buildJsonObject {
        put("t", "songs")
        put("name", name)
        put("titles", buildJsonArray { titles.forEach { add(JsonPrimitive(it)) } })
        put("current", current)
        put("shown", notesShown)
    })

    fun notes(notes: SharedNotes): List<ByteArray> {
        val parts = split(notes.text)
        return parts.mapIndexed { index, text ->
            bytes(buildJsonObject {
                put("t", "notes")
                put("key", notes.key)
                put("title", notes.title)
                put("size", notes.textSize)
                put("part", index)
                put("parts", parts.size)
                put("text", text)
            })
        }
    }

    fun line(key: Int, line: Float): ByteArray = bytes(buildJsonObject {
        put("t", "line")
        put("key", key)
        put("line", line.toDouble())
    })

    fun end(): ByteArray = bytes(buildJsonObject { put("t", "end") })

    fun leave(): ByteArray = bytes(buildJsonObject { put("t", "leave") })

    fun isLeave(bytes: ByteArray): Boolean = runCatching {
        (Json.parseToJsonElement(bytes.decodeToString()) as JsonObject)["t"]?.let { (it as? JsonPrimitive)?.content } == "leave"
    }.getOrDefault(false)

    /** Parts of at most [NOTES_PART_CHARS] characters, never splitting a surrogate pair. */
    internal fun split(text: String): List<String> {
        if (text.length <= NOTES_PART_CHARS) return listOf(text)
        val parts = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + NOTES_PART_CHARS, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            parts += text.substring(start, end)
            start = end
        }
        return parts
    }

    private fun bytes(json: JsonObject) = Json.encodeToString(JsonElement.serializer(), json).encodeToByteArray()
}

/**
 * Builds the participant's [SharedSetlistView] from the host's messages; unknown or broken messages are ignored, so
 * a newer host never breaks an older participant.
 */
class SharedSetlistReceiver {
    var view = SharedSetlistView()
        private set

    private var pendingKey = -1
    private val pendingParts = mutableMapOf<Int, String>()

    /** Applies one message and returns the new view. */
    fun receive(bytes: ByteArray): SharedSetlistView {
        val message = runCatching { JsonFields(Json.parseToJsonElement(bytes.decodeToString()) as JsonObject) }.getOrNull()
            ?: return view
        runCatching { apply(message) }
        return view
    }

    private fun apply(message: JsonFields) {
        when (message.optString("t", "")) {
            "songs" -> view = view.copy(
                name = message.optString("name", view.name),
                titles = message.optArray("titles")?.mapNotNull { (it as? JsonPrimitive)?.content } ?: view.titles,
                current = message.optInt("current", view.current),
                notesShown = message.optBoolean("shown", view.notesShown)
            )
            "notes" -> {
                val key = message.getInt("key")
                val parts = message.getInt("parts").coerceAtLeast(1)
                if (key != pendingKey) {
                    pendingKey = key
                    pendingParts.clear()
                }
                pendingParts[message.getInt("part")] = message.optString("text", "")
                if (pendingParts.size < parts || (0 until parts).any { it !in pendingParts }) return
                val text = (0 until parts).joinToString("") { pendingParts.getValue(it) }
                pendingParts.clear()
                pendingKey = -1
                val notes = SharedNotes(key, message.optString("title", ""), text, message.optInt("size", Project.DEFAULT_NOTES_TEXT_SIZE))
                // A new song starts at its top; the same song again (font size, edits) keeps the position.
                view = view.copy(notes = notes, line = if (view.notes?.key == key) view.line else 0f)
            }
            "line" -> if (message.getInt("key") == view.notes?.key) {
                view = view.copy(line = message.optDouble("line", 0.0).toFloat().coerceAtLeast(0f))
            }
            "end" -> view = view.copy(ended = true)
        }
    }
}
