package io.github.gys0821.wgni

import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class FlowClassifierTest {
    private val direct = RouteRef(0, 1)
    private val vpn = RouteRef(1, 2)
    private val third = RouteRef(257, 7)
    private val table = RouteTable(listOf(
        RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3), RouteGrant("extra", 257, 1)
    )).apply { listOf(direct, vpn, third).forEach { update(it, true) } }
    private val policy = RoutePolicy(mapOf(10001 to APP_VPN_KEY, 10002 to "extra"))
    private val sent = LinkedBlockingQueue<Pair<RouteRef, ByteArray>>()
    private val errors = LinkedBlockingQueue<Fault>()
    private val time = AtomicLong()
    private val owner = AtomicInteger(10001)
    private val calls = AtomicInteger()
    private fun router(
        accept: () -> Boolean = { true },
        lookup: SocketOwner = { _, _, _ -> calls.incrementAndGet(); owner.get() }
    ) = FlowClassifier(ReceiverRoutes(policy, lookup), table, { packet, ref, current ->
        accept() && current() && sent.offer(ref to packet)
    }, { fault, _ -> errors.offer(fault) }, time::get)

    private fun packet(port: Int = 1111, reply: Boolean = false, flags: Int? = null, seq: Int = 1): ByteArray {
        val local = 0x0a000002
        val remote = 0xc0000201.toInt()
        val size = if (flags != null) 40 else 29
        return ByteBuffer.allocate(size).apply {
            put(0, 0x45)
            putShort(2, size.toShort())
            put(9, if (flags == null) 17 else 6)
            putInt(12, if (reply) remote else local)
            putInt(16, if (reply) local else remote)
            putShort(20, if (reply) 443 else port.toShort())
            putShort(22, if (reply) port.toShort() else 443)
            if (flags == null) putShort(24, 9) else {
                putInt(24, seq)
                put(32, 0x50)
                put(33, flags.toByte())
            }
        }.array()
    }

    private fun FlowClassifier.send(data: ByteArray) = submit(data, data.size)
    private fun got(ref: RouteRef, data: ByteArray) {
        val item = checkNotNull(sent.poll(2, SECONDS))
        assertEquals(ref, item.first)
        assertArrayEquals(data, item.second)
        assertTrue(errors.isEmpty())
    }

    private fun FlowClassifier.dropped(count: Long = 1) {
        val deadline = System.nanoTime() + SECONDS.toNanos(2)
        while (discarded < count && System.nanoTime() < deadline) Thread.sleep(2)
        assertEquals(count, discarded)
        assertTrue(sent.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test fun sameDestinationUsesOriginalTupleAndOnlyKnownOwnersGetDefault() {
        router { protocol, local, remote ->
            assertEquals("10.0.0.2", local.address.hostAddress)
            assertEquals("192.0.2.1", remote.address.hostAddress)
            assertEquals(443, remote.port)
            assertEquals(17, protocol)
            if (local.port == 1111) 10001 else 10003
        }.use { r ->
            r.send(packet())
            got(vpn, packet())
            r.send(packet(2222))
            got(direct, packet(2222))
            assertFalse(r.accepts(packet(reply = true), 29, direct))
            assertFalse(r.accepts(packet(2222, true), 29, vpn))
            assertTrue(r.accepts(packet(2222, true), 29, direct))
            assertTrue(r.accepts(packet(reply = true), 29, vpn))
        }
    }

    @Test fun unknownSynIsDroppedImmediatelyAndOnlyAKernelRetransmissionCanRetry() {
        router { _, _, _ -> if (calls.incrementAndGet() == 2) 10001 else -1 }.use { r ->
            val syn = packet(flags = 2)
            r.send(syn)
            assertEquals(1, calls.get())
            assertEquals(1L, r.discarded)
            assertEquals(1L, r.unresolved)
            r.send(packet(flags = 16))
            r.dropped(2)
            r.send(syn.copyOf())
            got(vpn, syn)
            r.send(packet(flags = 2, seq = 2))
            r.dropped(3)
            assertEquals(3, calls.get())
            assertEquals(2L, r.unresolved)
            assertFalse(r.accepts(packet(reply = true, flags = 18), 40, vpn))
        }
    }

    @Test fun payloadSynCannotInheritTheNextOwnersDirectRoute() {
        table.update(RouteRef(1, 3), false)
        val synFromX = packet(flags = 2, seq = 8501).copyOf(44).also {
            ByteBuffer.wrap(it).putShort(2, it.size.toShort()).putInt(40, 0x58585858)
        }
        // Control: X is blocked while its VPN route is unavailable.
        router().use { r ->
            r.send(synFromX)
            r.dropped()
        }
        // X has closed its socket. A later lookup of the tuple would find Y.
        val lookups = AtomicInteger()
        router { _, _, _ -> if (lookups.incrementAndGet() == 1) -1 else 10003 }.use { r ->
            r.send(synFromX)
            r.dropped()
            assertEquals(1, lookups.get())
            assertEquals(1L, r.unresolved)
            val synFromY = packet(flags = 2, seq = 9201)
            r.send(synFromY)
            got(direct, synFromY)
            assertEquals(2, lookups.get())
            assertEquals(1L, r.discarded)
        }
    }

    @Test fun newSynOwnerAndEpochAreCapturedOnTheReaderBeforeQueueing() {
        val reader = Thread.currentThread()
        val newer = RouteRef(1, 4)
        router { _, _, _ ->
            assertSame(reader, Thread.currentThread())
            if (calls.incrementAndGet() == 1) {
                table.update(RouteRef(1, 3), false)
                table.update(newer, true)
            }
            10001
        }.use { r ->
            val syn = packet(flags = 2)
            r.send(syn)
            assertEquals(1, calls.get())
            r.dropped()
            r.send(syn.copyOf())
            got(newer, syn)
            assertEquals(2, calls.get())
        }
    }

    @Test fun unknownUdpCannotBeRetriedUnderAnotherAppsUid() {
        table.update(RouteRef(1, 3), false)
        router { _, _, _ -> if (calls.incrementAndGet() == 1) -1 else 10003 }.use { r ->
            r.send(packet().apply { this[28] = 42 })
            r.dropped()
            assertEquals(1, calls.get())
            assertEquals(1, r.unresolved)
            r.send(packet())
            got(direct, packet())
        }
    }

    @Test fun udpOwnerIsCapturedBeforeWaitingBehindOtherWork() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        table.update(RouteRef(1, 3), false)
        val blocker = packet(port = 5678, flags = 2)
        router(accept = {
            entered.countDown()
            resume.await(3, SECONDS)
        }) { _, local, _ -> if (local.port == 5678) 10003 else owner.get() }.use { r ->
            r.send(blocker)
            assertTrue(entered.await(2, SECONDS))
            try {
                r.send(packet().apply { this[28] = 42 })
                owner.set(10003)
            } finally {
                resume.countDown()
            }
            got(direct, blocker)
            r.dropped()
        }
    }

    @Test fun routeEpochIsCapturedBeforeSynchronousUdpLookup() {
        router { _, _, _ ->
            table.update(RouteRef(1, 3), false)
            table.update(RouteRef(1, 4), true)
            10001
        }.use { r ->
            r.send(packet())
            r.dropped()
        }
    }

    @Test fun synchronousSynLookupDoesNotHoldTheEstablishedTcpWriterLock() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val syn = packet(flags = 2)
        val blocker = packet(port = 5678, flags = 2)
        val ack = packet(flags = 16, seq = 2)
        router { _, local, _ ->
            if (local.port == 5678) {
                entered.countDown()
                check(resume.await(3, SECONDS))
            }
            10001
        }.use { r ->
            r.send(syn)
            got(vpn, syn)
            val reader = kotlin.concurrent.thread { r.send(blocker) }
            try {
                assertTrue(entered.await(2, SECONDS))
                r.send(ack)
                got(vpn, ack)
            } finally {
                resume.countDown()
                reader.join(2_000)
            }
            assertFalse(reader.isAlive)
            got(vpn, blocker)
        }
    }

    @Test fun pendingCopyIsExactAndNoPacketCrossesAStateChange() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        router(accept = { entered.countDown(); resume.await(2, SECONDS) }).use { r ->
            val data = packet().copyOf(1500)
            r.submit(data, 29)
            assertTrue(entered.await(2, SECONDS))
            data.fill(0)
            table.update(RouteRef(1, 3), false)
            r.send(packet(2222))
            table.update(RouteRef(1, 4), true)
            resume.countDown()
            r.dropped(2)
            // A previously admitted UDP tuple stays pinned to its old epoch.
            packet(3333).copyInto(data)
            r.submit(data, 29)
            data.fill(0)
            got(RouteRef(1, 4), packet(3333))
        }
    }

    @Test fun policyRecheckBlocksNewPacketsRepliesAndThePendingWrite() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val writes = AtomicInteger()
        val syn = packet(flags = 2)
        val ack = packet(flags = 16)
        val reply = packet(reply = true, flags = 16)
        router(accept = {
            if (writes.incrementAndGet() == 2) {
                entered.countDown()
                check(resume.await(3, SECONDS))
            }
            true
        }).use { r ->
            r.send(syn)
            got(vpn, syn)
            r.send(ack)
            try {
                assertTrue(entered.await(2, SECONDS))
                assertTrue(policy.revalidate {
                    assertFalse(r.accepts(reply, reply.size, vpn))
                    r.send(packet(2222))
                    assertEquals(1, calls.get())
                    resume.countDown()
                    r.dropped(2)
                    policy
                })
            } finally {
                resume.countDown()
            }
            r.send(ack)
            got(vpn, ack)
            assertTrue(r.accepts(reply, reply.size, vpn))
            assertEquals(1, calls.get())
        }
    }

    @Test fun invalidatingPolicyDuringUdpReplyLookupPreventsDelivery() {
        router { _, _, _ ->
            if (calls.incrementAndGet() == 2) policy.invalidate()
            10001
        }.use { r ->
            r.send(packet())
            got(vpn, packet())
            assertFalse(r.accepts(packet(reply = true), 29, vpn))
            assertEquals(2, calls.get())
        }
    }

    @Test fun udpOverflowAndExpiredWorkAreBounded() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        router(accept = { entered.countDown(); resume.await(2, SECONDS) }).use { r ->
            r.send(packet())
            assertTrue(entered.await(2, SECONDS))
            repeat(99) { r.send(packet()) }
            r.send(packet(3333))
            time.set(100_000_000L)
            resume.countDown()
            r.dropped(101)
            r.send(packet())
            got(vpn, packet())
        }
    }

    private fun datagram(at: Int, port: Int = 1111) = packet(port).apply { this[28] = at.toByte() }

    // Stall a different flow so all datagrams arrive before
    // the first can be written. The blocked write itself always fails.
    private fun udpBurst(
        ref: RouteRef = vpn,
        established: Boolean = true,
        burstCount: Int = 9,
        beforeRelease: (FlowClassifier) -> Unit = {},
        checkResult: (FlowClassifier) -> Unit
    ) {
        owner.set(if (ref == vpn) 10001 else 10003)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val writes = AtomicInteger()
        router(accept = {
            if (writes.incrementAndGet() == (if (established) 2 else 1)) {
                entered.countDown()
                check(resume.await(3, SECONDS))
                false
            } else true
        }) { _, local, _ ->
            if (local.port == 3333) (if (ref == vpn) 10003 else 10001) else owner.get()
        }.use { r ->
            if (established) {
                r.send(packet())
                got(ref, packet())
            }
            r.send(packet(3333))
            assertTrue(entered.await(2, SECONDS))
            try {
                repeat(burstCount) { r.send(datagram(it)) }
                time.set(2_000_000L)
                beforeRelease(r)
            } finally {
                resume.countDown()
            }
            checkResult(r)
        }
    }

    private fun checkUdpBurst(ref: RouteRef, established: Boolean) {
        for (count in listOf(8, 9, 16, 17, 32, 33)) {
            val before = table.metrics.toPeer(ref).sample()
            udpBurst(ref, established, count) { r ->
                val admitted = minOf(count, if (established) 32 else 8)
                repeat(admitted) { got(ref, datagram(it)) }
                r.dropped(1L + count - admitted)
                val stats = table.metrics.toPeer(ref).sample()
                assertEquals(admitted, stats.peak)
                assertEquals((count - admitted).toLong(), stats.overflow - before.overflow)
                assertEquals(if (established) 0L else (count - admitted).toLong(), stats.limited - before.limited)
                assertEquals(count.toLong() + (if (established) 1 else 0),
                    stats.udpOwner.time.count - before.udpOwner.time.count)
                assertEquals(0L, stats.expired)
                assertTrue(r.accepts(packet(reply = true), 29, ref))
            }
            val key = checkNotNull(FlowKey.parse(packet(), 29))
            table.flows.current(key)?.let { table.flows.remove(key, it) }
        }
    }

    @Test fun vpnUdpBorrowsOnlyWithAnEstablishedFlow() = checkUdpBurst(vpn, true)
    @Test fun directUdpBorrowsOnlyWithAnEstablishedFlow() = checkUdpBurst(direct, true)
    @Test fun newVpnUdpOverflowRetainsVerifiedPrefix() = checkUdpBurst(vpn, false)
    @Test fun newDirectUdpOverflowRetainsVerifiedPrefix() = checkUdpBurst(direct, false)

    @Test fun newUdpBurstCannotSurvivePortReassignment() {
        udpBurst(established = false, beforeRelease = {
            owner.set(10003)
            it.send(packet())
        }) { it.dropped(11) }
    }

    @Test fun udpBurstCannotSurvivePortReassignment() {
        udpBurst(burstCount = 32, beforeRelease = {
            owner.set(10003)
            it.send(packet())
        }) { it.dropped(34) }
    }

    @Test fun udpBurstCannotSurviveRevocationAndReapproval() {
        udpBurst(burstCount = 32, beforeRelease = {
            table.update(RouteRef(1, 3), false)
            table.update(RouteRef(1, 4), true)
        }) { it.dropped(33) }
    }

    @Test fun udpBurstCannotSurvivePolicyInvalidation() {
        udpBurst(burstCount = 32, beforeRelease = { policy.invalidate() }) { it.dropped(33) }
    }

    @Test fun anEditCannotExtendTheOriginalDeadlineOfAnUnchangedVpnQueue() {
        udpBurst(burstCount = 32, beforeRelease = { r ->
            assertTrue(r.updatePolicy(bothSelected()))
            time.set(100_000_000L)
        }) { r ->
            r.dropped(33)
            assertEquals(32L, table.metrics.toPeer(vpn).sample().expired)
        }
    }

    @Test fun sameUidAndRouteWithDifferentAppIdentityRetiresTheOldQueue() {
        udpBurst(burstCount = 32, beforeRelease = { r ->
            val identity = RouteAppIdentity(10001, setOf("new-signer"))
            assertTrue(r.updatePolicy(RoutePolicy(mapOf(10001 to APP_VPN_KEY, 10002 to "extra"),
                mapOf("new.app" to identity))))
        }) { r ->
            r.dropped(33)
            assertFalse(r.accepts(packet(reply = true), 29, vpn))
        }
    }

    @Test fun udpBurstCannotSurviveItsOriginalDeadline() {
        udpBurst(burstCount = 32, beforeRelease = { time.set(100_000_000L) }) { r ->
            r.dropped(33)
            val stats = table.metrics.toPeer(vpn).sample()
            assertEquals(0L, stats.overflow)
            assertEquals(32L, stats.expired)
        }
    }

    @Test fun readerReusesAddressesButAlwaysRequestsAFreshUdpOwner() {
        val calls = mutableListOf<Pair<InetSocketAddress, InetSocketAddress>>()
        router { _, local, remote ->
            calls.add(local to remote)
            owner.get()
        }.use { r ->
            repeat(2) {
                r.send(packet())
                got(vpn, packet())
                assertTrue(r.accepts(packet(reply = true), 29, vpn))
            }
            assertSame(calls[0].first, calls[2].first)
            assertSame(calls[0].second, calls[2].second)
            assertSame(calls[1].first, calls[3].first)
            assertSame(calls[1].second, calls[3].second)
            r.send(packet(2222))
            got(vpn, packet(2222))
            assertEquals(2222, calls[4].first.port)
            owner.set(10003)
            assertFalse(r.accepts(packet(reply = true), 29, vpn))
            assertEquals(6, calls.size)
            val metrics = table.metrics.sample().vpn
            assertEquals(3L, metrics.toPeer.owner.count)
            assertEquals(3L, metrics.fromPeer.owner.count)
            assertEquals(1L, metrics.fromPeer.rejected)
        }
    }

    @Test fun busyWriterKeepsOnePacketPerFlowTurnAndOriginalPacketOrder() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val blocker = packet(3333)
        router(accept = {
            entered.countDown()
            resume.await(3, SECONDS)
        }).use { r ->
            r.send(blocker)
            assertTrue(entered.await(2, SECONDS))
            try {
                for (port in 4000..4005) repeat(8) { r.send(datagram(it, port)) }
            } finally {
                resume.countDown()
            }
            got(vpn, blocker)
            repeat(8) { for (port in 4000..4005) got(vpn, datagram(it, port)) }
            r.send(packet())
            got(vpn, packet())
            assertEquals(0L, r.discarded)
        }
    }

    @Test fun establishedTcpSurvivesSeventeenthQueuedAck() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val syn = packet(flags = 2)
        val ack = packet(flags = 16, seq = 2)
        val writes = AtomicInteger()
        router(accept = {
            if (writes.incrementAndGet() == 3) {
                entered.countDown()
                check(resume.await(3, SECONDS))
            }
            true
        }).use { r ->
            r.send(syn)
            got(vpn, syn)
            assertTrue(r.accepts(packet(reply = true, flags = 18), 40, vpn))
            r.send(ack)
            got(vpn, ack)
            r.send(ack)
            assertTrue(entered.await(2, SECONDS))
            try {
                repeat(16) { r.send(ack) }
                assertEquals(1L, r.discarded)
            } finally {
                resume.countDown()
            }
            repeat(16) { got(vpn, ack) }
            r.send(ack)
            got(vpn, ack)
            assertTrue(r.accepts(packet(reply = true, flags = 16), 40, vpn))
            assertEquals(1, calls.get())
        }
    }

    @Test fun replacementSynCanQueueWhileThePreviousWriteIsFinishing() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        router(accept = { entered.countDown(); resume.await(3, SECONDS) }).use { r ->
            r.send(packet(flags = 2))
            assertTrue(entered.await(2, SECONDS))
            val replacement = packet(flags = 2, seq = 300)
            try {
                owner.set(10003)
                r.send(replacement)
            } finally {
                resume.countDown()
            }
            got(direct, replacement)
            assertEquals(2, calls.get())
            assertEquals(1L, r.discarded)
            assertFalse(r.accepts(packet(reply = true, flags = 18), 40, vpn))
        }
    }

    @Test fun newSynAtCapacityCannotLeaveAnOldDirectRouteOpen() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val writes = AtomicInteger()
        router(accept = {
            if (writes.incrementAndGet() == 2) {
                entered.countDown()
                check(resume.await(3, SECONDS))
            }
            true
        }).use { r ->
            owner.set(10003)
            val syn = packet(flags = 2)
            val ack = packet(flags = 16)
            r.send(syn)
            got(direct, syn)
            r.send(ack)
            assertTrue(entered.await(2, SECONDS))
            try {
                repeat(7) { r.send(ack) }
                owner.set(10001)
                table.update(RouteRef(1, 3), false)
                r.send(packet(flags = 2, seq = 300))
                assertFalse(r.accepts(packet(reply = true, flags = 16), 40, direct))
            } finally {
                resume.countDown()
            }
            r.dropped(9)
            r.send(ack)
            r.dropped(10)
        }
    }

    @Test fun expiredWriteDoesNotForgetEstablishedTcp() {
        val syn = packet(flags = 2)
        val ack = packet(flags = 16, seq = 2)
        val writes = AtomicInteger()
        router(accept = {
            if (writes.incrementAndGet() == 3) time.addAndGet(100_000_001L)
            true
        }).use { r ->
            r.send(syn)
            got(vpn, syn)
            assertTrue(r.accepts(packet(reply = true, flags = 18), 40, vpn))
            r.send(ack)
            got(vpn, ack)
            r.send(ack)
            r.dropped()
            r.send(ack)
            got(vpn, ack)
            assertEquals(1, calls.get())
            assertTrue(r.accepts(packet(reply = true, flags = 16), 40, vpn))
        }
    }

    @Test fun udpHistoryDoesNotConsumeActiveTcpOrUdpCapacity() {
        var clock = 0L
        val metrics = RouteMetrics()
        val flows = RouteFlows(metrics = metrics) { clock }
        for (port in 10000 until 18192) {
            val p = packet(port)
            assertNotNull(flows.admit(FlowKey.parse(p, p.size)!!, p, vpn, 10001))
        }
        val extra = packet(20000)
        assertNull(flows.admit(FlowKey.parse(extra, extra.size)!!, extra, direct, 10003))
        assertEquals(1L, metrics.sample().sweeps.count)
        clock = 180_000
        val syn = packet(flags = 2)
        assertNotNull(flows.admit(FlowKey.parse(syn, syn.size)!!, syn, direct, 10003))
        val fresh = packet(20000)
        assertNotNull(flows.admit(FlowKey.parse(fresh, fresh.size)!!, fresh, direct, 10003))
        val reused = packet(10000)
        val key = FlowKey.parse(reused, reused.size)!!
        assertNull(flows.current(key))
        assertNull(flows.admit(key, reused, direct, 10003))
        assertNull(flows.admit(key, reused, vpn, 10001))
        val sample = metrics.sample()
        assertEquals(2L, sample.sweeps.count)
        assertTrue(sample.sweeps.p95Us > 0L)
        assertEquals(1L, sample.udpFull)
        assertEquals(0L, sample.tcpFull)
    }

    @Test fun retiredUdpTuplesCannotBeReassignedEvenWhenHistoryOverflows() {
        var clock = 0L
        val flows = RouteFlows { clock }
        val original = packet(port = 1234)
        val key = FlowKey.parse(original, original.size)!!
        assertNotNull(flows.admit(key, original, direct, 10003))
        for (base in listOf(10000, 20000)) {
            clock += 121_000
            repeat(8192) {
                val p = packet(port = base + it)
                assertNotNull(flows.admit(FlowKey.parse(p, p.size)!!, p, direct, 10003))
            }
        }
        clock += 121_000
        val fresh = packet(port = 30000)
        assertNotNull(flows.admit(FlowKey.parse(fresh, fresh.size)!!, fresh, direct, 10003))
        assertNull(flows.current(key))
        assertNull(flows.admit(key, original, direct, 10003))
        assertNull(flows.admit(key, original, direct, 10004))
        assertNull(flows.admit(key, original, vpn, 10001))
        val syn = packet(port = 1234, flags = 2)
        assertNotNull(flows.admit(FlowKey.parse(syn, syn.size)!!, syn, vpn, 10001))
        assertNotNull(RouteFlows().admit(key, original, direct, 10004))
    }

    @Test fun ownerChangeOnABlockedRouteStillQuarantinesUdpHistory() {
        router().use { r ->
            owner.set(10003)
            r.send(packet())
            got(direct, packet())
            table.update(RouteRef(1, 3), false)
            owner.set(10001)
            r.send(packet())
            owner.set(10003)
            assertFalse(r.accepts(packet(reply = true), 29, direct))
            r.send(packet())
            r.dropped(2)
        }
    }

    @Test fun failedFirstUdpWriteKeepsHistoryButCannotAuthorizeReplies() {
        val writes = AtomicInteger()
        router(accept = { writes.incrementAndGet() != 1 }).use { r ->
            r.send(packet())
            r.dropped()
            assertFalse(r.accepts(packet(reply = true), 29, vpn))
            owner.set(10003)
            r.send(packet())
            r.dropped(2)
            assertFalse(r.accepts(packet(reply = true), 29, direct))
        }
    }

    @Test fun providerKeepsQuarantinedUdpTupleBlockedOnBothRoutes() {
        val flows = RouteFlows()
        val data = packet()
        val key = FlowKey.parse(data, data.size)!!
        assertNotNull(flows.admit(key, data, direct, -1))
        repeat(2) { assertNull(flows.admit(key, data, vpn, -1)) }
        assertNull(flows.admit(key, data, direct, -1))
        assertNull(flows.current(key))
    }

    @Test fun refusedResetCannotLeaveAnEstablishedConnectionOpen() {
        val syn = packet(flags = 2)
        val ack = packet(flags = 16)
        val writes = AtomicInteger()
        router(accept = { writes.incrementAndGet() != 2 }).use { r ->
            r.send(syn)
            got(vpn, syn)
            r.send(packet(flags = 4))
            r.dropped()
            r.send(ack)
            r.dropped(2)
            assertFalse(r.accepts(packet(reply = true, flags = 16), 40, vpn))
        }
    }

    @Test fun udpRechecksRepliesAndQuarantinesPortAfterOwnerChange() {
        router().use { r ->
            r.send(packet())
            got(vpn, packet())
            owner.set(10003)
            assertFalse(r.accepts(packet(reply = true), 29, vpn))
            r.send(packet())
            r.dropped()
            owner.set(10001)
            r.send(packet())
            r.dropped(2)
            assertEquals(4, calls.get())
        }
    }

    @Test fun failedWritesAndInvalidLookupsRetainPreviousUdpOwner() {
        router(accept = { calls.get() != 2 }).use { r ->
            r.send(packet())
            got(vpn, packet())
            r.send(packet())
            r.dropped()
            owner.set(-1)
            r.send(packet())
            r.dropped(2)
            owner.set(10003)
            r.send(packet())
            r.dropped(3)
            assertFalse(r.accepts(packet(reply = true), 29, vpn))
        }
    }

    @Test fun tcpSynPinsOwnerAndOnlyNewSynCanStartAfterReset() {
        router().use { r ->
            val syn = packet(flags = 2)
            val ack = packet(flags = 16)
            repeat(2) { r.send(syn); got(vpn, syn) }
            r.send(ack)
            got(vpn, ack)
            assertEquals(1, calls.get())
            assertTrue(r.accepts(packet(reply = true, flags = 4), 40, vpn))
            r.send(ack)
            r.dropped()
            owner.set(10002)
            r.send(syn)
            got(third, syn)
            assertEquals(2, calls.get())
            r.send(packet())
            r.dropped(2) // extra only grants TCP
        }
    }

    @Test fun blockedNewSynCannotInheritAnEarlierDirectConnection() {
        router().use { r ->
            val syn = packet(flags = 2)
            owner.set(10003)
            r.send(syn)
            got(direct, syn)
            owner.set(10001)
            table.update(RouteRef(1, 3), false)
            r.send(packet(flags = 2, seq = 2))
            r.send(packet(flags = 16, seq = 3))
            r.dropped(2)
            assertFalse(r.accepts(packet(reply = true, flags = 16), 40, direct))
        }
    }

    @Test fun permissionLossStopsTheSession() {
        for (first in listOf(packet(), packet(flags = 2))) {
            router { _, _, _ -> throw SecurityException() }.use { r ->
                r.send(first)
                assertEquals(Fault.VPN_READ, errors.poll(2, SECONDS))
                r.send(packet())
                assertTrue(sent.isEmpty())
            }
        }
    }

    @Test fun tcpHalfCloseAndSessionScopedUdpTombstone() {
        var now = 0L
        val flows = RouteFlows { now }
        val syn = packet(flags = 2)
        val key = checkNotNull(FlowKey.parse(syn, syn.size))
        val binding = checkNotNull(flows.admit(key, syn, vpn, 10001))
        flows.observe(key, binding, packet(flags = 17), false)
        now += 6000
        assertSame(binding, flows.current(key))
        flows.observe(key, binding, packet(reply = true, flags = 17), true)
        now += 6000
        assertNull(flows.current(key))
        val udp = checkNotNull(FlowKey.parse(packet(), 29))
        assertNotNull(flows.admit(udp, packet(), vpn, 10001))
        now += 121_000
        assertNull(flows.current(udp))
        assertNull(flows.admit(udp, packet(), direct, 10003))
        assertNotNull(RouteFlows().admit(udp, packet(), direct, 10003))
    }

    @Test fun directRetryRequiresTheSameTcpBindingAndActivePolicy() {
        router().use { r ->
            owner.set(10003)
            val syn = packet(flags = 2)
            val reply = packet(flags = 18, reply = true)
            r.send(syn)
            got(direct, syn)
            lateinit var first: RouteFlows.Binding
            assertTrue(r.accepts(reply, 40, direct) { first = it; true })
            assertTrue(r.canRetry(reply, 40, first))
            val next = packet(flags = 2, seq = 7)
            r.send(next)
            got(direct, next)
            assertFalse(r.canRetry(reply, 40, first))
            lateinit var second: RouteFlows.Binding
            assertTrue(r.accepts(reply, 40, direct) { second = it; true })
            policy.invalidate()
            assertFalse(r.canRetry(reply, 40, second))
        }
    }

    @Test fun pendingResetCannotEraseAReplacementSyn() {
        owner.set(10003)
        router().use { r ->
            val syn = packet(flags = 2)
            r.send(syn)
            got(direct, syn)
            val reset = packet(reply = true, flags = 0x14)
            assertTrue(r.accepts(reset, 40, direct) { binding ->
                assertTrue(r.canRetry(reset, 40, binding))
                val replacement = packet(flags = 2, seq = 70)
                r.send(replacement)
                got(direct, replacement)
                assertFalse(r.canRetry(reset, 40, binding))
                true
            })
            assertTrue(r.accepts(reset, 40, direct))
            assertFalse(r.accepts(reset, 40, direct))
        }
    }

    @Test fun intermittentOwnerFailuresDropOnlyTheAffectedPacketOrReply() {
        val errorsAt = setOf(1, 2, 4, 5)
        router { _, _, _ ->
            if (calls.incrementAndGet() in errorsAt) throw IllegalStateException()
            10001
        }.use { r ->
            r.send(packet(flags = 2))
            r.send(datagram(1))
            r.dropped(2)
            r.send(datagram(2))
            got(vpn, datagram(2))
            repeat(2) { assertFalse(r.accepts(packet(reply = true), 29, vpn)) }
            assertTrue(r.accepts(packet(reply = true), 29, vpn))
            r.send(packet(flags = 2))
            got(vpn, packet(flags = 2))
            assertEquals(7, calls.get())
            assertEquals(4L, r.lookupErrors)
            assertEquals(2L, r.unresolved)
            assertEquals(2L, table.metrics.fromPeer(vpn).sample().rejected)
        }
    }

    @Test fun threeSuccessiveLookupExceptionsCancelPendingWorkAndParkOnce() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        router(accept = {
            entered.countDown()
            try {
                released.await(3, SECONDS)
            } finally {
                resumed.countDown()
            }
        }) { _, _, _ ->
            if (calls.incrementAndGet() > 1) throw IllegalStateException()
            10001
        }.use { r ->
            r.send(packet())
            try {
                assertTrue(entered.await(2, SECONDS))
                repeat(2) { r.send(packet(2222)) }
                assertTrue(errors.isEmpty())
                r.send(packet(3333, flags = 2))
                assertEquals(Fault.ROUTE_POLICY, errors.poll(2, SECONDS))
                assertEquals(3L, r.lookupErrors)
            } finally {
                released.countDown()
            }
            assertTrue(resumed.await(2, SECONDS))
            assertFalse(r.accepts(packet(reply = true), 29, vpn))
            assertFalse(r.updatePolicy(replacement()))
            r.send(packet())
            assertEquals(4, calls.get())
            assertTrue(errors.isEmpty())
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun udpReplyPermissionLossIsImmediatelyTerminal() {
        router { _, _, _ ->
            if (calls.incrementAndGet() > 1) throw SecurityException()
            10001
        }.use { r ->
            r.send(packet())
            got(vpn, packet())
            assertFalse(r.accepts(packet(reply = true), 29, vpn))
            assertEquals(Fault.VPN_READ, errors.poll(2, SECONDS))
            assertEquals(0L, r.lookupErrors)
        }
    }

    private fun replacement() = RoutePolicy(mapOf(10003 to APP_VPN_KEY, 10002 to "extra"))

    @Test fun onlyChangedUidsLoseTheirTcpBindingsAndUdpReplies() {
        val both = RoutePolicy(mapOf(10001 to APP_VPN_KEY, 10003 to APP_VPN_KEY, 10002 to "extra"))
        val byPort = mapOf(1111 to 10001, 2222 to 10003, 3333 to 10004)
        router { _, local, _ -> byPort.getValue(local.port) }.use { r ->
            val kept = mutableMapOf<Int, RouteFlows.Binding>()
            for (port in byPort.keys) {
                val ref = if (port == 1111) vpn else direct
                r.send(packet(port, flags = 2))
                got(ref, packet(port, flags = 2))
                assertTrue(r.accepts(packet(port, true, 18), 40, ref) { kept[port] = it; true })
                r.send(packet(port))
                got(ref, packet(port))
            }
            assertFalse(r.updatePolicy(RoutePolicy(emptyMap())))
            assertFalse(r.updatePolicy(replacement().apply { invalidate() }))
            assertTrue(policy.usable)
            assertTrue(r.updatePolicy(both))
            assertFalse(policy.usable)
            for (port in listOf(1111, 3333)) {
                val ref = if (port == 1111) vpn else direct
                assertTrue(r.canRetry(packet(port, true, 16), 40, kept.getValue(port)))
                assertTrue(r.accepts(packet(port, true), 29, ref))
                r.send(packet(port, flags = 16))
                got(ref, packet(port, flags = 16))
            }
            assertFalse(r.canRetry(packet(2222, true, 16), 40, kept.getValue(2222)))
            assertFalse(r.accepts(packet(2222, true, 16), 40, direct))
            assertFalse(r.accepts(packet(2222, true), 29, direct))
            r.send(packet(2222, flags = 16))
            r.send(packet(2222, flags = 2))
            r.send(packet(2222))
            r.dropped(3)
            r.send(packet(2222, flags = 2, seq = 9))
            got(vpn, packet(2222, flags = 2, seq = 9))
            assertTrue(r.updatePolicy(replacement()))
            assertFalse(r.canRetry(packet(1111, true, 16), 40, kept.getValue(1111)))
            assertFalse(r.accepts(packet(1111, true), 29, vpn))
            assertTrue(r.accepts(packet(2222, true, 16), 40, vpn))
            r.send(packet(1111, flags = 2, seq = 8))
            got(direct, packet(1111, flags = 2, seq = 8))
            r.send(packet(1111))
            r.dropped(4)
        }
    }

    @Test fun policyUpdateDuringLookupRejectsOriginalSubmissionAndReply() {
        lateinit var classifier: FlowClassifier
        router { _, _, _ ->
            when (calls.incrementAndGet()) {
                1 -> check(classifier.updatePolicy(replacement()))
                3 -> check(classifier.updatePolicy(RoutePolicy(mapOf(10001 to APP_VPN_KEY, 10002 to "extra"))))
            }
            10001
        }.use { r ->
            classifier = r
            r.send(datagram(1))
            r.dropped()
            r.send(datagram(2))
            got(direct, datagram(2))
            assertFalse(r.accepts(packet(reply = true), 29, direct))
            r.send(packet(2222))
            got(vpn, packet(2222))
        }
    }

    @Test fun policyEditPreservesAnUnchangedDirectQueueAcrossAnInFlightHandoff() {
        val sentFirst = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val first = packet(3333)
        FlowClassifier(ReceiverRoutes(policy, { _, _, _ -> 10004 }), table, { data, ref, current ->
            if (!current()) false else {
                sent.offer(ref to data)
                if (data.contentEquals(first)) {
                    sentFirst.countDown()
                    check(resume.await(3, SECONDS))
                }
                true
            }
        }, { fault, _ -> errors.add(fault) }, time::get).use { r ->
            r.send(first)
            try {
                assertTrue(sentFirst.await(2, SECONDS))
                got(direct, first)
                r.send(datagram(1, 3333))
                assertTrue(r.updatePolicy(replacement()))
                r.send(datagram(2, 3333))
            } finally {
                resume.countDown()
            }
            got(direct, datagram(1, 3333))
            got(direct, datagram(2, 3333))
            assertEquals(0L, r.discarded)
            assertEquals(0L, table.metrics.toPeer(direct).sample().rejected)
        }
    }

    private fun bothSelected() = RoutePolicy(mapOf(10001 to APP_VPN_KEY, 10003 to APP_VPN_KEY, 10002 to "extra"))

    @Test fun repeatedEditsKeepUnchangedVpnTcpAndUdpButNeverForwardAMovedOwnersQueue() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        router(accept = {
            if (calls.incrementAndGet() != 2) true else {
                entered.countDown()
                resume.await(3, SECONDS)
            }
        }) { _, local, _ -> if (local.port == 3333) 10003 else 10001 }.use { r ->
            val syn = packet(flags = 2)
            val first = packet(flags = 16, seq = 2)
            val second = packet(flags = 16, seq = 3)
            r.send(syn)
            got(vpn, syn)
            r.send(first)
            try {
                assertTrue(entered.await(2, SECONDS))
                r.send(second)
                r.send(datagram(1, 2222))
                r.send(datagram(2, 3333))
                assertTrue(r.updatePolicy(bothSelected()))
                assertTrue(r.updatePolicy(RoutePolicy(mapOf(10001 to APP_VPN_KEY, 10002 to "extra"))))
                r.send(datagram(3, 2222))
            } finally { resume.countDown() }
            got(vpn, first)
            got(vpn, datagram(1, 2222))
            got(vpn, second)
            got(vpn, datagram(3, 2222))
            r.dropped()
        }
    }

    @Test fun policyChangeCancelsInFlightAndQueuedPacketsWithoutLosingTheNextTurn() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        router(accept = { entered.countDown(); resume.await(3, SECONDS) }).use { r ->
            r.send(packet(3333))
            try {
                assertTrue(entered.await(2, SECONDS))
                repeat(8) { r.send(datagram(it)) }
                assertTrue(r.updatePolicy(replacement()))
                r.send(datagram(9))
            } finally {
                resume.countDown()
            }
            got(direct, datagram(9))
            r.dropped(9)
        }
    }

    @Test fun editingDuringSynAckDeliveryResetsAtTheCommittedReceiveSequence() {
        val notices = LinkedBlockingQueue<ByteArray>()
        FlowClassifier(ReceiverRoutes(policy, { _, _, _ -> 10001 }), table,
            { bytes, ref, current -> current() && sent.offer(ref to bytes) },
            { fault, _ -> errors.offer(fault) }, time::get,
            resets = PolicyResets { notices.offer(it) }).use { r ->
            r.send(packet(flags = 2))
            got(vpn, packet(flags = 2))
            assertTrue(r.accepts(packet(reply = true, flags = 18, seq = 200), 40, vpn) {
                // Android saw the SYN-ACK, but observe() has not run yet.
                assertTrue(r.updatePolicy(replacement()))
                true
            })
            val reset = checkNotNull(notices.poll(2, SECONDS))
            assertEquals(4, reset[33].toInt())
            assertEquals(201, ByteBuffer.wrap(reset).getInt(24))
            assertTrue(errors.isEmpty())
        }
    }

    @Test fun onlyAnExactVpnAbortFollowingFailedTunDeliveryUsesTheContiguousSequence() {
        val resets = PolicyResets { error("Unexpected queued policy reset") }
        FlowClassifier(ReceiverRoutes(policy, { _, _, _ -> owner.get() }),
            table, { bytes, ref, current -> current() && sent.offer(ref to bytes) },
            { fault, _ -> errors.offer(fault) }, time::get, resets = resets).use { r ->
            fun exchange(port: Int, ref: RouteRef = vpn, dropped: Boolean = true,
                         retry: Boolean = false, ack: Int = 100, end: Int = 50, corrected: Boolean = false) {
                owner.set(if (ref == vpn) 10001 else 10003)
                val syn = packet(port, flags = 2, seq = 99)
                r.send(syn)
                got(ref, syn)
                fun reply(flags: Int, seq: Int, n: Int = 40) =
                    packet(port, reply = true, flags = flags, seq = seq).copyOf(n).also {
                        ByteBuffer.wrap(it).putShort(2, n.toShort()).putInt(28, 100)
                    }
                assertTrue(r.accepts(reply(18, -51), 40, ref))
                val request = packet(port, flags = 16, seq = 100).also { ByteBuffer.wrap(it).putInt(28, -50) }
                r.send(request)
                got(ref, request)
                val data = reply(24, -50, 140) // 100 bytes across sequence wrap
                assertTrue(r.accepts(data, 140, ref) { !dropped })
                if (retry) assertTrue(r.accepts(data, 140, ref))
                val reset = reply(20, end).also { ByteBuffer.wrap(it).putInt(28, ack) }
                val original = reset.clone()
                var committed = false
                assertTrue(r.accepts(reset, 40, ref) {
                    if (corrected) {
                        assertEquals(-50, ByteBuffer.wrap(reset).getInt(24))
                        assertEquals(4, reset[33].toInt())
                        assertEquals(FlowKey.parse(syn, 40), FlowKey.parse(reset, 40, reply = true))
                    } else assertArrayEquals(original, reset)
                    committed = true
                    true
                })
                assertTrue(committed)
                assertNull(table.flows.current(checkNotNull(FlowKey.parse(syn, 40))))
            }
            exchange(1111, corrected = true)
            exchange(1112, direct)
            exchange(1113, dropped = false)
            exchange(1114, retry = true)
            exchange(1115, ack = 99)
            exchange(1116, end = 51)
        }
    }

    @Test fun withdrawnVpnResetsOnlyLocalSocketAtContiguousSequenceAndRetriesBusyTun() {
        val notices = LinkedBlockingQueue<ByteArray>()
        val attempts = AtomicInteger()
        val retry = CodedTunRetry({ false }, { 0L }) {}
        val resets = PolicyResets(retry) { bytes ->
            attempts.incrementAndGet() > 1 && notices.offer(bytes)
        }
        FlowClassifier(ReceiverRoutes(policy, { _, local, _ -> if (local.port == 1111) 10001 else 10003 }),
            table, { bytes, ref, current -> current() && sent.offer(ref to bytes) },
            { fault, _ -> errors.offer(fault) }, time::get, resets = resets).use { r ->
            r.send(packet(flags = 2))
            got(vpn, packet(flags = 2))
            r.send(packet(2222, flags = 2))
            got(direct, packet(2222, flags = 2))
            assertTrue(r.accepts(packet(reply = true, flags = 18, seq = 100), 40, vpn))
            fun data(seq: Int) = packet(reply = true, flags = 24, seq = seq).copyOf(50).also {
                ByteBuffer.wrap(it).putShort(2, 50)
            }
            // The first ten bytes never reached Android. A segment beyond
            // the gap cannot be used as the RST sequence either.
            assertTrue(r.accepts(data(101), 50, vpn) { false })
            assertTrue(r.accepts(data(111), 50, vpn))
            val ack = packet(flags = 16, seq = 2).also { ByteBuffer.wrap(it).putInt(28, 101) }
            r.send(ack)
            got(vpn, ack)
            val blocked = RouteRef(1, 3)
            assertTrue(table.update(blocked, false))
            r.routeChanged(blocked)
            val reset = checkNotNull(notices.poll(2, SECONDS))
            assertEquals(2, attempts.get())
            assertEquals(4, reset[33].toInt())
            assertEquals(101, ByteBuffer.wrap(reset).getInt(24))
            assertEquals(1111, FlowKey.parse(reset, 40, reply = true)?.localPort)
            assertFalse(r.accepts(data(101), 50, vpn))
            val newer = RouteRef(1, 4)
            assertTrue(table.update(newer, true))
            r.routeChanged(newer)
            r.send(packet(2222, flags = 16))
            got(direct, packet(2222, flags = 16))
            val fresh = packet(flags = 2, seq = 1000)
            r.send(fresh)
            got(newer, fresh)
            assertEquals(2, attempts.get())
            assertTrue(notices.isEmpty())
        }
    }

    @Test fun replacementSynDuringResetWaitCancelsTheRetryBeforeAdmission() {
        val attempts = AtomicInteger()
        val next = RouteRef(1, 3)
        val fresh = packet(flags = 2, seq = 11)
        lateinit var router: FlowClassifier
        val retry = CodedTunRetry({ false }, { 0L }) { router.send(fresh) }
        val resets = PolicyResets(retry) { attempts.incrementAndGet(); false }
        router = FlowClassifier(ReceiverRoutes(policy, { _, _, _ -> 10001 }), table,
            { bytes, ref, current -> current() && sent.offer(ref to bytes) },
            { fault, _ -> errors.offer(fault) }, time::get, resets = resets)
        router.use { r ->
            r.send(packet(flags = 2))
            got(vpn, packet(flags = 2))
            // A new READY can supersede the old epoch without a BLOCKED.
            assertTrue(table.update(next, true))
            r.routeChanged(next)
            got(next, fresh)
            assertEquals(1, attempts.get())
            assertTrue(r.accepts(packet(reply = true, flags = 18), 40, next))
        }
    }

    @Test fun vpnRetryRequiresExactActiveTcpAndIsDeniedAfterReapproval() {
        router().use { r ->
            r.send(packet(flags = 2))
            got(vpn, packet(flags = 2))
            val reply = packet(reply = true, flags = 18)
            lateinit var first: RouteFlows.Binding
            assertTrue(r.accepts(reply, 40, vpn) { first = it; true })
            assertTrue(r.canRetry(reply, 40, first))
            assertFalse(r.canRetry(packet(reply = true), 29, first))
            table.update(RouteRef(1, 3), false)
            table.update(RouteRef(1, 4), true)
            assertFalse(r.canRetry(reply, 40, first))
            r.send(packet(flags = 2, seq = 8))
            got(RouteRef(1, 4), packet(flags = 2, seq = 8))
            assertFalse(r.canRetry(reply, 40, first))
        }
    }

    @Test fun expiredLookupUsesNoQueueSlotAndTheNextPacketCanStillProceed() {
        router { _, _, _ ->
            when (calls.incrementAndGet()) {
                1 -> time.addAndGet(100_000_000L)
                2 -> time.addAndGet(125_000_000L)
                else -> time.addAndGet(99_999_999L)
            }
            10001
        }.use { r ->
            r.send(packet())
            r.send(packet(flags = 2))
            val stats = table.metrics.toPeer(vpn).sample()
            assertEquals(2L, r.discarded)
            assertEquals(2L, stats.expired)
            assertEquals(0L, stats.overflow)
            assertEquals(0, stats.peak)
            assertEquals(0L, stats.wait.count)
            assertEquals(1L, stats.tcpOwner.time.count)
            assertEquals(1L, stats.udpOwner.time.count)
            assertFalse(r.accepts(packet(reply = true), 29, vpn))
            r.send(packet())
            got(vpn, packet())
            assertEquals(3, calls.get())
        }
    }

    @Test fun expiredOwnerChangeStillRetiresOldUdpAndReplacementSyn() {
        router { _, _, _ ->
            if (calls.incrementAndGet() > 2) {
                time.addAndGet(125_000_000L)
                10001
            } else 10003
        }.use { r ->
            val syn = packet(flags = 2)
            r.send(syn)
            got(direct, syn)
            r.send(packet())
            got(direct, packet())
            r.send(packet())
            r.send(packet(flags = 2, seq = 222))
            // A conflicting UDP owner is rejected even if the lookup finished late.
            assertEquals(1L, table.metrics.toPeer(vpn).sample().rejected)
            assertEquals(1L, table.metrics.toPeer(vpn).sample().expired)
            assertFalse(r.accepts(packet(reply = true), 29, direct))
            assertFalse(r.accepts(packet(reply = true, flags = 16), 40, direct))
            r.send(packet(flags = 16))
            r.dropped(3)
            assertEquals(4, calls.get())
        }
    }

    @Test fun expiredIngressResetRetiresTheBindingWithoutUsingTheWriter() {
        val syn = packet(flags = 2)
        val key = checkNotNull(FlowKey.parse(syn, syn.size))
        val binding = checkNotNull(table.flows.admit(key, syn, vpn, 10001))
        table.flows.observe(key, binding, syn, false)
        FlowClassifier(ReceiverRoutes(policy, { _, _, _ -> error("unexpected lookup") }), table,
            { _, _, _ -> error("expired packet reached writer") }, { fault, _ -> errors.add(fault) },
            { time.getAndAdd(100_000_000L) }).use { r ->
            r.send(packet(flags = 4))
            assertNull(table.flows.current(key))
            val stats = table.metrics.toPeer(vpn).sample()
            assertEquals(1L, stats.expired)
            assertEquals(0L, stats.wait.count)
            assertEquals(0, stats.peak)
            r.dropped()
        }
    }

    @Test fun unconfirmedFirstWriteCannotUseNewUdpBurstSpace() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        router(accept = { entered.countDown(); resume.await(3, SECONDS) }).use { r ->
            r.send(datagram(0))
            try {
                assertTrue(entered.await(2, SECONDS))
                for (i in 1..16) r.send(datagram(i))
                assertEquals(1L, r.discarded)
                assertEquals(16, table.metrics.toPeer(vpn).sample().peak)
            } finally {
                resume.countDown()
            }
            repeat(16) { got(vpn, datagram(it)) }
            assertEquals(17, calls.get())
        }
    }

    @Test fun agedUdpQueueKeepsItsOriginalPacketsButStopsGrowingBeyondSixteen() {
        udpBurst(burstCount = 15, beforeRelease = { r ->
            time.set(5_000_000L)
            r.send(datagram(15))
            r.send(datagram(16))
            assertEquals(1L, table.metrics.toPeer(vpn).sample().limited)
        }) { r ->
            repeat(16) { got(vpn, datagram(it)) }
            r.dropped(2)
        }
    }

    @Test fun establishedUdpStopsBorrowingWhenTheHeadOfTheQueueIsSlow() {
        udpBurst(burstCount = 8, beforeRelease = {
            time.set(20_000_000L)
            it.send(datagram(8))
        }) { r ->
            repeat(8) { got(vpn, datagram(it)) }
            r.dropped(2)
            assertEquals(1L, table.metrics.toPeer(vpn).sample().overflow)
        }
    }

    @Test fun sharedPressureReducesBorrowingToSixteenThenEightAndRecovers() {
        val writes = AtomicInteger()
        val gates = listOf(2, 3, 113, 194).associateWith { CountDownLatch(1) to CountDownLatch(1) }
        router(accept = {
            gates[writes.incrementAndGet()]?.let { (entered, resume) ->
                entered.countDown()
                check(resume.await(3, SECONDS))
            }
            true
        }).use { r ->
            fun waitFor(index: Int) = assertTrue(gates.getValue(index).first.await(2, SECONDS))
            fun release(index: Int) = gates.getValue(index).second.countDown()
            try {
                r.send(packet())
                got(vpn, packet())
                r.send(packet(2000))
                waitFor(2)
                // Count the in-flight head. Keep this flow last in the round.
                for (i in 1..111) r.send(packet(2000 + i))
                repeat(16) { r.send(datagram(it)) }
                r.send(datagram(16))
                assertEquals(1L, r.discarded) // 128 total
                for (i in 112..175) r.send(packet(2000 + i))
                release(2)
                waitFor(3)
                r.send(datagram(16))
                assertEquals(2L, r.discarded) // 191 total
                release(3)
                waitFor(113)
                r.send(datagram(16))
                assertEquals(2L, r.discarded) // 81 left, headroom restored
                release(113)
                waitFor(194)
                release(194)
                for (i in 0..111) got(vpn, packet(2000 + i))
                got(vpn, datagram(0))
                for (i in 112..175) got(vpn, packet(2000 + i))
                for (i in 1..16) got(vpn, datagram(i))
                r.dropped(2)
                assertEquals(2L, table.metrics.toPeer(vpn).sample().limited)
            } finally {
                gates.values.forEach { it.second.countDown() }
            }
        }
    }

    @Test fun establishedTcpRecoversAtTheOriginalThresholdEvenWhileUdpIsLimited() {
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val drain = CountDownLatch(1)
        val writes = AtomicInteger()
        router(accept = {
            when (writes.incrementAndGet()) {
                2 -> { first.countDown(); check(resume.await(3, SECONDS)) }
                3 -> { second.countDown(); check(drain.await(3, SECONDS)) }
            }
            true
        }).use { r ->
            val syn = packet(flags = 2)
            val ack = packet(flags = 16)
            r.send(syn)
            got(vpn, syn)
            try {
                r.send(packet(2000))
                assertTrue(first.await(2, SECONDS))
                for (i in 1..183) r.send(packet(2000 + i))
                repeat(8) { r.send(ack) }
                r.send(ack) // 192 pending
                assertEquals(1L, r.discarded)
                resume.countDown()
                assertTrue(second.await(2, SECONDS))
                r.send(ack) // 191 pending
                assertEquals(1L, r.discarded)
            } finally {
                resume.countDown()
                drain.countDown()
            }
            for (i in 0..183) got(vpn, packet(2000 + i))
            repeat(9) { got(vpn, ack) }
            r.dropped()
        }
    }

    @Test fun highPressureStopsTheNinthPacketAndStillAllowsNewTcp() {
        udpBurst(burstCount = 8, beforeRelease = { r ->
            repeat(183) { r.send(packet(2000 + it)) }
            r.send(datagram(8))
            assertEquals(1L, r.discarded)
            r.send(packet(5000, flags = 2))
            assertEquals(1L, r.discarded)
        }) { r ->
            got(vpn, datagram(0))
            repeat(183) { got(vpn, packet(2000 + it)) }
            got(vpn, packet(5000, flags = 2))
            for (i in 1..7) got(vpn, datagram(i))
            r.dropped(2)
        }
    }

    @Test fun bytePressureStillLeavesRoomForAnotherRouteAndATcpSyn() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val large = (0..29).map { i ->
            val size = 16 * 1024
            packet(2000 + i).copyOf(size).also {
                ByteBuffer.wrap(it).putShort(2, size.toShort()).putShort(24, (size - 20).toShort())
            }
        }
        router(accept = { entered.countDown(); resume.await(3, SECONDS) }).use { r ->
            r.send(large.first())
            try {
                assertTrue(entered.await(2, SECONDS))
                large.drop(1).forEach { r.send(it) }
                assertEquals(5L, r.discarded)
                r.send(packet(4000, flags = 2))
                owner.set(10003)
                r.send(packet(5000))
                r.send(packet(5001, flags = 2))
            } finally {
                resume.countDown()
            }
            large.take(25).forEach { got(vpn, it) }
            got(vpn, packet(4000, flags = 2))
            got(direct, packet(5000))
            got(direct, packet(5001, flags = 2))
            r.dropped(5)
        }
    }

    private class Sink : UdpReplySink {
        val delivered = LinkedBlockingQueue<ByteArray>()
        override fun write(packet: ByteArray) = delivered.add(packet)
        override fun completed(packet: ByteArray, written: Boolean) = Unit
    }

    @Test fun awareRetriesBusyDnsAfterRecheckingOwner() = busyDns(classic = false)
    @Test fun classicRetriesBusyDnsAfterRecheckingOwner() = busyDns(classic = true)
    @Test fun ownerChangeDuringDnsRetryPreventsDelivery() = busyDns(classic = false, reassign = true)

    private fun busyDns(classic: Boolean, reassign: Boolean = false) {
        val query = codedDnsPacket(false)
        val answer = codedDnsPacket(true)
        val retry = CodedTunRetry({ false }, { time.get() / 1_000_000 }) {
            time.addAndGet(it * 1_000_000)
            if (reassign) owner.set(10003)
        }
        val completed = LinkedBlockingQueue<Boolean>()
        val sink = object : UdpReplySink {
            var writes = 0
            override fun write(packet: ByteArray) = ++writes > 1
            override fun retryDns(packet: ByteArray, write: () -> Boolean?) =
                packet.contentEquals(answer) && retry.retryRoutedDns(write)
            override fun completed(packet: ByteArray, written: Boolean) { completed.add(written) }
        }
        val batch: ((List<RoutedWrite>) -> Unit)? = if (!classic) null else { items ->
            val frame = items.single()
            frame.sent = frame.current() && sent.offer(frame.ref to frame.bytes)
        }
        val config = ReceiverRoutes(policy, { _, _, _ -> calls.incrementAndGet(); owner.get() }, time::get)
        FlowClassifier(config, table, { data, ref, current -> current() && sent.offer(ref to data) },
            { fault, _ -> errors.offer(fault) }, classicBatch = batch).use { r ->
            r.send(query)
            got(vpn, query)
            assertTrue(r.accepts(answer, answer.size, vpn, sink))
            assertEquals(!reassign, completed.poll(2, SECONDS))
            assertEquals(3, calls.get())
            assertEquals(if (reassign) 1 else 2, sink.writes)
            assertEquals(if (reassign) 0L else 1L, retry.dnsRecovered)
            val stats = table.metrics.fromPeer(vpn).sample()
            assertEquals(1L, stats.tunBusy)
            assertEquals(if (reassign) 1L else 0L, stats.tunLost)
        }
    }

    private fun heldReply(
        lookupResult: () -> Int = { 10001 },
        test: (FlowClassifier, CountDownLatch, Sink) -> Unit
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sink = Sink()
        router { _, _, _ ->
            if (calls.incrementAndGet() == 2) {
                entered.countDown()
                check(release.await(5, SECONDS))
                lookupResult()
            } else 10001
        }.use { r ->
            r.send(packet())
            got(vpn, packet())
            try {
                assertTrue(r.accepts(packet(reply = true), 29, vpn, sink))
                assertTrue(entered.await(2, SECONDS))
                test(r, release, sink)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun delayedRepliesUseExactFifoCopiesAndCountTheBusySlot() {
        heldReply { r, release, sink ->
            val reused = packet(reply = true).copyOf(1500)
            for (i in 1..256) {
                reused[28] = i.toByte()
                assertEquals(i < 256, r.accepts(reused, 29, vpn, sink))
            }
            reused.fill(0)
            release.countDown()
            repeat(256) { i ->
                val expected = packet(reply = true).also { it[28] = i.toByte() }
                assertArrayEquals(expected, sink.delivered.poll(2, SECONDS))
            }
            val stats = table.metrics.fromPeer(vpn).sample()
            assertEquals(256, stats.peak)
            assertEquals(1L, stats.full)
            assertEquals(256L, stats.udpOwner.time.count)
            assertEquals(256L, stats.wait.count)
            assertEquals(257, calls.get())
            assertTrue(sink.delivered.isEmpty())
        }
    }

    @Test fun largeRepliesHitTheByteCapAndExpireWithoutFurtherLookups() {
        heldReply { r, release, sink ->
            val large = packet(reply = true).copyOf(65535)
            ByteBuffer.wrap(large).putShort(2, (-1).toShort()).putShort(24, (large.size - 20).toShort())
            repeat(5) { assertTrue(r.accepts(large, large.size, vpn, sink)) }
            assertFalse(r.accepts(large, large.size, vpn, sink))
            time.set(100_000_000L)
            release.countDown()
            r.dropped(6)
            val stats = table.metrics.fromPeer(vpn).sample()
            assertEquals(6, stats.peak)
            assertEquals(1L, stats.full)
            assertEquals(6L, stats.expired)
            assertEquals(2, calls.get())
            assertTrue(sink.delivered.isEmpty())
        }
    }

    @Test fun unchangedVpnReplyAndBacklogSurviveEditsInOrder() {
        heldReply { r, release, sink ->
            fun reply(n: Int) = packet(reply = true).apply { this[28] = n.toByte() }
            assertTrue(r.accepts(reply(1), 29, vpn, sink))
            assertTrue(r.updatePolicy(bothSelected()))
            assertTrue(r.accepts(reply(2), 29, vpn, sink))
            release.countDown()
            repeat(3) { assertArrayEquals(reply(it), sink.delivered.poll(2, SECONDS)) }
            assertEquals(0L, r.discarded)
        }
    }

    @Test fun anotherSelectedUidDoesNotWaitForARetiredLookupAndItsOldRepliesAreRejected() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sink = Sink()
        router { _, local, _ ->
            if (local.port != 1111) 10003 else {
                if (calls.incrementAndGet() == 2) {
                    blocked.countDown()
                    check(release.await(4, SECONDS))
                }
                10001
            }
        }.use { r ->
            assertTrue(r.updatePolicy(bothSelected()))
            for (port in listOf(1111, 2222)) {
                r.send(packet(port))
                got(vpn, packet(port))
            }
            val retired = packet(1111, reply = true)
            val kept = packet(2222, reply = true)
            try {
                assertTrue(r.accepts(retired, 29, vpn, sink))
                assertTrue(blocked.await(2, SECONDS))
                assertTrue(r.accepts(retired, 29, vpn, sink))
                assertTrue(r.accepts(kept, 29, vpn, sink))
                assertTrue(r.updatePolicy(replacement()))
                assertArrayEquals(kept, sink.delivered.poll(2, SECONDS))
            } finally { release.countDown() }
            r.dropped(2)
            assertTrue(sink.delivered.isEmpty())
        }
    }

    @Test fun editingAfterSuspensionDoesNotAdoptPreSuspensionReplies() {
        heldReply { r, release, sink ->
            assertTrue(r.accepts(packet(reply = true), 29, vpn, sink))
            policy.invalidate()
            assertTrue(policy.resumeVerified(policy))
            assertTrue(r.updatePolicy(bothSelected()))
            release.countDown()
            r.dropped(2)
            assertTrue(sink.delivered.isEmpty())
        }
    }

    @Test fun resumingTheSamePolicyCannotRevivePendingReplies() {
        heldReply { r, release, sink ->
            assertTrue(r.accepts(packet(reply = true), 29, vpn, sink))
            policy.invalidate()
            assertTrue(policy.resumeVerified(policy))
            release.countDown()
            r.dropped(2)
            assertEquals(2, calls.get())
            assertTrue(sink.delivered.isEmpty())
            assertTrue(r.accepts(packet(reply = true), 29, vpn, sink))
            assertArrayEquals(packet(reply = true), sink.delivered.poll(2, SECONDS))
        }
    }

    @Test fun sameRouteAndUidCannotReviveAReplacedBinding() {
        heldReply { r, release, sink ->
            val key = checkNotNull(FlowKey.parse(packet(), 29))
            val old = checkNotNull(table.flows.current(key))
            table.flows.remove(key, old)
            r.send(packet())
            got(vpn, packet())
            assertNotSame(old, table.flows.current(key))
            release.countDown()
            r.dropped()
            assertTrue(sink.delivered.isEmpty())
        }
    }

    @Test fun lateReplyLookupQuarantinesObservedPortReassignment() {
        heldReply({ 10003 }) { r, release, sink ->
            time.set(100_000_000L)
            release.countDown()
            r.dropped()
            assertTrue(sink.delivered.isEmpty())
            r.send(packet())
            r.dropped(2)
        }
    }

    @Test fun closeRetiresQueuedAndInFlightRepliesExactlyOnce() {
        heldReply { r, release, sink ->
            repeat(3) { assertTrue(r.accepts(packet(reply = true), 29, vpn, sink)) }
            r.close()
            assertEquals(3L, r.discarded)
            release.countDown()
            r.dropped(4)
            assertEquals(2, calls.get())
            assertTrue(sink.delivered.isEmpty())
            assertEquals(4L, table.metrics.fromPeer(vpn).sample().rejected)
        }
    }

    @Test fun replyWorkerPermissionLossStopsTheTransferOnce() {
        heldReply({ throw SecurityException() }) { r, release, sink ->
            assertTrue(r.accepts(packet(reply = true), 29, vpn, sink))
            release.countDown()
            assertEquals(Fault.VPN_READ, errors.poll(2, SECONDS))
            r.dropped(2)
            assertFalse(r.updatePolicy(replacement()))
            assertTrue(sink.delivered.isEmpty())
        }
    }

    @Test fun replyWorkerReportsTunFailureAndStopsTheTransfer() {
        val failure = object : UdpReplySink {
            override fun write(packet: ByteArray): Boolean = throw java.io.IOException("write failed")
            override fun completed(packet: ByteArray, written: Boolean) = error("Unexpected completion")
        }
        router().use { r ->
            r.send(packet())
            got(vpn, packet())
            assertTrue(r.accepts(packet(reply = true), 29, vpn, failure))
            assertEquals(Fault.VPN_WRITE, errors.poll(2, SECONDS))
            assertFalse(r.updatePolicy(replacement()))
            assertTrue(errors.isEmpty())
        }
    }
}
