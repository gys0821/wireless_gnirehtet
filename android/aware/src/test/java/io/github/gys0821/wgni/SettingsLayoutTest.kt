package io.github.gys0821.wgni

import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ko-rKR")
class SettingsLayoutTest {
    private fun screen(layout: Int, scale: Float = 1f): View {
        val context = RuntimeEnvironment.getApplication().createConfigurationContext(
            Configuration().apply { fontScale = scale })
        val theme = ContextThemeWrapper(context, R.style.Theme_Wgni)
        return LayoutInflater.from(theme).inflate(layout, null)
    }

    private fun View.resize(width: Int, height: Int) {
        fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec(
            (dp * resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY)
        measure(exact(width), exact(height))
        layout(0, 0, measuredWidth, measuredHeight)
    }

    @Test fun settingsAndVpnAlignColumnsAndRestoreTheirStackedSpacing() {
        for ((layout, scroll) in listOf(R.layout.settings to R.id.settings_scroll,
            R.layout.vpn_settings to R.id.vpn_options_scroll)) {
            val root = screen(layout)
            val body = root.findViewById<ScrollView>(scroll).getChildAt(0) as ViewGroup
            val first = body.getChildAt(0)
            val second = body.getChildAt(1)
            root.resize(360, 780)
            val spacing = second.top - first.bottom
            assertTrue(spacing > 0)
            root.resize(960, 360)
            assertEquals(first.top, second.top)
            assertEquals(root.resources.getDimensionPixelSize(R.dimen.column_gap), second.left - first.right)
            assertTrue(first.width > 0 && second.width > 0)
            if (layout == R.layout.vpn_settings) assertTrue(first.width < second.width)
            root.resize(480, 360)
            assertEquals(first.left, second.left)
            assertEquals(spacing, second.top - first.bottom)
        }
    }

    @Test fun pickerResizesWithoutReplacingFocusedSearchOrCoveringTheList() {
        val root = screen(R.layout.app_routes)
        val controls = root.findViewById<ScrollView>(R.id.app_route_controls)
        val actions = root.findViewById<ScrollView>(R.id.app_route_actions)
        val list = root.findViewById<View>(R.id.app_route_list)
        val search = root.findViewById<EditText>(R.id.app_route_search)
        val enable = root.findViewById<CheckBox>(R.id.app_route_enable_after_save)
        enable.visibility = View.VISIBLE
        enable.isChecked = true
        root.resize(360, 780)
        assertTrue(search.requestFocus())
        search.setText("mail")
        search.setSelection(2)

        root.resize(840, 320)
        assertEquals(root.resources.getDimensionPixelSize(R.dimen.column_gap), list.left - controls.right)
        assertEquals(controls.right, actions.right)
        assertTrue(controls.bottom <= actions.top)
        assertTrue(list.height > controls.height)
        assertTrue(search.hasFocus())

        root.resize(420, 180)
        assertTrue(controls.height > 0 && actions.height > 0 && list.height > 0)
        assertTrue(controls.bottom <= list.top && list.bottom <= actions.top)
        assertTrue(controls.canScrollVertically(1))
        assertTrue(actions.canScrollVertically(1))
        assertEquals(View.VISIBLE, enable.visibility)
        root.resize(360, 780)
        assertTrue(search.hasFocus())
        assertEquals("mail", search.text.toString())
        assertEquals(2, search.selectionStart)
        assertTrue(enable.isChecked)
    }

    @Test fun largerTextKeepsThePickerStackedUntilBothPanesFit() {
        val root = screen(R.layout.app_routes, 1.5f)
        val controls = root.findViewById<View>(R.id.app_route_controls)
        val list = root.findViewById<View>(R.id.app_route_list)
        root.resize(840, 480)
        assertTrue(controls.bottom <= list.top)
        root.resize(1200, 480)
        assertTrue(controls.right < list.left)
    }
}
