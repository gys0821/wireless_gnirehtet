package io.github.gys0821.wgni

import android.os.Handler
import android.os.Looper
import java.net.InetAddress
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
            maxMs = 8_300L, queueMs = 500L, replyMs = 7_800L, smallReplies = 1), dns.sample())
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

    @Test fun earlyLocalRefusalsDoNotTurnIntoDnsTimeoutsOnAnyTransport() {
        val receivers = listOf(monitor, coded())
        for (dns in receivers) dns.observe(packet(false), 40, false)
        main.idleFor(Duration.ofMillis(500))
        for (dns in receivers) {
            dns.deliveryFailed(packet(true, servers.last()), 40)
            assertEquals(1, dns.sample().pending)
            dns.deliveryFailed(packet(true), 40)
        }
        main.idleFor(Duration.ofSeconds(8))
        for (dns in receivers) assertEquals(DnsSample(tunDrops = 1), dns.sample())
        receivers.last().deliveryFailed(packet(true, id = 123), 40, synthetic = true)
        assertEquals(DnsSample(tunDrops = 2), receivers.last().sample())
        assertTrue(changes.isEmpty())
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
        assertEquals(DnsSample(slow = 2, tunDrops = 2, unconfirmed = true), dns.sample())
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
        assertEquals(DnsSample(lastMs = 128L, p50Ms = 64L, p95Ms = 122L, maxMs = 128L, smallReplies = 129), dns.sample())
        assertTrue(changes.isEmpty())
    }

    // codedDnsPacket targets the Google preset. Keep the separate Cloudflare
    // fixture above for the tests that intentionally ignore 8.8.8.8.
    private fun wireMonitor() = DnsMonitor(
        DnsPreset.GOOGLE.servers.map { InetAddress.getByName(it) },
        Handler(Looper.getMainLooper()), coded = true
    ) { changes.add(it) }

    private fun DnsMonitor.enqueue(query: ByteArray): ByteArray {
        val copy = query.clone()
        requireNotNull(observeQueued(query, query.size)).invoke(copy)
        return copy
    }

    @Test fun queuedForThirtyFiveSecondsStillRecoversAfterAConfirmedWriteAndDeliveredAnswer() {
        val dns = wireMonitor()
        val query = codedDnsPacket(false)
        val bytes = dns.enqueue(query)
        query.fill(0) // The producer has already reused its buffer.
        main.idleFor(Duration.ofSeconds(8))
        assertEquals(listOf(true), changes)
        main.idleFor(Duration.ofSeconds(27))
        assertEquals(35_000L, dns.sample().oldestUnsentMs)
        dns.sent(bytes.clone(), bytes.size) // Equal bytes from a different write.
        assertEquals(1, dns.sample().unsent)
        dns.sent(bytes, bytes.size)
        main.idleFor(Duration.ofSeconds(1))
        val answer = codedDnsPacket(true)
        dns.observe(answer, answer.size, true)
        assertEquals(0L, dns.sample().expired)
        assertEquals(1, dns.sample().slow)
        assertEquals(35_000L, dns.sample().queueMs)
        assertEquals(1_000L, dns.sample().replyMs)
        main.idleFor(Duration.ofMillis(4_999))
        assertEquals(listOf(true), changes)
        main.idleFor(Duration.ofMillis(1))
        assertEquals(listOf(true, false), changes)
    }

    @Test fun queuedRetryBridgesTheDeadlineButCannotAdmitAnExpiredEarlierAnswer() {
        val dns = wireMonitor()
        val query = codedDnsPacket(false)
        val first = dns.enqueue(query)
        dns.sent(first, first.size)
        main.idleFor(Duration.ofMillis(29_500))
        val retry = dns.enqueue(query)
        main.idleFor(Duration.ofMillis(1_500))
        val answer = codedDnsPacket(true)
        dns.sent(first, first.size)
        dns.observe(answer, answer.size, true)
        assertEquals(1, dns.sample().pending)
        assertNull(dns.sample().lastMs)
        dns.sent(retry, retry.size)
        main.idleFor(Duration.ofSeconds(1))
        dns.observe(answer, answer.size, true)
        assertEquals(0L, dns.sample().queueMs)
        assertEquals(32_000L, dns.sample().lastMs)
        assertEquals(0L, dns.sample().expired)
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(true, false), changes)
    }

    @Test fun unadmittedWritesAndReusedIdsCannotExtendAnUnrelatedDeadline() {
        val dns = wireMonitor()
        val query = codedDnsPacket(false)
        val other = query.clone().apply { this[41]++ }
        val oldAdmission = requireNotNull(dns.observeQueued(query, query.size))
        val old = query.clone()
        oldAdmission(old)
        dns.localQuery(other, other.size)
        val waiting = requireNotNull(dns.observeQueued(query, query.size))
        oldAdmission(old)
        main.idleFor(Duration.ofSeconds(20))
        dns.sent(old, old.size)
        assertEquals(1, dns.sample().unsent)
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(1L, dns.sample().expired)
        waiting(query)
        dns.sent(query, query.size)
        val answer = codedDnsPacket(true)
        dns.observe(answer, answer.size, true)
        assertNull(dns.sample().lastMs)
        assertTrue(dns.sample().unconfirmed)
        assertEquals(listOf(true), changes)
    }

    @Test fun admittedWritesExpireAfterThirtySecondsFromSendOrSixtySecondsInTotal() {
        val dns = wireMonitor()
        val short = dns.enqueue(codedDnsPacket(false))
        val late = dns.enqueue(codedDnsPacket(false, id = 2))
        val unsent = dns.enqueue(codedDnsPacket(false, id = 3))
        main.idleFor(Duration.ofSeconds(10))
        dns.sent(short, short.size)
        main.idleFor(Duration.ofSeconds(30))
        assertEquals(1L, dns.sample().expired)
        assertEquals(2, dns.sample().unsent)
        dns.sent(late, late.size)
        main.idleFor(Duration.ofSeconds(20))
        assertEquals(3L, dns.sample().expired)
        assertEquals(0, dns.sample().pending)
        dns.sent(unsent, unsent.size)
        val answer = codedDnsPacket(true, id = 2)
        dns.observe(answer, answer.size, true)
        assertTrue(dns.sample().unconfirmed)
        assertEquals(listOf(true), changes)
    }

    @Test fun lateWriteNeedsRealDeliveryForRecovery() {
        for (drop in listOf(false, true)) {
            changes.clear()
            val dns = wireMonitor()
            val bytes = dns.enqueue(codedDnsPacket(false))
            main.idleFor(Duration.ofSeconds(30))
            dns.sent(bytes, bytes.size)
            main.idleFor(Duration.ofSeconds(1))
            val answer = codedDnsPacket(true)
            if (drop) dns.deliveryFailed(answer, answer.size) else dns.satisfied(answer, answer.size)
            main.idleFor(Duration.ofSeconds(5))
            assertEquals(listOf(true), changes)
            assertTrue(dns.sample().unconfirmed)
            assertNull(dns.sample().lastMs)
            assertEquals(if (drop) 1L else 0L, dns.sample().tunDrops)
            dns.close()
        }
    }

    @Test fun firstDeadlineSurvivesLateSendAndSuccessfulRetryAcrossOriginalExpiry() {
        val dns = wireMonitor()
        val query = codedDnsPacket(false)
        dns.observe(query, query.size, false)
        main.idleFor(Duration.ofMillis(200))
        dns.sent(query, query.size)
        main.idleFor(Duration.ofMillis(29_300))
        assertEquals(listOf(true), changes)
        dns.observe(query, query.size, false)
        dns.sent(query, query.size)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(30_300L, dns.sample().oldestSentMs)
        val reply = codedDnsPacket(true)
        dns.observe(reply, reply.size, true)
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(listOf(true, false), changes)
        assertEquals(30_500L, dns.sample().lastMs)
        assertEquals(200L, dns.sample().queueMs)
        assertEquals(1, dns.sample().slow)
        assertEquals(0L, dns.sample().expired)
    }

    @Test fun pendingAgesAreLiveAndRepeatedWritesHaveAHardDeadline() {
        val dns = wireMonitor()
        val query = codedDnsPacket(false)
        dns.observe(query, query.size, false)
        main.idleFor(Duration.ofSeconds(1))
        dns.sent(query, query.size)
        val other = codedDnsPacket(false, id = 2)
        dns.observe(other, other.size, false)
        main.idleFor(Duration.ofSeconds(7))
        val now = dns.sample()
        assertEquals(1, now.unsent)
        assertEquals(7_000L, now.oldestUnsentMs)
        assertEquals(7_000L, now.oldestSentMs)
        assertNull(now.queueMs)
        repeat(3) {
            main.idleFor(Duration.ofSeconds(16))
            dns.sent(query, query.size)
        }
        main.idleFor(Duration.ofSeconds(4))
        assertEquals(2L, dns.sample().expired)
        assertTrue(dns.sample().unconfirmed)
        assertEquals(0, dns.sample().pending)
        assertEquals(listOf(true), changes)
        val reply = codedDnsPacket(true)
        dns.observe(reply, reply.size, true)
        assertNull(dns.sample().lastMs)
        assertNull(dns.sample().oldestSentMs)
    }

    @Test fun reusedPortAndIdRejectStaleNetworkRepliesWriteCallbacksAndCopies() {
        val dns = wireMonitor()
        val first = codedDnsPacket(false)
        val second = first.clone().apply { this[41]++ }
        val old = codedDnsPacket(true)
        dns.observe(first, first.size, false)
        main.idleFor(Duration.ofSeconds(6))
        dns.observe(second, second.size, false)
        dns.sent(first, first.size)
        dns.satisfied(old, old.size)
        dns.deliveryFailed(old, old.size)
        dns.observe(old, old.size, true)
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(1, dns.sample().unsent)
        assertEquals(2_000L, dns.sample().oldestUnsentMs)
        assertTrue(changes.isEmpty())
        dns.localQuery(second, second.size)
        assertEquals(1, dns.sample().pending)
        dns.localQuery(first, first.size)
        assertEquals(0, dns.sample().pending)
        main.idleFor(Duration.ofSeconds(8))
        assertTrue(changes.isEmpty())
        assertEquals(0L, dns.sample().tunDrops)
    }

    @Test fun responseSizesCountDeliveredNetworkRepliesOnly() {
        val dns = wireMonitor()
        for (size in listOf(540, 541, 1260, 1261)) {
            val query = codedDnsPacket(false)
            val reply = codedDnsPacket(true, size = size)
            dns.observe(query, query.size, false)
            dns.observe(reply, size, true)
            dns.satisfied(reply, size)
        }
        assertEquals(1L, dns.sample().smallReplies)
        assertEquals(2L, dns.sample().ednsReplies)
        assertEquals(1L, dns.sample().largerReplies)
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
