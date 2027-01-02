package io.github.gys0821.wgni

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RadioGroup
import android.widget.TextView

class SettingsActivity : WgniActivity() {
    private val dns by lazy { DnsDialog(this, getSharedPreferences("choices", MODE_PRIVATE)) }
    private val routes by lazy { AppRouteStore(this) }
    private var about: AlertDialog? = null
    private fun view(id: Int) = findViewById<View>(id)
    private fun text(id: Int) = findViewById<TextView>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showScreen(R.layout.settings)
        view(R.id.back).setOnClickListener { finish() }
        if (BuildConfig.APP_ROUTES) view(R.id.app_route_settings).apply {
            visibility = View.VISIBLE
            setOnClickListener { startActivity(Intent(this@SettingsActivity, VpnSettingsActivity::class.java)) }
        }
        view(R.id.dns_edit).setOnClickListener { if (Link.canEditAppRoutes) dns.edit() }
        view(R.id.open_bluetooth).setOnClickListener {
            startActivity(Intent(this, BluetoothSettingsActivity::class.java))
        }
        view(R.id.open_language).setOnClickListener {
            startActivity(Intent(this, LanguageSettingsActivity::class.java))
        }
        val version = getString(R.string.about_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        text(R.id.version).text = version
        view(R.id.open_about).setOnClickListener {
            about = AlertDialog.Builder(this).setTitle(R.string.app_name)
                .setMessage(getString(R.string.intro) + "\n\n" + version)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun render() {
        val idle = Link.canEditAppRoutes
        if (!idle) dns.dismiss()
        val summary = dns.summary()
        text(R.id.dns_summary).apply {
            text = summary ?: getString(R.string.dns_needs_edit)
            setTextColor(getColor(if (summary == null) R.color.status_warn else R.color.secondary))
        }
        view(R.id.dns_note).visibility = if (idle) View.GONE else View.VISIBLE
        view(R.id.dns_edit).isEnabled = idle
        if (BuildConfig.APP_ROUTES) {
            val status = listOf(providerVpnSummary(routes),
                getString(R.string.vpn_receiver_summary, appRouteSummary(routes.readForDisplay()))).joinToString("\n")
            val label = text(R.id.app_routes_summary)
            if (label.text.toString() != status) label.text = status
        }
    }

    override fun onResume() {
        super.onResume()
        text(R.id.current_language).setText(when (AppLanguage.selected(this)) {
            "en" -> R.string.language_english
            "ko" -> R.string.language_korean
            "zh-CN" -> R.string.language_chinese
            else -> R.string.language_system
        })
        Link.listener = ::render
        render()
    }

    override fun onPause() {
        if (Link.listener == ::render) Link.listener = null
        dns.dismiss()
        about?.dismiss()
        about = null
        super.onPause()
    }
}

class LanguageSettingsActivity : WgniActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        showScreen(R.layout.settings_language)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        val languages = findViewById<RadioGroup>(R.id.languages)
        val current = AppLanguage.selected(this)
        languages.check(AppLanguage.choices.entries.first { it.value == current }.key)
        languages.setOnCheckedChangeListener { _, id -> AppLanguage.select(this, id) }
    }
}
