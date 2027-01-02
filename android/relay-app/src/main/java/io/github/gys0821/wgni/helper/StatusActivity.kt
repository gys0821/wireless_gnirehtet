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
import android.view.WindowInsets
import android.widget.Chronometer
import android.widget.ListView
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
    private lateinit var header: View
    private val timer by lazy { header.findViewById<Chronometer>(R.id.elapsed) }
    private var monitor: ConnectivityManager.NetworkCallback? = null
    private var subscription: Closeable? = null
    private var dialog: AlertDialog? = null
    private fun text(id: Int) = header.findViewById<TextView>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
        }
        setContentView(R.layout.status)
        val list = findViewById<ListView>(R.id.root)
        list.setOnApplyWindowInsetsListener { view, insets ->
            val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val margin = ((view.width - edges.left - edges.right - 560 * resources.displayMetrics.density) / 2)
                .toInt().coerceAtLeast(0)
            view.setPadding(edges.left + margin, edges.top, edges.right + margin, edges.bottom)
            insets
        }
        header = layoutInflater.inflate(R.layout.status_header, list, false)
        list.itemsCanFocus = true
        list.addHeaderView(header, null, false)
        list.adapter = history
        text(R.id.version).text = getString(R.string.version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        text(R.id.help).setOnClickListener {
            dialog = AlertDialog.Builder(this).setTitle(R.string.help)
                .setMessage(getString(R.string.role) + "\n\n" + getString(R.string.setup))
                .setPositiveButton(android.R.string.ok, null).show()
        }
        text(R.id.open).setOnClickListener { openClient() }
        text(R.id.export_log).setOnClickListener { saveLog() }
        text(R.id.clear_log).setOnClickListener {
            dialog = AlertDialog.Builder(this).setTitle(R.string.clear_title).setMessage(R.string.clear_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.clear) { _, _ -> journal.clear() }.show()
        }
    }

    // Match the paired package, signing identity and permission used for this
    // variant. A matching installation and a live session are separate states.
    private fun refreshClient(): Intent? {
        val client = text(R.id.client)
        val status = text(R.id.status)
        val open = text(R.id.open)
        client.setText(R.string.client_name)
        open.isEnabled = false
        fun unavailable(message: Int): Intent? {
            status.setText(message)
            status.setTextColor(getColor(R.color.status_warn))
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
            status.text = if (older) getString(R.string.update, recommended) else getString(R.string.paired)
            status.setTextColor(getColor(if (older) R.color.status_warn else R.color.focus))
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
        vpn.setText(R.string.unavailable)
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null
            private var visible = false
            private var blocked: Boolean? = null

            private fun update() {
                if (this !== monitor) return
                vpn.setText(when {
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
            vpn.setText(R.string.check_failed)
        }
    }

    private fun render(state: RelaySnapshot) {
        val active = state.active > 0
        val preparing = state.preparing > 0
        text(R.id.connection).apply {
            setText(when {
                active -> R.string.active
                preparing -> R.string.starting
                else -> R.string.idle
            })
            compoundDrawableTintList = getColorStateList(when {
                active -> R.color.focus
                preparing -> R.color.status_warn
                else -> R.color.secondary
            })
        }
        text(R.id.session_hint).text = when {
            state.active + state.preparing > 1 -> getString(R.string.sessions, state.active, state.preparing)
            active -> getString(R.string.active_hint)
            preparing -> getString(R.string.starting_hint)
            else -> getString(R.string.idle_hint)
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
        text(R.id.log_note).text = if (empty) getString(R.string.log_empty)
            else getString(R.string.log_note, RelayJournal.LIMIT)
        text(R.id.clear_log).visibility = if (empty) View.GONE else View.VISIBLE
        text(R.id.export_log).visibility = if (empty) View.GONE else View.VISIBLE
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
