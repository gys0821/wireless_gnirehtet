package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.RadioGroup
import android.widget.TextView
import javax.crypto.KeyGenerator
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
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ko-w320dp-h640dp-night")
class VpnSettingsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = app.getSharedPreferences("choices", 0)
    private val store = AppRouteStore(app)

    @After fun reset() {
        Link.listener = null
        Link.transport = Transport.AWARE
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
        assertFalse(screen.findViewById<View>(R.id.vpn_diagnostics).isShown)
        Link.show(R.string.idle)
        assertTrue(auto.isEnabled)
        activity.recreate()
        assertFalse(activity.get().findViewById<CheckBox>(R.id.vpn_auto_default).isChecked)
        activity.pause().stop().destroy()
    }

    @Test fun separateUsageIsOptionalAndRemovingTheHelperNeverRevertsThePreference() {
        store.setSeparateRelay(true)
        assertFalse(store.separateRelay())
        val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        val screen = controller.get()
        val separate = screen.findViewById<CheckBox>(R.id.vpn_separate_relay)
        val status = screen.findViewById<TextView>(R.id.vpn_relay_status)
        val note = screen.findViewById<TextView>(R.id.vpn_provider_note)
        assertFalse(separate.isShown)
        screen.findViewById<CheckBox>(R.id.app_routes_allow).performClick()
        assertFalse(separate.isChecked)
        assertFalse(separate.isEnabled)
        assertEquals(View.GONE, screen.findViewById<View>(R.id.vpn_open_relay).visibility)
        assertEquals(screen.getString(R.string.vpn_relay_install), status.text)
        controller.pause().stop()
        installTestRelay()
        controller.restart().start().resume()
        assertTrue(separate.isEnabled)
        assertEquals(View.GONE, status.visibility)
        val version = screen.findViewById<TextView>(R.id.vpn_relay_version)
        assertEquals(screen.getString(R.string.vpn_relay_version, "1.0", RelayContract.RECOMMENDED_RELAY_BUILD), version.text)
        assertTrue(screen.findViewById<View>(R.id.vpn_open_relay).isShown)
        separate.performClick()
        assertTrue(AppRouteStore(app).separateRelay())
        assertTrue(status.isShown)
        assertEquals(screen.getString(R.string.vpn_relay_selected), status.text)
        assertEquals(screen.getString(R.string.vpn_relay_setup), note.text)
        assertFalse(store.read().enabled)
        Link.reserveAppRoutes()
        assertFalse(separate.isEnabled)
        store.setSeparateRelay(false)
        assertTrue(store.separateRelay())
        Link.show(R.string.idle)
        controller.pause().stop()
        shadowOf(app.packageManager).removePackage(RelayInstallation.PACKAGE)
        controller.restart().start().resume()
        assertTrue(separate.isChecked)
        assertTrue(separate.isEnabled)
        assertFalse(version.isShown)
        assertFalse(screen.findViewById<View>(R.id.vpn_open_relay).isShown)
        assertEquals(screen.getString(R.string.vpn_relay_unavailable), status.text)
        separate.performClick()
        assertFalse(store.separateRelay())
        assertFalse(separate.isEnabled)
        assertEquals(screen.getString(R.string.app_routes_provider_note), note.text)
        assertNull(shadowOf(app).nextStartedService)
        controller.pause().stop().destroy()
    }

    @Test fun openRecognizedRelayBeforeEnablingOrWhileSharingAndRecheckOnTap() {
        val recommended = RelayContract.RECOMMENDED_RELAY_BUILD
        val relay = installTestRelay(recommended - 1)
        val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        val screen = controller.get()
        val open = screen.findViewById<View>(R.id.vpn_open_relay)
        val version = screen.findViewById<TextView>(R.id.vpn_relay_version)
        val label = screen.getString(R.string.vpn_relay_version, "1.0", recommended - 1)
        assertEquals(screen.getString(R.string.vpn_relay_update, label, recommended), version.text)
        fun launch() {
            assertTrue(open.isShown && open.isEnabled)
            assertTrue(open.performClick())
            val intent = shadowOf(screen).nextStartedActivity
            assertEquals(ComponentName(RelayInstallation.PACKAGE, RelayContract.STATUS_ACTIVITY), intent.component)
            assertEquals(Intent.ACTION_MAIN, intent.action)
            assertTrue(intent.hasCategory(Intent.CATEGORY_LAUNCHER))
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertNull(shadowOf(app).nextStartedService)
        }
        launch()
        assertFalse(store.providerAllowed())
        screen.findViewById<CheckBox>(R.id.app_routes_allow).performClick()
        val separate = screen.findViewById<CheckBox>(R.id.vpn_separate_relay)
        assertTrue(separate.isEnabled)
        assertFalse(store.separateRelay())
        Link.show(R.string.active, true)
        assertFalse(separate.isEnabled)
        launch()
        checkNotNull(relay.services).single().metaData.putString(RelayContract.CLIENT_KEY, "other.variant")
        open.performClick()
        assertNull(shadowOf(screen).nextStartedActivity)
        assertEquals(screen.getString(R.string.vpn_relay_open_failed), ShadowToast.getTextOfLatestToast())
        assertFalse(open.isShown)
        assertFalse(version.isShown)
        assertFalse(store.separateRelay())
        controller.pause().stop().destroy()
    }

    private fun assertNoVpnControls(screen: WgniActivity) {
        for (id in listOf(R.id.app_routes_allow, R.id.vpn_auto_default, R.id.vpn_separate_relay,
            R.id.app_routes_edit, R.id.app_routes_disable, R.id.receiver_route_retry, R.id.vpn_reapprove,
            R.id.vpn_diagnostics, R.id.vpn_routes_summary, R.id.route_performance,
            R.id.vpn_open_relay, R.id.vpn_android_settings)) {
            assertNull(screen.resources.getResourceEntryName(id), screen.findViewById<View>(id))
        }
    }

    private fun assertHome(main: MainActivity) {
        assertNoVpnControls(main)
        assertNull(main.findViewById<View>(R.id.app_route_settings))
        assertNull(main.findViewById<View>(R.id.app_routes_summary))
        assertTrue(main.findViewById<View>(R.id.settings).isShown)
    }

    private fun assertTab(screen: VpnSettingsActivity, provider: Boolean) {
        val tabs = screen.findViewById<RadioGroup>(R.id.vpn_roles)
        assertEquals(if (provider) R.id.vpn_provider_tab else R.id.vpn_receiver_tab, tabs.checkedRadioButtonId)
        assertEquals(provider, screen.findViewById<View>(R.id.vpn_provider_panel).isShown)
        assertEquals(!provider, screen.findViewById<View>(R.id.vpn_receiver_panel).isShown)
        assertEquals(provider, screen.findViewById<View>(R.id.app_routes_allow).isShown)
        assertEquals(!provider, screen.findViewById<View>(R.id.app_routes_edit).isShown)
    }

    @Test fun settingsIsTheOnlyVpnEntryForEitherRoleAndDoesNotChangeTheTransport() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        prefs.edit().putString("provider_transport", "AUTO").putString("transport", "CLASSIC").apply()
        store.setProviderAllowed(true)
        store.save(AppRouteSelection(true, listOf(AppRouteRule("test.mail", setOf("a".repeat(64))))))
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        for (provider in listOf(true, false)) {
            val main = home.get()
            main.findViewById<View>(if (provider) R.id.provider else R.id.receiver).performClick()
            assertHome(main)
            assertTrue(main.findViewById<View>(R.id.settings).performClick())
            val settingsIntent = shadowOf(main).nextStartedActivity
            assertEquals(SettingsActivity::class.java.name, settingsIntent.component?.className)
            home.pause().stop()
            val settings = Robolectric.buildActivity(SettingsActivity::class.java, settingsIntent).setup()
            assertNoVpnControls(settings.get())
            val entry = settings.get().findViewById<View>(R.id.app_route_settings)
            assertTrue(entry.isShown && entry.isEnabled)
            assertTrue(entry.performClick())
            val target = shadowOf(settings.get()).nextStartedActivity
            assertEquals(VpnSettingsActivity::class.java.name, target.component?.className)
            settings.pause().stop()
            val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java, target).setup()
            val screen = controller.get()
            assertTab(screen, provider)
            assertEquals(provider, screen.findViewById<View>(R.id.vpn_android_settings).isShown)
            val headings = ArrayList<View>()
            screen.window.decorView.findViewsWithText(headings, screen.getString(R.string.transport_method),
                View.FIND_VIEWS_WITH_TEXT)
            assertTrue(headings.isEmpty())
            assertNull(screen.findViewById<View>(R.id.transport_picker))
            assertNull(screen.findViewById<View>(R.id.receiver_auto_switch))
            assertNull(screen.findViewById<View>(R.id.receiver_auto_help))
            val method = if (provider) Transport.AUTO else Transport.CLASSIC
            assertTrue(screen.findViewById<TextView>(R.id.vpn_mode).text.contains(screen.getString(method.label)))
            val other = if (provider) R.id.vpn_receiver_tab else R.id.vpn_provider_tab
            screen.findViewById<View>(other).performClick()
            assertTab(screen, !provider)
            assertFalse(screen.findViewById<View>(R.id.vpn_android_settings).isShown)
            Link.listener?.invoke()
            assertTab(screen, !provider)
            controller.recreate()
            assertTab(controller.get(), !provider)
            assertEquals(provider, prefs.getBoolean("host", true))
            assertEquals(Transport.AUTO, prefs.selectedTransport(true))
            assertEquals(Transport.CLASSIC, prefs.selectedTransport(false))
            assertTrue(store.providerAllowed())
            assertTrue(store.read().enabled)
            assertNull(shadowOf(app).nextStartedService)
            controller.get().findViewById<View>(R.id.back).performClick()
            assertTrue(controller.get().isFinishing)
            controller.pause().stop().destroy()
            settings.restart().start().resume()
            assertTrue(settings.get().findViewById<View>(R.id.app_route_settings).isShown)
            settings.pause().stop().destroy()
            home.restart().start().resume()
            assertHome(main)
        }
        home.pause().stop().destroy()
    }

    @Test fun liveVpnActionsStayOffHomeAndGeneralDiagnosticsForBothRoles() {
        store.setProviderAllowed(true)
        for (provider in listOf(true, false)) {
            prefs.edit().putBoolean("host", !provider).apply()
            Link.show(R.string.active, provider)
            if (!provider) {
                Link.receiverRoutes = { error("Viewing a tab must not apply a policy") }
                Link.retryReceiverRoutes = { fail("Viewing a tab must not retry") }
                Link.updateAppVpn(false)
            }
            val home = Robolectric.buildActivity(MainActivity::class.java).setup()
            assertHome(home.get())
            assertTrue(home.get().findViewById<View>(R.id.toggle).isEnabled)
            home.pause().stop().destroy()
            val diagnostics = Robolectric.buildActivity(DiagnosticsActivity::class.java).setup()
            assertNoVpnControls(diagnostics.get())
            assertNotNull(diagnostics.get().findViewById<View>(R.id.live_state))
            diagnostics.pause().stop().destroy()
            val vpn = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
            assertTab(vpn.get(), provider)
            assertFalse(vpn.get().findViewById<View>(R.id.app_routes_allow).isEnabled)
            assertEquals(!provider, vpn.get().findViewById<View>(R.id.receiver_route_retry).isShown)
            if (!provider) assertTrue(vpn.get().findViewById<View>(R.id.vpn_diagnostics).isShown)
            vpn.pause().stop().destroy()
            assertEquals(provider, Link.provider)
            Link.show(R.string.idle)
        }
    }

    @Test fun unsupportedSavedMethodIsReadOnlyAndLiveEditingRequiresPeerSupport() {
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, false)
        }
        prefs.edit().putBoolean("host", false).putString("transport", "CODED").apply()
        val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        val screen = controller.get()
        val note = screen.findViewById<TextView>(R.id.vpn_mode_note)
        assertEquals(screen.getString(R.string.coded_unsupported), note.text)
        assertEquals(Transport.CODED, prefs.selectedTransport(false))
        assertEquals(Transport.AUTO, prefs.selectedTransport(true))
        assertFalse(store.providerAllowed())
        assertFalse(store.read().enabled)
        // An older Classic peer cannot consume the live route control.
        Link.transport = Transport.CLASSIC
        Link.show(R.string.active, false)
        assertEquals(screen.getString(R.string.vpn_session_locked), note.text)
        assertFalse(screen.findViewById<View>(R.id.app_routes_edit).isEnabled)
        Link.receiverRoutes = { true }
        Link.show(R.string.active, false)
        assertEquals(screen.getString(R.string.app_routes_live_note), note.text)
        assertTrue(screen.findViewById<View>(R.id.app_routes_edit).isEnabled)
        controller.pause().stop().destroy()
    }

    @Test fun homeOwnsMethodAndRecoveryWhileVpnSettingsPreserveBothRoles() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        prefs.edit().putBoolean("host", true).putString("provider_transport", "CLASSIC").apply()
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        val main = home.get()
        fun select(method: Transport) {
            assertTrue(main.findViewById<View>(R.id.transport_picker).performClick())
            shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(method.ordinal)
            shadowOf(Looper.getMainLooper()).idle()
        }
        select(Transport.AUTO)
        main.findViewById<View>(R.id.receiver).performClick()
        select(Transport.CODED)
        val recovery = main.findViewById<CheckBox>(R.id.receiver_auto_switch)
        assertFalse(recovery.isChecked)
        recovery.performClick()
        assertTrue(app.receiverAutoSwitch())
        assertEquals(View.VISIBLE, main.findViewById<View>(R.id.receiver_auto_help).visibility)
        home.pause().stop()

        val panel = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        try {
            panel.recreate()
            val screen = panel.get()
            assertEquals(View.GONE, screen.findViewById<View>(R.id.vpn_mode_note).visibility)
            assertTrue(screen.findViewById<TextView>(R.id.vpn_mode).text.contains(screen.getString(Transport.CODED.label)))
            assertNull(screen.findViewById<View>(R.id.receiver_auto_switch))
            assertFalse(store.providerAllowed())
            assertFalse(store.read().enabled)
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            panel.pause().stop().destroy()
        }
        home.restart().start().resume()
        assertEquals(Transport.AUTO, prefs.selectedTransport(true))
        assertEquals(Transport.CODED, prefs.selectedTransport(false))
        assertTrue(recovery.isChecked)
        assertTrue(app.receiverAutoSwitch())
        home.pause().stop().destroy()
    }

    @Test fun longRangeReceiverCanConnectWithSavedPolicyAndRecovery() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        shadowOf(checkNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)).apply {
            setState(BluetoothAdapter.STATE_ON)
            setIsLeCodedPhySupported(true)
            setIsLeExtendedAdvertisingSupported(true)
        }
        val key = KeyGenerator.getInstance("AES").generateKey()
        FixedCodes(app) { key }.save(false, PairCode.generate())
        prefs.edit().putBoolean("host", false).putString("transport", "CODED")
            .putBoolean(RECEIVER_AUTO_SWITCH, true).apply()
        val selection = AppRouteSelection(true, listOf(AppRouteRule("net.test.mail", setOf("b".repeat(64)))))
        assertTrue(store.save(selection))
        val panel = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val home = panel.get()
            assertTrue(home.findViewById<View>(R.id.toggle).isEnabled)
            assertTrue(home.findViewById<CheckBox>(R.id.receiver_auto_switch).isChecked)
            assertHome(home)
            assertEquals(selection, store.read())
            // Removing the shortcuts must not let a corrupt policy silently
            // fall back to direct traffic when B starts a new connection.
            panel.pause().stop()
            prefs.edit().putString("receiver_app_routes_v2", "{}").apply()
            panel.restart().start().resume()
            assertFalse(home.findViewById<View>(R.id.toggle).isEnabled)
            assertHome(home)
        } finally {
            panel.pause().stop().destroy()
        }
    }

    @Test fun classicProviderConfirmsCurrentVpnBeforeStartingAndCanCancel() = confirmProvider(Transport.CLASSIC)
    @Test fun longRangeProviderConfirmsCurrentVpnBeforeStartingAndCanCancel() = confirmProvider(Transport.CODED)
    @Test fun autoProviderConfirmsCurrentVpnBeforeStartingAndCanCancel() = confirmProvider(Transport.AUTO)

    private fun confirmProvider(method: Transport) {
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
        }
        val adapter = checkNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        shadowOf(adapter).apply {
            setState(BluetoothAdapter.STATE_ON)
            setIsLeCodedPhySupported(true)
            setIsLeExtendedAdvertisingSupported(true)
        }
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN)
        prefs.edit().putBoolean("host", true).putBoolean("classic_skip_visibility", true)
            .putString("provider_transport", method.name).apply()
        val key = KeyGenerator.getInstance("AES").generateKey()
        FixedCodes(app) { key }.save(true, PairCode.generate())
        store.setProviderAllowed(true)
        val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        // The default Robolectric mobile network has a zero handle, meaning
        // "no external VPN" to the confirmation dialog.
        @Suppress("DEPRECATION")
        val info = org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true)
        shadowOf(cm).setActiveNetworkInfo(info)
        val path = checkNotNull(cm.activeNetwork)
        assertNotEquals(0L, path.networkHandle)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(path, caps)
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        val start = home.get().findViewById<View>(R.id.toggle)
        fun confirm(action: Int) {
            assertTrue(start.isEnabled)
            assertTrue(start.performClick())
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(dialog.findViewById<CheckBox>(R.id.app_route_auto_reapprove).isChecked)
            assertNull(shadowOf(app).nextStartedService)
            dialog.getButton(action).performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }
        confirm(AlertDialog.BUTTON_NEGATIVE)
        assertNull(shadowOf(app).nextStartedService)
        confirm(AlertDialog.BUTTON_POSITIVE)
        val startIntent = shadowOf(app).nextStartedService
        assertEquals(method.name, startIntent.getStringExtra("transport"))
        assertEquals(path.networkHandle, startIntent.getLongExtra("appRouteVpnHandle", -1))
        assertTrue(startIntent.getBooleanExtra("appRouteAutoReapprove", false))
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
