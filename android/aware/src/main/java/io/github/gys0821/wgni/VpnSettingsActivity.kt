package io.github.gys0821.wgni

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.CheckBox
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

// Disabling only changes the routing choice. The app list stays on B.
internal class ReceiverVpnToggle(private val screen: WgniActivity, private val redraw: () -> Unit) {
    // Keep only the edit in memory while Android recreates the UI. All
    // ticket checks and commits run on the main thread.
    companion object {
        private var activation: ReceiverEdit? = null
        val verifying get() = activation != null

        private fun verify(app: Context, edit: ReceiverEdit, selection: AppRouteSelection) {
            activation = edit
            val main = Handler(Looper.getMainLooper())
            thread(name = "WGNI VPN selection") {
                val valid = runCatching { AppRouteResolver(app).resolve(selection) != null }.getOrDefault(false)
                main.post {
                    if (activation !== edit) return@post
                    activation = null
                    val receiver = !app.getSharedPreferences("choices", Context.MODE_PRIVATE).getBoolean("host", true)
                    if (receiver && edit.current && (!valid || !edit.save(AppRouteStore(app), selection))) {
                        Toast.makeText(AppLanguage.localized(app), R.string.app_routes_apply_failed, Toast.LENGTH_LONG).show()
                    }
                    Link.listener?.invoke()
                }
            }
        }
    }

    private val store by lazy { AppRouteStore(screen) }
    private var confirmation: AlertDialog? = null
    private var pending: ReceiverEdit? = null
    private var progress: AlertDialog? = null

    private fun showProgress(edit: ReceiverEdit?) {
        if (edit == null) {
            progress?.dismiss()
            progress = null
        } else if (progress == null && !screen.isFinishing && !screen.isDestroyed) {
            val dialog = AlertDialog.Builder(screen)
                .setTitle(R.string.app_route_verifying)
                .setMessage(R.string.vpn_activation_pending)
                .setCancelable(false)
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            progress = dialog
            // Detach the ticket in this click, before a queued result can apply.
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                if (dialog === progress && activation === edit) {
                    activation = null
                    redraw()
                }
            }
        }
    }

    fun render(button: TextView, selection: AppRouteSelection?) {
        pending?.let { if (!it.current || selection != it.saved) dismiss() }
        activation?.let { if (!it.current || selection != it.saved) activation = null }
        showProgress(activation)
        val turnOn = selection?.enabled == false
        button.visibility = if (selection?.enabled == false && selection.rules.isEmpty()) View.GONE else View.VISIBLE
        button.isEnabled = Link.canEditReceiverRoutes && pending == null && !verifying
        button.setText(when {
            turnOn && verifying -> R.string.app_route_verifying
            turnOn -> R.string.app_routes_enable
            else -> R.string.app_routes_disable
        })
        button.setOnClickListener {
            if (verifying || pending != null || !Link.canEditReceiverRoutes || screen.isFinishing || screen.isDestroyed)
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
        pending = null
        verify(screen.applicationContext, edit, selection)
        redraw()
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
        showProgress(null)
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
    private val bridge by lazy { OpenVpnSetup(this) { active && provider && store.providerAllowed() } }
    private val reapprove by lazy { view(R.id.vpn_reapprove) }
    private var confirmation: Confirmation? = null
    private var active = false
    private val live = Runnable { renderVpn() }
    private val receiverToggle = ReceiverVpnToggle(this, ::render)
    private fun view(id: Int) = findViewById<View>(id)
    private fun text(id: Int) = findViewById<TextView>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showScreen(R.layout.vpn_settings)
        view(R.id.back).setOnClickListener { if (provider || !ReceiverVpnToggle.verifying) finish() }
        view(R.id.app_routes_allow).setOnClickListener {
            if (provider && Link.canEditAppRoutes) store.setProviderAllowed((it as CheckBox).isChecked)
            render()
        }
        view(R.id.vpn_auto_default).setOnClickListener {
            if (provider && Link.canEditAppRoutes && store.providerAllowed()) store.setAutomaticDefault((it as CheckBox).isChecked)
            render()
        }
        view(R.id.vpn_open_diagnostics).setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }
        reapprove.setOnClickListener { confirmVpn() }
        bridge.bind()
        view(R.id.app_routes_edit).setOnClickListener {
            if (!provider && !ReceiverVpnToggle.verifying && Link.canEditReceiverRoutes)
                startActivity(Intent(this, AppRouteActivity::class.java))
        }
    }

    private fun render() {
        val editable = Link.canEditAppRoutes
        val receiverEditable = Link.canEditReceiverRoutes
        val host = provider
        val method = if (Link.provider == null) choices.selectedTransport(host) else Link.transport
        val role = getString(if (host) R.string.provider else R.string.receiver)
        view(R.id.vpn_provider_panel).visibility = if (host) View.VISIBLE else View.GONE
        view(R.id.vpn_receiver_panel).visibility = if (host) View.GONE else View.VISIBLE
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
        renderVpn()
        if (!host) {
            view(R.id.app_routes_allow).isEnabled = false
            view(R.id.vpn_auto_default).isEnabled = false
            val selection = store.readForDisplay()
            text(R.id.app_routes_summary).showReceiverVpn(selection)
            receiverToggle.render(text(R.id.app_routes_disable), selection)
            view(R.id.app_routes_edit).isEnabled = receiverEditable && !ReceiverVpnToggle.verifying
            return
        }
        receiverToggle.dismiss()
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
    }

    // A replacement sharing session or VPN cannot inherit an open prompt.
    private class Confirmation(
        val owner: VpnReapproval, val state: VpnRecoveryState, val dialog: AlertDialog
    ) {
        private val session = Link.sessionVersion
        fun matches(current: VpnReapproval?, status: VpnRecoveryState?) =
            session == Link.sessionVersion && current === owner && state == status
    }

    private fun approvalSource() = Link.vpnReapproval?.takeIf {
        BuildConfig.APP_ROUTES && active && !isFinishing && Link.provider == true
    }

    private fun dismissVpn() {
        val pending = confirmation
        confirmation = null
        pending?.dialog?.dismiss()
    }

    private fun renderVpn() {
        reapprove.removeCallbacks(live)
        if (!active) return
        val owner = approvalSource()
        val state = owner?.status()
        if (confirmation?.matches(owner, state) == false) dismissVpn()
        val automatic = owner?.automatic == true
        val summary = if (owner != null) Link.inspectRoutes?.invoke() else null
        text(R.id.live_summary).apply {
            if (text.toString() != summary.orEmpty()) showText(summary)
        }
        bridge.render()
        if (owner != null) reapprove.postDelayed(live, 1000)
        val message = when {
            state == null && automatic -> getString(R.string.vpn_auto_active)
            state == null -> null
            state.autoPending -> getString(R.string.vpn_auto_pending)
            automatic && state.candidate == null -> getString(R.string.vpn_auto_waiting)
            automatic -> getString(R.string.vpn_auto_manual)
            state.candidate == null -> getString(R.string.app_routes_wait_vpn)
            state.sameNetwork -> getString(R.string.app_routes_restored_vpn)
            else -> getString(R.string.app_routes_new_vpn)
        }
        text(R.id.vpn_recovery).apply {
            if (text.toString() != message.orEmpty()) showText(message)
        }
        reapprove.visibility = if (state?.candidate != null) View.VISIBLE else View.GONE
    }

    private fun confirmVpn() {
        if (confirmation != null) return
        val owner = approvalSource() ?: return
        val state = owner.status() ?: return renderVpn()
        val candidate = state.candidate ?: return renderVpn()
        val prompt = AlertDialog.Builder(this)
            .setTitle(R.string.app_routes_reapprove)
            .setMessage(R.string.app_routes_reapprove_note)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.allow) { source, _ ->
                val pending = confirmation
                if (pending == null || pending.dialog !== source) return@setPositiveButton
                confirmation = null
                val current = approvalSource()
                if (!pending.matches(current, current?.status()) || !owner.approve(candidate)) {
                    Toast.makeText(this, R.string.app_routes_reapprove_failed, Toast.LENGTH_SHORT).show()
                }
                renderVpn()
            }.create()
        confirmation = Confirmation(owner, state, prompt)
        prompt.setOnDismissListener { if (confirmation?.dialog === prompt) confirmation = null }
        prompt.show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        bridge.permissionResult(requestCode, grantResults)
    }

    override fun onResume() {
        super.onResume()
        active = true
        Link.listener = ::render
        bridge.resume()
        render()
    }

    override fun onPause() {
        active = false
        reapprove.removeCallbacks(live)
        dismissVpn()
        bridge.pause()
        if (Link.listener == ::render) Link.listener = null
        receiverToggle.dismiss()
        super.onPause()
    }
}
