package io.github.gys0821.wgni

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.aware.WifiAwareManager
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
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
@Config(sdk = [35])
class AppRouteSettingsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = app.getSharedPreferences("choices", 0)
    private val store = AppRouteStore(app)
    private val rule = AppRouteRule("net.test.mail", setOf("a".repeat(64)))
    private val saved = AppRouteSelection(true, listOf(rule))
    private val receiverKey = "receiver_app_routes_v2"

    private fun chooseDialogButton(button: Int) {
        ShadowAlertDialog.getLatestAlertDialog().getButton(button).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun reset() {
        Link.listener = null
        Link.show(R.string.idle)
        prefs.edit().clear().apply()
    }

    @Test fun bothRolesDefaultOffAndAChangesNeitherReceiverSettingsNorDns() {
        assertFalse(store.providerAllowed())
        assertNull(AppRouteResolver(app).resolve())
        prefs.edit().putString("dns_preset", "QUAD9").apply()
        assertTrue(store.save(saved))
        store.setProviderAllowed(true)
        val readBack = AppRouteStore(app)
        assertEquals(saved, readBack.read())
        assertTrue(readBack.providerAllowed())
        assertEquals("QUAD9", prefs.getString("dns_preset", null))
        val raw = requireNotNull(prefs.getString(receiverKey, null))
        assertTrue("android-vpn" in raw && "direct" in raw)
        assertFalse("uid" in raw || "epoch" in raw || "routeId" in raw)
        assertTrue(store.save(saved.copy(enabled = false)))
        assertNull(AppRouteResolver(app).resolve())
        assertTrue(store.providerAllowed())
    }

    @Test fun emptyOrCorruptPolicyNeverResolvesToAnImplicitDirectConnection() {
        assertThrows(IllegalStateException::class.java) { store.save(AppRouteSelection(true)) }
        store.save(saved)
        assertThrows(IllegalStateException::class.java) { AppRouteResolver(app).resolve() }
        val raw = requireNotNull(prefs.getString(receiverKey, null))
        for (value in listOf("", "{}", raw + "junk", raw.replace("direct", "missing"),
            raw.replace("android-vpn", "new-key"), raw.replace("a".repeat(64), "invalid"),
            raw.replace("\"version\":2", "\"version\":3"))) {
            prefs.edit().putString(receiverKey, value).apply()
            assertNull(store.readForDisplay())
            assertThrows(IllegalStateException::class.java) { AppRouteResolver(app).resolve() }
        }
        prefs.edit().putBoolean(receiverKey, false).apply()
        assertThrows(IllegalStateException::class.java) { AppRouteResolver(app).resolve() }
    }

    @Test fun sessionStartAndRecoveryPreventAllLateWrites() {
        store.save(saved)
        Link.reserveAppRoutes()
        assertFalse(store.save(AppRouteSelection()))
        for (status in listOf(R.string.connecting, R.string.active, R.string.recovering, R.string.direct_switching)) {
            Link.show(status, false)
            assertFalse(store.save(AppRouteSelection()))
            store.setProviderAllowed(true)
            assertFalse(store.providerAllowed())
        }
        assertEquals(saved, store.read())
        Link.show(R.string.idle)
        assertTrue(store.save(AppRouteSelection()))
    }

    @Test fun perAppVpnSettingsFollowBuildSupportAndRequireConfirmationBeforeSwitchingOff() {
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val controls = settings.get().findViewById<View>(R.id.app_route_settings)
        assertEquals(if (BuildConfig.APP_ROUTES) View.VISIBLE else View.GONE, controls.visibility)
        if (BuildConfig.APP_ROUTES) {
            controls.performClick()
            val intent = shadowOf(settings.get()).nextStartedActivity
            assertEquals(VpnSettingsActivity::class.java.name, intent.component?.className)
            settings.pause().stop()
            val panel = Robolectric.buildActivity(VpnSettingsActivity::class.java, intent).setup()
            val screen = panel.get()
            val allow = screen.findViewById<CheckBox>(R.id.app_routes_allow)
            val edit = screen.findViewById<Button>(R.id.app_routes_edit)
            assertTrue(allow.isShown)
            assertFalse(allow.isChecked)
            allow.performClick()
            assertTrue(store.providerAllowed())
            assertTrue(store.save(saved))
            screen.findViewById<View>(R.id.vpn_receiver_tab).performClick()
            assertTrue(edit.isShown)
            assertFalse(allow.isShown)
            Link.show(R.string.active, false)
            assertFalse(edit.isEnabled)
            assertFalse(allow.isEnabled)
            Link.updateAppVpn(false)
            val label = screen.findViewById<TextView>(R.id.app_routes_summary)
            assertTrue(screen.getString(R.string.app_routes_blocked) in label.text.toString())
            Link.updateAppVpn(true)
            assertTrue(screen.getString(R.string.app_routes_ready) in label.text.toString())
            Link.show(R.string.idle)
            assertTrue(edit.isEnabled)
            edit.performClick()
            assertEquals(AppRouteActivity::class.java.name, shadowOf(screen).nextStartedActivity.component?.className)
            val disable = screen.findViewById<Button>(R.id.app_routes_disable)
            disable.performClick()
            chooseDialogButton(AlertDialog.BUTTON_NEGATIVE)
            assertTrue(store.read().enabled)
            disable.performClick()
            chooseDialogButton(AlertDialog.BUTTON_POSITIVE)
            assertEquals(saved.copy(enabled = false), store.read())
            assertTrue(store.providerAllowed())
            panel.pause().stop().destroy()
            settings.restart().start().resume()
        }
        settings.pause().stop().destroy()
    }

    private fun prepareProvider() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        shadowOf(requireNotNull(app.getSystemService(WifiAwareManager::class.java))).setAvailable(true)
        shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES)
        prefs.edit().putString("provider_transport", "AWARE").apply()
        store.setProviderAllowed(true)
        val key = KeyGenerator.getInstance("AES").generateKey()
        FixedCodes(app) { key }.save(true, PairCode.generate())
    }

    @Test fun autoProviderRequiresConsentOnlyInThePerAppBuild() {
        prepareProvider()
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, false)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, false)
        }
        prefs.edit().putString("provider_transport", "AUTO").apply()
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val start = home.get().findViewById<Button>(R.id.toggle)
            assertTrue(start.isEnabled)
            start.performClick()
            if (BuildConfig.APP_ROUTES) {
                assertNull(shadowOf(app).nextStartedService)
                chooseDialogButton(AlertDialog.BUTTON_POSITIVE)
            }
            val request = shadowOf(app).nextStartedService
            assertEquals("AUTO", request.getStringExtra("transport"))
            assertEquals(BuildConfig.APP_ROUTES, request.hasExtra("appRouteVpnHandle"))
            assertFalse(request.hasExtra("appRouteAutoReapprove"))
        } finally {
            home.pause().stop().destroy()
        }
    }

    @Test fun providerPermissionIsScopedToTheVpnAtTheTimeOfThePrompt() {
        prepareProvider()
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        val start = home.get().findViewById<Button>(R.id.toggle)
        assertTrue(start.isEnabled)
        start.performClick()
        if (BuildConfig.APP_ROUTES) {
            assertNull(shadowOf(app).nextStartedService)
            assertNull(ShadowAlertDialog.getLatestAlertDialog().findViewById<CheckBox>(R.id.app_route_auto_reapprove))
            chooseDialogButton(AlertDialog.BUTTON_NEGATIVE)
            assertNull(shadowOf(app).nextStartedService)
            start.performClick()
            val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
            val path = requireNotNull(cm.activeNetwork)
            val caps = ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            shadowOf(cm).setNetworkCapabilities(path, caps)
            // A VPN appeared after the confirmation was shown. It has no grant.
            chooseDialogButton(AlertDialog.BUTTON_POSITIVE)
            val noVpn = shadowOf(app).nextStartedService
            assertEquals(0L, noVpn.getLongExtra("appRouteVpnHandle", -1L))
            assertFalse(noVpn.hasExtra("appRouteAutoReapprove"))
            Link.show(R.string.idle)
            start.performClick()
            chooseDialogButton(AlertDialog.BUTTON_POSITIVE)
            assertEquals(path.networkHandle, shadowOf(app).nextStartedService.getLongExtra("appRouteVpnHandle", -1L))
        } else assertFalse(shadowOf(app).nextStartedService.hasExtra("appRouteVpnHandle"))
        home.pause().stop().destroy()
    }

    @Test fun autoReapprovalIsPreselectedButRequiresConfirmationOfTheSameVpnForEachSession() {
        if (!BuildConfig.APP_ROUTES) return
        prepareProvider()
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        // The default Robolectric mobile network has handle 0 (no grant).
        @Suppress("DEPRECATION")
        val info = org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true)
        shadowOf(cm).setActiveNetworkInfo(info)
        val path = requireNotNull(cm.activeNetwork)
        assertNotEquals(0L, path.networkHandle)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(path, caps)
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        val start = home.get().findViewById<Button>(R.id.toggle)
        fun prompt(expected: Boolean = true): CheckBox {
            assertTrue(start.performClick())
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val auto = requireNotNull(dialog.findViewById<CheckBox>(R.id.app_route_auto_reapprove))
            assertEquals(expected, auto.isChecked)
            val hint = dialog.findViewById<TextView>(R.id.app_route_approval_hint)
            assertEquals(View.VISIBLE, hint.visibility)
            assertEquals(app.getString(if (expected) R.string.app_routes_auto_warning else R.string.vpn_manual_detail),
                hint.text)
            assertFalse(auto.isSaveEnabled)
            return auto
        }

        prompt().performClick()
        chooseDialogButton(AlertDialog.BUTTON_NEGATIVE)
        assertNull(shadowOf(app).nextStartedService)

        prompt().performClick()
        val manualPrompt = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(app.getString(R.string.vpn_manual_detail),
            manualPrompt.findViewById<TextView>(R.id.app_route_approval_hint).text)
        chooseDialogButton(AlertDialog.BUTTON_POSITIVE)
        val manual = shadowOf(app).nextStartedService
        assertEquals(path.networkHandle, manual.getLongExtra("appRouteVpnHandle", -1L))
        assertFalse(manual.hasExtra("appRouteAutoReapprove"))
        Link.show(R.string.idle)

        // The previous session override did not change the saved default.
        prompt()
        chooseDialogButton(AlertDialog.BUTTON_POSITIVE)
        val optedIn = shadowOf(app).nextStartedService
        assertEquals(path.networkHandle, optedIn.getLongExtra("appRouteVpnHandle", -1L))
        assertTrue(optedIn.getBooleanExtra("appRouteAutoReapprove", false))
        Link.show(R.string.idle)

        store.setAutomaticDefault(false)
        prompt(expected = false).performClick()
        chooseDialogButton(AlertDialog.BUTTON_POSITIVE)
        assertTrue(shadowOf(app).nextStartedService.getBooleanExtra("appRouteAutoReapprove", false))
        Link.show(R.string.idle)
        prompt(expected = false)
        chooseDialogButton(AlertDialog.BUTTON_POSITIVE)
        assertFalse(shadowOf(app).nextStartedService.hasExtra("appRouteAutoReapprove"))
        Link.show(R.string.idle)
        for (automatic in listOf(false, true)) {
            store.setAutomaticDefault(automatic)
            shadowOf(cm).setNetworkCapabilities(path, caps)
            prompt(expected = automatic)
            shadowOf(cm).setNetworkCapabilities(path, ShadowNetworkCapabilities.newInstance())
            chooseDialogButton(AlertDialog.BUTTON_POSITIVE)
            assertNull(shadowOf(app).nextStartedService)
        }
        home.pause().stop().destroy()
    }

    private fun waitUntil(condition: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(1000) {
            if (condition()) return
            Thread.sleep(5)
            main.idle()
        }
        fail("Picker worker timed out")
    }

    @Test fun distinctLaunchersSaveTogetherAndCancelDoesNotOverwriteThePolicy() {
        installRouteApp("net.test.music", 10201)
        installRouteApp("net.test.radio", 10202)
        val resolver = AppRouteResolver(app)
        val apps = resolver.choices()
        assertEquals(setOf("net.test.music", "net.test.radio"), apps.map { it.packageName }.toSet())
        assertEquals(2, apps.size)
        if (!BuildConfig.APP_ROUTES) {
            val edit = AppRouteDraft(apps, store.read())
            apps.forEach { edit.select(it, true) }
            assertTrue(store.save(edit.snapshot()))
        } else {
            val picker = Robolectric.buildActivity(AppRouteActivity::class.java).setup()
            val screen = picker.get()
            val list = screen.findViewById<ListView>(R.id.app_route_list)
            val save = screen.findViewById<Button>(R.id.app_route_save)
            val filter = screen.findViewById<EditText>(R.id.app_route_search)
            waitUntil { list.count == 2 }
            assertFalse(save.isEnabled)
            for (term in listOf("music", "RADIO")) {
                filter.setText(term)
                assertEquals(1, list.count)
                list.adapter.getView(0, null, list).performClick()
            }
            assertTrue(save.isEnabled)
            assertFalse(store.read().enabled)
            save.performClick()
            waitUntil { screen.isFinishing }
            picker.pause().stop().destroy()

            val reopened = Robolectric.buildActivity(AppRouteActivity::class.java).setup()
            val previous = reopened.get().findViewById<ListView>(R.id.app_route_list)
            waitUntil { previous.count == 2 }
            val box = previous.adapter.getView(0, null, previous) as CheckBox
            assertTrue(box.isChecked)
            box.performClick()
            reopened.get().findViewById<Button>(R.id.app_route_cancel).performClick()
            reopened.pause().stop().destroy()
        }
        val policy = requireNotNull(resolver.resolve())
        assertEquals("android-vpn", policy.keyFor(10201))
        assertEquals("android-vpn", policy.keyFor(10202))
        assertEquals("direct", policy.keyFor(10203))
    }
}

@Suppress("DEPRECATION")
internal fun installRouteApp(id: String, user: Int) {
    val app = RuntimeEnvironment.getApplication()
    val info = PackageInfo().apply {
        packageName = id
        applicationInfo = ApplicationInfo().apply {
            packageName = id
            uid = user
            nonLocalizedLabel = "Player"
        }
        signingInfo = SigningInfo().also {
            shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(1, 2, 3))))
        }
        activities = Array(2) { index ->
            ActivityInfo().apply {
                name = "$id.Launcher$index"
                packageName = id
            }
        }
    }
    val pm = shadowOf(app.packageManager)
    pm.installPackage(info)
    pm.setApplicationIcon(id, ColorDrawable(0xff123456.toInt()))
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    for (activity in info.activities.orEmpty()) {
        activity.applicationInfo = info.applicationInfo
        pm.addResolveInfoForIntent(launcher, ResolveInfo().apply { activityInfo = activity })
    }
}
