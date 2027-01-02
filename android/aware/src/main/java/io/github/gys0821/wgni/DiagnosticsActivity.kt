package io.github.gys0821.wgni

import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView

class DiagnosticsActivity : WgniActivity() {
    private val history by lazy { ConnectionLog(this) }
    private val format by lazy { LogText(this) }
    private val root by lazy { findViewById<View>(R.id.log_diagnostics) }
    private val check by lazy { findViewById<Button>(R.id.check_internet) }
    private var subscription: AutoCloseable? = null
    private var dialog: AlertDialog? = null
    private var report: ((ProbeResult, Long) -> Unit)? = null
    private val internet by lazy { InternetCheck(this, check) { result, ms -> report?.invoke(result, ms) } }
    private val live = Runnable { renderLive() }
    private fun text(id: Int) = findViewById<TextView>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        history.recoverInterrupted()
        showScreen(R.layout.diagnostics)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        check.setOnClickListener { Link.provider?.let { internet.start(it) } }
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
        internet.cancel()
        report = null
        dialog?.dismiss()
        dialog = null
        super.onStop()
    }

    private fun refresh() {
        root.removeCallbacks(live)
        if (subscription == null) return
        val items = history.entries()
        val issue = items.firstOrNull(format::isIssue)
        val recent = findViewById<View>(R.id.recent_issue)
        recent.visibility = if (issue == null) View.GONE else View.VISIBLE
        if (issue != null) {
            text(R.id.issue_title).apply {
                text = format.issueTitle(issue)
                setTextColor(getColor(issue.event.color))
            }
            text(R.id.issue_details).text = "${format.time(issue)}  ·  ${format.metadata(issue)}"
            findViewById<Button>(R.id.show_issue).setOnClickListener { dialog = showLogDetails(format, issue) }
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
        text(R.id.live_summary).showText(snapshot?.let(format::overview)?.ifEmpty { null })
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
