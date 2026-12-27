package io.github.gys0821.wgni

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.BitSet
import kotlin.random.Random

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
    fun resets(data: ByteArray) = protocol == 6 && data[33].toInt() and 4 != 0
    fun tcpSequence(data: ByteArray) = if (protocol == 6) data.i32(24) else 0
}

// Each instance belongs to just one transfer attempt. The identity of a
// Binding also protects queued work from a later use of the same tuple.
internal class RouteFlows(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    internal class Binding(val ref: RouteRef, val uid: Int, val initialSeq: Int, var seen: Long) {
        var sent = false
        var closes = 0
        var isolated = false
    }
    private companion object {
        const val LIMIT = 8192
    }

    private val tcp = HashMap<FlowKey, Binding>()
    private val udp = HashMap<FlowKey, Binding>()
    private val history = LinkedHashMap<FlowKey, Binding>()
    private var retired: RetiredUdp? = null
    private var nextSweep = 0L

    private fun entries(key: FlowKey) = if (key.protocol == 6) tcp else udp

    private fun expired(key: FlowKey, value: Binding, time: Long): Boolean {
        val ttl = when {
            value.closes == 3 -> 5_000L
            key.protocol == 17 -> 60_000L
            else -> 600_000L
        }
        return time - value.seen >= ttl
    }

    @Synchronized fun current(key: FlowKey): Binding? {
        val value = entries(key)[key] ?: return null
        if (value.isolated || expired(key, value, now())) return null
        return value
    }

    // B must remember UDP owners even after the active binding expires.
    // An idle socket does not imply that its old relay replies have drained.
    private fun remember(key: FlowKey, value: Binding) {
        // A has no UID history but must retain conflicts between routes.
        if (value.uid < 0 && !value.isolated) return
        history[key] = value
        if (history.size > LIMIT) {
            val oldest = history.keys.first()
            val filter = retired ?: RetiredUdp().also { retired = it }
            filter.add(oldest)
            history.remove(oldest)
        }
    }

    // Record an observed ownership change even when the new datagram
    // will be dropped for congestion or a blocked route before admission.
    @Synchronized fun checkUdpOwner(key: FlowKey, uid: Int): Boolean {
        val known = udp[key] ?: history[key] ?: return true
        if (known.uid != uid) quarantine(key)
        return !known.isolated
    }

    @Synchronized fun quarantine(key: FlowKey) {
        val old = udp.remove(key) ?: history[key] ?: return
        old.isolated = true
        remember(key, old)
    }

    @Synchronized fun admit(key: FlowKey, packet: ByteArray, ref: RouteRef, uid: Int): Binding? {
        val time = now()
        if (time >= nextSweep) {
            tcp.entries.removeIf { (flow, value) -> expired(flow, value, time) }
            udp.entries.removeIf { (flow, value) ->
                val idle = expired(flow, value, time)
                if (idle) remember(flow, value)
                idle
            }
            nextSweep = time + 10_000
        }
        val entries = entries(key)
        val previous = entries[key]
        if (key.protocol == 17) {
            val owner = previous ?: history[key]
            if (owner == null) {
                if (retired?.contains(key) == true) return null
            } else if (owner.isolated || uid != owner.uid || ref != owner.ref) {
                quarantine(key)
                return null
            }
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
        if (!open || (previous == null && entries.size >= LIMIT)) return null
        if (key.protocol == 17) history.remove(key)
        return Binding(ref, uid, seq, time).also { entries[key] = it }
    }

    @Synchronized fun observe(key: FlowKey, binding: Binding, packet: ByteArray, reply: Boolean) {
        val entries = entries(key)
        if (entries[key] !== binding) return
        if (!reply) binding.sent = true
        binding.seen = now()
        if (key.protocol != 6) return
        val flags = packet[33].toInt()
        if (flags and 4 != 0) entries.remove(key)
        else if (flags and 1 != 0) binding.closes = binding.closes or if (reply) 2 else 1
    }

    // A failed first handoff must not authorize replies. Congestion after
    // a successful handoff does not end a connection, but a reset still does.
    @Synchronized fun rejected(key: FlowKey, binding: Binding, packet: ByteArray) {
        if (binding.sent && !key.resets(packet)) return
        remove(key, binding)
    }

    @Synchronized fun remove(key: FlowKey, binding: Binding) {
        val entries = entries(key)
        if (entries[key] !== binding) return
        entries.remove(key)
        if (key.protocol == 17) remember(key, binding)
    }
}

// Once the exact owner history fills, never authorize a displaced tuple
// again on this attempt. A fixed 1 MiB Bloom filter can block a new tuple
// on a collision, but never forgets an old one. The seed excludes UID and
// route so changing apps or epochs cannot evade the check.
private class RetiredUdp {
    private val bits = BitSet(1 shl 23)

    private inline fun positions(key: FlowKey, visit: (Int) -> Unit) {
        val tuple = (key.remoteIp.toLong() shl 32) or
            (key.localPort.toLong() shl 16) or key.remotePort.toLong()
        val random = Random(tuple)
        repeat(5) { visit(random.nextInt(1 shl 23)) }
    }

    fun add(key: FlowKey) = positions(key) { bits.set(it) }

    fun contains(key: FlowKey): Boolean {
        positions(key) { if (!bits[it]) return false }
        return true
    }
}
