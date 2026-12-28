package io.github.gys0821.wgni

import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread

// Local latency from admission attempt (including backpressure) through a
// completed peer write. No addresses or packet contents leave the sender.
internal data class AckDelay(
    val count: Long, val prioritized: Long, val p95Ms: Long, val p99Ms: Long, val maxMs: Long
) {
    companion object {
        const val WINDOW = 256
    }
}

internal class AckDelays {
    private val recent = LongArray(AckDelay.WINDOW)
    private var count = 0L
    private var prioritized = 0L
    private var max = 0L

    @Synchronized fun record(ms: Long, acks: Int, priority: Boolean) {
        repeat(acks) { recent[(count++ % recent.size).toInt()] = ms }
        if (priority) prioritized += acks
        max = maxOf(max, ms)
    }

    // Only sort when diagnostics are requested, never on the packet path.
    @Synchronized fun sample(): AckDelay? {
        if (count == 0L) return null
        val sorted = recent.copyOf(minOf(count, recent.size.toLong()).toInt())
        sorted.sort()
        fun percentile(p: Int) = sorted[(sorted.size * p - 1) / 100]
        return AckDelay(count, prioritized, percentile(95), percentile(99), max)
    }
}

// One producer (A's relay or B's TUN) and one writer per active CoC. Only
// complete plaintext packets can change order. PeerWire still arbitrates
// controls at every record boundary and owns the encrypted stream.
internal class CodedSender(
    host: Boolean,
    private val send: (packet: ByteArray, size: Int, saved: Int) -> Int,
    private val failure: (Exception) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    maxTx: Int? = null
) : Closeable {
    private companion object {
        const val MAX_PENDING = 32
        const val MAX_CREDIT = CodedDnsQueries.MAX_PACKET + BluetoothProtocol.RECORD_OVERHEAD
        const val MAX_SYN_CREDIT = 256
    }

    private enum class Kind { DATA, ACK, SYN_ACK, DNS }
    private class Packet(val bytes: ByteArray, val kind: Kind, val ready: Long, val reserved: Boolean)
    private val lock = Object()
    private val queue = ArrayList<Packet>(MAX_PENDING + 2)
    private val budget = CodedQueueBudget()
    // Count regular admissions separately from the two overflow slots.
    private var queuedPackets = 0
    private var queuedBytes = 0
    @Volatile private var closed = false
    private val download = if (host) CodedTcp(maxTx, clock = clock) else null
    private val queries = if (host) CodedDnsQueries(clock) else null
    // One shared budget for DNS and SYN-ACK, with the original SYN-ACK
    // burst limit. Only the writer spends credit, in encrypted stream bytes.
    private var credit = MAX_CREDIT
    private var synCredit = MAX_SYN_CREDIT
    val tcpLimit get() = download?.limit
    @Volatile var splitPackets = 0L
        private set
    private val delays = AckDelays()
    fun ackDelay() = delays.sample()
    fun pending() = synchronized(lock) { queue.size }

    init {
        thread(name = "WGNI LE sender", isDaemon = true) {
            try {
                loop()
            } catch (e: Exception) {
                if (!closed) {
                    close()
                    failure(e)
                }
            }
        }
    }

    fun observeQuery(packet: ByteArray, size: Int) {
        if (queries == null || size !in 40..packet.size || packet[9].toInt() != 17) return
        synchronized(lock) {
            if (!closed) queries.observe(packet, size)
        }
    }

    fun enqueue(packet: ByteArray, size: Int, relay: BluetoothRelay? = null, dnsQuery: Boolean = false) {
        if (size <= 0 || Frames.completeSize(packet, 0, size) != size) throw IOException("Invalid IPv4 frame")
        val ack = size == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(packet, 0)
        val ready = if (ack) clock() else 0L
        // Only the producer touches the relay's read-ahead buffer. Each ACK
        // group belongs to one flow and keeps the original order and bytes.
        val n = if (ack && download != null && relay != null) relay.appendAcks(packet, size) else size
        synchronized(lock) {
            // Match at arrival, before backpressure can let a future query
            // retroactively qualify an unsolicited response.
            val kind = when {
                ack -> Kind.ACK
                queries == null -> if (dnsQuery && CodedDnsQueries.isQuery(packet, size)) Kind.DNS else Kind.DATA
                packet[9].toInt() == 17 && queries.consume(packet, size) -> Kind.DNS
                packet[9].toInt() == 6 && size == 40 && packet[32].toInt() == 0x50 &&
                    packet[33].toInt() == 0x12 -> Kind.SYN_ACK
                else -> Kind.DATA
            }
            // A full queue still accepts one ACK group (<=160 B) and one
            // DNS packet (<=540 B), in either order. Even at the smallest
            // budget an empty queue can accept a complete relay packet.
            var reserved = false
            while (!closed && queue.isNotEmpty() &&
                (queuedPackets >= MAX_PENDING || queuedBytes + n > budget.limit)) {
                if ((ack || kind == Kind.DNS) && queue.none { it.reserved && it.kind == kind }) {
                    reserved = true
                    break
                }
                lock.wait()
            }
            if (closed) return
            queue.add(Packet(packet.copyOf(n), kind, ready, reserved))
            if (!reserved) {
                queuedPackets++
                queuedBytes += n
            }
            if (queue.size == 1) lock.notifyAll()
        }
    }

    private fun remove(index: Int): Packet {
        val packet = queue.removeAt(index)
        if (!packet.reserved) {
            queuedPackets--
            queuedBytes -= packet.bytes.size
        }
        lock.notifyAll()
        return packet
    }

    private fun loop() {
        while (true) {
            val next = synchronized(lock) {
                while (!closed && queue.isEmpty()) lock.wait()
                if (closed) return
                remove(0)
            }
            if (next.kind == Kind.ACK) {
                writeAcks(next, false)
                continue
            }
            val data = next.bytes
            // Pin the oldest data packet. Allow at most one priority record
            // before each write, even when new ACKs keep arriving.
            prioritize(data)
            if (download != null && data.size >= CodedTcp.MIN_SEGMENT) {
                val count = download.forward(data, data.size, { prioritize(data) }, ::writeData)
                if (count > 1) splitPackets++
            } else writeData(data, data.size)
        }
    }

    private fun writeData(packet: ByteArray, n: Int) {
        write(packet, n)
        val earned = (n + BluetoothProtocol.RECORD_OVERHEAD) / 8
        credit = minOf(MAX_CREDIT, credit + earned)
        synCredit = minOf(MAX_SYN_CREDIT, synCredit + earned)
    }

    private fun prioritize(active: ByteArray) {
        val next = synchronized(lock) {
            if (closed || queue.isEmpty() || !canIdentify(active)) return
            var reply = -1
            for (i in queue.indices) {
                val candidate = queue[i]
                // Unknown headers and fragments are FIFO barriers. For a
                // split packet the original flow stays active until its tail.
                if (!canIdentify(candidate.bytes)) break
                if (candidate.kind != Kind.ACK) {
                    if (reply >= 0 || candidate.kind == Kind.DATA) continue
                    val cost = candidate.bytes.size + BluetoothProtocol.RECORD_OVERHEAD
                    if (cost > credit || (candidate.kind == Kind.SYN_ACK && cost > synCredit)) continue
                }
                if (BluetoothRelay.sameFlow(active, candidate.bytes)) continue
                if ((0 until i).any { BluetoothRelay.sameFlow(queue[it].bytes, candidate.bytes) }) continue
                // Even a later eligible pure ACK wins this boundary.
                if (candidate.kind == Kind.ACK) return@synchronized remove(i)
                reply = i
            }
            if (reply < 0) return
            remove(reply)
        }
        if (next.kind == Kind.ACK) writeAcks(next, true)
        else {
            write(next.bytes, next.bytes.size)
            val cost = next.bytes.size + BluetoothProtocol.RECORD_OVERHEAD
            credit -= cost
            synCredit = (synCredit - cost).coerceAtLeast(0)
        }
    }

    private fun canIdentify(b: ByteArray): Boolean {
        if (b[0].toInt() != 0x45 || b[6].toInt() and 0xbf != 0 || b[7].toInt() != 0) return false
        return when (b[9].toInt()) {
            6 -> b.size >= 40 && ((b[32].toInt() and 0xf0) shr 2) in 20..(b.size - 20)
            17 -> b.size >= 28 && ((b[24].toInt() and 255) * 256 + (b[25].toInt() and 255)) == b.size - 20
            else -> false
        }
    }

    private fun writeAcks(packet: Packet, priority: Boolean) {
        val count = packet.bytes.size / BluetoothRelay.ACK_SIZE
        write(packet.bytes, packet.bytes.size, (count - 1) * BluetoothProtocol.RECORD_OVERHEAD)
        delays.record((clock() - packet.ready).coerceAtLeast(0), count, priority)
    }

    private fun write(packet: ByteArray, n: Int, saved: Int = 0) {
        val start = clock()
        if (closed || send(packet, n, saved) == 0) {
            // PeerWire returns zero when a stop races the sender.
            close()
            throw IOException("Closed")
        }
        budget.wrote(n + BluetoothProtocol.RECORD_OVERHEAD, clock() - start)
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            queries?.clear()
            queue.clear()
            queuedPackets = 0
            queuedBytes = 0
            lock.notifyAll()
        }
    }
}
