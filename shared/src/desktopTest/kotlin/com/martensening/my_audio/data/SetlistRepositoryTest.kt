package com.martensening.my_audio.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SetlistRepositoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val projects by lazy { ProjectRepository(folder.root) }
    private val setlists get() = projects.setlists

    @Test
    fun storesSetlistsInOwnFilesNewestFirst() {
        val older = setlists.create("Older", nowMillis = 1_000)
        setlists.create("Newer", nowMillis = 2_000)
        val same = setlists.create("Same time", nowMillis = 1_000)

        assertTrue(folder.root.resolve("setlists/${older.id}.json").isFile)
        assertEquals(1_001L, same.id)
        assertEquals(listOf("Newer", "Older", "Same time").sorted(), setlists.list().map { it.name }.sorted())
        assertEquals("Newer", setlists.list().first().name)
    }

    @Test
    fun keepsOrderAndDuplicatesAndRenames() {
        val setlist = setlists.create("Gig", nowMillis = 1_000)
        setlists.addSong(setlist.id, 7)
        setlists.addSong(setlist.id, 8)
        setlists.addSong(setlist.id, 7)
        setlists.rename(setlist.id, "Gig 2")

        val loaded = setlists.load(setlist.id)!!
        assertEquals("Gig 2", loaded.name)
        assertEquals(listOf(7L, 8L, 7L), loaded.projectIds)

        setlists.setSongs(setlist.id, loaded.songs.reversed().drop(1))
        assertEquals(listOf(8L, 7L), setlists.load(setlist.id)!!.projectIds)
    }

    @Test
    fun deletingAProjectRemovesItsEntries() {
        val a = projects.create("A", 48_000, nowMillis = 1_000)
        val b = projects.create("B", 48_000, nowMillis = 2_000)
        val first = setlists.create("First", nowMillis = 3_000)
        val second = setlists.create("Second", nowMillis = 4_000)
        listOf(a.id, b.id, a.id).forEach { setlists.addSong(first.id, it) }
        setlists.addSong(second.id, b.id)

        projects.delete(a.id)

        assertEquals(listOf(b.id), setlists.load(first.id)!!.projectIds)
        assertEquals(listOf(b.id), setlists.load(second.id)!!.projectIds)
    }

    @Test
    fun deleteRemovesOnlyTheSetlist() {
        val project = projects.create("A", 48_000, nowMillis = 1_000)
        val setlist = setlists.create("Gig", nowMillis = 2_000)
        setlists.addSong(setlist.id, project.id)

        setlists.delete(setlist.id)

        assertNull(setlists.load(setlist.id))
        assertEquals(listOf("A"), projects.list().map { it.name })
    }

    @Test
    fun keepsFieldsOfNewerVersions() {
        val text = """
            {
              "version": 1, "id": 5, "name": "Gig", "createdAtMillis": 5, "venue": "Club",
              "songs": [ { "projectId": 1, "transpose": 2 }, { "projectId": 2 }, { "other": true } ]
            }
        """.trimIndent()
        val setlist = SetlistJson.decode(text)
        assertEquals(listOf(1L, 2L), setlist.projectIds)

        val again = SetlistJson.decode(SetlistJson.encode(setlist))
        assertEquals(setlist, again)
        val written = SetlistJson.encode(setlist)
        assertTrue(written.contains("\"venue\": \"Club\""))
        assertTrue(written.contains("\"transpose\": 2"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNewerFormatVersions() {
        SetlistJson.decode("""{ "version": 2, "id": 1, "name": "x", "songs": [] }""")
    }
}
