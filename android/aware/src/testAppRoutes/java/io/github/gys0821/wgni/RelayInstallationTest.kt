package io.github.gys0821.wgni

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Bundle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private fun signingInfoFor(value: Byte) = SigningInfo().also {
    shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(value))))
}

internal fun installTestRelay(build: Int = RelayContract.RECOMMENDED_RELAY_BUILD): PackageInfo {
    val app = RuntimeEnvironment.getApplication()
    val pm = shadowOf(app.packageManager)
    pm.getInternalMutablePackageInfo(app.packageName).signingInfo = signingInfoFor(1)
    pm.installPackage(PackageInfo().apply {
        packageName = RelayInstallation.PACKAGE
        versionName = "1.0"
        setLongVersionCode(build.toLong())
        applicationInfo = ApplicationInfo().apply { uid = app.applicationInfo.uid + 1 }
        signingInfo = signingInfoFor(1)
        activities = arrayOf(ActivityInfo().apply {
            name = RelayContract.STATUS_ACTIVITY
            exported = true
        })
        services = arrayOf(ServiceInfo().apply {
            name = RelayContract.SERVICE
            exported = true
            permission = RelayInstallation.PERMISSION
            metaData = Bundle().apply {
                putInt(RelayContract.VERSION_KEY, RelayContract.VERSION)
                putString(RelayContract.CLIENT_KEY, app.packageName)
            }
        })
    })
    return pm.getInternalMutablePackageInfo(RelayInstallation.PACKAGE)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RelayInstallationTest {
    @Test fun eachClientRequestsItsOwnRelayPermission() {
        val app = RuntimeEnvironment.getApplication()
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        assertEquals("${app.packageName}.helper", RelayInstallation.PACKAGE)
        assertTrue(info.requestedPermissions?.contains(RelayInstallation.PERMISSION) == true)
    }

    @Test fun onlyRecognizedCompanionsOfferTheirOwnExportedStatusScreen() {
        val app = RuntimeEnvironment.getApplication()
        fun details() = RelayInstallation.details(app)
        assertNull(details())
        val relay = installTestRelay()
        val status = checkNotNull(relay.activities).single()
        assertEquals(RelayContract.STATUS_ACTIVITY, details()?.launcher?.component?.className)
        status.exported = false
        assertNull(checkNotNull(details()).launcher)
        assertTrue(RelayInstallation.available(app))
        status.exported = true
        status.name = "other.StatusActivity"
        assertNull(checkNotNull(details()).launcher)
        status.name = RelayContract.STATUS_ACTIVITY
        val service = checkNotNull(relay.services).single()
        service.metaData.putInt(RelayContract.VERSION_KEY, RelayContract.VERSION + 1)
        assertNull(details())
        service.metaData.putInt(RelayContract.VERSION_KEY, RelayContract.VERSION)
        relay.signingInfo = signingInfoFor(2)
        assertNull(details())
    }

    @Test fun explicitBindingIsReleasedOnRejectionDeathOrCancellation() {
        val app = RuntimeEnvironment.getApplication()
        installTestRelay()
        for (mode in listOf("refused", "denied", "null", "died", "revoked")) {
            var active = true
            var requested: ServiceConnection? = null
            var unbound = 0
            val context = object : ContextWrapper(app) {
                override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                    assertEquals(RelayInstallation.component, service.component)
                    assertEquals(Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT, flags)
                    requested = conn
                    when (mode) {
                        "refused" -> return false
                        "denied" -> throw SecurityException()
                        "null" -> conn.onNullBinding(RelayInstallation.component)
                        "died" -> conn.onBindingDied(RelayInstallation.component)
                        "revoked" -> active = false
                    }
                    return true
                }

                override fun unbindService(conn: ServiceConnection) {
                    assertSame(requested, conn)
                    unbound++
                }
            }
            assertThrows(Exception::class.java) {
                RelayBinding(context).open(1L, ByteArray(32), false) { active }
            }
            assertNotNull(requested)
            assertEquals(1, unbound)
        }
    }

    @Test fun requireAnEnabledServiceWithMatchingSignerPermissionAndProtocolOnAnotherUid() {
        val app = RuntimeEnvironment.getApplication()
        fun available() = RelayInstallation.available(app)
        assertFalse(available())
        val relay = installTestRelay()
        val service = checkNotNull(relay.services).single()
        assertTrue(available())
        service.enabled = false
        assertFalse(available())
        service.enabled = true
        service.exported = false
        assertFalse(available())
        service.exported = true
        service.permission = null
        assertFalse(available())
        service.permission = RelayInstallation.PERMISSION
        service.metaData.putInt(RelayContract.VERSION_KEY, RelayContract.VERSION + 1)
        assertFalse(available())
        service.metaData.putInt(RelayContract.VERSION_KEY, RelayContract.VERSION)
        service.metaData.putString(RelayContract.CLIENT_KEY, app.packageName + ".preview.other")
        assertFalse(available())
        service.metaData.putString(RelayContract.CLIENT_KEY, app.packageName)
        relay.signingInfo = signingInfoFor(2)
        assertFalse(available())
        relay.signingInfo = signingInfoFor(1)
        assertTrue(available())
        checkNotNull(relay.applicationInfo).uid = app.applicationInfo.uid
        assertFalse(available())
    }
}
