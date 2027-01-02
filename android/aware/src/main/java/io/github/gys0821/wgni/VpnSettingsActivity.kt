package io.github.gys0821.wgni

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

// Auto is A's offer policy. B always chooses a physical transport.
internal val Transport.supportsFixedAppRoutes: Boolean
    get() = this != Transport.AUTO

internal val Link.receiverRouteLocked: Boolean
    get() = provider == false && !receiverChecking && receiverRoutes == null && cancelSwitch == null &&
        (message == R.string.active || message == R.string.dns_delay)

internal fun transportKey(host: Boolean) = if (host) "provider_transport" else "transport"

internal fun SharedPreferences.selectedTransport(host: Boolean): Transport {
    val name = getString(transportKey(host), null)
    return Transport.entries.firstOrNull { it.name == name && (host || it != Transport.AUTO) }
        ?: if (host) Transport.AUTO else Transport.AWARE
}

internal fun View.bindVpnShortcut() {
    visibility = View.VISIBLE
    setOnClickListener { context.startActivity(Intent(context, VpnSettingsActivity::class.java)) }
}

internal fun TextView.showReceiverVpn(selection: AppRouteSelection?) {
    val label = if (Link.receiverChecking) context.getString(R.string.app_route_verifying)
        else context.appRouteSummary(selection)
    if (text.toString() != label) text = label
    setTextColor(context.getColor(when {
        selection == null -> R.color.status_warn
        !selection.enabled -> R.color.secondary
        Link.provider == false && Link.appVpnReady == false -> R.color.status_warn
        else -> R.color.focus
    }))
}

// The settings summary describes the saved policy. During a session use
// the service's recovery mode, which may differ from the saved default.
internal fun Context.providerVpnSummary(store: AppRouteStore): String {
    val owner = Link.vpnReapproval
    return getString(when {
        Link.provider == true && owner == null -> R.string.vpn_not_used
        Link.provider == true && owner?.automatic == true -> R.string.vpn_session_auto
        Link.provider == true -> R.string.vpn_session_manual
        !store.providerAllowed() -> R.string.vpn_allow_off
        store.automaticDefault() -> R.string.vpn_allow_auto
        else -> R.string.vpn_allow_manual
    })
}

// A delayed dialog or package lookup may only act on the selection and
// receiver session that opened it. Capture these before dispatching any work.
internal class ReceiverEdit(val saved: AppRouteSelection?) {
    private val session = Link.sessionVersion
    private val receiver = Link.receiverRoutes
    private val method = Link.transport.takeIf { Link.provider == false }
    val current get() = Link.canEditReceiverRoutes && session == Link.sessionVersion &&
        receiver === Link.receiverRoutes && (method == null || method == Link.transport)

    fun save(store: AppRouteStore, selection: AppRouteSelection) =
        current && store.readForDisplay() == saved && store.save(selection)
}

// Both B shortcuts share the same confirmation and stale-session checks.
// Disabling only changes the routing choice. The app list stays on B.
internal class ReceiverVpnToggle(private val screen: WgniActivity, private val redraw: () -> Unit) {
    private val store by lazy { AppRouteStore(screen) }
    private var confirmation: AlertDialog? = null
    private var pending: ReceiverEdit? = null

    fun render(button: TextView, selection: AppRouteSelection?) {
        pending?.let { if (!it.current || selection != it.saved) dismiss() }
        val turnOn = selection?.enabled == false
        button.visibility = if (selection?.enabled == false && selection.rules.isEmpty()) View.GONE else View.VISIBLE
        button.isEnabled = Link.canEditReceiverRoutes && pending == null
        button.setText(when {
            turnOn && pending != null -> R.string.app_route_verifying
            turnOn -> R.string.app_routes_enable
            else -> R.string.app_routes_disable
        })
        button.setOnClickListener {
            if (pending != null || !Link.canEditReceiverRoutes || screen.isFinishing || screen.isDestroyed)
                return@setOnClickListener
            if (store.readForDisplay() != selection) return@setOnClickListener redraw()
            val edit = ReceiverEdit(selection)
            pending = edit
            if (selection?.enabled == false) enable(edit, selection.copy(enabled = true))
            else confirmOff(edit)
        }
    }

    private fun enable(edit: ReceiverEdit, selection: AppRouteSelection) {
        // Live changes are verified again by the service against the current
        // packages. With no service, verify before enabling a saved list.
        if (Link.receiverRoutes != null) return complete(edit, selection)
        redraw()
        thread(name = "WGNI VPN selection") {
            val valid = runCatching {
                AppRouteResolver(screen.applicationContext).resolve(selection) != null
            }.getOrDefault(false)
            screen.runOnUiThread { complete(edit, selection.takeIf { valid }) }
        }
    }

    private fun confirmOff(edit: ReceiverEdit) {
        val note = if (Link.provider == false) R.string.app_routes_disable_live
            else R.string.app_routes_disable_note
        confirmation = AlertDialog.Builder(screen).setTitle(R.string.app_routes_disable)
            .setMessage(note)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.app_routes_disable) { dialog, _ ->
                if (dialog === confirmation) {
                    complete(edit, edit.saved?.copy(enabled = false) ?: AppRouteSelection())
                }
            }.setOnDismissListener { dialog ->
                if (dialog === confirmation) {
                    confirmation = null
                    pending = null
                    redraw()
                }
            }.show()
    }

    private fun complete(edit: ReceiverEdit, selection: AppRouteSelection?) {
        if (pending !== edit || screen.isFinishing || screen.isDestroyed) return
        pending = null
        if (edit.current && (selection == null || !edit.save(store, selection))) {
            Toast.makeText(screen, R.string.app_routes_apply_failed, Toast.LENGTH_LONG).show()
        }
        redraw()
    }

    fun dismiss() {
        val dialog = confirmation
        pending = null
        confirmation = null
        dialog?.dismiss()
    }
}

class VpnSettingsActivity : WgniActivity() {
    private val choices by lazy { getSharedPreferences("choices", MODE_PRIVATE) }
    private val store by lazy { AppRouteStore(this) }
    private val provider get() = Link.provider ?: choices.getBoolean("host", true)
    private val aware by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) }
    private val classic by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH) }
    private val coded by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) }
    private val receiverToggle = ReceiverVpnToggle(this, ::render)
    private var relay: RelayInstallation.Details? = null
    private fun view(id: Int) = findViewById<View>(id)
    private fun text(id: Int) = findViewById<TextView>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showScreen(R.layout.vpn_settings)
        view(R.id.back).setOnClickListener { finish() }
        view(R.id.app_routes_allow).setOnClickListener {
            store.setProviderAllowed((it as CheckBox).isChecked)
            relay = RelayInstallation.details(this)
            render()
        }
        view(R.id.vpn_separate_relay).setOnClickListener {
            val enabled = (it as CheckBox).isChecked
            relay = RelayInstallation.details(this)
            if (!enabled || relay != null) store.setSeparateRelay(enabled)
            render()
        }
        view(R.id.vpn_open_relay).setOnClickListener { openRelay() }
        view(R.id.vpn_auto_default).setOnClickListener {
            store.setAutomaticDefault((it as CheckBox).isChecked)
            render()
        }
        view(R.id.vpn_open_diagnostics).setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }
        view(R.id.vpn_android_settings).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
            } catch (_: ActivityNotFoundException) {
                showSettingsHint()
            } catch (_: SecurityException) {
                showSettingsHint()
            }
        }
        view(R.id.app_routes_edit).setOnClickListener {
            if (Link.canEditReceiverRoutes) startActivity(Intent(this, AppRouteActivity::class.java))
        }
    }

    private fun showSettingsHint() {
        Toast.makeText(this, R.string.vpn_settings_missing, Toast.LENGTH_LONG).show()
    }

    private fun openRelay() {
        // The package can be removed or replaced while settings are open.
        relay = RelayInstallation.details(this)
        render()
        try {
            relay?.launcher?.let {
                startActivity(it)
                return
            }
        } catch (_: ActivityNotFoundException) {
            // The launcher disappeared after verification.
        } catch (_: SecurityException) {
            // The launcher is no longer accessible.
        }
        Toast.makeText(this, R.string.vpn_relay_open_failed, Toast.LENGTH_LONG).show()
    }

    private fun renderRelay(details: RelayInstallation.Details?) {
        view(R.id.vpn_open_relay).visibility = if (details?.launcher != null) View.VISIBLE else View.GONE
        val version = text(R.id.vpn_relay_version)
        version.visibility = if (details == null) View.GONE else View.VISIBLE
        if (details == null) return
        val recommended = RelayContract.RECOMMENDED_RELAY_BUILD
        val older = details.build < recommended
        val label = getString(R.string.vpn_relay_version, details.version, details.build)
        version.text = if (older) getString(R.string.vpn_relay_update, label, recommended) else label
        version.setTextColor(getColor(if (older) R.color.status_warn else R.color.focus))
    }

    private fun render() {
        val editable = Link.canEditAppRoutes
        val receiverEditable = Link.canEditReceiverRoutes
        val host = provider
        val method = if (Link.provider == null) choices.selectedTransport(host) else Link.transport
        val role = getString(if (host) R.string.provider else R.string.receiver)
        val roles = findViewById<LinearLayout>(R.id.vpn_roles)
        val first = view(if (host) R.id.vpn_provider_panel else R.id.vpn_receiver_panel)
        if (roles.getChildAt(0) !== first) {
            roles.removeView(first)
            roles.addView(first, 0)
        }
        text(R.id.vpn_mode).text = getString(R.string.vpn_active_transport, role, getString(method.label))
        val retry = Link.retryReceiverRoutes?.takeIf { Link.provider == false && receiverEditable }
        view(R.id.receiver_route_retry).apply {
            visibility = if (retry == null) View.GONE else View.VISIBLE
            setOnClickListener { if (retry === Link.retryReceiverRoutes) retry?.invoke() }
        }
        text(R.id.vpn_mode_note).setText(when {
            Link.receiverChecking -> R.string.app_route_verifying
            retry != null -> Link.message
            Link.provider == false && receiverEditable -> R.string.app_routes_live_note
            Link.receiverRouteLocked -> R.string.vpn_session_locked
            Link.provider == false -> Link.message
            method == Transport.AWARE && !aware -> R.string.bt_aware_unsupported
            method == Transport.CLASSIC && !classic -> R.string.bt_unsupported
            method == Transport.CODED && !coded -> R.string.coded_unsupported
            else -> R.string.vpn_how
        })
        text(R.id.vpn_transport_note).apply {
            val note = when {
                Link.provider == false && receiverEditable && retry == null &&
                    Link.switchOptions.any { it != method } -> R.string.vpn_switch_help
                editable && method == Transport.AUTO -> R.string.vpn_auto_help
                editable && method == Transport.CODED && coded -> R.string.vpn_coded_help
                else -> null
            }
            visibility = if (note == null) View.GONE else View.VISIBLE
            if (note != null) setText(note)
        }
        view(R.id.vpn_open_diagnostics).visibility = if (Link.provider != null) View.VISIBLE else View.GONE
        view(R.id.app_routes_locked).visibility =
            if (!receiverEditable && host) View.VISIBLE else View.GONE
        view(R.id.vpn_provider_panel).visibility = if (Link.provider == false) View.GONE else View.VISIBLE
        // The external client belongs on A. Opening Android VPN settings on B
        // could lead the user to replace WGNI's receiver VPN.
        view(R.id.vpn_android_settings).visibility = if (host) View.VISIBLE else View.GONE
        val allowed = store.providerAllowed()
        findViewById<CheckBox>(R.id.app_routes_allow).apply {
            isChecked = allowed
            isEnabled = editable
        }
        view(R.id.vpn_automatic_options).visibility = if (allowed) View.VISIBLE else View.GONE
        findViewById<CheckBox>(R.id.vpn_auto_default).apply {
            isChecked = store.automaticDefault()
            isEnabled = editable && allowed
            text(R.id.vpn_default_note).setText(if (isChecked) R.string.vpn_default_on else R.string.vpn_default_off)
        }
        val separate = allowed && store.separateRelay()
        val relayAvailable = relay != null
        findViewById<CheckBox>(R.id.vpn_separate_relay).apply {
            isChecked = separate
            isEnabled = editable && allowed && (relayAvailable || separate)
        }
        text(R.id.vpn_relay_status).apply {
            setText(when {
                !relayAvailable && separate -> R.string.vpn_relay_unavailable
                !relayAvailable -> R.string.vpn_relay_install
                separate -> R.string.vpn_relay_selected
                else -> R.string.vpn_relay_installed
            })
            setTextColor(getColor(if (separate && !relayAvailable) R.color.status_warn else R.color.secondary))
        }
        renderRelay(relay)
        text(R.id.vpn_provider_note).setText(if (separate) R.string.vpn_relay_setup else R.string.app_routes_provider_note)
        val selection = store.readForDisplay()
        text(R.id.app_routes_summary).showReceiverVpn(selection)
        view(R.id.app_routes_edit).isEnabled = receiverEditable
        receiverToggle.render(text(R.id.app_routes_disable), selection)
    }

    override fun onResume() {
        super.onResume()
        relay = RelayInstallation.details(this)
        Link.listener = ::render
        render()
    }

    override fun onPause() {
        if (Link.listener == ::render) Link.listener = null
        receiverToggle.dismiss()
        super.onPause()
    }
}
