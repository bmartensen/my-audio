package com.martensening.my_audio.ui

import com.martensening.my_audio.audio.LoopPlayer
import com.martensening.my_audio.data.ChainEffect
import com.martensening.my_audio.data.EffectSlot
import com.martensening.my_audio.data.EqEffect
import com.martensening.my_audio.data.ReverbEffect
import com.martensening.my_audio.platform.PcmOutput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class EffectAuditionTest {

    private fun toneChain(lowDb: Float) = listOf(
        EffectSlot(ChainEffect.Tone(eq = EqEffect(enabled = true, lowDb = lowDb)))
    )

    private fun reverbChain() = listOf(
        EffectSlot(ChainEffect.Reverb(ReverbEffect().with(ReverbEffect.Preset.Hall)))
    )

    private val sampleLoop = FloatArray(480 * 2) { 0.25f }

    private class FakePcmTracker {
        val openOutputs = AtomicInteger(0)
        val maxConcurrentOutputs = AtomicInteger(0)
        val totalOpens = AtomicInteger(0)
        val totalCloses = AtomicInteger(0)
        val writes = AtomicInteger(0)
        @Volatile var failNextOpens = 0
        @Volatile var failAfterWrites = Int.MAX_VALUE
        @Volatile var writeDelayMs = 2L
        @Volatile var onOpen: (() -> Unit)? = null

        fun open(@Suppress("UNUSED_PARAMETER") sampleRate: Int, @Suppress("UNUSED_PARAMETER") channels: Int): PcmOutput? {
            if (failNextOpens > 0) {
                failNextOpens--
                return null
            }
            onOpen?.invoke()
            val current = openOutputs.incrementAndGet()
            totalOpens.incrementAndGet()
            while (true) {
                val max = maxConcurrentOutputs.get()
                if (current <= max || maxConcurrentOutputs.compareAndSet(max, current)) break
            }
            val closed = AtomicBoolean(false)
            val writtenHere = AtomicInteger(0)
            return object : PcmOutput {
                override fun write(samples: FloatArray, count: Int): Boolean {
                    if (writeDelayMs > 0) Thread.sleep(writeDelayMs)
                    writes.incrementAndGet()
                    return writtenHere.incrementAndGet() <= failAfterWrites
                }

                override fun close() {
                    if (closed.compareAndSet(false, true)) {
                        openOutputs.decrementAndGet()
                        totalCloses.incrementAndGet()
                    }
                }
            }
        }
    }

    private class FakeLiveInput(
        private val warningValue: LiveWarning? = null,
        private val pcmTracker: FakePcmTracker? = null
    ) : LiveInput {
        val starts = AtomicInteger(0)
        val stops = AtomicInteger(0)
        val chainUpdates = AtomicInteger(0)
        val overlapWithPcm = AtomicInteger(0)
        val duplicateOpens = AtomicInteger(0)
        val lastChain = AtomicReference<List<EffectSlot>?>(null)

        @Volatile var open = false
        @Volatile var streamActive = false
        @Volatile var nextStartResult = LiveStart.Started
        @Volatile var startDelayMs = 0L
        @Volatile var stopDelayMs = 0L
        @Volatile var startGate: CompletableDeferred<Unit>? = null

        override fun warning(): LiveWarning? = warningValue

        override val isActive: Boolean get() = open && streamActive

        override suspend fun setChain(chain: List<EffectSlot>?) {
            chainUpdates.incrementAndGet()
            lastChain.set(chain)
        }

        override suspend fun start(): LiveStart {
            if (pcmTracker != null && pcmTracker.openOutputs.get() > 0) overlapWithPcm.incrementAndGet()
            if (open) duplicateOpens.incrementAndGet()
            startGate?.await()
            if (startDelayMs > 0) delay(startDelayMs)
            val result = nextStartResult
            if (result == LiveStart.Started) {
                open = true
                streamActive = true
                starts.incrementAndGet()
            }
            return result
        }

        override suspend fun stop() {
            if (!open) return
            if (stopDelayMs > 0) delay(stopDelayMs)
            open = false
            streamActive = false
            stops.incrementAndGet()
        }
    }

    private suspend fun waitUntil(timeoutMs: Long = 2000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) delay(10)
        assertTrue("Condition not met within $timeoutMs ms", condition())
    }

    @Test
    fun loopPlayerNeverOverlapsOutputsAcrossRapidPlayStopCycles() = runBlocking {
        val tracker = FakePcmTracker().apply { writeDelayMs = 5 }
        val player = LoopPlayer(tracker::open)
        repeat(15) { i ->
            player.play(sampleLoop)
            if (i % 2 == 0) delay(3)
            player.stop()
        }
        player.awaitStopped()
        assertEquals("never more than one open output", 1, tracker.maxConcurrentOutputs.get().coerceAtLeast(1))
        assertTrue("at most one concurrent output", tracker.maxConcurrentOutputs.get() <= 1)
        assertEquals("all opened outputs closed", tracker.totalOpens.get(), tracker.totalCloses.get())
        assertEquals(0, tracker.openOutputs.get())
        assertFalse(player.isPlaying)
    }

    @Test
    fun loopPlayerRecoversAfterOpenFailureWithoutExplicitStop() = runBlocking {
        val tracker = FakePcmTracker().apply { failNextOpens = 1 }
        val player = LoopPlayer(tracker::open)
        player.play(sampleLoop)
        waitUntil { !player.isPlaying }
        // Switching to another effect calls play() without stop(): must open a fresh output.
        player.play(sampleLoop)
        waitUntil { tracker.writes.get() > 0 }
        assertEquals(1, tracker.totalOpens.get())
        player.stop()
        player.awaitStopped()
        assertEquals(0, tracker.openOutputs.get())
    }

    @Test
    fun loopPlayerStopsCleanlyOnWriteErrorAndRecovers() = runBlocking {
        val tracker = FakePcmTracker().apply { failAfterWrites = 2 }
        val player = LoopPlayer(tracker::open)
        player.play(sampleLoop)
        waitUntil { !player.isPlaying && tracker.openOutputs.get() == 0 }
        assertEquals(1, tracker.totalCloses.get())
        tracker.failAfterWrites = Int.MAX_VALUE
        player.play(sampleLoop)
        waitUntil { tracker.totalOpens.get() == 2 }
        player.stop()
        player.awaitStopped()
        assertEquals(0, tracker.openOutputs.get())
    }

    @Test
    fun liveSwitchBetweenEffectsReusesOpenStreamSeamlessly() = runBlocking {
        val scope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val fakeInput = FakeLiveInput(warningValue = LiveWarning.Speaker)
        val audition = EffectAudition(
            scope = scope,
            source = SampleAuditionSource,
            player = LoopPlayer { _, _ -> null },
            liveInput = { fakeInput },
            renderChain = { sampleLoop },
            prepareSample = { true }
        )
        val chainA = toneChain(3f)
        val chainB = reverbChain()

        audition.toggleLive("A", chainA, emptyList())
        assertEquals(LiveWarning.Speaker, audition.pendingWarning)
        audition.confirmLiveWarning()
        audition.awaitLiveIdle()
        assertEquals("A", audition.live)
        assertEquals(1, fakeInput.starts.get())
        assertEquals(0, fakeInput.stops.get())
        assertEquals(chainA, fakeInput.lastChain.get())

        // Option A: switching directly to B reuses the open stream with no second warning and no reopen.
        audition.toggleLive("B", chainB, emptyList())
        audition.awaitLiveIdle()
        assertNull(audition.pendingWarning)
        assertEquals("B", audition.live)
        assertEquals(1, fakeInput.starts.get())
        assertEquals(0, fakeInput.stops.get())
        assertEquals(0, fakeInput.duplicateOpens.get())
        assertEquals(chainB, fakeInput.lastChain.get())

        audition.stop()
        audition.awaitLiveIdle()
        assertNull(audition.live)
        assertEquals(1, fakeInput.stops.get())
        assertFalse(fakeInput.open)
        scope.cancel()
    }

    @Test
    fun rapidWildSwitchingBetweenClipAndLiveNeverOverlapsStreams() = runBlocking {
        val scope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val pcmTracker = FakePcmTracker().apply { writeDelayMs = 4 }
        val fakeInput = FakeLiveInput(pcmTracker = pcmTracker).apply {
            startDelayMs = 10
            stopDelayMs = 10
        }
        val overlapOnPcmOpen = AtomicInteger(0)
        pcmTracker.onOpen = { if (fakeInput.open) overlapOnPcmOpen.incrementAndGet() }

        val player = LoopPlayer(pcmTracker::open)
        val audition = EffectAudition(
            scope = scope,
            source = SampleAuditionSource,
            player = player,
            liveInput = { fakeInput },
            renderChain = { sampleLoop },
            prepareSample = { true }
        )

        val chains = listOf(toneChain(1f), toneChain(2f), reverbChain(), toneChain(-3f))
        repeat(8) { round ->
            val a = "effect-$round-a"
            val b = "effect-$round-b"
            audition.toggle(a, chains[round % chains.size], emptyList())
            delay(5)
            audition.toggleLive(a, chains[round % chains.size], emptyList())
            delay(5)
            audition.toggleLive(b, chains[(round + 1) % chains.size], emptyList())
            delay(5)
            audition.toggle(b, chains[(round + 1) % chains.size], emptyList())
            delay(5)
        }
        audition.stop()
        audition.awaitLiveIdle()
        player.awaitStopped()

        assertEquals("Live must never open while Clip output is open", 0, fakeInput.overlapWithPcm.get())
        assertEquals("Clip output must never open while Live is open", 0, overlapOnPcmOpen.get())
        assertEquals("Live must never call start() while already open", 0, fakeInput.duplicateOpens.get())
        assertEquals("Every live start must be stopped", fakeInput.starts.get(), fakeInput.stops.get())
        assertFalse(fakeInput.open)
        assertEquals(0, pcmTracker.openOutputs.get())
        assertNull(audition.live)
        assertNull(audition.playing)
        scope.cancel()
    }

    @Test
    fun stopDuringInFlightLiveStartClosesStreamEvenAfterScopeCancelled() = runBlocking {
        val uiScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val gate = CompletableDeferred<Unit>()
        val fakeInput = FakeLiveInput().apply { startGate = gate }
        val audition = EffectAudition(
            scope = uiScope,
            source = SampleAuditionSource,
            player = LoopPlayer { _, _ -> null },
            liveInput = { fakeInput },
            renderChain = { sampleLoop },
            prepareSample = { true }
        )

        audition.toggleLive("A", toneChain(2f), emptyList())
        delay(20)
        // Simulate leaving the screen while Live is still opening.
        audition.stop()
        uiScope.cancel()
        gate.complete(Unit)
        audition.awaitLiveIdle()

        assertEquals(1, fakeInput.starts.get())
        assertEquals(1, fakeInput.stops.get())
        assertFalse(fakeInput.open)
    }

    @Test
    fun unexpectedLiveStreamDropCleansUpAndAllowsRestart() = runBlocking {
        val scope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val fakeInput = FakeLiveInput()
        val audition = EffectAudition(
            scope = scope,
            source = SampleAuditionSource,
            player = LoopPlayer { _, _ -> null },
            liveInput = { fakeInput },
            renderChain = { sampleLoop },
            prepareSample = { true }
        )

        audition.toggleLive("A", toneChain(2f), emptyList())
        audition.awaitLiveIdle()
        assertTrue(fakeInput.open)
        assertEquals("A", audition.live)

        // Simulate Oboe onErrorBeforeClose / miniaudio onDeviceLost.
        fakeInput.streamActive = false
        waitUntil { !fakeInput.open && audition.live == null && audition.liveMessage != null }
        assertEquals(1, fakeInput.stops.get())

        // Starting Live again on another effect must succeed cleanly.
        audition.toggleLive("B", reverbChain(), emptyList())
        audition.awaitLiveIdle()
        assertEquals("B", audition.live)
        assertNull(audition.liveMessage)
        assertTrue(fakeInput.open)
        assertEquals(2, fakeInput.starts.get())

        audition.stop()
        audition.awaitLiveIdle()
        assertFalse(fakeInput.open)
        scope.cancel()
    }

    @Test
    fun failedLiveStartLeavesCleanStateForRetry() = runBlocking {
        val scope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val fakeInput = FakeLiveInput().apply { nextStartResult = LiveStart.Failed }
        val audition = EffectAudition(
            scope = scope,
            source = SampleAuditionSource,
            player = LoopPlayer { _, _ -> null },
            liveInput = { fakeInput },
            renderChain = { sampleLoop },
            prepareSample = { true }
        )

        audition.toggleLive("A", toneChain(2f), emptyList())
        audition.awaitLiveIdle()
        waitUntil { audition.live == null && audition.liveMessage != null }
        assertFalse(fakeInput.open)

        fakeInput.nextStartResult = LiveStart.Started
        audition.toggleLive("A", toneChain(2f), emptyList())
        audition.awaitLiveIdle()
        assertEquals("A", audition.live)
        assertNull(audition.liveMessage)
        assertTrue(fakeInput.open)

        audition.stop()
        audition.awaitLiveIdle()
        assertFalse(fakeInput.open)
        scope.cancel()
    }
}
