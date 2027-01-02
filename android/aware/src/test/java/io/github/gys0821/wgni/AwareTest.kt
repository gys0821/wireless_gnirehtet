package io.github.gys0821.wgni

import android.app.AlarmManager
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.net.wifi.aware.DiscoverySession
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.time.Duration
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.shadows.ShadowWifiAwareManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

internal fun Socket.confirmManagedRelay() {
    val input = DataInputStream(getInputStream())
    val hello = ByteArray(36).also(input::readFully)
    assertEquals("WGT2", hello.decodeToString(0, 4))
    val challenge = ByteArray(48) { it.toByte() }
    // Python hashlib.pbkdf2_hmac for PIN 00123456 and salt bytes 0..15.
    val key = "a8b1ea7adc54efec27e46b8b430662f61827307cdc3a10883ad465d72cd8e3da"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    val transcript = hello + challenge
    getOutputStream().write(challenge + mac.doFinal("S".toByteArray() + transcript))
    val value = ByteArray(8).also(input::readFully)
    assertEquals(Link.deadlineMs ?: 0L, ByteBuffer.wrap(value).long)
    val proof = ByteArray(32).also(input::readFully)
    assertArrayEquals(mac.doFinal("C".toByteArray() + transcript + value), proof)
    getOutputStream().write(value)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AwareTest.Routes::class, AwareTest.Messages::class])
class AwareTest {
    @Implements(VpnService::class)
    class Routes : ShadowVpnService() {
        var accept = true
        var last: List<Network>? = null
        @Implementation fun setUnderlyingNetworks(networks: Array<Network>): Boolean {
            if (accept) last = networks.toList()
            return accept
        }
    }
    private val app = RuntimeEnvironment.getApplication()
    private val history get() = ConnectionLog(app).entries().asReversed()
    private val start = Intent(app, LinkService::class.java)
        .putExtra("host", true)

    private val sessions = mutableListOf<AutoCloseable>()

    @After fun reset() {
        sessions.asReversed().forEach { runCatching { it.close() } }
        Link.listener = null
        Link.show(R.string.idle)
    }

    private fun enableAware() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        val wifi = shadowOf(manager)
        wifi.setAvailable(true)
        wifi.setSessionDetached(true)
        wifi.setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1).also { sessions.add(it) })
        wifi.setDiscoverySessionToPublish(ShadowWifiAwareManager.newPublishDiscoverySession(manager, 1, 2).also { sessions.add(it) })
    }

    @Test fun unsupportedDeviceCannotStart() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
        app.getSharedPreferences("choices", 0).edit().putString("provider_transport", "AWARE").apply()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertFalse(activity.findViewById<Button>(R.id.toggle).isEnabled)
        assertEquals(app.getString(R.string.unsupported), activity.findViewById<TextView>(R.id.state).text)
        controller.pause().stop().destroy()
        val service = startWithSavedCode()
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertNull(Link.provider)
        service.destroy()
    }

    @Test fun diagnosisSurvivesAwareLossUntilNextAttemptAndDoesNotShowExceptionText() {
        enableAware()
        app.getSharedPreferences("choices", 0).edit().putString("provider_transport", "AWARE").apply()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val code = PairCode.generate()
        Link.show(R.string.fixed_waiting, true)
        shadowOf(requireNotNull(app.getSystemService(WifiAwareManager::class.java))).setAvailable(false)
        val detail = Fault.NETWORK_BIND.diagnostic(false, java.io.IOException("192.0.2.1 $code"))
        Link.show(Fault.NETWORK_BIND.message, diagnostic = detail)
        assertEquals("B · NETWORK_BIND · IOException", Link.diagnostic)
        assertFalse(activity.findViewById<TextView>(R.id.state).text.contains("NETWORK_BIND"))
        assertEquals(app.getString(R.string.bind_error), activity.findViewById<TextView>(R.id.state).text)
        assertFalse(activity.findViewById<Button>(R.id.toggle).isEnabled)
        Link.show(R.string.waiting, false)
        assertNull(Link.diagnostic)
        controller.pause().stop().destroy()
    }

    @Test fun unavailableServiceCannotOpenAHotspot() {
        enableAware()
        shadowOf(requireNotNull(app.getSystemService(WifiAwareManager::class.java))).setAvailable(false)
        val controller = startWithSavedCode()
        assertEquals(R.string.unavailable, Link.message)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
    }

    @Test fun providerRejectsMissingInternetRoute() {
        enableAware()
        val controller = startWithSavedCode()
        assertEquals(R.string.mobile, Link.message)
        assertNull(Link.provider)
        controller.destroy()
    }

    private fun enableProvider() {
        enableAware()
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(cm).setNetworkCapabilities(requireNotNull(cm.activeNetwork), caps)
    }

    private fun vpn(internet: Boolean) = ShadowNetworkCapabilities.newInstance().also { caps ->
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(caps).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        if (internet) shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    @Test @Config(sdk = [30, 35])
    fun providerStartsOnInternetVpnAndKeepsActivePathAcrossCellularTransitions() {
        enableProvider()
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val cellular = requireNotNull(cm.getNetworkCapabilities(network))
        val internetVpn = vpn(internet = true)
        val localOnly = vpn(internet = false)
        shadowOf(cm).setNetworkCapabilities(network, internetVpn)
        val controller = startWithSavedCode()
        main.idle()
        val service = controller.get()
        assertEquals(R.string.fixed_waiting, Link.message)
        service.activate()
        val original = service.path()
        val monitor = ReflectionHelpers.getField<ConnectivityManager.NetworkCallback>(service, "monitor")
        assertEquals(Route.VPN, history.last().snapshot?.route)
        for (caps in listOf(cellular, internetVpn)) {
            shadowOf(cm).setNetworkCapabilities(network, caps)
            monitor.onCapabilitiesChanged(network, caps)
            main.idle()
            assertSame(original, service.path())
            assertEquals(R.string.active, Link.message)
            assertEquals(Route.from(caps), Link.inspect?.invoke()?.route)
        }
        // A stale capability report cannot interrupt the working VPN.
        monitor.onCapabilitiesChanged(network, localOnly)
        main.idle()
        assertSame(original, service.path())
        assertEquals(LogEvent.ROUTE_CHANGED, history.last().event)
        shadowOf(cm).setNetworkCapabilities(network, localOnly)
        monitor.onCapabilitiesChanged(network, localOnly)
        main.idle()
        assertEquals(true, Link.provider)
        assertEquals(R.string.mobile_wait, Link.message)
        assertEquals(LogEvent.PAUSED, history.last().event)
        assertEquals(Route.VPN, history.last().snapshot?.route)
        controller.destroy()
    }

    @Test fun fixedProviderResumesOnInternetVpnAfterCallbackOrPeriodicRetry() {
        enableProvider()
        codes.save(true, PairCode.generate())
        val controller = Robolectric.buildService(LinkService::class.java, start).create()
        val service = controller.get()
        ReflectionHelpers.setField(service, "codes", codes)
        controller.startCommand(0, 1)
        main.idle()
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val monitor = ReflectionHelpers.getField<ConnectivityManager.NetworkCallback>(service, "monitor")
        val window = ReflectionHelpers.getField<Long>(service, "window")
        for (callback in listOf(true, false)) {
            val localOnly = vpn(internet = false)
            shadowOf(cm).setNetworkCapabilities(network, localOnly)
            monitor.onCapabilitiesChanged(network, localOnly)
            main.idle()
            assertEquals(R.string.mobile_wait, Link.message)
            enableAware()
            val restored = vpn(internet = true)
            shadowOf(cm).setNetworkCapabilities(network, restored)
            if (callback) {
                monitor.onCapabilitiesChanged(network, restored)
                main.idle()
            } else main.idleFor(Duration.ofSeconds(30))
            assertEquals(R.string.fixed_waiting, Link.message)
            assertEquals(Route.VPN, Link.inspect?.invoke()?.route)
            assertEquals(window, ReflectionHelpers.getField<Long>(service, "window"))
        }
        controller.destroy()
    }

    @Test fun transientDefaultNetworkIsRecordedWithoutBreakingWorkingCellular() {
        enableProvider()
        val controller = startWithSavedCode()
        main.idle()
        val service = controller.get()
        val original = service.path()
        val monitor = ReflectionHelpers.getField<ConnectivityManager.NetworkCallback>(service, "monitor")
        val wifi = ShadowNetworkCapabilities.newInstance()
        shadowOf(wifi).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        monitor.onCapabilitiesChanged(network, wifi)
        main.idle()
        assertSame(original, service.path())
        assertEquals(LogEvent.ROUTE_CHANGED, history.last().event)
        assertEquals(Route.WIFI, history.last().snapshot?.route)
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        shadowOf(cm).setNetworkCapabilities(network, wifi)
        monitor.onCapabilitiesChanged(network, wifi)
        main.idle()
        assertEquals(Route.WIFI, history.last().snapshot?.route)
        assertEquals(R.string.mobile_wait, history.last().reason)
        assertEquals(LogEvent.PAUSED, history.last().event)
        assertEquals(true, Link.provider)
        controller.destroy()
    }

    // AndroidKeyStore is device-only. Inject a fresh AES key into the real file
    // store so JVM tests exercise GCM authentication, role binding and rotation.
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val codes = FixedCodes(app) { key }
    private val main get() = shadowOf(Looper.getMainLooper())

    private fun startWithSavedCode(intent: Intent = start) =
        Robolectric.buildService(LinkService::class.java, intent).create().also { controller ->
            codes.save(intent.getBooleanExtra("host", false), PairCode.generate())
            ReflectionHelpers.setField(controller.get(), "codes", codes)
            controller.startCommand(0, 1)
        }

    @Test fun savedCodesPersistSeparatelyAndRejectTampering() {
        val a = PairCode.generate()
        val b = PairCode.generate()
        codes.save(true, a)
        codes.save(false, b)
        val reopened = FixedCodes(app) { key }
        assertEquals(a, reopened.read(true))
        assertEquals(b, reopened.read(false))
        val aFile = app.noBackupFilesDir.resolve("provider.code")
        val bFile = app.noBackupFilesDir.resolve("receiver.code")
        val first = aFile.readBytes()
        assertFalse(first.decodeToString().contains(a))
        reopened.save(true, a)
        assertFalse(first.contentEquals(aFile.readBytes()))
        val replacement = PairCode.generate()
        reopened.save(true, replacement)
        assertEquals(replacement, codes.read(true))
        assertThrows(IllegalArgumentException::class.java) { codes.save(true, "short") }
        assertEquals(replacement, codes.read(true))
        bFile.writeBytes(aFile.readBytes())
        assertTrue(runCatching { codes.read(false) }.isFailure)
        codes.forget(false)
        assertFalse(reopened.exists(false))
        assertTrue(reopened.exists(true))
        assertEquals(replacement, codes.read(true))
    }

    @Test fun fixedProviderWaitsBeyondTwoMinutesAndRearmsAfterLoss() {
        enableProvider()
        val saved = PairCode.generate()
        codes.save(true, saved)
        val controller = Robolectric.buildService(LinkService::class.java, start).create()
        val service = controller.get()
        ReflectionHelpers.setField(service, "codes", codes)
        controller.startCommand(0, 1)
        main.idleFor(Duration.ofMinutes(10))
        assertEquals(R.string.fixed_waiting, Link.message)
        val first = ReflectionHelpers.getField<AwareLink>(service, "link")
        assertEquals(saved, ReflectionHelpers.getField<String>(first, "code"))
        val callback = ReflectionHelpers.getField<ConnectivityManager.NetworkCallback>(first, "callback")
        val progress = ReflectionHelpers.getField<() -> Unit>(first, "progress")
        progress()
        assertEquals(R.string.connecting, Link.message)
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        callback.onLost(requireNotNull(cm.activeNetwork))
        assertEquals(R.string.fixed_restarting, Link.message)
        assertEquals(true, Link.provider)
        assertFalse(shadowOf(service).isStoppedBySelf)
        enableAware()
        main.idleFor(Duration.ofSeconds(2))
        val second = ReflectionHelpers.getField<AwareLink>(service, "link")
        assertNotSame(first, second)
        assertEquals(saved, ReflectionHelpers.getField<String>(second, "code"))
        // A stale callback from the old connection.
        callback.onUnavailable()
        main.idleFor(Duration.ofMinutes(3))
        assertEquals(R.string.fixed_waiting, Link.message)
        assertSame(second, ReflectionHelpers.getField<AwareLink>(service, "link"))
        controller.destroy()
        main.idleFor(Duration.ofMinutes(3))
        assertNull(Link.provider)
        assertEquals(saved, codes.read(true))
    }

    private fun timedIntent() = Intent(start)
        .putExtra(ShareTimer.MINUTES, 1)

    private val alarms get() = shadowOf(requireNotNull(app.getSystemService(AlarmManager::class.java)))

    // Robolectric 4.14 has no getter for the scheduled PendingIntent.
    @Suppress("DEPRECATION")
    private fun alarmIntent() = shadowOf(alarms.scheduledAlarms.single().operation).savedIntent

    private fun notificationCountsDown(): Boolean {
        val manager = requireNotNull(app.getSystemService(NotificationManager::class.java))
        return shadowOf(manager).getNotification(1).extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER)
    }

    private fun withTimedProvider(minutes: Int = 1, block: (LinkService, Socket) -> Unit) {
        enableProvider()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(minutes > 0)
        codes.savePin("00123456")
        val saved = PairCode.generate()
        codes.save(true, saved)
        ServerSocket(ShareTimer.PORT, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 3000
            val controller = Robolectric.buildService(LinkService::class.java, timedIntent().putExtra(ShareTimer.MINUTES, minutes)).create()
            val service = controller.get()
            ReflectionHelpers.setField(service, "codes", codes)
            try {
                val startMs = SystemClock.elapsedRealtime()
                controller.startCommand(0, 1)
                assertEquals(R.string.timer_starting, Link.message)
                assertEquals(if (minutes == 0) null else startMs + minutes * 60_000L, Link.deadlineMs)
                assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
                listener.accept().use { control ->
                    control.soTimeout = 3000
                    assertNull(Link.changeTimer)
                    block(service, control)
                }
            } finally {
                controller.destroy()
                main.idle()
            }
            assertNull(Link.provider)
            assertNull(Link.deadlineMs)
            assertTrue(alarms.scheduledAlarms.isEmpty())
            assertEquals(saved, codes.read(true))
        }
    }

    private fun Socket.confirmRelay() {
        confirmManagedRelay()
        awaitState(R.string.fixed_waiting)
        assertNotNull(Link.changeTimer)
    }

    private fun Socket.change(minutes: Int) {
        val previous = Link.deadlineMs
        val expected = if (minutes == 0) 0L else SystemClock.elapsedRealtime() + minutes * 60_000L
        requireNotNull(Link.changeTimer)(minutes)
        assertTrue(Link.timerPending)
        assertEquals(previous, Link.deadlineMs)
        assertEquals(expected, DataInputStream(getInputStream()).readLong())
        DataOutputStream(getOutputStream()).writeLong(expected)
        repeat(150) {
            main.idle()
            if (!Link.timerPending) {
                assertEquals(expected.takeIf { it > 0 }, Link.deadlineMs)
                return
            }
            Thread.sleep(10)
        }
        fail("No timer confirmation")
    }

    private fun withAutoRelay(
        minutes: Int = 0, grant: Boolean = true,
        block: (LinkService, Intent) -> Unit
    ) {
        if (!BuildConfig.APP_ROUTES) return
        enableProvider()
        installTermux(app, grant)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        codes.savePin("00123456")
        codes.save(true, PairCode.generate())
        RelaySettings(app).apply { request(); autoStart = true }
        val intent = timedIntent().putExtra(ShareTimer.MINUTES, minutes)
            .putExtra(TermuxRelay.AUTO, true)
            .putExtra("com.termux.RUN_COMMAND_PATH", "ignored")
            .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("ignored"))
        val controller = Robolectric.buildService(LinkService::class.java, intent).create()
        val service = controller.get()
        ReflectionHelpers.setField(service, "codes", codes)
        try {
            block(service, intent)
        } finally {
            controller.destroy()
            main.idle()
        }
        assertNull(Link.provider)
        assertNull(Link.changeTimer)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    private fun awaitRelayCommand() {
        repeat(200) {
            main.idle()
            shadowOf(app).nextStartedService?.let {
                assertRelayCommand(it)
                return
            }
            Thread.sleep(10)
        }
        fail("Missing command at " + app.getString(Link.message))
    }

    @Test @Config(sdk = [30, 35])
    fun automaticRelayLaunchesOnceAndWaitsForAuthenticatedReadiness() = withAutoRelay { service, intent ->
        service.onStartCommand(intent, 0, 1)
        service.onStartCommand(intent, 0, 2)
        awaitRelayCommand()
        assertEquals(R.string.timer_starting, Link.message)
        assertNull(Link.changeTimer)
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
        assertFalse(RelaySettings(app).verified)
        // Simulate slow Termux startup. The first connection(s) must be refused.
        Thread.sleep(160)
        ServerSocket(ShareTimer.PORT, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            server.accept().use { control ->
                control.soTimeout = 3000
                assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
                control.confirmRelay()
                assertTrue(RelaySettings(app).verified)
                val original = service.path()
                control.change(1)
                control.change(0)
                assertSame(original, service.path())
                assertNull(shadowOf(app).nextStartedService)
                service.onStartCommand(Intent(LinkService.STOP), 0, 3)
                assertEquals(-1, control.getInputStream().read())
                assertNull(Link.provider)
            }
        }
    }

    @Test fun automaticRelayRejectsWrongProofWithoutRetryOrAdvertising() = withAutoRelay { service, intent ->
        service.onStartCommand(intent, 0, 1)
        awaitRelayCommand()
        ServerSocket(ShareTimer.PORT, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            server.accept().use { control ->
                control.soTimeout = 3000
                DataInputStream(control.getInputStream()).readFully(ByteArray(36))
                control.getOutputStream().write(ByteArray(80))
                assertEquals(-1, control.getInputStream().read())
            }
            awaitState(R.string.timer_relay_error)
            assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
            assertNull(shadowOf(app).nextStartedService)
            assertFalse(RelaySettings(app).verified)
        }
    }

    @Test fun automaticRelayTimeoutAndLateStartupNeverReopenSharing() = withAutoRelay(1) { service, intent ->
        service.onStartCommand(intent, 0, 1)
        awaitRelayCommand()
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(R.string.termux_timeout, Link.message)
        assertNull(Link.provider)
        assertNull(Link.deadlineMs)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        main.idleFor(Duration.ofMinutes(2))
        assertEquals(R.string.termux_timeout, Link.message)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun automaticRelayStopDuringPreflightCannotLaunchLater() = withAutoRelay { service, intent ->
        service.onStartCommand(intent, 0, 1)
        assertEquals(R.string.timer_starting, Link.message)
        service.onStartCommand(Intent(LinkService.STOP), 0, 2)
        Thread.sleep(100)
        main.idleFor(Duration.ofSeconds(30))
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(R.string.idle, Link.message)
        assertNull(Link.provider)
    }

    @Test fun automaticRelayStopAfterDispatchCancelsRetriesAndOldTimeout() = withAutoRelay { service, intent ->
        service.onStartCommand(intent, 0, 1)
        awaitRelayCommand()
        service.onStartCommand(Intent(LinkService.STOP), 0, 2)
        Thread.sleep(100)
        main.idleFor(Duration.ofSeconds(30))
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(R.string.idle, Link.message)
        assertNull(Link.provider)
    }

    @Test fun automaticRelayRechecksPermissionAndOptInBeforeDispatch() = withAutoRelay(grant = false) { service, intent ->
        service.onStartCommand(intent, 0, 1)
        awaitState(R.string.termux_permission)
        assertNull(shadowOf(app).nextStartedService)
        shadowOf(app).grantPermissions(TermuxRelay.PERMISSION)
        RelaySettings(app).autoStart = false
        service.onStartCommand(intent, 0, 2)
        assertEquals(R.string.timer_invalid, Link.message)
        assertNull(shadowOf(app).nextStartedService)
        assertNull(Link.provider)
    }

    @Test fun automaticRelayRejectsMissingTimerAndMissingPinBeforeDispatch() = withAutoRelay { service, intent ->
        service.onStartCommand(Intent(intent).apply { removeExtra(ShareTimer.MINUTES) }, 0, 1)
        assertEquals(R.string.timer_invalid, Link.message)
        codes.forgetPin()
        service.onStartCommand(intent, 0, 2)
        assertEquals(R.string.timer_invalid, Link.message)
        assertNull(shadowOf(app).nextStartedService)
        assertNull(Link.provider)
    }

    @Test fun automaticRelayNeverTouchesAnExistingListener() = withAutoRelay { service, intent ->
        for (port in listOf(31416, ShareTimer.PORT)) {
            ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                service.onStartCommand(intent, 0, port)
                awaitState(R.string.termux_busy)
                assertNull(shadowOf(app).nextStartedService)
                assertNull(Link.provider)
                listener.soTimeout = 100
                try {
                    listener.accept().close()
                    fail("Unexpected connection to the existing listener")
                } catch (_: java.net.SocketTimeoutException) { }
            }
        }
    }

    @Test fun unlimitedRelayCanStartTimerWithoutReconnecting() = withTimedProvider(0) { service, control ->
        val settings = RelaySettings(service)
        assertFalse(settings.verified)
        control.confirmRelay()
        assertTrue(settings.verified)
        assertEquals(0, settings.minutes)
        val original = service.path()
        assertTrue(alarms.scheduledAlarms.isEmpty())
        main.idleFor(Duration.ofMinutes(2))
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        control.change(1)
        assertEquals(1, settings.minutes)
        assertSame(original, service.path())
        main.idleFor(Duration.ofMinutes(1))
        assertEquals(R.string.timer_expired, Link.message)
        assertNull(Link.changeTimer)
        assertEquals(-1, control.getInputStream().read())
    }

    @Test fun extendDisableAndRestartIgnoreOldAlarms() = withTimedProvider { service, control ->
        assertEquals(listOf(LogEvent.START), history.map { it.event })
        control.confirmRelay()
        val original = service.path()
        val first = alarmIntent()
        main.idleFor(Duration.ofSeconds(45))
        control.change(3)
        assertTrue(notificationCountsDown())
        val extended = alarmIntent()
        main.idleFor(Duration.ofSeconds(20))
        service.onStartCommand(first, 0, 2)
        assertEquals(R.string.fixed_waiting, Link.message)
        control.change(0)
        assertTrue(RelaySettings(service).verified)
        assertEquals(0, RelaySettings(service).minutes)
        assertFalse(notificationCountsDown())
        assertTrue(alarms.scheduledAlarms.isEmpty())
        main.idleFor(Duration.ofMinutes(5))
        service.onStartCommand(extended, 0, 3)
        assertSame(original, service.path())
        control.change(10)
        assertTrue(notificationCountsDown())
        control.change(1)
        assertEquals(Link.deadlineMs, alarms.scheduledAlarms.single().triggerAtMs)
        main.idleFor(Duration.ofMinutes(1))
        assertEquals(R.string.timer_expired, Link.message)
        assertNull(Link.changeTimer)
        val events = history
        assertTrue(events.all { it.host })
        assertEquals(listOf(
            LogEvent.START, LogEvent.TIMER_SET, LogEvent.STANDBY, LogEvent.TIMER_SET,
            LogEvent.TIMER_OFF, LogEvent.TIMER_SET, LogEvent.TIMER_SET, LogEvent.EXPIRED
        ), events.map { it.event })
        val timers = events.filter { it.event == LogEvent.TIMER_SET }
        assertEquals(listOf(1L, 3L, 10L, 1L), timers.map { Math.round((it.value - it.time) / 60_000.0) })
    }

    @Test fun pendingChangeCannotOutliveOriginalDeadline() = withTimedProvider { _, control ->
        control.confirmRelay()
        main.idleFor(Duration.ofSeconds(59))
        val change = requireNotNull(Link.changeTimer)
        change(0)
        assertEquals(0L, DataInputStream(control.getInputStream()).readLong())
        assertTrue(Link.timerPending)
        main.idleFor(Duration.ofSeconds(1))
        change(30)
        assertNull(Link.changeTimer)
        assertFalse(Link.timerPending)
        assertEquals(R.string.timer_expired, Link.message)
        assertFalse(history.any { it.event == LogEvent.TIMER_OFF })
        assertEquals(-1, control.getInputStream().read())
    }

    @Test fun expiredTimerCannotBeCancelledAfterSleep() = withTimedProvider { _, control ->
        control.confirmRelay()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
        requireNotNull(Link.changeTimer)(0)
        assertEquals(R.string.timer_expired, Link.message)
        assertNull(Link.provider)
        assertEquals(-1, control.getInputStream().read())
    }

    @Test fun invalidConfirmationEndsRelayInsteadOfSilentlyDisablingTimer() = withTimedProvider { _, control ->
        control.confirmRelay()
        requireNotNull(Link.changeTimer)(10)
        assertTrue(DataInputStream(control.getInputStream()).readLong() > 0)
        DataOutputStream(control.getOutputStream()).writeLong(0)
        awaitState(R.string.timer_relay_lost)
        assertNull(Link.provider)
        assertFalse(Link.timerPending)
        assertEquals(-1, control.getInputStream().read())
    }

    @Test fun unconfirmedChangesFailClosed() = withTimedProvider { service, control ->
        control.confirmRelay()
        requireNotNull(Link.changeTimer)(0)
        assertEquals(0L, DataInputStream(control.getInputStream()).readLong())
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(1, RelaySettings(service).minutes)
        assertEquals(R.string.timer_relay_lost, Link.message)
        assertNull(Link.provider)
        assertFalse(Link.timerPending)
        assertEquals(-1, control.getInputStream().read())
    }

    @Test @Config(sdk = [30, 35])
    fun timerIncludesStandbyAndRetriesAndCannotReopenSharing() = withTimedProvider { service, control ->
        control.confirmRelay()
        val deadline = Link.deadlineMs
        val alarm = alarms.scheduledAlarms.single()
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.getType())
        assertEquals(deadline, alarm.triggerAtMs)
        assertTrue(alarm.isAllowWhileIdle)
        assertEquals(0L, alarm.windowLengthMs)
        val old = service.path()
        main.idleFor(Duration.ofSeconds(45))
        service.activate()
        old.lost(Fault.DATA_LOST)
        assertEquals(R.string.fixed_restarting, Link.message)
        enableAware()
        main.idleFor(Duration.ofSeconds(14))
        assertEquals(R.string.fixed_waiting, Link.message)
        assertEquals(deadline, Link.deadlineMs)
        assertNotSame(old, service.path())
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(-1, control.getInputStream().read())
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertEquals(R.string.timer_expired, Link.message)
        assertNull(Link.provider)
        old.lost(Fault.DATA_LOST)
        main.idleFor(Duration.ofMinutes(3))
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
    }

    @Test @Config(sdk = [30])
    fun legacyLanguageChangeRefreshesNotificationWithoutRestartingTimer() = withTimedProvider { service, control ->
        control.confirmRelay()
        val alarm = alarmIntent()
        val link = service.path()
        val deadline = Link.deadlineMs
        app.getSharedPreferences("choices", 0).edit().putString(AppLanguage.KEY, "ko").apply()
        main.idle()
        val manager = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val notification = shadowOf(manager).getNotification(1)
        assertEquals("허용 종료", notification.actions.single().title.toString())
        assertTrue(notificationCountsDown())
        assertSame(link, service.path())
        assertEquals(deadline, Link.deadlineMs)
        assertEquals(alarm, alarmIntent())
    }

    @Test fun alarmExpiresDuringDeepSleepWithoutWaitingForUptime() = withTimedProvider { service, control ->
        control.confirmRelay()
        val expiry = alarmIntent()
        assertEquals(ShareTimer.EXPIRE, expiry.action)
        service.onStartCommand(expiry, 0, 2)
        assertEquals(R.string.fixed_waiting, Link.message)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
        service.onStartCommand(expiry, 0, 3)
        assertEquals(R.string.timer_expired, Link.message)
        assertNull(Link.deadlineMs)
        assertEquals(-1, control.getInputStream().read())
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun timerStopsConnectedPeerBeforeClosingRelay() = withTimedProvider { service, control ->
        control.confirmRelay()
        val local = InetAddress.getByName("::1") as Inet6Address
        ServerSocket(31416, 1, InetAddress.getByName("127.0.0.1")).use { relay ->
            relay.soTimeout = 3000
            val link = service.path()
            ReflectionHelpers.setField(link, "enhanced", true)
            val ready = ReflectionHelpers.getField<(Network, Inet6Address, Inet6Address) -> Unit>(link, "ready")
            ready(network, local, local)
            connectToProvider(local).use { peer ->
                peer.soTimeout = 3000
                val input = DataInputStream(peer.getInputStream())
                assertEquals(0x57473031, input.readInt())
                input.readLong()
                peer.getOutputStream().write(1)
                relay.accept().use { connection ->
                    DataOutputStream(connection.getOutputStream()).writeInt(12)
                    assertEquals(12, input.readInt())
                    awaitState(R.string.active)
                    val connected = Link.activeSince
                    control.change(0)
                    control.change(1)
                    assertEquals(connected, Link.activeSince)
                    assertSame(link, service.path())
                    main.idleFor(Duration.ofMinutes(1))
                    assertEquals(3, input.readUnsignedByte())
                    main.idleFor(Duration.ofMillis(300))
                    assertEquals(-1, control.getInputStream().read())
                    assertEquals(R.string.timer_expired, Link.message)
                    assertTrue(shadowOf(service).isStoppedBySelf)
                }
            }
        }
    }

    @Test fun manualStopEndsTimedRelayAndCancelsStaleAlarms() = withTimedProvider { service, control ->
        control.confirmRelay()
        val old = alarmIntent()
        service.onStartCommand(Intent(LinkService.STOP), 0, 2)
        assertEquals(-1, control.getInputStream().read())
        assertNull(Link.deadlineMs)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        enableProvider()
        service.onStartCommand(Intent(start), 0, 3)
        main.idleFor(Duration.ofMinutes(2))
        service.onStartCommand(old, 0, 4)
        assertEquals(R.string.fixed_waiting, Link.message)
        assertNull(Link.deadlineMs)
    }

    @Test fun stalledPairingStopsEvenWithoutAnInitialDeadline() = withTimedProvider(0) { service, control ->
        DataInputStream(control.getInputStream()).readFully(ByteArray(36))
        control.getOutputStream().write(1)
        main.idleFor(Duration.ofSeconds(15))
        assertEquals(-1, control.getInputStream().read())
        assertEquals(R.string.timer_relay_error, Link.message)
        assertFalse(RelaySettings(service).verified)
        assertNull(Link.provider)
        assertNull(Link.changeTimer)
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
    }

    @Test fun failedRelayHandshakeNeverAdvertises() = withTimedProvider { service, control ->
        DataInputStream(control.getInputStream()).readFully(ByteArray(36))
        control.getOutputStream().write(ByteArray(80))
        assertEquals(-1, control.getInputStream().read())
        awaitState(R.string.timer_relay_error)
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
        assertNull(Link.provider)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun timedRelayExitDuringStandbyStopsSharing() = withTimedProvider { service, control ->
        control.confirmRelay()
        control.close()
        awaitState(R.string.timer_relay_lost)
        assertEquals(LogEvent.FAILED, history.last().event)
        assertNull(Link.provider)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun malformedTimerOrMissingPermissionCannotStartUnlimitedSharing() {
        enableProvider()
        codes.save(true, PairCode.generate())
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        for ((intent, expected) in listOf(
            timedIntent().putExtra(ShareTimer.MINUTES, -1) to R.string.timer_invalid,
            timedIntent().putExtra(ShareTimer.MINUTES, 1441) to R.string.timer_invalid,
            timedIntent() to R.string.timer_invalid,
            timedIntent() to R.string.timer_alarm_error
        )) {
            if (expected == R.string.timer_alarm_error) codes.savePin("00123456")
            val controller = Robolectric.buildService(LinkService::class.java, intent).create()
            ReflectionHelpers.setField(controller.get(), "codes", codes)
            controller.startCommand(0, 1)
            assertEquals(expected, Link.message)
            assertTrue(shadowOf(controller.get()).isStoppedBySelf)
            assertNull(Link.provider)
            assertNull(Link.deadlineMs)
            assertTrue(alarms.scheduledAlarms.isEmpty())
            controller.destroy()
        }
    }

    @Test fun providerStopWhileRetryPendingCannotReopenAccess() {
        enableProvider()
        codes.save(true, PairCode.generate())
        val controller = Robolectric.buildService(LinkService::class.java, start).create()
        val service = controller.get()
        ReflectionHelpers.setField(service, "codes", codes)
        controller.startCommand(0, 1)
        main.idle()
        val first = ReflectionHelpers.getField<AwareLink>(service, "link")
        ReflectionHelpers.getField<DiscoverySessionCallback>(first, "events").onSessionTerminated()
        assertEquals(R.string.fixed_restarting, Link.message)
        service.onStartCommand(Intent("io.github.gys0821.wgni.STOP"), 0, 2)
        main.idleFor(Duration.ofMinutes(5))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertEquals(R.string.idle, Link.message)
        assertNull(Link.provider)
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
        controller.destroy()
    }

    private fun enableReceiver() {
        enableAware()
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        shadowOf(manager).setDiscoverySessionToSubscribe(
            ShadowWifiAwareManager.newSubscribeDiscoverySession(manager, 1, 2).also { sessions.add(it) })
        ShadowVpnService.setPrepareResult(null)
    }

    @Test fun vpnUsesOnlySavedServersAndKeepsSelectionUntilReconnect() {
        val options = app.getSharedPreferences("choices", 0)
        val intent = start.putExtra("host", false)
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java)?.activeNetwork)
        val choices = listOf(DnsSettings(), DnsSettings(DnsPreset.CUSTOM, "9.9.9.9"),
            DnsSettings(DnsPreset.CUSTOM, "100.80.12.34", "192.168.1.1"),
            DnsSettings(DnsPreset.CLOUDFLARE))
        for ((index, choice) in choices.withIndex()) {
            enableReceiver()
            val controller = startWithSavedCode(intent)
            main.idle()
            assertEquals(false, Link.provider)
            choices[(index + 1) % choices.size].save(options)
            val service = controller.get()
            val addresses = ReflectionHelpers.getField<List<InetAddress>>(service, "dnsServers")
            val builder = service.vpnBuilder(network, addresses)
            val config = ReflectionHelpers.getField<Any>(builder, "mConfig")
            assertEquals(choice.servers(), ReflectionHelpers.getField<List<String>>(config, "dnsServers"))
            controller.destroy()
        }
    }

    private fun awaitRouteCheck() {
        repeat(300) {
            main.idle()
            if (!Link.receiverChecking) return
            Thread.sleep(10)
        }
        fail("Package verification did not complete")
    }

    @Test fun appRoutesStopWhenSelectedPackageChangesAndRequireFreshResolution() {
        enableReceiver()
        val store = AppRouteStore(app)
        val resolver = AppRouteResolver(app)
        val selected = "net.test.player"
        installRouteApp(selected, 10170)
        val rule = resolver.choices().single { it.packageName == selected }.rule()
        assertTrue(store.save(AppRouteSelection(true, listOf(rule))))
        val intent = start.putExtra("host", false)
        val controller = startWithSavedCode(intent)
        try {
            awaitRouteCheck()
            val policy = ReflectionHelpers.getField<RoutePolicy?>(controller.get(), "receiverPolicy")
            assertEquals(false, Link.provider)
            assertEquals(if (BuildConfig.APP_ROUTES) APP_VPN_KEY else null, policy?.keyFor(10170))
            fun replace(name: String) {
                app.sendBroadcast(Intent(Intent.ACTION_PACKAGE_REPLACED, android.net.Uri.parse("package:$name")))
                main.idle()
            }
            replace("net.test.unrelated")
            assertEquals(false, Link.provider)
            replace(selected)
            if (BuildConfig.APP_ROUTES) {
                assertEquals(Fault.ROUTE_POLICY.message, Link.message)
                assertNull(Link.provider)
                assertTrue(Link.canEditAppRoutes)
                assertTrue(shadowOf(controller.get()).isStoppedBySelf)
            } else assertEquals(false, Link.provider)
        } finally { controller.destroy() }

        val invalid = rule.copy(signers = setOf("0".repeat(64)))
        assertTrue(store.save(AppRouteSelection(true, listOf(invalid))))
        enableReceiver()
        val retry = startWithSavedCode(intent)
        awaitRouteCheck()
        if (BuildConfig.APP_ROUTES) {
            assertTrue(shadowOf(retry.get()).isStoppedBySelf)
            assertEquals(Fault.ROUTE_POLICY, history.last().fault)
        } else assertEquals(false, Link.provider)
        retry.destroy()
    }

    @Test fun appRoutesKeepTheIndependentRelayWhenOnlyTheDefaultVpnDisappears() {
        enableProvider()
        AppRouteStore(app).setProviderAllowed(true)
        val controller = startWithSavedCode(start.putExtra("appRouteVpnHandle", 0L))
        main.idle()
        val service = controller.get()
        val registry = ReflectionHelpers.getField<RouteRegistry?>(service, "providerRoutes")
        assertEquals(BuildConfig.APP_ROUTES, registry != null)
        val original = service.path()
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val monitor = ReflectionHelpers.getField<ConnectivityManager.NetworkCallback>(service, "monitor")
        service.activate()
        if (registry != null) {
            val panel = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
            try {
                val summary = panel.get().findViewById<TextView>(R.id.vpn_routes_summary)
                assertTrue(summary.isShown)
                assertTrue(summary.text.contains("A · VPN CHECK · NO_VPN_AT_CONFIRM"))
            } finally { panel.pause().stop().destroy() }
            val table = RouteTable(checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY))))
            val transfer = Transfer({ false }, { null }, {}, { _, _ -> })
            val mux = RelayMux(registry, table, { _, _ -> }, { _, _, _ -> false }, { _, _ -> })
            ReflectionHelpers.setField(transfer, "mux", mux)
            ReflectionHelpers.setField(service, "transfer", transfer)
            sessions.add(mux)
        }
        shadowOf(cm).setNetworkCapabilities(network, vpn(internet = false))
        monitor.onLost(network)
        main.idle()
        if (BuildConfig.APP_ROUTES) {
            assertSame(original, service.path())
            assertEquals(R.string.active, Link.message)
            assertEquals(LogEvent.ROUTE_CHANGED, history.last().event)
        } else assertEquals(R.string.mobile_wait, Link.message)
        controller.destroy()
        assertNull(ReflectionHelpers.getField<RouteRegistry?>(service, "providerRoutes"))
        assertNull(Link.inspectRoutes)
    }

    @Test fun providerApprovesRestoredVpnFromSettingsWithinTheOriginalSharingSession() {
        withRestoredProviderVpn(automatic = false) {
            main.idleFor(Duration.ofSeconds(3))
            assertFalse(history.any { it.event == LogEvent.VPN_AUTO_REAPPROVED })
            val panel = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
            try {
                val screen = panel.get()
                val button = screen.findViewById<Button>(R.id.vpn_reapprove)
                assertTrue(button.isShown && button.isEnabled)
                assertTrue(screen.findViewById<TextView>(R.id.vpn_routes_summary).text.contains("NETWORK_LOST"))
                button.performClick()
                val prompt = ShadowAlertDialog.getLatestAlertDialog()
                prompt.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                main.idle()
                assertEquals(View.GONE, button.visibility)
                assertTrue(screen.findViewById<TextView>(R.id.vpn_routes_summary).text.contains("WAIT_RECEIVER"))
            } finally { panel.pause().stop().destroy() }
        }
    }

    @Test fun providerAutomaticallyReapprovesRestoredVpnWithoutOpeningSettings() {
        withRestoredProviderVpn(automatic = true) { approval ->
            main.idleFor(Duration.ofMillis(999))
            assertTrue(checkNotNull(approval.status()).autoPending)
            assertFalse(history.any { it.event == LogEvent.VPN_AUTO_REAPPROVED })
            main.idleFor(Duration.ofMillis(1))
            assertFalse(history.any { it.event == LogEvent.VPN_REAPPROVED })
        }
    }

    private fun withRestoredProviderVpn(automatic: Boolean, recover: (VpnReapproval) -> Unit) {
        if (!BuildConfig.APP_ROUTES) return
        enableProvider()
        AppRouteStore(app).setProviderAllowed(true)
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        // The default Robolectric mobile network has handle 0 (no grant).
        @Suppress("DEPRECATION")
        val info = org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true)
        shadowOf(cm).setActiveNetworkInfo(info)
        val caps = vpn(internet = true)
        val originalNetwork = network
        assertNotEquals(0L, originalNetwork.networkHandle)
        val link = android.net.LinkProperties().apply {
            interfaceName = "tun0"
            addRoute(ReflectionHelpers.callConstructor(android.net.RouteInfo::class.java,
                from(android.net.IpPrefix::class.java, android.net.IpPrefix(InetAddress.getByName("0.0.0.0"), 0)),
                from(InetAddress::class.java, InetAddress.getByName("0.0.0.0")),
                from(String::class.java, interfaceName), from(Int::class.javaPrimitiveType!!, android.net.RouteInfo.RTN_UNICAST)))
        }
        shadowOf(cm).setNetworkCapabilities(originalNetwork, caps)
        shadowOf(cm).setLinkProperties(originalNetwork, link)
        val intent = start.putExtra("appRouteVpnHandle", originalNetwork.networkHandle)
        if (automatic) intent.putExtra("appRouteAutoReapprove", true)
        val controller = startWithSavedCode(intent)
        main.idle()
        val service = controller.get()
        val path = service.path()
        val registry = ReflectionHelpers.getField<RouteRegistry>(service, "providerRoutes")
        val approval = checkNotNull(registry.vpnReapproval)
        assertSame(approval, Link.vpnReapproval)
        val observer = ReflectionHelpers.getField<ConnectivityManager.NetworkCallback>(approval, "callback")
        fun notifyAvailable() {
            observer.onAvailable(originalNetwork)
            observer.onCapabilitiesChanged(originalNetwork, caps)
            observer.onLinkPropertiesChanged(originalNetwork, link)
            observer.onBlockedStatusChanged(originalNetwork, false)
            main.idle()
        }
        val session = history.last().session
        try {
            notifyAvailable()
            assertEquals(automatic, approval.automatic)
            observer.onLost(originalNetwork)
            notifyAvailable()
            val last = history.last { it.event == LogEvent.VPN_BLOCKED }
            assertEquals(VpnBlockReason.NETWORK_LOST, last.snapshot?.vpnBlock)
            assertEquals(VpnStage.WAIT_RECEIVER, last.snapshot?.vpnBefore)
            assertEquals(session, last.session)
            assertTrue(last.snapshot?.perAppVpn == true)
            assertEquals(automatic, checkNotNull(approval.status()).autoPending)
            recover(approval)
            assertNull(approval.status())
            assertTrue(checkNotNull(registry.diagnostics).invoke().contains("WAIT_RECEIVER"))
            assertSame(path, service.path())
            assertSame(registry, ReflectionHelpers.getField<RouteRegistry>(service, "providerRoutes"))
            val expected = if (automatic) LogEvent.VPN_AUTO_REAPPROVED else LogEvent.VPN_REAPPROVED
            assertEquals(session, history.single { it.event == expected }.session)
        } finally { controller.destroy() }
        assertNull(Link.vpnReapproval)
        assertNull(approval.status())
        assertFalse(shadowOf(cm).networkCallbacks.contains(observer))
    }

    @Test fun appRoutesDiagnosticsPersistOnlyKnownAggregates() {
        val sample = TrafficSample(routes = mapOf(
            APP_DIRECT_KEY to RouteSample(true, 1234, 2345),
            APP_VPN_KEY to RouteSample(false, 5, 7)
        ), unknownOwners = 123)
        val snapshot = Snapshot(traffic = sample)
        assertEquals(snapshot, Snapshot.read(snapshot.json()))
        val extra = sample.copy(routes = sample.routes + ("custom" to RouteSample(true, 99, 100)))
        val json = snapshot.copy(traffic = extra).json()
        assertFalse(json.toString().contains("custom"))
        assertEquals(snapshot, Snapshot.read(json))
        val report = LogText(app).readings(snapshot, false)
        assertTrue(report.contains(app.getString(R.string.app_routes_blocked)))
        assertTrue(report.contains(app.getString(R.string.diag_app_unknown, 123)))
    }

    @Test fun invalidDnsStopsOnlyTheReceiverBeforeDiscovery() {
        app.getSharedPreferences("choices", 0).edit().putString("dns_preset", "CUSTOM")
            .putString("dns_primary", "10.0.2.2").apply()
        enableReceiver()
        val receiver = startWithSavedCode(start.putExtra("host", false))
        assertEquals(R.string.dns_config_error, Link.message)
        assertEquals("B · DNS_CONFIG", Link.diagnostic)
        assertNull(Link.provider)
        assertTrue(shadowOf(receiver.get()).isStoppedBySelf)
        receiver.destroy()
        enableProvider()
        val provider = startWithSavedCode(start.putExtra("host", true))
        main.idle()
        assertEquals(true, Link.provider)
        assertEquals(R.string.fixed_waiting, Link.message)
        provider.destroy()
    }

    @Test fun fixedReceiverRediscoveryDoesNotExtendTimeoutOrLoseCode() {
        enableReceiver()
        DnsSettings(DnsPreset.QUAD9).save(app.getSharedPreferences("choices", 0))
        val code = PairCode.generate()
        codes.save(false, code)
        val intent = Intent(app, LinkService::class.java).putExtra("host", false)
        val controller = Robolectric.buildService(LinkService::class.java, intent).create()
        ReflectionHelpers.setField(controller.get(), "codes", codes)
        controller.startCommand(0, 1)
        main.idle()
        assertEquals(false, Link.provider)
        val first = ReflectionHelpers.getField<AwareLink>(controller.get(), "link")
        main.idleFor(Duration.ofSeconds(95))
        enableAware()
        val expired = ReflectionHelpers.getField<Runnable>(first, "replyTimeout")
        expired.run()
        main.idle()
        val next = ReflectionHelpers.getField<AwareLink>(controller.get(), "link")
        assertNotSame(first, next)
        val addresses = ReflectionHelpers.getField<List<InetAddress>>(controller.get(), "dnsServers")
        assertEquals(DnsPreset.QUAD9.servers, addresses.map { it.hostAddress })
        expired.run()
        assertSame(next, ReflectionHelpers.getField<AwareLink>(controller.get(), "link"))
        val miss = history.single { it.event == LogEvent.REPLY_DELAY }
        assertEquals(Fault.DISCOVERY_REPLY, miss.fault)
        assertEquals(Stage.REPLY, miss.snapshot?.stage)
        main.idleFor(Duration.ofSeconds(26))
        assertEquals(1, history.last().snapshot?.replyTimeouts)
        assertEquals(R.string.fixed_timeout, Link.message)
        assertNull(Link.provider)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        assertEquals(code, codes.read(false))
        controller.destroy()
    }

    @Test fun fixedProviderBoundsSetupAndPausesUntilMobileIsValidatedAgain() {
        enableProvider()
        codes.save(true, PairCode.generate())
        val controller = Robolectric.buildService(LinkService::class.java, start).create()
        val service = controller.get()
        ReflectionHelpers.setField(service, "codes", codes)
        controller.startCommand(0, 1)
        main.idle()
        val link = ReflectionHelpers.getField<AwareLink>(service, "link")
        ReflectionHelpers.getField<() -> Unit>(link, "progress")()
        main.idleFor(Duration.ofSeconds(120))
        assertEquals(R.string.fixed_restarting, Link.message)
        val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
        val network = requireNotNull(cm.activeNetwork)
        shadowOf(cm).setNetworkCapabilities(network, ShadowNetworkCapabilities.newInstance())
        val monitor = ReflectionHelpers.getField<ConnectivityManager.NetworkCallback>(service, "monitor")
        val window = ReflectionHelpers.getField<Long>(service, "window")
        monitor.onLost(network)
        main.idleFor(Duration.ofMinutes(3))
        assertEquals(R.string.mobile_wait, Link.message)
        assertEquals(true, Link.provider)
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
        assertFalse(shadowOf(service).isStoppedBySelf)
        enableProvider()
        monitor.onCapabilitiesChanged(network, requireNotNull(cm.getNetworkCapabilities(network)))
        main.idle()
        assertEquals(R.string.fixed_waiting, Link.message)
        assertNull(Link.diagnostic)
        assertEquals(window, ReflectionHelpers.getField<Long>(service, "window"))
        assertNotSame(link, ReflectionHelpers.getField<AwareLink>(service, "link"))
        val events = history
        assertEquals(R.string.mobile_wait, events.single { it.event == LogEvent.PAUSED }.reason)
        assertEquals(LogEvent.STANDBY, events.last().event)
        controller.destroy()
    }

    private val network get() = requireNotNull(app.getSystemService(ConnectivityManager::class.java)?.activeNetwork)
    private fun LinkService.path(): AwareLink = ReflectionHelpers.getField(this, "link")
    private fun AwareLink.lost(fault: Fault) = ReflectionHelpers.getField<(Fault) -> Unit>(this, "disconnected")(fault)

    // Inject the same main-thread event as a successful Transfer. The socket
    // handshake and the lifetime of the underlying descriptor have separate tests.
    private fun LinkService.activate(enhanced: Boolean = true) {
        ReflectionHelpers.setField(path(), "delivered", true)
        ReflectionHelpers.setField(path(), "enhanced", enhanced)
        ReflectionHelpers.callInstanceMethod<Unit>(this, "connected",
            from(Network::class.java, network), from(Boolean::class.java, enhanced),
            from(Long::class.javaObjectType, if (enhanced) 17L else null))
        assertEquals(R.string.active, Link.message)
    }

    private fun withReceiver(block: (LinkService) -> Unit) {
        enableReceiver()
        codes.save(false, PairCode.generate())
        val controller = Robolectric.buildService(LinkService::class.java,
            start.putExtra("host", false)).create()
        try {
            ReflectionHelpers.setField(controller.get(), "codes", codes)
            controller.startCommand(0, 1)
            awaitRouteCheck()
            block(controller.get())
        } finally {
            controller.destroy()
        }
    }

    @Test @Config(sdk = [30, 35])
    fun fixedReceiverRetainsVpnAndDnsAcrossPathLossAndCanStopDuringBackoff() = withReceiver { service ->
        val old = service.path()
        val session = ReflectionHelpers.getField<TunnelSession>(service, "tunnel")
        val servers = ReflectionHelpers.getField<List<InetAddress>>(service, "dnsServers")
        service.activate()
        ReflectionHelpers.getField<DiscoverySessionCallback>(old, "events").onSessionTerminated()
        main.idleFor(Duration.ofMinutes(5))
        assertEquals(R.string.active, Link.message)
        ReflectionHelpers.getField<ConnectivityManager.NetworkCallback>(old, "callback").onLost(network)
        assertEquals(R.string.recovering, Link.message)
        assertEquals(false, Link.provider)
        assertTrue(Link.diagnostic.orEmpty().contains("B · DATA_LOST"))
        assertEquals(emptyList<Network>(), Shadow.extract<Routes>(service).last)
        assertFalse(shadowOf(service).isStoppedBySelf)
        DnsSettings(DnsPreset.QUAD9).save(app.getSharedPreferences("choices", 0))
        enableReceiver()
        main.idleFor(Duration.ofSeconds(1))
        val next = service.path()
        assertNotSame(old, next)
        old.lost(Fault.REMOTE_STOP)
        assertSame(next, service.path())
        assertSame(session, ReflectionHelpers.getField<TunnelSession>(service, "tunnel"))
        assertSame(servers, ReflectionHelpers.getField<List<InetAddress>>(service, "dnsServers"))
        service.activate()
        main.idleFor(Duration.ofMinutes(5))
        assertEquals(R.string.active, Link.message)
        assertEquals(1, Link.recoveries)
        assertEquals(listOf(network), Shadow.extract<Routes>(service).last)
        assertEquals("B · DATA_LOST", Link.recoveryReason)
        next.lost(Fault.HEARTBEAT)
        assertEquals(R.string.recovering, Link.message)
        service.onStartCommand(Intent(LinkService.STOP), 0, 2)
        main.idleFor(Duration.ofMinutes(10))
        assertNull(Link.provider)
        assertEquals(R.string.idle, Link.message)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertThrows(IllegalStateException::class.java) { session.attempt() }
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
        val events = history
        assertTrue(events.all { !it.host })
        assertEquals(listOf(
            LogEvent.START, LogEvent.SEARCH, LogEvent.CONNECTED, LogEvent.RETRY,
            LogEvent.RECONNECTING, LogEvent.RECOVERED, LogEvent.RETRY, LogEvent.STOPPED
        ), events.map { it.event })
        assertEquals(listOf(Fault.DATA_LOST, Fault.HEARTBEAT), events.mapNotNull { it.fault })
    }

    @Test fun historyKeepsTheFaultWithoutTheCodeOrExceptionMessage() = withReceiver { service ->
        service.activate()
        val code = codes.read(false)
        val address = "192.0.2.137"
        val error = java.io.IOException("$address $code private.example 98761234")
        ReflectionHelpers.callInstanceMethod<Unit>(service, "disconnected",
            from(Fault::class.java, Fault.PEER_READ), from(Exception::class.java, error))
        assertEquals(LogEvent.RETRY, history.last().event)
        assertEquals(Fault.PEER_READ, history.last().fault)
        val stored = app.getSharedPreferences("connection_log", 0).all.toString()
        assertEquals("IOException", history.last().snapshot?.error?.label())
        assertEquals(Stage.ACTIVE, history.last().snapshot?.stage)
        val exported = LogText(app).export(history)
        assertTrue(exported.contains("PEER_READ · IOException"))
        for (secret in listOf(code, address, "private.example", "98761234")) {
            assertFalse(exported.contains(secret))
            assertFalse(stored.contains(secret))
        }
    }

    @Test fun aStalledTransferLogsEvidenceWithoutInterruptingTheVpn() = withReceiver { service ->
        val transfer = Transfer({ true }, { null }, { }, { _, _ -> fail("Unexpected transfer failure") })
        ReflectionHelpers.setField(service, "transfer", transfer)
        service.activate()
        repeat(3) { i ->
            ReflectionHelpers.setField(transfer, "sent", (i + 1L) * 1000)
            main.idleFor(Duration.ofSeconds(5))
        }
        val warning = history.single { it.event == LogEvent.DATA_STALL }
        assertEquals(3000L, warning.snapshot?.traffic?.sent)
        assertEquals(200L, warning.snapshot?.rate?.sent)
        assertEquals(R.string.active, Link.message)
        ReflectionHelpers.setField(transfer, "received", 900L)
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(LogEvent.FLOW_RESUMED, history.last().event)
        service.path().lost(Fault.DATA_LOST)
        val retry = history.last()
        assertEquals(LogEvent.RETRY, retry.event)
        assertEquals(900L, retry.snapshot?.traffic?.received)
        assertNull(Link.inspect?.invoke()?.traffic)
        assertNull(Link.inspect?.invoke()?.rate)
    }

    @Test fun retryKeepsPreDisconnectEvidenceAndIgnoresLateProbeResults() = withReceiver { service ->
        service.activate()
        Link.updateFrequencies(listOf(5180))
        main.idleFor(Duration.ofSeconds(7))
        val report = requireNotNull(Link.reportProbe)
        report(ProbeResult.OK, 212)
        assertEquals(212L, history.last().snapshot?.probeMs)
        service.path().lost(Fault.HEARTBEAT)
        val event = history.last()
        assertEquals(LogEvent.RETRY, event.event)
        val snapshot = requireNotNull(event.snapshot)
        assertEquals(Stage.ACTIVE, snapshot.stage)
        assertEquals(listOf(5180), snapshot.channels)
        assertTrue(snapshot.elapsedMs!! >= 7000L)
        assertTrue(Link.frequencies.isEmpty())
        assertNull(Link.reportProbe)
        report(ProbeResult.TIMEOUT, 10_000)
        assertEquals(event, history.last())
        enableReceiver()
        main.idleFor(Duration.ofSeconds(1))
        ReflectionHelpers.getField<Runnable>(service.path(), "replyTimeout").run()
        assertEquals(Fault.DISCOVERY_REPLY, history.last().fault)
        assertEquals(Stage.REPLY, history.last().snapshot?.stage)
        assertTrue(history.all { it.session == event.session && it.session > 0 })
    }

    @Test fun serviceDestructionAndExplicitStopAreDistinct() {
        withReceiver { it.activate() }
        assertEquals(LogEvent.SERVICE_ENDED, history.last().event)
        assertNull(Link.inspect)
        withReceiver { it.onStartCommand(Intent().setAction(LinkService.STOP), 0, 2) }
        assertEquals(LogEvent.STOPPED, history.last().event)
        assertEquals(2, history.map { it.session }.distinct().size)
    }

    @Test fun rejectedUnderlyingNetworkDoesNotCountAsRecovery() = withReceiver { service ->
        service.activate()
        service.path().lost(Fault.DATA_LOST)
        enableReceiver()
        main.idleFor(Duration.ofSeconds(1))
        Shadow.extract<Routes>(service).accept = false
        ReflectionHelpers.callInstanceMethod<Unit>(service, "connected",
            from(Network::class.java, network), from(Boolean::class.java, true),
            from(Long::class.javaObjectType, 17L))
        assertEquals(R.string.recovering, Link.message)
        assertTrue(Link.diagnostic.orEmpty().contains("B · VPN_ROUTE"))
        assertEquals(0, Link.recoveries)
        val rejected = history
        assertFalse(rejected.any { it.event == LogEvent.RECOVERED })
        assertEquals(LogEvent.RETRY, rejected.last().event)
        assertEquals(Fault.VPN_ROUTE, rejected.last().fault)
        assertEquals(2L, rejected.last().value)
        Shadow.extract<Routes>(service).accept = true
        enableReceiver()
        main.idleFor(Duration.ofSeconds(2))
        service.activate()
        assertEquals(1, Link.recoveries)
    }

    @Test fun missingInitialConsentNeverReportsVpnRevocation() {
        enableReceiver()
        ShadowVpnService.setPrepareResult(Intent("approval"))
        val controller = startWithSavedCode(start.putExtra("host", false))
        try {
            main.idle()
            assertNull(Link.provider)
            assertNull(ReflectionHelpers.getField<TunnelSession?>(controller.get(), "tunnel"))
            assertEquals(R.string.vpn_permission, Link.message)
            assertEquals(LogEvent.FAILED, history.last().event)
            assertNull(history.last().fault)
        } finally {
            controller.destroy()
        }
    }

    @Implements(VpnService::class)
    class RevokeDuringPrepare : org.robolectric.shadows.ShadowService() {
        companion object {
            // The permission check succeeds, but a Binder callback runs before
            // the service can continue on the main thread.
            @JvmStatic @Implementation fun prepare(context: Context): Intent? {
                if (context is LinkService) kotlin.concurrent.thread { context.onRevoke() }.join()
                return null
            }
        }
    }

    @Test @Config(shadows = [RevokeDuringPrepare::class])
    fun vpnRevocationDuringSuccessfulPrepareStopsDiscovery() = withReceiver { service ->
        main.idle()
        assertEquals(Fault.VPN_REVOKED, history.last().fault)
        assertNull(Link.provider)
        assertNull(ReflectionHelpers.getField<TunnelSession?>(service, "tunnel"))
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
    }

    @Test fun recoveryDetectsVpnRevocationBeforeThePostedCallback() = withReceiver { service ->
        service.activate()
        service.path().lost(Fault.DATA_LOST)
        enableReceiver()
        main.idleFor(Duration.ofSeconds(1))
        Shadow.extract<Routes>(service).accept = false
        ShadowVpnService.setPrepareResult(Intent("approval"))
        service.onRevoke()
        ReflectionHelpers.callInstanceMethod<Unit>(service, "connected",
            from(Network::class.java, network), from(Boolean::class.java, true),
            from(Long::class.javaObjectType, 17L))
        main.idleFor(Duration.ofMinutes(2))
        assertEquals(Fault.VPN_REVOKED, history.last().fault)
        assertEquals(1, history.count { it.event.terminal })
        assertNull(Link.provider)
        assertNull(ReflectionHelpers.getField<TunnelSession?>(service, "tunnel"))
    }

    @Test @Config(sdk = [30, 35])
    fun activeVpnRevocationIsDistinctFromMissingConsentAndAwareLoss() = withReceiver { service ->
        service.activate()
        main.idleFor(Duration.ofSeconds(12))
        service.onRevoke()
        main.idleFor(Duration.ofMinutes(2))
        val event = history.last()
        assertEquals(LogEvent.LOST, event.event)
        assertEquals(Stage.ACTIVE, event.snapshot?.stage)
        assertEquals(12_000L, event.snapshot?.elapsedMs)
        assertNull(Link.provider)
        assertNull(ReflectionHelpers.getField<TunnelSession?>(service, "tunnel"))
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
        assertFalse(history.any { it.event == LogEvent.RETRY })
        assertEquals(Fault.VPN_REVOKED, event.fault)
        assertEquals(R.string.vpn_revoked, Link.message)
        assertEquals(R.string.vpn_revoked, event.reason)
        val exported = LogText(app).export(listOf(event))
        assertTrue(exported.contains("VPN_REVOKED"))
        assertTrue(exported.contains(app.getString(R.string.hint_vpn_revoked)))
        assertFalse(exported.contains(app.getString(R.string.vpn_permission)))
    }

    @Test fun pendingVpnRevocationCannotCloseANewReceiverSession() = withReceiver { service ->
        service.activate()
        kotlin.concurrent.thread { service.onRevoke() }.join()
        // A stop and a new, approved start can precede the posted Binder callback.
        service.onStartCommand(Intent(LinkService.STOP), 0, 2)
        enableReceiver()
        service.onStartCommand(start.putExtra("host", false), 0, 3)
        val replacement = ReflectionHelpers.getField<TunnelSession>(service, "tunnel")
        assertNotNull(replacement)
        main.idle()
        assertEquals(false, Link.provider)
        assertSame(replacement, ReflectionHelpers.getField<TunnelSession?>(service, "tunnel"))
        assertEquals(LogEvent.SEARCH, history.last().event)
    }

    @Test fun retryDelaysAreCappedAndRevocationCannotRestartVpn() = withReceiver { service ->
        service.activate()
        for (delay in listOf(1L, 2L, 4L, 8L, 15L, 30L, 30L)) {
            val old = service.path()
            old.lost(Fault.PEER_READ)
            enableReceiver()
            main.idleFor(Duration.ofMillis(delay * 1000 - 1))
            assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
            main.idleFor(Duration.ofMillis(1))
            assertNotSame(old, service.path())
            assertEquals(R.string.recovering, Link.message)
        }
        main.idleFor(Duration.ofMinutes(2))
        assertEquals(R.string.recovering, Link.message)
        service.onRevoke()
        main.idleFor(Duration.ofMinutes(10))
        assertEquals(R.string.vpn_revoked, Link.message)
        assertEquals(Fault.VPN_REVOKED, history.last().fault)
        assertNull(Link.provider)
        assertNull(ReflectionHelpers.getField<TunnelSession?>(service, "tunnel"))
    }

    @Test fun temporaryAwareLossWaitsForAvailabilityAndRemoteStopEndsRecovery() = withReceiver { service ->
        service.activate()
        val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
        val change = Intent(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED)
        shadowOf(manager).setAvailable(false)
        app.sendBroadcast(change)
        main.idleFor(Duration.ofMinutes(4))
        assertEquals(R.string.recovering, Link.message)
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
        enableReceiver()
        app.sendBroadcast(change)
        main.idle()
        service.activate()
        service.path().lost(Fault.REMOTE_STOP)
        main.idleFor(Duration.ofMinutes(10))
        assertNull(Link.provider)
        assertEquals(R.string.remote_stop, Link.message)
        assertNull(ReflectionHelpers.getField<AwareLink?>(service, "link"))
    }

    @Test fun receiverNeverAutomaticallyRejoinsANewAllowanceOrLegacyConnection() {
        for (reason in listOf(Fault.WINDOW_CHANGED, Fault.VPN_PROTECT, Fault.VPN_WRITE)) {
            withReceiver { service ->
                service.activate()
                service.path().lost(reason)
                assertEquals(reason.message, Link.message)
                assertNull(Link.provider)
            }
        }
        withReceiver { service ->
            service.activate()
            service.path().lost(Fault.DATA_LOST)
            enableReceiver()
            main.idleFor(Duration.ofSeconds(1))
            val local = InetAddress.getByName("::1") as Inet6Address
            val ready = ReflectionHelpers.getField<(Network, Inet6Address, Inet6Address) -> Unit>(service.path(), "ready")
            ready(network, local, local)
            assertEquals(R.string.window_changed, Link.message)
            assertNull(Link.provider)
            assertNull(ReflectionHelpers.getField<Transfer?>(service, "transfer"))
        }
    }

    @Test fun legacyAndNeverActiveReceiversDoNotRejoin() {
        for (enhanced in listOf(false, null)) {
            withReceiver { service ->
                if (enhanced != null) service.activate(enhanced)
                service.path().lost(Fault.DATA_LOST)
                main.idleFor(Duration.ofMinutes(5))
                assertEquals(R.string.data_lost, Link.message)
                assertNull(Link.provider)
                assertTrue(shadowOf(service).isStoppedBySelf)
            }
        }
    }

    @Implements(DiscoverySession::class)
    class Messages {
        var sent: ByteArray? = null
        @Implementation fun sendMessage(peer: PeerHandle, messageId: Int, message: ByteArray) {
            assertTrue(messageId == 1 || messageId == 2)
            sent = message
        }
    }

    private fun AwareLink.lastSent(): ByteArray? {
        val discovery = ReflectionHelpers.getField<DiscoverySession>(this, "discovery")
        return Shadow.extract<Messages>(discovery).sent
    }

    @Test fun subscriberSelectsControlsOnlyWhenPublisherAdvertisesThem() {
        shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES)
        val peer = ReflectionHelpers.callConstructor(PeerHandle::class.java, from(Int::class.java, 9))
        for (info in listOf(null, byteArrayOf(2), PeerProtocol.capability)) {
            withReceiver { service ->
                val link = service.path()
                val events = ReflectionHelpers.getField<DiscoverySessionCallback>(link, "events")
                events.onServiceDiscovered(peer, info, emptyList())
                assertEquals(PeerProtocol.capability.contentEquals(info), link.enhanced)
                assertArrayEquals(PeerProtocol.request(link.enhanced), link.lastSent())
                events.onMessageReceived(peer, PeerProtocol.reply(!link.enhanced))
                assertFalse(ReflectionHelpers.getField<Boolean>(link, "requested"))
                events.onMessageReceived(peer, PeerProtocol.reply(link.enhanced))
                assertTrue(ReflectionHelpers.getField<Boolean>(link, "requested"))
                assertEquals(R.string.connecting, Link.message)
            }
        }
    }

    @Test fun publisherRejectsUnknownRequestsAndNegotiatesBothFormats() {
        shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES)
        val peer = ReflectionHelpers.callConstructor(PeerHandle::class.java, from(Int::class.java, 7))
        for (enhanced in listOf(true, false)) {
            enableProvider()
            val controller = startWithSavedCode()
            main.idle()
            val link = controller.get().path()
            val events = ReflectionHelpers.getField<DiscoverySessionCallback>(link, "events")
            events.onMessageReceived(peer, byteArrayOf(1, 9))
            assertNull(link.lastSent())
            assertFalse(ReflectionHelpers.getField<Boolean>(link, "requested"))
            events.onMessageReceived(peer, PeerProtocol.request(enhanced))
            assertEquals(enhanced, link.enhanced)
            assertArrayEquals(PeerProtocol.reply(enhanced), link.lastSent())
            assertTrue(ReflectionHelpers.getField<Boolean>(link, "requested"))
            assertEquals(R.string.connecting, Link.message)
            controller.destroy()
        }
    }

    @Test fun missingProviderCodeCannotBeReplacedByAnIntentExtraOrReceiverCode() {
        enableProvider()
        codes.save(false, PairCode.generate())
        val controller = Robolectric.buildService(LinkService::class.java, start.putExtra("code", PairCode.generate()))
            .create()
        ReflectionHelpers.setField(controller.get(), "codes", codes)
        controller.startCommand(0, 1)
        assertEquals(R.string.storage_error, Link.message)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        assertNull(Link.provider)
        controller.destroy()
    }

    @Test fun receiverUsesItsSavedCodeEvenWhenGivenAnOldLaunchIntent() {
        enableReceiver()
        val stale = PairCode.generate()
        codes.save(true, stale)
        val intent = start.putExtra("host", false).putExtra("code", stale)
        val controller = startWithSavedCode(intent)
        main.idle()
        val activeCode = ReflectionHelpers.getField<String>(controller.get().path(), "code")
        assertEquals(codes.read(false), activeCode)
        assertNotEquals(stale, activeCode)
        controller.destroy()
    }

    @Test fun fixedCodeEntryCountsOnlyAcceptedCharactersForBothRoles() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val dialogs = CodeDialogs(controller.get(), codes)
        for (host in listOf(true, false)) {
            dialogs.edit(host)
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val notice = dialog.findViewById<TextView>(R.id.code_notice)
            assertEquals(app.getString(if (host) R.string.fixed_notice else R.string.receiver_safety), notice.text)
            val input = dialog.findViewById<EditText>(R.id.fixed_input)
            val counter = dialog.findViewById<TextView>(R.id.fixed_count)
            val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            assertEquals("0/16", counter.text)
            assertFalse(save.isEnabled)
            assertFalse(input.isSaveEnabled)
            input.text.append("ab12 ")
            input.text.append("!")
            assertEquals("ab12", input.text.toString())
            assertEquals("4/16", counter.text)
            input.text.append("3456 7890 abcd e")
            assertEquals("ab12", input.text.toString())
            input.text.replace(0, 4, "ab12 3456 7890 cDeF")
            input.text.append("Z")
            assertEquals("ab1234567890cDeF", input.text.toString())
            assertEquals("16/16", counter.text)
            assertNotNull(counter.compoundDrawablesRelative[0])
            assertTrue(save.isEnabled)
            val clipboard = requireNotNull(controller.get().getSystemService(ClipboardManager::class.java))
            input.requestFocus()
            input.selectAll()
            clipboard.setPrimaryClip(ClipData.newPlainText("Code", "ABCDEFGHIJKLMNOPQ"))
            assertTrue(input.onTextContextMenuItem(android.R.id.paste))
            assertFalse(save.isEnabled)
            assertNull(counter.compoundDrawablesRelative[0])
            assertEquals("ab1234567890cDeF", input.text.toString())
            input.text.delete(4, 5)
            assertEquals("15/16", counter.text)
            assertNull(counter.compoundDrawablesRelative[0])
            assertFalse(save.isEnabled)
            input.text.insert(4, "x")
            assertTrue(save.isEnabled)
            save.performClick()
            assertEquals("AB12X4567890CDEF", codes.read(host))
        }
        controller.pause().stop().destroy()
    }

    @Test fun fixedCodeUiSavesRevealsAndForgetsOnlyForTheSelectedRole() {
        enableAware()
        app.getSharedPreferences("choices", 0).edit().putString("provider_transport", "AWARE").apply()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        ReflectionHelpers.setField(activity, "codes", codes)
        fun tap(id: Int) = activity.findViewById<View>(id).performClick()
        val toggle = activity.findViewById<Button>(R.id.toggle)
        assertFalse(toggle.isEnabled)
        tap(R.id.edit)
        val editor = ShadowAlertDialog.getLatestAlertDialog()
        editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertTrue(editor.isShowing)
        assertFalse(codes.exists(true))
        editor.findViewById<Button>(R.id.generate).performClick()
        assertEquals("16/16", editor.findViewById<TextView>(R.id.fixed_count).text)
        assertTrue(editor.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
        val generated = PairCode.parseFixed(editor.findViewById<EditText>(R.id.fixed_input).text.toString())
        editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        assertEquals(generated, codes.read(true))
        assertTrue(toggle.isEnabled)
        assertFalse(toggle.isActivated)
        assertEquals(app.getString(R.string.allow), toggle.text)
        shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES)
        tap(R.id.toggle)
        val intent = shadowOf(app).nextStartedService
        assertTrue(intent.getBooleanExtra("host", false))
        assertFalse(intent.hasExtra("fixed"))
        assertFalse(intent.hasExtra("code"))
        Link.show(R.string.fixed_waiting, true)
        assertTrue(toggle.isActivated)
        assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.reveal).visibility)
        assertEquals(View.GONE, activity.findViewById<Button>(R.id.edit).visibility)
        assertEquals(View.GONE, activity.findViewById<Button>(R.id.forget).visibility)
        tap(R.id.toggle)
        assertEquals(LinkService.STOP, shadowOf(app).nextStartedService.action)
        Link.show(R.string.idle)
        assertFalse(toggle.isActivated)
        tap(R.id.reveal)
        val viewer = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(viewer.isShowing)
        controller.pause()
        assertFalse(viewer.isShowing)
        controller.resume()
        tap(R.id.receiver)
        assertFalse(toggle.isEnabled)
        assertFalse(codes.exists(false))
        assertEquals(View.GONE, activity.findViewById<Button>(R.id.reveal).visibility)
        tap(R.id.provider)
        assertTrue(toggle.isEnabled)
        tap(R.id.forget)
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        assertFalse(codes.exists(true))
        assertFalse(toggle.isEnabled)
        controller.pause().stop().destroy()
    }

    // Exercise the real provider TCP listener and both bridge workers, replacing
    // only Android's Aware network callback and the relay's outbound connection.
    @Test fun twoSuccessiveConnectionsReuseTheProviderWithoutAnotherStartCommand() {
        val local = InetAddress.getByName("::1") as Inet6Address
        val relay = ServerSocket()
        try {
            relay.bind(InetSocketAddress("127.0.0.1", 31416))
            ServerSocket().use { it.bind(InetSocketAddress(local, DATA_PORT)) }
        } catch (e: java.net.BindException) {
            relay.close()
            org.junit.Assume.assumeNoException("Loopback test ports are in use", e)
        }
        relay.use {
            relay.soTimeout = 3000
            enableProvider()
            codes.save(true, PairCode.generate())
            val controller = Robolectric.buildService(LinkService::class.java, start).create()
            val service = controller.get()
            ReflectionHelpers.setField(service, "codes", codes)
            controller.startCommand(0, 1)
            main.idle()
            val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
            try {
                repeat(2) { round ->
                    assertEquals(R.string.fixed_waiting, Link.message)
                    val link = ReflectionHelpers.getField<AwareLink>(service, "link")
                    ReflectionHelpers.getField<() -> Unit>(link, "progress")()
                    val ready = ReflectionHelpers.getField<(Network, Inet6Address, Inet6Address) -> Unit>(link, "ready")
                    ready(requireNotNull(cm.activeNetwork), local, local)
                    val peer = connectToProvider(local)
                    relay.accept().use { client ->
                        peer.use {
                            peer.soTimeout = 3000
                            DataOutputStream(client.getOutputStream()).writeInt(round)
                            assertEquals(round, DataInputStream(peer.getInputStream()).readInt())
                            awaitState(R.string.active)
                            main.idleFor(Duration.ofMinutes(3))
                            assertEquals(R.string.active, Link.message)
                        }
                        awaitState(R.string.fixed_restarting)
                    }
                    assertFalse(shadowOf(service).isStoppedBySelf)
                    assertNull(Link.diagnostic)
                    enableAware()
                    main.idleFor(Duration.ofSeconds(1))
                }
                assertEquals(R.string.fixed_waiting, Link.message)
            } finally {
                controller.destroy()
            }
        }
    }

    private fun connectToProvider(local: Inet6Address): Socket {
        repeat(150) {
            try {
                return Socket(local, DATA_PORT)
            } catch (_: java.net.ConnectException) {
                Thread.sleep(10)
            }
        }
        error("Provider did not start listening")
    }

    private fun awaitState(expected: Int) {
        repeat(150) {
            main.idle()
            if (Link.message == expected) return
            Thread.sleep(10)
        }
        assertEquals(app.getString(expected), app.getString(Link.message))
    }

    private fun selectPlayerForRouting(): String {
        val name = "net.test.player"
        installRouteApp(name, 10170)
        val rule = AppRouteResolver(app).choices().single { it.packageName == name }.rule()
        assertTrue(AppRouteStore(app).save(AppRouteSelection(true, listOf(rule))))
        return name
    }

    @Test fun componentChangeKeepsVerifiedPolicyButUidChangeParksTheSameVpn() {
        if (!BuildConfig.APP_ROUTES) return
        val name = selectPlayerForRouting()
        withReceiver { service ->
            service.activate()
            val session = ReflectionHelpers.getField<TunnelSession>(service, "tunnel")
            val policy = AppRouteResolver(app).resolve()
            assertEquals(APP_VPN_KEY, checkNotNull(policy).keyFor(10170))
            app.sendBroadcast(Intent(Intent.ACTION_PACKAGE_CHANGED, android.net.Uri.parse("package:$name"))
                .putExtra(Intent.EXTRA_CHANGED_COMPONENT_NAME_LIST, arrayOf("$name.LocalReceiver"))
                .putExtra(Intent.EXTRA_DONT_KILL_APP, true))
            awaitRouteCheck()
            assertEquals(APP_VPN_KEY, checkNotNull(AppRouteResolver(app).resolve()).keyFor(10170))
            assertEquals(false, Link.provider)
            assertSame(session, ReflectionHelpers.getField<TunnelSession>(service, "tunnel"))
            assertEquals(R.string.active, Link.message)
            installRouteApp(name, 10171)
            app.sendBroadcast(Intent(Intent.ACTION_PACKAGE_CHANGED, android.net.Uri.parse("package:$name")))
            awaitRouteCheck()
            assertEquals(Fault.ROUTE_POLICY, history.last().fault)
            assertEquals(false, Link.provider)
            assertEquals(R.string.receiver_route_policy, Link.message)
            assertNotNull(Link.retryReceiverRoutes)
            assertSame(session, ReflectionHelpers.getField<TunnelSession>(service, "tunnel"))
            assertFalse(ReflectionHelpers.getField<RoutePolicy>(service, "receiverPolicy").usable)
        }
    }

    @Test fun missingRelayIdKeepsResumableTunWithAndWithoutAppRouting() {
        for (routed in listOf(false, BuildConfig.APP_ROUTES).distinct()) {
            if (routed) selectPlayerForRouting()
            withReceiver { service ->
                service.activate()
                val tunnel = ReflectionHelpers.getField<TunnelSession>(service, "tunnel")
                val tun = TestTun()
                tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
                service.path().lost(Fault.DATA_LOST)
                assertFalse(tun.closed)
                assertEquals(R.string.recovering, Link.message)
                enableReceiver()
                main.idleFor(Duration.ofSeconds(1))
                service.path().lost(Fault.RECEIVE_ID)
                main.idle()
                assertEquals(R.string.recovering, Link.message)
                assertFalse(tun.closed)
                assertSame(tunnel, ReflectionHelpers.getField<TunnelSession>(service, "tunnel"))
                val policy = ReflectionHelpers.getField<RoutePolicy?>(service, "receiverPolicy")
                assertEquals(routed, policy != null)
                if (routed) assertEquals(APP_VPN_KEY, policy?.keyFor(10170))
            }
        }
    }

    @Test fun brokenGrantStreamKeepsTunnelButAProtocolErrorStillEndsTheSession() {
        if (!BuildConfig.APP_ROUTES) return
        selectPlayerForRouting()
        withReceiver { service ->
            service.activate()
            val tunnel = ReflectionHelpers.getField<TunnelSession>(service, "tunnel")
            fun failure(e: Exception) {
                ReflectionHelpers.callInstanceMethod<Unit>(service, "disconnected",
                    from(Fault::class.java, Fault.ROUTE_HANDSHAKE), from(Exception::class.java, e))
            }
            service.path().lost(Fault.DATA_LOST)
            for (error in listOf(java.io.EOFException(), java.net.SocketTimeoutException(),
                java.net.SocketException())) {
                enableReceiver()
                main.idleFor(Duration.ofSeconds(30))
                failure(error)
                assertEquals(R.string.recovering, Link.message)
                assertSame(tunnel, ReflectionHelpers.getField<TunnelSession>(service, "tunnel"))
            }
            failure(java.io.IOException("Invalid grant"))
            assertEquals(Fault.ROUTE_HANDSHAKE, history.last().fault)
            assertNull(Link.provider)
            assertThrows(IllegalStateException::class.java) { tunnel.attempt() }
        }
    }
}
