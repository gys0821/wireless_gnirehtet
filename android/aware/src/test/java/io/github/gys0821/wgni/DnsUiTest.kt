package io.github.gys0821.wgni

import android.app.AlertDialog
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DnsUiTest {
    private val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
    private val activity = controller.get()
    private val options = activity.getSharedPreferences("choices", Context.MODE_PRIVATE)
    private val main get() = shadowOf(Looper.getMainLooper())
    private val summary get() = activity.findViewById<TextView>(R.id.dns_summary).text.toString()

    @After fun reset() {
        controller.pause().stop().destroy()
        Link.listener = null
        Link.show(R.string.idle)
    }

    private fun tap(id: Int) = activity.findViewById<View>(id).performClick()

    private fun editor(preset: DnsPreset): AlertDialog {
        tap(R.id.dns_edit)
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        dialog.findViewById<RadioGroup>(R.id.dns_preset).getChildAt(preset.ordinal).performClick()
        main.idle()
        return dialog
    }

    private fun AlertDialog.confirm() {
        getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
    }

    @Test fun receiverPreservesDnsAcrossRoleChangesAndLocksItDuringConnection() {
        val edit = activity.findViewById<View>(R.id.dns_edit)
        assertTrue(edit.isShown && edit.isEnabled)
        assertTrue(summary.contains("8.8.8.8"))
        val dialog = editor(DnsPreset.CLOUDFLARE)
        assertEquals(View.GONE, dialog.findViewById<View>(R.id.dns_custom).visibility)
        assertTrue(dialog.findViewById<TextView>(R.id.dns_preview).text.contains("1.1.1.1"))
        dialog.confirm()
        options.edit().putBoolean("host", false).apply()
        controller.pause().resume()
        assertTrue(summary.contains("Cloudflare") && summary.contains("1.1.1.1") && summary.contains("1.0.0.1"))
        Link.show(R.string.connecting, false)
        assertFalse(edit.isEnabled)
        Link.show(R.string.active, false)
        assertFalse(edit.isEnabled)
        assertTrue(activity.findViewById<View>(R.id.dns_note).isShown)
        Link.show(R.string.idle)
        assertTrue(edit.isEnabled)
        assertFalse(activity.findViewById<View>(R.id.dns_note).isShown)
        val pending = editor(DnsPreset.QUAD9)
        Link.reserveAppRoutes()
        assertFalse(pending.isShowing)
        assertFalse(edit.isEnabled)
        assertEquals(DnsPreset.CLOUDFLARE, DnsSettings.load(options).preset)
    }

    @Test fun customRequiresValidAddressesAndCancelKeepsSavedValues() {
        val dialog = editor(DnsPreset.CUSTOM)
        assertEquals(View.VISIBLE, dialog.findViewById<View>(R.id.dns_custom).visibility)
        val first = dialog.findViewById<EditText>(R.id.dns_primary)
        val second = dialog.findViewById<EditText>(R.id.dns_secondary)
        for (invalid in listOf("", "10.0.2.2", "127.0.0.1")) {
            first.setText(invalid)
            dialog.confirm()
            assertTrue(dialog.isShowing)
            assertEquals(activity.getString(R.string.dns_address_error), first.error.toString())
        }
        first.setText("9.9.9.9")
        second.setText("9.9.9.256")
        dialog.confirm()
        assertEquals(activity.getString(R.string.dns_address_error), second.error.toString())
        assertTrue(dialog.isShowing)
        assertEquals(DnsPreset.DEFAULT, DnsSettings.load(options).preset)
        second.text.clear()
        dialog.confirm()
        assertFalse(dialog.isShowing)
        assertEquals(listOf("9.9.9.9"), DnsSettings.load(options).servers())
        val retry = editor(DnsPreset.CUSTOM)
        assertEquals("9.9.9.9", retry.findViewById<EditText>(R.id.dns_primary).text.toString())
        retry.findViewById<EditText>(R.id.dns_secondary).setText("1.1.1.1")
        retry.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        main.idle()
        assertEquals(listOf("9.9.9.9"), DnsSettings.load(options).servers())
        editor(DnsPreset.DEFAULT).confirm()
        assertEquals(listOf("8.8.8.8"), DnsSettings.load(options).servers())
    }

    @Test fun receiverSavesAndReopensCarrierAndPrivateDnsServers() {
        val dialog = editor(DnsPreset.CUSTOM)
        dialog.findViewById<EditText>(R.id.dns_primary).setText("100.80.12.34")
        dialog.findViewById<EditText>(R.id.dns_secondary).setText("192.168.1.1")
        dialog.confirm()
        assertFalse(dialog.isShowing)
        assertEquals(listOf("100.80.12.34", "192.168.1.1"), DnsSettings.load(options).servers())
        assertTrue(summary.contains("100.80.12.34") && summary.contains("192.168.1.1"))
        val reopened = editor(DnsPreset.CUSTOM)
        assertEquals("100.80.12.34", reopened.findViewById<EditText>(R.id.dns_primary).text.toString())
        assertEquals("192.168.1.1", reopened.findViewById<EditText>(R.id.dns_secondary).text.toString())
        reopened.findViewById<EditText>(R.id.dns_secondary).setText(" 100.80.12.034 ")
        reopened.confirm()
        assertFalse(reopened.isShowing)
        assertEquals(listOf("100.80.12.34"), DnsSettings.load(options).servers())
        assertTrue(DnsSettings.load(options).secondary.isEmpty())
    }

    @Test fun invalidSavedChoiceCanBeReplacedWithoutEditingThePairingCode() {
        options.edit().putString("dns_preset", "unknown").apply()
        controller.pause().resume()
        assertEquals(activity.getString(R.string.dns_needs_edit), summary)
        val dialog = editor(DnsPreset.CUSTOM)
        dialog.findViewById<EditText>(R.id.dns_primary).setText("8.8.8.8")
        dialog.findViewById<EditText>(R.id.dns_secondary).setText("1.1.1.1")
        dialog.confirm()
        assertEquals(listOf("8.8.8.8", "1.1.1.1"), DnsSettings.load(options).servers())
        assertTrue(summary.contains(activity.getString(R.string.dns_custom)))
    }

    @Test fun selectionRoundTripsWithoutAddingOrDroppingResolvers() {
        options.edit().putBoolean("host", true).apply()
        assertEquals(DnsSettings(), DnsSettings.load(options))
        val custom = DnsSettings(DnsPreset.CUSTOM, "1.1.1.1", "1.0.0.1")
        custom.save(options)
        assertEquals(custom, DnsSettings.load(options))
        DnsSettings(DnsPreset.DEFAULT).save(options)
        assertEquals(listOf("8.8.8.8"), DnsSettings.load(options).servers())
        assertEquals(custom.primary, DnsSettings.load(options).primary)
        custom.copy(secondary = "").save(options)
        assertEquals(listOf("1.1.1.1"), DnsSettings.load(options).servers())
        options.edit().putInt("dns_secondary", 42).apply()
        assertNull(DnsSettings.load(options).servers())
        options.edit().remove("dns_preset").apply()
        assertNull(DnsSettings.load(options).servers())
        assertTrue(options.getBoolean("host", false))
    }
}
