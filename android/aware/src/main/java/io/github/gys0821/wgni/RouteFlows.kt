package io.github.gys0821.wgni

import java.net.InetAddress
import java.net.InetSocketAddress

// All eligible sockets share the same local IPv4 address. Normalize both
// directions to the original Android tuple, before any relay translation.
internal data class FlowKey(val protocol: Int, val localPort: Int, val remoteIp: Int, val remotePort: Int) {
    companion object {
        private const val TUN = 0x0a000002
        private val local = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))
        private fun ByteArray.u16(at: Int) = (this[at].toInt() and 255) * 256 + (this[at + 1].toInt() and 255)
        private fun ByteArray.i32(at: Int) = (u16(at) shl 16) or u16(at + 2)

        fun parse(data: ByteArray, size: Int, reply: Boolean = false): FlowKey? {
            if (reply) {
                if (!Frames.validPacket(data, size) || data.i32(16) != TUN) return null
            } else if (!Frames.allowed(data, size) || data.i32(12) != TUN) return null
            val src = data.u16(20)
            val dst = data.u16(22)
            if (src == 0 || dst == 0) return null
            val protocol = data[9].toInt()
            return if (reply) FlowKey(protocol, dst, data.i32(12), src)
                else FlowKey(protocol, src, data.i32(16), dst)
        }
    }

    fun owner(lookup: SocketOwner): Int {
        val remote = InetAddress.getByAddress(ByteArray(4) { (remoteIp ushr (24 - 8 * it)).toByte() })
        return lookup(protocol, InetSocketAddress(local, localPort), InetSocketAddress(remote, remotePort))
    }

    fun opens(data: ByteArray) = protocol == 17 || data[33].toInt() and 0x17 == 2
    fun tcpSequence(data: ByteArray) = if (protocol == 6) data.i32(24) else 0
}

// Each instance belongs to just one transfer attempt. The identity of a
// Binding also protects queued work from a later use of the same tuple.
internal class RouteFlows(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    internal class Binding(val ref: RouteRef, val uid: Int, val initialSeq: Int, var seen: Long) {
        var closes = 0
        var isolated = false
    }
    private val entries = HashMap<FlowKey, Binding>()
    private var nextSweep = 0L

    private fun expired(key: FlowKey, value: Binding, time: Long): Boolean {
        if (value.isolated) return false
        val ttl = when {
            value.closes == 3 -> 5_000L
            key.protocol == 17 -> 60_000L
            else -> 600_000L
        }
        return time - value.seen >= ttl
    }

    @Synchronized fun current(key: FlowKey): Binding? {
        val value = entries[key] ?: return null
        if (value.isolated || expired(key, value, now())) return null
        return value
    }

    @Synchronized fun quarantine(key: FlowKey) {
        entries[key]?.isolated = true
    }

    @Synchronized fun admit(key: FlowKey, packet: ByteArray, ref: RouteRef, uid: Int): Binding? {
        val time = now()
        if (time >= nextSweep) {
            entries.entries.removeIf { (flow, value) ->
                // Keep B's UDP owner until disconnect. An expired socket is
                // not evidence that its old relay responses have drained.
                !(flow.protocol == 17 && value.uid >= 0) && expired(flow, value, time)
            }
            nextSweep = time + 10_000
        }
        val previous = entries[key]
        if (previous?.isolated == true) return null
        if (previous != null && key.protocol == 17 && (uid != previous.uid || ref != previous.ref)) {
            previous.isolated = true
            return null
        }
        val seq = key.tcpSequence(packet)
        val open = key.opens(packet)
        if (previous != null && !expired(key, previous, time) &&
            (!open || previous.initialSeq == seq)) {
            if (previous.ref != ref || previous.uid != uid) return null
            if (key.protocol == 6 && previous.closes == 3 && packet[33].toInt() and 0x10 == 0) return null
            previous.seen = time
            return previous
        }
        if (!open || (previous == null && entries.size >= 8192)) return null
        return Binding(ref, uid, seq, time).also { entries[key] = it }
    }

    @Synchronized fun observe(key: FlowKey, binding: Binding, packet: ByteArray, reply: Boolean) {
        if (entries[key] !== binding) return
        binding.seen = now()
        if (key.protocol != 6) return
        val flags = packet[33].toInt()
        if (flags and 4 != 0) entries.remove(key)
        else if (flags and 1 != 0) binding.closes = binding.closes or if (reply) 2 else 1
    }

    @Synchronized fun remove(key: FlowKey, binding: Binding) {
        if (entries[key] === binding) entries.remove(key)
    }
}
