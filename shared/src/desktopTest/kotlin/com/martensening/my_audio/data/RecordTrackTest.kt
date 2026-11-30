package com.martensening.my_audio.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Optional prepared tracks, direct recording, and retakes over the same settings. */
class RecordTrackTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val repository by lazy { ProjectRepository(folder.root) }
    private val chain = listOf(EffectSlot(ChainEffect.Reverb()))

    private fun take(project: Project, name: String = "Track ${project.nextTrackNumber}"): Track {
        val file = repository.newTrackFile(project.id, System.nanoTime()).apply { writeBytes(ByteArray(100)) }
        ProjectRepository.referenceFileFor(file).writeBytes(ByteArray(100))
        return Track(
            id = file.nameWithoutExtension.toLong(), name = name, fileName = file.name, offsetFrames = -1000,
            lengthFrames = 48000, createdAtMillis = 1, muted = true
        )
    }

    @Test
    fun aNewProjectRecordsIntoAFreshMutedRecordTrack() {
        val project = repository.create("Demo", 48000, 1)
        assertNull(project.recordTrack)
        assertEquals(RecordTrack(), project.nextTake)
        assertTrue(project.nextTake.muted)
        assertTrue(project.nextTake.isPristine)
    }

    @Test
    fun aTakeUsesTheRecordTrackSettingsAndIsUnmuted() {
        var project = repository.create("Demo", 48000, 1)
        project = repository.updateRecordTrack(project.id, RecordTrack(name = "Gesang", volume = 0.7f, solo = true, effects = TrackEffects(chain = chain)))!!
        project = repository.addTake(project.id, take(project))!!
        val track = project.tracks.single()
        assertEquals("Gesang", track.name)
        assertEquals(0.7f, track.volume)
        assertTrue(track.solo)
        assertFalse(track.muted)
        assertEquals(chain, track.effects.chain)
        assertNull(project.recordTrack)
        assertEquals(2, project.nextTrackNumber)
    }

    @Test
    fun recordingAfterATakeStartsFromTheDefaultsAgain() {
        var project = repository.create("Demo", 48000, 1)
        project = repository.updateRecordTrack(project.id, RecordTrack(volume = 0.5f, pan = -1f, effects = TrackEffects(chain = chain)))!!
        project = repository.addTake(project.id, take(project))!!
        // The reverb of the first take is not passed on to an unrelated next instrument.
        assertEquals(RecordTrack(), project.nextTake)
        project = repository.addTake(project.id, take(project))!!
        assertEquals(listOf("Track 1", "Track 2"), project.tracks.map { it.name })
        assertTrue(project.tracks[1].effects.chain.isEmpty())
        assertEquals(1f, project.tracks[1].volume)
        assertEquals(0f, project.tracks[1].pan)
        assertFalse(project.tracks[1].muted)
    }

    @Test
    fun deletingTheRecordingKeepsAllSettingsForTheRetake() {
        var project = repository.create("Demo", 48000, 1)
        project = repository.updateRecordTrack(project.id, RecordTrack(name = "Gitarre", effects = TrackEffects(chain = chain)))!!
        project = repository.addTake(project.id, take(project))!!
        val track = project.tracks.single().copy(volume = 0.4f, volumeEnvelope = listOf(VolumePoint(0, 0.5f)))
        project = repository.updateTrack(project.id, track)!!
        val tracksDir = repository.trackFile(project.id, track).parentFile

        project = repository.deleteRecording(project.id, track.id)!!
        assertTrue(project.tracks.isEmpty())
        // The audio stays for undo until the project is closed.
        repository.deleteOrphanedFiles(project.id)
        assertTrue(tracksDir.listFiles().orEmpty().isEmpty())
        val kept = project.recordTrack!!
        assertEquals(RecordTrack.keepingSettingsOf(track), kept)
        // Saving unmuted the take, but its record track was muted, so the retake is not monitored.
        assertTrue(kept.muted)
        assertFalse(kept.isPristine)
        assertEquals(project, repository.load(project.id))

        project = repository.addTake(project.id, take(project, name = "ignored"))!!
        assertEquals("Gitarre", project.tracks.single().name)
        assertEquals(0.4f, project.tracks.single().volume)
        assertEquals(chain, project.tracks.single().effects.chain)
    }

    @Test
    fun deletingTheRecordingRestoresTheMuteStateFromBeforeTheTake() {
        var project = repository.create("Demo", 48000, 1)
        project = repository.updateRecordTrack(project.id, RecordTrack(muted = false))!!
        project = repository.addTake(project.id, take(project))!!
        val monitored = project.tracks.single()
        assertEquals(false, monitored.recordedMuted)
        // The field survives saving, so deletion works after reopening the project too.
        assertEquals(project, repository.load(project.id))
        // Muting the take afterwards does not change what the record track was.
        project = repository.updateTrack(project.id, monitored.copy(muted = true))!!
        project = repository.deleteRecording(project.id, monitored.id)!!
        assertFalse(project.recordTrack!!.muted)

        project = repository.addTake(project.id, take(project))!!
        project = repository.deleteRecording(project.id, project.tracks.single().id)!!
        assertFalse(project.recordTrack!!.muted)
        project = repository.updateRecordTrack(project.id, project.recordTrack!!.copy(muted = true))!!
        project = repository.addTake(project.id, take(project))!!
        assertEquals(true, project.tracks.single().recordedMuted)
        project = repository.deleteRecording(project.id, project.tracks.single().id)!!
        assertTrue(project.recordTrack!!.muted)
    }

    @Test
    fun aTakeFromBeforeTheMuteFieldKeepsItsOwnStateOnDeletion() {
        var project = repository.create("Demo", 48000, 1)
        project = repository.addTake(project.id, take(project))!!
        val old = project.tracks.single().copy(recordedMuted = null)
        project = repository.updateTrack(project.id, old)!!
        project = repository.deleteRecording(project.id, old.id)!!
        assertFalse(project.recordTrack!!.muted)
    }

    @Test
    fun duplicatingCopiesAudioAndSettingsBelowTheOriginal() {
        var project = repository.create("Demo", 48000, 1)
        project = repository.updateRecordTrack(project.id, RecordTrack(name = "Gesang", effects = TrackEffects(chain = chain)))!!
        project = repository.addTake(project.id, take(project))!!
        project = repository.addTake(project.id, take(project))!!
        val audio = repository.trackFile(project.id, project.tracks.first())
        val original = project.tracks.first().copy(referenceFileName = ProjectRepository.referenceFileFor(audio).name)
        project = repository.updateTrack(project.id, original)!!
        audio.writeBytes(ByteArray(100) { it.toByte() })
        repository.cleanCacheFile(project.id, original).writeBytes(ByteArray(10))
        val edited = original.copy(volume = 0.5f, pan = -0.5f)

        project = repository.duplicateTrack(project.id, edited, "Gesang (Kopie)", nowMillis = 42)!!
        assertEquals(3, project.tracks.size)
        assertEquals(edited, project.tracks[0])
        val copy = project.tracks[1]
        assertEquals("Gesang (Kopie)", copy.name)
        assertEquals(edited.copy(id = copy.id, name = copy.name, fileName = copy.fileName,
            referenceFileName = copy.referenceFileName, createdAtMillis = 42), copy)
        assertTrue(copy.id != original.id && copy.fileName != original.fileName)
        // Own files: deleting one track never takes the other's audio, reference or cleaned take with it.
        assertTrue(audio.readBytes().contentEquals(repository.trackFile(project.id, copy).readBytes()))
        assertTrue(repository.referenceFile(project.id, copy)!!.isFile)
        assertTrue(repository.cleanCacheFile(project.id, copy).isFile)
        assertEquals(project, repository.load(project.id))
        project = repository.deleteTrack(project.id, original.id)!!
        repository.deleteOrphanedFiles(project.id)
        assertTrue(repository.trackFile(project.id, copy).isFile)
        assertTrue(repository.referenceFile(project.id, copy)!!.isFile)
    }

    @Test
    fun onlyTheLastTakeLosesJustItsRecording() {
        var project = repository.create("Demo", 48000, 1)
        project = repository.addTake(project.id, take(project))!!
        project = repository.addTake(project.id, take(project))!!
        val first = project.tracks.first()
        assertEquals(project, repository.deleteRecording(project.id, first.id))
        project = repository.addEmptyTrack(project.id)!!
        // With an empty record track after it, the last take is an ordinary track.
        assertEquals(project, repository.deleteRecording(project.id, project.tracks.last().id))
    }

    @Test
    fun deletingTheEmptyTrackPersistsAbsenceAndStillAllowsDirectRecording() {
        var project = repository.create("Demo", 48000, 1)
        project = repository.updateRecordTrack(project.id, RecordTrack(name = "X", muted = false, solo = true, pan = 1f, effects = TrackEffects(chain = chain)))!!
        project = repository.deleteRecordTrack(project.id)!!
        assertNull(project.recordTrack)
        assertEquals(project, repository.load(project.id))
        assertEquals(RecordTrack(), project.nextTake)
        project = repository.addTake(project.id, take(project))!!
        assertEquals("Track 1", project.tracks.single().name)
        assertTrue(project.tracks.single().effects.chain.isEmpty())
        assertFalse(project.tracks.single().solo)
    }

    @Test
    fun anEmptyTrackCanBePreparedDeletedAndAddedAgainWithoutAnyTakes() {
        var project = repository.create("Demo", 48000, 1)
        project = repository.addEmptyTrack(project.id)!!
        assertEquals(RecordTrack(), project.recordTrack)
        assertEquals(project, repository.addEmptyTrack(project.id))
        project = repository.deleteRecordTrack(project.id)!!
        assertNull(project.recordTrack)
        assertEquals(project, repository.load(project.id))
        assertTrue(project.tracks.isEmpty())
        project = repository.addEmptyTrack(project.id)!!
        assertEquals(RecordTrack(), project.recordTrack)
    }

    @Test
    fun deletingTheEmptyTrackPreservesRecordingsAndAllowsFreshPreparation() {
        var project = repository.create("Demo", 48000, 1)
        project = repository.updateRecordTrack(project.id, RecordTrack(effects = TrackEffects(chain = chain)))!!
        project = repository.addTake(project.id, take(project))!!
        val savedTrack = project.tracks.single()
        val audio = repository.trackFile(project.id, savedTrack)
        val reference = ProjectRepository.referenceFileFor(audio)
        project = repository.updateRecordTrack(project.id, RecordTrack(name = "Unused", solo = true))!!
        project = repository.deleteRecordTrack(project.id)!!
        assertNull(project.recordTrack)
        assertEquals(listOf(savedTrack), project.tracks)
        assertEquals(listOf(savedTrack), project.audibleTracks)
        assertTrue(audio.isFile)
        assertTrue(reference.isFile)
        assertEquals(project, repository.load(project.id))
        assertEquals(RecordTrack(), project.nextTake)
        project = repository.addEmptyTrack(project.id)!!
        assertEquals(RecordTrack(), project.recordTrack)
        // Its effects are its own, not inherited from the take before it.
        assertEquals(RecordTrack(), project.nextTake)
    }

    @Test
    fun aSoloOnTheEmptyRecordTrackSilencesTheOthers() {
        val track = Track(2, "A", "2.wav", 0, 48000, createdAtMillis = 2)
        val project = Project(1, "Demo", 1, 48000, tracks = listOf(track), recordTrack = RecordTrack(solo = true))
        assertTrue(project.audibleTracks.isEmpty())
        assertFalse(project.isAudible(track))
        assertEquals(listOf(track), project.copy(recordTrack = RecordTrack()).audibleTracks)
    }
}
