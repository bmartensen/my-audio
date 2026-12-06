package com.martensening.my_audio.audio

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/**
 * Starts and stops of Play and Record with their reason and stream details, kept on the device so an unexpected stop
 * can be traced afterwards, also in release builds. Writes in the background; does nothing until [open] is called.
 */
object TransportLog {
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "TransportLog").apply { isDaemon = true } }
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    @Volatile
    private var log: RotatingLog? = null

    @Volatile
    private var header: String? = null

    /** Logs to `transport.log` in [dir]; [header] (app version, system) precedes the first entry of this run. */
    fun open(dir: File, header: String) {
        if (log != null) return
        log = RotatingLog(File(dir, FILE_NAME))
        this.header = header
    }

    fun write(event: String) {
        val target = log ?: return
        val line = "${LocalDateTime.now().format(time)} $event"
        writer.execute {
            header?.let {
                target.append("${LocalDateTime.now().format(time)} --- $it")
                header = null
            }
            target.append(line)
        }
    }

    const val FILE_NAME = "transport.log"
}

/**
 * Appends lines to [file]; beyond [maxBytes] the file becomes `<name>.1` (replacing the older one), so at most twice
 * [maxBytes] stay on the device. Errors are ignored: the log must never disturb a take.
 */
class RotatingLog(private val file: File, private val maxBytes: Long = 256 * 1024L) {
    val previous: File get() = File(file.parentFile, "${file.name}.1")

    fun append(line: String) {
        try {
            file.parentFile?.mkdirs()
            if (file.length() > maxBytes) {
                previous.delete()
                file.renameTo(previous)
            }
            file.appendText(line + "\n")
        } catch (_: Exception) {
        }
    }
}
