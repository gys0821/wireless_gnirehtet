package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.*
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [IosBleLinkTest.Radio::class])
class IosBleLinkTest {
    @Implements(BluetoothGatt::class)
    class Radio : ShadowBluetoothGatt() {
        val reads = mutableListOf<BluetoothGattCharacteristic>()
        @Implementation fun readCharacteristic(item: BluetoothGattCharacteristic): Boolean {
            reads.add(item)
            return true
        }
    }

    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val phone = adapter.getRemoteDevice("02:00:00:00:00:01")
    private val scanner get() = shadowOf(requireNotNull(adapter.bluetoothLeScanner))
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val id = UUID.randomUUID()
    private val psm = BluetoothGattCharacteristic(
        UUID.fromString("2C12C9F1-78A1-46A4-BC15-45B9226A131B"),
        BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ)
    private var connections = 0
    private val channels = mutableListOf<BluetoothSocket>()
    private val failures = mutableListOf<Fault>()
    private val link = IosBleLink(app, main, id, { connections++ },
        { channels.add(it) }, { fault, _ -> failures.add(fault) })
    private val scans = ReflectionHelpers.getField<ExecutorService>(link, "scans")

    @Before fun enable() {
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION, BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
    }

    @After fun cleanup() {
        link.close()
        assertTrue(scans.awaitTermination(3, SECONDS))
        loop.idle()
        channels.forEach { it.close() }
        assertTrue(scanner.activeScans.isEmpty())
    }

    private fun advertisement(uuid: UUID, flags: Int = 0x11): ScanResult {
        // Legacy advertising packet with one 128-bit service, no PSM or name.
        val bytes = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN).put(17).put(7)
            .putLong(uuid.leastSignificantBits).putLong(uuid.mostSignificantBits).array()
        val record = ReflectionHelpers.callStaticMethod<ScanRecord>(ScanRecord::class.java,
            "parseFromBytes", from(ByteArray::class.java, bytes))
        return ScanResult(phone, flags, BluetoothDevice.PHY_LE_1M, 0, 1, 0, -62, 0, record, 0)
    }

    private fun connect(withPsm: Boolean = true): BluetoothGatt {
        link.start()
        scans.submit {}.get(3, SECONDS)
        val scan = scanner.activeScans.single()
        assertEquals(ParcelUuid(id), scan.scanFilters().single().serviceUuid)
        assertEquals(BluetoothDevice.PHY_LE_1M, scan.scanSettings()?.phy)
        val callback = checkNotNull(scan.scanCallback())
        callback.onScanResult(1, advertisement(UUID.randomUUID()))
        callback.onScanResult(1, advertisement(id, 0x10))
        assertEquals(0, connections)
        repeat(2) { callback.onScanResult(1, advertisement(id)) }
        callback.onScanFailed(2)
        scans.submit {}.get(3, SECONDS)
        assertTrue(scanner.activeScans.isEmpty())
        assertEquals(1, connections)
        val gatt = shadowOf(phone).bluetoothGatts.last()
        val radio = shadowOf(gatt) as Radio
        val service = BluetoothGattService(id, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        if (withPsm) service.addCharacteristic(psm)
        radio.addDiscoverableService(service)
        radio.gattCallback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        if (withPsm) {
            radio.gattCallback.onServicesDiscovered(gatt, 0)
            assertSame(psm, radio.reads.single())
            assertTrue(failures.isEmpty())
        }
        return gatt
    }

    private fun awaitSocket() {
        repeat(300) {
            loop.idle()
            if (channels.isNotEmpty()) return
            Thread.sleep(10)
        }
        fail("No CoC socket, failures $failures")
    }

    @Test fun opensOneSocketAfterGATTReadAndTransfersOwnership() {
        val gatt = connect()
        val callback = shadowOf(gatt).gattCallback
        repeat(2) { callback.onCharacteristicRead(gatt, psm, byteArrayOf(0, -128), 0) }
        awaitSocket()
        link.close()
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
        loop.idleFor(Duration.ofSeconds(25))
        assertTrue(shadowOf(gatt).isClosed)
        assertTrue(channels.single().isConnected)
        assertTrue(failures.isEmpty())
    }

    @Suppress("DEPRECATION")
    @Config(sdk = [30])
    @Test fun legacyCharacteristicCallbackReadsUpperDynamicPsm() {
        val gatt = connect()
        psm.value = byteArrayOf(0, -1)
        shadowOf(gatt).gattCallback.onCharacteristicRead(gatt, psm, 0)
        awaitSocket()
        assertTrue(channels.single().isConnected)
        assertTrue(failures.isEmpty())
    }

    @Test fun rejectsLittleEndianPsmAndIgnoresSubsequentReads() {
        val gatt = connect()
        val callback = shadowOf(gatt).gattCallback
        callback.onCharacteristicRead(gatt, psm, byteArrayOf(-128, 0), 0)
        callback.onCharacteristicRead(gatt, psm, byteArrayOf(0, -128), 0)
        assertTrue(shadowOf(gatt).isClosed)
        assertEquals(listOf(Fault.BT_CONNECT), failures)
        assertTrue(channels.isEmpty())
    }

    @Test fun wellKnownPsmIsNotAnApplicationChannel() {
        val gatt = connect()
        shadowOf(gatt).gattCallback.onCharacteristicRead(gatt, psm, byteArrayOf(0, 127), 0)
        assertEquals(listOf(Fault.BT_CONNECT), failures)
    }

    @Test fun missingCharacteristicClosesGatt() {
        assertTrue(shadowOf(connect(withPsm = false)).isClosed)
        assertEquals(listOf(Fault.BT_CONNECT), failures)
    }

    @Test fun stalledGattTimesOutOnce() {
        val gatt = connect()
        loop.idleFor(Duration.ofSeconds(25))
        assertTrue(shadowOf(gatt).isClosed)
        shadowOf(gatt).gattCallback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(listOf(Fault.BT_CONNECT), failures)
    }

    @Test fun cancellationBeforePsmReadIgnoresLateEvents() {
        val gatt = connect()
        link.close()
        shadowOf(gatt).gattCallback.onCharacteristicRead(gatt, psm, byteArrayOf(0, -128), 0)
        loop.idleFor(Duration.ofSeconds(25))
        assertTrue(failures.isEmpty())
        assertTrue(channels.isEmpty())
    }

    @Test fun cancellingDuringRegistrationAlwaysStopsTheScan() {
        link.start()
        link.close()
        assertTrue(scans.awaitTermination(3, SECONDS))
        loop.idle()
        assertTrue(scanner.activeScans.isEmpty())
        assertTrue(failures.isEmpty())
        assertEquals(0, connections)
    }
}
