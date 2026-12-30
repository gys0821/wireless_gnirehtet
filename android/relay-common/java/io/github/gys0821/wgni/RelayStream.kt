package io.github.gys0821.wgni

import android.os.ParcelFileDescriptor
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

// Each direction uses an unsigned 16-bit packet length or a reserved control
// value below 28 (minimum IPv4 + UDP length). Only the downlink can carry a
// Bluetooth completion ID. An unknown message terminates this generation.
internal object RelayFrame {
    const val READY = 1
    const val PAUSE = 2
    const val RESUME = 3
    const val SENT = 4
    const val DROPPED = 5
    const val CANCEL = 6
    const val STATS = 7
    const val TRACKED = 0x8000
    val sizes = 28..1500

    fun readPacket(input: DataInputStream, size: Int): ByteArray {
        require(size in sizes)
        return ByteArray(size).also(input::readFully)
    }
}

// One reader and one bounded writer. In particular the VPN selector, Binder
// callbacks and Bluetooth completion callbacks never wait on another process.
internal class RelayStream(
    input: InputStream, output: OutputStream, private val shutdown: () -> Unit,
    private val status: () -> RelayFailure? = { null }
) : Closeable {
    // Only the helper publishes a remote status. The client reads it before
    // releasing its own descriptor, even when the writer notices loss first.
    constructor(fd: ParcelFileDescriptor, released: () -> Unit = {},
                report: (() -> RelayFailure?)? = null) : this(
        FileInputStream(fd.fileDescriptor), FileOutputStream(fd.fileDescriptor), {
            try { fd.endRelay(report?.invoke()) } finally { released() }
        }, { if (report == null) RelayFailure.read(fd) else null }
    )

    @Volatile var failure: RelayFailure? = null
        private set
    private val reader = DataInputStream(BufferedInputStream(input, 32 * 1024))
    private val writer = DataOutputStream(BufferedOutputStream(output, 32 * 1024))
    private val stopped = AtomicBoolean()
    val open get() = !stopped.get()
    private val queue = ArrayBlockingQueue<(DataOutputStream) -> Unit>(DATA_LIMIT + CONTROL_RESERVE)
    private val exit: (DataOutputStream) -> Unit = {}
    private val pendingPressure = AtomicInteger()
    private var pressure: ReadPressure? = null
    val locallyPaused get() = pressure?.local == true

    private companion object {
        const val TCP_HIGH = 48
        const val TCP_LOW = 16
        const val MIXED_HIGH = 56
        const val MIXED_LOW = 48
        const val DATA_LIMIT = 64
        // Both Bluetooth transports allow 128 tracked replies in flight.
        // A stalled writer must fit all their completions (or cancellations),
        // one coalesced PAUSE/RESUME and one outstanding STATS request.
        // packet() still enforces the same data and UDP watermarks.
        const val CONTROL_RESERVE = 128 + 2
    }

    // Helper only. The selector can fill this queue before the wireless mux
    // has seen a single reply. Either queue can hold off further TCP reads.
    private inner class ReadPressure(private val changed: (Boolean) -> Unit) {
        val tcp = AtomicInteger()
        @Volatile var local = false
            private set
        private var remote = false

        // Sample under the same lock as delivery. A late flush or RESUME
        // must not undo a newer pause. No stream I/O under this lock.
        @Synchronized fun update(peer: Boolean? = null) {
            if (!open) return
            val wasPaused = local || remote
            if (peer != null) remote = peer
            else {
                val depth = queue.size
                local = if (local) tcp.get() > TCP_LOW || depth > MIXED_LOW
                    else tcp.get() >= TCP_HIGH || depth >= MIXED_HIGH
            }
            val paused = local || remote
            if (paused != wasPaused) changed(paused)
        }
    }

    fun onReadPressure(changed: (Boolean) -> Unit) {
        pressure = ReadPressure(changed)
    }

    fun setPeerPaused(paused: Boolean) = checkNotNull(pressure).update(paused)

    fun start(receive: (Int, DataInputStream) -> Unit, ended: () -> Unit) {
        thread(name = "WGNI relay output", isDaemon = true) {
            try {
                while (open) {
                    val write = queue.take()
                    if (!open) break
                    write(writer)
                    // Coalesce already queued frames, never wait to fill a batch.
                    for (i in 1 until 16) {
                        val next = queue.poll() ?: break
                        if (!open) return@thread
                        next(writer)
                    }
                    writer.flush()
                    pressure?.update()
                }
            } catch (_: Exception) {
                // Closing the channel wakes the reader, which owns notification.
            } finally {
                close()
            }
        }
        thread(name = "WGNI relay input", isDaemon = true) {
            try {
                while (open) {
                    val type = reader.readUnsignedShort()
                    if (open) receive(type, reader)
                }
            } catch (_: Exception) {
                // EOF, malformed data and IO failures all revoke the channel.
            } finally {
                close()
                ended()
            }
        }
    }

    fun packet(bytes: ByteArray, ticket: Int = 0): Boolean {
        // Reserve room for completions and flow control even during a UDP flood.
        if (!open || bytes.size !in RelayFrame.sizes) return false
        // Match the wireless mux's eight-slot TCP reserve in both directions.
        val udp = bytes[9].toInt() == 17
        val monitor = pressure
        // UDP remains readable. Leave room to reach the mixed low watermark.
        val limit = if (!udp) DATA_LIMIT else if (locallyPaused) MIXED_LOW else MIXED_HIGH
        val depth = queue.size
        if (depth >= limit) {
            if (depth >= MIXED_HIGH) monitor?.update()
            return false
        }
        val tcp = if (udp) null else monitor?.tcp
        tcp?.incrementAndGet()
        val accepted = queue.offer { out ->
            tcp?.decrementAndGet()
            out.writeShort(if (ticket == 0) bytes.size else bytes.size or RelayFrame.TRACKED)
            if (ticket != 0) out.writeInt(ticket)
            out.write(bytes)
        }
        if (!accepted) tcp?.decrementAndGet()
        if (depth + 1 >= TCP_HIGH) monitor?.update()
        return accepted
    }

    fun control(code: Int, body: (DataOutputStream) -> Unit = {}) {
        if (!open) return
        if (code == RelayFrame.PAUSE || code == RelayFrame.RESUME) {
            // UDP can keep the response queue crossing both watermarks while
            // this writer stalls. Queue one update with the latest TCP state.
            // Clearing it before I/O lets a racing change queue the next one.
            if (pendingPressure.getAndSet(code) != 0) return
            if (!queue.offer { it.writeShort(pendingPressure.getAndSet(0)) }) abort(RelayFailure.CONTROL)
        } else if (!queue.offer { it.writeShort(code); body(it) }) abort(RelayFailure.CONTROL)
    }

    override fun close() = abort(null)

    fun abort(reason: RelayFailure?) {
        synchronized(stopped) {
            if (!stopped.compareAndSet(false, true)) return
            failure = reason ?: runCatching(status).getOrNull()
        }
        queue.clear()
        queue.offer(exit)
        runCatching(shutdown)
    }
}
