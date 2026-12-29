package io.github.gys0821.wgni.helper

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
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

// A handle identifies a network, not permission to use it. Check the default
// and block status for this APK's UID independently of WGNI Aware.
internal class RelayVpn(
    private val cm: ConnectivityManager,
    private val handle: Long,
    private val coverage: ByteArray,
    private val revoked: () -> Unit
) : ConnectivityManager.NetworkCallback(), VpnRelay.Binder, Closeable {
    private val closed = AtomicBoolean()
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
    private inline fun observe(network: Network, check: () -> Boolean) {
        if (closed.get()) return
        if (network != vpn || !runCatching { check() }.getOrDefault(false)) {
            close()
            return
        }
        if (available && allowed && covered && owner != null) observed.countDown()
    }

    override fun onAvailable(network: Network) = observe(network) {
        available = true
        true
    }

    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = observe(network) {
        matches(caps).also { if (it && owner == null) owner = caps.ownerUid }
    }

    override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) = observe(network) {
        covered = verifiedRoutes(link) != null
        covered
    }

    override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = observe(network) {
        allowed = !blocked
        allowed
    }

    override fun onLost(network: Network) {
        if (network == vpn) close()
    }

    // The service owns this method's worker. No synchronous reads from a
    // ConnectivityManager callback, Binder dispatch or Android's main thread.
    fun prepare(): Boolean {
        if (closed.get() || handle == 0L) return false
        vpn = cm.activeNetwork?.takeIf { it.networkHandle == handle } ?: return false
        cm.registerDefaultNetworkCallback(this)
        registered.set(true)
        if (closed.get()) {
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
        if (cm.getNetworkCapabilities(vpn)?.let(::matches) != true) return false
        val current = cm.getLinkProperties(vpn)?.let(::verifiedRoutes) ?: return false
        if (cm.activeNetwork != vpn || !valid()) return false
        approved = current
        return valid()
    }

    override fun valid() = !closed.get() && observed.count == 0L

    // Recheck each packet inside the UID that opens the sockets, even when
    // the submitting client has already checked its own view of the VPN.
    fun permits(packet: ByteArray) = valid() && approved?.coversDestination(packet) == true

    private fun verify() {
        if (!valid()) throw IOException("VPN approval expired")
    }

    override fun bind(socket: Socket) {
        verify()
        vpn.bindSocket(socket)
        verify()
    }

    override fun bind(socket: DatagramSocket) {
        verify()
        vpn.bindSocket(socket)
        verify()
    }

    private fun unregister() {
        if (registered.compareAndSet(true, false)) runCatching { cm.unregisterNetworkCallback(this) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        observed.countDown()
        revoked()
        unregister()
    }
}
