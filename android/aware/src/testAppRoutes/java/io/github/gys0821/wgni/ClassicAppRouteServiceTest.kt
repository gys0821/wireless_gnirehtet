package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import java.io.Closeable
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.time.Duration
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
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.util.ReflectionHelpers.getField
import org.robolectric.util.ReflectionHelpers.setField

// Exercise the production service, WGB2, route negotiation and TUN pump.
// Android radio sockets, TUN file descriptor and owner lookups are substituted.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = RoutingApplication::class,
    shadows = [BluetoothServiceTest.Routes::class, ReceiverControlIntegrationTest.Owners::class])
class ClassicAppRouteServiceTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val adapter = checkNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val device = adapter.getRemoteDevice("22:33:44:55:66:77")
    private val code = PairCode.generate()
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val codes = FixedCodes(app) { key }
    private val store = AppRouteStore(app)
    private val intent = Intent(app, LinkService::class.java).putExtra("transport", "CLASSIC")
    private val controller = Robolectric.buildService(LinkService::class.java, intent)
    private val service get() = controller.get()
    private val tun = TestTun()
    private lateinit var tunnel: TunnelSession

    @Before fun setup() {
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
        }
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        ShadowVpnService.setPrepareResult(null)
        codes.save(true, code)
        codes.save(false, code)
        controller.create()
        setField(service, "codes", codes)
    }

    @After fun reset() {
        controller.destroy()
        main.idle()
        Link.listener = null
        Link.transport = Transport.AWARE
        Link.show(R.string.idle)
        if (::tunnel.isInitialized) assertTrue(tun.closed)
    }

    private fun await(condition: () -> Boolean) {
        repeat(300) {
            main.idle()
            if (condition()) return
            Thread.sleep(10)
        }
        error("Timeout at ${app.getString(Link.message)} (${Link.diagnostic})")
    }

    private fun selection(name: String, uid: Int): AppRouteSelection {
        installRouteApp(name, uid)
        val rule = AppRouteResolver(app).choices().single { it.packageName == name }.rule()
        return AppRouteSelection(true, listOf(rule))
    }

    private fun startReceiver() {
        ClassicMemory(app, codes).save(code, device)
        service.onStartCommand(intent, 0, 1)
        tunnel = getField(service, "tunnel")
        tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
    }

    private fun authenticate(socket: BluetoothSocket, host: Boolean, supported: Boolean): PeerStream {
        val raw = shadowOf(socket)
        return BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
            host, Transport.CLASSIC, code, classicRoutes = supported)
    }

    private fun receiverSocket(supported: Boolean = true): PeerStream {
        await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
        val task = getField<Transfer>(service, "transfer")
        val socket = synchronized(task) {
            getField<List<Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
        }
        return authenticate(socket, true, supported)
    }

    private fun PeerStream.awaitFrame() {
        await { shadowOf(socket as BluetoothSocket).outputStreamSink.available() > 0 }
    }

    private fun open(routed: Boolean, supported: Boolean = true, deny: Boolean = false): PeerStream {
        val peer = receiverSocket(supported)
        with(peer) {
            output.writeInt(0x57473031)
            output.writeLong(17L)
            output.flush()
            awaitFrame()
            if (routed) {
                assertEquals(RouteHandshake.REQUEST, input.readUnsignedByte())
                if (deny) {
                    assertThrows(RouteHandshake.Rejected::class.java) {
                        RouteHandshake.accept(input, output) { null }
                    }
                    await { Link.message == R.string.receiver_route_denied }
                    return peer
                }
                val grants = RouteHandshake.accept(input, output) { keys ->
                    assertEquals(setOf(APP_DIRECT_KEY, APP_VPN_KEY), keys)
                    listOf(RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3))
                }
                output.writeInt(42)
                val codec = RouteFrameCodec(RouteTable(grants))
                codec.writeState(output, RouteRef(0, 1), true)
                codec.writeState(output, RouteRef(1, 2), true)
            } else {
                assertEquals(1, input.readUnsignedByte())
                output.writeInt(42)
            }
            output.flush()
        }
        await { Link.message == R.string.active && (!routed || Link.appVpnReady == true) }
        assertEquals(supported, Link.canEditReceiverRoutes)
        assertEquals(17L, getField<Long>(service, "window"))
        assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
        assertFalse(tun.closed)
        return peer
    }

    private fun packet(uid: Int, host: Int = 42) = ByteBuffer.allocate(29).apply {
        put(0, 0x45)
        putShort(2, 29)
        put(8, 64)
        put(9, 17)
        putInt(12, 0x0a000002)
        putInt(16, 0xc0000200.toInt() + host)
        putShort(20, (uid + 20000).toShort())
        putShort(22, 443)
        putShort(24, 9)
        put(28, 0x0d)
    }.array()

    private fun PeerStream.checkPacket(uid: Int, route: Int? = null, host: Int = 42) {
        val data = packet(uid, host)
        tun.send(data)
        awaitFrame()
        if (route != null) {
            assertEquals(RouteFrameCodec.DATA, input.readUnsignedByte())
            assertEquals(route, input.readUnsignedShort())
            assertEquals(route + 1, input.readInt())
        }
        assertArrayEquals(data, ByteArray(data.size).also { input.readFully(it) })
    }

    private fun PeerStream.change(next: AppRouteSelection) {
        assertTrue(store.save(next))
        await { Link.message == R.string.receiver_route_changing }
        tun.send(packet(10172))
        awaitFrame()
        assertEquals(0x0d, input.readUnsignedByte())
        assertEquals(next, store.read())
        assertFalse(tun.closed)
        main.idleFor(Duration.ofMillis(400))
    }

    @Test fun fixedClassicEnablesEditsBlocksAndDisablesOnSameTunWithoutAware() {
        val player = selection("net.test.player", 10170)
        val mail = selection("net.test.mail", 10171)
        startReceiver()
        val ordinary = open(false)
        val stale = checkNotNull(Link.receiverRoutes)
        ordinary.checkPacket(10170)
        ordinary.change(player)
        val routed = open(true)
        assertFalse(stale(mail))
        routed.checkPacket(10170, 1)
        routed.checkPacket(10171, 0)
        val task = getField<Transfer>(service, "transfer")
        assertTrue(store.save(mail))
        await { store.read() == mail }
        assertSame(task, getField<Transfer>(service, "transfer"))
        // An old UDP tuple cannot move to the opposite route.
        tun.send(packet(10170))
        tun.send(packet(10171))
        routed.checkPacket(10170, 0, 43)
        routed.checkPacket(10171, 1, 43)
        val codec = RouteFrameCodec(RouteTable(listOf(RouteGrant(APP_DIRECT_KEY, 0, 3),
            RouteGrant(APP_VPN_KEY, 1, 3))))
        codec.writeState(routed.output, RouteRef(1, 3), false)
        routed.output.flush()
        await { Link.appVpnReady == false }
        tun.send(packet(10171, 44))
        routed.checkPacket(10170, 0, 44)
        routed.change(mail.copy(enabled = false))
        open(false).checkPacket(10171)
        assertEquals(mail.rules, store.read().rules)
    }

    @Test fun olderClassicPeerDoesNotExposeAnUnusableEditor() {
        val player = selection("net.test.player", 10170)
        startReceiver()
        val peer = open(false, supported = false)
        assertFalse(store.save(player))
        assertFalse(store.read().enabled)
        peer.checkPacket(10170)
    }

    @Test fun deniedLiveSwitchKeepsTunAndRetriesOnlyWithNewGrants() {
        val player = selection("net.test.player", 10170)
        startReceiver()
        open(false).change(player)
        open(true, deny = true)
        assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
        val retry = checkNotNull(Link.retryReceiverRoutes)
        tun.send(packet(10170, 43))
        main.idleFor(Duration.ofSeconds(30))
        assertNull(getField<Transfer?>(service, "transfer"))
        assertFalse(tun.closed)
        retry()
        open(true).checkPacket(10170, 1)
        assertNull(Link.retryReceiverRoutes)
    }

    @Test fun savedPolicySurvivesRadioLossWithoutDowngradingOnAnOldPeer() {
        val player = selection("net.test.player", 10170)
        assertTrue(store.save(player))
        startReceiver()
        val first = open(true)
        first.checkPacket(10170, 1)
        shadowOf(first.socket as BluetoothSocket).inputStreamFeeder.close()
        await { Link.message == R.string.recovering }
        main.idleFor(Duration.ofSeconds(2))
        // A legacy authenticated peer supplies no route capability. B must
        // withhold its ordinary ACK and park the same TUN rather than release it.
        receiverSocket(supported = false)
        await { Link.message == R.string.receiver_route_denied }
        assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
        assertFalse(tun.closed)
        tun.send(packet(10170, 43))
        assertEquals(player, store.read())
        assertTrue(store.save(player.copy(enabled = false)))
        open(false, supported = false).checkPacket(10170)
    }

    @Test fun differentWindowCannotTakeOverThePinnedRoutedTun() {
        val player = selection("net.test.player", 10170)
        startReceiver()
        open(false).change(player)
        val wrong = receiverSocket()
        wrong.output.writeInt(0x57473031)
        wrong.output.writeLong(100)
        wrong.output.flush()
        await { Link.message == R.string.receiver_route_window_changed }
        assertEquals(17L, getField<Long>(service, "window"))
        assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
        assertFalse(tun.closed)
        checkNotNull(Link.retryReceiverRoutes).invoke()
        open(true).checkPacket(10170, 1)
    }

    @Test fun providerListensAgainWithSameWindowAndConsentButNoImplicitVpn() {
        val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(cm).setNetworkCapabilities(checkNotNull(cm.activeNetwork), caps)
        store.setProviderAllowed(true)
        intent.putExtra("host", true).putExtra("appRouteVpnHandle", 0L)
        ServerSocket().use { relay ->
            relay.reuseAddress = true
            relay.bind(InetSocketAddress("127.0.0.1", 31416))
            relay.soTimeout = 3000
            service.onStartCommand(intent, 0, 1)
            val window = getField<Long>(service, "window")
            val consent = checkNotNull(Link.vpnReapproval)
            repeat(3) { step ->
                val radio = getField<ClassicLink>(service, "link")
                val connector = getField<BluetoothConnector>(radio, "connector")
                fun server() = synchronized(connector) { getField<BluetoothServerSocket?>(connector, "pending") }
                await { server() != null }
                val socket = shadowOf(checkNotNull(server())).deviceConnected(device)
                await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
                val peer = authenticate(socket, false, true)
                assertTrue(peer.classicRoutes)
                peer.awaitFrame()
                assertEquals(0x57473031, peer.input.readInt())
                assertEquals(window, peer.input.readLong())
                if (step == 1) RouteHandshake.request(peer.input, peer.output, setOf(APP_DIRECT_KEY, APP_VPN_KEY))
                else peer.output.writeByte(1)
                peer.output.flush()
                relay.accept().use { client ->
                    DataOutputStream(client.getOutputStream()).writeInt(41 + step)
                    peer.awaitFrame()
                    assertEquals(41 + step, peer.input.readInt())
                    if (step == 1) repeat(2) { route ->
                        assertEquals(RouteFrameCodec.STATE, peer.input.readUnsignedByte())
                        assertEquals(route, peer.input.readUnsignedShort())
                        assertEquals(1, peer.input.readInt())
                        assertEquals(route == 0, peer.input.readBoolean())
                    }
                    await { Link.message == R.string.active }
                    assertSame(consent, Link.vpnReapproval)
                    if (step < 2) {
                        peer.output.writeByte(0x0d)
                        peer.output.flush()
                        await { radio !== getField<ClassicLink?>(service, "link") }
                    }
                }
            }
        }
    }
}
