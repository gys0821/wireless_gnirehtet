package io.github.gys0821.wgni

import android.app.AlertDialog
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VpnReapprovalUiTest {
    private class Approval : VpnReapproval {
        override var automatic = false
        var state: VpnRecoveryState? = null
        val calls = mutableListOf<VpnCandidate>()
        override fun status() = state?.copy()
        override fun approve(candidate: VpnCandidate): Boolean {
            calls.add(candidate)
            if (state?.candidate !== candidate) return false
            state = null
            return true
        }
    }

    private val approval = Approval()
    private val main get() = shadowOf(Looper.getMainLooper())
    private val controller = Robolectric.buildActivity(VpnSettingsActivity::class.java)
    private var diagnostics: org.robolectric.android.controller.ActivityController<DiagnosticsActivity>? = null
    private val screen get() = diagnostics?.get() ?: controller.get()

    private fun showDiagnostics() {
        controller.pause().stop()
        stopped = true
        diagnostics = Robolectric.buildActivity(DiagnosticsActivity::class.java).setup()
        assertNull(screen.findViewById<View>(R.id.vpn_reapprove))
        assertNull(screen.findViewById<View>(R.id.vpn_recovery))
    }

    private val status get() = screen.findViewById<TextView>(R.id.vpn_recovery)
    private val button get() = screen.findViewById<Button>(R.id.vpn_reapprove)
    private var stopped = false

    @Before fun start() {
        Link.show(R.string.active, true)
        Link.vpnReapproval = approval
        Link.inspectRoutes = { "A · VPN CHECK · NETWORK_LOST" }
        controller.setup()
    }

    @After fun close() {
        diagnostics?.pause()?.stop()?.destroy()
        if (!stopped) controller.pause().stop()
        controller.destroy()
        Link.vpnReapproval = null
        Link.reportProbe = null
        Link.inspect = null
        Link.inspectRoutes = null
        Link.show(R.string.idle)
    }

    private fun refresh() = main.idleFor(1, TimeUnit.SECONDS)

    private fun prompt(candidate: VpnCandidate = VpnCandidate(), same: Boolean = false): AlertDialog {
        approval.state = VpnRecoveryState(candidate, same)
        refresh()
        assertEquals(View.VISIBLE, button.visibility)
        button.performClick()
        return ShadowAlertDialog.getLatestAlertDialog().also { assertTrue(it.isShowing) }
    }

    private fun AlertDialog.click(which: Int = AlertDialog.BUTTON_POSITIVE) {
        getButton(which).performClick()
        main.idle()
    }

    private fun routedSnapshot(vpnReady: Boolean) = Snapshot(stage = Stage.ACTIVE,
        traffic = TrafficSample(routes = mapOf(
            APP_DIRECT_KEY to RouteSample(true, 500, 300),
            APP_VPN_KEY to RouteSample(vpnReady, 100, 200)
        )))

    @Test @Config(qualifiers = "ko-rKR-w320dp-h640dp-night")
    fun performanceIsLiveOnlyAndNeverInheritsRatesFromThePreviousAttempt() {
        showDiagnostics()
        val button = screen.findViewById<Button>(R.id.route_performance)
        val details = screen.findViewById<TextView>(R.id.route_performance_details)
        val stats = RouteMetrics()
        val live = routedSnapshot(true)
        val traffic = checkNotNull(live.traffic)
        fun reading(now: Long): Snapshot {
            val relay = RelayStats(2, 3, 14, 5, 6, 7, 8, inboxLimited = 2)
            return live.copy(traffic = traffic.copy(performance = stats.sample(relay).copy(time = now)))
        }
        var state = reading(0)
        Link.inspect = { state }
        refresh()
        assertTrue(button.isShown)
        assertFalse(details.isShown)
        val out = stats.toPeer(RouteRef(1, 2))
        repeat(12) { out.packet() }
        out.paused()
        out.waited(124_000)
        out.queued(48)
        out.wrote(900)
        out.lookup(31_000, 6)
        out.overflow()
        repeat(2) { out.limited() }
        stats.fromPeer(RouteRef(1, 2)).lookup(20_000_001, 17)
        stats.swept(80_000)
        stats.udpFull()
        stats.fromPeer(null).rejected()
        state = reading(1_000_000_000)
        refresh()
        button.performClick()
        assertTrue(details.isShown)
        val total = screen.getString(R.string.perf_packets, screen.getString(R.string.perf_tx), 12)
        val rate = screen.getString(R.string.perf_rate, total, 12)
        for (value in listOf(rate, screen.getString(R.string.perf_queue, 48, 128),
            screen.getString(R.string.perf_lookup_rate, screen.getString(R.string.perf_lookup, 1, 32), 1),
            screen.getString(R.string.perf_sweeps, 1, 128), screen.getString(R.string.perf_limits, 0, 1),
            screen.getString(R.string.perf_pauses, 1), screen.getString(R.string.perf_other),
            screen.getString(R.string.perf_lookup_tcp, 1, 32),
            screen.getString(R.string.perf_lookup_udp, 1, 32768),
            screen.getString(R.string.perf_lookup_slow, 1, 1, 0),
            screen.getString(R.string.perf_loss, 1, 2, 0, 0),
            screen.getString(R.string.perf_relay_loss, 8, 4, 2, 7))) {
            assertTrue(value, details.text.contains(value))
        }
        assertEquals(live.json().toString(), state.json().toString())
        state = live.copy(traffic = traffic.copy(performance = RouteMetrics().sample()))
        refresh()
        assertFalse(details.isShown)
        button.performClick()
        assertFalse(details.text.contains(rate))
        state = live
        refresh()
        assertFalse(button.isShown)
        assertTrue(details.text.isEmpty())
    }

    @Test fun sharingTheVpnDoesNotOfferASeparateInternetRequestFromWgni() {
        Link.reportProbe = { _, _ -> fail("Probe started") }
        showDiagnostics()
        val internet = screen.findViewById<View>(R.id.check_internet)
        assertFalse(internet.isShown)
        internet.performClick()
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        Link.vpnReapproval = null
        refresh()
        assertTrue(internet.isShown)
    }

    @Test fun providerPanelSeparatesTheLiveGrantFromTheTransferSample() {
        showDiagnostics()
        val direct = screen.findViewById<TextView>(R.id.vpn_diagnostics_direct)
        val vpn = screen.findViewById<TextView>(R.id.vpn_diagnostics_vpn)
        val note = screen.findViewById<TextView>(R.id.vpn_diagnostics_note)
        assertTrue(vpn.text.contains(screen.getString(R.string.vpn_diag_waiting)))
        assertEquals(screen.getString(R.string.vpn_diag_manual), note.text.toString())
        Link.inspect = { routedSnapshot(true) }
        approval.automatic = true
        refresh()
        assertTrue(vpn.text.contains(screen.getString(R.string.diag_app_ready)))
        assertEquals(screen.getColor(R.color.focus), vpn.currentTextColor)
        assertEquals(View.GONE, note.visibility)

        // The route table may lag one refresh behind a live revocation.
        approval.state = VpnRecoveryState(null, false, autoPending = true)
        refresh()
        assertTrue(vpn.text.contains(screen.getString(R.string.app_routes_blocked)))
        assertEquals(screen.getColor(R.color.status_warn), vpn.currentTextColor)
        assertTrue(direct.text.contains(screen.getString(R.string.diag_app_ready)))
        assertEquals(screen.getColor(R.color.focus), direct.currentTextColor)
    }

    @Test @Config(qualifiers = "ko-rKR-w320dp-h640dp")
    fun receiverSeesSeparateRoutesWithoutProviderControlsAndOrdinaryConnectionsHideThePanel() {
        showDiagnostics()
        val panel = screen.findViewById<View>(R.id.vpn_diagnostics)
        val note = screen.findViewById<TextView>(R.id.vpn_diagnostics_note)
        Link.show(R.string.active, false)
        Link.inspect = { Snapshot(stage = Stage.ACTIVE) }
        refresh()
        assertEquals(View.GONE, panel.visibility)
        Link.inspect = { routedSnapshot(false) }
        refresh()
        assertTrue(panel.isShown)
        assertTrue(screen.findViewById<TextView>(R.id.vpn_diagnostics_title).text.contains(
            screen.getString(R.string.receiver)))
        assertEquals(screen.getString(R.string.vpn_diag_receiver_blocked), note.text.toString())
        val direct = screen.findViewById<TextView>(R.id.vpn_diagnostics_direct)
        val vpn = screen.findViewById<TextView>(R.id.vpn_diagnostics_vpn)
        assertTrue(direct.width > 0 && direct.right < vpn.left)
        assertTrue(direct.text.contains(screen.getString(R.string.diag_app_direct)))
        assertTrue(vpn.text.contains(screen.getString(R.string.app_routes_blocked)))
        Link.inspect = { routedSnapshot(true) }
        refresh()
        assertTrue(vpn.text.contains(screen.getString(R.string.diag_app_ready)))
        assertEquals(View.GONE, note.visibility)
        Link.updateAppVpn(false)
        refresh()
        assertTrue(vpn.text.contains(screen.getString(R.string.app_routes_blocked)))
        assertTrue(note.isShown)
        Link.show(R.string.idle)
        refresh()
        assertEquals(View.GONE, panel.visibility)
    }

    @Test fun automaticStatusShowsWhenManualActionIsNeeded() {
        approval.automatic = true
        fun checkState(state: VpnRecoveryState?, label: Int, visible: Boolean = false) {
            approval.state = state
            refresh()
            assertEquals(screen.getString(label), status.text.toString())
            assertEquals(if (visible) View.VISIBLE else View.GONE, button.visibility)
        }
        checkState(null, R.string.vpn_auto_active)
        checkState(VpnRecoveryState(null, false), R.string.vpn_auto_waiting)
        checkState(VpnRecoveryState(null, false, autoPending = true), R.string.vpn_auto_pending)
        checkState(VpnRecoveryState(VpnCandidate(), true), R.string.vpn_auto_manual, visible = true)
        assertTrue(approval.calls.isEmpty())
    }

    @Test fun onlyAnExplicitApprovalUnblocksTheCurrentCandidate() {
        assertEquals(View.GONE, status.visibility)
        assertEquals(View.GONE, button.visibility)
        approval.state = VpnRecoveryState(null, false)
        refresh()
        assertEquals(View.VISIBLE, status.visibility)
        assertEquals(screen.getString(R.string.app_routes_wait_vpn), status.text.toString())
        assertEquals(View.GONE, button.visibility)
        assertTrue(screen.findViewById<TextView>(R.id.live_summary).text.contains("NETWORK_LOST"))

        val restored = prompt(same = true)
        assertEquals(screen.getString(R.string.app_routes_restored_vpn), status.text.toString())
        assertEquals(screen.getString(R.string.app_routes_reapprove_note), shadowOf(restored).message.toString())
        refresh()
        assertTrue(restored.isShowing)
        restored.click(AlertDialog.BUTTON_NEGATIVE)
        assertTrue(approval.calls.isEmpty())
        assertEquals(View.VISIBLE, button.visibility)

        val candidate = VpnCandidate()
        val changed = prompt(candidate)
        assertEquals(screen.getString(R.string.app_routes_new_vpn), status.text.toString())
        changed.click()
        assertSame(candidate, approval.calls.single())
        assertEquals(View.GONE, status.visibility)
        assertEquals(View.GONE, button.visibility)
    }

    @Test fun changedCandidateIsRejectedEvenBeforeTheNextRefresh() {
        val old = prompt()
        approval.state = VpnRecoveryState(VpnCandidate(), false)
        old.click()
        assertTrue(approval.calls.isEmpty())
        assertEquals(View.VISIBLE, button.visibility)
    }

    @Test fun changedCandidateDismissesPromptAndStaleClicksCannotConfirmANewPrompt() {
        val old = prompt()
        val candidate = VpnCandidate()
        val current = prompt(candidate)
        assertFalse(old.isShowing)
        old.click()
        assertTrue(approval.calls.isEmpty())
        assertTrue(current.isShowing)
        current.click()
        assertSame(candidate, approval.calls.single())
    }

    @Test fun aNewProviderSessionCannotInheritConsentEvenForTheSameVpn() {
        val old = prompt()
        Link.show(R.string.idle)
        Link.show(R.string.active, true)
        old.click()
        assertTrue(approval.calls.isEmpty())
    }

    @Test fun replacingTheApprovalSourceInvalidatesTheDialog() {
        val old = prompt()
        val replacement = Approval().also { it.state = approval.state }
        Link.vpnReapproval = replacement
        old.click()
        assertTrue(approval.calls.isEmpty())
        assertTrue(replacement.calls.isEmpty())
    }

    @Test fun controlsAreHiddenForReceiverEvenWithAnAvailableCandidate() {
        val old = prompt()
        Link.show(R.string.active, false)
        refresh()
        assertFalse(old.isShowing)
        assertEquals(View.GONE, status.visibility)
        assertEquals(View.GONE, button.visibility)
        assertTrue(approval.calls.isEmpty())
    }

    @Test fun leavingVpnSettingsDismissesTheDialogAndInvalidatesItsCallback() {
        val old = prompt()
        controller.pause().stop()
        stopped = true
        assertFalse(old.isShowing)
        old.click()
        assertTrue(approval.calls.isEmpty())
    }
}
