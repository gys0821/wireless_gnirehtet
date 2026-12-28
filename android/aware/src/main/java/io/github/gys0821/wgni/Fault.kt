package io.github.gys0821.wgni

internal enum class Fault(val message: Int) {
    BT_PERMISSION(R.string.bt_permission),
    BT_PAIR(R.string.bt_pair_first), // Historical logs from the paired-device preview.
    BT_LISTEN(R.string.bt_listen_error),
    BT_CONNECT(R.string.bt_connect_error),
    BT_ADVERTISE(R.string.bt_advertise_error),
    BT_SCAN(R.string.bt_scan_error),
    BT_PHY(R.string.bt_phy_error),
    BT_AUTH(R.string.bt_auth_error),
    BT_LOST(R.string.bt_lost),
    AWARE_SESSION(R.string.aware_session),
    DISCOVERY_REPLY(R.string.fault_reply),
    DISCOVERY_SEND(R.string.fault_send),
    DISCOVERY_ENDED(R.string.discovery_ended),
    DATA_UNAVAILABLE(R.string.data_unavailable),
    DATA_LOST(R.string.data_lost),
    HEARTBEAT(R.string.heartbeat_timeout),
    REMOTE_STOP(R.string.remote_stop),
    WINDOW_CHANGED(R.string.window_changed),
    LISTEN(R.string.listen_error),
    ACCEPT(R.string.accept_error),
    PEER_CHECK(R.string.peer_error),
    NETWORK_BIND(R.string.bind_error),
    VPN_PROTECT(R.string.protect_error),
    TCP_CONNECT(R.string.connect_error),
    RELAY_CONNECT(R.string.relay_error),
    RELAY_ID(R.string.relay_id_error),
    RELAY_READ(R.string.relay_io_error),
    RELAY_WRITE(R.string.relay_io_error),
    SEND_ID(R.string.peer_io_error),
    RECEIVE_ID(R.string.receive_id_error),
    DNS_CONFIG(R.string.dns_config_error),
    ROUTE_POLICY(R.string.app_routes_invalid),
    ROUTE_TRANSPORT(R.string.route_transport_error),
    ROUTE_HANDSHAKE(R.string.route_handshake_error),
    ROUTE_DENIED(R.string.route_denied_error),
    VPN_START(R.string.vpn_start_error),
    VPN_REVOKED(R.string.vpn_revoked),
    VPN_ROUTE(R.string.vpn_route_error),
    VPN_READ(R.string.vpn_io_error),
    VPN_WRITE(R.string.vpn_io_error),
    PEER_READ(R.string.peer_io_error),
    PEER_WRITE(R.string.peer_io_error);

    // Only show the failing operation, exception type and errno. Exception messages
    // and stack traces can include IP addresses or other connection details.
    fun diagnostic(host: Boolean, error: Exception? = null): String = buildString {
        append(if (host) "A" else "B").append(" · ").append(name)
        ErrorInfo.from(error)?.let { append(" · ").append(it.label()) }
    }
}
