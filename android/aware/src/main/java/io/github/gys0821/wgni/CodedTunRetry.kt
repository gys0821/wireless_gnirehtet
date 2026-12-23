package io.github.gys0821.wgni

// One per receiver attempt. The relay has already advanced its TCP sequence
// number, so discarding a packet here can leave a hole in B's receive window.
// On LE, a DNS response can also come from B's cache on the TUN reader. Each
// caller keeps its current packet in place and shares one wait budget.
internal class CodedTunRetry(
    private val ended: () -> Boolean,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: (Long) -> Unit = Thread::sleep
) {
    private companion object {
        val OFFSETS_MS = longArrayOf(1, 4, 12)
        const val BUDGET_MS = 24L
        const val DNS_BUDGET_MS = 12L
    }

    private var resetAt = Long.MIN_VALUE
    private var remaining = 0L
    private var dnsRemaining = 0L
    @Volatile var refused = 0L
        private set
    @Volatile var recovered = 0L
        private set
    @Volatile var exhausted = 0L
        private set
    @Volatile var dnsRecovered = 0L
        private set

    // Reserve before sleeping so simultaneous readers cannot double-spend.
    // Charge oversleep only to the window that granted the wait.
    private fun pause(now: Long, wait: Long, dns: Boolean): Boolean {
        val window = synchronized(this) {
            if (now >= resetAt) {
                resetAt = now + 1_000
                remaining = BUDGET_MS
                dnsRemaining = DNS_BUDGET_MS
            }
            // Cache and network replies together may consume at most half
            // the requested wait time. TCP can use the full shared budget.
            if (wait > remaining || (dns && wait > dnsRemaining)) return false
            remaining -= wait
            if (dns) dnsRemaining -= wait
            resetAt
        }
        sleep(wait)
        val extra = clock() - now - wait
        if (extra > 0) synchronized(this) {
            if (resetAt == window) {
                remaining -= extra
                if (dns) dnsRemaining -= extra
            }
        }
        return true
    }

    // Called only after EAGAIN. The caller opts in only for B's configured
    // resolvers. Reject ordinary UDP, fragments and unknown headers here too.
    fun retry(attempt: TunnelSession.Attempt, packet: ByteArray, size: Int, dns: Boolean = false): Boolean {
        if (size !in 40..packet.size || packet[0].toInt() != 0x45 ||
            packet[6].toInt() and 0xbf != 0 || packet[7].toInt() != 0 ||
            Frames.completeSize(packet, 0, size) != size) return false
        if (dns) {
            val udpLength = (packet[24].toInt() and 255) * 256 + (packet[25].toInt() and 255)
            if (packet[9].toInt() != 17 || packet[20].toInt() != 0 || packet[21].toInt() != 53 ||
                packet[30] >= 0 || udpLength != size - 20) return false
        } else {
            if (packet[9].toInt() != 6 || ((packet[32].toInt() and 0xf0) shr 2) !in 20..(size - 20)) return false
            refused++
        }

        val start = clock()
        for (offset in OFFSETS_MS) {
            if (ended()) return false
            val now = clock()
            val wait = start + offset - now
            if (wait <= 0) continue // Skip missed slots after a late wakeup.
            if (!pause(now, wait, dns)) break
            if (ended()) return false
            // Attempt.write checks identity under the VPN lock on every try.
            // Never hold that lock while waiting or write into a new attempt.
            if (attempt.write(packet, size)) {
                if (dns) synchronized(this) { dnsRecovered++ } else recovered++
                return true
            }
        }
        if (!dns) exhausted++
        return false
    }
}
