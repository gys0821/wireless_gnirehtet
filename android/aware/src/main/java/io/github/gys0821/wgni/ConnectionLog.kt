package io.github.gys0821.wgni

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

internal enum class LogEvent(val title: Int, val color: Int = R.color.secondary) {
    START(R.string.log_start),
    SEARCH(R.string.log_search),
    CLASSIC_SEARCH(R.string.log_classic_search),
    CLASSIC_VISIBLE(R.string.log_classic_visible),
    CLASSIC_HIDDEN(R.string.log_classic_hidden),
    CODED_TUNING(R.string.log_coded_tuning),
    CODED_FALLBACK(R.string.log_coded_fallback),
    APP_NETWORK(R.string.log_app_network),
    ASSIST_START(R.string.log_assist_start),
    ASSIST_FOUND(R.string.log_assist_found, R.color.focus),
    ASSIST_FAILED(R.string.log_assist_failed),
    STANDBY(R.string.log_standby),
    STANDBY_FAST(R.string.log_standby_fast),
    STANDBY_LOW(R.string.log_standby_low),
    CONNECTING(R.string.log_connecting),
    CONNECTED(R.string.active, R.color.focus),
    DIRECT_REQUEST(R.string.log_direct_request),
    AUTO_SWITCH(R.string.auto_switch_to),
    SWITCHING(R.string.log_switching),
    SWITCH_CANCELLED(R.string.log_switch_cancelled),
    SWITCHED(R.string.log_switched, R.color.focus),
    SWITCH_FAILED(R.string.log_switch_failed, R.color.status_warn),
    METHOD_FAILED(R.string.log_method_failed, R.color.status_warn),
    DNS_SLOW(R.string.log_dns_slow, R.color.status_warn),
    DNS_OK(R.string.log_dns_ok, R.color.focus),
    DNS_ERROR(R.string.log_dns_error, R.color.status_warn),
    REPLY_DELAY(R.string.log_reply_delay, R.color.status_warn),
    PEER_SLOW(R.string.log_peer_slow, R.color.status_warn),
    WRITE_STALL(R.string.log_write_stall, R.color.status_warn),
    DATA_STALL(R.string.log_data_stall, R.color.status_warn),
    VPN_DROP(R.string.log_drop, R.color.status_warn),
    FLOW_RESUMED(R.string.log_flow_resumed, R.color.focus),
    PROBE_SKIPPED(R.string.log_probe_skipped),
    PROBE_OK(R.string.log_probe_ok, R.color.focus),
    PROBE_FAILED(R.string.log_probe_failed, R.color.status_warn),
    ROUTE_CHANGED(R.string.log_route_changed, R.color.status_warn),
    VPN_BLOCKED(R.string.log_vpn_blocked, R.color.status_warn),
    VPN_REAPPROVED(R.string.log_vpn_reapproved, R.color.focus),
    VPN_AUTO_REAPPROVED(R.string.log_vpn_auto_reapproved, R.color.focus),
    SERVICE_ENDED(R.string.log_service_ended, R.color.status_warn),
    UNFINISHED(R.string.log_unfinished, R.color.status_warn),
    PAUSED(R.string.log_paused, R.color.status_warn),
    RETRY(R.string.log_retry, R.color.status_warn),
    RETURN(R.string.log_return, R.color.status_warn),
    RECONNECTING(R.string.log_reconnecting),
    RECOVERED(R.string.log_recovered, R.color.focus),
    TIMER_SET(R.string.log_timer_set, R.color.focus),
    TIMER_OFF(R.string.log_timer_off),
    EXPIRED(R.string.log_expired),
    FAILED(R.string.log_failed, R.color.danger),
    LOST(R.string.log_lost, R.color.danger),
    STOPPED(R.string.log_stopped);

    // Advisory events may refer to a different radio than the current link.
    val advisory get() = when (this) {
        ASSIST_START, ASSIST_FOUND, ASSIST_FAILED, CLASSIC_SEARCH, CLASSIC_VISIBLE, CLASSIC_HIDDEN,
        CODED_TUNING, CODED_FALLBACK, APP_NETWORK, SWITCH_CANCELLED -> true
        else -> false
    }

    val issue get() = when (this) {
        SWITCH_FAILED, METHOD_FAILED, VPN_BLOCKED,
        DNS_SLOW, DNS_ERROR, REPLY_DELAY, PEER_SLOW, WRITE_STALL, DATA_STALL, VPN_DROP,
        PROBE_FAILED, ROUTE_CHANGED, SERVICE_ENDED, UNFINISHED, PAUSED, RETRY, RETURN, FAILED, LOST -> true
        else -> false
    }

    val terminal get() = this == STOPPED || this == EXPIRED || this == FAILED || this == LOST ||
        this == SERVICE_ENDED || this == UNFINISHED
}

// Only the main thread appends or clears events. A separate preferences file keeps
// the bounded history independent of language, DNS settings and credentials.
internal class ConnectionLog(context: Context) {
    private val prefs = context.getSharedPreferences("connection_log", Context.MODE_PRIVATE)
    private val reasons by lazy {
        listOf(
            R.string.permission, R.string.vpn_permission, R.string.unsupported, R.string.unavailable,
            R.string.bt_permission, R.string.bt_pair_first, R.string.bt_visibility, R.string.bt_disabled,
            R.string.bt_unsupported, R.string.coded_unsupported,
            R.string.auto_unavailable, R.string.switching, R.string.switch_failed,
            R.string.direct_recovery, R.string.direct_switching,
            R.string.app_routes_invalid, R.string.route_transport_error, R.string.route_handshake_error,
            R.string.route_denied_error,
            R.string.invalid_key, R.string.storage_error, R.string.mobile, R.string.mobile_wait,
            R.string.relay_wait, R.string.timeout, R.string.fixed_timeout, R.string.failed,
            R.string.termux_permission, R.string.termux_unavailable, R.string.termux_busy,
            R.string.termux_launch_failed, R.string.termux_timeout,
            R.string.timer_invalid, R.string.timer_pin_error, R.string.timer_alarm_error,
            R.string.timer_relay_error, R.string.timer_relay_lost, R.string.legacy_peer
        ).associateBy { context.resources.getResourceEntryName(it) }
    }

    data class Entry(
        val id: Long, val time: Long, val host: Boolean,
        val event: LogEvent, val reason: Int?, val fault: Fault?, val value: Long,
        val session: Long = 0, val snapshot: Snapshot? = null,
        val transport: Transport = snapshot?.transport ?: Transport.AWARE
    )

    // A device-local display number, independent of the pairing code and allowance ID.
    fun begin(host: Boolean, transport: Transport = Transport.AWARE): Long {
        recoverInterrupted()
        val number = prefs.getLong(SESSION, 0) + 1
        record(host, LogEvent.START, session = number, transport = transport)
        return number
    }

    // Android may kill the process without calling onDestroy. The time recorded
    // here is when the missing end was detected, not the time of the exit.
    fun recoverInterrupted() {
        if (Link.inspect != null) return
        val last = entries(1).firstOrNull() ?: return
        if (last.session > 0 && !last.event.terminal) {
            record(last.host, LogEvent.UNFINISHED, session = last.session, transport = last.transport)
        }
    }

    // Never accept diagnostic text, exceptions, connection addresses or user input.
    // Names remain stable across resource renumbering and are localized on display.
    fun record(host: Boolean, event: LogEvent, reason: Int? = null,
               fault: Fault? = null, value: Long = 0L, session: Long = 0, snapshot: Snapshot? = null,
               transport: Transport = snapshot?.transport ?: Transport.AWARE) {
        val id = prefs.getLong(HEAD, 0L) + 1
        val row = JSONObject()
            .put("time", System.currentTimeMillis())
            .put("host", host)
            .put("transport", transport.name)
            .put("event", event.name)
        if (reason != null && reason != fault?.message) {
            reasons.entries.firstOrNull { it.value == reason }?.let { row.put("reason", it.key) }
        }
        if (fault != null) row.put("fault", fault.name)
        if (value != 0L) row.put("value", value)
        if (session > 0) row.put("session", session)
        if (snapshot != null) {
            val data = snapshot.json()
            if (!event.advisory) data.put("transport", transport.name)
            row.put("snapshot", data)
        }
        val editor = prefs.edit().putString(slot(id), row.toString()).putLong(HEAD, id)
        if (event == LogEvent.START && session > 0) editor.putLong(SESSION, session)
        editor.apply()
    }

    fun entries(limit: Int = LIMIT): List<Entry> {
        val items = prefs.all
        val head = items[HEAD] as? Long ?: return emptyList()
        return (0 until minOf(limit, LIMIT)).mapNotNull { offset ->
            val id = head - offset
            if (id <= 0) return@mapNotNull null
            val raw = items[slot(id)] as? String ?: return@mapNotNull null
            // A malformed or obsolete event should not prevent reading other rows.
            runCatching {
                val row = JSONObject(raw)
                val fault = if (row.has("fault")) Fault.valueOf(row.getString("fault")) else null
                // Before transport selection every session used Wi-Fi Aware.
                val transport = Transport.valueOf(row.optString("transport", Transport.AWARE.name))
                Entry(id, row.getLong("time"), row.getBoolean("host"),
                    LogEvent.valueOf(row.getString("event")), reasons[row.optString("reason")] ?: fault?.message,
                    fault, row.optLong("value"), row.optLong("session"),
                    row.optJSONObject("snapshot")?.let { runCatching { Snapshot.read(it) }.getOrNull() }, transport)
            }.getOrNull()
        }
    }

    fun clear() {
        val next = prefs.edit().clear().putLong(HEAD, 0L)
        if (Link.inspect != null) next.putLong(SESSION, prefs.getLong(SESSION, 0L))
        next.apply()
    }

    fun observe(update: () -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == HEAD) update()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    companion object {
        const val LIMIT = 100
        private const val HEAD = "head"
        private const val SESSION = "session"
        private fun slot(id: Long) = (id % LIMIT).toString()
    }
}
