package io.github.gys0821.wgni

import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.NEARBY_WIFI_DEVICES
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.location.LocationManager
import android.net.wifi.aware.WifiAwareManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateUtils
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import java.time.Duration
import javax.crypto.KeyGenerator
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TransportTestApplication::class)
class TimerUiTest {
    private val app = RuntimeEnvironment.getApplication()
    private val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
    private val activity = controller.get()
    private lateinit var codes: FixedCodes
    private val controls = activity.findViewById<View>(R.id.timer_controls)
    private val enabled = activity.findViewById<CheckBox>(R.id.timer_enabled)
    private val auto = activity.findViewById<CheckBox>(R.id.timer_auto_start)
    private val timer get() = ReflectionHelpers.getField<TimerControls>(activity, "timer")
    private val minutes = activity.findViewById<EditText>(R.id.timer_minutes)
    private val pin = activity.findViewById<EditText>(R.id.timer_pin)
    private val timing = activity.findViewById<TextView>(R.id.link_timing)
    private val main get() = shadowOf(Looper.getMainLooper())
    private fun tap(id: Int) = activity.findViewById<View>(id).performClick()

    @Before fun prepareProvider() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        shadowOf(requireNotNull(app.getSystemService(WifiAwareManager::class.java))).setAvailable(true)
        if (Build.VERSION.SDK_INT >= 33) shadowOf(app).grantPermissions(NEARBY_WIFI_DEVICES)
        else {
            shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
            shadowOf(requireNotNull(app.getSystemService(LocationManager::class.java))).setLocationEnabled(true)
        }
        val key = KeyGenerator.getInstance("AES").generateKey()
        codes = FixedCodes(app) { key }
        codes.save(true, PairCode.generate())
        ReflectionHelpers.setField(activity, "codes", codes)
        Link.show(R.string.idle)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
    }

    @After fun reset() {
        controller.pause().stop().destroy()
        Link.listener = null
        Link.show(R.string.idle)
    }

    @Test fun onlyProviderOffersTimerAndDefaultsToUnlimited() {
        assertEquals(View.VISIBLE, controls.visibility)
        assertFalse(enabled.isChecked)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.timer_fields).visibility)
        tap(R.id.receiver)
        assertEquals(View.GONE, controls.visibility)
        tap(R.id.provider)
        tap(R.id.toggle)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertFalse(intent.hasExtra(ShareTimer.MINUTES))
        assertFalse(intent.hasExtra("relayPin"))
    }

    @Test fun idleTimerAndRelayOpenIndependentlyAndKeepTheirInputs() {
        enabled.performClick()
        assertTrue(minutes.isShown)
        assertFalse(pin.isShown)
        tap(R.id.quick_30)
        tap(R.id.timer_setup_toggle)
        assertTrue(pin.isShown)
        pin.setText("00123456")
        enabled.performClick()
        assertFalse(minutes.isShown)
        assertTrue(pin.isShown)
        enabled.performClick()
        tap(R.id.timer_setup_toggle)
        assertFalse(pin.isShown)
        assertTrue(minutes.isShown)
        assertEquals("30", minutes.text.toString())
        assertEquals("00123456", pin.text.toString())
        assertFalse(codes.hasPin())
    }

    @Test @Config(sdk = [30, 35], qualifiers = "ko-rKR")
    fun idleTimerInputsStayAboveRelayEvenOnNarrowScreens() {
        tap(R.id.timer_setup_toggle)
        enabled.performClick()
        val group = controls as ViewGroup
        val header = activity.findViewById<View>(R.id.timer_setup_toggle)
        fun bounds(view: View) = Rect().also {
            assertTrue(view.isShown)
            view.getDrawingRect(it)
            group.offsetDescendantRectToMyCoords(view, it)
            assertFalse(it.isEmpty)
        }
        for (widthDp in listOf(280, 560)) {
            val width = (widthDp * activity.resources.displayMetrics.density).toInt()
            group.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            group.layout(0, 0, width, group.measuredHeight)
            val preset = bounds(activity.findViewById(R.id.quick_15))
            assertTrue(bounds(enabled).bottom <= preset.top)
            assertTrue(preset.bottom <= bounds(minutes).top)
            assertTrue("Relay header must follow the minutes input", bounds(minutes).bottom <= bounds(header).top)
            assertTrue(bounds(header).bottom <= bounds(pin).top)
        }
    }

    @Test fun relayPanelShowsOnlyTheCurrentCommandAndRequiredSetup() {
        val command = activity.findViewById<TextView>(R.id.timer_setup_command)
        val title = activity.findViewById<TextView>(R.id.timer_command_title)
        val python = activity.findViewById<View>(R.id.timer_python)
        val warning = activity.findViewById<View>(R.id.timer_auto_warning)
        assertFalse(command.isShown)
        tap(R.id.timer_setup_toggle)
        assertEquals("bash ~/wgni-0.7.0/relay.sh", command.text.toString())
        assertEquals(app.getString(R.string.timer_before_sharing), title.text)
        assertFalse(python.isShown)
        assertFalse(warning.isShown)
        pin.setText("00123456")
        assertEquals("bash ~/wgni-0.7.0/relay.sh --managed", command.text.toString())
        assertTrue(python.isShown)
        pin.text.clear()
        assertEquals(app.getString(R.string.timer_command), command.text.toString())
        assertFalse(python.isShown)
        enabled.performClick()
        assertEquals(app.getString(R.string.timer_managed_command), command.text.toString())
        assertTrue(python.isShown)
        if (BuildConfig.APP_ROUTES) {
            auto.performClick()
            assertEquals(app.getString(R.string.timer_setup_once), title.text)
            assertEquals(app.getString(R.string.timer_auto_command), command.text.toString())
            assertTrue(warning.isShown)
            assertTrue(python.isShown)
        }
        tap(R.id.receiver)
        assertFalse(command.isShown)
        assertFalse(warning.isShown)
        assertFalse(python.isShown)
    }

    @Test fun automaticLaunchRequiresExplicitConsentEvenWithConfirmedManagedPin() {
        val settings = RelaySettings(app)
        codes.savePin("00012345")
        settings.confirmed(0)
        tap(R.id.timer_setup_toggle)
        val command = activity.findViewById<TextView>(R.id.timer_setup_command)
        val warning = activity.findViewById<TextView>(R.id.timer_auto_warning)
        assertEquals(BuildConfig.APP_ROUTES, auto.isShown)
        assertFalse(auto.isChecked)
        assertFalse(settings.autoStart)
        assertFalse(warning.isShown)
        assertEquals(app.getString(R.string.timer_managed_command), command.text.toString())
        val manual = Intent()
        assertTrue(timer.prepare(manual))
        assertEquals(0, manual.getIntExtra(ShareTimer.MINUTES, -1))
        assertFalse(manual.hasExtra(TermuxRelay.AUTO))
        if (!BuildConfig.APP_ROUTES) {
            settings.autoStart = true
            assertFalse(settings.autoStart)
            return
        }

        auto.performClick()
        assertTrue(RelaySettings(app).autoStart)
        assertTrue(warning.isShown)
        assertTrue(warning.text.contains("allow-external-apps=true"))
        assertEquals("bash ~/wgni-0.7.0/relay.sh --setup-auto", command.text.toString())
        assertTrue(timer.autoStart)
        assertFalse(activity.findViewById<View>(R.id.timer_python).isShown)
        assertNull(shadowOf(app).nextStartedService)
        val automatic = Intent()
        assertTrue(timer.prepare(automatic))
        assertEquals(0, automatic.getIntExtra(ShareTimer.MINUTES, -1))
        assertTrue(automatic.getBooleanExtra(TermuxRelay.AUTO, false))
        assertEquals(setOf(ShareTimer.MINUTES, TermuxRelay.AUTO), automatic.extras?.keySet())
        assertEquals("00012345", codes.readPin())
        assertNull(ShadowAlertDialog.getLatestAlertDialog())

        auto.performClick()
        assertFalse(settings.autoStart)
        assertTrue(settings.verified)
        assertEquals(app.getString(R.string.timer_managed_command), command.text.toString())
        val restored = Intent()
        assertTrue(timer.prepare(restored))
        assertFalse(restored.hasExtra(TermuxRelay.AUTO))
        assertEquals(0, restored.getIntExtra(ShareTimer.MINUTES, -1))
    }

    @Test fun autoRequiresPinAndAlarmBeforePreparingAndRegularModeClearsConsent() {
        if (!BuildConfig.APP_ROUTES) return
        tap(R.id.timer_setup_toggle)
        auto.performClick()
        assertTrue(timer.selected)
        val missing = Intent()
        assertFalse(timer.prepare(missing))
        assertFalse(missing.hasExtra(TermuxRelay.AUTO))
        assertNotNull(pin.error)
        enabled.performClick()
        minutes.setText("45")
        pin.setText("00123456")
        val denied = Intent()
        assertFalse(timer.prepare(denied))
        assertFalse(denied.hasExtra(TermuxRelay.AUTO))
        ShadowAlertDialog.getLatestAlertDialog().dismiss()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val timed = Intent()
        assertTrue(timer.prepare(timed))
        assertEquals(45, timed.getIntExtra(ShareTimer.MINUTES, -1))
        assertTrue(timed.getBooleanExtra(TermuxRelay.AUTO, false))
        assertEquals("00123456", codes.readPin())
        tap(R.id.timer_mode)
        assertFalse(RelaySettings(app).autoStart)
        assertFalse(auto.isChecked)
        assertFalse(timer.selected)
        assertTrue(codes.hasPin())
        tap(R.id.toggle)
        val regular = requireNotNull(shadowOf(app).nextStartedService)
        assertFalse(regular.hasExtra(ShareTimer.MINUTES))
        assertFalse(regular.hasExtra(TermuxRelay.AUTO))
    }

    @Test fun automaticLaunchErrorsReopenSetupWithoutSwitchingToManual() {
        if (!BuildConfig.APP_ROUTES) return
        val settings = RelaySettings(app)
        codes.savePin("00765432")
        settings.confirmed(0)
        tap(R.id.timer_setup_toggle)
        auto.performClick()
        tap(R.id.timer_setup_toggle)
        for (message in listOf(R.string.termux_permission, R.string.termux_unavailable,
                R.string.termux_launch_failed, R.string.termux_timeout, R.string.termux_busy)) {
            Link.show(R.string.timer_starting, true)
            assertFalse(auto.isShown)
            Link.show(message)
            assertTrue(auto.isShown)
            assertTrue(auto.isChecked)
            assertTrue(activity.findViewById<View>(R.id.timer_auto_warning).isShown)
            assertTrue(pin.isShown)
            val retry = Intent()
            assertTrue(timer.prepare(retry))
            assertTrue(retry.getBooleanExtra(TermuxRelay.AUTO, false))
        }
        tap(R.id.timer_forget)
        assertFalse(timer.prepare(Intent()))
        assertTrue(settings.autoStart)
        assertNull(shadowOf(app).nextStartedService)
    }

    private fun requestAutomaticStart() {
        tap(R.id.timer_setup_toggle)
        auto.performClick()
        pin.setText("00123456")
        tap(R.id.toggle)
    }

    @Test fun automaticPermissionIsOnlyForAAndGrantResumesTheOriginalStartOnce() {
        if (!BuildConfig.APP_ROUTES) return
        installTermux(app, grant = false)
        requestAutomaticStart()
        val permission = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(TermuxRelay.PERMISSION), permission.requestedPermissions.toList())
        assertNull(shadowOf(app).nextStartedService)
        assertTrue(pin.text.isEmpty())
        assertEquals("00123456", codes.readPin())
        shadowOf(app).grantPermissions(TermuxRelay.PERMISSION)
        repeat(2) {
            activity.onRequestPermissionsResult(permission.requestCode, permission.requestedPermissions,
                intArrayOf(PackageManager.PERMISSION_GRANTED))
        }
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals(LinkService::class.java.name, intent.component?.className)
        assertTrue(intent.getBooleanExtra("host", false))
        assertTrue(intent.getBooleanExtra(TermuxRelay.AUTO, false))
        assertEquals(0, intent.getIntExtra(ShareTimer.MINUTES, -1))
        assertFalse(intent.hasExtra("relayPin"))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun automaticPermissionDenialCannotDowngradeToUnmanagedSharing() {
        if (!BuildConfig.APP_ROUTES) return
        installTermux(app, grant = false)
        requestAutomaticStart()
        val permission = shadowOf(activity).lastRequestedPermission
        activity.onRequestPermissionsResult(permission.requestCode, permission.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED))
        assertEquals(R.string.termux_permission, Link.message)
        assertTrue(RelaySettings(app).autoStart)
        assertNull(shadowOf(app).nextStartedService)
        assertTrue(auto.isShown)
    }

    @Test fun termuxPermissionDoesNotSkipProviderVpnConsent() {
        if (!BuildConfig.APP_ROUTES) return
        installTermux(app, grant = false)
        AppRouteStore(app).setProviderAllowed(true)
        requestAutomaticStart()
        val permission = shadowOf(activity).lastRequestedPermission
        shadowOf(app).grantPermissions(TermuxRelay.PERMISSION)
        activity.onRequestPermissionsResult(permission.requestCode, permission.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        val consent = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(consent.isShowing)
        assertNull(shadowOf(app).nextStartedService)
        consent.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        main.idle()
        assertNull(shadowOf(app).nextStartedService)
        assertNull(Link.provider)
        tap(R.id.toggle)
        val retry = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertNotSame(consent, retry)
        retry.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        val start = requireNotNull(shadowOf(app).nextStartedService)
        assertTrue(start.getBooleanExtra(TermuxRelay.AUTO, false))
        assertEquals(0L, start.getLongExtra("appRouteVpnHandle", -1L))
        assertFalse(start.getBooleanExtra("appRouteAutoReapprove", false))
    }

    @Test fun stalePermissionGrantCannotStartAfterSwitchToReceiver() {
        if (!BuildConfig.APP_ROUTES) return
        installTermux(app, grant = false)
        requestAutomaticStart()
        val permission = shadowOf(activity).lastRequestedPermission
        tap(R.id.receiver)
        shadowOf(app).grantPermissions(TermuxRelay.PERMISSION)
        activity.onRequestPermissionsResult(permission.requestCode, permission.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun missingTermuxOrWrongServicePermissionDoesNotStartAnyService() {
        if (!BuildConfig.APP_ROUTES) return
        requestAutomaticStart()
        assertEquals(R.string.termux_unavailable, Link.message)
        assertNull(shadowOf(app).nextStartedService)
        installTermux(app)
        val pm = shadowOf(app.packageManager)
        val info = pm.addServiceIfNotPresent(termuxComponent)
        info.permission = null
        pm.addOrUpdateService(info)
        tap(R.id.toggle)
        assertEquals(R.string.termux_unavailable, Link.message)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun firstUnlimitedPairingAndRetryNeverDowngradeToRegularSharing() {
        tap(R.id.timer_setup_toggle)
        assertTrue(pin.isShown)
        pin.setText("00345678")
        tap(R.id.toggle)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals(0, intent.getIntExtra(ShareTimer.MINUTES, -1))
        assertFalse(intent.hasExtra("relayPin"))
        val settings = RelaySettings(app)
        assertTrue(settings.requested)
        assertFalse(settings.verified)
        assertEquals("00345678", codes.readPin())
        assertTrue(pin.text.isEmpty())
        Link.show(R.string.timer_starting, true)
        Link.show(R.string.timer_relay_error)
        assertTrue(pin.isShown)
        tap(R.id.toggle)
        val retry = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals(0, retry.getIntExtra(ShareTimer.MINUTES, -1))
        assertFalse(settings.verified)
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun confirmedDurationAndModeAreIndependentAcrossLaunchesAndStops() {
        val settings = RelaySettings(app)
        codes.savePin("00123456")
        settings.confirmed(30)
        val next = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val ui = next.get()
            ReflectionHelpers.setField(ui, "codes", codes)
            Link.show(R.string.idle)
            val timer = ui.findViewById<CheckBox>(R.id.timer_enabled)
            assertTrue(timer.isChecked)
            assertEquals("30", ui.findViewById<EditText>(R.id.timer_minutes).text.toString())
            assertFalse(ui.findViewById<View>(R.id.timer_pin).isShown)
            timer.performClick()
            ui.findViewById<View>(R.id.toggle).performClick()
            val intent = requireNotNull(shadowOf(app).nextStartedService)
            assertEquals(0, intent.getIntExtra(ShareTimer.MINUTES, -1))
            assertEquals(30, settings.minutes)
            settings.confirmed(0)
            Link.changeTimer = {}
            Link.show(R.string.fixed_waiting, true)
            settings.confirmed(15)
            Link.changeTimer = null
            Link.listener?.invoke()
            Link.show(R.string.idle)
            assertTrue(timer.isChecked)
            assertEquals("15", ui.findViewById<EditText>(R.id.timer_minutes).text.toString())
            ui.findViewById<View>(R.id.timer_setup_toggle).performClick()
            ui.findViewById<View>(R.id.timer_mode).performClick()
            assertFalse(timer.isChecked)
            assertFalse(settings.requested)
            assertTrue(codes.hasPin())
            ui.findViewById<View>(R.id.toggle).performClick()
            assertFalse(requireNotNull(shadowOf(app).nextStartedService).hasExtra(ShareTimer.MINUTES))
        } finally {
            next.pause().stop().destroy()
        }
    }

    @Test fun legacyPinNeedsOptInAndMissingManagedPinBlocksUntilExplicitOptOut() {
        codes.savePin("00456789")
        Link.show(R.string.idle)
        tap(R.id.toggle)
        assertFalse(requireNotNull(shadowOf(app).nextStartedService).hasExtra(ShareTimer.MINUTES))
        Link.show(R.string.idle)
        tap(R.id.timer_setup_toggle)
        tap(R.id.timer_mode)
        assertTrue(RelaySettings(app).requested)
        codes.forgetPin()
        Link.show(R.string.idle)
        tap(R.id.toggle)
        assertNotNull(pin.error)
        assertNull(shadowOf(app).nextStartedService)
        tap(R.id.timer_mode)
        tap(R.id.toggle)
        assertFalse(requireNotNull(shadowOf(app).nextStartedService).hasExtra(ShareTimer.MINUTES))
    }

    @Test fun switchingToReceiverClearsPinAndIgnoresTimer() {
        ShadowVpnService.setPrepareResult(null)
        codes.save(false, PairCode.generate())
        enabled.performClick()
        tap(R.id.timer_setup_toggle)
        if (BuildConfig.APP_ROUTES) auto.performClick()
        minutes.setText("30")
        pin.setText("12345678")
        tap(R.id.receiver)
        assertEquals(View.GONE, controls.visibility)
        assertTrue(pin.text.isEmpty())
        tap(R.id.toggle)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertFalse(intent.getBooleanExtra("host", true))
        assertFalse(intent.hasExtra("code"))
        assertFalse(intent.hasExtra(ShareTimer.MINUTES))
        assertFalse(intent.hasExtra(TermuxRelay.AUTO))
        assertFalse(intent.hasExtra("relayPin"))
    }

    @Test @Config(sdk = [30, 35])
    fun relayPinLimitsTypingAndPasteWithoutLosingLeadingZeros() {
        tap(R.id.timer_setup_toggle)
        val counter = activity.findViewById<TextView>(R.id.timer_pin_count)
        assertTrue(counter.isShown)
        assertEquals("0/8", counter.text)
        pin.text.append("001")
        pin.text.append("x")
        assertEquals("3/8", counter.text)
        pin.text.append("234567")
        assertEquals("001", pin.text.toString())
        pin.text.append("23456")
        pin.text.append("7")
        assertEquals("00123456", pin.text.toString())
        assertEquals("8/8", counter.text)
        assertNotNull(counter.compoundDrawablesRelative[0])
        pin.text.replace(2, 4, "789")
        assertEquals("00123456", pin.text.toString())
        pin.text.delete(2, 4)
        assertEquals("6/8", counter.text)
        assertNull(counter.compoundDrawablesRelative[0])
        pin.text.insert(2, "78")
        assertEquals("00783456", pin.text.toString())
        assertEquals("8/8", counter.text)
        timer.clearPin()
        assertEquals("0/8", counter.text)
        assertFalse(codes.hasPin())
    }

    @Test @Config(sdk = [30, 35])
    fun rejectedPinPasteCannotStartRegularSharingOrFallBackToOldCredentials() {
        tap(R.id.timer_setup_toggle)
        val clipboard = requireNotNull(activity.getSystemService(ClipboardManager::class.java))
        fun paste(value: String) {
            pin.requestFocus()
            pin.selectAll()
            clipboard.setPrimaryClip(ClipData.newPlainText("PIN", value))
            assertTrue(pin.onTextContextMenuItem(android.R.id.paste))
        }
        fun reject() {
            paste("001234567")
            assertTrue(timer.selected)
            tap(R.id.toggle)
            assertNull(shadowOf(app).nextStartedService)
            assertNotNull(pin.error)
        }
        reject()
        assertTrue(pin.text.isEmpty())
        tap(R.id.timer_mode)
        assertFalse(timer.selected)
        codes.savePin("12345678")
        RelaySettings(app).confirmed(0)
        tap(R.id.timer_setup_toggle)
        reject()
        assertEquals("12345678", codes.readPin())
        paste("00001234")
        reject()
        assertEquals("00001234", pin.text.toString())
        assertEquals("12345678", codes.readPin())
        paste("00005678")
        tap(R.id.toggle)
        assertNotNull(shadowOf(app).nextStartedService)
        assertEquals("00005678", codes.readPin())
    }

    @Test fun invalidDurationOrPinNeverStartsSharing() {
        enabled.performClick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.timer_fields).visibility)
        for (duration in listOf("", "0", "1441", "99999999999")) {
            minutes.setText(duration)
            tap(R.id.toggle)
            assertEquals(app.getString(R.string.timer_duration_invalid), minutes.error.toString())
            assertNull(shadowOf(app).nextStartedService)
        }
        minutes.setText("1")
        assertFalse(pin.isShown)
        for (entry in listOf("", "1234567", "123456789")) {
            pin.setText(entry)
            tap(R.id.toggle)
            assertTrue(pin.isShown)
            assertEquals(app.getString(R.string.timer_pin_invalid), pin.error.toString())
            assertNull(shadowOf(app).nextStartedService)
        }
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test @Config(sdk = [30, 35])
    fun timerRequiresExactAlarmAccessOnNewerAndroidAndPreservesLeadingZeros() {
        enabled.performClick()
        minutes.setText("1440")
        tap(R.id.timer_setup_toggle)
        pin.setText("00123456")
        tap(R.id.toggle)
        if (Build.VERSION.SDK_INT >= 31) {
            assertNull(shadowOf(app).nextStartedService)
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            main.idle()
            val settings = requireNotNull(shadowOf(app).nextStartedActivity)
            assertEquals(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, settings.action)
            assertEquals("package:${app.packageName}", settings.dataString)
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            assertNull(shadowOf(app).nextStartedService)
            tap(R.id.toggle)
        }
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertTrue(intent.getBooleanExtra("host", false))
        assertFalse(intent.hasExtra("fixed"))
        assertEquals(1440, intent.getIntExtra(ShareTimer.MINUTES, 0))
        assertFalse(intent.hasExtra("relayPin"))
        assertEquals("00123456", codes.readPin())
        assertFalse(intent.hasExtra("code"))
        assertFalse(pin.isSaveEnabled)
        assertTrue(pin.text.isEmpty())
    }

    @Test fun savedPinCanBeReusedReplacedAndForgottenWithoutTouchingFixedCode() {
        val fixed = codes.read(true)
        codes.savePin("00900001")
        val stored = app.noBackupFilesDir.resolve("relay.pin").readBytes()
        assertFalse(stored.decodeToString().contains("00900001"))
        tap(R.id.timer_setup_toggle)
        val command = activity.findViewById<TextView>(R.id.timer_setup_command)
        assertEquals("bash ~/wgni-0.7.0/relay.sh --regular", command.text.toString())
        tap(R.id.timer_mode)
        tap(R.id.timer_setup_toggle)
        assertEquals(app.getString(R.string.timer_managed_command), command.text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.timer_duration_fields).visibility)
        assertEquals(app.getString(R.string.timer_pin_saved), pin.hint)
        assertTrue(pin.text.isEmpty())
        tap(R.id.toggle)
        val unlimited = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals(0, unlimited.getIntExtra(ShareTimer.MINUTES, -1))
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals("00900001", codes.readPin())
        pin.setText("00123456")
        tap(R.id.toggle)
        assertNotNull(shadowOf(app).nextStartedService)
        assertEquals("00123456", codes.readPin())
        tap(R.id.timer_forget)
        assertFalse(codes.hasPin())
        assertEquals(fixed, codes.read(true))
        tap(R.id.toggle)
        assertNull(shadowOf(app).nextStartedService)
        assertNotNull(pin.error)
    }

    @Test fun liveControlsValidateChangesAndAllowCancellationEvenWithInvalidInput() {
        val changes = mutableListOf<Int>()
        Link.changeTimer = { changes.add(it) }
        Link.show(R.string.fixed_waiting, true)
        val apply = activity.findViewById<TextView>(R.id.timer_apply)
        val disable = activity.findViewById<TextView>(R.id.timer_disable)
        assertEquals(View.VISIBLE, controls.visibility)
        assertFalse(pin.isShown)
        assertEquals(View.GONE, disable.visibility)
        val status = activity.findViewById<View>(R.id.timer_status)
        assertFalse(status.isShown)
        assertEquals(app.getString(R.string.timer_duration_live),
            activity.findViewById<TextView>(R.id.timer_duration_label).text)
        assertEquals(app.getString(R.string.timer_start), apply.text)
        minutes.setText("25")
        apply.performClick()
        assertTrue(changes.isEmpty())
        assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing)
        ShadowAlertDialog.getLatestAlertDialog().dismiss()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        apply.performClick()
        Link.deadlineMs = SystemClock.elapsedRealtime() + 25 * 60_000L
        Link.show(R.string.active, true)
        assertEquals(View.VISIBLE, disable.visibility)
        assertEquals(app.getString(R.string.timer_apply), apply.text)
        minutes.setText("120")
        apply.performClick()
        Link.timerPending = true
        Link.listener?.invoke()
        assertTrue(status.isShown)
        assertFalse(disable.isEnabled)
        assertFalse(apply.isEnabled)
        Link.timerPending = false
        Link.listener?.invoke()
        assertFalse(status.isShown)
        minutes.setText("1441")
        apply.performClick()
        assertNotNull(minutes.error)
        disable.performClick()
        assertEquals(listOf(25, 120, 0), changes)
        Link.deadlineMs = null
        Link.listener?.invoke()
        assertEquals(View.GONE, disable.visibility)
        assertFalse(timing.text.contains("Sharing ends"))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun presetsSetDurationWithoutChangingTheLiveDeadlineUntilApplied() {
        val changes = mutableListOf<Int>()
        val deadline = SystemClock.elapsedRealtime() + 60_000L
        Link.deadlineMs = deadline
        Link.changeTimer = { changes.add(it) }
        Link.show(R.string.fixed_waiting, true)
        for ((id, duration) in listOf(R.id.quick_15 to 15, R.id.quick_30 to 30, R.id.quick_60 to 60)) {
            tap(id)
            assertEquals(duration.toString(), minutes.text.toString())
            assertTrue(activity.findViewById<View>(id).isSelected)
            assertTrue(changes.isEmpty())
            assertEquals(deadline, Link.deadlineMs)
        }
        minutes.setText("42")
        assertFalse(activity.findViewById<View>(R.id.quick_60).isSelected)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        tap(R.id.timer_apply)
        assertEquals(listOf(42), changes)
    }

    @Test fun countdownIncludesStandbyAndContinuesAcrossConnectionAndPause() {
        fun remaining(seconds: Long) = app.getString(R.string.timer_remaining, DateUtils.formatElapsedTime(seconds))
        Link.deadlineMs = SystemClock.elapsedRealtime() + 60_000
        Link.show(R.string.fixed_waiting, true)
        assertEquals(View.GONE, controls.visibility)
        assertEquals(View.VISIBLE, timing.visibility)
        assertEquals(remaining(60), timing.text.toString())
        main.idleFor(Duration.ofSeconds(3))
        assertEquals(remaining(57), timing.text.toString())
        Link.show(R.string.active, true)
        val elapsed = app.getString(R.string.link_duration, DateUtils.formatElapsedTime(0))
        assertEquals(listOf(remaining(57), elapsed), timing.text.lines())
        controller.pause()
        main.idleFor(Duration.ofSeconds(5))
        controller.resume()
        Link.show(R.string.fixed_restarting, true)
        assertEquals(remaining(52), timing.text.toString())
        Link.show(R.string.idle)
        assertNull(Link.deadlineMs)
        assertEquals(View.GONE, timing.visibility)
        assertEquals(View.VISIBLE, controls.visibility)
    }
}
