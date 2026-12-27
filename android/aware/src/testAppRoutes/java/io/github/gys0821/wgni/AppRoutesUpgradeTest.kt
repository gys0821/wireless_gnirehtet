package io.github.gys0821.wgni

import android.content.ComponentName
import android.view.View
import android.widget.CheckBox
import javax.crypto.KeyGenerator
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35])
class AppRoutesUpgradeTest {
    private val app = RuntimeEnvironment.getApplication()

    @After fun reset() {
        Link.listener = null
        Link.show(R.string.idle)
    }

    @Test fun installedManifestEnablesTheAdapterWithoutOptingEitherRoleIn() {
        // Use the actual merged manifest. A test-only Application would mask
        // a missing overlay in the standard debug or release build.
        assertTrue(BuildConfig.APP_ROUTES)
        assertTrue(app is AppRoutePlatform)
        val picker = ComponentName(app, AppRouteActivity::class.java)
        assertFalse(app.packageManager.getActivityInfo(picker, 0).exported)
        val vpnSettings = ComponentName(app, VpnSettingsActivity::class.java)
        assertFalse(app.packageManager.getActivityInfo(vpnSettings, 0).exported)
        val settings = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        try {
            val screen = settings.get()
            assertEquals(View.GONE, screen.findViewById<View>(R.id.vpn_automatic_options).visibility)
            assertTrue(AppRouteStore(app).automaticDefault())
            assertFalse(screen.findViewById<CheckBox>(R.id.app_routes_allow).isChecked)
            assertEquals(AppRouteSelection(), AppRouteStore(app).read())
            assertNull(AppRouteResolver(app).resolve())
        } finally {
            settings.pause().stop().destroy()
        }
    }

    @Test fun enablingThenDisablingRoutesPreserves062ChoicesAndSavedPeers() {
        val prefs = app.getSharedPreferences("choices", 0)
        prefs.edit().putString("provider_transport", "AWARE")
            .putString("receiver_transport", "STANDARD")
            .putBoolean("classic_saved_connect", false)
            .putBoolean("bt_app_network", true)
            .putString("bt_receiver_network", "AWARE")
            .putString("dns_preset", "CUSTOM")
            .putString("dns_primary", "9.9.9.9")
            .putString("dns_secondary", "1.0.0.1").apply()
        val previous = prefs.all.toMap()
        // FixedCodes and ClassicMemory use the same on-disk formats as 0.6.2.
        val key = KeyGenerator.getInstance("AES").generateKey()
        val codes = FixedCodes(app) { key }
        val provider = PairCode.generate()
        val receiver = PairCode.generate()
        codes.save(true, provider)
        codes.save(false, receiver)
        codes.savePin("12345678")
        val memory = ClassicMemory(app, codes)
        memory.add("02:12:34:56:78:90", "Test A")
        val peer = memory.devices().single()

        val store = AppRouteStore(app)
        assertFalse(store.providerAllowed())
        assertNull(AppRouteResolver(app).resolve())
        val rule = AppRouteRule("net.test.browser", setOf("a".repeat(64)))
        store.setProviderAllowed(true)
        assertTrue(store.save(AppRouteSelection(true, listOf(rule))))
        assertTrue(AppRouteStore(app).providerAllowed())
        assertTrue(AppRouteStore(app).read().enabled)
        store.setProviderAllowed(false)
        assertTrue(store.save(AppRouteSelection(false, listOf(rule))))
        assertNull(AppRouteResolver(app).resolve())
        assertFalse(AppRouteStore(app).providerAllowed())

        assertEquals(previous, prefs.all.filterKeys { it in previous })
        assertEquals(listOf("9.9.9.9", "1.0.0.1"), DnsSettings.load(prefs).servers())
        val reopened = FixedCodes(app) { key }
        assertEquals(provider, reopened.read(true))
        assertEquals(receiver, reopened.read(false))
        assertEquals("12345678", reopened.readPin())
        assertEquals(peer, ClassicMemory(app, reopened).devices().single())
    }
}
