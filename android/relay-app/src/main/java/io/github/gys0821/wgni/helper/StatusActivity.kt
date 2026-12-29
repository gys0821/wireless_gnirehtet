package io.github.gys0821.wgni.helper

import android.app.Activity
import android.content.ActivityNotFoundException
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.widget.TextView

// Informational only. Only WGNI Aware can start an approved session.
class StatusActivity : Activity() {
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private val status by lazy { findViewById<TextView>(R.id.status) }
    private var monitor: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
        }
        setContentView(R.layout.status)
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val margin = ((view.width - edges.left - edges.right - 560 * resources.displayMetrics.density) / 2)
                .toInt().coerceAtLeast(0)
            view.setPadding(edges.left + margin, edges.top, edges.right + margin, edges.bottom)
            insets
        }
        findViewById<View>(R.id.open).setOnClickListener {
            val launch = packageManager.getLaunchIntentForPackage(CLIENT)
            if (launch == null || packageManager.clientUid() == null) {
                status.setText(R.string.missing)
            } else try {
                startActivity(launch)
            } catch (_: ActivityNotFoundException) {
                status.setText(R.string.missing)
            } catch (_: SecurityException) {
                status.setText(R.string.missing)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val installed = packageManager.clientUid() != null
        findViewById<View>(R.id.open).isEnabled = installed
        status.setText(if (installed) R.string.unavailable else R.string.missing)
        if (!installed) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var vpn: Network? = null
            private var allowed = false

            private fun render() {
                if (this === monitor) {
                    status.setText(if (vpn != null && allowed) R.string.visible else R.string.unavailable)
                }
            }

            override fun onAvailable(network: Network) {
                vpn = null
                allowed = false
                render()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                vpn = network.takeIf { caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
                render()
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                allowed = !blocked
                render()
            }

            override fun onLost(network: Network) {
                if (vpn == network) {
                    vpn = null
                    render()
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
            monitor = callback
        } catch (_: RuntimeException) {
            status.setText(R.string.unavailable)
        }
    }

    override fun onStop() {
        monitor?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        monitor = null
        super.onStop()
    }
}
