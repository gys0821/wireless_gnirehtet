package io.github.gys0821.wgni

// Keep roughly half a second of completed bulk writes in the staging buffer.
// Local socket backpressure includes time waiting for controls. Idle gaps
// between writes and tiny packets are poor indicators of sustained capacity.
internal class ClassicQueueBudget {
    companion object {
        const val MAX = 65_535
        private const val MIN = 8_192
        private const val TARGET_MS = 500
    }

    var limit = MAX
        private set
    private var bytes = 0L
    private var busyMs = 0L
    private var writes = 0
    private var previousGrowth = 0

    fun wrote(plainBytes: Int, elapsedMs: Long) {
        if (plainBytes < 768) return
        bytes += plainBytes
        busyMs += elapsedMs.coerceIn(0L, 60_000L)
        writes++
        // Require multiple writes to damp isolated scheduler delays. A byte
        // cap also bounds windows of sub-millisecond buffered writes.
        if (writes < 2 || (busyMs < 1_000 && bytes < MAX)) return
        val target = (bytes * TARGET_MS / maxOf(1L, busyMs)).toInt().coerceIn(MIN, MAX)
        if (target <= limit) {
            limit = target
            previousGrowth = 0
        } else if (previousGrowth > 0) {
            // Only reopen to a rate supported by both consecutive windows.
            limit = minOf(target, previousGrowth)
            previousGrowth = 0
        } else previousGrowth = target
        bytes = 0
        busyMs = 0
        writes = 0
    }
}
