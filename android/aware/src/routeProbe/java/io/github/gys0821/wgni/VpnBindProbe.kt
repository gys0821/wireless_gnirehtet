package io.github.gys0821.wgni

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import android.os.SystemClock
import java.io.Closeable
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.ByteChannel
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS

/** One explicit run on A. A new Android Network always needs a new user action. */
internal class VpnBindProbe(
    private val vpn: Vpn,
    private val target: InetSocketAddress,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) : Closeable {
    constructor(context: Context, target: InetSocketAddress) :
        this(DefaultVpn(context, target), target, SystemClock::elapsedRealtime)

    internal enum class Event {
        AVAILABLE, VPN_INTERNET, IPV4_DEFAULT, UNBLOCKED,
        NO_VPN, NO_ROUTE, BLOCKED, LOST, REPLACED
    }

    internal interface Vpn : Closeable {
        fun watch(report: (Event) -> Unit)
        fun bind(socket: Socket)
        fun bind(socket: DatagramSocket)
    }

    private class DefaultVpn(context: Context, private val target: InetSocketAddress) : Vpn {
        private val cm = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
        private lateinit var selected: Network
        private var observer: ConnectivityManager.NetworkCallback? = null

        private fun eligible(caps: NetworkCapabilities?) =
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)

        private fun routed(link: LinkProperties?): Boolean {
            val routes = link?.routes ?: return false
            if (routes.none { it.isDefaultRoute && it.destination.address is Inet4Address }) return false
            // Android 13+ also exposes VPN exclusion routes.
            return Build.VERSION.SDK_INT < 33 || routes.none {
                it.matches(target.address) && it.type != RouteInfo.RTN_UNICAST
            }
        }

        override fun watch(report: (Event) -> Unit) {
            val path = cm.activeNetwork
            if (path == null || !eligible(cm.getNetworkCapabilities(path))) return report(Event.NO_VPN)
            if (!routed(cm.getLinkProperties(path))) return report(Event.NO_ROUTE)
            selected = path
            // Pin the network chosen at start. Wait for all four observations on
            // the default callback, including an explicit unblocked notification.
            val callback = object : ConnectivityManager.NetworkCallback() {
                private fun update(network: Network, event: Event) =
                    report(if (network == selected) event else Event.REPLACED)

                override fun onAvailable(network: Network) = update(network, Event.AVAILABLE)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    update(network, if (eligible(caps)) Event.VPN_INTERNET else Event.NO_VPN)
                override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) =
                    update(network, if (routed(link)) Event.IPV4_DEFAULT else Event.NO_ROUTE)
                override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
                    update(network, if (blocked) Event.BLOCKED else Event.UNBLOCKED)
                override fun onLost(network: Network) {
                    if (network == selected) report(Event.LOST)
                }
            }
            cm.registerDefaultNetworkCallback(callback)
            observer = callback
        }

        override fun bind(socket: Socket) = selected.bindSocket(socket)
        override fun bind(socket: DatagramSocket) = selected.bindSocket(socket)
        override fun close() {
            observer?.let { cm.unregisterNetworkCallback(it) }
            observer = null
        }
    }

    private class Counts {
        var attempts = 0
        var echoes = 0
        var reusedEchoes = 0
        var failures = 0
        var bindFailures = 0
        var lost = 0

        override fun toString() = "try=$attempts echo=$echoes reused=$reusedEchoes " +
            "fail=$failures bindFail=$bindFailures lost=$lost"
    }

    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "WGNI VPN probe").apply { isDaemon = true }
    }
    private val missing = mutableSetOf(Event.AVAILABLE, Event.VPN_INTERNET, Event.IPV4_DEFAULT, Event.UNBLOCKED)
    private val runId = UUID.randomUUID()
    private val tcp = Counts()
    private val udp = Counts()
    private val lanes = listOf(Lane(true, true), Lane(false, true), Lane(true, false), Lane(false, false))
    private var state = "Idle"
    private var deadline = 0L
    @Volatile private var stopped = false
    @Volatile private var totals = counts()

    @Synchronized fun start() {
        if (state != "Idle" || stopped) return
        if (target.address !is Inet4Address || target.port == 0 ||
            target.address.isAnyLocalAddress || target.address.isMulticastAddress) return stop("Invalid target")
        state = "Waiting for VPN"
        deadline = now() + 120_000
        worker.schedule({ stop("Time limit") }, 120_000, MILLISECONDS)
        try {
            vpn.watch(::observe)
        } catch (_: RuntimeException) {
            stop("VPN check failed")
        }
    }

    @Synchronized private fun observe(event: Event) {
        if (stopped) return
        when (event) {
            Event.AVAILABLE, Event.VPN_INTERNET, Event.IPV4_DEFAULT, Event.UNBLOCKED -> {
                if (missing.remove(event) && missing.isEmpty()) {
                    state = "Running"
                    worker.scheduleWithFixedDelay(::tick, 0, 25, MILLISECONDS)
                }
            }
            else -> stop(event.name)
        }
    }

    // A single worker owns the four nonblocking channels. No output is queued
    // when a peer is slow. Each lane can have only one outstanding request.
    private fun tick() {
        if (stopped) return
        if (now() >= deadline) return stop("Time limit")
        var changed = false
        for (lane in lanes) {
            if (stopped) return
            if (lane.step(now())) changed = true
        }
        if (changed) totals = counts()
    }

    private inner class Lane(private val stream: Boolean, private val persistent: Boolean) {
        private val stats = if (stream) tcp else udp
        private val tag = (if (stream) "T" else "U") + (if (persistent) "P" else "N")
        private var channel: ByteChannel? = null
        private var pending: ByteBuffer? = null
        private val reply = ByteBuffer.allocate(80)
        private var reused = false
        private var next = Long.MIN_VALUE
        private var timeout = 0L

        fun step(time: Long): Boolean {
            val starting = pending == null
            if (starting && time < next) return false
            try {
                if (starting) {
                    next = time + 2_000
                    timeout = time + 1_500
                    stats.attempts++
                    val line = "WGNI-P0 V $runId-$tag${stats.attempts}\n"
                    pending = ByteBuffer.wrap(line.toByteArray(Charsets.US_ASCII))
                    reply.clear()
                    reused = channel != null
                    if (!reused && !open()) return true
                }
                if (time >= timeout) return discard()
                val socket = requireNotNull(channel)
                val request = requireNotNull(pending)
                // Serialize the final permission check and each nonblocking
                // connect/write with revocation, even after a slow bind.
                synchronized(this@VpnBindProbe) {
                    if (stopped || now() >= minOf(deadline, timeout)) return discard()
                    if (socket is SocketChannel && socket.isConnectionPending && !socket.finishConnect())
                        return starting
                    if (request.hasRemaining()) {
                        val n = socket.write(request)
                        if (!stream && n > 0 && request.hasRemaining()) return discard()
                        if (request.hasRemaining()) return starting
                    }
                }
                val n = socket.read(reply)
                if (n < 0) return discard()
                if (n == 0 || (stream && reply.position() < request.limit())) return starting
                if (reply.position() != request.limit() ||
                    !request.array().indices.all { reply[it] == request[it] }) {
                    stats.failures++
                    reset()
                    return true
                }
                stats.echoes++
                if (reused) stats.reusedEchoes++
                pending = null
                if (!persistent) reset()
                return true
            } catch (_: Exception) {
                return discard()
            }
        }

        private fun open(): Boolean {
            val socket = if (stream) SocketChannel.open() else DatagramChannel.open()
            channel = socket as ByteChannel
            socket.configureBlocking(false)
            try {
                if (socket is SocketChannel) vpn.bind(socket.socket())
                else vpn.bind((socket as DatagramChannel).socket())
            } catch (_: Exception) {
                stats.bindFailures++
                reset()
                return false
            }
            synchronized(this@VpnBindProbe) {
                if (stopped || now() >= minOf(deadline, timeout)) {
                    discard()
                    return false
                }
                if (socket is SocketChannel) socket.connect(target)
                else (socket as DatagramChannel).connect(target)
            }
            return true
        }

        // A fully written request without a reply counts as lost. A failure
        // before transmission, malformed echo and bind error are separate.
        fun discard(): Boolean {
            pending?.let { if (it.hasRemaining()) stats.failures++ else stats.lost++ }
            reset()
            return true
        }

        private fun reset() {
            pending = null
            runCatching { channel?.close() }
            channel = null
        }
    }

    private fun counts() = "TCP $tcp\nUDP $udp"
    @Synchronized fun summary() = "$state\n$totals"

    @Synchronized private fun stop(reason: String) {
        if (stopped) return
        stopped = true
        state = reason
        worker.execute {
            lanes.forEach { it.discard() }
            totals = counts()
            runCatching { vpn.close() }
            worker.shutdownNow()
        }
    }

    override fun close() = stop("Stopped")
}
