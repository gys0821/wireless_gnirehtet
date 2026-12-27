package io.github.gys0821.wgni

import org.junit.Assert.*
import org.junit.Test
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

    @Test fun establishedTcpSurvivesNinthQueuedAck() {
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
                repeat(8) { r.send(ack) }
                assertEquals(1L, r.discarded)
            } finally {
                resume.countDown()
            }
            repeat(8) { got(vpn, ack) }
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
        val flows = RouteFlows { clock }
        for (port in 10000 until 18192) {
            val p = packet(port)
            assertNotNull(flows.admit(FlowKey.parse(p, p.size)!!, p, vpn, 10001))
        }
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
    }

    @Test fun retiredUdpTuplesCannotBeReassignedEvenWhenHistoryOverflows() {
        var clock = 0L
        val flows = RouteFlows { clock }
        val original = packet(port = 1234)
        val key = FlowKey.parse(original, original.size)!!
        assertNotNull(flows.admit(key, original, direct, 10003))
        for (base in listOf(10000, 20000)) {
            clock += 61_000
            repeat(8192) {
                val p = packet(port = base + it)
                assertNotNull(flows.admit(FlowKey.parse(p, p.size)!!, p, direct, 10003))
            }
        }
        clock += 61_000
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
        now += 61_000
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
            assertTrue(r.accepts(reply, 40, direct) { first = it })
            assertTrue(r.canRetry(reply, 40, first))
            val next = packet(flags = 2, seq = 7)
            r.send(next)
            got(direct, next)
            assertFalse(r.canRetry(reply, 40, first))
            lateinit var second: RouteFlows.Binding
            assertTrue(r.accepts(reply, 40, direct) { second = it })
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
            })
            assertTrue(r.accepts(reset, 40, direct))
            assertFalse(r.accepts(reset, 40, direct))
        }
    }
}
