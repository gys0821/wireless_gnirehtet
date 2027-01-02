package io.github.gys0821.wgni

import android.os.Handler
import android.os.SystemClock
import java.net.InetAddress

internal data class DnsSample(
    val pending: Int = 0, val slow: Int = 0, val errors: Int = 0,
    val lastMs: Long? = null, val lastError: Int? = null,
    val p50Ms: Long? = null, val p95Ms: Long? = null, val maxMs: Long? = null,
    val queueMs: Long? = null, val replyMs: Long? = null, val tunDrops: Long = 0
) {
    companion object {
        const val WINDOW = 128
    }
}

// Track plain UDP/53 on B. Only a resolver index, client port and transaction
// ID are needed for matching. Never retain packets or inspect query names.
internal class DnsMonitor(
    servers: List<InetAddress>,
    private val main: Handler,
    private val coded: Boolean = false,
    private val showDelay: (Boolean) -> Unit
) {
    private companion object {
        const val SLOW_MS = 8_000L
        const val RECOVERY_MS = 5_000L
        const val EXPIRE_MS = 30_000L
        const val LIMIT = 128
    }

    private class Request(val start: Long, var sending: Boolean = false, var warned: Boolean = false, var sentAt: Long? = null)
    private val addresses = servers.mapNotNull {
        val bytes = it.address
        if (bytes.size == 4) bytes.ipv4(0) else null
    }.toIntArray()
    private val requests = mutableMapOf<Long, Request>()
    private var slow = 0
    private var errors = 0
    private var lastMs: Long? = null
    private var lastError: Int? = null
    private val recent = if (coded) LongArray(DnsSample.WINDOW) else null
    private var count = 0
    private var cursor = 0
    private var queueMs: Long? = null
    private var replyMs: Long? = null
    private var tunDrops = 0L
    private var delayed = false
    // A warning can outlive the request that raised it. Retiring a socket
    // cancels only that socket's warning, including after request expiry.
    private val unanswered = mutableSetOf<Long>()
    private var overflow = false
    private var retirements = 0L
    private var recoverAt: Long? = null
    private var closed = false
    private var deadline = Long.MAX_VALUE
    private val timeout = Runnable { refresh() }

    // Nearest ranks over the last 128 matched, delivered network answers.
    // Do not sort on the reader or writer threads.
    @Synchronized fun sample(): DnsSample {
        val sorted = recent?.takeIf { count > 0 }?.copyOf(count)?.apply { sort() }
        fun percentile(p: Int) = sorted?.get((count * p - 1) / 100)
        return DnsSample(requests.size, slow, errors, lastMs, lastError, percentile(50), percentile(95),
            sorted?.last(), queueMs, replyMs, tunDrops)
    }

    private fun ByteArray.word(i: Int) = (this[i].toInt() and 255) * 256 + (this[i + 1].toInt() and 255)
    private fun ByteArray.ipv4(i: Int) = (word(i) shl 16) or word(i + 2)

    // Both directions reuse their packet buffers. Filter before taking the lock.
    private fun key(packet: ByteArray, size: Int, reply: Boolean): Long? {
        if (size !in 40..packet.size || packet[0] != 0x45.toByte() || packet[9] != 17.toByte()) return null
        if (packet.word(if (reply) 20 else 22) != 53 || (packet[30] < 0) != reply) return null
        if (packet.word(24) != size - 20 || packet.word(6) and 0x3fff != 0) return null
        val server = addresses.indexOf(packet.ipv4(if (reply) 12 else 16))
        if (server < 0) return null
        val client = packet.word(if (reply) 22 else 20)
        return (server.toLong() shl 32) or (client.toLong() shl 16) or packet.word(28).toLong()
    }

    fun observe(packet: ByteArray, size: Int, reply: Boolean) {
        val key = key(packet, size, reply) ?: return
        track(key, if (reply) packet[31].toInt() and 15 else null)
    }

    // The classifier may call retired() while it holds its flow locks.
    // Never call back into it under this monitor, or let an earlier check
    // recreate a pending query after a concurrent retirement.
    // A response can race output, but a packet rejected at the final
    // ownership check has no response to wait for. Only arm the timeout
    // after a successful write. Retries never own the original request.
    fun stageRouted(packet: ByteArray, size: Int, current: () -> Boolean): ((Boolean) -> Unit)? {
        val key = key(packet, size, reply = false) ?: return null
        val before = synchronized(this) {
            if (closed) return null
            retirements
        }
        if (!current()) return null
        val request = synchronized(this) {
            if (closed || before != retirements || requests.size == LIMIT || key in requests) return null
            Request(SystemClock.elapsedRealtime(), sending = true).also { requests[key] = it }
        }
        return { sent ->
            synchronized(this) {
                // A reply, retirement or close may already have consumed it.
                if (requests[key] === request) {
                    if (!sent) requests.remove(key)
                    else {
                        request.sending = false
                        schedule(request.start + SLOW_MS, SystemClock.elapsedRealtime())
                    }
                }
            }
        }
    }

    @Synchronized fun retired(key: FlowKey) {
        if (closed || key.protocol != 17 || key.remotePort != 53) return
        val server = addresses.indexOf(key.remoteIp)
        if (server < 0) return
        retirements++
        val socket = (server.toLong() shl 16) or key.localPort.toLong()
        val removed = requests.keys.removeAll { it ushr 16 == socket }
        val warned = unanswered.remove(socket)
        if (delayed && (removed || warned)) {
            val now = SystemClock.elapsedRealtime()
            schedule(now, now)
        }
    }

    // Retain at most one window of socket identities. Beyond it only an
    // actual matched answer can clear the extra warnings.
    private fun needAnswer(key: Long) {
        val socket = key ushr 16
        if (unanswered.size < LIMIT) unanswered.add(socket)
        else if (socket !in unanswered) overflow = true
    }

    // Checking for a retry must not consume an answer before TUN accepts it.
    fun pendingReply(packet: ByteArray): Boolean {
        val key = key(packet, packet.size, reply = true) ?: return false
        synchronized(this) {
            val request = requests[key] ?: return false
            return SystemClock.elapsedRealtime() - request.start < EXPIRE_MS
        }
    }

    // A reply may race the local write completion. Never re-create a request
    // or shift its first send time when the same query is retransmitted.
    fun sent(packet: ByteArray, size: Int) {
        if (!coded) return
        val key = key(packet, size, false) ?: return
        synchronized(this) {
            val request = requests[key] ?: return
            if (request.sentAt == null) request.sentAt = SystemClock.elapsedRealtime()
        }
    }

    // A synthesized answer can fulfill a forwarded retry, but its wait is
    // not another network latency sample or evidence of link recovery.
    fun satisfied(packet: ByteArray, size: Int) = retire(packet, size, dropped = false)

    fun deliveryFailed(packet: ByteArray, size: Int) = retire(packet, size, dropped = true)

    private fun retire(packet: ByteArray, size: Int, dropped: Boolean) {
        if (!coded) return
        val key = key(packet, size, true) ?: return
        synchronized(this) {
            if (closed) return
            if (dropped) tunDrops++
            val request = requests.remove(key) ?: return
            val now = SystemClock.elapsedRealtime()
            if (!request.warned && now - request.start >= SLOW_MS) slow++
            if (delayed && request.warned) {
                if (dropped) needAnswer(key)
                schedule(now, now)
            }
        }
    }

    @Synchronized private fun track(key: Long, rcode: Int?) {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        if (rcode == null) {
            // Retransmission of the same query keeps its initial deadline.
            if (requests.size == LIMIT || key in requests) return
            requests[key] = Request(now)
            schedule(now + SLOW_MS, now)
            return
        }

        val request = requests.remove(key) ?: return
        val elapsed = now - request.start
        if (elapsed >= SLOW_MS) {
            if (!request.warned) slow++
            // The main thread can be late running the next deadline.
            recoverAt = null
        }
        if (elapsed >= EXPIRE_MS) return
        lastMs = elapsed
        if (recent != null) {
            recent[cursor] = elapsed
            cursor = (cursor + 1) % recent.size
            count = minOf(count + 1, recent.size)
            queueMs = request.sentAt?.let { it - request.start }
            replyMs = request.sentAt?.let { now - it }
        }
        // NXDOMAIN is a valid negative answer. SERVFAIL, REFUSED and other
        // resolver errors are evidence of a problem even if the reply was fast.
        if (rcode != 0 && rcode != 3) {
            errors++
            lastError = rcode
            if (request.warned) needAnswer(key)
        } else if (delayed) {
            unanswered.clear()
            overflow = false
            if (recoverAt == null) schedule(now, now)
        }
    }

    // At most one main-thread task, regardless of DNS traffic volume.
    private fun schedule(at: Long, now: Long) {
        if (at >= deadline) return
        if (deadline != Long.MAX_VALUE) main.removeCallbacks(timeout)
        deadline = at
        main.postDelayed(timeout, (at - now).coerceAtLeast(0))
    }

    private fun refresh() {
        val warn = synchronized(this) {
            if (closed) return
            deadline = Long.MAX_VALUE
            val now = SystemClock.elapsedRealtime()
            var nextCheck = Long.MAX_VALUE
            var overdue = false
            val iterator = requests.entries.iterator()
            while (iterator.hasNext()) {
                val (key, request) = iterator.next()
                if (request.sending) continue
                val age = now - request.start
                if (!request.warned && age >= SLOW_MS) {
                    slow++
                    request.warned = true
                    needAnswer(key)
                }
                if (age >= EXPIRE_MS) {
                    iterator.remove()
                } else {
                    if (request.warned) overdue = true
                    val interval = if (request.warned) EXPIRE_MS else SLOW_MS
                    nextCheck = minOf(nextCheck, request.start + interval)
                }
            }
            // Expiry alone never indicates recovery. Require a matched answer
            // and wait for other overdue requests to finish or age out.
            var next = overdue || unanswered.isNotEmpty() || overflow
            if (coded && delayed && !next) {
                // A burst of replies crossing eight seconds in succession
                // should yield one warning. Fast replies don't extend the wait.
                val until = recoverAt ?: (now + RECOVERY_MS)
                if (now < until) {
                    recoverAt = until
                    next = true
                    nextCheck = minOf(nextCheck, until)
                } else recoverAt = null
            } else recoverAt = null
            schedule(nextCheck, now)
            if (next == delayed) return
            delayed = next
            next
        }
        showDelay(warn)
    }

    @Synchronized fun close() {
        closed = true
        requests.clear()
        unanswered.clear()
        main.removeCallbacks(timeout)
    }
}
