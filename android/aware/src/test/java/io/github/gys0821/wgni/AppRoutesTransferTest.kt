package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

// Two real Transfer peers and the TUN pump. Only Android UID lookup, the
// external VPN connector and Termux's side of the relay socket are simulated.
class AppRoutesTransferTest {
    private val tun = TestTun()
    private val a = LinkedBlockingQueue<String>()
    private val b = LinkedBlockingQueue<String>()
    private val readiness = LinkedBlockingQueue<Boolean>()
    private val vpn = Source()
    @Volatile private var sharedPortOwner: () -> Int = { 10101 }
    private val receiver = ReceiverRoutes(RoutePolicy(mapOf(10101 to APP_VPN_KEY)),
        owner = { _, local, _ ->
            when (local.port) {
                34000 -> sharedPortOwner()
                in 32000..32999 -> 10101
                else -> 10102
            }
        },
        // Test protocol ordering independent of host scheduling. The 100 ms
        // cutoff and overflow are driven explicitly in FlowClassifierTest.
        nanoTime = { 0L }, status = { readiness.add(it) })

    private class Connector(override val ref: RouteRef, val reply: (ByteArray) -> Unit) : RouteConnector {
        val incoming = LinkedBlockingQueue<ByteArray>()
        @Volatile var closed = false
        override fun trySend(packet: OwnedPacket) = !closed && incoming.offer(packet.bytes)
        override fun close() { closed = true }
    }

    private class Source : RouteSource {
        override val grant = RouteGrant(APP_VPN_KEY, 1, 3)
        val opened = LinkedBlockingQueue<Connector>()
        @Volatile var change: ((Boolean) -> Unit)? = null
        override fun watch(changed: (Boolean) -> Unit): Closeable {
            change = changed
            changed(false)
            return Closeable { change = null }
        }
        override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit) =
            Connector(ref, reply).also { opened.add(it) }
    }

    private fun listener() = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 3000 }
    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(3, SECONDS)
        ?: throw AssertionError("Timed out (A=$a, B=$b)")

    private fun packet(port: Int, tcp: Boolean = false, reply: Boolean = false): ByteArray {
        val local = 0x0a000002 // 10.0.0.2
        val remote = 0xc000022a.toInt() // 192.0.2.42
        return ByteBuffer.allocate(if (tcp) 40 else 30).apply {
            put(0, 0x45)
            putShort(2, capacity().toShort())
            put(8, 64)
            put(9, if (tcp) 6 else 17)
            putInt(12, if (reply) remote else local)
            putInt(16, if (reply) local else remote)
            putShort(20, (if (reply) 31417 else port).toShort())
            putShort(22, (if (reply) port else 31417).toShort())
            if (tcp) {
                putInt(24, if (reply) 200 else 100)
                if (reply) putInt(28, 101)
                put(32, 0x50)
                put(33, if (reply) 0x12 else 0x02)
            } else {
                putShort(24, 10)
                putShort(28, 0x1012) // DATA and STATE values inside a payload.
            }
        }.array()
    }

    private fun provider(registry: RouteRegistry?) = Transfer(
        protect = { false }, establish = { null }, enhanced = true, window = 42,
        providerRoutes = registry, admit = { a.add("admit"); true },
        active = { a.add("active") }, failure = { fault, _ -> a.add(fault.name) })

    private fun guest(tunnel: TunnelSession?, routes: ReceiverRoutes?, enhanced: Boolean = true) = Transfer(
        protect = { true }, establish = { b.add("establish"); null }, enhanced = enhanced,
        receiverRoutes = routes, tunnel = tunnel, active = { b.add("active") },
        failure = { fault, _ -> b.add(fault.name) })

    private fun connected(routed: Boolean, exchange: (Transfer, Socket) -> Unit) {
        TunnelSession { fault, _ -> b.add(fault.name) }.use { tunnel ->
            tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
            provider(RouteRegistry(listOf(vpn))).use { host ->
                guest(tunnel, if (routed) receiver else null).use { peer ->
                    listener().use { server ->
                        peer.connect(server.localSocketAddress as InetSocketAddress) {}
                        host.bridge(server.accept(), server.localPort)
                        server.accept().use { relay ->
                            relay.soTimeout = 3000
                            DataOutputStream(relay.getOutputStream()).writeInt(0x10120301)
                            assertEquals("admit", a.next())
                            assertEquals("active", a.next())
                            assertEquals("active", b.next())
                            assertEquals(routed, host.hasRoutes)
                            assertEquals(routed, peer.hasRoutes)
                            exchange(peer, relay)
                            host.requestStop()
                            assertEquals(Fault.REMOTE_STOP.name, b.next())
                            assertTrue(a.isEmpty())
                        }
                    }
                }
            }
        }
        assertTrue(tun.closed)
        assertNull(vpn.change)
    }

    private fun direct(relay: Socket, port: Int, tcp: Boolean = false) {
        val request = packet(port, tcp)
        tun.send(request)
        val frame = ByteArray(65535)
        val n = Frames.read(DataInputStream(relay.getInputStream()), frame)
        assertArrayEquals(request, frame.copyOf(n))
        val response = packet(port, tcp, reply = true)
        relay.getOutputStream().write(response)
        assertArrayEquals(response, tun.incoming.next())
    }

    private fun selected(path: Connector, port: Int, tcp: Boolean = false) {
        val request = packet(port, tcp)
        tun.send(request)
        assertArrayEquals(request, path.incoming.next())
        val response = packet(port, tcp, reply = true)
        path.reply(response)
        assertArrayEquals(response, tun.incoming.next())
    }

    private fun enableVpn(): Connector {
        checkNotNull(vpn.change)(true)
        assertTrue(readiness.next())
        return vpn.opened.next()
    }

    @Test fun bothAppsRoundTripToTheSameEndpointAndOnlySelectedFlowsStopWhenRevoked() {
        connected(routed = true) { peer, relay ->
            assertFalse(readiness.next())
            tun.send(packet(32001)) // no ready STATE yet
            direct(relay, 31001)
            assertEquals(1L, peer.sample().filtered)
            val first = enableVpn()
            selected(first, 32002)
            direct(relay, 31002, tcp = true)
            selected(first, 32003, tcp = true)
            // Loopback can deliver the reply before writeRouted returns and
            // updates its counters. Wait for accounting, then check exact sizes.
            val deadline = System.nanoTime() + SECONDS.toNanos(2)
            while (peer.sample().routes.values.sumOf { it.sent } < 140 && System.nanoTime() < deadline)
                Thread.sleep(2)
            val sample = peer.sample()
            assertEquals(140L, sample.received) // Original IP bytes, excluding route headers.
            assertEquals(RouteSample(true, 70L, 70L), sample.routes[APP_VPN_KEY])
            assertEquals(RouteSample(true, 70L, 70L), sample.routes[APP_DIRECT_KEY])

            checkNotNull(vpn.change)(false)
            assertFalse(readiness.next())
            assertTrue(first.closed)
            first.reply(packet(32002, reply = true))
            tun.send(packet(32002))
            tun.send(packet(32004, tcp = true))
            // Pass through both the UDP writer and the SYN owner worker.
            // Either fallback would put the wrong request on the stream.
            direct(relay, 31001)
            direct(relay, 31003, tcp = true)
            assertEquals(3L, peer.sample().filtered)
            assertTrue(first.incoming.isEmpty())
            val replacement = enableVpn()
            assertTrue(replacement.ref.epoch > first.ref.epoch)
            first.reply(packet(32002, reply = true))
            selected(replacement, 32005)
            assertTrue(tun.incoming.isEmpty())
        }
    }

    @Test fun unresolvedUdpCannotInheritTheNextOwnersDirectRouteWhenVpnIsBlocked() {
        connected(routed = true) { peer, relay ->
            assertFalse(readiness.next())
            tun.send(packet(32001))
            direct(relay, 31001)
            assertEquals(1L, peer.sample().filtered)

            val started = CountDownLatch(1)
            val reassigned = CountDownLatch(1)
            sharedPortOwner = {
                started.countDown()
                check(reassigned.await(3, SECONDS))
                -1
            }
            val old = packet(34000).apply { this[28] = 0x58; this[29] = 0x30 }
            tun.send(old)
            assertTrue(started.await(3, SECONDS))
            sharedPortOwner = { 10102 }
            reassigned.countDown()

            // Both round trips compare exact frames. Retrying the old lookup
            // would put its distinct payload ahead of the new owner's UDP.
            direct(relay, 31002, tcp = true)
            direct(relay, 34000)
            assertEquals(1L, peer.sample().unknownOwners)
            assertEquals(2L, peer.sample().filtered)
            assertTrue(vpn.opened.isEmpty())
        }
    }

    @Test fun reassignedUdpPortQuarantinesBothLateRepliesAndNewRequests() {
        connected(routed = true) { peer, relay ->
            assertFalse(readiness.next())
            val path = enableVpn()
            selected(path, 34000)
            sharedPortOwner = { 10102 }
            path.reply(packet(34000, reply = true))
            selected(path, 32001) // A later reply on the same path must arrive first at the TUN.
            assertEquals(1L, peer.sample().filtered)

            tun.send(packet(34000))
            direct(relay, 31001)
            assertEquals(2L, peer.sample().filtered)
            assertTrue(path.incoming.isEmpty())
            assertTrue(tun.incoming.isEmpty())
        }
    }

    @Test fun routesDisabledKeepsTheExistingAckAndBareRelayEvenOnANewProvider() {
        connected(routed = false) { _, relay ->
            direct(relay, 32001)
            direct(relay, 32002, tcp = true)
            assertNull(vpn.change)
            assertTrue(vpn.opened.isEmpty())
            assertTrue(readiness.isEmpty())
        }
    }

    @Test fun refusalNeverAdmitsAProviderOrEstablishesTheVpn() {
        for (registry in listOf(null, RouteRegistry(emptyList()))) {
            provider(registry).use { host ->
                guest(null, receiver).use { peer ->
                    listener().use { server ->
                        peer.connect(server.localSocketAddress as InetSocketAddress) {}
                        host.bridge(server.accept(), server.localPort)
                        assertEquals(Fault.ROUTE_DENIED.name, a.next())
                        assertEquals(Fault.ROUTE_DENIED.name, b.next())
                        assertEquals(0L, peer.sample().sent)
                        assertFalse(peer.hasRoutes)
                        server.soTimeout = 100
                        assertThrows(SocketTimeoutException::class.java) { server.accept() }
                    }
                }
            }
        }
    }

    @Test fun unsupportedOrOldPeersCannotDowngradeTheReceiver() {
        for (enhanced in listOf(false, true)) {
            guest(null, receiver, enhanced).use { peer ->
                listener().use { server ->
                    peer.connect(server.localSocketAddress as InetSocketAddress) {}
                    server.accept().use { old ->
                        old.soTimeout = 3000
                        if (enhanced) {
                            DataOutputStream(old.getOutputStream()).apply {
                                writeInt(0x57473031)
                                writeLong(42)
                            }
                            assertEquals(RouteHandshake.REQUEST, old.getInputStream().read())
                            old.shutdownOutput()
                        }
                        val expected = if (enhanced) Fault.ROUTE_HANDSHAKE else Fault.ROUTE_TRANSPORT
                        assertEquals(expected.name, b.next())
                        assertFalse(peer.hasRoutes)
                        assertEquals(0L, peer.sample().sent)
                    }
                }
            }
        }
    }
}
