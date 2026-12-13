package com.martensening.my_audio.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * The device's saved effect chain presets in `chains.json` next to `library.json`. Shared by tracks,
 * the empty record track and the master, and included in Android cloud backup and device transfer.
 */
class ChainPresetLibrary(private val file: File) {
    private var documentUnknown = UnknownFields.NONE
    private val _presets = MutableStateFlow(load())
    val presets: StateFlow<List<ChainPreset>> = _presets.asStateFlow()

    /** Finds a preset by [name] (case-insensitive, trimmed), or null if absent. */
    fun find(name: String): ChainPreset? {
        val key = name.trim()
        if (key.isEmpty()) return null
        return _presets.value.firstOrNull { it.name.equals(key, ignoreCase = true) }
    }

    /**
     * Saves [chain] under [name], replacing an existing preset with the same name (case-insensitively).
     * Ignores blank names or empty chains. Returns the stored preset, or null if rejected.
     */
    @Synchronized
    fun save(name: String, chain: List<EffectSlot>): ChainPreset? {
        val trimmed = name.trim()
        val slots = chain.take(EffectSlot.MAX_PER_CHAIN)
        if (trimmed.isEmpty() || slots.isEmpty()) return null
        val existing = find(trimmed)
        val preset = ChainPreset(trimmed, slots, existing?.unknown ?: UnknownFields.NONE)
        val next = (_presets.value.filterNot { it.name.equals(trimmed, ignoreCase = true) } + preset)
            .sortedBy { it.name.lowercase() }
        write(next)
        return preset
    }

    /**
     * Renames [oldName] to [newName]. Returns false if [newName] is blank, [oldName] does not exist,
     * or another preset already uses [newName] (case-insensitively).
     */
    @Synchronized
    fun rename(oldName: String, newName: String): Boolean {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return false
        val target = find(oldName) ?: return false
        val collision = find(trimmed)
        if (collision != null && !collision.name.equals(target.name, ignoreCase = true)) return false
        val updated = target.copy(name = trimmed)
        val next = (_presets.value.filterNot { it.name.equals(target.name, ignoreCase = true) } + updated)
            .sortedBy { it.name.lowercase() }
        write(next)
        return true
    }

    /** Deletes the preset named [name] (case-insensitively); existing projects keep their effects. */
    @Synchronized
    fun remove(name: String) {
        val next = _presets.value.filterNot { it.name.equals(name.trim(), ignoreCase = true) }
        if (next.size == _presets.value.size) return
        write(next)
    }

    private fun load(): List<ChainPreset> = try {
        if (!file.isFile) emptyList()
        else {
            val document = ChainPresetJson.decode(file.readText())
            documentUnknown = document.unknown
            document.presets.sortedBy { it.name.lowercase() }
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun write(list: List<ChainPreset>) {
        _presets.value = list
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(ChainPresetJson.encode(ChainPresetDocument(list, documentUnknown)))
        if (!temp.renameTo(file)) {
            file.delete()
            temp.renameTo(file)
        }
    }

    companion object {
        const val FILE_NAME = "chains.json"
        private val instances = mutableMapOf<String, ChainPresetLibrary>()

        /** The app-wide preset store below [root], next to `library.json`. */
        @Synchronized
        fun forRoot(root: File): ChainPresetLibrary =
            instances.getOrPut(root.absolutePath) { ChainPresetLibrary(File(root, FILE_NAME)) }
    }
}
