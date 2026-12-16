package io.github.gys0821.wgni

import android.net.wifi.aware.Characteristics.WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_128
import android.net.wifi.aware.DiscoverySession
import android.net.wifi.aware.PeerHandle
import org.junit.Assert.*
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

// Robolectric may reuse the same DiscoverySession shadow across both test suites.
@Implements(DiscoverySession::class)
class DiscoveryShadow {
    val bootstraps = mutableListOf<Pair<PeerHandle, Int>>()
    var alias: String? = null
    var pin: String? = null
    @Implementation fun initiateBootstrappingRequest(peer: PeerHandle, method: Int) {
        bootstraps.add(peer to method)
    }
    @Implementation fun initiatePairingRequest(peer: PeerHandle, name: String, cipher: Int, password: String) {
        assertEquals(bootstraps.single().first, peer)
        assertEquals(WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_128, cipher)
        alias = name
        pin = password
    }

    var sent: ByteArray? = null
    @Implementation fun sendMessage(peer: PeerHandle, messageId: Int, message: ByteArray) {
        assertTrue(messageId == 1 || messageId == 2)
        sent = message
    }
}
