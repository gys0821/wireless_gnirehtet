package io.github.gys0821.wgni

import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.nio.ByteBuffer
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DnsMonitorTest {
    private val main get() = shadowOf(Looper.getMainLooper())
    private val changes = mutableListOf<Boolean>()
    private val servers = DnsPreset.CLOUDFLARE.servers.map { InetAddress.getByName(it) }
    private val monitor = DnsMonitor(servers, Handler(Looper.getMainLooper())) { changes.add(it) }

    private fun packet(reply: Boolean, server: InetAddress = servers.first(), id: Int = 0,
                       port: Int = 51000, rcode: Int = 0) = ByteArray(40).apply {
        this[0] = 0x45
        this[3] = 40
        this[9] = 17
        server.address.copyInto(this, if (reply) 12 else 16)
        this[if (reply) 21 else 23] = 53
        val client = if (reply) 22 else 20
        this[client] = (port shr 8).toByte()
        this[client + 1] = port.toByte()
        this[25] = 20
        this[28] = (id shr 8).toByte()
        this[29] = id.toByte()
        if (reply) this[30] = 0x80.toByte()
        this[31] = rcode.toByte()
    }

    private fun observe(packet: ByteArray) = monitor.observe(packet, packet.size, packet[30] < 0)

    private fun coded() = DnsMonitor(servers, Handler(Looper.getMainLooper()), coded = true) { changes.add(it) }

    private fun flow(port: Int = 51000) =
        FlowKey(17, port, ByteBuffer.wrap(servers.first().address).int, 53)

    @Test fun liveListAndVpnGenerationRetireOnlyTheirOwnDnsRequests() {
        val table = RouteTable(listOf(
            RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3)
        ), monitor)
        val direct = RouteRef(0, 1)
        val vpn = RouteRef(1, 1)
        table.update(direct, true)
        table.update(vpn, true)
        for (uid in 1..3) {
            val port = 51000 + uid
            val query = packet(false, port = port)
            val key = flow(port)
            val ref = if (uid == 3) direct else vpn
            val binding = checkNotNull(table.flows.admit(key, query, ref, uid))
            monitor.stageRouted(query, query.size) { table.flows.current(key) === binding }?.invoke(true)
        }
        assertEquals(3, monitor.sample().pending)
        table.flows.policyChanged(RoutePolicy(mapOf(1 to APP_VPN_KEY, 2 to APP_VPN_KEY)),
            RoutePolicy(mapOf(2 to APP_VPN_KEY)))
        assertFalse(monitor.pendingReply(packet(true, port = 51001)))
        assertTrue(monitor.pendingReply(packet(true, port = 51002)))
        table.update(RouteRef(1, 2), false)
        assertFalse(monitor.pendingReply(packet(true, port = 51002)))
        assertTrue(monitor.pendingReply(packet(true, port = 51003)))
        observe(packet(true, port = 51003))
        main.idleFor(Duration.ofSeconds(9))
        assertTrue(changes.isEmpty())
        assertEquals(0, monitor.sample().slow)
    }

    @Test fun retiringAReassignedDnsPortCannotLeaveAStaleWarning() {
        val flows = RouteFlows(dns = monitor)
        val vpn = RouteRef(1, 2)
        val query = packet(false)
        checkNotNull(flows.admit(flow(), query, vpn, 10001))
        observe(query)
        observe(packet(false, port = 51001))
        assertFalse(flows.checkUdpOwner(flow(), 10002))
        assertNull(flows.admit(flow(), query, vpn, 10002))
        assertFalse(monitor.pendingReply(packet(true)))
        assertTrue(monitor.pendingReply(packet(true, port = 51001)))
        observe(packet(true, port = 51001))
        main.idleFor(Duration.ofSeconds(9))
        assertTrue(changes.isEmpty())
        assertEquals(0, monitor.sample().slow)
    }

    @Test fun liveEditCancelsAllIdsOnOnlyTheRetiredSocket() {
        observe(packet(false))
        observe(packet(false, id = 1))
        observe(packet(false, servers.last()))
        observe(packet(false, port = 51001))
        monitor.retired(flow().copy(protocol = 6))
        monitor.retired(flow().copy(remotePort = 443))
        assertEquals(4, monitor.sample().pending)
        monitor.retired(flow())
        observe(packet(true))
        assertEquals(DnsSample(pending = 2), monitor.sample())
        assertFalse(monitor.pendingReply(packet(true, id = 1)))
        assertTrue(monitor.pendingReply(packet(true, servers.last())))
        assertTrue(monitor.pendingReply(packet(true, port = 51001)))
        observe(packet(true, servers.last()))
        observe(packet(true, port = 51001))
        main.idleFor(Duration.ofSeconds(9))
        assertTrue(changes.isEmpty())
        assertEquals(0, monitor.sample().slow)
    }

    @Test fun retiringAWarnedQueryPreservesOtherWarningsEvenAfterExpiry() {
        observe(packet(false))
        main.idleFor(Duration.ofSeconds(24))
        observe(packet(false, port = 51001))
        main.idleFor(Duration.ofSeconds(8))
        assertEquals(DnsSample(pending = 1, slow = 2), monitor.sample())
        monitor.retired(flow(51001))
        main.idle()
        assertEquals(listOf(true), changes)
        monitor.retired(flow())
        main.idle()
        assertEquals(listOf(true, false), changes)
        assertEquals(DnsSample(slow = 2), monitor.sample())
    }

    @Test fun staleWriterCannotRestoreAnAlreadyRetiredDnsQuery() {
        val query = packet(false)
        assertNull(monitor.stageRouted(query, query.size) { false })
        assertNull(monitor.stageRouted(query, query.size) {
            assertFalse(Thread.holdsLock(monitor))
            monitor.retired(flow())
            true
        })
        main.idleFor(Duration.ofSeconds(9))
        assertEquals(DnsSample(), monitor.sample())
        assertTrue(changes.isEmpty())
        checkNotNull(monitor.stageRouted(query, query.size) { true })(true)
        main.idleFor(Duration.ofSeconds(8))
        monitor.retired(flow())
        main.idle()
        assertEquals(listOf(true, false), changes)
        assertEquals(DnsSample(slow = 1), monitor.sample())
    }

    @Test fun expiredAwareQueryAndCancelledBluetoothBatchNeverStartWarnings() {
        val output = ByteArrayOutputStream()
        val ref = RouteRef(1, 1)
        val routes = RouteTable(listOf(RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3)))
        routes.update(ref, true)
        val peer = PeerStream(Closeable {}, byteArrayOf().inputStream(), output, classicRoutes = true)
        PeerWire(peer, {}, { throw it }, routes = routes).use { writer ->
            val query = packet(false)
            // Pass the lookup but miss the deadline at the final write check.
            var valid = true
            assertEquals(-1, writer.writeRouted(query, query.size, ref, monitor) {
                valid.also { valid = false }
            })
            assertEquals(0, monitor.sample().pending)
            val batch = listOf(query, packet(false, id = 1)).map { RoutedWrite(it, ref) { true } }
            writer.writeClassicBatch(batch, monitor) { monitor.sample().pending == 0 }
            assertTrue(batch.none { it.sent })
            assertEquals(0, output.size())
        }
        main.idleFor(Duration.ofSeconds(9))
        assertEquals(DnsSample(), monitor.sample())
        assertTrue(changes.isEmpty())
    }

    @Test fun stagedQueryCannotOverwriteAReplyRetirementOrExistingRetry() {
        fun stage() = monitor.stageRouted(packet(false), 40) { true }
        val first = checkNotNull(stage())
        observe(packet(true))
        first(true)
        assertEquals(0, monitor.sample().pending)
        val old = checkNotNull(stage())
        monitor.retired(flow())
        observe(packet(false))
        old(false)
        assertNull(stage())
        main.idleFor(Duration.ofSeconds(8))
        assertEquals(listOf(true), changes)
        assertEquals(1, monitor.sample().pending)
        observe(packet(true))
        main.idle()
        assertEquals(listOf(true, false), changes)
    }

    @Test fun unfinishedRoutedWritesWaitForCommitEvenWhenAnotherTimerRuns() {
        observe(packet(false, id = 1))
        val finish = checkNotNull(monitor.stageRouted(packet(false), 40) { true })
        observe(packet(true, id = 1))
        main.idleFor(Duration.ofSeconds(9))
        assertTrue(changes.isEmpty())
        finish(true)
        main.idle()
        assertEquals(listOf(true), changes)
        assertEquals(1, monitor.sample().slow)
    }

    @Test fun warningsBeyondTheSocketHistoryRequireARealAnswer() {
        repeat(128) { observe(packet(false, port = 51000 + it)) }
        main.idleFor(Duration.ofSeconds(30))
        observe(packet(false, port = 51128))
        main.idleFor(Duration.ofSeconds(8))
        repeat(129) { monitor.retired(flow(51000 + it)) }
        main.idle()
        assertEquals(listOf(true), changes)
        observe(packet(false, port = 51129))
        observe(packet(true, port = 51129))
        main.idle()
        assertEquals(listOf(true, false), changes)
    }

    @Test fun onlyRepliesToPendingQueriesCanUseTheTunRetryBudget() {
        val reply = packet(true)
        assertFalse(monitor.pendingReply(reply))
        observe(packet(false))
        assertFalse(monitor.pendingReply(packet(false)))
        assertFalse(monitor.pendingReply(packet(true, InetAddress.getByName("8.8.8.8"))))
        assertFalse(monitor.pendingReply(packet(true, servers.last())))
        assertFalse(monitor.pendingReply(packet(true, id = 1)))
        assertFalse(monitor.pendingReply(packet(true, port = 51001)))
        assertFalse(monitor.pendingReply(reply.clone().apply { this[21] = 54 }))
        assertTrue(monitor.pendingReply(reply))
        assertEquals(1, monitor.sample().pending)
        observe(reply)
        assertFalse(monitor.pendingReply(reply))
        observe(packet(false))
        main.idleFor(Duration.ofSeconds(30))
        assertFalse(monitor.pendingReply(reply))
    }

    @Test fun staggeredCodedRepliesJustOverEightSecondsProduceOneWarningAndOneRecovery() {
        val dns = coded()
        repeat(4) {
            if (it > 0) main.idleFor(Duration.ofSeconds(1))
            dns.observe(packet(false, id = it), 40, false)
        }
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(true), changes)
        repeat(4) {
            main.idleFor(Duration.ofMillis(if (it == 0) 300 else 1_000))
            dns.observe(packet(true, id = it), 40, true)
            main.idle()
            assertEquals(listOf(true), changes)
        }
        assertEquals(4, dns.sample().slow)
        assertEquals(8_300L, dns.sample().lastMs)
        // A normal answer during recovery must not postpone it.
        dns.observe(packet(false, id = 5), 40, false)
        main.idleFor(Duration.ofMillis(250))
        dns.observe(packet(true, id = 5), 40, true)
        main.idleFor(Duration.ofMillis(4_749))
        assertEquals(listOf(true), changes)
        main.idleFor(Duration.ofMillis(1))
        assertEquals(listOf(true, false), changes)
    }

    @Test fun firstCompletedWriteSplitsDelayAndSyntheticRepliesDoNotReplaceIt() {
        val dns = coded()
        val query = packet(false)
        dns.observe(query, 40, false)
        main.idleFor(Duration.ofMillis(500))
        dns.sent(query, 40)
        main.idleFor(Duration.ofMillis(7_501))
        dns.observe(query, 40, false)
        dns.sent(query, 40)
        dns.observe(packet(false, id = 1), 40, false)
        main.idleFor(Duration.ofMillis(299))
        dns.observe(packet(true), 40, true)
        dns.satisfied(packet(true, id = 1), 40)
        dns.observe(packet(true, id = 1), 40, true)
        assertEquals(DnsSample(slow = 1, lastMs = 8_300L, p50Ms = 8_300L, p95Ms = 8_300L,
            maxMs = 8_300L, queueMs = 500L, replyMs = 7_800L), dns.sample())
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(true, false), changes)
        // A response can race the local write callback. No invented split.
        dns.observe(query, 40, false)
        dns.observe(packet(true), 40, true)
        dns.sent(query, 40)
        assertNull(dns.sample().queueMs)
        assertNull(dns.sample().replyMs)
        assertEquals(0, dns.sample().pending)
    }

    @Test fun tunFailuresRetireRequestsAndOnlyRealAnswersCanClearWarnings() {
        val dns = coded()
        dns.observe(packet(false), 40, false)
        main.idleFor(Duration.ofMillis(500))
        dns.deliveryFailed(packet(true), 40)
        dns.deliveryFailed(packet(true, InetAddress.getByName("8.8.8.8")), 40)
        main.idleFor(Duration.ofSeconds(8))
        assertEquals(DnsSample(tunDrops = 1), dns.sample())
        assertTrue(changes.isEmpty())

        dns.observe(packet(false), 40, false)
        dns.observe(packet(false, id = 1), 40, false)
        main.idleFor(Duration.ofSeconds(8))
        dns.deliveryFailed(packet(true), 40)
        dns.satisfied(packet(true, id = 1), 40)
        main.idleFor(Duration.ofSeconds(30))
        assertEquals(DnsSample(slow = 2, tunDrops = 2), dns.sample())
        assertEquals(listOf(true), changes)
        dns.observe(packet(false), 40, false)
        dns.observe(packet(true, rcode = 2), 40, true)
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(true), changes)
        dns.observe(packet(false), 40, false)
        dns.observe(packet(true, rcode = 3), 40, true)
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(true, false), changes)
    }

    @Test fun codedPercentilesAndMaximumUseOnlyTheLast128NetworkReplies() {
        val dns = coded()
        for (id in 0..128) {
            dns.observe(packet(false, id = id), 40, false)
            main.idleFor(Duration.ofMillis(if (id == 0) 4_000L else id.toLong()))
            dns.observe(packet(true, id = id), 40, true)
        }
        assertEquals(DnsSample(lastMs = 128L, p50Ms = 64L, p95Ms = 122L, maxMs = 128L), dns.sample())
        assertTrue(changes.isEmpty())
    }

    @Test fun closingDuringRecoveryCancelsThePendingNotice() {
        val dns = coded()
        dns.observe(packet(false), 40, false)
        main.idleFor(Duration.ofSeconds(8))
        dns.observe(packet(true), 40, true)
        main.idle()
        dns.close()
        dns.deliveryFailed(packet(true), 40)
        main.idleFor(Duration.ofSeconds(6))
        assertEquals(0L, dns.sample().tunDrops)
        assertEquals(listOf(true), changes)
    }

    @Test fun retriesKeepTheDeadlineAndUnrelatedRepliesCannotClearIt() {
        observe(packet(false))
        main.idleFor(Duration.ofSeconds(7))
        observe(packet(false))
        assertTrue(changes.isEmpty())
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(true), changes)
        observe(packet(true, InetAddress.getByName("8.8.8.8")))
        observe(packet(true, servers.last()))
        observe(packet(true, id = 256))
        observe(packet(true, port = 51001))
        main.idle()
        assertEquals(DnsSample(pending = 1, slow = 1), monitor.sample())
        assertEquals(listOf(true), changes)
        observe(packet(true))
        main.idle()
        assertEquals(listOf(true, false), changes)
        assertEquals(DnsSample(slow = 1, lastMs = 8000L), monitor.sample())
    }

    @Test fun independentQueriesCanShareAnIdAndResolveInEitherOrder() {
        observe(packet(false))
        observe(packet(false, servers.last()))
        main.idleFor(Duration.ofSeconds(8))
        assertEquals(DnsSample(pending = 2, slow = 2), monitor.sample())
        observe(packet(true, servers.last()))
        main.idle()
        assertEquals(listOf(true), changes)
        assertEquals(1, monitor.sample().pending)
        observe(packet(true))
        main.idle()
        assertEquals(listOf(true, false), changes)
    }

    @Test fun matchedErrorsAreCountedButDoNotReportRecovery() {
        observe(packet(false))
        main.idleFor(Duration.ofSeconds(8))
        observe(packet(true, rcode = 2))
        observe(packet(true, rcode = 2)) // duplicate
        observe(packet(false, id = 1))
        main.idleFor(Duration.ofMillis(125))
        observe(packet(true, id = 1, rcode = 5))
        main.idle()
        assertEquals(DnsSample(slow = 1, errors = 2, lastMs = 125L, lastError = 5), monitor.sample())
        assertEquals(listOf(true), changes)
        observe(packet(false, id = 2))
        observe(packet(true, id = 2, rcode = 3))
        main.idle()
        assertEquals(listOf(true, false), changes)
        assertEquals(2, monitor.sample().errors)
    }

    @Test fun trackingIsBoundedAndExpiryAloneDoesNotReportRecovery() {
        repeat(256) { observe(packet(false, id = it)) }
        assertEquals(128, monitor.sample().pending)
        main.idleFor(Duration.ofSeconds(30))
        assertEquals(DnsSample(slow = 128), monitor.sample())
        observe(packet(true))
        main.idle()
        assertEquals(listOf(true), changes)
        observe(packet(false, id = 500))
        observe(packet(true, id = 500))
        main.idle()
        assertEquals(listOf(true, false), changes)
    }

    @Test fun unrelatedTrafficAndClosedSessionsNeverWarn() {
        val query = packet(false)
        observe(packet(false, InetAddress.getByName("8.8.8.8")))
        monitor.observe(query, 28, reply = false)
        observe(query.clone().apply { this[9] = 6 })
        observe(query.clone().apply { this[23] = 54 })
        observe(query.clone().apply { this[25] = 19 })
        observe(query.clone().apply { this[6] = 0x20 })
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(changes.isEmpty())
        observe(query)
        main.idle()
        monitor.close()
        observe(query)
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(changes.isEmpty())
        assertEquals(DnsSample(), monitor.sample())
    }
}
