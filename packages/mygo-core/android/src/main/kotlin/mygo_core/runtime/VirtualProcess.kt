package mygo_core.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import mygo_core.player.RelayRegistration
import mygo_core.player.StreamRegistry
import okhttp3.Call

/** One virtual `ffmpeg` of [VirtualSpawnManager]: its stdout/stderr, exit code, probe and relay registration. */
internal class VirtualProcess(val handle: String, val pid: Int, val pluginId: String) {
    private val stdout = LinkedBlockingQueue<String>()
    private val stderr = StringBuffer()
    private val done = CountDownLatch(1)
    private val finished = AtomicBoolean(false)
    @Volatile private var exitCode = 0
    @Volatile private var relay: RelayRegistration? = null
    @Volatile private var probeFuture: Future<*>? = null
    @Volatile private var probeCall: Call? = null

    val exited: Boolean get() = finished.get()

    val relayInstanceId: Long? get() = relay?.instanceId

    fun printStdout(text: String) {
        text.split('\n').dropLastWhile { it.isEmpty() }.forEach { stdout.put(it) }
    }

    fun printStderr(text: String) {
        stderr.append(text)
    }

    fun errorOutput(): String = stderr.toString()

    fun attachRelay(reg: RelayRegistration) {
        relay = reg
    }

    fun setProbe(f: Future<*>) {
        probeFuture = f
        if (exited) f.cancel(false)
    }

    /** Stores the in-flight probe call; false (and cancels it) when already finished. */
    fun setCall(c: Call): Boolean {
        probeCall = c
        if (exited) {
            c.cancel()
            return false
        }
        return true
    }

    /** Next stdout line, blocking until one or EOF (null). */
    fun readLine(): String? {
        val line = stdout.take()
        if (line === EOF) {
            stdout.put(EOF) // every later read is EOF too
            return null
        }
        return line
    }

    fun waitFor(): Int {
        done.await()
        return exitCode
    }

    fun finish(code: Int) {
        if (!finished.compareAndSet(false, true)) return
        exitCode = code
        // A queued probe never starts; an in-flight one is cut off now.
        probeFuture?.cancel(false)
        probeCall?.cancel()
        relay?.let { StreamRegistry.unregister(it.instanceId) }
        stdout.put(EOF)
        done.countDown()
        VirtualSpawnManager.scheduleForget(this)
    }

    private companion object {
        // Identity-compared sentinel.
        val EOF = String(charArrayOf('\u0000', 'E', 'O', 'F'))
    }
}
