package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.content.ClipData
import android.content.ClipboardManager
import android.view.View
import android.widget.CheckBox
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
        screen.findViewById<View>(R.id.vpn_open_diagnostics).performClick()
        assertEquals(DiagnosticsActivity::class.java.name, shadowOf(screen).nextStartedActivity.component?.className)
        Link.show(R.string.idle)
        assertTrue(auto.isEnabled)
        activity.recreate()
        assertFalse(activity.get().findViewById<CheckBox>(R.id.vpn_auto_default).isChecked)
        activity.pause().stop().destroy()
    }

    @Test fun vpnShortcutForEitherRolePreservesTheMethodAndHasNoTransportControls() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        prefs.edit().putString("provider_transport", "AUTO").putString("transport", "CLASSIC").apply()
        store.setProviderAllowed(true)
        store.save(AppRouteSelection(true, listOf(AppRouteRule("test.mail", setOf("a".repeat(64))))))
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        for (provider in listOf(true, false)) {
            val main = home.get()
            main.findViewById<View>(if (provider) R.id.provider else R.id.receiver).performClick()
            assertNull(main.findViewById<View>(R.id.app_route_settings))
            assertNull(main.findViewById<View>(R.id.app_routes_edit))
            assertTrue(main.findViewById<View>(R.id.settings).performClick())
            assertEquals(SettingsActivity::class.java.name, shadowOf(main).nextStartedActivity.component?.className)
            home.pause().stop()
            val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
            assertTrue(settings.get().findViewById<View>(R.id.app_route_settings).performClick())
            val target = shadowOf(settings.get()).nextStartedActivity
            assertEquals(VpnSettingsActivity::class.java.name, target.component?.className)
            settings.pause().stop().destroy()
            val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java, target).setup()
            val screen = controller.get()
            assertEquals(provider, screen.findViewById<View>(R.id.vpn_provider_panel).isShown)
            assertEquals(!provider, screen.findViewById<View>(R.id.vpn_receiver_panel).isShown)
            assertEquals(provider, screen.findViewById<View>(R.id.vpn_open_client).isShown)
            val headings = ArrayList<View>()
            screen.window.decorView.findViewsWithText(headings, screen.getString(R.string.transport_method),
                View.FIND_VIEWS_WITH_TEXT)
            assertTrue(headings.isEmpty())
            assertNull(screen.findViewById<View>(R.id.transport_picker))
            assertNull(screen.findViewById<View>(R.id.receiver_auto_switch))
            assertNull(screen.findViewById<View>(R.id.receiver_auto_help))
            val method = if (provider) Transport.AUTO else Transport.CLASSIC
            assertTrue(screen.findViewById<TextView>(R.id.vpn_mode).text.contains(screen.getString(method.label)))
            assertEquals(Transport.AUTO, prefs.selectedTransport(true))
            assertEquals(Transport.CLASSIC, prefs.selectedTransport(false))
            assertTrue(store.providerAllowed())
            assertTrue(store.read().enabled)
            controller.pause().stop().destroy()
            home.restart().start().resume()
        }
        home.pause().stop().destroy()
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
            assertEquals(screen.getString(R.string.vpn_coded_help),
                screen.findViewById<TextView>(R.id.vpn_transport_note).text)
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
            assertNull(home.findViewById<View>(R.id.app_route_settings))
            assertEquals(selection, store.read())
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
            assertEquals(app.getString(R.string.vpn_default_detail),
                dialog.findViewById<TextView>(R.id.app_route_approval_hint).text.toString())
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

    private fun await(condition: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(600) {
            main.idle()
            if (condition()) return
            Thread.sleep(5)
        }
        fail("Timed out waiting for asynchronous setup")
    }

    @Test fun pairingIsExplicitAndClearOnlyRemovesOurOwnClipOnReturn() {
        val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        val screen = controller.get()
        val clipboard = screen.getSystemService(ClipboardManager::class.java)
        val copy = screen.findViewById<View>(R.id.vpn_copy_code)
        val bridge = screen.findViewById<View>(R.id.vpn_start_bridge)
        assertFalse(copy.isShown)
        screen.findViewById<View>(R.id.app_routes_allow).performClick()
        assertTrue(copy.isShown)
        assertFalse(bridge.isShown)
        fun prompt(): AlertDialog {
            copy.performClick()
            return ShadowAlertDialog.getLatestAlertDialog()
        }
        fun accept(dialog: AlertDialog) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }
        val stale = prompt()
        Link.show(R.string.active, true)
        accept(stale)
        assertFalse(clipboard.hasPrimaryClip())
        Link.show(R.string.idle)
        accept(prompt())
        await { clipboard.hasPrimaryClip() }
        val clip = checkNotNull(clipboard.primaryClip)
        assertTrue(clip.description.extras.getBoolean("android.content.extra.IS_SENSITIVE"))
        assertEquals(64, clip.getItemAt(0).text.length)
        assertFalse(bridge.isShown)
        assertNull(shadowOf(app).nextStartedService)
        controller.pause().resume()
        screen.onWindowFocusChanged(true)
        assertFalse(clipboard.hasPrimaryClip())
        accept(prompt())
        await { clipboard.hasPrimaryClip() }
        assertEquals(clip.getItemAt(0).text, clipboard.primaryClip!!.getItemAt(0).text)
        controller.pause()
        clipboard.setPrimaryClip(ClipData.newPlainText("Other", "keep me"))
        controller.resume()
        screen.onWindowFocusChanged(true)
        assertEquals("keep me", clipboard.primaryClip!!.getItemAt(0).text)
        controller.pause().stop().destroy()
    }

    @Test fun rotationKeepsOnlyTheMarkerAndClearsTheOwnedClipOnReturn() {
        store.setProviderAllowed(true)
        val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        controller.get().findViewById<View>(R.id.vpn_copy_code).performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { clipboard.hasPrimaryClip() }
        assertFalse(prefs.all.values.contains(clipboard.primaryClip!!.getItemAt(0).text.toString()))
        controller.recreate()
        controller.get().onWindowFocusChanged(true)
        assertFalse(clipboard.hasPrimaryClip())
        controller.pause().stop().destroy()
    }

    @Test fun anOldCopyResultCannotReachTheClipboardAfterSharingStarts() {
        store.setProviderAllowed(true)
        val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        val provider = checkNotNull((app as AppRoutePlatform).vpnProvider)
        synchronized(provider) {
            controller.get().findViewById<View>(R.id.vpn_copy_code).performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            Link.show(R.string.active, true)
        }
        await { Thread.getAllStackTraces().keys.none { it.name == "WGNI OpenVPN setup" } }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(clipboard.hasPrimaryClip())
        controller.pause().stop().destroy()
    }

    @Test fun startBridgeRequiresAPairedIdleProviderAndExplicitLaunchConsent() {
        store.setProviderAllowed(true)
        installTermux(app)
        RelaySettings(app).autoStart = true
        val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        val screen = controller.get()
        val start = screen.findViewById<View>(R.id.vpn_start_bridge)
        assertFalse(start.isShown)
        screen.findViewById<View>(R.id.vpn_copy_code).performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        await { start.isShown }
        assertTrue(start.isShown)
        assertNull(shadowOf(app).nextStartedService)
        start.performClick()
        await { shadowOf(app).peekNextStartedService() != null }
        assertBridgeCommand(checkNotNull(shadowOf(app).nextStartedService))
        Link.show(R.string.active, true)
        assertFalse(start.isShown)
        start.performClick()
        assertNull(shadowOf(app).nextStartedService)
        controller.pause().stop().destroy()
    }

    @Test fun permissionResultCannotStartTheBridgeForANewSession() {
        store.setProviderAllowed(true)
        installTermux(app, grant = false)
        RelaySettings(app).autoStart = true
        checkNotNull((app as AppRoutePlatform).vpnProvider).pairingCode()
        val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        val screen = controller.get()
        await { screen.findViewById<View>(R.id.vpn_start_bridge).isShown }
        screen.findViewById<View>(R.id.vpn_start_bridge).performClick()
        val request = shadowOf(screen).lastRequestedPermission
        assertEquals(listOf(TermuxRelay.PERMISSION), request.requestedPermissions.toList())
        controller.pause()
        Link.show(R.string.active, true)
        Link.show(R.string.idle)
        shadowOf(app).grantPermissions(TermuxRelay.PERMISSION)
        screen.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        controller.resume()
        assertNull(shadowOf(app).nextStartedService)
        controller.pause().stop().destroy()
    }
}
