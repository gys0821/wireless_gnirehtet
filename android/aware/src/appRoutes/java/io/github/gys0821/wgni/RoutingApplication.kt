package io.github.gys0821.wgni

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import io.github.gys0821.wgni.relay.VpnRelay
import java.io.Closeable
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Socket
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class RoutingApplication : Application(), AppRoutePlatform {
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    override fun ownerLookup(): SocketOwner = cm::getConnectionOwnerUid
    override fun registry(confirmedNetwork: Long, event: (VpnRouteEvent) -> Unit): RouteRegistry {
        val vpn = VpnEgressMonitor(cm, confirmedNetwork, event)
        return RouteRegistry(listOf(vpn), vpn::diagnostics, vpn)
    }
}

// A session watches the default network until sharing ends. Recovery updates
// the candidate only. A revoked grant can never become valid again, even if
// Android reuses the very same Network and the same routes.
internal class VpnEgressMonitor(
    private val cm: ConnectivityManager, handle: Long,
    private val event: (VpnRouteEvent) -> Unit = {}
) : RouteSource, VpnReapproval {
    override val grant = RouteGrant(APP_VPN_KEY, 1, 3)
    private class Lease(val vpn: Network, val routes: VpnIpv4Routes)
    private class Observation(val vpn: Network) {
        var internet = false
        var allowed = false
        var routes: VpnIpv4Routes? = null
        var count = 0
        val complete get() = internet && allowed && routes != null
    }

    private val observers = mutableSetOf<Watch>()
    private val active = mutableSetOf<AndroidVpnConnector>()
    private val outside = AtomicLong()
    private var registered = false
    private var closed = false
    private var withdrawing = false
    private var observed: Observation? = null
    private var token: VpnCandidate? = null
    private var lastHandle = handle
    private var lastRoutes: VpnIpv4Routes? = null
    private var prefixCount = 0
    private var blockedBy: VpnBlockReason? = null
    private var confirmed: Network? = null
    @Volatile private var lease: Lease? = null

    @Synchronized fun diagnostics(): String {
        val status = when {
            closed -> "SHARE_ENDED"
            blockedBy != null -> checkNotNull(blockedBy).name
            observed == null -> "WAIT_AVAILABLE"
            observed?.internet != true -> "WAIT_CAPS"
            observed?.routes == null -> "WAIT_IPV4"
            observed?.allowed != true -> "WAIT_BLOCK_STATUS"
            active.isEmpty() -> "WAIT_RECEIVER"
            else -> "SOCKETS_OK"
        }
        val summary = "A · VPN CHECK · $status"
        val ranges = lastRoutes ?: return summary
        val scope = if (ranges.full) "FULL" else "PARTIAL"
        return "$summary\nIPv4 $prefixCount · $scope · OUTSIDE ${outside.get()}"
    }

    private fun capabilityError(caps: NetworkCapabilities): VpnBlockReason? = when {
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> VpnBlockReason.NOT_VPN
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> VpnBlockReason.NO_INTERNET_CAP
        else -> null
    }

    private fun ipv4(link: LinkProperties) = link.routes.filter { it.destination.address is Inet4Address }
    private fun routeError(routes: List<RouteInfo>): VpnBlockReason? = when {
        routes.isEmpty() -> VpnBlockReason.NO_IPV4
        Build.VERSION.SDK_INT >= 33 && routes.any { it.type != RouteInfo.RTN_UNICAST } ->
            VpnBlockReason.IPV4_EXCEPTION
        else -> null
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = update(network, available = true) { null }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update(network) {
            capabilityError(caps).also { internet = it == null }
        }

        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
            val entries = ipv4(link)
            val error = routeError(entries)
            val next = if (error == null) VpnIpv4Routes.from(entries.map { it.destination }) else null
            update(network) {
                if (routes != next) token = null
                count = entries.size
                routes = next
                error
            }
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = update(network) {
            allowed = !blocked
            if (blocked) VpnBlockReason.ANDROID_BLOCKED else null
        }

        override fun onLost(network: Network) {
            val release = synchronized(this@VpnEgressMonitor) {
                if (closed || (network != observed?.vpn && network != confirmed)) return
                observed = null
                token = null
                withdraw(VpnBlockReason.NETWORK_LOST)
            }
            release?.invoke()
        }
    }

    init {
        val initial = try {
            if (handle == 0L) VpnBlockReason.NO_VPN_AT_CONFIRM else {
                confirmed = cm.activeNetwork?.takeIf { it.networkHandle == handle }
                if (confirmed == null) VpnBlockReason.DEFAULT_CHANGED_AT_START else null
            }
        } catch (_: RuntimeException) {
            VpnBlockReason.DEFAULT_READ
        }
        if (initial != null) withdraw(initial)?.invoke()
        try {
            cm.registerDefaultNetworkCallback(callback)
            registered = true
        } catch (_: RuntimeException) {
            synchronized(this) { withdraw(VpnBlockReason.REGISTER_CALLBACK) }?.invoke()
        }
    }

    private fun update(network: Network, available: Boolean = false,
                       change: Observation.() -> VpnBlockReason?) {
        val notify = synchronized(this) {
            if (closed) return
            if (available && observed?.vpn != network) {
                observed = Observation(network)
                token = null
            }
            val current = observed
            if (current == null || current.vpn != network) {
                // A foreign callback cannot fill in missing properties.
                return@synchronized if (confirmed != null && confirmed != network)
                    withdraw(VpnBlockReason.DEFAULT_CHANGED) else null
            }
            val error = current.change()
            if (!current.complete) token = null
            if (blockedBy != null) return
            if (confirmed != network) return@synchronized withdraw(VpnBlockReason.DEFAULT_CHANGED)
            if (error != null) return@synchronized withdraw(error)
            val old = lease
            if (old != null && old.routes != current.routes) {
                return@synchronized withdraw(VpnBlockReason.IPV4_CHANGED)
            }
            lastRoutes = current.routes
            prefixCount = current.count
            if (old != null || !current.complete) return
            activate(current)
        }
        notify?.invoke()
    }

    // Only this process's current confirmation dialog has the one-use token.
    // Never recycle it after loss, a blocked interval or a route-set change.
    @Synchronized override fun status(): VpnRecoveryState? {
        if (closed || !registered || blockedBy == null) return null
        val current = observed
        if (withdrawing || current == null || !current.complete) return VpnRecoveryState(null, false)
        if (token == null) token = VpnCandidate()
        return VpnRecoveryState(token, current.vpn.networkHandle == lastHandle)
    }

    // Run the Android reads on the explicit UI action, never in a network
    // callback. Recheck the token after IPC in case another callback raced it.
    override fun approve(candidate: VpnCandidate): Boolean {
        val expected = synchronized(this) {
            if (candidate !== token || closed || withdrawing || blockedBy == null) return false
            val current = observed ?: return false
            Lease(current.vpn, current.routes ?: return false)
        }
        val valid = try {
            val vpn = expected.vpn
            val caps = cm.getNetworkCapabilities(vpn)
            val routes = cm.getLinkProperties(vpn)?.let(::ipv4)
            caps != null && capabilityError(caps) == null && routes != null && routeError(routes) == null &&
                VpnIpv4Routes.from(routes.map { it.destination }) == expected.routes && cm.activeNetwork == vpn
        } catch (_: RuntimeException) {
            false
        }
        val notify = synchronized(this) {
            if (candidate !== token) return false
            token = null
            val current = observed ?: return false
            if (!valid || closed || withdrawing || blockedBy == null || !current.complete ||
                current.vpn != expected.vpn || current.routes != expected.routes) return false
            blockedBy = null
            confirmed = current.vpn
            lastHandle = current.vpn.networkHandle
            lastRoutes = current.routes
            prefixCount = current.count
            event(VpnRouteEvent.Reapproved)
            activate(current)
        }
        notify()
        return true
    }

    private fun activate(current: Observation): () -> Unit {
        lease = Lease(current.vpn, checkNotNull(current.routes))
        val targets = observers.toList()
        return { targets.forEach { it.refresh() } }
    }

    // Access is revoked before releasing the lock. Finish publishing BLOCKED
    // before offering another approval so even a rapid retry gets a new epoch.
    private fun withdraw(why: VpnBlockReason?): (() -> Unit)? {
        if (why != null) {
            if (closed || blockedBy != null) return null
            blockedBy = why
        }
        val previous = when {
            lease == null -> VpnStage.CHECKING
            active.isEmpty() -> VpnStage.WAIT_RECEIVER
            else -> VpnStage.SOCKETS_OK
        }
        lease = null
        confirmed = null
        token = null
        withdrawing = true
        val connectors = active.toList()
        active.clear()
        val targets = observers.toList()
        if (why == null) observers.clear() else event(VpnRouteEvent.Blocked(why, previous))
        return {
            connectors.forEach { it.close() }
            targets.forEach { it.refresh() }
            synchronized(this) { withdrawing = false }
        }
    }

    private fun fail(owner: Lease, reason: VpnBlockReason): Boolean {
        val release = synchronized(this) {
            if (lease !== owner) return false
            withdraw(reason)
        } ?: return false
        release()
        return true
    }

    private inner class Watch(private val changed: (Boolean) -> Unit) : Closeable {
        @Volatile private var removed = false
        private var last: Boolean? = null

        @Synchronized fun refresh() {
            val current = lease != null
            if (removed || last == current) return
            last = current
            changed(current)
        }

        override fun close() {
            removed = true
            synchronized(this@VpnEgressMonitor) { observers.remove(this) }
        }
    }

    override fun watch(changed: (Boolean) -> Unit): Closeable {
        val watch = Watch(changed)
        synchronized(this) { if (!closed) observers.add(watch) }
        watch.refresh()
        return watch
    }

    override fun capture(): RouteOpener? {
        val owner = lease ?: return null
        return RouteOpener { ref, reply, failed -> open(owner, ref, reply, failed) }
    }

    override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit) =
        open(checkNotNull(lease), ref, reply, failed)

    private fun open(owner: Lease, ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit): RouteConnector {
        check(lease === owner && ref.id == grant.id && ref.epoch in 1..0xffff_ffffL)
        var bindError: VpnBlockReason? = null
        val connector = try {
            AndroidVpnConnector(ref, owner.vpn, owner.routes, outside, { lease === owner },
                { bindError = it }, reply) { retired, broken ->
                if (broken && fail(owner, bindError ?: VpnBlockReason.RELAY_FAILURE)) failed()
                synchronized(this) { active.remove(retired) }
            }
        } catch (e: Exception) {
            fail(owner, bindError ?: VpnBlockReason.OPEN_CONNECTOR)
            throw e
        }
        synchronized(this) {
            if (lease === owner && !connector.closed) {
                active.add(connector)
                return connector
            }
        }
        connector.close()
        throw IOException("VPN changed while binding")
    }

    override fun close() {
        val cleanup = synchronized(this) {
            if (closed) return
            closed = true
            observed = null
            withdraw(null)
        }
        if (registered) runCatching { cm.unregisterNetworkCallback(callback) }
        cleanup?.invoke()
    }
}

private class AndroidVpnConnector(
    override val ref: RouteRef,
    network: Network,
    private val routes: VpnIpv4Routes,
    private val outside: AtomicLong,
    private val permitted: () -> Boolean,
    private val bindFailed: (VpnBlockReason) -> Unit,
    reply: (ByteArray) -> Unit,
    private val retired: (AndroidVpnConnector, Boolean) -> Unit
) : RouteConnector {
    private val stopped = AtomicBoolean()
    val closed get() = stopped.get()

    private val binder = object : VpnRelay.Binder {
        override fun valid() = !closed && permitted()
        private fun verify() {
            if (!valid()) throw IOException("VPN no longer available")
        }
        private fun bindChecked(operation: VpnBlockReason, bind: () -> Unit) {
            verify()
            try {
                bind()
            } catch (e: Exception) {
                bindFailed(operation)
                throw e
            }
            verify()
        }
        override fun bind(socket: Socket) = bindChecked(VpnBlockReason.BIND_TCP) { network.bindSocket(socket) }
        override fun bind(socket: DatagramSocket) = bindChecked(VpnBlockReason.BIND_UDP) { network.bindSocket(socket) }
    }

    init {
        // Prove both descriptor types can be bound before advertising READY.
        // No remote connection or synthetic user traffic is created here.
        SocketChannel.open().use {
            it.configureBlocking(false)
            binder.bind(it.socket())
        }
        DatagramChannel.open().use {
            it.configureBlocking(false)
            binder.bind(it.socket())
        }
    }

    private val relay = VpnRelay(binder, { if (binder.valid()) reply(it) }) {
        if (stopped.compareAndSet(false, true)) retired(this, true)
    }

    override fun trySend(packet: OwnedPacket): Boolean {
        if (!binder.valid()) return false
        if (!routes.coversDestination(packet.bytes)) {
            outside.incrementAndGet()
            return false
        }
        return relay.trySend(packet.bytes)
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        relay.close()
        retired(this, false)
    }
}
