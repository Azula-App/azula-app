package dev.azula.vmhost

import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.DataInputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * Asks the guest worker how many jobs are running: the request the broker makes before a VM stop
 * (azula-cli `guest::list_jobs(sock, "*")`), sent straight over vsock rather than through
 * [Bridge], so asking doesn't count as a client using the guest.
 *
 * Frames are azula-cli `vm/README.md` §1: u32 BE header length, u32 BE payload length, a UTF-8
 * JSON header with a string "t", then the payload.
 */
internal object WorkerJobs {
    /** More than the protocol's 64 KiB: a day of finished jobs makes a long list, and too long must not read as idle. */
    private const val MAX_HEADER = 4 shl 20

    fun request(): ByteArray {
        val h = """{"t":"jobs","owner":"*"}""".encodeToByteArray()
        return ByteBuffer.allocate(8 + h.size).putInt(h.size).putInt(0).put(h).array()
    }

    /** Reads the worker's one reply frame and counts the jobs it lists as running. */
    fun runningIn(input: InputStream): Int {
        val d = DataInputStream(input)
        val headerLen = d.readInt()
        val payloadLen = d.readInt()
        if (headerLen !in 1..MAX_HEADER || payloadLen < 0) throw IOException("bad frame lengths $headerLen/$payloadLen")
        val header = ByteArray(headerLen).also { d.readFully(it) }
        val obj = Json.parseToJsonElement(header.decodeToString()) as? JsonObject ?: throw IOException("frame header isn't a JSON object")
        fun str(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        when (val t = str(obj, "t")) {
            "job_list" -> {}
            "error" -> throw IOException("worker said ${str(obj, "code")}: ${str(obj, "msg")}")
            else -> throw IOException("unexpected `$t` frame from the worker")
        }
        val jobs = obj["jobs"] as? JsonArray ?: return 0
        return jobs.count { (it as? JsonObject)?.let { j -> str(j, "state") } == "running" }
    }

    /** Asks the running guest; throws if it can't be reached or doesn't answer within [timeoutMs]. */
    fun countRunning(vm: VsockConnector, timeoutMs: Long): Int {
        vm.connectVsock(Bridge.WORKER_PORT).use { pfd ->
            val fd = pfd.fileDescriptor
            // The request is a few dozen bytes into a fresh socket, so the write doesn't block.
            FileOutputStream(fd).write(request())
            return runningIn(PolledInput(fd, System.nanoTime() + timeoutMs * 1_000_000))
        }
    }

    /**
     * Reads [fd], failing once [deadlineNanos] passes. poll(2) rather than SO_RCVTIMEO: the app
     * may not setsockopt its vsock sockets (EACCES on the Pixel 10a).
     */
    private class PolledInput(private val fd: FileDescriptor, private val deadlineNanos: Long) : InputStream() {
        private val inp = FileInputStream(fd)

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val leftMs = (deadlineNanos - System.nanoTime()) / 1_000_000
            val p = StructPollfd().apply { this.fd = this@PolledInput.fd; events = OsConstants.POLLIN.toShort() }
            if (leftMs <= 0 || Os.poll(arrayOf(p), leftMs.toInt()) == 0) throw IOException("the guest didn't answer in time")
            return inp.read(b, off, len)
        }
    }
}
