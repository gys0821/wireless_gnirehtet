package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.View
import android.widget.*

// Main-thread state. Keep the code out of notifications, saved instance state and logs.
internal object Link {
    var transport = Transport.AWARE
    var offered: Set<Transport> = emptySet()
    var standbyFast: Boolean? = null
    var switchOptions: Set<Transport> = emptySet()
    var switchTransport: ((Transport) -> Unit)? = null
    var cancelSwitch: (() -> Unit)? = null
    var refreshVisibility: (() -> Unit)? = null
    var classicVisible: Boolean? = null
    var classicVisibilityEstimated = false
    var visibilityResult: ((Int) -> Unit)? = null
    var renewingVisibility = false
    var message = R.string.idle
        private set
    var provider: Boolean? = null
        private set
    var sessionVersion = 0L
        private set
    var diagnostic: String? = null
        private set
    var frequencies: List<Int> = emptyList()
        private set
    var recoveries = 0
        private set
    var recoveryReason: String? = null
        private set
    var activeSince: Long? = null
        private set
    var deadlineMs: Long? = null
    var changeTimer: ((Int) -> Unit)? = null
    var timerPending = false
    var inspect: (() -> Snapshot)? = null
    var inspectRoutes: (() -> String)? = null
    var vpnReapproval: VpnReapproval? = null
    var reportProbe: ((ProbeResult, Long) -> Unit)? = null
    var listener: (() -> Unit)? = null
    private var starting = false
    val canEditAppRoutes get() = !starting && provider == null
    // Only the service can authorize a live receiver edit. This is separate
    // from permission to edit A's consent or change the transport.
    var receiverRoutes: ((AppRouteSelection) -> Boolean)? = null
    var retryReceiverRoutes: (() -> Unit)? = null
    var receiverChecking = false
    val canEditReceiverRoutes get() = !receiverChecking &&
        (canEditAppRoutes || (!starting && provider == false && receiverRoutes != null &&
            cancelSwitch == null && message != R.string.direct_switching && message != R.string.receiver_route_changing))

    fun clearReceiverRoutes() {
        receiverRoutes = null
        retryReceiverRoutes = null
    }

    var appVpnReady: Boolean? = null
        private set

    fun reserveAppRoutes() {
        starting = true
        listener?.invoke()
    }

    fun updateAppVpn(ready: Boolean?) {
        if (provider != false || appVpnReady == ready) return
        appVpnReady = ready
        listener?.invoke()
    }

    fun updateFrequencies(values: List<Int>) {
        // Android may report the new channel before a recovering transfer is active.
        if (provider == null) return
        val reported = values.filter { it > 0 }.distinct()
        if (reported == frequencies) return
        frequencies = reported
        listener?.invoke()
    }

    fun detachPath() {
        activeSince = null
        frequencies = emptyList()
    }

    fun updateRecovery(count: Int, reason: String?) {
        if (provider == null || (recoveries == count && recoveryReason == reason)) return
        recoveries = count
        recoveryReason = reason
        listener?.invoke()
    }

    fun show(status: Int, host: Boolean? = null, diagnostic: String? = null) {
        starting = false
        if (host != false || host != provider) appVpnReady = null
        val active = host != null && (status == R.string.active || status == R.string.dns_delay)
        if (host != false) {
            cancelSwitch = null
            clearReceiverRoutes()
        }
        if (host != true) {
            standbyFast = null
            classicVisible = null
            classicVisibilityEstimated = false
            visibilityResult = null
            refreshVisibility = null
            renewingVisibility = false
            deadlineMs = null
            changeTimer = null
            timerPending = false
        }
        if (host == null) {
            offered = emptySet()
            switchOptions = emptySet()
            switchTransport = null
        }
        if (host == null || host != provider) {
            sessionVersion++
            recoveries = 0
            recoveryReason = null
            frequencies = emptyList()
            activeSince = null
        }
        if (active) {
            if (activeSince == null) activeSince = SystemClock.elapsedRealtime()
        } else if (status != R.string.direct_switching && status != R.string.receiver_route_changing) {
            activeSince = null
            if (status != R.string.connecting) frequencies = emptyList()
        }
        message = status
        provider = host
        this.diagnostic = diagnostic
        listener?.invoke()
    }
}

class MainActivity : WgniActivity() {
    private companion object {
        const val START_PERMISSIONS = 1
        const val VPN_CONSENT = 2
        const val START_VISIBLE = 3
        const val RENEW_VISIBLE = 4
        const val SWITCH_PERMISSIONS = 5
        const val RECEIVER_VISIBLE = 6
        const val TERMUX_ACCESS = 7
        const val PENDING_CLASSIC = "classic_start_v2"
    }

    private data class SwitchRequest(
        val source: Transport,
        val target: Transport,
        val action: (Transport) -> Unit
    )

    // Keep the switch callback across rotation but never across process death or sessions.
    private data class Prompt(
        val requestCode: Int, val session: Long, val method: Transport, val host: Boolean,
        val switch: SwitchRequest?
    )

    private class Pending { var prompt: Prompt? = null }
    private lateinit var pending: Pending
    override fun onRetainNonConfigurationInstance(): Any = pending

    private fun expect(requestCode: Int, switch: SwitchRequest? = null) {
        pending.prompt = Prompt(requestCode, Link.sessionVersion, transport, host, switch)
    }

    private fun consume(requestCode: Int): Prompt? {
        val prompt = pending.prompt?.takeIf { it.requestCode == requestCode } ?: return null
        pending.prompt = null
        if (prompt.session != Link.sessionVersion || prompt.method != transport) return null
        val request = prompt.switch
        if (request == null) {
            if (Link.provider != null || prompt.host != host) return null
        } else if (Link.message == R.string.direct_recovery && Link.provider == false) {
            // A disappearing data path replaces the callback during Android's
            // prompt. The same receiver session may still select its target.
            // switchMethod rechecks the current source, offer and permissions.
            val action = Link.switchTransport ?: return null
            return prompt.copy(switch = request.copy(action = action))
        }
        return prompt
    }

    private var pendingClassic: Bundle? = null
    private val roles by lazy { findViewById<RadioGroup>(R.id.roles) }
    private val host get() = roles.checkedRadioButtonId == R.id.provider
    private val options by lazy { getSharedPreferences("choices", MODE_PRIVATE) }
    private val dns by lazy { DnsDialog(this, options) }
    private val routes by lazy { AppRouteStore(this) }
    private val receiverToggle by lazy { ReceiverVpnToggle(this, ::render) }
    private lateinit var codes: FixedCodes
    private lateinit var timer: TimerControls
    private val dialogs by lazy { CodeDialogs(this, codes) }
    private val classicDialogs by lazy { ClassicDeviceDialogs(this, { codes }, ::render) }
    private val toggle by lazy { findViewById<Button>(R.id.toggle) }
    private val picker by lazy { findViewById<Button>(R.id.transport_picker) }
    private val preferenceKey get() = transportKey(host)
    private val transport get() = if (Link.provider != null) Link.transport else options.selectedTransport(host)
    private var chooser: AlertDialog? = null
    private fun text(id: Int) = findViewById<TextView>(id)
    private val timing by lazy { text(R.id.link_timing) }
    private val tick = Runnable { renderTiming() }
    private var resumed = false
    private var wasRunning = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        pending = lastNonConfigurationInstance as? Pending ?: Pending()
        pendingClassic = state?.getBundle(PENDING_CLASSIC)
        ConnectionLog(this).recoverInterrupted()
        showScreen(R.layout.main)
        (application as? BuildVariant)?.install(this)
        findViewById<View>(R.id.settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<View>(R.id.open_log).setOnClickListener {
            startActivity(Intent(this, ConnectionLogActivity::class.java))
        }
        findViewById<View>(R.id.open_diagnostics).setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }
        codes = FixedCodes(this)
        timer = TimerControls(this, { codes }, ::render)
        picker.setOnClickListener { if (Link.provider == null) chooseTransport() }
        findViewById<CheckBox>(R.id.receiver_auto_switch).setOnClickListener {
            if (Link.canEditAppRoutes && !host) {
                options.edit().putBoolean(RECEIVER_AUTO_SWITCH, (it as CheckBox).isChecked).apply()
            }
            renderSelectors(Link.provider != null)
        }
        text(R.id.switch_transport).setOnClickListener {
            if (canSwitch()) Link.switchTransport?.let { chooseTransport(it) }
        }
        text(R.id.cancel_switch).setOnClickListener {
            if (Link.provider == false) Link.cancelSwitch?.invoke()
        }
        val config = resources.configuration
        if (config.screenWidthDp < 340 || config.fontScale > 1.3f) hideIcons(R.id.home_title)
        // Keep Log, Diagnostics and Settings in one row even with a large font.
        val toolbar = findViewById<LinearLayout>(R.id.home_toolbar)
        val available = (config.screenWidthDp.coerceAtMost(600) - 40) * resources.displayMetrics.density
        toolbar.measure(0, 0)
        if (config.screenWidthDp < 420 || config.fontScale > 1.05f || toolbar.measuredWidth > available) {
            hideIcons(R.id.open_log, R.id.open_diagnostics, R.id.settings)
            toolbar.measure(0, 0)
            if (toolbar.measuredWidth > available) {
                toolbar.orientation = LinearLayout.VERTICAL
                val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
                text(R.id.home_title).layoutParams = LinearLayout.LayoutParams(wrap, wrap)
            }
        }
        roles.check(if (options.getBoolean("host", true)) R.id.provider else R.id.receiver)
        roles.setOnCheckedChangeListener { _, _ ->
            if (Link.provider == null) {
                options.edit().putBoolean("host", host).apply()
                Link.show(R.string.idle)
            }
        }
        text(R.id.reveal).setOnClickListener { dialogs.reveal(host) }
        text(R.id.edit).setOnClickListener { dialogs.edit(host) }
        text(R.id.forget).setOnClickListener { dialogs.forget(host) }
        text(R.id.dns_edit).setOnClickListener { if (!host) dns.edit() }
        if (BuildConfig.APP_ROUTES) {
            findViewById<View>(R.id.app_route_controls).visibility = View.VISIBLE
            findViewById<View>(R.id.app_route_settings).bindVpnShortcut()
            text(R.id.app_routes_edit).setOnClickListener {
                if (!host && Link.canEditReceiverRoutes) startActivity(Intent(this, AppRouteActivity::class.java))
            }
        }
        text(R.id.bt_renew).setOnClickListener {
            if (canRenew() && !Link.renewingVisibility) {
                Link.renewingVisibility = true
                requestVisibility(RENEW_VISIBLE)
            }
        }
        toggle.setOnClickListener {
            if (Link.provider != null) {
                // Release TUN immediately even if Android still has this VPN service bound.
                startService(Intent(this, LinkService::class.java).setAction(LinkService.STOP))
            } else if (pending.prompt == null && !requestAccess(transport, START_PERMISSIONS)) begin()
        }
    }

    private fun hideIcons(vararg buttons: Int) {
        for (id in buttons) text(id).setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
    }

    private fun requestAccess(method: Transport, requestCode: Int, switch: SwitchRequest? = null): Boolean {
        val missing = setupPermissions(method, host, initial = switch == null).filterTo(mutableListOf()) {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return false
        if (ACCESS_FINE_LOCATION in missing) missing.add(ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33 && requestCode != SWITCH_PERMISSIONS) missing.add(POST_NOTIFICATIONS)
        expect(requestCode, switch)
        try {
            requestPermissions(missing.toTypedArray(), requestCode)
        } catch (_: RuntimeException) {
            pending.prompt = null
            if (hasTransportPermissions(method, host)) return false
            if (switch == null) rejected(method.permissionError)
            else Toast.makeText(this, method.permissionError, Toast.LENGTH_LONG).show()
        }
        return true
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        val prompt = consume(code) ?: return
        if (code == SWITCH_PERMISSIONS) {
            prompt.switch?.let { switchMethod(it, ask = false) }
            return
        }
        if (code == TERMUX_ACCESS) {
            if (!host || !RelaySettings(this).autoStart) return
            if (permissions.singleOrNull() != TermuxRelay.PERMISSION ||
                results.singleOrNull() != PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(TermuxRelay.PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                rejected(R.string.termux_permission)
                return
            }
        } else if (code != START_PERMISSIONS) return
        if (hasTransportPermissions(transport, host)) begin()
        else rejected(transport.permissionError)
    }

    private fun rejected(reason: Int) {
        ConnectionLog(this).record(host, LogEvent.FAILED, reason, transport = transport)
        Link.show(reason)
    }

    private fun begin() {
        transportError(transport, host)?.let { rejected(it); return }
        if (transport == Transport.AWARE && !awareLocationEnabled()) {
            rejected(R.string.permission)
            return
        }
        if (!host) {
            val consent = VpnService.prepare(this)
            if (consent != null) {
                expect(VPN_CONSENT)
                startActivityForResult(consent, VPN_CONSENT)
                return
            }
        }
        launch()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingClassic?.let { outState.putBundle(PENDING_CLASSIC, it) }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == START_VISIBLE) {
            // Android can approve a shorter duration than we requested.
            completeVisibility(result)
        } else if (code == RENEW_VISIBLE && Link.renewingVisibility) {
            // The original provider session owns the prompt, even across rotation.
            Link.renewingVisibility = false
            Link.visibilityResult?.invoke(result)
        } else if (code == RECEIVER_VISIBLE) {
            val prompt = consume(code) ?: return
            // Both approval and denial allow B to find A in the usual direction.
            if (prompt.switch != null) switchMethod(prompt.switch, ask = false, offerVisibility = false)
            else launch(offerVisibility = false)
        } else if (code == VPN_CONSENT && consume(code) != null) {
            if (result == RESULT_OK && !host) launch() else rejected(R.string.vpn_permission)
        }
    }

    private fun completeVisibility(seconds: Int, error: Int = R.string.bt_visibility) {
        val pending = pendingClassic ?: return
        pendingClassic = null
        if (Link.provider != null || !host || pending.getString("transport") != transport.name) return
        if (seconds > 0) {
            pending.putInt("visibleSeconds", seconds)
        } else {
            if (transport != Transport.AUTO || autoMethods().none { it != Transport.CLASSIC }) return rejected(error)
            pending.putBoolean("skipClassic", true)
        }
        if (!hasTransportPermissions(transport, host)) return rejected(transport.permissionError)
        transportError(transport, host)?.let { return rejected(it) }
        startLink(Intent(this, LinkService::class.java).putExtras(pending))
    }

    private fun showChooser(dialog: AlertDialog) {
        chooser = dialog
        dialog.setOnDismissListener { if (chooser === dialog) chooser = null }
        dialog.show()
    }

    private fun chooseTransport(switch: ((Transport) -> Unit)? = null) {
        val current = transport
        val choices = Transport.entries.filter { method ->
            if (switch != null) method != Transport.AUTO && (method == current || method in Link.switchOptions)
            else host || method != Transport.AUTO
        }
        val labels = choices.map { getString(it.label) }
        val title = if (switch == null) R.string.transport_method else R.string.switch_transport
        showChooser(AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), choices.indexOf(current)) { dialog, index ->
                dialog.dismiss()
                val target = choices[index]
                if (target != current) {
                    if (switch != null) switchMethod(SwitchRequest(current, target, switch), ask = true)
                    else if (Link.provider == null) {
                        options.edit().putString(preferenceKey, target.name).apply()
                        Link.show(R.string.idle)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null).create())
    }

    private fun canSwitch() = Link.provider == false && Link.cancelSwitch == null && !Link.receiverChecking &&
        Link.message != R.string.direct_switching && Link.message != R.string.receiver_route_changing &&
        Link.switchTransport != null && Link.switchOptions.any { it != Transport.AUTO && it != Link.transport }

    // An older permission prompt must never move a new receiver session.
    private fun switchMethod(request: SwitchRequest, ask: Boolean, offerVisibility: Boolean = true) {
        val (source, target, action) = request
        if (!canSwitch() || Link.switchTransport !== action || source != Link.transport ||
            target !in Link.switchOptions) return
        try {
            transportError(target, false)?.let { return Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            if (target == Transport.AWARE && !awareLocationEnabled()) {
                return Toast.makeText(this, R.string.permission, Toast.LENGTH_LONG).show()
            }
            if (ask && requestAccess(target, SWITCH_PERMISSIONS, request)) return
            if (!hasTransportPermissions(target, false)) {
                return Toast.makeText(this, target.permissionError, Toast.LENGTH_LONG).show()
            }
            if (offerVisibility && target == Transport.CLASSIC && requestReceiverVisibility(request)) return
            action(target)
        } catch (_: RuntimeException) {
            pending.prompt = null
            Toast.makeText(this, R.string.switch_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun canRenew() = Link.provider == true && when (Link.message) {
        R.string.waiting, R.string.fixed_waiting -> Link.transport == Transport.CLASSIC || Transport.CLASSIC in Link.offered
        R.string.active, R.string.switching, R.string.direct_recovery -> Transport.CLASSIC in Link.offered
        else -> false
    }

    private fun discoverable(): Boolean {
        // Android 12+ also requires SCAN to read the local visibility state.
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return try {
            getSystemService(BluetoothManager::class.java)?.adapter?.scanMode ==
                BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun visibilityIntent() = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
        .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)

    private fun requestReceiverVisibility(switch: SwitchRequest? = null): Boolean {
        // Receivers switching to a known device can dial it directly.
        if (switch != null && classicDialogs.useSavedClassic) return false
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        // Being visible does not itself grant permission to send a BLE
        // advertisement. Request visibility only if a beacon can be sent.
        if (discoverable() || !packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return false
        if (runCatching { getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeAdvertiser }
                .getOrNull() == null) return false
        expect(RECEIVER_VISIBLE, switch)
        return try {
            startActivityForResult(visibilityIntent(), RECEIVER_VISIBLE)
            true
        } catch (_: RuntimeException) {
            pending.prompt = null
            false
        }
    }

    private fun requestVisibility(request: Int) {
        try {
            startActivityForResult(visibilityIntent(), request)
        } catch (e: RuntimeException) {
            val reason = if (e is SecurityException) R.string.bt_permission else R.string.bt_visibility
            if (request == START_VISIBLE) completeVisibility(0, reason)
            else {
                Link.renewingVisibility = false
                Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun launch(offerVisibility: Boolean = true) {
        if (pendingClassic != null) return
        if (!host && (application as? BuildVariant)?.prepareReceiver(this) == false) return
        val intent = Intent(this, LinkService::class.java)
            .putExtra("host", host).putExtra("transport", transport.name)
        if (!host && transport == Transport.CLASSIC) {
            if (!hasTransportPermissions(transport, false)) return rejected(transport.permissionError)
            transportError(transport, false)?.let { return rejected(it) }
            val useSaved = classicDialogs.useSavedClassic
            if (offerVisibility && !useSaved && requestReceiverVisibility()) return
            // Only the choice crosses the service boundary. Read the encrypted
            // address locally and still authenticate the code on every socket.
            intent.putExtra("savedClassic", useSaved)
        }
        if (host && timer.selected) {
            if (!timer.prepare(intent)) return
            if (intent.getBooleanExtra(TermuxRelay.AUTO, false)) {
                if (!TermuxRelay.available(this)) return rejected(R.string.termux_unavailable)
                if (checkSelfPermission(TermuxRelay.PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                    // The PIN is already encrypted. Re-check the role, transport
                    // and VPN consent after the Android permission prompt.
                    timer.clearPin()
                    expect(TERMUX_ACCESS)
                    try {
                        requestPermissions(arrayOf(TermuxRelay.PERMISSION), TERMUX_ACCESS)
                    } catch (_: RuntimeException) {
                        pending.prompt = null
                        rejected(R.string.termux_permission)
                    }
                    return
                }
            }
        }
        val classic = transport == Transport.CLASSIC ||
            (transport == Transport.AUTO && Transport.CLASSIC in autoMethods())
        if (host && classic && !classicDialogs.skipVisibility && !discoverable()) {
            // Retain only launch choices across recreation, never the PIN or pairing code.
            pendingClassic = intent.extras
            requestVisibility(START_VISIBLE)
            return
        }
        startLink(intent)
    }

    private fun startLink(intent: Intent) {
        val method = transport
        if (BuildConfig.APP_ROUTES && host && routes.providerAllowed()) {
            // Confirm this exact VPN before every sharing session. A replacement
            // Network cannot inherit consent while the dialog is on screen.
            val cm = getSystemService(ConnectivityManager::class.java)
            fun currentVpn() = cm?.activeNetwork?.takeIf {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }?.networkHandle ?: 0L
            val handle = currentVpn()
            val prompt = AlertDialog.Builder(this).setTitle(R.string.app_routes_title)
            val auto = if (handle == 0L) {
                prompt.setMessage(R.string.app_routes_no_vpn)
                null
            } else {
                val view = layoutInflater.inflate(R.layout.app_route_approval, null, false)
                prompt.setView(view)
                val hint = view.findViewById<TextView>(R.id.app_route_approval_hint)
                view.findViewById<CheckBox>(R.id.app_route_auto_reapprove).apply {
                    setOnCheckedChangeListener { _, checked ->
                        hint.setText(if (checked) R.string.vpn_default_detail else R.string.vpn_manual_detail)
                        view.findViewById<View>(R.id.app_route_approval_warning).visibility =
                            if (checked) View.VISIBLE else View.GONE
                    }
                    isChecked = routes.automaticDefault()
                }
            }
            showChooser(prompt.setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.allow) { source, _ ->
                    if (chooser !== source || !resumed || !Link.canEditAppRoutes || !host ||
                        transport != method || !routes.providerAllowed()) return@setPositiveButton
                    if (handle != 0L && currentVpn() != handle) {
                        Toast.makeText(this, R.string.app_routes_reapprove_failed, Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    if (auto?.isChecked == true) intent.putExtra("appRouteAutoReapprove", true)
                    dispatchLink(intent.putExtra("appRouteVpnHandle", handle))
                }.create())
            return
        }
        dispatchLink(intent)
    }

    private fun dispatchLink(intent: Intent) {
        try {
            if (BuildConfig.APP_ROUTES) Link.reserveAppRoutes()
            startForegroundService(intent)
            timer.clearPin()
        } catch (_: RuntimeException) {
            rejected(R.string.failed)
        }
    }

    override fun onResume() {
        super.onResume()
        Link.refreshVisibility?.invoke()
        Link.listener = ::render
        resumed = true
        render()
    }

    override fun onPause() {
        if (Link.listener == ::render) Link.listener = null
        resumed = false
        timing.removeCallbacks(tick)
        chooser?.dismiss()
        chooser = null
        timer.dismiss()
        if (BuildConfig.APP_ROUTES) receiverToggle.dismiss()
        dialogs.dismiss()
        classicDialogs.dismiss()
        dns.dismiss()
        super.onPause()
    }

    private fun renderTiming() {
        timing.removeCallbacks(tick)
        val since = Link.activeSince
        val deadline = Link.deadlineMs
        if (!resumed || (since == null && deadline == null)) {
            timing.visibility = View.GONE
            timing.text = ""
            return
        }
        val now = SystemClock.elapsedRealtime()
        val connection = since?.let {
            val elapsed = DateUtils.formatElapsedTime((now - it) / 1000)
            getString(R.string.link_duration, elapsed)
        }
        val countdown = deadline?.let {
            val seconds = ((it - now).coerceAtLeast(0) + 999) / 1000
            getString(R.string.timer_remaining, DateUtils.formatElapsedTime(seconds))
        }
        timing.text = if (countdown == null) connection else SpannableStringBuilder(countdown).apply {
            setSpan(ForegroundColorSpan(getColor(R.color.focus)), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(1.2f), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (connection != null) append('\n').append(connection)
        }
        timing.visibility = View.VISIBLE
        // Align the next tick with the deadline even after a late UI refresh.
        val remaining = deadline?.minus(SystemClock.elapsedRealtime())
        if (remaining == null) timing.postDelayed(tick, 1000)
        else if (remaining > 0) timing.postDelayed(tick, (remaining - 1) % 1000 + 1)
    }

    private fun render() {
        val running = Link.provider != null
        renderSelectors(running)
        val saved = codes.exists(host)
        val unavailable = if (running) null else transportError(transport, host)
        timer.render(host, running)
        renderCodes(running, saved)
        val classic = !running && saved && (transport == Transport.CLASSIC ||
            (host && transport == Transport.AUTO && Transport.CLASSIC in autoMethods(requireGrants = false)))
        classicDialogs.render(classic, host)
        renderStatus(running, unavailable, saved)
        if (running || host) dns.dismiss()
        val summary = if (host) null else dns.summary()
        findViewById<View>(R.id.dns_controls).visibility = if (host) View.GONE else View.VISIBLE
        text(R.id.dns_summary).text = summary ?: getString(R.string.dns_needs_edit)
        text(R.id.dns_edit).visibility = if (running) View.GONE else View.VISIBLE
        toggle.isEnabled = running || (unavailable == null && saved && (host || summary != null))
        if (BuildConfig.APP_ROUTES) {
            val editable = Link.canEditAppRoutes
            if (!running && !editable) toggle.isEnabled = false
            val summary = text(R.id.app_routes_summary)
            val canEditB = !host && Link.canEditReceiverRoutes
            text(R.id.app_routes_edit).visibility = if (canEditB) View.VISIBLE else View.GONE
            val quick = text(R.id.receiver_vpn_toggle)
            if (!canEditB) {
                receiverToggle.dismiss()
                quick.visibility = View.GONE
            }
            val retry = Link.retryReceiverRoutes
            text(R.id.receiver_route_retry).apply {
                visibility = if (canEditB && retry != null) View.VISIBLE else View.GONE
                setOnClickListener { if (retry === Link.retryReceiverRoutes) retry?.invoke() }
            }
            if (host) {
                summary.text = providerVpnSummary(routes)
                val allowed = if (running) Link.vpnReapproval != null else routes.providerAllowed()
                summary.setTextColor(getColor(if (allowed) R.color.focus else R.color.secondary))
            } else {
                val selection = routes.readForDisplay()
                summary.showReceiverVpn(selection)
                if (canEditB) receiverToggle.render(quick, selection)
                if (!running && (selection == null || (selection.enabled && !transport.supportsFixedAppRoutes))) {
                    toggle.isEnabled = false
                }
            }
            text(R.id.app_routes_warning).visibility =
                if (Link.receiverRouteLocked) View.VISIBLE else View.GONE
        }
        toggle.isActivated = running
        toggle.setCompoundDrawablesRelativeWithIntrinsicBounds(
            0, 0, if (running) R.drawable.ic_stop else R.drawable.ic_next, 0)
        toggle.setText(when {
            running && host -> R.string.stop_allowing
            running -> R.string.stop
            host -> R.string.allow
            else -> R.string.start_receiver
        })
    }

    private fun renderSelectors(running: Boolean) {
        if (running != wasRunning) {
            findViewById<ScrollView>(R.id.options_scroll).scrollTo(0, 0)
            wasRunning = running
        }
        findViewById<View>(R.id.selectors).visibility = if (running) View.GONE else View.VISIBLE
        if (running) {
            roles.check(if (Link.provider == true) R.id.provider else R.id.receiver)
            // Persist the receiver's working radio, never an unconfirmed switch target.
            if (!host && Link.activeSince != null && Link.message != R.string.direct_switching && transport != Transport.AUTO &&
                options.getString(preferenceKey, null) != transport.name) {
                options.edit().putString(preferenceKey, transport.name).apply()
            }
        }
        picker.isEnabled = !running
        picker.setText(transport.label)
        text(R.id.transport_intro).setText(transport.intro)
        findViewById<CheckBox>(R.id.receiver_auto_switch).apply {
            visibility = if (host || running) View.GONE else View.VISIBLE
            isChecked = receiverAutoSwitch()
            text(R.id.receiver_auto_help).visibility =
                if (!host && !running && isChecked) View.VISIBLE else View.GONE
        }
        for (i in 0 until roles.childCount) roles.getChildAt(i).isEnabled = !running
    }

    private fun renderStatus(running: Boolean, unavailable: Int?, saved: Boolean) {
        val hasDiagnostic = Link.diagnostic != null
        val showResult = hasDiagnostic || Link.message == R.string.timer_expired || Link.message == R.string.timer_relay_lost
        val status = when {
            showResult -> Link.message
            unavailable != null -> unavailable
            !saved && Link.message == R.string.idle -> R.string.fixed_missing
            else -> Link.message
        }
        val ready = status == R.string.idle || status == R.string.active
        val accent = when {
            ready -> R.color.focus
            !running || hasDiagnostic || status == R.string.dns_delay || status == R.string.direct_recovery ->
                R.color.status_warn
            else -> R.color.secondary
        }
        text(R.id.transport).apply {
            val mode = if (running) getString(R.string.session_mode,
                getString(if (host) R.string.provider else R.string.receiver),
                getString(R.string.fixed)) else null
            text = listOfNotNull(getString(transport.label), mode).joinToString("\n")
            setTextColor(getColor(accent))
            compoundDrawableTintList = getColorStateList(accent)
        }
        val brief = ready || status == R.string.waiting || status == R.string.fixed_waiting || status == R.string.connecting
        val room = resources.configuration.run { fontScale <= 1.15f && screenWidthDp >= 360 }
        findViewById<View>(R.id.devices).visibility = if (brief && room) View.VISIBLE else View.GONE
        text(R.id.state).apply {
            if (status == R.string.direct_switching && Link.diagnostic != null) text = Link.diagnostic
            else setText(status)
            textSize = if (ready) 23f else if (brief) 20f else 17f
        }
        renderTiming()
        text(R.id.auto_methods).apply {
            val methods = Link.offered.takeIf { it.isNotEmpty() }?.let { offered ->
                getString(R.string.auto_methods, offered.joinToString(" · ") { getString(it.label) })
            }
            val standby = Link.standbyFast?.let {
                getString(if (it) R.string.log_standby_fast else R.string.log_standby_low)
            }
            text = listOfNotNull(methods, standby).joinToString("\n")
            visibility = if (running && host && text.isNotEmpty()) View.VISIBLE else View.GONE
        }
        val change = canSwitch()
        text(R.id.switch_transport).visibility = if (change) View.VISIBLE else View.GONE
        val cancel = Link.provider == false && Link.cancelSwitch != null
        text(R.id.cancel_switch).visibility = if (cancel) View.VISIBLE else View.GONE
        val renew = canRenew()
        text(R.id.bt_renew).visibility = if (renew) View.VISIBLE else View.GONE
        text(R.id.bt_visibility_status).apply {
            visibility = if (renew) View.VISIBLE else View.GONE
            val visible = Link.classicVisible
            setText(when (visible) {
                true -> if (Link.classicVisibilityEstimated) R.string.bt_visibility_estimated else R.string.bt_visible
                false -> if (Link.classicVisibilityEstimated) R.string.bt_visibility_expired else R.string.bt_hidden
                null -> R.string.bt_visibility_unknown
            })
            setTextColor(getColor(when (visible) {
                true -> if (Link.classicVisibilityEstimated) R.color.secondary else R.color.focus
                false -> R.color.status_warn
                null -> R.color.secondary
            }))
        }
        text(R.id.help).apply {
            visibility = when {
                cancel || renew || change || status == R.string.active || status == R.string.direct_recovery -> View.VISIBLE
                running || status == unavailable -> View.GONE
                else -> View.VISIBLE
            }
            setText(when {
                cancel -> R.string.cancel_switch_help
                status == R.string.direct_recovery -> if (renew || (change && Transport.CLASSIC in Link.switchOptions))
                    R.string.direct_recovery_classic_help else R.string.direct_recovery_help
                status == R.string.active && Link.diagnostic == getString(R.string.switch_failed) -> R.string.switch_failed
                change && transport != Transport.CLASSIC && Transport.CLASSIC in Link.switchOptions -> R.string.switch_hint
                change -> R.string.switch_hint_no_classic
                renew -> R.string.bt_renew_help
                status == R.string.active -> R.string.active_hint
                showResult && unavailable != null -> unavailable
                host && timer.selected -> R.string.timer_help
                host -> R.string.fixed_provider_help
                else -> R.string.fixed_receiver_help
            })
        }
    }

    private fun renderCodes(running: Boolean, saved: Boolean) {
        text(R.id.saved_status).setText(when {
            !saved -> if (host) R.string.host_code else R.string.receiver_code
            host -> R.string.fixed_saved_host
            else -> R.string.fixed_saved_receiver
        })
        text(R.id.reveal).visibility = if (saved) View.VISIBLE else View.GONE
        text(R.id.edit).apply {
            visibility = if (running) View.GONE else View.VISIBLE
            setText(if (saved) R.string.edit_code else R.string.set_code)
        }
        text(R.id.forget).visibility = if (saved && !running) View.VISIBLE else View.GONE
        text(R.id.safety).setText(if (host) R.string.fixed_notice else R.string.receiver_safety)
    }
}
