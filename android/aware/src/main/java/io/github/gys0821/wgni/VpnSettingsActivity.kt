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
    val label = context.appRouteSummary(selection)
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

class VpnSettingsActivity : WgniActivity() {
    private val choices by lazy { getSharedPreferences("choices", MODE_PRIVATE) }
    private val store by lazy { AppRouteStore(this) }
    private val provider get() = Link.provider ?: choices.getBoolean("host", true)
    private val aware by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) }
    private var disableDialog: AlertDialog? = null
    private fun view(id: Int) = findViewById<View>(id)
    private fun text(id: Int) = findViewById<TextView>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showScreen(R.layout.vpn_settings)
        view(R.id.back).setOnClickListener { finish() }
        view(R.id.vpn_use_aware).setOnClickListener {
            if (Link.canEditAppRoutes && aware) {
                choices.edit().putString(transportKey(provider), Transport.AWARE.name).apply()
                Link.show(R.string.idle)
            }
        }
        view(R.id.app_routes_allow).setOnClickListener {
            store.setProviderAllowed((it as CheckBox).isChecked)
            render()
        }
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
            if (Link.canEditAppRoutes) startActivity(Intent(this, AppRouteActivity::class.java))
        }
        view(R.id.app_routes_disable).setOnClickListener {
            if (!Link.canEditAppRoutes) return@setOnClickListener
            disableDialog = AlertDialog.Builder(this).setTitle(R.string.app_routes_disable)
                .setMessage(R.string.app_routes_disable_note)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.app_routes_disable) { dialog, _ ->
                    if (dialog !== disableDialog || !Link.canEditAppRoutes) return@setPositiveButton
                    val previous = store.readForDisplay() ?: AppRouteSelection()
                    store.save(previous.copy(enabled = false))
                    render()
                }.show()
        }
    }

    private fun showSettingsHint() {
        Toast.makeText(this, R.string.vpn_settings_missing, Toast.LENGTH_LONG).show()
    }

    private fun render() {
        val editable = Link.canEditAppRoutes
        if (!editable) dismissDisable()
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
        text(R.id.vpn_mode_note).setText(when {
            !aware -> R.string.bt_aware_unsupported
            method != Transport.AWARE -> R.string.app_routes_aware
            else -> R.string.vpn_how
        })
        view(R.id.vpn_use_aware).visibility =
            if (editable && aware && method != Transport.AWARE) View.VISIBLE else View.GONE
        view(R.id.vpn_open_diagnostics).visibility = if (Link.provider != null) View.VISIBLE else View.GONE
        view(R.id.app_routes_locked).visibility = if (editable) View.GONE else View.VISIBLE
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
        val selection = store.readForDisplay()
        text(R.id.app_routes_summary).showReceiverVpn(selection)
        view(R.id.app_routes_edit).isEnabled = editable
        view(R.id.app_routes_disable).apply {
            visibility = if (selection?.enabled == false) View.GONE else View.VISIBLE
            isEnabled = editable
        }
    }

    private fun dismissDisable() {
        disableDialog?.dismiss()
        disableDialog = null
    }

    override fun onResume() {
        super.onResume()
        Link.listener = ::render
        render()
    }

    override fun onPause() {
        if (Link.listener == ::render) Link.listener = null
        dismissDisable()
        super.onPause()
    }
}
