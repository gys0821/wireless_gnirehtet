package io.github.gys0821.wgni

import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Looper
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = RoutingApplication::class,
    shadows = [VpnEgressMonitorTest.Networks::class, VpnEgressMonitorTest.Bindings::class])
class SplitRouteIntegrationTest {
    private val tun = TestTun()
    private var medium = Transport.AWARE
    private val outer = TestOuter()
    private class TestOuter : OuterTunnel {
        lateinit var signal: (String?) -> Unit
        var stream: String? = "first"
        override fun observe(changed: (String?) -> Unit) {
            signal = changed
            changed(stream)
        }
        fun change(value: String?) { stream = value; signal(value) }
        override fun fresh() = stream != null
        override fun matchesOwner(uid: Int) = true
        override fun close() { stream = null }
    }
    private fun registry(automatic: Boolean): RouteRegistry {
        val monitor = VpnEgressMonitor(cm, vpn.networkHandle, { history.add(it) }, automatic, outer)
        return RouteRegistry(listOf(monitor), monitor::diagnostics, monitor)
    }

    private val vpn = ShadowNetwork.newInstance(41)
    private val bound = Shadow.extract<VpnEgressMonitorTest.Bindings>(vpn)
    private val app = RuntimeEnvironment.getApplication() as RoutingApplication
    private val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
    private val networks = Shadow.extract<VpnEgressMonitorTest.Networks>(cm).apply { current = vpn }
    private val callback get() = checkNotNull(networks.callback)
    private val states = LinkedBlockingQueue<Boolean>()
    private val history = LinkedBlockingQueue<VpnRouteEvent>()
    private val faults = LinkedBlockingQueue<Fault>()
    private val failed: (Fault, Exception?) -> Unit = { fault, _ -> faults.add(fault) }
    private val outside = InetAddress.getByName("192.0.2.99")
    private val selected = 32001
    private val fresh = 32002

    private fun routes(partial: Boolean = false) = LinkProperties().apply {
        interfaceName = "tun0"
        val gateway = InetAddress.getByName("0.0.0.0")
        fun add(ip: InetAddress, prefix: Int) {
            addRoute(ReflectionHelpers.callConstructor(RouteInfo::class.java,
                from(IpPrefix::class.java, IpPrefix(ip, prefix)), from(InetAddress::class.java, gateway),
                from(String::class.java, interfaceName), from(Int::class.javaPrimitiveType!!, RouteInfo.RTN_UNICAST)))
        }
        add(InetAddress.getByName("0.0.0.0"), 1)
        if (!partial) add(InetAddress.getByName("128.0.0.0"), 1)
        assertFalse(this.routes.any { it.isDefaultRoute })
    }

    private fun ready(network: Network, isVpn: Boolean = true) {
        val caps = ShadowNetworkCapabilities.newInstance().also {
            if (isVpn) {
                shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                shadowOf(it).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            } else shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        val link = routes()
        networks.current = network
        networks.caps = caps
        networks.link = link
        callback.onAvailable(network)
        callback.onCapabilitiesChanged(network, caps)
        callback.onLinkPropertiesChanged(network, link)
        callback.onBlockedStatusChanged(network, false)
    }

    private fun packet(dst: InetAddress, port: Int, src: Int, data: ByteArray, reply: Boolean = false) =
        ByteBuffer.allocate(28 + data.size).apply {
            put(0, 0x45)
            putShort(2, capacity().toShort())
            put(8, 64)
            put(9, 17)
            putInt(if (reply) 16 else 12, 0x0a000002)
            put(if (reply) 12 else 16, dst.address)
            putShort(20, (if (reply) port else src).toShort())
            putShort(22, (if (reply) src else port).toShort())
            putShort(24, (8 + data.size).toShort())
            put(28, data)
        }.array()

    private fun ordinary(relay: Socket) {
        val data = Random.nextBytes(16)
        val request = packet(outside, 443, 31001, data)
        tun.send(request)
        val buf = ByteArray(65535)
        val n = Frames.read(DataInputStream(relay.getInputStream()), buf)
        assertArrayEquals(request, buf.copyOf(n))
        val response = packet(outside, 443, 31001, data, reply = true)
        relay.getOutputStream().write(response)
        assertArrayEquals(response, tun.incoming.poll(3, SECONDS))
    }

    private fun covered(echo: DatagramSocket, src: Int, bindings: VpnEgressMonitorTest.Bindings): DatagramSocket {
        val data = Random.nextBytes(16)
        val request = packet(echo.localAddress, echo.localPort, src, data)
        tun.send(request)
        val received = DatagramPacket(ByteArray(64), 64)
        echo.receive(received)
        assertEquals(echo.localAddress, received.address)
        assertArrayEquals(data, received.data.copyOf(received.length))
        val socket = bindings.udp.single { !it.isClosed }
        assertEquals(socket.localSocketAddress, received.socketAddress)
        echo.send(received)
        val reply = checkNotNull(tun.incoming.poll(3, SECONDS)) { "No TUN reply, faults=$faults" }
        assertEquals(FlowKey.parse(request, request.size), FlowKey.parse(reply, reply.size, reply = true))
        assertArrayEquals(data, reply.copyOfRange(28, reply.size))
        return socket
    }

    private fun exercise(host: Transfer, peer: Transfer, test: (Socket) -> Unit) {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 3000
            if (medium.isBluetooth) {
                val socket = Socket(listener.inetAddress, listener.localPort)
                peer.bluetooth(PeerStream(socket), false, medium, "ABCDEFGHIJKLMNOP")
                host.bluetooth(PeerStream(listener.accept()), true, medium,
                    "ABCDEFGHIJKLMNOP", listener.localPort)
            } else {
                peer.connect(listener.localSocketAddress as InetSocketAddress) {}
                host.bridge(listener.accept(), listener.localPort)
            }
            listener.accept().use { relay ->
                relay.soTimeout = 3000
                DataOutputStream(relay.getOutputStream()).writeInt(42)
                assertEquals(false, states.poll(3, SECONDS))
                assertEquals(true, states.poll(3, SECONDS))
                ordinary(relay)
                test(relay)
                assertTrue(faults.isEmpty())
                host.requestStop()
                assertEquals(Fault.REMOTE_STOP, faults.poll(3, SECONDS))
            }
        }
    }

    private fun connected(
        automatic: Boolean = false, test: (RouteRegistry, Transfer, Transfer, DatagramSocket, Socket) -> Unit
    ) {
        val local = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>().firstOrNull { ip ->
                val (a, b, c, d) = ip.address.map { it.toInt() and 255 }
                ip.isSiteLocalAddress && Frames.allowedDestination(a, b, c, d)
            }
        assumeTrue("Requires a private IPv4 address on a local interface", local != null)
        val receiver = ReceiverRoutes(RoutePolicy(mapOf(10101 to APP_VPN_KEY)),
            owner = { _, src, _ -> if (src.port == selected || src.port == fresh) 10101 else 10102 },
            nanoTime = { 0L }, status = { states.add(it) })
        registry(automatic).use { registry ->
            ready(vpn)
            DatagramSocket(0, checkNotNull(local)).use { echo ->
                echo.soTimeout = 3000
                TunnelSession(failed).use { tunnel ->
                    tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
                    Transfer({ false }, { null }, {}, failed, enhanced = true, window = 42,
                        providerRoutes = registry, onRouteRefresh = {}).use { host ->
                        Transfer({ true }, { null }, {}, failed, enhanced = true,
                            tunnel = tunnel, receiverRoutes = receiver).use { peer ->
                            exercise(host, peer) { relay -> test(registry, host, peer, echo, relay) }
                        }
                    }
                }
            }
        }
    }

    @Test fun ordinaryAndroidVpnNeverAuthorizesAnUnpairedProductionRegistry() {
        installRouteApp("de.blinkt.openvpn", 10191)
        app.registry(vpn.networkHandle, autoReapprove = true).use { registry ->
            ready(vpn)
            assertEquals("NOT_PAIRED", app.vpnProvider.status())
            assertTrue(checkNotNull(registry.diagnostics).invoke().contains("WAIT_TERMUX_STREAM"))
            val vpnGrant = checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY)))
                .single { it.key == APP_VPN_KEY }
            registry.source(vpnGrant).watch(states::add).use {
                callback.onLost(vpn)
                ready(vpn)
                shadowOf(Looper.getMainLooper()).idleFor(30, SECONDS)
                assertNull(registry.vpnReapproval!!.status()?.candidate)
                assertEquals(listOf(false), states.toList())
                assertNull(registry.source(vpnGrant).capture())
                assertTrue(bound.udp.isEmpty() && bound.tcp.isEmpty())
            }
        }
        assertEquals("NOT_PAIRED", app.vpnProvider.status())
        assertNull(networks.callback)
    }

    @Test fun productionRegistryRequiresSignedTermuxStatusInAdditionToTheAndroidVpn() {
        installRouteApp("de.blinkt.openvpn", 10191)
        val directory = listOf(File("../../termux"), File("termux")).first { File(it, "nord_bridge.py").exists() }
        // Use the actual production endpoint with a throwaway credential
        // sent over stdin. A synthetic bridge reports an existing stream.
        val code = """
import asyncio, sys
sys.path.insert(0,sys.argv[1])
from nord_bridge import Bridge, CONTROL
async def serve():
    bridge = Bridge("127.0.0.1", 0, bytes.fromhex(sys.stdin.readline()))
    bridge.state, bridge.epoch = "UP", "3"*32
    bridge.sent, bridge.received = 1000, 400
    async with await asyncio.start_server(bridge.control, "127.0.0.1", CONTROL):
        print("ready", flush=True)
        await asyncio.sleep(15)
asyncio.run(serve())
"""
        val worker = ProcessBuilder("python3", "-IB", "-c", code, directory.canonicalPath).start()
        try {
            worker.outputStream.bufferedWriter().use { it.write(app.vpnProvider.pairingCode() + "\n") }
            assertEquals("ready", worker.inputStream.bufferedReader().readLine())
            app.registry(vpn.networkHandle).use { registry ->
                ready(vpn)
                val vpnGrant = checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY)))
                    .single { it.key == APP_VPN_KEY }
                val source = registry.source(vpnGrant)
                source.watch(states::add).use {
                    assertEquals(false, states.poll(1, SECONDS))
                    assertEquals(true, states.poll(6, SECONDS))
                    assertEquals("UP", app.vpnProvider.status())
                    assertNotNull(source.capture())
                    worker.destroyForcibly()
                    assertEquals(false, states.poll(6, SECONDS))
                    assertNull(source.capture())
                    assertNull(registry.vpnReapproval!!.status()?.candidate)
                    assertTrue(checkNotNull(registry.diagnostics).invoke().contains("BRIDGE_LOST"))
                }
            }
            assertNull(networks.callback)
            assertEquals("PAIRED", app.vpnProvider.status())
        } finally {
            worker.destroyForcibly()
            worker.waitFor(3, SECONDS)
        }
    }

    @Test fun classicBlocksTheWholeSelectedRouteOnPartialCoverage() {
        medium = Transport.CLASSIC
        partialCoverageWithdrawsEverySelectedFlowWithoutFallingBack()
    }

    @Test fun classicLossAndAutomaticReapprovalWithNewVpnKeepsTheSameStream() {
        medium = Transport.CLASSIC
        reapprove(ShadowNetwork.newInstance(42), automatic = true)
    }

    @Test fun classicManualReapprovalBlocksUntilExplicitApproval() {
        medium = Transport.CLASSIC
        reapprove(vpn)
    }

    @Test fun codedBlocksTheWholeSelectedRouteOnPartialCoverage() {
        medium = Transport.CODED
        partialCoverageWithdrawsEverySelectedFlowWithoutFallingBack()
    }

    @Test fun codedLossAndAutomaticReapprovalWithNewVpnKeepsTheSameStream() {
        medium = Transport.CODED
        reapprove(ShadowNetwork.newInstance(42), automatic = true)
    }

    @Test fun codedManualReapprovalBlocksUntilExplicitApproval() {
        medium = Transport.CODED
        reapprove(vpn)
    }

    @Test fun classicVpnTcpCompletesBidirectionalDataThenRetiresTheSocketOnLoss() = vpnTcp(Transport.CLASSIC)

    @Test fun codedVpnTcpCompletesBidirectionalDataThenRetiresTheSocketOnLoss() = vpnTcp(Transport.CODED)

    private fun vpnTcp(method: Transport) {
        medium = method
        connected { _, _, _, echo, relay ->
            ServerSocket(0, 1, echo.localAddress).use { service ->
                service.soTimeout = 3000
                fun tcp(seq: Int, ack: Int, flags: Int, payload: ByteArray = byteArrayOf()) =
                    ByteBuffer.allocate(40 + payload.size).apply {
                        put(0, 0x45)
                        putShort(2, capacity().toShort())
                        put(8, 64)
                        put(9, 6)
                        putInt(12, 0x0a000002)
                        put(16, service.inetAddress.address)
                        putShort(20, selected.toShort())
                        putShort(22, service.localPort.toShort())
                        putInt(24, seq)
                        putInt(28, ack)
                        put(32, 0x50)
                        put(33, flags.toByte())
                        putShort(34, 16384)
                        put(40, payload)
                    }.array()
                fun response() = ByteBuffer.wrap(checkNotNull(tun.incoming.poll(3, SECONDS)) { "faults=$faults" })
                tun.send(tcp(90, 0, 2))
                service.accept().use { destination ->
                    destination.soTimeout = 3000
                    val syn = response()
                    assertEquals(0x12, syn.get(33).toInt())
                    assertEquals(91, syn.getInt(28))
                    assertEquals(bound.tcp.single { !it.isClosed }.localSocketAddress, destination.remoteSocketAddress)
                    val next = syn.getInt(24) + 1
                    tun.send(tcp(91, next, 0x18, byteArrayOf(31)))
                    assertEquals(31, destination.getInputStream().read())
                    assertEquals(92, response().getInt(28))
                    destination.getOutputStream().write(42)
                    val reply = response()
                    assertEquals(next, reply.getInt(24))
                    assertEquals(42, reply.get(40).toInt())
                    tun.send(tcp(92, next + 1, 0x10))
                    callback.onLost(vpn)
                    assertEquals(false, states.poll(3, SECONDS))
                    assertEquals(-1, destination.getInputStream().read())
                    tun.send(tcp(92, next + 1, 0x18, byteArrayOf(99)))
                    ordinary(relay)
                }
            }
        }
    }

    @Test fun partialCoverageWithdrawsEverySelectedFlowWithoutFallingBack() {
        connected(automatic = true) { registry, _, peer, echo, relay ->
            val previous = covered(echo, selected, bound)
            // The tunnel remains UP while one /1 disappears. Both a
            // previously admitted tuple and a fresh tuple must be filtered.
            callback.onLinkPropertiesChanged(vpn, routes(partial = true))
            assertEquals(false, states.poll(3, SECONDS))
            assertWithdrawn(registry, previous)
            shadowOf(Looper.getMainLooper()).idleFor(30, SECONDS)
            assertNull(registry.vpnReapproval!!.status()?.candidate)
            for (src in listOf(selected, fresh)) {
                tun.send(packet(echo.localAddress, echo.localPort, src, Random.nextBytes(16)))
                ordinary(relay)
            }
            assertEquals(2L, peer.sample().filtered)
            assertEquals(2, bound.udp.size) // Preflight and the revoked flow.
            assertTrue(states.isEmpty())
            val report = checkNotNull(registry.diagnostics).invoke()
            assertTrue(report.contains("BRIDGE_PARTIAL"))
        }
    }

    @Test fun lostVpnRequiresManualReapprovalEvenWhenTheSameHandleReturns() = reapprove(vpn)

    @Test fun replacementVpnRequiresManualReapprovalWithoutReconnectingEitherPeer() =
        reapprove(ShadowNetwork.newInstance(42))

    @Test fun unattendedSameVpnRecoveryResumesFreshFlowsOnTheExistingLink() =
        reapprove(vpn, automatic = true)

    @Test fun unattendedRecoveryAcrossCellularAndANewVpnHandleKeepsDirectTrafficAlive() =
        reapprove(ShadowNetwork.newInstance(42), automatic = true)

    private fun reapprove(next: Network, automatic: Boolean = false) = connected(automatic) {
        registry, host, peer, echo, relay ->
        val recovery = checkNotNull(registry.vpnReapproval)
        val events = callback
        val old = covered(echo, selected, bound)
        if (!automatic) assertNull(recovery.status())
        networks.current = null
        networks.caps = null
        networks.link = null
        events.onLost(vpn)
        assertEquals(false, states.poll(3, SECONDS))
        val report = checkNotNull(registry.diagnostics).invoke()
        assertTrue(report.contains("NETWORK_LOST"))
        assertTrue(report.contains("IPv4 2 · FULL · OUTSIDE 0"))
        if (!automatic) assertNull(checkNotNull(recovery.status()).candidate)
        assertWithdrawn(registry, old)

        var drops = 0L
        fun blocked(src: Int) {
            tun.send(packet(echo.localAddress, echo.localPort, src, Random.nextBytes(16)))
            ordinary(relay) // Drain the same B writer and catch any fallback on the original socket.
            assertEquals(++drops, peer.sample().filtered)
        }
        blocked(selected)
        val main = shadowOf(Looper.getMainLooper())
        if (automatic) {
            // Identical coverage and INTERNET alone never authorize ordinary cellular.
            val cellular = ShadowNetwork.newInstance(43)
            ready(cellular, isVpn = false)
            main.idleFor(3, SECONDS)
            blocked(fresh)
            val direct = Shadow.extract<VpnEgressMonitorTest.Bindings>(cellular)
            assertTrue(direct.udp.isEmpty() && direct.tcp.isEmpty())
            assertTrue(states.isEmpty())
            assertFalse(history.contains(VpnRouteEvent.AutoReapproved))
        }
        val bindings = Shadow.extract<VpnEgressMonitorTest.Bindings>(next)
        val prior = bindings.udp.size
        assertSame(events, callback)
        ready(next)
        blocked(fresh)
        assertEquals(prior, bindings.udp.size)
        assertFalse(peer.sample().routes.getValue(APP_VPN_KEY).ready)
        assertTrue(states.isEmpty())

        // No activity, dialog, status poll or explicit approval drives the automatic path.
        main.idleFor(3, SECONDS)
        if (automatic) {
            assertEquals(1, history.count { it == VpnRouteEvent.AutoReapproved })
            assertFalse(history.contains(VpnRouteEvent.Reapproved))
        } else {
            assertEquals(prior, bindings.udp.size)
            assertFalse(history.contains(VpnRouteEvent.AutoReapproved))
            val pending = checkNotNull(recovery.status())
            assertEquals(next == vpn, pending.sameNetwork)
            assertTrue(recovery.approve(checkNotNull(pending.candidate)))
        }
        // B accepts READY after BLOCKED only for a strictly newer epoch.
        assertEquals(true, states.poll(3, SECONDS))
        assertNull(recovery.status())
        blocked(selected) // The old UDP tuple cannot move to the new epoch.
        assertNotSame(old, covered(echo, fresh, bindings))
        assertEquals(prior + 2, bindings.udp.size) // Fresh preflight and a fresh bound flow.
        ordinary(relay)
        assertEquals(0L, host.sample().filtered)
        assertTrue(states.isEmpty())
    }

    private fun assertWithdrawn(registry: RouteRegistry, socket: DatagramSocket) {
        // Revocation is synchronous. VpnRelay.close() deliberately leaves
        // channel cleanup to the selector worker so it never stalls Direct.
        val grant = checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY)))
            .single { it.key == APP_VPN_KEY }
        assertNull(registry.source(grant).capture())
        val deadline = System.nanoTime() + SECONDS.toNanos(3)
        while (!socket.isClosed && System.nanoTime() < deadline) Thread.sleep(2)
        assertTrue("The retired UDP flow must close", socket.isClosed)
    }

    private fun outerLoss(method: Transport) {
        medium = method
        val bridge = outer
        connected(automatic = true) { registry, _, peer, echo, relay ->
            val live = covered(echo, selected, bound)
            bridge.change(null)
            assertEquals(false, states.poll(3, SECONDS))
            assertWithdrawn(registry, live)
            shadowOf(Looper.getMainLooper()).idleFor(45, SECONDS)
            assertNull(registry.vpnReapproval!!.status()?.candidate)
            tun.send(packet(echo.localAddress, echo.localPort, selected, Random.nextBytes(16)))
            ordinary(relay)
            assertEquals(1L, peer.sample().filtered)
            assertTrue(states.isEmpty())
            bridge.change("second")
            shadowOf(Looper.getMainLooper()).idleFor(2, SECONDS)
            assertEquals(true, states.poll(3, SECONDS))
            val replacement = covered(echo, fresh, bound)
            assertNotSame(live, replacement)
            ordinary(relay)
            // Same Android network and interface, a different external stream.
            bridge.change("third")
            assertEquals(false, states.poll(3, SECONDS))
            assertWithdrawn(registry, replacement)
            ordinary(relay)
        }
    }

    @Test fun awareLosesOnlyOuterRoute() = outerLoss(Transport.AWARE)
    @Test fun classicLosesOnlyOuterRoute() = outerLoss(Transport.CLASSIC)
    @Test fun longRangeLosesOnlyOuterRoute() = outerLoss(Transport.CODED)
}
