package io.github.gys0821.wgni

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioGroup
import android.widget.TextView

class SettingsActivity : WgniActivity() {
    private val choices by lazy { getSharedPreferences("choices", MODE_PRIVATE) }
    private val dns by lazy { DnsDialog(this, choices) }
    private val routes by lazy { AppRouteStore(this) }
    private var disableDialog: AlertDialog? = null
    private val aware by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) }
    private val receiverModes = mapOf(
        R.id.bt_receiver_off to AppNetworkMode.OFF,
        R.id.bt_receiver_aware to AppNetworkMode.AWARE
    )

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showScreen(R.layout.settings)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<TextView>(R.id.version).text = getString(R.string.about_version, BuildConfig.VERSION_NAME)
        val languages = findViewById<RadioGroup>(R.id.languages)
        val current = AppLanguage.selected(this)
        languages.check(AppLanguage.choices.entries.first { it.value == current }.key)
        languages.setOnCheckedChangeListener { _, id -> AppLanguage.select(this, id) }
        findViewById<Button>(R.id.dns_edit).setOnClickListener { dns.edit() }
        if (BuildConfig.APP_ROUTES) {
            findViewById<View>(R.id.app_route_settings).visibility = View.VISIBLE
            findViewById<CheckBox>(R.id.app_routes_allow).setOnClickListener {
                routes.setProviderAllowed((it as CheckBox).isChecked)
                render()
            }
            findViewById<Button>(R.id.app_routes_edit).setOnClickListener {
                if (Link.canEditAppRoutes) startActivity(Intent(this, AppRouteActivity::class.java))
            }
            findViewById<Button>(R.id.app_routes_disable).setOnClickListener {
                if (!Link.canEditAppRoutes) return@setOnClickListener
                disableDialog = AlertDialog.Builder(this).setTitle(R.string.app_routes_disable)
                    .setMessage(R.string.app_routes_disable_note)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.app_routes_disable) { _, _ ->
                        val previous = routes.readForDisplay() ?: AppRouteSelection()
                        routes.save(previous.copy(enabled = false))
                        render()
                    }.show()
            }
        }
        if (aware) {
            findViewById<View>(R.id.bt_app_settings).visibility = View.VISIBLE
            val provider = findViewById<CheckBox>(R.id.bt_app_network)
            provider.setOnClickListener {
                // Preserve B's legacy default before overwriting the shared preference for A.
                if (Link.provider == null) choices.edit()
                    .putString("bt_receiver_network", appNetworkMode().name)
                    .putBoolean("bt_app_network", provider.isChecked).apply()
                else provider.isChecked = companionEnabled()
            }
        } else findViewById<TextView>(R.id.bt_receiver_aware).setText(R.string.bt_aware_unsupported)
        for ((id, mode) in receiverModes) {
            findViewById<View>(id).setOnClickListener {
                if (Link.provider == null && it.isEnabled) {
                    choices.edit().putString("bt_receiver_network", mode.name).apply()
                }
                render()
            }
        }
    }

    private fun render() {
        val idle = Link.provider == null
        if (!idle) dns.dismiss()
        findViewById<TextView>(R.id.dns_summary).text = dns.summary() ?: getString(R.string.dns_needs_edit)
        findViewById<TextView>(R.id.dns_note).setText(if (idle) R.string.dns_idle else R.string.dns_locked)
        findViewById<Button>(R.id.dns_edit).isEnabled = idle
        if (BuildConfig.APP_ROUTES) {
            val editable = Link.canEditAppRoutes
            if (!editable) disableDialog?.dismiss()
            val selection = routes.readForDisplay()
            findViewById<TextView>(R.id.app_routes_summary).text = appRouteSummary(selection)
            findViewById<View>(R.id.app_routes_locked).visibility = if (editable) View.GONE else View.VISIBLE
            findViewById<CheckBox>(R.id.app_routes_allow).apply {
                isChecked = routes.providerAllowed()
                isEnabled = editable
            }
            findViewById<Button>(R.id.app_routes_edit).isEnabled = editable
            findViewById<Button>(R.id.app_routes_disable).apply {
                visibility = if (selection?.enabled == false) View.GONE else View.VISIBLE
                isEnabled = editable
            }
        }
        findViewById<CheckBox>(R.id.bt_app_network).apply {
            isChecked = companionEnabled()
            isEnabled = idle && aware
        }
        findViewById<View>(R.id.bt_app_locked).visibility = if (idle) View.GONE else View.VISIBLE
        val selected = appNetworkMode()
        val group = findViewById<RadioGroup>(R.id.bt_receiver_network)
        for ((id, mode) in receiverModes) {
            group.findViewById<View>(id).isEnabled = idle && (mode != AppNetworkMode.AWARE || aware)
            if (mode == selected) group.check(id)
        }
    }

    override fun onResume() {
        super.onResume()
        Link.listener = ::render
        render()
    }

    override fun onPause() {
        if (Link.listener == ::render) Link.listener = null
        disableDialog?.dismiss()
        disableDialog = null
        dns.dismiss()
        super.onPause()
    }
}
