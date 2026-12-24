package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.*
import android.bluetooth.BluetoothDevice.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import io.github.gys0821.wgni.ClassicQueueTest.PendingSocket
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothDevice
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [CodedLinkTest.Radio::class])
class CodedLinkTest {
    @Implements(BluetoothGatt::class)
    class Radio : ShadowBluetoothGatt() {
        var requested: List<Int>? = null
        var reads = 0
        var mtu = 0
        var rssiReads = 0
        var skipRssi = false
        var unsupported = false
        val options = mutableListOf<Int>()
        var reject = false
        val priorities = mutableListOf<Int>()
        @Implementation fun setPreferredPhy(tx: Int, rx: Int, option: Int) {
            options.add(option)
            if (unsupported) throw UnsupportedOperationException()
            if (reject) throw SecurityException()
            requested = listOf(tx, rx, option)
        }
        @Implementation override fun requestMtu(mtu: Int): Boolean {
            this.mtu = mtu
            return !reject
        }
        @Implementation override fun requestConnectionPriority(connectionPriority: Int): Boolean {
            priorities.add(connectionPriority)
            return !reject
        }
        @Implementation fun readRemoteRssi(): Boolean { rssiReads++; return !skipRssi }
        @Implementation fun readPhy() { reads++ }
    }

    private val service = ParcelUuid(UUID.randomUUID())
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val device = adapter.getRemoteDevice("02:00:00:00:00:01")
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val failures = mutableListOf<Fault>()
    private val channels = mutableListOf<BluetoothSocket>()
    private lateinit var current: CodedLink

    private fun result(data: ByteArray, event: Int = 1, primary: Int = PHY_LE_CODED,
                       secondary: Int = PHY_LE_CODED, includeService: Boolean = true, rssi: Int = -70): ScanResult {
        // Bluetooth's 128-bit service UUID list and service data structures.
        val id = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(service.uuid.leastSignificantBits).putLong(service.uuid.mostSignificantBits).array()
        val services = if (includeService) byteArrayOf(17, 7) + id else byteArrayOf()
        val bytes = services + byteArrayOf((17 + data.size).toByte(), 0x21) + id + data
        val record = ReflectionHelpers.callStaticMethod<ScanRecord>(ScanRecord::class.java,
            "parseFromBytes", from(ByteArray::class.java, bytes))
        return ScanResult(device, event, primary, secondary, 1, 0, rssi, 0, record, 0)
    }

    @Test fun onlyAcceptsCompleteConnectableCodedAdvertisementsForThisServiceAndDynamicPsm() {
        val parameters = CodedDiscovery.parameters()
        assertFalse(parameters.isLegacy || parameters.isScannable)
        assertTrue(parameters.isConnectable)
        assertEquals(PHY_LE_CODED, parameters.primaryPhy)
        assertEquals(PHY_LE_CODED, parameters.secondaryPhy)
        for (psm in listOf(0x80, 0xff)) {
            val data = CodedDiscovery.data(service, psm)
            assertFalse(data.includeDeviceName)
            assertEquals(listOf(service), data.serviceUuids)
            val payload = data.serviceData.getValue(service)
            assertEquals(psm, CodedDiscovery.channel(service, result(payload)))
            assertNull(CodedDiscovery.channel(ParcelUuid(UUID.randomUUID()), result(payload)))
            assertNull(CodedDiscovery.channel(service, result(payload, includeService = false)))
            assertNull(CodedDiscovery.channel(service, result(payload, primary = PHY_LE_1M)))
            assertNull(CodedDiscovery.channel(service, result(payload, secondary = PHY_LE_2M)))
            for (flags in listOf(0, 0x11, 0x41)) {
                assertNull(CodedDiscovery.channel(service, result(payload, event = flags)))
            }
        }
        for (data in listOf(byteArrayOf(), byteArrayOf(0x7f), byteArrayOf(-1, 1))) {
            assertNull(CodedDiscovery.channel(service, result(data)))
        }
        assertThrows(IllegalArgumentException::class.java) { CodedDiscovery.data(service, 0x100) }
    }

    private fun withGatt(rssi: Int = -70, unsupported: Boolean = false, connected: Boolean = true,
                         block: (BluetoothGatt, Radio) -> Unit) {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val scanner = shadowOf(requireNotNull(adapter.bluetoothLeScanner))
        var progress = 0
        val link = CodedLink(app, main, false, service.uuid, { progress++ },
            { channels.add(it) }, { fault, _ -> failures.add(fault) })
        link.use {
            current = link
            link.start()
            val scans = ReflectionHelpers.getField<ExecutorService>(link, "scans")
            scans.submit {}.get(3, TimeUnit.SECONDS)
            val scan = scanner.activeScans.single()
            val settings = checkNotNull(scan.scanSettings())
            assertFalse(settings.legacy)
            assertEquals(PHY_LE_CODED, settings.phy)
            assertEquals(service, scan.scanFilters().single().serviceUuid)
            val found = result(byteArrayOf(-1), rssi = rssi)
            val receiver = checkNotNull(scan.scanCallback())
            repeat(2) { receiver.onScanResult(1, found) }
            scans.submit {}.get(3, TimeUnit.SECONDS)
            assertTrue(scanner.activeScans.isEmpty())
            assertEquals(1, progress)
            val gatt = shadowOf(device).bluetoothGatts.last()
            val radio = shadowOf(gatt) as Radio
            radio.unsupported = unsupported
            val callback = radio.gattCallback
            if (connected) {
                callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
                if (!unsupported) assertEquals(listOf(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S8), radio.requested)
            }
            assertEquals(0, radio.mtu)
            block(gatt, radio)
            link.close()
            assertTrue(radio.isClosed)
            callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            callback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            receiver.onScanResult(1, found)
            loop.idleFor(Duration.ofSeconds(11))
            assertEquals(1, progress)
        }
    }

    @Implements(BluetoothDevice::class)
    class FailedRegistration : ShadowBluetoothDevice() {
        @Implementation override fun connectGatt(context: Context, autoConnect: Boolean, callback: BluetoothGattCallback,
                                                 transport: Int, phy: Int, handler: Handler): BluetoothGatt? = null
    }

    @Test @Config(shadows = [FailedRegistration::class])
    fun failedGattRegistrationCanRediscoverWithoutWaitingForACallback() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        CodedLink(app, main, false, service.uuid, {}, { fail() },
            { fault, _ -> failures.add(fault) }).use { link ->
            link.start()
            val callback = ReflectionHelpers.getField<ScanCallback>(link, "discovery")
            callback.onScanResult(1, result(byteArrayOf(-1)))
            assertEquals(listOf(Fault.BT_CONNECT), failures)
            assertTrue(link.canRediscover)
            loop.idleFor(Duration.ofMinutes(1))
            assertEquals(1, failures.size)
        }
    }

    @Test fun onlyAnActiveScanReportsFailureAndAppliesPlatformThrottling() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val scanner = shadowOf(requireNotNull(adapter.bluetoothLeScanner))
        for (status in listOf(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED,
                ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY)) {
            val budget = ScanWindow()
            CodedLink(app, main, false, service.uuid, { fail() }, { fail() },
                { fault, _ -> failures.add(fault) }).use { link ->
                link.scanBudget = budget
                link.start()
                val scans = ReflectionHelpers.getField<ExecutorService>(link, "scans")
                scans.submit {}.get(3, TimeUnit.SECONDS)
                val callback = checkNotNull(scanner.activeScans.single().scanCallback())
                callback.onScanFailed(status)
                assertTrue(scans.awaitTermination(3, TimeUnit.SECONDS))
                assertTrue(scanner.activeScans.isEmpty())
                callback.onScanFailed(ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY)
                callback.onScanResult(1, result(byteArrayOf(-1)))
                assertEquals(status, link.stats.scanError)
                assertEquals(Fault.BT_SCAN, failures.single())
                val throttled = status == ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY
                assertEquals(throttled, link.canRediscover)
                assertEquals(throttled, budget.delay(SystemClock.elapsedRealtime(), helper = false) > 0)
            }
            failures.clear()
        }
    }

    @Test fun onlyFirstMatchingAdvertisementSetsDiscoveryTimeAndScanRssi() {
        shadowOf(app).grantPermissions(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        CodedLink(app, main, false, service.uuid, {}, { fail() }, { _, _ -> fail() }).use { link ->
            link.start()
            val callback = ReflectionHelpers.getField<ScanCallback>(link, "discovery")
            callback.onScanResult(1, result(byteArrayOf(-1), primary = PHY_LE_1M))
            assertNull(link.stats.discoveryMs)
            loop.idleFor(Duration.ofMillis(340))
            callback.onScanResult(1, result(byteArrayOf(-1), rssi = -94))
            loop.idleFor(Duration.ofMillis(100))
            callback.onScanResult(1, result(byteArrayOf(-1), rssi = -51))
            ReflectionHelpers.getField<ExecutorService>(link, "scans").submit {}.get(3, TimeUnit.SECONDS)
            assertEquals(340L, link.stats.discoveryMs)
            assertEquals(-94, link.stats.scanRssi)
            assertEquals(-94, link.stats.lastRssi)
        }
    }

    @Test fun transientPreferenceOnlyRetriesAfterCodedReadbackAndActivation() {
        withGatt { gatt, radio ->
            val cb = radio.gattCallback
            cb.onPhyUpdate(gatt, 0, 0, BluetoothGatt.GATT_CONNECTION_CONGESTED)
            loop.idleFor(Duration.ofSeconds(5))
            assertTrue(channels.isEmpty())
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            current.tune(SystemClock.elapsedRealtime(), TrafficSample())
            assertEquals(listOf(PHY_OPTION_S8), radio.options)
            current.activate(false, { fail(); false }, {})
            current.tune(SystemClock.elapsedRealtime(), TrafficSample(writeMs = 5_000))
            assertEquals(1, radio.options.size)
            current.tune(SystemClock.elapsedRealtime(), TrafficSample())
            assertEquals(listOf(PHY_OPTION_S8, PHY_OPTION_S8), radio.options)
            assertEquals(0, radio.rssiReads)
            cb.onPhyUpdate(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            loop.idleFor(Duration.ofSeconds(5))
            current.tune(SystemClock.elapsedRealtime(), TrafficSample())
            assertEquals(2, radio.options.size)
            assertEquals(1, radio.rssiReads)
            assertTrue(channels.single().isConnected)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun pendingRssiReadDefersPreferenceAndCodedUpdateCancelsIt() {
        withGatt { gatt, radio ->
            val cb = radio.gattCallback
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            current.activate(false, { fail(); false }, {})
            cb.onPhyUpdate(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            loop.idleFor(Duration.ofSeconds(4))
            current.tune(SystemClock.elapsedRealtime(), TrafficSample())
            assertEquals(1, radio.rssiReads)
            loop.idleFor(Duration.ofSeconds(1))
            current.tune(SystemClock.elapsedRealtime(), TrafficSample())
            assertEquals(1, radio.options.size)
            cb.onReadRemoteRssi(gatt, -88, 0)
            cb.onPhyUpdate(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            current.tune(SystemClock.elapsedRealtime(), TrafficSample())
            assertEquals(1, radio.options.size)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun permissionLossConsumesTheOptionalRetryWithoutTouchingTheChannel() {
        withGatt { gatt, radio ->
            val cb = radio.gattCallback
            cb.onPhyUpdate(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            current.activate(false, { fail(); false }, {})
            loop.idleFor(Duration.ofSeconds(5))
            shadowOf(app).denyPermissions(BLUETOOTH_CONNECT)
            current.tune(SystemClock.elapsedRealtime(), TrafficSample())
            shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
            loop.idleFor(Duration.ofSeconds(5))
            current.tune(SystemClock.elapsedRealtime(), TrafficSample())
            assertEquals(1, radio.options.size)
            assertTrue(channels.single().isConnected)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun activeTrafficAndChangingOrMissingSignalNeverSelectShortRange() {
        for (initial in listOf(-45, -75, -101, 127)) {
            val hints = mutableListOf<Int>()
            val events = mutableListOf<LogEvent>()
            withGatt(initial) { gatt, radio ->
                val cb = radio.gattCallback
                cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
                waitForChannel()
                assertEquals(0, radio.mtu)
                current.tune(android.os.SystemClock.elapsedRealtime(), TrafficSample())
                assertEquals(0, radio.rssiReads)
                current.activate(true, { hints.add(it) }, { events.add(it) })
                repeat(22) { i ->
                    current.tune(android.os.SystemClock.elapsedRealtime(),
                        TrafficSample(received = i * 10_000L, sent = i * 3_000L))
                    when (i) {
                        in 0..3 -> cb.onReadRemoteRssi(gatt, -95, 0)
                        in 4..10 -> cb.onReadRemoteRssi(gatt, -45, 0)
                        else -> cb.onReadRemoteRssi(gatt, 127, BluetoothGatt.GATT_FAILURE)
                    }
                    loop.idleFor(Duration.ofSeconds(5))
                }
                assertEquals(listOf(PHY_OPTION_S8), radio.options)
                assertEquals(listOf(8), hints)
                assertEquals(CodingReason.RANGE, current.stats.reason)
                assertEquals(0, current.stats.changes)
                assertNull(current.stats.rssi)
                assertEquals(-45, current.stats.lastRssi)
                assertEquals(initial.takeIf { it < 0 }, current.stats.scanRssi)
                assertEquals(60_000L, current.stats.rssiAgeMs)
                assertTrue(events.isEmpty())
                assertTrue(radio.priorities.isEmpty())
                assertTrue(channels.single().isConnected)
                current.close()
                assertTrue(radio.priorities.isEmpty())
                channels.single().close()
            }
            channels.clear()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun unsolicitedMtuAndOptionalPhyRejectionsDoNotCloseACodedChannel() {
        withGatt(-92) { gatt, radio ->
            val cb = radio.gattCallback
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertEquals(8, current.stats.coding)
            assertEquals(0, radio.mtu)
            assertNull(current.stats.mtu)
            cb.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)
            assertEquals(517, current.stats.mtu)
            val hints = mutableListOf<Int>()
            current.activate(false, { hints.add(it) }, {})
            current.tune(0, TrafficSample())
            assertEquals(1, radio.rssiReads)
            assertTrue(hints.isEmpty())
            cb.onPhyUpdate(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            assertTrue(current.stats.failed)
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertTrue(failures.isEmpty())
            cb.onPhyRead(gatt, PHY_LE_1M, PHY_LE_CODED, 0)
            assertEquals(listOf(Fault.BT_PHY), failures)
        }
    }

    private fun waitForChannel() {
        repeat(300) {
            loop.idle()
            if (channels.isNotEmpty() || failures.isNotEmpty()) return
            Thread.sleep(10)
        }
        fail("No CoC callback")
    }

    @Test fun unansweredSignalReadsDoNotDelayOrStopTheChannel() {
        withGatt(-92) { gatt, radio ->
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            current.activate(false, { fail(); false }, {})
            repeat(3) {
                current.tune(android.os.SystemClock.elapsedRealtime(), TrafficSample())
                loop.idleFor(Duration.ofSeconds(5))
            }
            assertEquals(2, radio.rssiReads)
            assertFalse(current.stats.failed)
            assertTrue(channels.single().isConnected)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun unsupportedPreferenceStillRequiresCodedReadbackAndCanAdviseTheProvider() {
        withGatt(unsupported = true) { gatt, radio ->
            assertEquals(listOf(PHY_OPTION_S8), radio.options)
            assertTrue(failures.isEmpty())
            assertTrue(channels.isEmpty())
            loop.idleFor(Duration.ofSeconds(2))
            assertEquals(1, radio.reads)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            val events = mutableListOf<LogEvent>()
            val hints = mutableListOf<Int>()
            current.activate(true, { hints.add(it) }, { events.add(it) })
            assertEquals(listOf(8), hints)
            assertEquals(listOf(LogEvent.CODED_FALLBACK), events)
            assertNull(current.stats.coding)
            radio.gattCallback.onPhyUpdate(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            loop.idleFor(Duration.ofSeconds(5))
            current.tune(SystemClock.elapsedRealtime(), TrafficSample())
            assertEquals(listOf(PHY_OPTION_S8), radio.options)
            assertTrue(channels.single().isConnected)
            channels.single().close()
        }
        channels.clear()
        withGatt(-95, unsupported = true) { gatt, radio ->
            assertEquals(listOf(PHY_OPTION_S8), radio.options)
            assertTrue(failures.isEmpty())
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_1M, 0)
            assertEquals(listOf(Fault.BT_PHY), failures)
            assertTrue(channels.isEmpty())
        }
    }

    @Test fun repeatedRssiFailuresBackOffWithoutChangingConnectionPriority() {
        withGatt { gatt, radio ->
            val cb = radio.gattCallback
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            cb.onMtuChanged(gatt, 247, 0)
            current.activate(false, { false }, {})
            fun tick(seconds: Long, bytes: Long) {
                loop.idleFor(Duration.ofSeconds(seconds))
                current.tune(android.os.SystemClock.elapsedRealtime(), TrafficSample(received = bytes))
            }
            radio.skipRssi = true
            tick(0, 0)
            tick(5, 0)
            radio.skipRssi = false
            tick(5, 5000)
            assertEquals(2, radio.rssiReads)
            assertTrue(radio.priorities.isEmpty())
            tick(5, 5000)
            assertEquals(3, radio.rssiReads)
            cb.onReadRemoteRssi(gatt, 127, BluetoothGatt.GATT_FAILURE)
            repeat(3) { tick(5, 5000) }
            assertEquals(3, radio.rssiReads)
            assertTrue(radio.priorities.isEmpty())
            tick(5, 5000)
            cb.onReadRemoteRssi(gatt, -68, 0)
            tick(5, 5000)
            assertEquals(5, radio.rssiReads)
            assertEquals(-68, current.stats.rssi)
            assertEquals(5_000L, current.stats.rssiAgeMs)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun transientConnectFailureRetriesOnceWithoutRescanningAndIgnoresStaleGatt() {
        withGatt(-100) { gatt, radio ->
            val cb = radio.gattCallback
            cb.onPhyUpdate(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            cb.onConnectionStateChange(gatt, 133, BluetoothProfile.STATE_DISCONNECTED)
            assertTrue(radio.isClosed)
            loop.idleFor(Duration.ofMillis(799))
            assertSame(gatt, shadowOf(device).bluetoothGatts.last())
            loop.idleFor(Duration.ofMillis(1))
            val retry = shadowOf(device).bluetoothGatts.last()
            assertNotSame(gatt, retry)
            cb.onConnectionStateChange(retry, 0, BluetoothProfile.STATE_CONNECTED)
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            cb.onConnectionStateChange(gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
            assertEquals(133, current.stats.gattStatus)
            assertFalse(current.canRediscover)
            assertTrue(channels.isEmpty())
            assertEquals(listOf(PHY_OPTION_S8), (shadowOf(retry) as Radio).options)
            cb.onPhyRead(retry, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            current.activate(false, { fail(); false }, {})
            cb.onPhyUpdate(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            loop.idleFor(Duration.ofSeconds(5))
            current.tune(SystemClock.elapsedRealtime(), TrafficSample())
            assertEquals(listOf(PHY_OPTION_S8), (shadowOf(retry) as Radio).options)
            assertTrue(channels.single().isConnected)
            assertTrue(failures.isEmpty())
            cb.onConnectionStateChange(retry, 8, BluetoothProfile.STATE_DISCONNECTED)
            assertEquals(listOf(Fault.BT_LOST), failures)
            assertEquals(8, current.stats.gattStatus)
            assertFalse(current.canRediscover)
            channels.single().close()
        }
    }

    @Test fun phyReadAfterDeepSleepCannotOpenAChannelPastItsOriginalDeadline() {
        withGatt { gatt, radio ->
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(10))
            assertFalse(current.confirmingPath)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertTrue(radio.isClosed)
            assertTrue(current.canRediscover)
            assertTrue(channels.isEmpty())
        }
        assertEquals(listOf(Fault.BT_PHY), failures)
    }

    @Test fun silentGattGetsOneFreshHandleAndTheSecondTimeoutAllowsDiscovery() {
        withGatt(connected = false) { first, radio ->
            loop.idleFor(Duration.ofMillis(CodedPolicy.GATT_TIMEOUT_MS - 1))
            assertTrue(current.confirmingPath)
            assertFalse(radio.isClosed)
            loop.idleFor(Duration.ofMillis(1))
            assertTrue(radio.isClosed)
            assertFalse(current.confirmingPath)
            assertFalse(current.canRediscover)
            loop.idleFor(Duration.ofMillis(800))
            val second = shadowOf(device).bluetoothGatts.last()
            assertNotSame(first, second)
            assertFalse(current.confirmingPath)
            radio.gattCallback.onConnectionStateChange(first, 0, BluetoothProfile.STATE_CONNECTED)
            loop.idleFor(Duration.ofMillis(CodedPolicy.GATT_TIMEOUT_MS))
            assertTrue(shadowOf(second).isClosed)
            assertTrue(current.canRediscover)
            // The local timeout did not come from the Bluetooth stack.
            assertNull(current.stats.gattStatus)
            radio.gattCallback.onConnectionStateChange(second, 0, BluetoothProfile.STATE_CONNECTED)
            radio.gattCallback.onPhyRead(second, PHY_LE_CODED, PHY_LE_CODED, 0)
            loop.idleFor(Duration.ofSeconds(60))
            assertEquals(2, shadowOf(device).bluetoothGatts.size)
        }
        assertTrue(channels.isEmpty())
        assertEquals(listOf(Fault.BT_CONNECT), failures)
    }

    @Test fun permissionLossDuringAndroid15TimeoutBackoffCannotOpenAnotherGatt() {
        withGatt(connected = false) { gatt, radio ->
            radio.gattCallback.onConnectionStateChange(gatt, 147, BluetoothProfile.STATE_DISCONNECTED)
            assertTrue(radio.isClosed)
            assertEquals(147, current.stats.gattStatus)
            assertTrue(failures.isEmpty())
            shadowOf(app).denyPermissions(BLUETOOTH_CONNECT)
            loop.idleFor(Duration.ofSeconds(40))
            assertEquals(1, shadowOf(device).bluetoothGatts.size)
            assertFalse(current.canRediscover)
        }
        assertEquals(listOf(Fault.BT_PERMISSION), failures)
    }

    @Test fun closingDuringSilentGattCancelsItsWatchdog() {
        withGatt(connected = false) { _, radio ->
            current.close()
            loop.idleFor(Duration.ofSeconds(40))
            assertTrue(radio.isClosed)
            assertEquals(1, shadowOf(device).bluetoothGatts.size)
            assertFalse(current.canRediscover)
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun cancellingDuringConnectBackoffDoesNotReopenGatt() {
        withGatt { gatt, radio ->
            radio.gattCallback.onConnectionStateChange(gatt, 62, BluetoothProfile.STATE_DISCONNECTED)
            current.close()
            loop.idleFor(Duration.ofSeconds(12))
            assertEquals(1, shadowOf(device).bluetoothGatts.size)
        }
        assertTrue(channels.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test fun repeatedConnectionFailureIsBounded() {
        withGatt { gatt, radio ->
            val cb = radio.gattCallback
            cb.onConnectionStateChange(gatt, 133, BluetoothProfile.STATE_DISCONNECTED)
            loop.idleFor(Duration.ofSeconds(1))
            val retry = shadowOf(device).bluetoothGatts.last()
            cb.onConnectionStateChange(retry, 133, BluetoothProfile.STATE_DISCONNECTED)
            loop.idleFor(Duration.ofSeconds(15))
            assertEquals(2, shadowOf(device).bluetoothGatts.size)
            assertTrue(current.canRediscover)
        }
        assertEquals(listOf(Fault.BT_CONNECT), failures)
    }

    @Test fun rejectedPreferenceAndLateFailureOfFirstReadDoNotHideSecondCodedResponse() {
        withGatt { gatt, radio ->
            val cb = radio.gattCallback
            cb.onPhyUpdate(gatt, 0, 0, BluetoothGatt.GATT_CONNECTION_CONGESTED)
            assertTrue(current.stats.failed)
            assertEquals(BluetoothGatt.GATT_CONNECTION_CONGESTED, current.stats.phyStatus)
            loop.idleFor(Duration.ofMillis(5_100))
            assertEquals(2, radio.reads)
            cb.onPhyRead(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            assertEquals(BluetoothGatt.GATT_FAILURE, current.stats.phyStatus)
            assertTrue(failures.isEmpty() && channels.isEmpty())
            loop.idleFor(Duration.ofMillis(100))
            cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            assertTrue(channels.single().isConnected)
            loop.idleFor(Duration.ofSeconds(40))
            assertFalse(current.canRediscover)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun lateReadErrorDoesNotExtendOriginalPhyDeadline() {
        withGatt { gatt, radio ->
            loop.idleFor(Duration.ofMillis(9_999))
            assertEquals(2, radio.reads)
            radio.gattCallback.onPhyRead(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            assertTrue(failures.isEmpty())
            loop.idleFor(Duration.ofMillis(1))
            assertTrue(current.canRediscover)
            assertTrue(radio.isClosed)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
        }
        assertEquals(listOf(Fault.BT_PHY), failures)
        assertTrue(channels.isEmpty())
    }

    @Test fun transientPhyReadFailureAndLostCallbackAllowOneMoreReadBeforeOpening() {
        for (missing in listOf(false, true)) {
            withGatt(-98) { gatt, radio ->
                val cb = radio.gattCallback
                loop.idleFor(Duration.ofSeconds(2))
                assertEquals(1, radio.reads)
                if (!missing) cb.onPhyRead(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
                loop.idleFor(Duration.ofSeconds(3))
                assertEquals(2, radio.reads)
                assertTrue(channels.isEmpty())
                repeat(2) { cb.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0) }
                waitForChannel()
                loop.idleFor(Duration.ofSeconds(10))
                assertEquals(2, radio.reads)
                channels.single().close()
            }
            channels.clear()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun failedPhyReadsCannotBypassVerificationOrStartRepeatedChecks() {
        withGatt { gatt, radio ->
            repeat(2) {
                loop.idleFor(Duration.ofSeconds(2))
                radio.gattCallback.onPhyRead(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            }
            loop.idleFor(Duration.ofSeconds(10))
            assertEquals(2, radio.reads)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertTrue(channels.isEmpty())
            assertTrue(current.canRediscover)
        }
        assertEquals(listOf(Fault.BT_PHY), failures)
    }

    @Test fun onlyOpensChannelAfterCodedReadbackAndRejectsLaterDowngrade() {
        withGatt { gatt, radio ->
            radio.gattCallback.onPhyUpdate(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            assertEquals(1, radio.reads)
            assertTrue(channels.isEmpty())
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            loop.idleFor(Duration.ofSeconds(11))
            assertEquals(1, radio.reads)
            assertTrue(channels.single().isConnected)
            assertTrue(failures.isEmpty())
            radio.gattCallback.onPhyUpdate(gatt, PHY_LE_1M, PHY_LE_CODED, 0)
            channels.single().close()
        }
        assertEquals(listOf(Fault.BT_PHY), failures)
    }

    @Test fun earlyMixedPhyMaySettleOnCodedBeforeTheOriginalDeadline() {
        withGatt { gatt, radio ->
            loop.idleFor(Duration.ofSeconds(2))
            radio.gattCallback.onPhyRead(gatt, PHY_LE_1M, PHY_LE_CODED, 0)
            loop.idleFor(Duration.ofMillis(1_499))
            assertEquals(1, radio.reads)
            assertTrue(channels.isEmpty() && failures.isEmpty())
            assertTrue(current.confirmingPath)
            loop.idleFor(Duration.ofMillis(1))
            assertEquals(2, radio.reads)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
            waitForChannel()
            assertFalse(current.confirmingPath)
            assertTrue(channels.single().isConnected)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
    }

    @Test fun fallbackReadRejectsPersistentOneSidedCodedPhy() {
        withGatt { gatt, radio ->
            loop.idleFor(Duration.ofSeconds(3))
            assertEquals(1, radio.reads)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_1M, 0)
            loop.idleFor(Duration.ofMillis(1_500))
            assertEquals(2, radio.reads)
            assertTrue(channels.isEmpty() && failures.isEmpty())
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_1M, 0)
            assertTrue(radio.isClosed)
            assertFalse(current.canRediscover)
        }
        assertTrue(channels.isEmpty())
        assertEquals(listOf(Fault.BT_PHY), failures)
    }

    @Test fun earlyMixedPhyDoesNotExtendDeadlineOrSurviveCancellation() {
        withGatt { gatt, radio ->
            loop.idleFor(Duration.ofSeconds(2))
            radio.gattCallback.onPhyRead(gatt, PHY_LE_1M, PHY_LE_CODED, 0)
            current.close()
            loop.idleFor(Duration.ofSeconds(10))
            assertEquals(1, radio.reads)
            assertFalse(current.confirmingPath)
        }
        assertTrue(failures.isEmpty())
        withGatt { gatt, radio ->
            loop.idleFor(Duration.ofSeconds(2))
            radio.gattCallback.onPhyRead(gatt, PHY_LE_1M, PHY_LE_CODED, 0)
            loop.idleFor(Duration.ofMillis(7_999))
            assertEquals(2, radio.reads)
            assertTrue(failures.isEmpty())
            loop.idleFor(Duration.ofMillis(1))
            assertTrue(radio.isClosed)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
        }
        assertTrue(channels.isEmpty())
        assertEquals(listOf(Fault.BT_PHY), failures)
    }

    @Test fun missingPhyReadFailsOnceAndCancellationSuppressesLateCallbacks() {
        withGatt { _, _ -> loop.idleFor(Duration.ofSeconds(11)) }
        assertEquals(listOf(Fault.BT_PHY), failures)
        assertTrue(current.canRediscover)
        failures.clear()
        withGatt { _, _ -> /* Close while waiting for PHY confirmation. */ }
        assertTrue(failures.isEmpty())
        assertFalse(current.canRediscover)
        assertTrue(channels.isEmpty())
    }

    @Test fun transientPhyReadErrorRetriesOnceBeforeFailing() {
        withGatt(-92) { gatt, radio ->
            loop.idleFor(Duration.ofSeconds(2))
            assertEquals(1, radio.reads)
            radio.gattCallback.onPhyRead(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            assertTrue(failures.isEmpty())
            loop.idleFor(Duration.ofMillis(1_499))
            assertEquals(1, radio.reads)
            loop.idleFor(Duration.ofMillis(1))
            assertEquals(2, radio.reads)
            radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, BluetoothGatt.GATT_SUCCESS)
            waitForChannel()
            assertTrue(channels.single().isConnected)
            channels.single().close()
        }
        assertTrue(failures.isEmpty())
        channels.clear()
        withGatt(-92) { gatt, radio ->
            loop.idleFor(Duration.ofSeconds(2))
            radio.gattCallback.onPhyRead(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
            loop.idleFor(Duration.ofMillis(1500))
            radio.gattCallback.onPhyRead(gatt, 0, 0, BluetoothGatt.GATT_FAILURE)
        }
        assertEquals(listOf(Fault.BT_PHY), failures)
        assertTrue(channels.isEmpty())
    }

    // Hold the connect worker after Android opens the socket, before it can
    // deliver the result. Closing the pending connector must retire both.
    private fun pendingChannel(action: (BluetoothGatt, Radio) -> Unit) {
        val started = CompletableFuture<Thread>()
        val release = CountDownLatch(1)
        PendingSocket.beforeReturn = {
            started.complete(Thread.currentThread())
            check(release.await(10, TimeUnit.SECONDS))
        }
        try {
            withGatt { gatt, radio ->
                radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
                val worker = started.get(3, TimeUnit.SECONDS)
                val connector = ReflectionHelpers.getField<BluetoothConnector>(current, "connector")
                val socket = ReflectionHelpers.getField<BluetoothSocket>(connector, "pending")
                assertTrue(socket.isConnected)
                action(gatt, radio)
                assertFalse(socket.isConnected)
                assertTrue(radio.isClosed)
                release.countDown()
                worker.join(3000)
                assertFalse(worker.isAlive)
                loop.idleFor(Duration.ofSeconds(40))
            }
        } finally {
            PendingSocket.beforeReturn = null
            release.countDown()
        }
        assertTrue(channels.isEmpty())
    }

    @Test @Config(shadows = [PendingSocket::class])
    fun channelWatchdogClosesPendingSocketAndIgnoresLateSuccess() {
        pendingChannel { _, radio ->
            loop.idleFor(Duration.ofMillis(CodedPolicy.COC_TIMEOUT_MS - 1))
            assertTrue(current.confirmingPath)
            assertFalse(radio.isClosed)
            assertFalse(current.canRediscover)
            loop.idleFor(Duration.ofMillis(1))
            assertFalse(current.confirmingPath)
            assertTrue(current.canRediscover)
        }
        assertEquals(listOf(Fault.BT_CONNECT), failures)
    }

    @Test @Config(shadows = [PendingSocket::class])
    fun cancelDuringChannelSetupDisarmsWatchdogAndSuppressesLateSuccess() {
        pendingChannel { _, _ -> current.close() }
        assertTrue(failures.isEmpty())
        assertFalse(current.canRediscover)
    }

    @Test @Config(shadows = [PendingSocket::class])
    fun transientDisconnectDuringChannelSetupRequiresFreshDiscovery() {
        pendingChannel { gatt, radio ->
            radio.gattCallback.onConnectionStateChange(gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
        }
        assertEquals(listOf(Fault.BT_LOST), failures)
        assertTrue(current.canRediscover)
        assertEquals(1, shadowOf(device).bluetoothGatts.size)
    }

    @Test @Config(shadows = [PendingSocket::class])
    fun onlyTransientChannelErrorsCanRediscover() {
        for ((error, retryable) in listOf(
            IOException() to true,
            BluetoothSocketException(BluetoothSocketException.L2CAP_TIMEOUT) to true,
            BluetoothSocketException(BluetoothSocketException.L2CAP_INSUFFICIENT_AUTHENTICATION) to false,
            SecurityException() to false
        )) {
            PendingSocket.beforeReturn = { throw error }
            try {
                withGatt { gatt, radio ->
                    radio.gattCallback.onPhyRead(gatt, PHY_LE_CODED, PHY_LE_CODED, 0)
                    waitForChannel()
                    assertEquals(retryable, current.canRediscover)
                    assertTrue(radio.isClosed)
                }
                assertTrue(channels.isEmpty())
                assertEquals(if (error is SecurityException) Fault.BT_PERMISSION else Fault.BT_CONNECT, failures.single())
            } finally {
                PendingSocket.beforeReturn = null
            }
            failures.clear()
        }
    }

    @Test fun closingBeforeMainDeliveryAbortsCompletedSocket() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        val socket = device.createL2capChannel(0x80)
        val opened = CompletableFuture<Thread>()
        BluetoothConnector(main, { channels.add(it) }, { fault, _ -> failures.add(fault) }).use { connector ->
            connector.connect {
                opened.complete(Thread.currentThread())
                socket
            }
            opened.get(3, TimeUnit.SECONDS).join(3000)
            assertTrue(socket.isConnected)
        }
        loop.idle()
        assertFalse(socket.isConnected)
        assertTrue(channels.isEmpty())
        assertTrue(failures.isEmpty())
    }
}
