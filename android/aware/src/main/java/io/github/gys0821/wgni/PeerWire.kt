package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// RFCOMM and LE CoC provide streams but no IP socket or Android Network.
// The service bounds Bluetooth setup by closing the socket on timeout.
internal class PeerStream(
    val socket: Closeable, input: InputStream, output: OutputStream, val codedHints: Boolean = false,
    val companionCode: String? = null, val buffered: Boolean = false, val classicRoutes: Boolean = false
) {
    constructor(socket: Socket) : this(socket, socket.getInputStream(), socket.getOutputStream())
    val input = DataInputStream(input)
    val output = DataOutputStream(output)

    fun readTimeout(ms: Int) {
        (socket as? Socket)?.soTimeout = ms
    }
}

// WG02 uses explicit bits, independent of enum order. AUTO is a local policy.
internal object WireMethods {
    private val bits = mapOf(Transport.AWARE to 1, Transport.CLASSIC to 2, Transport.CODED to 4)

    fun mask(methods: Set<Transport>) = methods.sumOf { bits.getValue(it) }

    fun decode(value: Int): Set<Transport> {
        val methods = bits.filterValues { it and value != 0 }.keys
        if (methods.isEmpty() || mask(methods) != value) throw IOException("Invalid transport mask")
        return methods
    }

    fun bit(target: Transport): Int? = bits[target]
    fun target(bit: Int) = bits.entries.singleOrNull { it.value == bit }?.key
        ?: throw IOException("Invalid transport target")
}

// Terminal read result distinct from STOP (-1) and from every packet length.
internal const val ROUTE_REFRESH_REQUESTED = -2

// Only used after both peers have negotiated controls on an encrypted link.
// At a frame boundary, a valid IPv4 header starts with 0x45..0x4f. Other byte
// values in a packet (including the controls below) are always opaque.
internal class PeerWire(
    private val peer: PeerStream,
    private val onTimeout: () -> Unit,
    private val onError: (Exception) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
    private val onLate: () -> Unit = {},
    private val host: Boolean = false,
    private val offers: Set<Transport> = emptySet(),
    private val onSwitch: (Transport) -> Unit = {},
    private val onRejected: (Transport) -> Unit = {},
    private val onBoost: (() -> Unit)? = null,
    private val onCoding: ((Int) -> Unit)? = null,
    private val onCompanion: (() -> Unit)? = null,
    private val coded: Boolean = false,
    routes: RouteTable? = null,
    fixedAware: Boolean = false,
    standbyRoutes: Boolean = false,
    private val onRouteState: (RouteRef, Boolean) -> Unit = { _, _ -> }
) : Closeable {
    private companion object {
        const val PING = 1
        const val PONG = 2
        const val STOP = 3
        const val SWITCH = 4
        const val SWITCH_ACK = 5
        const val SWITCH_REJECT = 6
        const val BOOST = 7
        const val CODING = 8
        const val COMPANION = 9
        const val ROUTE_REFRESH = 0x0d
        const val IDLE_MS = 20_000L
        const val RESPONSE_MS = 10_000L
        const val CODED_RESPONSE_MS = 15_000L
        const val MAX_MISSES = 3
        const val CODED_MAX_MISSES = 4
        const val CODED_PING_DELAY_MS = 1_000L
        const val CODED_LIMIT_MS = IDLE_MS + (CODED_MAX_MISSES + 1) * CODED_RESPONSE_MS
        const val STOP_MS = 300L
    }

    private val responseMs = if (coded) CODED_RESPONSE_MS else RESPONSE_MS
    private val maxMisses = if (coded) CODED_MAX_MISSES else MAX_MISSES

    private enum class State { OPEN, STOPPING, REMOTE_STOP, CLOSED }
    private enum class Phase { QUEUED, WRITING, SENT, REQUESTED, ACCEPTED }
    private class Switch(val target: Transport, var phase: Phase)
    // WGB2 already buffers and authenticates whole records. Continue from
    // that exact stream, including bytes read ahead during the handshake.
    private val input = if (peer.buffered) peer.input else DataInputStream(peer.input.buffered())
    private val output = peer.output
    private val codec = routes?.let(::RouteFrameCodec)
    private val refreshable = if (offers.isNotEmpty()) standbyRoutes
        else peer.classicRoutes || (!coded && !peer.codedHints && fixedAware && peer.companionCode == null)
    // Sole reader only. Copy this alongside the IP bytes before the next read.
    var readRoute: RouteRef? = null
        private set
    // Give queued controls a turn between bounded writes even when the relay
    // continually has data. The timer and socket close never need this lock.
    private val writeLock = ReentrantLock(true)
    private val switchWrite = Any()
    private val writer = Executors.newSingleThreadExecutor()
    private val pending = mutableSetOf<Int>()
    @Volatile private var state = State.OPEN
    private var started = false
    private var switching: Switch? = null
    private val expired = mutableSetOf<Transport>()
    private var lastReceived = clock()
    private var nextBoost = lastReceived
    private var nextCompanion = lastReceived
    private var lastCoding = 0
    private var nextCoding = lastReceived
    private var deadline = lastReceived + IDLE_MS
    @Volatile private var probes = 0
    private var unansweredPings = 0
    @Volatile var pings = 0
        private set
    @Volatile var pongs = 0
        private set

    @Synchronized fun start() {
        if (started || state != State.OPEN) return
        started = true
        scheduleCheck(IDLE_MS)
    }

    @Synchronized fun lastResponseMs(): Long = (clock() - lastReceived).coerceAtLeast(0)

    // Give a receiver that lost its CoC first a chance to find A before
    // its own WG03 recovery deadline. A blocked writer alone is insufficient.
    @Synchronized fun needsCodedStandby(): Boolean =
        coded && host && started && state == State.OPEN && unansweredPings >= 2 &&
            clock() - lastReceived >= IDLE_MS + 2 * CODED_RESPONSE_MS

    // Use the normal buffered reader, which may already have the next
    // control or packet buffered. STOP is still terminal during setup.
    fun readInitialDirect(): Boolean {
        check(!host && codec != null)
        return when (input.readUnsignedByte()) {
            STOP -> {
                synchronized(this) { if (state == State.OPEN) state = State.REMOTE_STOP }
                false
            }
            RouteFrameCodec.STATE -> {
                codec.readInitialDirect(input)
                received(RouteFrameCodec.STATE)
            }
            else -> throw IOException("Expected initial route state")
        }
    }

    // The sole reader consumes every control locally. Only an explicit STOP
    // returns -1. An EOF, including mid-frame, remains a transport failure.
    fun read(buf: ByteArray): Int {
        readRoute = null
        while (true) {
            when (val first = input.readUnsignedByte()) {
                PING, PONG -> received(first)
                SWITCH, SWITCH_ACK, SWITCH_REJECT -> readSwitch(first)
                BOOST -> {
                    if (!host || offers.isEmpty() || onBoost == null) throw IOException("Unexpected standby boost")
                    // One reader. Bound main-thread work even if a peer repeats a hint.
                    if (received(first) && clock() >= nextBoost) {
                        nextBoost = clock() + 1_000L
                        onBoost()
                    }
                }
                CODING -> {
                    if (!host || !peer.codedHints || onCoding == null) throw IOException("Unexpected coding hint")
                    val coding = input.readUnsignedByte()
                    if (coding != 2 && coding != 8) throw IOException("Invalid coding hint")
                    if (received(first) && noteCoding(coding)) onCoding(coding)
                }
                COMPANION -> {
                    if (!host || peer.companionCode == null || onCompanion == null) {
                        throw IOException("Unexpected companion request")
                    }
                    if (received(first) && clock() >= nextCompanion) {
                        nextCompanion = clock() + 1_000L
                        onCompanion()
                    }
                }
                ROUTE_REFRESH -> {
                    // B can retire this stream, never approve a new route. The
                    // next stream must run the complete window handshake.
                    synchronized(this) {
                        if (!started || !host || !refreshable || state != State.OPEN)
                            throw IOException("Unexpected route refresh")
                        state = State.REMOTE_STOP
                    }
                    return ROUTE_REFRESH_REQUESTED
                }
                STOP -> {
                    synchronized(this) { if (state == State.OPEN) state = State.REMOTE_STOP }
                    return -1
                }
                RouteFrameCodec.STATE -> {
                    if (codec == null || host) throw IOException("Unexpected route state")
                    codec.readState(input) { ref, ready ->
                        if (state == State.OPEN) onRouteState(ref, ready)
                    }
                    received(first)
                }
                RouteFrameCodec.DATA -> {
                    if (codec == null) throw IOException("Unexpected route data")
                    val ref = codec.readRef(input)
                    val n = Frames.read(input, buf)
                    validate(buf, n)
                    // Always consume a complete IP, even on a blocked or stale
                    // route. A DATA frame can never open or advance a route.
                    if (!received(first) || !codec.permits(ref, buf)) continue
                    readRoute = ref
                    return n
                }
                in 0x45..0x4f -> {
                    if (codec != null) throw IOException("Missing route header")
                    val n = Frames.read(input, buf, first)
                    validate(buf, n)
                    received(first)
                    return n
                }
                else -> throw IOException("Invalid peer frame")
            }
        }
    }

    // Only one outstanding request. The peer may reply before write() returns,
    // so serialize this read with switch writes, without blocking the service
    // thread, the watchdog or the reader during ordinary packet writes.
    private fun readSwitch(signal: Int) {
        if (offers.isEmpty() || host != (signal == SWITCH)) throw IOException("Unexpected switch")
        val target = WireMethods.target(input.readUnsignedByte())
        if (target !in offers) throw IOException("Transport not offered")
        synchronized(switchWrite) {
            synchronized(this) {
                if (state != State.OPEN) return
                val current = switching
                if (host) {
                    if (current != null) throw IOException("Duplicate switch")
                    switching = Switch(target, Phase.REQUESTED)
                } else {
                    // A late reply to a timed-out request cannot complete a newer one.
                    if (expired.remove(target)) {
                        received(signal)
                        return
                    }
                    if (current?.phase != Phase.SENT || current.target != target) throw IOException("Unexpected reply")
                    if (signal == SWITCH_ACK) current.phase = Phase.ACCEPTED else switching = null
                }
                received(signal)
            }
        }
        if (signal == SWITCH_REJECT) onRejected(target) else onSwitch(target)
    }

    // WG03 only. B can prompt A to resume faster discovery without a reply
    // or a change to any pending switch. Coalesce hints behind a busy writer.
    @Synchronized fun boost(): Boolean {
        if (!started || state != State.OPEN || host || offers.isEmpty() || onBoost == null) return false
        enqueue(BOOST)
        return true
    }

    // B can suggest S=2 or S=8 only on a mutually negotiated LE link. Limit
    // identical hints on each end, but always accept a change of preference.
    @Synchronized private fun noteCoding(coding: Int): Boolean {
        val now = clock()
        if (coding == lastCoding && now < nextCoding) return false
        lastCoding = coding
        nextCoding = now + 1_000L
        return true
    }

    @Synchronized fun requestCoding(coding: Int): Boolean {
        if (!started || state != State.OPEN || host || !peer.codedHints || (coding != 2 && coding != 8)) return false
        if (noteCoding(coding)) enqueue(CODING)
        return true
    }

    // The WGB2 exchange already derived the passphrase. B sends only a
    // one-byte request when it needs A to open the auxiliary Aware link.
    @Synchronized fun requestCompanion(): Boolean {
        if (!started || state != State.OPEN || host || peer.companionCode == null) return false
        enqueue(COMPANION)
        return true
    }

    @Synchronized fun requestSwitch(target: Transport): Boolean {
        if (!started || host || state != State.OPEN || switching != null || target !in offers || target in expired) {
            return false
        }
        val bit = WireMethods.bit(target) ?: return false
        val request = Switch(target, Phase.QUEUED)
        switching = request
        sendSwitch(request, SWITCH, bit)
        return true
    }

    @Synchronized fun withdrawQueued(target: Transport): Boolean {
        if (switching?.phase != Phase.QUEUED) return false
        return cancelSwitch(target)
    }

    @Synchronized fun cancelSwitch(target: Transport): Boolean {
        val request = switching ?: return false
        if (host || state != State.OPEN || request.target != target || request.phase == Phase.ACCEPTED) return false
        // Replies carry only a target, so keep it reserved until the late
        // reply arrives. A task still in the queue can simply be invalidated.
        if (request.phase != Phase.QUEUED) expired.add(target)
        switching = null
        return true
    }

    @Synchronized fun answerSwitch(target: Transport, done: (() -> Unit)?): Boolean {
        val request = switching ?: return false
        if (!host || state != State.OPEN || request.phase != Phase.REQUESTED || request.target != target) return false
        val bit = WireMethods.bit(target) ?: return false
        request.phase = Phase.QUEUED
        sendSwitch(request, if (done == null) SWITCH_REJECT else SWITCH_ACK, bit, done)
        return true
    }

    @Synchronized private fun advance(request: Switch, next: Phase?): Boolean {
        if (state != State.OPEN || switching !== request) return false
        if (next == null) switching = null else request.phase = next
        return true
    }

    private fun sendSwitch(request: Switch, signal: Int, bit: Int, done: (() -> Unit)? = null) {
        writer.execute {
            try {
                writeLock.withLock {
                    synchronized(switchWrite) {
                        if (!advance(request, Phase.WRITING)) return@execute
                        output.write(byteArrayOf(signal.toByte(), bit.toByte()))
                        val next = when (signal) {
                            SWITCH -> Phase.SENT
                            SWITCH_ACK -> Phase.ACCEPTED
                            else -> null
                        }
                        if (!advance(request, next)) return@execute
                    }
                }
            } catch (e: Exception) {
                if (state == State.OPEN) onError(e)
                return@execute
            }
            if (state == State.OPEN) done?.invoke()
        }
    }

    private fun validate(buf: ByteArray, n: Int) {
        if (n <= 0 || Frames.completeSize(buf, 0, n) != n) throw IOException("Invalid IPv4 frame")
    }

    // STATE cannot use enqueue(signal), which would merge distinct routes.
    // The provider calls this from its ordered state publisher, never a timer.
    fun writeRouteState(ref: RouteRef, ready: Boolean): Boolean {
        if (codec == null || !host) throw IOException("Unexpected route state")
        return writeLock.withLock {
            state == State.OPEN && codec.writeState(output, ref, ready)
        }
    }

    // A stale packet (-1) is distinct from a closed sender (0). Count only
    // IPv4 bytes on success, as in the original wire format.
    fun writeRouted(
        buf: ByteArray, n: Int, ref: RouteRef, dns: DnsMonitor? = null, stillCurrent: () -> Boolean = { true }
    ): Int {
        if (codec == null) throw IOException("Unexpected route data")
        validate(buf, n)
        writeLock.withLock {
            if (state != State.OPEN) return 0
            if (!codec.permits(ref, buf)) return -1
            val finish = dns?.stageRouted(buf, n, stillCurrent)
            var sent = false
            try {
                if (!stillCurrent()) return -1
                codec.writeData(output, buf, n, ref)
                sent = true
                return n
            } finally {
                finish?.invoke(sent)
            }
        }
    }

    // One fair-lock turn per bounded Bluetooth record. No untagged IP may be
    // injected here, even when every packet happens to use the same route.
    fun writeClassicBatch(
        batch: List<RoutedWrite>, dns: DnsMonitor? = null, active: () -> Boolean = { true }
    ) {
        if (!peer.classicRoutes || codec == null) throw IOException("Unexpected Bluetooth routes")
        var total = 0
        for (item in batch) {
            validate(item.bytes, item.bytes.size)
            total += RouteFrameCodec.HEADER + item.bytes.size
            if (batch.size > 1 && total > RoutedWrite.MAX_BYTES) throw IOException("Oversized route batch")
        }
        writeLock.withLock {
            if (state != State.OPEN || !active()) return
            codec.writeBatch(output, batch, dns) { state == State.OPEN && active() }
        }
    }

    // The caller always supplies one whole IP packet. Only the single-reader
    // relay cache can extend it with individually checked, complete ACKs.
    // Return the IP bytes sent, or zero if the connection is closing.
    fun write(buf: ByteArray, n: Int, relay: BluetoothRelay? = null): Int {
        if (codec != null) throw IOException("Missing route header")
        validate(buf, n)
        val total = if (host && relay != null) relay.appendAcks(buf, n) else n
        return writeFrames(buf, 0, total)
    }

    // Validate the entire Bluetooth group before exposing any of it to the
    // encrypted stream. A control byte can never be injected as a packet.
    fun writeBatch(buf: ByteArray, offset: Int, size: Int): Int {
        if (codec != null) throw IOException("Missing route header")
        if (offset < 0 || size < 20 || offset > buf.size - size) throw IOException("Invalid IPv4 batch")
        val end = offset + size
        var next = offset
        while (next < end) {
            val n = Frames.completeSize(buf, next, end)
            if (n == 0) throw IOException("Invalid IPv4 frame")
            next += n
        }
        return writeFrames(buf, offset, size)
    }

    private fun writeFrames(buf: ByteArray, offset: Int, size: Int): Int {
        writeLock.withLock {
            if (state != State.OPEN) return 0
            output.write(buf, offset, size)
            return size
        }
    }

    @Synchronized private fun received(first: Int): Boolean {
        if (state != State.OPEN) return false
        lastReceived = clock()
        deadline = lastReceived + IDLE_MS
        probes = 0
        unansweredPings = 0
        if (first == PING) enqueue(PONG)
        if (first == PONG) pongs++
        return true
    }

    // Keep just one timer, even under sustained traffic. Every probe gets a
    // fresh response interval if the scheduler ran late during device sleep.
    private fun scheduleCheck(delay: Long) {
        timer.schedule(Runnable(::checkPeer), delay, MILLISECONDS)
    }

    private fun checkPeer() {
        val expired: Boolean
        synchronized(this) {
            if (state != State.OPEN) return
            val now = clock()
            if (now < deadline) {
                scheduleCheck(deadline - now)
                return
            }
            expired = probes >= maxMisses
            if (expired) {
                state = State.CLOSED
            } else {
                probes++
                deadline = now + responseMs
                scheduleCheck(responseMs)
                enqueue(PING, now)
                // Signal the first missed response interval once per quiet spell.
                if (probes != 2) return
            }
        }
        if (!expired) return onLate()
        try { onTimeout() } finally { shutdown() }
    }

    // A slow CoC write can hold a PING behind a whole packet through several
    // checks. Allow a full response interval only after the PING actually left
    // the writer. The existing timer rechecks this deadline. A blocked writer
    // alone buys no time, and outgoing traffic never resets the peer's clock.
    @Synchronized private fun pingWritten(queuedAt: Long) {
        // Responses can race the socket write. Ignore completions from
        // a previous quiet period, even in the same clock tick.
        if (queuedAt > lastReceived) unansweredPings++
        if (coded && state == State.OPEN && probes == maxMisses && queuedAt >= lastReceived) {
            val sentAt = clock()
            if (sentAt - queuedAt >= CODED_PING_DELAY_MS) {
                val until = minOf(sentAt + responseMs, lastReceived + CODED_LIMIT_MS)
                deadline = maxOf(deadline, until)
            }
        }
        pings++
    }

    // Called with the state lock held. No socket write can hold that lock or
    // the timer thread. Coalesce controls if the socket is backpressured.
    private fun enqueue(signal: Int, queuedAt: Long = 0L) {
        if (!pending.add(signal)) return
        writer.execute {
            try {
                writeLock.withLock {
                    // Sample the latest hint only once we can write a complete
                    // frame. An update during the write queues a new task.
                    val coding = synchronized(this) {
                        pending.remove(signal)
                        lastCoding
                    }
                    if (state == State.OPEN && (signal != PING || probes != 0)) {
                        if (signal == CODING) output.write(byteArrayOf(CODING.toByte(), coding.toByte()))
                        else output.write(signal)
                        // A queued check may be coalesced or stuck behind a data write.
                        if (signal == PING) pingWritten(queuedAt)
                    }
                }
            } catch (e: Exception) {
                if (state == State.OPEN) onError(e)
            }
        }
    }

    @Synchronized fun canRefreshRoutes() = started && !host && refreshable && state == State.OPEN

    @Synchronized fun requestRouteRefresh(): Boolean {
        if (!canRefreshRoutes()) return false
        sendTerminal(ROUTE_REFRESH)
        return true
    }

    @Synchronized fun requestStop() {
        if (state == State.OPEN) sendTerminal(STOP)
    }

    // Called under the state lock. Closing immediately with uploads in flight
    // can reset TCP before the peer reads the final control. A stuck writer
    // cannot delay the timer and no queued packet can follow the control.
    private fun sendTerminal(signal: Int) {
        state = State.STOPPING
        timer.schedule(Runnable(::finishStop), STOP_MS, MILLISECONDS)
        writer.execute {
            try {
                writeLock.withLock { if (state == State.STOPPING) output.write(signal) }
            } catch (_: IOException) {
                // The peer may already have left.
                finishStop()
            }
        }
    }

    private fun finishStop() {
        synchronized(this) {
            if (state != State.STOPPING) return
            state = State.CLOSED
        }
        shutdown()
    }

    @Synchronized override fun close() {
        if (state == State.CLOSED || state == State.STOPPING) return
        state = State.CLOSED
        timer.execute { shutdown() }
    }

    private fun shutdown() {
        runCatching { peer.socket.close() }
        writer.shutdownNow()
        timer.shutdownNow()
    }
}
