package io.github.gys0821.wgni

import android.os.SystemClock
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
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

// The bridge authenticates its outer TCP session. VPN ownership, routing
// scope and explicit approval remain independent requirements of the monitor.
internal interface OuterTunnel : java.io.Closeable {
    fun observe(changed: (String?) -> Unit)
    fun matchesOwner(uid: Int): Boolean
    fun fresh(): Boolean
}

// A fresh challenge is authenticated in both directions. The profile token
// cannot authenticate this control channel. Never transmit the pairing key.
internal class BridgeProbe(private val key: ByteArray, private val port: Int = 31419) {
    data class Sample(val state: String, val epoch: String, val sent: Long, val received: Long)

    private fun sign(text: String): String = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(text.toByteArray(Charsets.US_ASCII)).hex()
    }

    fun read(): Sample = Socket().use { socket ->
        val challenge = "WG1 " + ByteArray(16).also(rng::nextBytes).hex()
        val start = SystemClock.elapsedRealtime()
        socket.connect(InetSocketAddress("127.0.0.1", port), 650)
        socket.soTimeout = 700
        socket.getOutputStream().write(("$challenge ${sign(challenge)}\n").toByteArray(Charsets.US_ASCII))
        val input = socket.getInputStream().buffered()
        val line = StringBuilder()
        while (true) {
            val ch = input.read()
            if (SystemClock.elapsedRealtime() - start > 1500) throw IOException()
            if (ch == 10) break
            if (ch !in 32..126 || line.length >= 220) throw SecurityException()
            line.append(ch.toChar())
        }
        val body = line.toString().substringBeforeLast(' ')
        val signature = line.toString().substringAfterLast(' ')
        if (!body.startsWith("$challenge ") ||
            !MessageDigest.isEqual(signature.toByteArray(), sign(body).toByteArray())) throw SecurityException()
        val parts = body.split(' ')
        require(parts.size == 6 && parts[2] in setOf("UP", "WAIT", "DIAL"))
        require(parts[3].matches(Regex("[0-9a-f]{32}")))
        val value = Sample(parts[2], parts[3], parts[4].toLong(), parts[5].toLong())
        require(value.sent >= 0 && value.received >= 0)
        if (value.state == "UP") require(value.epoch.any { it != '0' } && value.received > 0 && value.sent > 0)
        value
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
internal class NordTunnel(private val key: ByteArray?, private val uid: Int?) : OuterTunnel {
    private val continuity = BridgeContinuity()
    @Volatile private var closed = false
    @Volatile private var ownerMismatch = false
    @Volatile private var label = "WAIT_TERMUX"
    private var worker: Thread? = null
    val status get() = when {
        closed -> "ENDED"
        key == null -> "NOT_PAIRED"
        uid == null -> "OPENVPN_NOT_FOUND"
        ownerMismatch -> "OTHER_VPN"
        else -> label
    }

    // AOSP often redacts the owner for every caller other than the VPN app.
    // Keep the approved Network + IPv4 scope checks in either case.
    override fun matchesOwner(uid: Int): Boolean {
        ownerMismatch = this.uid == null || (uid >= 0 && uid != this.uid)
        return !ownerMismatch
    }
    override fun fresh() = !closed && continuity.fresh(SystemClock.elapsedRealtime())

    @Synchronized override fun observe(changed: (String?) -> Unit) {
        if (key == null || uid == null || closed || worker != null) return
        val probe = BridgeProbe(key)
        worker = thread(name = "WGNI outer tunnel", isDaemon = true) {
            while (!closed) {
                val sample = try {
                    probe.read().also {
                        label = "${it.state} · TCP ↑ ${it.sent} B · ↓ ${it.received} B"
                    }
                } catch (_: SecurityException) {
                    label = "PAIR_REJECTED"
                    null
                } catch (_: Exception) {
                    label = "NO_STREAM"
                    null
                }
                if (closed) break
                changed(continuity.update(sample, SystemClock.elapsedRealtime()))
                try {
                    Thread.sleep(1600)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    @Synchronized override fun close() {
        closed = true
        worker?.interrupt()
    }
}
