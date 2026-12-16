package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Handler
import android.os.ParcelUuid
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.Executors

// Core Bluetooth assigns the LE PSM at publication time. Advertise the service
// UUID alone and read the current PSM over GATT on every connection. Neither
// proves identity. Transfer must authenticate the resulting socket with WGB2.
@SuppressLint("MissingPermission")
internal class IosBleLink(
    private val context: Context,
    private val main: Handler,
    private val serviceId: UUID,
    private val progress: () -> Unit,
    private val ready: (BluetoothSocket) -> Unit,
    private val fail: (Fault, Exception?) -> Unit
) : Closeable {
    private companion object {
        val PSM_CHARACTERISTIC: UUID = UUID.fromString("2C12C9F1-78A1-46A4-BC15-45B9226A131B")
    }

    private enum class State { IDLE, SCANNING, CONNECTING, DISCOVERING, READING, OPENING, READY, CLOSED }
    private var state = State.IDLE
    private val service = ParcelUuid(serviceId)
    private val scans = Executors.newSingleThreadExecutor()
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private val timeout = Runnable { failed(Fault.BT_CONNECT) }
    private val connector = BluetoothConnector(main, { socket ->
        main.removeCallbacks(timeout)
        state = State.READY
        ready(socket)
    }, ::failed)

    fun start() {
        if (state != State.IDLE) return
        state = State.SCANNING
        try {
            val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
            val radio = checkNotNull(adapter.bluetoothLeScanner)
            val filter = ScanFilter.Builder().setServiceUuid(service).build()
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setLegacy(!adapter.isLeExtendedAdvertisingSupported)
                .setPhy(BluetoothDevice.PHY_LE_1M).build()
            scanner = radio
            // Scanner registration can block. Serialize stop with registration
            // so a cancelled attempt cannot leave a live scan behind.
            scans.execute {
                try {
                    radio.startScan(listOf(filter), settings, discovery)
                } catch (e: Exception) {
                    main.post { if (state == State.SCANNING) failed(Fault.BT_SCAN, e) }
                }
            }
        } catch (e: Exception) {
            failed(Fault.BT_SCAN, e)
        }
    }

    private val discovery = object : ScanCallback() {
        override fun onScanFailed(errorCode: Int) {
            if (state == State.SCANNING) failed(Fault.BT_SCAN)
        }

        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (state != State.SCANNING || !result.isConnectable ||
                service !in result.scanRecord?.serviceUuids.orEmpty()) return
            state = State.CONNECTING
            stopScan()
            progress()
            if (state != State.CONNECTING) return
            main.postDelayed(timeout, 20_000)
            connecting {
                gatt = checkNotNull(result.device.connectGatt(context, false, observer,
                    BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, main))
            }
        }
    }

    private fun stopScan() {
        val radio = scanner ?: return
        scanner = null
        scans.execute { runCatching { radio.stopScan(discovery) } }
    }

    private inline fun connecting(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            failed(Fault.BT_CONNECT, e)
        }
    }

    private val observer = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, newState: Int) {
            if (link !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                failed(if (state == State.READY) Fault.BT_LOST else Fault.BT_CONNECT)
            } else if (newState == BluetoothProfile.STATE_CONNECTED && state == State.CONNECTING) {
                state = State.DISCOVERING
                connecting { check(link.discoverServices()) }
            }
        }

        override fun onServicesDiscovered(link: BluetoothGatt, status: Int) {
            if (link !== gatt || state != State.DISCOVERING) return
            if (status != BluetoothGatt.GATT_SUCCESS) return failed(Fault.BT_CONNECT)
            connecting {
                val item = checkNotNull(link.getService(serviceId)?.getCharacteristic(PSM_CHARACTERISTIC))
                state = State.READING
                check(link.readCharacteristic(item))
            }
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onCharacteristicRead(link: BluetoothGatt, item: BluetoothGattCharacteristic, status: Int) {
            readPsm(link, item, item.value, status)
        }

        override fun onCharacteristicRead(
            link: BluetoothGatt, item: BluetoothGattCharacteristic, value: ByteArray, status: Int
        ) = readPsm(link, item, value, status)

        private fun readPsm(
            link: BluetoothGatt, item: BluetoothGattCharacteristic, value: ByteArray?, status: Int
        ) {
            if (link !== gatt || state != State.READING || item.uuid != PSM_CHARACTERISTIC ||
                item.service?.uuid != serviceId) return
            // Two-byte network order. Bluetooth reserves 0x0080..0x00ff for
            // dynamically assigned LE services. Never dial a well-known PSM.
            if (status != BluetoothGatt.GATT_SUCCESS || value == null || value.size != 2)
                return failed(Fault.BT_CONNECT)
            val psm = (value[0].toInt() and 255) * 256 + (value[1].toInt() and 255)
            if (psm !in 0x80..0xff) return failed(Fault.BT_CONNECT)
            state = State.OPENING
            connector.connect { link.device.createInsecureL2capChannel(psm) }
        }
    }

    private fun failed(fault: Fault, error: Exception? = null) {
        if (state == State.CLOSED) return
        close()
        fail(if (error is SecurityException) Fault.BT_PERMISSION else fault, error)
    }

    override fun close() {
        if (state == State.CLOSED) return
        state = State.CLOSED
        main.removeCallbacks(timeout)
        stopScan()
        scans.shutdown()
        connector.close()
        val link = gatt ?: return
        gatt = null
        runCatching { link.disconnect() }
        runCatching { link.close() }
    }
}
