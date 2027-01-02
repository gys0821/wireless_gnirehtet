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
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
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
        var caps: NetworkCapabilities? = null
        var link: LinkProperties? = null
        @Implementation fun getNetworkCapabilities(network: Network) = caps?.takeIf { current == network }
        @Implementation fun getLinkProperties(network: Network) = link?.takeIf { current == network }
        var beforeRead: () -> Unit = {}
        var denyRead = false
        var denyWatch = false
        var callback: ConnectivityManager.NetworkCallback? = null
        var removed = 0

        @Implementation fun getActiveNetwork(): Network? {
            beforeRead()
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

    private fun routes(
        prefixes: List<Pair<String, Int>> = listOf("0.0.0.0" to 0), exclude: Boolean = false
    ) = LinkProperties().apply {
        interfaceName = "tun0"
        fun route(address: String, prefix: Int, type: Int) {
            val destination = IpPrefix(InetAddress.getByName(address), prefix)
            // Android 11's null-gateway branch refers to Inet4Address.ANY,
            // a hidden Android field unavailable on the desktop test JVM.
            val gateway = InetAddress.getByName(if (':' in address) "::" else "0.0.0.0")
            addRoute(ReflectionHelpers.callConstructor(RouteInfo::class.java,
                from(IpPrefix::class.java, destination), from(InetAddress::class.java, gateway),
                from(String::class.java, interfaceName), from(Int::class.javaPrimitiveType!!, type)))
        }
        for ((address, prefix) in prefixes) route(address, prefix, RouteInfo.RTN_UNICAST)
        if (exclude) route("192.0.2.0", 24, RouteInfo.RTN_THROW)
    }

    private fun ConnectivityManager.NetworkCallback.ready(network: Network = vpn, link: LinkProperties = routes()) {
        onAvailable(network)
        onCapabilitiesChanged(network, caps())
        onLinkPropertiesChanged(network, link)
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

    @Test @Config(sdk = [30, 35])
    fun splitDefaultSurvivesReorderingOverlapAndEquivalentDefaultButNotNarrowing() {
        val halves = listOf("0.0.0.0" to 1, "128.0.0.0" to 1)
        monitor().use { source ->
            val events = callback
            events.ready(link = routes(halves))
            assertEquals(listOf(false, true), states)
            source.connector().use { connector ->
                events.onLinkPropertiesChanged(vpn, routes(halves.reversed() + halves + ("127.0.0.0" to 8)))
                events.onLinkPropertiesChanged(vpn, routes())
                assertEquals(listOf(false, true), states)
                DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { server ->
                    assertTrue(connector.trySend(packet(server.localPort)))
                    server.receiveOne()
                }
                events.onLinkPropertiesChanged(vpn, routes(halves.take(1)))
                events.ready()
                assertFalse(connector.trySend(packet(1234)))
                source.assertBlocked()
                assertEquals(listOf(false, true, false), states)
            }
        }
    }

    @Test @Config(sdk = [30, 35])
    fun thirtyThreeUnicastPrefixesAllowOnlyCoveredDestinationsAndPinTheUnion() {
        // Each /30 leaves a gap before the next. Both the allowed address
        // and the first gap use loopback even if the filter regresses.
        val prefixes = List(32) { "127.0.0.${it * 8}" to 30 } + ("192.0.2.0" to 24)
        val link = routes(prefixes)
        assertEquals(33, link.routes.size)
        assertFalse(link.routes.any { it.isDefaultRoute })
        monitor().use { source ->
            val events = callback
            events.ready(link = link)
            assertEquals(listOf(false, true), states)
            source.connector().use { connector ->
                DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { server ->
                    val port = server.localPort
                    assertTrue(connector.trySend(packet(port)))
                    val original = server.receiveOne()
                    assertFalse(connector.trySend(packet(port, 0x7f000004)))
                    assertFalse(connector.trySend(packet(port, 0x7f000004, tcp = true)))
                    // A mutable LinkProperties instance cannot silently widen
                    // the grant. Its next callback must revoke the old one.
                    link.addRoute(routes(listOf("127.0.0.4" to 32)).routes.single())
                    assertFalse(connector.trySend(packet(port, 0x7f000004)))
                    events.onLinkPropertiesChanged(vpn, routes(prefixes.reversed()))
                    assertTrue(connector.trySend(packet(port)))
                    assertEquals(original, server.receiveOne())
                    assertEquals(2, bound.udp.size) // preflight and one live socket
                    assertEquals(1, bound.tcp.size) // preflight only
                    assertEquals(listOf(false, true), states)
                    events.onLinkPropertiesChanged(vpn, link)
                    events.ready(link = routes(prefixes))
                    assertFalse(connector.trySend(packet(port)))
                    assertEquals(listOf(false, true, false), states)
                    source.assertBlocked()
                }
            }
        }
    }

    @Test @Config(sdk = [30, 35])
    fun coveredTcpSynOpensOnlyTheBoundSocketAfterAnUncoveredSyn() {
        val prefixes = List(32) { "192.0.2.${it * 4}" to 31 } + ("127.0.0.1" to 32)
        val replies = LinkedBlockingQueue<ByteArray>()
        monitor().use { source ->
            callback.ready(link = routes(prefixes))
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 3000
                source.open(ref, { replies.add(it) }, { fail("Unexpected connector failure") }).use { connector ->
                    assertFalse(connector.trySend(packet(server.localPort, 0x7f000002, tcp = true)))
                    assertTrue(connector.trySend(packet(server.localPort, tcp = true)))
                    server.accept().use { accepted ->
                        val response = checkNotNull(replies.poll(3, SECONDS))
                        assertEquals(0x12, response[33].toInt()) // SYN-ACK
                        assertEquals(2, bound.tcp.size) // Preflight and one admitted destination.
                        assertEquals(accepted.port, bound.tcp.last().localPort)
                        assertTrue(source.diagnostics().contains("IPv4 33 · PARTIAL · OUTSIDE 1"))
                    }
                }
            }
        }
    }

    private fun DatagramSocket.receiveOne(): Int {
        soTimeout = 3000
        val packet = DatagramPacket(ByteArray(8), 8)
        receive(packet)
        assertEquals(1, packet.length)
        assertEquals(1, packet.data[0].toInt())
        return packet.port
    }

    @Test @Config(sdk = [30, 35])
    fun noIpv4CoverageCannotBecomeReadyOnALaterCallback() {
        for (link in listOf(routes(emptyList()), routes(listOf("::" to 0)))) {
            states.clear()
            monitor().use { source ->
                val events = callback
                events.ready(link = link)
                events.ready()
                source.assertBlocked()
                assertEquals(listOf(false), states)
                assertSame(events, networks.callback)
            }
        }
    }

    @Test fun explicitIpv4ExclusionWithSplitUnicastRoutesNeverBecomesReady() {
        val split = listOf("0.0.0.0" to 1, "128.0.0.0" to 1)
        monitor().use { source ->
            val events = callback
            events.ready(link = routes(split, exclude = true))
            events.ready(link = routes(split))
            source.assertBlocked()
            assertEquals(listOf(false), states)
            assertSame(events, networks.callback)
        }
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
            assertSame(old, networks.callback)
            first.close()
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

    @Test fun retiredNetworkPropertiesCannotRevokeAnApprovedReplacement() {
        monitor().use { source ->
            available()
            available(replacement)
            callback.onLost(vpn)
            assertTrue(source.approve(checkNotNull(source.status()?.candidate)))
            source.connector().use {
                callback.onLost(vpn)
                callback.onCapabilitiesChanged(vpn, caps(isVpn = false))
                callback.onLinkPropertiesChanged(vpn, routes(listOf("::" to 0)))
                callback.onBlockedStatusChanged(vpn, true)
                assertEquals(replacement, networks.current)
                assertTrue(source.diagnostics().contains("SOCKETS_OK"))
                assertNull(source.status())
                assertNotNull(source.capture())
                assertEquals(listOf(false, true, false, true), states)

                // The retired handle can become the real default again. Its
                // return must revoke the replacement and require fresh facts.
                callback.onAvailable(vpn)
                source.assertBlocked()
                assertNull(source.status()?.candidate)
                available()
                assertTrue(source.approve(checkNotNull(source.status()?.candidate)))
                callback.onBlockedStatusChanged(vpn, true)
                source.assertBlocked()
                assertTrue(source.diagnostics().contains("ANDROID_BLOCKED"))
            }
        }
    }

    @Test fun unknownNetworkPropertiesStillWithdrawALiveLease() {
        monitor().use { source ->
            available()
            source.connector().use {
                callback.onCapabilitiesChanged(replacement, caps())
                source.assertBlocked()
                assertTrue(source.diagnostics().contains("DEFAULT_CHANGED"))
                assertEquals(listOf(false, true, false), states)
            }
        }
    }

    @Test fun lossOrMissingCapabilityOrRouteIsTerminalEvenIfTheSameHandleReturns() {
        val events = listOf<(ConnectivityManager.NetworkCallback) -> Unit>(
            { it.onLost(vpn) },
            { it.onBlockedStatusChanged(vpn, true) },
            { it.onCapabilitiesChanged(vpn, caps(isVpn = false)) },
            { it.onCapabilitiesChanged(vpn, caps(internet = false)) },
            { it.onLinkPropertiesChanged(vpn, routes(listOf("::" to 0))) },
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
                assertSame(old, networks.callback)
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
                assertTrue(source.diagnostics().contains(if (lose) "NETWORK_LOST" else "BIND_UDP"))
                assertTrue(bound.allClosed())
                assertEquals(listOf(false, true, false), states)
                old.ready()
                source.assertBlocked()
            }
        }
        assertEquals(2, bound.tcp.size)
        assertEquals(1, bound.udp.size)
    }

    private fun packet(port: Int, destination: Int = 0x7f000001, tcp: Boolean = false) =
        OwnedPacket(ByteBuffer.allocate(if (tcp) 40 else 29).apply {
            put(0, 0x45)
            putShort(2, capacity().toShort())
            put(9, if (tcp) 6 else 17)
            putInt(12, 0x0a000002)
            putInt(16, destination)
            putShort(20, 31000)
            putShort(22, port.toShort())
            if (tcp) {
                put(32, 0x50)
                put(33, 2)
            } else {
                putShort(24, 9)
                put(28, 1)
            }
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
            assertTrue(source.diagnostics().contains("BIND_UDP"))
            assertEquals(listOf(false, true, false), states)
            old.ready()
            source.assertBlocked()
            connector.close()
        }
    }

    private fun available(network: Network = vpn, link: LinkProperties = routes()) {
        networks.current = network
        networks.caps = caps()
        networks.link = link
        callback.ready(network, link)
    }

    private val main get() = shadowOf(android.os.Looper.getMainLooper())
    private fun automatic(handle: Long = vpn.networkHandle) =
        VpnEgressMonitor(cm, handle, autoReapprove = true).also { it.watch(states::add) }

    @Test fun missingSelectedHelperNeverOpensAnInProcessSocket() {
        val app = RuntimeEnvironment.getApplication()
        VpnEgressMonitor(cm, vpn.networkHandle, helper = RelayBinding(app)).use { source ->
            source.watch(states::add)
            available()
            assertThrows(IllegalStateException::class.java) { source.connector() }
            assertTrue(source.diagnostics().contains("HELPER_OPEN"))
            assertEquals(listOf(false, true, false), states)
            assertNull(source.capture())
            assertTrue(bound.tcp.isEmpty() && bound.udp.isEmpty())
        }
    }

    @Test fun helperLossBlocksOnlyVpnAndReapprovalUsesFreshStream() =
        disconnect(null, VpnBlockReason.HELPER_LOST)

    @Test fun helperReportsUidBlockBeforeEofAndReapprovalRequiresNewSockets() =
        disconnect(RelayFailure.BLOCKED, VpnBlockReason.HELPER_BLOCKED)

    private fun disconnect(status: RelayFailure?, expected: VpnBlockReason) {
        val streams = LinkedBlockingQueue<Socket>()
        val local = InetAddress.getByName("127.0.0.1")
        val dialer = RelayDialer { handle, fingerprint, classic, permitted ->
            assertTrue(permitted())
            assertFalse(classic)
            assertEquals(vpn.networkHandle, handle)
            val scope = VpnIpv4Routes.from(listOf(IpPrefix(local, 0)))
            assertArrayEquals(scope.fingerprint(), fingerprint)
            ServerSocket(0, 1, local).use { server ->
                val sock = Socket(local, server.localPort)
                val remote = server.accept()
                streams.add(remote)
                java.io.DataOutputStream(remote.getOutputStream()).apply {
                    writeShort(RelayFrame.READY)
                    writeInt(RelayContract.VERSION)
                }
                RelayStream(sock.getInputStream(), sock.getOutputStream(), sock::close) { status }
            }
        }
        VpnEgressMonitor(cm, vpn.networkHandle, helper = dialer).use { source ->
            available()
            val registry = RouteRegistry(listOf(source))
            val table = RouteTable(checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY))))
            val changes = LinkedBlockingQueue<Pair<RouteRef, Boolean>>()
            val ordinary = LinkedBlockingQueue<ByteArray>()
            val faults = LinkedBlockingQueue<Fault>()
            val direct = object : RouteConnector {
                override val ref = RouteRef(0, 1)
                override fun trySend(packet: OwnedPacket) = ordinary.offer(packet.bytes)
                override fun close() = Unit
            }
            RelayMux(registry, table, { route, up ->
                table.update(route, up)
                if (route.id == 1) changes.add(route to up)
            }, { _, _, _ -> true }, { fault, _ -> faults.add(fault) }).use { mux ->
                fun change(up: Boolean): RouteRef {
                    val state = checkNotNull(changes.poll(3, SECONDS))
                    assertEquals(up, state.second)
                    return state.first
                }
                mux.start(direct)
                change(false)
                val old = change(true)
                streams.remove().close()
                change(false)
                assertTrue(source.diagnostics().contains(expected.name))
                val stale = packet(445, 0xc0000201.toInt()).bytes
                mux.submit(old, stale, stale.size)
                val regular = packet(446, 0xc0000201.toInt()).bytes
                mux.submit(direct.ref, regular, regular.size)
                assertArrayEquals(regular, ordinary.poll(3, SECONDS))
                assertTrue(source.approve(checkNotNull(source.status()?.candidate)))
                val fresh = change(true)
                assertTrue(fresh.epoch > old.epoch)
                streams.remove().use { remote ->
                    remote.soTimeout = 3000
                    mux.submit(old, stale, stale.size)
                    val current = packet(447, 0xc0000201.toInt()).bytes
                    mux.submit(fresh, current, current.size)
                    val input = java.io.DataInputStream(remote.getInputStream())
                    assertArrayEquals(current, RelayFrame.readPacket(input, input.readUnsignedShort()))
                    callback.onLost(vpn)
                    change(false)
                    assertEquals(-1, input.read())
                }
                assertTrue(bound.tcp.isEmpty() && bound.udp.isEmpty())
                assertTrue(faults.isEmpty() && ordinary.isEmpty())
            }
        }
    }

    @Test fun automaticRecoveryRequiresAnInitiallyConfirmedAndUsableVpn() {
        for (handle in listOf(0L, replacement.networkHandle, vpn.networkHandle)) {
            automatic(handle).use { source ->
                if (handle == vpn.networkHandle) {
                    callback.onAvailable(vpn)
                    callback.onLost(vpn) // Never established the original scope.
                }
                available()
                main.idleFor(30, SECONDS)
                assertFalse(source.automatic)
                source.assertBlocked()
                assertTrue(source.approve(checkNotNull(source.status()?.candidate)))
                callback.onLost(vpn)
                available()
                main.idleFor(30, SECONDS)
                source.assertBlocked()
            }
        }
    }

    @Test @Config(sdk = [30, 35])
    fun automatedConsentUsesExactCoverageEvenAcrossHandleChangesAndRepeatedLoss() {
        val partial = routes(listOf("127.0.0.0" to 8))
        val split = routes(listOf("127.128.0.0" to 9, "127.0.0.0" to 9))
        automatic().use { source ->
            available(link = partial)
            val stale = checkNotNull(source.capture())
            available(replacement, routes(listOf("192.0.2.0" to 24)))
            callback.onLost(vpn) // Late callback after Android changed default.
            main.idleFor(10, SECONDS)
            val prompt = checkNotNull(source.status()?.candidate)
            source.assertBlocked()
            available(replacement, routes()) // A superset also requires a person.
            main.idleFor(10, SECONDS)
            source.assertBlocked()
            available(replacement, split)
            assertFalse(source.approve(prompt))
            assertNull(source.status()?.candidate)
            main.idleFor(1, SECONDS)
            assertNull(source.status())
            assertThrows(IllegalStateException::class.java) { stale.open(ref, {}, {}) }
            source.connector().close()
            repeat(5) {
                callback.onLost(replacement)
                available(replacement, partial)
                main.idleFor(1, SECONDS)
                assertNull(source.status())
                source.connector().close()
            }
            assertEquals(7, states.count { it })
        }
    }

    @Test fun differentOrRedactedOwnerAndManualOverrideCannotTransferAutomaticPermission() {
        fun owner(uid: Int) = caps().also { ReflectionHelpers.setField(it, "mOwnerUid", uid) }
        fun connected(uid: Int) {
            val caps = owner(uid)
            networks.caps = caps
            networks.link = routes()
            callback.onAvailable(vpn)
            callback.onCapabilitiesChanged(vpn, caps)
            callback.onLinkPropertiesChanged(vpn, checkNotNull(networks.link))
            callback.onBlockedStatusChanged(vpn, false)
        }
        automatic().use { source ->
            connected(11001)
            source.connector().close()
            callback.onLost(vpn)
            connected(-1)
            main.idleFor(10, SECONDS)
            source.assertBlocked()
            connected(11001)
            networks.caps = owner(11002) // Live state changed before the callback.
            main.idleFor(1, SECONDS)
            source.assertBlocked()
            connected(11002)
            main.idleFor(15, SECONDS)
            source.assertBlocked()
            assertTrue(source.approve(checkNotNull(source.status()?.candidate)))
            assertFalse(source.automatic)
            callback.onLost(vpn)
            connected(11001)
            main.idleFor(20, SECONDS)
            source.assertBlocked()
        }
    }

    @Test fun unstableVpnOrStoppedSharingCancelsTheScheduledCheck() {
        val source = automatic()
        source.use {
            available()
            callback.onLost(vpn)
            available()
            main.idleFor(800, MILLISECONDS)
            callback.onBlockedStatusChanged(vpn, true)
            main.idleFor(2, SECONDS)
            source.assertBlocked()
            callback.onBlockedStatusChanged(vpn, false)
            main.idleFor(800, MILLISECONDS)
            callback.onCapabilitiesChanged(vpn, caps(internet = false))
            available()
            main.idleFor(800, MILLISECONDS)
            source.assertBlocked()
            assertTrue(checkNotNull(source.status()).autoPending)
            source.stopAutomatic()
            main.idleFor(2, SECONDS)
            source.assertBlocked()
        }
        automatic().use {
            available()
            callback.onLost(vpn)
            available()
        }
        main.idleFor(20, SECONDS)
        assertEquals(listOf(false, true, false, false, true, false), states)
        assertNull(networks.callback)
    }

    @Test fun liveReadsRetryWithBackoffAndStopOnPersistentMismatch() {
        automatic().use { source ->
            available()
            callback.onLost(vpn)
            available()
            networks.denyRead = true
            main.idleFor(1, SECONDS)
            networks.denyRead = false
            source.assertBlocked()
            main.idleFor(1, SECONDS)
            source.assertBlocked()
            main.idleFor(1, SECONDS)
            source.connector().close()
            callback.onLost(vpn)
            available()
            networks.link = routes(listOf("192.0.2.0" to 24))
            main.idleFor(14, SECONDS)
            assertTrue(checkNotNull(source.status()).autoPending)
            main.idleFor(1, SECONDS)
            assertNotNull(source.status()?.candidate)
            available() // No material change, even if the live read now matches.
            main.idleFor(30, SECONDS)
            source.assertBlocked()
            callback.onLost(vpn)
            available()
            main.idleFor(1, SECONDS)
            source.connector().close()
        }
    }

    @Test fun networkLossDuringTheLiveReadCannotApplyAnOldCheckToANewObservation() {
        automatic().use { source ->
            available()
            callback.onLost(vpn)
            available()
            networks.beforeRead = {
                networks.beforeRead = {}
                callback.onLost(vpn)
                available()
            }
            main.idleFor(1, SECONDS)
            source.assertBlocked()
            assertTrue(checkNotNull(source.status()).autoPending)
            main.idleFor(1, SECONDS)
            source.connector().close()
            assertEquals(listOf(false, true, false, true), states)
        }
    }

    @Test fun unrelatedFailuresAfterStableBindingsGetIndependentRetryBudgets() {
        automatic().use { source ->
            available()
            repeat(6) {
                bound.onBind = { throw IOException("temporarily unavailable") }
                assertThrows(IOException::class.java) { source.connector() }
                bound.onBind = {}
                main.idleFor(1, SECONDS)
                source.connector().use { main.idleFor(30, SECONDS) }
            }
        }
    }

    @Test fun failedBindAfterAutomaticApprovalCannotLoopOrUseUnboundSockets() {
        automatic().use { source ->
            available()
            bound.onBind = { throw IOException("blocked") }
            for (delay in listOf(1L, 2L, 4L, 8L)) {
                assertThrows(IOException::class.java) { source.connector() }
                source.assertBlocked()
                main.idleFor(delay, SECONDS)
            }
            assertThrows(IOException::class.java) { source.connector() }
            main.idleFor(30, SECONDS)
            source.assertBlocked()
            assertNotNull(source.status()?.candidate)
            assertTrue(bound.allClosed())
            assertEquals(5, bound.tcp.size)
            assertTrue(bound.udp.isEmpty())
        }
    }

    @Test @Config(sdk = [30, 35])
    fun aLostGrantRequiresNewConsentEvenBeforeBConnects() {
        val log = mutableListOf<VpnRouteEvent>()
        val link = routes(List(33) { "198.18.${it * 2}.0" to 24 })
        VpnEgressMonitor(cm, vpn.networkHandle, log::add).use { source ->
            available(link = link)
            callback.onLost(vpn)
            assertEquals("A · VPN CHECK · NETWORK_LOST\nIPv4 33 · PARTIAL · OUTSIDE 0", source.diagnostics())
            assertNull(source.status()?.candidate)
            available(link = link)
            source.assertBlocked()
            val pending = checkNotNull(source.status())
            assertTrue(pending.sameNetwork)
            val token = checkNotNull(pending.candidate)
            assertFalse(source.approve(VpnCandidate()))
            assertTrue(source.approve(token))
            assertFalse(source.approve(token))
            assertNull(source.status())
            assertTrue(source.diagnostics().contains("WAIT_RECEIVER"))
            source.connector().use { old ->
                assertTrue(source.diagnostics().contains("SOCKETS_OK"))
                callback.onLost(vpn)
                assertFalse(old.trySend(packet(1234)))
            }
            assertEquals(listOf(
                VpnRouteEvent.Blocked(VpnBlockReason.NETWORK_LOST, VpnStage.WAIT_RECEIVER),
                VpnRouteEvent.Reapproved,
                VpnRouteEvent.Blocked(VpnBlockReason.NETWORK_LOST, VpnStage.SOCKETS_OK)), log)
        }
        assertNull(networks.callback)
        assertEquals(1, networks.removed)
    }

    @Test fun noInitialVpnDoesNotInheritConsentAndCannotReuseAPromptAcrossSessions() {
        val first = monitor(0)
        val old = callback
        old.onAvailable(vpn)
        old.onCapabilitiesChanged(vpn, caps(isVpn = false))
        old.onBlockedStatusChanged(vpn, false)
        old.onLinkPropertiesChanged(vpn, routes())
        assertNull(first.status()?.candidate)
        available()
        val pending = checkNotNull(first.status())
        assertFalse(pending.sameNetwork)
        val token = checkNotNull(pending.candidate)
        first.assertBlocked()
        first.close()
        old.ready()
        assertNull(first.status())
        assertFalse(first.approve(token))
        monitor(0).use { second ->
            available()
            assertFalse(second.approve(token))
            second.assertBlocked()
            assertTrue(second.approve(checkNotNull(second.status()?.candidate)))
            second.connector().close()
        }
    }

    @Test fun interimChangesInvalidatePendingConsentAndCallbacksCannotRestoreARevokedGrant() {
        monitor().use { source ->
            available()
            callback.onLost(vpn)
            callback.onAvailable(vpn)
            callback.onCapabilitiesChanged(vpn, caps())
            callback.onLinkPropertiesChanged(vpn, routes())
            assertNull(source.status()?.candidate)
            callback.onBlockedStatusChanged(vpn, false)
            val changes = listOf<() -> Unit>(
                { callback.onBlockedStatusChanged(vpn, true) },
                { callback.onLinkPropertiesChanged(vpn, routes(listOf("127.0.0.1" to 32))) },
                { callback.onCapabilitiesChanged(vpn, caps(internet = false)) },
                { callback.onLinkPropertiesChanged(vpn, routes(exclude = true)) },
                { callback.onLost(vpn) },
                { available(replacement) }
            )
            for (change in changes) {
                val ticket = checkNotNull(source.status()?.candidate)
                change()
                available()
                assertFalse(source.approve(ticket))
                source.assertBlocked()
            }
            assertEquals(listOf(false, true, false), states)
            assertTrue(bound.tcp.isEmpty() && bound.udp.isEmpty())
            assertTrue(source.approve(checkNotNull(source.status()?.candidate)))
            assertEquals(listOf(false, true, false, true), states)
        }
    }

    @Test fun approvalRechecksActualDefaultCapabilitiesAndScopeIfCallbacksLag() {
        monitor(0).use { source ->
            val changes = listOf<() -> Unit>(
                { networks.current = replacement },
                { networks.caps = caps(isVpn = false) },
                { networks.caps = caps(internet = false) },
                { networks.link = null },
                { networks.link = routes(exclude = true) },
                { networks.link = routes(listOf("192.0.2.0" to 24)) },
                { networks.denyRead = true }
            )
            for (change in changes) {
                available()
                val ticket = checkNotNull(source.status()?.candidate)
                change()
                assertFalse(source.approve(ticket))
                networks.denyRead = false
                available()
                assertFalse(source.approve(ticket))
                source.assertBlocked()
            }
            assertTrue(bound.tcp.isEmpty() && bound.udp.isEmpty())
            assertTrue(source.approve(checkNotNull(source.status()?.candidate)))
            source.connector().close()
        }
    }

    @Test fun queuedOpenCannotBindToOrInvalidateTheNewGrant() {
        monitor().use { source ->
            available()
            val queued = checkNotNull(source.capture())
            callback.onLost(vpn)
            assertNull(source.capture())
            available()
            assertTrue(source.approve(checkNotNull(source.status()?.candidate)))
            assertThrows(IllegalStateException::class.java) { queued.open(ref, {}, {}) }
            assertTrue(bound.tcp.isEmpty() && bound.udp.isEmpty())
            source.connector(RouteRef(1, 4)).close()
            assertEquals(listOf(false, true, false, true), states)
        }
    }

    @Test fun oldAttemptBindFailureCannotRevokeANewAttemptOnTheSameLease() {
        monitor().use { source ->
            available()
            val registry = RouteRegistry(listOf(source))
            val grants = checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY)))
            val faults = LinkedBlockingQueue<Fault>()
            fun start(updates: LinkedBlockingQueue<Boolean>): RelayMux {
                val table = RouteTable(grants)
                val mux = RelayMux(registry, table, { route, ready ->
                    table.update(route, ready)
                    if (route.id == source.grant.id) updates.add(ready)
                }, { _, _, _ -> true }, { fault, _ -> faults.add(fault) })
                mux.start(object : RouteConnector {
                    override val ref = RouteRef(0, 1)
                    override fun trySend(packet: OwnedPacket) = true
                    override fun close() = Unit
                })
                return mux
            }
            val inBind = CountDownLatch(1)
            val release = CountDownLatch(1)
            lateinit var oldWorker: Thread
            bound.onBind = {
                bound.onBind = {}
                oldWorker = Thread.currentThread()
                inBind.countDown()
                // Model a native bind that ignores cancellation until after
                // the next Wi-Fi Aware attempt is ready.
                while (release.count > 0) {
                    try {
                        if (!release.await(10, SECONDS)) throw IOException("wait timed out")
                    } catch (_: InterruptedException) {
                        // shutdownNow cannot cancel the native operation.
                    }
                }
                throw IOException("old attempt bind failed")
            }
            val old = start(LinkedBlockingQueue())
            try {
                assertTrue(inBind.await(3, SECONDS))
                old.close()
                assertNull(source.status())
                val updates = LinkedBlockingQueue<Boolean>()
                start(updates).use {
                    assertEquals(false, updates.poll(3, SECONDS))
                    assertEquals(true, updates.poll(3, SECONDS))
                    assertTrue(source.diagnostics().contains("SOCKETS_OK"))
                    assertEquals(2, bound.tcp.size)
                    assertEquals(1, bound.udp.size)
                    release.countDown()
                    oldWorker.join(3000)
                    assertFalse(oldWorker.isAlive)
                    assertTrue(bound.tcp.first().isClosed)
                    assertTrue(source.diagnostics().contains("SOCKETS_OK"))
                    assertNotNull(source.capture())
                    assertNull(source.status())
                    assertEquals(listOf(false, true), states)
                    assertTrue(updates.isEmpty())
                    assertTrue(faults.isEmpty())
                }
            } finally {
                release.countDown()
                old.close()
                registry.close()
            }
        }
    }

    @Test fun oldBindFinishingAfterReapprovalCannotRevokeOrUseTheNewPermission() {
        monitor().use { source ->
            available()
            bound.onBind = {
                bound.onBind = {}
                callback.onLost(vpn)
                available(replacement)
                assertTrue(source.approve(checkNotNull(source.status()?.candidate)))
            }
            assertThrows(IOException::class.java) { source.connector() }
            assertTrue(bound.allClosed())
            assertEquals(listOf(false, true, false, true), states)
            source.connector(RouteRef(1, 4)).use {
                assertTrue(source.diagnostics().contains("SOCKETS_OK"))
                val next = Shadow.extract<Bindings>(replacement)
                assertEquals(1, next.tcp.size)
                assertEquals(1, next.udp.size)
            }
        }
    }

    @Test @Config(sdk = [30, 35])
    fun blockedTcpNeverConnectsAndFreshTcpWorksOnlyAfterConsentAndBinding() = tcpRecovery(false)

    @Test fun automatedRecoveryRequiresFreshTcpBoundToTheVpn() = tcpRecovery(true)

    private fun tcpRecovery(auto: Boolean) {
        (if (auto) automatic() else monitor()).use { source ->
            available()
            val previous = source.connector()
            callback.onLost(vpn)
            available()
            val responses = LinkedBlockingQueue<ByteArray>()
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val request = packet(server.localPort, tcp = true)
                assertFalse(previous.trySend(request))
                source.assertBlocked()
                server.soTimeout = 150
                assertThrows(SocketTimeoutException::class.java) { server.accept().close() }
                if (auto) main.idleFor(1, SECONDS)
                else assertTrue(source.approve(checkNotNull(source.status()?.candidate)))
                assertFalse(previous.trySend(request))
                source.open(RouteRef(1, 4), { responses.add(it) }, { fail() }).use { fresh ->
                    server.soTimeout = 3000
                    assertTrue(fresh.trySend(request))
                    server.accept().use { socket ->
                        assertEquals(0x12, checkNotNull(responses.poll(3, SECONDS))[33].toInt())
                        assertEquals(socket.port, bound.tcp.last().localPort)
                    }
                }
            }
        }
    }
}
