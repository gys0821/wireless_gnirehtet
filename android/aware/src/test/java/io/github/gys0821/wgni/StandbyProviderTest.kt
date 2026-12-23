package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.*
import android.bluetooth.le.AdvertisingSetParameters
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.io.DataOutputStream
import java.io.IOException
import java.net.*
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
@Config(sdk = [35], shadows = [AwareTest.Messages::class])
class StandbyProviderTest {
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val code = PairCode.generate()
    private val session = StandbySession()
    private val methods = setOf(Transport.AWARE, Transport.CLASSIC, Transport.CODED)
    private val failures = mutableListOf<Pair<Transport, Fault?>>()
    private val assists = mutableListOf<Pair<Transport, Transport>>()
    private var connected = 0
    private var boosts = 0

    private fun provider(direct: Boolean, key: StandbySession? = session) =
        AutoProvider(app, main, code, 17L, methods, listening = {}, progress = {},
            selected = { _, _, _ -> }, frequencies = {}, connected = { connected++ },
            checkQuality = {}, requestSwitch = {},
            failed = { method, _, fault, _ -> failures.add(method to fault) },
            standby = if (direct) key else null, direct = direct, issueSession = !direct, boost = { boosts++ },
            assisted = { helper, target ->
                assertSame(main.looper, Looper.myLooper())
                assists.add(helper to target)
            })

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

    private fun await(condition: () -> Boolean) {
        repeat(300) {
            loop.idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("No transition. Failures $failures")
    }

    private fun <T> AutoProvider.link(method: Transport): T {
        val candidates = getField<Map<Transport, Any>>(this, "candidates")
        return getField(candidates.getValue(method), "link")
    }

    private fun AutoProvider.authenticate(secret: String): PeerStream {
        val classic = link<ClassicLink>(Transport.CLASSIC)
        val connector = getField<BluetoothConnector>(classic, "connector")
        fun server() = synchronized(connector) { getField<BluetoothServerSocket?>(connector, "pending") }
        await { server() != null }
        val socket = shadowOf(requireNotNull(server())).deviceConnected(adapter.getRemoteDevice("02:00:00:00:00:01"))
        val raw = shadowOf(socket)
        await { raw.outputStreamSink.available() > 0 }
        return BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
            false, Transport.CLASSIC, secret)
    }

    // Hold the main looper until B has seen the authenticated probe response.
    // A's completion may then race another worker's admission.
    private fun AutoProvider.probeAware() {
        val aware = link<AwareLink>(Transport.AWARE)
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val address = InetAddress.getByName("::1") as Inet6Address
        setField(aware, "enhanced", true)
        getField<() -> Unit>(aware, "progress")()
        getField<(Network, Inet6Address, Inet6Address) -> Unit>(aware, "ready")(
            requireNotNull(cm.activeNetwork), address, address)
        val done = CountDownLatch(1)
        var failure: Fault? = null
        Transfer(protect = { true }, establish = { null }, active = {}, enhanced = true,
            window = 17L, standby = session, probeTarget = Transport.CLASSIC,
            onProbeReady = { done.countDown() },
            failure = { issue, _ ->
                failure = issue
                done.countDown()
            }).use { probe ->
            probe.connect(InetSocketAddress(address, DATA_PORT)) {}
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertNull(failure)
        }
    }

    @Test fun authenticatedProbeRetiresOnlyTheHelperWithoutOpeningARelay() {
        ServerSocket(31416, 1, InetAddress.getByName("127.0.0.1")).use { relay ->
            provider(true).use { direct ->
                direct.start(setOf(Transport.AWARE, Transport.CLASSIC))
                loop.idle()
                val classic = direct.link<ClassicLink>(Transport.CLASSIC)
                val aware = direct.link<AwareLink>(Transport.AWARE)
                direct.probeAware()
                await { assists.isNotEmpty() }
                assertEquals(Transport.AWARE to Transport.CLASSIC, assists.single())
                assertTrue(getField<Boolean>(aware, "closed"))
                assertSame(classic, direct.link<ClassicLink>(Transport.CLASSIC))
                assertEquals(setOf(Transport.CLASSIC), direct.listeningMethods)
                assertNull(direct.chosen)
                assertNull(direct.acceptedSession)
                assertEquals(0, connected)
                assertTrue(failures.isEmpty())
                relay.soTimeout = 150
                assertThrows(SocketTimeoutException::class.java) { relay.accept().close() }
            }
        }
    }

    @Test fun staleProbeCompletionCannotCloseTheReplacementListener() {
        provider(true).use { direct ->
            direct.start(setOf(Transport.AWARE))
            loop.idle()
            direct.probeAware()
            direct.refresh(emptySet())
            radios()
            direct.refresh(setOf(Transport.AWARE))
            val replacement = direct.link<AwareLink>(Transport.AWARE)
            loop.idle()
            assertSame(replacement, direct.link<AwareLink>(Transport.AWARE))
            assertTrue(assists.isEmpty())
            assertTrue(failures.isEmpty())
        }
    }

    @Test fun queuedProbeCannotDisplaceAnAdmittedHandover() {
        ServerSocket(31416, 1, InetAddress.getByName("127.0.0.1")).use { relay ->
            relay.soTimeout = 3000
            provider(true).use { direct ->
                direct.start(setOf(Transport.AWARE, Transport.CLASSIC))
                val peer = direct.authenticate(session.secret(Transport.CLASSIC))
                assertEquals(0x57473033, peer.input.readInt())
                assertEquals(17L, peer.input.readLong())
                assertEquals(7, peer.input.readUnsignedByte())
                assertArrayEquals(session.bytes(), ByteArray(StandbySession.SIZE).also(peer.input::readFully))
                direct.probeAware()
                peer.output.writeByte(1)
                // Ensure the provider's worker has claimed the gate before
                // dispatching the queued helper completion on the main thread.
                relay.accept().use { client ->
                    DataOutputStream(client.getOutputStream()).writeInt(42)
                    assertEquals(42, peer.input.readInt())
                    peer.output.writeByte(2)
                    await { connected == 1 }
                    assertEquals(Transport.CLASSIC, direct.chosen)
                    assertTrue(assists.isEmpty())
                    assertTrue(failures.isEmpty())
                    direct.close()
                }
            }
        }
    }

    @Test fun initialProviderRejectsProbeBeforeAdmission() {
        provider(false).use { primary ->
            primary.start(setOf(Transport.CLASSIC))
            val peer = primary.authenticate(code)
            assertEquals(0x57473033, peer.input.readInt())
            peer.input.readLong()
            peer.input.readUnsignedByte()
            peer.input.readFully(ByteArray(StandbySession.SIZE))
            peer.output.write(byteArrayOf(8, 1))
            await { failures.isNotEmpty() }
            assertTrue(assists.isEmpty())
            assertNull(primary.chosen)
            assertNull(primary.acceptedSession)
        }
    }

    @Test fun directListenersRejectWrongSessionAndLegacyAwareWithoutRetiringOtherRadios() {
        assertThrows(IllegalArgumentException::class.java) { provider(true, null) }
        provider(true).use { direct ->
            val listeners = setOf(Transport.AWARE, Transport.CLASSIC)
            direct.start(listeners)
            val aware = direct.link<AwareLink>(Transport.AWARE)
            assertEquals(session.secret(Transport.AWARE), getField<String>(aware, "code"))
            assertThrows(IOException::class.java) { direct.authenticate(StandbySession().secret(Transport.CLASSIC)) }
            await { failures.isNotEmpty() }
            assertEquals(Transport.CLASSIC to Fault.BT_AUTH, failures.single())
            assertSame(aware, direct.link<AwareLink>(Transport.AWARE))
            direct.refresh(listeners)
            val classic = direct.link<ClassicLink>(Transport.CLASSIC)
            val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
            val address = InetAddress.getByName("::1") as Inet6Address
            getField<(Network, Inet6Address, Inet6Address) -> Unit>(aware, "ready")(
                requireNotNull(cm.activeNetwork), address, address)
            assertEquals(Transport.AWARE to Fault.WINDOW_CHANGED, failures.last())
            assertSame(classic, direct.link<ClassicLink>(Transport.CLASSIC))
            assertNull(direct.chosen)
            assertEquals(0, connected)
        }
    }

    @Test fun unsuccessfulPrimaryCandidateCannotLearnTheNextReceiversToken() {
        provider(false).use { primary ->
            fun startAndReadToken(): Pair<PeerStream, StandbySession> {
                primary.refresh(setOf(Transport.CLASSIC))
                val peer = primary.authenticate(code)
                assertEquals(0x57473033, peer.input.readInt())
                assertEquals(17L, peer.input.readLong())
                assertEquals(7, peer.input.readUnsignedByte())
                return peer to StandbySession(ByteArray(StandbySession.SIZE).also(peer.input::readFully))
            }
            val (stale, old) = startAndReadToken()
            stale.output.writeByte(0)
            await { failures.isNotEmpty() }
            assertNull(primary.acceptedSession)
            val (_, fresh) = startAndReadToken()
            assertFalse(fresh.matches(old))
        }
    }

    @Test fun primaryAndDirectUseDifferentCredentialsAndWaitForReadyBeforeActivation() {
        ServerSocket(31416, 1, InetAddress.getByName("127.0.0.1")).use { relay ->
            relay.soTimeout = 3000
            for (direct in listOf(false, true)) provider(direct).use { host ->
                host.start(setOf(Transport.CLASSIC))
                val key = if (direct) session.secret(Transport.CLASSIC) else code
                val classic = host.link<ClassicLink>(Transport.CLASSIC)
                assertEquals(BluetoothProtocol.serviceId(Transport.CLASSIC, key), getField<UUID>(classic, "service"))
                val peer = host.authenticate(key)
                assertEquals(0x57473033, peer.input.readInt())
                assertEquals(17L, peer.input.readLong())
                assertEquals(7, peer.input.readUnsignedByte())
                val offeredToken = ByteArray(StandbySession.SIZE).also(peer.input::readFully)
                if (direct) assertArrayEquals(session.bytes(), offeredToken)
                else {
                    assertFalse(session.matches(StandbySession(offeredToken)))
                    assertTrue(StandbySession(offeredToken).supportsProbe)
                    assertTrue(StandbySession(offeredToken).supportsMove)
                }
                assertNull(host.chosen)
                peer.output.writeByte(1)
                relay.accept().use { client ->
                    DataOutputStream(client.getOutputStream()).writeInt(42)
                    assertEquals(42, peer.input.readInt())
                    await { host.chosen == Transport.CLASSIC }
                    assertEquals(methods, host.offered)
                    assertArrayEquals(offeredToken, requireNotNull(host.acceptedSession).bytes())
                    val previous = if (direct) 1 else 0
                    assertEquals(previous, connected)
                    peer.output.writeByte(2)
                    await { connected == previous + 1 }
                    peer.output.writeByte(7)
                    await { boosts == previous + 1 }
                    assertTrue(failures.isEmpty())
                    host.close()
                }
            }
        }
    }

    @Test fun initialAndStandbyProvidersAllowThirtyFiveSecondsForCodedHandshake() {
        val device = adapter.getRemoteDevice("02:00:00:00:00:01")
        for (direct in listOf(false, true)) provider(direct).use { host ->
            host.start(setOf(Transport.CODED))
            val link = host.link<CodedLink>(Transport.CODED)
            // Substitute a connected CoC socket for the hardware listener.
            getField<BluetoothConnector>(link, "connector").close()
            val socket = device.createInsecureL2capChannel(0x81)
            socket.connect()
            getField<(BluetoothSocket) -> Unit>(link, "ready")(socket)
            await { shadowOf(socket).outputStreamSink.available() > 0 }
            loop.idleFor(Duration.ofSeconds(34))
            assertTrue(socket.isConnected)
            assertTrue(failures.isEmpty())
            loop.idleFor(Duration.ofSeconds(1))
            assertFalse(socket.isConnected)
            assertEquals(Transport.CODED to null, failures.single())
            failures.clear()
        }
    }

    @Test fun onlyDirectCodedListenersFollowStandbyChangesAndRetainThemOnRefresh() {
        val coded = setOf(Transport.CODED)
        fun interval(link: CodedLink) = getField<Int>(getField<CodedAdvertiser>(link, "advertising"), "desired")
        provider(true).use { direct ->
            direct.setStandby(true)
            direct.start(coded)
            val link = direct.link<CodedLink>(Transport.CODED)
            val id = BluetoothProtocol.serviceId(Transport.CODED, session.secret(Transport.CODED))
            assertEquals(id, getField<ParcelUuid>(link, "service").uuid)
            assertEquals(AdvertisingSetParameters.INTERVAL_LOW, interval(link))
            direct.setStandby(false)
            assertEquals(AdvertisingSetParameters.INTERVAL_HIGH, interval(link))
            direct.refresh(emptySet())
            direct.refresh(coded)
            assertEquals(AdvertisingSetParameters.INTERVAL_HIGH, interval(direct.link(Transport.CODED)))
        }
        provider(false).use { primary ->
            primary.start(coded)
            primary.setStandby(true)
            assertEquals(AdvertisingSetParameters.INTERVAL_LOW, interval(primary.link(Transport.CODED)))
        }
    }
}
