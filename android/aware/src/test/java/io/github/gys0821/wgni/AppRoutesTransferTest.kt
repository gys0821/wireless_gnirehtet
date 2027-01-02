package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

// Two real Transfer peers and the TUN pump. Only Android UID lookup, the
// external VPN connector and, except in the Linux test, the relay are simulated.
class AppRoutesTransferTest {
    private val tun = TestTun()
    private var medium = Transport.AWARE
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
        onRouteRefresh = { a.add("refresh") }, providerRoutes = registry, admit = { a.add("admit"); true },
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
                        if (medium.isBluetooth) {
                            // Reverse RFCOMM can have A dial B. Roles stay fixed.
                            val socket = Socket(server.inetAddress, server.localPort)
                            host.bluetooth(PeerStream(socket), true, medium,
                                "ABCDEFGHIJKLMNOP", server.localPort)
                            peer.bluetooth(PeerStream(server.accept()), false, medium, "ABCDEFGHIJKLMNOP")
                        } else {
                            peer.connect(server.localSocketAddress as InetSocketAddress) {}
                            host.bridge(server.accept(), server.localPort)
                        }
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

    private fun startGrant(socket: Socket): RouteFrameCodec {
        socket.soTimeout = 3000
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        output.writeInt(0x57473031)
        output.writeLong(42)
        assertEquals(RouteHandshake.REQUEST, input.readUnsignedByte())
        val grants = RouteHandshake.accept(input, output) {
            listOf(RouteGrant(APP_DIRECT_KEY, 0, 3), vpn.grant)
        }
        output.writeInt(41)
        return RouteFrameCodec(RouteTable(grants))
    }

    @Test fun fixedClassicKeepsBothProtocolsSeparateThroughLossAndReapproval() {
        medium = Transport.CLASSIC
        bothAppsRoundTripToTheSameEndpointAndOnlySelectedFlowsStopWhenRevoked()
    }

    @Test fun fixedClassicEditingKeepsUnchangedBindings() {
        medium = Transport.CLASSIC
        changingSelectedUidsPreservesUnchangedDirectTcpOnTheSameStream()
    }

    @Test fun fixedClassicRetiresAReassignedTuple() {
        medium = Transport.CLASSIC
        reassignedUdpPortQuarantinesBothLateRepliesAndNewRequests()
    }

    @Test fun fixedClassicTransientTunCongestionRetriesOnlyTcp() {
        medium = Transport.CLASSIC
        oneBusyTunWriteRecoversSelectedTcpButDropsSelectedUdp()
    }

    @Test fun fixedCodedKeepsBothProtocolsSeparateThroughLossAndReapproval() {
        medium = Transport.CODED
        bothAppsRoundTripToTheSameEndpointAndOnlySelectedFlowsStopWhenRevoked()
    }

    @Test fun fixedCodedEditingKeepsUnchangedBindings() {
        medium = Transport.CODED
        changingSelectedUidsPreservesUnchangedDirectTcpOnTheSameStream()
    }

    @Test fun fixedCodedRetiresAReassignedTuple() {
        medium = Transport.CODED
        reassignedUdpPortQuarantinesBothLateRepliesAndNewRequests()
    }

    @Test fun fixedCodedTransientTunCongestionRetriesOnlyTcp() {
        medium = Transport.CODED
        oneBusyTunWriteRecoversSelectedTcpButDropsSelectedUdp()
    }

    @Test fun classicDenialAndUnsupportedBluetoothNeverAttachOrOpenTheRelay() {
        val code = "ABCDEFGHIJKLMNOP"
        for (mode in listOf("denied", "old", "auto", "le")) {
            val method = if (mode == "le") Transport.CODED else Transport.CLASSIC
            val expected = if (mode == "denied" || mode == "le") Fault.ROUTE_DENIED else Fault.ROUTE_TRANSPORT
            listener().use { server ->
                val refresh: (() -> Unit)? = if (mode == "old") null else ({ error("Unexpected refresh") })
                Transfer({ false }, { null }, { a.add("activated") }, { f, _ -> a.add(f.name) },
                    enhanced = true, window = 42, onRouteRefresh = refresh,
                    offers = if (mode == "auto") setOf(Transport.CLASSIC) else emptySet(),
                    admit = { a.add("admitted"); true }).use { host ->
                    guest(null, receiver).use { peer ->
                        peer.bluetooth(PeerStream(Socket(server.inetAddress, server.localPort)), false, method, code)
                        host.bluetooth(PeerStream(server.accept()), true, method, code, server.localPort)
                        assertEquals(expected.name, b.next())
                        assertFalse(peer.hasRoutes)
                        assertFalse(peer.canRefreshRoutes)
                        assertEquals(0L, peer.sample().sent)
                    }
                }
                assertFalse(a.contains("activated"))
                assertFalse(a.contains("admitted"))
                server.soTimeout = 60
                assertThrows(SocketTimeoutException::class.java) { server.accept().close() }
            }
        }
    }

    @Test fun directMustBeReadyBeforeActivationButNoVpnStateIsRequired() {
        TunnelSession { fault, _ -> b.add(fault.name) }.use { tunnel ->
            tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
            guest(tunnel, receiver).use { peer ->
                listener().use { server ->
                    peer.connect(server.localSocketAddress as InetSocketAddress) {}
                    server.accept().use { host ->
                        val codec = startGrant(host)
                        assertNull(b.poll(100, MILLISECONDS))
                        assertFalse(peer.hasRoutes)
                        val output = DataOutputStream(host.getOutputStream())
                        val direct = RouteRef(0, 1)
                        assertTrue(codec.writeState(output, direct, true))
                        assertEquals("active", b.next())
                        // The selected datagram must never escape over Direct
                        // or be retained for a future approval.
                        tun.send(packet(32001))
                        val first = packet(31001)
                        tun.send(first)
                        val input = DataInputStream(host.getInputStream())
                        assertEquals(RouteFrameCodec.DATA, input.readUnsignedByte())
                        assertEquals(direct, codec.readRef(input))
                        assertArrayEquals(first, ByteArray(first.size).also(input::readFully))
                        assertEquals(1L, peer.sample().filtered)
                        assertTrue(readiness.isEmpty())
                        assertTrue(codec.writeState(output, RouteRef(1, 1), true))
                        assertTrue(readiness.next())
                        val second = packet(32002)
                        tun.send(second)
                        assertEquals(RouteFrameCodec.DATA, input.readUnsignedByte())
                        assertEquals(RouteRef(1, 1), codec.readRef(input))
                        assertArrayEquals(second, ByteArray(second.size).also(input::readFully))
                    }
                }
            }
        }
    }

    @Test fun missingOrInvalidInitialDirectStateNeverAttachesATun() {
        for (first in listOf("stop", "data", "vpn", "blocked", "eof")) {
            guest(null, receiver).use { peer ->
                listener().use { server ->
                    peer.connect(server.localSocketAddress as InetSocketAddress) {}
                    server.accept().use { host ->
                        val codec = startGrant(host)
                        val output = DataOutputStream(host.getOutputStream())
                        when (first) {
                            "stop" -> output.writeByte(3)
                            "data" -> codec.writeData(output, packet(31001), 30, RouteRef(0, 1))
                            "vpn" -> codec.writeState(output, RouteRef(1, 1), true)
                            "blocked" -> codec.writeState(output, RouteRef(0, 1), false)
                            else -> host.shutdownOutput()
                        }
                        val fault = if (first == "stop") Fault.REMOTE_STOP else Fault.ROUTE_HANDSHAKE
                        assertEquals(first, fault.name, b.next())
                        assertFalse(peer.hasRoutes)
                        assertTrue(readiness.isEmpty())
                    }
                }
            }
        }
    }

    @Test fun changingSelectedUidsPreservesUnchangedDirectTcpOnTheSameStream() {
        connected(routed = true) { peer, relay ->
            assertFalse(readiness.next())
            val path = enableVpn()
            direct(relay, 31001, tcp = true)
            selected(path, 32001, tcp = true)
            assertTrue(peer.updateReceiverPolicy(RoutePolicy(mapOf(10103 to APP_VPN_KEY))))
            assertFalse(receiver.policy.usable)
            // Release both endpoints without moving any application data
            // onto Direct. The client can now initiate a fresh connection.
            val clientReset = tun.incoming.next()
            val relayReset = path.incoming.next()
            assertEquals(FlowKey.parse(packet(32001, true), 40), FlowKey.parse(clientReset, 40, reply = true))
            assertEquals(FlowKey.parse(packet(32001, true), 40), FlowKey.parse(relayReset, 40))
            assertEquals(4, clientReset[33].toInt())
            assertEquals(4, relayReset[33].toInt())
            assertEquals(201, ByteBuffer.wrap(clientReset).getInt(24))
            assertEquals(101, ByteBuffer.wrap(relayReset).getInt(24))
            fun ack(port: Int) = packet(port, tcp = true).apply {
                ByteBuffer.wrap(this).putInt(24, 101).putInt(28, 201).put(33, 0x10)
            }
            tun.send(ack(32001)) // The old selected flow cannot migrate.
            val continued = ack(31001)
            tun.send(continued)
            val data = ByteArray(65535)
            val size = Frames.read(DataInputStream(relay.getInputStream()), data)
            assertArrayEquals(continued, data.copyOf(size))
            direct(relay, 32002, tcp = true) // A new SYN follows the new policy.
            assertTrue(path.incoming.isEmpty())
            assertTrue(readiness.isEmpty())
        }
    }

    @Test fun oneBusyTunWriteRecoversSelectedTcpButDropsSelectedUdp() {
        connected(routed = true) { peer, relay ->
            assertFalse(readiness.next())
            val path = enableVpn()
            tun.dropNext = 1
            selected(path, 32001, tcp = true)
            val first = checkNotNull(peer.sample().performance).vpn.fromPeer
            assertEquals(1L, first.tunBusy)
            assertEquals(0L, first.tunLost)
            tun.dropNext = 1
            tun.send(packet(32002))
            assertArrayEquals(packet(32002), path.incoming.next())
            path.reply(packet(32002, reply = true))
            val deadline = System.nanoTime() + SECONDS.toNanos(2)
            while (peer.sample().dropped == 0L && System.nanoTime() < deadline) Thread.sleep(2)
            assertEquals(1L, peer.sample().dropped)
            direct(relay, 31001)
            assertTrue(tun.incoming.isEmpty())
            val after = checkNotNull(peer.sample().performance).vpn.fromPeer
            assertEquals(2L, after.tunBusy)
            assertEquals(1L, after.tunLost)
        }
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
            // Only the retired VPN TCP socket gets a local reset. It
            // must not leak to Direct or the old provider connector.
            val reset = tun.incoming.next()
            assertEquals(FlowKey.parse(packet(32003, true), 40),
                FlowKey.parse(reset, reset.size, reply = true))
            assertEquals(4, reset[33].toInt())
            assertEquals(201, ByteBuffer.wrap(reset).getInt(24))
            first.reply(packet(32002, reply = true))
            tun.send(packet(32002))
            tun.send(packet(32004, tcp = true))
            // Exercise both UDP and TCP after the blocked packets.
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

    @Test fun relayEofAfterGrantIsARecoverableIdReadFailure() {
        for (routed in listOf(false, true)) {
            provider(RouteRegistry(listOf(vpn))).use { host ->
                guest(null, if (routed) receiver else null).use { peer ->
                    listener().use { server ->
                        peer.connect(server.localSocketAddress as InetSocketAddress) {}
                        host.bridge(server.accept(), server.localPort)
                        server.accept().use { /* Termux closes before returning the client ID */ }
                        assertEquals("admit", a.next())
                        assertEquals(Fault.RELAY_ID.name, a.next())
                        host.close()
                        assertEquals(Fault.RECEIVE_ID.name, b.next())
                        assertFalse(peer.hasRoutes)
                    }
                }
            }
        }
    }

    // A real Rust relay dials only a private listener on this host.
    @Test fun unknownSynCannotDialThroughRustUntilTheNewOwnerSendsAFreshSyn() {
        val dir = System.getenv("GNIREHTET_LINUX")
        assumeTrue("Set GNIREHTET_LINUX to the Rust Linux release directory", !dir.isNullOrBlank())
        val address = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>().firstOrNull { ip ->
                val (a, b, c, d) = ip.address.map { it.toInt() and 255 }
                ip.isSiteLocalAddress && Frames.allowedDestination(a, b, c, d)
            }
        assumeTrue("Requires a private IPv4 address on a local interface", address != null)

        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + SECONDS.toNanos(3)
            while (!condition()) {
                check(System.nanoTime() < deadline) { "Timed out (A=$a, B=$b)" }
                Thread.sleep(10)
            }
        }

        fun exercise(peer: Transfer, local: ServerSocket) {
            val request = packet(34000, tcp = true)
            ByteBuffer.wrap(request).putInt(16, ByteBuffer.wrap(local.inetAddress.address).int)
                .putShort(22, local.localPort.toShort()).putShort(34, 16384)
            // X cannot dial while its VPN is blocked.
            tun.send(request)
            await { peer.sample().filtered == 1L }
            // X closed the socket. A second lookup would now find Y, but
            // no packet from Y has reached the TUN yet.
            val lookups = AtomicInteger()
            sharedPortOwner = { if (lookups.incrementAndGet() == 1) -1 else 10102 }
            tun.send(request)
            await { peer.sample().filtered == 2L }
            local.soTimeout = 300
            assertThrows(SocketTimeoutException::class.java) { local.accept().close() }
            assertEquals(1, lookups.get())
            assertEquals(1L, peer.sample().unknownOwners)
            assertEquals(0L, peer.sample().sent)

            // Y uses the same tuple, with a different initial sequence number.
            tun.send(ByteBuffer.wrap(request.copyOf()).putInt(24, 700).array())
            local.soTimeout = 3000
            local.accept().use {
                assertEquals(701, ByteBuffer.wrap(tun.incoming.next()).getInt(28))
                await { peer.sample().routes.getValue(APP_DIRECT_KEY).sent == 40L }
                assertEquals(2, lookups.get())
                assertEquals(RouteSample(false, 0, 0), peer.sample().routes[APP_VPN_KEY])
            }
        }

        val port = listener().use { it.localPort }
        val rust = ProcessBuilder(File(dir, "gnirehtet").absolutePath, "relay", "-p", port.toString())
            .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
        try {
            await {
                check(rust.isAlive) { "Rust relay exited" }
                try {
                    Socket("127.0.0.1", port).use {
                        it.soTimeout = 3000
                        DataInputStream(it.getInputStream()).readInt()
                    }
                    true
                } catch (_: ConnectException) { false }
            }
            TunnelSession { fault, _ -> b.add(fault.name) }.use { tunnel ->
                tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
                provider(RouteRegistry(listOf(vpn))).use { host ->
                    guest(tunnel, receiver).use { peer ->
                        listener().use { server ->
                            peer.connect(server.localSocketAddress as InetSocketAddress) {}
                            host.bridge(server.accept(), port)
                        }
                        assertEquals("admit", a.next())
                        assertEquals("active", a.next())
                        assertEquals("active", b.next())
                        assertFalse(readiness.next())
                        ServerSocket(0, 1, checkNotNull(address)).use { exercise(peer, it) }
                    }
                }
            }
        } finally {
            rust.destroy()
            if (!rust.waitFor(3, SECONDS)) assertTrue(rust.destroyForcibly().waitFor(3, SECONDS))
        }
    }

    // A single transient TUN refusal must not introduce a Direct TCP sequence gap.
    // Run these in separate JUnit test instances since connected() closes the TUN.
    @Test fun routedDirectTcpOnOneTunEagain() = observeDirectEagain(routed = true)
    @Test fun legacyDirectTcpOnOneTunEagain() = observeDirectEagain(routed = false)

    private fun observeDirectEagain(routed: Boolean) {
        connected(routed) { peer, relay ->
            if (routed) assertFalse(readiness.next()) // Direct READY precedes VPN BLOCKED.
            val port = 31001 // UID 10102, Direct in both modes.
            direct(relay, port, tcp = true) // SYN 100, SYN/ACK 200.
            val ack = packet(port, tcp = true)
            ByteBuffer.wrap(ack).putInt(24, 101).putInt(28, 201).put(33, 0x10)
            tun.send(ack)
            val frame = ByteArray(65535)
            val n = Frames.read(DataInputStream(relay.getInputStream()), frame)
            assertArrayEquals(ack, frame.copyOf(n))

            fun segment(sequence: Int, value: Byte): ByteArray {
                val data = packet(port, tcp = true, reply = true).copyOf(41)
                ByteBuffer.wrap(data).putShort(2, 41).putInt(24, sequence)
                    .put(33, 0x18).put(40, value)
                return data
            }
            val first = segment(201, 0x41)
            val second = segment(202, 0x42)
            tun.dropNext = 1
            relay.getOutputStream().write(first + second)
            assertArrayEquals(first, tun.incoming.next())
            assertArrayEquals(second, tun.incoming.next())
            assertEquals(0, tun.dropNext)
            assertTrue(tun.incoming.isEmpty())
            val sample = peer.sample()
            assertEquals(122L, sample.received) // SYN/ACK (40) + both IP packets (41 each).
            assertEquals(0L, sample.filtered)
            assertEquals(0L, sample.dropped)
            if (routed) {
                assertEquals(122L, sample.routes.getValue(APP_DIRECT_KEY).received)
                assertEquals(0L, sample.routes.getValue(APP_VPN_KEY).received)
                val stats = checkNotNull(sample.performance)
                assertEquals(3L, stats.direct.fromPeer.packets)
                assertEquals(1L, stats.direct.fromPeer.tunBusy)
                assertEquals(0L, stats.direct.fromPeer.tunLost)
                assertEquals(1L, stats.direct.toPeer.owner.count)
                assertEquals(0L, stats.vpn.fromPeer.packets)
            } else {
                assertTrue(sample.routes.isEmpty())
                assertNull(sample.performance)
            }
        }
    }

    @Test fun directResetIsRetriedBeforeRetiringItsBinding() {
        connected(routed = true) { peer, relay ->
            assertFalse(readiness.next())
            val port = 31001
            direct(relay, port, tcp = true)
            val reset = packet(port, tcp = true, reply = true).apply { this[33] = 0x14 }
            tun.dropNext = 1
            relay.getOutputStream().write(reset)
            assertArrayEquals(reset, tun.incoming.next())
            assertEquals(0L, peer.sample().dropped)
            assertTrue(tun.incoming.isEmpty())
        }
    }

    @Test fun heldVpnReplyDoesNotDelayBlockedDirectTrafficOrFreshApproval() {
        connected(routed = true) { peer, relay ->
            assertFalse(readiness.next())
            val old = enableVpn()
            tun.send(packet(34000))
            assertArrayEquals(packet(34000), old.incoming.next())
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            sharedPortOwner = {
                entered.countDown()
                check(release.await(8, SECONDS))
                10101
            }
            try {
                old.reply(packet(34000, reply = true))
                assertTrue(entered.await(2, SECONDS))
                checkNotNull(vpn.change)(false)
                assertFalse(readiness.next())
                direct(relay, 31001, tcp = true)
                direct(relay, 31002)
                val fresh = enableVpn()
                assertTrue(fresh.ref.epoch > old.ref.epoch)
                selected(fresh, 32001)
            } finally {
                release.countDown()
            }
            val deadline = System.nanoTime() + SECONDS.toNanos(2)
            while (peer.sample().filtered < 1L && System.nanoTime() < deadline) Thread.sleep(2)
            assertEquals(1L, peer.sample().filtered)
            assertTrue(tun.incoming.isEmpty())
        }
    }
}
