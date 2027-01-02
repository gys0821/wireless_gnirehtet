package io.github.gys0821.wgni.helper

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.graphics.Insets
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Looper
import android.os.Process
import android.view.View
import android.view.WindowInsets
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import io.github.gys0821.wgni.RelayContract
import io.github.gys0821.wgni.RelayFailure
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ko-w360dp-h780dp-night")
class StatusActivityTest {
    private val app = RuntimeEnvironment.getApplication() as RelayApplication
    private val packages = shadowOf(app.packageManager)
    private val main = shadowOf(Looper.getMainLooper())
    private val client = ComponentName(CLIENT, "io.github.gys0821.wgni.MainActivity")

    private fun signer(id: Byte) = SigningInfo().also {
        shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(id))))
    }

    private fun pair(build: Int = RelayContract.RECOMMENDED_CLIENT_BUILD): PackageInfo {
        packages.getInternalMutablePackageInfo(app.packageName).signingInfo = signer(1)
        packages.installPackage(PackageInfo().apply {
            packageName = CLIENT
            versionName = "0.7.0"
            setLongVersionCode(build.toLong())
            applicationInfo = ApplicationInfo().apply { uid = Process.myUid() + 1 }
            signingInfo = signer(1)
            requestedPermissions = arrayOf("${app.packageName}.BIND_RELAY")
        })
        packages.addActivityIfNotPresent(client).exported = true
        packages.addIntentFilterForActivity(client, IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        })
        return packages.getInternalMutablePackageInfo(CLIENT)
    }

    private fun StatusActivity.label(id: Int) = findViewById<TextView>(id).text.toString()
    private fun StatusActivity.button(id: Int) = findViewById<View>(id)

    private fun StatusLayout.px(dp: Int) = (dp * resources.displayMetrics.density).roundToInt()

    private fun StatusLayout.resize(width: Int, height: Int = 220) {
        measure(View.MeasureSpec.makeMeasureSpec(px(width), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(px(height), View.MeasureSpec.EXACTLY))
        layout(0, 0, measuredWidth, measuredHeight)
    }

    @Test @Config(sdk = [30, 35])
    fun availableWindowWidthAndFontSizeDetermineTheLayout() {
        val controller = Robolectric.buildActivity(StatusActivity::class.java).setup()
        val panel = controller.get().findViewById<StatusLayout>(R.id.status_layout)
        val scroll = panel.findViewById<ScrollView>(R.id.overview_scroll)
        val config = panel.resources.configuration
        val fontScale = config.fontScale
        try {
            val bars = Insets.of(panel.px(40), panel.px(10), 0, panel.px(12))
            panel.dispatchApplyWindowInsets(WindowInsets.Builder()
                .setInsets(WindowInsets.Type.systemBars(), bars).build())
            panel.resize(759)
            assertEquals(View.GONE, scroll.visibility)
            assertSame(panel.header, panel.overview.parent)
            assertEquals(panel.px(640), panel.list.width)
            panel.resize(760)
            assertSame(scroll, panel.overview.parent)
            assertEquals(View.VISIBLE, scroll.visibility)
            assertEquals(bars.top, scroll.top)
            assertEquals(bars.bottom, panel.height - panel.list.bottom)
            assertEquals(panel.px(20), panel.list.left - scroll.right)
            assertTrue(scroll.left >= bars.left)
            assertEquals(panel.list.width, scroll.width)

            panel.dispatchApplyWindowInsets(WindowInsets.Builder().build())
            config.fontScale = 2f
            panel.resize(1079)
            assertSame(panel.header, panel.overview.parent)
            assertEquals(panel.px(960), panel.list.width)
            panel.resize(1080)
            assertSame(scroll, panel.overview.parent)
            panel.resize(1600)
            assertEquals(panel.px(1200), panel.list.right - scroll.left)
        } finally {
            config.fontScale = fontScale
            controller.pause().stop().destroy()
        }
    }

    @Test @Config(qualifiers = "en-w320dp-h640dp-notnight")
    fun compactWindowPrioritizesStatusAndKeepsNamedTouchTargets() {
        pair()
        app.journal.start().fail(RelayFailure.BIND_UDP)
        main.idle()
        val controller = Robolectric.buildActivity(StatusActivity::class.java).setup()
        try {
            val screen = controller.get()
            val panel = screen.findViewById<StatusLayout>(R.id.status_layout)
            panel.dispatchApplyWindowInsets(WindowInsets.Builder().build())
            panel.resize(320, 640)
            assertEquals(View.GONE, screen.button(R.id.signal_art).visibility)
            assertEquals(screen.getString(R.string.idle), screen.label(R.id.connection))
            for (id in listOf(R.id.help, R.id.export_log, R.id.clear_log)) {
                val button = screen.button(id)
                assertFalse(button.contentDescription.isNullOrBlank())
                assertTrue(button.width >= panel.px(48) && button.height >= panel.px(48))
            }
            panel.resize(840, 640)
            assertEquals(View.VISIBLE, screen.button(R.id.signal_art).visibility)
            assertEquals(screen.getString(R.string.paired), screen.label(R.id.status))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun resizingPreservesHistoryAndLetsBothColumnsScrollIndependently() {
        pair()
        repeat(10) { app.journal.start().fail(RelayFailure.BIND_UDP) }
        main.idle()
        val controller = Robolectric.buildActivity(StatusActivity::class.java).setup()
        try {
            val panel = controller.get().findViewById<StatusLayout>(R.id.status_layout)
            val scroll = panel.findViewById<ScrollView>(R.id.overview_scroll)
            val adapter = panel.list.adapter
            panel.dispatchApplyWindowInsets(WindowInsets.Builder().build())
            panel.resize(360)
            panel.list.scrollListBy(24)
            assertEquals(-24, panel.header.top)
            panel.resize(800)
            assertEquals(24, scroll.scrollY)
            assertEquals(0, panel.header.top)
            panel.list.scrollListBy(12)
            assertEquals(24, scroll.scrollY)
            scroll.scrollTo(0, 32)
            assertEquals(-12, panel.header.top)
            panel.list.scrollListBy(-12)
            panel.resize(360)
            assertEquals(-32, panel.header.top)
            assertSame(adapter, panel.list.adapter)
            assertEquals(21, adapter.count)
            controller.recreate()
            val restored = controller.get().findViewById<StatusLayout>(R.id.status_layout)
            restored.resize(360)
            assertEquals(-32, restored.header.top)
            assertEquals(21, restored.list.adapter.count)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test @Config(sdk = [30, 35])
    fun oldClientCanLaunchButAReplacedPackageMustPassVerificationAgain() {
        val recommended = RelayContract.RECOMMENDED_CLIENT_BUILD
        val installed = pair(recommended - 1)
        val controller = Robolectric.buildActivity(StatusActivity::class.java).setup()
        val screen = controller.get()
        try {
            assertEquals(RelayContract.RECOMMENDED_RELAY_BUILD, BuildConfig.VERSION_CODE)
            assertEquals(screen.getString(R.string.version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                screen.label(R.id.version))
            assertEquals(screen.getString(R.string.update, recommended), screen.label(R.id.status))
            assertTrue(screen.label(R.id.client).contains("0.7.0"))
            assertTrue(screen.button(R.id.open).isEnabled)
            screen.button(R.id.open).performClick()
            assertEquals(client, shadowOf(screen).nextStartedActivity.component)
            installed.signingInfo = signer(2)
            screen.button(R.id.open).performClick()
            assertNull(shadowOf(screen).nextStartedActivity)
            assertFalse(screen.button(R.id.open).isEnabled)
            assertEquals(screen.getString(R.string.untrusted), screen.label(R.id.status))
            controller.pause().stop()
            installed.signingInfo = signer(1)
            installed.requestedPermissions = emptyArray()
            controller.restart().start().resume()
            assertEquals(screen.getString(R.string.unsupported), screen.label(R.id.status))
            assertFalse(screen.button(R.id.open).isEnabled)
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun networkVisibilityIsIndependentOfServiceReadinessAndLateCallbacks() {
        pair()
        val controller = Robolectric.buildActivity(StatusActivity::class.java).setup()
        val screen = controller.get()
        try {
            assertEquals(screen.getString(R.string.paired), screen.label(R.id.status))
            val connectivity = shadowOf(screen.getSystemService(ConnectivityManager::class.java))
            val callback = connectivity.networkCallbacks.single()
            val old = ShadowNetwork.newInstance(16)
            val vpn = ShadowNetwork.newInstance(17)
            val caps = ShadowNetworkCapabilities.newInstance().also {
                shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
            callback.onAvailable(old)
            callback.onAvailable(vpn)
            callback.onCapabilitiesChanged(vpn, caps)
            callback.onBlockedStatusChanged(vpn, false)
            callback.onBlockedStatusChanged(old, true)
            callback.onLost(old)
            assertEquals(screen.getString(R.string.visible), screen.label(R.id.vpn))
            assertEquals(screen.getString(R.string.idle), screen.label(R.id.connection))
            val session = app.journal.start()
            main.idle()
            assertEquals(screen.getString(R.string.starting), screen.label(R.id.connection))
            assertEquals(View.GONE, screen.button(R.id.elapsed).visibility)
            session.ready()
            main.idle()
            assertEquals(screen.getString(R.string.active), screen.label(R.id.connection))
            assertEquals(View.VISIBLE, screen.button(R.id.elapsed).visibility)
            val pending = app.journal.start()
            main.idle()
            assertEquals(screen.getString(R.string.sessions, 1, 1), screen.label(R.id.connection))
            pending.close()
            main.idle()
            assertEquals(screen.getString(R.string.active), screen.label(R.id.connection))
            callback.onBlockedStatusChanged(vpn, true)
            assertEquals(screen.getString(R.string.blocked), screen.label(R.id.vpn))
            controller.pause().stop()
            assertTrue(connectivity.networkCallbacks.isEmpty())
            session.fail(RelayFailure.BLOCKED)
            main.idle()
            controller.restart().start().resume()
            callback.onBlockedStatusChanged(vpn, false)
            assertEquals(screen.getString(R.string.unavailable), screen.label(R.id.vpn))
            assertEquals(screen.getString(R.string.idle), screen.label(R.id.connection))
            assertEquals(View.GONE, screen.button(R.id.elapsed).visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun savedLogIncludesOnlyKnownEventsAndClearingRequiresConfirmation() {
        pair()
        app.journal.start().fail(RelayFailure.BIND_UDP)
        val active = app.journal.start()
        active.ready()
        main.idle()
        val controller = Robolectric.buildActivity(StatusActivity::class.java).setup()
        val screen = controller.get()
        try {
            val list = screen.findViewById<ListView>(R.id.root)
            val entries = (list.adapter as android.widget.HeaderViewListAdapter).wrappedAdapter as RelayEntries
            assertEquals(4, entries.count)
            assertEquals(View.GONE, screen.button(R.id.log_empty).visibility)
            val output = entries.export()
            assertTrue(output.contains("HELPER_BIND_UDP"))
            assertTrue(output.contains(screen.getString(R.string.entry_ready)))
            val failure = entries.getView(2, null, list)
            assertTrue(failure.findViewById<TextView>(R.id.reason).text.contains("HELPER_BIND_UDP"))
            val next = entries.getView(0, failure, list)
            assertEquals(View.GONE, next.findViewById<View>(R.id.reason).visibility)
            screen.button(R.id.export_log).performClick()
            val save = shadowOf(screen).nextStartedActivity
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, save.action)
            assertEquals("text/plain", save.type)
            val destination = Uri.parse("content://test.documents/relay")
            val written = CountDownLatch(1)
            val bytes = object : ByteArrayOutputStream() {
                override fun close() { written.countDown() }
            }
            shadowOf(app.contentResolver).registerOutputStreamSupplier(destination) { bytes }
            shadowOf(screen).receiveResult(save, Activity.RESULT_OK, Intent().setData(destination))
            assertTrue(written.await(5, TimeUnit.SECONDS))
            assertEquals(output, bytes.toString("UTF-8"))
            screen.button(R.id.clear_log).performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            main.idle()
            assertEquals(4, entries.count)
            screen.button(R.id.clear_log).performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            main.idle()
            assertEquals(0, entries.count)
            assertEquals(View.VISIBLE, screen.button(R.id.log_empty).visibility)
            assertEquals(screen.getString(R.string.log_empty), screen.label(R.id.log_empty))
            assertEquals(screen.getString(R.string.active), screen.label(R.id.connection))
            active.close()
            main.idle()
            assertEquals(RelayEvent.CLOSED, entries.getItem(0).event)
            assertEquals(1, entries.count)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
