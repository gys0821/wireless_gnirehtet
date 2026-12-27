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
    ) : RouteConnector {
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

    private class Fixture : Closeable {
        val vpnSource = Source(RouteGrant(APP_VPN_KEY, 1, 3))
        val thirdSource = Source(RouteGrant("test.tcp", 257, 1))
        val registry = RouteRegistry(listOf(vpnSource, thirdSource))
        val table = RouteTable(checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY, "test.tcp"))))
        val states = LinkedBlockingQueue<Pair<RouteRef, Boolean>>()
        val writes = LinkedBlockingQueue<Pair<RouteRef, ByteArray>>()
        val errors = LinkedBlockingQueue<Fault>()
        @Volatile var beforeWrite: () -> Unit = {}
        val mux = RelayMux(registry, table,
            state = { ref, ready ->
                table.update(ref, ready)
                states.add(ref to ready)
            },
            write = { packet, ref, current ->
                beforeWrite()
                current() && writes.add(ref to packet)
            },
            failure = { fault, _ -> errors.add(fault) })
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

    private fun runMux(test: Fixture.() -> Unit) {
        Fixture().use { f ->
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

    @Test fun aStalledVpnQueueCannotBlockDirectTraffic() = runMux {
        val release = CountDownLatch(1)
        vpn.send = { release.await(5, SECONDS) }
        try {
            val request = packet(31007, tcp = false)
            mux.submit(vpn.ref, request, request.size)
            assertArrayEquals(request, vpn.accepted.next())
            repeat(128) { mux.submit(vpn.ref, request, request.size) }
            assertTrue(mux.discarded > 0)
            exchange(direct, 31008)
            vpnSource.change(false)
            assertFalse(states.next().second)
            exchange(direct, 31008)
        } finally {
            release.countDown()
        }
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
