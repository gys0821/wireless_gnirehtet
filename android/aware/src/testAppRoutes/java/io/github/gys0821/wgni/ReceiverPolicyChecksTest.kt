package io.github.gys0821.wgni

import android.os.Handler
import android.os.Looper
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReceiverPolicyChecksTest {
    private val handler = Handler(Looper.getMainLooper())
    private val main get() = shadowOf(Looper.getMainLooper())

    @Test fun verifySelectedAppsOffMainAndPublishOnlyOnMain() {
        val app = RuntimeEnvironment.getApplication()
        val names = List(100) { "net.test.player$it" }
        names.forEachIndexed { index, name -> installRouteApp(name, 10170 + index) }
        val choices = AppRouteResolver(app).choices().associateBy { it.packageName }
        for (size in listOf(1, 20, 100)) {
            val selection = AppRouteSelection(true, names.take(size).map { choices.getValue(it).rule() })
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val finished = CountDownLatch(1)
            var background = false
            var published: RoutePolicy? = null
            ReceiverPolicyChecks(handler) {
                background = Looper.myLooper() !== Looper.getMainLooper()
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                AppRouteResolver(app).resolve(it).also { finished.countDown() }
            }.use { verifier ->
                verifier.start(selection) {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    published = it
                }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                assertTrue(background)
                assertTrue(Link.receiverChecking)
                assertFalse(Link.canEditReceiverRoutes)
                assertTrue(verifier.concerns(names.first()))
                var responsive = false
                handler.post { responsive = true }
                main.idle()
                assertTrue(responsive)
                assertNull(published)
                release.countDown()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                awaitCompletion()
                assertEquals(names.take(size).toSet(), published?.packages)
            }
        }
    }

    private fun awaitCompletion() {
        repeat(300) {
            main.idle()
            if (!Link.receiverChecking) return
            Thread.sleep(10)
        }
        fail("Verification did not complete")
    }

    @Test fun lateResultsAfterTimeoutCancellationOrCloseCannotPublish() {
        for (action in listOf("timeout", "package", "stop")) {
            val entered = CountDownLatch(1)
            val returned = CountDownLatch(1)
            val saved = AppRouteSelection(true, listOf(AppRouteRule("net.test.app", setOf("a".repeat(64)))))
            val events = mutableListOf<RoutePolicy?>()
            val stale = RoutePolicy(mapOf(1 to APP_VPN_KEY))
            val next = RoutePolicy(mapOf(2 to APP_VPN_KEY))
            var first = true
            ReceiverPolicyChecks(handler) {
                if (!first) return@ReceiverPolicyChecks next
                first = false
                entered.countDown()
                try {
                    Thread.sleep(5000)
                } catch (_: InterruptedException) {
                    // An Android binder lookup can return despite cancellation.
                }
                returned.countDown()
                stale
            }.use { verifier ->
                verifier.start(saved) { events.add(it) }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                when (action) {
                    "timeout" -> main.idleFor(Duration.ofSeconds(10))
                    "package" -> verifier.cancel()
                    else -> verifier.close()
                }
                assertFalse(Link.receiverChecking)
                assertTrue(returned.await(3, TimeUnit.SECONDS))
                if (action != "stop") verifier.start(saved) { events.add(it) }
                awaitCompletion()
                assertEquals(when (action) {
                    "timeout" -> listOf(null, next)
                    "package" -> listOf(next)
                    else -> emptyList()
                }, events)
            }
        }
    }
}
