package io.github.gys0821.wgni

// B, per successful direct Aware attempt. All five durations are adjacent
// intervals, including any path and TCP retries within this attempt.
internal data class AwareSetup(
    val discoveryMs: Long,
    val pathMs: Long,
    val connectMs: Long,
    val idMs: Long,
    val vpnMs: Long
)

// The service records the first three boundaries on the main thread, then
// hands this tracker to the connect worker. Only the final sample is shared.
internal class AwareSetupTracker(private val clock: () -> Long) {
    private var start = -1L
    private var request = -1L
    private var ready = -1L
    private var connected = -1L
    private var identified = -1L

    fun start() { start = clock() }
    fun requested() { if (request < 0) request = clock() }
    fun ready() { ready = clock() }
    fun connected() { connected = clock() }
    fun identified() { identified = clock() }

    fun activated(): AwareSetup? {
        val active = clock()
        if (start < 0 || request < start || ready < request || connected < ready ||
            identified < connected || active < identified) return null
        return AwareSetup(request - start, ready - request, connected - ready,
            identified - connected, active - identified)
    }
}
