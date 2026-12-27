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
    override fun registry(confirmedNetwork: Long): RouteRegistry {
        val vpn = VpnEgressMonitor(cm, confirmedNetwork)
        return RouteRegistry(listOf(vpn), vpn::diagnostics)
    }
}

// Only the default VPN the user actually confirmed is eligible. Do not
// request another app's VPN or switch the process default. Losing this grant
// is terminal for the sharing session, including all transport retries.
internal class VpnEgressMonitor(
    private val cm: ConnectivityManager, handle: Long
) : RouteSource {
    override val grant = RouteGrant(APP_VPN_KEY, 1, 3)
    private enum class State { CHECKING, READY, REVOKED }

    private val registered = AtomicBoolean()
    private val observers = mutableSetOf<Watch>()
    private val active = mutableSetOf<AndroidVpnConnector>()
    private var available = false
    private var internet = false
    private var coverage: VpnIpv4Routes? = null
    private var allowed = false
    private var prefixCount = 0
    private val outside = AtomicLong()
    private var reason = if (handle == 0L) "NO_VPN_AT_CONFIRM" else "DEFAULT_CHANGED_AT_START"
    private val network = try {
        if (handle == 0L) null else cm.activeNetwork?.takeIf { it.networkHandle == handle }
    } catch (_: RuntimeException) {
        reason = "DEFAULT_READ"
        null
    }
    @Volatile private var state = if (network == null) State.REVOKED else State.CHECKING

    // Live, session-local diagnostics only. Never include IPs or network identifiers.
    @Synchronized fun diagnostics(): String {
        val status = when {
            state == State.REVOKED -> reason
            !available -> "WAIT_AVAILABLE"
            !internet -> "WAIT_CAPS"
            coverage == null -> "WAIT_IPV4"
            !allowed -> "WAIT_BLOCK_STATUS"
            active.isEmpty() -> "WAIT_RECEIVER"
            else -> "SOCKETS_OK"
        }
        val summary = "A · VPN CHECK · $status"
        val ranges = coverage ?: return summary
        val scope = if (ranges.full) "FULL" else "PARTIAL"
        return "$summary\nIPv4 $prefixCount · $scope · OUTSIDE ${outside.get()}"
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = update(network) { available = true }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return revoke("NOT_VPN")
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return revoke("NO_INTERNET_CAP")
            update(network) { internet = true }
        }

        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
            val routes = link.routes.filter { it.destination.address is Inet4Address }
            if (routes.isEmpty()) return revoke("NO_IPV4")
            // Do not treat explicit exclusions as positive coverage.
            if (Build.VERSION.SDK_INT >= 33 && routes.any { it.type != RouteInfo.RTN_UNICAST }) {
                return revoke("IPV4_EXCEPTION")
            }
            val next = VpnIpv4Routes.from(routes.map { it.destination })
            update(network, next) { prefixCount = routes.size }
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
            if (blocked) revoke("ANDROID_BLOCKED") else update(network) { allowed = true }

        override fun onLost(network: Network) {
            if (network == this@VpnEgressMonitor.network) revoke("NETWORK_LOST")
        }
    }

    init {
        if (network != null) try {
            cm.registerDefaultNetworkCallback(callback)
            registered.set(true)
            // The first callback may have already rejected this network.
            if (state == State.REVOKED) unregister()
        } catch (_: RuntimeException) {
            revoke("REGISTER_CALLBACK")
        }
    }

    private fun unregister() {
        if (registered.compareAndSet(true, false)) runCatching { cm.unregisterNetworkCallback(callback) }
    }

    private fun update(candidate: Network, routes: VpnIpv4Routes? = null, mark: () -> Unit) {
        if (candidate != network) return revoke("DEFAULT_CHANGED")
        val notify = synchronized(this) {
            if (state == State.REVOKED) return
            // The live connector and its queued work are pinned to one union.
            if (state == State.READY && routes != null && routes != coverage) {
                return@synchronized withdraw("IPV4_CHANGED")
            }
            mark()
            if (state == State.READY) return
            if (routes != null) coverage = routes
            if (!available || !internet || coverage == null || !allowed) return
            state = State.READY
            val targets = observers.toList()
            return@synchronized { targets.forEach { it.refresh() } }
        }
        notify()
    }

    private fun revoke(why: String) {
        val cleanup = synchronized(this) {
            if (state == State.REVOKED) return
            withdraw(why)
        }
        cleanup()
    }

    // Invalidate the grant under the monitor lock. Never close a connector or
    // call an observer while holding that lock.
    private fun withdraw(why: String): () -> Unit {
        reason = why
        state = State.REVOKED
        val connectors = active.toList()
        active.clear()
        val notify = observers.toList()
        observers.clear()
        return {
            connectors.forEach { it.close() }
            unregister()
            notify.forEach { it.refresh() }
        }
    }

    // Initial subscription, a network callback and a bind failure can race.
    // Publish the latest state in order, outside the monitor's lock.
    private inner class Watch(private val changed: (Boolean) -> Unit) : Closeable {
        @Volatile private var closed = false
        private var last: Boolean? = null

        @Synchronized fun refresh() {
            val current = state == State.READY
            if (closed || last == current) return
            last = current
            changed(current)
        }

        override fun close() {
            closed = true
            synchronized(this@VpnEgressMonitor) { observers.remove(this) }
        }
    }

    override fun watch(changed: (Boolean) -> Unit): Closeable {
        val watch = Watch(changed)
        synchronized(this) { if (state != State.REVOKED) observers.add(watch) }
        watch.refresh()
        return watch
    }

    override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit): RouteConnector {
        val vpn = checkNotNull(network)
        val routes = synchronized(this) {
            check(state == State.READY && ref.id == grant.id && ref.epoch in 1..0xffff_ffffL)
            checkNotNull(coverage)
        }
        var bindError: String? = null
        val connector = try {
            AndroidVpnConnector(ref, vpn, routes, outside, { state == State.READY },
                { bindError = it }, reply) { retired, broken ->
                synchronized(this) { active.remove(retired) }
                if (broken && state == State.READY) {
                    revoke(bindError ?: "RELAY_FAILURE")
                    failed()
                }
            }
        } catch (e: Exception) {
            revoke(bindError ?: "OPEN_CONNECTOR")
            throw e
        }
        synchronized(this) {
            if (state == State.READY && !connector.closed) {
                active.add(connector)
                return connector
            }
        }
        connector.close()
        throw IOException("VPN changed while binding")
    }

    override fun close() = revoke("SHARE_ENDED")
}

private class AndroidVpnConnector(
    override val ref: RouteRef,
    network: Network,
    private val routes: VpnIpv4Routes,
    private val outside: AtomicLong,
    private val permitted: () -> Boolean,
    private val bindFailed: (String) -> Unit,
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
        private fun bindChecked(operation: String, bind: () -> Unit) {
            verify()
            try {
                bind()
            } catch (e: Exception) {
                bindFailed(operation)
                throw e
            }
            verify()
        }
        override fun bind(socket: Socket) = bindChecked("BIND_TCP") { network.bindSocket(socket) }
        override fun bind(socket: DatagramSocket) = bindChecked("BIND_UDP") { network.bindSocket(socket) }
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
