package dev.azula.vmhost

import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.DataInputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * The header side of azula-cli `vm/README.md` §1 frames: u32 BE header length, u32 BE payload
 * length, a UTF-8 JSON header with a string "t", then the payload. The phone only ever writes
 * requests with no payload and reads replies whose payload it ignores (a `tcp` stream's raw
 * bytes after `connected` are not frames, see D2, and go straight to [Splice]).
 */
internal object WorkerFrame {
    /** More than the protocol's 64 KiB: a day of finished jobs makes a long list, and too long must not read as idle. */
    const val MAX_HEADER = 4 shl 20

    /** Payloads this phone is willing to read and keep; larger ones are skipped. */
    private const val MAX_PAYLOAD = 1 shl 20

    class Frame(val header: JsonObject, val payload: ByteArray) {
        val type: String? get() = str("t")
        fun str(key: String): String? = (header[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    /** One frame with [header] and [payload]. The phone's requests pass no payload. */
    fun encode(header: String, payload: ByteArray = ByteArray(0)): ByteArray {
        val h = header.encodeToByteArray()
        return ByteBuffer.allocate(8 + h.size + payload.size).putInt(h.size).putInt(payload.size).put(h).put(payload).array()
    }

    /** Reads exactly one frame from [input] and nothing after it. Throws [IOException] if it is malformed. */
    fun read(input: InputStream): Frame {
        val d = DataInputStream(input)
        val headerLen = d.readInt()
        val payloadLen = d.readInt()
        if (headerLen !in 1..MAX_HEADER || payloadLen < 0) throw IOException("bad frame lengths $headerLen/$payloadLen")
        val header = ByteArray(headerLen).also { d.readFully(it) }
        val obj = try {
            Json.parseToJsonElement(header.decodeToString()) as? JsonObject
        } catch (e: Exception) {
            throw IOException("frame header isn't JSON: ${e.message}")
        } ?: throw IOException("frame header isn't a JSON object")
        val payload = if (payloadLen <= MAX_PAYLOAD) ByteArray(payloadLen).also { d.readFully(it) } else {
            var left = payloadLen.toLong()
            val buf = ByteArray(8192)
            while (left > 0) {
                val n = d.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (n < 0) throw IOException("frame payload cut short")
                left -= n
            }
            ByteArray(0)
        }
        return Frame(obj, payload)
    }

    /** An `error` frame as an exception message, or null if [f] isn't one. */
    fun errorOf(f: Frame): String? = if (f.type == "error") "worker said ${f.str("code")}: ${f.str("msg")}" else null

    /**
     * Reads [fd], failing once [deadlineNanos] passes. poll(2) rather than SO_RCVTIMEO: the app
     * may not setsockopt its vsock sockets (EACCES on the Pixel 10a). With no deadline it still
     * wakes every [sliceMs] to ask [cancelled], so a reader can be stopped without the peer
     * speaking.
     */
    class PolledInput(
        private val fd: FileDescriptor,
        private val deadlineNanos: Long = Long.MAX_VALUE,
        private val sliceMs: Int = 30_000,
        private val cancelled: () -> Boolean = { false },
    ) : InputStream() {
        private val inp = FileInputStream(fd)

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (true) {
                if (cancelled()) throw IOException("cancelled")
                val leftMs = if (deadlineNanos == Long.MAX_VALUE) Long.MAX_VALUE else (deadlineNanos - System.nanoTime()) / 1_000_000
                if (leftMs <= 0) throw IOException("the guest didn't answer in time")
                val p = StructPollfd().apply { this.fd = this@PolledInput.fd; events = OsConstants.POLLIN.toShort() }
                if (Os.poll(arrayOf(p), minOf(leftMs, sliceMs.toLong()).toInt()) > 0) return inp.read(b, off, len)
            }
        }
    }
}
