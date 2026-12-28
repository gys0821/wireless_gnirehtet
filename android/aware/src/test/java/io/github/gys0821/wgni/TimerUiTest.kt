package io.github.gys0821.wgni

import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.NEARBY_WIFI_DEVICES
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.aware.WifiAwareManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateUtils
import android.view.View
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
        assertFalse(intent.hasExtra("relayPin"))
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
        for (entry in listOf("", "1234567", "123456789")) {
            pin.setText(entry)
            tap(R.id.toggle)
            assertEquals(app.getString(R.string.timer_pin_invalid), pin.error.toString())
            assertNull(shadowOf(app).nextStartedService)
        }
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test @Config(sdk = [30, 35])
    fun timerRequiresExactAlarmAccessOnNewerAndroidAndPreservesLeadingZeros() {
        enabled.performClick()
        minutes.setText("1440")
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
        tap(R.id.timer_mode)
        tap(R.id.timer_setup_toggle)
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
        assertFalse(disable.isEnabled)
        assertFalse(apply.isEnabled)
        Link.timerPending = false
        Link.listener?.invoke()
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
