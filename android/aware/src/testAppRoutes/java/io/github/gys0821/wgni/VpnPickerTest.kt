package io.github.gys0821.wgni

import android.os.Looper
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.RadioButton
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VpnPickerTest {
    private val app = RuntimeEnvironment.getApplication()
    private val store = AppRouteStore(app)

    @After fun reset() {
        Link.listener = null
        Link.show(R.string.idle)
    }

    private fun await(condition: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(1000) {
            main.idle()
            if (condition()) return
            Thread.sleep(5)
        }
        fail("Picker worker timed out")
    }

    @Test fun selectedTabAndSearchKeepSharedUidsTogetherAndSaveHiddenChoices() {
        installRouteApp("net.test.mail", 10210)
        installRouteApp("net.test.shared", 10210)
        installRouteApp("net.test.player", 10211)
        val picker = Robolectric.buildActivity(AppRouteActivity::class.java).setup()
        try {
            val screen = picker.get()
            val list = screen.findViewById<ListView>(R.id.app_route_list)
            val selected = screen.findViewById<RadioButton>(R.id.app_route_selected)
            val search = screen.findViewById<EditText>(R.id.app_route_search)
            val clear = screen.findViewById<View>(R.id.app_route_clear)
            val save = screen.findViewById<View>(R.id.app_route_save)
            val message = screen.findViewById<TextView>(R.id.app_route_message)
            fun row(index: Int) = list.adapter.getView(index, null, list) as CheckBox
            await { list.count == 3 }
            assertFalse(save.isEnabled)
            selected.performClick()
            assertEquals(0, list.count)
            assertEquals(screen.getString(R.string.vpn_picker_no_selection), message.text.toString())
            screen.findViewById<RadioButton>(R.id.app_route_all).performClick()
            search.setText(".MAIL")
            assertEquals(2, list.count)
            row(0).performClick()
            assertTrue(row(1).isChecked)
            selected.performClick()
            assertEquals(2, list.count)
            search.setText(".player")
            assertEquals(0, list.count)
            assertEquals(screen.getString(R.string.app_route_count, 2), selected.text.toString())
            assertEquals(screen.getString(R.string.app_route_empty), message.text.toString())
            assertEquals(View.VISIBLE, clear.visibility)
            clear.performClick()
            assertEquals(View.GONE, clear.visibility)
            assertEquals(View.GONE, message.visibility)
            assertEquals(2, list.count)
            assertFalse(store.read().enabled)
            search.setText(".player")
            assertTrue(save.isEnabled)
            save.performClick()
            await { screen.isFinishing }
            assertEquals(setOf("net.test.mail", "net.test.shared"), store.read().rules.map { it.packageName }.toSet())
        } finally {
            picker.pause().stop().destroy()
        }
    }

    @Test fun rotationRetainsOnlyTheDraftAndFilterAndRemovingLastSelectionCannotResetSavedPolicy() {
        installRouteApp("net.test.mail", 10210)
        installRouteApp("net.test.chat", 10211)
        val mail = AppRouteResolver(app).choices().single { it.packageName == "net.test.mail" }
        val saved = AppRouteSelection(true, listOf(mail.rule()))
        assertTrue(store.save(saved))
        val picker = Robolectric.buildActivity(AppRouteActivity::class.java).setup()
        try {
            fun list() = picker.get().findViewById<ListView>(R.id.app_route_list)
            fun selected() = picker.get().findViewById<RadioButton>(R.id.app_route_selected)
            fun search() = picker.get().findViewById<EditText>(R.id.app_route_search)
            await { list().count == 2 }
            selected().performClick()
            search().setText("mail")
            assertEquals(1, list().count)
            list().adapter.getView(0, null, list()).performClick()
            assertEquals(0, list().count)
            picker.recreate()
            await { list().adapter != null }
            assertTrue(selected().isChecked)
            assertEquals("mail", search().text.toString())
            assertEquals(0, list().count)
            assertFalse(picker.get().findViewById<View>(R.id.app_route_save).isEnabled)
            picker.get().findViewById<View>(R.id.app_route_cancel).performClick()
            assertEquals(saved, store.read())
        } finally {
            picker.pause().stop().destroy()
        }
    }
}
