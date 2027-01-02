package io.github.gys0821.wgni

import android.content.res.Configuration
import android.graphics.Insets
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt
import java.time.Duration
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
@Config(sdk = [30, 35], qualifiers = "ko-rKR")
class HomeLayoutTest {
    private val app = RuntimeEnvironment.getApplication()
    private val density = app.resources.displayMetrics.density
    private fun px(dp: Int) = (density * dp).roundToInt()

    private fun View.resize(width: Int, height: Int) {
        fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec(px(dp), View.MeasureSpec.EXACTLY)
        measure(exact(width), exact(height))
        layout(0, 0, measuredWidth, measuredHeight)
    }

    @After fun reset() {
        Link.listener = null
        Link.inspect = null
        Link.show(R.string.idle)
    }

    @Test fun windowWidthAfterInsetsDeterminesPlacementAndLargeTextGetsMoreRoom() {
        for (scale in listOf(1f, 1.5f)) {
            val base = app.createConfigurationContext(Configuration().apply { fontScale = scale })
            val context = ContextThemeWrapper(base, R.style.Theme_Wgni)
            val frame = ScreenFrame(context, false)
            LayoutInflater.from(context).inflate(R.layout.main, frame, true)
            val home = frame.findViewById<HomeLayout>(R.id.root)
            val toggle = home.findViewById<View>(R.id.toggle)
            val status = home.findViewById<View>(R.id.status_column)
            val controls = home.findViewById<View>(R.id.options_scroll)
            val header = home.findViewById<View>(R.id.home_toolbar)
            val content = home.findViewById<View>(R.id.home_options)
            val limit = (720 * scale).roundToInt()
            frame.resize(limit, 680)
            assertTrue(home.isWide)
            assertSame(home, header.parent)
            assertSame(status, toggle.parent)
            assertEquals(px(20), controls.left - status.right)
            assertTrue(toggle.bottom <= controls.height)
            assertTrue(controls.width > status.width)
            frame.dispatchApplyWindowInsets(WindowInsets.Builder()
                .setInsets(WindowInsets.Type.systemBars(), Insets.of(px(30), px(12), 0, px(16))).build())
            frame.resize(limit, 680)
            assertFalse(home.isWide)
            assertEquals(px(12), home.top)
            assertSame(content, header.parent)
            assertSame(home, toggle.parent)
            assertTrue(toggle.bottom <= home.height)
            frame.resize(1800, 300)
            assertTrue(home.isWide)
            assertTrue(kotlin.math.abs(px(1200) - home.width) <= 1)
            assertEquals(View.GONE, home.findViewById<View>(R.id.status_art).visibility)
            assertTrue(toggle.bottom <= controls.height)
            assertTrue(toggle.height >= px(48))
        }
    }

    @Test fun bannerFreesSpaceForWarningsAndKeepsNavigationReachable() {
        // Select a short status independently of the radios exposed by the test device.
        Link.show(R.string.connecting, false)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val home = controller.get().findViewById<HomeLayout>(R.id.root)
        val inlineArt = home.findViewById<View>(R.id.devices)
        val tabletArt = home.findViewById<View>(R.id.status_art)
        for (width in listOf(400, 320, 840, 400)) {
            home.resize(width, 760)
            assertEquals(width == 400, inlineArt.isShown)
            assertEquals(width == 840, tabletArt.isShown)
            for (id in listOf(R.id.open_log, R.id.open_diagnostics, R.id.settings)) {
                val item = home.findViewById<TextView>(id)
                assertTrue(item.isShown && item.text.isNotEmpty())
                assertTrue(item.width >= px(48) && item.height >= px(48))
            }
        }
        Link.show(R.string.direct_recovery, false)
        home.resize(400, 760)
        assertFalse(inlineArt.isShown)
        assertFalse(home.findViewById<View>(R.id.disconnected).isShown)
        assertTrue(home.findViewById<View>(R.id.transport).isShown)
        controller.pause().stop().destroy()
    }

    @Test fun changingWidthKeepsThePinEditorAndTheActionAvailableWhileScrolling() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val home = controller.get().findViewById<HomeLayout>(R.id.root)
        val form = home.findViewById<ScrollView>(R.id.options_scroll)
        val toggle = home.findViewById<View>(R.id.toggle)
        val pin = home.findViewById<EditText>(R.id.timer_pin)
        home.resize(360, 650)
        home.findViewById<View>(R.id.timer_setup_toggle).performClick()
        pin.setText("1234")
        pin.setSelection(2)
        assertTrue(pin.requestFocus())
        for (width in listOf(900, 320, 1024)) {
            home.resize(width, 360)
            assertSame(pin, home.findViewById<EditText>(R.id.timer_pin))
            assertTrue(pin.hasFocus())
            assertEquals("1234", pin.text.toString())
            assertEquals(2, pin.selectionStart)
            val position = toggle.top
            form.scrollTo(0, 10000)
            assertTrue(form.scrollY > 0)
            assertEquals(position, toggle.top)
            assertTrue(toggle.isShown)
        }
        controller.pause().stop().destroy()
    }

    @Test @Config(sdk = [35], qualifiers = "ko-rKR-w1000dp-h740dp-land-night")
    fun liveCountersAreOnlySampledForAVisibleWideSession() {
        var calls = 0
        Link.inspect = {
            calls++
            Snapshot(traffic = TrafficSample(sent = 1000, received = 2000), rate = TransferRate(10, 20))
        }
        Link.show(R.string.active, false)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val home = controller.get().findViewById<HomeLayout>(R.id.root)
        home.resize(1000, 740)
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        val stats = home.findViewById<View>(R.id.home_traffic)
        assertTrue(stats.isShown)
        assertNotEquals(home.findViewById<TextView>(R.id.traffic_received).text,
            home.findViewById<TextView>(R.id.traffic_sent).text)
        assertTrue(home.findViewById<TextView>(R.id.traffic_rate).isShown)
        val first = calls
        main.idleFor(Duration.ofSeconds(5))
        assertTrue(calls > first)
        Link.show(R.string.idle)
        assertFalse(stats.isShown)
        controller.pause().stop().destroy()
        val stopped = calls
        main.idleFor(Duration.ofSeconds(6))
        assertEquals(stopped, calls)
    }
}
