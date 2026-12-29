package io.github.gys0821.wgni

import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Looper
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
import javax.crypto.KeyGenerator
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.shadows.ShadowWifiAwareManager
import org.robolectric.util.ReflectionHelpers

// Real B service, transfer, TUN pump and policy resolver. The loopback peer
// speaks WG01 and verifies the precise boundary between old and new policies.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = RoutingApplication::class,
    shadows = [AwareTest.Routes::class, ReceiverControlIntegrationTest.Owners::class])
class ReceiverControlIntegrationTest {
    @Implements(ConnectivityManager::class)
    class Owners : ShadowConnectivityManager() {
        @Implementation fun getConnectionOwnerUid(
            protocol: Int, local: InetSocketAddress, remote: InetSocketAddress
        ): Int = when {
            local.port == 30173 -> throw IllegalStateException("injected UID lookup service error")
            (protocol == 17 || protocol == 6) && remote.port == 443 -> local.port - 20000
            else -> -1
        }
    }

    private val app = RuntimeEnvironment.getApplication()
    private val main get() = shadowOf(Looper.getMainLooper())
    private val store = AppRouteStore(app)
    private val local = InetAddress.getByName("::1") as Inet6Address
    private val network = ShadowNetwork.newInstance(41)
    private val tun = TestTun()
    private lateinit var peerOutput: DataOutputStream
    private val sessions = mutableListOf<AutoCloseable>()
    private lateinit var service: LinkService
    private lateinit var tunnel: TunnelSession
    private val path get() = ReflectionHelpers.getField<AwareLink>(service, "link")

    private fun prepareRadio() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        val manager = checkNotNull(app.getSystemService(WifiAwareManager::class.java))
        shadowOf(manager).apply {
            setAvailable(true)
            setSessionDetached(true)
            setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1)
                .also { sessions.add(it) })
            setDiscoverySessionToSubscribe(ShadowWifiAwareManager.newSubscribeDiscoverySession(manager, 1, 2)
                .also { sessions.add(it) })
        }
        ShadowVpnService.setPrepareResult(null)
    }

    private fun deliverPath() {
        main.idle()
        ReflectionHelpers.setField(path, "delivered", true)
        ReflectionHelpers.setField(path, "enhanced", true)
        ReflectionHelpers.getField<() -> Unit>(path, "progress")()
        ReflectionHelpers.getField<(Network, Inet6Address, Inet6Address) -> Unit>(path, "ready")(network, local, local)
    }

    private fun selection(name: String, uid: Int): AppRouteSelection {
        installRouteApp(name, uid)
        val rule = AppRouteResolver(app).choices().single { it.packageName == name }.rule()
        return AppRouteSelection(true, listOf(rule))
    }

    @After fun reset() {
        sessions.asReversed().forEach { runCatching { it.close() } }
        Link.listener = null
        Link.show(R.string.idle)
    }

    private fun withReceiver(block: ServerSocket.() -> Unit) = ServerSocket().use { server ->
        server.reuseAddress = true
        server.bind(InetSocketAddress(local, DATA_PORT))
        server.soTimeout = 10
        prepareRadio()
        val key = KeyGenerator.getInstance("AES").generateKey()
        val codes = FixedCodes(app) { key }
        codes.save(false, PairCode.generate())
        val intent = Intent(app, LinkService::class.java).putExtra("host", false)
        val controller = Robolectric.buildService(LinkService::class.java, intent).create()
        try {
            service = controller.get()
            ReflectionHelpers.setField(service, "codes", codes)
            controller.startCommand(0, 1)
            tunnel = ReflectionHelpers.getField(service, "tunnel")
            tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
            deliverPath()
            server.block()
        } finally {
            controller.destroy()
        }
        assertTrue(tun.closed)
        assertNull(Link.receiverRoutes)
        assertNull(Link.retryReceiverRoutes)
    }

    private fun await(condition: () -> Boolean) {
        repeat(300) {
            main.idleFor(Duration.ofMillis(10))
            if (condition()) return
            Thread.sleep(10)
        }
        error("Timed out at ${app.getString(Link.message)} (${Link.diagnostic})")
    }

    private fun ServerSocket.open(routed: Boolean, deny: Boolean = false): DataInputStream {
        var peer: Socket? = null
        // Advance the service's delayed dial and pump callbacks from the old writer.
        main.idleFor(Duration.ofMillis(400))
        await {
            try {
                peer = accept()
                true
            } catch (_: SocketTimeoutException) { false }
        }
        val socket = checkNotNull(peer).also { sessions.add(it) }
        socket.soTimeout = 3000
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        peerOutput = output
        output.writeInt(0x57473031) // WG01
        output.writeLong(123L)
        if (routed) {
            assertEquals(RouteHandshake.REQUEST, input.readUnsignedByte())
            if (deny) {
                assertThrows(RouteHandshake.Rejected::class.java) {
                    RouteHandshake.accept(input, output) { null }
                }
                await { Link.message == R.string.receiver_route_denied }
                return input
            }
            val grants = RouteHandshake.accept(input, output) { keys ->
                assertEquals(setOf(APP_DIRECT_KEY, APP_VPN_KEY), keys)
                listOf(RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3))
            }
            output.writeInt(41) // Termux relay client ID
            val codec = RouteFrameCodec(RouteTable(grants))
            codec.writeState(output, RouteRef(0, 1), true)
            codec.writeState(output, RouteRef(1, 2), true)
        } else {
            assertEquals(1, input.readUnsignedByte()) // WINDOW_ACK
            output.writeInt(41)
        }
        await { Link.message == R.string.active && Link.canEditReceiverRoutes && (!routed || Link.appVpnReady == true) }
        assertFalse(Link.canEditAppRoutes)
        assertEquals(123L, ReflectionHelpers.getField<Long>(service, "window"))
        assertSame(tunnel, ReflectionHelpers.getField<TunnelSession>(service, "tunnel"))
        assertFalse(tun.closed)
        return input
    }

    private fun datagram(uid: Int, host: Int = 42) = ByteBuffer.allocate(29).apply {
        put(0, 0x45)
        putShort(2, 29)
        put(8, 64)
        put(9, 17)
        putInt(12, 0x0a000002)
        putInt(16, 0xc0000200.toInt() + host)
        putShort(20, (uid + 20000).toShort())
        putShort(22, 443)
        putShort(24, 9)
        put(28, 0x0d) // Control values inside packets are opaque.
    }.array()

    // With the feature off the ordinary stream must carry unprefixed IPv4.
    private fun DataInputStream.checkPacket(uid: Int, route: Int? = null, host: Int = 42) {
        val packet = datagram(uid, host)
        tun.send(packet)
        if (route != null) {
            assertEquals(RouteFrameCodec.DATA, readUnsignedByte())
            assertEquals(route, readUnsignedShort())
            assertEquals(route + 1, readInt())
        }
        assertArrayEquals(packet, ByteArray(packet.size).also { readFully(it) })
    }

    private fun DataInputStream.change(next: AppRouteSelection) {
        assertTrue(store.save(next))
        await { !Link.receiverChecking }
        // This packet must not leave on either side of the stream boundary.
        tun.send(datagram(10172))
        assertEquals(0x0d, readUnsignedByte())
        assertEquals(-1, read())
        assertEquals(next, store.read())
        assertFalse(tun.closed)
    }

    @Test fun receiverEnablesEditsAndDisablesOnTheSameAwarePath() {
        val player = selection("net.test.player", 10170)
        val mail = selection("net.test.mail", 10171)
        withReceiver {
            val initial = open(false)
            val original = path
            val since = Link.activeSince
            Link.updateFrequencies(listOf(5975, 5745))
            assertTrue(store.save(player.copy(enabled = false)))
            assertEquals(player.copy(enabled = false), store.read())
            val stale = checkNotNull(Link.receiverRoutes)
            initial.checkPacket(10170)
            initial.change(player)
            val first = open(true)
            assertEquals(listOf(5975, 5745), Link.frequencies)
            assertEquals(since, Link.activeSince)
            assertSame(original, path)
            assertFalse(stale(mail))
            assertEquals(player, store.read())
            val altered = player.rules.single().copy(signers = setOf("0".repeat(64)))
            assertTrue(store.save(AppRouteSelection(true, listOf(altered))))
            await { !Link.receiverChecking }
            assertEquals(player, store.read())
            first.checkPacket(10170, 1)
            first.checkPacket(10171, 0)
            assertTrue(store.save(mail))
            await { store.read() == mail }
            assertSame(original, path)
            // Old UDP tuples are quarantined, only new tuples can move.
            tun.send(datagram(10170))
            tun.send(datagram(10171))
            first.checkPacket(10170, 0, host = 43)
            first.checkPacket(10171, 1, host = 43)
            first.change(mail.copy(enabled = false))
            val ordinary = open(false)
            assertSame(original, path)
            assertEquals(mail.rules, store.read().rules)
            ordinary.checkPacket(10171)
        }
    }

    @Test fun savingTheSameAppsInDifferentOrderKeepsTheTransfer() {
        val player = selection("net.test.player", 10170)
        val mail = selection("net.test.mail", 10171)
        val both = AppRouteSelection(true, player.rules + mail.rules)
        withReceiver {
            open(false).change(both.copy(rules = both.rules.reversed()))
            val first = open(true)
            val editor = checkNotNull(Link.receiverRoutes)
            assertTrue(store.save(both))
            assertSame(editor, Link.receiverRoutes)
            first.checkPacket(10170, 1)
            first.checkPacket(10171, 1)
        }
    }

    @Test fun explicitOffAfterDenialResumesOnlyOrdinaryTrafficAndKeepsTheList() {
        val player = selection("net.test.player", 10170)
        withReceiver {
            open(false).change(player)
            open(true, deny = true)
            val staleRetry = checkNotNull(Link.retryReceiverRoutes)
            val wifi = checkNotNull(app.getSystemService(WifiAwareManager::class.java))
            shadowOf(wifi).setAvailable(false)
            app.sendBroadcast(Intent(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED))
            main.idle()
            prepareRadio()
            app.sendBroadcast(Intent(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED))
            main.idle()
            assertSame(staleRetry, Link.retryReceiverRoutes)
            assertEquals(R.string.receiver_route_denied, Link.message)
            assertTrue(store.save(player.copy(enabled = false)))
            staleRetry()
            deliverPath()
            open(false).checkPacket(10170)
            assertEquals(player.copy(enabled = false), store.read())
            assertNull(Link.retryReceiverRoutes)
        }
    }

    @Test fun providerDenialParksTheExistingTunnelUntilBExplicitlyRetries() {
        val player = selection("net.test.player", 10170)
        withReceiver {
            open(false).change(player)
            open(true, deny = true)
            assertEquals(false, Link.provider)
            assertEquals(false, Link.appVpnReady)
            assertTrue(Link.canEditReceiverRoutes)
            assertEquals(player, store.read())
            assertSame(tunnel, ReflectionHelpers.getField<TunnelSession>(service, "tunnel"))
            assertFalse(tun.closed)
            tun.send(datagram(10171))
            main.idleFor(Duration.ofSeconds(30))
            assertEquals(R.string.receiver_route_denied, Link.message)
            assertThrows(SocketTimeoutException::class.java) { accept().close() }
            prepareRadio()
            checkNotNull(Link.retryReceiverRoutes).invoke()
            await { !Link.receiverChecking }
            deliverPath()
            open(true).checkPacket(10170, 1)
            assertNull(Link.retryReceiverRoutes)
        }
    }

    private fun broadcast(name: String, action: String, replacing: Boolean = false) {
        app.sendBroadcast(Intent(action, android.net.Uri.parse("package:" + name))
            .putExtra(Intent.EXTRA_REPLACING, replacing))
        main.idle()
    }

    private fun assertProtected(message: Int) {
        assertFalse(tun.closed)
        assertSame(tunnel, ReflectionHelpers.getField<TunnelSession>(service, "tunnel"))
        assertEquals(message, Link.message)
        assertTrue(Link.canEditReceiverRoutes)
        assertNotNull(Link.retryReceiverRoutes)
        assertTrue(store.read().enabled)
        assertEquals(false, Link.appVpnReady)
    }

    @Test fun sameSignedUpdateRetiresOldSenderBeforeFreshHandshake() {
        val name = "net.test.player"
        val player = selection(name, 10170)
        withReceiver {
            open(false).change(player)
            val conn = open(true)
            conn.checkPacket(10170, 1)
            broadcast("net.test.unrelated", Intent.ACTION_PACKAGE_REPLACED)
            conn.checkPacket(10171, 0)
            broadcast(name, Intent.ACTION_PACKAGE_REMOVED, replacing = true)
            assertProtected(R.string.receiver_route_policy)
            tun.send(datagram(10170))
            assertEquals(-1, conn.read())
            prepareRadio()
            broadcast(name, Intent.ACTION_PACKAGE_REPLACED)
            await { !Link.receiverChecking && Link.retryReceiverRoutes == null }
            deliverPath()
            open(true).checkPacket(10170, 1)
        }
    }

    @Test fun replacedWithDifferentUidOrUninstalledStaysBlocked() {
        val name = "net.test.player"
        val player = selection(name, 10170)
        withReceiver {
            open(false).change(player)
            open(true).checkPacket(10170, 1)
            installRouteApp(name, 10171)
            broadcast(name, Intent.ACTION_PACKAGE_REPLACED)
            await { !Link.receiverChecking }
            assertProtected(R.string.receiver_route_policy)
            broadcast(name, Intent.ACTION_PACKAGE_REMOVED)
            installRouteApp(name, 10170)
            broadcast(name, Intent.ACTION_PACKAGE_ADDED)
            assertProtected(R.string.receiver_route_policy)
            assertThrows(SocketTimeoutException::class.java) { accept().close() }
        }
    }

    @Test fun oneOwnerExceptionDropsOnePacketAndRepeatedErrorsPauseTheVpn() {
        val player = selection("net.test.player", 10170)
        withReceiver {
            open(false).change(player)
            val conn = open(true)
            tun.send(datagram(10173))
            conn.checkPacket(10171, 0)
            conn.checkPacket(10170, 1)
            assertEquals(1L, ReflectionHelpers.getField<Transfer>(service, "transfer").sample().ownerLookupErrors)
            repeat(3) { tun.send(datagram(10173)) }
            await { Link.retryReceiverRoutes != null }
            assertProtected(R.string.receiver_route_owner)
            prepareRadio()
            checkNotNull(Link.retryReceiverRoutes).invoke()
            await { !Link.receiverChecking }
            deliverPath()
            open(true).checkPacket(10170, 1)
        }
    }

    @Test fun unsupportedPeerReturnsControlAfterThreeAttempts() {
        val player = selection("net.test.player", 10170)
        withReceiver {
            val original = open(false)
            original.checkPacket(10170)
            // A 0.6.2 sees 0x0d as an invalid peer frame. No reply.
            original.change(player)
            main.idleFor(Duration.ofMillis(400))
            val retrySeconds = listOf(1, 2, 0)
            for ((index, delay) in retrySeconds.withIndex()) {
                var peer: Socket? = null
                await {
                    try { peer = accept(); true }
                    catch (_: SocketTimeoutException) { false }
                }
                checkNotNull(peer).use { socket ->
                    socket.soTimeout = 3000
                    val input = DataInputStream(socket.getInputStream())
                    val output = DataOutputStream(socket.getOutputStream())
                    output.writeInt(0x57473031)
                    output.writeLong(123L)
                    assertEquals(RouteHandshake.REQUEST, input.readUnsignedByte())
                    // Drain pending bytes only to force EOF instead of a reset.
                    // Do not emit a grant or structured denial.
                    assertEquals(2, input.readUnsignedByte()) // Bridge-backed VPN, even on retries
                    val count = input.readUnsignedByte()
                    repeat(count) { input.readFully(ByteArray(input.readUnsignedByte())) }
                    socket.shutdownOutput()
                }
                if (delay == 0) {
                    await { Link.retryReceiverRoutes != null }
                    assertProtected(R.string.receiver_route_timeout)
                    break
                }
                await { ReflectionHelpers.getField<Int>(service, "retries") == index + 1 }
                assertEquals(R.string.recovering, Link.message)
                assertFalse(tun.closed)
                prepareRadio()
                main.idleFor(Duration.ofSeconds(delay.toLong()))
                deliverPath()
            }
            main.idleFor(Duration.ofSeconds(60))
            assertProtected(R.string.receiver_route_timeout)
            assertThrows(SocketTimeoutException::class.java) { accept().close() }
            prepareRadio()
            assertTrue(store.save(player.copy(enabled = false)))
            deliverPath()
            open(false).checkPacket(10170)
        }
    }

    private fun tcp(flags: Int, seq: Int, ack: Int = 0, reply: Boolean = false, payload: Boolean = false): ByteArray =
        ByteBuffer.allocate(if (payload) 41 else 40).apply {
            val from = 0x0a000002
            val to = 0xc000022a.toInt()
            put(0, 0x45)
            putShort(2, capacity().toShort())
            put(8, 64)
            put(9, 6)
            putInt(12, if (reply) to else from)
            putInt(16, if (reply) from else to)
            putShort(20, (if (reply) 443 else 30172).toShort())
            putShort(22, (if (reply) 30172 else 443).toShort())
            putInt(24, seq)
            putInt(28, ack)
            put(32, 0x50)
            put(33, flags.toByte())
            putShort(34, 0x4000)
            if (payload) put(40, 0x55)
        }.array()

    private fun DataInputStream.sendDirect(packet: ByteArray) {
        tun.send(packet)
        assertEquals(RouteFrameCodec.DATA, readUnsignedByte())
        assertEquals(0, readUnsignedShort())
        assertEquals(1, readInt())
        assertArrayEquals(packet, ByteArray(packet.size).also { readFully(it) })
    }

    @Test fun changeOfOtherAppsPreservesDirectTcpBinding() {
        val player = selection("net.test.player", 10170)
        val mail = selection("net.test.mail", 10171)
        withReceiver {
            open(false).change(player)
            val conn = open(true)
            val initialPath = path
            // TCP tuple 30172 maps to 10172, which is never selected.
            conn.sendDirect(tcp(2, 100))
            val synAck = tcp(0x12, 200, 101, reply = true)
            peerOutput.writeByte(RouteFrameCodec.DATA)
            peerOutput.writeShort(0)
            peerOutput.writeInt(1)
            peerOutput.write(synAck)
            assertArrayEquals(synAck, tun.incoming.poll(2, java.util.concurrent.TimeUnit.SECONDS))
            conn.sendDirect(tcp(0x10, 101, 201))
            conn.sendDirect(tcp(0x18, 101, 201, payload = true))
            val original = ReflectionHelpers.getField<Transfer>(service, "transfer")
            assertTrue(store.save(mail))
            await { store.read() == mail }
            assertSame(initialPath, path)
            assertSame(original, ReflectionHelpers.getField<Transfer>(service, "transfer"))
            conn.sendDirect(tcp(0x18, 102, 201, payload = true))
            conn.checkPacket(10171, 1)
            assertFalse(tun.closed)
        }
    }
}
