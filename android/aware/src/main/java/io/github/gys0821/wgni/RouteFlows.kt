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

    // Reuse only immutable addresses. Every lookup still asks Android for the
    // current owner, including the first packet after a port is reassigned.
    class Endpoints(val key: FlowKey) {
        private val src = InetSocketAddress(local, key.localPort)
        private val dst = InetSocketAddress(InetAddress.getByAddress(
            ByteArray(4) { (key.remoteIp ushr (24 - 8 * it)).toByte() }
        ), key.remotePort)

        fun owner(lookup: SocketOwner) = lookup(key.protocol, src, dst)
    }

    fun opens(data: ByteArray) = protocol == 17 || data[33].toInt() and 0x17 == 2
    fun resets(data: ByteArray) = protocol == 6 && data[33].toInt() and 4 != 0
    fun tcpSequence(data: ByteArray) = if (protocol == 6) data.i32(24) else 0
    fun tcpAck(data: ByteArray) = data.i32(28)
    fun tcpEnd(data: ByteArray): Int {
        val flags = data[33].toInt()
        val payload = data.u16(2) - 20 - ((data[32].toInt() and 0xf0) shr 2)
        return tcpSequence(data) + payload + (flags and 1) + ((flags shr 1) and 1)
    }
}

// Reserve a quarter of each bounded resource across eligible routes.
// One route can use all the shared capacity, never another route's floor.
// Only the owning store mutates counters, under its existing monitor.
internal class RouteBudget(total: Int, routes: Int, private val openingReserve: Int = 0) {
    private val floor = if (routes > 1) total / (4 * routes) else 0
    private var shared = total - floor * routes

    private fun charge(count: Int) = (count - floor).coerceAtLeast(0)

    fun fits(count: Int, extra: Int, opening: Boolean = false): Boolean {
        val cost = charge(count + extra) - charge(count)
        return cost == 0 || cost <= shared - (if (opening) 0 else openingReserve)
    }

    fun adjust(count: Int, next: Int) {
        shared += charge(count) - charge(next)
    }
}

// Each instance belongs to just one transfer attempt. The identity of a
// Binding also protects queued work from a later use of the same tuple.
internal class RouteFlows(
    grants: List<RouteGrant> = emptyList(),
    private val metrics: RouteMetrics? = null,
    private val dns: DnsMonitor? = null,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    internal class Binding(val ref: RouteRef, val uid: Int, val initialSeq: Int, var seen: Long) {
        var sent = false
        var closes = 0
        var isolated = false
        // Sequence space only, never keep payloads to retire a moved socket.
        var clientNext = initialSeq + 1
        var serverNext = 0
        var serverKnown = false
        var missedEnd: Int? = null
        var superseded = false
    }
    private companion object {
        const val LIMIT = 8192
        const val UDP_IDLE = 120_000L
        // Allow the provider's 2-hour idle timeout to send a final reset.
        const val TCP_IDLE = 7_260_000L
    }

    private val tcp = HashMap<FlowKey, Binding>()
    // Divide the existing budget only among routes that can carry TCP.
    private val tcpLimit = LIMIT / grants.count { it.supports(6) }.coerceAtLeast(1)
    private val tcpCounts = HashMap<Int, Int>()
    private val managed = grants.isNotEmpty()
    private val active = HashMap<Int, RouteRef>()
    private val retiredTcp = LinkedHashMap<FlowKey, Binding>()
    private val udp = HashMap<FlowKey, Binding>()
    private val udpBudget = RouteBudget(LIMIT, grants.count { it.supports(17) })
    private val udpCounts = HashMap<Int, Int>()
    private var earliestUdpExpiry = Long.MAX_VALUE
    private var nextPressureSweep = 0L
    private val history = LinkedHashMap<FlowKey, Binding>()
    private var retired: RetiredUdp? = null
    private var nextSweep = 0L

    // Only B installs a notification queue. Never call into the classifier
    // or TUN while publishing a route transition under the table lock.
    @Volatile var vpnResets: PolicyResets? = null

    // Called by RouteTable while publishing a new epoch. A writer that
    // raced the change must not be able to recreate a retired binding.
    @Synchronized fun routeChanged(ref: RouteRef, ready: Boolean) {
        if (active.remove(ref.id) != null) {
            retire(if (ref.id == 1) vpnResets else null, localOnly = true) { it.ref.id == ref.id }
        }
        if (ready) active[ref.id] = ref
    }

    // A selection change keeps the same wire epochs. Retain the bindings
    // of unaffected UIDs, including their exact object identity for retries.
    @Synchronized fun policyChanged(old: RoutePolicy, next: RoutePolicy, resets: PolicyResets? = null) {
        retire(resets) { it.uid >= 0 && !old.sameRoute(it.uid, next) }
    }

    // A different SYN may already be waiting on Android's UID lookup.
    // Cancel even if it ultimately fails admission on the new route.
    @Synchronized fun matchingSyn(key: FlowKey, seq: Int): Binding? {
        retiredTcp[key]?.let { if (it.initialSeq != seq) it.superseded = true }
        // Exclude concurrent epoch withdrawal between checking the old
        // reset and removing a replaced active socket.
        val previous = current(key) ?: return null
        if (previous.initialSeq == seq) return previous
        remove(key, previous)
        return null
    }

    @Synchronized fun stillRetired(key: FlowKey, binding: Binding) =
        retiredTcp[key] === binding && !binding.superseded && key !in tcp && !expired(key, binding, now())

    // Only collect work here. The classifier writer sends resets after
    // publication, outside the table, policy and classifier locks.
    private inline fun retire(
        resets: PolicyResets? = null, localOnly: Boolean = false,
        crossinline changed: (Binding) -> Boolean
    ) {
        tcp.entries.removeIf { (key, value) ->
            if (!changed(value)) return@removeIf false
            // An old ACK cannot open a flow. Remember the SYN sequence too.
            retiredTcp[key] = value
            if (retiredTcp.size > LIMIT) retiredTcp.remove(retiredTcp.keys.first())
            if (value.uid >= 0 && value.closes != 3) resets?.add(key, value, localOnly)
            releaseTcp(value.ref)
            true
        }
        history.values.forEach { if (changed(it)) it.isolated = true }
        udp.entries.removeIf { (key, value) ->
            if (!changed(value)) return@removeIf false
            value.isolated = true
            releaseUdp(key, value)
            if (key.remotePort == 53) dns?.retired(key)
            true
        }
    }

    private fun releaseUdp(key: FlowKey, value: Binding) {
        val id = value.ref.id
        val count = udpCounts.getValue(id)
        udpBudget.adjust(count, count - 1)
        if (count == 1) udpCounts.remove(id) else udpCounts[id] = count - 1
        remember(key, value)
    }

    private fun releaseTcp(ref: RouteRef) {
        val count = tcpCounts.getValue(ref.id)
        if (count == 1) tcpCounts.remove(ref.id) else tcpCounts[ref.id] = count - 1
    }

    private fun entries(key: FlowKey) = if (key.protocol == 6) tcp else udp

    private fun expired(key: FlowKey, value: Binding, time: Long): Boolean {
        val ttl = when {
            value.closes == 3 -> 5_000L
            key.protocol == 17 -> UDP_IDLE
            else -> TCP_IDLE
        }
        return time - value.seen >= ttl
    }

    @Synchronized fun current(key: FlowKey): Binding? {
        val value = entries(key)[key] ?: return null
        if (value.isolated || expired(key, value, now())) return null
        return value
    }

    // Read sent under the same lock that records a successful handoff.
    @Synchronized fun canBorrow(key: FlowKey, uid: Int, ref: RouteRef, requireSent: Boolean): Boolean {
        val binding = current(key) ?: return false
        return binding.uid == uid && binding.ref == ref && (!requireSent || binding.sent)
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
        val old = udp.remove(key)
        if (old == null) {
            history[key]?.isolated = true
            return
        }
        old.isolated = true
        releaseUdp(key, old)
        if (key.remotePort == 53) dns?.retired(key)
    }

    @JvmOverloads
    @Synchronized fun admit(
        key: FlowKey, packet: ByteArray, ref: RouteRef, uid: Int, retransmission: Binding? = null
    ): Binding? {
        if (managed && active[ref.id] != ref) return null
        val time = now()
        // When full, an otherwise healthy route should not have to wait
        // for the next ten-second sweep. Never rescan per rejected packet.
        val pressure = time >= earliestUdpExpiry && time >= nextPressureSweep &&
            key.protocol == 17 && !udpBudget.fits(udpCounts[ref.id] ?: 0, 1) && key !in udp
        if (time >= nextSweep || pressure) {
            if (pressure) nextPressureSweep = time + 500
            val started = System.nanoTime()
            tcp.entries.removeIf { (flow, value) ->
                val idle = expired(flow, value, time)
                if (idle) releaseTcp(value.ref)
                idle
            }
            retiredTcp.entries.removeIf { (flow, value) -> expired(flow, value, time) }
            earliestUdpExpiry = Long.MAX_VALUE
            udp.entries.removeIf { (flow, value) ->
                val idle = expired(flow, value, time)
                if (idle) releaseUdp(flow, value)
                else earliestUdpExpiry = minOf(earliestUdpExpiry, value.seen + UDP_IDLE)
                idle
            }
            nextSweep = time + 10_000
            metrics?.swept(System.nanoTime() - started)
        }
        val entries = entries(key)
        val previous = entries[key]
        // A matching SYN reused a live owner rather than doing a new lookup.
        // It cannot recreate a connection after a reset or timeout.
        if (retransmission != null &&
            (previous !== retransmission || expired(key, retransmission, time))) return null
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
        if (!open) return null
        if (key.protocol == 17) {
            if (previous == null) {
                val count = udpCounts[ref.id] ?: 0
                if (!udpBudget.fits(count, 1)) {
                    metrics?.udpFull()
                    return null
                }
                udpBudget.adjust(count, count + 1)
                udpCounts[ref.id] = count + 1
            }
            earliestUdpExpiry = minOf(earliestUdpExpiry, time + UDP_IDLE)
            history.remove(key)
        } else {
            val retired = retiredTcp[key]
            if (retired != null && retired.initialSeq == seq && !expired(key, retired, time)) return null
            if (previous?.ref?.id != ref.id) {
                val count = tcpCounts[ref.id] ?: 0
                if (count >= tcpLimit || (previous == null && tcp.size >= LIMIT)) {
                    metrics?.tcpFull()
                    return null
                }
                if (previous != null) releaseTcp(previous.ref)
                tcpCounts[ref.id] = count + 1
            }
            retired?.superseded = true
        }
        return Binding(ref, uid, seq, time).also { entries[key] = it }
    }

    // Only remember a specific contiguous segment that actually failed
    // delivery on B. Never infer a gap from an arbitrary remote reset.
    @Synchronized fun missedReply(key: FlowKey, binding: Binding, packet: ByteArray) {
        if (tcp[key] === binding && binding.serverKnown && packet[33].toInt() == 0x18 &&
            key.tcpSequence(packet) == binding.serverNext && key.tcpEnd(packet) != binding.serverNext) {
            binding.missedEnd = key.tcpEnd(packet)
        }
    }

    // When the remote socket aborts immediately after that segment, A's
    // SND.NXT is ahead of B's RCV.NXT. A receiver can challenge this reset,
    // but the relay socket is already gone. Require both sequence numbers
    // to match this binding before generating a local reset for the TUN.
    @Synchronized fun alignReset(key: FlowKey, binding: Binding, packet: ByteArray) {
        val end = binding.missedEnd ?: return
        if (tcp[key] !== binding || key.tcpSequence(packet) != end || key.tcpAck(packet) != binding.clientNext) return
        vpnResets?.packet(PolicyResets.Reset(key, binding, localOnly = true), toClient = true)?.copyInto(packet)
    }

    @Synchronized fun observe(key: FlowKey, binding: Binding, packet: ByteArray, reply: Boolean) {
        val entries = entries(key)
        if (entries[key] !== binding) {
            // Retirement can race a successful TUN write. Finish only the
            // original binding's sequence bookkeeping for its local reset.
            if (!reply || key.protocol != 6 || retiredTcp[key] !== binding) return
        } else {
            if (!reply) binding.sent = true
            binding.seen = now()
        }
        if (key.protocol != 6) return
        val flags = packet[33].toInt()
        if (binding.uid >= 0) {
            val end = key.tcpEnd(packet)
            if (!reply && end - binding.clientNext > 0) binding.clientNext = end
            // Android expects a reset at RCV.NXT. Never skip past a hole
            // merely because a later segment reached the TUN. A cumulative
            // ACK can advance across buffered data once the hole is filled.
            val contiguous = flags and 2 != 0 ||
                (binding.serverKnown && key.tcpSequence(packet) - binding.serverNext <= 0)
            if ((reply && contiguous) || (!reply && flags and 0x10 != 0)) {
                val next = if (reply) end else key.tcpAck(packet)
                if (!binding.serverKnown || next - binding.serverNext > 0) {
                    binding.serverNext = next
                    binding.missedEnd = null
                }
                binding.serverKnown = true
            }
        }
        if (flags and 4 != 0) remove(key, binding)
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
        if (key.protocol == 17) releaseUdp(key, binding) else releaseTcp(binding.ref)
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
