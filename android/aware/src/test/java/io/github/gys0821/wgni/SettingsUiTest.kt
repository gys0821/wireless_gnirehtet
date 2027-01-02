package io.github.gys0821.wgni

import android.app.AlertDialog
import android.app.LocaleManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.LocaleList
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioGroup
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsUiTest {
    private val app = RuntimeEnvironment.getApplication()
    private val options = app.getSharedPreferences("choices", 0)
    private val main = shadowOf(Looper.getMainLooper())

    @After fun reset() {
        Link.listener = null
        Link.show(R.string.idle)
        if (Build.VERSION.SDK_INT >= 33) {
            app.getSystemService(LocaleManager::class.java)!!.applicationLocales = LocaleList.getEmptyLocaleList()
        }
    }

    @Test fun settingsOpensSeparatelyAndBackClosesOnlySettings() {
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = home.get()
        activity.findViewById<View>(R.id.settings).performClick()
        assertEquals(SettingsActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
        home.pause().stop()
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = settings.get()
        assertTrue(screen.findViewById<TextView>(R.id.version).text.contains(BuildConfig.VERSION_NAME))
        assertEquals(screen.getString(R.string.language_system), screen.findViewById<TextView>(R.id.current_language).text)
        assertNull(screen.findViewById<View>(R.id.languages))
        assertNull(screen.findViewById<View>(R.id.classic_saved))
        assertNull(screen.findViewById<View>(R.id.bt_app_network))
        assertNull(screen.findViewById<View>(R.id.app_routes_allow))
        screen.findViewById<View>(R.id.open_language).performClick()
        assertEquals(LanguageSettingsActivity::class.java.name, shadowOf(screen).nextStartedActivity.component?.className)
        screen.findViewById<View>(R.id.open_bluetooth).performClick()
        assertEquals(BluetoothSettingsActivity::class.java.name, shadowOf(screen).nextStartedActivity.component?.className)
        screen.findViewById<View>(R.id.open_about).performClick()
        val about = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(about.isShowing)
        assertEquals(screen.getString(R.string.intro), shadowOf(about).message.toString())
        about.dismiss()
        screen.findViewById<View>(R.id.back).performClick()
        assertTrue(screen.isFinishing)
        settings.pause().stop().destroy()
        home.restart().start().resume()
        assertFalse(activity.isFinishing)
        home.pause().stop().destroy()
    }

    @Test fun bluetoothControlLinksDefaultOffAndRememberIndependentChoices() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        assertFalse(app.companionEnabled())
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        val settings = Robolectric.buildActivity(BluetoothSettingsActivity::class.java).setup()
        fun tab(id: Int) = settings.get().findViewById<View>(id).performClick()
        fun toggle() = settings.get().findViewById<CheckBox>(R.id.bt_app_network)
        assertEquals(View.VISIBLE, settings.get().findViewById<View>(R.id.bt_app_settings).visibility)
        assertFalse(toggle().isChecked)
        assertTrue(toggle().isEnabled)
        fun receiver() = settings.get().findViewById<RadioGroup>(R.id.bt_receiver_network)
        assertEquals(R.id.bt_receiver_off, receiver().checkedRadioButtonId)
        toggle().performClick()
        assertTrue(app.companionEnabled())
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        settings.recreate()
        assertTrue(toggle().isChecked)
        assertEquals(R.id.bt_receiver_off, receiver().checkedRadioButtonId)
        tab(R.id.bt_receiver_tab)
        assertFalse(toggle().isShown)
        assertTrue(receiver().isShown)
        settings.get().findViewById<View>(R.id.bt_receiver_aware).performClick()
        tab(R.id.bt_provider_tab)
        toggle().performClick()
        assertFalse(options.getBoolean("bt_app_network", true))
        assertFalse(app.companionEnabled())
        assertEquals(AppNetworkMode.AWARE, app.appNetworkMode())
        settings.recreate()
        assertFalse(toggle().isChecked)
        assertEquals(R.id.bt_receiver_aware, receiver().checkedRadioButtonId)
        tab(R.id.bt_receiver_tab)
        settings.get().findViewById<View>(R.id.bt_receiver_off).performClick()
        settings.recreate()
        assertTrue(receiver().isShown)
        assertFalse(toggle().isShown)
        assertTrue(options.getBoolean("host", true))
        tab(R.id.bt_provider_tab)
        toggle().performClick()
        assertTrue(app.companionEnabled())
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        assertNull(shadowOf(app).nextStartedService)
        settings.pause().stop().destroy()
    }

    @Test fun receiverMigratesLegacyOptOutAndKeepsAwareIndependentOfProvider() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        options.edit().putBoolean("bt_app_network", false).apply()
        val settings = Robolectric.buildActivity(BluetoothSettingsActivity::class.java).setup()
        fun selected() = settings.get().findViewById<RadioGroup>(R.id.bt_receiver_network).checkedRadioButtonId
        assertEquals(R.id.bt_receiver_off, selected())
        settings.get().findViewById<View>(R.id.bt_app_network).performClick()
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        assertTrue(app.companionEnabled())
        settings.get().findViewById<View>(R.id.bt_receiver_tab).performClick()
        settings.get().findViewById<View>(R.id.bt_receiver_aware).performClick()
        settings.get().findViewById<View>(R.id.bt_provider_tab).performClick()
        settings.get().findViewById<View>(R.id.bt_app_network).performClick()
        settings.recreate()
        assertEquals(R.id.bt_receiver_aware, selected())
        assertEquals(AppNetworkMode.AWARE, app.appNetworkMode())
        assertFalse(app.companionEnabled())
        settings.pause().stop().destroy()
    }

    @Test fun removedReceiverModeStaysOffUntilExplicitlyChanged() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        options.edit().putString("bt_receiver_network", "SHIZUKU").putBoolean("bt_app_network", true).apply()
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        val settings = Robolectric.buildActivity(BluetoothSettingsActivity::class.java).setup()
        val receiver = settings.get().findViewById<RadioGroup>(R.id.bt_receiver_network)
        assertEquals(2, receiver.childCount)
        assertEquals(R.id.bt_receiver_off, receiver.checkedRadioButtonId)
        assertTrue(app.companionEnabled())
        assertNull(shadowOf(app).nextStartedService)
        settings.get().findViewById<View>(R.id.bt_receiver_tab).performClick()
        receiver.findViewById<View>(R.id.bt_receiver_aware).performClick()
        settings.recreate()
        assertEquals(AppNetworkMode.AWARE, app.appNetworkMode())
        settings.pause().stop().destroy()
    }

    @Test fun bluetoothControlLinkLocksUntilSharingOrReceivingEnds() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        options.edit().putBoolean("bt_app_network", true).apply()
        assertEquals(AppNetworkMode.AWARE, app.appNetworkMode())
        Link.show(R.string.fixed_waiting, true)
        val settings = Robolectric.buildActivity(BluetoothSettingsActivity::class.java).setup()
        val toggle = settings.get().findViewById<CheckBox>(R.id.bt_app_network)
        val note = settings.get().findViewById<View>(R.id.bt_app_locked)
        val group = settings.get().findViewById<RadioGroup>(R.id.bt_receiver_network)
        fun checkReceiverEnabled(enabled: Boolean) {
            for (i in 0 until group.childCount) assertEquals(enabled, group.getChildAt(i).isEnabled)
        }
        assertFalse(toggle.isEnabled)
        checkReceiverEnabled(false)
        assertEquals(View.VISIBLE, note.visibility)
        Link.show(R.string.idle)
        assertTrue(toggle.isEnabled)
        checkReceiverEnabled(true)
        assertEquals(View.GONE, note.visibility)
        toggle.performClick()
        Link.show(R.string.active, false)
        checkReceiverEnabled(false)
        assertFalse(toggle.isEnabled)
        assertFalse(toggle.isChecked)
        assertFalse(app.companionEnabled())
        settings.pause().stop().destroy()
    }

    @Test @Config(sdk = [30])
    fun unsupportedAwareLeavesOnlyOffSelected() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
        options.edit().putBoolean("bt_app_network", true).apply()
        val settings = Robolectric.buildActivity(BluetoothSettingsActivity::class.java).setup()
        val screen = settings.get()
        assertEquals(View.GONE, screen.findViewById<View>(R.id.bt_app_settings).visibility)
        assertFalse(app.companionEnabled())
        assertTrue(screen.findViewById<View>(R.id.bt_unsupported).isShown)
        screen.findViewById<View>(R.id.bt_receiver_tab).performClick()
        assertFalse(screen.findViewById<View>(R.id.bt_receiver_aware).isEnabled)
        assertTrue(screen.findViewById<View>(R.id.bt_receiver_off).isEnabled)
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        assertEquals(R.id.bt_receiver_off, screen.findViewById<RadioGroup>(R.id.bt_receiver_network).checkedRadioButtonId)
        assertNull(shadowOf(app).nextStartedService)
        settings.pause().stop().destroy()
    }

    @Test @Config(sdk = [30], qualifiers = "en-rUS")
    fun legacyChoiceIsStoredAndSystemDefaultIsRestored() {
        val settings = Robolectric.buildActivity(LanguageSettingsActivity::class.java).setup()
        for ((id, label) in listOf(R.id.language_korean to "설정", R.id.language_chinese to "设置",
            R.id.language_english to "Settings", R.id.language_system to "Settings")) {
            settings.get().findViewById<View>(id).performClick()
            main.idle()
            assertEquals(AppLanguage.choices[id], AppLanguage.selected(app))
            assertEquals(label, settings.get().getString(R.string.settings))
            assertEquals(id, settings.get().findViewById<RadioGroup>(R.id.languages).checkedRadioButtonId)
        }
        settings.pause().stop().destroy()
    }

    @Test fun androidLanguageSettingsAndAppUseTheSameSelection() {
        val locales = requireNotNull(app.getSystemService(LocaleManager::class.java))
        locales.applicationLocales = LocaleList.forLanguageTags("zh-CN")
        val settings = Robolectric.buildActivity(LanguageSettingsActivity::class.java).setup()
        val screen = settings.get()
        assertEquals(R.id.language_chinese, screen.findViewById<RadioGroup>(R.id.languages).checkedRadioButtonId)
        screen.findViewById<View>(R.id.language_korean).performClick()
        assertEquals("ko", locales.applicationLocales.toLanguageTags())
        assertEquals("설정", AppLanguage.localized(app).getString(R.string.settings))
        screen.findViewById<View>(R.id.language_english).performClick()
        assertEquals("en", locales.applicationLocales.toLanguageTags())
        screen.findViewById<View>(R.id.language_system).performClick()
        assertTrue(locales.applicationLocales.isEmpty)
        settings.pause().stop().destroy()
    }

    @Test @Config(sdk = [30])
    fun switchingLanguageWhileSharingPreservesSessionAndTimer() {
        val end = SystemClock.elapsedRealtime() + 30 * 60_000L
        Link.deadlineMs = end
        Link.changeTimer = {}
        Link.show(R.string.active, true)
        val since = Link.activeSince
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        home.pause().stop()
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        assertFalse(settings.get().findViewById<View>(R.id.dns_edit).isEnabled)
        settings.get().findViewById<View>(R.id.open_language).performClick()
        val intent = shadowOf(settings.get()).nextStartedActivity
        settings.pause().stop()
        val language = Robolectric.buildActivity(LanguageSettingsActivity::class.java, intent).setup()
        language.get().findViewById<View>(R.id.language_korean).performClick()
        main.idle()
        language.pause().stop().destroy()
        settings.restart().start().resume()
        main.idle()
        settings.pause().stop().destroy()
        home.restart().start().resume()
        main.idle()
        val activity = home.get()
        assertEquals("설정", activity.findViewById<Button>(R.id.settings).text.toString())
        assertEquals("허용 종료", activity.findViewById<Button>(R.id.toggle).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.selectors).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.transport).text.contains("고정 코드"))
        assertEquals(since, Link.activeSince)
        assertEquals(end, Link.deadlineMs)
        assertNotNull(Link.changeTimer)
        assertNull(shadowOf(app).nextStartedService)
        home.pause().stop().destroy()
    }

    @Test @Config(qualifiers = "ko-rKR")
    fun receiverOnlyEditsDnsInSettings() {
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = settings.get()
        screen.findViewById<View>(R.id.dns_edit).performClick()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        dialog.findViewById<View>(R.id.preset_cloudflare).performClick()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        assertEquals(DnsPreset.CLOUDFLARE, DnsSettings.load(options).preset)
        assertTrue(screen.findViewById<TextView>(R.id.dns_summary).text.contains("1.1.1.1"))
        Link.show(R.string.waiting, false)
        assertFalse(screen.findViewById<View>(R.id.dns_edit).isEnabled)
        Link.show(R.string.idle)
        assertTrue(screen.findViewById<View>(R.id.dns_edit).isEnabled)
        settings.pause().stop().destroy()
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = home.get()
        activity.findViewById<View>(R.id.receiver).performClick()
        assertEquals("연결", activity.findViewById<Button>(R.id.toggle).text.toString())
        assertNull(activity.findViewById<View>(R.id.dns_edit))
        assertNull(activity.findViewById<View>(R.id.dns_summary))
        assertEquals(DnsPreset.CLOUDFLARE, DnsSettings.load(options).preset)
        home.pause().stop().destroy()
    }
}
