package io.github.gys0821.wgni

// The candidate has an independent eight-second watchdog. Leave at least
// one second of this drain interval for the final MOVE / ID / READY exchange.
internal class DrainBudget(private val start: Long) {
    private var lastProgress = start
    private var sent = -1L
    private var processed = -1L
    private var pending = 0

    fun canWait(now: Long, written: Long, delivered: Long, outstanding: Int): Boolean {
        if (now - start >= 7_000 || now - lastProgress >= 4_000) return false
        if (sent >= 0 && (written > sent || delivered > processed || outstanding < pending)) {
            lastProgress = now
        }
        sent = written
        processed = delivered
        pending = outstanding
        return true
    }

    // readLong() can block while only the remote sender is still draining.
    fun peerDrained(now: Long) { lastProgress = now }
}
