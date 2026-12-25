package io.github.gys0821.wgni

// B, per active Aware path. firstMs starts at activation. The remaining
// times start at the first TCP payload and count all streams, including
// retransmissions. They measure arrivals before the TUN, not file goodput.
internal data class AwareDownload(
    val firstMs: Long,
    val at16Ms: Long? = null,
    val at128Ms: Long? = null,
    val at256Ms: Long? = null
)

// Only the peer reader advances this tracker. Publish immutable snapshots
// at the milestones without retaining packets or taking locks on the UI.
internal class AwareDownloadTracker(private val activeAt: Long) {
    private var firstAt = 0L
    private var received = 0
    private var next = 1
    @Volatile var sample: AwareDownload? = null
        private set

    fun record(bytes: Int, now: Long) {
        if (bytes <= 0 || received >= 256 * 1024) return
        received += bytes
        if (received < next) return
        val previous = sample
        if (previous == null) firstAt = now
        val elapsed = (now - firstAt).coerceAtLeast(0)
        next = when {
            received < 16 * 1024 -> 16 * 1024
            received < 128 * 1024 -> 128 * 1024
            else -> 256 * 1024
        }
        sample = AwareDownload(
            firstMs = (firstAt - activeAt).coerceAtLeast(0),
            at16Ms = previous?.at16Ms ?: elapsed.takeIf { received >= 16 * 1024 },
            at128Ms = previous?.at128Ms ?: elapsed.takeIf { received >= 128 * 1024 },
            at256Ms = elapsed.takeIf { received >= 256 * 1024 }
        )
    }
}
