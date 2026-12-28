package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

// Exercise the codec through the stream reader and writer used by Transfer.
class RouteFrameCodecTest {
    private val direct = RouteRef(0, 1)
    private val vpn = RouteRef(1, 1)
    private val state = byteArrayOf(0x12, 0, 1, 0, 0, 0, 1, 1)
    private val data = byteArrayOf(0x10, 0, 1, 0, 0, 0, 1)
    private val stop = byteArrayOf(3)
    private fun table() = RouteTable(listOf(RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3),
        RouteGrant("test.tcp", 65534, 1)))

    private fun wire(
        bytes: ByteArray = byteArrayOf(), output: OutputStream = ByteArrayOutputStream(),
        routes: RouteTable? = table(), host: Boolean = false, change: (RouteRef, Boolean) -> Unit = { _, _ -> }
    ): PeerWire {
        // Split headers and IP bodies even when the transport buffers its own records.
        val input = object : FilterInputStream(bytes.inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(3, len))
        }
        return PeerWire(PeerStream(Closeable {}, input, output, buffered = true), {}, { throw it },
            host = host, routes = routes, onRouteState = change)
    }

    private fun ip(n: Int = 28) = ByteArray(n).apply {
        this[0] = 0x45
        this[2] = (n ushr 8).toByte()
        this[3] = n.toByte()
        this[9] = 17
        this[24] = ((n - 20) ushr 8).toByte()
        this[25] = (n - 20).toByte()
    }

    @Test fun classicBatchSkipsOnlyInvalidEntriesAndRejectsOversizedGroups() {
        val output = ByteArrayOutputStream()
        val routes = table().apply { update(direct, true); update(vpn, true) }
        val peer = PeerStream(Closeable {}, byteArrayOf().inputStream(), output, classicRoutes = true)
        PeerWire(peer, {}, { throw it }, routes = routes).use { sender ->
            sender.start()
            val group = listOf(RoutedWrite(ip(), direct) { true }, RoutedWrite(ip(), vpn) { false },
                RoutedWrite(ip(), RouteRef(0, 2)) { true }, RoutedWrite(ip(29), vpn) { true })
            sender.writeClassicBatch(group)
            assertEquals(listOf(true, false, false, true), group.map { it.sent })
            val oversized = RoutedWrite(ip(65535), vpn) { true }
            val tail = RoutedWrite(ip(), direct) { true }
            assertThrows(IOException::class.java) { sender.writeClassicBatch(listOf(oversized, tail)) }
            assertFalse(oversized.sent)
            sender.writeClassicBatch(listOf(oversized))
            assertTrue(oversized.sent)
            routes.update(RouteRef(1, 2), false)
            val retired = RoutedWrite(ip(), vpn) { true }
            sender.writeClassicBatch(listOf(retired, tail))
            assertFalse(retired.sent)
            assertTrue(tail.sent)
        }
        val buffer = ByteArray(65535)
        val live = table().apply { update(direct, true); update(vpn, true) }
        wire(output.toByteArray() + stop, routes = live).use { reader ->
            for ((ref, n) in listOf(direct to 28, vpn to 29, vpn to 65535, direct to 28)) {
                assertEquals(n, reader.read(buffer))
                assertEquals(ref, reader.readRoute)
                assertArrayEquals(ip(n), buffer.copyOf(n))
            }
            assertEquals(-1, reader.read(buffer))
        }
    }

    @Test fun classicRechecksEarlyMembersAndTheWholePolicyBeforeCommit() {
        val output = ByteArrayOutputStream()
        val routes = table().apply { update(direct, true); update(vpn, true) }
        val peer = PeerStream(Closeable {}, byteArrayOf().inputStream(), output, classicRoutes = true)
        PeerWire(peer, {}, { throw it }, routes = routes).use { sender ->
            sender.start()
            var allowed = true
            val first = RoutedWrite(ip(), direct) { allowed }
            val second = RoutedWrite(ip(), vpn) { allowed = false; true }
            sender.writeClassicBatch(listOf(first, second))
            assertFalse(first.sent)
            assertTrue(second.sent)
            assertArrayEquals(data + ip(), output.toByteArray())
            output.reset()
            var current = true
            val pending = RoutedWrite(ip(), direct) { current = false; true }
            sender.writeClassicBatch(listOf(pending)) { current }
            assertFalse(pending.sent)
            assertEquals(0, output.size())
        }
    }

    @Test fun classicFailedWriteCannotAcknowledgeAnyMember() {
        val broken = object : OutputStream() {
            override fun write(b: Int) = throw IOException("RFCOMM disconnected")
        }
        val routes = table().apply { update(direct, true); update(vpn, true) }
        val peer = PeerStream(Closeable {}, byteArrayOf().inputStream(), broken, classicRoutes = true)
        PeerWire(peer, {}, { throw it }, routes = routes).use { sender ->
            sender.start()
            val writes = listOf(RoutedWrite(ip(), direct) { true }, RoutedWrite(ip(), vpn) { true })
            assertThrows(IOException::class.java) { sender.writeClassicBatch(writes) }
            assertTrue(writes.none { it.sent })
        }
        wire(routes = routes).use { aware ->
            assertThrows(IOException::class.java) { aware.writeClassicBatch(listOf(RoutedWrite(ip(), vpn) { true })) }
        }
    }

    @Test fun maximumIpAndUnsignedFieldsSurviveBothDirections() {
        val extra = RouteRef(65534, 0xffff_ffffL)
        val packet = ip(65535).apply {
            this[9] = 6
            this[32] = 0x50
            (state + data + stop).copyInto(this, 40)
        }
        val sent = ByteArrayOutputStream()
        val returned = ByteArrayOutputStream()
        val a = table()
        wire(output = sent, routes = a, host = true).use { sender ->
            assertEquals(-1, sender.writeRouted(packet, packet.size, extra))
            assertTrue(sender.writeRouteState(extra, true))
            assertEquals(packet.size, sender.writeRouted(packet, packet.size, extra))
        }
        val ref = byteArrayOf(-1, -2, -1, -1, -1, -1)
        val expected = byteArrayOf(16) + ref + packet
        assertArrayEquals(byteArrayOf(18) + ref + byteArrayOf(1) + expected, sent.toByteArray())
        val buffer = ByteArray(65535)
        wire(sent.toByteArray() + stop, returned).use { receiver ->
            assertEquals(packet.size, receiver.read(buffer))
            assertEquals(extra, receiver.readRoute)
            assertArrayEquals(packet, buffer)
            assertEquals(packet.size, receiver.writeRouted(buffer, packet.size, extra))
            assertEquals(-1, receiver.read(buffer))
            assertNull(receiver.readRoute)
        }
        assertArrayEquals(expected, returned.toByteArray())
        wire(returned.toByteArray(), routes = a, host = true).use {
            assertEquals(packet.size, it.read(buffer))
            assertEquals(extra, it.readRoute)
        }
    }

    @Test fun noDataBeforeReadyOrAfterRevocationAndNoDuplicateNotifications() {
        val blocked = state.clone().apply { this[6] = 2; this[7] = 0 }
        val later = state.clone().apply { this[6] = 3 }
        val early = data + ip()
        val future = data.clone().apply { this[6] = 3 } + ip()
        val denied = data.clone().apply { this[6] = 2 } + ip()
        val bytes = early + state + state + future + blocked + denied + state + later + early + future + stop
        val changes = mutableListOf<Pair<RouteRef, Boolean>>()
        val routes = table()
        wire(bytes, routes = routes, change = { ref, ready ->
            assertEquals(ready, routes.permits(ref, 17))
            changes.add(ref to ready)
        }).use {
            assertEquals(28, it.read(ByteArray(28)))
            assertEquals(RouteRef(1, 3), it.readRoute)
            assertEquals(-1, it.read(ByteArray(28)))
        }
        assertEquals(listOf(vpn to true, RouteRef(1, 2) to false, RouteRef(1, 3) to true), changes)
    }

    @Test fun malformedHeadersAndTruncationCannotBecomeLegacyPacketsOrControls() {
        val bad = listOf(ip(), byteArrayOf(17), state + state.clone().apply { this[7] = 0 },
            state.clone().apply { this[7] = 2 }, state.clone().apply { this[6] = 0 },
            state.clone().apply { this[2] = 2 }, data.clone().apply { this[6] = 0 } + ip(),
            data.clone().apply { this[2] = 2 } + ip(), data + ip().apply { this[3] = 19 },
            data + ip().apply { this[0] = 0x4f })
        for (bytes in bad) wire(bytes + stop).use {
            assertThrows(IOException::class.java) { it.read(ByteArray(64)) }
        }
        val complete = state + data + ip()
        for (i in complete.indices) wire(complete.copyOf(i)).use {
            assertThrows(EOFException::class.java) { it.read(ByteArray(28)) }
        }
        wire(state + stop, host = true).use {
            assertThrows(IOException::class.java) { it.read(ByteArray(28)) }
        }
    }

    @Test fun legacyAndNegotiatedWritersCannotMixFormats() {
        val sent = ByteArrayOutputStream()
        wire(data + ip(), sent, routes = null).use {
            assertThrows(IOException::class.java) { it.read(ByteArray(28)) }
            assertThrows(IOException::class.java) { it.writeRouted(ip(), 28, vpn) }
            assertThrows(IOException::class.java) { it.writeRouteState(vpn, true) }
            assertEquals(28, it.write(ip(), 28))
        }
        assertArrayEquals(ip(), sent.toByteArray())
        sent.reset()
        val routes = table()
        routes.update(vpn, true)
        wire(output = sent, routes = routes).use {
            assertThrows(IOException::class.java) { it.write(ip(), 28) }
            assertThrows(IOException::class.java) { it.writeBatch(ip(), 0, 28) }
            assertThrows(IOException::class.java) { it.writeRouteState(vpn, false) }
            assertThrows(IOException::class.java) { it.writeRouted(ip() + stop, 29, vpn) }
            assertEquals(-1, it.writeRouted(ip(), 28, vpn) { false })
            it.close()
            assertEquals(0, it.writeRouted(ip(), 28, vpn))
        }
        assertEquals(0, sent.size())
    }

    @Test fun tcpOnlyGrantDropsUdpInBothDirections() {
        val extra = RouteRef(65534, 1)
        val routes = table()
        routes.update(extra, true)
        val wrong = data.clone().apply { this[1] = -1; this[2] = -2 } + ip()
        val sent = ByteArrayOutputStream()
        wire(wrong + stop, sent, routes, host = true).use {
            assertEquals(-1, it.writeRouted(ip(), 28, extra))
            assertEquals(-1, it.read(ByteArray(28)))
        }
        assertEquals(0, sent.size())
    }

    @Test fun concurrentInitialStatesAreSerializedAndNotMerged() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val output = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                writing.countDown()
                check(release.await(3, SECONDS))
                super.write(b, off, len)
            }
        }
        val routes = table()
        val workers = Executors.newFixedThreadPool(2)
        try {
            wire(output = output, routes = routes, host = true).use { peer ->
                val first = workers.submit<Boolean> { peer.writeRouteState(direct, true) }
                assertTrue(writing.await(3, SECONDS))
                assertFalse(routes.permits(direct, 17))
                val second = workers.submit<Boolean> { peer.writeRouteState(vpn, true) }
                release.countDown()
                assertTrue(first.get(3, SECONDS))
                assertTrue(second.get(3, SECONDS))
                assertFalse(peer.writeRouteState(vpn, true))
                assertTrue(peer.writeRouteState(RouteRef(1, 2), false))
                assertEquals(-1, peer.writeRouted(ip(), 28, vpn))
            }
            val expected = state.clone().apply { this[2] = 0 } + state +
                state.clone().apply { this[6] = 2; this[7] = 0 }
            assertArrayEquals(expected, output.toByteArray())
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun firstPacketDuringReadyPublicationRequiresSuccessfulWrite() {
        for (success in listOf(true, false)) {
            val published = CountDownLatch(1)
            val release = CountDownLatch(1)
            val output = object : ByteArrayOutputStream() {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    super.write(b, off, len)
                    published.countDown()
                    check(release.await(3, SECONDS))
                    if (!success) throw IOException("Failed READY")
                }
            }
            val workers = Executors.newFixedThreadPool(2)
            try {
                val table = table()
                wire(data + ip() + stop, output, table, host = true).use { peer ->
                    val writing = workers.submit<Boolean> {
                        try { peer.writeRouteState(vpn, true) } catch (_: IOException) { false }
                    }
                    assertTrue(published.await(3, SECONDS))
                    val reading = workers.submit<Int> { peer.read(ByteArray(28)) }
                    assertThrows(java.util.concurrent.TimeoutException::class.java) {
                        reading.get(20, java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                    assertFalse(table.permits(vpn, 17))
                    release.countDown()
                    assertEquals(success, writing.get(3, SECONDS))
                    assertEquals(if (success) 28 else -1, reading.get(3, SECONDS))
                }
            } finally {
                release.countDown()
                workers.shutdownNow()
            }
        }
    }

    @Test fun stateWriteFailurePropagatesAndNeverPublishesReady() {
        val output = object : OutputStream() {
            override fun write(b: Int) { throw IOException("Disconnected") }
        }
        val routes = table()
        routes.update(direct, true)
        wire(output = output, routes = routes, host = true).use {
            assertThrows(IOException::class.java) { it.writeRouteState(vpn, true) }
            assertFalse(routes.permits(vpn, 6))
            assertThrows(IOException::class.java) { it.writeRouteState(RouteRef(0, 2), false) }
            assertFalse(routes.permits(direct, 6))
        }
    }
}
