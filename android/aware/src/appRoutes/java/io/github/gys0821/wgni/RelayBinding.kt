package io.github.gys0821.wgni

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal fun interface RelayDialer {
    fun open(handle: Long, coverage: ByteArray, classic: Boolean, permitted: () -> Boolean): RelayStream
}

internal fun awaitRelay(signal: CountDownLatch, seconds: Long, permitted: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    while (permitted() && System.nanoTime() < deadline) {
        if (signal.await(100, TimeUnit.MILLISECONDS) && permitted()) return
    }
    throw IOException("Relay unavailable")
}

// Used from the dedicated route opener, never the main thread or shared
// response writer. Each attempt owns a distinct ServiceConnection and pipe.
internal class RelayBinding(private val context: Context) : RelayDialer {
    private val component = RelayInstallation.component

    override fun open(handle: Long, coverage: ByteArray, classic: Boolean, permitted: () -> Boolean): RelayStream {
        check(permitted() && RelayInstallation.available(context))
        val connected = CountDownLatch(1)
        val endpoint = AtomicReference<IBinder>()
        val lost = AtomicBoolean()
        val channel = AtomicReference<RelayStream>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (name != component || !endpoint.compareAndSet(null, service)) return disconnected()
                connected.countDown()
            }

            override fun onNullBinding(name: ComponentName) = disconnected()
            override fun onBindingDied(name: ComponentName) = disconnected()
            override fun onServiceDisconnected(name: ComponentName) = disconnected()
            private fun disconnected() {
                lost.set(true)
                connected.countDown()
                channel.get()?.abort(RelayFailure.SERVICE)
            }
        }
        fun release() {
            runCatching { context.unbindService(connection) }
        }
        try {
            // This bound service owns every active VPN socket. Keep it as
            // important as the sharing process for the lifetime of this bind.
            val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            check(context.bindService(Intent().setComponent(component), connection, flags))
            awaitRelay(connected, 3) { permitted() && !lost.get() }
            // Recheck after binding in case the package was replaced during launch.
            check(RelayInstallation.available(context))
            val pair = ParcelFileDescriptor.createReliableSocketPair()
            pair[1].use { remote ->
                val stream = try { RelayStream(pair[0], ::release) } catch (e: Exception) {
                    pair[0].close()
                    throw e
                }
                channel.set(stream)
                check(!lost.get() && permitted())
                RelayContract.connect(checkNotNull(endpoint.get()), handle, coverage, classic, remote)
                return stream
            }
        } catch (e: Exception) {
            channel.get()?.close() ?: release()
            throw e
        }
    }
}
