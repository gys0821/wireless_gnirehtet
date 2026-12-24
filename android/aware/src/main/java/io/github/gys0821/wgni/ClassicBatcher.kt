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
        const val ACK = BluetoothRelay.ACK_SIZE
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

        fun removeAcks(offset: Int, limit: Int, bytes: Int, packet: Int, index: Int) {
            val count = bytes / ACK
            data.copyInto(data, offset, offset + bytes, limit)
            admissions.copyInto(admissions, packet, packet + count, packetCount)
            packetCount -= count
            ackTimes.copyInto(ackTimes, index, index + count, ackCount)
            ackCount -= count
        }
    }

    // A single writer owns this scratch group until write() completes. Verify
    // every checksum and keep duplicate ACKs and window updates in wire order.
    private class AckRun {
        val bytes = ByteArray(BluetoothRelay.CLASSIC_ACK_LIMIT)
        val admitted = LongArray(bytes.size / ACK)
        val ready = LongArray(admitted.size)
        private val scratch = ByteArray(ACK)
        private val validator = CodedTcp()
        var size = 0
        var fromSending = 0

        fun collect(buffer: Buffer, offset: Int, limit: Int, packet: Int, index: Int): Boolean {
            var pos = offset
            while (limit - pos >= ACK && BluetoothRelay.isAck(buffer.data, pos)) {
                if (size == bytes.size || (size > 0 && !BluetoothRelay.sameFlow(bytes, buffer.data, pos))) {
                    return false
                }
                buffer.data.copyInto(scratch, 0, pos, pos + ACK)
                if (!validator.validAck(scratch)) return false
                scratch.copyInto(bytes, size)
                val i = (pos - offset) / ACK
                admitted[size / ACK] = buffer.admissions[packet + i]
                ready[size / ACK] = buffer.ackTimes[index + i]
                size += ACK
                pos += ACK
            }
            return true
        }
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
    private val priority by lazy(LazyThreadSafetyMode.NONE) { AckRun() }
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
            // Even without splitting, a detached buffer can hold many seconds
            // of traffic. On both devices allow one run between data records
            // when sustained backpressure has reduced the admission budget.
            if (end < total && acks == 0 && budget.limit <= LOW_LIMIT) {
                total = sendPriority(end, total, ackIndex)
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
            // One independent run may pass, then the original must advance.
            total = sendPriority(end, total, ackIndex, remaining)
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

    private fun sendPriority(end: Int, total: Int, ackIndex: Int, remaining: Int = 0): Int {
        val run = takeAck(end, total, ackIndex, remaining > 0) ?: return total
        val left = total - run.fromSending
        val count = run.size / ACK
        val saved = if (host) (count - 1) * BluetoothProtocol.RECORD_OVERHEAD else 0
        write(run.bytes, 0, run.size, saved, left - end + remaining, 0, run) { finish ->
            repeat(count) { delays.record(finish - run.ready[it], 1, priority = true) }
        }
        return left
    }

    // Consider only the first unsent run across both buffers. A mixed, damaged
    // or overlong run stays entirely in FIFO. Freeze the producer until both
    // the bytes and their packet metadata have transferred to the writer.
    private fun takeAck(end: Int, total: Int, ackIndex: Int, splitting: Boolean): AckRun? = synchronized(lock) {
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
        if (offset == limit || (!splitting && current && offset == end)) return null
        val run = priority
        run.size = 0
        if (!run.collect(buffer, offset, limit, packet, index)) return null
        run.fromSending = if (current) run.size else 0
        if (current && offset + run.size == limit && !run.collect(staging, 0, staged, 0, 0)) return null
        // A split original still has unsent bytes at offset zero. At a batch
        // boundary that original is complete, so only the unsent tail fences.
        if ((splitting && BluetoothRelay.sameFlow(run.bytes, sending.data)) ||
            !canPass(run.bytes, sending.data, end, if (current) offset else total) ||
            (!current && !canPass(run.bytes, staging.data, 0, offset))) return null

        if (current) sending.removeAcks(offset, total, run.fromSending, packet, index)
        val fromStaging = run.size - run.fromSending
        if (fromStaging > 0) {
            if (current) staging.removeAcks(0, staged, fromStaging, 0, 0)
            else staging.removeAcks(offset, staged, fromStaging, packet, 0)
            staged -= fromStaging
            inFlightBytes += fromStaging
            lock.notifyAll()
        }
        run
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
        early: AckRun? = null, completed: (Long) -> Unit
    ) {
        val start = synchronized(lock) {
            if (closed) throw IOException("Closed")
            val now = clock()
            if (early != null) repeat(early.size / ACK) { metrics.dispatch(early.admitted[it], now) }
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
