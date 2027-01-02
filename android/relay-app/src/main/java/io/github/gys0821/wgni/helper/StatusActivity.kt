package io.github.gys0821.wgni.helper

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Chronometer
import android.widget.TextView
import android.widget.Toast
import io.github.gys0821.wgni.RelayContract
import java.io.Closeable
import kotlin.concurrent.thread

// The launcher observes the existing service. Opening it never requests a route.
class StatusActivity : Activity() {
    private val journal by lazy { (application as RelayApplication).journal }
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private val history by lazy { RelayEntries(this) }
    private lateinit var panel: StatusLayout
    private val timer by lazy { panel.overview.findViewById<Chronometer>(R.id.elapsed) }
    private var monitor: ConnectivityManager.NetworkCallback? = null
    private var subscription: Closeable? = null
    private var dialog: AlertDialog? = null
    private fun text(id: Int) = panel.overview.findViewById<TextView>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
        }
        setContentView(R.layout.status)
        panel = findViewById(R.id.status_layout)
        panel.list.adapter = history
        if (state != null) panel.restoreScroll(state)
        text(R.id.version).text = getString(R.string.version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        panel.overview.findViewById<View>(R.id.help).setOnClickListener {
            dialog = AlertDialog.Builder(this).setTitle(R.string.help)
                .setMessage(R.string.setup)
                .setPositiveButton(android.R.string.ok, null).show()
        }
        text(R.id.open).setOnClickListener { openClient() }
        panel.header.findViewById<View>(R.id.export_log).setOnClickListener { saveLog() }
        panel.header.findViewById<View>(R.id.clear_log).setOnClickListener {
            dialog = AlertDialog.Builder(this).setTitle(R.string.clear_title).setMessage(R.string.clear_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.clear) { _, _ -> journal.clear() }.show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        panel.saveScroll(outState)
    }

    // Match the paired package, signing identity and permission used for this
    // variant. A matching installation and a live session are separate states.
    private fun refreshClient(): Intent? {
        val client = text(R.id.client)
        val status = text(R.id.status)
        val open = text(R.id.open)
        client.setText(R.string.client_name)
        open.isEnabled = false
        fun showStatus(message: String, warning: Boolean) {
            val color = if (warning) R.color.status_warn else R.color.status_ok
            status.text = message
            status.setTextColor(getColor(color))
            val icon = if (warning) R.drawable.ic_warn else R.drawable.ic_check
            status.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            status.compoundDrawableTintList = getColorStateList(color)
        }
        fun unavailable(message: Int): Intent? {
            showStatus(getString(message), true)
            return null
        }
        try {
            val info = packageManager.getPackageInfo(CLIENT, PackageManager.GET_PERMISSIONS)
            if (packageManager.clientUid() == null) return unavailable(R.string.untrusted)
            if (info.applicationInfo?.enabled != true) return unavailable(R.string.disabled)
            val version = getString(R.string.version, info.versionName.orEmpty(), info.longVersionCode)
            client.text = getString(R.string.client_version, version)
            if (info.requestedPermissions?.contains("${BuildConfig.APPLICATION_ID}.BIND_RELAY") != true) {
                return unavailable(R.string.unsupported)
            }
            val intent = packageManager.getLaunchIntentForPackage(CLIENT)
                ?.takeIf { it.component?.packageName == CLIENT } ?: return unavailable(R.string.open_failed)
            val recommended = RelayContract.RECOMMENDED_CLIENT_BUILD
            val older = info.longVersionCode < recommended
            showStatus(if (older) getString(R.string.update, recommended) else getString(R.string.paired), older)
            open.isEnabled = true
            return intent
        } catch (_: PackageManager.NameNotFoundException) {
            return unavailable(R.string.missing)
        } catch (_: SecurityException) {
            return unavailable(R.string.untrusted)
        }
    }

    private fun openClient() {
        val intent = refreshClient() ?: return
        try {
            startActivity(intent)
            return
        } catch (_: ActivityNotFoundException) {
            // The package may have been replaced after the check.
        } catch (_: SecurityException) {
            // Launch is no longer permitted.
        }
        refreshClient()
        Toast.makeText(this, R.string.open_failed, Toast.LENGTH_LONG).show()
    }

    override fun onStart() {
        super.onStart()
        refreshClient()
        subscription = journal.observe(::render)
        val vpn = text(R.id.vpn)
        fun showVpn(message: Int) {
            vpn.setText(message)
            vpn.compoundDrawableTintList = getColorStateList(when (message) {
                R.string.visible -> R.color.hero_active
                R.string.blocked, R.string.check_failed -> R.color.hero_warn
                else -> R.color.hero_secondary
            })
        }
        showVpn(R.string.unavailable)
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null
            private var visible = false
            private var blocked: Boolean? = null

            private fun update() {
                if (this !== monitor) return
                showVpn(when {
                    !visible -> R.string.unavailable
                    blocked == true -> R.string.blocked
                    blocked == false -> R.string.visible
                    else -> R.string.unavailable
                })
            }

            override fun onAvailable(network: Network) {
                current = network
                visible = false
                blocked = null
                update()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (network != current) return
                visible = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                update()
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (network != current) return
                this.blocked = blocked
                update()
            }

            override fun onLost(network: Network) {
                if (network != current) return
                current = null
                visible = false
                update()
            }
        }
        monitor = callback
        try {
            cm.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        } catch (_: RuntimeException) {
            monitor = null
            showVpn(R.string.check_failed)
        }
    }

    private fun render(state: RelaySnapshot) {
        val active = state.active > 0
        val preparing = state.preparing > 0
        text(R.id.connection).apply {
            text = when {
                state.active + state.preparing > 1 -> getString(R.string.sessions, state.active, state.preparing)
                active -> getString(R.string.active)
                preparing -> getString(R.string.starting)
                else -> getString(R.string.idle)
            }
            compoundDrawableTintList = getColorStateList(when {
                active -> R.color.hero_active
                preparing -> R.color.hero_warn
                else -> R.color.hero_secondary
            })
        }
        if (state.since != null) {
            timer.format = getString(R.string.elapsed)
            timer.base = state.since
            timer.visibility = View.VISIBLE
            timer.start()
        } else {
            timer.stop()
            timer.visibility = View.GONE
        }
        val empty = state.entries.isEmpty()
        panel.header.findViewById<View>(R.id.log_empty).visibility = if (empty) View.VISIBLE else View.GONE
        panel.header.findViewById<View>(R.id.clear_log).visibility = if (empty) View.GONE else View.VISIBLE
        panel.header.findViewById<View>(R.id.export_log).visibility = if (empty) View.GONE else View.VISIBLE
        history.replace(state.entries)
    }

    private fun saveLog() {
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/plain"
                putExtra(Intent.EXTRA_TITLE, "WGNI-Relay-${System.currentTimeMillis()}.txt")
            }, SAVE)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.save_failed, Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SAVE || result != RESULT_OK) return
        val uri = data?.data ?: return
        val app = applicationContext
        val content = history.export()
        thread(name = "WGNI Relay log export") {
            val saved = runCatching {
                val output = requireNotNull(app.contentResolver.openOutputStream(uri, "wt"))
                output.bufferedWriter().use { it.write(content) }
            }.isSuccess
            runOnUiThread {
                Toast.makeText(app, if (saved) R.string.saved else R.string.save_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onStop() {
        subscription?.close()
        subscription = null
        timer.stop()
        dialog?.dismiss()
        dialog = null
        monitor?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        monitor = null
        super.onStop()
    }

    private companion object { const val SAVE = 1 }
}
