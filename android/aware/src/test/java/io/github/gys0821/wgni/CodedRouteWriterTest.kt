package io.github.gys0821.wgni

import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class CodedRouteWriterTest {
    private val vpn = RouteRef(1, 7)
    private val direct = RouteRef(0, 1)
    private val table = RouteTable(listOf(RouteGrant(APP_DIRECT_KEY, 0, 3),
        RouteGrant(APP_VPN_KEY, 1, 3))).apply {
        update(direct, true)
        update(vpn, true)
    }
    private val owner = AtomicInteger(10001)
    private val lookups = AtomicInteger()
    private val resolvers = DnsCache(listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)))) { 0 }
    private var time = 0L

    private fun CodedRouteWriter.charge(data: ByteArray, dns: Boolean = false) =
        checkNotNull(reserve(kind(data, data.size, dns), data.size))

    private fun CodedRouteWriter.send(packet: RoutedWrite, write: (RoutedWrite) -> Unit) {
        val charge = charge(packet.bytes)
        release(charge)
        download(packet, charge, {}) { parts -> write(parts.single()) }
    }

    @Test fun splitIncludesEveryEnvelopeAndKeepsChecksumSequenceAndPayload() {
        val le = CodedRouteWriter(true, 1024) { time }
        repeat(2) {
            le.send(RoutedWrite(relayTcpPacket(1024), direct) { true }) {
                it.sent = true
                time += 1000
            }
        }
        assertEquals(1024, le.tcpLimit)
        val body = relayTcpPacket(16384)
        val frame = RoutedWrite(body, vpn) { true }
        var offset = 40
        var count = 0
        le.send(frame) { part ->
            assertEquals(vpn, part.ref)
            assertTrue(part.current())
            val data = part.bytes
            assertTrue(data.size + CodedRouteWriter.OVERHEAD <= 1024)
            assertArrayEquals(data, sealRelayPacket(data.clone()))
            assertEquals(0xffffff00.toInt() + offset - 40, ByteBuffer.wrap(data).getInt(24))
            val end = offset + data.size - 40
            assertArrayEquals(body.copyOfRange(offset, end), data.copyOfRange(40, data.size))
            assertEquals(if (end == body.size) 0x18 else 0x10, data[33].toInt())
            offset = end
            count++
            part.sent = true
        }
        assertEquals(body.size, offset)
        assertTrue(frame.sent)
        assertEquals(18, count)
        assertEquals(1L, le.splitPackets)
    }

    @Test fun withdrawalBetweenPartsCannotAcknowledgeTheTail() {
        val le = CodedRouteWriter(true)
        var authorized = true
        val frame = RoutedWrite(relayTcpPacket(16384), vpn) { authorized }
        val charge = le.charge(frame.bytes)
        var writes = 0
        le.download(frame, charge, { authorized = false }) {
            assertTrue(it.single().current())
            it.single().sent = true
            writes++
        }
        assertEquals(1, writes)
        assertFalse(frame.sent)
        assertEquals(0L, le.splitPackets)
    }

    @Test fun oversizedUdpAndCorruptOrOptionTcpRemainWhole() {
        val le = CodedRouteWriter(true, 1024)
        val udp = codedDnsPacket(true, size = 8192)
        val bad = relayTcpPacket(8192).apply { this[3000]++ }
        val options = sealRelayPacket(relayTcpPacket(8192).apply { this[32] = 0x60 })
        for (data in listOf(udp, bad, options)) {
            val frame = RoutedWrite(data, vpn) { true }
            val original = data.clone()
            le.send(frame) { part ->
                assertSame(data, part.bytes)
                assertArrayEquals(original, part.bytes)
                part.sent = true
            }
            assertTrue(frame.sent)
        }
        assertEquals(0L, le.splitPackets)
    }

    @Test fun eachEnvelopeCountsAndOneAckAndMaximumDnsCanStillEnter() {
        val le = CodedRouteWriter(false)
        // 32 * 1,024 = 32 KiB, including 7 routing and 18 WGB2 bytes.
        val held = List(32) { checkNotNull(le.reserve(CodedRouteWriter.Kind.DATA, 999)) }
        assertNull(le.reserve(CodedRouteWriter.Kind.DATA, 40))
        val ack = le.charge(relayTcpPacket(40, 0x10))
        assertNull(le.reserve(CodedRouteWriter.Kind.ACK, 40))
        val dns = le.charge(codedDnsPacket(false, size = 540), true)
        assertNull(le.reserve(CodedRouteWriter.Kind.DNS, 540))
        assertEquals(34, le.pending())
        assertEquals(2, le.rank(ack))
        assertEquals(565, dns.cost)
        assertEquals(1, le.rank(dns))
        le.record(listOf(RoutedWrite(codedDnsPacket(false, size = 540), vpn) { true }), dns, true) {
            it.single().sent = true
        }
        assertEquals(0, le.rank(dns))
        (held + ack + dns).forEach(le::release)
        assertEquals(0, le.pending())
        val wide = List(31) { checkNotNull(le.reserve(CodedRouteWriter.Kind.DATA, 1000)) }
        assertNull(le.reserve(CodedRouteWriter.Kind.DATA, 1000))
        wide.forEach(le::release)
    }

    @Test fun saturationShrinksAdmissionToFourKiBWithoutSplittingDatagrams() {
        val le = CodedRouteWriter(false) { time }
        repeat(2) {
            val data = codedDnsPacket(false, size = 1200)
            val charge = le.charge(data)
            le.record(listOf(RoutedWrite(data, direct) { true }), charge, false) {
                time += 1000
                it.single().sent = true
            }
            le.release(charge)
        }
        assertEquals(2048, le.high)
        repeat(4) { assertNotNull(le.reserve(CodedRouteWriter.Kind.DATA, 999)) }
        assertNull(le.reserve(CodedRouteWriter.Kind.DATA, 40))
    }

    private fun router(le: CodedRouteWriter, write: (RoutedWrite) -> Unit) = FlowClassifier(
        ReceiverRoutes(RoutePolicy(mapOf(10001 to APP_VPN_KEY)), { _, _, _ ->
            lookups.incrementAndGet()
            owner.get()
        }, { time * 1_000_000L }), table,
        { _, _, _ -> error("unexpected bare IP") }, { _, e -> throw e },
        classicBatch = { write(it.single()) }, coded = le)

    @Test fun slowUplinkCannotTransferAReassignedDatagramToEitherExit() {
        val le = CodedRouteWriter(false, resolvers = resolvers)
        val start = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val writes = LinkedBlockingQueue<RouteRef>()
        router(le) { frame ->
            if (frame.current()) {
                frame.sent = true
                writes.add(frame.ref)
            }
            start.countDown()
            check(resume.await(3, SECONDS))
        }.use { r ->
            val q = codedDnsPacket(false)
            r.submit(q, q.size)
            assertTrue(start.await(3, SECONDS))
            r.submit(q, q.size)
            owner.set(10002)
            time = 180
            resume.countDown()
            val deadline = System.nanoTime() + SECONDS.toNanos(3)
            while (le.pending() != 0 && System.nanoTime() < deadline) Thread.sleep(1)
            assertEquals(0, le.pending())
            assertEquals(1L, r.discarded)
            assertEquals(3, lookups.get())
            assertEquals(listOf(vpn), writes.toList())
            assertEquals(0L, resolvers.hits)
            assertEquals(0L, resolvers.coalesced)
        }
    }

    @Test fun dnsRetryRechecksCurrentOwner() = checkRetry("same")
    @Test fun changedOwnerPreventsDnsRetry() = checkRetry("uid")
    @Test fun lostGrantPreventsDnsRetry() = checkRetry("grant")
    @Test fun expiredDeadlinePreventsDnsRetry() = checkRetry("late")

    private fun checkRetry(change: String) {
        val retry = CodedTunRetry({ false }, { time }) {
            time += it
            when (change) {
                "uid" -> owner.set(10002)
                "grant" -> table.update(RouteRef(1, 8), false)
                "late" -> time += 100
            }
        }
        val le = CodedRouteWriter(false, resolvers = resolvers, retry = retry)
        val admitted = CountDownLatch(1)
        val tries = AtomicInteger()
        val result = LinkedBlockingQueue<Boolean>()
        router(le) { frame ->
            check(frame.current())
            frame.sent = true
            admitted.countDown()
        }.use { r ->
            val q = codedDnsPacket(false)
            val answer = codedDnsPacket(true)
            r.submit(q, q.size)
            assertTrue(admitted.await(3, SECONDS))
            val sink = object : UdpReplySink {
                override fun write(packet: ByteArray) = tries.incrementAndGet() > 1
                override fun completed(packet: ByteArray, written: Boolean) { result.add(written) }
            }
            assertTrue(r.accepts(answer, answer.size, vpn, sink))
            val success = change == "same"
            assertEquals(success, result.poll(3, SECONDS))
            assertEquals(if (success) 2 else 1, tries.get())
            assertEquals(if (success) 1L else 0L, retry.dnsRecovered)
            assertEquals(if (change == "grant" || change == "late") 2 else 3, lookups.get())
        }
    }
}
