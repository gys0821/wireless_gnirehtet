package io.github.gys0821.wgni

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray

// Live, per-attempt aggregates only. Never retain tuples, UIDs, peer keys or packets.
// Direction is relative to the device showing the counters.
internal data class Timing(val count: Long, val p95Us: Long)

private class Durations {
    // Upper bounds 1, 2, 4, ... microseconds. Even Long.MAX_VALUE ns fits.
    private val buckets = AtomicLongArray(55)

    fun add(nanos: Long) {
        val below = (nanos.coerceAtLeast(1L) - 1) / 1000
        buckets.incrementAndGet(64 - java.lang.Long.numberOfLeadingZeros(below))
    }

    fun sample(): Timing {
        // Live histograms only grow. Concurrent samples can shift the
        // approximate percentile, but no writer needs to take a UI lock.
        var count = 0L
        for (i in 0 until buckets.length()) count += buckets[i]
        if (count == 0L) return Timing(0, 0)
        var rank = count - count / 20
        for (i in 0 until buckets.length()) {
            rank -= buckets[i]
            if (rank <= 0) return Timing(count, 1L shl i)
        }
        error("Invalid latency sample")
    }
}

internal data class PacketStats(
    val packets: Long, val peak: Int, val wait: Timing, val owner: Timing, val write: Timing,
    val overflow: Long, val expired: Long, val rejected: Long, val pauses: Long,
    val tunBusy: Long, val tunLost: Long
)

internal class PacketMetrics {
    private val packets = AtomicLong()
    private val peak = AtomicInteger()
    private val waits = Durations()
    private val owners = Durations()
    private val writes = Durations()
    private val overflow = AtomicLong()
    private val expired = AtomicLong()
    private val rejected = AtomicLong()
    private val pauses = AtomicLong()
    private val tunBusy = AtomicLong()
    private val tunLost = AtomicLong()

    fun packet() { packets.incrementAndGet() }
    fun waited(nanos: Long) = waits.add(nanos)
    fun lookup(nanos: Long) = owners.add(nanos)
    fun wrote(nanos: Long) = writes.add(nanos)
    fun overflow() { overflow.incrementAndGet() }
    fun expired() { expired.incrementAndGet() }
    fun rejected() { rejected.incrementAndGet() }
    fun paused() { pauses.incrementAndGet() }
    fun tunBusy() { tunBusy.incrementAndGet() }
    fun tunLost() { tunLost.incrementAndGet() }
    fun queued(depth: Int) {
        var old = peak.get()
        while (depth > old && !peak.compareAndSet(old, depth)) old = peak.get()
    }

    fun sample() = PacketStats(packets.get(), peak.get(), waits.sample(), owners.sample(),
        writes.sample(), overflow.get(), expired.get(), rejected.get(), pauses.get(),
        tunBusy.get(), tunLost.get())
}

internal data class RelayStats(
    val tcp: Int, val udp: Int, val peak: Int, val retransmissions: Long,
    val inboxDrops: Long, val udpDrops: Long, val capacityDrops: Long
)

internal data class Directions(val toPeer: PacketStats, val fromPeer: PacketStats)
internal data class PerformanceSample(
    val attempt: Any, val time: Long, val direct: Directions, val vpn: Directions,
    val other: Directions, val relay: RelayStats?,
    val sweeps: Timing, val tcpFull: Long, val udpFull: Long
)

internal class RouteMetrics {
    // The same registration table and occasional expiry pass serve both routes.
    private val sweeps = Durations()
    private val tcpFull = AtomicLong()
    private val udpFull = AtomicLong()
    fun swept(nanos: Long) = sweeps.add(nanos)
    fun tcpFull() { tcpFull.incrementAndGet() }
    fun udpFull() { udpFull.incrementAndGet() }

    private val token = Any()
    private val outgoing = Array(3) { PacketMetrics() }
    private val incoming = Array(3) { PacketMetrics() }
    // The handshake reserves 0 and 1. Unknown owners and extension routes
    // share the last bucket, so the peer cannot choose new metric keys.
    private fun index(ref: RouteRef?) = when (ref?.id) {
        0 -> 0
        1 -> 1
        else -> 2
    }
    fun toPeer(ref: RouteRef?) = outgoing[index(ref)]
    fun fromPeer(ref: RouteRef?) = incoming[index(ref)]
    private fun directions(i: Int) = Directions(outgoing[i].sample(), incoming[i].sample())
    fun sample(relay: RelayStats? = null) = PerformanceSample(token, System.nanoTime(),
        directions(0), directions(1), directions(2), relay, sweeps.sample(), tcpFull.get(), udpFull.get())
}
