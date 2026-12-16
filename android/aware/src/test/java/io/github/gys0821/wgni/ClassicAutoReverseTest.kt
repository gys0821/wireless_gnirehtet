package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.*
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.io.Closeable
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.UUID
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
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [DiscoveryShadow::class])
class ClassicAutoReverseTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val receiver = adapter.getRemoteDevice("12:34:56:78:9A:BC")
    private val code = PairCode.generate()
    private val methods = setOf(Transport.CLASSIC, Transport.AWARE)
    private val selected = mutableListOf<Transport>()
    private val failures = mutableListOf<Pair<Transport, Fault?>>()
    private var connected = 0
    private lateinit var host: AutoProvider
    private val candidates get() = getField<Map<Transport, Any>>(host, "candidates")
    private val classic get() = getField<ClassicLink>(candidates.getValue(Transport.CLASSIC), "link")
    private val aware get() = getField<AwareLink>(candidates.getValue(Transport.AWARE), "link")

    @Before fun radios() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN, NEARBY_WIFI_DEVICES)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(receiver).setFetchUuidsWithSdpResult(true)
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        }
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        shadowOf(manager).apply {
            setAvailable(true)
            setSessionDetached(true)
            setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1))
            setDiscoverySessionToPublish(ShadowWifiAwareManager.newPublishDiscoverySession(manager, 1, 2))
        }
    }

    @After fun cleanup() {
        if (::host.isInitialized) host.close()
        loop.idle()
    }

    private fun await(condition: () -> Boolean) {
        repeat(300) {
            loop.idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("Missing reverse Classic transition. Selection $selected, failures $failures")
    }

    private fun start(session: StandbySession? = null) {
        host = AutoProvider(app, main, code, true, 17L, methods, listening = {}, progress = {},
            selected = { method, _, _ -> selected.add(method) }, frequencies = {}, connected = { connected++ },
            checkQuality = {}, requestSwitch = {},
            failed = { method, _, fault, _ -> failures.add(method to fault) },
            standby = session, direct = session != null, issueSession = session == null)
        host.start(methods)
        await { classic.stats.listening }
        assertEquals(methods, host.listeningMethods)
        assertFalse(adapter.isDiscovering)
        // A receives B's service hint without a reusable Classic address.
        ReflectionHelpers.callInstanceMethod<Unit>(classic, "beaconFound", from(BluetoothDevice::class.java, null))
        loop.idle()
        assertTrue(adapter.isDiscovering)
        assertEquals(1, classic.stats.reverseScans)
        assertEquals(BluetoothDevice.BOND_NONE, receiver.bondState)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_FOUND).putExtra(BluetoothDevice.EXTRA_DEVICE, receiver))
        loop.idle()
        adapter.cancelDiscovery()
        app.sendBroadcast(Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED))
        loop.idle()
        assertEquals(1, shadowOf(receiver).fetchUuidsWithSdpCount)
    }

    private fun serviceResult(id: UUID) {
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_UUID)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, receiver)
            .putExtra(BluetoothDevice.EXTRA_UUID, arrayOf(ParcelUuid(id))))
        loop.idle()
    }

    @Test fun providerDialsReceiverWithoutAnotherVisibilityPrompt() = exchange(null)

    @Test fun standbyProviderDialsWithTheCurrentSessionCredential() = exchange(StandbySession())

    private fun exchange(session: StandbySession?) {
        ServerSocket(31416, 1, InetAddress.getByName("127.0.0.1")).use { relay ->
            relay.soTimeout = 3000
            start(session)
            val other = aware
            val key = session?.secret(Transport.CLASSIC) ?: code
            val id = BluetoothProtocol.reverseId(key, true)
            val candidate = candidates.getValue(Transport.CLASSIC)
            serviceResult(id)
            await { getField<Transfer?>(candidate, "transfer") != null }
            val task = getField<Transfer>(candidate, "transfer")
            val socket = synchronized(task) {
                getField<List<Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
            }
            assertEquals(ParcelUuid(id), getField<ParcelUuid>(socket, "mUuid"))
            assertTrue(classic.stats.reverse)
            assertEquals(1, classic.stats.dials)
            assertFalse(adapter.isDiscovering)
            assertNull(shadowOf(app).nextStartedActivity)
            assertNull(host.chosen)
            assertSame(other, aware)
            val raw = shadowOf(socket)
            await { raw.outputStreamSink.available() > 0 }
            val peer = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
                false, Transport.CLASSIC, key, true)
            assertEquals(0x57473033, peer.input.readInt())
            assertEquals(17L, peer.input.readLong())
            assertEquals(3, peer.input.readUnsignedByte())
            val token = ByteArray(StandbySession.SIZE).also(peer.input::readFully)
            if (session != null) assertArrayEquals(session.bytes(), token)
            loop.idle()
            assertTrue(selected.isEmpty())
            assertSame(other, aware)
            peer.output.writeByte(1)
            relay.accept().use { client ->
                DataOutputStream(client.getOutputStream()).writeInt(42)
                assertEquals(42, peer.input.readInt())
                await { host.chosen == Transport.CLASSIC }
                assertEquals(Transport.CLASSIC, selected.single())
                assertTrue(getField<Boolean>(other, "closed"))
                assertEquals(0, connected)
                peer.output.writeByte(2)
                await { connected == 1 }
                assertTrue(failures.isEmpty())
                assertEquals(BluetoothDevice.BOND_NONE, receiver.bondState)
                assertNull(shadowOf(app).nextStartedActivity)
                host.close()
            }
        }
    }

    @Test fun cancelledReverseInquiryCannotClaimTheRemainingAwareListener() {
        start()
        val other = aware
        val retired = classic
        host.refresh(setOf(Transport.AWARE))
        serviceResult(BluetoothProtocol.reverseId(code, true))
        ReflectionHelpers.callInstanceMethod<Unit>(retired, "beaconFound", from(BluetoothDevice::class.java, null))
        loop.idleFor(Duration.ofSeconds(25))
        assertSame(other, aware)
        assertEquals(setOf(Transport.AWARE), host.listeningMethods)
        assertFalse(adapter.isDiscovering)
        assertNull(host.chosen)
        assertEquals(0, connected)
        assertTrue(failures.isEmpty())
    }
}
