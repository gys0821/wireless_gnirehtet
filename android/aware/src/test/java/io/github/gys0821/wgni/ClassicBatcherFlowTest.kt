package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class ClassicBatcherFlowTest {
    private val ack = relayTcpPacket(40, flags = 0x10)
    private fun other(size: Int) = sealRelayPacket(
        relayTcpPacket(size, flags = 0x10).apply { ByteBuffer.wrap(this).putShort(20, 444) }
    )

    // Advance the sender clock only with the writer blocked. An observed
    // write has started and cannot finish until the test explicitly allows it.
    private class Sender(host: Boolean) : AutoCloseable {
        val now = AtomicLong(0)
        val producer = AtomicReference<Thread>()
        val producerWaiting = CountDownLatch(2) // ACK ready, then admission wait.
        private val writes = LinkedBlockingQueue<Pair<ByteArray, Int>>()
        private val releases = LinkedBlockingQueue<Unit>()
        private val errors = LinkedBlockingQueue<Exception>()
        private val failure = AtomicReference<IOException>()
        val batcher = ClassicBatcher(host, { buf, offset, size, saved ->
            writes.add(buf.copyOfRange(offset, offset + size) to saved)
            check(releases.poll(5, SECONDS) != null)
            failure.get()?.let { throw it }
        }, { errors.add(it) }) {
            val ms = now.get()
            if (Thread.currentThread() === producer.get()) producerWaiting.countDown()
            ms
        }

        fun expect(bytes: ByteArray, saved: Int? = null) {
            val record = requireNotNull(writes.poll(3, SECONDS)) { "No write, errors: $errors" }
            assertArrayEquals(bytes, record.first)
            if (saved != null) assertEquals(saved, record.second)
            assertFalse(batcher.isDrained())
        }

        fun finish(elapsed: Long) {
            now.addAndGet(elapsed)
            releases.add(Unit)
        }

        fun awaitDrain() {
            val end = System.nanoTime() + SECONDS.toNanos(3)
            while (!batcher.isDrained() && System.nanoTime() < end) Thread.sleep(1)
            assertTrue(batcher.isDrained())
            assertNull(writes.poll())
            assertNull(errors.poll())
        }

        fun failWrite() {
            val fault = IOException("RFCOMM write failed")
            failure.set(fault)
            finish(0)
            assertSame(fault, errors.poll(3, SECONDS))
            assertFalse(batcher.isDrained())
            assertNull(writes.poll())
        }

        override fun close() {
            batcher.close()
            releases.add(Unit)
        }
    }

    private fun segments(packet: ByteArray) = buildList<ByteArray> {
        CodedTcp().forward(packet, packet.size) { bytes, n -> add(bytes.copyOf(n)) }
        check(size > 1)
    }

    private fun Sender.whole(packet: ByteArray, elapsed: Long) {
        batcher.enqueue(packet, packet.size)
        expect(packet)
        finish(elapsed)
        awaitDrain()
    }

    @Test fun independentAckGetsTheBoundaryBeforeTheFirstActualSplit() {
        Sender(true).use { sender ->
            val batcher = sender.batcher
            val large = relayTcpPacket(16_384)
            val parts = segments(large)
            val otherAck = other(40)
            batcher.enqueue(large, large.size)
            sender.expect(large)
            repeat(3) { batcher.enqueue(large, large.size) }
            batcher.enqueue(otherAck, otherAck.size)
            // The two initial slow records are still whole and FIFO.
            sender.finish(1000)
            sender.expect(large)
            sender.finish(1000)
            sender.expect(otherAck)
            val remaining = 2 * large.size
            assertEquals(remaining + otherAck.size, batcher.outstandingBytes())
            assertNull(batcher.ackDelay())
            sender.finish(2)
            for (part in parts + parts) {
                sender.expect(part)
                sender.finish(1)
            }
            sender.awaitDrain()
            assertEquals(AckDelay(1, 1, 2002, 2002, 2002), batcher.ackDelay())
            assertEquals(5L, batcher.queueStats().packets)
            assertEquals(2L, batcher.splitPackets)
            assertEquals(0, batcher.outstandingBytes())
        }
    }

    @Test fun slowWholeRecordsYieldEvenWhenIndividualWritesAreBelowOneSecond() {
        for ((size, count, elapsed) in listOf(Triple(4136, 12, 827L), Triple(16_384, 4, 992L))) {
            Sender(true).use { sender ->
                val batcher = sender.batcher
                val packets = List(count) { i ->
                    sealRelayPacket(relayTcpPacket(size).apply { ByteBuffer.wrap(this).putInt(24, 100 + i) })
                }
                batcher.enqueue(packets.first(), size)
                sender.expect(packets.first())
                packets.drop(1).forEach { batcher.enqueue(it, size) }
                val independent = other(40)
                batcher.enqueue(independent, independent.size)
                sender.finish(elapsed)
                sender.expect(packets[1])
                sender.finish(elapsed)
                sender.expect(independent)
                assertEquals(size * (count - 2) + 40, batcher.outstandingBytes())
                sender.finish(8)
                for (next in packets.drop(2)) {
                    sender.expect(next)
                    sender.finish(elapsed)
                }
                sender.awaitDrain()
                val delay = elapsed * 2 + 8
                assertEquals(AckDelay(1, 1, delay, delay, delay), batcher.ackDelay())
                assertEquals(0L, batcher.splitPackets)
                assertEquals(count + 1L, batcher.queueStats().packets)
            }
        }
    }

    @Test fun uploadsYieldAnIndependentRunBetweenBatchesAndPreserveWindowUpdates() {
        Sender(false).use { sender ->
            val batcher = sender.batcher
            val data = relayTcpPacket(1500)
            val independent = other(40)
            val window = sealRelayPacket(independent.clone().apply { ByteBuffer.wrap(this).putShort(34, 99) })
            batcher.enqueue(data, data.size)
            sender.expect(data)
            repeat(19) { batcher.enqueue(data, data.size) }
            batcher.enqueue(independent, 40)
            sender.finish(300)
            sender.expect(data + data)
            // The group straddles two buffers. Both ACKs must move together.
            batcher.enqueue(window, 40)
            sender.finish(600)
            sender.expect(data + data)
            sender.finish(600)
            sender.expect(independent + window, saved = 0)
            assertEquals(15 * data.size + 80, batcher.outstandingBytes())
            assertEquals(0, batcher.queueStats().queuedBytes)
            sender.finish(16)
            repeat(7) { sender.expect(data + data); sender.finish(600) }
            sender.expect(data)
            sender.finish(300)
            sender.awaitDrain()
            assertEquals(AckDelay(2, 2, 1516, 1516, 1516), batcher.ackDelay())
            assertEquals(22L, batcher.queueStats().packets)
            assertEquals(0, batcher.outstandingBytes())
        }
    }

    @Test fun validGroupedAcksUseOneSlotPerSegmentAndRetainAllAdmissions() {
        Sender(true).use { sender ->
            val batcher = sender.batcher
            val large = relayTcpPacket(6000)
            val parts = segments(large)
            val independent = other(40)
            val run = List(8) { independent }.reduce(ByteArray::plus)
            repeat(2) { sender.whole(large, 1000) }
            batcher.enqueue(large, large.size)
            sender.expect(parts.first())
            val relay = BluetoothRelay(run.inputStream(), Transport.CLASSIC)
            val buf = ByteArray(run.size)
            batcher.enqueue(buf, Frames.read(DataInputStream(relay), buf), relay)
            assertEquals(-1, relay.read())
            sender.finish(91)
            sender.expect(run, 7 * BluetoothProtocol.RECORD_OVERHEAD)
            assertEquals(large.size - 1460 + run.size, batcher.outstandingBytes())
            sender.finish(20)
            for (part in parts.drop(1)) {
                sender.expect(part)
                sender.finish(10)
            }
            sender.awaitDrain()
            assertEquals(11L, batcher.queueStats().packets)
            assertEquals(AckDelay(8, 8, 111, 111, 111), batcher.ackDelay())
        }
    }

    @Test fun ordinaryBoundariesFenceSameFlowMixedCorruptAndOverlongRuns() {
        val data = relayTcpPacket(4136)
        val independent = other(40)
        val corrupt = independent.clone().apply { this[34] = 0 }
        val runs = listOf(listOf(ack), listOf(independent, ack), listOf(independent, corrupt),
            List(9) { independent })
        for (host in listOf(false, true)) for (run in runs) Sender(host).use { sender ->
            val batcher = sender.batcher
            batcher.enqueue(data, data.size)
            sender.expect(data)
            repeat(2) { batcher.enqueue(data, data.size) }
            run.forEach { batcher.enqueue(it, it.size) }
            repeat(2) {
                sender.finish(700)
                sender.expect(data)
            }
            sender.finish(700)
            for (group in run.chunked(if (host) 8 else 9)) {
                sender.expect(group.reduce(ByteArray::plus))
                sender.finish(1)
            }
            sender.awaitDrain()
            assertEquals(0L, batcher.ackDelay()?.prioritized)
            assertEquals(run.size.toLong(), batcher.ackDelay()?.count)
        }
    }

    @Test fun newAcksInStagingKeepAdmissionTimesAndAllowOnePerSegment() {
        Sender(true).use { sender ->
            val batcher = sender.batcher
            val large = relayTcpPacket(6000)
            val parts = segments(large)
            val prefix = relayTcpPacket(101)
            val tail = relayTcpPacket(99)
            val otherAck = other(40)
            repeat(2) { sender.whole(large, 1000) }
            batcher.enqueue(large, large.size)
            sender.expect(parts.first())
            listOf(prefix, otherAck, tail).forEach { batcher.enqueue(it, it.size) }
            sender.now.addAndGet(10)
            batcher.enqueue(otherAck, otherAck.size)
            sender.finish(10)
            sender.expect(otherAck)
            assertEquals(240, batcher.queueStats().queuedBytes)
            assertEquals(6000 - 1460 + 40, batcher.queueStats().inFlightBytes)
            assertFalse(batcher.isDrained())
            sender.finish(1)
            sender.expect(parts[1])
            assertEquals(AckDelay(1, 1, 21, 21, 21), batcher.ackDelay())
            sender.finish(20)
            sender.expect(otherAck)
            assertEquals(200, batcher.queueStats().queuedBytes)
            sender.finish(1)
            for (part in parts.drop(2)) {
                sender.expect(part)
                sender.finish(1)
            }
            sender.expect(prefix + tail)
            sender.finish(1)
            sender.awaitDrain()
            assertEquals(AckDelay(2, 2, 32, 32, 32), batcher.ackDelay())
            assertEquals(7L, batcher.queueStats().packets)
            assertEquals(0, batcher.outstandingBytes())
        }
    }

    @Test fun sameFlowFragmentsBrokenHeadersAndMixedAckGroupsStayInOrderAcrossBuffers() {
        val large = relayTcpPacket(6000)
        val parts = segments(large)
        val otherAck = other(40)
        val fragment = relayTcpPacket(100).apply { this[6] = 0x20 }
        val invalid = relayTcpPacket(41).apply { this[32] = 0x60 }
        val corruptAck = otherAck.clone().apply { this[35] = (this[35] + 1).toByte() }
        for (barrier in listOf(other(100), fragment, invalid, otherAck, corruptAck)) {
            Sender(true).use { sender ->
                val batcher = sender.batcher
                sender.whole(large, 1000)
                batcher.enqueue(large, large.size)
                sender.expect(large)
                batcher.enqueue(large, large.size)
                batcher.enqueue(barrier, barrier.size)
                sender.finish(1000)
                sender.expect(parts.first())
                // If the first buffer ends in an ACK the second continues
                // that run. Otherwise the active buffer fences the new ACK.
                val next = if (barrier === otherAck) ack else otherAck
                if (barrier !== corruptAck) batcher.enqueue(next, next.size)
                sender.finish(1)
                for (part in parts.drop(1)) {
                    sender.expect(part)
                    sender.finish(1)
                }
                sender.expect(barrier)
                sender.finish(1)
                if (barrier !== corruptAck) {
                    sender.expect(next)
                    sender.finish(1)
                }
                sender.awaitDrain()
                assertEquals(0L, batcher.ackDelay()?.prioritized)
            }
        }
    }

    @Test fun groupedRelayAcksCannotBeSeparatedAndFailureCannotRetryAPromotedAck() {
        val large = relayTcpPacket(6000)
        val parts = segments(large)
        val otherAck = other(40)
        Sender(true).use { sender ->
            repeat(2) { sender.whole(large, 1000) }
            val batcher = sender.batcher
            batcher.enqueue(large, large.size)
            sender.expect(parts.first())
            val relay = BluetoothRelay((otherAck + ack).inputStream(), Transport.CLASSIC)
            val buf = ByteArray(80)
            batcher.enqueue(buf, Frames.read(DataInputStream(relay), buf), relay)
            sender.finish(1)
            for (part in parts.drop(1)) {
                sender.expect(part)
                sender.finish(1)
            }
            sender.expect(otherAck + ack)
            sender.finish(1)
            sender.awaitDrain()
            assertEquals(0L, batcher.ackDelay()?.prioritized)
            val before = batcher.ackDelay()
            batcher.enqueue(large, large.size)
            sender.expect(parts.first())
            batcher.enqueue(otherAck, otherAck.size)
            sender.finish(1)
            sender.expect(otherAck)
            sender.failWrite()
            assertEquals(before, batcher.ackDelay())
            assertEquals(1L, batcher.splitPackets)
            assertEquals(0, batcher.outstandingBytes())
        }
    }

    @Test fun splitsOnlyAfterRepeatedSlowLargeDownloadsAndResumesWholePacketsOnRecovery() {
        Sender(true).use { sender ->
            val batcher = sender.batcher
            val large = relayTcpPacket(6_001)
            val prefix = relayTcpPacket(100)
            sender.whole(large, 1_000)
            batcher.enqueue(large, large.size)
            sender.expect(large)
            // Preload the second buffer. The original occupies a nonzero
            // offset, followed by an ACK that must wait for its whole tail.
            batcher.enqueue(prefix, prefix.size)
            batcher.enqueue(large, large.size)
            batcher.enqueue(ack, ack.size)
            sender.finish(1_000)
            sender.expect(prefix)
            sender.finish(0)
            var remaining = large.size
            for (part in segments(large)) {
                sender.expect(part)
                assertEquals(4L, batcher.queueStats().packets) // Two whole, prefix, one original.
                assertEquals(remaining + ack.size, batcher.queueStats().inFlightBytes)
                assertEquals(0L, batcher.splitPackets)
                assertNull(batcher.ackDelay())
                remaining -= part.size - 40
                sender.finish(1)
            }
            assertEquals(40, remaining)
            sender.expect(ack)
            assertEquals(5L, batcher.queueStats().packets)
            assertEquals(40, batcher.queueStats().inFlightBytes)
            assertEquals(1L, batcher.splitPackets)
            sender.finish(0)
            sender.awaitDrain()
            assertEquals(1L, batcher.ackDelay()?.count)

            sender.whole(large.clone().apply { this[40] = 0 }, 1) // Bad checksum.
            sender.whole(relayTcpPacket(6_001, flags = 0x11), 1)
            val udp = ByteBuffer.allocate(32_768).put(0, 0x45).putShort(2, 32_768.toShort())
                .put(9, 17).putShort(24, 32_748).array()
            repeat(2) { sender.whole(udp, 1) }
            assertEquals(8_192, batcher.queueStats().limit)
            repeat(2) { sender.whole(udp, 1) }
            assertEquals(65_535, batcher.queueStats().limit)
            sender.whole(large, 1)
            assertEquals(1L, batcher.splitPackets)
        }
    }

    @Test fun fastBudgetIsolatedPausesAndReceiverUploadsDoNotTriggerSplitting() {
        val data = relayTcpPacket(5_000)
        Sender(false).use { sender -> repeat(3) { sender.whole(data, 1_000) } }
        Sender(true).use { sender ->
            sender.whole(data, 1_000)
            sender.now.addAndGet(10_001)
            sender.whole(data, 1_000)
            sender.whole(data, 1)
        }
        Sender(true).use { sender ->
            repeat(2) { sender.whole(relayTcpPacket(40_000), 1_000) }
            assertEquals(20_000, sender.batcher.queueStats().limit)
            sender.whole(data, 1)
        }
    }

    @Test fun interruptedSegmentDoesNotRetryOrDeliverTheTail() {
        Sender(true).use { sender ->
            val large = relayTcpPacket(6_000)
            repeat(2) { sender.whole(large, 1_000) }
            sender.batcher.enqueue(large, large.size)
            val parts = segments(large)
            sender.expect(parts[0])
            sender.finish(1)
            sender.expect(parts[1])
            sender.batcher.enqueue(ack, ack.size)
            sender.failWrite()
            assertEquals(0L, sender.batcher.splitPackets)
            assertNull(sender.batcher.ackDelay())
            assertEquals(parts.first().size, sender.batcher.queueStats().lastWriteBytes)
            assertEquals(1L, sender.batcher.queueStats().lastWriteMs)
        }
    }

    @Test fun shrinkPreservesStagedDataBlocksNewAdmissionAndAcceptsOneLargeDatagram() {
        Sender(true).use { sender ->
            val batcher = sender.batcher
            assertTrue(batcher.isDrained())
            val slow = relayTcpPacket(5_000)
            val first = relayTcpPacket(6_000)
            val second = relayTcpPacket(6_200)
            val full = relayTcpPacket(8_192)
            val large = relayTcpPacket(16_384)
            batcher.enqueue(slow, slow.size)
            sender.expect(slow)
            batcher.enqueue(slow, slow.size)
            sender.finish(500)
            sender.expect(slow)
            batcher.enqueue(first, first.size)
            batcher.enqueue(second, second.size)
            assertEquals(12_200, batcher.queueStats().queuedBytes)
            sender.finish(500)
            sender.expect(first)
            batcher.queueStats().run {
                assertEquals(8_192, limit)
                assertEquals(0, queuedBytes)
                assertEquals(12_200, maxQueuedBytes)
                assertEquals(12_200, inFlightBytes)
            }
            batcher.enqueue(full, full.size)
            val waiting = FutureTask {
                sender.producer.set(Thread.currentThread())
                batcher.enqueue(ack, ack.size)
            }
            thread(isDaemon = true) { waiting.run() }
            assertTrue(sender.producerWaiting.await(3, SECONDS))
            assertEquals(12_200 + full.size + ack.size, batcher.outstandingBytes())
            sender.finish(400)
            sender.expect(second)
            assertFalse(waiting.isDone)
            assertEquals(400L, batcher.queueWaitMs())
            assertEquals(second.size + full.size + ack.size, batcher.outstandingBytes())
            batcher.queueStats().run {
                assertEquals(8_192, queuedBytes)
                assertEquals(6_200, inFlightBytes)
                assertEquals(0L, waits)
            }
            sender.finish(100)
            sender.expect(full)
            waiting.get(3, SECONDS)
            assertEquals(0L, batcher.queueWaitMs())
            assertEquals(full.size + ack.size, batcher.outstandingBytes())
            batcher.queueStats().run {
                assertEquals(40, queuedBytes)
                assertEquals(8_192, inFlightBytes)
                assertEquals(1L, waits)
                assertEquals(500L, maxMs)
            }
            sender.finish(50)
            sender.expect(ack)
            assertNull(batcher.ackDelay())
            batcher.enqueue(large, large.size)
            assertEquals(16_384, batcher.queueStats().queuedBytes)
            sender.finish(50)
            sender.expect(large)
            assertEquals(AckDelay(1, 0, 600, 600, 600), batcher.ackDelay())
            sender.finish(50)
            sender.awaitDrain()
            assertEquals(0, batcher.queueStats().inFlightBytes)
            assertEquals(0, batcher.outstandingBytes())
        }
    }

    @Test fun ackLatencyEndsAtEachCompletedRecordOnBothSides() {
        for (host in listOf(true, false)) Sender(host).use { sender ->
            val batcher = sender.batcher
            val idle = relayTcpPacket(100)
            val data = relayTcpPacket(3_900)
            batcher.enqueue(idle, idle.size)
            sender.expect(idle)
            batcher.enqueue(data, data.size)
            sender.now.set(10)
            if (host) {
                val relay = BluetoothRelay((ack + ack).inputStream(), Transport.CLASSIC)
                val buf = ByteArray(80)
                batcher.enqueue(buf, Frames.read(DataInputStream(relay), buf), relay)
                assertEquals(-1, relay.read())
            } else {
                batcher.enqueue(ack, ack.size)
                sender.now.set(20)
                batcher.enqueue(ack, ack.size)
            }
            sender.now.set(30)
            sender.finish(0)
            sender.expect(data + ack)
            assertEquals(3L, batcher.queueStats().packets)
            assertEquals(idle.size, batcher.queueStats().lastWriteBytes)
            assertNull(batcher.ackDelay())
            sender.finish(10)
            sender.expect(ack)
            assertEquals(data.size + ack.size, batcher.queueStats().lastWriteBytes)
            assertEquals(AckDelay(1, 0, 30, 30, 30), batcher.ackDelay())
            sender.finish(60)
            sender.awaitDrain()
            batcher.queueStats().run {
                assertEquals(4L, packets)
                assertEquals(30L, residenceP95Ms)
                assertEquals(30L, residenceP99Ms)
                assertEquals(40, lastWriteBytes)
                assertEquals(60L, lastWriteMs)
            }
            val oldest = if (host) 90L else 80L
            assertEquals(AckDelay(2, 0, oldest, oldest, oldest), batcher.ackDelay())
            batcher.close()
            assertFalse(batcher.isDrained())
        }
    }
}
