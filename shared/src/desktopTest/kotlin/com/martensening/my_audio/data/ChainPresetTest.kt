package com.martensening.my_audio.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChainPresetTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun sampleChain(): List<EffectSlot> = listOf(
        EffectSlot(ChainEffect.AmpModel("a".repeat(64), "Twin Clean", inputDb = 1.5f, outputDb = -2f), enabled = true),
        EffectSlot(ChainEffect.Cabinet("b".repeat(64), "2x12 Open", levelMatch = false), enabled = true),
        EffectSlot(ChainEffect.Tone(EqEffect(enabled = true, lowDb = -2f, presenceDb = 3f, highDb = 1f), CompressorEffect(true, 0.4f)), enabled = false),
        EffectSlot(ChainEffect.Reverb(ReverbEffect().with(ReverbEffect.Preset.Hall)), enabled = true),
        EffectSlot(ChainEffect.Airwindows("ToTape9", listOf(0.5f, 0.25f), levelMatch = true), enabled = true)
    )

    @Test
    fun roundTripsAllSlotTypesAndPreservesUnknownFields() {
        val raw = """
            {
              "version": 1,
              "futureRoot": "keep-me",
              "presets": [
                {
                  "name": "Clean Amp",
                  "futurePreset": 42,
                  "chain": [
                    { "type": "myaudio.reverb", "enabled": false, "seconds": 2.5, "preDelayMs": 15.0, "damping": 0.4, "mix": 0.3, "futureSlot": true },
                    { "type": "future.delay", "enabled": true, "timeMs": 320 }
                  ]
                }
              ]
            }
        """.trimIndent()
        val decoded = ChainPresetJson.decode(raw)
        assertEquals(1, decoded.presets.size)
        val preset = decoded.presets.single()
        assertEquals("Clean Amp", preset.name)
        assertEquals(2, preset.chain.size)
        assertFalse(preset.chain[0].enabled)
        assertTrue(preset.chain[1].effect is ChainEffect.Unknown)

        val encoded = ChainPresetJson.encode(decoded)
        val json = Json.parseToJsonElement(encoded).jsonObject
        assertEquals("keep-me", json["futureRoot"]?.jsonPrimitive?.content)
        val presetJson = json["presets"]!!.jsonArray[0].jsonObject
        assertEquals("42", presetJson["futurePreset"]?.jsonPrimitive?.content)
        val slots = presetJson["chain"]!!.jsonArray
        assertEquals("true", slots[0].jsonObject["futureSlot"]?.jsonPrimitive?.content)
        assertEquals("future.delay", slots[1].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("320", slots[1].jsonObject["timeMs"]?.jsonPrimitive?.content)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNewerFormatVersion() {
        ChainPresetJson.decode("""{"version": 2, "presets": []}""")
    }

    @Test
    fun librarySavesOverwritesRenamesAndRemovesPresets() {
        val file = folder.root.resolve("chains.json")
        val library = ChainPresetLibrary(file)
        assertTrue(library.presets.value.isEmpty())

        // Blank name and empty chain are refused.
        assertNull(library.save("   ", sampleChain()))
        assertNull(library.save("Empty", emptyList()))

        val chainA = sampleChain()
        val chainB = listOf(EffectSlot(ChainEffect.Reverb()))
        assertNotNull(library.save("Warm Master", chainB))
        assertNotNull(library.save("Clean Guitar", chainA))
        assertEquals(listOf("Clean Guitar", "Warm Master"), library.presets.value.map { it.name })

        // Case-insensitive lookup and overwrite.
        assertNotNull(library.find("clean guitar"))
        val replaced = listOf(EffectSlot(ChainEffect.Tone().with(TonePreset.Vocals)))
        library.save("clean guitar", replaced)
        assertEquals(2, library.presets.value.size)
        assertEquals(replaced, library.find("Clean Guitar")?.chain)

        // Rename rejects collisions with other presets, allows changing own case or unused name.
        assertFalse(library.rename("clean guitar", "Warm Master"))
        assertFalse(library.rename("clean guitar", "   "))
        assertTrue(library.rename("clean guitar", "Lead Vocals"))
        assertEquals(listOf("Lead Vocals", "Warm Master"), library.presets.value.map { it.name })

        // Persists across reloads.
        val reloaded = ChainPresetLibrary(file)
        assertEquals(library.presets.value, reloaded.presets.value)

        // Remove deletes only the named preset.
        reloaded.remove("warm master")
        assertEquals(listOf("Lead Vocals"), reloaded.presets.value.map { it.name })
        assertEquals(listOf("Lead Vocals"), ChainPresetLibrary(file).presets.value.map { it.name })
    }
}
