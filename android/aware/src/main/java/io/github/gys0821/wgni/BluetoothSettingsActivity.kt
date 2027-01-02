package io.github.gys0821.wgni

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.RadioGroup
import android.widget.TextView

class BluetoothSettingsActivity : WgniActivity() {
    private val choices by lazy { getSharedPreferences("choices", MODE_PRIVATE) }
    private val classic by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH) }
    private lateinit var codes: FixedCodes
    private val devices by lazy { ClassicDeviceDialogs(this, { codes }, ::render) }
    private val roles by lazy { findViewById<RadioGroup>(R.id.bt_roles) }
    private val provider get() = roles.checkedRadioButtonId == R.id.bt_provider_tab

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showScreen(R.layout.settings_bluetooth)
        codes = FixedCodes(this)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        val host = Link.provider ?: choices.getBoolean("host", true)
        val tab = state?.getBoolean(PROVIDER_TAB, host) ?: host
        roles.check(if (tab) R.id.bt_provider_tab else R.id.bt_receiver_tab)
        roles.setOnCheckedChangeListener { _, _ -> render() }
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
        findViewById<View>(R.id.bt_classic_locked).visibility = if (idle) View.GONE else View.VISIBLE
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
