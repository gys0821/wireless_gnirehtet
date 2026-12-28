package io.github.gys0821.wgni

import android.os.Handler
import java.util.concurrent.Executors
import java.util.concurrent.Future

// Owned by one service session. Only immutable input crosses to the worker.
// A cancelled PackageManager call may still return after a timeout or stop.
internal class ReceiverPolicyChecks(
    private val main: Handler,
    private val resolve: (AppRouteSelection) -> RoutePolicy?
) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor()
    private var pending: Check? = null

    private inner class Check(
        val selection: AppRouteSelection,
        val done: (RoutePolicy?) -> Unit
    ) : Runnable {
        lateinit var task: Future<*>
        override fun run() = complete(null)
        fun complete(result: RoutePolicy?) {
            if (pending !== this) return
            cancel()
            done(result)
            Link.listener?.invoke()
        }
    }

    fun concerns(name: String) = pending?.selection?.rules?.any { it.packageName == name } == true

    fun start(selection: AppRouteSelection, done: (RoutePolicy?) -> Unit) {
        check(pending == null)
        val request = Check(selection, done)
        pending = request
        Link.receiverChecking = true
        request.task = worker.submit {
            val result = try { resolve(selection) } catch (_: Exception) { null }
            main.post { request.complete(result) }
        }
        main.postDelayed(request, 10_000L)
        Link.listener?.invoke()
    }

    fun cancel() {
        val old = pending ?: return
        pending = null
        Link.receiverChecking = false
        main.removeCallbacks(old)
        old.task.cancel(true)
    }

    override fun close() {
        cancel()
        worker.shutdownNow()
    }
}
