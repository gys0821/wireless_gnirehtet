package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.*
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Handler
import android.os.Looper
import java.io.DataOutputStream
import java.net.*
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowWifiAwareManager
import org.robolectric.util.ReflectionHelpers.getField
import org.robolectric.util.ReflectionHelpers.setField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [DiscoveryShadow::class])
class AutoProviderTest {
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val code = PairCode.generate()
    private val methods = setOf(Transport.AWARE, Transport.CLASSIC)
    private val listening = mutableListOf<Set<Transport>>()
    private val progress = mutableListOf<Transport>()
    private val selected = mutableListOf<Pair<Transport, Boolean>>()
    private val failures = mutableListOf<Pair<Transport, Int>>()
    private val switches = mutableListOf<Transport>()
    private val frequencies = mutableListOf<List<Int>>()
    private var connected = 0
    private val provider = AutoProvider(app, main, code, true, 17L,
        offers = setOf(Transport.CODED, Transport.AUTO),
        listening = { listening.add(it) }, progress = { progress.add(it) },
        selected = { method, _, enhanced -> selected.add(method to enhanced) },
        frequencies = { frequencies.add(it) }, connected = { connected++ }, checkQuality = {},
        requestSwitch = { switches.add(it) },
        failed = { method, reason, _, _ -> failures.add(method to reason) })

    @Before fun radios() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, NEARBY_WIFI_DEVICES)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        shadowOf(manager).apply {
            setAvailable(true)
            setSessionDetached(true)
            setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1))
            setDiscoverySessionToPublish(ShadowWifiAwareManager.newPublishDiscoverySession(manager, 1, 2))
        }
    }

    @After fun cleanup() {
        provider.close()
        loop.idle()
    }

    private fun await(condition: () -> Boolean) {
        repeat(300) {
            loop.idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("No transition. Selection ${provider.chosen}, failures $failures")
    }

    private fun <T> link(method: Transport): T {
        val candidates = getField<Map<Transport, Any>>(provider, "candidates")
        return getField(candidates.getValue(method), "link")
    }

    private fun classicPeer(): BluetoothSocket {
        val link = link<ClassicLink>(Transport.CLASSIC)
        val connector = getField<BluetoothConnector>(link, "connector")
        fun server() = synchronized(connector) { getField<BluetoothServerSocket?>(connector, "pending") }
        await { server() != null }
        val pending = progress.size
        val socket = shadowOf(requireNotNull(server())).deviceConnected(adapter.getRemoteDevice("02:00:00:00:00:01"))
        await { progress.size > pending }
        return socket
    }

    private fun awarePeer(enhanced: Boolean): Socket {
        val aware = link<AwareLink>(Transport.AWARE)
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val address = InetAddress.getByName("::1") as Inet6Address
        setField(aware, "enhanced", enhanced)
        getField<() -> Unit>(aware, "progress")()
        getField<(List<Int>) -> Unit>(aware, "frequencies")(listOf(5180))
        val ready = getField<(Network, Inet6Address, Inet6Address) -> Unit>(aware, "ready")
        ready(requireNotNull(cm.activeNetwork), address, address)
        repeat(150) {
            try {
                return Socket(address, DATA_PORT).apply { soTimeout = 3000 }
            } catch (_: ConnectException) {
                Thread.sleep(10)
            }
        }
        error("No Aware listener")
    }

    private fun relay() = ServerSocket().apply {
        reuseAddress = true
        soTimeout = 3000
        bind(InetSocketAddress("127.0.0.1", 31416))
    }

    @Test fun stalledHandshakeAndInvalidProofDoNotRetireOtherListeners() {
        provider.start(methods + Transport.AUTO)
        val stalled = classicPeer()
        val aware = link<AwareLink>(Transport.AWARE)
        val old = link<ClassicLink>(Transport.CLASSIC)
        val stale = getField<(Fault, Exception?) -> Unit>(getField<BluetoothConnector>(old, "connector"), "fail")
        assertEquals(methods, listening.single())
        loop.idleFor(Duration.ofSeconds(21))
        assertFalse(stalled.isConnected)
        assertEquals(Transport.CLASSIC to R.string.fixed_timeout, failures.single())
        assertEquals(setOf(Transport.AWARE), listening.last())
        provider.refresh(methods)
        assertSame(aware, link<AwareLink>(Transport.AWARE))
        assertNotSame(old, link<ClassicLink>(Transport.CLASSIC))
        stale(Fault.BT_LOST, null)
        assertEquals(methods, listening.last())
        val invalid = classicPeer()
        shadowOf(invalid).inputStreamFeeder.write(ByteArray(37))
        shadowOf(invalid).inputStreamFeeder.flush()
        await { failures.size == 2 }
        assertEquals(Transport.CLASSIC to Fault.BT_AUTH.message, failures.last())
        assertNull(provider.chosen)
        assertTrue(selected.isEmpty())
        loop.idleFor(Duration.ofMinutes(5))
        assertSame(aware, link<AwareLink>(Transport.AWARE))
        getField<() -> Unit>(aware, "progress")()
        loop.idleFor(Duration.ofSeconds(121))
        assertEquals(Transport.AWARE to R.string.fixed_timeout, failures.last())
        assertTrue(listening.last().isEmpty())
    }

    @Test fun bothPeersCanNegotiateButOnlyOneCanReachTheRelay() {
        relay().use { relay ->
            provider.start(methods)
            val socket = classicPeer()
            val raw = shadowOf(socket)
            val classic = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink,
                raw.inputStreamFeeder), false, Transport.CLASSIC, code, true)
            awarePeer(true).use { tcp ->
                val aware = PeerStream(tcp)
                for (peer in listOf(aware, classic)) {
                    assertEquals(0x57473032, peer.input.readInt())
                    assertEquals(17L, peer.input.readLong())
                    assertEquals(7, peer.input.readUnsignedByte())
                }
                loop.idle()
                assertTrue(frequencies.isEmpty())
                assertNull(provider.chosen)
                // Hold the main looper until both workers have an ACK. Relay
                // admission must work even before the losers can be closed.
                for (peer in listOf(aware, classic)) {
                    peer.output.writeByte(1)
                    peer.output.flush()
                }
                relay.accept().use { client ->
                    relay.soTimeout = 250
                    assertThrows(SocketTimeoutException::class.java) { relay.accept().close() }
                    DataOutputStream(client.getOutputStream()).writeInt(42)
                    await { connected == 1 }
                    val winner = requireNotNull(provider.chosen)
                    assertEquals(winner to true, selected.single())
                    if (winner == Transport.AWARE) assertEquals(listOf(5180), frequencies.single())
                    else assertTrue(frequencies.isEmpty())
                    val peer = if (winner == Transport.AWARE) aware else classic
                    assertEquals(42, peer.input.readInt())
                    provider.refresh(emptySet())
                    loop.idleFor(Duration.ofMinutes(3))
                    assertTrue(failures.isEmpty())
                    peer.output.write(byteArrayOf(4, 4))
                    peer.output.flush()
                    await { switches.isNotEmpty() }
                    assertEquals(Transport.CODED, switches.single())
                    peer.output.writeByte(3)
                    peer.output.flush()
                    await { failures.isNotEmpty() }
                    assertEquals(winner to Fault.REMOTE_STOP.message, failures.single())
                    assertEquals(winner, provider.chosen)
                }
            }
        }
    }

    @Test fun legacyAwareStillClaimsTheRelayWithoutAddingAWindowHeader() {
        relay().use { relay ->
            provider.start(setOf(Transport.AWARE))
            awarePeer(false).use { peer ->
                relay.accept().use { client ->
                    DataOutputStream(client.getOutputStream()).writeInt(42)
                    await { connected == 1 }
                    assertEquals(Transport.AWARE to false, selected.single())
                    assertEquals(42, PeerStream(peer).input.readInt())
                    provider.close()
                    loop.idleFor(Duration.ofMinutes(3))
                    assertTrue(failures.isEmpty())
                }
            }
        }
    }
}
