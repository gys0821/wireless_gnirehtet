package io.github.gys0821.wgni

import android.os.Handler
import android.os.SystemClock
import java.net.InetAddress
import java.security.MessageDigest
import java.util.WeakHashMap

internal data class DnsSample(
    val pending: Int = 0, val slow: Int = 0, val errors: Int = 0,
    val lastMs: Long? = null, val lastError: Int? = null,
    val p50Ms: Long? = null, val p95Ms: Long? = null, val maxMs: Long? = null,
    val queueMs: Long? = null, val replyMs: Long? = null, val tunDrops: Long = 0,
    val unsent: Int = 0, val oldestUnsentMs: Long? = null, val oldestSentMs: Long? = null,
    val expired: Long = 0, val unconfirmed: Boolean = false,
    val smallReplies: Long = 0, val ednsReplies: Long = 0, val largerReplies: Long = 0
) {
    companion object {
        const val WINDOW = 128
    }
}

// Track plain UDP/53 on B. Keep no packets or names. On LE, a transient
// question digest prevents an old transaction from completing a reused ID.
// Only aggregate counts and elapsed times leave this class.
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

    private class Request(val start: Long, val question: ByteArray?, queued: Boolean) {
        var warned = false
        var sentAt: Long? = null
        private val limit = start + 2 * EXPIRE_MS
        var responseUntil = start + EXPIRE_MS
            private set
        // The sender owns each unmodified UDP array through write completion.
        // Array identity distinguishes even byte-for-byte identical generations.
        // Never extend a deadline just because a producer tried to enqueue.
        val writes = if (queued) WeakHashMap<ByteArray, Boolean>() else null
        val expires get() = if (writes.isNullOrEmpty()) responseUntil else limit

        fun sent(packet: ByteArray, now: Long) {
            if (writes != null && writes.remove(packet) == null) return
            if (sentAt == null) sentAt = now
            // Keep the first slow deadline and the first local write time.
            // Only a completed write earns a new response window. Bound the
            // total retention even for a caller retrying forever.
            responseUntil = minOf(limit, now + EXPIRE_MS)
        }
    }
    val resolvers = servers.toList()
    private val addresses = resolvers.map { it.address }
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
    private var expired = 0L
    private var smallReplies = 0L
    private var ednsReplies = 0L
    private var largerReplies = 0L
    private var delayed = false
    private var needsAnswer = false
    private var recoverAt: Long? = null
    private var closed = false
    private var deadline = Long.MAX_VALUE
    private val timeout = Runnable { refresh() }

    // Nearest ranks over the last 128 matched, delivered network answers.
    // Do not sort on the reader or writer threads.
    @Synchronized fun sample(): DnsSample {
        val sorted = recent?.takeIf { count > 0 }?.copyOf(count)?.apply { sort() }
        fun percentile(p: Int) = sorted?.get((count * p - 1) / 100)
        var unsent = 0
        var oldestUnsent: Long? = null
        var oldestSent: Long? = null
        if (coded && requests.isNotEmpty()) {
            val now = SystemClock.elapsedRealtime()
            for (r in requests.values) {
                val sent = r.sentAt
                if (sent == null) {
                    unsent++
                    oldestUnsent = maxOf(oldestUnsent ?: 0L, now - r.start)
                } else oldestSent = maxOf(oldestSent ?: 0L, now - sent)
            }
        }
        return DnsSample(requests.size, slow, errors, lastMs, lastError, percentile(50), percentile(95),
            sorted?.last(), queueMs, replyMs, tunDrops, unsent, oldestUnsent, oldestSent, expired,
            coded && delayed && needsAnswer && requests.none { it.value.warned },
            smallReplies, ednsReplies, largerReplies)
    }

    private fun ByteArray.word(i: Int) = (this[i].toInt() and 255) * 256 + (this[i + 1].toInt() and 255)

    // Both directions reuse their packet buffers. Filter before taking the lock.
    private fun key(packet: ByteArray, size: Int, reply: Boolean): Long? {
        if (size !in 40..packet.size || packet[0] != 0x45.toByte() || packet[9] != 17.toByte()) return null
        if (packet.word(if (reply) 20 else 22) != 53 || (packet[30] < 0) != reply) return null
        if (packet.word(24) != size - 20 || packet.word(6) and 0x3fff != 0) return null
        val ip = if (reply) 12 else 16
        val server = addresses.indexOfFirst { addr ->
            addr.size == 4 && addr.indices.all { packet[ip + it] == addr[it] }
        }
        if (server < 0) return null
        val client = packet.word(if (reply) 22 else 20)
        return (server.toLong() shl 32) or (client.toLong() shl 16) or packet.word(28).toLong()
    }

    private fun question(packet: ByteArray, size: Int): ByteArray? {
        if (!coded || packet.word(32) != 1) return null
        val end = CodedDnsQueries.questionEnd(packet, size) ?: return null
        return MessageDigest.getInstance("SHA-256").run {
            update(packet, 40, end - 40)
            digest()
        }
    }

    fun isReply(packet: ByteArray, size: Int) = key(packet, size, reply = true) != null

    fun observe(packet: ByteArray, size: Int, reply: Boolean) {
        val key = key(packet, size, reply) ?: return
        val question = question(packet, size)
        if (reply) answer(key, question, packet[31].toInt() and 15, size)
        else request(key, question, queued = false)
    }

    // Start the original eight-second clock before admission can block. Only
    // the sender's admission callback can grant extra time for a queued write.
    fun observeQueued(packet: ByteArray, size: Int): ((ByteArray) -> Unit)? {
        val key = key(packet, size, reply = false) ?: return null
        val question = question(packet, size)
        val request = request(key, question, queued = question != null) ?: return null
        val writes = request.writes ?: return null
        return { copy ->
            synchronized(this) {
                if (requests[key] === request && SystemClock.elapsedRealtime() < request.expires) {
                    writes[copy] = true
                }
            }
        }
    }

    // A locally handled question may supersede an outstanding network query.
    // Coalescing itself cannot restart a timer or prove network recovery.
    fun localQuery(packet: ByteArray, size: Int) {
        if (!coded) return
        val key = key(packet, size, false) ?: return
        val question = question(packet, size)
        synchronized(this) {
            val previous = requests[key] ?: return
            if (!previous.question.contentEquals(question)) {
                requests.remove(key)
                if (previous.warned) refreshSoon()
            }
        }
    }

    private fun refreshSoon() {
        val now = SystemClock.elapsedRealtime()
        schedule(now, now)
    }

    // A reply may race the local write completion. Never re-create a request
    // or shift its first send time when the same query is retransmitted.
    fun sent(packet: ByteArray, size: Int) {
        if (!coded) return
        val key = key(packet, size, false) ?: return
        val question = question(packet, size)
        synchronized(this) {
            val request = requests[key] ?: return
            if (!request.question.contentEquals(question)) return
            val now = SystemClock.elapsedRealtime()
            if (now < request.expires) {
                request.sent(packet, now)
                // Draining the queue can shorten the next deadline.
                if (request.warned) schedule(request.expires, now)
            }
        }
    }

    // A synthesized answer can fulfill a forwarded retry, but its wait is
    // not another network latency sample or evidence of link recovery.
    fun satisfied(packet: ByteArray, size: Int) = retire(packet, size, dropped = false)

    fun deliveryFailed(packet: ByteArray, size: Int, synthetic: Boolean = false) =
        retire(packet, size, dropped = true, synthetic = synthetic)

    private fun retire(packet: ByteArray, size: Int, dropped: Boolean, synthetic: Boolean = false) {
        val key = key(packet, size, true) ?: return
        val question = question(packet, size)
        synchronized(this) {
            if (closed) return
            val request = requests[key]?.takeIf { it.question.contentEquals(question) }
            if (request != null) requests.remove(key)
            // Cached answers and copies for coalesced callers need no separate
            // upstream request. Ignore unrelated network replies on all links.
            if (dropped && (request != null || synthetic)) tunDrops++
            if (request == null) return
            val now = SystemClock.elapsedRealtime()
            if (!request.warned && now - request.start >= SLOW_MS) slow++
            if (delayed && request.warned) {
                if (dropped) needsAnswer = true
                schedule(now, now)
            }
        }
    }

    @Synchronized private fun request(key: Long, question: ByteArray?, queued: Boolean): Request? {
        if (closed) return null
        val now = SystemClock.elapsedRealtime()
        val previous = requests[key]
        if (previous != null) {
            if (now < previous.expires && previous.question.contentEquals(question)) return previous
            if (coded && now >= previous.expires) expired++
            if (previous.warned) schedule(now, now)
        } else if (requests.size == LIMIT) return null
        val current = Request(now, question, queued)
        requests[key] = current
        schedule(now + SLOW_MS, now)
        return current
    }

    @Synchronized private fun answer(key: Long, question: ByteArray?, rcode: Int, size: Int) {
        val request = requests[key] ?: return
        if (!request.question.contentEquals(question)) return
        val now = SystemClock.elapsedRealtime()
        // Holding the request for a pending write does not make an expired
        // answer to the previous transmission evidence of recovery.
        if (now >= request.responseUntil && now < request.expires) return
        requests.remove(key)
        val elapsed = now - request.start
        if (elapsed >= SLOW_MS) {
            if (!request.warned) slow++
            // The main thread can be late running the next deadline.
            recoverAt = null
        }
        if (now >= request.expires) {
            if (coded) expired++
            return
        }
        lastMs = elapsed
        if (recent != null) {
            when (size - 28) {
                in 0..512 -> smallReplies++
                in 513..1232 -> ednsReplies++
                else -> largerReplies++
            }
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
            if (request.warned) needsAnswer = true
        } else if (delayed) {
            needsAnswer = false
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
            val iterator = requests.values.iterator()
            while (iterator.hasNext()) {
                val request = iterator.next()
                val age = now - request.start
                if (!request.warned && age >= SLOW_MS) {
                    slow++
                    request.warned = true
                    needsAnswer = true
                }
                if (now >= request.expires) {
                    if (coded) expired++
                    iterator.remove()
                } else {
                    if (request.warned) overdue = true
                    val at = if (request.warned) request.expires else request.start + SLOW_MS
                    nextCheck = minOf(nextCheck, at)
                }
            }
            // Expiry alone never indicates recovery. Require a matched answer
            // and wait for other overdue requests to finish or age out.
            var next = overdue || needsAnswer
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
        main.removeCallbacks(timeout)
    }
}
