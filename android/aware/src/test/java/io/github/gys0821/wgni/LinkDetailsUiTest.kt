package io.github.gys0821.wgni

import android.os.Looper
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.View
import android.widget.TextView
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LinkDetailsUiTest {
    private val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
    private val activity = controller.get()
    private val timing = activity.findViewById<TextView>(R.id.link_timing)
    private val toggle = activity.findViewById<TextView>(R.id.toggle)
    private val main get() = shadowOf(Looper.getMainLooper())
    private var samples = 0

    private fun openDiagnostics() = Robolectric.buildActivity(DiagnosticsActivity::class.java).apply {
        Link.inspect = {
            samples++
            Snapshot(stage = Stage.ACTIVE, elapsedMs = Link.activeSince?.let { SystemClock.elapsedRealtime() - it },
                channels = Link.frequencies, traffic = TrafficSample(peerAgeMs = 3500))
        }
        setup()
    }

    @After fun reset() {
        controller.pause().stop().destroy()
        Link.listener = null
        Link.inspect = null
        Link.show(R.string.idle)
    }

    @Test fun providerShowsReportedChannelsOnlyInDiagnosticsForCurrentPeer() {
        Link.show(R.string.connecting, true)
        Link.updateFrequencies(listOf(0, 2437, 2437, 5180))
        Link.show(R.string.active, true)
        assertEquals(listOf(2437, 5180), Link.frequencies)
        assertFalse(timing.text.contains("MHz"))
        val diagnostics = openDiagnostics()
        val details = diagnostics.get().findViewById<TextView>(R.id.live_readings)
        assertTrue(details.text.contains("2.4 GHz (2437 MHz)"))
        assertTrue(details.text.contains("5 GHz (5180 MHz)"))
        Link.updateFrequencies(listOf(5955))
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(details.text.contains("6 GHz (5955 MHz)"))
        assertFalse(details.text.contains("5180"))
        Link.show(R.string.fixed_restarting, true)
        assertTrue(Link.frequencies.isEmpty())
        assertEquals(View.GONE, timing.visibility)
        Link.show(R.string.fixed_waiting, true)
        Link.show(R.string.active, true)
        main.idleFor(Duration.ofSeconds(1))
        assertFalse(details.text.contains("MHz"))
        diagnostics.pause().stop().destroy()
    }

    @Test fun receiverCanStopDuringRecoveryAndSeesNewChannelOnSuccess() {
        Link.show(R.string.active, false)
        Link.updateFrequencies(listOf(5180))
        Link.show(R.string.recovering, false, diagnostic = "B · DATA_LOST")
        assertEquals(View.GONE, timing.visibility)
        assertTrue(Link.frequencies.isEmpty())
        assertTrue(toggle.isEnabled)
        assertEquals(activity.getString(R.string.stop), toggle.text)
        Link.updateFrequencies(listOf(2412))
        Link.show(R.string.active, false)
        Link.updateRecovery(1, "B · DATA_LOST")
        val diagnostics = openDiagnostics()
        val details = diagnostics.get().findViewById<TextView>(R.id.live_readings)
        assertTrue(details.text.contains("2412 MHz"))
        assertTrue(details.text.contains(activity.getString(R.string.link_recoveries, 1)))
        assertTrue(details.text.contains("B · DATA_LOST"))
        val since = Link.activeSince
        Link.show(R.string.dns_delay, false)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(since, Link.activeSince)
        Link.show(R.string.dns_unconfirmed, false)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(since, Link.activeSince)
        assertTrue(details.text.contains("2412 MHz"))
        assertTrue(details.text.contains("B · DATA_LOST"))
        Link.show(R.string.idle)
        Link.updateFrequencies(listOf(2437))
        Link.updateRecovery(2, "B · PEER_READ")
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(Link.frequencies.isEmpty())
        assertEquals(0, Link.recoveries)
        assertNull(Link.recoveryReason)
        assertNull(Link.activeSince)
        assertTrue(details.text.isEmpty())
        assertTrue(timing.text.isEmpty())
        diagnostics.pause().stop().destroy()
    }

    @Test @Config(qualifiers = "ko-rKR-w320dp-h640dp")
    fun compactHomeKeepsDiagnosticsBetweenLogAndSettings() {
        main.idle()
        val log = activity.findViewById<TextView>(R.id.open_log)
        val diagnostics = activity.findViewById<TextView>(R.id.open_diagnostics)
        val settings = activity.findViewById<TextView>(R.id.settings)
        assertEquals("진단", diagnostics.text.toString())
        assertTrue(log.isShown && diagnostics.isShown && settings.isShown)
        assertTrue(log.right < diagnostics.left && diagnostics.right < settings.left)
        assertTrue(settings.right <= (settings.parent as View).width)
    }

    @Test @Config(qualifiers = "zh-rCN")
    fun chineseLocaleShowsTranslatedControlsAndLinkDetails() {
        activity.findViewById<View>(R.id.receiver).performClick()
        assertEquals("连接", toggle.text)
        assertEquals("DNS 设置", activity.findViewById<TextView>(R.id.dns_edit).text)
        Link.show(R.string.active, false)
        assertEquals("断开连接", toggle.text)
        val diagnostics = openDiagnostics()
        assertTrue(diagnostics.get().findViewById<TextView>(R.id.live_summary).text.contains("3 秒前"))
        diagnostics.pause().stop().destroy()
    }

    @Test fun diagnosticsOnlyPollWhileVisibleAndHomeRetainsDuration() {
        Link.show(R.string.active, false)
        assertEquals(View.VISIBLE, timing.visibility)
        assertEquals(activity.getString(R.string.link_duration, DateUtils.formatElapsedTime(0)), timing.text.toString())
        val original = timing.text.toString()
        val diagnostics = openDiagnostics()
        main.idleFor(Duration.ofSeconds(2))
        assertNotEquals(original, timing.text.toString())
        assertTrue(samples >= 2)
        diagnostics.pause().stop()
        val paused = samples
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(paused, samples)
        diagnostics.restart().start().resume()
        assertTrue(samples > paused)
        diagnostics.pause().stop().destroy()
        val waiting = samples
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(waiting, samples)
        Link.show(R.string.waiting, false)
        assertEquals(View.GONE, timing.visibility)
    }
}
