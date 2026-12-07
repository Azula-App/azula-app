package dev.azula.vmhost

import java.io.File

/**
 * The "Open job ports on this phone" setting, in the state directory: written by the UI process,
 * read by `:vmhost` at boot and again whenever the file changes (a `FileObserver` there). Absent
 * means on.
 */
internal object OpenJobPortsFile {
    const val NAME = "open-job-ports"

    fun write(dir: File, on: Boolean) {
        dir.mkdirs()
        val tmp = File(dir, "$NAME.tmp")
        tmp.writeText(if (on) "on" else "off")
        tmp.renameTo(File(dir, NAME))
    }

    fun read(dir: File): Boolean = runCatching { File(dir, NAME).readText().trim() != "off" }.getOrDefault(true)
}
