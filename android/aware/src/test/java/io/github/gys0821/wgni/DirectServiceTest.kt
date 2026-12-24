package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.WifiAwareManager
import org.robolectric.shadows.ShadowWifiAwareManager
import android.os.Looper
import android.os.ParcelUuid
import java.io.Closeable
import java.time.Duration
import java.util.concurrent.CompletableFuture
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.util.ReflectionHelpers.getField
import org.robolectric.util.ReflectionHelpers.callConstructor
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import org.robolectric.util.ReflectionHelpers.setField

// B uses the real WG03 handshake and packet pump. Only the Android radios,
// provider endpoint and VPN descriptor are substituted.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [BluetoothServiceTest.Routes::class, CodedLinkTest.Radio::class, AwareTest.Messages::class])
class DirectServiceTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val device = adapter.getRemoteDevice("22:33:44:55:66:77")
    private val code = PairCode.generate()
    private val storageKey = KeyGenerator.getInstance("AES").generateKey()
    private val codes = FixedCodes(app) { storageKey }
    private var session = StandbySession()
    private var offered = 6
    private var allowCompanion = false
    private val tun = TestTun()
    private val intent = Intent(app, LinkService::class.java)
        .putExtra("transport", "CLASSIC")
    private val controller = Robolectric.buildService(LinkService::class.java, intent)
    private val service get() = controller.get()
    private val history get() = ConnectionLog(app).entries().asReversed()
    private val routes get() = Shadow.extract<BluetoothServiceTest.Routes>(service).updates

    @Before fun prepare() {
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
        codes.save(false, code)
        setField(service, "codes", codes)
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

    private fun PeerStream.control(): Int {
        // READY and the first coding hint may arrive in a single socket
        // read. Wait for the decrypted byte while pumping Android callbacks.
        val next = CompletableFuture.supplyAsync { input.readUnsignedByte() }
        await { next.isDone }
        return next.get()
    }

    private fun offerWindow(socket: BluetoothSocket, method: Transport, key: String): PeerStream {
        val raw = shadowOf(socket)
        await { raw.outputStreamSink.available() > 0 }
        val peer = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
            true, method, key, companion = allowCompanion)
        peer.output.apply {
            writeInt(0x57473033)
            writeLong(17)
            writeByte(offered)
            write(session.bytes())
            flush()
        }
        return peer
    }

    private fun handshake(socket: BluetoothSocket, method: Transport, key: String, moveBytes: Long? = null): PeerStream {
        val peer = offerWindow(socket, method, key)
        if (moveBytes == null) {
            assertEquals(1, peer.control()) // WINDOW_ACK on this radio.
        } else {
            assertEquals(10, peer.control()) // MOVE on the new radio only.
            assertEquals(42, peer.input.readInt())
            assertEquals(0L, peer.input.readLong())
            peer.output.writeByte(11)
            peer.output.writeLong(moveBytes)
            peer.output.flush()
            val sent = CompletableFuture.supplyAsync { peer.input.readLong() }
            await { sent.isDone }
            assertEquals(0L, sent.get().toLong())
            assertEquals(13, peer.control())
        }
        peer.output.writeInt(42)
        peer.output.flush()
        assertEquals(2, peer.control()) // WINDOW_READY only after TUN attachment.
        await { Link.message == R.string.active && Link.transport == method }
        return peer
    }

    private fun classic(): PeerStream {
        service.onStartCommand(intent, 0, 1)
        getField<TunnelSession>(service, "tunnel").attempt().use { it.attach({ tun }) { _, _ -> } }
        shadowOf(device).setFetchUuidsWithSdpResult(true)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_FOUND).putExtra(BluetoothDevice.EXTRA_DEVICE, device))
        main.idle()
        adapter.cancelDiscovery()
        app.sendBroadcast(Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED))
        main.idle()
        val id = BluetoothProtocol.serviceId(Transport.CLASSIC, code)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_UUID).putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_UUID, arrayOf(ParcelUuid(id))))
        await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
        val task = getField<Transfer>(service, "transfer")
        val socket = synchronized(task) {
            getField<List<Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
        }
        val peer = handshake(socket, Transport.CLASSIC, code)
        assertEquals(LogEvent.CONNECTED, history.last().event)
        assertEquals(WireMethods.decode(offered), Link.switchOptions)
        assertNotNull(Link.switchTransport)
        return peer
    }

    private fun ping(peer: PeerStream) {
        peer.output.writeByte(1)
        peer.output.flush()
        // An optional BOOST hint has no acknowledgement. No WG02 request
        // or response is exchanged on this connection.
        var signal = peer.control()
        while (signal == 7) signal = peer.control()
        assertEquals(2, signal)
    }

    private fun lose(peer: PeerStream) {
        shadowOf(peer.socket as BluetoothSocket).inputStreamFeeder.close()
        await { Link.message == R.string.direct_recovery }
        assertFalse(tun.closed)
        assertNotNull(Link.switchTransport)
        assertEquals(emptyList<Network>(), routes.single())
    }

    private fun selectCoded(): CodedLink {
        requireNotNull(Link.switchTransport)(Transport.CODED)
        assertEquals(R.string.direct_switching, Link.message)
        assertEquals(Transport.CLASSIC, Link.transport)
        assertNull(Link.switchTransport)
        return currentCoded()
    }

    private fun currentCoded(): CodedLink {
        val move = getField<Any>(service, "receiverMove")
        val radio = getField<DirectReceiver>(move, "radio")
        assertEquals(Transport.CODED, radio.method)
        return getField(radio, "link")
    }

    private fun codedSocket(link: CodedLink): BluetoothSocket {
        val socket = device.createInsecureL2capChannel(0x81)
        socket.connect()
        getField<() -> Unit>(link, "progress")()
        getField<(BluetoothSocket) -> Unit>(link, "ready")(socket)
        return socket
    }

    private fun connectCoded(link: CodedLink, moveBytes: Long? = null) =
        handshake(codedSocket(link), Transport.CODED, session.secret(Transport.CODED), moveBytes)

    private fun deliverPacket(peer: PeerStream) {
        val packet = ByteArray(28).apply { this[0] = 0x45; this[3] = 28; this[9] = 17; this[25] = 8 }
        peer.output.write(packet)
        peer.output.flush()
        await { tun.incoming.isNotEmpty() }
        assertArrayEquals(packet, tun.incoming.remove())
    }

    private fun completeCoded(link: CodedLink) {
        val tunnel = getField<TunnelSession>(service, "tunnel")
        val peer = connectCoded(link)
        assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
        assertEquals(LogEvent.SWITCHED, history.last().event)
        assertEquals(Transport.CODED, history.last().transport)
        assertTrue(history.all { it.session == history.first().session })
        assertTrue(history.any { it.event == LogEvent.DIRECT_REQUEST && it.transport == Transport.CODED })
        assertFalse(LogText(app).export(history).contains(session.secret(Transport.CODED)))
        assertFalse(tun.closed)
        deliverPacket(peer)
        main.idleFor(Duration.ofSeconds(91))
        assertEquals(R.string.active, Link.message)
        assertEquals(Transport.CODED, Link.transport)
    }

    @Test fun manualSwitchWithMovableTokenDrainsClassicBeforeChangingTheVpnRoute() {
        session = StandbySession.movable()
        val original = classic()
        deliverPacket(original)
        val link = selectCoded()
        ping(original)
        assertTrue(routes.isEmpty())
        val peer = connectCoded(link, moveBytes = 28L)
        assertTrue(getField<Transfer>(service, "transfer").sample().relayReused)
        assertNull(routes.single())
        assertEquals(LogEvent.SWITCHED, history.last().event)
        assertFalse(tun.closed)
        deliverPacket(peer)
    }

    @Test fun failedAuthenticationDoesNotSpendTheMoveOnTheNextCandidate() {
        session = StandbySession.movable()
        val original = classic()
        deliverPacket(original)
        val socket = codedSocket(selectCoded())
        await { shadowOf(socket).outputStreamSink.available() > 0 }
        shadowOf(socket).inputStreamFeeder.close()
        await { getField<Any?>(service, "receiverMove") == null }
        ping(original)
        assertTrue(routes.isEmpty())
        main.idleFor(Duration.ofMillis(6_500))
        val peer = connectCoded(currentCoded(), moveBytes = 28L)
        assertTrue(getField<Transfer>(service, "transfer").sample().relayReused)
        deliverPacket(peer)
    }

    @Test fun failureAfterMoveWasWrittenDoesNotStartAnotherDrain() {
        session = StandbySession.movable()
        val original = classic()
        val socket = codedSocket(selectCoded())
        val candidate = offerWindow(socket, Transport.CODED, session.secret(Transport.CODED))
        assertEquals(10, candidate.control())
        shadowOf(socket).inputStreamFeeder.close()
        await { getField<Any?>(service, "receiverMove") == null }
        ping(original)
        assertTrue(routes.isEmpty())
        main.idleFor(Duration.ofMillis(6_500))
        val peer = connectCoded(currentCoded()) // WINDOW_ACK, no second MOVE
        assertFalse(getField<Transfer>(service, "transfer").sample().relayReused)
        deliverPacket(peer)
    }

    @Test fun moveWithoutTimeForReadyDoesNotCommitTheVpnRoute() {
        session = StandbySession.movable()
        val original = classic()
        val originalTask = getField<Transfer>(service, "transfer")
        val socket = codedSocket(selectCoded())
        val provider = offerWindow(socket, Transport.CODED, session.secret(Transport.CODED))
        assertEquals(10, provider.control())
        assertEquals(42, provider.input.readInt())
        assertEquals(0L, provider.input.readLong())
        provider.output.writeByte(11)
        provider.output.writeLong(0L)
        provider.output.flush()
        assertEquals(0L, provider.input.readLong())
        assertEquals(13, provider.control())
        // The candidate's ID arrives with less than a second left for READY.
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(7_100))
        provider.output.writeInt(42)
        provider.output.flush()
        await { getField<Any?>(service, "receiverMove") == null }
        assertTrue(routes.isEmpty())
        assertSame(originalTask, getField<Transfer>(service, "transfer"))
        ping(original)
        deliverPacket(original)
        requireNotNull(Link.cancelSwitch)()
    }

    @Test fun liveReceiverKeepsClassicUntilCodedIsReadyWithoutOldPathAck() {
        val peer = classic()
        val stale = getField<(Fault, Exception?) -> Unit>(getField<ClassicLink>(service, "link"), "fail")
        val link = selectCoded()
        ping(peer)
        assertTrue(routes.isEmpty())
        completeCoded(link)
        assertNull(routes.single())
        val current = requireNotNull(Link.switchTransport)
        stale(Fault.BT_LOST, null)
        assertSame(current, Link.switchTransport)
        assertEquals(R.string.active, Link.message)
    }

    @Test fun switchingToCodedRequestsOnlyLongRangeOnTheSameVpn() {
        classic()
        val tunnel = getField<TunnelSession>(service, "tunnel")
        val link = selectCoded()
        // Supply a discovered peer and successful PHY read on the selected
        // WG03 candidate. Exercise the actual CoC, authentication and poll.
        val observer = getField<BluetoothGattCallback>(link, "observer")
        val gatt = requireNotNull(device.connectGatt(app, false, observer))
        setField(link, "gatt", gatt)
        setField(link, "psm", 0x81)
        getField<() -> Unit>(link, "progress")()
        observer.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        observer.onPhyRead(gatt, BluetoothDevice.PHY_LE_CODED, BluetoothDevice.PHY_LE_CODED, 0)
        observer.onMtuChanged(gatt, 247, 0)
        val move = getField<Any>(service, "receiverMove")
        await { getField<Transfer?>(move, "task") != null }
        val task = getField<Transfer>(move, "task")
        val socket = synchronized(task) {
            getField<List<Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
        }
        val peer = handshake(socket, Transport.CODED, session.secret(Transport.CODED))
        fun expectCoding(value: Int) {
            assertEquals(8, peer.control())
            assertEquals(value, peer.input.readUnsignedByte())
            val stats = requireNotNull(Link.inspect?.invoke()?.coded)
            assertEquals(value, stats.coding)
            assertTrue(stats.coordinated)
            assertEquals(247, stats.mtu)
            assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
            assertFalse(tun.closed)
        }
        expectCoding(8)
        fun signal(rssi: Int) {
            observer.onReadRemoteRssi(gatt, rssi, 0)
            main.idleFor(Duration.ofSeconds(5))
        }
        repeat(2) { signal(-90) }
        repeat(7) { signal(-55) }
        val stats = requireNotNull(Link.inspect?.invoke()?.coded)
        assertEquals(8, stats.coding)
        assertEquals(CodingReason.RANGE, stats.reason)
        assertEquals(0, stats.changes)
        assertNull(stats.high)
        assertTrue(history.none { it.event == LogEvent.CODED_TUNING })
        assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
        assertFalse(tun.closed)
        ping(peer)
    }

    private fun startCodedWithSavedClassic(): PeerStream {
        val memory = ClassicMemory(app, codes)
        memory.add("AA:BB:CC:DD:EE:FF", "Other")
        memory.add(device.address, "Test provider")
        intent.putExtra("transport", "CODED")
        service.onStartCommand(intent, 0, 1)
        getField<TunnelSession>(service, "tunnel").attempt().use { it.attach({ tun }) { _, _ -> } }
        val link = getField<CodedLink>(service, "link")
        val socket = device.createInsecureL2capChannel(0x81)
        socket.connect()
        getField<() -> Unit>(link, "progress")()
        getField<(BluetoothSocket) -> Unit>(link, "ready")(socket)
        return handshake(socket, Transport.CODED, code)
    }

    @Test fun receiverAutoSwitchAuthenticatesSelectedClassicPeerAndKeepsVpnAfterCodedLoss() {
        app.getSharedPreferences("choices", 0).edit().putBoolean(RECEIVER_AUTO_SWITCH, true).apply()
        val peer = startCodedWithSavedClassic()
        val tunnel = getField<TunnelSession>(service, "tunnel")
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(history.none { it.event == LogEvent.AUTO_SWITCH })
        lose(peer)
        main.idleFor(Duration.ofMillis(7999))
        assertNull(Link.cancelSwitch)
        main.idleFor(Duration.ofMillis(1))
        assertEquals(Transport.CLASSIC, Link.inspect?.invoke()?.switchTarget)
        assertEquals(Transport.CODED, Link.transport)
        assertNotNull(Link.cancelSwitch)
        val move = getField<Any>(service, "receiverMove")
        val radio = getField<DirectReceiver>(move, "radio")
        assertEquals(device, radio.provider)
        assertTrue(requireNotNull(radio.classicStats).remembered)
        await { getField<Transfer?>(move, "task") != null }
        val task = getField<Transfer>(move, "task")
        val socket = synchronized(task) {
            getField<List<Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
        }
        val next = handshake(socket, Transport.CLASSIC, session.secret(Transport.CLASSIC))
        assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
        assertEquals(listOf(emptyList<Network>(), null), routes)
        assertEquals(Transport.CLASSIC, history.single { it.event == LogEvent.AUTO_SWITCH }.transport)
        assertEquals(LogEvent.SWITCHED, history.last().event)
        assertNull(Link.cancelSwitch)
        deliverPacket(next)
        main.idleFor(Duration.ofSeconds(91))
        assertFalse(tun.closed)
        assertEquals(R.string.active, Link.message)
        val export = LogText(app).export(history)
        assertFalse(export.contains(device.address))
        assertFalse(export.contains("Test provider"))
    }

    private fun beginCodedRecovery(): CodedLink {
        app.getSharedPreferences("choices", 0).edit().putBoolean(RECEIVER_AUTO_SWITCH, true).apply()
        lose(startCodedWithSavedClassic())
        main.idleFor(Duration.ofSeconds(7))
        val link = currentCoded()
        getField<() -> Unit>(link, "progress")() // GATT starts just before the automatic switch.
        return link
    }

    @Test fun automaticSwitchAllowsCodedPathToFinishAfterTheDiscoveryCutoff() {
        val link = beginCodedRecovery()
        val observer = getField<BluetoothGattCallback>(link, "observer")
        val gatt = requireNotNull(device.connectGatt(app, false, observer))
        setField(link, "gatt", gatt)
        setField(link, "psm", 0x81)
        main.idleFor(Duration.ofSeconds(14))
        assertNull(Link.cancelSwitch)
        observer.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        main.idleFor(Duration.ofSeconds(9))
        assertNull(Link.cancelSwitch)
        assertSame(link, currentCoded())
        observer.onPhyRead(gatt, BluetoothDevice.PHY_LE_CODED, BluetoothDevice.PHY_LE_CODED, 0)
        val move = getField<Any>(service, "receiverMove")
        await { getField<Transfer?>(move, "task") != null }
        val task = getField<Transfer>(move, "task")
        val socket = synchronized(task) {
            getField<List<Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
        }
        val peer = handshake(socket, Transport.CODED, session.secret(Transport.CODED))
        main.idleFor(Duration.ofSeconds(91))
        assertTrue(history.none { it.event == LogEvent.AUTO_SWITCH })
        assertEquals(1, Link.recoveries)
        deliverPacket(peer)
    }

    @Test fun stalledCodedPathStillAllowsClassicWithinTheOriginalRecoveryDeadline() {
        val link = beginCodedRecovery()
        main.idleFor(Duration.ofMillis(CodedPolicy.GATT_TIMEOUT_MS - 1))
        getField<() -> Unit>(link, "progress")() // Duplicate progress does not restart the grace period.
        assertNull(Link.cancelSwitch)
        main.idleFor(Duration.ofMillis(1))
        assertEquals(Transport.CLASSIC, Link.inspect?.invoke()?.switchTarget)
        assertEquals(Transport.CLASSIC, history.single { it.event == LogEvent.AUTO_SWITCH }.transport)
        main.idleFor(Duration.ofSeconds(68))
        assertEquals(R.string.recovering, Link.message)
        assertNull(Link.switchTransport)
        assertFalse(tun.closed)
    }

    @Test fun receiverAutoSwitchSkipsDeniedAndUnofferedAlternatives() {
        app.getSharedPreferences("choices", 0).edit().putBoolean(RECEIVER_AUTO_SWITCH, true).apply()
        enableAware() // A offers only Classic and Coded.
        val peer = startCodedWithSavedClassic()
        shadowOf(app).denyPermissions(BLUETOOTH_SCAN)
        shadowOf(peer.socket as BluetoothSocket).inputStreamFeeder.close()
        await { Link.message == R.string.direct_recovery }
        main.idleFor(Duration.ofSeconds(11))
        assertTrue(history.none { it.event == LogEvent.AUTO_SWITCH })
        assertNull(getField<Any?>(service, "receiverMove"))
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN)
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(Transport.CLASSIC, Link.inspect?.invoke()?.switchTarget)
        requireNotNull(Link.cancelSwitch)()
        main.idleFor(Duration.ofSeconds(60))
        assertEquals(1, history.count { it.event == LogEvent.AUTO_SWITCH })
        assertNull(Link.cancelSwitch)
        assertNotNull(Link.switchTransport)
        assertEquals(Transport.CODED, Link.transport)
    }

    @Test fun manualChoiceDuringAutoRecoveryTakesPriorityAndCancelStopsAutomaticAttempts() {
        app.getSharedPreferences("choices", 0).edit().putBoolean(RECEIVER_AUTO_SWITCH, true).apply()
        lose(startCodedWithSavedClassic())
        requireNotNull(Link.switchTransport)(Transport.CLASSIC)
        requireNotNull(Link.cancelSwitch)()
        main.idleFor(Duration.ofSeconds(89))
        assertTrue(history.none { it.event == LogEvent.AUTO_SWITCH })
        assertFalse(tun.closed)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(R.string.recovering, Link.message)
        assertNull(Link.switchTransport)
        assertEquals(LogEvent.RETRY, history.last().event)
    }

    @Test fun autoSwitchLeavesDisabledClassicImmediatelyAndResumesRetriesAtTheOriginalDeadline() {
        app.getSharedPreferences("choices", 0).edit().putBoolean(RECEIVER_AUTO_SWITCH, true).apply()
        enableAware()
        offered = 7
        classic()
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED))
        main.idle()
        assertEquals(Transport.AWARE, Link.inspect?.invoke()?.switchTarget)
        assertEquals(Transport.AWARE, history.single { it.event == LogEvent.AUTO_SWITCH }.transport)
        assertEquals(R.string.direct_switching, Link.message)
        assertFalse(tun.closed)
        main.idleFor(Duration.ofSeconds(89))
        assertFalse(tun.closed)
        main.idleFor(Duration.ofSeconds(1))
        assertFalse(tun.closed)
        assertEquals(false, Link.provider)
        assertEquals(1, history.count { it.event == LogEvent.AUTO_SWITCH })
        assertEquals(R.string.recovering, Link.message)
        assertEquals(LogEvent.RETRY, history.last().event)
    }

    @Test fun automaticSearchFallsBackFromAwareToClassicWithoutExtendingDeadline() {
        app.getSharedPreferences("choices", 0).edit().putBoolean(RECEIVER_AUTO_SWITCH, true).apply()
        enableAware()
        offered = 7
        lose(startCodedWithSavedClassic())
        main.idleFor(Duration.ofSeconds(8))
        assertEquals(Transport.AWARE, Link.inspect?.invoke()?.switchTarget)
        main.idleFor(Duration.ofSeconds(35))
        assertEquals(Transport.CLASSIC, Link.inspect?.invoke()?.switchTarget)
        assertEquals(listOf(Transport.AWARE, Transport.CLASSIC),
            history.filter { it.event == LogEvent.AUTO_SWITCH }.map { it.transport })
        main.idleFor(Duration.ofSeconds(27))
        assertNull(Link.cancelSwitch)
        val last = currentCoded()
        main.idleFor(Duration.ofSeconds(19))
        assertSame(last, currentCoded())
        getField<() -> Unit>(last, "progress")()
        main.idleFor(Duration.ofSeconds(1))
        assertNull(Link.switchTransport)
        assertNull(Link.cancelSwitch)
        assertEquals(R.string.recovering, Link.message)
        assertFalse(tun.closed)
    }

    private fun lateAwareReply(reply: Boolean = true, onlyAlternative: Boolean = false): DirectReceiver {
        app.getSharedPreferences("choices", 0).edit().putBoolean(RECEIVER_AUTO_SWITCH, true).apply()
        enableAware()
        offered = if (onlyAlternative) 5 else 7
        lose(startCodedWithSavedClassic())
        main.idleFor(Duration.ofMillis(if (onlyAlternative) 42_900L else 38_900L))
        assertEquals(Transport.AWARE, Link.inspect?.invoke()?.switchTarget)
        val move = getField<Any>(service, "receiverMove")
        val radio = getField<DirectReceiver>(move, "radio")
        val link = getField<AwareLink>(radio, "link")
        val events = getField<DiscoverySessionCallback>(link, "events")
        val peer = callConstructor(PeerHandle::class.java, from(Int::class.java, 7))
        events.onServiceDiscovered(peer, PeerProtocol.capability, emptyList())
        if (reply) events.onMessageReceived(peer, PeerProtocol.reply(true))
        main.idle()
        assertEquals(reply, getField<Boolean>(link, "requested"))
        return radio
    }

    @Test fun lateAwareNetworkRequestBorrowsOnlyFromTheNextAutomaticSlot() {
        val radio = lateAwareReply()
        main.idleFor(Duration.ofMillis(4_999))
        assertEquals(Transport.AWARE, Link.inspect?.invoke()?.switchTarget)
        assertFalse(getField<Boolean>(radio, "closed"))
        main.idleFor(Duration.ofMillis(1))
        assertTrue(getField<Boolean>(radio, "closed"))
        assertEquals(Transport.CLASSIC, Link.inspect?.invoke()?.switchTarget)
        main.idleFor(Duration.ofMillis(26_100))
        assertNull(Link.cancelSwitch)
        currentCoded() // t=70. The late LE attempt still has twenty seconds.
        main.idleFor(Duration.ofSeconds(20))
        assertEquals(R.string.recovering, Link.message)
    }

    @Test fun onlyAwareAlternativeGetsFiveSecondsFromValidReplyInsideItsLongerSlot() {
        val radio = lateAwareReply(onlyAlternative = true)
        assertEquals(Stage.PATH, getField<Stage>(service, "stage"))
        main.idleFor(Duration.ofMillis(4_999))
        assertFalse(getField<Boolean>(radio, "closed"))
        assertEquals(1L, radio.awareGraceMs)
        main.idleFor(Duration.ofMillis(1))
        assertTrue(getField<Boolean>(radio, "closed"))
        assertEquals(Transport.AWARE, Link.inspect?.invoke()?.switchTarget)
        main.idleFor(Duration.ofMillis(5_100))
        currentCoded() // The original automatic slot still ends at t=53 s.
        main.idleFor(Duration.ofSeconds(37))
        assertEquals(R.string.recovering, Link.message)
    }

    @Test fun lateConnectedGattHandsOffToBoundedPhyThenClaimsTheSameVpn() {
        lose(startCodedWithSavedClassic())
        main.idleFor(Duration.ofMillis(45_900))
        val link = currentCoded()
        val observer = getField<BluetoothGattCallback>(link, "observer")
        val gatt = requireNotNull(device.connectGatt(app, false, observer))
        setField(link, "gatt", gatt)
        setField(link, "psm", 0x81)
        getField<() -> Unit>(link, "progress")()
        observer.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        main.idleFor(Duration.ofMillis(9_999))
        assertSame(link, currentCoded())
        assertTrue(link.confirmingPath)
        assertFalse(shadowOf(gatt).isClosed)
        observer.onPhyRead(gatt, BluetoothDevice.PHY_LE_CODED, BluetoothDevice.PHY_LE_CODED, 0)
        val move = getField<Any>(service, "receiverMove")
        await { getField<Transfer?>(move, "task") != null }
        val task = getField<Transfer>(move, "task")
        val socket = synchronized(task) {
            getField<List<Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
        }
        val peer = handshake(socket, Transport.CODED, session.secret(Transport.CODED))
        assertEquals(1, Link.recoveries)
        deliverPacket(peer)
    }

    @Test fun wakeDuringExpiredAlternateRestoresReservedCodedScanAndOriginalDeadline() {
        val radio = lateAwareReply()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(31_100)) // t=70 seconds
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        main.idle()
        assertTrue(getField<Boolean>(radio, "closed"))
        assertNull(Link.cancelSwitch)
        val last = currentCoded()
        // Robolectric idleFor would discard the simulated 31.1 s of deep sleep.
        val wake = android.os.SystemClock.elapsedRealtime()
        android.os.SystemClock.sleep(19_999)
        main.idle()
        assertSame(last, currentCoded())
        android.os.SystemClock.sleep(1)
        main.idle()
        assertEquals(wake + 20_000L, android.os.SystemClock.elapsedRealtime())
        assertEquals(R.string.recovering, Link.message)
        assertNull(Link.switchTransport)
        assertFalse(tun.closed)
    }

    @Test fun unansweredAwareDiscoveryDoesNotBorrowTime() {
        val radio = lateAwareReply(reply = false)
        main.idleFor(Duration.ofMillis(100))
        assertTrue(getField<Boolean>(radio, "closed"))
        assertEquals(Transport.CLASSIC, Link.inspect?.invoke()?.switchTarget)
    }

    @Test fun cancellingDuringBorrowedAwareTimeKeepsTheOriginalRetry() {
        val radio = lateAwareReply()
        main.idleFor(Duration.ofMillis(200))
        requireNotNull(Link.cancelSwitch)()
        assertTrue(getField<Boolean>(radio, "closed"))
        val previous = currentCoded()
        main.idleFor(Duration.ofSeconds(6))
        assertSame(previous, currentCoded())
        assertEquals(1, history.count { it.event == LogEvent.AUTO_SWITCH })
    }

    @Test fun lateCodedRecoveryCanClaimTheOriginalVpnAfterBothAlternativesFail() {
        app.getSharedPreferences("choices", 0).edit().putBoolean(RECEIVER_AUTO_SWITCH, true).apply()
        enableAware()
        offered = 7
        lose(startCodedWithSavedClassic())
        main.idleFor(Duration.ofSeconds(81))
        assertEquals(2, history.count { it.event == LogEvent.AUTO_SWITCH })
        assertNull(Link.cancelSwitch)
        val peer = connectCoded(currentCoded())
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(Transport.CODED, Link.transport)
        assertEquals(1, Link.recoveries)
        assertFalse(tun.closed)
        deliverPacket(peer)
    }

    @Test fun disablingAutoSwitchStillRetriesTheOriginalCodedScanUntilRecoveryEnds() {
        app.getSharedPreferences("choices", 0).edit().putBoolean(RECEIVER_AUTO_SWITCH, false).apply()
        lose(startCodedWithSavedClassic())
        main.idleFor(Duration.ofSeconds(2))
        val first = currentCoded()
        main.idleFor(Duration.ofSeconds(79))
        val last = currentCoded()
        assertNotSame(first, last)
        assertTrue(history.none { it.event == LogEvent.AUTO_SWITCH })
        val peer = connectCoded(last)
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(1, Link.recoveries)
        deliverPacket(peer)
    }

    @Test fun receiverSelectsCodedAfterClassicHasAlreadyDisconnected() {
        val peer = classic()
        val stale = requireNotNull(Link.switchTransport)
        lose(peer)
        val current = requireNotNull(Link.switchTransport)
        stale(Transport.CODED)
        assertSame(current, Link.switchTransport)
        completeCoded(selectCoded())
        assertEquals(listOf(emptyList<Network>(), null), routes)
    }

    @Test fun classicLossDuringCodedDiscoveryKeepsThePendingChoice() {
        val peer = classic()
        val link = selectCoded()
        shadowOf(peer.socket as BluetoothSocket).inputStreamFeeder.close()
        await { routes.isNotEmpty() }
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(R.string.direct_switching, Link.message)
        assertNull(Link.switchTransport)
        assertFalse(tun.closed)
        completeCoded(link)
        assertEquals(listOf(emptyList<Network>(), null), routes)
    }

    @Test fun throttledCodedCandidatePreservesClassicAndSharesTheScanCooldown() {
        val peer = classic()
        val task = getField<Transfer>(service, "transfer")
        val coded = selectCoded()
        val scan = getField<ScanCallback>(coded, "discovery")
        scan.onScanFailed(ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY)
        val failure = history.last { it.event == LogEvent.METHOD_FAILED }
        assertEquals(Transport.CODED, failure.transport)
        assertEquals(Fault.BT_SCAN, failure.fault)
        assertEquals(Stage.DISCOVERY, failure.snapshot?.stage)
        assertEquals(6, failure.snapshot?.coded?.scanError)
        main.idleFor(Duration.ofSeconds(30))
        assertNull(getField<Any?>(service, "receiverMove"))
        assertSame(task, getField<Transfer>(service, "transfer"))
        assertTrue(routes.isEmpty())
        assertFalse(tun.closed)
        ping(peer)
        main.idleFor(Duration.ofMillis(501))
        assertNotNull(getField<Any?>(service, "receiverMove"))
        scan.onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        assertEquals(1, history.count { it.event == LogEvent.METHOD_FAILED })
        requireNotNull(Link.cancelSwitch)()
        ping(peer)
    }

    @Test fun silentDestinationTimesOutWithoutDetachingHealthyClassic() {
        val peer = classic()
        val since = requireNotNull(Link.activeSince)
        val first = getField<Transfer>(service, "transfer")
        val stale = requireNotNull(Link.switchTransport)
        val link = selectCoded()
        main.idleFor(Duration.ofSeconds(46))
        assertEquals(R.string.active, Link.message)
        assertEquals(Transport.CLASSIC, Link.transport)
        assertEquals(LogEvent.SWITCH_FAILED, history.last().event)
        val current = requireNotNull(Link.switchTransport)
        stale(Transport.CODED)
        assertSame(current, Link.switchTransport)
        assertEquals(since, Link.activeSince)
        assertSame(first, getField<Transfer>(service, "transfer"))
        assertTrue(routes.isEmpty())
        assertFalse(tun.closed)
        val late = device.createInsecureL2capChannel(0x81)
        late.connect()
        getField<(BluetoothSocket) -> Unit>(link, "ready")(late)
        assertFalse(late.isConnected)
        ping(peer)
    }

    @Test fun fixedRecoveryDeadlineRestoresOrdinaryRetriesAndKeepsVpn() {
        lose(classic())
        main.idleFor(Duration.ofSeconds(90))
        assertNull(getField<StandbySession?>(service, "direct"))
        assertNull(Link.switchTransport)
        assertEquals(R.string.recovering, Link.message)
        assertFalse(tun.closed)
        assertTrue(history.any { it.event == LogEvent.SWITCH_FAILED })
        assertEquals(LogEvent.RETRY, history.last().event)
    }

    @Test fun firstCodedCallbackAfterDeepSleepCannotReviveAnExpiredSession() {
        lose(startCodedWithSavedClassic())
        main.idleFor(Duration.ofSeconds(2))
        val link = currentCoded()
        val stale = requireNotNull(Link.switchTransport)
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(95))
        val socket = codedSocket(link)
        main.idle()
        stale(Transport.CLASSIC)
        assertFalse(socket.isConnected)
        assertNull(getField<StandbySession?>(service, "direct"))
        assertNull(Link.switchTransport)
        assertNull(getField<Any?>(service, "receiverMove"))
        assertEquals(0, Link.recoveries)
        assertEquals(R.string.recovering, Link.message)
        assertEquals(emptyList<Network>(), routes.single())
        assertFalse(tun.closed)
    }

    @Test fun receiverRejectsRelayIdArrivingAfterRecoveryExpiresEvenWithoutWakeBroadcast() {
        lose(startCodedWithSavedClassic())
        main.idleFor(Duration.ofSeconds(2))
        val peer = offerWindow(codedSocket(currentCoded()), Transport.CODED, session.secret(Transport.CODED))
        assertEquals(1, peer.control())
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(88))
        peer.output.writeInt(42)
        peer.output.flush()
        await { Link.message == R.string.recovering }
        assertNull(getField<StandbySession?>(service, "direct"))
        assertEquals(0, Link.recoveries)
        assertEquals(emptyList<Network>(), routes.single())
        assertFalse(tun.closed)
    }

    @Test fun expiredManualSelectionAfterSleepNeverClosesHealthyClassic() {
        val original = classic()
        val task = getField<Transfer>(service, "transfer")
        val link = selectCoded()
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(46))
        val late = codedSocket(link)
        assertFalse(late.isConnected)
        assertEquals(R.string.active, Link.message)
        assertSame(task, getField<Transfer>(service, "transfer"))
        assertTrue(routes.isEmpty())
        assertNull(Link.cancelSwitch)
        ping(original)
        deliverPacket(original)
    }

    @Test fun suspendedRouteUpdateAtRecoveryEndRestoresOfflineVpnAndRejectsClaim() {
        lose(startCodedWithSavedClassic())
        main.idleFor(Duration.ofSeconds(2))
        val peer = offerWindow(codedSocket(currentCoded()), Transport.CODED, session.secret(Transport.CODED))
        assertEquals(1, peer.control())
        val routing = Shadow.extract<BluetoothServiceTest.Routes>(service)
        routing.duringUpdate = {
            routing.duringUpdate = null
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(88))
        }
        peer.output.writeInt(42)
        peer.output.flush()
        await { Link.message == R.string.recovering }
        assertEquals(listOf(emptyList<Network>(), null, emptyList()), routes)
        assertNull(getField<StandbySession?>(service, "direct"))
        assertEquals(0, Link.recoveries)
        assertFalse(tun.closed)
    }

    @Test fun cancelKeepsOriginalTrafficAndRejectsLateCallbacksEvenAfterReselection() {
        val original = classic()
        val task = getField<Transfer>(service, "transfer")
        val since = Link.activeSince
        val coded = selectCoded()
        val cancel = requireNotNull(Link.cancelSwitch)
        val delayedFailure = getField<(Fault, Exception?) -> Unit>(coded, "fail")
        cancel()
        assertNull(Link.cancelSwitch)
        assertEquals(R.string.active, Link.message)
        assertSame(task, getField<Transfer>(service, "transfer"))
        assertEquals(since, Link.activeSince)
        assertFalse(tun.closed)
        assertTrue(routes.isEmpty())
        assertEquals(LogEvent.SWITCH_CANCELLED, history.last().event)
        assertEquals(Transport.CODED, history.last().transport)
        assertFalse(LogText(app).isIssue(history.last()))
        delayedFailure(Fault.BT_CONNECT, null)
        main.idleFor(Duration.ofSeconds(46))
        assertTrue(history.none { it.event == LogEvent.SWITCH_FAILED })
        ping(original)

        val next = selectCoded()
        val current = requireNotNull(Link.cancelSwitch)
        cancel()
        assertSame(current, Link.cancelSwitch)
        completeCoded(next)
        current()
        assertNull(Link.cancelSwitch)
        assertEquals(LogEvent.SWITCHED, history.last().event)
        assertEquals(Transport.CODED, Link.transport)
    }

    @Test fun cancelWhenTheOriginalLinkIsLostResumesItWithinTheOriginalWindow() {
        val peer = classic()
        selectCoded()
        val cancel = requireNotNull(Link.cancelSwitch)
        shadowOf(peer.socket as BluetoothSocket).inputStreamFeeder.close()
        await { routes.isNotEmpty() }
        main.idleFor(Duration.ofSeconds(8))
        assertSame(cancel, Link.cancelSwitch)
        assertTrue(history.any { it.event == LogEvent.ASSIST_START && it.transport == Transport.CLASSIC })
        cancel()
        assertTrue(history.any { it.event == LogEvent.SWITCH_CANCELLED })
        assertNull(Link.cancelSwitch)
        assertNotNull(Link.switchTransport)
        assertEquals(R.string.direct_recovery, Link.message)
        assertNull(getField<AssistSearch?>(service, "assistance"))
        val retry = getField<Any>(service, "receiverMove")
        assertEquals(Transport.CLASSIC, getField<Transport>(retry, "method"))
        assertFalse(tun.closed)
        main.idleFor(Duration.ofSeconds(81))
        assertFalse(tun.closed)
        main.idleFor(Duration.ofSeconds(1))
        assertFalse(tun.closed)
        assertNull(Link.cancelSwitch)
        assertEquals(R.string.recovering, Link.message)
        assertEquals(LogEvent.RETRY, history.last().event)
    }

    private fun enableAware() {
        shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        shadowOf(manager).apply {
            setAvailable(true)
            setSessionDetached(true)
            setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, android.os.Binder(), 1))
            setDiscoverySessionToSubscribe(ShadowWifiAwareManager.newSubscribeDiscoverySession(manager, 1, 2))
        }
    }

    private fun enableCompanion() {
        enableAware()
        allowCompanion = true
        app.getSharedPreferences("choices", 0).edit().putString("bt_receiver_network", AppNetworkMode.AWARE.name).apply()
    }

    @Test fun receiverDoesNotNegotiateCompanionByDefaultEvenWithAwarePermission() {
        enableAware()
        allowCompanion = true
        val peer = classic()
        assertNull(peer.companionCode)
        assertEquals(AppNetworkMode.OFF, Link.inspect?.invoke()?.apps?.mode)
        ping(peer)
    }

    @Test fun onlineReceiverDefersDiscoveryUntilTheDefaultNetworkDisappears() {
        enableCompanion()
        val cm = requireNotNull(service.getSystemService(ConnectivityManager::class.java))
        assertEquals(true, AppConnectivity.legacyConnected(cm))
        val peer = classic()
        assertNotNull(peer.companionCode)
        main.idleFor(Duration.ofSeconds(5))
        assertNull(getField<BluetoothCompanion?>(service, "controlLink"))
        ping(peer)
        shadowOf(cm).setActiveNetworkInfo(null)
        main.idleFor(Duration.ofSeconds(17))
        assertEquals(9, peer.control())
        assertEquals(CompanionState.STARTING, Link.inspect?.invoke()?.apps?.state)
        assertTrue(routes.isEmpty())
    }

    @Test fun companionAdvertisesOnlyAfterPeerCheckAndLossLeavesBluetoothWorking() {
        enableCompanion()
        shadowOf(requireNotNull(service.getSystemService(ConnectivityManager::class.java))).setActiveNetworkInfo(null)
        val peer = classic()
        val key = requireNotNull(peer.companionCode)
        val tunnel = getField<TunnelSession>(service, "tunnel")
        main.idleFor(Duration.ofMillis(1_600))
        assertEquals(9, peer.control())
        val channel = getField<BluetoothCompanion>(service, "controlLink")
        assertEquals(CompanionState.STARTING, Link.inspect?.invoke()?.apps?.state)
        assertTrue(routes.isEmpty())
        val path = ShadowNetwork.newInstance(62)
        val ready = getField<(Network) -> Unit>(channel, "ready")
        val lost = getField<() -> Unit>(channel, "lost")
        ready(path)
        assertEquals(listOf(path), routes.single())
        assertEquals(CompanionState.ACTIVE, Link.inspect?.invoke()?.apps?.state)
        main.idleFor(Duration.ofSeconds(1))
        ping(peer)
        lost()
        ready(path)
        lost()
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(listOf(path), null), routes)
        assertEquals(CompanionState.UNAVAILABLE, Link.inspect?.invoke()?.apps?.state)
        assertEquals(2, history.count { it.event == LogEvent.APP_NETWORK })
        assertFalse(LogText(app).export(history).contains(key))
        assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
        assertFalse(tun.closed)
        assertEquals(Transport.CLASSIC, Link.transport)
        ping(peer)
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(9, peer.control())
        main.idleFor(Duration.ofSeconds(60))
        assertNull(getField<BluetoothCompanion?>(service, "controlLink"))
        ping(peer)
    }

    @Test fun companionYieldsToHandoverAndCannotReplaceCodedRoute() {
        enableCompanion()
        shadowOf(requireNotNull(service.getSystemService(ConnectivityManager::class.java))).setActiveNetworkInfo(null)
        val peer = classic()
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(9, peer.control())
        val channel = getField<BluetoothCompanion>(service, "controlLink")
        val path = ShadowNetwork.newInstance(63)
        val ready = getField<(Network) -> Unit>(channel, "ready")
        ready(path)
        val link = selectCoded()
        assertNull(getField<BluetoothCompanion?>(service, "controlLink"))
        assertEquals(listOf(listOf(path), null), routes)
        val next = connectCoded(link)
        assertNotNull(next.companionCode)
        assertNotEquals(peer.companionCode, next.companionCode)
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(9, next.control())
        ready(path)
        getField<() -> Unit>(channel, "lost")()
        assertEquals(listOf(listOf(path), null, null), routes)
        main.idleFor(Duration.ofSeconds(26))
        assertEquals(CompanionState.UNAVAILABLE, Link.inspect?.invoke()?.apps?.state)
        assertEquals(R.string.active, Link.message)
        assertFalse(tun.closed)
        ping(next)
    }

    @Test fun switchWithAllThreeRadiosUsesLiveAndStandbyHelpersAndCancelsBoth() {
        enableAware()
        offered = 7
        val peer = classic()
        selectCoded()
        val search = requireNotNull(getField<AssistSearch?>(service, "assistance"))
        assertEquals(setOf(Transport.AWARE), search.methods)
        val data = requireNotNull(Link.inspect?.invoke())
        assertEquals(Transport.CODED, data.switchTarget)
        assertEquals(setOf(Transport.CLASSIC, Transport.AWARE), data.assisting)
        assertEquals(data.assisting, history.filter { it.event == LogEvent.ASSIST_START }.map { it.transport }.toSet())
        requireNotNull(Link.cancelSwitch)()
        assertTrue(search.methods.isEmpty())
        assertNull(Link.inspect?.invoke()?.switchTarget)
        assertTrue(requireNotNull(Link.inspect?.invoke()).assisting.isEmpty())
        ping(peer)
        assertTrue(routes.isEmpty())
        main.idleFor(Duration.ofSeconds(45))
        assertTrue(history.none { it.event == LogEvent.SWITCH_FAILED || it.event == LogEvent.ASSIST_FAILED })
    }

    @Test fun cancelDuringAuthenticationStopsWorkBeforeRouteChange() {
        classic()
        val socket = codedSocket(selectCoded())
        await { shadowOf(socket).outputStreamSink.available() > 0 }
        requireNotNull(Link.cancelSwitch)()
        main.idleFor(Duration.ofSeconds(46))
        assertFalse(socket.isConnected)
        assertFalse(tun.closed)
        assertEquals(Transport.CLASSIC, Link.transport)
        assertTrue(routes.isEmpty())
        assertEquals(LogEvent.SWITCH_CANCELLED, history.last().event)
    }
}
