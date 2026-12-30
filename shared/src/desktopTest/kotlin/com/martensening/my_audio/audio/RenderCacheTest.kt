package com.martensening.my_audio.audio

import com.martensening.my_audio.data.ChainEffect
import com.martensening.my_audio.data.EffectSlot
import com.martensening.my_audio.data.Project
import com.martensening.my_audio.data.ProjectRepository
import com.martensening.my_audio.data.Track
import com.martensening.my_audio.data.TrackEffects
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.sin

/** A mix from reused tracks is sample-identical to one rendered from scratch, whatever setting changed. */
class RenderCacheTest {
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

    private fun Project.edit(index: Int, change: (Track) -> Track) =
        copy(tracks = tracks.mapIndexed { i, track -> if (i == index) change(track) else track })

    @Test
    fun reusedTracksGiveTheSameMix() = runBlocking {
        val repository = ProjectRepository(folder.root)
        var project = repository.create("Song", NativeAudio.SAMPLE_RATE, 1)
        // More tracks than are rendered at a time.
        repeat(6) { index ->
            val file = repository.newTrackFile(project.id, 10L + index)
            PcmWavWriter(file, NativeAudio.SAMPLE_RATE).use { wav ->
                repeat(NativeAudio.SAMPLE_RATE) { wav.write(0.1f * sin(it * 0.01 * (index + 1)).toFloat()) }
            }
            project = repository.addTrack(project.id, Track(id = 10L + index, name = "$index", fileName = file.name,
                offsetFrames = 100L * index, lengthFrames = NativeAudio.SAMPLE_RATE.toLong(), createdAtMillis = 1,
                effects = TrackEffects(chain = listOf(EffectSlot(ChainEffect.Reverb())))))!!
        }
        suspend fun mix(edited: Project): FloatArray {
            AudioEngine.prepare(edited, repository)
            return NativeAudio.renderedMix()
        }
        val original = mix(project)
        assertTrue(original.any { it != 0f })
        val edits = listOf(
            project.edit(0) { it.copy(volume = 0.3f, pan = -0.5f) },
            project.edit(1) { it.copy(muted = true) },
            project.edit(2) { it.copy(solo = true) },
            project.edit(3) { it.copy(effects = TrackEffects(chain = listOf(EffectSlot(ChainEffect.Tone())))) },
            project.edit(4) { it.withTiming(shift = 4_800) }
        )
        for (edited in edits) {
            val reused = mix(edited)
            assertFalse("the change is heard", reused.contentEquals(original))
            AudioEngine.prepare(project, repository)
            NativeAudio.releaseRenderedTracks()
            assertArrayEquals(mix(edited), reused, 0f)
        }
    }

    @Test
    fun onlyTheNewestStateIsRendered() = runBlocking {
        val repository = ProjectRepository(folder.newFolder())
        val project = repository.create("Song", NativeAudio.SAMPLE_RATE, 1)
        val file = repository.newTrackFile(project.id, 10L)
        PcmWavWriter(file, NativeAudio.SAMPLE_RATE).use { wav -> repeat(NativeAudio.SAMPLE_RATE) { wav.write(0.1f) } }
        val old = repository.addTrack(project.id, Track(id = 10L, name = "", fileName = file.name, offsetFrames = 0,
            lengthFrames = NativeAudio.SAMPLE_RATE.toLong(), createdAtMillis = 1))!!
        val new = old.edit(0) { it.copy(pan = 1f) }
        assertTrue(AudioEngine.prepare(old, repository))
        assertTrue(AudioEngine.isComplete(old))
        val outdated = launch(start = CoroutineStart.UNDISPATCHED) { assertFalse(AudioEngine.prepare(new, repository)) }
        AudioEngine.abandon()
        outdated.join()
        assertTrue(AudioEngine.prepare(new, repository))
        assertTrue(AudioEngine.isComplete(new))
    }
}
