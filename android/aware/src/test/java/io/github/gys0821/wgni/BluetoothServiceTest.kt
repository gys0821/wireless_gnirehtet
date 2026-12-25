package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Looper
import android.os.ParcelUuid
import java.io.DataOutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.net.ServerSocket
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.shadows.ShadowWifiAwareManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BluetoothServiceTest {
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val main = shadowOf(Looper.getMainLooper())
    private val history get() = ConnectionLog(app).entries().reversed()
    private val device = adapter.getRemoteDevice("22:33:44:55:66:77")
    private val code = PairCode.generate()
    private val storageKey = KeyGenerator.getInstance("AES").generateKey()
    private val codes = FixedCodes(app) { storageKey }
    private val intent = Intent(app, LinkService::class.java)
        .putExtra("transport", "CLASSIC")
    private val controller = Robolectric.buildService(LinkService::class.java, intent)

    @Before fun setup() {
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        }
        shadowOf(adapter).apply {
            setState(BluetoothAdapter.STATE_ON)
            setIsLeCodedPhySupported(true)
            setIsLeExtendedAdvertisingSupported(true)
        }
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
        ShadowVpnService.setPrepareResult(null)
        controller.create()
        codes.save(true, code)
        codes.save(false, code)
        ReflectionHelpers.setField(controller.get(), "codes", codes)
    }

    @After fun reset() {
        controller.destroy()
        main.idle()
        Link.transport = Transport.AWARE
        Link.show(R.string.idle)
    }

    private fun start() = controller.get().onStartCommand(intent, 0, 1)

    private fun await(condition: () -> Boolean) {
        repeat(300) {
            main.idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail(app.getString(Link.message))
    }

    @Test fun neitherReceiverCanSkipScanPermissionWithAPairedDeviceOrOldAddress() {
        shadowOf(adapter).setBondedDevices(setOf(device))
        intent.putExtra("device", device.address)
        for (method in listOf(Transport.CLASSIC, Transport.CODED)) {
            intent.putExtra("transport", method.name)
            start()
            assertEquals(R.string.bt_permission, Link.message)
            assertEquals(R.string.bt_permission, history.last().reason)
            assertEquals(method, history.last().transport)
            assertEquals(LogEvent.FAILED, history.last().event)
            assertNull(Link.provider)
        }
    }

    private fun discovered() {
        assertTrue(adapter.isDiscovering)
        assertEquals(BluetoothDevice.BOND_NONE, device.bondState)
        shadowOf(device).setFetchUuidsWithSdpResult(true)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_FOUND).putExtra(BluetoothDevice.EXTRA_DEVICE, device))
        main.idle()
        adapter.cancelDiscovery()
        app.sendBroadcast(Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED))
        main.idle()
        assertEquals(1, shadowOf(device).fetchUuidsWithSdpCount)
        val service = BluetoothProtocol.serviceId(Transport.CLASSIC, code)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_UUID).putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_UUID, arrayOf(ParcelUuid(service))))
        await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
    }

    @Test fun unpairedReceiverDiscoversProviderAndLimitsSilentHandshakeWithoutAware() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        start()
        assertEquals(Stage.DISCOVERY, Link.inspect?.invoke()?.stage)
        discovered()
        assertEquals(listOf(LogEvent.START, LogEvent.SEARCH, LogEvent.CONNECTING), history.map { it.event })
        assertFalse(adapter.isDiscovering)
        assertEquals(Transport.CLASSIC, Link.transport)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, controller.get().foregroundServiceType)
        val builder = controller.get().vpnBuilder(null, listOf(InetAddress.getByName("8.8.8.8")))
        val config = getField<Any>(builder, "mConfig")
        assertNull(getField<Any?>(config, "underlyingNetworks"))
        assertEquals(listOf("8.8.8.8"), getField<List<String>>(config, "dnsServers"))
        main.idleFor(Duration.ofSeconds(21))
        assertEquals(R.string.fixed_timeout, Link.message)
        assertEquals(Stage.TRANSFER, history.last().snapshot?.stage)
        assertEquals(LogEvent.FAILED, history.last().event)
        assertNull(Link.provider)
        assertNull(getField<TunnelSession?>(controller.get(), "tunnel"))
    }

    @Test fun codedReceiverWaitsThirtyFiveSecondsForSilentHandshake() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        intent.putExtra("transport", "CODED")
        start()
        val link = getField<CodedLink>(controller.get(), "link")
        val socket = device.createInsecureL2capChannel(0x81)
        socket.connect()
        getField<() -> Unit>(link, "progress")()
        getField<(BluetoothSocket) -> Unit>(link, "ready")(socket)
        main.idleFor(Duration.ofSeconds(34))
        assertEquals(Stage.TRANSFER, Link.inspect?.invoke()?.stage)
        assertTrue(socket.isConnected)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(R.string.fixed_timeout, Link.message)
        assertFalse(socket.isConnected)
    }

    @Implements(VpnService::class)
    class Routes : ShadowVpnService() {
        val updates = mutableListOf<List<Network>?>()
        var duringUpdate: (() -> Unit)? = null
        @Implementation fun setUnderlyingNetworks(networks: Array<Network>?): Boolean {
            updates.add(networks?.toList())
            duringUpdate?.invoke()
            return true
        }
    }

    // Use the real encrypted stream in both directions. Only the Bluetooth
    // controller and Android's TUN file descriptor are substituted.
    private fun asProvider(method: Transport, key: String, mask: Int = 0): PeerStream {
        val task = getField<Transfer>(controller.get(), "transfer")
        val socket = synchronized(task) {
            getField<List<java.io.Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
        }
        val raw = shadowOf(socket)
        val peer = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
            true, method, key)
        peer.output.writeInt(if (mask == 0) 0x57473031 else 0x57473032)
        peer.output.writeLong(17)
        if (mask != 0) peer.output.writeByte(mask)
        await { raw.outputStreamSink.available() > 0 }
        assertEquals(1, peer.input.readUnsignedByte())
        peer.output.writeInt(42)
        await { Link.message == R.string.active }
        return peer
    }

    private fun classicSession(tun: TestTun): PeerStream {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        start()
        val session = getField<TunnelSession>(controller.get(), "tunnel")
        session.attempt().use { it.attach({ tun }) { _, _ -> } }
        discovered()
        return asProvider(Transport.CLASSIC, code, 6)
    }

    private fun requestLongRange(peer: PeerStream, reply: Int) {
        requireNotNull(Link.switchTransport)(Transport.CODED)
        assertNull(Link.switchTransport)
        await { shadowOf(peer.socket as BluetoothSocket).outputStreamSink.available() > 0 }
        assertEquals(4, peer.input.readUnsignedByte())
        assertEquals(4, peer.input.readUnsignedByte())
        peer.output.write(byteArrayOf(reply.toByte(), 4))
    }

    @Test @Config(shadows = [Routes::class])
    fun receiverSelectsLongRangeAfterRejectionRetainsVpnAndIgnoresOldCallback() {
        val service = controller.get()
        val tun = TestTun()
        val peer = classicSession(tun)
        val session = getField<TunnelSession>(service, "tunnel")
        assertEquals(setOf(Transport.CLASSIC, Transport.CODED), Link.switchOptions)
        val stale = requireNotNull(Link.switchTransport)
        stale(Transport.AWARE) // Not offered.
        assertSame(stale, Link.switchTransport)
        requestLongRange(peer, 6)
        await { history.last().event == LogEvent.SWITCH_FAILED }
        assertEquals(Transport.CLASSIC, Link.transport)
        assertFalse(tun.closed)
        requestLongRange(peer, 5)
        await { Link.message == R.string.switching }
        main.idleFor(Duration.ofMillis(610))
        assertEquals(Transport.CODED, Link.transport)
        assertFalse(tun.closed)
        val link = getField<CodedLink>(service, "link")
        val socket = device.createInsecureL2capChannel(0x81)
        socket.connect()
        getField<() -> Unit>(link, "progress")()
        getField<(BluetoothSocket) -> Unit>(link, "ready")(socket)
        val key = TransportSwitch(Transport.CLASSIC, Transport.CODED, code, 17).secret
        val next = asProvider(Transport.CODED, key, 6)
        assertSame(session, getField<TunnelSession>(service, "tunnel"))
        assertEquals(LogEvent.SWITCHED, history.last().event)
        assertEquals(Transport.CODED, history.last().transport)
        assertTrue(history.all { it.session == history.first().session })
        assertEquals(listOf(emptyList<Network>(), null), Shadow.extract<Routes>(service).updates)
        val current = requireNotNull(Link.switchTransport)
        stale(Transport.CODED)
        assertSame(current, Link.switchTransport)
        assertFalse(LogText(app).export(history).contains(key))
        next.output.writeByte(3)
        await { Link.provider == null }
        assertTrue(tun.closed)
        assertNull(Link.switchTransport)
    }

    @Test @Config(shadows = [Routes::class])
    fun stalledDestinationRollsBackToAuthenticatedProviderBeforeDeadline() {
        val tun = TestTun()
        val peer = classicSession(tun)
        requestLongRange(peer, 5)
        await { Link.message == R.string.switching }
        main.idleFor(Duration.ofSeconds(46))
        await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
        assertEquals(Transport.CLASSIC, Link.transport)
        assertFalse(adapter.isDiscovering)
        assertFalse(tun.closed)
        val key = TransportSwitch(Transport.CLASSIC, Transport.CODED, code, 17).secret
        val restored = asProvider(Transport.CLASSIC, key, 6)
        assertEquals(LogEvent.SWITCH_FAILED, history.last().event)
        assertEquals(Stage.ACTIVE, history.last().snapshot?.stage)
        assertNotNull(Link.switchTransport)
        main.idleFor(Duration.ofSeconds(50))
        assertEquals(R.string.active, Link.message)
        restored.output.writeByte(3)
        await { Link.provider == null }
        assertTrue(tun.closed)
    }

    @Test @Config(shadows = [Routes::class])
    fun receiverKeepsItsCurrentConnectionWhenSwitchReplyIsTooLate() {
        val tun = TestTun()
        val peer = classicSession(tun)
        requireNotNull(Link.switchTransport)(Transport.CODED)
        await { shadowOf(peer.socket as BluetoothSocket).outputStreamSink.available() > 0 }
        assertEquals(4, peer.input.readUnsignedByte())
        assertEquals(4, peer.input.readUnsignedByte())
        main.idleFor(Duration.ofSeconds(11))
        assertEquals(LogEvent.SWITCH_FAILED, history.last().event)
        assertNotNull(Link.switchTransport)
        peer.output.write(byteArrayOf(6, 4, 1))
        await { shadowOf(peer.socket as BluetoothSocket).outputStreamSink.available() > 0 }
        assertEquals(2, peer.input.readUnsignedByte())
        assertEquals(R.string.active, Link.message)
        assertEquals(Transport.CLASSIC, Link.transport)
        assertFalse(tun.closed)
        peer.output.writeByte(3)
        await { tun.closed }
    }

    @Test @Config(shadows = [Routes::class])
    fun stoppingDuringSwitchCancelsRollbackAndClosesVpn() {
        val tun = TestTun()
        requestLongRange(classicSession(tun), 5)
        await { Link.message == R.string.switching }
        controller.get().onStartCommand(Intent(LinkService.STOP), 0, 2)
        main.idleFor(Duration.ofMinutes(3))
        assertTrue(tun.closed)
        assertNull(Link.provider)
        assertNull(Link.switchTransport)
        assertFalse(adapter.isDiscovering)
        assertEquals(LogEvent.STOPPED, history.last().event)
    }

    @Test @Config(shadows = [Routes::class])
    fun classicRestoresOnlyAnAuthenticatedFixedSessionWithoutRepeatingInquiry() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        val service = controller.get()
        start()
        val session = getField<TunnelSession>(service, "tunnel")
        val tun = TestTun()
        session.attempt().use { it.attach({ tun }) { _, _ -> } }
        discovered()
        assertNull(getField<BluetoothDevice?>(service, "classicProvider"))

        asProvider(Transport.CLASSIC, code)
        assertNull(Link.switchTransport)
        assertEquals(device, getField<BluetoothDevice?>(service, "classicProvider"))
        for (state in listOf(BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_ON)) {
            shadowOf(adapter).setState(state)
            app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED))
            main.idle()
        }
        await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
        assertFalse(adapter.isDiscovering)
        val restored = asProvider(Transport.CLASSIC, code)
        assertSame(session, getField<TunnelSession>(service, "tunnel"))
        assertEquals(1, shadowOf(device).fetchUuidsWithSdpCount)
        assertEquals(LogEvent.RECOVERED, history.last().event)
        restored.output.writeByte(3)
        await { Link.provider == null }
        assertNull(getField<BluetoothDevice?>(service, "classicProvider"))
        assertTrue(tun.closed)
        assertFalse(LogText(app).export(history).contains(device.address))
    }

    private fun startCodedReceiver(): CodedLink {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        val service = controller.get()
        intent.putExtra("transport", "CODED")
        start()
        return getField(service, "link")
    }

    @Test fun transientScanRetriesRespectAndroidThrottlingAndOriginalSetupDeadline() {
        val first = startCodedReceiver()
        val service = controller.get()
        val scan = getField<ScanCallback>(first, "discovery")
        scan.onScanFailed(ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY)
        assertEquals(6, history.last().snapshot?.coded?.scanError)
        assertEquals(LogEvent.RETRY, history.last().event)
        main.idleFor(Duration.ofMillis(30_499))
        assertNull(getField<CodedLink?>(service, "link"))
        main.idleFor(Duration.ofMillis(1))
        val second = requireNotNull(getField<CodedLink?>(service, "link"))
        assertNotSame(first, second)
        scan.onScanFailed(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)
        assertEquals(Stage.DISCOVERY, Link.inspect?.invoke()?.stage)
        main.idleFor(Duration.ofMillis(88_500))
        getField<ScanCallback>(second, "discovery").onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        assertEquals(2L, history.last().value)
        // The next retry would run at 121s. Setup must end at 120s instead.
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(R.string.fixed_timeout, Link.message)
        main.idleFor(Duration.ofMinutes(3))
        assertEquals(2, history.count { it.event == LogEvent.SEARCH })
        assertNull(Link.provider)
        assertNull(getField<CodedLink?>(service, "link"))
    }

    @Test fun stopCancelsInitialCodedRetryAndUnsupportedScanFailsImmediately() {
        val first = startCodedReceiver()
        getField<ScanCallback>(first, "discovery").onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        assertEquals(Stage.WAITING, Link.inspect?.invoke()?.stage)
        controller.get().onStartCommand(Intent(LinkService.STOP), 0, 2)
        main.idleFor(Duration.ofMinutes(3))
        assertEquals(LogEvent.STOPPED, history.last().event)
        assertEquals(1, history.count { it.event == LogEvent.SEARCH })
        assertNull(Link.provider)

        val next = startCodedReceiver()
        getField<ScanCallback>(next, "discovery").onScanFailed(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)
        assertEquals(LogEvent.FAILED, history.last().event)
        assertEquals(Fault.BT_SCAN, history.last().fault)
        assertNull(Link.provider)
    }

    @Test @Config(shadows = [Routes::class])
    fun fixedCodedDiscoversAgainThenRestoresSameVpnAfterLossAndStopsOnRemoteStop() {
        val first = startCodedReceiver()
        val service = controller.get()
        val session = getField<TunnelSession>(service, "tunnel")
        val tun = TestTun()
        session.attempt().use { it.attach({ tun }) { _, _ -> } }
        getField<ScanCallback>(first, "discovery").onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        assertEquals(1L, history.last().value)
        main.idleFor(Duration.ofSeconds(1))

        // Drive both encrypted WG01 handshakes with a replacement CoC socket.
        fun connect(radio: CodedLink): PeerStream {
            getField<() -> Unit>(radio, "progress")()
            val socket = device.createInsecureL2capChannel(0x81)
            socket.connect()
            getField<(BluetoothSocket) -> Unit>(radio, "ready")(socket)
            return asProvider(Transport.CODED, code)
        }
        val second = requireNotNull(getField<CodedLink?>(service, "link"))
        assertNotSame(first, second)
        connect(second)
        assertEquals(LogEvent.CONNECTED, history.last().event)
        val lost = getField<(Fault, Exception?) -> Unit>(second, "fail")
        lost(Fault.BT_LOST, null)
        assertFalse(tun.closed)
        assertEquals(1L, history.last().value)
        main.idleFor(Duration.ofSeconds(1))
        val third = requireNotNull(getField<CodedLink?>(service, "link"))
        assertNotSame(second, third)
        val peer = connect(third)
        lost(Fault.BT_LOST, null)
        assertEquals(LogEvent.RECOVERED, history.last().event)
        assertEquals(1, Link.recoveries)
        assertSame(session, getField<TunnelSession>(service, "tunnel"))
        assertEquals(listOf(emptyList<Network>(), null), Shadow.extract<Routes>(service).updates)
        peer.output.writeByte(1)
        await { shadowOf(peer.socket as BluetoothSocket).outputStreamSink.available() > 0 }
        assertEquals(2, peer.input.readUnsignedByte())
        peer.output.writeByte(3)
        await { tun.closed }
        main.idleFor(Duration.ofMinutes(3))
        assertNull(Link.provider)
        assertEquals(LogEvent.STOPPED, history.last().event)
    }

    @Test @Config(shadows = [Routes::class])
    fun fixedReceiverKeepsVpnAndRestoresUnboundRouteAfterBluetoothReturns() {
        val first = startCodedReceiver()
        val service = controller.get()
        val session = getField<TunnelSession>(service, "tunnel")
        val routes = Shadow.extract<Routes>(service)
        // Simulate Transfer completing authentication and attaching the VPN.
        fun activate() = ReflectionHelpers.callInstanceMethod<Unit>(service, "connected",
            from(Network::class.java, null), from(Boolean::class.java, true),
            from(Long::class.javaObjectType, 17L))
        fun radio(state: Int) {
            shadowOf(adapter).setState(state)
            app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED))
            main.idle()
        }
        activate()
        val report = requireNotNull(Link.reportProbe)
        report(ProbeResult.OK, 123)
        radio(BluetoothAdapter.STATE_OFF)
        report(ProbeResult.TIMEOUT, 10000)
        assertNull(Link.reportProbe)
        assertEquals(Fault.BT_LOST, history.last().fault)
        assertEquals(Stage.ACTIVE, history.last().snapshot?.stage)
        assertEquals(Stage.WAITING, Link.inspect?.invoke()?.stage)
        assertEquals(R.string.recovering, Link.message)
        assertNull(getField<CodedLink?>(service, "link"))
        assertEquals(emptyList<Network>(), routes.updates.single())
        radio(BluetoothAdapter.STATE_ON)
        assertNotSame(first, requireNotNull(getField<CodedLink?>(service, "link")))
        activate()
        assertSame(session, getField<TunnelSession>(service, "tunnel"))
        assertEquals(R.string.active, Link.message)
        assertEquals(1, Link.recoveries)
        assertEquals(2, routes.updates.size)
        assertNull(routes.updates.last())
        assertEquals(listOf(LogEvent.START, LogEvent.SEARCH, LogEvent.CONNECTED, LogEvent.PROBE_OK,
            LogEvent.PAUSED, LogEvent.RECONNECTING, LogEvent.RECOVERED), history.map { it.event })
        assertTrue(history.all { it.session == history.first().session && it.transport == Transport.CODED })
        assertEquals(123L, history.single { it.event == LogEvent.PROBE_OK }.snapshot?.probeMs)
    }

    @Test @Config(shadows = [Routes::class])
    fun fixedCodedRetriesWaitForAScanSlotWithoutRestartingTheTimeout() {
        startCodedReceiver()
        val service = controller.get()
        ReflectionHelpers.callInstanceMethod<Unit>(service, "connected",
            from(Network::class.java, null), from(Boolean::class.java, true),
            from(Long::class.javaObjectType, 17L))

        // Initial scan and retries at 1, 3, 7 and 15 seconds fill the LE window.
        for (delay in listOf(1L, 2L, 4L, 8L, 10L)) {
            val link = getField<CodedLink>(service, "link")
            getField<(Fault, Exception?) -> Unit>(link, "fail")(Fault.BT_LOST, null)
            assertEquals(delay, history.last().value)
            main.idleFor(Duration.ofSeconds(delay))
        }
        main.idleFor(Duration.ofMillis(5_499))
        assertNull(getField<CodedLink?>(service, "link"))
        main.idleFor(Duration.ofMillis(1))
        assertNotNull(getField<CodedLink?>(service, "link"))
        assertEquals(5, history.count { it.event == LogEvent.RECONNECTING })
        // The 5.5 s wait is part of this attempt's 120 second budget.
        main.idleFor(Duration.ofMillis(114_500))
        assertNull(getField<CodedLink?>(service, "link"))
        assertEquals(LogEvent.RETRY, history.last().event)
        assertEquals(10L, history.last().value)
    }

    @Test fun codedReceiverRecordsLiveDnsTrafficProbeAndRemoteStop() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        intent.putExtra("transport", "CODED")
        start()
        val service = controller.get()
        val link = getField<CodedLink>(service, "link")
        val session = getField<TunnelSession>(service, "tunnel")
        val tun = TestTun()
        session.attempt().use { it.attach({ tun }) { _, _ -> } }

        // Substitute the Bluetooth controller. Exercise both proofs, WG01, the
        // relay ID, VPN pump, quality watch and STOP through the service.
        getField<() -> Unit>(link, "progress")()
        assertEquals(Stage.PATH, Link.inspect?.invoke()?.stage)
        val socket = device.createInsecureL2capChannel(0x81)
        socket.connect()
        getField<(BluetoothSocket) -> Unit>(link, "ready")(socket)
        assertEquals(Stage.TRANSFER, Link.inspect?.invoke()?.stage)
        val raw = shadowOf(socket)
        val peer = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
            true, Transport.CODED, code)
        val fromB = peer.input
        val toB = peer.output
        toB.writeInt(0x57473031)
        toB.writeLong(17)
        toB.flush()
        await { raw.outputStreamSink.available() > 0 }
        assertEquals(1, fromB.readUnsignedByte())
        toB.writeInt(42)
        toB.flush()
        await { Link.message == R.string.active }

        val query = ByteArray(40).apply {
            this[0] = 0x45
            this[3] = 40
            this[9] = 17
            byteArrayOf(8, 8, 8, 8).copyInto(this, 16)
            this[21] = 99
            this[23] = 53
            this[25] = 20
        }
        tun.send(query)
        await { raw.outputStreamSink.available() > 0 }
        assertArrayEquals(query, ByteArray(query.size).also(fromB::readFully))
        main.idleFor(Duration.ofSeconds(8))
        assertEquals(R.string.dns_delay, Link.message)
        val delayed = requireNotNull(history.single { it.event == LogEvent.DNS_SLOW }.snapshot)
        assertEquals(1, delayed.dns?.slow)
        assertEquals(1, delayed.dns?.pending)
        assertEquals(40L, delayed.traffic?.sent)
        assertEquals(8L, delayed.rate?.sent)
        val response = query.copyOf().apply {
            byteArrayOf(8, 8, 8, 8).copyInto(this, 12)
            byteArrayOf(10, 0, 0, 2).copyInto(this, 16)
            this[21] = 53
            this[23] = 99
            this[30] = 0x80.toByte()
        }
        toB.write(response)
        toB.flush()
        await { tun.incoming.isNotEmpty() && Link.inspect?.invoke()?.dns?.pending == 0 }
        main.idle()
        assertEquals(R.string.dns_delay, Link.message)
        main.idleFor(Duration.ofSeconds(5))
        await { Link.message == R.string.active }
        assertArrayEquals(response, tun.incoming.remove())
        val live = requireNotNull(Link.inspect?.invoke())
        assertEquals(Transport.CODED, live.transport)
        assertEquals(true, live.coded?.coordinated)
        assertEquals(40L, live.traffic?.received)
        assertEquals(0, live.dns?.pending)
        assertTrue(live.channels.isEmpty())
        requireNotNull(Link.reportProbe)(ProbeResult.DNS, 210)
        toB.writeByte(3)
        toB.flush()
        await { Link.provider == null }
        assertTrue(tun.closed)
        assertEquals(listOf(LogEvent.START, LogEvent.SEARCH, LogEvent.CONNECTING, LogEvent.CONNECTED,
            LogEvent.DNS_SLOW, LogEvent.DNS_OK, LogEvent.PROBE_FAILED, LogEvent.STOPPED), history.map { it.event })
        assertTrue(history.all { it.transport == Transport.CODED && !it.host })
        assertEquals(ProbeResult.DNS, history.single { it.event == LogEvent.PROBE_FAILED }.snapshot?.probe)
        assertEquals(Fault.REMOTE_STOP, history.last().fault)
        assertEquals(40L, history.last().snapshot?.traffic?.received)
        assertEquals(true, history.last().snapshot?.coded?.coordinated)
        val exported = LogText(app).export(history)
        assertTrue(exported.contains(app.getString(Transport.CODED.label)))
        val stored = app.getSharedPreferences("connection_log", 0).all.toString()
        for (secret in listOf(code, device.address, "8.8.8.8", "10.0.0.2")) {
            assertFalse(exported.contains(secret))
            assertFalse(stored.contains(secret))
        }
    }

    @Test fun silentCodedProviderOffersSameSessionAndKeepsOldRelayUntilReady() {
        val service = controller.get()
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(cm).setNetworkCapabilities(requireNotNull(cm.activeNetwork), caps)
        shadowOf(app).grantPermissions(BLUETOOTH_ADVERTISE)
        intent.putExtra("host", true).putExtra("transport", "AUTO")

        fun listener(field: String = "standbyProvider"): CodedLink? {
            val provider = getField<AutoProvider>(service, field)
            val candidate = getField<Map<Transport, Any>>(provider, "candidates")[Transport.CODED] ?: return null
            return getField<CodedLink>(candidate, "link").also {
                // Substitute the hardware accept while keeping the real candidate and admission gate.
                getField<BluetoothConnector>(it, "connector").close()
            }
        }
        fun authenticate(link: CodedLink, key: String): PeerStream {
            val socket = device.createInsecureL2capChannel(0x81)
            socket.connect()
            getField<(BluetoothSocket) -> Unit>(link, "ready")(socket)
            val raw = shadowOf(socket)
            await { raw.outputStreamSink.available() > 0 }
            return BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
                false, Transport.CODED, key)
        }
        fun PeerStream.sendControl(value: Int) {
            output.writeByte(value)
            output.flush()
        }
        fun PeerStream.readNumber(): Int {
            val raw = shadowOf(socket as BluetoothSocket)
            await { raw.outputStreamSink.available() > 0 }
            return input.readInt()
        }

        ServerSocket(31416, 2, InetAddress.getByName("127.0.0.1")).use { relay ->
            relay.soTimeout = 3000
            start()
            val first = authenticate(requireNotNull(listener("link")), code)
            assertEquals(0x57473033, first.readNumber())
            val window = first.input.readLong()
            assertEquals(6, first.input.readUnsignedByte())
            val token = ByteArray(StandbySession.SIZE).also(first.input::readFully)
            first.sendControl(1)
            relay.accept().use { old ->
                assertEquals("127.0.0.1", old.inetAddress.hostAddress)
                DataOutputStream(old.getOutputStream()).writeInt(42)
                assertEquals(42, first.readNumber())
                first.sendControl(2)
                await { Link.message == R.string.active }
                val task = getField<Transfer>(service, "transfer")
                val wire = getField<PeerWire>(task, "wire")
                fun poll() = ReflectionHelpers.callInstanceMethod<Unit>(service, "checkQuality")
                fun silent() {
                    synchronized(wire) {
                        val clock = getField<() -> Long>(wire, "clock")
                        ReflectionHelpers.setField(wire, "lastReceived", clock() - 51_000)
                        ReflectionHelpers.setField(wire, "unansweredPings", 2)
                    }
                    poll()
                }
                assertNull(listener())
                silent()
                val early = requireNotNull(listener())
                assertEquals(false, Link.standbyFast)
                val key = StandbySession(token).secret(Transport.CODED)
                assertEquals(BluetoothProtocol.serviceId(Transport.CODED, key),
                    getField<ParcelUuid>(early, "service").uuid)
                // Failure to advertise concurrently must not churn listeners.
                getField<(Fault, Exception?) -> Unit>(early, "fail")(Fault.BT_ADVERTISE, null)
                main.idleFor(Duration.ofSeconds(5))
                assertNull(listener())
                assertSame(task, getField<Transfer>(service, "transfer"))
                fun received(pongs: Int) {
                    first.sendControl(2)
                    await { wire.pongs == pongs }
                    poll()
                    assertNull(listener())
                }
                received(1)
                silent()
                val busy = requireNotNull(listener())
                fun resourceFailure(link: CodedLink) {
                    val status = android.bluetooth.le.AdvertisingSetCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS
                    getField<(Fault, Exception?) -> Unit>(link, "fail")(Fault.BT_ADVERTISE,
                        CodedAdvertisingFailure(status))
                }
                resourceFailure(busy)
                main.idleFor(Duration.ofMillis(1_999))
                assertNull(listener())
                main.idleFor(Duration.ofMillis(1))
                val retried = requireNotNull(listener())
                assertNotSame(busy, retried)
                assertEquals(getField<ParcelUuid>(busy, "service"), getField<ParcelUuid>(retried, "service"))
                resourceFailure(retried)
                main.idleFor(Duration.ofSeconds(5))
                assertNull(listener())
                assertSame(task, getField<Transfer>(service, "transfer"))
                received(2)
                silent()
                val cancelled = requireNotNull(listener())
                received(3)
                assertTrue(getField<Boolean>(cancelled, "closed"))
                silent()
                val next = authenticate(requireNotNull(listener()), key)
                assertEquals(0x57473033, next.readNumber())
                assertEquals(window, next.input.readLong())
                assertEquals(6, next.input.readUnsignedByte())
                assertArrayEquals(token, ByteArray(token.size).also(next.input::readFully))
                next.sendControl(1)
                relay.accept().use { fresh ->
                    DataOutputStream(fresh.getOutputStream()).writeInt(43)
                    assertEquals(43, next.readNumber())
                    main.idle()
                    assertSame(task, getField<Transfer>(service, "transfer"))
                    old.soTimeout = 150
                    assertThrows(java.net.SocketTimeoutException::class.java) { old.getInputStream().read() }
                    next.sendControl(2)
                    await { getField<Transfer>(service, "transfer") !== task }
                    old.soTimeout = 3000
                    assertEquals(-1, old.getInputStream().read())
                    assertEquals(Transport.CODED, Link.transport)
                    assertEquals(R.string.active, Link.message)
                    assertNull(listener())
                }
            }
        }
    }

    @Test fun autoStandbyRestartsDiscoveryWithSameCodeAfterRadioReturns() {
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(cm).setNetworkCapabilities(requireNotNull(cm.activeNetwork), caps)
        shadowOf(adapter).setIsLeCodedPhySupported(false)
        shadowOf(app).grantPermissions(BLUETOOTH_ADVERTISE)
        intent.putExtra("host", true).putExtra("transport", "AUTO")
        start()
        assertEquals(setOf(Transport.CLASSIC), Link.offered)
        val service = controller.get()
        val provider = getField<AutoProvider>(service, "link")
        fun radio(state: Int) {
            shadowOf(adapter).setState(state)
            app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED))
            main.idle()
        }
        radio(BluetoothAdapter.STATE_OFF)
        assertEquals(R.string.auto_unavailable, Link.message)
        assertTrue(Link.offered.isEmpty())
        radio(BluetoothAdapter.STATE_ON)
        assertSame(provider, getField<AutoProvider>(service, "link"))
        assertEquals(code, codes.read(true))
        assertEquals(R.string.fixed_waiting, Link.message)
        assertEquals(setOf(Transport.CLASSIC), Link.offered)
        main.idleFor(Duration.ofSeconds(121))
        assertEquals(true, Link.provider)
        assertEquals(R.string.fixed_waiting, Link.message)
        assertSame(provider, getField<AutoProvider>(service, "link"))
    }

    @Test @Config(shadows = [AwareTest.Messages::class])
    fun automaticProviderMovesFromClassicToAwareOnlyOnReceiversConfirmedRequest() =
        automaticProviderMove(dropClassic = false)

    @Test @Config(shadows = [AwareTest.Messages::class])
    fun automaticProviderAcceptsAwareAfterLosingClassicWithoutAControlMessage() =
        automaticProviderMove(dropClassic = true)

    @Test @Config(shadows = [AwareTest.Messages::class])
    fun sleepingProviderRejectsLateWindowAckBeforeOpeningRelay() =
        automaticProviderMove(dropClassic = true, suspendBefore = "ACK")

    @Test @Config(shadows = [AwareTest.Messages::class])
    fun sleepingProviderRejectsLateReadyAndReleasesUnclaimedRelay() =
        automaticProviderMove(dropClassic = true, suspendBefore = "READY")

    private fun automaticProviderMove(dropClassic: Boolean, suspendBefore: String? = null) {
        val service = controller.get()
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(cm).setNetworkCapabilities(requireNotNull(cm.activeNetwork), caps)
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, false)
        }
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        val wifi = shadowOf(manager)
        fun prepareAware() {
            wifi.setAvailable(true)
            wifi.setSessionDetached(true)
            wifi.setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1))
            wifi.setDiscoverySessionToPublish(ShadowWifiAwareManager.newPublishDiscoverySession(manager, 1, 2))
        }
        fun <T> candidate(field: String, method: Transport): T {
            val auto = getField<AutoProvider>(service, field)
            return getField(getField<Map<Transport, Any>>(auto, "candidates").getValue(method), "link")
        }
        prepareAware()
        shadowOf(app).grantPermissions(BLUETOOTH_ADVERTISE, NEARBY_WIFI_DEVICES)
        ServerSocket(31416, 1, InetAddress.getByName("127.0.0.1")).use { relay ->
            relay.soTimeout = 3000
            intent.putExtra("host", true).putExtra("transport", "AUTO")
            start()
            main.idle()
            assertEquals(Transport.AUTO, Link.transport)
            assertEquals(setOf(Transport.CLASSIC, Transport.AWARE), Link.offered)
            assertEquals(code, codes.read(true))
            val classic = candidate<ClassicLink>("link", Transport.CLASSIC)
            val connector = getField<BluetoothConnector>(classic, "connector")
            fun server() = synchronized(connector) { getField<BluetoothServerSocket?>(connector, "pending") }
            await { server() != null }
            val socket = shadowOf(requireNotNull(server())).deviceConnected(device)
            val raw = shadowOf(socket)
            await { raw.outputStreamSink.available() > 0 }
            val peer = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
                false, Transport.CLASSIC, code)
            assertEquals(0x57473033, peer.input.readInt())
            val window = peer.input.readLong()
            assertEquals(3, peer.input.readUnsignedByte())
            val token = ByteArray(StandbySession.SIZE).also(peer.input::readFully)
            peer.output.writeByte(1)
            relay.accept().use { oldRelay ->
                assertEquals("127.0.0.1", oldRelay.inetAddress.hostAddress)
                DataOutputStream(oldRelay.getOutputStream()).writeInt(12)
                assertEquals(12, peer.input.readInt())
                peer.output.writeByte(2)
                await { Link.message == R.string.active }
                assertEquals(Transport.CLASSIC, Link.transport)
                assertEquals(false, Link.standbyFast)
                if (!dropClassic) {
                    peer.output.writeByte(7)
                    await { Link.standbyFast == true }
                    main.idleFor(Duration.ofSeconds(35))
                    assertEquals(false, Link.standbyFast)
                }
                // From here B sends nothing over Classic, not even a warm-up hint.
                // The unused radio can disappear and return without ending Classic.
                wifi.setAvailable(false)
                app.sendBroadcast(Intent(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED))
                main.idle()
                assertEquals(R.string.active, Link.message)
                assertEquals(Transport.CLASSIC, Link.transport)
                assertFalse(Transport.AWARE in Link.offered)
                prepareAware()
                app.sendBroadcast(Intent(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED))
                main.idle()
                val next = candidate<AwareLink>("standbyProvider", Transport.AWARE)
                if (dropClassic) {
                    raw.inputStreamFeeder.close()
                    await { Link.message == R.string.direct_recovery }
                    assertEquals(true, Link.standbyFast)
                    assertSame(next, candidate<AwareLink>("standbyProvider", Transport.AWARE))
                    assertNotNull(candidate<ClassicLink>("standbyProvider", Transport.CLASSIC))
                }
                val key = StandbySession(token).secret(Transport.AWARE)
                assertEquals(key, getField<String>(next, "code"))
                assertEquals(code, codes.read(true))
                val address = InetAddress.getByName("::1") as Inet6Address
                ReflectionHelpers.setField(next, "enhanced", true)
                getField<() -> Unit>(next, "progress")()
                getField<(Network, Inet6Address, Inet6Address) -> Unit>(next, "ready")(
                    requireNotNull(cm.activeNetwork), address, address)
                var opened: Socket? = null
                await {
                    opened = runCatching { Socket(address, DATA_PORT) }.getOrNull()
                    opened != null
                }
                requireNotNull(opened).use { tcp ->
                    tcp.soTimeout = 3000
                    val aware = PeerStream(tcp)
                    assertEquals(0x57473033, aware.input.readInt())
                    assertEquals(window, aware.input.readLong())
                    assertEquals(3, aware.input.readUnsignedByte())
                    assertArrayEquals(token, ByteArray(StandbySession.SIZE).also(aware.input::readFully))
                    if (suspendBefore == "ACK") {
                        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(90))
                        aware.output.writeByte(1)
                        await { Link.message == R.string.fixed_restarting }
                        relay.soTimeout = 150
                        assertThrows(java.net.SocketTimeoutException::class.java) { relay.accept().close() }
                        assertNull(getField<StandbySession?>(service, "direct"))
                        return
                    }
                    aware.output.writeByte(1)
                    relay.accept().use { client ->
                        // An Aware path chosen by AUTO can still move back to Bluetooth.
                        assertEquals("127.0.0.1", client.inetAddress.hostAddress)
                        DataOutputStream(client.getOutputStream()).writeInt(13)
                        assertEquals(13, aware.input.readInt())
                        main.idle()
                        // Admission and the new relay ID do not prove B has attached its VPN.
                        assertEquals(Transport.CLASSIC, Link.transport)
                        if (!dropClassic) {
                            oldRelay.soTimeout = 150
                            assertThrows(java.net.SocketTimeoutException::class.java) { oldRelay.getInputStream().read() }
                        }
                        if (suspendBefore == "READY") {
                            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(90))
                            aware.output.writeByte(2)
                            await { Link.message == R.string.fixed_restarting }
                            client.soTimeout = 3000
                            assertEquals(-1, client.getInputStream().read())
                            assertNull(getField<StandbySession?>(service, "direct"))
                            assertTrue(history.none { it.event == LogEvent.SWITCHED })
                            return
                        }
                        aware.output.writeByte(2)
                        await { Link.message == R.string.active && Link.transport == Transport.AWARE }
                        oldRelay.soTimeout = 3000
                        assertEquals(-1, oldRelay.getInputStream().read())
                        assertEquals(LogEvent.SWITCHED, history.last().event)
                        assertTrue(history.all { it.session == history.first().session && it.host })
                        assertFalse(LogText(app).export(history).contains(key))
                        controller.get().onStartCommand(Intent(LinkService.STOP), 0, 2)
                        assertEquals(3, aware.input.readUnsignedByte())
                        main.idleFor(Duration.ofMillis(301))
                        assertNull(Link.provider)
                        assertTrue(Link.offered.isEmpty())
                    }
                }
            }
        }
    }

    @Test fun providerAuthenticatesUnbondedRfcommBeforeTheOriginalRelayHandshake() {
        withClassicProvider(companion = false) {
            val live = requireNotNull(Link.inspect?.invoke())
            assertEquals(Transport.CLASSIC, live.transport)
            assertEquals(Route.CELLULAR, live.route)
            assertEquals(0L, live.traffic?.sent)
            assertEquals(0L, live.traffic?.received)
            assertTrue(live.channels.isEmpty())
            requireNotNull(Link.reportProbe)(ProbeResult.OK, 107)
            main.idleFor(Duration.ofSeconds(21))
            assertEquals(R.string.active, Link.message)
        }
        assertTrue(history.all { it.host && it.transport == Transport.CLASSIC })
        assertEquals(listOf(LogEvent.START, LogEvent.STANDBY, LogEvent.CONNECTING, LogEvent.CONNECTED,
            LogEvent.PROBE_OK, LogEvent.STOPPED), history.map { it.event })
        assertEquals(107L, history.single { it.event == LogEvent.PROBE_OK }.snapshot?.probeMs)
    }

    @Test @Config(shadows = [Routes::class, AwareTest.Messages::class])
    fun providerOpensCompanionOnlyOnEncryptedRequestAndStopsItWithClassic() {
        app.getSharedPreferences("choices", 0).edit().putBoolean("bt_app_network", true).apply()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        shadowOf(app).grantPermissions(NEARBY_WIFI_DEVICES)
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        shadowOf(manager).apply {
            setAvailable(true)
            setSessionDetached(true)
            setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1))
            setDiscoverySessionToPublish(ShadowWifiAwareManager.newPublishDiscoverySession(manager, 1, 2))
        }
        val service = controller.get()
        val routes = Shadow.extract<Routes>(service)
        lateinit var channel: BluetoothCompanion
        withClassicProvider(companion = true) { peer ->
            val key = requireNotNull(peer.companionCode)
            val transfer = getField<Transfer>(service, "transfer")
            assertNull(getField<BluetoothCompanion?>(service, "controlLink"))
            peer.output.writeByte(9)
            await { getField<BluetoothCompanion?>(service, "controlLink") != null }
            channel = getField(service, "controlLink")
            val aware = getField<AwareLink>(channel, "aware")
            assertTrue(getField<Boolean>(aware, "host"))
            assertEquals(key, getField<String>(aware, "code"))
            // Simulate the companion's successful peer check, leaving the
            // authenticated Bluetooth stream open for both PING and STOP.
            val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
            getField<(Network) -> Unit>(channel, "ready")(requireNotNull(cm.activeNetwork))
            assertEquals(CompanionState.ACTIVE, getField<CompanionState>(service, "controlState"))
            assertSame(transfer, getField<Transfer>(service, "transfer"))
            assertEquals(Transport.CLASSIC, Link.transport)
            peer.output.writeByte(1)
            await { shadowOf(peer.socket as BluetoothSocket).outputStreamSink.available() > 0 }
            assertEquals(2, peer.input.readUnsignedByte())
        }
        assertTrue(getField<Boolean>(channel, "closed"))
        assertNull(getField<BluetoothCompanion?>(service, "controlLink"))
        assertTrue(routes.updates.isEmpty())
    }

    private fun withClassicProvider(companion: Boolean, connected: (PeerStream) -> Unit) {
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(cm).setNetworkCapabilities(requireNotNull(cm.activeNetwork), caps)
        ServerSocket(31416, 1, InetAddress.getByName("127.0.0.1")).use { relay ->
            relay.soTimeout = 3000
            shadowOf(app).grantPermissions(BLUETOOTH_ADVERTISE)
            intent.putExtra("host", true)
            start()
            assertEquals(code, codes.read(true))
            val classic = getField<ClassicLink>(controller.get(), "link")
            val connector = getField<BluetoothConnector>(classic, "connector")
            fun server() = synchronized(connector) { getField<BluetoothServerSocket?>(connector, "pending") }
            await { server() != null }
            val socket = shadowOf(requireNotNull(server())).deviceConnected(device)
            await { Link.message == R.string.connecting }
            val raw = shadowOf(socket)
            val peer = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
                false, Transport.CLASSIC, code, companion = companion)
            val fromA = peer.input
            val toA = peer.output
            assertEquals(0x57473031, fromA.readInt())
            fromA.readLong()
            toA.write(1)
            toA.flush()
            relay.accept().use { client ->
                DataOutputStream(client.getOutputStream()).writeInt(42)
                await { Link.message == R.string.active }
                assertEquals(42, fromA.readInt())
                connected(peer)
                controller.get().onStartCommand(Intent(LinkService.STOP), 0, 2)
                await { raw.outputStreamSink.available() > 0 }
                assertEquals(3, fromA.read())
                main.idleFor(Duration.ofMillis(301))
                assertNull(Link.provider)
                assertEquals(code, codes.read(true))
            }
        }
    }

    @Test @Config(shadows = [Routes::class])
    fun cancelLegacyBeforeAckFollowsOnlyTheOriginalMethodEvenWhenAckIsLate() {
        val tun = TestTun()
        val peer = classicSession(tun)
        requireNotNull(Link.switchTransport)(Transport.CODED)
        await { shadowOf(peer.socket as BluetoothSocket).outputStreamSink.available() > 0 }
        assertEquals(4, peer.input.readUnsignedByte())
        assertEquals(4, peer.input.readUnsignedByte())
        requireNotNull(Link.cancelSwitch)()
        assertNull(Link.cancelSwitch)
        assertFalse(tun.closed)
        peer.output.write(byteArrayOf(5, 4))
        await { Link.message == R.string.switching }
        main.idleFor(Duration.ofMillis(610))
        await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
        assertEquals(Transport.CLASSIC, Link.transport)
        val key = TransportSwitch(Transport.CLASSIC, Transport.CODED, code, 17).secret
        asProvider(Transport.CLASSIC, key, 6)
        assertEquals(1, history.count { it.event == LogEvent.SWITCH_CANCELLED })
        assertTrue(history.none { it.event == LogEvent.SWITCH_FAILED || it.event == LogEvent.SWITCHED })
        assertEquals(LogEvent.RECOVERED, history.last().event)
        assertNotNull(Link.switchTransport)
    }

    @Test @Config(shadows = [Routes::class])
    fun cancelLegacyDiscoveryRestoresClassicAndDoesNotReleaseTunnel() {
        val tun = TestTun()
        requestLongRange(classicSession(tun), 5)
        await { Link.message == R.string.switching }
        main.idleFor(Duration.ofMillis(610))
        assertEquals(Transport.CODED, Link.transport)
        requireNotNull(Link.cancelSwitch)()
        await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
        assertNull(Link.cancelSwitch)
        assertEquals(Transport.CLASSIC, Link.transport)
        val key = TransportSwitch(Transport.CLASSIC, Transport.CODED, code, 17).secret
        asProvider(Transport.CLASSIC, key, 6)
        assertTrue(history.any { it.event == LogEvent.SWITCH_CANCELLED })
        assertTrue(history.none { it.event == LogEvent.SWITCH_FAILED })
        assertFalse(tun.closed)
    }

    @Test fun disablingSavedClassicOnTheLaunchRequestForcesAFreshInquiry() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        val memory = ClassicMemory(app, codes)
        memory.save(code, device)
        assertTrue(memory.useSaved)
        intent.putExtra("savedClassic", false)
        start()
        main.idle()
        assertTrue(adapter.isDiscovering)
        assertNull(getField<ClassicLink>(controller.get(), "link").provider)
        assertEquals(device, memory.load(code))
    }

    @Test fun fixedReceiverTriesStoredAuthenticatedAddressThenProvesTheCodeAgain() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        ClassicMemory(app, codes).save(code, device)
        val service = controller.get()
        start()
        val session = getField<TunnelSession>(service, "tunnel")
        val tun = TestTun()
        // Attach the simulated TUN before dispatching the socket callback.
        session.attempt().use { it.attach({ tun }) { _, _ -> } }
        await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
        assertNull(getField<BluetoothDevice?>(service, "classicProvider"))
        assertFalse(adapter.isDiscovering)
        assertEquals(0, shadowOf(device).fetchUuidsWithSdpCount)
        val peer = asProvider(Transport.CLASSIC, code)
        assertEquals(device, getField<BluetoothDevice?>(service, "classicProvider"))
        val stats = requireNotNull(history.last().snapshot?.classic)
        assertTrue(stats.remembered)
        assertEquals(1, stats.dials)
        assertFalse(LogText(app).export(history).contains(device.address))
        peer.output.writeByte(3)
        await { Link.provider == null }
    }

    @Test @Config(shadows = [Routes::class, ClassicBeaconTest.Radio::class])
    fun reverseFirstConnectionAdmitsOnlyAfterTheProviderProofAndRelay() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE)
        ReflectionHelpers.setField(shadowOf(adapter), "scanMode", BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        start()
        val service = controller.get()
        val session = getField<TunnelSession>(service, "tunnel")
        val tun = TestTun()
        session.attempt().use { it.attach({ tun }) { _, _ -> } }
        val radio = Shadow.extract<ClassicBeaconTest.Radio>(requireNotNull(adapter.bluetoothLeAdvertiser))
        main.idleFor(Duration.ofSeconds(19))
        await { radio.starts > 0 }
        radio.callback.onStartSuccess(radio.settings)
        assertFalse(adapter.isDiscovering)
        val listener = getField<BluetoothConnector>(getField<ClassicLink>(service, "link"), "reverseListener")
        val server = synchronized(listener) { getField<BluetoothServerSocket>(listener, "pending") }
        shadowOf(server).deviceConnected(device)
        await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
        assertNull(getField<BluetoothDevice?>(service, "classicProvider"))
        val peer = asProvider(Transport.CLASSIC, code)
        assertEquals(device, getField<BluetoothDevice?>(service, "classicProvider"))
        val stats = requireNotNull(history.last().snapshot?.classic)
        assertTrue(stats.reverse)
        assertTrue(stats.reverseReady)
        assertEquals(0, stats.found)
        assertEquals(0, stats.queried)
        assertEquals(0, stats.dials)
        assertEquals(1, radio.stops)
        assertFalse(tun.closed)
        peer.output.writeByte(3)
        await { Link.provider == null }
    }
}
