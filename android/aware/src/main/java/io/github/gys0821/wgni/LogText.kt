package io.github.gys0821.wgni

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Render the same typed evidence in history, the live view and the text export.
internal class LogText(private val context: Context) {
    private fun text(id: Int, vararg values: Any) = context.getString(id, *values)
    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss", context.resources.configuration.locales[0])
    private fun local(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())

    fun time(entry: ConnectionLog.Entry): String = local(entry.time).format(clock)

    private fun discovery(transport: Transport, host: Boolean) = when (transport) {
        Transport.AUTO -> R.string.stage_auto_discovery
        Transport.AWARE -> R.string.stage_discovery
        Transport.CLASSIC -> if (host) R.string.stage_rfcomm_listen else R.string.stage_classic_scan
        Transport.CODED -> if (host) R.string.stage_coded_advertise else R.string.stage_coded_scan
    }

    private fun path(transport: Transport, host: Boolean) = when (transport) {
        Transport.AUTO -> R.string.log_connecting
        Transport.AWARE -> R.string.stage_path
        Transport.CLASSIC -> if (host) R.string.stage_rfcomm_connect else R.string.stage_rfcomm_match
        Transport.CODED -> R.string.stage_coded_channel
    }

    private fun visibility(visible: Boolean, stats: ClassicStats?) = when {
        stats?.estimated == true ->
            if (visible) R.string.diag_classic_estimated_visible else R.string.diag_classic_estimated_hidden
        stats?.host == true -> if (visible) R.string.diag_classic_visible else R.string.diag_classic_hidden
        // Older records did not distinguish a scan mode reading from an estimate.
        else -> if (visible) R.string.log_classic_visible else R.string.log_classic_hidden
    }

    fun title(entry: ConnectionLog.Entry): String = when (entry.event) {
        LogEvent.APP_NETWORK -> text(entry.snapshot?.apps?.let(::appNetworkTitle) ?: entry.event.title)
        LogEvent.CODED_TUNING -> entry.snapshot?.coded?.coding?.let { text(R.string.log_coded_request, it) }
            ?: text(entry.event.title)
        LogEvent.CLASSIC_VISIBLE, LogEvent.CLASSIC_HIDDEN ->
            text(visibility(entry.event == LogEvent.CLASSIC_VISIBLE, entry.snapshot?.classic))
        LogEvent.SEARCH -> text(if (entry.transport == Transport.AWARE) entry.event.title
            else discovery(entry.transport, entry.host))
        LogEvent.CONNECTING -> text(if (entry.transport == Transport.AWARE) entry.event.title
            else path(entry.transport, entry.host))
        LogEvent.DIRECT_REQUEST, LogEvent.AUTO_SWITCH, LogEvent.SWITCHING, LogEvent.SWITCH_CANCELLED, LogEvent.SWITCHED,
        LogEvent.METHOD_FAILED, LogEvent.ASSIST_START, LogEvent.ASSIST_FOUND, LogEvent.ASSIST_FAILED ->
            text(entry.event.title, text(entry.transport.label))
        LogEvent.SWITCH_FAILED -> when {
            entry.transport == Transport.AUTO -> text(R.string.log_switch_timeout)
            entry.snapshot?.stage == Stage.ACTIVE -> text(R.string.log_switch_restored, text(entry.transport.label))
            else -> text(entry.event.title, text(entry.transport.label))
        }
        LogEvent.PAUSED -> text(if (entry.reason == R.string.bt_disabled) R.string.log_bt_wait else entry.event.title)
        LogEvent.TIMER_SET -> {
            val end = local(entry.value)
            val date = if (end.toLocalDate() == local(entry.time).toLocalDate()) "" else "${end.toLocalDate()} "
            text(entry.event.title, date + end.format(clock))
        }
        LogEvent.RETRY, LogEvent.RETURN, LogEvent.RECONNECTING -> text(entry.event.title, entry.value)
        else -> text(entry.event.title)
    }

    fun metadata(entry: ConnectionLog.Entry): String {
        val role = text(if (entry.host) R.string.provider else R.string.receiver)
        val label = text(R.string.log_metadata, local(entry.time).toLocalDate(), role, text(entry.transport.label))
        return if (entry.session > 0) "$label  ·  ${text(R.string.log_session, entry.session)}" else label
    }

    fun reason(entry: ConnectionLog.Entry): String? {
        val snapshot = entry.snapshot
        if (snapshot?.probe != null) {
            val result = text(R.string.diag_probe, text(snapshot.probe.title), snapshot.probeMs ?: 0L)
            if (!entry.host && snapshot.probe == ProbeResult.OK && snapshot.apps?.legacyConnected == false) {
                return result + "\n" + text(R.string.hint_app_network_offline)
            }
            return result
        }
        return entry.reason?.let { text(it) }
    }

    fun code(entry: ConnectionLog.Entry) = listOfNotNull(entry.fault?.name, entry.snapshot?.error?.label())
        .joinToString(" · ").ifEmpty { null }

    fun isIssue(entry: ConnectionLog.Entry) = entry.fault != Fault.REMOTE_STOP &&
        entry.event.issue

    fun issueTitle(entry: ConnectionLog.Entry): String = when (entry.event) {
        LogEvent.SWITCH_FAILED, LogEvent.METHOD_FAILED -> title(entry)
        else -> faultTitle(entry)
    }

    private fun faultTitle(entry: ConnectionLog.Entry): String = when (entry.fault) {
        Fault.BT_PERMISSION, Fault.BT_PAIR, Fault.BT_LISTEN, Fault.BT_CONNECT,
        Fault.BT_ADVERTISE -> text(R.string.log_bt_setup)
        Fault.BT_SCAN -> text(R.string.log_bt_scan)
        Fault.BT_AUTH -> text(R.string.log_bt_auth)
        Fault.BT_PHY -> text(R.string.log_bt_phy)
        Fault.BT_LOST -> text(R.string.log_bt_lost)
        Fault.DATA_LOST -> text(R.string.log_aware_failure)
        Fault.HEARTBEAT -> text(R.string.log_peer_timeout)
        Fault.PEER_READ, Fault.PEER_WRITE -> text(R.string.log_peer_failure)
        Fault.RELAY_CONNECT, Fault.RELAY_ID, Fault.RELAY_READ, Fault.RELAY_WRITE -> text(R.string.log_relay_failure)
        Fault.VPN_START, Fault.VPN_ROUTE, Fault.VPN_READ, Fault.VPN_WRITE, Fault.VPN_PROTECT -> text(R.string.log_vpn_failure)
        else -> if (entry.reason == R.string.bt_visibility) text(R.string.log_bt_visibility) else title(entry)
    }

    fun hint(entry: ConnectionLog.Entry): String? {
        val data = entry.snapshot
        val id = when {
            entry.event == LogEvent.CLASSIC_HIDDEN && data?.classicVisible == null -> R.string.hint_classic_hidden
            // An unavailable helper is independent of the requested connection.
            entry.event.advisory -> return null
            entry.event == LogEvent.UNFINISHED -> R.string.hint_unfinished
            entry.event == LogEvent.SERVICE_ENDED -> R.string.hint_service
            entry.event == LogEvent.DNS_SLOW ->
                if (entry.transport == Transport.CODED) R.string.hint_coded_dns else R.string.hint_dns
            entry.event == LogEvent.DNS_ERROR -> R.string.hint_dns_error
            entry.event == LogEvent.VPN_DROP -> R.string.hint_drop
            entry.event == LogEvent.DATA_STALL -> R.string.hint_stall
            entry.event == LogEvent.PROBE_FAILED -> R.string.hint_probe
            entry.event == LogEvent.ROUTE_CHANGED -> R.string.hint_route
            entry.event == LogEvent.QUEUE_STALL -> R.string.hint_queue_stall
            entry.event == LogEvent.RELAY_WRITE_STALL -> R.string.hint_relay_write_stall
            entry.event == LogEvent.WRITE_STALL ||
                (data?.traffic?.writeMs ?: 0L) >= writeStallLimit(data?.transport == Transport.CODED) -> when (entry.transport) {
                Transport.AWARE -> R.string.hint_write
                Transport.CLASSIC, Transport.CODED -> R.string.hint_bt_write
                Transport.AUTO -> return null
            }
            entry.event == LogEvent.PEER_SLOW || entry.fault == Fault.HEARTBEAT -> R.string.hint_missed
            entry.transport.isBluetooth && (entry.fault == Fault.BT_SCAN || entry.fault == Fault.BT_CONNECT ||
                entry.reason == R.string.timeout || entry.reason == R.string.fixed_timeout) -> when {
                data?.stage == Stage.TRANSFER -> R.string.hint_bt_transfer
                entry.transport == Transport.CLASSIC -> R.string.hint_rfcomm
                else -> R.string.hint_coded
            }
            data?.error?.errno == ErrorInfo.Errno.ECONNREFUSED -> R.string.hint_refused
            data?.error?.errno == ErrorInfo.Errno.ECONNRESET -> R.string.hint_reset
            data?.error?.errno == ErrorInfo.Errno.ETIMEDOUT || data?.error?.type == ErrorInfo.Type.TIMEOUT ->
                R.string.hint_timeout
            else -> return null
        }
        return text(id)
    }

    private fun channel(mhz: Int): String {
        val band = when (mhz) {
            in 2400..2499 -> "2.4"
            in 4900..5924 -> "5"
            in 5925..7125 -> "6"
            else -> return text(R.string.link_mhz, mhz)
        }
        return text(R.string.link_channel, band, mhz)
    }

    private fun enabled(value: Boolean) = text(if (value) R.string.diag_on else R.string.diag_off)

    fun overview(s: Snapshot): String = buildList {
        s.elapsedMs?.let {
            val duration = DateUtils.formatElapsedTime(it / 1000)
            val age = s.traffic?.peerAgeMs
            add(if (age == null) text(R.string.link_duration, duration) else text(R.string.link_response, duration, age / 1000))
        }
        s.traffic?.let {
            add(it.dataAgeMs?.let { age -> text(R.string.diag_data_age, age / 1000) } ?: text(R.string.diag_no_data))
        }
        s.rate?.let {
            add(text(R.string.diag_rate, Formatter.formatShortFileSize(context, it.sent),
                Formatter.formatShortFileSize(context, it.received)))
            if (s.transport == Transport.CODED) {
                // The sample measures transferred bytes per second, not the PHY bit rate.
                add(text(R.string.diag_coded_rate, it.sent / 125.0, it.received / 125.0))
            } else if (s.transport == Transport.AWARE) {
                add(text(R.string.diag_aware_rate, it.sent / 125_000.0, it.received / 125_000.0))
            }
        }
    }.joinToString("\n")

    private fun inquiryHint(c: ClassicStats): Int? = when {
        c.found != 0 || c.queried != 0 -> null
        c.raw > 0 && c.raw == c.leOnly -> R.string.hint_classic_le_only
        c.raw > 0 -> R.string.hint_classic_filtered
        c.busy > 0 && c.started == 0 -> R.string.hint_classic_busy
        c.finished > 0 -> R.string.hint_classic_empty
        c.started > 0 -> R.string.hint_classic_no_results
        c.requests > 0 -> R.string.hint_classic_no_start
        else -> null
    }

    private fun MutableList<String>.addClassic(c: ClassicStats, host: Boolean) {
        val inquiry = c.requests > 0 || c.started > 0 || c.finished > 0 || c.raw > 0 || c.busy > 0
        val receiver = !host && !c.host && !c.listening
        val direct = c.reused || c.remembered || c.reverse || c.dials > 0 || c.bleFound || c.reverseReady
        if (c.listening) add(text(R.string.diag_classic_listening))
        if (c.bleAdvertising) add(text(R.string.diag_classic_ble_advertising))
        if (c.bleScanning) add(text(R.string.diag_classic_ble_scanning))
        if (c.bleFound) add(text(R.string.diag_classic_ble_found))
        if (c.bleFailed) add(text(R.string.diag_classic_ble_failed))
        if (c.reverseReady) add(text(R.string.diag_classic_reverse_ready))
        if (c.reverseScans > 0) add(text(R.string.diag_classic_reverse_scans, c.reverseScans))
        if (inquiry) {
            add(text(R.string.diag_classic_inquiry, c.requests, c.started, c.finished))
            if (c.busy > 0) add(text(R.string.diag_classic_busy, c.busy))
            add(text(R.string.diag_classic_raw, c.raw, c.leOnly, c.filtered))
        }
        if (inquiry || (receiver && !direct) || c.found > 0 || c.queried > 0) {
            add(text(R.string.diag_classic_search, c.found, c.queried))
            if (c.queried > 0 || c.missed > 0 || c.timedOut > 0) {
                add(text(R.string.diag_classic_results, c.missed, c.timedOut))
            }
        }
        if (c.bonded > 0 || c.dials > 0) add(text(R.string.diag_classic_dials, c.bonded, c.dials))
        if (c.remembered) add(text(R.string.diag_classic_remembered))
        if (c.reverse) add(text(R.string.diag_classic_reverse))
        when {
            c.late -> add(text(R.string.diag_classic_late))
            c.matched -> add(text(R.string.diag_classic_matched))
            c.reused && !c.remembered -> add(text(R.string.diag_classic_reused))
            receiver && !c.reverse -> {
                // A saved-device dial can fail and fall back to a real inquiry.
                val hint = inquiryHint(c)
                if (hint != null) add(text(hint))
                else if (!direct) add(text(R.string.diag_classic_unmatched))
            }
        }
    }

    private fun MutableList<String>.addCoded(c: CodedStats, host: Boolean, active: Boolean) {
        if (host) {
            if (c.bufferedDns > 0 || c.largeDns > 0) {
                add(text(R.string.diag_coded_dns_host, c.bufferedDns, c.largeDns))
            }
            c.advertisingDbm?.let { add(text(R.string.diag_coded_ad_power, it)) }
        } else {
            c.discoveryMs?.let { add(text(R.string.diag_coded_discovery, it)) }
            c.scanRssi?.let { add(text(R.string.diag_coded_scan_signal, it)) }
        }
        c.handshakeDelay?.let { delay ->
            val kind = if (host) "SYN-ACK" else "SYN"
            add(text(R.string.diag_coded_handshake, kind, delay.count, delay.prioritized, delay.maxMs))
            add(text(R.string.diag_coded_handshake_delay, kind, minOf(delay.count, AckDelay.WINDOW.toLong()),
                delay.p95Ms, delay.p99Ms))
        }
        c.scanError?.let { add(text(R.string.diag_coded_scan_error, it)) }
        c.gattStatus?.let { add(text(R.string.diag_coded_gatt_error, it)) }
        c.phyStatus?.let { add(text(R.string.diag_coded_phy_error, it)) }
        c.coding?.let { add(text(R.string.diag_coded_request, it)) }
        c.reason?.let { reason ->
            val label = when (reason) {
                CodingReason.START -> R.string.coding_start
                CodingReason.STRONG -> R.string.coding_strong
                CodingReason.WEAK -> R.string.coding_weak
                CodingReason.STALL -> R.string.coding_stall
                CodingReason.RECOVERY -> R.string.coding_recovery
                CodingReason.PEER -> R.string.coding_peer
                CodingReason.RANGE -> R.string.coding_range
            }
            add(text(R.string.diag_coded_reason, text(label)))
        }
        if (active || c.coordinated || c.changes > 0) {
            add(text(R.string.diag_coded_hints, enabled(c.coordinated), c.changes))
        }
        if (c.failed) add(text(R.string.diag_coded_limited))
        (c.rssi ?: c.lastRssi)?.let { signal ->
            val label = if (c.rssi == null) R.string.diag_coded_last_rssi else R.string.diag_coded_rssi
            val age = c.rssiAgeMs?.let { text(R.string.diag_coded_rssi_age, it / 1000) }
            add(listOfNotNull(text(label, signal), age).joinToString(" · "))
        }
        c.mtu?.let { add(text(R.string.diag_coded_mtu, it)) }
        val limits = listOfNotNull(
            c.tx?.let { text(R.string.diag_coded_tx, it) },
            c.rx?.let { text(R.string.diag_coded_rx, it) }
        )
        if (limits.isNotEmpty()) add(limits.joinToString(" · "))
        if (host) {
            c.tcpLimit?.let { add(text(R.string.diag_coded_tcp_limit, it)) }
            if (active || c.split > 0) add(text(R.string.diag_coded_split, c.split))
        } else {
            if (c.tcpRecovered > 0 || c.tcpDropped > 0 || c.udpDropped > 0) {
                add(text(R.string.diag_coded_tun, c.tcpRecovered, c.tcpDropped, c.udpDropped))
            }
            c.high?.let { add(text(if (it) R.string.diag_coded_high else R.string.diag_coded_balanced)) }
        }
    }

    private fun appNetworkTitle(apps: AppConnectivity) = when (apps.mode) {
        AppNetworkMode.OFF -> R.string.app_network_disabled
        AppNetworkMode.AWARE -> when (apps.state) {
            CompanionState.OFF -> R.string.app_network_off
            CompanionState.STARTING -> R.string.app_network_starting
            CompanionState.ACTIVE -> R.string.app_network_active
            CompanionState.UNAVAILABLE -> R.string.app_network_unavailable
        }
    }

    private fun MutableList<String>.addAppConnectivity(apps: AppConnectivity, bluetooth: Boolean) {
        fun status(value: Boolean?) = text(when (value) {
            true -> R.string.app_network_yes
            false -> R.string.app_network_no
            null -> R.string.app_network_unknown
        })
        add(text(R.string.diag_app_vpn, status(apps.vpn)))
        if (apps.vpn == true) add(text(R.string.diag_app_caps, status(apps.internet), status(apps.validated)))
        add(text(R.string.diag_app_legacy, status(apps.legacyConnected)))
        if (!bluetooth) return
        add(text(appNetworkTitle(apps)))
        if (apps.mode == AppNetworkMode.AWARE && apps.state == CompanionState.ACTIVE) {
            add(text(R.string.hint_app_network_active))
        }
    }

    private fun MutableList<String>.addAwareTun(t: TrafficSample) {
        val attempts = t.awareTunTcp ?: return
        val refused = t.tunTcpRefused
        if (attempts <= 0 || refused !in 0..attempts) return
        add(text(R.string.diag_aware_tun, attempts, 100.0 * refused / attempts))
        // A snapshot may arrive during a retry. Do not infer drops from missing outcomes.
        if (refused > 0 && t.tunTcpRecovered in 0..refused &&
            t.tunTcpDropped in 0..(refused - t.tunTcpRecovered)) {
            add(text(R.string.diag_aware_tun_results,
                100.0 * t.tunTcpRecovered / refused, 100.0 * t.tunTcpDropped / refused))
        }
    }

    private fun MutableList<String>.addBluetoothTraffic(t: TrafficSample, host: Boolean, coded: Boolean) {
        if (host && t.ackSavedBytes != null) add(text(R.string.diag_ack_savings, t.ackSavedBytes))
        if (host && !coded && t.classicSplits > 0) add(text(R.string.diag_classic_split, t.classicSplits))
        t.ackDelay?.let { delay ->
            val count = minOf(delay.count, AckDelay.WINDOW.toLong())
            if (coded) {
                add(text(R.string.diag_coded_acks, delay.count, delay.prioritized, delay.maxMs))
                add(text(R.string.diag_coded_ack_delay, count, delay.p95Ms, delay.p99Ms))
            } else {
                add(text(R.string.diag_classic_acks, delay.count, delay.maxMs))
                add(text(R.string.diag_classic_ack_delay, count, delay.p95Ms, delay.p99Ms))
            }
        }
        t.queue?.let { q ->
            add(text(R.string.diag_queue_bytes, q.queuedBytes, q.limit))
            if (q.bufferedAcks > 0) add(text(R.string.diag_buffered_acks, q.bufferedAcks))
            add(text(R.string.diag_queue_peak, q.maxQueuedBytes, q.inFlightBytes))
            if (q.waits > 0) {
                add(text(R.string.diag_queue_waits, q.waits, q.maxMs))
                add(text(R.string.diag_queue_delay, minOf(q.waits, QueueStats.WINDOW.toLong()), q.p95Ms, q.p99Ms))
            }
            if (q.packets > 0) {
                add(text(R.string.diag_queue_residence, minOf(q.packets, QueueStats.WINDOW.toLong()),
                    q.packets, q.residenceP95Ms, q.residenceP99Ms))
            }
            if (q.lastWriteBytes > 0) add(text(R.string.diag_last_write, q.lastWriteBytes, q.lastWriteMs))
        }
        if (t.queueWaitMs > 0) add(text(R.string.diag_queue_wait, t.queueWaitMs))
    }

    fun readings(s: Snapshot, host: Boolean, live: Boolean = false): String = buildList {
        // History and exported details already show the transport in metadata.
        if (live) add(text(s.transport.label))
        if (host) s.standbyFast?.let { add(text(if (it) R.string.log_standby_fast else R.string.log_standby_low)) }
        val aware = s.transport == Transport.AWARE
        val stage = when (s.stage) {
            Stage.PREPARE -> R.string.stage_prepare
            Stage.DISCOVERY -> discovery(s.transport, host)
            Stage.REPLY -> R.string.stage_reply
            Stage.PATH -> path(s.transport, host)
            Stage.TRANSFER -> if (s.transport.isBluetooth) R.string.stage_bt_transfer else R.string.stage_transfer
            Stage.ACTIVE -> R.string.stage_active
            Stage.WAITING -> R.string.stage_waiting
        }
        if (!live || s.stage != Stage.ACTIVE) add(text(R.string.diag_stage, text(stage)))
        s.switchTarget?.let { add(text(R.string.diag_switch_target, text(it.label))) }
        if (s.assisting.isNotEmpty()) {
            add(text(R.string.diag_assisting, s.assisting.joinToString(" · ") { text(it.label) }))
        }
        s.classicVisible?.let {
            add(text(visibility(it, s.classic)))
            if (!it) add(text(R.string.hint_classic_hidden))
        }
        s.classic?.let { addClassic(it, host) }
        if (s.transport.isBluetooth && (s.stage == Stage.TRANSFER || s.stage == Stage.ACTIVE)) {
            add(text(R.string.diag_bt_channel, if (s.transport == Transport.CLASSIC) "RFCOMM" else "LE L2CAP CoC"))
            // Only B reads the actual PHY over GATT, before opening the LE channel.
            if (!host && s.transport == Transport.CODED && s.stage == Stage.ACTIVE) add(text(R.string.diag_coded_phy))
        }
        s.coded?.let { addCoded(it, host, s.transport == Transport.CODED && s.stage == Stage.ACTIVE) }
        if (!host) s.apps?.let { addAppConnectivity(it, s.transport.isBluetooth) }
        if (!live) overview(s).takeIf { it.isNotEmpty() }?.let { add(it) }
        s.route?.let {
            val route = when (it) {
                Route.NONE -> R.string.route_none
                Route.WIFI -> R.string.route_wifi
                Route.VPN -> R.string.route_vpn
                Route.OTHER -> R.string.route_other
                Route.CELLULAR_UNVALIDATED -> R.string.route_unvalidated
                Route.CELLULAR -> R.string.route_cellular
            }
            add(text(R.string.diag_route, text(route)))
        }
        if (aware && s.channels.isNotEmpty()) {
            add(text(R.string.link_frequency, s.channels.joinToString(", ", transform = ::channel)))
        }
        add(text(R.string.diag_power, text(if (s.interactive) R.string.diag_awake else R.string.diag_asleep),
            enabled(s.saving), enabled(s.idle)))
        if (aware && s.replyTimeouts > 0) add(text(R.string.diag_timeouts, s.replyTimeouts))
        s.traffic?.let {
            add("")
            add(text(R.string.diag_traffic, Formatter.formatShortFileSize(context, it.sent),
                Formatter.formatShortFileSize(context, it.received)))
            val writes = it.awareWrites
            val packets = it.awarePackets
            if (aware && writes != null && writes > 0 && packets != null && packets >= writes) {
                add(text(R.string.diag_aware_writes, packets, writes, packets.toDouble() / writes))
            }
            if (s.transport.isBluetooth) addBluetoothTraffic(it, host, s.transport == Transport.CODED)
            if (it.relayReused) {
                add(text(R.string.diag_relay_reused))
                it.relayMove?.let { move ->
                    add(text(R.string.diag_relay_move, move.hop, move.drainMs))
                    move.pendingBluetooth?.let { bytes -> add(text(R.string.diag_move_pending, bytes)) }
                }
            }
            if (host) {
                if (aware) it.awareHintSent?.let { requested ->
                    add(text(if (requested) R.string.diag_aware_hint else R.string.diag_aware_default))
                }
                if (it.relayWritten > 0 || it.relayWriteMs > 0) add(text(R.string.diag_relay_written, it.relayWritten))
                if (it.relayWriteMs > 0) add(text(R.string.diag_relay_write, it.relayWriteMs))
                add(text(R.string.diag_filtered, it.filtered))
            } else {
                it.tunAgeMs?.let { ms -> add(text(R.string.diag_tun_age, ms)) }
                it.tunDrain?.let { drain ->
                    add(text(R.string.diag_tun_drain, drain.discarded, drain.reachedLimit, drain.emptied, drain.aborted))
                }
                it.tunDelivered?.let { bytes -> add(text(R.string.diag_tun_delivered, bytes)) }
                if (it.tunTcpRefused > 0) add(text(R.string.diag_tun_tcp_refused, it.tunTcpRefused))
                if (aware) {
                    it.awareSetup?.let { setup ->
                        add(text(R.string.diag_aware_setup, setup.discoveryMs, setup.pathMs,
                            setup.connectMs, setup.idMs, setup.vpnMs))
                    }
                    it.awareDownload?.let { start ->
                        add(text(R.string.diag_aware_first, start.firstMs))
                        add(text(R.string.diag_aware_milestones, start.at16Ms?.toString() ?: "—",
                            start.at128Ms?.toString() ?: "—", start.at256Ms?.toString() ?: "—"))
                    }
                    addAwareTun(it)
                }
                if (it.tcpAckStalls > 0) add(text(R.string.diag_tcp_ack_stalls, it.tcpAckStalls))
                // Long Range already reports the outcomes alongside UDP drops.
                if ((it.tunTcpRecovered > 0 || it.tunTcpDropped > 0) &&
                    (s.coded == null || s.coded.tcpRecovered != it.tunTcpRecovered ||
                        s.coded.tcpDropped != it.tunTcpDropped)) {
                    add(text(R.string.diag_tun_tcp_results, it.tunTcpRecovered, it.tunTcpDropped))
                }
                it.tcpDrops?.let { drops ->
                    add(text(R.string.diag_tun_tcp_drops, drops.synAck, drops.ack, drops.data, drops.finRst, drops.other))
                }
                add(text(R.string.diag_drops, it.dropped, it.filtered))
            }
            if (it.peerAgeMs != null) add(text(R.string.diag_heartbeat, it.pings, it.pongs))
            if (it.writeMs > 0) add(text(R.string.diag_write, it.writeMs))
            if (aware && it.tcpAttempts > 0) add(text(R.string.diag_connects, it.tcpAttempts))
        }
        s.dns?.let {
            add("")
            add(text(R.string.diag_dns, it.pending, it.slow, it.errors))
            it.lastMs?.let { ms -> add(text(R.string.diag_dns_time, ms)) }
            if (!host && s.transport == Transport.CODED) {
                if (it.unsent > 0 && it.oldestUnsentMs != null) {
                    add(text(R.string.diag_coded_dns_unsent, it.unsent, it.oldestUnsentMs))
                }
                if (it.pending > it.unsent && it.oldestSentMs != null) {
                    add(text(R.string.diag_coded_dns_sent, it.pending - it.unsent, it.oldestSentMs))
                }
                if (it.expired > 0) add(text(R.string.diag_coded_dns_expired, it.expired))
                if (it.unconfirmed) add(text(R.string.dns_unconfirmed))
                if (it.smallReplies > 0 || it.ednsReplies > 0 || it.largerReplies > 0) {
                    add(text(R.string.diag_coded_dns_sizes, it.smallReplies, it.ednsReplies, it.largerReplies))
                }
                s.coded?.let { c ->
                    if (c.dnsCoalesced > 0 || c.dnsRetried > 0 || c.dnsHits > 0 || c.bonusDns > 0) {
                        add(text(R.string.diag_coded_dns_cache, c.dnsHits, c.negativeHits, c.dnsCoalesced,
                            c.dnsRetried, c.bonusDns))
                    }
                }
                if (it.queueMs != null && it.replyMs != null) {
                    add(text(R.string.diag_coded_dns_parts, it.queueMs, it.replyMs))
                }
                if (it.p50Ms != null && it.p95Ms != null && it.maxMs != null &&
                    it.p50Ms <= it.p95Ms && it.p95Ms <= it.maxMs) {
                    add(text(R.string.diag_coded_dns_times, DnsSample.WINDOW, it.p50Ms, it.p95Ms, it.maxMs))
                }
                val recovered = s.coded?.dnsRecovered ?: 0L
                if (recovered > 0 || it.tunDrops > 0) {
                    add(text(R.string.diag_coded_dns_tun, recovered, it.tunDrops))
                }
            } else if (!host && it.tunDrops > 0) {
                add(text(R.string.diag_dns_tun_drops, it.tunDrops))
            }
            it.lastError?.let { code -> add(text(R.string.diag_dns_error, code)) }
        }
    }.joinToString("\n")

    fun details(entry: ConnectionLog.Entry) = listOfNotNull(
        "${time(entry)}  ·  ${metadata(entry)}", reason(entry), code(entry), hint(entry),
        entry.snapshot?.takeIf { it.transport != entry.transport }?.let {
            "${text(R.string.transport_method)} · ${text(it.transport.label)}"
        },
        entry.snapshot?.let { readings(it, entry.host) }
    ).joinToString("\n\n")

    fun export(items: List<ConnectionLog.Entry>) = items.joinToString("\n\n", postfix = "\n") { entry ->
        val stamp = local(entry.time).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        "$stamp  ${entry.event.name}  ${title(entry)}\n${details(entry)}"
    }
}
