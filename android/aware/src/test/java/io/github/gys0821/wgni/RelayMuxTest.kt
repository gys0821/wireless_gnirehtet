package io.github.gys0821.wgni

import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class RelayMuxTest {
    private class Connector(
        override val ref: RouteRef,
        val reply: (ByteArray) -> Unit,
        val failed: () -> Unit
    ) : RouteConnector, FlowControlledRoute {
        override var bufferedTcpReplies = false
        val pressure = LinkedBlockingQueue<Boolean>()
        override fun setReadPaused(paused: Boolean) { pressure.add(paused) }

        val accepted = LinkedBlockingQueue<ByteArray>()
        val closes = AtomicInteger()
        @Volatile var send: (ByteArray) -> Boolean = { true }

        override fun trySend(packet: OwnedPacket): Boolean {
            accepted.add(packet.bytes)
            return send(packet.bytes)
        }

        override fun close() { closes.incrementAndGet() }
    }

    private class Source(override val grant: RouteGrant) : RouteSource {
        val opened = LinkedBlockingQueue<Connector>()
        val unwatched = AtomicInteger()
        var beforeOpen: () -> Unit = {}
        lateinit var change: (Boolean) -> Unit
        override fun watch(changed: (Boolean) -> Unit): Closeable {
            change = changed
            change(true)
            return Closeable { unwatched.incrementAndGet() }
        }
        override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit) =
            Connector(ref, reply, failed).also { beforeOpen(); opened.add(it) }
    }

    private class Fixture(classic: Boolean = false, coded: CodedRouteWriter? = null) : Closeable {
        val vpnSource = Source(RouteGrant(APP_VPN_KEY, 1, 3))
        val thirdSource = Source(RouteGrant("test.tcp", 257, 1))
        val registry = RouteRegistry(listOf(vpnSource, thirdSource))
        val table = RouteTable(checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY, "test.tcp"))))
        val states = LinkedBlockingQueue<Pair<RouteRef, Boolean>>()
        val writes = LinkedBlockingQueue<Pair<RouteRef, ByteArray>>()
        val errors = LinkedBlockingQueue<Fault>()
        @Volatile var beforeWrite: () -> Unit = {}
        @Volatile var beforeClassic: (List<RoutedWrite>) -> Unit = {}
        val mux = RelayMux(registry, table,
            state = { ref, ready ->
                table.update(ref, ready)
                states.add(ref to ready)
            },
            write = { packet, ref, current ->
                beforeWrite()
                current() && writes.add(ref to packet)
            },
            failure = { fault, _ -> errors.add(fault) },
            coded = coded, classicBatch = if (!classic && coded == null) null else { batch ->
                beforeClassic(batch)
                beforeWrite()
                for (frame in batch) frame.sent = frame.current() && writes.add(frame.ref to frame.bytes)
            })
        val direct = Connector(RouteRef(0, 1), { mux.receive(RouteRef(0, 1), it) }, {})
        lateinit var vpn: Connector
        lateinit var third: Connector

        override fun close() {
            mux.close()
            registry.close()
        }
    }

    private fun <T> LinkedBlockingQueue<T>.next(): T =
        poll(3, SECONDS) ?: throw AssertionError("No event before deadline")

    private fun runMux(classic: Boolean = false, coded: CodedRouteWriter? = null, test: Fixture.() -> Unit) {
        Fixture(classic, coded).use { f ->
            f.mux.start(f.direct)
            val initial = List(5) { f.states.next() }
            f.vpn = f.vpnSource.opened.next()
            f.third = f.thirdSource.opened.next()
            assertEquals(listOf(f.direct.ref to true), initial.filter { it.first.id == 0 })
            for (route in listOf(f.vpn, f.third)) {
                assertEquals(listOf(RouteRef(route.ref.id, 1) to false, route.ref to true),
                    initial.filter { it.first.id == route.ref.id })
            }
            f.test()
            assertTrue(f.errors.isEmpty())
        }
    }

    @Test fun revokeDuringSlowBindDoesNotBlockOrPublishADeadConnector() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        Fixture().use { f ->
            f.vpnSource.beforeOpen = { entered.countDown(); resume.await(5, SECONDS) }
            f.mux.start(f.direct)
            assertTrue(entered.await(3, SECONDS))
            val states = List(4) { f.states.next() }
            assertTrue(states.contains(f.thirdSource.opened.next().ref to true))
            assertEquals(listOf(RouteRef(1, 1) to false), states.filter { it.first.id == 1 })
            f.vpnSource.change(false)
            val request = packet(9001)
            f.mux.submit(f.direct.ref, request, request.size)
            assertArrayEquals(request, f.direct.accepted.next())
            f.direct.reply(packet(9001, reply = true))
            assertEquals(f.direct.ref, f.writes.next().first)
            resume.countDown()
            val dead = f.vpnSource.opened.next()
            f.vpnSource.change(true)
            val next = f.vpnSource.opened.next()
            assertEquals(next.ref to true, f.states.next())
            assertEquals(1, dead.closes.get())
            assertTrue(f.errors.isEmpty())
        }
    }

    private fun packet(port: Int, tcp: Boolean = true, reply: Boolean = false): ByteArray {
        val size = if (tcp) 40 else 29
        val local = 0x0a000002 // 10.0.0.2
        val remote = 0x0a010203 // 10.1.2.3
        return ByteBuffer.allocate(size).apply {
            put(0, 0x45)
            putShort(2, size.toShort())
            put(8, 64)
            put(9, if (tcp) 6 else 17)
            putInt(12, if (reply) remote else local)
            putInt(16, if (reply) local else remote)
            putShort(20, (if (reply) 443 else port).toShort())
            putShort(22, (if (reply) port else 443).toShort())
            if (tcp) {
                putInt(24, if (reply) 321 else 123)
                if (reply) putInt(28, 124)
                put(32, 0x50)
                put(33, if (reply) 0x12 else 2)
            } else {
                putShort(24, 9)
                put(28, 0x42)
            }
        }.array()
    }

    private fun Fixture.exchange(connector: Connector, port: Int, tcp: Boolean = true) {
        val request = packet(port, tcp)
        mux.submit(connector.ref, request, request.size)
        request.fill(0) // Simulate the next read into the same peer buffer.
        assertArrayEquals(packet(port, tcp), connector.accepted.next())
        connector.reply(packet(port, tcp, reply = true))
        val (ref, response) = writes.next()
        assertEquals(connector.ref, ref)
        assertArrayEquals(packet(port, tcp, reply = true), response)
    }

    private fun Fixture.establish(connector: Connector, port: Int): ByteArray {
        exchange(connector, port)
        val ack = packet(port)
        ByteBuffer.wrap(ack).putInt(24, 124).putInt(28, 322).put(33, 0x10)
        mux.submit(connector.ref, ack, ack.size)
        assertArrayEquals(ack, connector.accepted.next())
        return ack
    }

    private fun data(port: Int, index: Int) = packet(port, reply = true).copyOf(41).also {
        ByteBuffer.wrap(it).putShort(2, 41).putInt(24, 322 + index).put(33, 0x18).put(40, index.toByte())
    }

    private fun segment(port: Int, index: Int, size: Int) = data(port, index).copyOf(size).also {
        ByteBuffer.wrap(it).putShort(2, size.toShort()).putInt(24, 322 + (size - 40) * index)
    }

    // Hold one Direct reply at the wire while the producers fill both queues.
    private fun Fixture.holdWire(fill: () -> Unit) {
        establish(direct, 31500)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        beforeWrite = {
            entered.countDown()
            check(resume.await(5, SECONDS))
        }
        try {
            direct.reply(data(31500, 0))
            assertTrue(entered.await(3, SECONDS))
            beforeWrite = {}
            fill()
        } finally {
            resume.countDown()
        }
        assertEquals(direct.ref, writes.next().first)
    }

    private fun largeCodedReply(port: Int): ByteArray {
        val packet = relayTcpPacket(8192)
        ByteBuffer.wrap(packet).putInt(12, 0x0a010203).putShort(22, port.toShort()).putInt(24, 322)
        return sealRelayPacket(packet)
    }

    @Test fun codedAckGroupAndMaximumDnsCanPassASplitButSameTupleWaitsForItsTail() {
        val le = CodedRouteWriter(true)
        runMux(coded = le) {
            establish(direct, 31501)
            establish(vpn, 31502)
            val query = codedDnsPacket(false)
            mux.submit(vpn.ref, query, query.size)
            assertArrayEquals(query, vpn.accepted.next())
            val dns = codedDnsPacket(true, size = 540)
            val sameFlow = packet(31501, reply = true).apply { this[33] = 0x10 }
            val other = packet(31502, reply = true).apply { this[33] = 0x10 }
            val groups = LinkedBlockingQueue<Int>()
            beforeClassic = { batch ->
                groups.add(batch.size)
                if (groups.size == 1) {
                    direct.reply(sameFlow)
                    repeat(4) { vpn.reply(other.clone()) }
                    vpn.reply(dns)
                }
            }
            val large = largeCodedReply(31501)
            direct.reply(large)
            val replies = List(12) { writes.next() } // Six parts, five ACKs and one DNS.
            assertEquals(listOf(1, 4, 1, 1, 1, 1, 1, 1, 1), groups.toList())
            for (i in 1..4) {
                assertEquals(vpn.ref, replies[i].first)
                assertArrayEquals(other, replies[i].second)
            }
            assertEquals(vpn.ref, replies[6].first)
            assertArrayEquals(dns, replies[6].second)
            assertArrayEquals(sameFlow, replies.last().second)
            val parts = replies.filter { it.first == direct.ref }.dropLast(1)
            assertEquals(6, parts.size)
            var start = 40
            for ((_, data) in parts) {
                val end = start + data.size - 40
                assertArrayEquals(large.copyOfRange(start, end), data.copyOfRange(40, data.size))
                start = end
            }
            assertEquals(large.size, start)
            assertEquals(4L, checkNotNull(le.ackDelay()).prioritized)
            assertEquals(1L, le.splitPackets)
            assertEquals(0, le.pending())
        }
    }

    @Test fun codedPublishesOtherRouteWithdrawalBeforeTheNextDirectPart() {
        val le = CodedRouteWriter(true)
        runMux(coded = le) {
            establish(direct, 31501)
            val stages = LinkedBlockingQueue<Boolean>()
            val calls = AtomicInteger()
            beforeClassic = {
                when (calls.incrementAndGet()) {
                    1 -> vpnSource.change(false)
                    2 -> stages.add(!table.permits(vpn.ref, 6))
                }
            }
            direct.reply(largeCodedReply(31501))
            assertTrue(stages.next())
            assertFalse(states.next().second)
            repeat(6) { assertEquals(direct.ref, writes.next().first) }
            assertEquals(0L, mux.discarded)
        }
    }

    @Test fun codedWithdrawalBetweenPartsRejectsOnlyTheRetiredEpoch() {
        val le = CodedRouteWriter(true)
        runMux(coded = le) {
            establish(vpn, 31501)
            val outcomes = LinkedBlockingQueue<Boolean>()
            val old = vpn.reply as ClassicReplies
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val calls = AtomicInteger()
            beforeClassic = {
                if (calls.incrementAndGet() == 2) {
                    entered.countDown()
                    check(release.await(3, SECONDS))
                }
            }
            try {
                old.offer(largeCodedReply(31501), ClassicReplies.Receipt({ true }, { outcomes.add(it) }))
                assertTrue(entered.await(3, SECONDS))
                assertEquals(1500, writes.next().second.size)
                assertTrue(outcomes.isEmpty())
                vpnSource.change(false)
            } finally {
                release.countDown()
            }
            assertEquals(false, outcomes.next())
            assertFalse(states.next().second)
            assertTrue(writes.isEmpty())
            exchange(direct, 31502)
            vpnSource.change(true)
            val replacement = vpnSource.opened.next()
            assertEquals(replacement.ref to true, states.next())
            assertTrue(replacement.ref.epoch > vpn.ref.epoch)
            old.offer(largeCodedReply(31501), ClassicReplies.Receipt({ true }, { outcomes.add(it) }))
            assertEquals(false, outcomes.next())
            exchange(replacement, 31503)
            assertEquals(0L, le.splitPackets)
            assertEquals(0, le.pending())
        }
    }

    @Test fun codedReservationsSurviveAMixedBacklogAndAreReleasedOnRevocation() {
        val le = CodedRouteWriter(true)
        runMux(coded = le) {
            establish(vpn, 31501)
            val query = codedDnsPacket(false)
            mux.submit(vpn.ref, query, query.size)
            assertArrayEquals(query, vpn.accepted.next())
            holdWire {
                repeat(32) { vpn.reply(data(31501, it)) }
                assertEquals(32, le.pending())
                vpn.reply(data(31501, 33))
                assertEquals(1L, mux.discarded)
                vpn.reply(packet(31501, reply = true).apply { this[33] = 0x10 })
                vpn.reply(codedDnsPacket(true, size = 540))
                assertEquals(34, le.pending())
                vpnSource.change(false)
                assertEquals(0, le.pending())
            }
            assertFalse(states.next().second)
            exchange(direct, 31502)
            assertTrue(writes.isEmpty())
        }
    }

    @Test fun classicCommitsOneBatchOfAcksOnlyAfterWritingAndSkipsExpiredTickets() = runMux(classic = true) {
        establish(vpn, 31501)
        val results = LinkedBlockingQueue<Pair<Int, Boolean>>()
        val sent = LinkedBlockingQueue<Int>()
        val pending = vpn.reply as ClassicReplies
        var expired = false
        holdWire {
            repeat(8) { index ->
                val ack = packet(31501, reply = true).apply { this[33] = 0x10 }
                pending.offer(ack, ClassicReplies.Receipt({ index != 3 || !expired }) {
                    results.add(index to it)
                })
            }
            assertTrue(results.isEmpty())
            beforeClassic = { batch ->
                check(results.isEmpty())
                expired = true
                sent.add(batch.size)
            }
        }
        assertEquals(8, sent.next())
        assertEquals(List(8) { it to (it != 3) }, List(8) { results.next() })
        assertEquals(7, writes.size)
        assertTrue(writes.all { it.first == vpn.ref && it.second[33].toInt() == 0x10 })
        assertEquals(1L, mux.discarded)
    }

    @Test fun classicRevocationDropsInFlightAndQueuedVpnButCommitsDirectInSameBatch() = runMux(classic = true) {
        establish(vpn, 31501)
        establish(direct, 31502)
        val receipts = LinkedBlockingQueue<Boolean>()
        val pending = vpn.reply as ClassicReplies
        val started = CountDownLatch(1)
        holdWire {
            repeat(10) { index ->
                pending.offer(data(31501, index), ClassicReplies.Receipt({ true }) { receipts.add(it) })
            }
            direct.reply(data(31502, 0))
            beforeClassic = { batch ->
                check(batch.any { it.ref == direct.ref } && batch.any { it.ref == vpn.ref })
                beforeClassic = {}
                vpnSource.change(false)
                started.countDown()
            }
        }
        assertTrue(started.await(3, SECONDS))
        repeat(10) { assertFalse(receipts.next()) }
        assertArrayEquals(data(31502, 0), writes.next().second)
        assertFalse(states.next().second)
        assertTrue(writes.isEmpty())
        assertTrue(vpn.pressure.isEmpty())
    }

    @Test fun classicPausesEarlyAndCountsQueuedPlusWritingBytesAgainstUdpRefill() = runMux(classic = true) {
        establish(vpn, 31501)
        exchange(vpn, 31502, tcp = false)
        val records = LinkedBlockingQueue<Int>()
        holdWire {
            repeat(8) { vpn.reply(segment(31501, it, 1500)) }
            assertTrue(vpn.pressure.isEmpty())
            vpn.reply(segment(31501, 8, 1500))
            assertTrue(vpn.pressure.next())
            vpn.reply(packet(31502, tcp = false, reply = true))
            assertEquals(1L, mux.discarded)
            beforeClassic = { batch -> records.add(batch.size) }
        }
        assertFalse(vpn.pressure.next())
        repeat(9) { assertArrayEquals(segment(31501, it, 1500), writes.next().second) }
        assertEquals(2, records.next())
        assertEquals(1L, table.metrics.sample().vpn.toPeer.limited)
        assertTrue(writes.isEmpty())
    }

    @Test fun classicCommitsResetBeforeCheckingLaterPacketsOnTheSameFlow() = runMux(classic = true) {
        establish(vpn, 31501)
        val results = LinkedBlockingQueue<Boolean>()
        val pending = vpn.reply as ClassicReplies
        val reset = packet(31501, reply = true).apply { this[33] = 0x14 }
        holdWire {
            for (packet in listOf(reset, data(31501, 1))) {
                pending.offer(packet, ClassicReplies.Receipt({ true }) { results.add(it) })
            }
        }
        assertTrue(results.next())
        assertFalse(results.next())
        assertArrayEquals(reset, writes.next().second)
        assertTrue(writes.isEmpty())
    }

    @Test fun classicLargeRustPacketAlwaysTravelsAloneAndPreservesFlowOrder() = runMux(classic = true) {
        establish(direct, 31502)
        val records = LinkedBlockingQueue<Int>()
        holdWire {
            direct.reply(data(31502, 0))
            direct.reply(segment(31502, 1, 65535))
            direct.reply(data(31502, 2))
            beforeClassic = { batch -> records.add(batch.size) }
        }
        assertArrayEquals(data(31502, 0), writes.next().second)
        assertArrayEquals(segment(31502, 1, 65535), writes.next().second)
        assertArrayEquals(data(31502, 2), writes.next().second)
        repeat(3) { assertEquals(1, records.next()) }
    }

    @Test fun replyPressurePausesOnceAndResumesOnlyAtLowWater() = runMux {
        establish(vpn, 31501)
        val onWire = AtomicInteger()
        val beforeLow = CountDownLatch(1)
        val resume = CountDownLatch(1)
        try {
            holdWire {
                repeat(47) { vpn.reply(data(31501, it)) }
                assertTrue(vpn.pressure.isEmpty())
                vpn.reply(data(31501, 47))
                assertEquals(true, vpn.pressure.next())
                // Remaining room is available for e.g. ACKs while paused.
                for (index in 48..64) vpn.reply(data(31501, index))
                assertTrue(vpn.pressure.isEmpty())
                assertEquals(1L, mux.discarded)
                beforeWrite = {
                    if (onWire.incrementAndGet() == 47) {
                        beforeLow.countDown()
                        check(resume.await(5, SECONDS))
                    }
                }
            }
            assertTrue(beforeLow.await(3, SECONDS))
            assertTrue(vpn.pressure.isEmpty()) // 17 still queued
        } finally {
            resume.countDown()
        }
        assertEquals(false, vpn.pressure.next())
        repeat(64) { assertArrayEquals(data(31501, it), writes.next().second) }
        assertTrue(vpn.pressure.isEmpty())
        assertTrue(direct.pressure.isEmpty())
        val stats = table.metrics.sample().vpn
        assertEquals(64, stats.toPeer.peak)
        assertEquals(1L, stats.toPeer.pauses)
        assertEquals(1L, stats.toPeer.overflow)
        assertEquals(0L, stats.toPeer.limited)
        assertEquals(65L, stats.toPeer.wait.count) // SYN-ACK and 64 replies
        assertEquals(2L, stats.fromPeer.wait.count)
    }

    @Test fun inFlightHelperTcpAndMatchedDnsHaveSeparateBoundsDuringPause() = runMux {
        vpn.bufferedTcpReplies = true
        establish(vpn, 31501)
        repeat(9) {
            val query = codedDnsPacket(false, id = it)
            mux.submit(vpn.ref, query, query.size)
            assertArrayEquals(query, vpn.accepted.next())
        }
        holdWire {
            repeat(192) { vpn.reply(data(31501, it)) }
            assertTrue(vpn.pressure.next())
            assertEquals(0L, mux.discarded)
            vpn.reply(data(31501, 192))
            vpn.reply(codedDnsPacket(true, id = 99))
            repeat(8) { vpn.reply(codedDnsPacket(true, id = it)) }
            assertEquals(200, table.metrics.sample().vpn.toPeer.peak)
            assertEquals(2L, mux.discarded)
            vpn.reply(codedDnsPacket(true, id = 8))
            vpn.reply(codedDnsPacket(true, id = 0))
            assertEquals(4L, mux.discarded)
        }
        repeat(192) { assertArrayEquals(data(31501, it), writes.next().second) }
        repeat(8) { assertArrayEquals(codedDnsPacket(true, id = it), writes.next().second) }
        assertFalse(vpn.pressure.next())
        assertTrue(writes.isEmpty())
    }

    @Test fun withdrawingHelperDropsItsEntireInFlightBurstAndKeepsDirectAlive() = runMux {
        vpn.bufferedTcpReplies = true
        establish(vpn, 31501)
        holdWire {
            repeat(180) { vpn.reply(data(31501, it)) }
            assertTrue(vpn.pressure.next())
            assertEquals(0L, mux.discarded)
            vpnSource.change(false)
        }
        assertFalse(states.next().second)
        assertTrue(writes.isEmpty())
        exchange(direct, 31502)
    }

    @Test fun continuousUdpCannotKeepTcpPausedAfterTheTcpBacklogDrains() = runMux {
        establish(vpn, 31501)
        exchange(vpn, 31502, tcp = false)
        fun datagram() = packet(31502, tcp = false, reply = true)
        val served = AtomicInteger()
        val resumed = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            holdWire {
                repeat(48) { vpn.reply(data(31501, it)) }
                assertEquals(true, vpn.pressure.next())
                beforeWrite = {
                    // Keep 48 replies pending by replacing every dequeued TCP
                    // segment with a UDP reply. The queue never shrinks to 16.
                    val n = served.incrementAndGet()
                    if (n <= 48) vpn.reply(datagram())
                    if (n == 48) {
                        resumed.countDown()
                        check(release.await(5, SECONDS))
                    }
                }
            }
            assertTrue(resumed.await(3, SECONDS))
            assertEquals(false, vpn.pressure.next())
            vpn.reply(data(31501, 48))
        } finally {
            release.countDown()
        }
        repeat(48) { assertArrayEquals(data(31501, it), writes.next().second) }
        repeat(48) { assertArrayEquals(datagram(), writes.next().second) }
        assertArrayEquals(data(31501, 48), writes.next().second)
        assertTrue(vpn.pressure.isEmpty())
        assertEquals(0L, mux.discarded)
    }

    @Test fun udpSaturationBoundsRefillAndReservesSpaceForTcpWhilePaused() = runMux {
        establish(vpn, 31501)
        exchange(vpn, 31502, tcp = false)
        val udp = packet(31502, tcp = false, reply = true)
        holdWire {
            repeat(55) { vpn.reply(udp.clone()) }
            assertTrue(vpn.pressure.isEmpty())
            vpn.reply(udp.clone())
            assertEquals(true, vpn.pressure.next())
            vpn.reply(udp.clone())
            assertEquals(1L, mux.discarded)
            val paused = table.metrics.sample().vpn.toPeer
            assertEquals(56, paused.peak)
            assertEquals(1L, paused.limited)
            assertEquals(1L, paused.overflow)
            vpn.reply(data(31501, 0))
            assertEquals(57, table.metrics.sample().vpn.toPeer.peak)
        }
        assertEquals(false, vpn.pressure.next())
        repeat(56) { assertArrayEquals(udp, writes.next().second) }
        assertArrayEquals(data(31501, 0), writes.next().second)
        assertEquals(1L, table.metrics.sample().vpn.toPeer.overflow)
    }

    @Test fun fullSizeVpnPacketsPauseByBytesAndGetFairServiceBehindLargeDirectFrames() = runMux {
        establish(vpn, 31501)
        establish(direct, 31502)
        holdWire {
            repeat(16) { direct.reply(segment(31502, it, 16384)) }
            repeat(40) { vpn.reply(segment(31501, it, 1500)) }
            assertTrue(vpn.pressure.isEmpty())
            vpn.reply(segment(31501, 40, 1500))
            assertEquals(true, vpn.pressure.next()) // 61500 B; below the packet threshold
            for (index in 41 until 64) vpn.reply(segment(31501, index, 1500))
        }

        var normal = 0
        var routed = 0
        repeat(80) {
            val (ref, bytes) = writes.next()
            when (ref) {
                direct.ref -> assertArrayEquals(segment(31502, normal++, 16384), bytes)
                vpn.ref -> assertArrayEquals(segment(31501, routed++, 1500), bytes)
                else -> fail("Unexpected route")
            }
            // While both are busy, cumulative service differs by at most
            // one large frame. Equal packet counts fail this check.
            if (routed < 64) assertTrue(kotlin.math.abs(normal * 16384 - routed * 1500) <= 16384)
        }
        assertEquals(64, routed)
        assertEquals(16, normal)
        assertEquals(false, vpn.pressure.next())
        assertEquals(0L, mux.discarded)
    }

    @Test fun tinyPacketsCannotStarveLargeFrames() = runMux {
        establish(vpn, 31501)
        establish(direct, 31502)
        holdWire {
            repeat(4) { direct.reply(segment(31502, it, 16384)) }
            repeat(64) { vpn.reply(data(31501, it)) }
        }
        var small = 0
        repeat(68) {
            if (writes.next().first == vpn.ref) {
                assertTrue(++small <= 16)
            } else small = 0
        }
    }

    @Test fun revokeTakesPriorityAndCannotResumeOrDeliverOldBacklog() = runMux {
        establish(vpn, 31501)
        val seenAtWrite = LinkedBlockingQueue<Boolean>()
        holdWire {
            repeat(48) { vpn.reply(data(31501, it)) }
            assertEquals(true, vpn.pressure.next())
            direct.reply(data(31500, 1))
            vpnSource.change(false)
            assertEquals(1, vpn.closes.get())
            beforeWrite = { seenAtWrite.add(table.resolve(APP_VPN_KEY, 6) == null) }
        }
        assertEquals(true, seenAtWrite.next())
        assertFalse(states.next().second)
        assertArrayEquals(data(31500, 1), writes.next().second)
        assertTrue(vpn.pressure.isEmpty())
        vpnSource.change(true)
        val next = vpnSource.opened.next()
        assertEquals(next.ref to true, states.next())
        assertTrue(next.pressure.isEmpty())
        vpn.reply(data(31501, 48))
        exchange(next, 31503)
        assertTrue(writes.isEmpty())
    }

    @Test fun refusedEstablishedTcpAckPreservesRepliesAndRetryOnSameRoute() = runMux {
        val attempts = AtomicInteger()
        vpn.send = { it[33].toInt() != 0x10 || attempts.incrementAndGet() != 2 }
        val ack = establish(vpn, 31600)
        mux.submit(vpn.ref, ack, ack.size)
        assertArrayEquals(ack, vpn.accepted.next())
        // The next SYN runs on the same worker after the refusal is handled.
        exchange(vpn, 31601)
        assertEquals(1L, mux.discarded)

        val response = data(31600, 0)
        vpn.reply(response)
        assertEquals(1L, mux.discarded)
        val (ref, bytes) = writes.next()
        assertEquals(vpn.ref, ref)
        assertArrayEquals(response, bytes)
        mux.submit(vpn.ref, ack, ack.size)
        assertArrayEquals(ack, vpn.accepted.next())
        assertTrue(direct.accepted.isEmpty())
    }

    @Test fun refusedNewSynCannotAuthorizeALateSynAck() = runMux {
        val syn = packet(31600)
        vpn.send = { !it.contentEquals(syn) }
        mux.submit(vpn.ref, syn, syn.size)
        assertArrayEquals(syn, vpn.accepted.next())
        exchange(vpn, 31601)
        vpn.reply(packet(31600, reply = true))
        assertEquals(2L, mux.discarded)
        assertTrue(writes.isEmpty())
    }

    private fun Fixture.withFullDirectQueue(test: (CountDownLatch, FutureTask<Unit>) -> Unit) {
        establish(direct, 31600)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        beforeWrite = {
            entered.countDown()
            check(resume.await(10, SECONDS))
        }
        val full = CountDownLatch(1)
        val reader = FutureTask {
            for (index in 1..64) direct.reply(data(31600, index))
            full.countDown()
            direct.reply(data(31600, 65))
        }
        try {
            direct.reply(data(31600, 0))
            assertTrue(entered.await(3, SECONDS))
            Thread(reader, "test Rust reader").apply { isDaemon = true }.start()
            assertTrue(full.await(3, SECONDS))
            assertThrows(TimeoutException::class.java) { reader.get(100, MILLISECONDS) }
            assertEquals(0L, mux.discarded)
            test(resume, reader)
        } finally {
            resume.countDown()
            reader.cancel(true)
        }
    }

    @Test fun fullDirectQueuePausesRustReaderAndPreservesEveryTcpByte() = runMux {
        withFullDirectQueue { resume, reader ->
            val syn = packet(31601)
            mux.submit(vpn.ref, syn, syn.size)
            assertArrayEquals(syn, vpn.accepted.next())
            resume.countDown()
            reader.get(3, SECONDS)
            for (index in 0..65) {
                val (ref, bytes) = writes.next()
                assertEquals(direct.ref, ref)
                assertArrayEquals(data(31600, index), bytes)
            }
            assertEquals(0L, mux.discarded)
        }
    }

    @Test fun closeReleasesBlockedRustReaderWithoutWritingQueuedData() = runMux {
        withFullDirectQueue { _, reader ->
            mux.close()
            reader.get(3, SECONDS)
            assertEquals(1, direct.closes.get())
            assertTrue(writes.isEmpty())
        }
    }

    @Test fun newSynReleasesRustReaderAndInvalidatesQueuedBytesForOldFlow() = runMux {
        withFullDirectQueue { resume, reader ->
            val syn = packet(31600).also { ByteBuffer.wrap(it).putInt(24, 900) }
            mux.submit(direct.ref, syn, syn.size)
            assertArrayEquals(syn, direct.accepted.next())
            reader.get(3, SECONDS)
            assertEquals(1L, mux.discarded)
            resume.countDown()
            val reply = packet(31600, reply = true).also { ByteBuffer.wrap(it).putInt(28, 901) }
            direct.reply(reply)
            assertArrayEquals(reply, writes.next().second)
            assertEquals(66L, mux.discarded)
        }
    }

    @Test fun threeRoutesUseTheSameMuxAndTcpOnlyCannotFallbackToDirect() = runMux {
        assertNull(registry.approve(setOf(APP_DIRECT_KEY, "unregistered")))
        assertEquals(listOf(RouteGrant(APP_DIRECT_KEY, 0, 3), vpnSource.grant),
            registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY)))
        exchange(direct, 31200)
        exchange(vpn, 31201, tcp = false)
        exchange(third, 31202)
        val udp = packet(31203, tcp = false)
        mux.submit(third.ref, udp, udp.size)
        mux.submit(RouteRef(2, 1), udp, udp.size)
        assertEquals(2L, mux.discarded)
        for (connector in listOf(direct, vpn, third)) assertTrue(connector.accepted.isEmpty())
    }

    @Test fun wrongReplyOriginTupleDestinationAndExpiredUdpCannotReachTheWriter() = runMux {
        val request = packet(31000, tcp = false)
        val answer = packet(31000, tcp = false, reply = true)
        mux.submit(vpn.ref, request, request.size)
        assertArrayEquals(request, vpn.accepted.next())
        direct.reply(answer)
        vpn.reply(request)
        vpn.reply(packet(31001, tcp = false, reply = true))
        vpn.reply(answer.clone().apply { this[16] = 11 })
        vpn.reply(answer.clone().apply { this[15] = 4 })
        assertEquals(5L, mux.discarded)
        vpnSource.change(false)
        val blocked = states.next()
        assertEquals(vpn.ref.id, blocked.first.id)
        assertFalse(blocked.second)
        vpnSource.change(true)
        val replacement = vpnSource.opened.next()
        assertEquals(replacement.ref to true, states.next())
        assertTrue(replacement.ref.epoch > blocked.first.epoch)
        vpn.reply(answer)
        vpn.failed() // A late error must not disable the replacement.
        assertEquals(6L, mux.discarded)
        assertTrue(writes.isEmpty())
        exchange(replacement, 31002, tcp = false)
    }

    @Test fun rejectedHandoffCannotAuthorizeALateUdpReply() = runMux {
        val rejected = packet(31005, tcp = false)
        vpn.send = { !it.contentEquals(rejected) }
        mux.submit(vpn.ref, rejected, rejected.size)
        assertArrayEquals(rejected, vpn.accepted.next())
        // A second handoff on the same worker confirms rollback has run.
        exchange(vpn, 31006, tcp = false)
        vpn.reply(packet(31005, tcp = false, reply = true))
        assertEquals(2L, mux.discarded)
        assertTrue(writes.isEmpty())
    }

    @Test fun concurrentUdpProducersLeaveEightTcpSlotsWithoutReorderingEitherRoute() = runMux {
        for (connector in listOf(direct, vpn)) {
            val base = if (connector === direct) 34000 else 35000
            val release = CountDownLatch(1)
            connector.send = { release.await(5, SECONDS) }
            val stats = table.metrics.fromPeer(connector.ref)
            fun send(packet: ByteArray) = mux.submit(connector.ref, packet, packet.size)
            try {
                send(packet(base))
                assertArrayEquals(packet(base), connector.accepted.next())
                repeat(55) { send(packet(base + it, tcp = false)) }
                // Eight producers race for the last UDP slot.
                val start = CountDownLatch(1)
                val tasks = List(8) {
                    FutureTask { start.await(); send(packet(base + 55, tcp = false)) }
                        .also { Thread(it).start() }
                }
                start.countDown()
                tasks.forEach { it.get(3, SECONDS) }
                val reserved = stats.sample()
                assertEquals(56, reserved.peak)
                assertEquals(7L, reserved.limited)
                assertEquals(7L, reserved.overflow)
                repeat(9) { send(packet(base + 100 + it)) }
                send(packet(base + 56, tcp = false))
                val full = stats.sample()
                assertEquals(64, full.peak)
                assertEquals(7L, full.limited)
                assertEquals(9L, full.overflow)
            } finally {
                release.countDown()
            }
            repeat(56) { assertArrayEquals(packet(base + it, tcp = false), connector.accepted.next()) }
            repeat(8) { assertArrayEquals(packet(base + 100 + it), connector.accepted.next()) }
            exchange(connector, base + 200, tcp = false)
        }
    }

    @Test fun aStalledVpnQueueCannotBlockDirectTraffic() = runMux {
        val release = CountDownLatch(1)
        vpn.send = { release.await(5, SECONDS) }
        try {
            val request = packet(31007, tcp = false)
            mux.submit(vpn.ref, request, request.size)
            assertArrayEquals(request, vpn.accepted.next())
            repeat(128) { mux.submit(vpn.ref, request, request.size) }
            repeat(8) {
                val syn = packet(31100 + it)
                mux.submit(vpn.ref, syn, syn.size)
            }
            assertEquals(72L, mux.discarded)
            exchange(direct, 31008)
            vpnSource.change(false)
            assertFalse(states.next().second)
            exchange(direct, 31008)
        } finally {
            release.countDown()
        }
        vpnSource.change(true)
        val next = vpnSource.opened.next()
        assertEquals(next.ref to true, states.next())
        assertTrue(vpn.accepted.isEmpty())
        val stale = packet(31100)
        mux.submit(vpn.ref, stale, stale.size)
        assertEquals(1L, table.metrics.sample().vpn.fromPeer.rejected)
        exchange(next, 31101)
        exchange(direct, 31008)
    }

    @Test fun fullOrFailedThirdConnectorDoesNotBlockTheTwoEstablishedRoutes() = runMux {
        exchange(direct, 32001, tcp = false)
        exchange(vpn, 32002, tcp = false)
        val release = CountDownLatch(1)
        third.send = { release.await(5, SECONDS) }
        try {
            val request = packet(32003)
            mux.submit(third.ref, request, request.size)
            assertArrayEquals(request, third.accepted.next())
            repeat(128) { mux.submit(third.ref, request, request.size) }
            assertTrue(mux.discarded > 0)
            exchange(direct, 32001, tcp = false)
            exchange(vpn, 32002, tcp = false)
            third.failed()
            val (blocked, ready) = states.next()
            assertEquals(third.ref.id, blocked.id)
            assertFalse(ready)
            assertNull(table.resolve("test.tcp", 6))
            assertEquals(direct.ref, table.resolve(APP_DIRECT_KEY, 17))
            assertEquals(vpn.ref, table.resolve(APP_VPN_KEY, 17))
            exchange(direct, 32001, tcp = false)
            exchange(vpn, 32002, tcp = false)
        } finally {
            release.countDown()
        }
        mux.close()
        mux.close()
        assertEquals(1, direct.closes.get())
        assertEquals(1, vpn.closes.get())
        assertEquals(1, third.closes.get())
        assertEquals(1, thirdSource.unwatched.get())
        assertEquals(1, vpnSource.unwatched.get())
    }

    @Test fun failureWhileAReplyWaitsForTheWireInvalidatesItBeforeWriting() = runMux {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        beforeWrite = {
            entered.countDown()
            check(release.await(5, SECONDS))
        }
        try {
            val request = packet(32004)
            mux.submit(third.ref, request, request.size)
            assertArrayEquals(request, third.accepted.next())
            third.reply(packet(32004, reply = true))
            assertTrue(entered.await(3, SECONDS))
            third.failed()
        } finally {
            release.countDown()
        }
        assertFalse(states.next().second)
        assertTrue(writes.isEmpty())
        exchange(direct, 32005)
    }
}
