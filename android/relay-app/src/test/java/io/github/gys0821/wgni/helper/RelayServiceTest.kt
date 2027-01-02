package io.github.gys0821.wgni.helper

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.ConnectivityManager
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.view.View
import android.widget.TextView
import io.github.gys0821.wgni.RelayContract
import io.github.gys0821.wgni.RelayFailure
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
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowNetwork
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RelayServiceTest {
    private val app = RuntimeEnvironment.getApplication()
    private val pm = app.packageManager

    private fun status(): RelaySnapshot {
        shadowOf(Looper.getMainLooper()).idle()
        lateinit var snapshot: RelaySnapshot
        (app as RelayApplication).journal.observe { snapshot = it }.close()
        return snapshot
    }

    private fun installPair(): Int {
        fun signer(value: Byte) = SigningInfo().also {
            shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(value))))
        }
        val caller = Process.myUid() + 1
        val packages = shadowOf(pm)
        packages.getInternalMutablePackageInfo(BuildConfig.APPLICATION_ID).signingInfo = signer(1)
        packages.installPackage(PackageInfo().apply {
            packageName = CLIENT
            applicationInfo = ApplicationInfo().apply { uid = caller }
            signingInfo = signer(2)
        })
        assertNull(pm.clientUid())
        val client = packages.getInternalMutablePackageInfo(CLIENT)
        client.signingInfo = signer(1)
        assertEquals(caller, pm.clientUid())
        return caller
    }

    @Test fun onlyThePairedPackageAndSignatureCanOpenTheService() {
        val service = pm.getServiceInfo(ComponentName(app, RelayService::class.java), PackageManager.GET_META_DATA)
        assertTrue(service.exported)
        assertEquals("$CLIENT.helper", app.packageName)
        assertEquals(RelayContract.SERVICE, service.name)
        assertEquals("${BuildConfig.APPLICATION_ID}.BIND_RELAY", service.permission)
        assertEquals(PermissionInfo.PROTECTION_SIGNATURE, pm.getPermissionInfo(service.permission, 0).protection)
        assertEquals(CLIENT, service.metaData.getString(RelayContract.CLIENT_KEY))
        assertEquals(RelayContract.VERSION, service.metaData.getInt(RelayContract.VERSION_KEY))
        assertNull(pm.clientUid())
        val caller = installPair()
        val control = Robolectric.buildService(RelayService::class.java).create()
        val endpoint = control.get().onBind(Intent()) as RelayContract.Endpoint
        // The app exists and has the expected signature, but a different UID
        // is calling the endpoint. A forwarded Binder must never grant access.
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            pipe.first().use { read ->
                pipe.last().use {
                    assertThrows(SecurityException::class.java) {
                        endpoint.open(1L, ByteArray(32), false, read)
                    }
                    control.get().onUnbind(Intent())
                    ShadowBinder.setCallingUid(caller)
                    assertThrows(IllegalStateException::class.java) {
                        endpoint.open(1L, ByteArray(32), false, read)
                    }
                    assertTrue(status().entries.isEmpty())
                }
            }
        } finally {
            ShadowBinder.reset()
            control.destroy()
        }
    }

    @Implements(ConnectivityManager::class)
    class WaitingNetworks {
        val vpn = ShadowNetwork.newInstance(13)
        val registering = CountDownLatch(2)
        val resume = CountDownLatch(1)
        val removed = CountDownLatch(2)
        @Implementation fun getActiveNetwork() = vpn
        @Implementation fun registerDefaultNetworkCallback(callback: ConnectivityManager.NetworkCallback) {
            registering.countDown()
            resume.await(10, TimeUnit.SECONDS)
        }
        @Implementation fun unregisterNetworkCallback(callback: ConnectivityManager.NetworkCallback) {
            removed.countDown()
        }
    }

    @Test @Config(shadows = [WaitingNetworks::class])
    fun unbindDuringHandoverClosesBothDescriptorsAndPendingNetworkRequests() {
        val control = Robolectric.buildService(RelayService::class.java).create()
        val service = control.get()
        val endpoint = service.onBind(Intent()) as RelayContract.Endpoint
        val networks = Shadow.extract<WaitingNetworks>(service.getSystemService(ConnectivityManager::class.java))
        val descriptors = List(2) { ParcelFileDescriptor.createPipe() }
        try {
            ShadowBinder.setCallingUid(installPair())
            for (pair in descriptors) {
                endpoint.open(networks.vpn.networkHandle, ByteArray(32), false, pair[0])
            }
            assertTrue(networks.registering.await(5, TimeUnit.SECONDS))
            assertEquals(2, status().preparing)
            assertEquals(0, status().active)
            service.onUnbind(Intent())
            for (pair in descriptors) {
                assertThrows(IllegalStateException::class.java) { pair[0].fd }
            }
            networks.resume.countDown()
            assertTrue(networks.removed.await(5, TimeUnit.SECONDS))
            val stopped = status()
            assertEquals(0, stopped.preparing)
            assertEquals(0, stopped.active)
            assertEquals(listOf(RelayEvent.CLOSED, RelayEvent.CLOSED, RelayEvent.STARTING, RelayEvent.STARTING),
                stopped.entries.map { it.event })
        } finally {
            networks.resume.countDown()
            ShadowBinder.reset()
            control.destroy()
            descriptors.forEach { it.forEach(ParcelFileDescriptor::close) }
        }
    }

    @Test @Config(shadows = [WaitingNetworks::class])
    fun approvalForADifferentNetworkFailsBeforeAnyReadyEvent() {
        val control = Robolectric.buildService(RelayService::class.java).create()
        val service = control.get()
        val endpoint = service.onBind(Intent()) as RelayContract.Endpoint
        val networks = Shadow.extract<WaitingNetworks>(service.getSystemService(ConnectivityManager::class.java))
        val pair = ParcelFileDescriptor.createPipe()
        try {
            ShadowBinder.setCallingUid(installPair())
            endpoint.open(networks.vpn.networkHandle + 1L, ByteArray(32), false, pair[0])
            for (i in 1..200) {
                if (status().entries.firstOrNull()?.event == RelayEvent.FAILED) break
                Thread.sleep(5)
            }
            val result = status()
            assertEquals(0, result.active)
            assertEquals(0, result.preparing)
            assertEquals(listOf(RelayEvent.FAILED, RelayEvent.STARTING), result.entries.map { it.event })
            assertEquals(RelayFailure.DEFAULT_CHANGED, result.entries.first().failure)
        } finally {
            ShadowBinder.reset()
            control.destroy()
            pair.forEach(ParcelFileDescriptor::close)
        }
    }

    @Test @Config(sdk = [30, 35])
    fun launcherIsInformationalWhenInstalledBeforeTheClient() {
        val control = Robolectric.buildActivity(StatusActivity::class.java).setup()
        try {
            val screen = control.get()
            assertFalse(screen.findViewById<View>(R.id.open).isEnabled)
            assertEquals(screen.getString(R.string.missing), screen.findViewById<TextView>(R.id.status).text)
        } finally {
            control.pause().stop().destroy()
        }
    }
}
