package com.martensening.my_audio.ui

import com.martensening.my_audio.audio.PcmWavWriter
import com.martensening.my_audio.audio.TransportRoute
import com.martensening.my_audio.data.ChainPresetLibrary
import com.martensening.my_audio.data.EffectLibrary
import com.martensening.my_audio.data.Project
import com.martensening.my_audio.data.ProjectRepository
import com.martensening.my_audio.data.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Settings apply at once and are stored in the background, in step with undo and with adding or deleting tracks. */
class ProjectSessionTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun useBuiltEngine() {
            val dir = File("../desktop/build/native").absoluteFile
            assumeTrue("myaudio.dll not built (:desktop:buildNative)", File(dir, System.mapLibraryName("myaudio")).isFile)
            System.setProperty("myaudio.native.dir", dir.path)
        }
    }

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var repository: ProjectRepository
    private lateinit var session: ProjectSession
    private var projectId = 0L

    private object Route : TransportRoute {
        override val outputId = 0
        override val inputId = 0
        override val outputBluetooth = false
        override val bluetooth = false
        override val communication = false
        override val ready = true
        override val hasOutput = true
        override val hasInput = true
        override fun samePorts(other: TransportRoute) = true
        override fun sameOutput(other: TransportRoute) = true
        override fun withoutInput() = this
    }

    private inner class Platform : ProjectPlatform {
        override val repository get() = this@ProjectSessionTest.repository
        override val effectLibrary = EffectLibrary(File(folder.root, "library.json"))
        override val chainPresets = ChainPresetLibrary(File(folder.root, "presets.json"))
        override val cacheDir get() = folder.root
        override fun route() = Route
        override fun latencyFrames(route: TransportRoute): Long? = null
        override suspend fun startRouting(route: TransportRoute) = true
        override fun stopRouting() = Unit
        override suspend fun beginTransport(session: ProjectSession, recording: Boolean) = true
        override fun endTransport() = Unit
        override suspend fun encodeMix(samples: FloatArray, sampleRate: Int, channels: Int, target: File) = Unit
        override suspend fun runTuner(onInterrupted: () -> Unit, onReady: (String) -> Unit, onPitch: (Double?, Float, Boolean) -> Unit) = Unit
    }

    @Before
    fun openProject() {
        repository = ProjectRepository(folder.newFolder())
        projectId = repository.create("Song", 48_000, 1).id
        repeat(2) { index ->
            val file = repository.newTrackFile(projectId, 10L + index)
            PcmWavWriter(file, 48_000).use { wav -> repeat(48_000) { wav.write(0.1f) } }
            repository.addTrack(projectId, Track(id = file.nameWithoutExtension.toLong(), name = "Track ${index + 1}",
                fileName = file.name, offsetFrames = 0, lengthFrames = 48_000, createdAtMillis = 1))
        }
        session = ProjectSession(Platform(), projectId)
        waitFor { it.adjustable && it.waveforms.size == 2 }
    }

    @After
    fun closeProject() {
        if (::session.isInitialized) onMain { session.close() }
    }

    private fun onMain(action: () -> Unit) = runBlocking { withContext(Dispatchers.Main) { action() } }

    private fun waitFor(condition: (ProjectUiState) -> Boolean) = runBlocking {
        withTimeout(10_000) { while (!condition(session.state.value)) delay(10) }
    }

    private fun waitForStored(condition: (Project) -> Boolean) = runBlocking {
        withTimeout(10_000) { while (!condition(repository.load(projectId)!!)) delay(10) }
    }

    private val project get() = session.state.value.project!!

    @Test
    fun aDraggedSliderShowsAtOnceIsStoredAndFormsOneStep() {
        val id = project.tracks.first().id
        onMain {
            for (step in 1..50) session.editTrack(id) { it.copy(volume = step / 100f) }
            assertEquals(0.5f, project.tracks.first().volume)
            session.setMuted(project.tracks.first(), true)
        }
        waitForStored { it.tracks.first().volume == 0.5f && it.tracks.first().muted }
        onMain {
            session.undo()
            assertFalse(project.tracks.first().muted)
            assertEquals(0.5f, project.tracks.first().volume)
            session.undo()
            assertEquals(1f, project.tracks.first().volume)
            assertFalse(session.state.value.canUndo)
        }
        waitForStored { it.tracks.first().volume == 1f && !it.tracks.first().muted }
        onMain { session.redo(); session.redo() }
        waitForStored { it.tracks.first().volume == 0.5f && it.tracks.first().muted }
    }

    @Test
    fun deletingRightAfterAnEditKeepsTheEditAndUndoBringsBoth() {
        val (first, second) = project.tracks
        onMain {
            session.editTrack(first.id) { it.copy(volume = 0.25f) }
            session.setMasterVolume(0.5f)
            session.deleteTrack(second)
        }
        waitFor { it.adjustable && it.project!!.tracks.size == 1 }
        assertEquals(0.25f, repository.load(projectId)!!.tracks.single().volume)
        assertEquals(0.5f, repository.load(projectId)!!.masterVolume)
        onMain { session.undo() }
        assertEquals(listOf(first.id, second.id), project.tracks.map { it.id })
        assertTrue("the waveform of a restored track shows at once", second.id in session.state.value.waveforms)
        waitForStored { it.tracks.size == 2 }
        // A change right after undo keeps the restored track, too.
        onMain { session.undo(); session.editTrack(first.id) { it.copy(pan = 0.3f) } }
        waitForStored { it.tracks.size == 2 && it.masterVolume == 1f && it.tracks.first().pan == 0.3f }
    }

    @Test
    fun closingStoresTheLastEdit() {
        onMain {
            session.editTrack(project.tracks.first().id) { it.copy(name = "Bass") }
            session.editTrack(project.tracks.first().id) { it.copy(name = "Bass 2") }
            session.close()
        }
        waitForStored { it.tracks.first().name == "Bass 2" }
    }

    @Test
    fun theRecordTrackIsEditedLikeATrack() {
        onMain { assertTrue(session.addEmptyTrack()) }
        waitFor { it.adjustable && it.project!!.recordTrack != null }
        onMain { session.editRecordTrack { it.copy(volume = 0.4f) }; session.setRecordTrackMuted(false) }
        waitForStored { it.recordTrack?.volume == 0.4f && it.recordTrack?.muted == false }
    }
}
