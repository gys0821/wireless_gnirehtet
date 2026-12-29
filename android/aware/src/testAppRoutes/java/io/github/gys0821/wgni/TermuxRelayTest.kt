package io.github.gys0821.wgni

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35])
class TermuxRelayTest {
    private val app = RuntimeEnvironment.getApplication()
    private val relay = RelaySettings(app)

    @Test fun directAndOpenVpnUseSeparateFixedCommandsWithoutCredentials() {
        installTermux(app)
        relay.autoStart = true
        val launched = shadowOf(app)
        assertNull(TermuxRelay.launch(app))
        assertRelayCommand(checkNotNull(launched.nextStartedService))
        assertNull(TermuxRelay.launch(app, managedVpn = true))
        assertRelayCommand(checkNotNull(launched.nextStartedService), managedVpn = true)
        assertNull(TermuxRelay.startBridge(app))
        assertBridgeCommand(checkNotNull(launched.nextStartedService))
        assertNull(launched.nextStartedService)
        // Request dispatch alone is never relay authentication.
        assertFalse(relay.verified)
    }

    private fun assertBothRejected(message: Int) {
        assertEquals(message, TermuxRelay.launch(app, managedVpn = true))
        assertEquals(message, TermuxRelay.startBridge(app))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun launchRequiresBothExplicitOptInAndCurrentPermission() {
        installTermux(app)
        relay.confirmed(15)
        assertBothRejected(R.string.termux_permission)
        relay.autoStart = true
        shadowOf(app).denyPermissions(TermuxRelay.PERMISSION)
        assertBothRejected(R.string.termux_permission)
        shadowOf(app).grantPermissions(TermuxRelay.PERMISSION)
        relay.useRegular()
        assertBothRejected(R.string.termux_permission)
    }

    @Test fun unavailableOrUnprotectedServiceNeverReceivesEitherCommand() {
        relay.autoStart = true
        assertBothRejected(R.string.termux_unavailable)
        installTermux(app)
        val packages = shadowOf(app.packageManager)
        val info = packages.addServiceIfNotPresent(termuxComponent)
        info.permission = null
        packages.addOrUpdateService(info)
        assertBothRejected(R.string.termux_unavailable)
    }

    @Test fun revokedPermissionAtDispatchNeverRetriesAsAnOrdinaryRelay() {
        installTermux(app)
        relay.autoStart = true
        var calls = 0
        val denied = object : ContextWrapper(app) {
            override fun startForegroundService(service: Intent): ComponentName? {
                calls++
                throw SecurityException()
            }
        }
        assertEquals(R.string.termux_permission, TermuxRelay.launch(denied, managedVpn = true))
        assertEquals(1, calls)
        assertEquals(R.string.termux_permission, TermuxRelay.startBridge(denied))
        assertEquals(2, calls)
        assertNull(shadowOf(app).nextStartedService)
    }
}
