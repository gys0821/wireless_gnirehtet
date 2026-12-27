package io.github.gys0821.wgni.routeclient

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.random.Random

// An explicit short foreground service lets the two independent UIDs overlap on B.
class ProbeService : Service() {
    companion object {
        var running = false
            private set
        var report = ""
            private set
        private const val TIMEOUT = 1500
    }

    private val main = Handler(Looper.getMainLooper())
    private val tun = InetAddresses.parseNumericAddress("10.0.0.2")
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private val client by lazy { if (packageName.endsWith(".x")) "X" else "Y" }
    private val basePort by lazy { if (client == "X") 32000 else 33000 }
    private var nextPort = Random.nextInt(1000)
    private var worker: Thread? = null
    @Volatile private var stopped = false
    @Volatile private var current: Closeable? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (worker != null || intent == null) return START_NOT_STICKY
        val label = getString(R.string.app_name)
        requireNotNull(getSystemService(NotificationManager::class.java)).createNotificationChannel(
            NotificationChannel("probe", label, NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "probe").setContentTitle(label)
            .setContentText(getString(R.string.running)).setSmallIcon(android.R.drawable.stat_notify_sync).build())
        running = true
        report = getString(R.string.checking)
        main.postDelayed({ finish(getString(R.string.expired)) }, 75_000)
        worker = thread(name = "WGNI P0 $client") {
            val outcome = try {
                execute(intent)
                getString(R.string.done)
            } catch (_: NoTunnel) {
                getString(R.string.no_vpn)
            } catch (_: Exception) {
                getString(R.string.error)
            }
            main.post { finish(outcome) }
        }
        return START_NOT_STICKY
    }

    private fun finish(message: String) {
        if (stopped) return
        stopped = true
        worker?.interrupt()
        runCatching { current?.close() }
        main.removeCallbacksAndMessages(null)
        report += "\n$message"
        running = false
        stopSelf()
    }

    override fun onDestroy() {
        finish(getString(R.string.stopped))
        super.onDestroy()
    }

    private class NoTunnel : Exception()

    // Pin the same Android VPN network and the expected TUN address. Never retry unbound.
    private fun checkTunnel(network: Network) {
        val links = cm.getLinkProperties(network)
        if (stopped || cm.activeNetwork != network ||
            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true ||
            links == null || links.linkAddresses.none { it.address == tun && it.prefixLength == 32 } ||
            links.routes.none { it.isDefaultRoute && it.destination.address is Inet4Address }) throw NoTunnel()
    }

    private class BindFailure : IOException()

    private inline fun bind(block: () -> Unit) {
        try {
            block()
        } catch (_: IOException) {
            throw BindFailure()
        } catch (_: SecurityException) {
            throw BindFailure()
        }
    }

    private inner class Stats(val mode: Char) {
        var attempts = 0
        var matched = 0
        var bindErrors = 0
        var ioErrors = 0
        var mismatch = 0
        override fun toString(): String {
            val name = when (mode) {
                't' -> R.string.tcp
                'c' -> R.string.udp_connected
                else -> R.string.udp_unconnected
            }
            return getString(R.string.stats, getString(name), attempts, matched,
                bindErrors + ioErrors + mismatch, bindErrors, ioErrors, mismatch)
        }
    }

    private fun execute(options: Intent) {
        val network = cm.activeNetwork ?: throw NoTunnel()
        val target = InetSocketAddress(InetAddress.getByAddress(options.getByteArrayExtra("ip")),
            options.getIntExtra("port", 0))
        val localUdp = if (options.getBooleanExtra("reuse", false)) 34000 else 0
        val modes = requireNotNull(options.getStringExtra("modes")).map(::Stats)
        val rounds = options.getIntExtra("rounds", 1).coerceIn(1, 100)
        for (round in 1..rounds) for (stats in modes) {
            checkTunnel(network)
            val id = "${stats.mode}${UUID.randomUUID()}"
            val request = "WGNI-P0 $client $id\n".toByteArray(Charsets.US_ASCII)
            stats.attempts++
            try {
                val ok = if (stats.mode == 't') tcp(network, target, request)
                    else udp(network, target, request, localUdp, stats.mode == 'c')
                if (ok) stats.matched++ else stats.mismatch++
            } catch (_: BindFailure) {
                stats.bindErrors++
            } catch (_: IOException) {
                stats.ioErrors++
            } finally {
                current = null
                val text = modes.joinToString("\n")
                main.post { if (!stopped) report = text }
            }
            if (round < rounds || stats != modes.last()) Thread.sleep(250)
        }
    }

    private fun tcp(network: Network, server: InetSocketAddress, data: ByteArray) = Socket().use { socket ->
        current = socket
        bind {
            network.bindSocket(socket)
            socket.bind(InetSocketAddress(tun, basePort + nextPort++ % 1000))
        }
        socket.soTimeout = TIMEOUT
        checkTunnel(network)
        socket.connect(server, TIMEOUT)
        checkTunnel(network)
        socket.getOutputStream().write(data)
        val reply = ByteArray(data.size)
        DataInputStream(socket.getInputStream()).readFully(reply)
        reply.contentEquals(data)
    }

    private fun udp(network: Network, server: InetSocketAddress, data: ByteArray, port: Int, connect: Boolean) =
        DatagramSocket(null).use { socket ->
            current = socket
            bind {
                network.bindSocket(socket)
                socket.bind(InetSocketAddress(tun, port))
            }
            socket.soTimeout = TIMEOUT
            if (connect) socket.connect(server)
            checkTunnel(network)
            socket.send(DatagramPacket(data, data.size, server))
            val reply = DatagramPacket(ByteArray(data.size + 1), data.size + 1)
            socket.receive(reply)
            reply.socketAddress == server && reply.length == data.size && reply.data.copyOf(reply.length).contentEquals(data)
        }
}
