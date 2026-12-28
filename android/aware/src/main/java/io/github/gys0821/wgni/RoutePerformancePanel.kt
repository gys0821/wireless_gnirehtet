package io.github.gys0821.wgni

import android.view.View
import android.widget.Button
import android.widget.TextView

// Only render the extended readout on demand. The samples contain no socket,
// app or network identity and do not hold a reference to a transfer.
internal class RoutePerformancePanel(private val screen: DiagnosticsActivity) {
    private val toggle = screen.findViewById<Button>(R.id.route_performance)
    private val details = screen.findViewById<TextView>(R.id.route_performance_details)
    private var current: PerformanceSample? = null
    private var baseline: PerformanceSample? = null
    private var expanded = false

    init {
        toggle.setOnClickListener {
            expanded = !expanded
            display()
        }
    }

    fun render(next: PerformanceSample?) {
        val last = current
        if (next == null || last?.attempt !== next.attempt) {
            baseline = null
            expanded = false
        } else if (next.time - last.time >= 250_000_000L) {
            baseline = last
        }
        current = next
        toggle.visibility = if (next != null) View.VISIBLE else View.GONE
        display()
    }

    private fun display() {
        toggle.setText(if (expanded) R.string.perf_hide else R.string.perf_show)
        val reading = current
        if (!expanded || reading == null) {
            details.visibility = View.GONE
            details.text = null
            return
        }
        val value = format(reading)
        if (details.text.toString() != value) details.text = value
        details.visibility = View.VISIBLE
    }

    private fun format(now: PerformanceSample): String = with(screen) {
        val before = baseline?.takeIf { now.time - it.time in 250_000_000L..5_000_000_000L }
        val lines = mutableListOf<String>()
        fun lookup(label: Int, checks: LookupStats) {
            if (checks.time.count == 0L) return
            lines += getString(label, checks.time.count, checks.time.p99Us)
            if (checks.over5Ms > 0) lines += getString(R.string.perf_lookup_slow,
                checks.over5Ms, checks.over20Ms, checks.over100Ms)
        }
        val queue = if (Link.provider == false) R.string.perf_flow_queue else R.string.perf_queue
        fun path(name: Int, path: Directions, old: Directions?) {
            fun direction(label: Int, data: PacketStats, prior: PacketStats?) {
                val total = getString(R.string.perf_packets, getString(label), data.packets)
                lines += if (before == null || prior == null) total else {
                    val rate = (data.packets - prior.packets) * 1_000_000_000L / (now.time - before.time)
                    getString(R.string.perf_rate, total, rate)
                }
                if (data.wait.count > 0 || data.peak > 0) {
                    lines += getString(queue, data.peak, data.wait.p95Us)
                }
                if (data.owner.count > 0) {
                    val checks = getString(R.string.perf_lookup, data.owner.count, data.owner.p95Us)
                    lines += if (before == null || prior == null) checks else {
                        val rate = (data.owner.count - prior.owner.count) * 1_000_000_000L / (now.time - before.time)
                        getString(R.string.perf_lookup_rate, checks, rate)
                    }
                    lookup(R.string.perf_lookup_tcp, data.tcpOwner)
                    lookup(R.string.perf_lookup_udp, data.udpOwner)
                }
                if (data.write.count > 0) lines += getString(R.string.perf_write, data.write.p95Us)
                if (data.overflow + data.expired + data.rejected > 0) {
                    lines += getString(R.string.perf_loss, data.full, data.limited, data.expired, data.rejected)
                }
                if (data.pauses > 0) lines += getString(R.string.perf_pauses, data.pauses)
                if (data.tunBusy > 0) lines += getString(R.string.perf_tun, data.tunBusy, data.tunLost)
            }
            lines += getString(name)
            direction(R.string.perf_tx, path.toPeer, old?.toPeer)
            direction(R.string.perf_rx, path.fromPeer, old?.fromPeer)
            lines += ""
        }
        path(R.string.diag_app_direct, now.direct, before?.direct)
        path(R.string.route_vpn, now.vpn, before?.vpn)
        fun PacketStats.used() = packets + owner.count + wait.count + overflow + expired + rejected > 0
        if (now.other.toPeer.used() || now.other.fromPeer.used()) {
            path(R.string.perf_other, now.other, before?.other)
        }
        if (now.sweeps.count > 0 || now.tcpFull + now.udpFull > 0) {
            lines += getString(R.string.perf_sweeps, now.sweeps.count, now.sweeps.p95Us)
            if (now.tcpFull + now.udpFull > 0) lines += getString(R.string.perf_limits, now.tcpFull, now.udpFull)
            lines += ""
        }
        now.relay?.let {
            lines += getString(R.string.perf_relay, it.tcp, it.udp)
            lines += getString(R.string.perf_retry, it.peak, it.retransmissions)
            lines += getString(R.string.perf_relay_loss, it.capacityDrops, it.inboxDrops - it.inboxLimited,
                it.inboxLimited, it.udpDrops)
            lines += ""
        }
        lines += getString(R.string.perf_note)
        lines.joinToString("\n")
    }
}
