package io.github.gys0821.wgni

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothSocketException
import android.bluetooth.le.ScanCallback
import android.os.Build
import java.io.IOException

// Per B-side discovery. Neither signal strength nor traffic can switch a
// long-range connection to the faster coding or high connection priority.
internal class CodedPolicy {
    companion object {
        const val CODING = 8
        const val RETRY_MS = 800L
        const val GATT_TIMEOUT_MS = 15_000L
        const val COC_TIMEOUT_MS = 10_000L

        fun transientScan(errorCode: Int) = when (errorCode) {
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED, ScanCallback.SCAN_FAILED_INTERNAL_ERROR,
            ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES, ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY -> true
            else -> false
        }

        // A null status means the connection watchdog expired without a callback.
        fun transientConnection(status: Int?) = when (status) {
            null, 0x08, 0x3e, 133, BluetoothGatt.GATT_CONNECTION_TIMEOUT, BluetoothGatt.GATT_FAILURE -> true
            else -> false
        }

        // Older stacks report only IOException. Where Android supplies a reason,
        // avoid retrying rejected security parameters, bad arguments and local closes.
        fun transientChannel(error: Exception?): Boolean {
            if (error !is IOException) return false
            if (Build.VERSION.SDK_INT < 35 || error !is BluetoothSocketException) return true
            return when (error.errorCode) {
                BluetoothSocketException.UNSPECIFIED, BluetoothSocketException.L2CAP_UNKNOWN,
                BluetoothSocketException.L2CAP_ACL_FAILURE, BluetoothSocketException.L2CAP_TIMEOUT,
                BluetoothSocketException.L2CAP_NO_RESOURCES, BluetoothSocketException.L2CAP_NO_PSM_AVAILABLE,
                BluetoothSocketException.SOCKET_CONNECTION_FAILURE, BluetoothSocketException.RPC_FAILURE -> true
                else -> false
            }
        }
    }

    var retried = false
        private set
    private var awaitingPreference = false
    private var preferenceFailureAt: Long? = null
    private var nextSignal = 0L
    private var misses = 0

    // Connection-state callbacks can contain HCI status codes (timeout and
    // failure to establish) or Android's generic GATT error. Keep the same
    // advertised peer for just one more attempt, without another scan.
    fun retryConnection(status: Int?): Boolean {
        if (retried || !transientConnection(status)) return false
        retried = true
        return true
    }

    // PHY updates can also originate at the peer. Watch only the initial
    // request on this GATT, never move the window on repeated errors.
    fun watchPreference() {
        awaitingPreference = true
        preferenceFailureAt = null
    }

    fun cancelPreference() {
        awaitingPreference = false
        preferenceFailureAt = null
    }

    fun preferenceUpdate(now: Long, status: Int) {
        if (status != BluetoothGatt.GATT_CONNECTION_CONGESTED && status != BluetoothGatt.GATT_FAILURE) {
            cancelPreference()
        } else if (awaitingPreference) {
            awaitingPreference = false
            preferenceFailureAt = now
        }
    }

    private fun stalled(traffic: TrafficSample) =
        traffic.writeMs >= 5_000 || (traffic.peerAgeMs ?: 0L) >= 20_000

    // Consume the one opportunity before calling Android, including on
    // permission loss or rejection. Leave a gap before another RSSI read.
    fun retryPreference(now: Long, traffic: TrafficSample): Boolean {
        val age = now - (preferenceFailureAt ?: return false)
        if (age >= 30_000) {
            cancelPreference()
            return false
        }
        if (age < 5_000 || stalled(traffic)) return false
        cancelPreference()
        nextSignal = maxOf(nextSignal, now + 4_000)
        return true
    }

    // RSSI is diagnostic only. Skip optional reads during a stall and limit
    // polls even if traffic or DNS callbacks arrive between scheduled checks.
    fun pollSignal(now: Long, traffic: TrafficSample): Boolean {
        if (now < nextSignal || stalled(traffic)) return false
        nextSignal = now + 4_000
        return true
    }

    fun signalRead(now: Long, valid: Boolean) {
        misses = if (valid) 0 else minOf(4, misses + 1)
        if (misses >= 2) nextSignal = now + (misses - 1) * 10_000L
    }
}
