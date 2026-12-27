package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_ADVERTISE
import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.bluetooth.*
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.os.ParcelUuid
import java.io.Closeable
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothSocket
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.setField
import org.robolectric.util.ReflectionHelpers.getField

// Exercise B's real selection deadline, RFCOMM socket, WG03 exchange and TUN
// handover. Start on Coded so B has no remembered Classic device.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TransportTestApplication::class, shadows = [BluetoothServiceTest.Routes::class])
class ClassicQueueTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val device = adapter.getRemoteDevice("22:33:44:55:66:77")
    private val code = PairCode.generate()
    private val session = StandbySession()
    private val key = session.secret(Transport.CLASSIC)
    private val uuid = ParcelUuid(BluetoothProtocol.serviceId(Transport.CLASSIC, key))
    private val tun = TestTun()
    private val intent = Intent(app, LinkService::class.java)
        .putExtra("transport", "CODED")
    private val controller = Robolectric.buildService(LinkService::class.java, intent)
    private val service get() = controller.get()
    private val move get() = getField<Any>(service, "receiverMove")
    private val classic get() = getField<ClassicLink>(getField<DirectReceiver>(move, "radio"), "link")
    private val history get() = ConnectionLog(app).entries()

    @Before fun selectClassicFromCoded() {
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        }
        shadowOf(adapter).apply {
            setState(BluetoothAdapter.STATE_ON)
            setIsLeCodedPhySupported(true)
            setIsLeExtendedAdvertisingSupported(true)
        }
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        ShadowVpnService.setPrepareResult(null)
        controller.create()
        val storageKey = KeyGenerator.getInstance("AES").generateKey()
        val codes = FixedCodes(app) { storageKey }
        codes.save(false, code)
        setField(service, "codes", codes)
        service.onStartCommand(intent, 0, 1)
        getField<TunnelSession>(service, "tunnel").attempt().use { it.attach({ tun }) { _, _ -> } }
        coded(getField(service, "link"), code)
        assertNull(getField<BluetoothDevice?>(service, "classicProvider"))
        requireNotNull(Link.switchTransport)(Transport.CLASSIC)
        assertTrue(adapter.isDiscovering)
        assertEquals(R.string.direct_switching, Link.message)
    }

    @After fun cleanup() {
        controller.destroy()
        main.idle()
        Link.transport = Transport.AWARE
        Link.show(R.string.idle)
    }

    private fun await(condition: () -> Boolean) {
        repeat(300) {
            main.idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("State ${app.getString(Link.message)}, events ${history.map { it.event }}")
    }

    private fun handshake(socket: BluetoothSocket, method: Transport, secret: String) {
        val raw = shadowOf(socket)
        await { raw.outputStreamSink.available() > 0 }
        val peer = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
            true, method, secret)
        peer.output.apply {
            writeInt(0x57473033)
            writeLong(17)
            writeByte(6) // CLASSIC and CODED.
            write(session.bytes())
            flush()
        }
        await { raw.outputStreamSink.available() > 0 }
        assertEquals(1, peer.input.readUnsignedByte())
        peer.output.writeInt(42)
        peer.output.flush()
        await { raw.outputStreamSink.available() > 0 }
        assertEquals(2, peer.input.readUnsignedByte())
        await { Link.message == R.string.active && Link.transport == method }
        assertFalse(tun.closed)
    }

    private fun coded(link: CodedLink, secret: String) {
        val socket = device.createInsecureL2capChannel(0x81)
        socket.connect()
        getField<() -> Unit>(link, "progress")()
        getField<(BluetoothSocket) -> Unit>(link, "ready")(socket)
        handshake(socket, Transport.CODED, secret)
    }

    private fun broadcast(intent: Intent) {
        app.sendBroadcast(intent)
        main.idle()
    }

    private fun found(candidate: BluetoothDevice) {
        shadowOf(candidate).setFetchUuidsWithSdpResult(true)
        broadcast(Intent(BluetoothDevice.ACTION_FOUND).putExtra(BluetoothDevice.EXTRA_DEVICE, candidate))
    }

    private fun inquiry() {
        found(device)
        adapter.cancelDiscovery()
        broadcast(Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED))
    }

    private fun reply(serviceId: ParcelUuid = uuid) {
        broadcast(Intent(BluetoothDevice.ACTION_UUID).putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_UUID, arrayOf(serviceId)))
    }

    // The optional beacon starts asynchronously on a separate worker.
    private fun ClassicStats?.inquiryOnly() = this?.copy(bleScanning = false, bleFailed = false)

    private fun finishClassic(expected: ClassicStats) {
        val candidate = move
        await { getField<Transfer?>(candidate, "task") != null }
        val task = getField<Transfer>(candidate, "task")
        val socket = synchronized(task) {
            getField<List<Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
        }
        // Check the UUID actually passed to Android, including the case where
        // the discovery result contained only the previous service record.
        assertEquals(uuid, getField<ParcelUuid>(socket, "mUuid"))
        assertEquals(Transport.CODED, Link.transport)
        assertEquals(expected, Link.inspect?.invoke()?.classic.inquiryOnly())
        handshake(socket, Transport.CLASSIC, key)
        assertEquals(device, getField<BluetoothDevice?>(service, "classicProvider"))
        assertEquals(LogEvent.SWITCHED, history.first().event)
        assertEquals(expected, history.first().snapshot?.classic.inquiryOnly())
    }

    @Test fun fourthDeviceIsQueriedEvenWhenThreeEarlierDevicesNeverReply() {
        val silent = (1..3).map { adapter.getRemoteDevice("11:23:45:67:89:0$it") }
        silent.forEach(::found)
        found(device)
        // The inquiry completion broadcast also went missing.
        main.idleFor(Duration.ofMillis(20_500))
        assertEquals(listOf(1, 1, 1), silent.map { shadowOf(it).fetchUuidsWithSdpCount })
        assertEquals(1, shadowOf(device).fetchUuidsWithSdpCount)
        reply()
        finishClassic(ClassicStats(found = 4, queried = 4, matched = true,
            requests = 1, raw = 4, dials = 1))
    }

    @Test fun previousSdpRecordIsOnlyAHintForTheCurrentAuthenticatedService() {
        inquiry()
        val previous = ParcelUuid(BluetoothProtocol.serviceId(Transport.CLASSIC, code))
        assertNotEquals(uuid, previous)
        reply(previous)
        assertNull(getField<Transfer?>(move, "task"))
        main.idleFor(Duration.ofSeconds(2))
        finishClassic(ClassicStats(found = 1, queried = 1, missed = 1, reused = true,
            requests = 1, finished = 1, raw = 1, dials = 1))
    }

    @Test fun lateCurrentSdpRecordDuringSecondInquiryStillCompletesHandover() {
        inquiry()
        main.idleFor(Duration.ofSeconds(8))
        assertTrue(adapter.isDiscovering)
        reply()
        assertFalse(adapter.isDiscovering)
        finishClassic(ClassicStats(found = 1, queried = 1, timedOut = 1, matched = true, late = true,
            requests = 2, finished = 1, raw = 1, dials = 1))
    }

    @Test fun stalledRememberedDeviceFallsBackToInquiryWithinTheSameSelection() {
        inquiry()
        reply()
        val success = ClassicStats(found = 1, queried = 1, matched = true,
            requests = 1, finished = 1, raw = 1, dials = 1)
        finishClassic(success)
        requireNotNull(Link.switchTransport)(Transport.CODED)
        coded(getField(getField<DirectReceiver>(move, "radio"), "link"), session.secret(Transport.CODED))

        requireNotNull(Link.switchTransport)(Transport.CLASSIC)
        assertFalse(adapter.isDiscovering)
        val known = move
        await { getField<Transfer?>(known, "task") != null }
        assertEquals(ClassicStats(reused = true, dials = 1), Link.inspect?.invoke()?.classic.inquiryOnly())
        // The remembered socket never completes the mutual proof.
        main.idleFor(Duration.ofSeconds(25))
        assertNull(getField<BluetoothDevice?>(service, "classicProvider"))
        assertTrue(adapter.isDiscovering)
        assertEquals(R.string.direct_switching, Link.message)
        assertTrue(history.any { it.event == LogEvent.CLASSIC_SEARCH && it.snapshot?.classic?.reused == true })
        inquiry()
        assertEquals(2, shadowOf(device).fetchUuidsWithSdpCount)
        reply()
        finishClassic(success)
    }

    private fun reverseOffer(pendingSdp: Boolean = false): Pair<BluetoothServerSocket, ClassicBeaconTest.Radio> {
        shadowOf(app).grantPermissions(BLUETOOTH_ADVERTISE)
        setField(shadowOf(adapter), "scanMode", BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        broadcast(Intent(BluetoothAdapter.ACTION_DISCOVERY_STARTED))
        val radio = Shadow.extract<ClassicBeaconTest.Radio>(requireNotNull(adapter.bluetoothLeAdvertiser))
        if (pendingSdp) {
            // Inquiry times out at 16s. B offers reverse at 19s with the query still pending.
            found(device)
            main.idleFor(Duration.ofSeconds(19))
            assertEquals(1, shadowOf(device).fetchUuidsWithSdpCount)
        } else {
            adapter.cancelDiscovery()
            broadcast(Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED))
            main.idleFor(Duration.ofSeconds(14))
        }
        await { radio.starts > 0 }
        val link = classic
        val listener = getField<BluetoothConnector>(link, "reverseListener")
        val server = synchronized(listener) { getField<BluetoothServerSocket>(listener, "pending") }
        assertTrue(link.stats.reverseReady)
        assertEquals(if (pendingSdp) 1 else 0, link.stats.found)
        assertEquals(link.stats.found, link.stats.queried)
        return server to radio
    }

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, BluetoothServiceTest.Routes::class])
    fun pendingSdpAtTwentySecondsWinsDuringReverseAdvertising() {
        val (_, radio) = reverseOffer(pendingSdp = true)
        radio.callback.onStartSuccess(radio.settings)
        main.idleFor(Duration.ofSeconds(1))
        reply()
        await { getField<Transfer?>(move, "task") != null }
        assertEquals(1, radio.stops)
        reply() // A duplicate cannot open a second connection.
        finishClassic(ClassicStats(requests = 1, started = 1, raw = 1, found = 1, queried = 1,
            matched = true, reverseReady = true, bleAdvertising = true, dials = 1))
    }

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, BluetoothServiceTest.Routes::class])
    fun reverseWaitOnlyYieldsToAnExactReplyForAQueriedDevice() {
        val (_, radio) = reverseOffer(pendingSdp = true)
        radio.callback.onStartSuccess(radio.settings)
        val stranger = adapter.getRemoteDevice("11:23:45:67:89:05")
        broadcast(Intent(BluetoothDevice.ACTION_UUID).putExtra(BluetoothDevice.EXTRA_DEVICE, stranger)
            .putExtra(BluetoothDevice.EXTRA_UUID, arrayOf(uuid)))
        reply(ParcelUuid(BluetoothProtocol.serviceId(Transport.CLASSIC, code)))
        // A previous service hint alone must not interrupt the reverse listener.
        main.idleFor(Duration.ofSeconds(6))
        assertEquals(0, radio.stops)
        assertFalse(adapter.isDiscovering)
        assertNull(getField<Transfer?>(move, "task"))
        reply()
        await { getField<Transfer?>(move, "task") != null }
        assertEquals(1, radio.stops)
        finishClassic(ClassicStats(requests = 1, started = 1, raw = 1, found = 1, queried = 1,
            missed = 1, matched = true, late = true, reverseReady = true, bleAdvertising = true, dials = 1))
    }

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, BluetoothServiceTest.Routes::class])
    fun reverseAcceptWithZeroDiscoveriesPreservesVpnAndAuthenticatesBeforeCommit() =
        acceptReverse(pendingSdp = false)

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, BluetoothServiceTest.Routes::class])
    fun reverseAcceptWinsOverSubsequentSdpReply() = acceptReverse(pendingSdp = true)

    @Implements(BluetoothSocket::class)
    class PendingSocket : ShadowBluetoothSocket() {
        companion object {
            @Volatile var beforeReturn: (() -> Unit)? = null
        }

        @Implementation override fun connect() {
            super.connect()
            beforeReturn?.invoke()
        }
    }

    // The controller can report success after close. Hold the worker until the
    // competing accept, timeout or cancellation has already closed its socket.
    private fun pendingForward(action: (BluetoothSocket) -> Unit) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var worker: Thread? = null
        PendingSocket.beforeReturn = {
            worker = Thread.currentThread()
            started.countDown()
            check(release.await(10, SECONDS))
        }
        try {
            reply()
            assertTrue(started.await(3, SECONDS))
            PendingSocket.beforeReturn = null
            val client = getField<BluetoothConnector>(classic, "outgoing")
            val socket = getField<BluetoothSocket>(client, "pending")
            assertTrue(socket.isConnected)
            action(socket)
            assertFalse(socket.isConnected)
        } finally {
            PendingSocket.beforeReturn = null
            release.countDown()
            worker?.join(3_000)
            main.idle()
        }
    }

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, BluetoothServiceTest.Routes::class, PendingSocket::class])
    fun reverseAtTwentyTwoSecondsBeatsStalledForwardAndItsLateSuccess() = reverseDuringDial(false)

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, BluetoothServiceTest.Routes::class, PendingSocket::class])
    fun forwardTimeoutLeavesOriginalReverseListenerAvailable() = reverseDuringDial(true)

    private fun reverseDuringDial(timeout: Boolean) {
        val (server, radio) = reverseOffer(pendingSdp = true)
        radio.callback.onStartSuccess(radio.settings)
        main.idleFor(Duration.ofSeconds(1))
        val link = classic
        lateinit var peer: BluetoothSocket
        pendingForward { socket ->
            main.idleFor(Duration.ofSeconds(if (timeout) 12 else 2))
            assertEquals(!timeout, socket.isConnected)
            assertEquals(1, radio.starts)
            assertEquals(0, radio.stops)
            assertFalse(adapter.isDiscovering)
            reply()
            assertEquals(1, link.stats.dials)
            peer = shadowOf(server).deviceConnected(device)
            await { getField<Transfer?>(move, "task") != null }
        }
        assertEquals(1, radio.stops)
        assertEquals(Transport.CODED, Link.transport)
        assertTrue(link.stats.reverse && link.stats.matched)
        assertFalse(tun.closed)
        handshake(peer, Transport.CLASSIC, key)
        assertEquals(1, history.count { it.event == LogEvent.SWITCHED })
        assertFalse(history.any { it.event == LogEvent.SWITCH_FAILED })
    }

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, BluetoothServiceTest.Routes::class, PendingSocket::class])
    fun cancelDuringSimultaneousDialAndAcceptDiscardsLateSuccess() {
        val (_, radio) = reverseOffer(pendingSdp = true)
        radio.callback.onStartSuccess(radio.settings)
        pendingForward { requireNotNull(Link.cancelSwitch)() }
        main.idleFor(Duration.ofSeconds(30))
        assertEquals(1, radio.stops)
        assertNull(getField<Any?>(service, "receiverMove"))
        assertFalse(adapter.isDiscovering)
        assertEquals(Transport.CODED, Link.transport)
        assertFalse(tun.closed)
    }

    private fun acceptReverse(pendingSdp: Boolean) {
        val (server, radio) = reverseOffer(pendingSdp)
        radio.callback.onStartSuccess(radio.settings)
        assertFalse(adapter.isDiscovering)
        val peer = shadowOf(server).deviceConnected(device)
        await { getField<Transfer?>(move, "task") != null }
        if (pendingSdp) reply()
        assertEquals(Transport.CODED, Link.transport)
        assertNotNull(Link.cancelSwitch)
        assertNull(getField<BluetoothDevice?>(service, "classicProvider"))
        assertEquals(1, radio.stops)
        handshake(peer, Transport.CLASSIC, key)
        val stats = requireNotNull(history.first().snapshot?.classic)
        assertTrue(stats.reverse && stats.bleAdvertising && stats.reverseReady)
        assertEquals(if (pendingSdp) 1 else 0, stats.queried)
        assertEquals(0, stats.dials)
        assertFalse(stats.matched)
        assertEquals(device, getField<BluetoothDevice>(service, "classicProvider"))
        assertEquals(LogEvent.SWITCHED, history.first().event)
        assertFalse(LogText(app).export(history).contains(device.address))
        assertFalse(tun.closed)
    }

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, BluetoothServiceTest.Routes::class])
    fun cancelInReverseWindowClosesListenersAndLateAdvertisementCannotSwitch() {
        val (_, radio) = reverseOffer(pendingSdp = true)
        radio.callback.onStartSuccess(radio.settings)
        requireNotNull(Link.cancelSwitch)()
        assertEquals(1, radio.stops)
        reply()
        radio.callback.onStartSuccess(radio.settings)
        main.idleFor(Duration.ofSeconds(30))
        assertFalse(adapter.isDiscovering)
        assertEquals(Transport.CODED, Link.transport)
        assertNull(getField<Any?>(service, "receiverMove"))
        assertFalse(tun.closed)
        assertTrue(history.any { it.event == LogEvent.SWITCH_CANCELLED && it.snapshot?.classic?.reverseReady == true })
    }

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, BluetoothServiceTest.Routes::class])
    fun reverseWindowExpiresAndForwardSearchResumesWithoutRestartingVpn() {
        val (_, radio) = reverseOffer()
        radio.callback.onStartSuccess(radio.settings)
        main.idleFor(Duration.ofSeconds(24))
        assertTrue(adapter.isDiscovering)
        assertEquals(1, radio.stops)
        assertEquals(Transport.CODED, Link.transport)
        assertNotNull(Link.cancelSwitch)
        assertFalse(tun.closed)
    }

    @Test @Config(shadows = [ClassicBeaconTest.Radio::class, BluetoothServiceTest.Routes::class])
    fun advertisingUnavailableRetainsForwardSearch() {
        val (_, radio) = reverseOffer()
        radio.callback.onStartFailure(2)
        assertTrue(adapter.isDiscovering)
        assertTrue(requireNotNull(Link.inspect?.invoke()?.classic).bleFailed)
        inquiry()
        reply()
        await { getField<Transfer?>(move, "task") != null }
        assertFalse(requireNotNull(Link.inspect?.invoke()?.classic).reverse)
        assertFalse(tun.closed)
    }
}
