package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS

// The sole reader consumes the type in PeerWire. IP length excludes the route
// envelope. A separate, reusable writer buffer keeps each frame in one write.
internal class RouteFrameCodec(private val routes: RouteTable) {
    companion object {
        const val DATA = 0x10
        const val STATE = 0x12
        const val HEADER = 7
    }

    private class Publication(val ref: RouteRef) {
        val done = CountDownLatch(1)
    }
    @Volatile private var publishing: Publication? = null
    private val outgoing = ByteBuffer.allocate(HEADER + 65535)

    fun readRef(input: DataInputStream): RouteRef {
        val id = input.readUnsignedShort()
        val epoch = input.readInt().toLong() and 0xffff_ffffL
        if (!routes.registered(id) || epoch == 0L) throw IOException("Invalid route reference")
        return RouteRef(id, epoch)
    }

    // RelayMux always advertises Direct first, immediately after the relay
    // ID. Nothing else may install a route before the receiver attaches.
    fun readInitialDirect(input: DataInputStream) {
        val ref = readRef(input)
        if (ref.id != 0 || input.readUnsignedByte() != 1 || !routes.update(ref, true)) {
            throw IOException("Expected initial Direct READY")
        }
    }

    fun readState(input: DataInputStream, changed: (RouteRef, Boolean) -> Unit) {
        val ref = readRef(input)
        val ready = when (input.readUnsignedByte()) {
            0 -> false
            1 -> true
            else -> throw IOException("Invalid route state")
        }
        if (routes.update(ref, ready)) changed(ref, ready)
    }

    fun permits(ref: RouteRef, packet: ByteArray): Boolean {
        // B may already have received READY when A's write has not returned.
        // Only wait for this exact in-flight grant. Never infer readiness
        // from a DATA frame, a timeout, or a failed STATE write.
        val pending = publishing
        if (pending?.ref == ref && !pending.done.await(100, MILLISECONDS)) return false
        return routes.permits(ref, packet[9].toInt() and 255)
    }

    private fun header(type: Int, ref: RouteRef) {
        outgoing.clear()
        outgoing.put(type.toByte()).putShort(ref.id.toShort()).putInt(ref.epoch.toInt())
    }

    // Writer methods are serialized by PeerWire.writeLock. Withdraw access
    // before writing BLOCKED. Publish READY only after the entire state left.
    fun writeState(output: DataOutputStream, ref: RouteRef, ready: Boolean): Boolean {
        if (!routes.advances(ref, ready)) return false
        if (!ready) routes.update(ref, false)
        header(STATE, ref)
        outgoing.put(if (ready) 1.toByte() else 0.toByte())
        val pending = if (ready) Publication(ref) else null
        publishing = pending
        try {
            output.write(outgoing.array(), 0, outgoing.position())
            if (ready) routes.update(ref, true)
            return true
        } finally {
            publishing = null
            pending?.done?.countDown()
        }
    }

    fun writeData(output: DataOutputStream, packet: ByteArray, size: Int, ref: RouteRef) {
        header(DATA, ref)
        outgoing.put(packet, 0, size)
        output.write(outgoing.array(), 0, outgoing.position())
    }
}
