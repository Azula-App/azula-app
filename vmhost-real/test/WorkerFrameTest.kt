package dev.azula.vmhost

import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The header-only frame codec, against azula-cli `vm/README.md` §1. */
class WorkerFrameTest {
    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    /** README §1: header `{"t":"stdout"}` with payload `hi`. */
    private val vector = bytes(
        0x00, 0x00, 0x00, 0x0e, 0x00, 0x00, 0x00, 0x02,
        0x7b, 0x22, 0x74, 0x22, 0x3a, 0x22, 0x73, 0x74, 0x64, 0x6f, 0x75, 0x74, 0x22, 0x7d,
        0x68, 0x69,
    )

    @Test fun `encodes the README test vector`() {
        assertContentEquals(vector, WorkerFrame.encode("""{"t":"stdout"}""", "hi".encodeToByteArray()))
    }

    @Test fun `decodes the README test vector`() {
        val f = WorkerFrame.read(ByteArrayInputStream(vector))
        assertEquals("stdout", f.type)
        assertContentEquals("hi".encodeToByteArray(), f.payload)
    }

    @Test fun `a request with no payload has a zero payload length`() {
        val b = WorkerFrame.encode("""{"t":"ping"}""")
        assertContentEquals(bytes(0, 0, 0, 12, 0, 0, 0, 0) + """{"t":"ping"}""".encodeToByteArray(), b)
    }

    @Test fun `reads one frame and leaves the raw bytes after it`() {
        val tail = "GET / HTTP/1.1".encodeToByteArray()
        val input = ByteArrayInputStream(WorkerFrame.encode("""{"t":"connected","port":8080}""") + tail)
        val f = WorkerFrame.read(input)
        assertEquals("connected", f.type)
        assertContentEquals(tail, input.readBytes())
    }

    @Test fun `skips a payload too big to keep`() {
        val big = ByteArray(2 shl 20)
        val input = ByteArrayInputStream(WorkerFrame.encode("""{"t":"x"}""", big) + WorkerFrame.encode("""{"t":"y"}"""))
        assertEquals("x", WorkerFrame.read(input).also { assertEquals(0, it.payload.size) }.type)
        assertEquals("y", WorkerFrame.read(input).type)
    }

    @Test fun `rejects bad lengths, bad JSON and cut-off frames`() {
        assertFailsWith<IOException> { WorkerFrame.read(ByteArrayInputStream(bytes(0, 0, 0, 0, 0, 0, 0, 0))) }
        assertFailsWith<IOException> { WorkerFrame.read(ByteArrayInputStream(WorkerFrame.encode("not json"))) }
        assertFailsWith<IOException> { WorkerFrame.read(ByteArrayInputStream(WorkerFrame.encode("[1]"))) }
        assertFailsWith<IOException> { WorkerFrame.read(ByteArrayInputStream(vector.copyOf(10))) }
    }

    @Test fun `an error frame reads as an error`() {
        val f = WorkerFrame.read(ByteArrayInputStream(WorkerFrame.encode("""{"t":"error","code":"not_listening","msg":"nothing on 8080"}""")))
        assertEquals("worker said not_listening: nothing on 8080", WorkerFrame.errorOf(f))
    }
}
