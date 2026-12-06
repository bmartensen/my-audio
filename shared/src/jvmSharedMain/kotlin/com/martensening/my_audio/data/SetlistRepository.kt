package com.martensening.my_audio.data

import java.io.File

/**
 * Stores each setlist as one file, `<root>/setlists/<setlist-id>.json`. Setlists only refer to projects by id; the
 * repository of the projects removes those references when a project is deleted ([removeProject]).
 */
class SetlistRepository(root: File) {
    private val dir = File(root, "setlists")

    @Synchronized
    fun list(): List<Setlist> =
        dir.listFiles { file -> file.isFile && file.name.endsWith(EXTENSION) }
            ?.mapNotNull { load(it.name.removeSuffix(EXTENSION).toLongOrNull() ?: return@mapNotNull null) }
            ?.sortedByDescending { it.createdAtMillis }
            .orEmpty()

    @Synchronized
    fun load(id: Long): Setlist? {
        val file = file(id)
        if (!file.isFile) return null
        return runCatching { SetlistJson.decode(file.readText()) }.getOrNull()
    }

    @Synchronized
    fun create(name: String, nowMillis: Long): Setlist {
        var id = nowMillis
        while (file(id).exists()) id++
        return Setlist(id = id, name = name, createdAtMillis = nowMillis).also(::save)
    }

    @Synchronized
    fun rename(id: Long, name: String): Setlist? = update(id) { it.copy(name = name) }

    /** Replaces the songs, e.g. after reordering or removing entries. */
    @Synchronized
    fun setSongs(id: Long, songs: List<SetlistSong>): Setlist? = update(id) { it.copy(songs = songs) }

    @Synchronized
    fun addSong(id: Long, projectId: Long): Setlist? = update(id) { it.copy(songs = it.songs + SetlistSong(projectId)) }

    @Synchronized
    fun delete(id: Long) {
        file(id).delete()
    }

    /** Removes every entry of a deleted project from all setlists. */
    @Synchronized
    fun removeProject(projectId: Long) {
        for (setlist in list()) {
            if (setlist.songs.none { it.projectId == projectId }) continue
            save(setlist.copy(songs = setlist.songs.filter { it.projectId != projectId }))
        }
    }

    private fun update(id: Long, change: (Setlist) -> Setlist): Setlist? = load(id)?.let(change)?.also(::save)

    private fun file(id: Long) = File(dir, "$id$EXTENSION")

    private fun save(setlist: Setlist) {
        dir.mkdirs()
        // Write-then-rename keeps the previous state if the app dies mid-write.
        val temp = File(dir, "${setlist.id}$EXTENSION.tmp")
        temp.writeText(SetlistJson.encode(setlist))
        val target = file(setlist.id)
        if (!temp.renameTo(target)) {
            target.delete()
            temp.renameTo(target)
        }
    }

    companion object {
        private const val EXTENSION = ".json"

        /** The app-wide setlists below [root], next to the projects of [ProjectRepository.forRoot]. */
        fun forRoot(root: File): SetlistRepository = ProjectRepository.forRoot(root).setlists
    }
}
