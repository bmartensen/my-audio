package com.martensening.my_audio.data

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Projects to play in order on stage. A setlist only refers to projects: it has no notes or audio of its own, and
 * the same project may appear more than once.
 */
data class Setlist(
    val id: Long,
    val name: String,
    val createdAtMillis: Long,
    val songs: List<SetlistSong> = emptyList(),
    val unknown: UnknownFields = UnknownFields.NONE
) {
    val projectIds: List<Long> get() = songs.map { it.projectId }
}

/** One entry of a [Setlist]; fields of newer app versions stay in [unknown]. */
data class SetlistSong(val projectId: Long, val unknown: UnknownFields = UnknownFields.NONE)

/**
 * `<setlist-id>.json` below `setlists/`, see the wiki page "Data format". Like `project.json`, fields this version does
 * not know are kept and written back, and a newer format version is rejected rather than misread.
 */
object SetlistJson {
    const val FORMAT_VERSION = 1
    private val SETLIST_KEYS = setOf("version", "id", "name", "createdAtMillis", "songs")
    private val SONG_KEYS = setOf("projectId")

    @OptIn(ExperimentalSerializationApi::class)
    private val format = Json { prettyPrint = true; prettyPrintIndent = "  " }

    fun encode(setlist: Setlist): String = format.encodeToString(JsonElement.serializer(), buildJsonObject {
        put("version", FORMAT_VERSION)
        put("id", setlist.id)
        put("name", setlist.name)
        put("createdAtMillis", setlist.createdAtMillis)
        put("songs", buildJsonArray {
            for (song in setlist.songs) add(buildJsonObject { put("projectId", song.projectId) }.withUnknown(song.unknown))
        })
    }.withUnknown(setlist.unknown))

    /** The setlist in [text]; throws for anything that is not a setlist of a supported version. */
    fun decode(text: String): Setlist {
        val fields = JsonFields(Json.parseToJsonElement(text) as JsonObject)
        require(fields.optInt("version", 1) <= FORMAT_VERSION) { "Unsupported setlist version" }
        val songs = (fields.optArray("songs") ?: JsonArray(emptyList())).mapNotNull { element ->
            val song = JsonFields(element as? JsonObject ?: return@mapNotNull null)
            if (!song.has("projectId")) return@mapNotNull null
            SetlistSong(song.getLong("projectId"), song.unknown(SONG_KEYS))
        }
        return Setlist(
            id = fields.getLong("id"),
            name = fields.optString("name", ""),
            createdAtMillis = fields.optLong("createdAtMillis", 0),
            songs = songs,
            unknown = fields.unknown(SETLIST_KEYS)
        )
    }

    private fun JsonObject.withUnknown(unknown: UnknownFields): JsonObject =
        if (unknown.own.isEmpty()) this else JsonObject(this + unknown.own.filterKeys { it !in this })
}
