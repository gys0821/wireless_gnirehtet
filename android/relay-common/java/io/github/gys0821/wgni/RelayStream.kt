package io.github.gys0821.wgni

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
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
    input: InputStream, output: OutputStream, private val shutdown: () -> Unit
) : Closeable {
    constructor(fd: ParcelFileDescriptor, released: () -> Unit = {}) : this(
        FileInputStream(fd.fileDescriptor), FileOutputStream(fd.fileDescriptor), {
            // Wake blocking reads and writes in *both* processes, including
            // the case where a session is retired during its initial checks.
            kotlin.runCatching { Os.shutdown(fd.fileDescriptor, OsConstants.SHUT_RDWR) }
            try { fd.close() } finally { released() }
        }
    )

    private val reader = DataInputStream(BufferedInputStream(input, 32 * 1024))
    private val writer = DataOutputStream(BufferedOutputStream(output, 32 * 1024))
    private val stopped = AtomicBoolean()
    val open get() = !stopped.get()
    private val queue = ArrayBlockingQueue<(DataOutputStream) -> Unit>(128)
    private val exit: (DataOutputStream) -> Unit = {}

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
        val limit = if (bytes[9].toInt() == 17) 56 else 64
        if (queue.size >= limit) return false
        return queue.offer { out ->
            out.writeShort(if (ticket == 0) bytes.size else bytes.size or RelayFrame.TRACKED)
            if (ticket != 0) out.writeInt(ticket)
            out.write(bytes)
        }
    }

    fun control(code: Int, body: (DataOutputStream) -> Unit = {}) {
        if (open && !queue.offer { it.writeShort(code); body(it) }) close()
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        queue.clear()
        queue.offer(exit)
        runCatching(shutdown)
    }
}
