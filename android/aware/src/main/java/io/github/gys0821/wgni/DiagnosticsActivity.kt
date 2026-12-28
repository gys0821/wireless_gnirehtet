package io.github.gys0821.wgni

import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

class DiagnosticsActivity : WgniActivity() {
    private val history by lazy { ConnectionLog(this) }
    private val format by lazy { LogText(this) }
    private val root by lazy { findViewById<View>(R.id.log_diagnostics) }
    private val check by lazy { findViewById<Button>(R.id.check_internet) }
    private val reapprove by lazy { findViewById<Button>(R.id.vpn_reapprove) }
    private var subscription: AutoCloseable? = null
    private var dialog: AlertDialog? = null
    private var confirmation: Confirmation? = null
    private var report: ((ProbeResult, Long) -> Unit)? = null
    private val internet by lazy { InternetCheck(this, check) { result, ms -> report?.invoke(result, ms) } }
    private val live = Runnable { renderLive() }
    private val performance by lazy { RoutePerformancePanel(this) }
    private fun text(id: Int) = findViewById<TextView>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        history.recoverInterrupted()
        showScreen(R.layout.diagnostics)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        check.setOnClickListener { Link.provider?.let { internet.start(it) } }
        reapprove.setOnClickListener { confirmVpn() }
    }

    override fun onStart() {
        super.onStart()
        subscription = history.observe(::refresh)
        refresh()
    }

    override fun onStop() {
        subscription?.close()
        subscription = null
        root.removeCallbacks(live)
        performance.render(null)
        internet.cancel()
        report = null
        dialog?.dismiss()
        dialog = null
        dismissVpn()
        super.onStop()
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
        BuildConfig.APP_ROUTES && subscription != null && !isFinishing && Link.provider == true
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
        val value = getString(R.string.vpn_diag_path, getString(name), getString(label))
        text(id).apply {
            // A live region should announce changes, not every one-second refresh.
            if (text.toString() == value) return
            text = value
            setTextColor(getColor(when (ready) {
                true -> R.color.focus
                false -> R.color.status_warn
                null -> R.color.secondary
            }))
        }
    }

    private fun renderVpn(traffic: TrafficSample? = Link.inspect?.invoke()?.traffic) {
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
        findViewById<View>(R.id.vpn_diagnostics).visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            val role = getString(if (host == true) R.string.provider else R.string.receiver)
            updateLabel(R.id.vpn_diagnostics_title, getString(R.string.vpn_diag_title,
                getString(R.string.app_routes_title), role))
            renderPath(R.id.vpn_diagnostics_direct, R.string.diag_app_direct, paths[APP_DIRECT_KEY]?.ready)
            renderPath(R.id.vpn_diagnostics_vpn, R.string.route_vpn, vpn)
            updateLabel(R.id.vpn_diagnostics_note, when {
                host == false && vpn == false -> getString(R.string.vpn_diag_receiver_blocked)
                owner != null && !automatic && state == null -> getString(R.string.vpn_diag_manual)
                else -> null
            })
        }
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
        updateLabel(R.id.vpn_recovery, message)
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

    private fun refresh() {
        root.removeCallbacks(live)
        if (subscription == null) return
        val items = history.entries()
        val issue = items.firstOrNull(format::isIssue)
        text(R.id.issue_title).apply {
            text = issue?.let(format::issueTitle) ?: getString(R.string.log_no_issue)
            setTextColor(getColor(issue?.event?.color ?: R.color.secondary))
        }
        text(R.id.issue_details).showText(issue?.let {
            listOfNotNull("${format.time(it)}  ·  ${format.metadata(it)}", format.code(it),
                format.reason(it), format.hint(it)).joinToString("\n")
        })
        findViewById<Button>(R.id.show_issue).apply {
            visibility = if (issue == null) View.GONE else View.VISIBLE
            setOnClickListener { issue?.let { dialog = showLogDetails(format, it) } }
        }
        // A result from a previous connection does not describe the current one.
        val probe = items.asSequence().takeWhile {
            !it.event.terminal && it.event != LogEvent.CONNECTED && it.event != LogEvent.RECOVERED &&
                it.event != LogEvent.SWITCHING && it.event != LogEvent.SWITCHED
        }.firstOrNull { it.snapshot?.probe != null }
        text(R.id.probe_result).showText(probe?.let { "${format.time(it)}  ·  ${format.reason(it)}" })
        renderLive()
    }

    private fun renderLive() {
        if (subscription == null) return
        val host = Link.provider
        if (report !== Link.reportProbe) internet.cancel()
        report = Link.reportProbe
        check.visibility = if (report != null && host != null) View.VISIBLE else View.GONE
        text(R.id.live_state).setText(if (host == null) R.string.log_inactive else Link.message)
        val snapshot = if (host != null) Link.inspect?.invoke() else null
        val routes = if (host == true) Link.inspectRoutes?.invoke() else null
        val overview = snapshot?.let(format::overview)?.ifEmpty { null }
        text(R.id.live_summary).showText(listOfNotNull(routes, overview).joinToString("\n").ifEmpty { null })
        renderVpn(snapshot?.traffic)
        performance.render(snapshot?.traffic?.performance)
        val info = buildList {
            if (host != null) {
                snapshot?.let { add(format.readings(it, host, live = true)) }
                Link.diagnostic?.let { add(it) }
                if (Link.recoveries > 0) {
                    add(getString(R.string.link_recoveries, Link.recoveries))
                    Link.recoveryReason?.let { add(getString(R.string.link_last_issue, it)) }
                }
            }
        }
        findViewById<View>(R.id.live_details).visibility = if (info.isEmpty()) View.GONE else View.VISIBLE
        text(R.id.live_readings).showText(info.joinToString("\n").ifEmpty { null })
        if (host != null) root.postDelayed(live, 1000)
    }
}
