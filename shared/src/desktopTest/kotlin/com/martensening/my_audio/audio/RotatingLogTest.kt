package com.martensening.my_audio.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RotatingLogTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun appendsLinesAndCreatesTheFolder() {
        val file = File(folder.root, "logs/transport.log")
        val log = RotatingLog(file)
        log.append("first")
        log.append("second")
        assertEquals(listOf("first", "second"), file.readLines())
    }

    @Test
    fun keepsOnePreviousFileBeyondTheLimit() {
        val file = File(folder.root, "transport.log")
        val log = RotatingLog(file, maxBytes = 10)
        log.append("0123456789")
        log.append("x")
        assertEquals(listOf("x"), file.readLines())
        assertEquals(listOf("0123456789"), log.previous.readLines())
        log.append("abcdefghij")
        log.append("y")
        assertEquals(listOf("y"), file.readLines())
        assertEquals(listOf("x", "abcdefghij"), log.previous.readLines())
        assertFalse(File(folder.root, "transport.log.2").exists())
        assertTrue(file.length() < 10)
    }
}
