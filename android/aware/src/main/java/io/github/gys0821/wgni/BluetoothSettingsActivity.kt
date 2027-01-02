package io.github.gys0821.wgni

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.RadioGroup
import android.widget.TextView

class BluetoothSettingsActivity : WgniActivity() {
    private val choices by lazy { getSharedPreferences("choices", MODE_PRIVATE) }
    private val aware by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) }
    private val classic by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH) }
    private lateinit var codes: FixedCodes
    private val devices by lazy { ClassicDeviceDialogs(this, { codes }, ::render) }
    private val roles by lazy { findViewById<RadioGroup>(R.id.bt_roles) }
    private val provider get() = roles.checkedRadioButtonId == R.id.bt_provider_tab
    private val receiverModes = mapOf(
        R.id.bt_receiver_off to AppNetworkMode.OFF,
        R.id.bt_receiver_aware to AppNetworkMode.AWARE
    )
    private fun view(id: Int) = findViewById<View>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showScreen(R.layout.settings_bluetooth)
        codes = FixedCodes(this)
        view(R.id.back).setOnClickListener { finish() }
        val host = Link.provider ?: choices.getBoolean("host", true)
        val tab = state?.getBoolean(PROVIDER_TAB, host) ?: host
        roles.check(if (tab) R.id.bt_provider_tab else R.id.bt_receiver_tab)
        roles.setOnCheckedChangeListener { _, _ -> render() }
        if (aware) {
            view(R.id.bt_app_network).setOnClickListener {
                // Migrate B's legacy default before changing the preference for A.
                if (Link.canEditAppRoutes && provider) choices.edit()
                    .putString("bt_receiver_network", appNetworkMode().name)
                    .putBoolean("bt_app_network", (it as CheckBox).isChecked).apply()
                render()
            }
        } else findViewById<TextView>(R.id.bt_receiver_aware).setText(R.string.bt_aware_unsupported)
        for ((id, mode) in receiverModes) {
            view(id).setOnClickListener {
                if (Link.canEditAppRoutes && !provider && it.isEnabled) {
                    choices.edit().putString("bt_receiver_network", mode.name).apply()
                }
                render()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(PROVIDER_TAB, provider)
        super.onSaveInstanceState(outState)
    }

    private fun render() {
        val idle = Link.canEditAppRoutes
        val host = provider
        val saved = codes.exists(host)
        devices.render(idle && classic && saved, host)
        findViewById<TextView>(R.id.bt_classic_note).apply {
            visibility = if (idle && (!classic || !saved)) View.VISIBLE else View.GONE
            setText(if (classic) R.string.settings_classic_code else R.string.bt_unsupported)
        }
        view(R.id.bt_app_locked).visibility = if (idle) View.GONE else View.VISIBLE
        view(R.id.bt_app_settings).visibility = if (host && aware) View.VISIBLE else View.GONE
        view(R.id.bt_unsupported).visibility = if (host && !aware) View.VISIBLE else View.GONE
        view(R.id.bt_receiver_settings).visibility = if (host) View.GONE else View.VISIBLE
        findViewById<CheckBox>(R.id.bt_app_network).apply {
            isChecked = companionEnabled()
            isEnabled = idle && aware
        }
        val selected = appNetworkMode()
        val group = findViewById<RadioGroup>(R.id.bt_receiver_network)
        for ((id, mode) in receiverModes) {
            view(id).isEnabled = idle && (mode != AppNetworkMode.AWARE || aware)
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
        devices.dismiss()
        super.onPause()
    }

    private companion object { const val PROVIDER_TAB = "bt_provider_tab" }
}
