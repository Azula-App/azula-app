package dev.azula.vmhost

/**
 * Decides when hosting keeps the phone awake. Hosting used to hold its partial wake lock for as
 * long as it ran, so an idle host never let the phone suspend (compute-host-performance 3.5).
 * An asleep phone is still reachable: the relay pings each connected endpoint every 16 to 20 s,
 * and those pings and a client's packets wake it. Only the guest doing work needs the CPU, so the
 * lock is held:
 *
 *  - while the VM boots, until Ready (the first boot installs the tools against a deadline);
 *  - while the broker has a connection open to the guest worker ([Bridge]: every exec, attach,
 *    put, get and probe);
 *  - while the guest lists a running job, asked [recheckMs] apart (a detached job has no
 *    connection);
 *  - for [graceMs] after the last of those, so a session's next command finds the phone awake.
 *
 * If the guest can't be asked, the phone may sleep: a stuck guest must not keep it awake.
 *
 * Thread-safe. The lock, the job count and the timer are passed in, so every path is a unit test.
 */
internal class AwakeKeeper(
    private val lock: Lock,
    /** How many jobs the guest has running. Blocks; throws if the guest can't be asked. */
    private val runningJobs: () -> Int,
    private val scheduler: Scheduler,
    private val log: (String) -> Unit,
    private val graceMs: Long = GRACE_MS,
    private val recheckMs: Long = RECHECK_MS,
) {
    interface Lock {
        fun acquire()
        fun release()
    }

    fun interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit): Cancel
    }

    fun interface Cancel {
        fun cancel()
    }

    private val mon = Any()
    private var booting = false
    private var sessions = 0
    private var held = false
    private var closed = false
    /** Bumped by every event, so a check scheduled before it can't act after it. */
    private var gen = 0
    private var pending: Cancel? = null
    /** Running jobs the last check found, so the log says when that changes and not every time. */
    private var lastJobs = 0

    val isHeld: Boolean get() = synchronized(mon) { held }

    fun bootStarted() = synchronized(mon) {
        booting = true
        busy("booting")
    }

    fun bootDone() = synchronized(mon) {
        if (!booting) return@synchronized
        booting = false
        if (sessions == 0) idleIn(graceMs)
    }

    fun sessionOpened() = synchronized(mon) {
        sessions++
        busy("a client is using the guest")
    }

    fun sessionClosed() = synchronized(mon) {
        if (sessions > 0) sessions--
        if (sessions == 0 && !booting) idleIn(graceMs)
    }

    /** Hosting stopped: release for good. Later events do nothing. */
    fun close() = synchronized(mon) {
        closed = true
        cancelPending()
        setHeld(false, "hosting stopped")
    }

    private fun busy(why: String) {
        gen++
        cancelPending()
        setHeld(true, why)
    }

    private fun idleIn(delayMs: Long) {
        if (closed) return
        cancelPending()
        val g = ++gen
        pending = scheduler.schedule(delayMs) { check(g) }
    }

    private fun stale(g: Int) = closed || g != gen || booting || sessions > 0

    /** On the scheduler's thread: the grace or a recheck is up. */
    private fun check(g: Int) {
        synchronized(mon) { if (stale(g)) return }
        // Outside the monitor: this blocks on the guest, and a new session must not wait for it.
        val jobs = try {
            runningJobs()
        } catch (e: Exception) {
            log("couldn't ask the guest for its jobs (${e.message ?: e}); letting the phone sleep")
            0
        }
        synchronized(mon) {
            if (stale(g)) return
            if (jobs != lastJobs) {
                if (jobs > 0) log("$jobs job(s) running in the guest; staying awake")
                lastJobs = jobs
            }
            if (jobs > 0) {
                pending = scheduler.schedule(recheckMs) { check(g) }
            } else {
                pending = null
                setHeld(false, "idle")
            }
        }
    }

    private fun cancelPending() {
        pending?.cancel()
        pending = null
    }

    private fun setHeld(want: Boolean, why: String) {
        if (want == held || (want && closed)) return
        held = want
        if (want) lock.acquire() else lock.release()
        log(if (want) "awake: $why" else "may sleep: $why")
    }

    companion object {
        /** After the last session or job, so a session's next command finds the phone awake. */
        const val GRACE_MS = 60_000L
        /** How often to ask the guest again while it has jobs running and no client is connected. */
        const val RECHECK_MS = 30_000L
    }
}
