package io.github.gys0821.wgni

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectionLogTest {
    private val app = RuntimeEnvironment.getApplication()
    private val history = ConnectionLog(app)
    private val main = shadowOf(Looper.getMainLooper())

    @After fun reset() {
        Link.inspect = null
        Link.reportProbe = null
        Link.listener = null
        Link.show(R.string.idle)
    }

    @Test fun rowsSurviveReopeningAndWrapInInsertionOrder() {
        repeat(107) { history.record(false, LogEvent.RECONNECTING, value = it + 1L) }
        val reopened = ConnectionLog(app)
        assertEquals((107L downTo 8L).toList(), reopened.entries().map { it.value })
        reopened.clear()
        assertTrue(history.entries().isEmpty())
        history.record(true, LogEvent.CONNECTED)
        assertEquals(LogEvent.CONNECTED, reopened.entries().single().event)
    }

    @Test fun malformedOrUnknownRowsDoNotBreakTheLog() {
        repeat(3) { history.record(true, LogEvent.STANDBY) }
        val prefs = app.getSharedPreferences("connection_log", Context.MODE_PRIVATE)
        prefs.edit().putString("2", "bad JSON")
            .putString("3", prefs.getString("3", "")!!.replace("STANDBY", "UNRECOGNIZED")).apply()
        assertEquals(1L, history.entries().single().id)
        history.record(true, LogEvent.STOPPED)
        assertEquals(listOf(4L, 1L), history.entries().map { it.id })
    }

    @Test fun removedBluetoothEventDoesNotHideTheLastSessionOnUpgrade() {
        val session = history.begin(false, Transport.CLASSIC)
        history.record(false, LogEvent.CONNECTED, session = session, transport = Transport.CLASSIC)
        val prefs = app.getSharedPreferences("connection_log", Context.MODE_PRIVATE)
        prefs.edit().putString("2", prefs.getString("2", "")!!.replace("CONNECTED", "APP_NETWORK")).apply()
        assertEquals(LogEvent.START, history.entries(1).single().event)
        history.recoverInterrupted()
        assertEquals(listOf(LogEvent.UNFINISHED, LogEvent.START), history.entries().map { it.event })
    }

    @Test fun diagnosticsShowAnIssueOnlyWhenThereIsOne() {
        val diagnostics = Robolectric.buildActivity(DiagnosticsActivity::class.java).setup()
        val screen = diagnostics.get()
        val recent = screen.findViewById<View>(R.id.recent_issue)
        assertFalse(recent.isShown)
        history.record(false, LogEvent.VPN_DROP)
        main.idle()
        assertTrue(recent.isShown)
        assertEquals(app.getString(R.string.log_drop), screen.findViewById<TextView>(R.id.issue_title).text)
        assertFalse(screen.findViewById<TextView>(R.id.issue_details).text.contains(app.getString(R.string.hint_drop)))
        history.clear()
        main.idle()
        assertFalse(recent.isShown)
        diagnostics.pause().stop().destroy()
    }

    @Test fun mainOpensLogAndDiagnosticsSeparatelyWithoutLoggingNavigation() {
        val mainScreen = Robolectric.buildActivity(MainActivity::class.java).setup()
        val home = mainScreen.get()
        for (id in listOf(R.id.receiver, R.id.provider, R.id.open_log)) {
            home.findViewById<View>(id).performClick()
        }
        assertEquals(ConnectionLogActivity::class.java.name, shadowOf(home).nextStartedActivity.component?.className)
        home.findViewById<View>(R.id.open_diagnostics).performClick()
        assertEquals(DiagnosticsActivity::class.java.name, shadowOf(home).nextStartedActivity.component?.className)
        assertTrue(history.entries().isEmpty())
        mainScreen.pause().stop().destroy()
    }

    @Test @Config(sdk = [30, 35])
    fun liveUpdatesAndConfirmedClearLeaveSharingAndSettingsAlone() {
        val choices = app.getSharedPreferences("choices", Context.MODE_PRIVATE)
        choices.edit().putBoolean(RECEIVER_AUTO_SWITCH, true).apply()
        val deadline = SystemClock.elapsedRealtime() + 60000
        Link.deadlineMs = deadline
        Link.changeTimer = { fail("The log must not change the timer") }
        Link.show(R.string.active, true)
        val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
        val screen = controller.get()
        val list = screen.findViewById<ListView>(R.id.log_entries)
        val clear = screen.findViewById<Button>(R.id.clear_log)
        assertFalse(clear.isEnabled)
        assertFalse(screen.findViewById<View>(R.id.log_actions).isShown)
        assertEquals(View.VISIBLE, list.emptyView.visibility)
        history.record(true, LogEvent.CONNECTED)
        history.record(true, LogEvent.RETURN, fault = Fault.HEARTBEAT, value = 1)
        main.idle()
        assertEquals(2, list.count)
        assertTrue(screen.findViewById<View>(R.id.log_actions).isShown)
        val first = list.adapter.getView(0, null, list)
        assertEquals("HEARTBEAT", first.findViewById<TextView>(R.id.log_fault).text)
        assertTrue(first.findViewById<TextView>(R.id.log_time).text.matches(Regex("[0-9]{2}:[0-9]{2}:[0-9]{2}")))
        val recycled = list.adapter.getView(1, first, list)
        assertEquals(View.GONE, recycled.findViewById<View>(R.id.log_fault).visibility)
        assertEquals(View.GONE, recycled.findViewById<View>(R.id.log_reason).visibility)
        for (choice in listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)) {
            assertTrue(clear.isEnabled)
            clear.performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(choice).performClick()
            main.idle()
            assertEquals(if (choice == AlertDialog.BUTTON_NEGATIVE) 2 else 0, list.count)
        }
        assertEquals(View.VISIBLE, list.emptyView.visibility)
        assertFalse(clear.isEnabled)
        assertTrue(choices.getBoolean(RECEIVER_AUTO_SWITCH, false))
        assertEquals(true, Link.provider)
        assertEquals(deadline, Link.deadlineMs)
        assertNotNull(Link.changeTimer)
        assertNull(shadowOf(app).nextStartedService)
        controller.pause().stop()
        history.record(true, LogEvent.EXPIRED)
        main.idle()
        assertEquals(0, list.count)
        controller.restart().start().resume()
        assertEquals(1, list.count)
        screen.findViewById<View>(R.id.back).performClick()
        assertTrue(screen.isFinishing)
        controller.pause().stop().destroy()
    }

    @Test @Config(sdk = [30])
    fun storedEventsAndReasonsFollowLanguage() {
        history.record(true, LogEvent.FAILED, R.string.mobile)
        for (tag in listOf("en", "zh-CN", "ko")) {
            app.getSharedPreferences("choices", Context.MODE_PRIVATE).edit().putString(AppLanguage.KEY, tag).apply()
            val localized = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
            val list = controller.get().findViewById<ListView>(R.id.log_entries)
            val row = list.adapter.getView(0, null, list)
            assertEquals(localized.getString(R.string.log_failed), row.findViewById<TextView>(R.id.log_event).text)
            assertEquals(localized.getString(R.string.mobile), row.findViewById<TextView>(R.id.log_reason).text)
            assertTrue(row.findViewById<TextView>(R.id.log_context).text.contains(localized.getString(R.string.provider)))
            controller.pause().stop().destroy()
        }
    }

    @Test fun interruptionIsNotInferredFromAVisibleSessionOrReportedTwice() {
        val first = history.begin(true)
        Link.inspect = { Snapshot() }
        history.record(true, LogEvent.STANDBY, session = first)
        history.recoverInterrupted()
        assertEquals(LogEvent.STANDBY, history.entries().first().event)
        history.clear()
        history.record(true, LogEvent.CONNECTED, session = first)
        Link.inspect = null
        val reopened = ConnectionLog(app)
        reopened.recoverInterrupted()
        reopened.recoverInterrupted()
        val interruption = reopened.entries().single { it.event == LogEvent.UNFINISHED }
        assertEquals(first, interruption.session)
        val second = reopened.begin(false)
        assertNotEquals(first, second)
        reopened.record(false, LogEvent.STOPPED, session = second)
        reopened.recoverInterrupted()
        assertEquals(LogEvent.STOPPED, reopened.entries().first().event)
    }

    @Test fun oldRowsRemainReadableAndInvalidEvidenceIsIgnored() {
        history.record(false, LogEvent.LOST, fault = Fault.PEER_READ)
        val prefs = app.getSharedPreferences("connection_log", Context.MODE_PRIVATE)
        val row = org.json.JSONObject(prefs.getString("1", "")!!)
        assertFalse(row.has("fixed"))
        row.put("fixed", false) // Legacy rows included the retired mode flag.
        row.put("snapshot", org.json.JSONObject().put("stage", "private.example"))
        prefs.edit().putString("1", row.toString()).apply()
        val entry = history.entries().single()
        assertEquals(Fault.PEER_READ, entry.fault)
        assertNull(entry.snapshot)
        assertFalse(LogText(app).export(listOf(entry)).contains("private.example"))
    }

    @Test fun mixedHistoryRetainsTheOriginalTransportAcrossUpgradeAndRecovery() {
        history.record(true, LogEvent.STOPPED, snapshot = Snapshot(channels = listOf(5180)))
        val prefs = app.getSharedPreferences("connection_log", Context.MODE_PRIVATE)
        val legacy = org.json.JSONObject(prefs.getString("1", "")!!).apply {
            remove("transport")
            getJSONObject("snapshot").remove("transport")
        }
        prefs.edit().putString("1", legacy.toString()).apply()
        val first = history.begin(false, Transport.CLASSIC)
        history.record(false, LogEvent.RETRY, fault = Fault.BT_CONNECT, session = first,
            snapshot = Snapshot(stage = Stage.DISCOVERY, transport = Transport.CLASSIC))
        val next = ConnectionLog(app)
        val second = next.begin(true, Transport.CODED)
        next.record(true, LogEvent.FAILED, R.string.bt_permission, session = second, transport = Transport.CODED)
        val third = next.begin(true, Transport.AUTO)
        next.record(true, LogEvent.FAILED, R.string.auto_unavailable, session = third, transport = Transport.AUTO)
        val items = next.entries().reversed()
        assertEquals(listOf(LogEvent.STOPPED, LogEvent.START, LogEvent.RETRY, LogEvent.UNFINISHED,
            LogEvent.START, LogEvent.FAILED, LogEvent.START, LogEvent.FAILED), items.map { it.event })
        assertEquals(Transport.AWARE, items.first().transport)
        assertEquals(Transport.AWARE, items.first().snapshot?.transport)
        assertTrue(items.filter { it.session == first }.all { it.transport == Transport.CLASSIC })
        assertTrue(items.filter { it.session == second }.all { it.transport == Transport.CODED })
        assertTrue(items.filter { it.session == third }.all { it.transport == Transport.AUTO })
        assertEquals(Transport.CLASSIC, items[2].snapshot?.transport)
        assertEquals(listOf(R.string.bt_permission, R.string.auto_unavailable),
            items.filter { it.event == LogEvent.FAILED }.map { it.reason })
        val log = LogText(app).export(items)
        for (transport in Transport.entries) assertTrue(log.contains(app.getString(transport.label)))
        assertTrue(log.contains("5180 MHz"))
    }

    @Test fun autoStandbyAndIndividualMethodFailuresShareOneSessionWithTheWinningMethod() {
        val session = history.begin(true, Transport.AUTO)
        val standby = Snapshot(stage = Stage.DISCOVERY, transport = Transport.AUTO)
        history.record(true, LogEvent.SEARCH, session = session, snapshot = standby)
        history.record(true, LogEvent.METHOD_FAILED, fault = Fault.BT_ADVERTISE, session = session,
            snapshot = standby, transport = Transport.CODED)
        history.record(true, LogEvent.METHOD_FAILED, R.string.bt_visibility, session = session,
            transport = Transport.CLASSIC)
        history.record(true, LogEvent.CONNECTED, session = session, snapshot = Snapshot(stage = Stage.ACTIVE))
        val entries = ConnectionLog(app).entries().reversed()
        assertEquals(listOf(Transport.AUTO, Transport.AUTO, Transport.CODED, Transport.CLASSIC, Transport.AWARE),
            entries.map { it.transport })
        assertTrue(entries.all { it.session == session && !it.event.terminal })
        assertEquals(Transport.CODED, entries[2].snapshot?.transport)
        assertEquals(Fault.BT_ADVERTISE.message, entries[2].reason)
        assertEquals(R.string.bt_visibility, entries[3].reason)
        for (tag in listOf("en", "ko", "zh-CN")) {
            val locale = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(locale)
            assertEquals(locale.getString(R.string.stage_auto_discovery), format.title(entries[1]))
            val issues = entries.filter(format::isIssue)
            assertEquals(entries.subList(2, 4), issues)
            for (issue in issues) {
                assertEquals(locale.getString(R.string.log_method_failed, locale.getString(issue.transport.label)),
                    format.issueTitle(issue))
            }
            val readings = Stage.entries.joinToString { format.readings(standby.copy(stage = it), true, live = true) }
            assertTrue(readings.contains(locale.getString(Transport.AUTO.label)))
            assertTrue(readings.contains(format.title(entries[1])))
            for (channel in listOf("RFCOMM", "LE L2CAP CoC", "Wi-Fi Aware", locale.getString(R.string.stage_bt_transfer))) {
                assertFalse(readings.contains(channel))
            }
        }
    }

    @Test fun switchHistoryAndExportKeepTheTargetAndFailureWithoutClosingTheSession() {
        val session = history.begin(false)
        history.record(false, LogEvent.SWITCHING, R.string.switching, session = session, transport = Transport.CLASSIC)
        history.record(false, LogEvent.SWITCH_FAILED, R.string.switch_failed, fault = Fault.BT_CONNECT,
            session = session, transport = Transport.CLASSIC)
        history.record(false, LogEvent.SWITCHING, session = session, transport = Transport.CODED)
        history.record(false, LogEvent.SWITCHED, session = session, transport = Transport.CODED)
        val reopened = ConnectionLog(app)
        val switches = reopened.entries().reversed().drop(1)
        assertEquals(listOf(Transport.CLASSIC, Transport.CLASSIC, Transport.CODED, Transport.CODED),
            switches.map { it.transport })
        assertTrue(switches.all { it.session == session && !it.event.terminal })
        assertEquals(R.string.switching, switches[0].reason)
        assertEquals(R.string.switch_failed, switches[1].reason)
        for (tag in listOf("en", "ko", "zh-CN")) {
            val locale = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(locale)
            assertEquals(switches[1], switches.single(format::isIssue))
            assertEquals(format.title(switches[1]), format.issueTitle(switches[1]))
            val output = format.export(switches)
            assertTrue(output.contains("BT_CONNECT"))
            for (entry in switches) {
                val title = locale.getString(entry.event.title, locale.getString(entry.transport.label))
                assertTrue(output.contains("${entry.event.name}  $title"))
            }
        }
        reopened.recoverInterrupted()
        val end = reopened.entries().first()
        assertEquals(LogEvent.UNFINISHED, end.event)
        assertEquals(session, end.session)
        assertEquals(Transport.CODED, end.transport)
    }

    @Test fun standbyAndDirectRequestsRemainDistinctFromAnActiveMethodChange() {
        val active = Snapshot(stage = Stage.ACTIVE, transport = Transport.CODED)
        history.record(true, LogEvent.CONNECTED, snapshot = active)
        history.record(true, LogEvent.STANDBY_LOW, snapshot = active.copy(standbyFast = false))
        history.record(true, LogEvent.STANDBY_FAST, R.string.direct_recovery, snapshot = active.copy(standbyFast = true))
        history.record(false, LogEvent.DIRECT_REQUEST, R.string.direct_switching, transport = Transport.CLASSIC)
        val entries = ConnectionLog(app).entries().reversed()
        val (connected, low, fast, request) = entries
        assertNull(connected.snapshot?.standbyFast)
        assertEquals(false, low.snapshot?.standbyFast)
        assertEquals(true, fast.snapshot?.standbyFast)
        assertEquals(Transport.CODED, fast.transport)
        assertEquals(R.string.direct_recovery, fast.reason)
        assertEquals(R.string.direct_switching, request.reason)
        assertTrue(entries.none { it.event.issue || it.event.terminal })
        for (tag in listOf("en", "ko", "zh-CN")) {
            val locale = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(locale)
            val output = format.export(entries)
            assertEquals(locale.getString(R.string.log_direct_request, locale.getString(Transport.CLASSIC.label)),
                format.title(request))
            assertTrue(output.contains(format.title(request)))
            for (entry in listOf(low, fast)) {
                val label = format.title(entry)
                assertTrue(output.contains(label))
                assertTrue(format.readings(requireNotNull(entry.snapshot), true, live = true).contains(label))
                assertFalse(format.readings(active, true, live = true).contains(label))
            }
        }
    }

    @Test fun switchTimeoutAndRollbackDoNotMislabelTheRequestedMethod() {
        history.record(true, LogEvent.SWITCH_FAILED, R.string.switch_failed,
            snapshot = Snapshot(stage = Stage.DISCOVERY, transport = Transport.AUTO))
        history.record(false, LogEvent.SWITCH_FAILED,
            snapshot = Snapshot(stage = Stage.ACTIVE, transport = Transport.CLASSIC))
        val (restored, timeout) = history.entries()
        val format = LogText(app)
        assertEquals(app.getString(R.string.log_switch_restored, app.getString(Transport.CLASSIC.label)),
            format.issueTitle(restored))
        assertEquals(app.getString(R.string.log_switch_timeout), format.title(timeout))
    }

    @Test fun bluetoothDiagnosticsAndExportUseLocalLabelsWithoutAddressesOrAwareHints() {
        val secrets = listOf("22:33:44:55:66:77", "My receiver", PairCode.generate(), java.util.UUID.randomUUID().toString())
        val snapshot = Snapshot(stage = Stage.PATH, transport = Transport.CODED,
            error = ErrorInfo.from(IOException(secrets.joinToString())))
        history.record(false, LogEvent.FAILED, fault = Fault.BT_PHY, snapshot = snapshot)
        history.record(true, LogEvent.WRITE_STALL, snapshot = Snapshot(stage = Stage.ACTIVE,
            transport = Transport.CLASSIC, traffic = TrafficSample(writeMs = 6_000)))
        val entries = history.entries()
        val stored = app.getSharedPreferences("connection_log", Context.MODE_PRIVATE).all.toString()
        for (tag in listOf("en", "ko", "zh-CN")) {
            val locale = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(locale)
            val output = format.export(entries)
            assertEquals(locale.getString(R.string.log_bt_phy), format.issueTitle(entries.last()))
            for (id in listOf(Transport.CODED.label, Transport.CLASSIC.label, R.string.bt_phy_error,
                R.string.hint_bt_write, R.string.stage_coded_channel)) assertTrue(output.contains(locale.getString(id)))
            assertTrue(output.contains("BT_PHY · IOException"))
            assertTrue(output.contains("RFCOMM"))
            assertFalse(output.contains("Wi-Fi Aware"))
            assertFalse(output.contains(locale.getString(R.string.diag_coded_phy)))
            for (value in secrets) {
                assertFalse(stored.contains(value))
                assertFalse(output.contains(value))
            }
        }
    }

    @Test fun classicDiscoverySummaryAndVisibilitySurviveReopeningInEveryLanguage() {
        val initial = Snapshot(stage = Stage.DISCOVERY, transport = Transport.CLASSIC)
        val scan = initial.copy(classic = ClassicStats(found = 12, queried = 8, missed = 4, timedOut = 2,
            matched = true, late = true))
        history.record(false, LogEvent.CLASSIC_SEARCH, snapshot = scan)
        history.record(true, LogEvent.CLASSIC_VISIBLE, snapshot = initial.copy(classicVisible = true))
        history.record(true, LogEvent.CLASSIC_HIDDEN, snapshot = initial.copy(classicVisible = false))
        val entries = ConnectionLog(app).entries().reversed()
        assertEquals(scan, entries.first().snapshot)
        assertEquals(listOf(null, true, false), entries.map { it.snapshot?.classicVisible })
        assertTrue(entries.none { it.event.issue || it.event.terminal })
        val reused = initial.copy(classic = ClassicStats(reused = true))
        assertEquals(reused, Snapshot.read(reused.json()))
        assertEquals(initial, Snapshot.read(initial.json()))
        for (tag in listOf("en", "ko", "zh-CN")) {
            val locale = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(locale)
            val export = format.export(entries)
            for (entry in entries) assertEquals(locale.getString(entry.event.title), format.title(entry))
            val live = format.readings(scan, false, live = true)
            for (line in listOf(locale.getString(R.string.diag_classic_search, 12, 8),
                locale.getString(R.string.diag_classic_results, 4, 2), locale.getString(R.string.diag_classic_late))) {
                assertTrue(live.contains(line))
                assertTrue(export.contains(line))
            }
            val unconfirmed = locale.getString(R.string.hint_classic_hidden)
            assertTrue(format.details(entries.last()).contains(unconfirmed))
            assertFalse(format.details(entries[1]).contains(unconfirmed))
            assertFalse(format.readings(initial, true, live = true).contains(unconfirmed))
            assertTrue(format.readings(reused, false).contains(locale.getString(R.string.diag_classic_reused)))
            assertFalse(format.readings(reused, false).contains(locale.getString(R.string.diag_classic_unmatched)))
            val empty = initial.copy(classic = ClassicStats())
            assertTrue(format.readings(empty, false).contains(locale.getString(R.string.diag_classic_unmatched)))
            val match = initial.copy(classic = ClassicStats(matched = true))
            assertTrue(format.readings(match, false).contains(locale.getString(R.string.diag_classic_matched)))
        }
    }

    @Test fun auxiliarySearchAndCancellationKeepTheLiveTransportAndDoNotReportAnIssue() {
        val active = Snapshot(stage = Stage.ACTIVE, transport = Transport.AWARE, channels = listOf(5180),
            assisting = setOf(Transport.CODED), switchTarget = Transport.CLASSIC)
        val events = listOf(LogEvent.ASSIST_START, LogEvent.ASSIST_FOUND, LogEvent.ASSIST_FAILED)
        for (event in events) {
            history.record(false, event, snapshot = active, transport = Transport.CODED,
                fault = if (event == LogEvent.ASSIST_FAILED) Fault.BT_SCAN else null)
        }
        history.record(false, LogEvent.SWITCH_CANCELLED, snapshot = active, transport = Transport.CLASSIC)
        val entries = ConnectionLog(app).entries().reversed()
        assertEquals(events + LogEvent.SWITCH_CANCELLED, entries.map { it.event })
        assertTrue(entries.all { it.snapshot == active && !it.event.terminal })
        for (tag in listOf("en", "ko", "zh-CN")) {
            val locale = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(locale)
            val live = format.readings(active, false, live = true)
            val export = format.export(entries)
            assertTrue(entries.none(format::isIssue))
            assertTrue(entries.all { format.hint(it) == null })
            for (entry in entries) {
                val target = if (entry.event == LogEvent.SWITCH_CANCELLED) Transport.CLASSIC else Transport.CODED
                val title = locale.getString(entry.event.title, locale.getString(target.label))
                assertEquals(title, format.title(entry))
                assertTrue(export.contains(title))
            }
            for (line in listOf(locale.getString(R.string.diag_switch_target, locale.getString(Transport.CLASSIC.label)),
                locale.getString(R.string.diag_assisting, locale.getString(Transport.CODED.label)), "5180 MHz")) {
                assertTrue(live.contains(line))
                assertTrue(export.contains(line))
            }
            assertFalse(export.contains(locale.getString(R.string.diag_coded_phy)))
            assertFalse(export.contains("RFCOMM"))
        }
    }

    @Test fun discoveryEvidenceOnlyAcceptsKnownTransportNamesAndCounts() {
        val secrets = listOf("22:33:44:55:66:77", PairCode.generate(), java.util.UUID.randomUUID().toString())
        val sample = Snapshot(classic = ClassicStats(), assisting = setOf(Transport.AWARE, Transport.CODED))
        val json = sample.json()
        json.getJSONArray("assisting").put(secrets[0])
        json.put("switchTarget", secrets[1])
        json.getJSONObject("classic").put("service", secrets[2])
        val decoded = Snapshot.read(json)
        assertEquals(sample, decoded)
        history.record(false, LogEvent.CLASSIC_SEARCH, snapshot = decoded)
        val stored = app.getSharedPreferences("connection_log", Context.MODE_PRIVATE).all.toString()
        val output = LogText(app).export(history.entries())
        for (value in secrets) {
            assertFalse(stored.contains(value))
            assertFalse(output.contains(value))
        }
    }

    @Test fun classicVisibilityAndDiscoveryAreDistinctFromLegacyPairingFailures() {
        history.record(false, LogEvent.FAILED, fault = Fault.BT_PAIR, transport = Transport.CLASSIC)
        history.record(true, LogEvent.FAILED, R.string.bt_visibility, transport = Transport.CLASSIC)
        history.record(false, LogEvent.SEARCH, transport = Transport.CLASSIC)
        history.record(false, LogEvent.CONNECTING, transport = Transport.CLASSIC)
        val (connecting, search, visibility, legacy) = ConnectionLog(app).entries()
        val format = LogText(app)
        assertEquals(Fault.BT_PAIR, legacy.fault)
        assertEquals(app.getString(R.string.bt_pair_first), format.reason(legacy))
        assertEquals(app.getString(R.string.bt_visibility), format.reason(visibility))
        assertEquals(app.getString(R.string.log_bt_visibility), format.issueTitle(visibility))
        assertEquals(app.getString(R.string.stage_classic_scan), format.title(search))
        assertEquals(app.getString(R.string.stage_rfcomm_match), format.title(connecting))

        val scan = Snapshot(stage = Stage.DISCOVERY, transport = Transport.CLASSIC)
        val path = scan.copy(stage = Stage.PATH)
        assertTrue(format.readings(scan, true, live = true).contains(app.getString(R.string.stage_rfcomm_listen)))
        assertTrue(format.readings(scan, false, live = true).contains(format.title(search)))
        assertTrue(format.readings(path, false, live = true).contains(format.title(connecting)))
        assertTrue(format.readings(path, true, live = true).contains(app.getString(R.string.stage_rfcomm_connect)))
    }

    @Test fun scanAndConnectionFaultsExplainAutomaticDiscoveryInBothModes() {
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            history.record(false, LogEvent.FAILED, fault = Fault.BT_SCAN, transport = transport)
            history.record(false, LogEvent.FAILED, fault = Fault.BT_CONNECT, transport = transport)
            history.record(false, LogEvent.FAILED, R.string.timeout,
                snapshot = Snapshot(stage = Stage.TRANSFER, transport = transport))
        }
        val entries = history.entries()
        for (tag in listOf("en", "ko", "zh-CN")) {
            val locale = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(locale)
            for (entry in entries) {
                val hint = when {
                    entry.snapshot?.stage == Stage.TRANSFER -> R.string.hint_bt_transfer
                    entry.transport == Transport.CLASSIC -> R.string.hint_rfcomm
                    else -> R.string.hint_coded
                }
                assertEquals(locale.getString(hint), format.hint(entry))
                if (entry.fault == Fault.BT_SCAN) {
                    assertEquals(locale.getString(R.string.log_bt_scan), format.issueTitle(entry))
                }
            }
            val output = format.export(entries)
            for (word in listOf("pair", "페어링", "配对")) assertFalse(output.contains(word, ignoreCase = true))
        }
    }

    @Test fun automaticSwitchHistoryAndExportIdentifyTheTargetInEveryLanguage() {
        val methods = listOf(Transport.AWARE, Transport.CLASSIC, Transport.CODED)
        for (method in methods) history.record(false, LogEvent.AUTO_SWITCH, transport = method)
        val entries = ConnectionLog(app).entries().reversed()
        assertEquals(methods, entries.map { it.transport })
        assertTrue(entries.none { it.event.issue || it.event.terminal })
        for (tag in listOf("en", "ko", "zh-CN")) {
            val locale = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(locale)
            val output = format.export(entries)
            for (entry in entries) {
                val title = locale.getString(R.string.auto_switch_to, locale.getString(entry.transport.label))
                assertEquals(title, format.title(entry))
                assertTrue(output.contains("AUTO_SWITCH  $title"))
            }
        }
    }

    @Test fun liveDiagnosticsReportCodedPhyOnlyAfterConnectionOnB() {
        val coded = Snapshot(stage = Stage.ACTIVE, transport = Transport.CODED, channels = listOf(5180),
            traffic = TrafficSample(tcpAttempts = 3, peerAgeMs = 500, pings = 2, pongs = 1),
            dns = DnsSample(0, 1, 2, 16, 5))
        val confirmed = app.getString(R.string.diag_coded_phy)
        val format = LogText(app)
        assertFalse(format.readings(coded, true, live = true).contains(confirmed))
        Link.show(R.string.active, false)
        Link.inspect = { coded }
        val controller = Robolectric.buildActivity(DiagnosticsActivity::class.java).setup()
        val screen = controller.get()
        val details = screen.findViewById<TextView>(R.id.live_readings)
        assertTrue(details.text.contains(screen.getString(Transport.CODED.label)))
        assertTrue(details.text.contains("LE L2CAP CoC"))
        assertTrue(details.text.contains(confirmed))
        assertTrue(details.text.contains("RCODE 5"))
        assertTrue(details.text.contains(screen.getString(R.string.diag_heartbeat, 2, 1)))
        assertFalse(details.text.contains("5180"))
        assertFalse(details.text.contains(screen.getString(R.string.diag_connects, 3)))
        Link.inspect = { Snapshot(stage = Stage.DISCOVERY, transport = Transport.CODED) }
        main.idleFor(java.time.Duration.ofSeconds(1))
        assertTrue(details.text.contains(screen.getString(R.string.stage_coded_scan)))
        assertFalse(details.text.contains(confirmed))
        Link.inspect = { coded.copy(transport = Transport.CLASSIC) }
        main.idleFor(java.time.Duration.ofSeconds(1))
        assertTrue(details.text.contains(screen.getString(Transport.CLASSIC.label)))
        assertTrue(details.text.contains("RFCOMM"))
        assertFalse(details.text.contains("LE L2CAP CoC"))
        assertFalse(details.text.contains(confirmed))
        controller.pause().stop().destroy()
    }

    private fun AdaptiveColumns.resize(widthDp: Int) {
        val density = resources.displayMetrics.density
        val width = (widthDp * density).toInt()
        val height = if (id == R.id.log_columns)
            View.MeasureSpec.makeMeasureSpec((500 * density).toInt(), View.MeasureSpec.EXACTLY)
        else View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), height)
        layout(0, 0, width, measuredHeight)
    }

    @Test @Config(sdk = [30, 35], qualifiers = "ko-rKR-w1000dp-h740dp-land")
    fun wideLogKeepsTheSelectedEventWhenEntriesArriveAndAfterRecreation() {
        history.record(false, LogEvent.VPN_DROP, snapshot = Snapshot(stage = Stage.ACTIVE, channels = listOf(5180)))
        history.record(false, LogEvent.STOPPED)
        val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
        val screen = controller.get()
        val format = LogText(screen)
        val columns = screen.findViewById<AdaptiveColumns>(R.id.log_columns)
        val list = screen.findViewById<ListView>(R.id.log_entries)
        val details = screen.findViewById<View>(R.id.log_detail_scroll)
        val body = screen.findViewById<TextView>(R.id.log_detail_body)
        columns.resize(960)
        assertTrue(screen.findViewById<View>(R.id.log_history).right < details.left)
        val (latest, older) = history.entries()
        assertEquals(format.details(latest), body.text.toString())
        val first = list.adapter.getView(0, null, list)
        assertTrue(first.isActivated)
        assertNotNull(first.findViewById<TextView>(R.id.log_event).compoundDrawablesRelative[0])
        list.performItemClick(list.adapter.getView(1, null, list), 1, older.id)
        assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.isShowing == true)
        assertEquals(format.title(older), screen.findViewById<TextView>(R.id.log_detail_title).text)
        assertEquals(format.details(older), body.text.toString())
        val recycled = list.adapter.getView(0, first, list)
        assertFalse(recycled.isActivated)
        assertNull(recycled.stateDescription)

        history.record(true, LogEvent.CONNECTED)
        main.idle()
        assertEquals(format.details(older), body.text.toString())
        val selected = list.adapter.getView(2, recycled, list)
        assertTrue(selected.isActivated)
        assertEquals(screen.getString(R.string.log_selected), selected.stateDescription)
        controller.recreate()
        val restored = controller.get()
        restored.findViewById<AdaptiveColumns>(R.id.log_columns).resize(960)
        val restoredBody = restored.findViewById<TextView>(R.id.log_detail_body)
        assertEquals(format.details(older), restoredBody.text.toString())
        history.clear()
        main.idle()
        assertEquals(View.VISIBLE, restored.findViewById<View>(R.id.log_empty).visibility)
        assertEquals(View.GONE, restored.findViewById<View>(R.id.log_detail_scroll).visibility)
        assertTrue(restoredBody.text.isEmpty())
        history.record(true, LogEvent.STANDBY)
        main.idle()
        assertEquals(format.details(history.entries().single()), restoredBody.text.toString())
        controller.pause().stop().destroy()
    }

    @Test fun logSwitchesBetweenDialogAndDetailPaneAndReplacesAnEvictedEvent() {
        repeat(ConnectionLog.LIMIT) { history.record(false, LogEvent.RECONNECTING, value = it + 1L) }
        val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
        val screen = controller.get()
        val columns = screen.findViewById<AdaptiveColumns>(R.id.log_columns)
        val list = screen.findViewById<ListView>(R.id.log_entries)
        val pane = screen.findViewById<View>(R.id.log_detail_scroll)
        val body = screen.findViewById<TextView>(R.id.log_detail_body)
        columns.resize(960)
        assertEquals(View.VISIBLE, pane.visibility)
        columns.resize(360)
        assertEquals(View.GONE, pane.visibility)
        assertEquals(columns.width, list.width)
        val last = list.adapter.count - 1
        list.performItemClick(list.adapter.getView(last, null, list), last, list.adapter.getItemId(last))
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        columns.resize(960)
        assertFalse(dialog.isShowing)
        assertEquals(shadowOf(dialog).message.toString(), body.text.toString())
        history.record(true, LogEvent.STOPPED)
        main.idle()
        columns.resize(960)
        assertEquals(LogText(screen).details(history.entries().first()), body.text.toString())
        assertTrue(list.adapter.getView(0, null, list).isActivated)
        controller.pause().stop().destroy()
    }

    @Test fun diagnosticsKeepChecksTogetherAndOnlySplitWhenReadingsAreAvailable() {
        Link.show(R.string.active, false)
        Link.inspect = { Snapshot(stage = Stage.ACTIVE, channels = listOf(5180)) }
        Link.reportProbe = { _, _ -> fail("Unexpected network check") }
        val controller = Robolectric.buildActivity(DiagnosticsActivity::class.java).setup()
        val screen = controller.get()
        val columns = screen.findViewById<AdaptiveColumns>(R.id.diagnostics_columns)
        val overview = screen.findViewById<View>(R.id.diagnostics_overview)
        val details = screen.findViewById<View>(R.id.live_details)
        columns.resize(960)
        assertEquals(overview.top, details.top)
        assertTrue(overview.right < details.left)
        assertTrue(overview.findViewById<View>(R.id.check_internet).isShown)
        assertTrue(details.findViewById<TextView>(R.id.live_readings).text.contains("5180"))
        columns.resize(360)
        assertTrue(overview.bottom < details.top)
        Link.show(R.string.idle)
        history.record(false, LogEvent.STOPPED)
        main.idle()
        columns.resize(960)
        assertEquals(View.GONE, details.visibility)
        assertEquals(columns.width, overview.width)
        controller.pause().stop().destroy()
    }

    @Test @Config(sdk = [30, 35])
    fun eventAndRecentIssueOpenSameSnapshotAndExportUsesDocumentPicker() {
        val session = history.begin(false)
        val details = Snapshot(stage = Stage.ACTIVE, channels = listOf(5180), elapsedMs = 22000,
            traffic = TrafficSample(sent = 3800, received = 400, dropped = 7, pings = 2, pongs = 1),
            dns = DnsSample(0, 1, 2, 16, 5))
        history.record(false, LogEvent.VPN_DROP, session = session, snapshot = details)
        history.record(false, LogEvent.STOPPED, session = session)
        val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
        val screen = controller.get()
        val list = screen.findViewById<ListView>(R.id.log_entries)
        assertTrue(list.adapter.isEnabled(1))
        list.performItemClick(list.adapter.getView(1, null, list), 1, 2)
        val first = ShadowAlertDialog.getLatestAlertDialog()
        val content = shadowOf(first).message.toString()
        assertTrue(content.contains("5180 MHz"))
        assertTrue(content.contains("RCODE 5"))
        assertTrue(content.contains(screen.getString(R.string.hint_drop)))
        first.dismiss()

        val diagController = Robolectric.buildActivity(DiagnosticsActivity::class.java).setup()
        val diagScreen = diagController.get()
        assertNull(screen.findViewById<View>(R.id.log_diagnostics))
        assertNull(diagScreen.findViewById<View>(R.id.log_entries))
        assertNull(diagScreen.findViewById<View>(R.id.export_log))
        assertEquals(View.GONE, diagScreen.findViewById<View>(R.id.check_internet).visibility)
        assertEquals(diagScreen.getString(R.string.log_drop), diagScreen.findViewById<TextView>(R.id.issue_title).text)
        diagScreen.findViewById<View>(R.id.show_issue).performClick()
        val recent = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(content, shadowOf(recent).message.toString())
        recent.dismiss()
        diagScreen.findViewById<View>(R.id.back).performClick()
        assertTrue(diagScreen.isFinishing)
        diagController.pause().stop().destroy()

        val export = screen.findViewById<View>(R.id.export_log)
        assertEquals(screen.getString(R.string.log_export), export.contentDescription)
        assertEquals(export.contentDescription, export.tooltipText)
        export.performClick()
        val intent = shadowOf(screen).nextStartedActivity
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals("text/plain", intent.type)
        assertFalse(intent.hasExtra(Intent.EXTRA_TEXT))
        val uri = Uri.parse("content://test/wgni.txt")
        val closed = CountDownLatch(1)
        val output = object : ByteArrayOutputStream() {
            override fun close() = closed.countDown()
        }
        shadowOf(app.contentResolver).registerOutputStreamSupplier(uri) { output }
        shadowOf(screen).receiveResult(intent, Activity.RESULT_OK, Intent().setData(uri))
        assertTrue(closed.await(3, TimeUnit.SECONDS))
        assertTrue(output.toString("UTF-8").contains(content))
        assertEquals(LogText(app).export(history.entries()), output.toString("UTF-8"))
        main.idle()
        controller.pause().stop().destroy()
    }

    @Test fun diagnosticsShowCurrentProbeAndCancelOnReconnect() {
        Link.show(R.string.active, false)
        Link.inspect = { Snapshot(stage = Stage.ACTIVE) }
        Link.reportProbe = { _, _ -> fail("Unexpected network check") }
        val controller = Robolectric.buildActivity(DiagnosticsActivity::class.java).setup()
        val screen = controller.get()
        val action = screen.findViewById<Button>(R.id.check_internet)
        assertEquals(View.VISIBLE, action.visibility)
        history.record(false, LogEvent.PROBE_OK, snapshot = Snapshot(probe = ProbeResult.OK, probeMs = 270))
        main.idle()
        val result = screen.findViewById<TextView>(R.id.probe_result)
        assertTrue(result.text.contains("270"))
        action.performClick()
        val confirmation = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(confirmation.isShowing)
        Link.reportProbe = null
        Link.show(R.string.recovering, false)
        history.record(false, LogEvent.RETRY, value = 2)
        main.idle()
        assertFalse(confirmation.isShowing)
        assertEquals(View.GONE, action.visibility)
        history.record(false, LogEvent.RECOVERED)
        main.idle()
        assertEquals(View.GONE, result.visibility)
        history.record(false, LogEvent.PROBE_OK, snapshot = Snapshot(probe = ProbeResult.OK, probeMs = 368))
        main.idle()
        assertTrue(result.text.contains("368"))
        history.record(false, LogEvent.SWITCHING, transport = Transport.CLASSIC)
        main.idle()
        assertEquals(View.GONE, result.visibility)
        history.record(false, LogEvent.SWITCHED, transport = Transport.CLASSIC)
        history.record(false, LogEvent.PROBE_OK, snapshot = Snapshot(probe = ProbeResult.OK, probeMs = 424,
            transport = Transport.CLASSIC))
        main.idle()
        assertTrue(result.text.contains("424"))
        controller.pause().stop().destroy()
    }
}
