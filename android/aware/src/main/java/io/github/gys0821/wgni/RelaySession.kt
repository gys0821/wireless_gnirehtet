package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.Socket
import kotlin.concurrent.thread

// A gnirehtet client owns the remote sockets. Keep its one reader, including
// any partial packet and read-ahead bytes, alive across an agreed live move.
internal class RelaySession(private val socket: Socket, val id: Int) {
    private val lock = Object()
    private val out = socket.getOutputStream()
    private var owner: Path? = null
    private var pending: Path? = null
    private var forwarding = false
    private var writing = false
    private var sealed = false
    private var closed = false

    inner class Path(
        val method: Transport,
        val forward: (ByteArray, Int, BluetoothRelay) -> Unit,
        val failure: (Fault, Exception) -> Unit
    ) : Closeable {
        val session get() = this@RelaySession

        fun reserve(old: Path): Boolean = synchronized(lock) {
            if (closed || owner !== old || pending != null) return false
            pending = this
            true
        }

        fun paused(): Boolean = synchronized(lock) { pending === this && !forwarding && !closed }

        // The receiver will now commit its VPN route. Reject further writes
        // on the old socket, even if it takes a while to observe the close.
        fun seal() = synchronized(lock) {
            if (closed || pending !== this || owner == null || forwarding || writing) {
                throw IOException("Relay changed during handover")
            }
            sealed = true
        }

        fun start(reused: Boolean) {
            synchronized(lock) {
                if (closed) throw IOException("Relay closed")
                if (reused) {
                    check(pending === this && sealed)
                    pending = null
                    sealed = false
                } else check(owner == null && pending == null)
                owner = this
                lock.notifyAll()
            }
            if (!reused) thread(name = "WGNI relay", isDaemon = true, block = ::pump)
        }

        fun write(packet: ByteArray, size: Int) {
            synchronized(lock) {
                // A cancellation can resume the old sender before the
                // candidate EOF is observed here. Preserve its first packet.
                while (!closed && sealed && owner === this) lock.wait()
                if (closed || owner !== this) throw IOException("Detached relay")
                writing = true
            }
            try {
                out.write(packet, 0, size)
            } finally {
                synchronized(lock) { writing = false }
            }
        }

        override fun close() {
            synchronized(lock) {
                if (owner === this) owner = null
                if (pending === this) {
                    pending = null
                    sealed = false
                }
                lock.notifyAll()
                // After seal, B can close the old path just before READY.
                // A cancelled candidate returns ownership to the live path.
                if (closed || owner != null || (pending != null && sealed)) return
                closed = true
            }
            socket.close()
        }
    }

    private fun pump() {
        var step = Fault.RELAY_READ
        try {
            val cache = BluetoothRelay(socket.getInputStream(), Transport.AWARE)
            val input = DataInputStream(cache)
            val packet = ByteArray(65535)
            while (true) {
                step = Fault.RELAY_READ
                val n = Frames.read(input, packet)
                val path = synchronized(lock) {
                    while (!closed && pending != null) lock.wait()
                    if (closed) return
                    forwarding = true
                    checkNotNull(owner)
                }
                step = Fault.PEER_WRITE
                cache.transport(path.method)
                // Any buffered frames appended here belong to this same path.
                // MOVE waits for the entire write and its byte accounting.
                path.forward(packet, n, cache)
                synchronized(lock) {
                    forwarding = false
                    if (closed) return
                }
            }
        } catch (e: Exception) {
            val paths = synchronized(lock) {
                if (closed) return
                closed = true
                listOfNotNull(owner, pending)
            }
            runCatching { socket.close() }
            paths.forEach { it.failure(step, e) }
        }
    }
}
