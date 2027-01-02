package io.github.gys0821.wgni

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.view.View
import android.widget.*

internal class DnsDialog(private val activity: Activity, private val options: SharedPreferences) {
    private var current: AlertDialog? = null

    private fun label(preset: DnsPreset) = activity.getString(when (preset) {
        DnsPreset.DEFAULT -> R.string.dns_default
        DnsPreset.GOOGLE -> R.string.dns_google
        DnsPreset.CLOUDFLARE -> R.string.dns_cloudflare
        DnsPreset.QUAD9 -> R.string.dns_quad9
        DnsPreset.ADGUARD -> R.string.dns_adguard
        DnsPreset.CUSTOM -> R.string.dns_custom
    })

    fun summary(): String? {
        val saved = DnsSettings.load(options)
        val servers = saved.servers() ?: return null
        return activity.getString(R.string.dns_summary, label(saved.preset), servers.joinToString(" · "))
    }

    fun dismiss() {
        current?.dismiss()
        current = null
    }

    fun edit() {
        if (!Link.canEditAppRoutes || current != null) return
        val saved = DnsSettings.load(options)
        val view = activity.layoutInflater.inflate(R.layout.dns_editor, null, false) as ScrollView
        val group = view.findViewById<RadioGroup>(R.id.dns_preset)
        val choices = mapOf(
            R.id.preset_default to DnsPreset.DEFAULT,
            R.id.preset_google to DnsPreset.GOOGLE,
            R.id.preset_cloudflare to DnsPreset.CLOUDFLARE,
            R.id.preset_quad9 to DnsPreset.QUAD9,
            R.id.preset_adguard to DnsPreset.ADGUARD,
            R.id.preset_custom to DnsPreset.CUSTOM
        )
        val preview = view.findViewById<TextView>(R.id.dns_preview)
        val fields = view.findViewById<View>(R.id.dns_custom)
        val primary = view.findViewById<EditText>(R.id.dns_primary)
        val secondary = view.findViewById<EditText>(R.id.dns_secondary)
        primary.setText(saved.primary)
        secondary.setText(saved.secondary)

        fun display(preset: DnsPreset) {
            val custom = preset == DnsPreset.CUSTOM
            fields.visibility = if (custom) View.VISIBLE else View.GONE
            preview.visibility = if (custom) View.GONE else View.VISIBLE
            if (!custom) preview.text = preset.servers.joinToString(" · ")
        }
        group.check(choices.entries.first { it.value == saved.preset }.key)
        display(saved.preset)
        group.setOnCheckedChangeListener { _, id ->
            val preset = choices[id] ?: return@setOnCheckedChangeListener
            display(preset)
            if (preset == DnsPreset.CUSTOM) fields.post { view.fullScroll(View.FOCUS_DOWN) }
        }

        val dialog = AlertDialog.Builder(activity).setTitle(R.string.dns_settings)
            .setView(view)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save, null).create()
        current = dialog
        dialog.setOnDismissListener { if (current === dialog) current = null }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!Link.canEditAppRoutes) return@setOnClickListener
            val preset = choices[group.checkedRadioButtonId] ?: return@setOnClickListener
            val settings = DnsSettings(preset, primary.text.toString().trim(), secondary.text.toString().trim())
            if (settings.servers() == null) {
                val field = if (DnsSettings.validAddress(settings.primary)) secondary else primary
                field.requestFocus()
                field.error = activity.getString(R.string.dns_address_error)
                return@setOnClickListener
            }
            settings.save(options)
            dismiss()
            Link.show(R.string.idle)
        }
    }
}
