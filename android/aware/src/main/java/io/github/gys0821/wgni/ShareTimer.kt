package io.github.gys0821.wgni

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

// One control connection per sharing session. A null deadline keeps the relay
// running without a timer. Only the main thread changes the alarm and UI state.
internal class ShareTimer(
    private val context: Context,
    private val main: Handler,
    minutes: Int,
    private val onChanged: () -> Unit,
    private val onStop: (Int) -> Unit
) : Closeable {
    private fun deadline(duration: Int) =
        if (duration == 0) null else SystemClock.elapsedRealtime() + duration * 60_000L

    var durationMinutes = minutes
        private set
    var deadlineMs = deadline(minutes)
        private set
    val expired get() = deadlineMs?.let { SystemClock.elapsedRealtime() >= it } == true
    private var pending: Long? = null
    private var pendingMinutes = 0
    val updating get() = pending != null
    private val alarms = requireNotNull(context.getSystemService(AlarmManager::class.java))
    private var alarm: PendingIntent? = null
    private val expire = Runnable { if (!closed && expired) onStop(R.string.timer_expired) }
    var failureInfo: ErrorInfo? = null
        private set
    // A per-read timeout alone can be extended indefinitely by partial replies.
    private val pairingTimeout = Runnable {
        if (!closed) {
            failureInfo = ErrorInfo(ErrorInfo.Type.TIMEOUT, null)
            onStop(R.string.timer_relay_error)
        }
    }
    private val timeout = Runnable {
        if (!closed && updating) {
            failureInfo = ErrorInfo(ErrorInfo.Type.TIMEOUT, null)
            onStop(R.string.timer_relay_lost)
        }
    }
    private val launchTimeout = Runnable {
        if (!closed) {
            failureInfo = ErrorInfo(ErrorInfo.Type.TIMEOUT, null)
            onStop(R.string.termux_timeout)
        }
    }
    @Volatile private var control = Socket()
    @Volatile private var closed = false

    fun matches(intent: Intent) = expired && intent.getLongExtra(DEADLINE, -1) == deadlineMs

    private fun cancelAlarm() {
        main.removeCallbacks(expire)
        alarm?.let {
            alarms.cancel(it)
            it.cancel()
        }
        alarm = null
    }

    fun schedule(): Boolean {
        cancelAlarm()
        val end = deadlineMs ?: return true
        if (Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms()) return false
        val operation = PendingIntent.getService(context, 2,
            Intent(context, LinkService::class.java).setAction(EXPIRE).putExtra(DEADLINE, end),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
        alarm = operation
        try {
            alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, end, operation)
        } catch (_: SecurityException) {
            return false
        }
        // The handler also covers consecutive short timers when Android limits idle alarms.
        main.postDelayed(expire, end - SystemClock.elapsedRealtime())
        return true
    }

    private fun authenticate(input: DataInputStream, pin: String, initial: Long) {
        val output = control.getOutputStream()
        val hello = "WGT2".toByteArray() + ByteArray(32).also { SecureRandom().nextBytes(it) }
        output.write(hello)
        val challenge = ByteArray(48).also(input::readFully)
        val proof = ByteArray(32).also(input::readFully)
        val spec = PBEKeySpec(pin.toCharArray(), challenge.copyOf(16), 120_000, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec)
        spec.clearPassword()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.encoded, "HmacSHA256"))
        val transcript = hello + challenge
        check(MessageDigest.isEqual(proof, mac.doFinal("S".toByteArray() + transcript)))
        val value = ByteBuffer.allocate(8).putLong(initial).array()
        output.write(value + mac.doFinal("C".toByteArray() + transcript + value))
        check(input.readLong() == initial)
    }

    fun connect(pin: String, automatic: Boolean, managedVpn: Boolean = false, onReady: () -> Unit) {
        main.postDelayed(pairingTimeout, 15_000)
        if (!automatic) return connectControl(pin, false, onReady)
        thread(name = "WGNI relay setup", isDaemon = true) {
            val free = TermuxRelay.portsFree()
            main.post {
                // Stop and dispatch are serialized. A delayed preflight from an
                // old session may never launch a command for its replacement.
                if (closed) return@post
                if (expired) return@post onStop(R.string.timer_expired)
                if (!free) return@post onStop(R.string.termux_busy)
                val error = TermuxRelay.launch(context, managedVpn)
                if (error != null) return@post onStop(error)
                main.postDelayed(launchTimeout, 10_000)
                connectControl(pin, true, onReady)
            }
        }
    }

    private fun connectControl(pin: String, automatic: Boolean, onReady: () -> Unit) {
        val initial = deadlineMs ?: 0L
        thread(name = "WGNI timer", isDaemon = true) {
            var ready = false
            var failure: ErrorInfo? = null
            try {
                val address = InetSocketAddress("127.0.0.1", PORT)
                var delay = 50L
                while (!closed) {
                    try {
                        control.connect(address, 1500)
                        break
                    } catch (error: ConnectException) {
                        if (!automatic) throw error
                        // Termux is starting. Retry just the local connection,
                        // never the command or a failed authentication.
                        runCatching { control.close() }
                        Thread.sleep(delay)
                        delay = minOf(250L, delay * 2)
                        control = Socket()
                    }
                }
                if (closed) return@thread
                main.removeCallbacks(launchTimeout)
                control.soTimeout = 10_000
                val input = DataInputStream(control.getInputStream())
                authenticate(input, pin, initial)
                ready = true
                main.removeCallbacks(pairingTimeout)
                main.post {
                    if (!closed) {
                        if (expired) onStop(R.string.timer_expired) else onReady()
                    }
                }
                // Block until a confirmation or EOF. No polling or keepalive is needed.
                control.soTimeout = 0
                while (true) {
                    val confirmed = input.readLong()
                    main.post { confirm(confirmed) }
                }
            } catch (error: Exception) {
                failure = ErrorInfo.from(error)
            } finally {
                runCatching { control.close() }
                main.post {
                    if (!closed) {
                        if (!expired) failureInfo = failure
                        onStop(when {
                            expired -> R.string.timer_expired
                            ready -> R.string.timer_relay_lost
                            else -> R.string.timer_relay_error
                        })
                    }
                }
            }
        }
    }

    fun change(minutes: Int) {
        if (closed || updating || minutes !in 0..MAX_MINUTES) return
        if (expired) return onStop(R.string.timer_expired)
        val requested = deadline(minutes) ?: 0L
        pendingMinutes = minutes
        pending = requested
        onChanged()
        main.postDelayed(timeout, 5000)
        thread(name = "WGNI timer update", isDaemon = true) {
            try {
                DataOutputStream(control.getOutputStream()).writeLong(requested)
            } catch (_: Exception) {
                runCatching { control.close() }
            }
        }
    }

    // The old alarm stays armed until Termux confirms the replacement.
    private fun confirm(confirmed: Long) {
        if (closed) return
        if (expired) return onStop(R.string.timer_expired)
        if (confirmed != pending) return onStop(R.string.timer_relay_lost)
        main.removeCallbacks(timeout)
        pending = null
        durationMinutes = pendingMinutes
        deadlineMs = confirmed.takeIf { it != 0L }
        if (expired) return onStop(R.string.timer_expired)
        if (!schedule()) return onStop(R.string.timer_alarm_error)
        onChanged()
    }

    override fun close() {
        closed = true
        main.removeCallbacks(launchTimeout)
        main.removeCallbacks(pairingTimeout)
        main.removeCallbacks(timeout)
        cancelAlarm()
        runCatching { control.close() }
    }

    companion object {
        const val MINUTES = "timerMinutes"
        const val MAX_MINUTES = 1440
        const val EXPIRE = "io.github.gys0821.wgni.EXPIRE"
        private const val DEADLINE = "deadlineMs"
        const val PORT = 31418
    }
}
