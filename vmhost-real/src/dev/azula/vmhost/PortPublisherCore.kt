package dev.azula.vmhost

/** One listening socket the guest worker reports in a `ports` frame. */
internal data class GuestPort(
    val port: Int,
    val addr: String,
    val inode: Long,
    val pid: Int? = null,
    val cmd: String? = null,
    val job: String? = null,
)

/**
 * What the phone says about one guest port: [text] is the notification's line, and [canOpen] is
 * whether **Open** is offered (not when the phone's port is taken or couldn't be bound).
 */
internal data class PortNote(val port: Int, val text: String, val canOpen: Boolean)

/**
 * The decisions behind phone localhost (compute-guest-ports D5), with no sockets or Android in
 * it: given successive `ports` snapshots, the user's **Close** taps and the setting, which phone
 * ports to open and close and which notifications to show. [PortPublisher] feeds it and owns the
 * threads; [Binder] and [Notifier] are where it touches the world.
 *
 * Every method is synchronized: snapshots come from the watch thread, **Close** from the main
 * thread, the setting from a file observer.
 */
internal class PortPublisherCore(
    private val binder: Binder,
    private val notifier: Notifier,
    private val log: (String) -> Unit = {},
) {
    enum class BindResult { OK, IN_USE, FAILED }

    interface Binder {
        /** Listens on [host] (a literal `127.0.0.1` or `::1`) at [port]; accepted connections are the binder's business. */
        fun bind(host: String, port: Int): BindResult

        /** Closes everything listening for [port], and the connections it carried. */
        fun unbind(port: Int)
    }

    interface Notifier {
        fun show(note: PortNote)
        fun cancel(port: Int)
    }

    /** A guest port this core has acted on: [opened] is false when the phone's port was taken or unbindable. */
    private class Slot(val inodes: Set<Long>, val opened: Boolean, val note: PortNote)

    private val slots = HashMap<Int, Slot>()
    private val suppressed = HashSet<Pair<Int, Long>>()
    private var enabled = true

    /** The phone ports currently open (for tests and logs). */
    @Synchronized fun openPorts(): Set<Int> = slots.filterValues { it.opened }.keys.toSortedSet()

    /** Handles one full `ports` listing. */
    @Synchronized fun onSnapshot(entries: List<GuestPort>) {
        if (!enabled) return
        // A suppression lasts until its listener goes away; a new one on the same port has a new inode.
        val live = entries.map { it.port to it.inode }.toSet()
        suppressed.retainAll(live)

        val groups = entries.filter { it.port in MIN_PORT..MAX_PORT }.groupBy { it.port }
        for (port in slots.keys - groups.keys) closePort(port)
        for ((port, es) in groups) {
            val inodes = es.map { it.inode }.toSet()
            val prev = slots[port]
            if (inodes.all { (port to it) in suppressed }) {
                if (prev != null) closePort(port)
                continue
            }
            val label = label(es)
            when {
                prev == null -> open(port, inodes, label)
                prev.inodes == inodes -> {}
                // The server restarted between two snapshots: a phone port that is open stays open.
                prev.opened -> {
                    val note = PortNote(port, openText(port, label), canOpen = true)
                    slots[port] = Slot(inodes, true, note)
                    if (note != prev.note) notifier.show(note)
                }
                // It wasn't openable: a new listener is a reason to try again.
                else -> { closePort(port); open(port, inodes, label) }
            }
        }
    }

    /** **Close**: closes [port] on the phone until the guest listener(s) now on it go away. */
    @Synchronized fun suppress(port: Int) {
        val slot = slots[port] ?: return
        for (inode in slot.inodes) suppressed += port to inode
        log("port $port closed by the user")
        closePort(port)
    }

    /** The setting. Off closes everything and ignores snapshots until it is on again. */
    @Synchronized fun setEnabled(on: Boolean) {
        if (on == enabled) return
        enabled = on
        if (!on) {
            closeAll()
            suppressed.clear()
        }
    }

    /** The watch ended (worker restart, VM stop): nothing is known about the guest, so nothing stays open. */
    @Synchronized fun onWatchDropped() = closeAll()

    @Synchronized fun closeAll() {
        for (port in slots.keys.toList()) closePort(port)
    }

    private fun open(port: Int, inodes: Set<Long>, label: String) {
        val note: PortNote
        val opened: Boolean
        when (binder.bind("127.0.0.1", port)) {
            BindResult.OK -> {
                // Browsers try both; a missing ::1 listener costs nothing.
                val v6 = binder.bind("::1", port)
                if (v6 != BindResult.OK) log("port $port: no ::1 listener ($v6)")
                opened = true
                note = PortNote(port, openText(port, label), canOpen = true)
            }
            BindResult.IN_USE -> {
                opened = false
                note = PortNote(port, "localhost:$port is in use on this phone$label", canOpen = false)
            }
            BindResult.FAILED -> {
                opened = false
                note = PortNote(port, "localhost:$port couldn't be opened on this phone$label", canOpen = false)
            }
        }
        slots[port] = Slot(inodes, opened, note)
        notifier.show(note)
    }

    private fun closePort(port: Int) {
        slots.remove(port)
        binder.unbind(port)
        notifier.cancel(port)
    }

    private fun openText(port: Int, label: String) = "localhost:$port$label"

    /** ` · python3 -m http.server (j_f858…)`, from whichever entries know their command and job. */
    private fun label(es: List<GuestPort>): String {
        val cmd = es.firstNotNullOfOrNull { it.cmd?.trim()?.takeIf(String::isNotEmpty) }?.let { if (it.length > MAX_CMD) it.take(MAX_CMD - 1) + "…" else it }
        val job = es.firstNotNullOfOrNull { it.job?.takeIf(String::isNotEmpty) }?.let { if (it.length > JOB_SHOWN) it.take(JOB_SHOWN) + "…" else it }
        return buildString {
            if (cmd != null) append(" · ").append(cmd)
            if (job != null) append(if (cmd != null) " (" else " · (").append(job).append(')')
        }
    }

    companion object {
        /** Android apps can't bind below this. */
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
        private const val MAX_CMD = 60
        private const val JOB_SHOWN = 6 // `j_` and four hex digits
    }
}
