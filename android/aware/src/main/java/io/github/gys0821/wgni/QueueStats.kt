package io.github.gys0821.wgni

// Plaintext byte counts. The in-flight buffer is no longer part of the queue.
// Waits measure producer backpressure. Residence starts after admission and
// ends at the first local write. A split packet has one sample, a batch many.
internal data class QueueStats(
    val limit: Int = 0, val queuedBytes: Int = 0, val maxQueuedBytes: Int = 0, val inFlightBytes: Int = 0,
    val waits: Long = 0, val p95Ms: Long = 0, val p99Ms: Long = 0, val maxMs: Long = 0,
    val packets: Long = 0, val residenceP95Ms: Long = 0, val residenceP99Ms: Long = 0,
    val lastWriteBytes: Int = 0, val lastWriteMs: Long = 0,
    val bufferedAcks: Long = 0
) {
    companion object {
        const val WINDOW = 256
    }
}

// The owner serializes updates and sampling. Keep the count and maximum for
// the attempt, and only sort the most recent observations on request.
internal class QueueDelayWindow {
    private val recent = LongArray(QueueStats.WINDOW)
    var count = 0L
        private set
    var max = 0L
        private set

    fun record(elapsed: Long, copies: Int = 1) {
        val ms = elapsed.coerceAtLeast(0)
        repeat(copies) { recent[(count++ % recent.size).toInt()] = ms }
        max = maxOf(max, ms)
    }

    fun percentiles(): Pair<Long, Long> {
        if (count == 0L) return 0L to 0L
        val sorted = recent.copyOf(minOf(count, recent.size.toLong()).toInt())
        sorted.sort()
        fun nearestRank(p: Int) = sorted[(sorted.size * p - 1) / 100]
        return nearestRank(95) to nearestRank(99)
    }
}

// One producer per sender. All operations except queueWaitMs use its queue lock.
internal class QueueMetrics(private val clock: () -> Long) {
    @Volatile private var since = Long.MIN_VALUE
    val waiting get() = since != Long.MIN_VALUE
    var waitingBytes = 0
        private set
    private var peak = 0
    private val waits = QueueDelayWindow()
    private val residence = QueueDelayWindow()
    private var lastWriteBytes = 0
    private var lastWriteMs = 0L

    fun staged(queuedBytes: Int) {
        peak = maxOf(peak, queuedBytes)
    }

    fun queueWaitMs(): Long {
        val start = since
        return if (start == Long.MIN_VALUE) 0 else (clock() - start).coerceAtLeast(0)
    }

    fun beginWait(bytes: Int = 0) {
        // Spurious wakeups must not reset a continuous wait.
        if (!waiting) {
            waitingBytes = bytes
            since = clock()
        }
    }

    fun endWait() {
        if (!waiting) return
        val elapsed = queueWaitMs()
        cancelWait()
        waits.record(elapsed)
    }

    fun cancelWait() {
        since = Long.MIN_VALUE
        waitingBytes = 0
    }

    fun dispatch(admittedAt: Long, startedAt: Long, packets: Int = 1) {
        residence.record(startedAt - admittedAt, packets)
    }

    fun wrote(bytes: Int, elapsedMs: Long) {
        lastWriteBytes = bytes
        lastWriteMs = elapsedMs.coerceAtLeast(0)
    }

    fun sample(limit: Int, queuedBytes: Int, inFlightBytes: Int, bufferedAcks: Long = 0): QueueStats {
        val (wait95, wait99) = waits.percentiles()
        val (residence95, residence99) = residence.percentiles()
        return QueueStats(limit, queuedBytes, peak, inFlightBytes, waits.count, wait95, wait99, waits.max,
            residence.count, residence95, residence99, lastWriteBytes, lastWriteMs, bufferedAcks)
    }
}
