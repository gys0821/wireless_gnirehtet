package io.github.gys0821.wgni

import android.app.AlertDialog
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

// The live connection belongs to this device. Browsing the other role’s
// preferences must never switch the service or change the approval target.
internal class VpnStatusPanel(private val screen: VpnSettingsActivity) {
    private val panel = screen.findViewById<View>(R.id.vpn_diagnostics)
    private val reapprove = screen.findViewById<Button>(R.id.vpn_reapprove)
    private val performance = RoutePerformancePanel(screen)
    private var confirmation: Confirmation? = null
    private var observing = false
    private val live = Runnable { render() }
    private fun text(id: Int) = screen.findViewById<TextView>(id)

    init {
        reapprove.setOnClickListener { confirmVpn() }
    }

    fun start() {
        observing = true
    }

    fun stop() {
        observing = false
        panel.removeCallbacks(live)
        performance.render(null)
        dismissVpn()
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
        BuildConfig.APP_ROUTES && observing && !screen.isFinishing && Link.provider == true
    }

    private fun dismissVpn() {
        val pending = confirmation
        confirmation = null
        pending?.dialog?.dismiss()
    }

    private fun updateLabel(id: Int, value: String?) {
        text(id).apply {
            if (text.toString() != value.orEmpty()) showText(value)
        }
    }

    private fun renderPath(id: Int, name: Int, ready: Boolean?) {
        val label = when (ready) {
            true -> R.string.diag_app_ready
            false -> R.string.app_routes_blocked
            null -> R.string.vpn_diag_waiting
        }
        val value = screen.getString(R.string.vpn_diag_path, screen.getString(name), screen.getString(label))
        text(id).apply {
            // A live region should announce changes, not every one-second refresh.
            if (text.toString() == value) return
            text = value
            setTextColor(screen.getColor(when (ready) {
                true -> R.color.focus
                false -> R.color.status_warn
                null -> R.color.secondary
            }))
        }
    }

    // Link changes are pushed immediately. A grant can also change while
    // sharing stays active, so refresh just the live fields once a second.
    fun render() {
        if (!observing) return
        panel.removeCallbacks(live)
        val traffic = if (Link.provider != null) Link.inspect?.invoke()?.traffic else null
        val owner = approvalSource()
        val state = owner?.status()
        if (confirmation?.matches(owner, state) == false) dismissVpn()
        val host = Link.provider
        val automatic = owner?.automatic == true
        val paths = traffic?.routes.orEmpty()
        // A live revocation takes precedence over a sample from just before it.
        val vpn = when {
            state != null || Link.appVpnReady == false -> false
            else -> paths[APP_VPN_KEY]?.ready ?: Link.appVpnReady
        }
        val visible = BuildConfig.APP_ROUTES && host != null && (owner != null || vpn != null)
        panel.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            val summary = if (host == true) Link.inspectRoutes?.invoke() else null
            updateLabel(R.id.vpn_routes_summary, summary?.ifEmpty { null })
            renderPath(R.id.vpn_diagnostics_direct, R.string.diag_app_direct, paths[APP_DIRECT_KEY]?.ready)
            renderPath(R.id.vpn_diagnostics_vpn, R.string.route_vpn, vpn)
            updateLabel(R.id.vpn_diagnostics_note, when {
                host == false && vpn == false -> screen.getString(R.string.vpn_diag_receiver_blocked)
                owner != null && !automatic && state == null -> screen.getString(R.string.vpn_diag_manual)
                else -> null
            })
        }
        val message = when {
            state == null && automatic -> screen.getString(R.string.vpn_auto_active)
            state == null -> null
            state.autoPending -> screen.getString(R.string.vpn_auto_pending)
            automatic && state.candidate == null -> screen.getString(R.string.vpn_auto_waiting)
            automatic -> screen.getString(R.string.vpn_auto_manual)
            state.candidate == null -> screen.getString(R.string.app_routes_wait_vpn)
            state.sameNetwork -> screen.getString(R.string.app_routes_restored_vpn)
            else -> screen.getString(R.string.app_routes_new_vpn)
        }
        updateLabel(R.id.vpn_recovery, message)
        reapprove.visibility = if (state?.candidate != null) View.VISIBLE else View.GONE
        performance.render(traffic?.performance.takeIf { visible })
        if (host != null) panel.postDelayed(live, 1000)
    }

    private fun confirmVpn() {
        if (confirmation != null) return
        val owner = approvalSource() ?: return
        val state = owner.status() ?: return render()
        val candidate = state.candidate ?: return render()
        val prompt = AlertDialog.Builder(screen)
            .setTitle(R.string.app_routes_reapprove)
            .setMessage(R.string.app_routes_reapprove_note)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.allow) { source, _ ->
                val pending = confirmation
                if (pending == null || pending.dialog !== source) return@setPositiveButton
                confirmation = null
                val current = approvalSource()
                if (!pending.matches(current, current?.status()) || !owner.approve(candidate)) {
                    Toast.makeText(screen, R.string.app_routes_reapprove_failed, Toast.LENGTH_SHORT).show()
                }
                render()
            }.create()
        confirmation = Confirmation(owner, state, prompt)
        prompt.setOnDismissListener { if (confirmation?.dialog === prompt) confirmation = null }
        prompt.show()
    }
}
