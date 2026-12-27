package io.github.gys0821.wgni

import android.content.pm.PackageManager
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ko-w320dp-h640dp-night")
class VpnSettingsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = app.getSharedPreferences("choices", 0)
    private val store = AppRouteStore(app)

    @After fun reset() {
        Link.listener = null
        Link.show(R.string.idle)
        prefs.edit().clear().apply()
    }

    @Test fun settingsPersistOnlyTheDefaultAndAreLockedWhenAConnectionStarts() {
        assertTrue(store.automaticDefault())
        store.setAutomaticDefault(false)
        assertTrue(store.automaticDefault()) // no permission
        val activity = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        val screen = activity.get()
        fun check(id: Int) = screen.findViewById<CheckBox>(id)
        val extra = screen.findViewById<View>(R.id.vpn_automatic_options)
        assertEquals(View.GONE, extra.visibility)
        check(R.id.app_routes_allow).performClick()
        val auto = check(R.id.vpn_auto_default)
        assertEquals(View.VISIBLE, extra.visibility)
        assertTrue(auto.isChecked)
        auto.performClick()
        assertFalse(AppRouteStore(app).automaticDefault())
        assertTrue(store.providerAllowed())
        check(R.id.app_routes_allow).performClick()
        assertEquals(View.GONE, extra.visibility)
        check(R.id.app_routes_allow).performClick()
        assertFalse(auto.isChecked)
        Link.reserveAppRoutes()
        assertFalse(auto.isEnabled)
        store.setAutomaticDefault(true)
        assertFalse(store.automaticDefault())
        Link.show(R.string.active, true)
        assertFalse(auto.isEnabled)
        screen.findViewById<View>(R.id.vpn_open_diagnostics).performClick()
        assertEquals(DiagnosticsActivity::class.java.name, shadowOf(screen).nextStartedActivity.component?.className)
        Link.show(R.string.idle)
        assertTrue(auto.isEnabled)
        activity.recreate()
        assertFalse(activity.get().findViewById<CheckBox>(R.id.vpn_auto_default).isChecked)
        activity.pause().stop().destroy()
    }

    @Test fun oneShortcutOnHomeForEitherRoleAndAwareChangeAppliesOnlyToThisRole() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        prefs.edit().putString("provider_transport", "AUTO").putString("transport", "CLASSIC").apply()
        store.setProviderAllowed(true)
        store.save(AppRouteSelection(true, listOf(AppRouteRule("test.mail", setOf("a".repeat(64))))))
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        for (provider in listOf(true, false)) {
            val main = home.get()
            main.findViewById<View>(if (provider) R.id.provider else R.id.receiver).performClick()
            assertEquals(View.VISIBLE, main.findViewById<View>(R.id.app_routes_warning).visibility)
            assertTrue(main.findViewById<View>(R.id.app_route_settings).performClick())
            val target = shadowOf(main).nextStartedActivity
            assertEquals(VpnSettingsActivity::class.java.name, target.component?.className)
            home.pause().stop()
            val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java, target).setup()
            val screen = controller.get()
            val roles = screen.findViewById<LinearLayout>(R.id.vpn_roles)
            assertEquals(if (provider) R.id.vpn_provider_panel else R.id.vpn_receiver_panel, roles.getChildAt(0).id)
            assertEquals(if (provider) View.VISIBLE else View.GONE,
                screen.findViewById<View>(R.id.vpn_android_settings).visibility)
            val change = screen.findViewById<View>(R.id.vpn_use_aware)
            assertEquals(View.VISIBLE, change.visibility)
            change.performClick()
            assertEquals(View.GONE, change.visibility)
            assertEquals(Transport.AWARE, prefs.selectedTransport(provider))
            if (provider) assertEquals(Transport.CLASSIC, prefs.selectedTransport(false))
            assertTrue(screen.findViewById<TextView>(R.id.vpn_mode).text.contains("Wi-Fi Aware"))
            assertTrue(store.providerAllowed())
            assertTrue(store.read().enabled)
            controller.pause().stop().destroy()
            home.restart().start().resume()
            assertEquals(View.GONE, main.findViewById<View>(R.id.app_routes_warning).visibility)
        }
        home.pause().stop().destroy()
    }

    @Test fun systemSettingsLinkDoesNotStartSharingOrGrantPermission() {
        val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        val screen = controller.get()
        screen.findViewById<View>(R.id.vpn_android_settings).performClick()
        assertEquals(Settings.ACTION_VPN_SETTINGS, shadowOf(screen).nextStartedActivity.action)
        assertFalse(store.providerAllowed())
        assertNull(shadowOf(app).nextStartedService)
        controller.pause().stop().destroy()
    }
}
