package io.github.gys0821.wgni

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import java.util.concurrent.atomic.AtomicReference

internal class RoutingApplication : Application(), AppRoutePlatform {
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    override fun ownerLookup(): SocketOwner = cm::getConnectionOwnerUid
    override fun registry(confirmedNetwork: Long, autoReapprove: Boolean,
                          event: (VpnRouteEvent) -> Unit): RouteRegistry {
        // A sharing window keeps its original backend, even through radio handovers.
        val helper = if (AppRouteStore(this).separateRelay()) RelayBinding(this) else null
        val vpn = VpnEgressMonitor(cm, confirmedNetwork, event, autoReapprove, helper)
        return RouteRegistry(listOf(vpn), vpn::diagnostics, vpn)
    }
}

// A revoked grant can never become valid again. Optional session consent
// permits a fresh grant for the initial scope after a separate live check.
internal class VpnEgressMonitor(
    private val cm: ConnectivityManager, handle: Long,
    private val event: (VpnRouteEvent) -> Unit = {},
    autoReapprove: Boolean = false,
    private val helper: RelayDialer? = null
) : RouteSource, VpnReapproval {
    override val grant = RouteGrant(APP_VPN_KEY, 1, 3)
    private data class Scope(val routes: VpnIpv4Routes, val ownerUid: Int)
    private class Lease(val vpn: Network, val scope: Scope) {
        var boundAt: Long? = null
    }
    private class Observation(val vpn: Network) {
        var internet = false
        var ownerUid = -1
        var allowed = false
        var routes: VpnIpv4Routes? = null
        var count = 0
        val complete get() = internet && allowed && routes != null
        fun scope() = Scope(checkNotNull(routes), ownerUid)
    }

    private val observers = mutableSetOf<Watch>()
    private val active = mutableSetOf<VpnConnector>()
    private val outside = AtomicLong()
    private var retiredCapacityDrops = 0L
    private var registered = false
    private var closed = false
    private var withdrawing = false
    private var observed: Observation? = null
    private val retiredNetworks = linkedSetOf<Network>()
    private var token: VpnCandidate? = null
    private var handler = if (autoReapprove && handle != 0L) Handler(Looper.getMainLooper()) else null
    private var initialScope: Scope? = null
    private var pending: Runnable? = null
    private var attempts = 0
    private var lastHandle = handle
    private var lastRoutes: VpnIpv4Routes? = null
    private var prefixCount = 0
    private var blockedBy: VpnBlockReason? = null
    private var confirmed: Network? = null
    @Volatile private var lease: Lease? = null

    // Count drops for this sharing session, including earlier VPN epochs.
    private fun capacityDrops() = retiredCapacityDrops + active.sumOf { it.capacityDrops }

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
        val summary = "A · VPN CHECK · $status" + if (helper != null) " · WGNI Relay" else ""
        val ranges = lastRoutes ?: return summary
        val scope = if (ranges.full) "FULL" else "PARTIAL"
        val drops = capacityDrops()
        val limit = if (drops > 0) " · LIMIT $drops" else ""
        return "$summary\nIPv4 $prefixCount · $scope · OUTSIDE ${outside.get()}$limit"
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
            if (ownerUid != caps.ownerUid) invalidate()
            ownerUid = caps.ownerUid
            capabilityError(caps).also { internet = it == null }
        }

        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
            val entries = ipv4(link)
            val error = routeError(entries)
            val next = if (error == null) VpnIpv4Routes.from(entries.map { it.destination }) else null
            update(network) {
                if (routes != next) invalidate()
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
                retire(network)
                observed = null
                invalidate()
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
            synchronized(this) {
                registered = true
                schedule()
            }
        } catch (_: RuntimeException) {
            synchronized(this) { withdraw(VpnBlockReason.REGISTER_CALLBACK) }?.invoke()
        }
    }

    // Remember only networks we actually observed leaving the default role.
    // An unknown or evicted handle is still treated as a potential change.
    private fun retire(network: Network) {
        retiredNetworks.add(network)
        if (retiredNetworks.size > 16) retiredNetworks.remove(retiredNetworks.first())
    }

    private fun update(network: Network, available: Boolean = false,
                       change: Observation.() -> VpnBlockReason?) {
        val notify = synchronized(this) {
            if (closed) return
            if (available && observed?.vpn != network) {
                // onAvailable always starts a new observation, even for a
                // previously retired handle. No old properties follow it.
                (observed?.vpn ?: confirmed)?.takeIf { it != network }?.let(::retire)
                retiredNetworks.remove(network)
                observed = Observation(network)
                invalidate()
            }
            val current = observed
            if (current == null || current.vpn != network) {
                if (network in retiredNetworks) return
                // A foreign callback cannot fill in missing properties.
                return@synchronized if (confirmed != null && confirmed != network)
                    withdraw(VpnBlockReason.DEFAULT_CHANGED) else null
            }
            val error = current.change()
            if (!current.complete) invalidate()
            if (blockedBy != null) {
                schedule()
                return
            }
            if (confirmed != network) return@synchronized withdraw(VpnBlockReason.DEFAULT_CHANGED)
            if (error != null) return@synchronized withdraw(error)
            val old = lease
            if (old != null && old.scope.ownerUid != current.ownerUid) {
                return@synchronized withdraw(VpnBlockReason.DEFAULT_CHANGED)
            }
            if (old != null && old.scope.routes != current.routes) {
                return@synchronized withdraw(VpnBlockReason.IPV4_CHANGED)
            }
            lastRoutes = current.routes
            prefixCount = current.count
            if (old != null || !current.complete) return
            // Only the explicitly confirmed, initially usable VPN can arm recovery.
            if (handler != null) initialScope = current.scope()
            activate(current)
        }
        notify?.invoke()
    }

    override val automatic get() = synchronized(this) { initialScope != null }

    @Synchronized override fun stopAutomatic() {
        invalidate()
        handler = null
        initialScope = null
    }

    // Called under the monitor lock. Identical callbacks do not restart the
    // timer or retry budget. A real change invalidates even an in-flight read.
    private fun invalidate(resetAttempts: Boolean = true) {
        token = null
        pending?.let { handler?.removeCallbacks(it) }
        pending = null
        if (resetAttempts) attempts = 0
    }

    private fun schedule() {
        val timer = handler ?: return
        val current = observed ?: return
        if (closed || !registered || withdrawing || blockedBy == null || pending != null ||
            attempts >= 4 || !current.complete || current.scope() != initialScope) return
        // Android can redact the VPN owner. Equality includes redaction state,
        // and compares the actual IPv4 coverage, not the number of prefixes.
        val ticket = VpnCandidate()
        val task = Runnable { approveChecked(ticket, auto = true) }
        if (timer.postDelayed(task, 1000L shl attempts)) {
            token = ticket
            pending = task
            attempts++
        }
    }

    @Synchronized override fun status(): VpnRecoveryState? {
        if (closed || !registered || blockedBy == null) return null
        val current = observed
        if (withdrawing || current == null || !current.complete) return VpnRecoveryState(null, false)
        val same = current.vpn.networkHandle == lastHandle
        if (pending != null) return VpnRecoveryState(null, same, autoPending = true)
        if (token == null) token = VpnCandidate()
        return VpnRecoveryState(token, same)
    }

    override fun approve(candidate: VpnCandidate) = approveChecked(candidate, auto = false)

    // Never make synchronous Android reads inside a network callback. Both
    // approval paths recheck the one-use token after the unlocked IPC calls.
    private fun approveChecked(candidate: VpnCandidate, auto: Boolean): Boolean {
        val expected = synchronized(this) {
            if (candidate !== token || closed || withdrawing || blockedBy == null ||
                auto != (pending != null)) return false
            val current = observed ?: return false
            if (!current.complete || (auto && current.scope() != initialScope)) return false
            Lease(current.vpn, current.scope())
        }
        val valid = try {
            val vpn = expected.vpn
            val caps = cm.getNetworkCapabilities(vpn)
            val routes = cm.getLinkProperties(vpn)?.let(::ipv4)
            caps != null && capabilityError(caps) == null && caps.ownerUid == expected.scope.ownerUid &&
                routes != null && routeError(routes) == null &&
                VpnIpv4Routes.from(routes.map { it.destination }) == expected.scope.routes &&
                cm.activeNetwork == vpn
        } catch (_: RuntimeException) {
            false
        }
        val notify = synchronized(this) {
            if (candidate !== token) return false
            invalidate(resetAttempts = false)
            val current = observed ?: return false
            if (!valid || closed || withdrawing || blockedBy == null || !current.complete ||
                current.vpn != expected.vpn || current.scope() != expected.scope) {
                if (auto) schedule()
                return false
            }
            // Manual approval is never permission to follow another VPN later.
            if (!auto) stopAutomatic()
            blockedBy = null
            confirmed = current.vpn
            lastHandle = current.vpn.networkHandle
            lastRoutes = current.routes
            prefixCount = current.count
            event(if (auto) VpnRouteEvent.AutoReapproved else VpnRouteEvent.Reapproved)
            activate(current)
        }
        notify()
        return true
    }

    private fun activate(current: Observation): () -> Unit {
        lease = Lease(current.vpn, current.scope())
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
        // A sustained recovery gets a fresh budget for a later relay failure.
        // A grant alone cannot reset it, as binding may fail on every attempt.
        val boundAt = lease?.boundAt
        lease = null
        confirmed = null
        invalidate(resetAttempts = boundAt != null && SystemClock.elapsedRealtime() - boundAt >= 30_000L)
        withdrawing = true
        val connectors = active.toList()
        retiredCapacityDrops = capacityDrops()
        active.clear()
        val targets = observers.toList()
        if (why == null) observers.clear() else event(VpnRouteEvent.Blocked(why, previous))
        return {
            connectors.forEach { it.close() }
            targets.forEach { it.refresh() }
            synchronized(this) {
                withdrawing = false
                schedule()
            }
        }
    }

    private fun fail(permitted: () -> Boolean, reason: VpnBlockReason): Boolean {
        val release = synchronized(this) {
            if (!permitted()) return false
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

    override fun capture(attemptActive: () -> Boolean): RouteOpener? {
        val owner = lease ?: return null
        return RouteOpener { ref, reply, failed -> open(owner, ref, reply, failed, attemptActive) }
    }

    override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit) =
        open(checkNotNull(lease), ref, reply, failed)

    private fun open(owner: Lease, ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit,
                     attemptActive: () -> Boolean = { true }): RouteConnector {
        // A native bind can finish after its mux has closed. A replacement
        // mux can already be using the same lease and numeric route epoch.
        val permitted = { lease === owner && attemptActive() }
        check(permitted() && ref.id == grant.id && ref.epoch in 1..0xffff_ffffL)
        val bindError = AtomicReference<VpnBlockReason?>()
        var channel: RelayStream? = null
        fun cause(fallback: VpnBlockReason) =
            channel?.failure?.blockReason() ?: bindError.get() ?: fallback
        val retired: (VpnConnector, Boolean) -> Unit = { old, broken ->
            val reason = if (helper == null) VpnBlockReason.RELAY_FAILURE else VpnBlockReason.HELPER_LOST
            if (broken && fail(permitted, cause(reason))) failed()
            synchronized(this) {
                if (active.remove(old)) retiredCapacityDrops += old.capacityDrops
            }
        }
        val connector = try {
            if (helper == null) AndroidVpnConnector(ref, owner.vpn, owner.scope.routes, outside, permitted,
                bindError::set, reply, retired)
            else {
                bindError.set(VpnBlockReason.HELPER_OPEN)
                val pipe = helper.open(owner.vpn.networkHandle, owner.scope.routes.fingerprint(),
                    reply is ClassicReplies, permitted)
                channel = pipe
                RemoteVpnConnector(ref, owner.scope.routes, outside, permitted, reply, retired, pipe)
                    .also { it.start() }
                    .also { bindError.set(null) }
            }
        } catch (e: Exception) {
            fail(permitted, cause(VpnBlockReason.OPEN_CONNECTOR))
            throw e
        }
        synchronized(this) {
            if (permitted() && !connector.closed) {
                if (owner.boundAt == null) owner.boundAt = SystemClock.elapsedRealtime()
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
            stopAutomatic()
            observed = null
            retiredNetworks.clear()
            withdraw(null)
        }
        if (registered) runCatching { cm.unregisterNetworkCallback(callback) }
        cleanup?.invoke()
    }
}

private fun RelayFailure.blockReason() = when (this) {
    RelayFailure.DEFAULT_CHANGED -> VpnBlockReason.HELPER_DEFAULT_CHANGED
    RelayFailure.CAPABILITIES -> VpnBlockReason.HELPER_CAPABILITIES
    RelayFailure.ROUTES -> VpnBlockReason.HELPER_ROUTES
    RelayFailure.BLOCKED -> VpnBlockReason.HELPER_BLOCKED
    RelayFailure.NETWORK_LOST -> VpnBlockReason.HELPER_NETWORK_LOST
    RelayFailure.BIND_TCP -> VpnBlockReason.HELPER_BIND_TCP
    RelayFailure.BIND_UDP -> VpnBlockReason.HELPER_BIND_UDP
    RelayFailure.ENGINE -> VpnBlockReason.HELPER_ENGINE
    RelayFailure.CHANNEL -> VpnBlockReason.HELPER_CHANNEL
    RelayFailure.SERVICE -> VpnBlockReason.HELPER_SERVICE
    RelayFailure.CONTROL -> VpnBlockReason.HELPER_CONTROL
}

internal interface VpnConnector : RouteConnector, FlowControlledRoute {
    val closed: Boolean
    val capacityDrops: Long
}

private class AndroidVpnConnector(
    override val ref: RouteRef,
    network: Network,
    private val routes: VpnIpv4Routes,
    private val outside: AtomicLong,
    private val permitted: () -> Boolean,
    private val bindFailed: (VpnBlockReason) -> Unit,
    reply: (ByteArray) -> Unit,
    private val retired: (VpnConnector, Boolean) -> Unit
) : VpnConnector {
    private val stopped = AtomicBoolean()
    override val closed get() = stopped.get()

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

    private val relay = vpnRelay(binder, reply) {
        if (stopped.compareAndSet(false, true)) retired(this, true)
    }
    override val capacityDrops get() = relay.capacityDrops()

    override fun setReadPaused(paused: Boolean) {
        if (!closed) relay.setReadPaused(paused)
    }

    override fun relayStats(): RelayStats? {
        if (closed || !permitted()) return null
        // Read the subset before the growing total so full drops stay nonnegative.
        val limited = relay.inboxLimited()
        return RelayStats(relay.tcpCount(), relay.udpCount(), relay.peakInbox(), relay.retransmissions(),
            relay.inboxDrops(), relay.udpDrops(), capacityDrops, limited)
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

// Keep the Classic writer's completion contract through the platform adapter.
// The legacy route and non-Classic tests retain their existing callback.
internal fun vpnRelay(binder: VpnRelay.Binder, reply: (ByteArray) -> Unit, failure: Runnable): VpnRelay =
    if (reply is ClassicReplies) {
        VpnRelay.classic(binder, { packet, ticket ->
            val receipt = if (ticket == null) ClassicReplies.Receipt(binder::valid) {}
                else ClassicReplies.Receipt(ticket::current, ticket::finish)
            reply.offer(packet, receipt)
        }, failure)
    } else VpnRelay(binder, { if (binder.valid()) reply(it) }, failure)
