package io.github.gys0821.wgni

// One writer samples completed CoC data writes. This is a backpressure
// signal, not an estimate of radio throughput or remote delivery. Waiting
// for the next packet (including a long idle period) is never charged.
internal class CodedQueueBudget {
    private companion object {
        const val MAX = 32 * 1024
        const val MIN = 4 * 1024
        const val BULK = 768
        const val STARTUP = 8 * 1024
        const val BURST_MS = 1_000L
        const val HOLD_MS = 2_000L
        const val SLOW_WRITE_MS = 500L
        const val DNS_WAIT_MS = 1_500L
        const val IDLE_MS = 5_000L
    }

    @Volatile var limit = MAX
        private set
    // The sender lock protects this rolling window. Three actual DNS
    // forwards within a second temporarily constrain new bulk admissions.
    // Keep existing packets, learned capacity and overflow slots intact.
    private var older = Long.MIN_VALUE
    private var newer = Long.MIN_VALUE
    private var burstUntil = Long.MIN_VALUE
    private var slowUntil = Long.MIN_VALUE

    fun dnsQuery(nowMs: Long) {
        if (older != Long.MIN_VALUE && nowMs - older in 0..BURST_MS) burstUntil = nowMs + HOLD_MS
        older = newer
        newer = nowMs
    }

    // A single slow write alone cannot reduce the learned budget. With a
    // burst, or an aged queued DNS packet, briefly cap new bulk admissions.
    fun limitAt(nowMs: Long, oldestDnsAt: Long? = null): Int {
        val waiting = oldestDnsAt != null && nowMs - oldestDnsAt in DNS_WAIT_MS until DNS_WAIT_MS + HOLD_MS
        return when {
            waiting || (nowMs < burstUntil && nowMs < slowUntil) -> MIN
            nowMs < burstUntil -> minOf(limit, STARTUP)
            else -> limit
        }
    }

    private var volume = 0L
    private var busyMs = 0L
    private var writes = 0
    private var fastWindows = 0
    private var lastDataEnd = Long.MIN_VALUE
    private var smallBytes = 0
    private var smallMs = 0L
    private var smallWrites = 0

    fun wrote(bytes: Int, elapsedMs: Long, data: Boolean = true, startMs: Long = 0L) {
        // An intervening ACK, DNS or SYN-ACK neither contributes to a
        // DATA sample nor resets the silence measured since the last one.
        if (!data) return
        if (lastDataEnd != Long.MIN_VALUE && startMs - lastDataEnd >= IDLE_MS) {
            clearSmall()
            volume = 0
            busyMs = 0
            writes = 0
            fastWindows = 0
        }
        lastDataEnd = startMs + elapsedMs
        if (elapsedMs >= SLOW_WRITE_MS) slowUntil = lastDataEnd + HOLD_MS
        val elapsed = elapsedMs.coerceIn(0L, 60_000L)
        // Count a short DATA burst only after it carries a full sample.
        if (bytes < BULK) {
            smallBytes += bytes
            smallMs += elapsed
            smallWrites++
            if (smallBytes < BULK) return
            volume += smallBytes
            busyMs += smallMs
            writes += smallWrites
        } else {
            volume += bytes
            busyMs += elapsed
            writes++
        }
        clearSmall()
        // A single long write may just be a scheduling pause. Cap the
        // sample volume too, since buffered writes can finish in < 1 ms.
        if (writes < 2 || (busyMs < 1_000 && volume < MAX)) return

        // About two seconds of pending plaintext, rounded up to a power
        // of two. The sender still admits a whole datagram when empty.
        val target = (volume * 2_000 / maxOf(busyMs, 1L)).coerceIn(MIN.toLong(), MAX.toLong())
        var next = MIN
        while (next < target) next *= 2
        // Grow slowly: a brief flush into controller buffers is not recovery.
        fastWindows = if (next > limit) fastWindows + 1 else 0
        if (next < limit) limit = next
        else if (fastWindows >= 2) {
            limit *= 2
            fastWindows = 0
        }
        volume = 0
        busyMs = 0
        writes = 0
    }

    private fun clearSmall() {
        smallBytes = 0
        smallMs = 0
        smallWrites = 0
    }
}
