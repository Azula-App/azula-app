package dev.azula.vmhost

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.FileOutputStream
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Phone localhost (compute-guest-ports D5): watches the guest worker's `ports` and opens each
 * job-user listener at the same port on the phone's loopback, carrying its connections to the
 * worker's `tcp` request. The decisions are [PortPublisherCore]'s; this owns the worker
 * conversation, the sockets and the threads.
 *
 * It talks to the worker straight over vsock, never through [Bridge]: [AwakeKeeper] counts
 * Bridge connections as a client using the guest, and a standing watch would keep the phone
 * awake for ever. Nothing here touches the wake lock. A server job already holds it, and a
 * person using a page at localhost has the phone awake anyway.
 */
internal class PortPublisher(
    private val vm: VsockConnector,
    notifier: PortPublisherCore.Notifier,
    enabled: Boolean,
    private val log: (String) -> Unit = { HostLog.to("ports", it) },
) {
    private val binder = LoopbackBinder(vm, log)
    private val core = PortPublisherCore(binder, notifier, log)
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    @Volatile private var running = false
    private var enabled = enabled
    /** Bumped whenever the setting goes off, so a watch that began before can tell it must start again. */
    @Volatile private var epoch = 0
    private var watchFd: ParcelFileDescriptor? = null
    private var thread: Thread? = null
    private var oldWorkerLogged = false

    init { core.setEnabled(enabled) }

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "vmhost-ports").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        synchronized(lock) { interruptWatch(); lock.notifyAll() }
        thread?.interrupt()
        thread = null
        core.setEnabled(false) // closes everything, and ignores a snapshot still in flight
    }

    /** The "Open job ports on this phone" setting. Off closes every port at once. */
    fun setEnabled(on: Boolean) {
        core.setEnabled(on)
        synchronized(lock) {
            if (on == enabled) return
            enabled = on
            if (!on) { epoch++; interruptWatch() }
            lock.notifyAll()
        }
        log(if (on) "setting on" else "setting off: all ports closed")
    }

    /** **Close** on a port's notification. */
    fun suppress(port: Int) = core.suppress(port)

    /** Wakes a watch blocked in read; its own thread closes the fd. Holds [lock]. */
    private fun interruptWatch() {
        watchFd?.let { runCatching { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) } }
    }

    private fun loop() {
        var backoff = BACKOFF_MIN_MS
        while (running) {
            try {
                synchronized(lock) { while (running && !enabled) lock.wait() }
                if (!running) return
                var gotSnapshot = false
                try {
                    if (!guestHasPorts()) {
                        // The first boot of a new seed answers from the old worker until cloud-init
                        // restarts it (azula-cli vm/avf-seed), so this is passing: ask again.
                        if (!oldWorkerLogged) log("the guest's worker has no ports/tcp yet; asking again every ${BACKOFF_MAX_MS / 1000}s")
                        oldWorkerLogged = true
                        synchronized(lock) { if (running) lock.wait(BACKOFF_MAX_MS) }
                        continue
                    }
                    oldWorkerLogged = false
                    watch { gotSnapshot = true }
                } catch (e: Exception) {
                    if (running) log("watch ended: ${e.toString().lineSequence().first()}")
                }
                core.onWatchDropped()
                if (gotSnapshot) backoff = BACKOFF_MIN_MS
                synchronized(lock) { if (running && enabled) lock.wait(backoff) }
                backoff = minOf(backoff * 2, BACKOFF_MAX_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /** `ping`: stays off unless the worker's `features` has `ports` and `tcp`. Throws if it can't be reached. */
    private fun guestHasPorts(): Boolean {
        vm.connectVsock(Bridge.WORKER_PORT).use { pfd ->
            FileOutputStream(pfd.fileDescriptor).write(WorkerFrame.encode("""{"t":"ping"}"""))
            val f = WorkerFrame.read(WorkerFrame.PolledInput(pfd.fileDescriptor, System.nanoTime() + PING_TIMEOUT_MS * 1_000_000))
            WorkerFrame.errorOf(f)?.let { throw IOException(it) }
            if (f.type != "pong") throw IOException("unexpected `${f.type}` frame from the worker")
            val features = (f.header["features"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            return "ports" in features && "tcp" in features
        }
    }

    /** One watch connection, until it drops or the setting goes off. Calls [onSnapshot] for each listing. */
    private fun watch(onSnapshot: () -> Unit) {
        val myEpoch: Int
        val pfd = vm.connectVsock(Bridge.WORKER_PORT)
        try {
            synchronized(lock) {
                if (!enabled) return
                myEpoch = epoch
                watchFd = pfd
            }
            FileOutputStream(pfd.fileDescriptor).write(WorkerFrame.encode("""{"t":"ports","watch":true}"""))
            val input = WorkerFrame.PolledInput(pfd.fileDescriptor, cancelled = { !running || epoch != myEpoch })
            log("watching guest ports")
            while (true) {
                val f = WorkerFrame.read(input)
                WorkerFrame.errorOf(f)?.let { throw IOException(it) }
                if (f.type != "ports") continue
                onSnapshot()
                core.onSnapshot(parsePorts(f.header))
            }
        } finally {
            synchronized(lock) { if (watchFd === pfd) watchFd = null }
            runCatching { pfd.close() }
        }
    }

    companion object {
        private const val BACKOFF_MIN_MS = 1_000L
        private const val BACKOFF_MAX_MS = 15_000L
        private const val PING_TIMEOUT_MS = 5_000L
        /** How long the worker gets to answer a `tcp` request: it connects to the listener with a 5 s timeout. */
        private const val TCP_REPLY_TIMEOUT_MS = 10_000L

        /** The entries of a `ports` frame; ones missing a port or an inode are skipped. */
        fun parsePorts(header: JsonObject): List<GuestPort> =
            (header["ports"] as? JsonArray).orEmpty().mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                fun str(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                GuestPort(
                    port = (o["port"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null,
                    addr = str("addr").orEmpty(),
                    inode = (o["inode"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null,
                    pid = (o["pid"] as? JsonPrimitive)?.intOrNull,
                    cmd = str("cmd"),
                    job = str("job"),
                )
            }

        /** An address already taken is the one failure worth telling the user about. */
        fun classifyBindError(e: IOException): PortPublisherCore.BindResult =
            if (e is BindException && e.message.orEmpty().let { it.contains("EADDRINUSE") || it.contains("already in use", ignoreCase = true) }) {
                PortPublisherCore.BindResult.IN_USE
            } else PortPublisherCore.BindResult.FAILED
    }

    /** Listens on the phone's loopback only, and carries each accepted connection to a worker `tcp` request. */
    private class LoopbackBinder(private val vm: VsockConnector, private val log: (String) -> Unit) : PortPublisherCore.Binder {
        private class Open {
            val servers = ArrayList<ServerSocket>()
            val conns = HashSet<Socket>()
        }

        private val open = HashMap<Int, Open>()

        override fun bind(host: String, port: Int): PortPublisherCore.BindResult {
            val ss = ServerSocket()
            try {
                ss.reuseAddress = true
                // A literal address: no name is resolved, and 0.0.0.0 is never bound.
                ss.bind(InetSocketAddress(InetAddress.getByName(host), port), BACKLOG)
            } catch (e: IOException) {
                runCatching { ss.close() }
                return classifyBindError(e)
            }
            val o = synchronized(this) { open.getOrPut(port) { Open() }.also { it.servers += ss } }
            Thread({ acceptLoop(port, ss, o) }, "vmhost-port-$port").apply { isDaemon = true; start() }
            return PortPublisherCore.BindResult.OK
        }

        override fun unbind(port: Int) {
            val o = synchronized(this) { open.remove(port) } ?: return
            val conns = synchronized(o) { o.conns.toList().also { o.conns.clear() } }
            o.servers.forEach { runCatching { it.close() } }
            conns.forEach { runCatching { it.close() } }
        }

        private fun acceptLoop(port: Int, ss: ServerSocket, o: Open) {
            while (true) {
                val s = try { ss.accept() } catch (_: IOException) { return }
                synchronized(o) { o.conns += s }
                Thread({ carry(port, s, o) }, "vmhost-port-$port-conn").apply { isDaemon = true; start() }
            }
        }

        private fun carry(port: Int, s: Socket, o: Open) {
            var pfd: ParcelFileDescriptor? = null
            try {
                s.tcpNoDelay = true
                val p = vm.connectVsock(Bridge.WORKER_PORT).also { pfd = it }
                FileOutputStream(p.fileDescriptor).write(WorkerFrame.encode("""{"t":"tcp","port":$port}"""))
                val reply = WorkerFrame.read(WorkerFrame.PolledInput(p.fileDescriptor, System.nanoTime() + TCP_REPLY_TIMEOUT_MS * 1_000_000))
                if (reply.type != "connected") {
                    log("port $port: worker said ${reply.type} ${reply.str("code").orEmpty()}")
                    return
                }
                pfd = null
                Splice.run(Splice.Tcp(s), Splice.Fd(p)) // closes both ends
            } catch (e: Exception) {
                log("port $port: connection failed: ${e.toString().lineSequence().first()}")
            } finally {
                runCatching { pfd?.close() }
                runCatching { s.close() }
                synchronized(o) { o.conns -= s }
            }
        }

        private companion object {
            const val BACKLOG = 32
        }
    }
}
