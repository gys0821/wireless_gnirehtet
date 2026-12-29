package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.app.AlarmManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.shadows.ShadowWifiAwareManager
import org.robolectric.util.ReflectionHelpers.getField
import org.robolectric.util.ReflectionHelpers.setField

// B runs the service and actual TUN reader. A runs the production Transfer,
// authenticated Bluetooth / loopback Aware stream and route mux. Android
// radios, TUN, owner lookup, Termux and the external VPN are test doubles.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = RoutingApplication::class, shadows = [
    BluetoothServiceTest.Routes::class, ReceiverControlIntegrationTest.Owners::class,
    CodedLinkTest.Radio::class, AwareTest.Messages::class
])
class AutoAppRouteServiceTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val adapter = checkNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val device = adapter.getRemoteDevice("22:33:44:55:66:77")
    private val code = PairCode.generate()
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val codes = FixedCodes(app) { key }
    private val store = AppRouteStore(app)
    private val token = StandbySession(routes = true)
    private val tun = TestTun()
    private val intent = Intent(app, LinkService::class.java)
    private val controller = Robolectric.buildService(LinkService::class.java, intent)
    private val service get() = controller.get()
    private val current get() = getField<Transfer?>(service, "transfer")
    private val move get() = getField<Any?>(service, "receiverMove")
    private val resources = mutableListOf<AutoCloseable>()
    private val radios = mutableListOf<BluetoothSocket>()
    private val history get() = ConnectionLog(app).entries()
    private val failures = LinkedBlockingQueue<Fault>()
    private lateinit var methods: Set<Transport>
    private lateinit var tunnel: TunnelSession
    private lateinit var policy: AppRouteSelection

    @Before fun setup() {
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
            setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        }
        shadowOf(adapter).apply {
            setState(BluetoothAdapter.STATE_ON)
            setIsLeCodedPhySupported(true)
            setIsLeExtendedAdvertisingSupported(true)
        }
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN, NEARBY_WIFI_DEVICES)
        val manager = checkNotNull(app.getSystemService(WifiAwareManager::class.java))
        shadowOf(manager).apply {
            setAvailable(true)
            setSessionDetached(true)
            setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1)
                .also { resources.add(it) })
            setDiscoverySessionToSubscribe(ShadowWifiAwareManager.newSubscribeDiscoverySession(manager, 1, 2)
                .also { resources.add(it) })
        }
        ShadowVpnService.setPrepareResult(null)
        codes.save(false, code)
        ClassicMemory(app, codes).save(code, device)
        installRouteApp("net.test.player", 10170)
        val rule = AppRouteResolver(app).choices().single { it.packageName == "net.test.player" }.rule()
        policy = AppRouteSelection(true, listOf(rule))
        assertTrue(store.save(policy))
        controller.create()
        setField(service, "codes", codes)
    }

    @After fun reset() {
        controller.destroy()
        resources.asReversed().forEach { runCatching { it.close() } }
        main.idle()
        Link.listener = null
        Link.transport = Transport.AWARE
        Link.show(R.string.idle)
        if (::tunnel.isInitialized) assertTrue(tun.closed)
    }

    private fun await(oneTaskAtATime: Boolean = false, condition: () -> Boolean) {
        repeat(300) {
            // Robolectric connects Bluetooth with JDK pipes. Wake a blocked
            // reader after each write instead of waiting for its one-second poll.
            for (radio in radios) if (radio.isConnected) {
                radio.outputStream.flush()
                shadowOf(radio).inputStreamFeeder.flush()
            }
            if (oneTaskAtATime) {
                if (!main.isIdle) main.runOneTask()
            } else main.idleFor(Duration.ofMillis(10))
            if (condition()) return
            Thread.sleep(10)
        }
        error("Timeout at ${app.getString(Link.message)} (${Link.diagnostic}), A=$failures, B=${history.take(5)}")
    }

    private fun ServerSocket.connectedSocket(): Socket {
        soTimeout = 10
        var result: Socket? = null
        await {
            try {
                result = accept()
                true
            } catch (_: SocketTimeoutException) { false }
        }
        return checkNotNull(result).also {
            it.soTimeout = 3000
            resources.add(it)
        }
    }

    private class Vpn : RouteSource {
        override val grant = RouteGrant(APP_VPN_KEY, 1, 3)
        val requests = LinkedBlockingQueue<ByteArray>()
        @Volatile lateinit var reply: (ByteArray) -> Unit
        @Volatile lateinit var change: (Boolean) -> Unit

        override fun watch(changed: (Boolean) -> Unit): Closeable {
            change = changed
            changed(true)
            return Closeable { }
        }

        override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit): RouteConnector {
            this.reply = reply
            return object : RouteConnector {
                override val ref = ref
                override fun trySend(packet: OwnedPacket) = requests.offer(packet.bytes)
                override fun close() = Unit
            }
        }
    }

    private fun packet(uid: Int, reply: Boolean = false, marker: Int = 1) = ByteBuffer.allocate(29).apply {
        put(0, 0x45)
        putShort(2, 29)
        put(8, 64)
        put(9, 17)
        putInt(12, if (reply) 0xc000022a.toInt() else 0x0a000002)
        putInt(16, if (reply) 0x0a000002 else 0xc000022a.toInt())
        putShort(20, (if (reply) 443 else 20000 + uid).toShort())
        putShort(22, (if (reply) 20000 + uid else 443).toShort())
        putShort(24, 9)
        put(28, marker.toByte())
    }.array()

    private fun start(from: Transport, to: Transport? = null, automatic: Boolean = false) {
        methods = if (to == null) emptySet() else setOf(from, to)
        app.getSharedPreferences("choices", 0).edit().putBoolean(RECEIVER_AUTO_SWITCH, automatic).apply()
        intent.putExtra("transport", from.name)
        service.onStartCommand(intent, 0, 1)
        tunnel = getField(service, "tunnel")
        tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
    }

    private fun path(first: Boolean): Any {
        if (first) {
            await { getField<Any?>(service, "link") != null }
            return getField(service, "link")
        }
        await { move != null }
        val radio = getField<DirectReceiver>(checkNotNull(move), "radio")
        return getField(radio, "link")
    }

    private fun connect(method: Transport, first: Boolean, host: Transfer, relayPort: Int) {
        val path = path(first)
        if (method == Transport.AWARE) {
            val local = InetAddress.getByName("::1") as Inet6Address
            ServerSocket().use { listener ->
                listener.reuseAddress = true
                listener.bind(InetSocketAddress(local, DATA_PORT))
                setField(path, "delivered", true)
                setField(path, "enhanced", true)
                getField<() -> Unit>(path, "progress")()
                getField<(Network, Inet6Address, Inet6Address) -> Unit>(path, "ready")(
                    ShadowNetwork.newInstance(41), local, local)
                host.bridge(listener.connectedSocket(), relayPort)
            }
        } else {
            val socket = if (method == Transport.CODED) {
                val channel = device.createInsecureL2capChannel(0x81)
                channel.connect()
                getField<() -> Unit>(path, "progress")()
                getField<(BluetoothSocket) -> Unit>(path, "ready")(channel)
                channel
            } else {
                fun task(): Transfer? = if (first) current else getField(checkNotNull(move), "task")
                await { task() != null }
                val selected = checkNotNull(task())
                synchronized(selected) {
                    getField<List<Closeable>>(selected, "resources").filterIsInstance<BluetoothSocket>().single()
                }
            }
            radios.add(socket)
            val raw = shadowOf(socket)
            val peer = PeerStream(Closeable { raw.inputStreamFeeder.close() },
                raw.outputStreamSink, raw.inputStreamFeeder)
            host.bluetooth(peer, true, method, if (first) code else token.secret(method), relayPort)
        }
    }

    private inner class Endpoint(
        val method: Transport, first: Boolean = false,
        private val session: StandbySession? = if (methods.isEmpty()) null else token,
        deny: Boolean = false, window: Long = 17
    ) {
        val vpn = Vpn()
        val active = AtomicBoolean()
        val refreshed = AtomicBoolean()
        private val registry = RouteRegistry(if (deny) emptyList() else listOf(vpn)).also { resources.add(it) }
        val host = Transfer({ false }, { null }, { active.set(true) }, { fault, _ -> failures.add(fault) },
            enhanced = true, window = window, standby = session, offers = methods,
            providerRoutes = registry, onRouteRefresh = { refreshed.set(true) }).also { resources.add(it) }
        val relay = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).also {
            resources.add(it)
            connect(method, first, host, it.localPort)
        }

        fun prepare(): Socket = relay.connectedSocket()

        fun activate(socket: Socket = prepare(), routed: Boolean = true) {
            direct = socket
            DataOutputStream(socket.getOutputStream()).writeInt(42)
            await { active.get() && Link.message == R.string.active && Link.transport == method &&
                (!routed || Link.appVpnReady == true) }
            assertTrue(Link.canEditReceiverRoutes)
            assertEquals(methods, Link.switchOptions)
            val directSession = getField<StandbySession?>(service, "direct")
            if (session == null) assertNull(directSession) else assertTrue(checkNotNull(directSession).matches(session))
            assertEquals(routed, host.hasRoutes)
            assertEquals(routed, checkNotNull(current).hasRoutes)
            assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
            assertFalse(tun.closed)
        }

        lateinit var direct: Socket

        fun roundTrip(viaVpn: Boolean, uid: Int = if (viaVpn) 10170 else 10171) {
            val data = packet(uid)
            val answer = packet(uid, true)
            tun.send(data)
            if (viaVpn) {
                await { vpn.requests.isNotEmpty() }
                assertArrayEquals(data, vpn.requests.remove())
                vpn.reply(answer)
            } else {
                val input = DataInputStream(direct.getInputStream())
                await { input.available() >= data.size }
                assertArrayEquals(data, ByteArray(data.size).also(input::readFully))
                direct.getOutputStream().write(answer)
            }
            await { tun.incoming.isNotEmpty() }
            assertArrayEquals(answer, tun.incoming.remove())
        }
    }

    private fun switch(from: Transport, to: Transport) {
        start(from, to)
        val old = Endpoint(from, first = true)
        old.activate()
        old.roundTrip(true)
        old.roundTrip(false)
        val original = current
        val editor = checkNotNull(Link.receiverRoutes)
        checkNotNull(Link.switchTransport)(to)
        assertFalse(editor(policy.copy(enabled = false)))
        val candidate = Endpoint(to)
        // Even successful route negotiation is not enough without a relay.
        val socket = candidate.prepare()
        assertFalse(candidate.active.get())
        assertSame(original, current)
        old.roundTrip(true)
        old.roundTrip(false)
        candidate.activate(socket)
        assertNotSame(original, current)
        assertTrue(history.any { it.event == LogEvent.SWITCHED && it.transport == to })
        candidate.roundTrip(true)
        // Same addresses, ports and epoch, but a reply from the closed path.
        old.vpn.reply(packet(10170, true, marker = 42))
        candidate.roundTrip(false)
        assertTrue(tun.incoming.isEmpty())
        candidate.vpn.change(false)
        await { Link.appVpnReady == false }
        tun.send(packet(10170))
        candidate.roundTrip(false)
        assertTrue(candidate.vpn.requests.isEmpty())
        assertEquals(policy, store.read())
    }

    @Test fun awareToClassic() = switch(Transport.AWARE, Transport.CLASSIC)
    @Test fun awareToCoded() = switch(Transport.AWARE, Transport.CODED)
    @Test fun classicToAware() = switch(Transport.CLASSIC, Transport.AWARE)
    @Test fun classicToCoded() = switch(Transport.CLASSIC, Transport.CODED)
    @Test fun codedToAware() = switch(Transport.CODED, Transport.AWARE)
    @Test fun codedToClassic() = switch(Transport.CODED, Transport.CLASSIC)

    private fun assertRevoked() {
        main.idleFor(Duration.ofMinutes(2))
        assertEquals(Fault.VPN_REVOKED, history.first().fault)
        assertEquals(R.string.vpn_revoked, Link.message)
        assertNull(Link.provider)
        assertNull(Link.appVpnReady)
        assertNull(Link.receiverRoutes)
        assertNull(Link.retryReceiverRoutes)
        assertNull(current)
        assertNull(move)
        assertTrue(tun.closed)
        assertEquals(policy, store.read())
    }

    private fun revokeFixed(method: Transport) {
        // No standby token or switch offers on fixed Bluetooth links.
        start(method)
        val peer = Endpoint(method, first = true)
        peer.activate()
        peer.roundTrip(true)
        peer.roundTrip(false)
        service.onRevoke()
        assertRevoked()
        assertEquals(method, history.first().transport)
    }

    @Test fun fixedClassicVpnRevocationEndsRoutedSession() = revokeFixed(Transport.CLASSIC)
    @Test fun fixedCodedVpnRevocationEndsRoutedSession() = revokeFixed(Transport.CODED)

    private fun beginRecovery(from: Transport, to: Transport): Endpoint {
        start(from, to, automatic = true)
        val old = Endpoint(from, first = true)
        old.activate()
        old.roundTrip(true)
        old.host.close()
        await { Link.message == R.string.direct_recovery }
        // No Classic device remains in range. Avoid Robolectric's unconditional
        // immediate RFCOMM connect during the original-method retry interval.
        if (from == Transport.CLASSIC) setField(service, "classicProvider", null)
        tun.send(packet(10170, marker = 99))
        tun.send(packet(10171, marker = 99))
        main.idleFor(Duration.ofSeconds(8))
        await { Link.inspect?.invoke()?.switchTarget == to }
        return Endpoint(to)
    }

    @Test fun vpnRevocationCancelsPendingAutomaticHandover() {
        val next = beginRecovery(Transport.CODED, Transport.CLASSIC)
        val socket = next.prepare()
        assertNotNull(move)
        assertTrue(history.any { it.event == LogEvent.AUTO_SWITCH && it.transport == Transport.CLASSIC })
        service.onRevoke()
        main.idle()
        // The candidate's late relay ID must not revive B's revoked session.
        runCatching { DataOutputStream(socket.getOutputStream()).writeInt(42) }
        assertRevoked()
        assertFalse(next.active.get())
        assertFalse(history.any { it.event == LogEvent.SWITCHED })
    }

    private fun recover(from: Transport, to: Transport) {
        val next = beginRecovery(from, to)
        next.activate()
        next.roundTrip(true)
        next.roundTrip(false)
        assertTrue(history.any { it.event == LogEvent.AUTO_SWITCH && it.transport == to })
        assertEquals(policy, store.read())
    }

    @Test fun automaticAwareToClassic() = recover(Transport.AWARE, Transport.CLASSIC)
    @Test fun automaticAwareToCoded() = recover(Transport.AWARE, Transport.CODED)
    @Test fun automaticClassicToAware() = recover(Transport.CLASSIC, Transport.AWARE)
    @Test fun automaticClassicToCoded() = recover(Transport.CLASSIC, Transport.CODED)
    @Test fun automaticCodedToAware() = recover(Transport.CODED, Transport.AWARE)
    @Test fun automaticCodedToClassic() = recover(Transport.CODED, Transport.CLASSIC)

    @Test fun liveToggleReusesTheAuthenticatedSessionAndOnlyAnExplicitOffSendsSelectedTrafficDirect() {
        start(Transport.CLASSIC, Transport.CODED)
        val old = Endpoint(Transport.CLASSIC, first = true)
        old.activate()
        old.roundTrip(true)
        val stale = checkNotNull(Link.receiverRoutes)
        assertTrue(store.save(policy.copy(enabled = false)))
        await { old.refreshed.get() && move != null }
        val direct = Endpoint(Transport.CLASSIC)
        direct.activate(routed = false)
        direct.roundTrip(false, uid = 10170)
        assertFalse(stale(policy))
        assertTrue(store.save(policy))
        await { direct.refreshed.get() && move != null }
        val restored = Endpoint(Transport.CLASSIC)
        restored.activate()
        restored.roundTrip(true)
        restored.roundTrip(false)
        assertEquals(policy, store.read())
    }

    private fun refreshWithoutOriginalRadio(enable: Boolean) {
        val before = policy.copy(enabled = !enable)
        val after = policy.copy(enabled = enable)
        assertTrue(store.save(before))
        start(Transport.CODED, Transport.CLASSIC, automatic = true)
        val old = Endpoint(Transport.CODED, first = true)
        old.activate(routed = before.enabled)
        old.roundTrip(before.enabled, uid = 10170)
        assertTrue(store.save(after))
        // The refresh already detached the original sender. Leave the LE
        // rediscovery silent so no second active-link loss can trigger failover.
        await { old.refreshed.get() && move != null && current == null }
        tun.send(packet(10170, marker = 99))
        assertFalse(tun.closed)
        main.idleFor(Duration.ofSeconds(8))
        await { Link.inspect?.invoke()?.switchTarget == Transport.CLASSIC }
        val next = Endpoint(Transport.CLASSIC)
        next.activate(routed = after.enabled)
        next.roundTrip(after.enabled, uid = 10170)
        next.roundTrip(false)
        assertTrue(history.any { it.event == LogEvent.AUTO_SWITCH && it.transport == Transport.CLASSIC })
        assertEquals(after, store.readForDisplay())
    }

    @Test fun enablingVpnCanRecoverOnClassicWhenCodedDisappearsDuringRefresh() =
        refreshWithoutOriginalRadio(enable = true)

    @Test fun disablingVpnCanRecoverOnClassicWhenCodedDisappearsDuringRefresh() =
        refreshWithoutOriginalRadio(enable = false)

    @Test fun expiredStandbyRetryRequiresTheOriginalPairingCodeAndPinnedSharingWindow() {
        start(Transport.CODED, Transport.CLASSIC, automatic = true)
        val old = Endpoint(Transport.CODED, first = true)
        old.activate()
        old.roundTrip(true)
        old.host.close()
        await { Link.message == R.string.direct_recovery }
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        main.idleFor(Duration.ofSeconds(90))
        assertEquals(R.string.receiver_route_timeout, Link.message)
        assertTrue(Link.canEditReceiverRoutes)
        assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
        assertFalse(tun.closed)
        tun.send(packet(10170, marker = 99))
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        main.idleFor(Duration.ofSeconds(5))
        assertNull(current)
        assertNull(move)
        // A has discarded the standby credential. A fresh authentication
        // with the initial code still cannot authorize a different window.
        checkNotNull(Link.retryReceiverRoutes)()
        val other = Endpoint(Transport.CODED, first = true, session = StandbySession(routes = true), window = 18)
        await { Link.message == R.string.receiver_route_window_changed }
        other.relay.soTimeout = 100
        assertThrows(SocketTimeoutException::class.java) { other.relay.accept().close() }
        assertFalse(tun.closed)
        assertFalse(other.active.get())
        checkNotNull(Link.retryReceiverRoutes)()
        val replacement = Endpoint(Transport.CODED, first = true, session = StandbySession(routes = true))
        replacement.activate()
        replacement.roundTrip(true)
        replacement.roundTrip(false)
        assertEquals(policy, store.read())
    }

    @Test fun legacyStandbyCannotClaimTheRoutedTunEvenWithTheCorrectRadioCredential() {
        start(Transport.CODED, Transport.AWARE)
        val old = Endpoint(Transport.CODED, first = true)
        old.activate()
        val original = current
        checkNotNull(Link.switchTransport)(Transport.AWARE)
        val rejected = Endpoint(Transport.AWARE, session = StandbySession())
        await { move == null }
        rejected.relay.soTimeout = 100
        assertThrows(SocketTimeoutException::class.java) { rejected.relay.accept().close() }
        Link.cancelSwitch?.invoke()
        assertSame(original, current)
        assertTrue(Link.canEditReceiverRoutes)
        old.roundTrip(true)
        old.roundTrip(false)
        assertEquals(policy, store.read())
    }

    @Test fun rejectedCandidateCannotTakeOverOrFallBackToOrdinaryTraffic() {
        start(Transport.CLASSIC, Transport.CODED)
        val old = Endpoint(Transport.CLASSIC, first = true)
        old.activate()
        val original = current
        checkNotNull(Link.switchTransport)(Transport.CODED)
        val rejected = Endpoint(Transport.CODED, deny = true)
        await { move == null }
        rejected.relay.soTimeout = 100
        assertThrows(SocketTimeoutException::class.java) { rejected.relay.accept().close() }
        assertFalse(rejected.active.get())
        Link.cancelSwitch?.invoke()
        assertSame(original, current)
        assertTrue(Link.canEditReceiverRoutes)
        old.roundTrip(true)
        old.roundTrip(false)
        assertEquals(policy, store.read())
    }

    @Test fun cancelledCandidateReleasesOnlyItsOwnSocket() {
        start(Transport.CLASSIC, Transport.CODED)
        val old = Endpoint(Transport.CLASSIC, first = true)
        old.activate()
        val original = current
        checkNotNull(Link.switchTransport)(Transport.CODED)
        val pending = Endpoint(Transport.CODED)
        val socket = pending.prepare()
        checkNotNull(Link.cancelSwitch)()
        runCatching { DataOutputStream(socket.getOutputStream()).writeInt(42) }
        main.idleFor(Duration.ofSeconds(1))
        assertSame(original, current)
        assertFalse(pending.active.get())
        assertTrue(Link.canEditReceiverRoutes)
        assertEquals(Transport.CLASSIC, Link.transport)
        old.roundTrip(true)
        old.roundTrip(false)
    }

    // Reverse roles. Use the actual AUTO service with a real session-scoped
    // registry, no approved external VPN and a synthetic authenticated B.
    @Test fun autoProviderRetiresCodedAtClassicReadyAndKeepsVpnBlockedWithoutConsentToANetwork() =
        autoProviderHandover(managed = false)

    @Test fun autoProviderTimerSetOnCodedExpiresOnClassicWithVpnStillBlocked() =
        autoProviderHandover(managed = true)

    @Test fun automaticRelayStartsOnceAcrossCodedToClassicAndDoesNotApproveVpn() =
        autoProviderHandover(managed = true, launch = true)

    private fun autoProviderHandover(managed: Boolean, launch: Boolean = false) {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
        shadowOf(app).grantPermissions(BLUETOOTH_ADVERTISE)
        val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(cm).setNetworkCapabilities(checkNotNull(cm.activeNetwork), caps)
        store.setProviderAllowed(true)
        codes.save(true, code)
        intent.putExtra("host", true).putExtra("transport", "AUTO").putExtra("appRouteVpnHandle", 0L)
        fun listener(port: Int) = ServerSocket().also {
            resources.add(it)
            it.reuseAddress = true
            it.bind(InetSocketAddress("127.0.0.1", port))
        }
        if (managed) {
            codes.savePin("00123456")
            intent.putExtra(ShareTimer.MINUTES, 0)
        }
        if (launch) {
            installTermux(app)
            RelaySettings(app).autoStart = true
            intent.putExtra(TermuxRelay.AUTO, true)
            service.onStartCommand(intent, 0, 1)
            var command: Intent? = null
            await {
                command = shadowOf(app).nextStartedService
                command != null
            }
            assertRelayCommand(checkNotNull(command), managedVpn = true)
        }
        val server = listener(31416)
        val timerServer = if (managed) listener(ShareTimer.PORT) else null
        if (!launch) service.onStartCommand(intent, 0, 1)
        val control = timerServer?.connectedSocket()?.apply {
            assertEquals(R.string.timer_starting, Link.message)
            assertNull(getField<AutoProvider?>(service, "link"))
            confirmManagedRelay()
            // Stop exactly after the relay's onReady callback. Robolectric's
            // L2CAP listener has no valid PSM. Draining the whole queue can
            // retire Coded before peer() substitutes the test channel below.
            await(oneTaskAtATime = true) { Link.changeTimer != null }
            assertNull(Link.deadlineMs)
        }
        val consent = checkNotNull(Link.vpnReapproval)
        val window = getField<Long>(service, "window")
        fun peer(method: Transport, session: StandbySession? = null): PeerStream {
            val provider = getField<AutoProvider>(service, if (session == null) "link" else "standbyProvider")
            val candidate = getField<Map<Transport, Any>>(provider, "candidates").getValue(method)
            val radio = getField<Any>(candidate, "link")
            val connector = getField<BluetoothConnector>(radio, "connector")
            val socket = if (method == Transport.CLASSIC) {
                fun pending() = synchronized(connector) { getField<BluetoothServerSocket?>(connector, "pending") }
                await { pending() != null }
                shadowOf(checkNotNull(pending())).deviceConnected(device)
            } else {
                connector.close()
                val channel = device.createInsecureL2capChannel(0x81)
                channel.connect()
                getField<(BluetoothSocket) -> Unit>(radio, "ready")(channel)
                channel
            }
            radios.add(socket)
            val raw = shadowOf(socket)
            await { raw.outputStreamSink.available() > 0 }
            val stream = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
                false, method, session?.secret(method) ?: code, classicRoutes = true)
            assertTrue(stream.classicRoutes)
            return stream
        }
        fun PeerStream.prepare(id: Int): Pair<StandbySession, Socket> {
            fun frame() = await { shadowOf(socket as BluetoothSocket).outputStreamSink.available() > 0 }
            frame()
            assertEquals(0x57473033, input.readInt())
            assertEquals(window, input.readLong())
            assertEquals(6, input.readUnsignedByte())
            val session = StandbySession(ByteArray(StandbySession.SIZE).also(input::readFully))
            assertTrue(session.supportsRoutes)
            RouteHandshake.request(input, output, setOf(APP_DIRECT_KEY, APP_VPN_KEY))
            val relay = server.connectedSocket()
            DataOutputStream(relay.getOutputStream()).writeInt(id)
            frame()
            assertEquals(id, input.readInt())
            assertEquals(0x0e, input.readUnsignedByte())
            return session to relay
        }
        fun PeerStream.commit(method: Transport) {
            output.writeByte(2)
            output.flush()
            await { Link.message == R.string.active && Link.transport == method }
            repeat(2) { id ->
                assertEquals(RouteFrameCodec.STATE, input.readUnsignedByte())
                assertEquals(id, input.readUnsignedShort())
                assertEquals(1, input.readInt())
                assertEquals(id == 0, input.readBoolean())
            }
            assertSame(consent, Link.vpnReapproval)
            assertTrue(checkNotNull(current).hasRoutes)
        }
        val original = peer(Transport.CODED)
        val (session, oldRelay) = original.prepare(41)
        original.commit(Transport.CODED)
        val old = current
        val change = Link.changeTimer
        val deadline = control?.let {
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            val expected = SystemClock.elapsedRealtime() + 60_000L
            checkNotNull(change)(1)
            assertTrue(Link.timerPending)
            assertEquals(expected, DataInputStream(it.getInputStream()).readLong())
            assertNull(Link.deadlineMs)
            DataOutputStream(it.getOutputStream()).writeLong(expected)
            await { !Link.timerPending }
            assertSame(old, current)
            assertEquals(expected, Link.deadlineMs)
            expected
        }
        val candidate = peer(Transport.CLASSIC, session)
        val (offered, newRelay) = candidate.prepare(42)
        assertTrue(offered.matches(session))
        assertSame(old, current)
        assertEquals(Transport.CODED, Link.transport)
        val directPacket = packet(10171)
        val blockedPacket = packet(10170, marker = 2)
        fun PeerStream.exchange(relay: Socket) {
            // A stale blocked VPN upload must not be rerouted to Direct.
            // The following Direct marker also proves the reader made progress.
            for ((id, data) in listOf(1 to blockedPacket, 0 to directPacket)) {
                output.writeByte(RouteFrameCodec.DATA)
                output.writeShort(id)
                output.writeInt(1)
                output.write(data)
            }
            output.flush()
            assertArrayEquals(directPacket, ByteArray(directPacket.size).also(DataInputStream(relay.getInputStream())::readFully))
        }
        original.exchange(oldRelay)
        candidate.commit(Transport.CLASSIC)
        assertNotSame(old, current)
        assertEquals(-1, oldRelay.getInputStream().read())
        candidate.exchange(newRelay)
        assertEquals(window, getField<Long>(service, "window"))
        assertEquals(deadline, Link.deadlineMs)
        if (control != null) {
            val alarms = shadowOf(checkNotNull(app.getSystemService(AlarmManager::class.java)))
            @Suppress("DEPRECATION")
            val expiry = shadowOf(alarms.scheduledAlarms.single().operation).savedIntent
            ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
            service.onStartCommand(expiry, 0, 2)
            assertNull(Link.vpnReapproval)
            assertNull(Link.changeTimer)
            main.idleFor(Duration.ofMillis(300))
            assertEquals(-1, control.getInputStream().read())
            assertEquals(-1, newRelay.getInputStream().read())
            checkNotNull(change)(1)
            main.idleFor(Duration.ofMinutes(1))
            assertEquals(R.string.timer_expired, Link.message)
            assertNull(Link.deadlineMs)
            assertNull(current)
            assertNull(getField<AutoProvider?>(service, "standbyProvider"))
            assertTrue(alarms.scheduledAlarms.isEmpty())
            if (launch) assertNull(shadowOf(app).nextStartedService)
        }
    }
}
