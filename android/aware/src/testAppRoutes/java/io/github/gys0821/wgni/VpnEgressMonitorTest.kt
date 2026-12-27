package io.github.gys0821.wgni

import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [VpnEgressMonitorTest.Networks::class, VpnEgressMonitorTest.Bindings::class])
class VpnEgressMonitorTest {
    @Implements(ConnectivityManager::class)
    class Networks {
        var current: Network? = null
        var denyRead = false
        var denyWatch = false
        var callback: ConnectivityManager.NetworkCallback? = null
        var removed = 0

        @Implementation fun getActiveNetwork(): Network? {
            if (denyRead) throw SecurityException()
            return current
        }

        @Implementation fun registerDefaultNetworkCallback(value: ConnectivityManager.NetworkCallback) {
            if (denyWatch) throw SecurityException()
            check(callback == null)
            callback = value
        }

        @Implementation fun unregisterNetworkCallback(value: ConnectivityManager.NetworkCallback) {
            assertSame(callback, value)
            removed++
            callback = null
        }

        @Implementation fun bindProcessToNetwork(network: Network?): Boolean =
            throw AssertionError("Unexpected process binding")
    }

    @Implements(Network::class)
    class Bindings {
        val tcp = CopyOnWriteArrayList<Socket>()
        val udp = CopyOnWriteArrayList<DatagramSocket>()
        var onBind: () -> Unit = {}

        @Implementation fun bindSocket(socket: Socket) {
            tcp.add(socket)
            assertFalse(socket.isConnected)
            onBind()
        }

        @Implementation fun bindSocket(socket: DatagramSocket) {
            udp.add(socket)
            assertFalse(socket.isConnected)
            onBind()
        }

        fun allClosed() = tcp.all { it.isClosed } && udp.all { it.isClosed }
    }

    private val cm = requireNotNull(RuntimeEnvironment.getApplication()
        .getSystemService(ConnectivityManager::class.java))
    private val vpn = ShadowNetwork.newInstance(41)
    private val replacement = ShadowNetwork.newInstance(42)
    private val networks = Shadow.extract<Networks>(cm).apply { current = vpn }
    private val bound = Shadow.extract<Bindings>(vpn)
    private val states = CopyOnWriteArrayList<Boolean>()
    private val ref = RouteRef(1, 2)
    private val callback get() = requireNotNull(networks.callback)

    private fun monitor(handle: Long = vpn.networkHandle) =
        VpnEgressMonitor(cm, handle).also { it.watch(states::add) }

    private fun caps(isVpn: Boolean = true, internet: Boolean = true) =
        ShadowNetworkCapabilities.newInstance().also {
            if (isVpn) {
                shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                shadowOf(it).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            } else shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            if (internet) shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

    private fun routes(ipv6: Boolean = false, exclude: Boolean = false) = LinkProperties().apply {
        interfaceName = "tun0"
        fun route(address: String, prefix: Int, type: Int) {
            val destination = IpPrefix(InetAddress.getByName(address), prefix)
            // Android 11's null-gateway branch refers to Inet4Address.ANY,
            // a hidden Android field unavailable on the desktop test JVM.
            val gateway = InetAddress.getByName(if (ipv6) "::" else "0.0.0.0")
            addRoute(ReflectionHelpers.callConstructor(RouteInfo::class.java,
                from(IpPrefix::class.java, destination), from(InetAddress::class.java, gateway),
                from(String::class.java, interfaceName), from(Int::class.javaPrimitiveType!!, type)))
        }
        route(if (ipv6) "::" else "0.0.0.0", 0, RouteInfo.RTN_UNICAST)
        if (exclude) route("192.0.2.0", 24, RouteInfo.RTN_THROW)
    }

    private fun ConnectivityManager.NetworkCallback.ready(network: Network = vpn) {
        onAvailable(network)
        onCapabilitiesChanged(network, caps())
        onLinkPropertiesChanged(network, routes())
        onBlockedStatusChanged(network, false)
    }

    private fun VpnEgressMonitor.connector(route: RouteRef = ref) =
        open(route, { fail("Unexpected packet") }, { fail("Unexpected connector failure") })

    private fun VpnEgressMonitor.assertBlocked() {
        assertThrows(IllegalStateException::class.java) { connector() }
    }

    @Test fun handleMustMatchTheCurrentDefaultAndMonitoringMustSucceed() {
        val handle = vpn.networkHandle
        assertNotEquals(0L, handle)
        monitor(0).use { it.assertBlocked() }
        monitor(replacement.networkHandle).use { it.assertBlocked() }
        networks.current = null
        monitor(handle).use { it.assertBlocked() }
        networks.current = vpn
        networks.denyRead = true
        monitor(handle).use { it.assertBlocked() }
        networks.denyRead = false
        networks.denyWatch = true
        monitor(handle).use { it.assertBlocked() }
        assertEquals(List(5) { false }, states)
        assertNull(networks.callback)
        assertTrue(bound.tcp.isEmpty() && bound.udp.isEmpty())
    }

    @Test @Config(sdk = [30, 35])
    fun allFourObservationsMustAgreeBeforeBothDescriptorsAreBound() {
        monitor().use { source ->
            val removed = mutableListOf<Boolean>()
            source.watch(removed::add).close()
            callback.onAvailable(vpn)
            callback.onBlockedStatusChanged(vpn, false)
            callback.onLinkPropertiesChanged(vpn, routes())
            source.assertBlocked()
            callback.onCapabilitiesChanged(vpn, caps())
            callback.ready()
            assertEquals(listOf(false), removed)
            assertEquals(listOf(false, true), states)
            for (bad in listOf(RouteRef(0, 1), RouteRef(1, 0), RouteRef(1, 0x1_0000_0000))) {
                assertThrows(IllegalStateException::class.java) { source.connector(bad) }
            }
            source.connector().use { connector ->
                assertEquals(ref, connector.ref)
                assertEquals(1, bound.tcp.size)
                assertEquals(1, bound.udp.size)
                assertTrue(bound.allClosed())
                connector.close()
                assertFalse(connector.trySend(packet(1234)))
            }
            // Closing an attempt should permit a new epoch on the same grant.
            source.connector(RouteRef(1, 3)).close()
            assertEquals(2, bound.tcp.size)
            assertEquals(2, bound.udp.size)
            assertEquals(listOf(false, true), states)
            source.close()
            source.assertBlocked()
        }
        assertEquals(listOf(false, true, false), states)
        assertEquals(1, networks.removed)
        assertNull(networks.callback)
    }

    @Test fun replacementBeforeOldLossNeverInheritsConsent() {
        monitor().use { first ->
            val old = callback
            old.ready()
            val connector = first.connector()
            networks.current = replacement
            old.onAvailable(replacement)
            old.onLost(vpn)
            old.ready(replacement)
            old.ready()
            first.assertBlocked()
            assertFalse(connector.trySend(packet(1234)))
            assertEquals(listOf(false, true, false), states)
            assertNull(networks.callback)
            val other = Shadow.extract<Bindings>(replacement)
            assertTrue(other.tcp.isEmpty() && other.udp.isEmpty())
            monitor(replacement.networkHandle).use { confirmed ->
                callback.ready(replacement)
                callback.onLost(vpn)
                old.onLost(vpn)
                confirmed.connector().close()
                assertEquals(1, other.tcp.size)
                assertTrue(other.allClosed())
            }
        }
        assertEquals(2, networks.removed)
    }

    @Test fun lossOrMissingCapabilityOrRouteIsTerminalEvenIfTheSameHandleReturns() {
        val events = listOf<(ConnectivityManager.NetworkCallback) -> Unit>(
            { it.onLost(vpn) },
            { it.onBlockedStatusChanged(vpn, true) },
            { it.onCapabilitiesChanged(vpn, caps(isVpn = false)) },
            { it.onCapabilitiesChanged(vpn, caps(internet = false)) },
            { it.onLinkPropertiesChanged(vpn, routes(ipv6 = true)) },
            { it.onLinkPropertiesChanged(vpn, routes(exclude = true)) }
        )
        for (invalidate in events) {
            states.clear()
            monitor().use { source ->
                val old = callback
                old.ready()
                val connector = source.connector()
                invalidate(old)
                old.ready()
                source.assertBlocked()
                assertFalse(connector.trySend(packet(1234)))
                assertEquals(listOf(false, true, false), states)
                assertNull(networks.callback)
            }
        }
        assertEquals(events.size, networks.removed)
    }

    @Test fun replacementCannotSupplyMissingRouteProperties() {
        monitor().use { source ->
            val old = callback
            old.onAvailable(vpn)
            old.onCapabilitiesChanged(vpn, caps())
            old.onBlockedStatusChanged(vpn, false)
            old.onLinkPropertiesChanged(replacement, routes())
            old.ready()
            source.assertBlocked()
            assertEquals(listOf(false), states)
            assertTrue(bound.tcp.isEmpty() && bound.udp.isEmpty())
        }
    }

    @Test fun failedOrRevokedPreflightClosesEachSocketBeforeConnecting() {
        for (lose in listOf(false, true)) {
            states.clear()
            monitor().use { source ->
                val old = callback
                old.ready()
                bound.onBind = {
                    if (lose) old.onLost(vpn)
                    else if (bound.udp.isNotEmpty()) throw IOException("rejected")
                }
                assertThrows(IOException::class.java) { source.connector() }
                assertTrue(bound.allClosed())
                assertEquals(listOf(false, true, false), states)
                old.ready()
                source.assertBlocked()
            }
        }
        assertEquals(2, bound.tcp.size)
        assertEquals(1, bound.udp.size)
    }

    private fun packet(port: Int) = OwnedPacket(ByteBuffer.allocate(29).apply {
        put(0, 0x45)
        putShort(2, 29)
        put(9, 17)
        putInt(12, 0x0a000002)
        putInt(16, 0x7f000001)
        putShort(20, 31000)
        putShort(22, port.toShort())
        putShort(24, 9)
        put(28, 1)
    }.array())

    @Test fun runtimeBindFailureNeverSendsAnUnboundDatagram() {
        val failures = AtomicInteger()
        val done = CountDownLatch(1)
        monitor().use { source ->
            val old = callback
            old.ready()
            val connector = source.open(ref, { fail("Unexpected reply") }, {
                failures.incrementAndGet()
                done.countDown()
            })
            bound.onBind = { throw IOException("rejected") }
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 200
                assertTrue(connector.trySend(packet(server.localPort)))
                assertTrue(done.await(3, SECONDS))
                assertThrows(SocketTimeoutException::class.java) {
                    server.receive(DatagramPacket(ByteArray(8), 8))
                }
                assertFalse(connector.trySend(packet(server.localPort)))
            }
            assertEquals(2, bound.udp.size)
            assertTrue(bound.allClosed())
            assertEquals(1, failures.get())
            assertEquals(listOf(false, true, false), states)
            old.ready()
            source.assertBlocked()
            connector.close()
        }
    }
}
