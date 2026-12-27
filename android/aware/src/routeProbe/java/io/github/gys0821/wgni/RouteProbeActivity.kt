package io.github.gys0821.wgni

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import java.net.InetAddress
import java.net.InetSocketAddress

// P0 configuration and results exist only for this process. Neither endpoint
// nor UID is sent through intents, saved in preferences or appended to history.
internal class RouteProbeApplication : Application(), BuildVariant {
    private val X = "io.github.gys0821.wgni.probe.x"
    private val Y = "io.github.gys0821.wgni.probe.y"

    var provider: VpnBindProbe? = null
    var target: InetSocketAddress? = null
        private set
    @Volatile var receiver: ConnectionOwnerProbe? = null
        private set

    override fun install(activity: MainActivity) {
        val toolbar = activity.findViewById<View>(R.id.home_toolbar)
        val parent = toolbar.parent as ViewGroup
        val button = activity.layoutInflater.inflate(R.layout.route_probe_entry, parent, false)
        parent.addView(button, parent.indexOfChild(toolbar) + 1)
        button.setOnClickListener { open(activity) }
    }

    private fun open(activity: MainActivity) {
        activity.startActivity(Intent(activity, RouteProbeActivity::class.java))
    }

    override fun prepareReceiver(activity: MainActivity): Boolean {
        if (target != null && clients() != null) return true
        open(activity)
        return false
    }

    private fun clients(): Pair<Int, Int>? {
        val pm = packageManager
        return try {
            if (pm.checkSignatures(packageName, X) != PackageManager.SIGNATURE_MATCH ||
                pm.checkSignatures(packageName, Y) != PackageManager.SIGNATURE_MATCH) return null
            val x = pm.getPackageUid(X, 0)
            val y = pm.getPackageUid(Y, 0)
            if (x == y || x <= 0 || y <= 0) null else x to y
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    fun arm(endpoint: InetSocketAddress): Boolean {
        if (Link.provider != null || clients() == null) return false
        target = endpoint
        receiver = null
        return true
    }

    // Always provide a gate in this build. Recheck package identity at attach,
    // including after reconnection. A missing target must never open all traffic.
    override fun receiverGate(): () -> PacketGate {
        val destination = target
        return {
            val (x, y) = checkNotNull(clients())
            val cm = checkNotNull(getSystemService(ConnectivityManager::class.java))
            ConnectionOwnerProbe(checkNotNull(destination), x, y, cm::getConnectionOwnerUid)
                .also { receiver = it }
        }
    }
}

internal fun probeEndpoint(ip: String, port: String): InetSocketAddress? {
    val number = port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    if (!DnsSettings.validAddress(ip)) return null
    val address = InetAddress.getByAddress(ip.trim().split('.').map { it.toInt().toByte() }.toByteArray())
    return InetSocketAddress(address, number)
}

class RouteProbeActivity : WgniActivity() {
    private val probe get() = application as RouteProbeApplication
    private lateinit var ip: EditText
    private lateinit var port: EditText
    private lateinit var message: TextView
    private val refresh = object : Runnable {
        override fun run() {
            val idle = Link.provider == null
            findViewById<View>(R.id.p0_start).isEnabled = Link.provider != false
            findViewById<View>(R.id.p0_arm).isEnabled = idle
            ip.isEnabled = Link.provider != false
            port.isEnabled = ip.isEnabled
            findViewById<TextView>(R.id.p0_vpn).text =
                probe.provider?.summary() ?: getString(R.string.p0_idle)
            findViewById<TextView>(R.id.p0_uid).text =
                probe.receiver?.summary() ?: getString(R.string.p0_idle)
            message.postDelayed(this, 500)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showScreen(R.layout.route_probe)
        ip = findViewById(R.id.p0_ip)
        port = findViewById(R.id.p0_port)
        message = findViewById(R.id.p0_message)
        val endpoint = probe.target
        ip.setText(endpoint?.address?.hostAddress.orEmpty())
        port.setText(String.format(java.util.Locale.ROOT, "%d", endpoint?.port ?: 31417))
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.p0_arm).setOnClickListener {
            val address = readTarget() ?: return@setOnClickListener
            message.setText(if (probe.arm(address)) R.string.p0_armed else R.string.p0_missing)
        }
        findViewById<View>(R.id.p0_start).setOnClickListener {
            if (Link.provider == false) return@setOnClickListener
            val address = readTarget() ?: return@setOnClickListener
            probe.provider?.close()
            probe.provider = VpnBindProbe(applicationContext, address).also { it.start() }
            message.text = ""
        }
        findViewById<View>(R.id.p0_stop).setOnClickListener { probe.provider?.close() }
    }

    private fun readTarget(): InetSocketAddress? {
        val endpoint = probeEndpoint(ip.text.toString(), port.text.toString())
        if (endpoint == null) message.setText(R.string.p0_invalid)
        return endpoint
    }

    override fun onResume() {
        super.onResume()
        refresh.run()
    }

    override fun onPause() {
        message.removeCallbacks(refresh)
        super.onPause()
    }
}
