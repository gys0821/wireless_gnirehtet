@file:Suppress("DEPRECATION")

package io.github.gys0821.wgni

import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Process
import java.util.Locale
import org.json.JSONObject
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
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AppConnectivityTest.Networks::class])
class AppConnectivityTest {
    // Real Android can expose a working VPN and no legacy NetworkInfo at once.
    @Implements(ConnectivityManager::class)
    class Networks {
        var current: Network? = ShadowNetwork.newInstance(41)
        var caps: NetworkCapabilities? = null
        var info: NetworkInfo? = null
        var denyLegacy = false
        var denyCaps = false

        @Implementation fun getActiveNetwork() = current
        @Implementation fun getActiveNetworkInfo(): NetworkInfo? {
            if (denyLegacy) throw SecurityException("private detail")
            return info
        }
        @Implementation fun getNetworkCapabilities(network: Network): NetworkCapabilities? {
            if (denyCaps) throw SecurityException("private detail")
            return caps.takeIf { current == network }
        }
    }

    private val app = RuntimeEnvironment.getApplication()
    private val cm = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
    private val networks = Shadow.extract<Networks>(cm)
    private val active = Snapshot(stage = Stage.ACTIVE, transport = Transport.CODED)

    @Test @Config(sdk = [30, 35])
    fun vpnValidationAndLegacyConnectivityCanDisagree() {
        val caps = ShadowNetworkCapabilities.newInstance()
        networks.caps = caps
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        ReflectionHelpers.callInstanceMethod<NetworkCapabilities>(caps, "setOwnerUid",
            from(Int::class.javaPrimitiveType!!, Process.myUid()))
        val early = AppConnectivity(vpn = true, internet = true,
            validated = false, legacyConnected = false)
        assertEquals(early, AppConnectivity.read(cm))
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val ready = early.copy(validated = true)
        assertEquals(ready, AppConnectivity.read(cm))
        networks.info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, NetworkInfo.State.CONNECTED)
        assertEquals(ready.copy(legacyConnected = true), AppConnectivity.read(cm))
        networks.denyLegacy = true
        assertEquals(ready.copy(legacyConnected = null), AppConnectivity.read(cm))
    }

    @Test fun otherNetworksAndFailedReadsNeverSupplyOurVpnFlags() {
        val caps = ShadowNetworkCapabilities.newInstance()
        networks.caps = caps
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ReflectionHelpers.callInstanceMethod<NetworkCapabilities>(caps, "setOwnerUid",
            from(Int::class.javaPrimitiveType!!, Process.myUid() + 1))
        val detached = AppConnectivity(vpn = false, legacyConnected = false)
        assertEquals(detached, AppConnectivity.read(cm))
        networks.denyCaps = true
        assertEquals(detached.copy(vpn = null), AppConnectivity.read(cm))
        networks.current = null
        assertEquals(detached, AppConnectivity.read(cm))
    }

    @Test fun historyAcceptsOnlyKnownStatusValuesAndKeepsOlderSnapshotsIntact() {
        assertFalse(active.json().has("apps"))
        assertEquals(active, Snapshot.read(active.json()))
        val snapshot = active.copy(apps = AppConnectivity(true, true, null, false))
        assertEquals(snapshot, Snapshot.read(JSONObject(snapshot.json().toString())))
        val raw = active.json().put("apps", JSONObject().put("state", "private name")
            .put("mode", "private name").put("issue", "private name")
            .put("vpn", "true").put("legacyConnected", 0).put("network", "private name"))
        val safe = Snapshot.read(raw)
        assertEquals(AppConnectivity(), safe.apps)
        assertFalse(safe.json().toString().contains("private name"))
    }

    @Test fun olderSnapshotsKeepNetworkReadingsAndDropControlLinkFields() {
        val raw = active.json().put("apps", JSONObject().put("mode", "AWARE")
            .put("state", "ACTIVE").put("issue", "LOST").put("vpn", true).put("validated", false))
        val snapshot = Snapshot.read(raw)
        assertEquals(AppConnectivity(vpn = true, validated = false), snapshot.apps)
        val saved = snapshot.json().getJSONObject("apps")
        assertFalse(saved.has("issue"))
        assertFalse(saved.has("mode"))
        assertFalse(saved.has("state"))
        assertEquals(snapshot, Snapshot.read(snapshot.json()))
    }

    @Test fun successfulProbeExplainsLegacyOfflineStatusInEveryLanguage() {
        val sample = AppConnectivity(true, true, true, false)
        val connected = active.copy(apps = sample)
        val history = ConnectionLog(app)
        history.record(false, LogEvent.PROBE_OK, snapshot = connected.copy(probe = ProbeResult.OK))
        val entries = ConnectionLog(app).entries()
        val probe = entries.first()
        for (language in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(language))
            })
            val text = LogText(context)
            val export = text.export(entries)
            val live = text.readings(connected, false, live = true)
            val mismatch = context.getString(R.string.hint_app_network_offline)
            for (line in listOf(
                context.getString(R.string.diag_app_vpn, context.getString(R.string.app_network_yes)),
                context.getString(R.string.diag_app_legacy, context.getString(R.string.app_network_no)))) {
                assertTrue(live.contains(line))
                assertTrue(export.contains(line))
                assertFalse(text.readings(connected, true).contains(line))
            }
            assertTrue(export.contains(mismatch))
            assertTrue(requireNotNull(text.reason(probe)).contains(mismatch))
            assertFalse(text.details(probe.copy(host = true)).contains(mismatch))
            assertFalse(text.details(probe.copy(snapshot = connected.copy(probe = ProbeResult.DNS))).contains(mismatch))
            for (value in listOf(null, true)) {
                val other = connected.copy(apps = sample.copy(legacyConnected = value), probe = ProbeResult.OK)
                assertFalse(text.details(probe.copy(snapshot = other)).contains(mismatch))
            }
        }
    }
}
