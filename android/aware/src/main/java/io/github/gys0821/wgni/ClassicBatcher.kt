package io.github.gys0821.wgni

import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread

// Adapted from carotinoid/wireless_gnirehtet's Classic PacketBatcher.
// One sender per authenticated RFCOMM socket. The sole producer can reuse
// its TUN/relay packet as soon as enqueue returns. No I/O under the queue lock.
internal class ClassicBatcher(
    private val host: Boolean,
    private val send: (ByteArray, Int, Int, Int) -> Unit,
    private val failure: (Exception) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) : Closeable {
    private companion object {
        // Four typical 990-byte RFCOMM frames including the WGB2 length and tag.
        const val BATCH = 4 * 990 - BluetoothProtocol.RECORD_OVERHEAD
        const val COALESCE_NS = 1_500_000L
        const val LOW_LIMIT = 16 * 1024
        const val SLOW_MS = 1_000L
        const val RECENT_MS = 10_000L
        const val TCP_HEADERS = 40 // CodedTcp splits only ordinary IPv4 + TCP headers.
    }

    // Even the smallest frame has a 20-byte IPv4 header. Keep timestamps
    // alongside the buffer in packet order, including each ACK of a group
    // that crosses record boundaries. ACK readiness precedes admission.
    private class Buffer {
        val data = ByteArray(ClassicQueueBudget.MAX)
        val admissions = LongArray(data.size / 20)
        var packetCount = 0
        var dispatched = 0
        val ackTimes = LongArray(data.size / BluetoothRelay.ACK_SIZE)
        var ackCount = 0
    }

    private val lock = Object()
    private val budget = ClassicQueueBudget()
    private val metrics = QueueMetrics(clock)
    private val delays = AckDelays()
    private var staging = Buffer()
    private var sending = Buffer()
    private var staged = 0
    private var inFlightBytes = 0
    private var deadline = 0L
    private var flush = false
    // Only the writer changes segmentation mode, between original packets.
    private var lastSlow = Long.MIN_VALUE
    private var splitter: CodedTcp? = null
    @Volatile var splitPackets = 0L
        private set
    @Volatile private var closed = false

    init {
        thread(name = "WGNI RFCOMM batch", isDaemon = true) { loop() }
    }

    fun queueWaitMs() = metrics.queueWaitMs()
    fun outstandingBytes() = synchronized(lock) { staged + inFlightBytes + metrics.waitingBytes }
    fun queueStats() = synchronized(lock) { metrics.sample(budget.limit, staged, inFlightBytes) }
    fun ackDelay() = delays.sample()
    fun isDrained() = synchronized(lock) {
        !closed && !metrics.waiting && staged == 0 && inFlightBytes == 0
    }

    fun enqueue(packet: ByteArray, size: Int, relay: BluetoothRelay? = null) {
        if (size <= 0 || Frames.completeSize(packet, 0, size) != size) throw IOException("Invalid IPv4 frame")
        val ack = size == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(packet, 0)
        val ready = if (ack) clock() else 0L
        val count = if (host && ack && relay != null) relay.appendAcks(packet, size) else size
        synchronized(lock) {
            // A smaller limit only affects future admissions. Even the largest
            // complete IPv4 datagram can always enter an empty staging buffer.
            while (!closed && staged > 0 && staged + count > budget.limit) {
                metrics.beginWait(count)
                flush = true
                lock.notifyAll()
                try {
                    lock.wait()
                } catch (e: InterruptedException) {
                    metrics.cancelWait()
                    throw e
                }
            }
            if (closed) return
            metrics.endWait()
            if (staged == 0) deadline = System.nanoTime() + COALESCE_NS
            packet.copyInto(staging.data, staged, 0, count)
            val admitted = clock()
            repeat(count / size) {
                staging.admissions[staging.packetCount++] = admitted
                if (ack) staging.ackTimes[staging.ackCount++] = ready
            }
            staged += count
            metrics.staged(staged)
            // Never wait to fill an ACK group. The relay reader already
            // collected complete ACKs from its in-memory read-ahead buffer.
            if ((host && ack) || staged >= BATCH) flush = true
            if (staged == count || flush) lock.notifyAll()
        }
    }

    private fun loop() {
        try {
            while (!closed) {
                val total = synchronized(lock) {
                    // Only delay the start of an idle burst. When a write was
                    // slow, send the pending buffer immediately on its return.
                    val idle = staged == 0
                    while (!closed && staged == 0) lock.wait()
                    while (idle && !closed && !flush) {
                        val left = deadline - System.nanoTime()
                        if (left <= 0) break
                        lock.wait(left / 1_000_000, (left % 1_000_000).toInt())
                    }
                    if (closed) return
                    val swap = sending
                    sending = staging
                    staging = swap
                    staging.packetCount = 0
                    staging.dispatched = 0
                    staging.ackCount = 0
                    val bytes = staged
                    inFlightBytes = bytes
                    staged = 0
                    flush = false
                    lock.notifyAll()
                    bytes
                }
                drain(total)
            }
        } catch (e: Exception) {
            if (!closed) {
                close()
                failure(e)
            }
        }
    }

    private fun drain(initial: Int) {
        var total = initial
        var offset = 0
        var ackIndex = 0
        while (!closed && offset < total) {
            var end = offset
            var packets = 0
            var ackRunBytes = 0
            var acks = 0
            var saved = 0
            while (end < total) {
                val n = Frames.completeSize(sending.data, end, total)
                if (n == 0) throw IOException("Invalid IPv4 frame")
                // An oversized packet occupies its own batch.
                if (end != offset && end + n - offset > BATCH) break
                // Keep queued data and ACKs in order in the same record.
                // Bound and count only consecutive pure ACKs from the relay.
                if (n == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(sending.data, end)) {
                    if (host) {
                        if (ackRunBytes >= BluetoothRelay.CLASSIC_ACK_LIMIT) break
                        if (ackRunBytes > 0) saved += BluetoothProtocol.RECORD_OVERHEAD
                        ackRunBytes += n
                    }
                    acks++
                } else ackRunBytes = 0
                packets++
                end += n
            }
            val tcp = splitter
            if (tcp != null && end - offset > BATCH) {
                total = sendLarge(tcp, offset, end, total, ackIndex)
            } else write(sending.data, offset, end - offset, saved, total - end, packets) { finish ->
                repeat(acks) {
                    delays.record((finish - sending.ackTimes[ackIndex++]).coerceAtLeast(0), 1, priority = false)
                }
            }
            offset = end
        }
    }

    private fun sendLarge(tcp: CodedTcp, offset: Int, end: Int, initial: Int, ackIndex: Int): Int {
        // CodedTcp reads at offset zero. Reuse already sent space, leaving
        // the next packet untouched. Ineligible datagrams pass through intact.
        val data = sending.data
        if (offset > 0) data.copyInto(data, 0, offset, end)
        val size = end - offset
        var remaining = size
        var total = initial
        tcp.forward(data, size, betweenSegments = {
            // CodedTcp invokes this only between two verified TCP segments.
            // One independent ACK may pass, then the original must advance.
            val ack = takeAck(tcp, end, total, ackIndex)
            if (ack != null) {
                if (ack.fromSending) total -= ack.bytes.size
                write(ack.bytes, 0, ack.bytes.size, 0, total - end + remaining, 0, ack.admitted) { finish ->
                    delays.record(finish - ack.ready, 1, priority = true)
                }
            }
        }) { part, n ->
            val first = remaining == size
            // Only the last segment retires the original packet's headers.
            remaining = if (remaining == n) 0 else remaining - (n - TCP_HEADERS)
            write(part, 0, n, 0, total - end + remaining, if (first) 1 else 0) {
                if (remaining == 0 && n < size) splitPackets++
            }
        }
        return total
    }

    private class EarlyAck(val bytes: ByteArray, val admitted: Long, val ready: Long, val fromSending: Boolean)

    // Consider only the first unsent ACK across both buffers. Never split a
    // run of ACKs, including a mixed-flow relay group or a run across buffers.
    // The writer owns sending. Holding lock also freezes the producer's buffer
    // until we have detached the ACK and transferred its byte accounting.
    private fun takeAck(tcp: CodedTcp, end: Int, total: Int, ackIndex: Int): EarlyAck? = synchronized(lock) {
        if (closed) return null
        val current = ackIndex < sending.ackCount
        if (!current && staging.ackCount == 0) return null
        val buffer = if (current) sending else staging
        val limit = if (current) total else staged
        val index = if (current) ackIndex else 0
        var offset = if (current) end else 0
        var packet = buffer.dispatched
        while (offset < limit) {
            val n = Frames.completeSize(buffer.data, offset, limit)
            if (n == 0) return null
            if (n == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(buffer.data, offset)) break
            offset += n
            packet++
        }
        if (offset == limit) return null
        val next = offset + BluetoothRelay.ACK_SIZE
        if (limit - next >= BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(buffer.data, next)) return null
        if (current && next == limit && staged >= BluetoothRelay.ACK_SIZE &&
            BluetoothRelay.isAck(staging.data, 0)) return null

        val bytes = buffer.data.copyOfRange(offset, next)
        // The split original lives at offset zero, even after a sent prefix.
        if (!tcp.validAck(bytes) || BluetoothRelay.sameFlow(bytes, sending.data) ||
            !canPass(bytes, sending.data, end, if (current) offset else total) ||
            (!current && !canPass(bytes, staging.data, 0, offset))) return null

        val ack = EarlyAck(bytes, buffer.admissions[packet], buffer.ackTimes[index], current)
        buffer.data.copyInto(buffer.data, offset, next, limit)
        buffer.admissions.copyInto(buffer.admissions, packet, packet + 1, buffer.packetCount)
        buffer.packetCount--
        buffer.ackTimes.copyInto(buffer.ackTimes, index, index + 1, buffer.ackCount)
        buffer.ackCount--
        if (!current) {
            staged -= bytes.size
            inFlightBytes += bytes.size
            lock.notifyAll()
        }
        ack
    }

    private fun canPass(ack: ByteArray, data: ByteArray, start: Int, end: Int): Boolean {
        var offset = start
        while (offset < end) {
            val size = Frames.completeSize(data, offset, end)
            if (size == 0 || !BluetoothRelay.canIdentify(data, size, offset) ||
                BluetoothRelay.sameFlow(ack, data, offset)) return false
            offset += size
        }
        return true
    }

    private inline fun write(
        data: ByteArray, offset: Int, size: Int, saved: Int, remaining: Int, packets: Int,
        earlyAdmission: Long? = null, completed: (Long) -> Unit
    ) {
        val start = synchronized(lock) {
            if (closed) throw IOException("Closed")
            val now = clock()
            if (earlyAdmission != null) metrics.dispatch(earlyAdmission, now)
            repeat(packets) { metrics.dispatch(sending.admissions[sending.dispatched++], now) }
            now
        }
        send(data, offset, size, saved)
        val finish = clock()
        synchronized(lock) {
            if (closed) throw IOException("Closed")
            completed(finish)
            inFlightBytes = remaining
            metrics.wrote(size, finish - start)
            val previous = budget.limit
            budget.wrote(size, finish - start)
            if (budget.limit > previous && metrics.waiting) lock.notifyAll()
        }
        if (host) tuneSplit(size, start, finish)
    }

    private fun tuneSplit(size: Int, start: Long, finish: Long) {
        if (splitter != null) {
            // The current original packet still uses its local splitter.
            if (budget.limit > LOW_LIMIT) splitter = null
        } else if (size > BATCH) {
            val slow = finish - start >= SLOW_MS
            if (slow && budget.limit <= LOW_LIMIT && lastSlow != Long.MIN_VALUE && start - lastSlow <= RECENT_MS) {
                splitter = CodedTcp(clock = clock)
                lastSlow = Long.MIN_VALUE
            } else lastSlow = if (slow) finish else Long.MIN_VALUE
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            metrics.cancelWait()
            staged = 0
            inFlightBytes = 0
            lock.notifyAll()
        }
    }
}
