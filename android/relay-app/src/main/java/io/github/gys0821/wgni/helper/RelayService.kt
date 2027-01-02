package io.github.gys0821.wgni.helper

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import io.github.gys0821.wgni.RelayContract
import io.github.gys0821.wgni.RelayFailure
import io.github.gys0821.wgni.RelayHost
import io.github.gys0821.wgni.RelayStream
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal const val CLIENT = BuildConfig.CLIENT

// The manifest's signature permission also admits sibling apps signed by
// the publisher. Restrict each transaction to the expected installation.
internal fun PackageManager.clientUid(): Int? = try {
    getPackageUid(CLIENT, 0).takeIf {
        it > 0 && it != Process.myUid() &&
            checkSignatures(CLIENT, BuildConfig.APPLICATION_ID) == PackageManager.SIGNATURE_MATCH
    }
} catch (_: PackageManager.NameNotFoundException) {
    null
} catch (_: SecurityException) {
    null
}

class RelayService : Service() {
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private lateinit var journal: RelayJournal
    private val workers = ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS, ArrayBlockingQueue(2))
        .apply { allowCoreThreadTimeOut(true) }
    private val sessions = mutableSetOf<Session>()
    private var endpoint: Requests? = null

    override fun onCreate() {
        super.onCreate()
        journal = (application as RelayApplication).journal
    }

    private inner class Requests : RelayContract.Endpoint() {
        override fun open(handle: Long, coverage: ByteArray, classic: Boolean, pipe: ParcelFileDescriptor) {
            val caller = Binder.getCallingUid()
            val identity = Binder.clearCallingIdentity()
            try {
                if (caller != packageManager.clientUid()) throw SecurityException("Unknown relay client")
                synchronized(sessions) {
                    // Bound outstanding startup work, but allow an old and a
                    // replacement transport to overlap without sharing sockets.
                    check(endpoint === this && sessions.size < 4)
                    val session = Session(handle, coverage, classic, pipe)
                    sessions.add(session)
                    try {
                        workers.execute(session)
                    } catch (e: RuntimeException) {
                        sessions.remove(session)
                        session.record.fail()
                        throw e // The Binder endpoint closes the rejected pipe.
                    }
                }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    private inner class Session(
        handle: Long, coverage: ByteArray, classic: Boolean, pipe: ParcelFileDescriptor
    ) : Runnable, Closeable {
        private val stopped = AtomicBoolean()
        private val vpn = RelayVpn(cm, handle, coverage, ::close)
        private val stream = RelayStream(pipe, report = ::failure)
        private val host = RelayHost(stream, vpn, classic, vpn::permits, ::close)
        val record = journal.start()
        private fun reason() = vpn.failure ?: stream.failure
        private fun failure(): RelayFailure = reason() ?: RelayFailure.CHANNEL

        override fun run() {
            try {
                if (!vpn.prepare()) return finish(openFailed = true)
                if (stopped.get()) return
                host.start()
                if (!stopped.get() && stream.open) record.ready()
            } catch (_: Exception) {
                // Closing the channel also tells the client to block this route.
                finish(openFailed = true)
            }
        }

        override fun close() = finish(openFailed = false)

        private fun finish(openFailed: Boolean) {
            if (!stopped.compareAndSet(false, true)) return
            synchronized(sessions) { sessions.remove(this) }
            // CHANNEL is the wire fallback for an unspecified close. A normal
            // unbind or EOF should not appear in our local log as a VPN failure.
            val reason = reason()
            if (reason != null || openFailed) record.fail(reason) else record.close()
            vpn.close()
            host.close()
        }
    }

    override fun onBind(intent: Intent): IBinder = synchronized(sessions) {
        Requests().also { endpoint = it }
    }

    private fun disconnect() {
        val remaining = synchronized(sessions) {
            endpoint = null
            sessions.toList()
        }
        remaining.forEach { it.close() }
    }

    override fun onUnbind(intent: Intent): Boolean {
        disconnect()
        return false
    }

    override fun onDestroy() {
        disconnect()
        workers.shutdownNow()
        super.onDestroy()
    }
}
