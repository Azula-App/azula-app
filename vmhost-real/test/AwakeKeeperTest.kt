package dev.azula.vmhost

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The phone stays awake only while the guest has work, and a little after. */
class AwakeKeeperTest {
    private class FakeLock : AwakeKeeper.Lock {
        var held = false
        var acquires = 0
        override fun acquire() { held = true; acquires++ }
        override fun release() { held = false }
    }

    /** A manual clock: [advance] runs what's due, in order. */
    private class FakeTimer : AwakeKeeper.Scheduler {
        var now = 0L
        private val tasks = mutableListOf<Triple<Long, () -> Unit, BooleanArray>>()
        override fun schedule(delayMs: Long, task: () -> Unit): AwakeKeeper.Cancel {
            val cancelled = BooleanArray(1)
            tasks += Triple(now + delayMs, task, cancelled)
            return AwakeKeeper.Cancel { cancelled[0] = true }
        }
        fun pending() = tasks.count { !it.third[0] }
        fun advance(ms: Long) {
            val until = now + ms
            while (true) {
                val next = tasks.filter { !it.third[0] && it.first <= until }.minByOrNull { it.first } ?: break
                tasks.remove(next)
                now = next.first
                next.second()
            }
            now = until
        }
    }

    private val lock = FakeLock()
    private val timer = FakeTimer()
    private var jobs: () -> Int = { 0 }
    private val logs = mutableListOf<String>()
    private val k = AwakeKeeper(lock, { jobs() }, timer, { logs += it }, graceMs = 60_000, recheckMs = 30_000)

    private fun ready() {
        k.bootStarted()
        k.bootDone()
    }

    @Test
    fun awakeWhileBooting() {
        k.bootStarted()
        timer.advance(10 * 60_000)
        assertTrue(lock.held, "a boot (and the first boot's tools) runs awake to the end")
    }

    @Test
    fun idleHostSleepsAfterTheGrace() {
        ready()
        timer.advance(59_999)
        assertTrue(lock.held)
        timer.advance(1)
        assertFalse(lock.held)
        assertEquals(0, timer.pending(), "nothing left to wake for")
    }

    @Test
    fun sessionHoldsAndTheGraceRestartsWhenItEnds() {
        ready()
        timer.advance(70_000)
        assertFalse(lock.held)
        k.sessionOpened()
        assertTrue(lock.held, "at once, not on a timer")
        timer.advance(10 * 60_000)
        assertTrue(lock.held, "a long exec keeps it")
        k.sessionClosed()
        timer.advance(59_000)
        assertTrue(lock.held)
        timer.advance(1_000)
        assertFalse(lock.held)
    }

    @Test
    fun overlappingSessionsHoldUntilTheLastEnds() {
        ready()
        k.sessionOpened()
        k.sessionOpened()
        k.sessionClosed()
        timer.advance(120_000)
        assertTrue(lock.held)
        k.sessionClosed()
        timer.advance(60_000)
        assertFalse(lock.held)
    }

    @Test
    fun aNewSessionInTheGraceCancelsTheCheck() {
        ready()
        k.sessionOpened()
        k.sessionClosed()
        timer.advance(30_000)
        k.sessionOpened()
        timer.advance(60_000)
        assertTrue(lock.held, "the earlier check must not act on the new session")
        k.sessionClosed()
        timer.advance(60_000)
        assertFalse(lock.held)
    }

    @Test
    fun detachedJobKeepsItAwakeUntilItEnds() {
        ready()
        var running = 1
        jobs = { running }
        timer.advance(60_000)
        assertTrue(lock.held, "a job runs with nobody connected")
        timer.advance(30_000 * 5)
        assertTrue(lock.held)
        running = 0
        timer.advance(30_000)
        assertFalse(lock.held)
        assertEquals(0, timer.pending())
        assertEquals(1, logs.count { "job(s) running" in it }, "said once, not every recheck: $logs")
    }

    @Test
    fun guestThatCantBeAskedLetsThePhoneSleep() {
        ready()
        jobs = { throw IOException("Try again") }
        timer.advance(60_000)
        assertFalse(lock.held)
        assertTrue(logs.any { "couldn't ask" in it })
    }

    @Test
    fun sessionDuringBootDoesNotEndTheBootHold() {
        k.bootStarted()
        k.sessionOpened()
        k.sessionClosed()
        timer.advance(10 * 60_000)
        assertTrue(lock.held)
        k.bootDone()
        timer.advance(60_000)
        assertFalse(lock.held)
    }

    @Test
    fun closeReleasesAndLaterEventsDoNothing() {
        ready()
        k.sessionOpened()
        k.close()
        assertFalse(lock.held)
        val before = lock.acquires
        k.sessionOpened() // a bridge thread finishing after Stop
        k.sessionClosed()
        timer.advance(10 * 60_000)
        assertFalse(lock.held)
        assertEquals(before, lock.acquires)
    }

    // ---- WorkerJobs: the guest's job_list ----

    private fun frame(header: String): ByteArray {
        val h = header.encodeToByteArray()
        return ByteBuffer.allocate(8 + h.size).putInt(h.size).putInt(0).put(h).array()
    }

    @Test
    fun requestIsAJobsFrameForEveryOwner() {
        val d = DataInputStream(ByteArrayInputStream(WorkerJobs.request()))
        val h = ByteArray(d.readInt()).also { assertEquals(0, d.readInt()); d.readFully(it) }
        assertEquals("""{"t":"jobs","owner":"*"}""", h.decodeToString())
    }

    @Test
    fun countsOnlyRunningJobs() {
        val reply = frame(
            """{"t":"job_list","jobs":[{"job":"a","state":"running"},{"job":"b","state":"exited","code":0},""" +
                """{"job":"c","state":"running"},{"job":"d","state":"interrupted"}]}""",
        )
        assertEquals(2, WorkerJobs.runningIn(ByteArrayInputStream(reply)))
        assertEquals(0, WorkerJobs.runningIn(ByteArrayInputStream(frame("""{"t":"job_list","jobs":[]}"""))))
    }

    @Test
    fun errorsAndOddRepliesThrow() {
        assertFailsWith<IOException> { WorkerJobs.runningIn(ByteArrayInputStream(frame("""{"t":"error","code":"bad_request","msg":"owner is required"}"""))) }
        assertFailsWith<IOException> { WorkerJobs.runningIn(ByteArrayInputStream(frame("""{"t":"pong"}"""))) }
        assertFailsWith<IOException> { WorkerJobs.runningIn(ByteArrayInputStream(ByteArray(3))) }
    }
}
