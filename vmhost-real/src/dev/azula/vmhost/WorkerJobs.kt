package dev.azula.vmhost

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Asks the guest worker how many jobs are running: the request the broker makes before a VM stop
 * (azula-cli `guest::list_jobs(sock, "*")`), sent straight over vsock rather than through
 * [Bridge], so asking doesn't count as a client using the guest. Frames are [WorkerFrame]'s.
 */
internal object WorkerJobs {
    fun request(): ByteArray = WorkerFrame.encode("""{"t":"jobs","owner":"*"}""")

    /** Reads the worker's one reply frame and counts the jobs it lists as running. */
    fun runningIn(input: InputStream): Int {
        val f = WorkerFrame.read(input)
        when (val t = f.type) {
            "job_list" -> {}
            "error" -> throw IOException(WorkerFrame.errorOf(f))
            else -> throw IOException("unexpected `$t` frame from the worker")
        }
        val jobs = f.header["jobs"] as? JsonArray ?: return 0
        return jobs.count { (it as? JsonObject)?.let { j -> (j["state"] as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } == "running" }
    }

    /** Asks the running guest; throws if it can't be reached or doesn't answer within [timeoutMs]. */
    fun countRunning(vm: VsockConnector, timeoutMs: Long): Int {
        vm.connectVsock(Bridge.WORKER_PORT).use { pfd ->
            val fd = pfd.fileDescriptor
            // The request is a few dozen bytes into a fresh socket, so the write doesn't block.
            FileOutputStream(fd).write(request())
            return runningIn(WorkerFrame.PolledInput(fd, System.nanoTime() + timeoutMs * 1_000_000))
        }
    }
}
