package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class CodedSenderTest {
    private val writes = LinkedBlockingQueue<Pair<ByteArray, Int>>()
    private val errors = LinkedBlockingQueue<Exception>()
    private val resume = Semaphore(0)
    private val now = AtomicLong(0)
    private val first = relayTcpPacket(100)

    private fun packet(size: Int, port: Short, flags: Int = 0x10) = sealRelayPacket(
        relayTcpPacket(size, flags).apply { ByteBuffer.wrap(this).putShort(20, port) }
    )

    private fun expect(bytes: ByteArray, savings: Int = 0) {
        val (packet, saved) = requireNotNull(writes.poll(3, SECONDS)) { "Missing write, errors: $errors" }
        assertArrayEquals(bytes, packet)
        assertEquals(savings, saved)
    }

    // Only the first record blocks. Queue all competing traffic before
    // releasing it, independent of thread scheduling or device speed.
    private fun blocked(
        host: Boolean, initial: ByteArray = first, firstWrite: ByteArray = initial, maxTx: Int? = null,
        action: CodedSender.() -> Unit
    ) {
        var writingFirst = true
        CodedSender(host, { buf, n, saved ->
            writes.add(buf.copyOf(n) to saved)
            if (writingFirst) {
                writingFirst = false
                check(resume.tryAcquire(5, SECONDS))
            }
            n
        }, { errors.add(it) }, now::get, maxTx).use { sender ->
            try {
                sender.enqueue(initial, initial.size)
                expect(firstWrite)
                sender.action()
            } finally {
                sender.close()
                resume.release()
            }
        }
        assertNull(errors.poll())
    }

    private fun CodedSender.awaitDrain() {
        val until = System.nanoTime() + SECONDS.toNanos(3)
        while (!isDrained() && System.nanoTime() < until) Thread.sleep(1)
        assertTrue("Sender did not drain: $errors", isDrained())
        assertEquals(0, outstandingBytes())
        assertNull(writes.poll())
    }

    // Warm up the adaptive cap and then stop every subsequent write until
    // the test releases it. All competing packets arrive at known boundaries.
    private fun slowLink(action: CodedSender.() -> Unit) {
        var warmup = 4
        CodedSender(true, { buf, n, saved ->
            if (warmup-- > 0) now.addAndGet(1000)
            else {
                writes.add(buf.copyOf(n) to saved)
                check(resume.tryAcquire(5, SECONDS))
            }
            n
        }, { errors.add(it) }, now::get).use { sender ->
            try {
                val warm = relayTcpPacket(1024)
                repeat(4) { sender.enqueue(warm, warm.size) }
                sender.awaitDrain()
                assertEquals(768, sender.tcpLimit)
                assertEquals(4096, sender.queueStats().limit)
                sender.action()
            } finally {
                sender.close()
                resume.release()
            }
        }
        assertNull(errors.poll())
    }

    private fun slowParts(packet: ByteArray) = buildList {
        var ms = 0L
        val splitter = CodedTcp { ms }
        val warm = relayTcpPacket(1024)
        repeat(4) { splitter.forward(warm, warm.size) { _, _ -> ms += 1000 } }
        splitter.forward(packet, packet.size) { part, n -> add(part.copyOf(n)) }
    }

    private fun udp(size: Int, id: Int = 1) = codedDnsPacket(true, id, size).apply {
        ByteBuffer.wrap(this).putShort(20, 443)
    }

    private fun partsOf(packet: ByteArray) = buildList {
        CodedTcp().forward(packet, packet.size) { part, n -> add(part.copyOf(n)) }
    }

    @Test fun aSplitDownloadYieldsOnlyOneLargeFirstSegmentUntilItsOwnTail() {
        val a = relayTcpPacket(16_384)
        val b = packet(4096, 444, 0x18)
        val c = packet(4096, 445, 0x18)
        val (parts, second, third) = listOf(a, b, c).map(::partsOf)
        blocked(true, a, parts.first()) {
            enqueue(b, b.size)
            enqueue(c, c.size)
            resume.release()
            // Only B can start during A. C cannot start before B takes
            // over the pinned slot, even if B's remaining tail is small.
            expect(second[0])
            parts.drop(1).forEach { expect(it) }
            expect(third[0])
            second.drop(1).forEach { expect(it) }
            third.drop(1).forEach { expect(it) }
            awaitDrain()
            assertEquals(3L, splitPackets)
            assertEquals(3L, queueStats().packets)
        }
    }

    @Test fun largeTurnPreservesFlowOrderAndRejectsInvalidOrOversizedCandidates() {
        val a = relayTcpPacket(4096)
        val parts = partsOf(a)
        val same = packet(1501, 443)
        val huge = packet(16_385, 445)
        val corrupt = packet(1501, 446).apply { this[40]++ }
        blocked(true, a, parts.first()) {
            listOf(same, huge, corrupt).forEach { enqueue(it, it.size) }
            resume.release()
            (parts.drop(1) + partsOf(same) + partsOf(huge) + listOf(corrupt)).forEach { expect(it) }
            awaitDrain()
        }
    }

    @Test fun alignedFirstSegmentEarnsATurnEvenIfItIsShorterThanTheCap() {
        val large = relayTcpPacket(16_384)
        val parts = mutableListOf<ByteArray>()
        CodedTcp(251).forward(large, large.size) { part, n -> parts.add(part.copyOf(n)) }
        assertEquals(1488, parts.first().size)
        blocked(true, large, parts.first(), maxTx = 251) {
            val reply = udp(100)
            enqueue(reply, reply.size)
            resume.release()
            expect(reply)
            parts.drop(1).forEach { expect(it) }
            awaitDrain()
        }
    }

    @Test fun udpMayUseOneMtuEvenAtTheMinimumTcpCapAndPaysItsWholeSize() = slowLink {
        val original = relayTcpPacket(4136)
        val parts = slowParts(original)
        val first = udp(1228)
        val second = udp(1228, 2)
        enqueue(original, original.size)
        expect(parts[0])
        listOf(first, second).forEach { enqueue(it, it.size) }
        // The second packet must wait for another whole quantum of lag.
        val order = listOf(first, parts[1], parts[2], second) + parts.drop(3)
        for (next in order) {
            resume.release()
            expect(next)
        }
        resume.release()
        awaitDrain()
        assertEquals(1L, splitPackets)
        assertEquals(7L, queueStats().packets)
    }

    @Test fun independentTcpCanPauseForControlsAndResumeAtTheFifoHead() = slowLink {
        val original = relayTcpPacket(4136)
        val other = packet(1500, 444, 0x18)
        val parts = slowParts(original)
        val turns = slowParts(other)
        enqueue(original, original.size)
        expect(parts[0])
        enqueue(other, other.size)
        resume.release()
        expect(turns[0])
        val originalLeft = original.size - (768 - 40)
        assertEquals(originalLeft + other.size, queueStats().inFlightBytes)
        assertEquals(0, queueStats().queuedBytes)
        assertEquals(originalLeft + other.size, outstandingBytes())
        assertFalse(isDrained())
        val ownAck = packet(40, 444)
        val independent = packet(40, 445)
        val synAck = packet(40, 446, 0x12)
        val query = codedDnsPacket(false)
        observeQuery(query, query.size)
        val dns = codedDnsPacket(true)
        val controls = listOf(ownAck, dns, synAck, independent)
        controls.forEach { enqueue(it, it.size) }
        resume.release()
        expect(parts[1])
        assertEquals(other.size - (768 - 40) + controls.sumOf { it.size }, queueStats().queuedBytes)
        assertEquals(originalLeft, queueStats().inFlightBytes)
        assertEquals(6L, queueStats().packets)
        val expected = listOf(independent, parts[2], dns, parts[3], synAck, parts[4],
            turns[1], parts[5], turns[2], ownAck)
        for (next in expected) {
            resume.release()
            expect(next)
        }
        resume.release()
        awaitDrain()
        assertEquals(2L, splitPackets)
        assertEquals(10L, queueStats().packets)
        assertEquals(2L, ackDelay()?.count)
        assertEquals(1L, ackDelay()?.prioritized)
    }

    @Test fun corruptTcpAndOversizedUdpRemainWholeAndFifo() = slowLink {
        val original = relayTcpPacket(4136)
        val parts = slowParts(original)
        val corrupt = packet(769, 444).apply { this[40] = 0 }
        val tooLarge = udp(1501)
        enqueue(original, original.size)
        expect(parts.first())
        enqueue(corrupt, corrupt.size)
        enqueue(tooLarge, tooLarge.size)
        for (next in parts.drop(1) + listOf(corrupt, tooLarge)) {
            resume.release()
            expect(next)
        }
        resume.release()
        awaitDrain()
        assertEquals(1L, splitPackets)
    }

    @Test fun completedPromotedSegmentFreesOnlyItsPayloadAndWakesTheBlockedProducer() = slowLink {
        val original = relayTcpPacket(4136)
        val other = packet(1500, 444)
        val filler = packet(2500, 443)
        val held = packet(600, 443)
        val parts = slowParts(original)
        val turns = slowParts(other)
        enqueue(original, original.size)
        expect(parts[0])
        enqueue(other, other.size)
        enqueue(filler, filler.size)
        resume.release()
        expect(turns[0])
        val producer = FutureTask { enqueue(held, held.size) }
        thread(isDaemon = true) { producer.run() }
        val until = System.nanoTime() + SECONDS.toNanos(3)
        while (queueWaitMs() == 0L && !producer.isDone && System.nanoTime() < until) {
            now.incrementAndGet()
            Thread.sleep(1)
        }
        assertTrue(queueWaitMs() > 0)
        val before = original.size - (768 - 40) + other.size + filler.size + held.size
        assertEquals(before, outstandingBytes())
        resume.release()
        expect(parts[1])
        producer.get(3, SECONDS)
        assertEquals(before - (768 - 40), outstandingBytes())
        assertEquals(3872, queueStats().queuedBytes)
        assertEquals(1L, queueStats().waits)
        val order = listOf(turns[1], parts[2], turns[2]) + parts.drop(3) + slowParts(filler) + listOf(held)
        for (next in order) {
            resume.release()
            expect(next)
        }
        resume.release()
        awaitDrain()
        assertEquals(3L, splitPackets)
        assertEquals(8L, queueStats().packets)
    }

    @Test fun queuedPredecessorBlocksOwnAckButNotAnotherFlowAndDataGetsATurn() = blocked(false) {
        val a = packet(100, 443)
        val b = packet(110, 444)
        val ackB = packet(40, 444)
        val ackC = packet(40, 445)
        val updateC = sealRelayPacket(ackC.clone().apply { this[35] = 10 })
        val tail = packet(90, 445)
        for (p in listOf(a, b, ackB, ackC, updateC, tail)) {
            val reusable = p.clone()
            enqueue(reusable, reusable.size)
            reusable.fill(0)
        }
        now.set(57)
        resume.release()
        // C can pass A, then B. B's ACK must stay behind its data.
        for (p in listOf(ackC, a, updateC, b, ackB, tail)) expect(p)
        assertEquals(AckDelay(3, 2, 57, 57, 57), ackDelay())
        assertEquals(0, pending())
    }

    @Test fun relayGroupsOnlySameFlowAcksAndCountsAllSuccessfulCopies() = blocked(true) {
        val data = packet(100, 443)
        val own = packet(40, 443)
        val other = packet(40, 444)
        val group = other + other + other + other
        val relay = BluetoothRelay((data + own + group + first).inputStream(), Transport.CODED)
        val input = DataInputStream(relay)
        val buf = ByteArray(65535)
        repeat(4) { enqueue(buf, Frames.read(input, buf), relay) }
        assertEquals(-1, input.read())
        now.set(80)
        resume.release()
        expect(group, 3 * BluetoothProtocol.RECORD_OVERHEAD)
        expect(data)
        expect(own)
        expect(first)
        assertEquals(AckDelay(5, 4, 80, 80, 80), ackDelay())
        val stats = queueStats()
        assertEquals(8L, stats.packets) // Include all four ACKs in the promoted group.
        assertEquals(80L, stats.residenceP95Ms)
        assertEquals(80L, stats.residenceP99Ms)
    }

    @Test fun pureAckBeatsOlderRepliesAndTheOriginalDownloadKeepsItsTurn() {
        val large = relayTcpPacket(16_384)
        val parts = mutableListOf<ByteArray>()
        CodedTcp().forward(large, large.size) { buf, n -> parts.add(buf.copyOf(n)) }
        blocked(true, large, parts.first()) {
            val query = codedDnsPacket(false)
            observeQuery(query, query.size)
            val dns = codedDnsPacket(true)
            val synAck = packet(40, 444, 0x12)
            val other = packet(40, 445)
            val same = packet(40, 443)
            for (p in listOf(dns, synAck, other, same)) enqueue(p, p.size)
            now.set(12)
            resume.release()
            expect(other)
            expect(parts[1])
            expect(dns)
            expect(parts[2])
            expect(synAck)
            parts.drop(3).forEach { expect(it) }
            expect(same)
            enqueue(first, first.size)
            expect(first)
            assertEquals(AckDelay(2, 1, 12, 12, 12), ackDelay())
            assertEquals(6L, queueStats().packets) // The original download counts once.
        }
    }

    @Test fun leastServedFlowGetsOneWholePacketBetweenSegmentsAfterPriorityTraffic() {
        val large = relayTcpPacket(16_384)
        val parts = mutableListOf<ByteArray>()
        CodedTcp().forward(large, large.size) { buf, n -> parts.add(buf.copyOf(n)) }
        blocked(true, large, parts.first()) {
            val tail = packet(87, 443)
            val b1 = packet(1500, 444)
            val b2 = packet(99, 444)
            val c1 = packet(101, 445)
            val c2 = packet(201, 445)
            val query = codedDnsPacket(false)
            observeQuery(query, query.size)
            val dns = codedDnsPacket(true)
            val synAck = packet(40, 446, 0x12)
            val ack = packet(40, 447)
            listOf(tail, b1, b2, c1, c2, dns, synAck, ack).forEach { enqueue(it, it.size) }
            resume.release()
            // B wins the FIFO tie. C has sent fewer bytes even after c1,
            // so c2 passes b2. Every other turn advances the pinned packet.
            listOf(ack, dns, synAck, b1, c1, c2, b2).forEachIndexed { index, packet ->
                expect(packet)
                expect(parts[index + 1])
            }
            parts.drop(8).forEach { expect(it) }
            expect(tail)
            assertEquals(9L, queueStats().packets)
            assertEquals(1L, splitPackets)
            assertEquals(0, pending())
        }
    }

    @Test fun uploadFairnessRespectsOversizedFlowHeadsAndFragmentBarriers() =
        blocked(false, relayTcpPacket(1500)) {
            val next = packet(120, 443)
            val large = packet(1501, 444)
            val behindLarge = packet(70, 444)
            val eligible = codedDnsPacket(false, size = 80).apply { ByteBuffer.wrap(this).putShort(22, 443) }
            val fragment = packet(101, 446).apply { this[6] = 0x20 }
            val other = packet(90, 447)
            listOf(next, large, behindLarge, eligible, fragment, other).forEach { enqueue(it, it.size) }
            resume.release()
            listOf(eligible, next, large, behindLarge, fragment, other).forEach { expect(it) }
        }

    @Test fun unknownHeaderBlocksFairData() = blocked(false, relayTcpPacket(1500)) {
        val broken = packet(41, 444).apply { this[32] = 0x60 }
        val small = packet(90, 445)
        listOf(first, broken, small).forEach { enqueue(it, it.size) }
        resume.release()
        listOf(first, broken, small).forEach { expect(it) }
    }

    @Test fun slowPromotedWriteShrinksSegmentLimitWithoutOverwritingPinnedPacket() {
        val large = relayTcpPacket(5400)
        val competing = packet(1500, 444)
        val medium = packet(1100, 445)
        val small = packet(100, 446)
        var count = 0
        CodedSender(true, { buf, n, saved ->
            writes.add(buf.copyOf(n) to saved)
            if (++count == 1) check(resume.tryAcquire(5, SECONDS))
            if (count <= 2) now.addAndGet(1000)
            n
        }, { errors.add(it) }, now::get).use { sender ->
            sender.enqueue(large, large.size)
            val head = requireNotNull(writes.poll(3, SECONDS)).first
            listOf(competing, medium, small).forEach { sender.enqueue(it, it.size) }
            resume.release()
            expect(competing)
            // Two slow writes bring the limit to 1024. Build the remaining
            // expected wire sequence from the original payload and headers.
            var referenceMs = 0L
            val reference = CodedTcp { referenceMs }
            reference.forward(competing, competing.size) { _, _ -> referenceMs += 1000 }
            val parts = mutableListOf<ByteArray>()
            reference.forward(large, large.size) { buf, n ->
                if (parts.isEmpty()) referenceMs += 1000
                parts.add(buf.copyOf(n))
            }
            assertArrayEquals(parts.first(), head)
            expect(parts[1])
            val turns = mutableListOf<ByteArray>()
            reference.forward(medium, medium.size) { buf, n -> turns.add(buf.copyOf(n)) }
            expect(turns[0])
            expect(parts[2])
            expect(small)
            expect(parts[3])
            expect(turns[1])
            parts.drop(4).forEach { expect(it) }
            assertEquals(1024, sender.tcpLimit)
        }
        assertNull(errors.poll())
    }

    @Test fun failureOfPromotedDataAbortsPinnedTail() {
        val large = relayTcpPacket(16_384)
        val small = packet(90, 445)
        CodedSender(true, { buf, n, saved ->
            writes.add(buf.copyOf(n) to saved)
            check(resume.tryAcquire(5, SECONDS))
            if (n == small.size) throw IOException("failed promoted packet")
            n
        }, { errors.add(it) }, now::get).use { sender ->
            sender.enqueue(large, large.size)
            assertEquals(1500, writes.poll(3, SECONDS)?.first?.size)
            sender.enqueue(small, small.size)
            resume.release()
            expect(small)
            val remaining = large.size - (1500 - 40) + small.size
            assertEquals(remaining, sender.outstandingBytes())
            assertEquals(remaining, sender.queueStats().inFlightBytes)
            assertFalse(sender.isDrained())
            resume.release()
            assertEquals("failed promoted packet", errors.poll(3, SECONDS)?.message)
            assertEquals(0, sender.outstandingBytes())
            assertFalse(sender.isDrained())
            assertNull(writes.poll())
        }
    }

    @Test fun promotedRepliesSpendTheirWholeRecordAndOnlyOrdinaryDataRestoresCredit() = blocked(true) {
        val query = codedDnsPacket(false)
        observeQuery(query, query.size)
        val dns = codedDnsPacket(true, size = 238) // Uses all 256 bytes of SYN-ACK credit.
        val synAck = packet(40, 444, 0x12)
        repeat(7) { enqueue(first, first.size) }
        enqueue(dns, dns.size)
        enqueue(synAck, synAck.size)
        resume.release()
        expect(dns)
        // Each 100-byte data packet gives floor(118 / 8) = 14 bytes.
        // Four packets provide 56, just short of the 58 needed by SYN-ACK.
        repeat(5) { expect(first) }
        expect(synAck)
        repeat(2) { expect(first) }
        assertNull(ackDelay())
    }

    @Test fun fullSizeClassicDnsReplySpendsAllCreditBeforeAnotherPromotion() = blocked(true) {
        val full = codedDnsPacket(true, id = 1, size = 540)
        val small = codedDnsPacket(true, id = 2)
        repeat(9) { enqueue(first, first.size) }
        for ((id, answer) in listOf(1 to full, 2 to small)) {
            val query = codedDnsPacket(false, id)
            observeQuery(query, query.size)
            enqueue(answer, answer.size)
        }
        resume.release()
        expect(full)
        // At 14 bytes per ordinary write it takes seven writes for 69 + 18.
        repeat(7) { expect(first) }
        expect(small)
        repeat(2) { expect(first) }
    }

    @Test fun oneMaximumEdnsPromotionMustEarnTheEntireNextRecordFromData() = blocked(true) {
        val data = relayTcpPacket(1100)
        repeat(12) { enqueue(data, data.size) }
        val replies = (1..2).map { id ->
            val query = codedEdnsPacket(false, id)
            observeQuery(query, query.size)
            codedEdnsPacket(true, id, size = 1260).also { enqueue(it, it.size) }
        }
        resume.release()
        expect(replies.first())
        // Nine DATA writes earn 9 * 139 = 1251, short of the full 1278.
        repeat(10) { expect(data) }
        expect(replies.last())
        repeat(2) { expect(data) }
        awaitDrain()
        assertEquals(2L, largeDns)
    }

    @Test fun fifoDnsReplyDoesNotRestoreSynAckPromotionCredit() = blocked(true) {
        val syn = packet(40, 444, 0x12)
        val replies = listOf(1, 2).map { id ->
            val query = codedDnsPacket(false, id)
            observeQuery(query, query.size)
            codedDnsPacket(true, id, size = 540)
        }
        listOf(first, replies[0], replies[1], first, syn).forEach { enqueue(it, it.size) }
        resume.release()
        // The first reply uses all 558 bytes. Only the two 100-byte DATA
        // records earn credit, too little to promote the 58-byte SYN-ACK.
        listOf(replies[0], first, replies[1], first, syn).forEach { expect(it) }
    }

    @Test fun unmatchedLargeAndRepeatedResponsesAreOrdinaryData() = blocked(true) {
        val query = codedDnsPacket(false)
        observeQuery(query, query.size)
        val packets = listOf(first, codedDnsPacket(true, size = 541), first, codedDnsPacket(true, id = 5),
            first, codedDnsPacket(true), packet(41, 444, 0x12), packet(40, 445, 0x02))
        packets.forEach { enqueue(it, it.size) }
        resume.release()
        packets.forEach { expect(it) }
    }

    @Test fun earlierUdpOfSameFlowAndMalformedFramesBlockReplies() = blocked(true) {
        val query = codedDnsPacket(false)
        observeQuery(query, query.size)
        val barrier = codedDnsPacket(true, id = 6).apply { this[25] = 0 }
        val packets = listOf(first, codedDnsPacket(true, id = 5), codedDnsPacket(true),
            barrier, packet(40, 444, 0x12))
        packets.forEach { enqueue(it, it.size) }
        resume.release()
        packets.forEach { expect(it) }
    }

    @Test fun receiverNeverPromotesReplies() = blocked(false) {
        val query = codedDnsPacket(false)
        observeQuery(query, query.size)
        val packets = listOf(first, codedDnsPacket(true), packet(40, 444, 0x12))
        packets.forEach { enqueue(it, it.size) }
        resume.release()
        packets.forEach { expect(it) }
    }

    @Test fun configuredQueryOnReceiverPassesUploadsButYieldsToAck() = blocked(false) {
        val query = codedDnsPacket(false)
        val ack = packet(40, 444)
        repeat(2) { enqueue(first, first.size) }
        enqueue(query, query.size, dnsQuery = true)
        enqueue(ack, ack.size)
        resume.release()
        for (p in listOf(ack, first, query, first)) expect(p)
        assertEquals(1L, ackDelay()?.prioritized)
    }

    @Test fun freshSynPassesUploadsButNeverAnEarlierDnsOrPureAck() = blocked(false) {
        val query = codedDnsPacket(false)
        val ack = packet(40, 446)
        val syn = codedSynPacket()
        enqueue(query, query.size, dnsQuery = true)
        enqueue(first, first.size)
        enqueue(syn, syn.size)
        enqueue(ack, ack.size)
        now.set(250)
        resume.release()
        listOf(ack, query, syn, first).forEach { expect(it) }
        awaitDrain()
        assertEquals(AckDelay(1, 1, 250, 250, 250), handshakeDelay())
        assertEquals(1L, ackDelay()?.count)
    }

    @Test fun synRetransmissionsAreForwardedFifoWithoutNewPriorityUntilExpiry() = blocked(false) {
        val syn = codedSynPacket()
        val retry = sealRelayPacket(syn.clone().apply { this[4]++ })
        repeat(2) { enqueue(first, first.size) }
        enqueue(syn, syn.size)
        enqueue(retry, retry.size)
        resume.release()
        listOf(syn, first, first, retry).forEach { expect(it) }
        awaitDrain()
        now.set(29999)
        enqueue(retry, retry.size)
        expect(retry)
        awaitDrain()
        assertEquals(1L, handshakeDelay()?.count)
        now.set(30000)
        enqueue(syn, syn.size)
        expect(syn)
        awaitDrain()
        assertEquals(2L, handshakeDelay()?.count)
    }

    @Test fun openingBurstSpendsTheFullEncryptedSizeAndAllUploadsAdvance() = blocked(false) {
        val starts = (444..447).map { codedSynPacket(it.toShort()) }
        repeat(6) { enqueue(first, first.size) }
        starts.forEach { enqueue(it, it.size) }
        resume.release()
        // Three 78-byte records leave 22. Four DATA writes earn 56 more.
        starts.take(3).forEach { expect(it); expect(first) }
        expect(first)
        expect(starts.last())
        repeat(2) { expect(first) }
        awaitDrain()
        assertEquals(4L, handshakeDelay()?.prioritized)
    }

    @Test fun openingCannotPassItsFlowOrAnUnverifiedOpeningHeader() = blocked(false) {
        val syn = codedSynPacket(443)
        val corrupt = codedSynPacket(444).apply { this[36]++ }
        val valid = codedSynPacket(445)
        val order = listOf(first, syn, corrupt, valid)
        order.forEach { enqueue(it, it.size) }
        resume.release()
        order.forEach { expect(it) }
        awaitDrain()
        assertEquals(2L, handshakeDelay()?.count)
        assertEquals(0L, handshakeDelay()?.prioritized)
    }

    @Test fun queuedDnsPressureBudgetExpiresAndAdmissionUsesTheExactWriteCopy() {
        val admitted = AtomicReference<ByteArray>()
        val query = codedDnsPacket(false)
        CodedSender(false, { b, n, _ ->
            if (b[9].toInt() == 6) {
                writes.add(b to 0)
                check(resume.tryAcquire(5, SECONDS))
            } else assertSame(admitted.get(), b)
            n
        }, { errors.add(it) }, now::get).use { sender ->
            sender.enqueue(first, first.size)
            expect(first)
            sender.enqueue(query, query.size, dnsQuery = true, onAdmitted = admitted::set)
            assertNotSame(query, admitted.get())
            assertArrayEquals(query, admitted.get())
            now.set(1500)
            assertEquals(4096, sender.queueStats().limit)
            now.set(3500)
            assertEquals(32768, sender.queueStats().limit)
            resume.release()
            sender.awaitDrain()
            sender.close()
            sender.enqueue(query, query.size, dnsQuery = true) { fail("No admission after close") }
        }
        assertNull(errors.poll())
    }

    @Test fun agedSmallQueryFollowsAckAtMostOnceDuringCooldown() = blocked(false) {
        val acks = (1..2).map { packet(40, (443 + it).toShort()) }
        val queries = (1..2).map { codedEdnsPacket(false, it, size = 128) }
        repeat(3) { enqueue(first, first.size) }
        queries.forEach { enqueue(it, it.size, dnsQuery = true) }
        acks.forEach { enqueue(it, it.size) }
        now.set(1500)
        resume.release()
        listOf(acks[0], queries[0], first, acks[1], first, queries[1], first).forEach { expect(it) }
        awaitDrain()
        assertEquals(1L, bonusDns)
        assertEquals(2L, ackDelay()?.prioritized)
    }

    private fun noBonus(age: Long, size: Int, before: ByteArray? = null) = blocked(false) {
        val ack = packet(40, 446)
        val query = codedEdnsPacket(false, size = size)
        enqueue(first, first.size)
        enqueue(ack, ack.size)
        if (before != null) enqueue(before, before.size)
        enqueue(query, query.size, dnsQuery = true)
        now.set(age)
        resume.release()
        listOfNotNull(ack, first, before, query).forEach { expect(it) }
        awaitDrain()
        assertEquals(0L, bonusDns)
    }

    @Test fun bonusWaitsForTheAgeThreshold() = noBonus(1499, 128)
    @Test fun bonusHonorsTheShortQueryCap() = noBonus(1500, 129)
    @Test fun bonusCannotCrossEarlierSameFlow() = noBonus(1500, 128, codedDnsPacket(false, id = 2))
    @Test fun bonusCannotCrossAFragment() = noBonus(1500, 128, first.clone().apply { this[6] = 0x20 })

    @Test fun dnsBurstsAffectBothDirectionsAndOnlyRecognizedQueriesCount() {
        for (host in listOf(false, true)) {
            CodedSender(host, { _, n, _ -> n }, { errors.add(it) }, now::get).use { sender ->
                fun query(id: Int, valid: Boolean) {
                    val q = codedDnsPacket(false, id)
                    if (host) {
                        if (!valid) q[23] = 52
                        sender.observeQuery(q, q.size)
                    } else sender.enqueue(q, q.size, dnsQuery = valid)
                }
                query(1, true)
                query(2, false)
                query(3, true)
                assertEquals(32768, sender.queueStats().limit)
                query(4, true)
                assertEquals(8192, sender.queueStats().limit)
                // Isolate burst expiry from a query still waiting for a
                // write, which would activate the separate age threshold.
                sender.awaitDrain()
                now.addAndGet(2000)
                assertEquals(32768, sender.queueStats().limit)
            }
        }
        assertNull(errors.poll())
    }

    @Test fun queryNeedsConfiguredResolverAndCannotPassSameFlow() = blocked(false) {
        val other = codedDnsPacket(false, id = 1)
        val matching = codedDnsPacket(false, id = 2)
        val reply = codedDnsPacket(true)
        enqueue(first, first.size)
        enqueue(other, other.size)
        enqueue(matching, matching.size, dnsQuery = true)
        enqueue(reply, reply.size, dnsQuery = true)
        resume.release()
        for (p in listOf(first, other, matching, reply)) expect(p)
    }

    @Test fun fullPacketQueueAcceptsOneAckThenOneQuery() = blocked(false) {
        val ack = packet(40, 444)
        val query = codedDnsPacket(false)
        repeat(32) { enqueue(first, first.size) }
        val admitted = CountDownLatch(1)
        val done = CountDownLatch(1)
        val producer = thread {
            enqueue(ack, ack.size)
            enqueue(query, query.size, dnsQuery = true)
            admitted.countDown()
            enqueue(query, query.size, dnsQuery = true)
            done.countDown()
        }
        assertTrue(admitted.await(3, SECONDS))
        assertEquals(34, pending())
        assertFalse(done.await(50, MILLISECONDS))
        resume.release()
        for (p in listOf(ack, first, query, first)) expect(p)
        assertTrue(done.await(3, SECONDS))
        producer.join(3000)
    }

    @Test fun fullByteQueueAcceptsOneResponseThenOneAck() = blocked(true) {
        val ack = packet(40, 444)
        val query = codedDnsPacket(false)
        val reply = codedDnsPacket(true, size = 540)
        val large = relayTcpPacket(16_384)
        val parts = mutableListOf<ByteArray>()
        CodedTcp().forward(large, large.size) { buf, n -> parts.add(buf.copyOf(n)) }
        repeat(2) { enqueue(large, large.size) }
        observeQuery(query, query.size)
        val admitted = CountDownLatch(1)
        val producer = thread {
            enqueue(reply, reply.size)
            enqueue(ack, ack.size)
            admitted.countDown()
        }
        assertTrue(admitted.await(3, SECONDS))
        assertEquals(4, pending())
        resume.release()
        for (p in listOf(ack, parts[0], reply, parts[1])) expect(p)
        producer.join(3000)
    }

    @Test fun fullByteQueueStillAcceptsOneAckBetweenSegments() {
        val large = relayTcpPacket(16384)
        val parts = mutableListOf<ByteArray>()
        CodedTcp().forward(large, large.size) { buf, n -> parts.add(buf.copyOf(n)) }
        blocked(true, large, parts.first()) {
            repeat(2) { enqueue(large, large.size) }
            val ack = packet(40, 444)
            val ready = CountDownLatch(1)
            val done = CountDownLatch(1)
            val producer = thread {
                enqueue(ack, ack.size)
                ready.countDown()
                enqueue(large, large.size)
                done.countDown()
            }
            assertTrue(ready.await(3, SECONDS))
            assertEquals(3, pending())
            assertFalse(done.await(50, MILLISECONDS))
            resume.release()
            expect(ack)
            expect(parts[1])
            assertTrue(done.await(3, SECONDS))
            producer.join(3000)
            assertEquals(1L, ackDelay()?.prioritized)
        }
    }

    // Feed a full-size reusable relay buffer to the producer. The writer is
    // still on its first write, so no slot can open until the test permits it.
    private fun CodedSender.behindFullQueue(held: ByteArray, tail: ByteArray, unblock: () -> Unit): ByteArray {
        val relay = BluetoothRelay((held + tail).inputStream(), Transport.CODED)
        val input = DataInputStream(relay)
        val buf = ByteArray(65535)
        val n = Frames.read(input, buf)
        val producer = FutureTask { enqueue(buf, n, relay) }
        thread(isDaemon = true) { producer.run() }
        val until = System.nanoTime() + SECONDS.toNanos(3)
        while (!producer.isDone && queueWaitMs() == 0L && System.nanoTime() < until) {
            now.incrementAndGet()
            Thread.sleep(1)
        }
        val waiting = queueWaitMs()
        assertTrue(waiting > 0)
        assertFalse(isDrained())
        now.addAndGet(17)
        assertEquals(waiting + 17, queueWaitMs())
        unblock()
        producer.get(3, SECONDS)
        assertEquals(0L, queueWaitMs())
        return input.readBytes()
    }

    @Test fun aFullQueueReservesSeparateAckDnsAndValidatedSynAckSlots() = blocked(true) {
        val query = codedDnsPacket(false)
        val reply = codedDnsPacket(true)
        val ack = packet(40, 445)
        val open = packet(40, 446, 0x12)
        observeQuery(query, query.size)
        repeat(32) { enqueue(first, first.size) }
        val ready = FutureTask { listOf(reply, open, ack).forEach { enqueue(it, it.size) } }
        thread(isDaemon = true) { ready.run() }
        ready.get(3, SECONDS)
        assertEquals(35, pending())
        assertEquals(3200 + reply.size + open.size + ack.size, queueStats().queuedBytes)
        now.set(200)
        resume.release()
        listOf(ack, first, reply, first, open).forEach { expect(it) }
        repeat(30) { expect(first) }
        awaitDrain()
        assertEquals(AckDelay(1, 1, 200, 200, 200), handshakeDelay())
    }

    @Test fun fullQueueExtractsOneSynAckThroughTwoDataPacketsWithoutLosingTheRest() = blocked(true) {
        repeat(32) { enqueue(first, first.size) }
        val open = packet(40, 446, 0x12)
        val prefix = packet(100, 445) + packet(1400, 447)
        val left = behindFullQueue(first, prefix + open + open) {
            assertEquals(33, pending())
            assertEquals(3240, queueStats().queuedBytes)
            assertEquals(0L, queueStats().bufferedAcks)
            assertEquals(0L, bufferedDns)
            resume.release()
        }
        assertArrayEquals(prefix + open, left)
        expect(open)
        repeat(33) { expect(first) }
        awaitDrain()
        assertEquals(1L, handshakeDelay()?.prioritized)
        assertTrue(requireNotNull(handshakeDelay()).maxMs >= 17)
    }

    @Test fun bufferedSynAckCannotPassActiveFlow() = barrier(packet(40, 443, 0x12))
    @Test fun bufferedSynAckCannotPassQueuedFlow() = barrier(packet(40, 444, 0x12))
    @Test fun bufferedSynAckCannotPassBlockedFlow() = barrier(packet(40, 445, 0x12))
    @Test fun brokenBufferedSynAckIsLeftForNormalForwarding() = barrier(packet(40, 446, 0x12).apply { this[36]++ })

    @Test fun fullByteQueueFindsOnlyOneBufferedAckBehindHeldPacketBetweenSegments() {
        val large = relayTcpPacket(16_384)
        val parts = mutableListOf<ByteArray>()
        CodedTcp().forward(large, large.size) { buf, n -> parts.add(buf.copyOf(n)) }
        blocked(true, large, parts.first()) {
            repeat(2) { enqueue(large, large.size) }
            // Keep this held packet on the bulk flow. Its admission may
            // race the second download, but it must never overtake its tail.
            val held = packet(100, 443)
            val ack = packet(40, 445)
            val update = sealRelayPacket(ack.clone().apply { this[35] = 5 })
            val left = behindFullQueue(held, ack + update) {
                assertEquals(3, pending())
                assertEquals(QueueStats(32768, 32808, 32808, 16384, packets = 1, bufferedAcks = 1), queueStats())
                assertEquals(32808 + 16384 + held.size, outstandingBytes())
                resume.release()
            }
            // Removing the first ACK wakes the producer while still full.
            // The second buffered ACK must remain for the next normal read.
            assertArrayEquals(update, left)
            expect(ack)
            parts.drop(1).forEach { expect(it) }
            repeat(2) { parts.forEach { expect(it) } }
            expect(held)
            assertEquals(1L, ackDelay()?.prioritized)
            assertEquals(1L, queueStats().waits)
            assertTrue(queueStats().maxMs >= 17)
        }
    }

    @Test fun fullSizedBlockedRelayPacketNoLongerHidesTheFollowingAck() {
        val large = relayTcpPacket(16_384)
        val parts = mutableListOf<ByteArray>()
        CodedTcp().forward(large, large.size) { buf, n -> parts.add(buf.copyOf(n)) }
        blocked(true, large, parts.first()) {
            repeat(2) { enqueue(large, large.size) }
            val ack = packet(40, 444)
            val left = behindFullQueue(large, ack) {
                assertEquals(3, pending())
                resume.release()
            }
            assertTrue(left.isEmpty())
            expect(ack)
            parts.drop(1).forEach { expect(it) }
            repeat(3) { parts.forEach { expect(it) } }
            assertEquals(1L, ackDelay()?.prioritized)
        }
    }

    @Test fun fullQueueFindsOneIndependentAckThroughTwoBufferedDataPackets() {
        val large = relayTcpPacket(16_384)
        val parts = mutableListOf<ByteArray>()
        CodedTcp().forward(large, large.size) { buf, n -> parts.add(buf.copyOf(n)) }
        blocked(true, large, parts.first()) {
            repeat(2) { enqueue(large, large.size) }
            val prefix = packet(100, 443) + packet(100, 444)
            val ack = packet(40, 445)
            val update = sealRelayPacket(ack.clone().apply { this[35] = 42 })
            val left = behindFullQueue(large, prefix + ack + update) {
                assertEquals(1L, queueStats().bufferedAcks)
                assertEquals(3, pending())
                resume.release()
            }
            assertArrayEquals(prefix + update, left)
            expect(ack)
            parts.drop(1).forEach { expect(it) }
            repeat(3) { parts.forEach { expect(it) } }
            awaitDrain()
            assertEquals(1L, queueStats().bufferedAcks)
            assertEquals(1L, queueStats().waits)
        }
    }

    @Test fun bufferedEdnsMayUseOneDnsSlotBesideAnAckAndPreservesTheUnreadBytes() {
        val large = relayTcpPacket(16_384)
        val parts = mutableListOf<ByteArray>()
        CodedTcp().forward(large, large.size) { buf, n -> parts.add(buf.copyOf(n)) }
        blocked(true, large, parts.first()) {
            repeat(2) { enqueue(large, large.size) }
            val ack = packet(40, 444)
            enqueue(ack, ack.size)
            val q = codedEdnsPacket(false)
            observeQuery(q, q.size)
            val reply = codedEdnsPacket(true, size = 1260)
            val prefix = packet(100, 445) + packet(1400, 446)
            val left = behindFullQueue(large, prefix + reply + reply) {
                assertEquals(4, pending())
                assertEquals(32768 + ack.size + reply.size, queueStats().queuedBytes)
                assertEquals(4 * large.size + ack.size + reply.size, outstandingBytes())
                assertEquals(1L, bufferedDns)
                assertEquals(1L, largeDns)
                resume.release()
            }
            assertArrayEquals(prefix + reply, left)
            expect(ack)
            expect(parts[1])
            expect(reply)
            parts.drop(2).forEach { expect(it) }
            repeat(3) { parts.forEach { expect(it) } }
            awaitDrain()
            enqueue(reply, reply.size)
            expect(reply)
            awaitDrain()
            assertEquals(1L, largeDns)
            assertEquals(0L, queueStats().bufferedAcks)
        }
    }

    private fun dnsBarrier(active: ByteArray = first, queued: ByteArray = first, held: ByteArray = first,
                           match: Boolean = true, reserve: Boolean = false) = blocked(true, active) {
        val reply = codedDnsPacket(true)
        repeat(32) { enqueue(queued, queued.size) }
        if (reserve) {
            val q = codedDnsPacket(false, 2).apply { this[21] = 1 }
            observeQuery(q, q.size)
            val r = codedDnsPacket(true, 2).apply { this[23] = 1 }
            enqueue(r, r.size)
        }
        if (match) {
            val q = codedDnsPacket(false)
            observeQuery(q, q.size)
        }
        val left = behindFullQueue(held, reply) {
            assertEquals(0L, bufferedDns)
            assertEquals(if (reserve) 33 else 32, pending())
            close()
        }
        assertArrayEquals(reply, left)
        assertEquals(0, outstandingBytes())
        assertFalse(isDrained())
    }

    @Test fun bufferedDnsCannotPassActiveFlow() = dnsBarrier(active = codedDnsPacket(true, 9))
    @Test fun bufferedDnsCannotPassQueuedFlow() = dnsBarrier(queued = codedDnsPacket(true, 9))
    @Test fun bufferedDnsCannotPassHeldFlow() = dnsBarrier(held = codedDnsPacket(true, 9))
    @Test fun bufferedDnsCannotPassAnUnknownHeader() = dnsBarrier(queued = first.clone().apply { this[0] = 0x46 })
    @Test fun bufferedDnsCannotUseOccupiedSlot() = dnsBarrier(reserve = true)
    @Test fun bufferedDnsNeedsAMatchingQuery() = dnsBarrier(match = false)

    private fun barrier(
        ack: ByteArray, queued: ByteArray = packet(100, 444), held: ByteArray = packet(100, 445),
        reserve: Boolean = false
    ) = blocked(true) {
        repeat(32) { enqueue(queued, queued.size) }
        if (reserve) enqueue(packet(40, 447), 40)
        val left = behindFullQueue(held, ack) {
            assertEquals(if (reserve) 33 else 32, pending())
            close()
        }
        assertArrayEquals(ack, left)
        assertFalse(isDrained())
        assertEquals(0L, queueStats().waits)
        assertNull(writes.poll())
    }

    @Test fun lookAheadCannotPassActiveFlow() = barrier(packet(40, 443))
    @Test fun lookAheadCannotPassQueuedFlow() = barrier(packet(40, 444))
    @Test fun lookAheadCannotPassHeldFlow() = barrier(packet(40, 445))
    @Test fun lookAheadCannotUseOccupiedAckSlot() = barrier(packet(40, 446), reserve = true)
    @Test fun lookAheadStopsAtQueuedFragment() =
        barrier(packet(40, 446), queued = first.clone().apply { this[6] = 0x20 })
    @Test fun heldHeaderLengthIsBoundedByPacketAndNotReusableBufferSize() =
        barrier(packet(40, 446), held = packet(40, 445, 0x18).apply { this[32] = 0x60 })

    @Test fun handoverCannotTreatAnInFlightAckAsDrained() = blocked(true, packet(40, 443)) {
        assertEquals(0, pending())
        assertEquals(40, queueStats().inFlightBytes)
        assertFalse(isDrained())
        resume.release()
        val until = System.nanoTime() + SECONDS.toNanos(3)
        while (!isDrained() && System.nanoTime() < until) Thread.sleep(1)
        assertTrue(isDrained())
        assertEquals(0, queueStats().inFlightBytes)
        assertEquals(1L, ackDelay()?.count)
    }

    @Test fun residenceExcludesAdmissionWaitAndFailurePreservesPreviousSuccessfulWrite() {
        val full = relayTcpPacket(32_768)
        val held = packet(99, 445)
        CodedSender(false, { buf, n, saved ->
            if (n == held.size) {
                now.addAndGet(10_000)
                throw IOException("failed last write")
            }
            writes.add(buf.copyOf(n) to saved)
            check(resume.tryAcquire(5, SECONDS))
            n
        }, { errors.add(it) }, now::get).use { sender ->
            sender.enqueue(first, first.size)
            expect(first)
            sender.enqueue(full, full.size)
            sender.behindFullQueue(held, byteArrayOf()) { resume.release() }
            expect(full)
            val before = sender.queueStats()
            assertTrue(before.maxMs >= 17)
            assertEquals(first.size, before.lastWriteBytes)
            assertEquals(now.get(), before.lastWriteMs)
            // Only time after admission belongs to the held packet. Make
            // this residence longer than both earlier samples.
            val residence = now.get() + 100
            now.addAndGet(residence)
            resume.release()
            assertEquals("failed last write", errors.poll(3, SECONDS)?.message)
            val stats = sender.queueStats()
            assertEquals(3L, stats.packets)
            assertEquals(residence, stats.residenceP95Ms)
            assertEquals(residence, stats.residenceP99Ms)
            assertEquals(full.size, stats.lastWriteBytes)
            assertEquals(residence, stats.lastWriteMs)
        }
    }

    @Test fun residenceAndProducerWaitUseIndependentRollingWindows() {
        val metrics = QueueMetrics(now::get)
        metrics.beginWait()
        now.addAndGet(75)
        metrics.endWait()
        metrics.dispatch(0, 999, packets = 4)
        for (delay in 1L..256L) metrics.dispatch(100, 100 + delay)
        val sample = metrics.sample(8192, 0, 0)
        assertEquals(1L, sample.waits)
        assertEquals(75L, sample.p95Ms)
        assertEquals(260L, sample.packets)
        assertEquals(244L, sample.residenceP95Ms)
        assertEquals(254L, sample.residenceP99Ms)
        assertEquals(0, sample.lastWriteBytes)
    }

    @Test fun growingBudgetAdmitsWaitingProducerBeforeNextDequeue() {
        val slow = relayTcpPacket(1400)
        val large = relayTcpPacket(16_384)
        val queued = relayTcpPacket(3500)
        val held = relayTcpPacket(1500)
        val firstSegment = CountDownLatch(1)
        val ninthSegment = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val producer = AtomicReference<Thread>()
        var segment = -2
        CodedSender(true, { _, n, _ ->
            when (++segment) {
                1 -> firstSegment.countDown()
                9 -> ninthSegment.countDown()
            }
            if (segment == 1 || segment == 9) check(resume.tryAcquire(5, SECONDS))
            now.addAndGet(if (segment <= 0) 750L else 250L)
            n
        }, { errors.add(it) }, {
            if (Thread.currentThread() === producer.get()) waiting.countDown()
            now.get()
        }).use { sender ->
            try {
                repeat(2) { sender.enqueue(slow, slow.size) }
                sender.enqueue(large, large.size)
                assertTrue(firstSegment.await(3, SECONDS))
                assertEquals(4096, sender.queueStats().limit)
                sender.enqueue(queued, queued.size)
                val admission = FutureTask {
                    producer.set(Thread.currentThread())
                    sender.enqueue(held, held.size)
                }
                thread(isDaemon = true) { admission.run() }
                // The producer samples the clock under the queue lock at
                // beginWait. Taking the same lock observes it parked.
                assertTrue(waiting.await(3, SECONDS))
                assertEquals(large.size + queued.size + held.size, sender.outstandingBytes())
                assertFalse(admission.isDone)
                resume.release()
                assertTrue(ninthSegment.await(3, SECONDS))
                // Two 1 s recovery windows doubled the budget while the
                // same packet is still pinned. No dequeue can wake us here.
                admission.get(3, SECONDS)
                sender.queueStats().run {
                    assertEquals(8192, limit)
                    assertEquals(5000, queuedBytes)
                    assertEquals(large.size - 8 * 1460, inFlightBytes)
                    assertEquals(1L, waits)
                    assertEquals(2000L, maxMs)
                }
                assertEquals(0L, sender.queueWaitMs())
                assertEquals(large.size - 8 * 1460 + 5000, sender.outstandingBytes())
            } finally {
                resume.release(2)
            }
        }
        assertNull(errors.poll())
    }

    @Test fun steadySmallDataAdjustsTheQueueOnBothSidesOfTheOldSizeCutoff() {
        for (size in listOf(700, 749, 750)) for (mixed in listOf(false, true)) {
            val data = relayTcpPacket(size)
            val ack = packet(40, 443)
            CodedSender(true, { _, n, _ ->
                now.addAndGet(if (n == 40) 40 else 500)
                n
            }, { errors.add(it) }, now::get).use { sender ->
                repeat(32) {
                    sender.enqueue(data, data.size)
                    if (mixed) sender.enqueue(ack, ack.size)
                }
                sender.awaitDrain()
                assertEquals(if (mixed) 64L else 32L, sender.queueStats().packets)
                assertEquals(4096, sender.queueStats().limit)
            }
        }
        assertNull(errors.poll())
    }

    @Test fun slowWritesLimitAdmissionButStillAllowOneWholeRelayPacketAndDns() {
        val data = relayTcpPacket(1500)
        val large = relayTcpPacket(16_384)
        val query = codedDnsPacket(false)
        val reply = codedDnsPacket(true, size = 540)
        val writing = CountDownLatch(1)
        val admitted = CountDownLatch(1)
        val done = CountDownLatch(1)
        var count = 0
        CodedSender(true, { _, n, _ ->
            // Two one-second writes shrink the ordinary budget to 4 KiB.
            if (++count == 3) {
                writing.countDown()
                check(resume.tryAcquire(5, SECONDS))
            } else now.addAndGet(1_000)
            n
        }, { errors.add(it) }, now::get).use { sender ->
            repeat(2) { sender.enqueue(data, data.size) }
            sender.enqueue(first, first.size)
            assertTrue(writing.await(3, SECONDS))
            sender.observeQuery(query, query.size)
            val producer = thread {
                sender.enqueue(large, large.size)
                sender.enqueue(reply, reply.size)
                admitted.countDown()
                sender.enqueue(first, first.size)
                done.countDown()
            }
            try {
                assertTrue(admitted.await(3, SECONDS))
                assertFalse(done.await(50, MILLISECONDS))
                assertEquals(2, sender.pending())
            } finally {
                resume.release()
            }
            assertTrue(done.await(3, SECONDS))
            producer.join(3000)
        }
        assertNull(errors.poll())
    }

    @Test fun shutdownDiscardsOversizedPacketAndWakesBlockedReader() = blocked(false) {
        val full = relayTcpPacket(65535)
        enqueue(full, full.size)
        val done = CountDownLatch(1)
        val producer = thread {
            enqueue(first, first.size)
            done.countDown()
        }
        assertFalse(done.await(50, MILLISECONDS))
        close()
        assertTrue(done.await(3, SECONDS))
        producer.join(3000)
        assertEquals(0, pending())
        assertNull(writes.poll())
    }

    @Test fun unrecognizedFramesAndFragmentsAreBarriers() = blocked(false) {
        val ack = packet(40, 445)
        val frames = listOf(first, packet(40, 444, 0x12), packet(41, 444),
            packet(44, 444).apply { this[32] = 0x60 },
            packet(40, 444).apply { this[6] = 0x20 }, ack, first)
        frames.forEach { enqueue(it, it.size) }
        resume.release()
        frames.forEach { expect(it) }
        assertEquals(AckDelay(1, 0, 0, 0, 0), ackDelay())
    }

    @Test fun bothAddressesAndBothPortsDistinguishCompetingFlows() = blocked(false) {
        val acks = (12..23).map { at ->
            sealRelayPacket(relayTcpPacket(40, flags = 0x10).apply { this[at] = (this[at] + 1).toByte() })
        }
        repeat(acks.size) { enqueue(first, first.size) }
        acks.forEach { enqueue(it, it.size) }
        resume.release()
        for (ack in acks) {
            expect(ack)
            expect(first)
        }
        assertEquals(12L, ackDelay()?.prioritized)
    }

    @Test fun noDelaySampleWhenPeerStopsBeforeWritingAck() {
        val entered = CountDownLatch(1)
        val ack = packet(40, 444)
        CodedSender(false, { _, _, _ -> entered.countDown(); 0 }, { errors.add(it) }).use {
            it.enqueue(ack, ack.size)
            assertTrue(entered.await(3, SECONDS))
            assertNull(errors.poll(50, MILLISECONDS))
            assertNull(it.ackDelay())
        }
    }

    @Test fun latePositiveWriteAfterCloseCannotPublishAckOrWriteStatistics() {
        val ack = packet(40, 443)
        val writer = AtomicReference<Thread>()
        val entered = CountDownLatch(1)
        CodedSender(true, { _, n, _ ->
            writer.set(Thread.currentThread())
            entered.countDown()
            check(resume.tryAcquire(5, SECONDS))
            n
        }, { errors.add(it) }, now::get).use { sender ->
            sender.enqueue(ack, ack.size)
            assertTrue(entered.await(3, SECONDS))
            sender.close()
            val before = sender.queueStats()
            now.set(500)
            resume.release()
            writer.get().join(3000)
            assertFalse(writer.get().isAlive)
            assertNull(sender.ackDelay())
            assertEquals(before, sender.queueStats())
            assertNull(errors.poll())
        }
    }

    @Test fun failedWriteDoesNotCountOrRetryAnAck() {
        val ack = packet(40, 444)
        CodedSender(false, { _, _, _ -> throw IOException("failed") }, { errors.add(it) }).use {
            assertThrows(IOException::class.java) { it.enqueue(ack, 39) }
            it.enqueue(ack, ack.size)
            assertEquals("failed", errors.poll(3, SECONDS)?.message)
            assertNull(it.ackDelay())
            assertNull(errors.poll())
        }
    }

    @Test fun percentilesUseNearestRankOverLatestWindowButMaxAndCountsArePerAttempt() {
        val stats = AckDelays()
        assertNull(stats.sample())
        stats.record(500, 4, true)
        assertEquals(AckDelay(4, 4, 500, 500, 500), stats.sample())
        for (i in 1..256) stats.record(i.toLong(), 1, false)
        assertEquals(AckDelay(260, 4, 244, 254, 500), stats.sample())
    }
}
