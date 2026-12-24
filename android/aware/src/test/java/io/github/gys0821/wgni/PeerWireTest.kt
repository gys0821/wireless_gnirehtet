package io.github.gys0821.wgni

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.PriorityQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.junit.Assert.*
import org.junit.Test

class PeerWireTest {
    private val companionCode = "A".repeat(43)

    // Advance directly to the wake-up time. The watchdog never uses wall time in these tests.
    internal class Timer : ScheduledThreadPoolExecutor(1) {
        var now = 0L
        private val checks = PriorityQueue<Pair<Long, Runnable>>(compareBy { it.first })

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            if (delay == 0L) return super.schedule(command, delay, unit)
            checks.add(now + unit.toMillis(delay) to command)
            return super.schedule(command, 1, TimeUnit.DAYS)
        }

        fun advanceTo(target: Long) {
            while (!isShutdown) {
                val due = checks.peek()?.first ?: break
                if (due > target) break
                advance(due - now)
            }
            now = target
        }

        fun advance(ms: Long) {
            now += ms
            while (!isShutdown) {
                val due = checks.peek()?.first ?: break
                if (due > now) break
                checks.remove().second.run()
            }
        }
    }

    private class Peer(data: ByteArray = byteArrayOf()) : Socket() {
        val timer = Timer()
        val events = LinkedBlockingQueue<String>()
        val sent = LinkedBlockingQueue<ByteArray>()
        val closed = CountDownLatch(1)
        val input = data.inputStream()
        var output: OutputStream = object : OutputStream() {
            override fun write(b: Int) { sent.add(byteArrayOf(b.toByte())) }
            override fun write(b: ByteArray, off: Int, len: Int) { sent.add(b.copyOfRange(off, off + len)) }
        }

        override fun getInputStream(): InputStream = input
        override fun getOutputStream(): OutputStream = output
        override fun close() = closed.countDown()
        fun wire(coded: Boolean = false, onLate: () -> Unit = {}) =
            PeerWire(PeerStream(this), { events.add("timeout") }, { events.add("error") }, { timer.now }, timer,
                onLate, coded = coded)
        fun selectable(host: Boolean, offers: Set<Transport> = setOf(Transport.CLASSIC, Transport.CODED),
                       companionCode: String? = null, onCompanion: (() -> Unit)? = null,
                       onBoost: (() -> Unit)? = null) =
            PeerWire(PeerStream(this, input, output, companionCode = companionCode),
                { events.add("timeout") }, { events.add("error") }, { timer.now }, timer,
                host = host, offers = offers, onBoost = onBoost, onCompanion = onCompanion,
                onSwitch = { events.add("switch $it") }, onRejected = { events.add("reject $it") })
        fun expect(vararg bytes: Byte) = assertArrayEquals(bytes, sent.poll(3, SECONDS))
    }

    private fun packet(n: Int = 28) = ByteArray(n).apply {
        this[0] = 0x45
        this[2] = (n ushr 8).toByte()
        this[3] = n.toByte()
        this[9] = 17
        this[24] = ((n - 20) ushr 8).toByte()
        this[25] = (n - 20).toByte()
        // Control values inside ordinary payload/header fields must be preserved.
        this[16] = 1
        this[17] = 2
        this[18] = 3
    }

    @Test fun controlsStayBetweenCompletePacketsAndExplicitStopIsDistinctFromEof() {
        val small = packet()
        val large = packet(65535)
        val peer = Peer(byteArrayOf(1) + small + byteArrayOf(2) + large + byteArrayOf(3))
        peer.wire().use { wire ->
            wire.start()
            val buf = ByteArray(65535)
            assertEquals(small.size, wire.read(buf))
            assertArrayEquals(small, buf.copyOf(small.size))
            peer.expect(2)
            assertEquals(large.size, wire.read(buf))
            assertArrayEquals(large, buf)
            wire.write(buf, large.size)
            assertArrayEquals(large, peer.sent.poll(3, SECONDS))
            assertEquals(-1, wire.read(buf))
            peer.timer.advance(120_000)
            assertTrue(peer.events.isEmpty())
            assertTrue(peer.sent.isEmpty())
        }
        for (broken in listOf(byteArrayOf(), small.copyOf(19), small.copyOf(27))) {
            Peer(broken).wire().use { wire ->
                assertThrows(EOFException::class.java) { wire.read(ByteArray(40)) }
            }
        }
    }

    @Test fun bufferedPlaintextAloneNeverExtendsTheCodedTimeout() {
        val peer = Peer()
        val bytes = packet(65535)
        val input = object : InputStream() {
            var offset = 0
            override fun read(): Int {
                if (offset % 16384 == 0) peer.timer.advanceTo((offset / 16384 + 1) * 21000L)
                if (peer.events.isNotEmpty()) return -1
                return bytes[offset++].toInt() and 255
            }
        }
        PeerWire(PeerStream(peer, input, peer.output, buffered = true),
            { peer.events.add("timeout") }, { fail() }, { peer.timer.now }, peer.timer, coded = true).use {
            it.start()
            assertThrows(EOFException::class.java) { it.read(ByteArray(bytes.size)) }
            assertEquals("timeout", peer.events.poll())
        }
    }

    @Test fun rejectsUnknownControlBadHeaderAndPartialOrConcatenatedWrites() {
        for (invalid in listOf(byteArrayOf(4), packet().apply { this[0] = 0x4f },
            packet().apply { this[3] = 0 })) {
            Peer(invalid).wire().use { wire ->
                assertThrows(IOException::class.java) { wire.read(ByteArray(40)) }
            }
        }
        val peer = Peer()
        peer.wire().use { wire ->
            for (invalid in listOf(byteArrayOf(3), packet().copyOf(27), packet() + packet())) {
                assertThrows(IOException::class.java) { wire.write(invalid, invalid.size) }
            }
            assertTrue(peer.sent.isEmpty())
        }
    }

    @Test fun classicBatchChecksEveryFrameBeforeWritingAndKeepsControlsSeparate() {
        val peer = Peer()
        val first = packet()
        val second = packet(1500)
        val payload = first + second
        val offset = 5
        val buf = ByteArray(offset) + payload + byteArrayOf(3)
        peer.wire().use { wire ->
            wire.start()
            for ((start, size) in listOf(-1 to 28, 0 to Int.MAX_VALUE, offset to payload.size - 1,
                offset to payload.size + 1, offset to 0, Int.MAX_VALUE to 28)) {
                assertThrows(IOException::class.java) { wire.writeBatch(buf, start, size) }
            }
            for (bad in listOf(first + byteArrayOf(3) + second, first + first.clone().apply { this[0] = 0x4f })) {
                assertThrows(IOException::class.java) { wire.writeBatch(bad, 0, bad.size) }
            }
            assertNull(peer.sent.poll())
            assertEquals(payload.size, wire.writeBatch(buf, offset, payload.size))
            assertArrayEquals(payload, peer.sent.poll(3, SECONDS))
            wire.requestStop()
            assertEquals(0, wire.writeBatch(buf, offset, payload.size))
            peer.expect(3)
            peer.timer.advance(300)
            assertTrue(peer.closed.await(3, SECONDS))
            assertNull(peer.sent.poll())
        }
    }

    @Test fun standbyHintRequiresNegotiationAndOnlyTravelsFromBToA() {
        for (host in listOf(false, true)) {
            val peer = Peer(byteArrayOf(7) + packet())
            peer.selectable(host).use { wire ->
                wire.start()
                assertFalse(wire.boost())
                assertThrows(IOException::class.java) { wire.read(ByteArray(40)) }
                assertTrue(peer.events.isEmpty())
            }
            val legacy = Peer(byteArrayOf(7) + packet())
            legacy.selectable(host, emptySet()) { fail("Legacy standby hint") }.use { wire ->
                wire.start()
                assertFalse(wire.boost())
                assertThrows(IOException::class.java) { wire.read(ByteArray(40)) }
            }
        }
        val receiver = Peer(byteArrayOf(7) + packet())
        receiver.selectable(false) { fail("B cannot receive standby hints") }.use { wire ->
            wire.start()
            assertThrows(IOException::class.java) { wire.read(ByteArray(40)) }
        }
    }

    @Test fun standbyHintRefreshesPeerAgeWithoutAnEchoOrTargetByte() {
        val peer = Peer(ByteArray(1000) { 7 })
        peer.selectable(true) { peer.events.add("boost") }.use { wire ->
            wire.start()
            assertFalse(wire.boost())
            peer.timer.advance(19_000)
            // Reading continues after the one-byte hint, up to the test stream's EOF.
            assertThrows(EOFException::class.java) { wire.read(ByteArray(40)) }
            assertEquals("boost", peer.events.poll())
            assertEquals(0L, wire.lastResponseMs())
            assertEquals(0, wire.pongs)
            peer.timer.advance(20_000)
            peer.expect(1)
            assertTrue(peer.events.isEmpty())
        }
    }

    @Test fun companionRequestRequiresNegotiationAndOnlyTravelsFromBToA() {
        fun reject(host: Boolean, code: String?, callback: (() -> Unit)? = { fail("Unexpected request") }) {
            val peer = Peer(byteArrayOf(9) + packet())
            peer.selectable(host, companionCode = code, onCompanion = callback).use { wire ->
                wire.start()
                if (host || code == null) assertFalse(wire.requestCompanion())
                assertThrows(IOException::class.java) { wire.read(ByteArray(40)) }
                assertTrue(peer.sent.isEmpty())
                assertTrue(peer.events.isEmpty())
            }
        }
        reject(true, null)
        reject(false, null)
        reject(false, companionCode)
        reject(true, companionCode, callback = null)
    }

    @Test fun companionRequestsStayBetweenPacketsAndAllowRetryAfterOneSecondWithoutSwitchOffers() {
        val data = packet(40).apply { fill(9, 28) }
        val peer = Peer(ByteArray(1000) { 9 } + data + byteArrayOf(9) + data + byteArrayOf(9) + data)
        var requests = 0
        peer.selectable(true, emptySet(), companionCode, onCompanion = { requests++ }).use { wire ->
            wire.start()
            assertFalse(wire.requestCompanion())
            val buf = ByteArray(data.size)
            for ((delay, expected) in listOf(0L to 1, 999L to 1, 1L to 2)) {
                peer.timer.advance(delay)
                assertEquals(data.size, wire.read(buf))
                assertArrayEquals(data, buf)
                assertEquals(expected, requests)
                assertTrue(peer.sent.isEmpty())
            }
        }
    }

    @Test fun backpressuredStandbyAndCompanionHintsCoalesceWithoutDisturbingASwitch() {
        val data = packet(40).apply { this[28] = 7 }
        val peer = Peer(byteArrayOf(5, 4) + data + byteArrayOf(3))
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val output = peer.output
        peer.output = object : OutputStream() {
            override fun write(b: Int) = output.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) {
                blocked.countDown()
                release.await(3, SECONDS)
                output.write(b, off, len)
            }
        }
        peer.selectable(false, companionCode = companionCode) { fail("Unexpected echo") }.use { wire ->
            assertFalse(wire.boost())
            assertFalse(wire.requestCompanion())
            wire.start()
            assertTrue(wire.requestSwitch(Transport.CODED))
            assertTrue(blocked.await(3, SECONDS))
            repeat(1_000) {
                assertTrue(wire.boost())
                assertTrue(wire.requestCompanion())
            }
            peer.timer.advance(20_000)
            release.countDown()
            peer.expect(4, 4)
            peer.expect(7)
            peer.expect(9)
            peer.expect(1)
            val buf = ByteArray(40)
            assertEquals(data.size, wire.read(buf))
            assertArrayEquals(data, buf)
            assertEquals("switch CODED", peer.events.poll())
            assertEquals(-1, wire.read(buf))
            assertFalse(wire.boost())
            assertFalse(wire.requestCompanion())
        }
    }

    @Test fun switchFramesRequireDirectionAnOfferedMethodAndAnOutstandingRequest() {
        assertEquals(setOf(Transport.AWARE, Transport.CLASSIC, Transport.CODED), WireMethods.decode(7))
        assertNull(WireMethods.bit(Transport.AUTO))
        for (host in listOf(false, true)) {
            val invalid = if (host) listOf(byteArrayOf(5, 2), byteArrayOf(6, 2), byteArrayOf(4, 0),
                byteArrayOf(4, 1), byteArrayOf(4, 6), byteArrayOf(4, 8))
            else listOf(byteArrayOf(4, 2), byteArrayOf(5, 2), byteArrayOf(6, 2))
            for (bytes in invalid) {
                val peer = Peer(bytes + packet())
                peer.selectable(host).use { wire ->
                    wire.start()
                    assertThrows(IOException::class.java) { wire.read(ByteArray(40)) }
                    assertTrue(peer.events.isEmpty())
                    assertTrue(peer.sent.isEmpty())
                }
            }
        }
        for (signal in listOf<Byte>(5, 6)) {
            val peer = Peer(byteArrayOf(signal, 2) + packet())
            peer.selectable(false).use { wire ->
                wire.start()
                assertFalse(wire.requestSwitch(Transport.AUTO))
                assertTrue(wire.requestSwitch(Transport.CODED))
                peer.expect(4, 4)
                assertThrows(IOException::class.java) { wire.read(ByteArray(40)) }
                assertTrue(peer.events.isEmpty())
            }
        }
    }

    @Test fun switchRequestsRemainLocalAndCannotBeOverwritten() {
        val data = packet(40).apply { byteArrayOf(4, 2, 5, 4, 6, 1).copyInto(this, 28) }
        val peer = Peer(byteArrayOf(4, 2) + data + byteArrayOf(4, 4) + data)
        peer.selectable(true).use { wire ->
            wire.start()
            val buf = ByteArray(40)
            assertEquals(data.size, wire.read(buf))
            assertArrayEquals(data, buf)
            assertEquals("switch CLASSIC", peer.events.poll())
            assertThrows(IOException::class.java) { wire.read(buf) }
            assertTrue(peer.events.isEmpty())
            assertTrue(peer.sent.isEmpty())
        }
    }

    @Test fun cancelledOrFailedAckCannotCompleteSwitch() {
        for (fail in listOf(false, true)) {
            val peer = Peer(byteArrayOf(4, 4) + packet())
            val blocked = CountDownLatch(1)
            val finished = CountDownLatch(1)
            peer.output = object : OutputStream() {
                override fun write(b: Int) {
                    if (fail) throw IOException("write failed")
                    blocked.countDown()
                    peer.closed.await(3, SECONDS)
                }
            }
            peer.selectable(true).use { wire ->
                wire.start()
                wire.read(ByteArray(40))
                assertEquals("switch CODED", peer.events.poll())
                assertTrue(wire.answerSwitch(Transport.CODED) { finished.countDown() })
                if (fail) assertEquals("error", peer.events.poll(3, SECONDS))
                else assertTrue(blocked.await(3, SECONDS))
            }
            assertTrue(peer.closed.await(3, SECONDS))
            assertFalse(finished.await(50, TimeUnit.MILLISECONDS))
        }
    }

    private fun PeerWire.writerLock() = PeerWire::class.java.getDeclaredField("writeLock").let {
        it.isAccessible = true
        it.get(this) as ReentrantLock
    }

    @Test fun queuedSwitchGetsTheNextTurnDuringASustainedTransfer() {
        val peer = Peer()
        val first = packet()
        val next = packet(40)
        peer.selectable(false).use { wire ->
            wire.start()
            val lock = wire.writerLock()
            // Hold the writer across the first packet until the control
            // task has definitely joined its queue.
            lock.withLock {
                assertEquals(first.size, wire.write(first, first.size))
                assertTrue(wire.requestSwitch(Transport.CODED))
                val deadline = System.nanoTime() + SECONDS.toNanos(3)
                while (!lock.hasQueuedThreads() && System.nanoTime() < deadline) Thread.sleep(1)
                assertTrue(lock.hasQueuedThreads())
            }
            assertEquals(next.size, wire.write(next, next.size))
            peer.expect(*first)
            peer.expect(4, 4)
            peer.expect(*next)
        }
    }

    @Test fun expiringAQueuedRequestCannotSendItOrCancelItsReplacement() {
        val peer = Peer()
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        peer.output = object : OutputStream() {
            override fun write(b: Int) = error("Unexpected byte")
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len == 2) peer.sent.add(b.copyOfRange(off, off + len))
                else {
                    blocked.countDown()
                    release.await(3, SECONDS)
                }
            }
        }
        val sender = Executors.newSingleThreadExecutor()
        try {
            peer.selectable(false).use { wire ->
                wire.start()
                val packet = sender.submit { wire.write(packet(), 28) }
                assertTrue(blocked.await(3, SECONDS))
                assertTrue(wire.requestSwitch(Transport.CODED))
                assertTrue(wire.cancelSwitch(Transport.CODED))
                assertTrue(wire.requestSwitch(Transport.CODED))
                release.countDown()
                packet.get(3, SECONDS)
                peer.expect(4, 4)
                assertNull(peer.sent.poll(50, TimeUnit.MILLISECONDS))
            }
        } finally {
            release.countDown()
            sender.shutdownNow()
        }
    }

    @Test fun cancellingAnInFlightRequestDiscardsItsLateAckEvenWithANewRequest() {
        val peer = Peer(byteArrayOf(5, 2) + packet() + byteArrayOf(5, 4) + packet())
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        peer.output = object : OutputStream() {
            override fun write(b: Int) = error("Unexpected byte")
            override fun write(b: ByteArray, off: Int, len: Int) {
                blocked.countDown()
                release.await(3, SECONDS)
                peer.sent.add(b.copyOfRange(off, off + len))
            }
        }
        peer.selectable(false).use { wire ->
            wire.start()
            assertTrue(wire.requestSwitch(Transport.CLASSIC))
            assertTrue(blocked.await(3, SECONDS))
            assertFalse(wire.cancelSwitch(Transport.CODED))
            assertTrue(wire.cancelSwitch(Transport.CLASSIC))
            assertFalse(wire.requestSwitch(Transport.CLASSIC))
            assertTrue(wire.requestSwitch(Transport.CODED))
            release.countDown()
            peer.expect(4, 2)
            peer.expect(4, 4)
            assertEquals(28, wire.read(ByteArray(40)))
            assertTrue(peer.events.isEmpty())
            assertEquals(28, wire.read(ByteArray(40)))
            assertEquals("switch CODED", peer.events.poll())
            assertFalse(wire.cancelSwitch(Transport.CODED))
        }
    }

    @Test fun aLateRejectionReleasesItsTargetWithoutResolvingTheNextRequest() {
        val peer = Peer(byteArrayOf(6, 4) + packet())
        peer.selectable(false).use { wire ->
            wire.start()
            assertTrue(wire.requestSwitch(Transport.CODED))
            peer.expect(4, 4)
            assertTrue(wire.cancelSwitch(Transport.CODED))
            assertFalse(wire.requestSwitch(Transport.CODED))
            assertEquals(28, wire.read(ByteArray(40)))
            assertTrue(peer.events.isEmpty())
            assertTrue(wire.requestSwitch(Transport.CODED))
            peer.expect(4, 4)
        }
    }

    @Test fun inboundDataResetsMissesWhileOutgoingTrafficCannotHideALostPeer() {
        val packet = packet()
        val peer = Peer(packet + packet)
        peer.wire().use { wire ->
            wire.start()
            peer.timer.advance(19_000)
            assertEquals(19_000L, wire.lastResponseMs())
            assertEquals(packet.size, wire.read(ByteArray(40)))
            assertEquals(0L, wire.lastResponseMs())
            peer.timer.advance(19_999)
            assertTrue(peer.sent.isEmpty())
            peer.timer.advance(1)
            peer.expect(1)
            peer.timer.advance(10_000)
            peer.expect(1)
            wire.read(ByteArray(40))
            peer.timer.advance(20_000)
            peer.expect(1)
            repeat(2) {
                wire.write(packet, packet.size)
                assertArrayEquals(packet, peer.sent.poll(3, SECONDS))
                peer.timer.advance(10_000)
                peer.expect(1)
            }
            peer.timer.advance(9_999)
            assertTrue(peer.events.isEmpty())
            peer.timer.advance(1)
            assertEquals("timeout", peer.events.poll())
            assertEquals(50_000L, wire.lastResponseMs())
            assertTrue(peer.closed.await(3, SECONDS))
        }
    }

    private fun Peer.expectCompletedPing(wire: PeerWire, count: Int) {
        expect(1)
        // The test stream publishes a byte just before write() returns.
        // Wait for the writer to record completion before moving the clock.
        wire.writerLock().withLock { assertEquals(count, wire.pings) }
    }

    @Test fun onlyCodedHostCanOfferRecoveryAfterTwoWrittenPingsAndFiftySecondsOfSilence() {
        for (host in listOf(true, false)) {
            val data = packet()
            val peer = Peer(data)
            PeerWire(PeerStream(peer), { fail() }, { fail() }, { peer.timer.now }, peer.timer,
                host = host, coded = true).use { wire ->
                wire.start()
                peer.timer.advance(20_000)
                peer.expectCompletedPing(wire, 1)
                peer.timer.advance(15_000)
                peer.expectCompletedPing(wire, 2)
                peer.timer.advance(14_999)
                assertFalse(wire.needsCodedStandby())
                peer.timer.advance(1)
                peer.expectCompletedPing(wire, 3)
                assertEquals(host, wire.needsCodedStandby())
                assertEquals(data.size, wire.read(ByteArray(40)))
                assertFalse(wire.needsCodedStandby())
                // Total pings from the previous quiet period don't count.
                peer.timer.advance(50_000)
                peer.expectCompletedPing(wire, 4)
                assertFalse(wire.needsCodedStandby())
                peer.timer.advance(15_000)
                peer.expectCompletedPing(wire, 5)
                assertEquals(host, wire.needsCodedStandby())
                wire.requestStop()
                assertFalse(wire.needsCodedStandby())
            }
        }
    }

    @Test fun coalescedPingsBehindABlockedWriterCannotOpenAnEarlyListener() {
        val peer = Peer()
        PeerWire(PeerStream(peer), { fail() }, { fail() }, { peer.timer.now }, peer.timer,
            host = true, coded = true).use { wire ->
            peer.delayFirstPing(wire)
            assertFalse(wire.needsCodedStandby())
        }
    }

    private fun Peer.delayFirstPing(wire: PeerWire, coded: Boolean = true, firstWakeMs: Long = 20_000L) {
        wire.start()
        wire.writerLock().withLock {
            timer.advance(firstWakeMs)
            // Release the writer one millisecond before the normal timeout.
            val interval = if (coded) 15_000L else 10_000L
            repeat(if (coded) 3 else 2) { timer.advance(interval) }
            timer.advance(interval - 1)
            assertEquals(0, wire.pings)
            assertTrue(sent.isEmpty())
        }
        expectCompletedPing(wire, 1)
    }

    @Test fun onlyCodedAllowsAResponseWindowAfterAQueuedPingFinallyLeaves() {
        for (coded in listOf(false, true)) {
            val peer = Peer()
            var warnings = 0
            peer.wire(coded) { warnings++ }.use { wire ->
                peer.delayFirstPing(wire, coded)
                assertEquals(1, warnings)
                if (coded) {
                    peer.timer.advance(1)
                    peer.timer.advance(14_998)
                    assertTrue(peer.events.isEmpty())
                }
                peer.timer.advance(1)
                assertEquals(if (coded) 94_999L else 50_000L, wire.lastResponseMs())
                assertEquals("timeout", peer.events.poll())
                assertTrue(peer.closed.await(3, SECONDS))
                assertTrue(peer.sent.isEmpty())
                assertEquals(1, warnings)
            }
        }
    }

    @Test fun codedGraceCannotExtendTheDeadlinePastNinetyFiveSecondsOfSilence() {
        val peer = Peer()
        peer.wire(coded = true).use { wire ->
            // The first watchdog wakeup ran five seconds late. The PING
            // finishes at 84.999 s and cannot earn another full 15 seconds.
            peer.delayFirstPing(wire, firstWakeMs = 25_000)
            peer.timer.advance(10_000)
            assertTrue(peer.events.isEmpty())
            peer.timer.advance(1)
            assertEquals(95_000L, wire.lastResponseMs())
            assertEquals("timeout", peer.events.poll())
        }
    }

    @Test fun ordinaryTrafficDuringCodedGraceRestoresTheNormalHeartbeat() {
        val data = packet()
        val peer = Peer(data)
        var warnings = 0
        peer.wire(coded = true) { warnings++ }.use { wire ->
            peer.delayFirstPing(wire)
            peer.timer.advance(5_000)
            assertEquals(data.size, wire.read(ByteArray(40)))
            peer.timer.advance(19_999)
            assertTrue(peer.events.isEmpty())
            assertTrue(peer.sent.isEmpty())
            peer.timer.advance(1)
            peer.expectCompletedPing(wire, 2)
            repeat(3) {
                peer.timer.advance(15_000)
                peer.expectCompletedPing(wire, 3 + it)
            }
            assertEquals(2, warnings)
            peer.timer.advance(15_000)
            assertEquals(80_000L, wire.lastResponseMs())
            assertEquals("timeout", peer.events.poll())
        }
    }

    @Test fun delayedWakeupsCountAtMostOneMissAndPongRefreshesTheClock() {
        val peer = Peer(byteArrayOf(2))
        peer.wire().use { wire ->
            wire.start()
            repeat(3) {
                peer.timer.advance(600_000)
                peer.expect(1)
                assertTrue(peer.events.isEmpty())
            }
            // PONG is consumed. The following EOF comes from the test stream.
            assertThrows(EOFException::class.java) { wire.read(ByteArray(40)) }
            assertEquals(0L, wire.lastResponseMs())
            peer.timer.advance(10_000)
            assertTrue(peer.events.isEmpty())
            peer.timer.advance(10_000)
            peer.expect(1)
        }
    }

    @Test fun lateNotificationIsPerQuietSpellAndCountersMeasureActualControls() {
        val packet = packet()
        val peer = Peer(byteArrayOf(2) + packet)
        var warnings = 0
        peer.wire { warnings++ }.use { wire ->
            wire.start()
            peer.timer.advance(20_000)
            peer.expect(1)
            assertEquals(0, warnings)
            repeat(2) {
                peer.timer.advance(10_000)
                peer.expect(1)
                assertEquals(1, warnings)
            }
            // Serialize with the writer so the last PING has completed.
            wire.write(packet, packet.size)
            assertArrayEquals(packet, peer.sent.poll(3, SECONDS))
            assertEquals(3, wire.pings)
            assertEquals(0, wire.pongs)
            wire.read(ByteArray(40))
            assertEquals(1, wire.pongs)
            peer.timer.advance(20_000)
            peer.expect(1)
            peer.timer.advance(10_000)
            assertEquals(2, warnings)
        }
    }

    @Test fun stopAllowsInFlightUploadsDuringGraceEvenIfCloseFollowsImmediately() {
        val peer = Peer()
        peer.wire().use { wire ->
            wire.start()
            wire.requestStop()
            wire.requestStop()
        }
        peer.expect(3)
        peer.timer.advance(299)
        assertEquals(1L, peer.closed.count)
        peer.timer.advance(1)
        assertTrue(peer.closed.await(3, SECONDS))
        assertTrue(peer.sent.isEmpty())
        assertTrue(peer.events.isEmpty())
    }

    @Test fun failedStopWriteClosesImmediatelyWithoutReportingTransportFailure() {
        val peer = Peer()
        peer.output = object : OutputStream() {
            override fun write(b: Int) { throw IOException("closed") }
        }
        peer.wire().use { it.requestStop() }
        assertTrue(peer.closed.await(3, SECONDS))
        assertTrue(peer.events.isEmpty())
    }

    @Test fun blockedPacketCannotPreventHeartbeatExpiryOrBoundedStop() {
        for (coded in listOf(false, true)) for (stop in listOf(false, true)) {
            val peer = Peer()
            val blocked = CountDownLatch(1)
            peer.output = object : OutputStream() {
                override fun write(b: Int) { throw AssertionError("Interleaved control byte") }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    blocked.countDown()
                    assertTrue(peer.closed.await(3, SECONDS))
                }
            }
            val sender = Executors.newSingleThreadExecutor()
            try {
                peer.wire(coded).use { wire ->
                    wire.start()
                    val write = sender.submit { wire.write(packet(), 28) }
                    assertTrue(blocked.await(3, SECONDS))
                    peer.timer.advance(20_000)
                    if (stop) {
                        wire.requestStop()
                        wire.close()
                        peer.timer.advance(300)
                        assertTrue(peer.events.isEmpty())
                    } else {
                        repeat(if (coded) 4 else 3) { peer.timer.advance(if (coded) 15_000 else 10_000) }
                        assertEquals("timeout", peer.events.poll())
                        assertEquals(0, wire.pings)
                        assertEquals(0, wire.pongs)
                    }
                    write.get(3, SECONDS)
                    assertTrue(peer.closed.await(3, SECONDS))
                }
            } finally {
                sender.shutdownNow()
            }
        }
    }

    @Test fun codedWireRelaxesHeartbeatIntervalAndMissThreshold() {
        val peer = Peer()
        val late = mutableListOf<Long>()
        PeerWire(PeerStream(peer), { peer.events.add("timeout") }, { peer.events.add("error") },
            { peer.timer.now }, peer.timer, onLate = { late.add(peer.timer.now) }, coded = true).use { wire ->
            wire.start()
            peer.timer.advance(20_000)
            peer.expectCompletedPing(wire, 1)
            assertTrue(late.isEmpty())
            // First miss at +15s triggers onLate (35s total).
            peer.timer.advance(15_000)
            peer.expectCompletedPing(wire, 2)
            assertEquals(listOf(35_000L), late)
            // Two more 15s intervals (65s total) still do not time out on Coded.
            peer.timer.advance(15_000)
            peer.expectCompletedPing(wire, 3)
            peer.timer.advance(15_000)
            peer.expectCompletedPing(wire, 4)
            assertTrue(peer.events.isEmpty())
            // Fourth missed response (80s total) expires.
            peer.timer.advance(15_000)
            assertEquals("timeout", peer.events.poll())
            assertTrue(peer.closed.await(3, SECONDS))
        }
    }
}
