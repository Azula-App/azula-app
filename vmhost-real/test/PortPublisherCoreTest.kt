package dev.azula.vmhost

import dev.azula.vmhost.PortPublisherCore.BindResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.net.BindException
import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which phone ports open, close and get a notification, as the guest's listeners come and go. */
class PortPublisherCoreTest {
    private class FakeBinder : PortPublisherCore.Binder {
        val results = HashMap<Pair<String, Int>, BindResult>()
        val bound = linkedSetOf<Pair<String, Int>>()
        val attempts = mutableListOf<Pair<String, Int>>()
        override fun bind(host: String, port: Int): BindResult {
            attempts += host to port
            val r = results[host to port] ?: BindResult.OK
            if (r == BindResult.OK) bound += host to port
            return r
        }
        override fun unbind(port: Int) { bound.removeAll { it.second == port } }
    }

    private class FakeNotifier : PortPublisherCore.Notifier {
        val shown = linkedMapOf<Int, PortNote>()
        val log = mutableListOf<String>()
        override fun show(note: PortNote) { shown[note.port] = note; log += "show ${note.port}" }
        override fun cancel(port: Int) { shown.remove(port); log += "cancel $port" }
    }

    private val binder = FakeBinder()
    private val notifier = FakeNotifier()
    private val core = PortPublisherCore(binder, notifier)

    private fun gp(port: Int, inode: Long = port.toLong(), addr: String = "0.0.0.0", cmd: String? = null, job: String? = null) =
        GuestPort(port, addr, inode, 100, cmd, job)

    private fun phonePorts() = binder.bound.map { it.second }.toSortedSet()

    @Test fun `a new listener opens on IPv4 and IPv6 loopback at the same port`() {
        core.onSnapshot(listOf(gp(8080, cmd = "python3 -m http.server 8080", job = "j_f858c0de12345678")))
        assertEquals(setOf("127.0.0.1" to 8080, "::1" to 8080), binder.bound)
        val n = notifier.shown.getValue(8080)
        assertEquals("localhost:8080 · python3 -m http.server 8080 (j_f858…)", n.text)
        assertTrue(n.canOpen)
    }

    @Test fun `never binds anything else`() {
        core.onSnapshot(listOf(gp(8080), gp(9000, addr = "::")))
        assertTrue(binder.attempts.all { it.first == "127.0.0.1" || it.first == "::1" })
    }

    @Test fun `ports below 1024 are skipped`() {
        core.onSnapshot(listOf(gp(80), gp(1023), gp(1024), gp(8080)))
        assertEquals(setOf(1024, 8080), phonePorts())
        assertEquals(setOf(1024, 8080), notifier.shown.keys)
    }

    @Test fun `a v4 and a v6 entry for one port are one phone port`() {
        core.onSnapshot(listOf(gp(8080, 1, "0.0.0.0", cmd = "node"), gp(8080, 2, "::")))
        assertEquals(listOf("127.0.0.1" to 8080, "::1" to 8080), binder.attempts)
        assertEquals(setOf(8080), notifier.shown.keys)
        assertEquals("localhost:8080 · node", notifier.shown.getValue(8080).text)
    }

    @Test fun `an unchanged snapshot does nothing`() {
        val s = listOf(gp(8080))
        core.onSnapshot(s)
        val before = notifier.log.toList()
        core.onSnapshot(s)
        assertEquals(before, notifier.log)
        assertEquals(2, binder.attempts.size)
    }

    @Test fun `a listener that goes away closes its port and notification`() {
        core.onSnapshot(listOf(gp(8080), gp(9000)))
        core.onSnapshot(listOf(gp(9000)))
        assertEquals(setOf(9000), phonePorts())
        assertEquals(setOf(9000), notifier.shown.keys)
        core.onSnapshot(emptyList())
        assertTrue(binder.bound.isEmpty())
        assertTrue(notifier.shown.isEmpty())
    }

    @Test fun `a port taken on the phone says so and offers no Open`() {
        binder.results["127.0.0.1" to 8080] = BindResult.IN_USE
        core.onSnapshot(listOf(gp(8080, cmd = "python3 -m http.server", job = "j_abcdef0123456789")))
        val n = notifier.shown.getValue(8080)
        assertFalse(n.canOpen)
        assertEquals("localhost:8080 is in use on this phone · python3 -m http.server (j_abcd…)", n.text)
        assertTrue(binder.bound.isEmpty())
        assertEquals(emptySet(), core.openPorts())
        // It doesn't retry every second.
        core.onSnapshot(listOf(gp(8080)))
        assertEquals(1, binder.attempts.size)
    }

    @Test fun `a taken port is tried again when a new listener appears`() {
        binder.results["127.0.0.1" to 8080] = BindResult.IN_USE
        core.onSnapshot(listOf(gp(8080, inode = 1)))
        binder.results.clear()
        core.onSnapshot(listOf(gp(8080, inode = 2)))
        assertTrue(notifier.shown.getValue(8080).canOpen)
        assertEquals(setOf(8080), core.openPorts())
    }

    @Test fun `an IPv6 loopback failure alone is ignored`() {
        binder.results["::1" to 8080] = BindResult.FAILED
        core.onSnapshot(listOf(gp(8080)))
        assertTrue(notifier.shown.getValue(8080).canOpen)
        assertEquals(setOf("127.0.0.1" to 8080), binder.bound)
    }

    @Test fun `any other IPv4 loopback failure is reported without Open`() {
        binder.results["127.0.0.1" to 8080] = BindResult.FAILED
        core.onSnapshot(listOf(gp(8080)))
        val n = notifier.shown.getValue(8080)
        assertFalse(n.canOpen)
        assertEquals("localhost:8080 couldn't be opened on this phone", n.text)
    }

    @Test fun `Close suppresses the listener until it goes away`() {
        core.onSnapshot(listOf(gp(8080, inode = 7)))
        core.suppress(8080)
        assertTrue(binder.bound.isEmpty())
        assertTrue(notifier.shown.isEmpty())
        // Still the same listener: stays closed, snapshot after snapshot.
        core.onSnapshot(listOf(gp(8080, inode = 7)))
        core.onSnapshot(listOf(gp(8080, inode = 7)))
        assertTrue(binder.bound.isEmpty())
        assertEquals(2, binder.attempts.size)
        // It goes away and comes back: a new socket, a new inode.
        core.onSnapshot(emptyList())
        core.onSnapshot(listOf(gp(8080, inode = 8)))
        assertEquals(setOf(8080), phonePorts())
        assertTrue(notifier.shown.getValue(8080).canOpen)
    }

    @Test fun `a Close is forgotten once its listener is gone`() {
        core.onSnapshot(listOf(gp(8080, inode = 7)))
        core.suppress(8080)
        core.onSnapshot(emptyList()) // gone: the suppression is forgotten
        core.onSnapshot(listOf(gp(8080, inode = 7)))
        assertEquals(setOf(8080), phonePorts())
    }

    @Test fun `a new listener on a suppressed port opens at once, even beside the old one`() {
        core.onSnapshot(listOf(gp(8080, inode = 7)))
        core.suppress(8080)
        core.onSnapshot(listOf(gp(8080, inode = 7), gp(8080, inode = 9, addr = "::")))
        assertEquals(setOf(8080), phonePorts())
    }

    @Test fun `Close on a port that is not open does nothing`() {
        core.suppress(8080)
        core.onSnapshot(listOf(gp(8080)))
        assertEquals(setOf(8080), phonePorts())
    }

    @Test fun `a server that restarts between snapshots keeps its port open`() {
        core.onSnapshot(listOf(gp(8080, inode = 1, cmd = "a")))
        core.onSnapshot(listOf(gp(8080, inode = 2, cmd = "b")))
        assertEquals(2, binder.attempts.size) // not rebound
        assertEquals("localhost:8080 · b", notifier.shown.getValue(8080).text)
        assertEquals(setOf(8080), phonePorts())
    }

    @Test fun `turning the setting off closes everything and ignores snapshots`() {
        core.onSnapshot(listOf(gp(8080), gp(9000)))
        core.setEnabled(false)
        assertTrue(binder.bound.isEmpty())
        assertTrue(notifier.shown.isEmpty())
        val attempts = binder.attempts.size
        core.onSnapshot(listOf(gp(8080), gp(9001)))
        assertEquals(attempts, binder.attempts.size)
        assertTrue(notifier.shown.isEmpty())
    }

    @Test fun `turning the setting back on opens from the next snapshot`() {
        core.setEnabled(false)
        core.setEnabled(true)
        core.onSnapshot(listOf(gp(8080)))
        assertEquals(setOf(8080), phonePorts())
    }

    @Test fun `turning the setting off forgets Close`() {
        core.onSnapshot(listOf(gp(8080, inode = 7)))
        core.suppress(8080)
        core.setEnabled(false)
        core.setEnabled(true)
        core.onSnapshot(listOf(gp(8080, inode = 7)))
        assertEquals(setOf(8080), phonePorts())
    }

    @Test fun `a dropped watch closes everything`() {
        core.onSnapshot(listOf(gp(8080), gp(9000)))
        core.onWatchDropped()
        assertTrue(binder.bound.isEmpty())
        assertTrue(notifier.shown.isEmpty())
        // The watch comes back and says the same listeners are still there.
        core.onSnapshot(listOf(gp(8080), gp(9000)))
        assertEquals(setOf(8080, 9000), phonePorts())
    }

    @Test fun `a Close survives the watch dropping and coming back`() {
        core.onSnapshot(listOf(gp(8080, inode = 7)))
        core.suppress(8080)
        core.onWatchDropped()
        core.onSnapshot(listOf(gp(8080, inode = 7)))
        assertTrue(binder.bound.isEmpty())
    }

    @Test fun `labels fall back when the guest doesn't know the command or job`() {
        core.onSnapshot(listOf(gp(8080), gp(8081, cmd = "node"), gp(8082, job = "j_0123456789abcdef"), gp(8083, cmd = "x".repeat(100))))
        assertEquals("localhost:8080", notifier.shown.getValue(8080).text)
        assertEquals("localhost:8081 · node", notifier.shown.getValue(8081).text)
        assertEquals("localhost:8082 · (j_0123…)", notifier.shown.getValue(8082).text)
        assertEquals("localhost:8083 · " + "x".repeat(59) + "…", notifier.shown.getValue(8083).text)
    }

    // ---- the pieces PortPublisher feeds it with ----

    @Test fun `parses a ports frame, nulls included`() {
        val h = Json.parseToJsonElement(
            """{"t":"ports","ports":[
                {"port":8080,"addr":"0.0.0.0","inode":123456,"pid":1234,"cmd":"python3 -m http.server 8080","job":"j_0123456789abcdef"},
                {"port":9000,"addr":"::1","inode":5,"pid":null,"cmd":null,"job":null},
                {"addr":"::","inode":6}
            ]}""",
        ) as JsonObject
        val ps = PortPublisher.parsePorts(h)
        assertEquals(2, ps.size)
        assertEquals(GuestPort(8080, "0.0.0.0", 123456, 1234, "python3 -m http.server 8080", "j_0123456789abcdef"), ps[0])
        assertEquals(GuestPort(9000, "::1", 5, null, null, null), ps[1])
        assertNull(ps[1].job)
    }

    @Test fun `only an address in use counts as in use`() {
        assertEquals(BindResult.IN_USE, PortPublisher.classifyBindError(BindException("bind failed: EADDRINUSE (Address already in use)")))
        assertEquals(BindResult.IN_USE, PortPublisher.classifyBindError(BindException("Address already in use")))
        assertEquals(BindResult.FAILED, PortPublisher.classifyBindError(BindException("bind failed: EACCES (Permission denied)")))
        assertEquals(BindResult.FAILED, PortPublisher.classifyBindError(SocketException("boom")))
    }
}
