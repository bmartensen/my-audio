package com.martensening.my_audio.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** One control moved in a row is one undo step; everything else is a step of its own. */
class SettingsEditTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val reverb = EffectSlot(ChainEffect.Reverb())
    private val airwindows = EffectSlot(ChainEffect.Airwindows("ToTape9", listOf(0.5f, 0.5f)))
    private val track = Track(id = 1, name = "Drums", fileName = "1.wav", offsetFrames = -960, lengthFrames = 48_000,
        createdAtMillis = 1, effects = TrackEffects(chain = listOf(reverb, airwindows)))
    private val project = Project(id = 1, name = "Song", createdAtMillis = 1, sampleRate = 48_000,
        tracks = listOf(track, track.copy(id = 2)), recordTrack = RecordTrack())

    private fun key(change: (Track) -> Track) =
        settingsEditKey(project, project.copy(tracks = listOf(change(track), project.tracks[1])))

    private fun chain(change: (List<EffectSlot>) -> List<EffectSlot>) =
        key { it.copy(effects = it.effects.copy(chain = change(it.effects.chain))) }

    @Test
    fun slidersAndTextFieldsAreNamed() {
        val keys = listOf(
            key { it.copy(volume = 0.5f) },
            key { it.copy(pan = 0.5f) },
            key { it.copy(name = "Bass") },
            key { it.withTiming(shift = 480) },
            key { it.withTiming(latency = 480) },
            key { it.copy(effects = it.effects.copy(normalize = NormalizeEffect(targetDb = -3f))) },
            chain { listOf(EffectSlot(ChainEffect.Reverb(ReverbEffect(seconds = 3f))), airwindows) },
            chain { listOf(EffectSlot(ChainEffect.Reverb(ReverbEffect(mix = 0.9f))), airwindows) },
            chain { listOf(reverb, EffectSlot(ChainEffect.Airwindows("ToTape9", listOf(0.5f, 0.6f)))) },
            settingsEditKey(project, project.copy(masterVolume = 0.5f)),
            settingsEditKey(project, project.copy(recordTrack = RecordTrack(volume = 0.5f)))
        )
        keys.forEach { assertNotNull(it) }
        assertEquals("every control has its own key", keys.size, keys.toSet().size)
        assertEquals(key { it.copy(volume = 0.5f) }, key { it.copy(volume = 0.7f) })
        // The same control of another track is another step.
        assertEquals(false, key { it.copy(volume = 0.5f) } ==
            settingsEditKey(project, project.copy(tracks = listOf(track, project.tracks[1].copy(volume = 0.5f)))))
    }

    @Test
    fun switchesPresetsAndTheChainAreStepsOfTheirOwn() {
        assertNull(key { it.copy(muted = true) })
        assertNull(key { it.copy(solo = true) })
        assertNull(key { it.copy(effects = it.effects.copy(normalize = NormalizeEffect(enabled = true))) })
        assertNull(chain { it.reversed() })
        assertNull(chain { it.drop(1) })
        assertNull(chain { it + reverb })
        assertNull(chain { listOf(reverb.copy(enabled = false), airwindows) })
        assertNull(chain { listOf(EffectSlot(ChainEffect.Reverb(ReverbEffect().with(ReverbEffect.Preset.Church))), airwindows) })
        assertNull(key { it.copy(volume = 0.5f, pan = 0.5f) })
        assertNull(settingsEditKey(project, project.copy(tracks = project.tracks.drop(1))))
        assertNull(settingsEditKey(project, project.copy(recordTrack = null)))
    }

    @Test
    fun savingSettingsKeepsWhatChangedElsewhere() {
        val repository = ProjectRepository(folder.root)
        val created = repository.create("Song", 48_000, 1)
        repository.addTrack(created.id, track)
        val edited = repository.addTrack(created.id, track.copy(id = 2))!!
            .let { it.copy(tracks = it.tracks.map { track -> track.copy(volume = 0.5f) }, masterVolume = 0.25f, notes = "old") }
        // Meanwhile stored elsewhere: notes, and the second track is gone.
        repository.setNotes(created.id, "new")
        repository.deleteTrack(created.id, 2)
        repository.saveSettings(edited)
        val stored = repository.load(created.id)!!
        assertEquals("new", stored.notes)
        assertEquals(listOf(1L), stored.tracks.map { it.id })
        assertEquals(0.5f, stored.tracks.single().volume)
        assertEquals(0.25f, stored.masterVolume)
    }
}
