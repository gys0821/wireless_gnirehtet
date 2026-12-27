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

internal class RoutingApplication : Application(), AppRoutePlatform {
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    override fun ownerLookup(): SocketOwner = cm::getConnectionOwnerUid
    override fun registry(confirmedNetwork: Long) =
        RouteRegistry(listOf(VpnEgressMonitor(cm, confirmedNetwork)))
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
    private var routed = false
    private var allowed = false
    private val network = try {
        if (handle == 0L) null else cm.activeNetwork?.takeIf { it.networkHandle == handle }
    } catch (_: RuntimeException) {
        null
    }
    @Volatile private var state = if (network == null) State.REVOKED else State.CHECKING

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = update(network, true) { available = true }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
            update(network, caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) { internet = true }

        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
            val routes = link.routes.filter { it.destination.address is Inet4Address }
            // Unknown future targets must not enter an exclusion route.
            val full = routes.any { it.isDefaultRoute } && (Build.VERSION.SDK_INT < 33 ||
                routes.none { it.type != RouteInfo.RTN_UNICAST })
            update(network, full) { routed = true }
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
            update(network, !blocked) { allowed = true }

        override fun onLost(network: Network) {
            if (network == this@VpnEgressMonitor.network) revoke()
        }
    }

    init {
        if (network != null) try {
            cm.registerDefaultNetworkCallback(callback)
            registered.set(true)
            // The first callback may have already rejected this network.
            if (state == State.REVOKED) unregister()
        } catch (_: RuntimeException) {
            revoke()
        }
    }

    private fun unregister() {
        if (registered.compareAndSet(true, false)) runCatching { cm.unregisterNetworkCallback(callback) }
    }

    private fun update(candidate: Network, eligible: Boolean, mark: () -> Unit) {
        if (candidate != network || !eligible) return revoke()
        val notify = synchronized(this) {
            if (state != State.CHECKING) return
            mark()
            if (!available || !internet || !routed || !allowed) return
            state = State.READY
            observers.toList()
        }
        notify.forEach { it.refresh() }
    }

    private fun revoke() {
        val connectors: List<AndroidVpnConnector>
        val notify: List<Watch>
        synchronized(this) {
            if (state == State.REVOKED) return
            state = State.REVOKED
            connectors = active.toList()
            active.clear()
            notify = observers.toList()
            observers.clear()
        }
        connectors.forEach { it.close() }
        unregister()
        notify.forEach { it.refresh() }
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
        check(state == State.READY && ref.id == grant.id && ref.epoch in 1..0xffff_ffffL)
        val connector = try {
            AndroidVpnConnector(ref, vpn, { state == State.READY }, reply) { retired, broken ->
                synchronized(this) { active.remove(retired) }
                if (broken && state == State.READY) {
                    revoke()
                    failed()
                }
            }
        } catch (e: Exception) {
            revoke()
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

    override fun close() = revoke()
}

private class AndroidVpnConnector(
    override val ref: RouteRef,
    network: Network,
    private val permitted: () -> Boolean,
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
        override fun bind(socket: Socket) {
            verify()
            network.bindSocket(socket)
            verify()
        }
        override fun bind(socket: DatagramSocket) {
            verify()
            network.bindSocket(socket)
            verify()
        }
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

    override fun trySend(packet: OwnedPacket) = binder.valid() && relay.trySend(packet.bytes)

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        relay.close()
        retired(this, false)
    }
}
