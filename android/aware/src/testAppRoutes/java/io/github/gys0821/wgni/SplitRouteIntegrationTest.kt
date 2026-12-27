package io.github.gys0821.wgni

import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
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
    private val vpn = ShadowNetwork.newInstance(41)
    private val bound = Shadow.extract<VpnEgressMonitorTest.Bindings>(vpn)
    private val states = LinkedBlockingQueue<Boolean>()
    private val faults = LinkedBlockingQueue<Fault>()
    private val failed: (Fault, Exception?) -> Unit = { fault, _ -> faults.add(fault) }
    private val outside = InetAddress.getByName("192.0.2.99")
    private val selected = 32001

    // 33 IPv4 unicast routes, no default route. Only the last covers our echo.
    private fun routes(local: InetAddress) = LinkProperties().apply {
        interfaceName = "tun0"
        val gateway = InetAddress.getByName("0.0.0.0")
        fun add(ip: InetAddress, prefix: Int) {
            addRoute(ReflectionHelpers.callConstructor(RouteInfo::class.java,
                from(IpPrefix::class.java, IpPrefix(ip, prefix)), from(InetAddress::class.java, gateway),
                from(String::class.java, interfaceName), from(Int::class.javaPrimitiveType!!, RouteInfo.RTN_UNICAST)))
        }
        repeat(32) { add(InetAddress.getByName("198.18.${it * 2}.0"), 24) }
        add(local, 32)
        assertEquals(33, this.routes.size)
        assertFalse(this.routes.any { it.isDefaultRoute })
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

    private fun covered(echo: DatagramSocket) {
        val data = Random.nextBytes(16)
        val request = packet(echo.localAddress, echo.localPort, selected, data)
        tun.send(request)
        val received = DatagramPacket(ByteArray(64), 64)
        echo.receive(received)
        assertEquals(echo.localAddress, received.address)
        assertArrayEquals(data, received.data.copyOf(received.length))
        assertEquals(bound.udp.single { !it.isClosed }.localSocketAddress, received.socketAddress)
        echo.send(received)
        val reply = checkNotNull(tun.incoming.poll(3, SECONDS)) { "No TUN reply, faults=$faults" }
        assertEquals(FlowKey.parse(request, request.size), FlowKey.parse(reply, reply.size, reply = true))
        assertArrayEquals(data, reply.copyOfRange(28, reply.size))
    }

    private fun exercise(host: Transfer, peer: Transfer, echo: DatagramSocket,
                         callback: ConnectivityManager.NetworkCallback) {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 3000
            peer.connect(listener.localSocketAddress as InetSocketAddress) {}
            host.bridge(listener.accept(), listener.localPort)
            listener.accept().use { relay ->
                relay.soTimeout = 3000
                DataOutputStream(relay.getOutputStream()).writeInt(42)
                assertEquals(false, states.poll(3, SECONDS))
                assertEquals(true, states.poll(3, SECONDS))
                ordinary(relay)
                covered(echo)

                tun.send(packet(outside, 443, selected, Random.nextBytes(16)))
                covered(echo) // Same VPN worker, after rejecting the uncovered packet.
                ordinary(relay) // Any direct fallback would be read first here.
                assertEquals(1L, host.sample().filtered)
                assertEquals(2, bound.udp.size) // Preflight plus one covered socket.
                assertTrue(states.isEmpty())

                callback.onLinkPropertiesChanged(vpn, routes(outside))
                assertEquals(false, states.poll(3, SECONDS))
                tun.send(packet(echo.localAddress, echo.localPort, selected, Random.nextBytes(16)))
                ordinary(relay)
                assertEquals(1L, peer.sample().filtered)
                assertTrue(faults.isEmpty())
                host.requestStop()
                assertEquals(Fault.REMOTE_STOP, faults.poll(3, SECONDS))
            }
        }
    }

    @Test fun splitVpnCoversOnlyItsDestinationsAndNeverFallsBackToTermux() {
        val local = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>().firstOrNull { ip ->
                val (a, b, c, d) = ip.address.map { it.toInt() and 255 }
                ip.isSiteLocalAddress && Frames.allowedDestination(a, b, c, d)
            }
        assumeTrue("Requires a private IPv4 address on a local interface", local != null)
        val app = RuntimeEnvironment.getApplication() as RoutingApplication
        val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val networks = Shadow.extract<VpnEgressMonitorTest.Networks>(cm).apply { current = vpn }
        // Permit preflight and one local echo flow. Never connect off-host,
        // even if the destination check regresses.
        bound.onBind = {
            if (bound.udp.size > 2 || bound.tcp.size > 1) throw IOException("Unexpected new socket")
        }
        val receiver = ReceiverRoutes(RoutePolicy(mapOf(10101 to APP_VPN_KEY)),
            owner = { _, src, _ -> if (src.port == selected) 10101 else 10102 },
            nanoTime = { 0L }, status = { states.add(it) })
        app.registry(vpn.networkHandle).use { registry ->
            val callback = checkNotNull(networks.callback)
            callback.onAvailable(vpn)
            callback.onCapabilitiesChanged(vpn, ShadowNetworkCapabilities.newInstance().also {
                shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                shadowOf(it).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            })
            callback.onLinkPropertiesChanged(vpn, routes(checkNotNull(local)))
            callback.onBlockedStatusChanged(vpn, false)
            DatagramSocket(0, checkNotNull(local)).use { echo ->
                echo.soTimeout = 3000
                TunnelSession(failed).use { tunnel ->
                    tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
                    Transfer({ false }, { null }, {}, failed, enhanced = true, window = 42,
                        providerRoutes = registry).use { host ->
                        Transfer({ true }, { null }, {}, failed, enhanced = true,
                            tunnel = tunnel, receiverRoutes = receiver).use { peer ->
                            exercise(host, peer, echo, callback)
                            val report = checkNotNull(registry.diagnostics).invoke()
                            assertTrue(report.contains("IPV4_CHANGED"))
                            assertTrue(report.contains("IPv4 33 · PARTIAL · OUTSIDE 1"))
                        }
                    }
                }
            }
        }
    }
}
