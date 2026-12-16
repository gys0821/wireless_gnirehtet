package io.github.gys0821.wgni

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.aware.*
import android.net.wifi.aware.AwarePairingConfig.PAIRING_BOOTSTRAPPING_PIN_CODE_DISPLAY
import android.net.wifi.aware.AwarePairingConfig.PAIRING_BOOTSTRAPPING_PIN_CODE_KEYPAD
import android.net.wifi.aware.Characteristics.WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_128
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.net.Inet6Address
import java.net.InetAddress
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowWifiAwareManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [IosAwareLinkTest.Radio::class, DiscoveryShadow::class])
class IosAwareLinkTest {
    @Implements(WifiAwareManager::class)
    class Radio : ShadowWifiAwareManager() {
        var pairing = true
        var suites = WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_128

        @Implementation fun getCharacteristics(): Characteristics =
            ReflectionHelpers.callConstructor(Characteristics::class.java, from(Bundle::class.java,
                Bundle().apply {
                    putBoolean("key_support_nan_pairing", pairing)
                    putInt("key_supported_pairing_cipher_suites", suites)
                }))
    }

    private val app = RuntimeEnvironment.getApplication()
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
    private val manager = requireNotNull(app.getSystemService(WifiAwareManager::class.java))
    private val peer = ReflectionHelpers.callConstructor(PeerHandle::class.java, from(Int::class.java, 7))
    private val other = ReflectionHelpers.callConstructor(PeerHandle::class.java, from(Int::class.java, 8))
    private val prompts = mutableListOf<(String?) -> Unit>()
    private val progress = mutableListOf<String>()
    private val failures = mutableListOf<Fault>()
    private val ready = mutableListOf<Triple<Network, Inet6Address, Int>>()
    private val link = IosAwareLink(app, main, { prompts.add(it) }, { progress.add(it) },
        { network, addr, port -> ready.add(Triple(network, addr, port)) },
        { fault, _ -> failures.add(fault) })

    @After fun cleanup() {
        link.close()
        loop.idle()
    }

    private fun start(pairing: Boolean = true, suites: Int = WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_128) {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        shadowOf(app).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        (shadowOf(manager) as Radio).apply {
            this.pairing = pairing
            this.suites = suites
            setAvailable(true)
            setSessionDetached(true)
            setWifiAwareSession(ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1))
            setDiscoverySessionToSubscribe(ShadowWifiAwareManager.newSubscribeDiscoverySession(manager, 1, 2))
        }
        link.start()
        loop.idle()
    }

    private fun events() = ReflectionHelpers.getField<DiscoverySessionCallback>(link, "events")
    private fun discovery() =
        Shadow.extract<DiscoveryShadow>(ReflectionHelpers.getField<DiscoverySession>(link, "discovery"))

    private fun found(device: PeerHandle, alias: String? = null) =
        Shadow.newInstanceOf(ServiceDiscoveryInfo::class.java).apply {
            ReflectionHelpers.setField(this, "mPeerHandle", device)
            ReflectionHelpers.setField(this, "mPairingAlias", alias)
            ReflectionHelpers.setField(this, "mPairingConfig", AwarePairingConfig.Builder()
                .setPairingSetupEnabled(true).setBootstrappingMethods(PAIRING_BOOTSTRAPPING_PIN_CODE_DISPLAY)
                .build())
        }

    @Test fun awareFeatureAloneDoesNotImplyPairingSupport() {
        start(pairing = false)
        assertEquals(listOf(Fault.IOS_UNSUPPORTED), failures)
        assertTrue(progress.isEmpty())
    }

    @Test fun missingPairingCiphersFailBeforeDiscovery() {
        start(suites = 0)
        assertEquals(listOf(Fault.IOS_UNSUPPORTED), failures)
        assertTrue(progress.isEmpty())
    }

    @Test @Config(sdk = [30]) fun olderAndroidCannotStartPairing() {
        link.start()
        assertEquals(listOf(Fault.IOS_UNSUPPORTED), failures)
    }

    @Test fun setupKeepsLeadingZerosAndWaitsForTheSamePhonesVerifiedListener() {
        start()
        val sheet = events()
        val radio = discovery()
        sheet.onServiceDiscovered(found(peer))
        sheet.onServiceDiscovered(found(other))
        assertEquals(listOf(peer to PAIRING_BOOTSTRAPPING_PIN_CODE_KEYPAD), radio.bootstraps)
        sheet.onBootstrappingSucceeded(other, PAIRING_BOOTSTRAPPING_PIN_CODE_KEYPAD)
        assertTrue(prompts.isEmpty())
        sheet.onBootstrappingSucceeded(peer, PAIRING_BOOTSTRAPPING_PIN_CODE_KEYPAD)
        prompts.single()("001233")
        loop.idle()
        assertEquals("001233", radio.pin)
        val alias = requireNotNull(radio.alias)
        shadowOf(manager).setDiscoverySessionToSubscribe(
            ShadowWifiAwareManager.newSubscribeDiscoverySession(manager, 1, 3))
        sheet.onPairingSetupSucceeded(peer, alias)
        sheet.onSessionTerminated()
        loop.idleFor(Duration.ofSeconds(6))
        val listener = events()
        assertNotSame(sheet, listener)
        listener.onServiceDiscovered(found(peer, "unrelated"))
        listener.onPairingVerificationSucceed(peer, "unrelated")
        sheet.onPairingVerificationSucceed(peer, alias)
        assertTrue(shadowOf(cm).networkCallbacks.isEmpty())
        listener.onServiceDiscovered(found(other, alias))
        listener.onPairingVerificationSucceed(other, alias)
        assertEquals(listOf("discover", "bootstrap", "pin", "pair", "verify", "verify", "path"), progress)
        assertEquals(1, shadowOf(cm).networkCallbacks.size)
        assertTrue(failures.isEmpty())
    }

    @Test fun closingBeforePinEntryIgnoresTheLateAnswer() {
        start()
        val radio = discovery()
        events().onServiceDiscovered(found(peer))
        events().onBootstrappingSucceeded(peer, PAIRING_BOOTSTRAPPING_PIN_CODE_DISPLAY)
        link.close()
        prompts.single()("000123")
        loop.idle()
        assertNull(radio.pin)
        assertTrue(failures.isEmpty())
    }

    @Test fun cancelledPinNeverBecomesAnOpportunisticPairing() {
        start()
        val radio = discovery()
        events().onServiceDiscovered(found(peer))
        events().onBootstrappingSucceeded(peer, PAIRING_BOOTSTRAPPING_PIN_CODE_KEYPAD)
        prompts.single()(null)
        loop.idle()
        assertNull(radio.pin)
        assertEquals(listOf(Fault.IOS_PAIRING), failures)
    }

    @Test fun rejectedVerificationDoesNotOpenANetwork() {
        start()
        events().onServiceDiscovered(found(peer, "paired"))
        events().onPairingVerificationFailed(peer)
        assertTrue(prompts.isEmpty())
        assertTrue(shadowOf(cm).networkCallbacks.isEmpty())
        assertEquals(listOf(Fault.IOS_PAIRING), failures)
    }

    private fun connect(port: Int, protocol: Int): ConnectivityManager.NetworkCallback {
        start()
        events().onServiceDiscovered(found(peer, "known"))
        events().onPairingVerificationSucceed(peer, "known")
        val callback = shadowOf(cm).networkCallbacks.single()
        val addr = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::2").address, 7)
        val info = ReflectionHelpers.callConstructor(WifiAwareNetworkInfo::class.java,
            from(Inet6Address::class.java, addr), from(Int::class.java, port),
            from(Int::class.java, protocol), from(List::class.java, emptyList<Any>()))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).setTransportInfo(info)
        val network = ShadowNetwork.newInstance(33)
        repeat(2) { callback.onCapabilitiesChanged(network, caps) }
        return callback
    }

    @Test fun cachedPairUsesAdvertisedPortAndScopedAddressOnce() {
        val callback = connect(45555, 6)
        assertTrue(prompts.isEmpty())
        val (network, address, port) = ready.single()
        assertEquals(45555, port)
        assertEquals(7, address.scopeId)
        callback.onLost(network)
        callback.onUnavailable()
        assertTrue(shadowOf(cm).networkCallbacks.isEmpty())
        assertEquals(listOf(Fault.DATA_LOST), failures)
    }

    @Test fun missingPortUsesTheProvidersFixedListener() {
        connect(0, -1)
        assertEquals(31417, ready.single().third)
    }

    @Test fun nonTcpEndpointCannotBeUsed() {
        connect(31417, 17)
        assertTrue(ready.isEmpty())
        assertEquals(listOf(Fault.PEER_CHECK), failures)
    }
}
