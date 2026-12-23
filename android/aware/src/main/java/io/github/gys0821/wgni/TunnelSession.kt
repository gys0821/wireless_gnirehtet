package io.github.gys0821.wgni

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

// poll() waits briefly. Both packet operations are nonblocking.
internal interface TunDevice : Closeable {
    fun poll(): Boolean
    fun read(packet: ByteArray): Int
    // False means EAGAIN. No part of the packet was written.
    fun write(packet: ByteArray, size: Int): Boolean
}

internal class AndroidTun(private val tun: ParcelFileDescriptor) : TunDevice {
    private val fd = tun.fileDescriptor
    private val pollSet = arrayOf(StructPollfd().apply {
        this.fd = tun.fileDescriptor
        events = OsConstants.POLLIN.toShort()
    })

    override fun poll() = try {
        Os.poll(pollSet, 500) > 0
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.EINTR) throw e
        false
    }

    override fun read(packet: ByteArray): Int {
        while (true) {
            try {
                val size = Os.read(fd, packet, 0, packet.size)
                if (size <= 0) throw IOException("VPN closed")
                return size
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EAGAIN) return 0
                if (e.errno != OsConstants.EINTR) throw e
            }
        }
    }

    override fun write(packet: ByteArray, size: Int): Boolean {
        try {
            if (Os.write(fd, packet, 0, size) != size) throw IOException("Partial VPN packet")
            return true
        } catch (e: ErrnoException) {
            // Only a full queue can be retried. Never retry a partial write.
            if (e.errno != OsConstants.EAGAIN) throw e
            return false
        }
    }

    override fun close() = tun.close()
}

// B owns one VPN for the whole user session. Each peer connection gets a
// short-lived handle. Closing a stale handle cannot detach a later connection.
internal class TunnelSession(private val failure: (Fault, Exception?) -> Unit) : Closeable {
    private val state = Object()
    private val opening = Any()
    private var closed = false
    private var tun: TunDevice? = null
    private var current: Attempt? = null
    private var output: ((ByteArray, Int) -> Unit)? = null
    private var flush: CountDownLatch? = null
    private var pausedBy: Any? = null
    private var sending = false

    fun attempt(continuation: Any? = null) = synchronized(state) {
        check(!closed && current == null)
        if (continuation != null) {
            check(pausedBy === continuation && !sending && tun != null)
        } else if (pausedBy != null) {
            pausedBy = null
            state.notifyAll()
        }
        Attempt(continuation).also { current = it }
    }

    // Freeze reads at a packet boundary while a live WG03 candidate drains
    // the old sender. No socket or VPN operation waits under the state lock.
    fun pause(active: Attempt, candidate: Any): Boolean = synchronized(state) {
        if (current !== active || output == null || flush != null || pausedBy != null) return false
        pausedBy = candidate
        true
    }

    fun paused(candidate: Any) = synchronized(state) { pausedBy === candidate && !sending }

    fun resume(candidate: Any) = synchronized(state) {
        if (pausedBy === candidate) {
            pausedBy = null
            state.notifyAll()
        }
    }

    inner class Attempt(private var continuation: Any? = null) : Closeable {
        private fun checkCurrent() {
            if (current !== this) throw IOException("Detached VPN")
        }

        // Only worker threads wait for a competing establish() or the reader.
        // A user stop can invalidate this handle during either operation.
        fun attach(open: () -> TunDevice?, send: (ByteArray, Int) -> Unit) = synchronized(opening) {
            val first = synchronized(state) {
                checkCurrent()
                check(output == null)
                tun == null
            }
            val device = if (first) open() ?: throw IOException("VPN denied") else null
            val ready = if (first || continuation != null) null else CountDownLatch(1)
            synchronized(state) {
                if (current !== this) {
                    device?.close()
                    throw IOException("Detached VPN")
                }
                // Only a confirmed continuation of the very same relay may
                // consume packets accumulated during the brief pause.
                continuation?.let { check(pausedBy === it) }
                output = send
                flush = ready
                continuation?.let { resume(it) }
                continuation = null
                if (device != null) {
                    tun = device
                    thread(name = "WGNI TUN") { readPackets(device) }
                }
            }
            ready?.await()
            synchronized(state) { checkCurrent() }
        }

        fun write(packet: ByteArray, size: Int) = synchronized(state) {
            checkCurrent()
            check(output != null && flush == null)
            checkNotNull(tun).write(packet, size)
        }

        override fun close() {
            synchronized(state) {
                if (current === this) disconnect()
            }
        }
    }

    private fun readPackets(device: TunDevice) {
        val packet = ByteArray(65535)
        var dropped = 0
        var drain = false
        try {
            while (true) {
                // A nonblocking read can drain the next queued packet without
                // a poll syscall. Resume polling as soon as the queue is empty.
                val readable = drain || device.poll()
                val size: Int
                val send = synchronized(state) {
                    while (!closed && pausedBy != null) state.wait()
                    if (closed) return
                    val ready = flush
                    size = if (readable || ready != null) device.read(packet) else 0
                    drain = size > 0
                    if (ready == null) {
                        dropped = 0
                        sending = size > 0 && output != null
                        output
                    } else {
                        // Drain any backlog before switching peers. Bound the
                        // drain so a continuously busy app cannot starve recovery.
                        if (size == 0 || ++dropped >= 1024) {
                            flush = null
                            dropped = 0
                            drain = false
                            ready.countDown()
                        }
                        null
                    }
                }
                // Disconnected reads are discarded. Socket writes must never
                // block disconnect(), and can only target the original peer.
                if (size > 0 && send != null) {
                    try {
                        send(packet, size)
                    } finally {
                        synchronized(state) { sending = false }
                    }
                }
            }
        } catch (e: Exception) {
            if (synchronized(state) { !closed }) {
                failure(Fault.VPN_READ, e)
                close()
            }
        }
    }

    fun disconnect() = synchronized(state) {
        current = null
        output = null
        flush?.countDown()
        flush = null
    }

    override fun close() = synchronized(state) {
        closed = true
        pausedBy = null
        state.notifyAll()
        disconnect()
        runCatching { tun?.close() }
        tun = null
    }
}
