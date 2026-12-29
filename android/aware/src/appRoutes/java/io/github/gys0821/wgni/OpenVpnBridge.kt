package io.github.gys0821.wgni

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.AtomicFile
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

private val rng = SecureRandom()
private fun ByteArray.hex(): String = buildString {
    for (b in this@hex) {
        append("0123456789abcdef"[(b.toInt() and 255) ushr 4])
        append("0123456789abcdef"[b.toInt() and 15])
    }
}

// Android UI access and route creation use the same provider. Creating the
// provider, inspecting status and starting a service never create a credential.
internal class OpenVpnProvider(private val context: Context) : VpnProviderBackend {
    private val live = AtomicReference<OpenVpnTunnel?>()
    private val file by lazy { AtomicFile(File(context.noBackupFilesDir, "openvpn.key")) }

    private fun owner(): Int? = try {
        context.packageManager.getApplicationInfo("de.blinkt.openvpn", 0)
            .takeIf { it.enabled && it.uid > 0 }?.uid
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    override fun installed() = owner() != null

    // A torn/corrupt file must not silently replace either end of a pairing.
    private fun readKey(): ByteArray? {
        if (!file.baseFile.exists()) return null
        return DataInputStream(file.openRead()).use { input ->
            ByteArray(32).also {
                input.readFully(it)
                check(input.read() == -1)
            }
        }
    }

    @Synchronized override fun pairingCode(): String {
        readKey()?.let { return it.hex() }
        val key = ByteArray(32).also(rng::nextBytes)
        val output = file.startWrite()
        try {
            output.write(key)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        check(key.contentEquals(readKey()))
        return key.hex()
    }

    @Synchronized override fun openTunnel(): OuterTunnel {
        val key = runCatching { readKey() }
        val tunnel = OpenVpnTunnel(key.getOrNull(), owner(), key.isFailure) { ended ->
            live.compareAndSet(ended, null)
        }
        live.set(tunnel)
        return tunnel
    }

    override fun liveStatus() = live.get()?.status

    @Synchronized override fun status(): String {
        liveStatus()?.let { return it }
        return try {
            if (readKey() == null) "NOT_PAIRED" else "PAIRED"
        } catch (_: Exception) {
            "PAIR_INVALID"
        }
    }
}

// A fresh challenge is authenticated in both directions. The profile token
// cannot authenticate this control channel. Never transmit the pairing key.
internal class BridgeProbe(private val key: ByteArray, private val port: Int = 31419) : Closeable {
    data class Sample(val state: String, val epoch: String, val sent: Long, val received: Long)

    private companion object {
        const val MAX_LINE = 220
        const val READ_TIMEOUT = 700
        const val DEADLINE_MS = 1500L
        val EPOCH = Regex("[0-9a-f]{32}")
    }

    // The active-socket guard serializes access. doFinal resets the MAC for
    // the next message. Reuse only per probe, never across pairing keys.
    private val signer by lazy {
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
    }
    private fun sign(text: String) = signer.doFinal(text.toByteArray(Charsets.US_ASCII)).hex()
    private val response = ByteArray(MAX_LINE + 1)

    private val active = AtomicReference<Socket?>()
    @Volatile private var closed = false

    // Thread interruption alone cannot wake a socket read on all devices.
    override fun close() {
        closed = true
        runCatching { active.getAndSet(null)?.close() }
    }

    fun read(): Sample = Socket().use { socket ->
        check(active.compareAndSet(null, socket))
        try {
            if (closed) throw IOException()
            receive(socket)
        } finally {
            active.compareAndSet(socket, null)
        }
    }

    // Replies fit in a single small buffer. Bound a fragmented reply by a
    // single elapsed-time deadline, including connect, write and suspension.
    private fun readLine(socket: Socket, deadline: Long): String {
        val input = socket.getInputStream()
        var offset = 0
        var timeout = 0
        while (offset < response.size) {
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0L) throw SocketTimeoutException()
            val limit = minOf(READ_TIMEOUT, left.toInt())
            if (timeout != limit) {
                socket.soTimeout = limit
                timeout = limit
            }
            val n = input.read(response, offset, response.size - offset)
            if (SystemClock.elapsedRealtime() >= deadline) throw SocketTimeoutException()
            if (n <= 0) throw SecurityException()
            for (i in offset until offset + n) {
                val ch = response[i].toInt()
                if (ch == 10) return String(response, 0, i, Charsets.US_ASCII)
                if (ch !in 32..126) throw SecurityException()
            }
            offset += n
        }
        throw SecurityException()
    }

    private fun receive(socket: Socket): Sample {
        val challenge = "WG1 " + ByteArray(16).also(rng::nextBytes).hex()
        val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
        socket.connect(InetSocketAddress("127.0.0.1", port), 650)
        socket.getOutputStream().write(("$challenge ${sign(challenge)}\n").toByteArray(Charsets.US_ASCII))
        val line = readLine(socket, deadline)
        val body = line.substringBeforeLast(' ')
        val signature = line.substringAfterLast(' ')
        if (!body.startsWith("$challenge ") ||
            !MessageDigest.isEqual(signature.toByteArray(), sign(body).toByteArray())) throw SecurityException()
        val parts = body.split(' ')
        require(parts.size == 6 && (parts[2] == "UP" || parts[2] == "WAIT" || parts[2] == "DIAL"))
        require(EPOCH.matches(parts[3]))
        val value = Sample(parts[2], parts[3], parts[4].toLong(), parts[5].toLong())
        require(value.sent >= 0 && value.received >= 0)
        if (value.state == "UP") require(value.epoch.any { it != '0' } && value.received > 0 && value.sent > 0)
        if (SystemClock.elapsedRealtime() >= deadline) throw SocketTimeoutException()
        return value
    }
}

// A single polling worker updates this state. The packet path only reads
// the expiry, so even a suspended worker cannot leave a grant valid forever.
internal class BridgeContinuity {
    private companion object {
        const val MAX_GAP_MS = 4_800L
    }

    @Volatile private var expiresAt = 0L
    private var last: String? = null
    private var lastAt = 0L

    fun fresh(now: Long) = now < expiresAt

    // A changed epoch, a missing sample or an expired grant requires two
    // successive authenticated UP samples before publishing the epoch.
    fun update(sample: BridgeProbe.Sample?, now: Long): String? {
        val epoch = sample?.takeIf { it.state == "UP" }?.epoch
        val continuous = epoch != null && epoch == last && now - lastAt in 0L until MAX_GAP_MS
        lastAt = now
        last = epoch
        expiresAt = if (continuous) now + MAX_GAP_MS else 0L
        return if (continuous) epoch else null
    }
}

// Off the packet and UI threads. Bound the lifetime of a missed sample,
// including when Android suspends the polling thread during a sleep cycle.
internal class OpenVpnTunnel(
    key: ByteArray?, private val uid: Int?,
    private val invalidKey: Boolean = false,
    private val ended: (OpenVpnTunnel) -> Unit = {}
) : OuterTunnel {
    private val probe = key?.let { BridgeProbe(it) }
    private val continuity = BridgeContinuity()
    @Volatile private var closed = false
    @Volatile private var ownerMismatch = false
    @Volatile private var label = "WAIT_TERMUX"
    private var worker: Thread? = null
    val status get() = when {
        closed -> "ENDED"
        invalidKey -> "PAIR_INVALID"
        probe == null -> "NOT_PAIRED"
        uid == null -> "OPENVPN_NOT_FOUND"
        ownerMismatch -> "OTHER_VPN"
        label == "UP" && !fresh() -> "NO_STREAM"
        else -> label
    }

    // AOSP often redacts the owner for every caller other than the VPN app.
    // Keep the approved Network + IPv4 scope checks in either case.
    override fun matchesOwner(uid: Int): Boolean {
        val matches = this.uid != null && (uid == -1 || uid == this.uid)
        ownerMismatch = !matches
        return matches
    }
    override fun fresh() = !closed && continuity.fresh(SystemClock.elapsedRealtime())

    @Synchronized override fun observe(changed: (String?) -> Unit) {
        if (probe == null || uid == null || closed || worker != null) return
        worker = thread(name = "WGNI outer tunnel", isDaemon = true) {
            while (!closed) {
                val sample = try {
                    probe.read()
                } catch (_: SecurityException) {
                    label = "PAIR_REJECTED"
                    null
                } catch (_: Exception) {
                    label = "NO_STREAM"
                    null
                }
                if (closed) break
                val current = continuity.update(sample, SystemClock.elapsedRealtime())
                if (sample != null) label = if (sample.state == "UP" && current == null)
                    "VERIFYING" else sample.state
                changed(current)
                try {
                    Thread.sleep(1600)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        probe?.close()
        worker?.interrupt()
        ended(this)
    }
}
