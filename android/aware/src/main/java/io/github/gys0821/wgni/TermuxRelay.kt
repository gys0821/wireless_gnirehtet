package io.github.gys0821.wgni

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.net.InetSocketAddress
import java.net.Socket

// Optional A-side bridge. Keep all command fields fixed, including on retries.
// Neither a PIN nor data supplied by a peer, UI or incoming intent belongs here.
internal object TermuxRelay {
    const val AUTO = "startTermuxRelay"
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    private val service = ComponentName("com.termux", "com.termux.app.RunCommandService")
    private const val DIRECTORY = "/data/data/com.termux/files/home/wgni-0.7.0"

    fun available(context: Context): Boolean {
        if (!BuildConfig.APP_ROUTES) return false
        return try {
            val info = context.packageManager.getServiceInfo(service, 0)
            info.exported && info.enabled && info.permission == PERMISSION
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    // Probe by binding, not by connecting. A connection can consume a PIN
    // attempt or a client ID on a relay started by someone else.
    fun portsFree(): Boolean = try {
        for (port in listOf(31416, ShareTimer.PORT)) {
            Socket().use {
                it.reuseAddress = true
                it.bind(InetSocketAddress("127.0.0.1", port))
            }
        }
        true
    } catch (_: Exception) {
        false
    }

    // Called on the main thread once per explicit start. Dispatch does not
    // signal readiness. Only the authenticated relay may acknowledge that.
    fun launch(context: Context, managedVpn: Boolean = false): Int? =
        dispatch(context, "/data/data/com.termux/files/usr/bin/bash",
            arrayOf("$DIRECTORY/relay.sh", if (managedVpn) "--auto-openvpn" else "--auto"))

    fun startBridge(context: Context): Int? =
        dispatch(context, "/data/data/com.termux/files/usr/bin/python3",
            arrayOf("-I", "$DIRECTORY/nord_bridge.py", "run"))

    private fun dispatch(context: Context, executable: String, arguments: Array<String>): Int? {
        if (!RelaySettings(context).autoStart) return R.string.termux_permission
        if (!available(context)) return R.string.termux_unavailable
        if (context.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED)
            return R.string.termux_permission
        val command = Intent("com.termux.RUN_COMMAND").setComponent(service)
            .putExtra("com.termux.RUN_COMMAND_PATH", executable)
            .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arguments)
            .putExtra("com.termux.RUN_COMMAND_WORKDIR", DIRECTORY)
            .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
        return try {
            if (context.startForegroundService(command) == service) null else R.string.termux_launch_failed
        } catch (_: SecurityException) {
            R.string.termux_permission
        } catch (_: RuntimeException) {
            R.string.termux_launch_failed
        }
    }
}
