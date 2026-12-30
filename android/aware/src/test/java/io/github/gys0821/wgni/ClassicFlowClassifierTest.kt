package io.github.gys0821.wgni

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ClassicFlowClassifierTest {
    private val direct = RouteRef(0, 1)
    private val vpn = RouteRef(1, 1)
    private val table = RouteTable(listOf(
        RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3)
    )).apply { update(direct, true); update(vpn, true) }
    private val policy = RoutePolicy(mapOf(10001 to APP_VPN_KEY))
    private val now = AtomicLong()
    private val owner = AtomicInteger(10001)
    private val lookups = AtomicInteger()
    private val writerEntered = CountDownLatch(1)
    private val resume = CountDownLatch(1)
    private val writes = LinkedBlockingQueue<List<Pair<RouteRef, Int>>>()
    private val faults = LinkedBlockingQueue<Fault>()
    private val firstPort = 3000

    private fun packet(port: Int, tcp: Boolean = false, n: Int = if (tcp) 40 else 48): ByteArray =
        ByteBuffer.allocate(n).apply {
            put(0, 0x45)
            putShort(2, n.toShort())
            put(9, if (tcp) 6 else 17)
            putInt(12, 0x0a000002)
            putInt(16, 0xc0000201.toInt())
            putShort(20, port.toShort())
            putShort(22, 443)
            if (tcp) {
                putInt(24, 500)
                put(32, 0x50)
                put(33, 2)
            } else putShort(24, (n - 20).toShort())
        }.array()

    private fun FlowClassifier.send(data: ByteArray) = submit(data, data.size)

    private fun router(
        coded: CodedRouteWriter? = null,
        beforeWrite: (List<RoutedWrite>) -> Unit = {},
        lookup: (Int, Int) -> Int = { _, _ -> owner.get() }
    ): FlowClassifier {
        val config = ReceiverRoutes(policy, { _, local, _ ->
            when (local.port) {
                firstPort, 3001 -> 10002
                else -> lookup(local.port, lookups.incrementAndGet())
            }
        }, now::get)
        return FlowClassifier(config, table, { _, _, _ -> error("wrong writer") },
            { fault, _ -> faults.add(fault) }, coded = coded, classicBatch = { frames ->
                val total = frames.sumOf { it.bytes.size + RouteFrameCodec.HEADER }
                check(total <= RoutedWrite.MAX_BYTES || frames.size == 1)
                beforeWrite(frames)
                val sent = frames.mapNotNull {
                    it.sent = it.current()
                    if (it.sent) it.ref to ByteBuffer.wrap(it.bytes).getShort(20).toInt() else null
                }
                if (sent.isNotEmpty()) writes.add(sent)
                if (writerEntered.count > 0) {
                    writerEntered.countDown()
                    check(resume.await(3, SECONDS))
                }
            })
    }

    private fun FlowClassifier.blockFirst() {
        send(packet(firstPort))
        assertTrue(writerEntered.await(2, SECONDS))
        assertEquals(listOf(direct to firstPort), writes.poll(2, SECONDS))
    }

    private fun FlowClassifier.dropped(n: Long = 1) {
        val end = System.nanoTime() + SECONDS.toNanos(2)
        while (discarded < n && System.nanoTime() < end) Thread.sleep(1)
        assertEquals(n, discarded)
        assertTrue(writes.isEmpty())
        assertTrue(faults.isEmpty())
    }

    @Test fun stalledRecordRequiresASameOwnerCheckBeforeSynAndDatagram() {
        router().use { r ->
            r.blockFirst()
            r.send(packet(4000, tcp = true))
            r.send(packet(4001))
            now.set(745_000_000)
            resume.countDown()
            assertEquals(listOf(vpn to 4000), writes.poll(2, SECONDS))
            assertEquals(listOf(vpn to 4001), writes.poll(2, SECONDS))
            assertEquals(4, lookups.get())
            assertEquals(0L, r.discarded)
        }
    }

    @Test fun changedOwnerAfterQueueDelayCannotMoveToDirect() {
        router().use { r ->
            r.blockFirst()
            r.send(packet(4000))
            r.send(packet(4000))
            r.send(packet(4001, tcp = true))
            now.set(100_000_000)
            owner.set(10002)
            resume.countDown()
            r.dropped(3)
            assertEquals(5, lookups.get())
        }
    }

    @Test fun changedTcpOwnerRetiresEstablishedBindingAndBlocksFollowingData() {
        router().use { r ->
            val syn = packet(4001, tcp = true)
            val next = syn.copyOf().apply { this[33] = 16 }
            val key = checkNotNull(FlowKey.parse(syn, syn.size))
            r.send(syn)
            assertTrue(writerEntered.await(2, SECONDS))
            assertEquals(listOf(vpn to 4001), writes.poll(2, SECONDS))
            r.send(next)
            now.set(100_000_000)
            owner.set(10002)
            resume.countDown()
            r.dropped()
            assertNull(table.flows.current(key))
            r.send(next)
            r.dropped(2)
            val fresh = syn.copyOf().apply { ByteBuffer.wrap(this).putInt(24, 501) }
            r.send(fresh)
            assertEquals(listOf(direct to 4001), writes.poll(2, SECONDS))
        }
    }

    @Test fun lateRecheckCannotExtendItsOwnDeadline() {
        router { _, count ->
            if (count == 2) now.addAndGet(100_000_000)
            owner.get()
        }.use { r ->
            r.blockFirst()
            r.send(packet(4000))
            now.set(100_000_000)
            resume.countDown()
            r.dropped()
            assertEquals(2, lookups.get())
        }
    }

    @Test fun veryOldRecordExpiresWithoutAnotherLookup() {
        router().use { r ->
            r.blockFirst()
            r.send(packet(4000))
            now.set(2_000_000_000)
            resume.countDown()
            r.dropped()
            assertEquals(1, lookups.get())
            assertEquals(1L, table.metrics.toPeer(vpn).sample().expired)
        }
    }

    @Test fun blockedVpnLookupDoesNotDelayOtherRouteOrFreshTraffic() {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        router { _, count ->
            if (count == 2) {
                waiting.countDown()
                check(release.await(3, SECONDS))
            }
            owner.get()
        }.use { r ->
            r.blockFirst()
            r.send(packet(4000))
            r.send(packet(3001, tcp = true))
            now.set(500_000_000)
            resume.countDown()
            try {
                assertTrue(waiting.await(2, SECONDS))
                assertEquals(listOf(direct to 3001), writes.poll(2, SECONDS))
                r.send(packet(4001))
                assertEquals(listOf(vpn to 4001), writes.poll(2, SECONDS))
                table.update(RouteRef(1, 2), false)
                table.update(RouteRef(1, 3), true)
            } finally {
                release.countDown()
            }
            r.dropped()
        }
    }

    @Test fun approvalSuspensionAndResumeCannotReviveQueuedRequests() {
        router().use { r ->
            r.blockFirst()
            r.send(packet(4000))
            policy.invalidate()
            assertTrue(policy.resumeVerified(RoutePolicy(mapOf(10001 to APP_VPN_KEY))))
            resume.countDown()
            r.dropped()
        }
    }

    @Test fun revokedPartOfMixedRecordIsSkippedOnly() {
        val sizes = LinkedBlockingQueue<Int>()
        router(beforeWrite = { frames ->
            sizes.add(frames.size)
            if (frames.size > 1) table.update(RouteRef(1, 2), false)
        }).use { r ->
            r.blockFirst()
            r.send(packet(4000))
            r.send(packet(3001))
            resume.countDown()
            assertEquals(listOf(direct to 3001), writes.poll(2, SECONDS))
            r.dropped()
            assertEquals(listOf(1, 2), sizes.toList())
        }
    }

    @Test fun alreadySentTupleBatchesItsBacklogAndStillAcceptsFurtherData() {
        router().use { r ->
            r.blockFirst()
            repeat(7) { r.send(packet(firstPort)) }
            resume.countDown()
            assertEquals(List(7) { direct to firstPort }, writes.poll(2, SECONDS))
            r.send(packet(firstPort))
            assertEquals(listOf(direct to firstPort), writes.poll(2, SECONDS))
            assertEquals(0L, r.discarded)
        }
    }

    @Test fun pressureKeepsOriginalPerFlowLimitAndNoHeadOfLineBlockForOtherUid() {
        router().use { r ->
            r.blockFirst()
            repeat(9) { r.send(packet(4000, n = 1500)) }
            r.send(packet(3001, tcp = true))
            assertEquals(1L, r.discarded)
            assertEquals(1L, table.metrics.toPeer(vpn).sample().limited)
            resume.countDown()
            val first = checkNotNull(writes.poll(2, SECONDS))
            assertTrue((direct to 3001) in first)
            val packets = first.toMutableList()
            while (packets.size < 9) packets.addAll(checkNotNull(writes.poll(2, SECONDS)))
            assertEquals(8, packets.count { it == vpn to 4000 })
            r.dropped()
        }
    }

    @Test fun editingOneUidInAStagedBatchRevalidatesOnlyUnchangedFrames() {
        val staged = LinkedBlockingQueue<List<RoutedWrite>>()
        val finish = CountDownLatch(1)
        router(beforeWrite = { frames ->
            if (frames.size > 1) {
                frames.forEach { it.included = it.current() }
                staged.add(frames)
                check(finish.await(3, SECONDS))
            }
        }).use { r ->
            r.blockFirst()
            r.send(packet(4000))
            r.send(packet(3001))
            resume.countDown()
            try {
                val batch = checkNotNull(staged.poll(2, SECONDS))
                assertTrue(r.batchCurrent(batch))
                assertTrue(r.updatePolicy(RoutePolicy(mapOf(10001 to APP_VPN_KEY, 10002 to APP_VPN_KEY))))
                assertFalse(r.batchCurrent(batch))
                batch.single { it.ref == direct }.included = false
                assertTrue(r.batchCurrent(batch))
            } finally { finish.countDown() }
            assertEquals(listOf(vpn to 4000), writes.poll(2, SECONDS))
            r.dropped()
        }
    }

    @Test fun codedEditReleasesOnlyRetiredChargesWhileTheWriterIsBusy() {
        val le = CodedRouteWriter(false)
        router(coded = le).use { r ->
            r.blockFirst()
            try {
                r.send(packet(4000))
                r.send(packet(3001))
                assertEquals(3, le.pending())
                assertTrue(r.updatePolicy(RoutePolicy(mapOf(10001 to APP_VPN_KEY, 10002 to APP_VPN_KEY))))
                assertEquals(1, le.pending())
            } finally { resume.countDown() }
            assertEquals(listOf(vpn to 4000), writes.poll(2, SECONDS))
            val end = System.nanoTime() + SECONDS.toNanos(2)
            while (le.pending() != 0 && System.nanoTime() < end) Thread.sleep(1)
            assertEquals(0, le.pending())
            r.dropped()
        }
    }

    @Test fun editingPolicyDuringMixedBatchAccountsForEachOutcomeOnce() {
        val staged = CountDownLatch(1)
        val finish = CountDownLatch(1)
        router(beforeWrite = { frames ->
            if (frames.size > 1) {
                staged.countDown()
                check(finish.await(3, SECONDS))
            }
        }).use { r ->
            r.blockFirst()
            r.send(packet(4000))
            r.send(packet(3001))
            resume.countDown()
            try {
                assertTrue(staged.await(2, SECONDS))
                assertTrue(r.updatePolicy(RoutePolicy(mapOf(10002 to APP_VPN_KEY))))
            } finally {
                finish.countDown()
            }
            r.dropped(2)
            assertEquals(1L, table.metrics.toPeer(direct).sample().rejected)
            assertEquals(1L, table.metrics.toPeer(vpn).sample().rejected)
        }
    }
}
