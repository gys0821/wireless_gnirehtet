package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class RouteRefreshTest {
    private val tun = TestTun()
    private var medium = Transport.AWARE
    private val events = LinkedBlockingQueue<String>()
    private val selected = LinkedBlockingQueue<ByteArray>()
    private val failures = LinkedBlockingQueue<Fault>()
    private val source = object : RouteSource {
        override val grant = RouteGrant(APP_VPN_KEY, 1, 3)
        var staleReply: ((ByteArray) -> Unit)? = null
        override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit): RouteConnector {
            staleReply = reply
            return object : RouteConnector {
                override val ref = ref
                override fun trySend(packet: OwnedPacket) = selected.add(packet.bytes)
                override fun close() { events.add("retired") }
            }
        }
    }

    // The final payload byte is also the terminal control value.
    private fun datagram(reply: Boolean = false) = ByteBuffer.allocate(29).apply {
        put(0, 0x45)
        putShort(2, 29)
        put(8, 64)
        put(9, 17)
        val local = 0x0a000002
        val remote = 0xc0000201.toInt()
        putInt(12, if (reply) remote else local)
        putInt(16, if (reply) local else remote)
        putShort(20, (if (reply) 443 else 31000).toShort())
        putShort(22, (if (reply) 31000 else 443).toShort())
        putShort(24, 9)
        put(28, 0x0d)
    }.array()

    private fun listener() = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 3000 }

    private fun exchange(tunnel: TunnelSession, registry: RouteRegistry, routed: Boolean,
                         action: (Transfer, Socket) -> Unit) {
        val ready = CountDownLatch(2)
        val allowed = CountDownLatch(1)
        val receiver = if (!routed) null else ReceiverRoutes(RoutePolicy(mapOf(10001 to APP_VPN_KEY)),
            { _, _, _ -> 10001 }, nanoTime = { 0L }) { if (it) allowed.countDown() }
        val host = Transfer({ false }, { null }, ready::countDown, { fault, _ -> failures.add(fault) },
            enhanced = true, allowCompanion = true, window = 71, providerRoutes = registry, onRouteRefresh = { events.add("refresh") })
        val peer = Transfer({ true }, { error("TUN was replaced") }, ready::countDown,
            { fault, _ -> failures.add(fault) }, enhanced = true, window = 71,
            allowCompanion = true, tunnel = tunnel, receiverRoutes = receiver)
        host.use {
            peer.use {
                assertFalse(peer.canRefreshRoutes)
                assertFalse(peer.requestRouteRefresh())
                listener().use { server ->
                    if (medium.isBluetooth) {
                        val socket = Socket(server.inetAddress, server.localPort)
                        peer.bluetooth(PeerStream(socket), false, medium, "ABCDEFGHIJKLMNOP")
                        host.bluetooth(PeerStream(server.accept()), true, medium,
                            "ABCDEFGHIJKLMNOP", server.localPort)
                    } else {
                        peer.connect(server.localSocketAddress as InetSocketAddress) {}
                        host.bridge(server.accept(), server.localPort)
                    }
                    server.accept().use { relay ->
                        relay.soTimeout = 3000
                        DataOutputStream(relay.getOutputStream()).writeInt(0)
                        assertTrue(ready.await(3, SECONDS))
                        if (routed) assertTrue(allowed.await(3, SECONDS))
                        assertFalse(host.canRefreshRoutes)
                        assertFalse(host.requestRouteRefresh())
                        if (medium.isBluetooth) assertNotNull(peer.companionCode)
                        assertTrue(peer.canRefreshRoutes)
                        assertEquals(routed, host.hasRoutes)
                        assertEquals(routed, peer.hasRoutes)
                        action(peer, relay)
                        assertTrue(peer.requestRouteRefresh())
                        assertFalse(peer.canRefreshRoutes)
                        assertFalse(peer.requestRouteRefresh())
                        if (routed) assertEquals("retired", events.poll(3, SECONDS))
                        assertEquals("refresh", events.poll(3, SECONDS))
                        assertTrue(events.isEmpty())
                        assertFalse(tun.closed)
                        // The transfer has not yet been closed by the service.
                        // It must already have released the old TUN attempt.
                        tunnel.attempt().close()
                    }
                }
            }
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test fun ordinaryToSelectedToOrdinaryReusesTheTunnelAndRetiresTheOldRelay() = cycle()

    @Test fun fixedClassicRefreshKeepsTunAndCompanionSupportAcrossFreshStreams() {
        medium = Transport.CLASSIC
        cycle()
    }

    @Test fun fixedCodedRefreshKeepsTunAndCompanionSupportAcrossFreshStreams() {
        medium = Transport.CODED
        cycle()
    }

    private fun cycle() {
        TunnelSession { fault, _ -> failures.add(fault) }.use { tunnel ->
            tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
            RouteRegistry(listOf(source)).use { registry ->
                fun direct(peer: Transfer, relay: Socket) {
                    tun.send(datagram())
                    val bytes = ByteArray(29)
                    DataInputStream(relay.getInputStream()).readFully(bytes)
                    assertArrayEquals(datagram(), bytes)
                    assertTrue(peer.canRefreshRoutes)
                    relay.getOutputStream().write(datagram(true))
                    assertArrayEquals(datagram(true), tun.incoming.poll(3, SECONDS))
                    assertTrue(selected.isEmpty())
                }
                exchange(tunnel, registry, false, ::direct)
                exchange(tunnel, registry, true) { _, _ ->
                    tun.send(datagram())
                    assertArrayEquals(datagram(), selected.poll(3, SECONDS))
                }
                exchange(tunnel, registry, false) { peer, relay ->
                    checkNotNull(source.staleReply)(datagram(true).also { it[28] = 99 })
                    direct(peer, relay)
                }
            }
        }
        assertTrue(tun.closed)
    }

    @Test fun refreshRequiresAnOptedInFixedAwareProviderAtAFrameBoundary() {
        fun rejected(host: Boolean, fixed: Boolean, offers: Set<Transport> = emptySet(), coded: Boolean = false) {
            val stream = PeerStream(Closeable {}, byteArrayOf(0x0d).inputStream(), OutputStream.nullOutputStream())
            PeerWire(stream, {}, { throw it }, host = host, fixedAware = fixed, offers = offers, coded = coded).use {
                it.start()
                assertThrows(IOException::class.java) { it.read(ByteArray(65535)) }
            }
        }
        rejected(host = false, fixed = true)
        rejected(host = true, fixed = false)
        rejected(host = true, fixed = true, offers = setOf(Transport.AWARE))
        rejected(host = true, fixed = true, coded = true)
    }

    @Test fun receiverCannotSendARefreshOnAnIneligibleStream() {
        fun rejected(fixed: Boolean, offers: Set<Transport> = emptySet(), coded: Boolean = false) {
            val stream = PeerStream(Closeable {}, byteArrayOf().inputStream(), OutputStream.nullOutputStream())
            PeerWire(stream, {}, { throw it }, fixedAware = fixed, offers = offers, coded = coded).use {
                it.start()
                assertFalse(it.canRefreshRoutes())
                assertFalse(it.requestRouteRefresh())
            }
        }
        rejected(false)
        rejected(true, setOf(Transport.CLASSIC))
        rejected(true, coded = true)
    }

    @Test fun blockedWriterCannotDelayRefreshOrWriteAnotherPacketAfterIt() {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val output = object : OutputStream() {
            override fun write(value: Int) = error("Unexpected terminal byte after timeout")
            override fun write(data: ByteArray, offset: Int, length: Int) {
                entered.countDown()
                check(release.await(5, SECONDS))
            }
        }
        val stream = PeerStream(Closeable { closed.countDown() }, byteArrayOf().inputStream(), output)
        PeerWire(stream, {}, { throw it }, fixedAware = true).use { wire ->
            wire.start()
            val packet = datagram()
            val send = FutureTask { wire.write(packet, packet.size) }
            Thread(send).start()
            try {
                assertTrue(entered.await(3, SECONDS))
                val request = FutureTask { wire.requestRouteRefresh() }
                Thread(request).start()
                assertTrue(request.get(2, SECONDS))
                assertTrue(closed.await(2, SECONDS))
            } finally {
                release.countDown()
            }
            assertEquals(packet.size, send.get(3, SECONDS))
            assertEquals(0, wire.write(packet, packet.size))
        }
    }
}
