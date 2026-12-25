package io.github.gys0821.wgni

import android.net.Network
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// The upstream protocol starts with a 4-byte relay ID, then bare IPv4 packets.
// Validate lengths before forwarding a peer's stream to the local relay.
internal object Frames {
    private fun byte(b: Byte) = b.toInt() and 255
    private fun length(buf: ByteArray, offset: Int = 0) = byte(buf[offset + 2]) * 256 + byte(buf[offset + 3])

    // Return zero if the buffer does not contain a complete valid IPv4 frame
    // at this offset. The caller decides whether trailing frames are allowed.
    fun completeSize(buf: ByteArray, offset: Int, end: Int): Int {
        if (offset !in 0..end || end > buf.size || end - offset < 20) return 0
        val first = byte(buf[offset])
        val size = length(buf, offset)
        if (first !in 0x45..0x4f || (first and 15) * 4 > size || size > end - offset) return 0
        return size
    }

    fun read(input: DataInputStream, buf: ByteArray): Int {
        input.readFully(buf, 0, 20)
        return readPayload(input, buf)
    }

    fun read(input: DataInputStream, buf: ByteArray, first: Int): Int = read(input, buf, first, null)

    fun read(input: DataInputStream, buf: ByteArray, first: Int, onChunk: (() -> Unit)?): Int {
        buf[0] = first.toByte()
        input.readFully(buf, 1, 19)
        return readPayload(input, buf, onChunk)
    }

    private fun readPayload(input: DataInputStream, buf: ByteArray, onChunk: (() -> Unit)? = null): Int {
        val size = length(buf)
        if (byte(buf[0]) shr 4 != 4 || size !in 20..buf.size) throw IOException("IPv4 length")
        var offset = 20
        // Never expose partial datagrams or interpret controls inside them.
        if (onChunk != null && size > 16_384 && byte(buf[0]) == 0x45 && byte(buf[9]) == 17 &&
            byte(buf[6]) and 0xbf == 0 && byte(buf[7]) == 0) {
            for (end in 16_384 until size step 16_384) {
                input.readFully(buf, offset, end - offset)
                offset = end
                if (byte(buf[24]) * 256 + byte(buf[25]) != size - 20) break
                onChunk()
            }
        }
        input.readFully(buf, offset, size - offset)
        return size
    }

    // Private and CGNAT (Tailscale) destinations are forwarded on every port, so
    // the paired peer can reach whatever A's relay can reach, including A's VPN.
    fun allowed(buf: ByteArray, size: Int): Boolean {
        if (size !in 20..buf.size || size != length(buf) || byte(buf[0]) != 0x45) return false
        if (byte(buf[6]) and 0x3f != 0 || byte(buf[7]) != 0) return false
        when (byte(buf[9])) {
            6 -> if (size < 40 || (byte(buf[32]) shr 4) * 4 !in 20..(size - 20)) return false
            17 -> if (size < 28 || byte(buf[24]) * 256 + byte(buf[25]) != size - 20) return false
            else -> return false
        }
        return allowedDestination(byte(buf[16]), byte(buf[17]), byte(buf[18]), byte(buf[19]))
    }

    // 10.0.0.2 is B's TUN address. gnirehtet maps 10.0.2.2 to A's loopback.
    fun allowedDestination(a: Int, b: Int, c: Int, d: Int) =
        a in 1..223 && a != 127 && !(a == 169 && b == 254) &&
            !(a == 10 && b == 0 && (c == 0 || c == 2) && d == 2)
}

// WG01 offers a window, WG02 adds method selection, WG03 adds a standby token.
private const val WINDOW_HELLO = 0x57473031
private const val WINDOW_OFFERS = 0x57473032
private const val WINDOW_STANDBY = 0x57473033
private const val WINDOW_ACK = 1
private const val WINDOW_READY = 2
private const val PROBE = 8
private const val PROBE_OK = 9
private const val MOVE = 10
private const val MOVE_ACCEPTED = 11
private const val MOVE_FRESH = 12
private const val MOVE_DRAINED = 13
private const val MOVE_TIMEOUT_MS = 8_000L
private const val MOVE_READY_MARGIN_MS = 1_000L
private const val RELAY_PORT = 31416

// Local drain cost on a completed MOVE, with the old Bluetooth sender's
// outstanding plaintext bytes at the beginning of that drain if applicable.
internal data class RelayMove(val hop: Long, val drainMs: Long, val pendingBluetooth: Int?)

// One transfer attempt. Byte counts include only complete IPv4 frames on the
// peer stream, excluding handshakes, record overhead and control signals.
internal data class TrafficSample(
    val sent: Long = 0,
    val received: Long = 0,
    val filtered: Long = 0,
    val dropped: Long = 0,
    val peerAgeMs: Long? = null,
    val dataAgeMs: Long? = null,
    val pings: Int = 0,
    val pongs: Int = 0,
    val tcpAttempts: Int = 0,
    val writeMs: Long = 0,
    val ackSavedBytes: Long? = null,
    val ackDelay: AckDelay? = null,
    val queue: QueueStats? = null,
    val queueWaitMs: Long = 0,
    val relayWriteMs: Long = 0,
    val relayWritten: Long = 0,
    val tunAgeMs: Long? = null,
    val tunTcpRefused: Long = 0,
    val tunTcpRecovered: Long = 0,
    val tunTcpDropped: Long = 0,
    val relayReused: Boolean = false,
    val classicSplits: Long = 0,
    val tcpAckStalls: Long = 0,
    val tcpDrops: TcpDropStats? = null,
    val tunDelivered: Long? = null,
    val tunDrain: TunDrainStats? = null,
    val awareWrites: Long? = null,
    val awarePackets: Long? = null,
    val awareTunTcp: Long? = null,
    val awareHintSent: Boolean? = null,
    val awareDownload: AwareDownload? = null,
    val relayMove: RelayMove? = null,
    val awareSetup: AwareSetup? = null
)

internal class Transfer(
    private val protect: (Socket) -> Boolean,
    private val establish: () -> ParcelFileDescriptor?,
    private val active: () -> Unit,
    private val failure: (Fault, Exception?) -> Unit,
    private val dnsMonitor: DnsMonitor? = null,
    private val dnsCache: DnsCache? = null,
    private val enhanced: Boolean = false,
    private val window: Long? = null,
    private val accepted: (Long) -> Unit = {},
    private val tunnel: TunnelSession? = null,
    private val checkQuality: () -> Unit = {},
    private val admit: () -> Boolean = { true },
    offers: Set<Transport> = emptySet(),
    private val onOffers: (Set<Transport>) -> Unit = {},
    private val onSwitch: (Transport) -> Unit = {},
    private val onRejected: (Transport) -> Unit = {},
    private val standby: StandbySession? = null,
    private val onStandby: (StandbySession) -> Unit = {},
    private val beforeAttach: (() -> Boolean)? = null,
    private val postAttach: ((Runnable) -> Boolean)? = null,
    // Android MOVE endpoints include time asleep even if scheduled tasks
    // were suspended. Plain JVM harnesses use a local monotonic clock.
    private val moveClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onBoost: () -> Unit = {},
    private val allowCompanion: Boolean = false,
    private val onCompanion: () -> Unit = {},
    private val probeTarget: Transport? = null,
    private val onProbe: ((Transport) -> Unit)? = null,
    private val onProbeReady: (() -> Unit)? = null,
    previous: Transfer? = null,
    private val recoveryExpired: () -> Boolean = { false },
    private val fixedAware: Boolean = false,
    private val onMoveRequested: () -> Unit = {}
) : Closeable {
    // The service owns the old transfer until the route changes. Do not
    // retain its buffers for the lifetime of every later handover.
    private val previous = previous?.let(::WeakReference)
    private val offers = offers.toSet()
    @Volatile internal var awareHintSent = false
        private set
    private val workers = Executors.newSingleThreadExecutor()
    private val resources = mutableListOf<Closeable>()
    private val vpn = tunnel ?: TunnelSession(::fail)
    private var attempt = if (beforeAttach == null && probeTarget == null && onProbe == null) vpn.attempt() else null
    @Volatile private var ended = false
    @Volatile private var wire: PeerWire? = null
    private var bluetoothTransport: Transport? = null
    @Volatile private var batcher: ClassicBatcher? = null
    // The radio owner keeps lifetime control, including on a handover. A
    // short-lived helper never reaches activateCoded or sends a coding hint.
    private var coded: CodedLink? = null
    @Volatile private var codingHints = false
    @Volatile var companionCode: String? = null
        private set
    @Volatile private var codedSender: CodedSender? = null
    private var codedTx: Int? = null
    @Volatile private var tunRetry: CodedTunRetry? = null
    @Volatile private var pendingDns: DnsCache.PendingReplies? = null
    @Volatile private var tunDelivered = 0L
    @Volatile private var dropTracker: TcpDropTracker? = null
    @Volatile private var dropWatch: TcpDropWatch? = null
    @Volatile private var udpDropped = 0L
    val codedStats get() = coded?.stats?.copy(
        split = codedSender?.splitPackets ?: 0L, tcpLimit = codedSender?.tcpLimit,
        tcpRecovered = tunRetry?.recovered ?: 0L, tcpDropped = dropTracker?.sample()?.total ?: 0L, udpDropped = udpDropped,
        dnsRecovered = tunRetry?.dnsRecovered ?: 0L,
        dnsCoalesced = dnsCache?.coalesced ?: 0L, dnsRetried = dnsCache?.reforwarded ?: 0L,
        dnsHits = dnsCache?.hits ?: 0L, negativeHits = dnsCache?.negativeHits ?: 0L,
        bufferedDns = codedSender?.bufferedDns ?: 0L, largeDns = codedSender?.largeDns ?: 0L,
        bonusDns = codedSender?.bonusDns ?: 0L, handshakeDelay = codedSender?.handshakeDelay())
    internal fun pendingCodedPackets() = codedSender?.pending() ?: 0

    fun activateCoded(event: (LogEvent) -> Unit) {
        if (!ended) coded?.activate(codingHints, { wire?.requestCoding(it) == true }, event)
    }

    fun tuneCoded(now: Long, sample: TrafficSample) {
        if (!ended) coded?.tune(now, sample)
    }

    // The UI can sample without acquiring any socket or TUN locks, even if a
    // packet has been blocked for several seconds.
    @Volatile private var sent = 0L
    @Volatile private var awareWrites = 0L
    @Volatile private var awarePackets = 0L
    @Volatile private var awareTunTcp = 0L
    private var setupTracker: AwareSetupTracker? = null
    @Volatile private var awareSetup: AwareSetup? = null
    @Volatile private var awareDownload: AwareDownloadTracker? = null
    private var drained: RelayMove? = null
    @Volatile private var activeMove: RelayMove? = null
    @Volatile private var received = 0L
    @Volatile private var filtered = 0L
    @Volatile private var dropped = 0L
    @Volatile private var tcpAttempts = 0
    @Volatile private var lastData = Long.MIN_VALUE
    @Volatile private var writingSince = Long.MIN_VALUE
    @Volatile private var relayWritingSince = Long.MIN_VALUE
    @Volatile private var relayWritten = 0L
    @Volatile private var lastTunWrite = Long.MIN_VALUE
    @Volatile private var relayReused = false
    @Volatile private var path: RelaySession.Path? = null
    @Volatile private var clientId: Int? = null
    @Volatile private var hop = 0L
    @Volatile private var processed = 0L
    private var moveTimeout: java.util.concurrent.ScheduledExecutorService? = null
    private class Move(val socket: Closeable, val deadlineMs: Long)
    @Volatile private var move: Move? = null
    @Volatile private var ackSavedBytes = -1L
    private var nextDropNotice = Long.MIN_VALUE
    private fun nowMs() = System.nanoTime() / 1_000_000L

    // Both the peer reader and the local DNS cache can fill the TUN queue.
    @Synchronized private fun recordDrop(packet: ByteArray, size: Int) {
        dropTracker?.record(packet, size)
        if (bluetoothTransport == Transport.CODED && packet[9].toInt() == 17) udpDropped++
        dropped++
        val now = nowMs()
        if (now >= nextDropNotice) {
            nextDropNotice = now + 5_000
            checkQuality()
        }
    }

    fun sample(): TrafficSample {
        val peer = wire
        pendingDns?.prune()
        val tcpDrops = dropTracker?.sample()
        val now = nowMs()
        fun age(start: Long) = if (start == Long.MIN_VALUE) null else (now - start).coerceAtLeast(0)
        return TrafficSample(
            sent, received, filtered, dropped, peer?.lastResponseMs(), age(lastData),
            peer?.pings ?: 0, peer?.pongs ?: 0, tcpAttempts, age(writingSince) ?: 0L,
            ackSavedBytes.takeIf { it >= 0 }, codedSender?.ackDelay() ?: batcher?.ackDelay(),
            queue = codedSender?.queueStats() ?: batcher?.queueStats(),
            queueWaitMs = codedSender?.queueWaitMs() ?: batcher?.queueWaitMs() ?: 0L,
            relayWriteMs = age(relayWritingSince) ?: 0L, relayWritten = relayWritten,
            tunAgeMs = age(lastTunWrite), tunTcpRefused = tunRetry?.refused ?: 0L,
            tunTcpRecovered = tunRetry?.recovered ?: 0L, tunTcpDropped = tcpDrops?.total ?: 0L,
            tcpDrops = tcpDrops,
            tunDrain = tunnel?.drainStats()?.takeIf { it.discarded > 0 || it.emptied > 0 },
            tunDelivered = if (tunRetry != null) tunDelivered else null,
            awareWrites = if (bluetoothTransport == null) awareWrites else null,
            awarePackets = if (bluetoothTransport == null) awarePackets else null,
            awareTunTcp = if (bluetoothTransport == null && tunRetry != null) awareTunTcp else null,
            awareHintSent = if (fixedAware && bluetoothTransport == null && !relayReused && path != null) awareHintSent else null,
            awareSetup = awareSetup,
            awareDownload = awareDownload?.sample,
            relayMove = activeMove,
            relayReused = relayReused,
            classicSplits = batcher?.splitPackets ?: 0L,
            tcpAckStalls = dropWatch?.stalled()?.toLong() ?: 0L
        )
    }

    fun lastResponseMs(): Long? = wire?.lastResponseMs()

    fun needsCodedStandby() = !ended && wire?.needsCodedStandby() == true

    fun boost(): Boolean = !ended && wire?.boost() == true

    fun requestCompanion(): Boolean = !ended && wire?.requestCompanion() == true

    fun requestSwitch(target: Transport) = !ended && wire?.requestSwitch(target) == true

    fun withdrawQueued(target: Transport) = !ended && wire?.withdrawQueued(target) == true

    fun cancelSwitch(target: Transport) = !ended && wire?.cancelSwitch(target) == true

    fun confirmSwitch(target: Transport, done: () -> Unit) =
        !ended && wire?.answerSwitch(target) { if (!ended) done() } == true

    fun rejectSwitch(target: Transport) = !ended && wire?.answerSwitch(target, null) == true

    @Synchronized fun requestStop() {
        if (ended) return
        ended = true
        batcher?.close()
        codedSender?.close()
        wire?.requestStop()
    }

    // Socket closure, heartbeat expiry and a blocked writer can race. Report
    // just the first cause and suppress errors after a deliberate stop.
    @Synchronized private fun fail(fault: Fault, error: Exception? = null) {
        if (ended) return
        ended = true
        cancelMoveTimeout()
        vpn.resume(this)
        if (relayReused) runCatching { path?.close() }
        batcher?.close()
        codedSender?.close()
        failure(fault, error)
    }

    @Synchronized private fun activate(id: Long? = null, session: StandbySession? = null) {
        if (ended) return
        session?.let(onStandby)
        id?.let(accepted)
        activeMove = drained
        awareSetup = setupTracker?.activated()
        if (bluetoothTransport == null && tunRetry != null) awareDownload = AwareDownloadTracker(nowMs())
        active()
    }

    // No PeerWire or STOP on an auxiliary connection. Only this short-lived
    // socket is released, leaving the current transfer and its TUN untouched.
    @Synchronized private fun finishProbe(ready: () -> Unit) {
        try {
            if (!ended) ready()
        } finally {
            close()
        }
    }

    @Synchronized private fun <T : Closeable> track(value: T): T {
        if (ended) {
            value.close()
            throw IOException("Closed")
        }
        resources.add(value)
        return value
    }

    @Synchronized override fun close() {
        if (workers.isShutdown) return
        ended = true
        cancelMoveTimeout()
        vpn.resume(this)
        batcher?.close()
        codedSender?.close()
        dnsMonitor?.close()
        dnsCache?.close()
        attempt?.close()
        wire?.close()
        resources.forEach { runCatching { it.close() } }
        workers.shutdownNow()
        if (tunnel == null) vpn.close()
    }

    // The relay ID and window handshake are unbuffered. Only after both are
    // complete may heartbeat/control bytes appear between whole IPv4 packets.
    @Synchronized private fun startWire(stream: PeerStream, host: Boolean, methods: Set<Transport>, wg03: Boolean) {
        if (ended) throw IOException("Closed")
        if (!enhanced) return
        val peer = PeerWire(stream, { fail(Fault.HEARTBEAT) }, { fail(Fault.PEER_WRITE, it) },
            onLate = checkQuality, host = host, offers = methods,
            onSwitch = { if (!ended) onSwitch(it) }, onRejected = { if (!ended) onRejected(it) },
            onBoost = if (wg03) onBoost else null,
            onCompanion = if (host && stream.companionCode != null) onCompanion else null,
            onCoding = if (host && stream.codedHints) { value -> coded?.peerCoding(value) } else null,
            coded = bluetoothTransport == Transport.CODED)
        codingHints = stream.codedHints
        // Publish the queue before the wire. A WG03 TUN reader can begin
        // producing as soon as it sees a non-null wire after READY.
        fun sendBatch(buf: ByteArray, offset: Int, size: Int, saved: Int): Int {
            if (ended) return 0
            writingSince = nowMs()
            try {
                val bytes = peer.writeBatch(buf, offset, size)
                if (bytes > 0) {
                    sent += bytes
                    if (saved > 0) ackSavedBytes += saved
                }
                return bytes
            } finally {
                writingSince = Long.MIN_VALUE
            }
        }
        when (bluetoothTransport) {
            Transport.CLASSIC -> batcher = ClassicBatcher(host, { buf, offset, size, saved ->
                if (sendBatch(buf, offset, size, saved) == 0) throw IOException("Closed")
            }, { fail(Fault.PEER_WRITE, it) })
            Transport.CODED -> codedSender = CodedSender(host, { buf, size, saved ->
                val written = sendBatch(buf, 0, size, saved)
                // B writes one packet per record. Allow duplicate forwarding
                // only after a completed write, even for a non-priority query.
                if (!host && written > 0 && buf[9].toInt() == 17) {
                    dnsMonitor?.sent(buf, size)
                    dnsCache?.sent(buf, size)
                }
                written
            }, { fail(Fault.PEER_WRITE, it) }, maxTx = codedTx)
            else -> Unit
        }
        wire = peer
        // PeerWire owns closure, including a pending STOP.
        resources.remove(stream.socket)
        peer.start()
    }

    private fun tcp(socket: Socket): PeerStream {
        socket.keepAlive = true
        socket.tcpNoDelay = true
        return PeerStream(socket)
    }

    private fun PeerStream.write(
        packet: ByteArray, size: Int, relay: BluetoothRelay? = null, onAdmitted: ((ByteArray) -> Unit)? = null
    ) {
        batcher?.let { return it.enqueue(packet, size, relay) }
        codedSender?.let {
            return it.enqueue(packet, size, relay, dnsQuery = dnsCache?.isQuery(packet, size) == true,
                onAdmitted = onAdmitted)
        }
        writingSince = nowMs()
        try {
            val peer = wire
            val bytes = if (peer == null) {
                output.write(packet, 0, size)
                size
            } else {
                peer.write(packet, size, relay)
            }
            if (bytes > 0) {
                sent += bytes
                if (bluetoothTransport == null) {
                    awarePackets += if (peer != null && relay != null) relay.awarePackets else 1
                    awareWrites++
                }
            }
        } finally {
            writingSince = Long.MIN_VALUE
        }
    }

    private fun PeerStream.read(packet: ByteArray): Int {
        val size = wire?.read(packet) ?: Frames.read(input, packet)
        if (size < 0) fail(Fault.REMOTE_STOP)
        else {
            lastData = nowMs()
            received += size
        }
        return size
    }

    // Each direction has its own state so failures on simultaneous reads and
    // writes are attributed to the operation that actually failed.
    private class Io(var step: Fault)

    @Synchronized private fun runIo(initial: Fault, block: Io.() -> Unit) {
        if (ended) return
        workers.execute {
            val io = Io(initial)
            try {
                io.block()
            } catch (e: Exception) {
                // A late route callback can fail before the timer fires.
                // Release the remote reservation now, even if the service
                // handler is asleep or busy. Close outside the transfer lock.
                val candidate = move
                fail(io.step, e)
                if (candidate != null) runCatching { candidate.socket.close() }
            }
        }
    }

    fun start(
        host: Boolean, network: Network, local: Inet6Address, peer: Inet6Address,
        setup: AwareSetupTracker? = null
    ) {
        if (!host) {
            setupTracker = setup
            connect(InetSocketAddress(peer, DATA_PORT), network::bindSocket)
            return
        }
        runIo(Fault.LISTEN) {
            // Listen only on this Aware link's scoped address. Never open a LAN listener.
            val server = track(ServerSocket())
            server.reuseAddress = true
            server.bind(InetSocketAddress(local, DATA_PORT), 1)
            server.soTimeout = 15000
            step = Fault.ACCEPT
            val client = track(server.accept())
            server.close()
            step = Fault.PEER_CHECK
            if (client.inetAddress != peer) throw IOException("Wrong peer")
            serve(tcp(client), RELAY_PORT)
        }
    }

    internal fun connect(endpoint: InetSocketAddress, bind: (Socket) -> Unit) = runIo(Fault.NETWORK_BIND) {
        // Both network callbacks can arrive before A has opened its socket.
        for (retry in 1..15) {
            step = Fault.NETWORK_BIND
            val socket = track(Socket())
            // Android creates a Socket's native descriptor lazily. Network.bindSocket
            // initializes it; VpnService.protect(Socket) only reads the existing fd.
            bind(socket)
            step = Fault.VPN_PROTECT
            if (!protect(socket)) {
                socket.close()
                fail(step)
                return@runIo
            }
            step = Fault.TCP_CONNECT
            tcpAttempts = retry
            try {
                socket.connect(endpoint, 1500)
            } catch (e: IOException) {
                socket.close()
                if (ended || retry == 15) throw e
                Thread.sleep(300)
                continue
            }
            setupTracker?.connected()
            receive(tcp(socket))
            return@runIo
        }
    }

    internal fun bridge(client: Socket, relayPort: Int = RELAY_PORT) = runIo(Fault.PEER_CHECK) {
        serve(tcp(track(client)), relayPort)
    }

    // Own the socket before scheduling work so even an immediate stop closes it.
    @Synchronized fun bluetooth(
        peer: PeerStream, host: Boolean, transport: Transport, code: String,
        relayPort: Int = RELAY_PORT, radio: CodedLink? = null
    ) {
        check(enhanced && transport.isBluetooth)
        check(radio == null || transport == Transport.CODED)
        bluetoothTransport = transport
        coded = radio
        // Snapshot the socket size on the radio owner's thread.
        if (host) codedTx = radio?.stats?.tx
        track(peer.socket)
        runIo(Fault.BT_AUTH) {
            val encrypted = BluetoothProtocol.authenticate(peer, host, transport, code,
                companion = allowCompanion && probeTarget == null)
            companionCode = encrypted.companionCode
            if (host) serve(encrypted, relayPort) else receive(encrypted)
        }
    }

    // Both sides exchange totals over the newly authenticated candidate. The
    // existing stream is unchanged, including its control bytes and WGB2 state.
    // A blocked Bluetooth read has no SO_TIMEOUT, so close just the candidate.
    @Synchronized private fun armMoveTimeout(peer: PeerStream) {
        if (ended) throw IOException("Closed")
        val deadline = moveClock() + MOVE_TIMEOUT_MS
        move = Move(peer.socket, deadline)
        val timer = Executors.newSingleThreadScheduledExecutor()
        moveTimeout = timer
        timer.schedule({
            synchronized(this) {
                if (moveTimeout !== timer) return@schedule
                // Expiry and disarm are mutually exclusive. A late timer
                // must never close the newly promoted path.
                fail(Fault.PEER_READ, SocketTimeoutException("Handover"))
            }
            runCatching { peer.socket.close() }
        }, deadline - moveClock(), TimeUnit.MILLISECONDS)
    }

    @Synchronized private fun cancelMoveTimeout() {
        moveTimeout?.shutdownNow()
        moveTimeout = null
        move = null
    }

    // The timer may be late under load. Check the same monotonic deadline on
    // the worker and the route handler, including when a blocked call returns.
    private fun moveTimeLeft(reserve: Long = 0L): Long {
        val deadline = move?.deadlineMs
        if (ended) throw IOException("Closed")
        // This also runs after READY on both peers. The recovery window
        // includes deep sleep even when the worker or main queue was blocked.
        checkRecovery()
        if (deadline == null) return MOVE_TIMEOUT_MS
        val left = deadline - moveClock()
        if (left <= reserve) throw SocketTimeoutException("Handover")
        return left
    }

    private fun checkRecovery() {
        if (recoveryExpired()) throw SocketTimeoutException("Recovery expired")
    }

    @Synchronized private fun finishMove() {
        moveTimeLeft()
        cancelMoveTimeout()
    }

    // Main handler only. Never hold the transfer lock across Android's
    // setUnderlyingNetworks call or the teardown of another transfer.
    fun checkRouteOwner(original: Transfer?) {
        if (relayReused && (original == null || original !== previous?.get() ||
                original.ended || !vpn.paused(this))) throw IOException("VPN changed")
        moveTimeLeft(MOVE_READY_MARGIN_MS)
    }

    private fun drain(old: Transfer, peer: PeerStream, paused: () -> Boolean) {
        val start = nowMs()
        val budget = DrainBudget(start)
        var pendingBluetooth: Int? = null
        val drops = old.dropped
        fun await(condition: () -> Boolean) {
            while (true) {
                moveTimeLeft(MOVE_READY_MARGIN_MS)
                if (ended || old.ended || old.dropped != drops) throw IOException("Cannot drain active transfer")
                val pending = old.outstandingBytes()
                if (pendingBluetooth == null && old.bluetoothTransport != null) pendingBluetooth = pending
                if (!budget.canWait(nowMs(), old.sent, old.processed, pending)) {
                    throw IOException("Cannot drain active transfer")
                }
                if (condition()) return
                Thread.sleep(10)
            }
        }
        await {
            paused() && old.batcher?.isDrained() != false && old.codedSender?.isDrained() != false
        }
        // Count exactly the IPv4 bytes on the wire, including grouped ACKs
        // and any repeated headers from LE segmentation. Both writers go first.
        peer.output.writeLong(old.sent)
        val target = peer.input.readLong()
        // The peer may have spent the first four seconds emptying its queue.
        budget.peerDrained(nowMs())
        await {
            if (target < old.received) throw IOException("Stale handover")
            old.processed == target && old.dropped == drops && !old.ended
        }
        hop = old.hop + 1
        drained = RelayMove(hop, (nowMs() - start).coerceAtLeast(0), pendingBluetooth)
    }

    private fun outstandingBytes() = batcher?.outstandingBytes() ?: codedSender?.outstandingBytes() ?: 0

    private fun relayPath(relay: RelaySession, peer: PeerStream) =
        relay.Path(bluetoothTransport ?: Transport.AWARE,
            { packet, size, cache -> peer.write(packet, size, cache) }, ::fail)

    private fun Io.serve(peer: PeerStream, relayPort: Int) {
        var requestedId: Int? = null
        var requestedHop = 0L
        if (probeTarget != null) throw IOException("Receiver probe on provider")
        if (!enhanced && standby != null) throw IOException("Standby requires an enhanced link")
        if (enhanced) {
            step = Fault.SEND_ID
            val mask = WireMethods.mask(offers)
            if (standby != null && mask == 0) throw IOException("Missing standby methods")
            // One flight, one authenticated record. The peer still consumes
            // identical WG01/02/03 fields before sending its ACK or probe.
            val hello = ByteBuffer.allocate(13 + StandbySession.SIZE)
            hello.putInt(when {
                standby != null -> WINDOW_STANDBY
                mask != 0 -> WINDOW_OFFERS
                else -> WINDOW_HELLO
            })
            hello.putLong(requireNotNull(window))
            if (mask != 0) hello.put(mask.toByte())
            standby?.let { hello.put(it.bytes()) }
            peer.output.write(hello.array(), 0, hello.position())
            step = Fault.PEER_READ
            peer.readTimeout(8000)
            when (peer.input.readUnsignedByte()) {
                WINDOW_ACK -> Unit
                MOVE -> {
                    if (onProbe == null || standby?.supportsMove != true) throw IOException("Unexpected move")
                    armMoveTimeout(peer)
                    requestedId = peer.input.readInt()
                    requestedHop = peer.input.readLong()
                }
                PROBE -> {
                    // Only a direct listener authenticated with a per-session
                    // credential may accept probes. The requested radio can be
                    // temporarily absent from the provider's current offers.
                    if (onProbe == null || standby?.supportsProbe != true) throw IOException("Unexpected probe")
                    val target = WireMethods.target(peer.input.readUnsignedByte())
                    step = Fault.PEER_WRITE
                    peer.output.writeByte(PROBE_OK)
                    peer.output.flush()
                    return finishProbe { onProbe(target) }
                }
                else -> throw IOException("Window not accepted")
            }
            peer.readTimeout(0)
        }
        // Competing transports must authenticate and finish the window handshake
        // before claiming the sole relay connection. A losing candidate exits quietly.
        if (ended) return
        step = Fault.PEER_CHECK
        checkRecovery()
        if (!admit()) {
            close()
            return
        }
        val bluetooth = bluetoothTransport
        if (bluetooth == Transport.CODED) coded?.admitted()
        val old = previous?.get()?.takeIf { requestedId != null && !it.ended }
        if (old != null && (old.clientId != requestedId || old.hop != requestedHop ||
                old.window != window || old.standby?.matches(requireNotNull(standby)) != true)) {
            throw IOException("Stale relay generation")
        }
        val current = old?.path
        val route: RelaySession.Path
        if (old != null && current != null) {
            route = relayPath(current.session, peer)
            if (!route.reserve(current)) throw IOException("Relay unavailable")
            track(route)
            path = route
            relayReused = true
            peer.readTimeout(moveTimeLeft().toInt())
            peer.output.writeByte(MOVE_ACCEPTED)
            drain(old, peer, route::paused)
            if (peer.input.readUnsignedByte() != MOVE_DRAINED) throw IOException("Unconfirmed handover")
            moveTimeLeft()
            route.seal()
        } else {
            if (requestedId != null) peer.output.writeByte(MOVE_FRESH)
            step = Fault.RELAY_CONNECT
            val hint = fixedAware && bluetooth == null && requestedId == null && previous == null &&
                standby == null && onProbe == null && offers.isEmpty()
            val relay = LocalRelay.connect(relayPort, hint) { track(Socket()) }
            awareHintSent = hint && relay.localAddress.hostAddress == LocalRelay.AWARE_SOURCE
            relay.tcpNoDelay = true
            step = Fault.RELAY_ID
            relay.soTimeout = 5000
            val id = DataInputStream(relay.getInputStream()).readInt()
            relay.soTimeout = 0
            route = track(relayPath(RelaySession(relay, id), peer))
            // From here only the last attached path closes the relay.
            synchronized(this@Transfer) { resources.remove(relay) }
            path = route
        }
        val id = route.session.id
        clientId = id
        step = Fault.SEND_ID
        peer.output.write(byteArrayOf(
            (id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte()
        ))
        if (standby != null) {
            // Keep the old transfer alive until B has actually attached its VPN.
            step = Fault.PEER_READ
            peer.readTimeout(moveTimeLeft().toInt())
            if (peer.input.readUnsignedByte() != WINDOW_READY) throw IOException("Receiver not ready")
            finishMove()
            peer.readTimeout(0)
        }
        startWire(peer, true, offers, standby != null)
        if (bluetooth != null) ackSavedBytes = 0L
        route.start(relayReused)
        activate()
        step = Fault.PEER_READ
        val buf = ByteArray(65535)
        while (!ended) {
            step = Fault.PEER_READ
            val n = peer.read(buf)
            if (ended) return
            if (Frames.allowed(buf, n)) {
                step = Fault.RELAY_WRITE
                // A fast loopback reply can arrive before write() returns.
                codedSender?.observeQuery(buf, n)
                relayWritingSince = nowMs()
                try {
                    route.write(buf, n)
                    relayWritten += n
                } finally {
                    relayWritingSince = Long.MIN_VALUE
                }
            } else filtered++
            processed += n
        }
    }

    // A delayed handler must not gain a fresh eight seconds after reading the
    // relay ID. Keep the absolute watchdog armed through the READY write.
    private fun applyRoute(change: () -> Boolean): Boolean {
        moveTimeLeft(MOVE_READY_MARGIN_MS)
        val post = postAttach ?: return change()
        val claim = FutureTask<Boolean> {
            moveTimeLeft(MOVE_READY_MARGIN_MS)
            change()
        }
        if (!post(claim)) return false
        return try {
            claim.get(moveTimeLeft(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw SocketTimeoutException("VPN route")
        } catch (e: ExecutionException) {
            throw (e.cause as? Exception ?: e)
        } finally {
            claim.cancel(false)
        }
    }

    // Do not wait for the service under a lock. Publish the new handle
    // atomically with respect to close().
    private fun claimTunnel(): TunnelSession.Attempt? {
        if (ended) return null
        if (beforeAttach != null && !applyRoute(beforeAttach)) {
            close()
            return null
        }
        return synchronized(this) {
            if (ended) return null
            moveTimeLeft()
            attempt ?: vpn.attempt(if (relayReused) this else null).also { attempt = it }
        }
    }

    private fun rejectWindow(peer: PeerStream) {
        // Withhold ACK so the provider cannot open its relay for this attempt.
        runCatching { peer.socket.close() }
        fail(Fault.WINDOW_CHANGED)
    }

    private fun Io.receive(peer: PeerStream) {
        step = Fault.RECEIVE_ID
        if (probeTarget != null && (window == null || standby?.supportsProbe != true)) return rejectWindow(peer)
        if (!enhanced && standby != null) return rejectWindow(peer)
        peer.readTimeout(8000)
        var methods = emptySet<Transport>()
        var session: StandbySession? = null
        val id = if (enhanced) {
            val header = peer.input.readInt()
            if (header !in WINDOW_HELLO..WINDOW_STANDBY) throw IOException("Invalid window header")
            val offered = peer.input.readLong()
            if (header != WINDOW_HELLO) methods = WireMethods.decode(peer.input.readUnsignedByte())
            if (header == WINDOW_STANDBY) {
                session = StandbySession(ByteArray(StandbySession.SIZE).also(peer.input::readFully))
            }
            if (window != null && window != offered) return rejectWindow(peer)
            if (standby != null && (session == null || !standby.matches(session))) return rejectWindow(peer)
            if (probeTarget != null) {
                val bit = WireMethods.bit(probeTarget) ?: throw IOException("Invalid probe target")
                step = Fault.PEER_WRITE
                peer.output.write(byteArrayOf(PROBE.toByte(), bit.toByte()))
                peer.output.flush()
                step = Fault.PEER_READ
                if (peer.input.readUnsignedByte() != PROBE_OK) throw IOException("Invalid probe reply")
                return finishProbe { onProbeReady?.invoke() }
            }
            val old = previous?.get()?.takeIf { !it.ended && beforeAttach != null &&
                standby?.supportsMove == true && it.vpn === vpn && it.clientId != null }
            if (old == null) peer.output.writeByte(WINDOW_ACK)
            else {
                armMoveTimeout(peer)
                onMoveRequested()
                peer.output.write(ByteBuffer.allocate(13).put(MOVE.toByte())
                    .putInt(requireNotNull(old.clientId)).putLong(old.hop).array())
                when (peer.input.readUnsignedByte()) {
                    MOVE_ACCEPTED -> {
                        val original = old.attempt ?: throw IOException("Missing original VPN")
                        synchronized(this@Transfer) {
                            if (ended || !vpn.pause(original, this@Transfer)) throw IOException("VPN changed")
                        }
                        relayReused = true
                        drain(old, peer) { vpn.paused(this@Transfer) }
                        peer.output.writeByte(MOVE_DRAINED)
                    }
                    MOVE_FRESH -> Unit
                    else -> throw IOException("Invalid handover response")
                }
            }
            offered
        } else null
        // Unmodified gnirehtet client ID.
        clientId = peer.input.readInt()
        setupTracker?.identified()
        if (relayReused && clientId != previous?.get()?.clientId) throw IOException("Relay ID changed")
        moveTimeLeft(MOVE_READY_MARGIN_MS)
        peer.readTimeout(0)
        step = Fault.VPN_START
        // The old link is drained and frozen. Taking the TUN closes that
        // link's cache, so copy only its still-live reply matches first.
        val inherited = if (relayReused) previous?.get()?.takeIf { it.vpn === vpn }?.let {
            DnsCache.PendingReplies.snapshot(it.dnsCache, it.pendingDns, dnsMonitor?.resolvers)
        } else null
        val attempt = claimTunnel() ?: return
        checkRecovery()
        pendingDns = inherited?.let { track(it) }
        // All transports deliver the relay's TCP stream through the same
        // nonblocking TUN. Keep the retry budget local to this attempt.
        val retry = CodedTunRetry({ ended })
        tunRetry = retry
        dropTracker = TcpDropTracker()
        val watch = if (BuildConfig.DEBUG) track(TcpDropWatch()) else null
        dropWatch = watch
        if (methods.isNotEmpty() && !ended) onOffers(methods.toSet())
        val ready = if (session != null) CountDownLatch(1) else null
        if (ready == null) startWire(peer, false, methods, false)
        // Network answers, cached answers and coalesced copies all use the
        // same TUN attempt and retry budget. Only real replies update latency.
        fun deliver(packet: ByteArray, size: Int, synthetic: Boolean = false) {
            // Use exactly the same eligible TCP population as the refusal counter.
            if (bluetoothTransport == null) {
                val tcpHeader = tunTcpHeaderSize(packet, size)
                if (tcpHeader != 0) {
                    awareTunTcp++
                    if (!synthetic) awareDownload?.record(size - 20 - tcpHeader, lastData)
                }
            }
            if (!attempt.write(packet, size)) {
                // Classic and Wi-Fi have a resolver monitor but no LE cache.
                val dns = dnsMonitor?.isReply(packet, size) ?: (dnsCache?.isReply(packet, size) == true)
                if (!retry.retry(attempt, packet, size, dns = dns)) {
                    if (!ended) {
                        if (packet[9].toInt() == 17) dnsMonitor?.deliveryFailed(packet, size, synthetic)
                        watch?.downlink(packet, size, dropped = true)
                        recordDrop(packet, size)
                    }
                    return
                }
            }
            lastTunWrite = nowMs()
            if (!synthetic) tunDelivered += size
            watch?.downlink(packet, size, dropped = false)
            if (synthetic) dnsMonitor?.satisfied(packet, size)
            else dnsMonitor?.observe(packet, size, reply = true)
        }
        try {
            attempt.attach({ establish()?.let(::AndroidTun) }) { packet, size ->
                // The TUN reader can run as soon as attach installs this sender.
                // READY must precede every packet, heartbeat and control on WG03.
                if (ready != null && wire == null) {
                    ready.await()
                    if (wire == null) return@attach
                }
                if (ended) return@attach
                if (Frames.allowed(packet, size)) {
                    watch?.uplink(packet, size)
                    var fault = Fault.PEER_WRITE
                    try {
                        val action = if (inherited != null && packet[9].toInt() == 17) {
                            inherited.onQuery(packet, size, dnsCache)
                        } else dnsCache?.onQuery(packet, size)
                        when (action) {
                            is DnsCache.QueryAction.Cached -> {
                                dnsMonitor?.localQuery(packet, size)
                                fault = Fault.VPN_WRITE
                                if (!ended) deliver(action.packet, action.packet.size, synthetic = true)
                            }
                            DnsCache.QueryAction.Coalesced -> dnsMonitor?.localQuery(packet, size)
                            else -> {
                                val admitted = if (codedSender != null) {
                                    dnsMonitor?.observeQueued(packet, size)
                                } else {
                                    dnsMonitor?.observe(packet, size, reply = false)
                                    null
                                }
                                peer.write(packet, size, onAdmitted = admitted)
                            }
                        }
                    } catch (e: Exception) {
                        fail(fault, e)
                    }
                } else filtered++
            }
            if (ready != null) {
                if (ended) return
                step = Fault.PEER_WRITE
                moveTimeLeft()
                peer.output.writeByte(WINDOW_READY)
                finishMove()
                startWire(peer, false, methods, true)
            }
        } finally {
            ready?.countDown()
        }
        activate(id, session)
        val buf = ByteArray(65535)
        while (!ended) {
            step = Fault.PEER_READ
            val n = peer.read(buf)
            if (ended) return
            val extras = if (inherited != null && buf[9].toInt() == 17) {
                inherited.onReply(buf, n, dnsCache)
            } else dnsCache?.onReply(buf, n).orEmpty()
            step = Fault.VPN_WRITE
            deliver(buf, n)
            for (extra in extras) {
                if (ended) return
                deliver(extra, extra.size, synthetic = true)
            }
            processed += n
        }
    }
}
