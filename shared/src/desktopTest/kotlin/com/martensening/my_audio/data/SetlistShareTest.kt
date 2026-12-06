package com.martensening.my_audio.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetlistShareTest {
    @Test
    fun hostRecognisesOnlyTheLeaveMessage() {
        assertTrue(SetlistShare.isLeave(SetlistShare.leave()))
        assertFalse(SetlistShare.isLeave(SetlistShare.end()))
        assertFalse(SetlistShare.isLeave("not json".encodeToByteArray()))
    }

    @Test
    fun participantFollowsSongsNotesAndLine() {
        val receiver = SharedSetlistReceiver()
        receiver.receive(SetlistShare.songs("Gig", listOf("Opener", "Ballad"), current = 0, notesShown = false))
        assertEquals(listOf("Opener", "Ballad"), receiver.view.titles)
        assertFalse(receiver.view.notesShown)
        assertNull(receiver.view.notes)

        SetlistShare.notes(SharedNotes(3, "Opener", "Am  F\nla la", 20)).forEach { receiver.receive(it) }
        receiver.receive(SetlistShare.songs("Gig", listOf("Opener", "Ballad"), current = 0, notesShown = true))
        receiver.receive(SetlistShare.line(3, 4.5f))
        assertTrue(receiver.view.notesShown)
        assertEquals(SharedNotes(3, "Opener", "Am  F\nla la", 20), receiver.view.notes)
        assertEquals(4.5f, receiver.view.line)

        // A position of another song is late and ignored; the next song starts at its top.
        receiver.receive(SetlistShare.line(9, 7f))
        assertEquals(4.5f, receiver.view.line)
        SetlistShare.notes(SharedNotes(4, "Ballad", "C", 18)).forEach { receiver.receive(it) }
        assertEquals(0f, receiver.view.line)
        assertEquals("Ballad", receiver.view.notes?.title)

        receiver.receive(SetlistShare.end())
        assertTrue(receiver.view.ended)
    }

    @Test
    fun longNotesTravelInPartsBelowThePayloadLimit() {
        val text = buildString { repeat(3000) { append("Line $it: Gm7 ♯ 😀\n") } }
        val messages = SetlistShare.notes(SharedNotes(1, "Long", text, 18))
        assertTrue(messages.size > 1)
        assertTrue(messages.all { it.size < 32 * 1024 })
        val receiver = SharedSetlistReceiver()
        messages.forEach { receiver.receive(it) }
        assertEquals(text, receiver.view.notes?.text)
    }

    @Test
    fun partsNeverSplitASurrogatePair() {
        val text = "a" + "😀".repeat(SetlistShare.NOTES_PART_CHARS)
        val parts = SetlistShare.split(text)
        assertEquals(text, parts.joinToString(""))
        assertTrue(parts.all { it.isEmpty() || !it.last().isHighSurrogate() })
    }

    @Test
    fun ignoresBrokenAndUnknownMessages() {
        val receiver = SharedSetlistReceiver()
        receiver.receive(SetlistShare.songs("Gig", listOf("A"), 0, true))
        val before = receiver.view
        receiver.receive("not json".encodeToByteArray())
        receiver.receive("""{"t":"future","x":1}""".encodeToByteArray())
        receiver.receive("""{"t":"notes"}""".encodeToByteArray())
        assertEquals(before, receiver.view)
    }
}
