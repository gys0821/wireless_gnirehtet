package io.github.gys0821.wgni

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.view.View
import android.widget.EditText
import android.widget.TextView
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
class RouteProbeUiTest {
    @Suppress("DEPRECATION")
    @Test fun requiresTwoDistinctSignedClientsAndRechecksBeforeAttach() {
        val probe = RuntimeEnvironment.getApplication() as RouteProbeApplication
        val pm = shadowOf(probe.packageManager)
        fun install(name: String, uid: Int, key: Int = 1) {
            pm.installPackage(PackageInfo().apply {
                packageName = name
                applicationInfo = ApplicationInfo().apply {
                    packageName = name
                    this.uid = uid
                }
                signatures = arrayOf(Signature(byteArrayOf(key.toByte())))
            })
            pm.setPackagesForUid(uid, name)
        }
        val x = "io.github.gys0821.wgni.probe.x"
        val y = "io.github.gys0821.wgni.probe.y"
        val target = requireNotNull(probeEndpoint("192.0.2.1", "31417"))
        install(probe.packageName, 10000)
        install(x, 10001)
        install(y, 10002, key = 2)
        assertFalse(probe.arm(target))
        install(y, 10001)
        assertFalse(probe.arm(target))
        install(y, 10002)
        assertTrue(probe.arm(target))
        val attach = probe.receiverGate()
        attach().use { assertSame(it, probe.receiver) }
        pm.removePackage(x)
        assertThrows(IllegalStateException::class.java) { attach() }
    }

    @Test fun isolatedEntryAndInvalidTargetsCannotRun() {
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = home.get()
        val probe = activity.application as RouteProbeApplication
        activity.findViewById<View>(R.id.p0_open).performClick()
        assertEquals(RouteProbeActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
        assertEquals("WGNI P0", activity.getString(R.string.app_name))
        assertFalse(probe.prepareReceiver(activity))
        home.pause().stop().destroy()

        val page = Robolectric.buildActivity(RouteProbeActivity::class.java).setup()
        val screen = page.get()
        val ip = screen.findViewById<EditText>(R.id.p0_ip)
        val notice = screen.findViewById<TextView>(R.id.p0_message)
        assertEquals("31417", screen.findViewById<EditText>(R.id.p0_port).text.toString())
        ip.setText("127.0.0.1")
        screen.findViewById<View>(R.id.p0_start).performClick()
        assertEquals(screen.getString(R.string.p0_invalid), notice.text)
        assertNull(probe.provider)
        ip.setText("192.0.2.1")
        screen.findViewById<View>(R.id.p0_arm).performClick()
        assertEquals(screen.getString(R.string.p0_missing), notice.text)
        assertNull(probe.target)
        // Starting the service without the UI must also fail closed.
        assertThrows(IllegalStateException::class.java) { probe.receiverGate().invoke() }
        page.pause().stop().destroy()
    }
}
