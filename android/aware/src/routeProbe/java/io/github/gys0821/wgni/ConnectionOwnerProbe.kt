package io.github.gys0821.wgni

import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.BitSet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// One per B transfer attempt. Test labels establish ground truth only. A label
// or source port alone must never authorize a packet.
internal class ConnectionOwnerProbe(
    private val target: InetSocketAddress,
    private val uidX: Int,
    private val uidY: Int,
    private val lookup: (Int, InetSocketAddress, InetSocketAddress) -> Int,
    private val nanoTime: () -> Long
) : PacketGate {
    constructor(
        target: InetSocketAddress, uidX: Int, uidY: Int,
        lookup: (Int, InetSocketAddress, InetSocketAddress) -> Int
    ) : this(target, uidX, uidY, lookup, System::nanoTime)

    private companion object {
        const val TCP = 6
        const val UDP = 17
        const val INVALID_UID = -1
        const val MAX_AGE_NS = 100_000_000L
        val TUN = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))
        val PREFIX = "WGNI-P0 ".toByteArray(Charsets.US_ASCII)
    }

    init {
        require(target.address is Inet4Address && target.port > 0)
        require(uidX > 0 && uidY > 0 && uidX != uidY)
    }

    private val destination = target.address.address
    private val source = TUN.address
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "WGNI P0 UID") }
    private val tcp = Stats()
    private val udp = Stats()
    private val connected = Stats()
    private val unconnected = Stats()
    private var excluded = 0L
    private var fatalErrors = 0L
    private var stopped = false
    private var packets = 0
    private var bytes = 0
    private val queues = mutableMapOf<Flow, ArrayDeque<Pending>>()

    // Source IP and destination endpoint are fixed for the lifetime of the probe.
    private data class Flow(val protocol: Int, val port: Int)
    private class Pending(
        val data: ByteArray, val x: Boolean, val submitted: Long, val stats: Stats, val mode: Stats?,
        val forward: (ByteArray, Int) -> Unit, val fatal: () -> Unit
    ) {
        inline fun count(update: Stats.() -> Unit) {
            stats.update()
            mode?.update()
        }
    }

    private class Stats {
        private val ports = BitSet()
        private val latency = LongArray(1001) // 100 µs buckets, final bucket includes the tail.
        private var decisions = 0L
        private var seen = 0L
        var firstUnknown = 0L
        var retryOk = 0L
        var unknown = 0L
        var unknownBytes = 0L
        var xToY = 0L
        var yToX = 0L
        var other = 0L
        var expired = 0L
        var overflow = 0L
        var dropped = 0L

        fun seenPackets() = seen != 0L

        fun received(port: Int) {
            ports.set(port)
            seen++
        }

        fun timed(ns: Long) {
            decisions++
            latency[(ns / 100_000L).coerceIn(0L, 1000L).toInt()]++
        }

        private fun percentile(p: Int): String {
            if (decisions == 0L) return "-"
            var rank = (p * decisions + 99) / 100
            for (i in latency.indices) {
                rank -= latency[i]
                if (rank <= 0) return if (i == latency.lastIndex) "100+" else "${i / 10}.${i % 10}"
            }
            return "-"
        }

        override fun toString() = "packets=$seen flows=${ports.cardinality()} " +
            "UID p50/p95=${percentile(50)}/${percentile(95)}ms firstUnknown=$firstUnknown retryOK=$retryOk " +
            "unknown=$unknown/${unknownBytes}B X→Y=$xToY Y→X=$yToX other=$other " +
            "expired=$expired overflow=$overflow drop=$dropped"
    }

    @Synchronized fun summary() = buildString {
        append("excluded=$excluded pending=$packets fatal=$fatalErrors\nTCP $tcp\nUDP $udp")
        if (connected.seenPackets()) append("\nUDP-c $connected")
        if (unconnected.seenPackets()) append("\nUDP-u $unconnected")
    }

    private fun ByteArray.port(offset: Int) = (this[offset].toInt() and 255) * 256 +
        (this[offset + 1].toInt() and 255)

    // Only inspect a bounded, exact ASCII test envelope at the test endpoint.
    private fun udpLabel(packet: ByteArray, size: Int): Boolean? {
        if (size !in 40..87 || packet[37].toInt() != 32 || packet[size - 1].toInt() != 10) return null
        for (i in PREFIX.indices) if (packet[28 + i] != PREFIX[i]) return null
        for (i in 38 until size - 1) {
            val c = packet[i].toInt().toChar()
            if (c !in 'a'..'z' && c !in 'A'..'Z' && c !in '0'..'9' && c != '_' && c != '-') return null
        }
        return when (packet[36].toInt().toChar()) {
            'X' -> true
            'Y' -> false
            else -> null
        }
    }

    private fun label(packet: ByteArray, size: Int): Boolean? {
        if (!Frames.allowed(packet, size) || packet.port(22) != target.port || packet.port(20) == 0) return null
        for (i in 0..3) if (packet[12 + i] != source[i] || packet[16 + i] != destination[i]) return null
        return when (packet[9].toInt()) {
            TCP -> when (packet.port(20)) {
                in 32000..32999 -> true
                in 33000..33999 -> false
                else -> null
            }
            UDP -> udpLabel(packet, size)
            else -> null
        }
    }

    @Synchronized override fun submit(
        packet: ByteArray, size: Int, forward: (ByteArray, Int) -> Unit, fatal: () -> Unit
    ) {
        if (stopped) return
        val submitted = nanoTime()
        val x = label(packet, size)
        if (x == null) {
            excluded++
            return
        }
        val flow = Flow(packet[9].toInt(), packet.port(20))
        val stats = if (flow.protocol == TCP) tcp else udp
        val mode = if (flow.protocol == UDP) when (packet[38].toInt().toChar()) {
            'c' -> connected
            'u' -> unconnected
            else -> null
        } else null
        stats.received(flow.port)
        mode?.received(flow.port)
        val queue = queues[flow]
        if ((queue?.size ?: 0) >= 8 || packets >= 256 || bytes + size > 512 * 1024) {
            stats.overflow++
            stats.dropped++
            mode?.apply {
                overflow++
                dropped++
            }
            return
        }
        val item = Pending(packet.copyOf(size), x, submitted, stats, mode, forward, fatal)
        packets++
        bytes += size
        if (queue != null) queue.addLast(item) else {
            queues[flow] = ArrayDeque<Pending>().also { it.addLast(item) }
            worker.execute { resolve(flow, item) }
        }
    }

    // Only the head of a flow is scheduled. Other flows can progress during
    // the retry delay. The original TUN reader never waits for Binder or I/O.
    private fun resolve(flow: Flow, item: Pending, firstLookup: Long? = null) {
        try {
            synchronized(this) {
                if (stopped || expired(flow, item, nanoTime(), firstLookup)) return
            }
            val local = InetSocketAddress(TUN, flow.port)
            val start = firstLookup ?: nanoTime()
            val owner = lookup(flow.protocol, local, target)
            synchronized(this) {
                if (stopped) return
                val end = nanoTime()
                if (owner == INVALID_UID && firstLookup == null) item.count { firstUnknown++ }
                if (expired(flow, item, end, start)) return
                if (owner == INVALID_UID && firstLookup == null) {
                    worker.schedule({ resolve(flow, item, start) }, 20L, TimeUnit.MILLISECONDS)
                    return
                }
                val match = owner == (if (item.x) uidX else uidY)
                item.count {
                    timed(end - start)
                    when {
                        match -> if (firstLookup != null) retryOk++
                        owner == INVALID_UID -> {
                            unknown++
                            unknownBytes += item.data.size
                        }
                        owner == uidY -> xToY++
                        owner == uidX -> yToX++
                        else -> other++
                    }
                    if (!match) dropped++
                }
                complete(flow, item)
                if (!match) return
            }
            // The attempt also checks its lifetime at the actual wire write.
            item.forward(item.data, item.data.size)
        } catch (_: Exception) {
            synchronized(this) {
                if (stopped) return
                fatalErrors++
                close()
            }
            item.fatal()
        }
    }

    private fun expired(flow: Flow, item: Pending, now: Long, firstLookup: Long?): Boolean {
        if (now - item.submitted < MAX_AGE_NS) return false
        item.count {
            if (firstLookup != null) timed(now - firstLookup)
            unknown++
            unknownBytes += item.data.size
            expired++
            dropped++
        }
        complete(flow, item)
        return true
    }

    private fun complete(flow: Flow, item: Pending) {
        val queue = queues.getValue(flow)
        queue.removeFirst()
        packets--
        bytes -= item.data.size
        val next = queue.firstOrNull()
        if (next == null) queues.remove(flow) else worker.execute { resolve(flow, next) }
    }

    @Synchronized override fun close() {
        if (stopped) return
        stopped = true
        for (queue in queues.values) for (item in queue) item.count { dropped++ }
        queues.clear()
        packets = 0
        bytes = 0
        worker.shutdownNow()
    }
}
