package io.github.gys0821.wgni

import android.app.Activity
import android.app.AlertDialog
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.widget.Button
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

internal enum class ProbeResult(val title: Int) {
    OK(R.string.probe_ok),
    TIMEOUT(R.string.probe_timeout),
    DNS(R.string.probe_dns),
    TLS(R.string.probe_tls),
    UNEXPECTED(R.string.probe_unexpected),
    UNAVAILABLE(R.string.probe_unavailable),
    FAILED(R.string.probe_failed)
}

// B can probe only its own WGNI tunnel. A follows its eligible default route.
internal fun NetworkCapabilities.canProbe(host: Boolean): Boolean = if (host) {
    ProviderRoute(this).usable
} else {
    Route.from(this) == Route.VPN && ownerUid == Process.myUid()
}

internal class InternetProbe {
    private val connection = AtomicReference<HttpsURLConnection?>()
    @Volatile private var cancelled = false

    fun run(open: () -> HttpsURLConnection?): ProbeResult {
        try {
            if (cancelled) return ProbeResult.UNAVAILABLE
            val request = open() ?: return ProbeResult.UNAVAILABLE
            connection.set(request)
            request.connectTimeout = 5_000
            request.readTimeout = 5_000
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.requestMethod = "GET"
            if (cancelled) return ProbeResult.UNAVAILABLE
            return if (request.responseCode == 204) ProbeResult.OK else ProbeResult.UNEXPECTED
        } catch (_: SocketTimeoutException) {
            return ProbeResult.TIMEOUT
        } catch (_: UnknownHostException) {
            return ProbeResult.DNS
        } catch (_: SSLException) {
            return ProbeResult.TLS
        } catch (_: IOException) {
            return ProbeResult.FAILED
        } catch (_: RuntimeException) {
            return ProbeResult.FAILED
        } finally {
            connection.getAndSet(null)?.let { runCatching { it.disconnect() } }
        }
    }

    fun cancel() {
        cancelled = true
        val pending = connection.getAndSet(null) ?: return
        // disconnect() can wait on a socket. Never block the UI or the service.
        thread(name = "WGNI cancel check") { runCatching { pending.disconnect() } }
    }
}

internal class InternetCheck(
    private val activity: Activity,
    private val button: Button,
    private val onResult: (ProbeResult, Long) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var confirmation: AlertDialog? = null
    private var running: InternetProbe? = null

    fun start(host: Boolean) {
        val since = Link.activeSince ?: return
        if ((host && Link.vpnReapproval != null) || Link.provider != host || confirmation != null || running != null) return
        val route = activity.getString(if (host) R.string.probe_mobile else R.string.probe_vpn)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.check_internet)
            .setMessage(activity.getString(R.string.probe_confirm, route))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.probe_start) { source, _ ->
                if (source === confirmation && Link.activeSince == since && Link.provider == host &&
                    (!host || Link.vpnReapproval == null)) {
                    runCheck(host, since)
                }
            }.create()
        confirmation = dialog
        dialog.setOnDismissListener { if (confirmation === dialog) confirmation = null }
        dialog.show()
    }

    private fun runCheck(host: Boolean, since: Long) {
        button.isEnabled = false
        button.setText(R.string.probe_running)
        val probe = InternetProbe()
        running = probe
        val cm = activity.getSystemService(ConnectivityManager::class.java)
        val start = SystemClock.elapsedRealtime()
        fun finish(result: ProbeResult, duration: Long) {
            if (running !== probe) return
            cancel()
            if (Link.activeSince == since && Link.provider == host) onResult(result, duration)
        }
        // Bound the entire check, including DNS and attempts at multiple resolved addresses.
        main.postDelayed({ finish(ProbeResult.TIMEOUT, SystemClock.elapsedRealtime() - start) }, 10_000)
        thread(name = "WGNI internet check") {
            val result = probe.run {
                val network = cm?.activeNetwork ?: return@run null
                if (cm.getNetworkCapabilities(network)?.canProbe(host) != true) return@run null
                // Network.openConnection binds both the resolver and the socket to this network.
                network.openConnection(URL("https://connectivitycheck.gstatic.com/generate_204")) as HttpsURLConnection
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            main.post { finish(result, elapsed) }
        }
    }

    fun cancel() {
        confirmation?.dismiss()
        confirmation = null
        running?.cancel() ?: return
        running = null
        main.removeCallbacksAndMessages(null)
        button.setText(R.string.check_internet)
        button.isEnabled = true
    }
}
