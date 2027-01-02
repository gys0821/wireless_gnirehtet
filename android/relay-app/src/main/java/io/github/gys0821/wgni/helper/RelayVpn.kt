package io.github.gys0821.wgni.helper

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import io.github.gys0821.wgni.RelayFailure
import io.github.gys0821.wgni.VpnIpv4Routes
import io.github.gys0821.wgni.relay.VpnRelay
import java.io.Closeable
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Socket
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

// A handle identifies a network, not permission to use it. Check the default
// and block status for this APK's UID independently of WGNI Aware.
internal class RelayVpn(
    private val cm: ConnectivityManager,
    private val handle: Long,
    private val coverage: ByteArray,
    private val revoked: () -> Unit
) : ConnectivityManager.NetworkCallback(), VpnRelay.Binder, Closeable {
    // Publish revocation and its cause together. A late callback or a bind
    // returning after shutdown must never replace the original result.
    private class End(val failure: RelayFailure?)
    private val ended = AtomicReference<End?>()
    val failure: RelayFailure? get() = ended.get()?.failure
    private val closed get() = ended.get() != null
    private val registered = AtomicBoolean()
    private val observed = CountDownLatch(1)
    private lateinit var vpn: Network
    private var available = false
    private var allowed = false
    private var owner: Int? = null
    private var covered = false
    @Volatile private var approved: VpnIpv4Routes? = null

    private fun matches(caps: NetworkCapabilities) =
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            (owner == null || owner == caps.ownerUid)

    private fun verifiedRoutes(link: LinkProperties): VpnIpv4Routes? {
        val routes = link.routes.filter { it.destination.address is Inet4Address }
        if (routes.isEmpty() || Build.VERSION.SDK_INT >= 33 &&
            routes.any { it.type != RouteInfo.RTN_UNICAST }) return null
        return VpnIpv4Routes.from(routes.map { it.destination })
            .takeIf { it.fingerprint().contentEquals(coverage) }
    }

    // Android serializes callbacks. A failed observation retires this entire
    // session even if the same default returns. A new grant needs a new pipe.
    private inline fun observe(network: Network, reason: RelayFailure, check: () -> Boolean) {
        if (closed) return
        if (network != vpn) return end(RelayFailure.DEFAULT_CHANGED)
        if (!runCatching { check() }.getOrDefault(false)) return end(reason)
        if (available && allowed && covered && owner != null) observed.countDown()
    }

    override fun onAvailable(network: Network) = observe(network, RelayFailure.DEFAULT_CHANGED) {
        available = true
        true
    }

    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
        observe(network, RelayFailure.CAPABILITIES) {
            matches(caps).also { if (it && owner == null) owner = caps.ownerUid }
        }

    override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) =
        observe(network, RelayFailure.ROUTES) {
            covered = verifiedRoutes(link) != null
            covered
        }

    override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
        observe(network, RelayFailure.BLOCKED) {
            allowed = !blocked
            allowed
        }

    override fun onLost(network: Network) {
        if (network == vpn) end(RelayFailure.NETWORK_LOST)
    }

    private inline fun <T> checked(reason: RelayFailure, action: () -> T): T = try {
        action()
    } catch (e: Exception) {
        end(reason)
        throw e
    }

    private fun reject(reason: RelayFailure): Boolean {
        end(reason)
        return false
    }

    private fun currentNetwork() = checked(RelayFailure.DEFAULT_CHANGED) { cm.activeNetwork }

    // The service owns this method's worker. No synchronous reads from a
    // ConnectivityManager callback, Binder dispatch or Android's main thread.
    fun prepare(): Boolean {
        if (closed) return false
        if (handle == 0L) return reject(RelayFailure.DEFAULT_CHANGED)
        vpn = currentNetwork()?.takeIf { it.networkHandle == handle }
            ?: return reject(RelayFailure.DEFAULT_CHANGED)
        cm.registerDefaultNetworkCallback(this)
        registered.set(true)
        if (closed) {
            unregister()
            return false
        }
        if (!observed.await(3, TimeUnit.SECONDS) || !valid()) return false
        SocketChannel.open().use {
            it.configureBlocking(false)
            bind(it.socket())
        }
        DatagramChannel.open().use {
            it.configureBlocking(false)
            bind(it.socket())
        }
        val capable = checked(RelayFailure.CAPABILITIES) {
            cm.getNetworkCapabilities(vpn)?.let(::matches) == true
        }
        val current = checked(RelayFailure.ROUTES) { cm.getLinkProperties(vpn)?.let(::verifiedRoutes) }
        // Android may already return null properties for a replaced network.
        if (currentNetwork() != vpn) return reject(RelayFailure.DEFAULT_CHANGED)
        if (!capable) return reject(RelayFailure.CAPABILITIES)
        if (current == null) return reject(RelayFailure.ROUTES)
        if (!valid()) return false
        approved = current
        return valid()
    }

    override fun valid() = observed.count == 0L && !closed

    // Recheck each packet inside the UID that opens the sockets, even when
    // the submitting client has already checked its own view of the VPN.
    fun permits(packet: ByteArray) = valid() && approved?.coversDestination(packet) == true

    private fun verify() {
        if (!valid()) throw IOException("VPN approval expired")
    }

    override fun bind(socket: Socket) {
        verify()
        checked(RelayFailure.BIND_TCP) { vpn.bindSocket(socket) }
        verify()
    }

    override fun bind(socket: DatagramSocket) {
        verify()
        checked(RelayFailure.BIND_UDP) { vpn.bindSocket(socket) }
        verify()
    }

    private fun unregister() {
        if (registered.compareAndSet(true, false)) runCatching { cm.unregisterNetworkCallback(this) }
    }

    override fun close() = end(null)

    private fun end(reason: RelayFailure?) {
        if (!ended.compareAndSet(null, End(reason))) return
        observed.countDown()
        try { revoked() } finally { unregister() }
    }
}
