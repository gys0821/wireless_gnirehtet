package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.wifi.aware.WifiAwareManager
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowBluetoothAdapter
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransportUiTest {
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val controller = Robolectric.buildActivity(MainActivity::class.java)
    private val activity get() = controller.get()
    private val selector get() = activity.findViewById<Button>(R.id.transport_picker)
    private val toggle get() = activity.findViewById<Button>(R.id.toggle)
    private val state get() = activity.findViewById<TextView>(R.id.state).text
    private val visibilityStatus get() = activity.findViewById<TextView>(R.id.bt_visibility_status)

    @Before fun setUp() {
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        }
        shadowOf(adapter).apply {
            setState(BluetoothAdapter.STATE_ON)
            setIsLeCodedPhySupported(true)
            setIsLeExtendedAdvertisingSupported(true)
        }
        controller.setup()
    }

    @After fun reset() {
        controller.pause().stop().destroy()
        Link.listener = null
        Link.transport = Transport.AWARE
        Link.show(R.string.idle)
    }

    private fun select(transport: Transport) {
        selector.performClick()
        shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(transport.ordinal)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun visibilityRequest(): Intent {
        assertNull(shadowOf(app).nextStartedService)
        val request = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE, request.action)
        assertEquals(300, request.getIntExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 0))
        assertFalse(request.hasExtra("code"))
        return request
    }

    private fun enableAware() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        shadowOf(requireNotNull(app.getSystemService(WifiAwareManager::class.java))).setAvailable(true)
    }

    private fun permissionResult(vararg granted: String) {
        val prompt = shadowOf(activity).lastRequestedPermission
        val request = requireNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", request.action)
        shadowOf(app).grantPermissions(*granted)
        val results = prompt.requestedPermissions.map { app.checkSelfPermission(it) }.toIntArray()
        activity.onRequestPermissionsResult(prompt.requestCode, prompt.requestedPermissions, results)
    }

    @Test fun autoIsOnlyForProvidersAndChoicesSurviveChangingRoles() {
        assertEquals(app.getString(Transport.AUTO.label), selector.text)
        activity.findViewById<Button>(R.id.receiver).performClick()
        assertEquals(app.getString(Transport.AWARE.label), selector.text)
        selector.performClick()
        val choices = shadowOf(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(5, choices.items.size)
        choices.clickOnItem(Transport.CLASSIC.ordinal)
        activity.findViewById<Button>(R.id.provider).performClick()
        assertEquals(app.getString(Transport.AUTO.label), selector.text)
        select(Transport.CODED)
        activity.findViewById<Button>(R.id.receiver).performClick()
        assertEquals(app.getString(Transport.CLASSIC.label), selector.text)
        activity.findViewById<Button>(R.id.provider).performClick()
        assertEquals(app.getString(Transport.CODED.label), selector.text)
    }

    @Test fun iphoneModesAreReceiverOnlyAndNeverRequireCodedOrCompanion() {
        selector.performClick()
        val hostDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(4, shadowOf(hostDialog).items.size)
        hostDialog.dismiss()
        activity.findViewById<Button>(R.id.receiver).performClick()
        shadowOf(adapter).setIsLeCodedPhySupported(false)
        shadowOf(adapter).setIsLeExtendedAdvertisingSupported(false)
        enableAware()
        selector.performClick()
        val methods = shadowOf(ShadowAlertDialog.getLatestAlertDialog())
        methods.clickOnItem(3)
        assertEquals(app.getString(Transport.IOS_BLE.label), selector.text)
        assertNull(app.transportError(Transport.IOS_BLE, false))
        assertEquals(setOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN), app.setupPermissions(Transport.IOS_BLE, false))
        assertFalse(app.autoMethods(false).any { it.isIos })
        assertEquals(android.view.View.GONE, activity.findViewById<android.view.View>(R.id.modes).visibility)
        selector.performClick()
        shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(4)
        assertEquals(app.getString(Transport.IOS_AWARE.label), selector.text)
        assertEquals(setOf(NEARBY_WIFI_DEVICES), app.setupPermissions(Transport.IOS_AWARE, false))
    }

    @Test fun autoAsksForAvailableRadiosAndAcceptsOnlyAwareGrant() {
        enableAware()
        assertEquals(setOf(Transport.AWARE, Transport.CLASSIC, Transport.CODED), app.autoMethods(false))
        toggle.performClick()
        assertEquals(setOf(NEARBY_WIFI_DEVICES, BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN, POST_NOTIFICATIONS),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        permissionResult(NEARBY_WIFI_DEVICES)
        assertEquals(setOf(Transport.AWARE), app.autoMethods())
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals("AUTO", intent.getStringExtra("transport"))
        assertNull(shadowOf(activity).nextStartedActivity)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        assertEquals(setOf(Transport.AWARE), app.autoMethods(false))
    }

    @Test fun decliningVisibilityKeepsCodedOnBluetoothOnlyProvider() {
        toggle.performClick()
        assertEquals(setOf(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN, POST_NOTIFICATIONS),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        permissionResult(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        shadowOf(activity).receiveResult(visibilityRequest(), Activity.RESULT_CANCELED, null)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals("AUTO", intent.getStringExtra("transport"))
        assertTrue(intent.getBooleanExtra("skipClassic", false))
        assertFalse(intent.hasExtra("visibleSeconds"))
        assertTrue(ConnectionLog(app).entries().isEmpty())
    }

    @Test fun decliningVisibilityWithOnlyClassicStopsBeforeServiceStart() {
        shadowOf(adapter).setIsLeCodedPhySupported(false)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN)
        toggle.performClick()
        shadowOf(activity).receiveResult(visibilityRequest(), Activity.RESULT_CANCELED, null)
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(app.getString(R.string.bt_visibility), state)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        controller.pause().resume()
        assertFalse(toggle.isEnabled)
        assertEquals(app.getString(R.string.auto_unavailable), state)
    }

    @Test fun autoShowsOfferedMethodsAndKeepsVisibilityControlWhileActive() {
        val renew = activity.findViewById<Button>(R.id.bt_renew)
        val offered = activity.findViewById<TextView>(R.id.auto_methods)
        Link.transport = Transport.AUTO
        Link.offered = setOf(Transport.CLASSIC, Transport.CODED)
        Link.show(R.string.waiting, true, PairCode.generate())
        assertTrue(offered.isShown)
        assertTrue(offered.text.contains(app.getString(Transport.CLASSIC.label)))
        assertTrue(offered.text.contains(app.getString(Transport.CODED.label)))
        assertFalse(offered.text.contains(app.getString(Transport.AWARE.label)))
        assertTrue(renew.isShown)
        assertEquals(app.getString(R.string.bt_visibility_unknown), visibilityStatus.text)
        Link.show(R.string.switching, true)
        assertTrue(renew.isShown)
        Link.transport = Transport.CODED
        Link.classicVisible = true
        Link.classicVisibilityEstimated = true
        Link.show(R.string.active, true)
        assertTrue(renew.isShown)
        assertTrue(visibilityStatus.isShown)
        assertEquals(app.getString(R.string.bt_visibility_estimated), visibilityStatus.text)
        Link.classicVisibilityEstimated = false
        Link.listener?.invoke()
        assertEquals(app.getString(R.string.bt_visible), visibilityStatus.text)
        Link.classicVisible = false
        Link.listener?.invoke()
        assertEquals(app.getString(R.string.bt_hidden), visibilityStatus.text)
        Link.classicVisibilityEstimated = true
        Link.listener?.invoke()
        assertEquals(app.getString(R.string.bt_visibility_expired), visibilityStatus.text)
        assertTrue(offered.text.contains(app.getString(Transport.CLASSIC.label)))
        assertTrue(activity.findViewById<TextView>(R.id.transport).text.contains(app.getString(Transport.CODED.label)))
        Link.show(R.string.idle)
        assertNull(Link.classicVisible)
        assertFalse(visibilityStatus.isShown)
        assertEquals(app.getString(Transport.AUTO.label), selector.text)
        assertFalse(renew.isShown)
    }

    private fun selectSwitch() {
        val change = activity.findViewById<Button>(R.id.switch_transport)
        assertTrue(change.isShown)
        change.performClick()
        val choices = shadowOf(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(listOf(app.getString(Transport.AWARE.label), app.getString(Transport.CLASSIC.label)),
            choices.items.toList())
        choices.clickOnItem(1)
    }

    @Test fun standbyIntensityIsSeparateFromTheActiveMethodAndClassicCanBeRenewedDuringRecovery() {
        val methods = activity.findViewById<TextView>(R.id.auto_methods)
        val header = activity.findViewById<TextView>(R.id.transport)
        val renew = activity.findViewById<Button>(R.id.bt_renew)
        Link.transport = Transport.CODED
        Link.offered = setOf(Transport.CLASSIC)
        Link.standbyFast = false
        Link.show(R.string.active, true)
        assertTrue(methods.text.contains(app.getString(R.string.log_standby_low)))
        Link.standbyFast = true
        Link.listener?.invoke()
        assertTrue(methods.text.contains(app.getString(R.string.log_standby_fast)))
        assertFalse(methods.text.contains(app.getString(R.string.log_standby_low)))
        assertTrue(header.text.contains(app.getString(Transport.CODED.label)))
        Link.show(R.string.direct_recovery, true)
        assertTrue(renew.isShown)
        assertEquals(app.getString(R.string.direct_recovery_classic_help),
            activity.findViewById<TextView>(R.id.help).text)
        Link.show(R.string.idle)
        assertNull(Link.standbyFast)
        assertFalse(methods.isShown)
        assertFalse(renew.isShown)
    }

    @Test fun receiverCanChooseAnAlternateDuringRecoveryWithoutSavingAnUnconfirmedMethod() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE)
        val prefs = app.getSharedPreferences("choices", 0)
        val changes = mutableListOf<Transport>()
        Link.transport = Transport.AWARE
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { changes.add(it) }
        Link.show(R.string.active, false)
        Link.show(R.string.direct_recovery, false)
        assertEquals(app.getString(R.string.direct_recovery), state)
        assertTrue(activity.findViewById<TextView>(R.id.help).isShown)
        selectSwitch()
        assertTrue(changes.isEmpty())
        val question = visibilityRequest()
        controller.recreate()
        shadowOf(activity).receiveResult(question, Activity.RESULT_CANCELED, null)
        assertEquals(listOf(Transport.CLASSIC), changes)
        assertNull(shadowOf(activity).nextStartedActivity)
        Link.show(R.string.direct_switching, false)
        assertEquals(app.getString(R.string.direct_switching), state)
        assertFalse(activity.findViewById<Button>(R.id.switch_transport).isShown)
        Link.transport = Transport.CLASSIC
        Link.listener?.invoke()
        assertEquals("AWARE", prefs.getString("transport", null))
        Link.show(R.string.active, false)
        assertEquals("CLASSIC", prefs.getString("transport", null))
    }

    @Test @Config(qualifiers = "ko-rKR")
    fun cancelSwitchSurvivesRotationWithoutDisconnectingTheVpn() {
        var cancelled = 0
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { fail("The previous picker must stay hidden while switching") }
        Link.show(R.string.active, false)
        Link.cancelSwitch = {
            cancelled++
            Link.cancelSwitch = null
            Link.show(R.string.active, false)
        }
        Link.show(R.string.direct_switching, false)
        controller.recreate()
        val cancel = activity.findViewById<Button>(R.id.cancel_switch)
        val change = activity.findViewById<Button>(R.id.switch_transport)
        assertTrue(cancel.isShown)
        assertEquals("전환 취소", cancel.text)
        assertFalse(change.isShown)
        assertTrue(toggle.isShown)
        assertEquals(activity.getString(R.string.stop), toggle.text)
        assertEquals(0, cancelled)
        cancel.performClick()
        assertEquals(1, cancelled)
        assertEquals(false, Link.provider)
        assertEquals(R.string.active, Link.message)
        assertFalse(cancel.isShown)
        assertTrue(change.isShown)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun cancellationIsBoundToTheReceiverSessionAndDoesNotRequireAStatusChange() {
        val cancel = activity.findViewById<Button>(R.id.cancel_switch)
        Link.show(R.string.active, false)
        Link.cancelSwitch = { fail("The session has ended") }
        Link.listener?.invoke()
        assertTrue(cancel.isShown)
        Link.show(R.string.idle)
        assertNull(Link.cancelSwitch)
        assertFalse(cancel.isShown)
        Link.cancelSwitch = { fail("A provider cannot cancel a receiver switch") }
        Link.show(R.string.active, true)
        assertNull(Link.cancelSwitch)
        assertFalse(cancel.isShown)
        cancel.performClick()
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun liveSwitchRequiresGrantAndNeverReplacesTheRunningService() {
        val changes = mutableListOf<Transport>()
        Link.transport = Transport.AWARE
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { changes.add(it) }
        Link.show(R.string.active, false)
        selectSwitch()
        assertEquals(setOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        permissionResult()
        assertTrue(changes.isEmpty())
        assertEquals(R.string.active, Link.message)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun permittedSwitchPersistsOnlyAfterConnectionBecomesActive() {
        val changes = mutableListOf<Transport>()
        Link.transport = Transport.AWARE
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { changes.add(it) }
        Link.show(R.string.active, false)
        selectSwitch()
        permissionResult(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        assertEquals(listOf(Transport.CLASSIC), changes)
        assertNull(shadowOf(app).nextStartedService)
        val prefs = app.getSharedPreferences("choices", 0)
        Link.switchTransport = null
        Link.transport = Transport.CLASSIC
        Link.show(R.string.switching, false)
        assertEquals("AWARE", prefs.getString("transport", null))
        Link.show(R.string.active, false)
        assertEquals("CLASSIC", prefs.getString("transport", null))
    }

    @Test fun stalePermissionOrUnavailableMethodCannotSwitchAReceiver() {
        val changes = mutableListOf<Transport>()
        Link.transport = Transport.AWARE
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { changes.add(it) }
        Link.show(R.string.active, false)
        selectSwitch()
        Link.show(R.string.idle)
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { changes.add(it) }
        Link.show(R.string.active, false)
        permissionResult(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        assertTrue(changes.isEmpty())
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        selectSwitch()
        assertTrue(changes.isEmpty())
        assertEquals(R.string.active, Link.message)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun losingThePathDuringVisibilityConsentStillUsesTheSameReceiverSession() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE)
        Link.transport = Transport.AWARE
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { fail("Dropped path must not be used") }
        Link.show(R.string.active, false)
        selectSwitch()
        val question = visibilityRequest()
        val recovery = mutableListOf<Transport>()
        Link.switchTransport = { recovery.add(it) }
        Link.show(R.string.direct_recovery, false)
        shadowOf(activity).receiveResult(question, 120, null)
        assertEquals(listOf(Transport.CLASSIC), recovery)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun oldReceiverVisibilityResultCannotSwitchANewSession() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE)
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { fail("The old session has ended") }
        Link.show(R.string.active, false)
        selectSwitch()
        val question = visibilityRequest()
        Link.show(R.string.idle)
        Link.switchOptions = setOf(Transport.CLASSIC)
        Link.switchTransport = { fail("The new session did not request a switch") }
        Link.show(R.string.active, false)
        shadowOf(activity).receiveResult(question, 120, null)
        assertEquals(R.string.active, Link.message)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun providerCanStartLegacyClassicEvenIfItCannotScanForB() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        select(Transport.CLASSIC)
        toggle.performClick()
        assertTrue(BLUETOOTH_SCAN in shadowOf(activity).lastRequestedPermission.requestedPermissions)
        permissionResult()
        shadowOf(activity).receiveResult(visibilityRequest(), 120, null)
        assertEquals("CLASSIC", requireNotNull(shadowOf(app).nextStartedService).getStringExtra("transport"))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun classicProviderWaitsForVisibilityAndStartsOnceAfterRecreation() {
        assertEquals(app.getString(Transport.AUTO.label), selector.text)
        select(Transport.AWARE)
        assertFalse(toggle.isEnabled)
        select(Transport.CLASSIC)
        assertTrue(toggle.isEnabled)
        controller.recreate()
        assertEquals(app.getString(Transport.CLASSIC.label), selector.text)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN)
        toggle.performClick()
        val request = visibilityRequest()
        controller.recreate()
        shadowOf(activity).receiveResult(request, 300, null)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        shadowOf(activity).receiveResult(request, 300, null)
        assertNull(shadowOf(app).nextStartedService)
        assertEquals("CLASSIC", intent.getStringExtra("transport"))
        assertEquals(300, intent.getIntExtra("visibleSeconds", -1))
        assertFalse(intent.hasExtra("device"))
        assertNotNull(PairCode.parse(intent.getStringExtra("code").orEmpty()))
        Link.transport = Transport.CLASSIC
        Link.show(R.string.waiting, true)
        assertFalse(selector.isEnabled)
        Link.show(R.string.idle)
        assertTrue(selector.isEnabled)
    }

    @Test fun fixedProviderKeepsTimerAcrossVisibilityConfirmation() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val codes = FixedCodes(app) { key }
        codes.save(true, PairCode.generate())
        ReflectionHelpers.setField(activity, "codes", codes)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        select(Transport.CLASSIC)
        activity.findViewById<Button>(R.id.fixed).performClick()
        activity.findViewById<Button>(R.id.timer_managed).performClick()
        activity.findViewById<EditText>(R.id.timer_minutes).setText("30")
        activity.findViewById<EditText>(R.id.timer_pin).setText("00123456")
        toggle.performClick()
        val request = visibilityRequest()
        controller.recreate()
        shadowOf(activity).receiveResult(request, 120, null)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertTrue(intent.getBooleanExtra("fixed", false))
        assertEquals(120, intent.getIntExtra("visibleSeconds", -1))
        assertEquals(30, intent.getIntExtra(ShareTimer.MINUTES, -1))
        assertFalse(intent.hasExtra("code"))
        assertFalse(intent.hasExtra("relayPin"))
    }

    @Test fun classicProviderDecliningVisibilityLeavesSharingOff() {
        select(Transport.CLASSIC)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN)
        toggle.performClick()
        val request = visibilityRequest()
        shadowOf(activity).receiveResult(request, Activity.RESULT_CANCELED, null)
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(app.getString(R.string.bt_visibility), state)
        val failure = ConnectionLog(app).entries().single()
        assertEquals(LogEvent.FAILED, failure.event)
        assertEquals(Transport.CLASSIC, failure.transport)
        assertEquals(R.string.bt_visibility, failure.reason)
    }

    @Test fun alreadyDiscoverableProviderSkipsTheVisibilityRequest() {
        select(Transport.CLASSIC)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN)
        ReflectionHelpers.setField(shadowOf(adapter), "scanMode", BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        toggle.performClick()
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test fun oneTimeClassicVisibilityRenewalForwardsTheApprovedDurationOnceAcrossRecreation() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN)
        val results = mutableListOf<Int>()
        Link.transport = Transport.CLASSIC
        Link.visibilityResult = { seconds ->
            results.add(seconds)
            Link.classicVisible = seconds > 0
            Link.listener?.invoke()
        }
        Link.show(R.string.waiting, true, PairCode.generate())
        val renew = activity.findViewById<Button>(R.id.bt_renew)
        assertTrue(renew.isShown)
        renew.performClick()
        val request = visibilityRequest()
        controller.recreate()
        shadowOf(activity).receiveResult(request, 90, null)
        shadowOf(activity).receiveResult(request, 90, null)
        assertEquals(listOf(90), results)
        assertEquals(app.getString(R.string.bt_visible), visibilityStatus.text)
        assertEquals(R.string.waiting, Link.message)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun renewVisibilityDoesNotRestartOrStopAnExistingSession() {
        val renew = activity.findViewById<Button>(R.id.bt_renew)
        assertFalse(renew.isShown)
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, BLUETOOTH_SCAN)
        Link.transport = Transport.CLASSIC
        val results = mutableListOf<Int>()
        Link.visibilityResult = { results.add(it) }
        Link.show(R.string.fixed_waiting, true, fixed = true)
        assertTrue(renew.isShown)
        renew.performClick()
        shadowOf(activity).receiveResult(visibilityRequest(), Activity.RESULT_CANCELED, null)
        assertEquals(listOf(Activity.RESULT_CANCELED), results)
        assertEquals(R.string.fixed_waiting, Link.message)
        assertEquals(true, Link.provider)
        assertTrue(ConnectionLog(app).entries().isEmpty())
        renew.performClick()
        val request = visibilityRequest()
        Link.show(R.string.idle)
        assertNull(Link.visibilityResult)
        shadowOf(activity).receiveResult(request, 300, null)
        assertEquals(listOf(Activity.RESULT_CANCELED), results)
        assertNull(shadowOf(app).nextStartedService)
        assertNull(Link.provider)
        assertFalse(renew.isShown)
    }

    @Test fun awareControlPermissionIsOptionalForBothBluetoothReceivers() {
        enableAware()
        for (method in listOf(Transport.CLASSIC, Transport.CODED)) {
            assertTrue(NEARBY_WIFI_DEVICES in app.setupPermissions(method, false))
            assertTrue(NEARBY_WIFI_DEVICES in app.setupPermissions(method, true))
        }
        ShadowVpnService.setPrepareResult(null)
        activity.findViewById<Button>(R.id.receiver).performClick()
        select(Transport.CODED)
        activity.findViewById<EditText>(R.id.code).setText(PairCode.generate())
        toggle.performClick()
        permissionResult(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        assertEquals("CODED", requireNotNull(shadowOf(app).nextStartedService).getStringExtra("transport"))
        assertFalse(app.companionAvailable(false))
        app.getSharedPreferences("choices", 0).edit().putBoolean("bt_app_network", false).apply()
        assertFalse(NEARBY_WIFI_DEVICES in app.setupPermissions(Transport.CLASSIC, false))
        assertFalse(NEARBY_WIFI_DEVICES in app.setupPermissions(Transport.CODED, true))
    }

    @Test fun classicReceiverUsesOnlyTheCodeWithoutAPairedDeviceOrChooser() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        ShadowVpnService.setPrepareResult(null)
        activity.findViewById<Button>(R.id.receiver).performClick()
        select(Transport.CLASSIC)
        val code = PairCode.generate()
        activity.findViewById<EditText>(R.id.code).setText(code)
        toggle.performClick()
        assertTrue(BLUETOOTH_ADVERTISE in shadowOf(activity).lastRequestedPermission.requestedPermissions)
        permissionResult() // Optional advertising permission denied.
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals("CLASSIC", intent.getStringExtra("transport"))
        assertFalse(intent.hasExtra("device"))
        assertEquals(code, intent.getStringExtra("code"))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun startVisibleReceiver(): String {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        ShadowVpnService.setPrepareResult(null)
        activity.findViewById<Button>(R.id.receiver).performClick()
        select(Transport.CLASSIC)
        val code = PairCode.generate()
        activity.findViewById<EditText>(R.id.code).setText(code)
        toggle.performClick()
        return code
    }

    @Test fun receiverVisibilityIsOptionalAndTheOneTimeCodeSurvivesRotationInMemoryOnly() {
        shadowOf(app).grantPermissions(BLUETOOTH_ADVERTISE)
        val code = startVisibleReceiver()
        val question = visibilityRequest()
        controller.recreate()
        shadowOf(activity).receiveResult(question, Activity.RESULT_CANCELED, null)
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertFalse(intent.getBooleanExtra("host", true))
        assertEquals("CLASSIC", intent.getStringExtra("transport"))
        assertEquals(code, intent.getStringExtra("code"))
        assertFalse(intent.hasExtra("skipClassic"))
        shadowOf(activity).receiveResult(question, 90, null)
        assertNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun classicOnlyHardwareDoesNotRequestBleOrReverseVisibility() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, false)
        val code = startVisibleReceiver()
        assertEquals(code, requireNotNull(shadowOf(app).nextStartedService).getStringExtra("code"))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun alreadyVisibleReceiverStillNeedsAdvertisingPermissionForReverseBeacon() {
        ReflectionHelpers.setField(shadowOf(adapter), "scanMode", BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        val code = startVisibleReceiver()
        permissionResult(BLUETOOTH_ADVERTISE)
        assertEquals(code, requireNotNull(shadowOf(app).nextStartedService).getStringExtra("code"))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun alreadyVisibleReceiverStartsWithoutAPrompt() {
        shadowOf(app).grantPermissions(BLUETOOTH_ADVERTISE)
        ReflectionHelpers.setField(shadowOf(adapter), "scanMode", BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        val code = startVisibleReceiver()
        assertEquals(code, requireNotNull(shadowOf(app).nextStartedService).getStringExtra("code"))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun receiverApprovalIsIgnoredAfterChangingRoles() {
        shadowOf(app).grantPermissions(BLUETOOTH_ADVERTISE)
        startVisibleReceiver()
        val question = visibilityRequest()
        activity.findViewById<Button>(R.id.provider).performClick()
        shadowOf(activity).receiveResult(question, 90, null)
        assertNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test @Config(qualifiers = "ko-rKR")
    fun longRangeSessionShowsKoreanTransportRoleAndCodeMode() {
        select(Transport.CODED)
        assertEquals("장거리 블루투스 LE", selector.text)
        assertTrue(activity.findViewById<TextView>(R.id.transport_intro).text.contains("LE Coded PHY"))
        Link.transport = Transport.CODED
        Link.show(R.string.active, false, fixed = true)
        val header = activity.findViewById<TextView>(R.id.transport).text
        assertTrue(header.contains("장거리 블루투스 LE"))
        assertTrue(header.contains("수신 기기"))
        assertTrue(header.contains("고정 코드"))
        assertFalse(selector.isShown)
    }

    @Test fun longRangeRequiresCodedPhyAndExtendedAdvertisingWithoutFallback() {
        shadowOf(adapter).setIsLeCodedPhySupported(false)
        select(Transport.CODED)
        assertFalse(toggle.isEnabled)
        assertEquals(app.getString(R.string.coded_unsupported), state)
        shadowOf(adapter).setIsLeCodedPhySupported(true)
        shadowOf(adapter).setIsLeExtendedAdvertisingSupported(false)
        controller.pause().resume()
        assertFalse(toggle.isEnabled)
        shadowOf(adapter).setIsLeExtendedAdvertisingSupported(true)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        controller.pause().resume()
        assertEquals(app.getString(R.string.bt_disabled), state)
        assertFalse(toggle.isEnabled)
    }

    @Test fun longRangeAdvertisesOnlyOnAAndScansOnlyOnB() {
        select(Transport.CODED)
        assertTrue(toggle.isEnabled)
        toggle.performClick()
        assertEquals(setOf(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE, POST_NOTIFICATIONS),
            shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
        assertEquals(listOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN), Transport.CODED.permissions(false))
        assertEquals(listOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN), Transport.CLASSIC.permissions(false))
        assertEquals(listOf(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE), Transport.CLASSIC.permissions(true))
        assertEquals(listOf(NEARBY_WIFI_DEVICES), Transport.AWARE.permissions(false))
        assertNull(shadowOf(app).nextStartedService)
        activity.onRequestPermissionsResult(1, arrayOf(BLUETOOTH_CONNECT), intArrayOf(PackageManager.PERMISSION_DENIED))
        val failure = ConnectionLog(app).entries().single()
        assertEquals(Transport.CODED, failure.transport)
        assertEquals(R.string.bt_permission, failure.reason)
    }

    // Robolectric 4.14 shadows this API 26 capability only on API 34 and later.
    @Implements(BluetoothAdapter::class)
    class CodedAdapter : ShadowBluetoothAdapter() {
        @Implementation override fun isLeCodedPhySupported() = true
    }

    @Test @Config(sdk = [30], shadows = [CodedAdapter::class])
    fun android11OnlyBluetoothReceiversNeedLocation() {
        val location = requireNotNull(app.getSystemService(LocationManager::class.java))
        shadowOf(location).setLocationEnabled(false)
        enableAware()
        shadowOf(app).grantPermissions(ACCESS_FINE_LOCATION)
        assertEquals(setOf(Transport.CLASSIC, Transport.CODED), app.autoMethods())
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            assertTrue(transport.permissions(true).isEmpty())
            assertEquals(listOf(ACCESS_FINE_LOCATION), transport.permissions(false))
            assertNull(app.transportError(transport, true))
            assertEquals(R.string.bt_permission, app.transportError(transport, false))
        }
        assertTrue(app.setupPermissions(Transport.CLASSIC, true).isEmpty())
        shadowOf(location).setLocationEnabled(true)
        assertEquals(setOf(ACCESS_FINE_LOCATION), app.setupPermissions(Transport.CLASSIC, true))
        assertTrue(Transport.AWARE in app.autoMethods())
        assertNull(app.transportError(Transport.CODED, false))
        assertNull(app.transportError(Transport.CLASSIC, false))
        ShadowVpnService.setPrepareResult(null)
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            val intent = Intent(app, LinkService::class.java)
                .putExtra("transport", transport.name).putExtra("code", PairCode.generate())
            val service = Robolectric.buildService(LinkService::class.java, intent).create()
            try {
                service.startCommand(0, 1)
                assertEquals(false, Link.provider)
                assertEquals(transport, Link.transport)
                assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, service.get().foregroundServiceType)
            } finally {
                service.destroy()
            }
        }
    }
}
