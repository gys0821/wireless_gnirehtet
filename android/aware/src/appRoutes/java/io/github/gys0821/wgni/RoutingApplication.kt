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

// A future transport provider supplies its own UI operations, identity
// validation and session observer. The peer routing policy stays common.
internal interface VpnProviderBackend : SharedVpnProvider {
    fun openTunnel(): OuterTunnel
}

internal class RoutingApplication : Application(), AppRoutePlatform {
    override val vpnProvider: VpnProviderBackend by lazy { OpenVpnProvider(this) }
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    override fun ownerLookup(): SocketOwner = cm::getConnectionOwnerUid
    override fun registry(confirmedNetwork: Long, autoReapprove: Boolean,
                          event: (VpnRouteEvent) -> Unit): RouteRegistry {
        val vpn = VpnEgressMonitor(cm, confirmedNetwork, event, autoReapprove, vpnProvider.openTunnel())
        return RouteRegistry(listOf(vpn), vpn::diagnostics, vpn)
    }
}

// A revoked grant can never become valid again. Optional session consent
// permits a fresh grant for the initial scope after a separate live check.
internal class VpnEgressMonitor(
    private val cm: ConnectivityManager, handle: Long,
    private val event: (VpnRouteEvent) -> Unit = {},
    autoReapprove: Boolean = false,
    private val outer: OuterTunnel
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
    private val active = mutableSetOf<AndroidVpnConnector>()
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

    private var stream: String? = null
    private var waitingScope: Scope? = null
    private var checkingInitial: Lease? = null
    private fun ready() = stream != null && outer.fresh()

    // No new inner connection can inherit an earlier stream, even when
    // OpenVPN keeps the same Android TUN open across a TCP reconnect.
    private fun streamChanged(next: String?) {
        val notify = synchronized(this) {
            if (closed) return
            val authenticated = next?.takeIf { outer.fresh() }
            if (authenticated == stream) return
            stream = authenticated
            checkingInitial = null
            invalidate()
            if (lease != null) return@synchronized withdraw(VpnBlockReason.BRIDGE_LOST)
            val current = observed
            if (blockedBy != null) {
                schedule()
                return
            }
            if (!checkProof() || current == null || !current.complete || confirmed != current.vpn) return
            // Two authenticated samples can take several seconds. The Android
            // default may already have changed while its callback is queued.
            val expected = Lease(current.vpn, current.scope())
            checkingInitial = expected
            return@synchronized { confirmInitial(expected) }
        }
        notify?.invoke()
    }

    // Runs on the outer observer, outside Android callbacks and our lock.
    private fun confirmInitial(expected: Lease) {
        val valid = liveScopeMatches(expected)
        val notify = synchronized(this) {
            if (checkingInitial !== expected || closed || blockedBy != null) return
            checkingInitial = null
            val current = observed
            if (!valid || current == null || !current.complete ||
                current.vpn != expected.vpn || current.scope() != expected.scope) {
                return@synchronized withdraw(VpnBlockReason.DEFAULT_CHANGED)
            }
            // A slow Android read can outlive the bridge proof. Keep waiting
            // for the same scope and repeat the entire check on a fresh sample.
            if (!checkProof()) return
            activateInitial(current)
        }
        notify?.invoke()
    }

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
            !ready() || checkingInitial != null -> "WAIT_TERMUX_STREAM"
            active.isEmpty() -> "WAIT_RECEIVER"
            else -> "SOCKETS_OK"
        }
        val summary = "A · VPN CHECK · $status"
        val ranges = lastRoutes ?: return summary
        val scope = if (ranges.full) "FULL" else "PARTIAL"
        val drops = capacityDrops()
        val limit = if (drops > 0) " · LIMIT $drops" else ""
        return "$summary\nIPv4 $prefixCount · $scope · OUTSIDE ${outside.get()}$limit"
    }

    private fun capabilityError(caps: NetworkCapabilities): VpnBlockReason? = when {
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) -> VpnBlockReason.NOT_VPN
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> VpnBlockReason.NO_INTERNET_CAP
        !outer.matchesOwner(caps.ownerUid) -> VpnBlockReason.BRIDGE_OWNER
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
            val invalid = routeError(entries)
            val coverage = if (invalid == null) VpnIpv4Routes.from(entries.map { it.destination }) else null
            // Neither a partial profile nor a half-installed pair of /1
            // routes may authorize a socket, even with a live bridge.
            val error = if (coverage?.full == false) VpnBlockReason.BRIDGE_PARTIAL else invalid
            val next = coverage.takeIf { error == null }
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
            outer.observe(::streamChanged)
            cm.registerDefaultNetworkCallback(callback)
            synchronized(this) {
                registered = true
                schedule()
            }
        } catch (_: RuntimeException) {
            outer.close()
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
            val prior = old?.scope ?: waitingScope
            if (prior != null && prior.ownerUid != current.ownerUid) {
                return@synchronized withdraw(VpnBlockReason.DEFAULT_CHANGED)
            }
            if (prior != null && prior.routes != current.routes) {
                return@synchronized withdraw(VpnBlockReason.IPV4_CHANGED)
            }
            lastRoutes = current.routes
            prefixCount = current.count
            if (old != null || !current.complete || checkingInitial != null) return
            if (checkProof()) activateInitial(current) else {
                waitingScope = current.scope()
                null
            }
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

    // Only called without an active lease. A stale snapshot cannot hold a
    // one-use token or leave a consumed timer marked as pending. Requiring
    // another observer update also handles a reconnect to the same stream.
    private fun checkProof(): Boolean {
        if (stream == null) return false
        if (outer.fresh()) return true
        stream = null
        invalidate()
        return false
    }

    private fun schedule() {
        val timer = handler ?: return
        val current = observed ?: return
        if (closed || !registered || withdrawing || blockedBy == null || !checkProof() ||
            pending != null || attempts >= 4 || !current.complete || current.scope() != initialScope) return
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
        if (!checkProof() || withdrawing || current == null || !current.complete)
            return VpnRecoveryState(null, false)
        val same = current.vpn.networkHandle == lastHandle
        if (pending != null) return VpnRecoveryState(null, same, autoPending = true)
        if (token == null) token = VpnCandidate()
        return VpnRecoveryState(token, same)
    }

    override fun approve(candidate: VpnCandidate) = approveChecked(candidate, auto = false)

    private fun liveScopeMatches(expected: Lease): Boolean = try {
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

    // Never make synchronous Android reads inside a network callback. Both
    // approval paths recheck the one-use token after the unlocked IPC calls.
    private fun approveChecked(candidate: VpnCandidate, auto: Boolean): Boolean {
        val expected = synchronized(this) {
            if (candidate !== token || closed || withdrawing || blockedBy == null ||
                auto != (pending != null) || !checkProof()) return false
            val current = observed ?: return false
            if (!current.complete || (auto && current.scope() != initialScope)) return false
            Lease(current.vpn, current.scope())
        }
        val valid = liveScopeMatches(expected)
        val notify = synchronized(this) {
            if (candidate !== token || !checkProof()) return false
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
            // Commit first. A synchronous loss or close reported by a
            // listener must never be followed by restoring this lease.
            val refresh = activate(current)
            report(if (auto) VpnRouteEvent.AutoReapproved else VpnRouteEvent.Reapproved)
            refresh
        }
        notify()
        return true
    }

    private fun activateInitial(current: Observation): () -> Unit {
        // Only an initially usable Android VPN and authenticated transport
        // can arm recovery. A manual approval later never arms it.
        if (handler != null) initialScope = current.scope()
        return activate(current)
    }

    private fun activate(current: Observation): () -> Unit {
        waitingScope = null
        lease = Lease(current.vpn, current.scope())
        val targets = observers.toList()
        return { targets.forEach { it.refresh() } }
    }

    // Diagnostics are advisory. They cannot interrupt a revocation before
    // its sockets are retired, or terminate the tunnel observation thread.
    private fun report(value: VpnRouteEvent) {
        try {
            event(value)
        } catch (_: RuntimeException) {
            // The service may already have stopped.
        }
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
        waitingScope = null
        checkingInitial = null
        val boundAt = lease?.boundAt
        lease = null
        confirmed = null
        invalidate(resetAttempts = boundAt != null && SystemClock.elapsedRealtime() - boundAt >= 30_000L)
        withdrawing = true
        val connectors = active.toList()
        retiredCapacityDrops = capacityDrops()
        active.clear()
        val targets = observers.toList()
        if (why == null) observers.clear() else report(VpnRouteEvent.Blocked(why, previous))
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
            val current = lease != null && outer.fresh()
            if (removed || last == current) return
            last = current
            try {
                changed(current)
            } catch (_: RuntimeException) {
                // One retiring attempt cannot suppress notifications to
                // other attempts or strand the monitor in withdrawal.
            }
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
        if (!outer.fresh()) return null
        return RouteOpener { ref, reply, failed -> open(owner, ref, reply, failed, attemptActive) }
    }

    override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit) =
        open(checkNotNull(lease), ref, reply, failed)

    private fun open(owner: Lease, ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit,
                     attemptActive: () -> Boolean = { true }): RouteConnector {
        // A native bind can finish after its mux has closed. A replacement
        // mux can already be using the same lease and numeric route epoch.
        val permitted = { lease === owner && attemptActive() && outer.fresh() }
        check(permitted() && ref.id == grant.id && ref.epoch in 1..0xffff_ffffL)
        val bindError = AtomicReference<VpnBlockReason?>()
        val connector = try {
            AndroidVpnConnector(ref, owner.vpn, owner.scope.routes, outside, permitted,
                bindError::set, reply) { retired, broken ->
                if (broken && fail(permitted, bindError.get() ?: VpnBlockReason.RELAY_FAILURE)) failed()
                synchronized(this) {
                    if (active.remove(retired)) retiredCapacityDrops += retired.capacityDrops
                }
            }
        } catch (e: Exception) {
            fail(permitted, bindError.get() ?: VpnBlockReason.OPEN_CONNECTOR)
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
        outer.close()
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
) : RouteConnector, FlowControlledRoute {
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

    private val relay = vpnRelay(binder, reply) {
        if (stopped.compareAndSet(false, true)) retired(this, true)
    }
    val capacityDrops get() = relay.capacityDrops()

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
