package io.github.gys0821.wgni

import android.content.Context
import android.content.res.Configuration
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VpnHistoryTest {
    private val app = RuntimeEnvironment.getApplication()
    private val history = ConnectionLog(app)

    private fun localized(tag: String) = app.createConfigurationContext(Configuration().apply {
        setLocale(Locale.forLanguageTag(tag))
    })

    @Test @Config(sdk = [30, 35])
    fun blockReasonsAndPreviousStagesSurviveReopeningAndSwitchingLanguages() {
        val snapshots = VpnBlockReason.entries.flatMap { reason ->
            VpnStage.entries.map { before ->
                Snapshot(stage = Stage.ACTIVE, vpnBlock = reason, vpnBefore = before, perAppVpn = true)
            }
        }
        snapshots.forEach { history.record(true, LogEvent.VPN_BLOCKED, session = 7, snapshot = it) }
        history.record(true, LogEvent.VPN_REAPPROVED, session = 7)
        history.record(true, LogEvent.VPN_AUTO_REAPPROVED, session = 7)
        val entries = ConnectionLog(app).entries()
        val automatic = entries.first()
        assertEquals(LogEvent.VPN_AUTO_REAPPROVED, automatic.event)
        assertFalse(automatic.event.terminal)
        val approval = entries[1]
        assertEquals(LogEvent.VPN_REAPPROVED, approval.event)
        assertFalse(approval.event.terminal)
        val blocked = entries.drop(2)
        assertEquals(snapshots.reversed(), blocked.map { it.snapshot })
        val titles = mutableSetOf<String>()
        for (tag in listOf("en", "ko", "zh-CN")) {
            val context = localized(tag)
            val format = LogText(context)
            titles.add(format.title(blocked.first()))
            assertNotEquals(format.title(approval), format.title(automatic))
            assertFalse(format.isIssue(automatic))
            assertEquals(format.reason(approval), format.reason(automatic))
            assertNull(format.code(automatic))
            assertNull(format.hint(automatic))
            assertFalse(format.isIssue(approval))
            assertEquals(context.getString(R.string.vpn_history_rechecking), format.reason(approval))
            assertNull(format.code(approval))
            assertNull(format.hint(approval))
            for (entry in blocked) {
                val reason = checkNotNull(entry.snapshot?.vpnBlock)
                val before = checkNotNull(entry.snapshot?.vpnBefore)
                assertTrue(format.isIssue(entry))
                assertFalse(entry.event.terminal)
                assertEquals(7L, entry.session)
                assertEquals("${reason.name} · ${before.name}", format.code(entry))
                val detail = context.getString(reason.message) + "\n" + context.getString(before.label)
                assertEquals(detail, format.reason(entry))
                assertTrue(format.export(listOf(entry)).contains(detail))
                assertEquals(context.getString(R.string.hint_vpn_blocked), format.hint(entry))
            }
        }
        assertEquals(3, titles.size)
    }

    @Test fun unknownEvidenceNeverReachesHistoryTextOrDiscardsOtherReadings() {
        val snapshot = Snapshot(stage = Stage.DISCOVERY, route = Route.VPN)
        history.record(true, LogEvent.VPN_BLOCKED, snapshot = snapshot)
        val prefs = app.getSharedPreferences("connection_log", Context.MODE_PRIVATE)
        val row = JSONObject(prefs.getString("1", "")!!)
        val details = row.getJSONObject("snapshot")
        assertFalse(details.has("vpnBlock") || details.has("vpnBefore") || details.has("perAppVpn"))
        details.put("vpnBlock", "private.example").put("vpnBefore", "192.0.2.23")
            .put("perAppVpn", "true")
        prefs.edit().putString("1", row.toString()).apply()
        val entry = history.entries().single()
        assertEquals(snapshot, entry.snapshot)
        val format = LogText(app)
        assertNull(format.reason(entry))
        assertNull(format.code(entry))
        val report = format.export(listOf(entry))
        assertFalse(report.contains("private.example"))
        assertFalse(report.contains("192.0.2.23"))
    }

    @Test fun routeHintReflectsTheRecordedModeBeforeAndAfterNegotiation() {
        history.record(true, LogEvent.ROUTE_CHANGED, snapshot = Snapshot(route = Route.VPN))
        history.record(true, LogEvent.ROUTE_CHANGED, snapshot = Snapshot(perAppVpn = true))
        // Older per-app logs have route counters but no mode flag.
        history.record(true, LogEvent.ROUTE_CHANGED, snapshot = Snapshot(traffic = TrafficSample(
            routes = mapOf(APP_VPN_KEY to RouteSample(false, 0, 0)))))
        val (routed, waiting, normal) = ConnectionLog(app).entries()
        for (tag in listOf("en", "ko", "zh-CN")) {
            val context = localized(tag)
            val format = LogText(context)
            val hint = context.getString(R.string.hint_route_per_app)
            // Settings and history must agree about the relay used by ordinary apps.
            val excludeRelay = when (tag) {
                "ko" -> "Termux는 제외"
                "zh-CN" -> "排除 Termux"
                else -> "exclude Termux"
            }
            assertTrue(excludeRelay in hint)
            assertTrue(context.getString(R.string.app_routes_provider_note).contains(excludeRelay, ignoreCase = true))
            assertTrue("OpenVPN" in hint)
            assertTrue("OpenVPN" in context.getString(R.string.app_routes_confirm))
            for (id in listOf(R.string.hint_route, R.string.app_routes_disable_note)) {
                val ordinary = context.getString(id)
                assertTrue("Termux" in ordinary)
                assertFalse(excludeRelay in ordinary)
            }
            assertEquals(hint, format.hint(routed))
            assertEquals(hint, format.hint(waiting))
            assertEquals(context.getString(R.string.hint_route), format.hint(normal))
            assertNotEquals(hint, format.hint(normal))
        }
    }
}
