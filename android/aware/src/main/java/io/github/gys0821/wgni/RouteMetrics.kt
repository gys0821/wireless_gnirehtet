package io.github.gys0821.wgni

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray

// Live, per-attempt aggregates only. Never retain tuples, UIDs, peer keys or packets.
// Direction is relative to the device showing the counters.
internal data class Timing(val count: Long, val p95Us: Long, val p99Us: Long = p95Us)

private const val BINS = 55

private inline fun timing(bucket: (Int) -> Long): Timing {
    var count = 0L
    for (i in 0 until BINS) count += bucket(i)
    if (count == 0L) return Timing(0, 0)
    val rank95 = count - count / 20
    val rank99 = count - count / 100
    var seen = 0L
    var p95 = 0L
    for (i in 0 until BINS) {
        seen += bucket(i)
        if (seen >= rank95 && p95 == 0L) p95 = 1L shl i
        if (seen >= rank99) return Timing(count, p95, 1L shl i)
    }
    error("Invalid latency sample")
}

private class Durations {
    // Upper bounds 1, 2, 4, ... microseconds. Even Long.MAX_VALUE ns fits.
    private val buckets = AtomicLongArray(BINS)

    fun add(nanos: Long) {
        val below = (nanos.coerceAtLeast(1L) - 1) / 1000
        buckets.incrementAndGet(64 - java.lang.Long.numberOfLeadingZeros(below))
    }

    // Live histograms only grow. No writer needs to take a UI lock.
    fun sample() = timing { buckets[it] }
    fun snapshot() = LongArray(BINS) { buckets[it] }
}

internal data class LookupStats(
    val time: Timing, val over5Ms: Long, val over20Ms: Long, val over100Ms: Long
)

private class Lookups {
    private val times = Durations()
    private val to20 = AtomicLong()
    private val to100 = AtomicLong()
    private val above100 = AtomicLong()

    fun add(nanos: Long) {
        times.add(nanos)
        // Histogram buckets straddle these cutoffs. Count disjoint intervals
        // exactly, with just one additional increment for slow lookups.
        when {
            nanos > 100_000_000L -> above100.incrementAndGet()
            nanos > 20_000_000L -> to100.incrementAndGet()
            nanos > 5_000_000L -> to20.incrementAndGet()
        }
    }

    fun sample(total: LongArray): LookupStats {
        val own = times.snapshot()
        for (i in own.indices) total[i] += own[i]
        val slow = above100.get()
        val delayed = to100.get() + slow
        return LookupStats(timing { own[it] }, to20.get() + delayed, delayed, slow)
    }
}

internal data class PacketStats(
    val packets: Long, val peak: Int, val wait: Timing, val owner: Timing, val write: Timing,
    val overflow: Long, val expired: Long, val rejected: Long, val pauses: Long,
    val tunBusy: Long, val tunLost: Long, val limited: Long,
    val tcpOwner: LookupStats, val udpOwner: LookupStats
) {
    val full get() = overflow - limited
}

internal class PacketMetrics {
    private val packets = AtomicLong()
    private val peak = AtomicInteger()
    private val waits = Durations()
    private val owners = Durations()
    private val tcpOwners = Lookups()
    private val udpOwners = Lookups()
    private val writes = Durations()
    private val full = AtomicLong()
    private val limited = AtomicLong()
    private val expired = AtomicLong()
    private val rejected = AtomicLong()
    private val pauses = AtomicLong()
    private val tunBusy = AtomicLong()
    private val tunLost = AtomicLong()

    fun packet() { packets.incrementAndGet() }
    fun waited(nanos: Long) = waits.add(nanos)
    fun lookup(nanos: Long) = owners.add(nanos)
    fun lookup(nanos: Long, protocol: Int) = when (protocol) {
        6 -> tcpOwners.add(nanos)
        17 -> udpOwners.add(nanos)
        else -> lookup(nanos)
    }
    fun wrote(nanos: Long) = writes.add(nanos)
    fun overflow() { full.incrementAndGet() }
    fun limited() { limited.incrementAndGet() }
    fun expired() { expired.incrementAndGet() }
    fun rejected() { rejected.incrementAndGet() }
    fun paused() { pauses.incrementAndGet() }
    fun tunBusy() { tunBusy.incrementAndGet() }
    fun tunLost() { tunLost.incrementAndGet() }
    fun queued(depth: Int) {
        var old = peak.get()
        while (depth > old && !peak.compareAndSet(old, depth)) old = peak.get()
    }

    fun sample(): PacketStats {
        // Combine the same snapshots the protocol rows use. The common lookup
        // path increments a single bucket, even with diagnostics enabled.
        val total = owners.snapshot()
        val tcp = tcpOwners.sample(total)
        val udp = udpOwners.sample(total)
        val early = limited.get()
        return PacketStats(packets.get(), peak.get(), waits.sample(), timing { total[it] },
            writes.sample(), full.get() + early, expired.get(), rejected.get(), pauses.get(),
            tunBusy.get(), tunLost.get(), early, tcp, udp)
    }
}

internal data class RelayStats(
    val tcp: Int, val udp: Int, val peak: Int, val retransmissions: Long,
    val inboxDrops: Long, val udpDrops: Long, val capacityDrops: Long, val inboxLimited: Long = 0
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
