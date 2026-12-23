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
        const val WINDOW = QueueStats.WINDOW
    }
}

internal class AckDelays {
    private val delays = QueueDelayWindow()
    private var prioritized = 0L

    @Synchronized fun record(ms: Long, acks: Int, priority: Boolean) {
        delays.record(ms, acks)
        if (priority) prioritized += acks
    }

    @Synchronized fun sample(): AckDelay? {
        if (delays.count == 0L) return null
        val (p95, p99) = delays.percentiles()
        return AckDelay(delays.count, prioritized, p95, p99, delays.max)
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
    private class Packet(
        val bytes: ByteArray, val kind: Kind, val reserved: Boolean, val admitted: Long, val ready: Long = admitted
    )
    private val lock = Object()
    private val queue = ArrayList<Packet>(MAX_PENDING + 2)
    private val budget = CodedQueueBudget()
    private val metrics = QueueMetrics(clock)
    // Count regular admissions separately from the two overflow slots.
    private var queuedPackets = 0
    private var queuedBytes = 0
    private var reservedBytes = 0
    // Keep the original flow visible until its final segment has left.
    // A priority write can be in flight alongside that original packet.
    private var active: ByteArray? = null
    private var activeRemaining = 0
    private var promoted: ByteArray? = null
    @Volatile private var closed = false
    private val download = if (host) CodedTcp(maxTx, clock) else null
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
    fun queueWaitMs() = metrics.queueWaitMs()
    fun queueStats(): QueueStats = synchronized(lock) {
        metrics.sample(budget.limit, queuedBytes + reservedBytes, activeRemaining + (promoted?.size ?: 0))
    }

    // A handover freezes the producer before checking this. Closing discards
    // pending packets and must never be mistaken for a successful drain.
    fun isDrained() = synchronized(lock) {
        !closed && !metrics.waiting && active == null && queue.isEmpty()
    }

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
                // One attempt per blocked packet, even if another dequeue
                // wakes us before there is space for the whole packet.
                if (!metrics.waiting && download != null && relay != null && kind == Kind.DATA) {
                    lookAhead(relay, packet, size)
                }
                metrics.beginWait()
                try {
                    lock.wait()
                } catch (e: InterruptedException) {
                    metrics.cancelWait()
                    throw e
                }
            }
            if (closed) return
            metrics.endWait()
            queue.add(Packet(packet.copyOf(n), kind, reserved, clock(), ready))
            if (reserved) reservedBytes += n
            else {
                queuedPackets++
                queuedBytes += n
            }
            metrics.staged(queuedBytes + reservedBytes)
            if (queue.size == 1) lock.notifyAll()
        }
    }

    // Called under lock with a nonempty queue. Only the existing reserved
    // ACK slot may be used. No socket I/O or retained reference to relay.buf.
    private fun lookAhead(relay: BluetoothRelay, blocked: ByteArray, size: Int) {
        if (!canIdentify(blocked, size) || queue.any { it.reserved && it.kind == Kind.ACK }) return
        relay.takeBufferedAck { bytes, offset ->
            fun barrier(earlier: ByteArray) =
                !canIdentify(earlier) || BluetoothRelay.sameFlow(earlier, bytes, offset)
            if (BluetoothRelay.sameFlow(blocked, bytes, offset) ||
                active?.let(::barrier) == true || promoted?.let(::barrier) == true ||
                queue.any { barrier(it.bytes) }) return@takeBufferedAck false

            val ack = bytes.copyOfRange(offset, offset + BluetoothRelay.ACK_SIZE)
            queue.add(Packet(ack, Kind.ACK, reserved = true, admitted = clock()))
            reservedBytes += ack.size
            metrics.staged(queuedBytes + reservedBytes)
            true
        }
    }

    private fun remove(index: Int): Packet {
        val packet = queue.removeAt(index)
        if (packet.reserved) reservedBytes -= packet.bytes.size
        else {
            queuedPackets--
            queuedBytes -= packet.bytes.size
        }
        lock.notifyAll()
        return packet
    }

    private fun loop() {
        while (true) {
            val next = synchronized(lock) {
                active = null
                activeRemaining = 0
                while (!closed && queue.isEmpty()) lock.wait()
                if (closed) return
                remove(0).also {
                    active = it.bytes
                    activeRemaining = it.bytes.size
                }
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
                val count = download.forward(data, data.size, { prioritize(data) }) { part, n ->
                    writeData(next, part, n)
                }
                if (count > 1) splitPackets++
            } else writeData(next, data, data.size)
        }
    }

    private fun writeData(original: Packet, packet: ByteArray, n: Int) {
        write(original, packet, n)
        val earned = (n + BluetoothProtocol.RECORD_OVERHEAD) / 8
        credit = minOf(MAX_CREDIT, credit + earned)
        synCredit = minOf(MAX_SYN_CREDIT, synCredit + earned)
    }

    private fun prioritize(original: ByteArray) {
        val next = synchronized(lock) {
            if (closed || queue.isEmpty() || !canIdentify(original)) return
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
                if (BluetoothRelay.sameFlow(original, candidate.bytes)) continue
                if ((0 until i).any { BluetoothRelay.sameFlow(queue[it].bytes, candidate.bytes) }) continue
                reply = i
                // Even a later eligible pure ACK wins this boundary.
                if (candidate.kind == Kind.ACK) break
            }
            if (reply < 0) return
            remove(reply).also { promoted = it.bytes }
        }
        if (next.kind == Kind.ACK) writeAcks(next, true)
        else {
            write(next)
            val cost = next.bytes.size + BluetoothProtocol.RECORD_OVERHEAD
            credit -= cost
            synCredit = (synCredit - cost).coerceAtLeast(0)
        }
        synchronized(lock) { promoted = null }
    }

    private fun canIdentify(b: ByteArray, size: Int = b.size): Boolean {
        if (b[0].toInt() != 0x45 || b[6].toInt() and 0xbf != 0 || b[7].toInt() != 0) return false
        return when (b[9].toInt()) {
            6 -> size >= 40 && ((b[32].toInt() and 0xf0) shr 2) in 20..(size - 20)
            17 -> size >= 28 && ((b[24].toInt() and 255) * 256 + (b[25].toInt() and 255)) == size - 20
            else -> false
        }
    }

    private fun writeAcks(packet: Packet, priority: Boolean) {
        val count = packet.bytes.size / BluetoothRelay.ACK_SIZE
        write(packet, packets = count)
        delays.record((clock() - packet.ready).coerceAtLeast(0), count, priority)
    }

    private fun write(original: Packet, packet: ByteArray = original.bytes, n: Int = packet.size, packets: Int = 1) {
        val start = synchronized(lock) {
            if (closed) throw IOException("Closed")
            val now = clock()
            // Promoted packets are always sent whole. A pinned packet may
            // have many segments, only the first ends its queue residence.
            if (original.bytes !== active || activeRemaining == original.bytes.size) {
                metrics.dispatch(original.admitted, now, packets)
            }
            now
        }
        val saved = (packets - 1) * BluetoothProtocol.RECORD_OVERHEAD
        if (closed || send(packet, n, saved) == 0) {
            // PeerWire returns zero when a stop races the sender.
            close()
            throw IOException("Closed")
        }
        val elapsed = clock() - start
        synchronized(lock) {
            metrics.wrote(n, elapsed)
            if (original.bytes === active) {
                // A non-final split repeats the original 20 + 20 byte headers.
                activeRemaining = if (n < activeRemaining) activeRemaining - n + 40 else 0
            }
        }
        budget.wrote(n + BluetoothProtocol.RECORD_OVERHEAD, elapsed)
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            queries?.clear()
            queue.clear()
            queuedPackets = 0
            queuedBytes = 0
            reservedBytes = 0
            active = null
            activeRemaining = 0
            promoted = null
            metrics.cancelWait()
            lock.notifyAll()
        }
    }
}
