package io.github.gys0821.wgni

import android.app.AlertDialog
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ListView
import android.widget.TextView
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
@Config(sdk = [35], qualifiers = "ko-w320dp-h640dp-night")
class ReceiverVpnUiTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = app.getSharedPreferences("choices", 0)
    private val store = AppRouteStore(app)
    private val main = shadowOf(Looper.getMainLooper())

    @After fun reset() {
        Link.listener = null
        Link.receiverRoutes = null
        Link.receiverChecking = false
        Link.transport = Transport.AWARE
        Link.show(R.string.idle)
        prefs.edit().clear().apply()
    }

    private fun saved(enabled: Boolean): AppRouteSelection {
        prefs.edit().putBoolean("host", false).apply()
        installRouteApp("net.test.mail", 10210)
        val rule = AppRouteResolver(app).choices().single().rule()
        return AppRouteSelection(enabled, listOf(rule)).also { assertTrue(store.save(it)) }
    }

    private fun await(condition: () -> Boolean) {
        repeat(1000) {
            main.idle()
            if (condition()) return
            Thread.sleep(5)
        }
        fail("Receiver UI worker timed out")
    }

    @Test fun idleToggleRestoresTheSavedListAndRejectsMissingPackages() {
        val before = saved(false)
        val panel = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        try {
            val screen = panel.get()
            val toggle = screen.findViewById<Button>(R.id.app_routes_disable)
            val summary = screen.findViewById<TextView>(R.id.app_routes_summary)
            assertEquals(screen.getString(R.string.app_routes_off_saved, 1), summary.text.toString())
            assertEquals(screen.getString(R.string.app_routes_enable), toggle.text.toString())
            toggle.performClick()
            await { store.read().enabled }
            assertEquals(before.copy(enabled = true), store.read())
            toggle.performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            main.idle()
            assertEquals(before, store.read())
            val missing = before.copy(rules = listOf(before.rules.single().copy(packageName = "net.test.gone")))
            assertTrue(store.save(missing))
            Link.listener?.invoke()
            toggle.performClick()
            await { toggle.isEnabled }
            assertEquals(missing, store.read())
            assertFalse(store.providerAllowed())
        } finally {
            panel.pause().stop().destroy()
        }
    }

    @Test fun receiverTabCanEnableSavedVpnAndOpenTheAppListDuringReception() {
        val before = saved(false)
        val changes = mutableListOf<AppRouteSelection>()
        Link.transport = Transport.AWARE
        Link.show(R.string.active, false)
        Link.receiverRoutes = { changes.add(it) }
        val panel = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        try {
            val screen = panel.get()
            val toggle = screen.findViewById<TextView>(R.id.app_routes_disable)
            assertTrue(toggle.isShown && toggle.isEnabled)
            assertEquals(screen.getString(R.string.app_routes_enable), toggle.text.toString())
            toggle.performClick()
            assertEquals(listOf(before.copy(enabled = true)), changes)
            val edit = screen.findViewById<View>(R.id.app_routes_edit)
            assertTrue(edit.isShown && edit.isEnabled)
            edit.performClick()
            assertEquals(AppRouteActivity::class.java.name, shadowOf(screen).nextStartedActivity.component?.className)
            assertFalse(store.providerAllowed())
        } finally {
            panel.pause().stop().destroy()
        }
    }

    @Test fun activeReceiverCanEditWhileBlockedAndAnOldDialogCannotDisableANewSession() {
        val before = saved(true)
        val changes = mutableListOf<AppRouteSelection>()
        Link.transport = Transport.AWARE
        Link.show(R.string.active, false)
        Link.receiverRoutes = { changes.add(it) }
        var retries = 0
        Link.retryReceiverRoutes = { retries++ }
        Link.updateAppVpn(false)
        val panel = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        try {
            val screen = panel.get()
            val toggle = screen.findViewById<Button>(R.id.app_routes_disable)
            assertTrue(screen.findViewById<View>(R.id.app_routes_edit).isEnabled)
            assertFalse(screen.findViewById<View>(R.id.app_routes_allow).isEnabled)
            assertTrue(toggle.isEnabled)
            val retry = screen.findViewById<Button>(R.id.receiver_route_retry)
            assertEquals(View.VISIBLE, retry.visibility)
            retry.performClick()
            assertEquals(1, retries)
            toggle.performClick()
            val old = ShadowAlertDialog.getLatestAlertDialog()
            assertEquals(screen.getString(R.string.app_routes_disable_live), shadowOf(old).message.toString())
            Link.show(R.string.idle)
            Link.show(R.string.active, false)
            Link.receiverRoutes = { changes.add(it) }
            Link.listener?.invoke()
            assertEquals(View.GONE, retry.visibility)
            old.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            main.idle()
            assertTrue(changes.isEmpty())
            assertEquals(before, store.read())
            toggle.performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            main.idle()
            assertEquals(listOf(before.copy(enabled = false)), changes)
        } finally {
            panel.pause().stop().destroy()
        }
    }

    @Test fun oldDisableDialogCannotFollowTheReceiverAcrossRadioChanges() {
        val before = saved(true)
        val changes = mutableListOf<AppRouteSelection>()
        Link.transport = Transport.CODED
        Link.show(R.string.active, false)
        Link.receiverRoutes = { changes.add(it) }
        Link.switchOptions = Transport.autoOrder.toSet()
        val panel = Robolectric.buildActivity(VpnSettingsActivity::class.java).setup()
        try {
            val screen = panel.get()
            val note = screen.findViewById<TextView>(R.id.vpn_transport_note)
            assertEquals(screen.getString(R.string.vpn_switch_help), note.text)
            val toggle = screen.findViewById<Button>(R.id.app_routes_disable)
            toggle.performClick()
            val old = ShadowAlertDialog.getLatestAlertDialog()
            Link.transport = Transport.AWARE
            Link.show(R.string.active, false)
            old.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            main.idle()
            assertTrue(changes.isEmpty())
            assertEquals(before, store.read())
            Link.cancelSwitch = {}
            Link.show(R.string.direct_switching, false)
            assertFalse(toggle.isEnabled)
            assertFalse(screen.findViewById<View>(R.id.app_routes_edit).isEnabled)
            Link.cancelSwitch = null
            Link.transport = Transport.CLASSIC
            Link.show(R.string.active, false)
            assertTrue(toggle.isEnabled)
            assertTrue(screen.findViewById<View>(R.id.app_routes_edit).isEnabled)
        } finally {
            panel.pause().stop().destroy()
        }
    }

    @Test fun switchingWaitsForPolicyVerificationAndRouteRefresh() {
        val policy = saved(true)
        Link.transport = Transport.CODED
        Link.show(R.string.active, false)
        Link.switchOptions = Transport.autoOrder.toSet()
        Link.switchTransport = { fail("A disabled switch must not run") }
        val panel = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val screen = panel.get()
            val move = screen.findViewById<Button>(R.id.switch_transport)
            assertTrue(Link.receiverRouteLocked)
            assertNull(screen.findViewById<View>(R.id.app_routes_edit))
            Link.receiverRoutes = { true }
            Link.listener?.invoke()
            assertFalse(Link.receiverRouteLocked)
            assertEquals(View.VISIBLE, move.visibility)
            Link.receiverChecking = true
            Link.listener?.invoke()
            assertEquals(View.GONE, move.visibility)
            Link.receiverChecking = false
            Link.show(R.string.receiver_route_changing, false)
            assertEquals(View.GONE, move.visibility)
            Link.show(R.string.active, false)
            assertEquals(View.VISIBLE, move.visibility)
            assertEquals(policy, store.read())
        } finally {
            panel.pause().stop().destroy()
        }
    }

    @Test fun anOffListCanBeEditedWithoutTurningItBackOn() {
        saved(false)
        installRouteApp("net.test.radio", 10211)
        val picker = Robolectric.buildActivity(AppRouteActivity::class.java).setup()
        try {
            fun list() = picker.get().findViewById<ListView>(R.id.app_route_list)
            fun option() = picker.get().findViewById<CheckBox>(R.id.app_route_enable_after_save)
            await { list().count == 2 }
            assertFalse(option().isChecked)
            list().adapter.getView(1, null, list()).performClick()
            picker.recreate()
            await { list().count == 2 }
            assertFalse(option().isChecked)
            val action = picker.get().findViewById<Button>(R.id.app_route_save)
            assertEquals(picker.get().getString(R.string.app_route_save_only), action.text.toString())
            action.performClick()
            await { picker.get().isFinishing }
            assertFalse(store.read().enabled)
            assertEquals(setOf("net.test.mail", "net.test.radio"), store.read().rules.map { it.packageName }.toSet())
        } finally {
            picker.pause().stop().destroy()
        }
    }

    @Test fun oldPickerCannotApplyAfterSessionReplacementEvenWhenTheRoleIsStillB() {
        val before = saved(true)
        var applies = 0
        Link.transport = Transport.AWARE
        Link.show(R.string.active, false)
        Link.receiverRoutes = { applies++; true }
        val picker = Robolectric.buildActivity(AppRouteActivity::class.java).setup()
        try {
            val save = picker.get().findViewById<Button>(R.id.app_route_save)
            await { save.isEnabled }
            save.performClick()
            Link.receiverRoutes = { applies++; true }
            Link.listener?.invoke()
            val message = picker.get().findViewById<TextView>(R.id.app_route_message)
            assertEquals(picker.get().getString(R.string.app_route_session_changed), message.text.toString())
            assertFalse(save.isEnabled)
            assertEquals(0, applies)
            assertEquals(before, store.read())
        } finally {
            picker.pause().stop().destroy()
        }
    }
}
