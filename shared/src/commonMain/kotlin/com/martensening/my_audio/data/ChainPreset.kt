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
 * A user-saved effect chain shared across tracks, the empty record track and the master.
 * Holds only the ordered slots (parameters and bypass state), copied by value when saved or loaded.
 */
data class ChainPreset(
    val name: String,
    val chain: List<EffectSlot>,
    val unknown: UnknownFields = UnknownFields.NONE
)

/** Document stored in `chains.json` next to `library.json`; keeps unknown fields of newer app versions. */
data class ChainPresetDocument(
    val presets: List<ChainPreset> = emptyList(),
    val unknown: UnknownFields = UnknownFields.NONE
)

/**
 * `chains.json` next to `library.json`, see the wiki page "Data format". Reuses [ProjectJson]'s slot encoding so
 * every slot type (including amp models, cabinets and unknown effects of newer versions) round-trips identically.
 */
object ChainPresetJson {
    const val FORMAT_VERSION = 1
    private val DOCUMENT_KEYS = setOf("version", "presets")
    private val PRESET_KEYS = setOf("name", "chain")

    @OptIn(ExperimentalSerializationApi::class)
    private val format = Json { prettyPrint = true; prettyPrintIndent = "  " }

    fun encode(document: ChainPresetDocument): String = format.encodeToString(JsonElement.serializer(), buildJsonObject {
        put("version", FORMAT_VERSION)
        put("presets", buildJsonArray {
            for (preset in document.presets) {
                add(buildJsonObject {
                    put("name", preset.name)
                    put("chain", ProjectJson.chainJson(preset.chain.take(EffectSlot.MAX_PER_CHAIN)))
                }.withUnknown(preset.unknown))
            }
        })
    }.withUnknown(document.unknown))

    /** The preset document in [text]; throws for anything that is not a supported version. */
    fun decode(text: String): ChainPresetDocument {
        val fields = JsonFields(Json.parseToJsonElement(text) as JsonObject)
        require(fields.optInt("version", 1) <= FORMAT_VERSION) { "Unsupported chain presets version" }
        val presets = (fields.optArray("presets") ?: JsonArray(emptyList())).mapNotNull { element ->
            val preset = JsonFields(element as? JsonObject ?: return@mapNotNull null)
            val name = preset.optString("name", "").trim()
            val chain = ProjectJson.parseChain(preset.optArray("chain"))
            if (name.isEmpty() || chain.isEmpty()) return@mapNotNull null
            ChainPreset(name, chain, preset.unknown(PRESET_KEYS))
        }
        return ChainPresetDocument(presets, fields.unknown(DOCUMENT_KEYS))
    }

    private fun JsonObject.withUnknown(unknown: UnknownFields): JsonObject =
        if (unknown.own.isEmpty()) this else JsonObject(this + unknown.own.filterKeys { it !in this })
}
