package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.BluetoothDevice.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Handler
import android.os.ParcelUuid
import android.os.SystemClock
import java.io.Closeable
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.Executors

// The service UUID lets Android filter scans in hardware. The service data
// contains only the dynamic LE PSM. Discovery never authenticates the peer.
internal object CodedDiscovery {
    fun parameters(interval: Int = AdvertisingSetParameters.INTERVAL_LOW) = AdvertisingSetParameters.Builder()
        .setLegacyMode(false).setConnectable(true).setScannable(false)
        .setPrimaryPhy(PHY_LE_CODED).setSecondaryPhy(PHY_LE_CODED)
        .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
        .setInterval(interval).build()

    fun data(service: ParcelUuid, psm: Int): AdvertiseData {
        require(psm in 0x80..0xff)
        return AdvertiseData.Builder().addServiceUuid(service)
            .addServiceData(service, byteArrayOf(psm.toByte())).build()
    }

    fun settings() = ScanSettings.Builder().setLegacy(false).setPhy(PHY_LE_CODED)
        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()

    fun channel(service: ParcelUuid, result: ScanResult): Int? {
        if (result.isLegacy || !result.isConnectable || result.dataStatus != ScanResult.DATA_COMPLETE ||
            result.primaryPhy != PHY_LE_CODED || result.secondaryPhy != PHY_LE_CODED) return null
        val record = result.scanRecord ?: return null
        if (service !in record.serviceUuids.orEmpty()) return null
        val value = record.getServiceData(service)?.singleOrNull() ?: return null
        return (value.toInt() and 255).takeIf { it >= 0x80 }
    }
}

internal class CodedAdvertisingFailure(val status: Int) : Exception() {
    val transient get() = status == AdvertisingSetCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS ||
        status == AdvertisingSetCallback.ADVERTISE_FAILED_INTERNAL_ERROR
}

// Android requires advertising to be disabled before a parameter change.
// Reuse the set, its service data and the listening socket throughout.
@SuppressLint("MissingPermission")
internal class CodedAdvertiser(
    private val main: Handler,
    private val fail: (Fault, Exception?) -> Unit
) : AdvertisingSetCallback(), Closeable {
    private enum class State { IDLE, STARTING, ACTIVE, DISABLING, UPDATING, ENABLING, CLOSED }
    private var state = State.IDLE
    private var radio: BluetoothLeAdvertiser? = null
    private var current: AdvertisingSet? = null
    private var desired = AdvertisingSetParameters.INTERVAL_LOW
    private var submitted = desired
    private val timeout = Runnable { failed() }
    // Last controller-selected advertising power, retained after CoC opens.
    // The HCI range excludes 127 (unavailable).
    var advertisingDbm: Int? = null
        private set

    fun start(advertiser: BluetoothLeAdvertiser, data: AdvertiseData) {
        if (state != State.IDLE) return
        radio = advertiser
        submitted = desired
        request(State.STARTING) {
            advertiser.startAdvertisingSet(CodedDiscovery.parameters(submitted), data,
                null, null, null, this, main)
        }
    }

    fun setStandby(fast: Boolean) {
        if (state == State.CLOSED) return
        desired = if (fast) AdvertisingSetParameters.INTERVAL_LOW else AdvertisingSetParameters.INTERVAL_HIGH
        if (state == State.ACTIVE) active()
    }

    private fun request(next: State, action: () -> Unit) {
        state = next
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 10_000)
        try {
            action()
        } catch (e: Exception) {
            failed(e)
        }
    }

    private fun active() {
        main.removeCallbacks(timeout)
        state = State.ACTIVE
        if (desired != submitted) request(State.DISABLING) {
            checkNotNull(current).enableAdvertising(false, 0, 0)
        }
    }

    // Coalesce changes received while a command was in flight. A controller
    // can also disable the set on an LE connection before B opens our CoC.
    private fun disabled(set: AdvertisingSet) {
        if (desired != submitted) {
            submitted = desired
            request(State.UPDATING) { set.setAdvertisingParameters(CodedDiscovery.parameters(submitted)) }
        } else request(State.ENABLING) { set.enableAdvertising(true, 0, 0) }
    }

    override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
        if (state != State.STARTING) return
        if (status != ADVERTISE_SUCCESS) return failed(CodedAdvertisingFailure(status))
        if (set == null) return failed()
        current = set
        if (txPower in -127..20) advertisingDbm = txPower
        active()
    }

    override fun onAdvertisingEnabled(set: AdvertisingSet?, enable: Boolean, status: Int) {
        if (set == null || set !== current) return
        if (enable && state != State.ENABLING) return
        if (!enable && state != State.DISABLING && state != State.ACTIVE) return
        if (status != ADVERTISE_SUCCESS) return failed(CodedAdvertisingFailure(status))
        if (enable) active() else disabled(set)
    }

    override fun onAdvertisingParametersUpdated(set: AdvertisingSet?, txPower: Int, status: Int) {
        if (set == null || set !== current || state != State.UPDATING) return
        if (status != ADVERTISE_SUCCESS) return failed(CodedAdvertisingFailure(status))
        if (txPower in -127..20) advertisingDbm = txPower
        disabled(set)
    }

    override fun onAdvertisingSetStopped(set: AdvertisingSet?) {
        if (state == State.STARTING || (set != null && set === current)) failed()
    }

    private fun failed(error: Exception? = null) {
        if (state == State.CLOSED) return
        close()
        fail(if (error is SecurityException) Fault.BT_PERMISSION else Fault.BT_ADVERTISE, error)
    }

    override fun close() {
        state = State.CLOSED
        main.removeCallbacks(timeout)
        current = null
        val advertiser = radio ?: return
        radio = null
        runCatching { advertiser.stopAdvertisingSet(this) }
    }
}

// B keeps GATT open to control and observe the PHY of the same LE connection
// used by the L2CAP channel. No user traffic is sent via GATT. Both endpoints
// use unbonded sockets. BluetoothProtocol authenticates and encrypts the stream.
@SuppressLint("MissingPermission")
internal class CodedLink(
    private val context: Context,
    private val main: Handler,
    private val host: Boolean,
    serviceId: UUID,
    private val progress: () -> Unit,
    private val ready: (BluetoothSocket) -> Unit,
    private val fail: (Fault, Exception?) -> Unit
) : Closeable {
    private val adapter = requireNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
    private val service = ParcelUuid(serviceId)
    private var closed = false
    private val advertising = CodedAdvertiser(main, fail)
    private var scanner: BluetoothLeScanner? = null
    private var scanStartedAt = 0L
    private val scans = Executors.newSingleThreadExecutor()
    private var gatt: BluetoothGatt? = null
    private var psm = 0
    private var confirmed = false
    private var channelReady = false
    private val policy = CodedPolicy()
    private var reconnect: Runnable? = null
    private var phyReads = 0
    private var failedReads = 0
    private var provider: CodedProviderPhy? = null
    private var active = false
    private var event: ((LogEvent) -> Unit)? = null
    private var lastRssiAt = 0L
    private var readingRssi = false
    var scanBudget: ScanWindow? = null
    var allowSetup: () -> Boolean = { true }
    var onPhyCheck: () -> Unit = {}
    var canRediscover = false
        private set
    private var details = CodedStats()
    // Freeze the age at snapshot time, even if disconnection or a stalled
    // transfer prevented the next poll. A stale sample is never a live RSSI.
    val stats: CodedStats get() {
        if (host) return details.copy(advertisingDbm = advertising.advertisingDbm)
        val last = details.lastRssi ?: return details
        val age = SystemClock.elapsedRealtime() - lastRssiAt
        return details.copy(rssi = last.takeIf { age <= 15_000 }, rssiAgeMs = age)
    }
    private val channelTimeout = Runnable {
        report(Fault.BT_CONNECT, SocketTimeoutException(), rediscover = true)
    }
    // Main handler only. Reuse the actual bounded setup stages, so repeated
    // callbacks and GATT retries cannot restart a separate grace timer.
    private var stageEndsAt = 0L
    val confirmingPath get() = SystemClock.elapsedRealtime() < stageEndsAt &&
        ((!policy.retried && main.hasCallbacks(gattTimeout)) ||
            main.hasCallbacks(phyTimeout) || main.hasCallbacks(channelTimeout))

    // A Handler timeout excludes deep sleep. Check the same absolute end on
    // progress, before a late callback can start a new stage or use its socket.
    private fun setupAllowed(): Boolean {
        if (closed) return false
        if (channelReady) return true
        if (!allowSetup()) return false
        if (stageEndsAt == 0L || SystemClock.elapsedRealtime() < stageEndsAt) return true
        when {
            main.hasCallbacks(gattTimeout) -> gattTimeout.run()
            main.hasCallbacks(phyTimeout) -> phyTimeout.run()
            main.hasCallbacks(channelTimeout) -> channelTimeout.run()
        }
        return false
    }

    private val connector = BluetoothConnector(main, { socket ->
        if (!setupAllowed()) {
            runCatching { socket.close() }
            return@BluetoothConnector
        }
        main.removeCallbacks(channelTimeout)
        channelReady = true
        details = details.copy(
            tx = runCatching { socket.maxTransmitPacketSize }.getOrNull()?.takeIf { it > 0 },
            rx = runCatching { socket.maxReceivePacketSize }.getOrNull()?.takeIf { it > 0 })
        if (host) {
            advertising.close()
            // Bind A's preference to this CoC peer. Wait for authentication
            // and admission before registering the optional GATT server.
            socket.remoteDevice?.let { device ->
                provider = CodedProviderPhy(context, main, device) { coding, success ->
                    if (success) requested(coding) else limited()
                }
            }
            progress()
        }
        ready(socket)
    }, { fault, error ->
        report(fault, error, rediscover = fault == Fault.BT_CONNECT && CodedPolicy.transientChannel(error))
    })

    // Retire callbacks, pending sockets and watchdogs before notifying the
    // owner. Only failed setup can restart discovery under its original budget.
    private fun report(fault: Fault, error: Exception? = null, rediscover: Boolean = false) {
        if (closed) return
        val retryable = rediscover && !host && !channelReady && !active
        val denied = error is SecurityException || (retryable && !context.hasTransportPermissions(Transport.CODED, false))
        canRediscover = retryable && !denied
        close()
        fail(if (denied) Fault.BT_PERMISSION else fault, error)
    }

    private fun guarded(fault: Fault, action: () -> Unit) {
        if (closed) return
        try {
            action()
        } catch (e: Exception) {
            report(fault, e)
        }
    }

    fun setStandby(fast: Boolean) {
        if (host && !closed) advertising.setStandby(fast)
    }

    // Called from the transfer worker only after proof, window ACK and
    // admission. Start A's optional registration in parallel with relay setup.
    fun admitted() {
        main.post { if (host && !closed) provider?.request(CodedPolicy.CODING) }
    }

    // Main thread only. Standby listeners, probes and unauthenticated peers
    // never get to change scheduling or run periodic signal checks.
    fun activate(coordinated: Boolean, send: (Int) -> Boolean, log: (LogEvent) -> Unit) {
        if (closed || active) return
        active = true
        event = log
        details = details.copy(coordinated = coordinated)
        if (details.failed) log(LogEvent.CODED_FALLBACK)
        // One-shot fallback if admission did not already start A's request.
        // Only negotiated peers may receive a control byte.
        if (host) provider?.request(CodedPolicy.CODING)
        else if (coordinated && confirmed && !send(CodedPolicy.CODING)) limited()
    }

    // The sole stream reader delivers hints after the activation callback has
    // been queued on this handler. Never run Android calls on the I/O worker.
    fun peerCoding(coding: Int) {
        main.post {
            if (!closed && host && active && details.coordinated) {
                provider?.request(coding) ?: limited()
            }
        }
    }

    private fun limited() {
        if (closed || details.failed) return
        details = details.copy(failed = true)
        event?.invoke(LogEvent.CODED_FALLBACK)
    }

    private fun requested(coding: Int) {
        if (closed || details.coding == coding) return
        details = details.copy(coding = coding, reason = CodingReason.RANGE)
        event?.invoke(LogEvent.CODED_TUNING)
    }

    private fun prefer(link: BluetoothGatt, retry: Boolean = false) {
        try {
            if (!retry) policy.watchPreference()
            link.setPreferredPhy(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S8)
            requested(CodedPolicy.CODING)
        } catch (e: RuntimeException) {
            policy.cancelPreference()
            if (e is SecurityException && !retry) throw e
            // An optional S=8 preference can be unsupported on a Coded link.
            limited()
        }
    }

    private val rssiTimeout = Runnable {
        readingRssi = false
        policy.signalRead(SystemClock.elapsedRealtime(), false)
    }

    fun tune(now: Long, traffic: TrafficSample) {
        val link = gatt ?: return
        if (!active || !confirmed || closed || readingRssi) return
        // Reuse authenticated traffic samples. No extra timer or setup time.
        if (policy.retryPreference(now, traffic)) {
            if (context.hasTransportPermissions(Transport.CODED, false)) prefer(link, retry = true)
            return
        }
        if (!policy.pollSignal(now, traffic)) return
        readingRssi = true
        main.postDelayed(rssiTimeout, 4_000)
        if (!runCatching { link.readRemoteRssi() }.getOrDefault(false)) {
            main.removeCallbacks(rssiTimeout)
            rssiTimeout.run()
        }
    }

    fun start() {
        if (closed) return
        if (host) {
            connector.listen(adapter::listenUsingInsecureL2capChannel) { channel ->
                guarded(Fault.BT_ADVERTISE) {
                    if (!setupAllowed()) return@guarded
                    val radio = checkNotNull(adapter.bluetoothLeAdvertiser)
                    advertising.start(radio, CodedDiscovery.data(service, channel))
                }
            }
        } else guarded(Fault.BT_SCAN) {
            val radio = checkNotNull(adapter.bluetoothLeScanner)
            // Include scanner registration, excluding any scan-budget wait.
            scanStartedAt = SystemClock.elapsedRealtime()
            scanner = radio
            val filter = ScanFilter.Builder().setServiceUuid(service).build()
            // Android may wait for scanner registration. Serialize start/stop
            // off the main thread, even when cancelled during registration.
            scans.execute {
                try {
                    radio.startScan(listOf(filter), CodedDiscovery.settings(), discovery)
                } catch (e: Exception) {
                    main.post { if (scanner != null) report(Fault.BT_SCAN, e) }
                }
            }
        }
    }

    private val discovery = object : ScanCallback() {
        override fun onScanFailed(errorCode: Int) {
            if (scanner == null || !setupAllowed()) return
            scanBudget?.failed(SystemClock.elapsedRealtime(), errorCode)
            details = details.copy(scanError = errorCode)
            report(Fault.BT_SCAN, rediscover = CodedPolicy.transientScan(errorCode))
        }

        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (scanner == null || !setupAllowed()) return
            psm = CodedDiscovery.channel(service, result) ?: return
            val signal = result.rssi.takeIf { it in -127..-1 }
            lastRssiAt = SystemClock.elapsedRealtime()
            details = details.copy(lastRssi = signal, scanRssi = signal, discoveryMs = lastRssiAt - scanStartedAt)
            stopScan()
            progress()
            connect(result.device)
        }
    }

    private fun stopScan() {
        val radio = scanner ?: return
        scanner = null
        scans.execute { runCatching { radio.stopScan(discovery) } }
    }

    private fun connect(device: BluetoothDevice) = guarded(Fault.BT_CONNECT) {
        reconnect = null
        if (!setupAllowed()) return@guarded
        if (!context.hasTransportPermissions(Transport.CODED, false)) throw SecurityException()
        phyReads = 0
        failedReads = 0
        // Android can return null on a registration failure, before any
        // callback or usable GATT handle exists.
        gatt = device.connectGatt(context, false, observer, TRANSPORT_LE, PHY_LE_CODED_MASK, main)
            ?: return@guarded report(Fault.BT_CONNECT, rediscover = true)
        stageEndsAt = SystemClock.elapsedRealtime() + CodedPolicy.GATT_TIMEOUT_MS
        main.postDelayed(gattTimeout, CodedPolicy.GATT_TIMEOUT_MS)
    }

    private val gattTimeout = Runnable { gatt?.let { connectionFailed(it, null) } }

    // Once a PHY is confirmed, discard its dynamic PSM on loss. A pending
    // channel can use fresh discovery, a delivered channel belongs to Transfer.
    private fun connectionFailed(link: BluetoothGatt, status: Int?) {
        stageEndsAt = 0
        main.removeCallbacks(gattTimeout)
        stopPhyCheck()
        if (status != null && status != BluetoothGatt.GATT_SUCCESS) details = details.copy(gattStatus = status)
        if (!confirmed && policy.retryConnection(status)) {
            guarded(Fault.BT_CONNECT) {
                val device = link.device
                releaseGatt(link)
                reconnect = Runnable { connect(device) }.also { main.postDelayed(it, CodedPolicy.RETRY_MS) }
            }
        } else {
            val error = if (status == null) SocketTimeoutException() else null
            report(if (confirmed) Fault.BT_LOST else Fault.BT_CONNECT, error,
                rediscover = CodedPolicy.transientConnection(status))
        }
    }

    // Retry one lost or unsuccessful read inside the original 10 s window.
    // No socket or application data until both directions are confirmed.
    private val readPhy: Runnable = object : Runnable {
        override fun run() {
            val link = gatt ?: return
            if (!main.hasCallbacks(phyTimeout) || confirmed || !setupAllowed()) return
            if (++phyReads == 1) main.postDelayed(this, 3_000)
            try {
                link.readPhy()
            } catch (e: SecurityException) {
                report(Fault.BT_PHY, e)
            } catch (e: UnsupportedOperationException) {
                report(Fault.BT_PHY, e)
            } catch (e: IllegalArgumentException) {
                report(Fault.BT_PHY, e)
            } catch (e: RuntimeException) {
                retryRead(e)
            }
        }
    }

    private val phyTimeout = Runnable {
        report(Fault.BT_PHY, SocketTimeoutException(), rediscover = true)
    }

    private fun stopPhyCheck() {
        main.removeCallbacks(readPhy)
        main.removeCallbacks(phyTimeout)
    }

    private fun retryRead(error: Exception? = null) {
        main.removeCallbacks(readPhy)
        failedReads++
        if (phyReads < 2) main.postDelayed(readPhy, 1_500)
        // A late failure can be from the previous request. Keep the original
        // deadline if another response can still arrive on this GATT.
        else if (failedReads >= phyReads) report(Fault.BT_PHY, error, rediscover = true)
    }

    private fun releaseGatt(link: BluetoothGatt) {
        policy.cancelPreference()
        gatt = null
        runCatching { link.disconnect() }
        runCatching { link.close() }
    }

    private val observer: BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, newState: Int) {
            if (link !== gatt || !setupAllowed()) return
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectionFailed(link, status)
            } else if (newState == BluetoothProfile.STATE_CONNECTED && !confirmed &&
                !main.hasCallbacks(phyTimeout)) guarded(Fault.BT_PHY) {
                main.removeCallbacks(gattTimeout)
                stageEndsAt = SystemClock.elapsedRealtime() + 10_000L
                main.postDelayed(phyTimeout, 10_000)
                main.postDelayed(readPhy, 2_000)
                prefer(link)
                onPhyCheck()
            }
        }

        override fun onMtuChanged(link: BluetoothGatt, mtu: Int, status: Int) {
            // ATT does not carry the tunnel. Observe unsolicited changes only.
            if (link === gatt && confirmed && status == BluetoothGatt.GATT_SUCCESS && mtu in 23..517) {
                details = details.copy(mtu = mtu)
            }
        }

        override fun onReadRemoteRssi(link: BluetoothGatt, rssi: Int, status: Int) {
            if (link !== gatt || !readingRssi) return
            readingRssi = false
            main.removeCallbacks(rssiTimeout)
            val now = SystemClock.elapsedRealtime()
            val valid = status == BluetoothGatt.GATT_SUCCESS && rssi in -127..-1
            policy.signalRead(now, valid)
            if (valid) {
                lastRssiAt = now
                details = details.copy(lastRssi = rssi)
            }
        }

        override fun onPhyUpdate(link: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (link !== gatt || !setupAllowed()) return
            policy.preferenceUpdate(SystemClock.elapsedRealtime(), status)
            val coded = status == BluetoothGatt.GATT_SUCCESS && txPhy == PHY_LE_CODED && rxPhy == PHY_LE_CODED
            if (status != BluetoothGatt.GATT_SUCCESS) {
                // A rejected preference does not establish that Coded was lost.
                details = details.copy(phyStatus = status)
                limited()
                if (confirmed) runCatching { link.readPhy() }.onFailure { policy.cancelPreference() }
            } else if (confirmed && !coded) report(Fault.BT_PHY)
            else if (coded && phyReads == 0 && main.hasCallbacks(readPhy)) {
                main.removeCallbacks(readPhy)
                readPhy.run()
            }
        }

        override fun onPhyRead(link: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (link !== gatt || !setupAllowed()) return
            if (status != BluetoothGatt.GATT_SUCCESS) details = details.copy(phyStatus = status)
            val denied = status == BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED ||
                status == BluetoothGatt.GATT_READ_NOT_PERMITTED ||
                status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION
            if (confirmed) {
                if (denied) policy.cancelPreference()
                if (status == BluetoothGatt.GATT_SUCCESS && (txPhy != PHY_LE_CODED || rxPhy != PHY_LE_CODED)) {
                    report(Fault.BT_PHY)
                }
                return
            }
            if (!main.hasCallbacks(phyTimeout)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                if (denied) return report(Fault.BT_PHY)
                return retryRead()
            }
            if (txPhy != PHY_LE_CODED || rxPhy != PHY_LE_CODED) {
                // The first read can race an accepted S=8 request. Spend
                // only the already permitted second read, within the same
                // PHY deadline. Never retry a downgrade after confirmation.
                if (phyReads == 1 && failedReads == 0 && !details.failed) return retryRead()
                report(Fault.BT_PHY)
                return
            }
            stopPhyCheck()
            confirmed = true
            stageEndsAt = SystemClock.elapsedRealtime() + CodedPolicy.COC_TIMEOUT_MS
            main.postDelayed(channelTimeout, CodedPolicy.COC_TIMEOUT_MS)
            connector.connect { link.device.createInsecureL2capChannel(psm) }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        event = null
        provider?.close()
        provider = null
        connector.close()
        advertising.close()
        stopScan()
        scans.shutdown()
        reconnect?.let { main.removeCallbacks(it) }
        reconnect = null
        main.removeCallbacks(gattTimeout)
        main.removeCallbacks(channelTimeout)
        stopPhyCheck()
        main.removeCallbacks(rssiTimeout)
        gatt?.let(::releaseGatt)
    }
}
