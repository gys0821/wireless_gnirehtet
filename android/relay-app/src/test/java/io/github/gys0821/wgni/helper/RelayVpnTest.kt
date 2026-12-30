package io.github.gys0821.wgni.helper

import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import io.github.gys0821.wgni.RelayFailure
import io.github.gys0821.wgni.VpnIpv4Routes
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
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
@Config(sdk = [35], shadows = [RelayVpnTest.Networks::class, RelayVpnTest.Bindings::class])
class RelayVpnTest {
    @Implements(ConnectivityManager::class)
    class Networks {
        lateinit var current: Network
        lateinit var caps: NetworkCapabilities
        lateinit var link: LinkProperties
        var blocked = false
        val callbacks = mutableSetOf<ConnectivityManager.NetworkCallback>()

        @Implementation fun getActiveNetwork() = current
        @Implementation fun getNetworkCapabilities(network: Network) = caps.takeIf { network == current }
        @Implementation fun getLinkProperties(network: Network) = link.takeIf { network == current }
        @Implementation fun registerDefaultNetworkCallback(value: ConnectivityManager.NetworkCallback) {
            callbacks.add(value)
            // Also exercise loss while registerDefaultNetworkCallback is in flight.
            value.onAvailable(current)
            value.onCapabilitiesChanged(current, caps)
            value.onLinkPropertiesChanged(current, link)
            value.onBlockedStatusChanged(current, blocked)
        }
        @Implementation fun unregisterNetworkCallback(value: ConnectivityManager.NetworkCallback) {
            assertTrue(callbacks.remove(value))
        }
    }

    @Implements(Network::class)
    class Bindings {
        val tcp = mutableListOf<Socket>()
        val udp = mutableListOf<DatagramSocket>()
        var duringBind: () -> Unit = {}
        @Implementation fun bindSocket(socket: Socket) {
            assertFalse(socket.isConnected)
            tcp.add(socket)
            duringBind()
        }
        @Implementation fun bindSocket(socket: DatagramSocket) {
            assertFalse(socket.isConnected)
            udp.add(socket)
            duringBind()
        }
    }

    private val cm = requireNotNull(RuntimeEnvironment.getApplication()
        .getSystemService(ConnectivityManager::class.java))
    private val vpn = ShadowNetwork.newInstance(21)
    private val replacement = ShadowNetwork.newInstance(22)
    private val bound = Shadow.extract<Bindings>(vpn)
    private val ip = InetAddress.getByName("0.0.0.0")
    private val coverage = VpnIpv4Routes.from(listOf(IpPrefix(ip, 0))).fingerprint()
    private val networks = Shadow.extract<Networks>(cm).apply {
        current = vpn
        caps = capabilities()
        link = routes()
    }
    private var revoked = 0

    private fun capabilities(vpn: Boolean = true, internet: Boolean = true) =
        ShadowNetworkCapabilities.newInstance().also {
            if (vpn) shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            if (internet) shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

    private fun routes(bits: Int = 0, type: Int = RouteInfo.RTN_UNICAST) =
        LinkProperties().apply {
            interfaceName = "tun0"
            addRoute(ReflectionHelpers.callConstructor(RouteInfo::class.java,
                from(IpPrefix::class.java, IpPrefix(ip, bits)), from(InetAddress::class.java, ip),
                from(String::class.java, interfaceName), from(Int::class.javaPrimitiveType!!, type)))
        }

    private fun session() = RelayVpn(cm, vpn.networkHandle, coverage) { revoked++ }

    private fun expectRejected(reason: RelayFailure) {
        session().use {
            assertFalse(it.prepare())
            assertFalse(it.valid())
            assertEquals(reason, it.failure)
        }
    }

    @Test @Config(sdk = [30, 35])
    fun excludedOrBlockedHelperAndDifferentCoverageNeverBind() {
        networks.current = replacement
        expectRejected(RelayFailure.DEFAULT_CHANGED)
        networks.current = vpn
        networks.caps = capabilities(vpn = false)
        expectRejected(RelayFailure.CAPABILITIES)
        networks.caps = capabilities(internet = false)
        expectRejected(RelayFailure.CAPABILITIES)
        networks.caps = capabilities()
        networks.link = routes(1)
        expectRejected(RelayFailure.ROUTES)
        networks.link = routes()
        networks.blocked = true
        expectRejected(RelayFailure.BLOCKED)
        assertEquals(5, revoked)
        assertTrue(networks.callbacks.isEmpty())
        assertTrue(bound.tcp.isEmpty() && bound.udp.isEmpty())
    }

    @Test fun exclusionRoutesAreNotUsable() {
        networks.link = routes(type = RouteInfo.RTN_THROW)
        expectRejected(RelayFailure.ROUTES)
        assertTrue(bound.tcp.isEmpty() && bound.udp.isEmpty())
    }

    @Test fun splitCoverageOnlyPermitsPacketsInsideTheApprovedRouteWhileLive() {
        networks.link = routes(1)
        val split = VpnIpv4Routes.from(listOf(IpPrefix(ip, 1))).fingerprint()
        val inside = ByteArray(28).apply {
            this[0] = 0x45
            this[16] = 10
        }
        val outside = inside.clone().apply { this[16] = 128.toByte() }
        RelayVpn(cm, vpn.networkHandle, split) { revoked++ }.use { session ->
            assertFalse(session.permits(inside))
            bound.duringBind = { assertFalse(session.permits(inside)) }
            assertTrue(session.prepare())
            assertTrue(session.permits(inside))
            assertFalse(session.permits(outside))
            assertFalse(session.permits(ByteArray(12)))
            assertNull(session.failure)
            networks.callbacks.single().onLinkPropertiesChanged(vpn, routes())
            assertEquals(RelayFailure.ROUTES, session.failure)
            assertFalse(session.permits(inside))
            assertFalse(session.permits(outside))
        }
    }

    @Test @Config(sdk = [30, 35])
    fun eachAttemptRequiresBothProbesAndARevokedSessionNeverReopens() {
        session().use { first ->
            assertTrue(first.prepare())
            assertTrue(bound.tcp.single().isClosed)
            assertTrue(bound.udp.single().isClosed)
            val previous = networks.callbacks.single()
            session().use { next ->
                assertTrue(next.prepare())
                previous.onLost(vpn)
                previous.onAvailable(vpn)
                assertFalse(first.valid())
                assertEquals(RelayFailure.NETWORK_LOST, first.failure)
                assertTrue(next.valid())
                assertNull(next.failure)
                assertEquals(1, revoked)
                Socket().use { socket ->
                    assertThrows(IOException::class.java) { first.bind(socket) }
                    next.bind(socket)
                    assertSame(socket, bound.tcp.last())
                }
                DatagramSocket(null).use { socket ->
                    next.bind(socket)
                    assertSame(socket, bound.udp.last())
                }
                networks.callbacks.single().onBlockedStatusChanged(vpn, true)
                assertFalse(next.valid())
                assertEquals(RelayFailure.BLOCKED, next.failure)
            }
        }
        assertEquals(2, revoked)
        assertTrue(networks.callbacks.isEmpty())
    }

    @Test fun lossDuringPreflightDiscardsProbeAndPreventsUdp() {
        bound.duringBind = { networks.callbacks.single().onLost(vpn) }
        session().use {
            assertThrows(IOException::class.java) { it.prepare() }
            assertEquals(RelayFailure.NETWORK_LOST, it.failure)
        }
        assertTrue(bound.tcp.single().isClosed)
        assertTrue(bound.udp.isEmpty())
        assertTrue(networks.callbacks.isEmpty())
    }

    @Test fun recheckAfterBindingDistinguishesChangesBeforeCallbacks() {
        bound.duringBind = { networks.current = replacement }
        expectRejected(RelayFailure.DEFAULT_CHANGED)
        networks.current = vpn
        bound.duringBind = { networks.caps = capabilities(internet = false) }
        expectRejected(RelayFailure.CAPABILITIES)
        networks.caps = capabilities()
        bound.duringBind = { networks.link = routes(1) }
        expectRejected(RelayFailure.ROUTES)
        assertEquals(3, revoked)
        assertTrue(networks.callbacks.isEmpty())
    }

    @Test fun replacementCapabilityAndRouteChangesInvalidateApprovedSocketBindings() {
        session().use {
            assertTrue(it.prepare())
            networks.callbacks.single().onAvailable(replacement)
            assertFalse(it.valid())
            assertEquals(RelayFailure.DEFAULT_CHANGED, it.failure)
        }
        session().use {
            assertTrue(it.prepare())
            networks.callbacks.single().onCapabilitiesChanged(vpn, capabilities(internet = false))
            assertFalse(it.valid())
            assertEquals(RelayFailure.CAPABILITIES, it.failure)
        }
        session().use {
            assertTrue(it.prepare())
            networks.callbacks.single().onLinkPropertiesChanged(vpn, routes(1))
            assertFalse(it.valid())
            assertEquals(RelayFailure.ROUTES, it.failure)
        }
        assertEquals(3, revoked)
        assertTrue(networks.callbacks.isEmpty())
    }

    @Test fun bindErrorsReportTheProtocolBeforeNotifyingTheService() {
        lateinit var session: RelayVpn
        val reported = mutableListOf<RelayFailure?>()
        for (tcp in listOf(true, false)) {
            bound.duringBind = {}
            session = RelayVpn(cm, vpn.networkHandle, coverage) {
                assertFalse(session.valid())
                reported.add(session.failure)
            }
            assertTrue(session.prepare())
            val callback = networks.callbacks.single()
            if (tcp) {
                bound.duringBind = { throw IOException() }
                Socket().use { socket -> assertThrows(IOException::class.java) { session.bind(socket) } }
            } else {
                bound.duringBind = { throw SecurityException() }
                DatagramSocket(null).use { socket ->
                    assertThrows(SecurityException::class.java) { session.bind(socket) }
                }
            }
            session.close()
            callback.onLost(vpn)
            assertEquals(reported.last(), session.failure)
        }
        assertEquals(listOf(RelayFailure.BIND_TCP, RelayFailure.BIND_UDP), reported)
        assertTrue(networks.callbacks.isEmpty())
    }

    @Test fun revokedOrIntentionallyClosedSessionIgnoresLateBindErrors() {
        for (blocked in listOf(true, false)) {
            bound.duringBind = {}
            session().use { session ->
                assertTrue(session.prepare())
                val callback = networks.callbacks.single()
                bound.duringBind = {
                    if (blocked) callback.onBlockedStatusChanged(vpn, true) else session.close()
                    throw IOException()
                }
                Socket().use { socket -> assertThrows(IOException::class.java) { session.bind(socket) } }
                assertEquals(if (blocked) RelayFailure.BLOCKED else null, session.failure)
            }
        }
        assertEquals(2, revoked)
        assertTrue(networks.callbacks.isEmpty())
    }
}
