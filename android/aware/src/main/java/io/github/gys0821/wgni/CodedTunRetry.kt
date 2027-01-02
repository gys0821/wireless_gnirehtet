package io.github.gys0821.wgni

// One per LE Coded, Wi-Fi Aware or routed Classic receiver. The relay has already advanced its TCP sequence
// number, so discarding a packet here can leave a hole in B's receive window.
// A DNS response can also come from B's cache on the TUN reader. Each
// caller keeps its current packet in place and shares one wait budget.
internal class CodedTunRetry(
    private val ended: () -> Boolean,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: (Long) -> Unit = Thread::sleep
) {
    private companion object {
        val OFFSETS_MS = longArrayOf(1, 4, 12)
        const val BUDGET_MS = 24L
    }

    private var resetAt = Long.MIN_VALUE
    private var remaining = 0L
    @Volatile var recovered = 0L
        private set
    @Volatile var exhausted = 0L
        private set
    @Volatile var dnsRecovered = 0L
        private set

    // Reserve before sleeping so simultaneous readers cannot double-spend.
    // Charge oversleep only to the window that granted the wait.
    private fun pause(now: Long, wait: Long): Boolean {
        val window = synchronized(this) {
            if (now >= resetAt) {
                resetAt = now + 1_000
                remaining = BUDGET_MS
            }
            if (wait > remaining) return false
            remaining -= wait
            resetAt
        }
        sleep(wait)
        val extra = clock() - now - wait
        if (extra > 0) synchronized(this) {
            if (resetAt == window) remaining -= extra
        }
        return true
    }

    // A retired socket has no further data to retransmit its reset. Allow
    // one short EAGAIN retry from the classifier writer, sharing the budget.
    fun retryReset(write: () -> Boolean?): Boolean? {
        if (ended()) return null
        if (!pause(clock(), 1L)) return false
        return if (ended()) null else write()
    }

    // Routed DNS shares the existing wait budget. The reply worker must
    // re-check the current socket owner and perform the nonblocking write
    // inside its original policy / route / binding barrier after each wait.
    fun retryRoutedDns(write: () -> Boolean?): Boolean {
        val start = clock()
        for (offset in OFFSETS_MS) {
            val now = clock()
            val wait = start + offset - now
            if (wait <= 0) continue
            if (ended() || !pause(now, wait) || ended()) return false
            if (write() ?: return false) {
                synchronized(this) { dnsRecovered++ }
                return true
            }
        }
        return false
    }

    // Called only after EAGAIN. The caller opts in only for B's configured
    // resolvers. Reject ordinary UDP, fragments and unknown headers here too.
    fun retry(
        attempt: TunnelSession.Attempt, packet: ByteArray, size: Int,
        dns: Boolean = false, vpnTcp: Boolean = false, current: () -> Boolean = { true }
    ): Boolean {
        if (size !in 40..packet.size || packet[0].toInt() != 0x45 ||
            packet[6].toInt() and 0xbf != 0 || packet[7].toInt() != 0 ||
            Frames.completeSize(packet, 0, size) != size) return false
        if (dns) {
            if (vpnTcp) return false
            val udpLength = (packet[24].toInt() and 255) * 256 + (packet[25].toInt() and 255)
            if (packet[9].toInt() != 17 || packet[20].toInt() != 0 || packet[21].toInt() != 53 ||
                packet[30] >= 0 || udpLength != size - 20) return false
        } else {
            if (packet[9].toInt() != 6 || ((packet[32].toInt() and 0xf0) shr 2) !in 20..(size - 20)) return false
        }

        val start = clock()
        for (offset in OFFSETS_MS) {
            if (ended() || !current()) return false
            val now = clock()
            val wait = if (vpnTcp) 1L else start + offset - now
            if (wait <= 0) continue // Skip missed slots after a late wakeup.
            if (!pause(now, wait)) break
            if (ended() || !current()) return false
            // Attempt.write checks identity under the VPN lock on every try.
            // Never hold that lock while waiting or write into a new attempt.
            if (attempt.write(packet, size)) {
                if (dns) synchronized(this) { dnsRecovered++ } else recovered++
                return true
            }
            if (vpnTcp) break // Leave subsequent recovery to the VPN relay.
        }
        if (!dns) exhausted++
        return false
    }
}
