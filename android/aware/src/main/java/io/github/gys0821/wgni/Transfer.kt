package io.github.gys0821.wgni

import android.net.Network
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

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

    fun read(input: DataInputStream, buf: ByteArray, first: Int): Int {
        buf[0] = first.toByte()
        input.readFully(buf, 1, 19)
        return readPayload(input, buf)
    }

    private fun checkedLength(buf: ByteArray, limit: Int): Int {
        val size = length(buf)
        if (byte(buf[0]) shr 4 != 4 || size !in 20..limit) throw IOException("IPv4 length")
        return size
    }

    // Routed Rust replies can be 16 KiB. Read the payload directly into
    // the unique buffer handed to the mux, copying just the fixed header.
    fun readOwned(input: DataInputStream, header: ByteArray): ByteArray {
        require(header.size == 20)
        input.readFully(header)
        val size = checkedLength(header, 65535)
        val packet = header.copyOf(size)
        input.readFully(packet, 20, size - 20)
        return packet
    }

    private fun readPayload(input: DataInputStream, buf: ByteArray): Int {
        val size = checkedLength(buf, buf.size)
        input.readFully(buf, 20, size - 20)
        return size
    }

    // Private and CGNAT (Tailscale) destinations are forwarded on every port, so
    // the paired peer can reach whatever A's relay can reach, including A's VPN.
    fun allowed(buf: ByteArray, size: Int): Boolean =
        validPacket(buf, size) &&
            allowedDestination(byte(buf[16]), byte(buf[17]), byte(buf[18]), byte(buf[19]))

    fun validPacket(buf: ByteArray, size: Int): Boolean {
        if (size !in 20..buf.size || size != length(buf) || byte(buf[0]) != 0x45) return false
        if (byte(buf[6]) and 0x3f != 0 || byte(buf[7]) != 0) return false
        when (byte(buf[9])) {
            6 -> if (size < 40 || (byte(buf[32]) shr 4) * 4 !in 20..(size - 20)) return false
            17 -> if (size < 28 || byte(buf[24]) * 256 + byte(buf[25]) != size - 20) return false
            else -> return false
        }
        return true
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
// Only routed WG03. Relay ID + PREPARED confirms a new direct connector
// and a closed VPN gate. After READY the first Direct STATE commits the move.
private const val ROUTES_PREPARED = 0x0e
private const val RELAY_PORT = 31416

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
    val routes: Map<String, RouteSample> = emptyMap(),
    val unknownOwners: Long = 0,
    // Only for the live diagnostics panel. Never serialized to history.
    val performance: PerformanceSample? = null,
    val ownerLookupErrors: Long = 0
)

// An asynchronous gate owns a copy of any packet it retains beyond submit().
// Only an admitted receiver attempt creates one, never a standby probe.
internal interface PacketGate : Closeable {
    fun submit(packet: ByteArray, size: Int, forward: (ByteArray, Int) -> Unit, fatal: () -> Unit)
}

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
    private val onBoost: () -> Unit = {},
    private val allowCompanion: Boolean = false,
    private val onCompanion: () -> Unit = {},
    private val probeTarget: Transport? = null,
    private val onProbe: ((Transport) -> Unit)? = null,
    private val onProbeReady: (() -> Unit)? = null,
    private val receiverGate: (() -> PacketGate)? = null,
    private val providerRoutes: RouteRegistry? = null,
    private val receiverRoutes: ReceiverRoutes? = null,
    private val onRouteRefresh: (() -> Unit)? = null,
    private val commitStandby: (() -> Boolean)? = null
) : Closeable {
    private val offers = offers.toSet()
    private val workers = Executors.newFixedThreadPool(2)
    private val resources = mutableListOf<Closeable>()
    private val vpn = tunnel ?: TunnelSession(::fail)
    private var attempt = if (beforeAttach == null && probeTarget == null && onProbe == null) vpn.attempt() else null
    private var activated = false
    @Volatile private var ended = false
    @Volatile private var wire: PeerWire? = null
    @Volatile private var routeTable: RouteTable? = null
    @Volatile private var classifier: FlowClassifier? = null
    @Volatile private var mux: RelayMux? = null
    val hasRoutes get() = mux != null || classifier != null
    private var bluetoothTransport: Transport? = null
    @Volatile private var batcher: ClassicBatcher? = null
    // The radio owner keeps lifetime control, including on a handover. A
    // short-lived helper never reaches activateCoded or sends a coding hint.
    private var coded: CodedLink? = null
    @Volatile private var codingHints = false
    @Volatile var companionCode: String? = null
        private set
    @Volatile private var codedSender: CodedSender? = null
    @Volatile private var codedRoutes: CodedRouteWriter? = null
    private var codedTx: Int? = null
    private var tunRetry: CodedTunRetry? = null
    @Volatile private var udpDropped = 0L
    val codedStats get() = coded?.stats?.copy(
        split = codedSender?.splitPackets ?: codedRoutes?.splitPackets ?: 0L,
        tcpLimit = codedSender?.tcpLimit ?: codedRoutes?.tcpLimit,
        tcpRecovered = tunRetry?.recovered ?: 0L, tcpDropped = tunRetry?.exhausted ?: 0L, udpDropped = udpDropped,
        dnsRecovered = tunRetry?.dnsRecovered ?: 0L)
    internal fun pendingCodedPackets() = codedSender?.pending() ?: codedRoutes?.pending() ?: 0

    fun activateCoded(event: (LogEvent) -> Unit) {
        if (!ended) coded?.activate(codingHints, { wire?.requestCoding(it) == true }, event)
    }

    fun tuneCoded(now: Long, sample: TrafficSample) {
        if (!ended) coded?.tune(now, sample)
    }

    // The UI can sample without acquiring any socket or TUN locks, even if a
    // packet has been blocked for several seconds.
    @Volatile private var sent = 0L
    @Volatile private var received = 0L
    private val filtered = AtomicLong()
    @Volatile private var dropped = 0L
    @Volatile private var tcpAttempts = 0
    @Volatile private var lastData = Long.MIN_VALUE
    @Volatile private var writingSince = Long.MIN_VALUE
    @Volatile private var ackSavedBytes = -1L
    private var nextDropNotice = Long.MIN_VALUE
    private fun nowMs() = System.nanoTime() / 1_000_000L

    // Both the peer reader and the local DNS cache can fill the TUN queue.
    @Synchronized private fun recordDrop(packet: ByteArray) {
        if (tunRetry != null && packet[9].toInt() == 17) udpDropped++
        dropped++
        val now = nowMs()
        if (now >= nextDropNotice) {
            nextDropNotice = now + 5_000
            checkQuality()
        }
    }

    fun sample(): TrafficSample {
        val peer = wire
        val now = nowMs()
        fun age(start: Long) = if (start == Long.MIN_VALUE) null else (now - start).coerceAtLeast(0)
        return TrafficSample(
            sent, received, filtered.get() + (classifier?.discarded ?: 0L) + (mux?.discarded ?: 0L),
            dropped, peer?.lastResponseMs(), age(lastData),
            peer?.pings ?: 0, peer?.pongs ?: 0, tcpAttempts, age(writingSince) ?: 0L,
            ackSavedBytes.takeIf { it >= 0 }, codedSender?.ackDelay() ?: codedRoutes?.ackDelay(),
            routeTable?.sample().orEmpty(), classifier?.unresolved ?: 0L,
            routeTable?.metrics?.sample(mux?.relayStats()), classifier?.lookupErrors ?: 0L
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

    @get:Synchronized val canRefreshRoutes: Boolean
        get() = activated && !ended && wire?.canRefreshRoutes() == true

    // Only an already routed B stream can retain its TCP bindings. The
    // classifier checks the grant set and retires UIDs that change exits.
    @Synchronized fun updateReceiverPolicy(next: RoutePolicy): Boolean =
        canRefreshRoutes && classifier?.updatePolicy(next) == true

    // B relinquishes its attempt immediately. The session still owns the TUN
    // and discards new packets until a freshly negotiated stream attaches.
    @Synchronized fun requestRouteRefresh(): Boolean {
        if (!activated || ended || wire?.requestRouteRefresh() != true) return false
        endForwarding()
        attempt?.close()
        return true
    }

    @Synchronized private fun refreshRequested() {
        if (ended) return
        val refresh = checkNotNull(onRouteRefresh)
        endForwarding()
        refresh()
    }

    @Synchronized fun requestStop() {
        if (ended) return
        endForwarding()
        wire?.requestStop()
    }

    private fun endForwarding() {
        ended = true
        classifier?.close()
        mux?.close()
        batcher?.close()
        codedSender?.close()
    }

    // Socket closure, heartbeat expiry and a blocked writer can race. Report
    // just the first cause and suppress errors after a deliberate stop.
    @Synchronized private fun fail(fault: Fault, error: Exception? = null) {
        if (ended) return
        endForwarding()
        failure(fault, error)
    }

    @Synchronized private fun activate(id: Long? = null, session: StandbySession? = null) {
        if (ended) return
        session?.let(onStandby)
        id?.let(accepted)
        activated = true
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
    @Synchronized private fun startWire(stream: PeerStream, host: Boolean, methods: Set<Transport>, session: StandbySession?,
                                        deferStart: Boolean = false) {
        val wg03 = session != null
        if (ended) throw IOException("Closed")
        if (!enhanced) return
        val peer = PeerWire(stream, { fail(Fault.HEARTBEAT) }, { fail(Fault.PEER_WRITE, it) },
            onLate = checkQuality, host = host, offers = methods,
            onSwitch = { if (!ended) onSwitch(it) }, onRejected = { if (!ended) onRejected(it) },
            onBoost = if (wg03) onBoost else null,
            onCompanion = if (host && stream.companionCode != null) onCompanion else null,
            onCoding = if (host && stream.codedHints) { value -> coded?.peerCoding(value) } else null,
            coded = bluetoothTransport == Transport.CODED, routes = routeTable,
            standbyRoutes = BuildConfig.APP_ROUTES && session?.supportsRoutes == true &&
                (bluetoothTransport == null || stream.classicRoutes) && receiverGate == null &&
                (if (host) onRouteRefresh != null else tunnel != null),
            fixedAware = bluetoothTransport == null && !wg03 && methods.isEmpty() &&
                receiverGate == null && beforeAttach == null &&
                (if (host) onRouteRefresh != null else tunnel != null),
            onRouteState = { ref, ready ->
                classifier?.routeChanged(ref)
                if (!ended && ref.id == 1) receiverRoutes?.status?.invoke(ready)
            })
        codingHints = stream.codedHints
        if (routeTable != null && bluetoothTransport == Transport.CODED)
            codedRoutes = CodedRouteWriter(host, codedTx, dnsCache, tunRetry)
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
        // Routed senders own the only pending queue per direction. Never
        // put tagged data in the bare IPv4 batcher or charge it twice.
        if (routeTable == null) when (bluetoothTransport) {
            Transport.CLASSIC -> batcher = ClassicBatcher(host, { buf, offset, size, saved ->
                sendBatch(buf, offset, size, saved)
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
        if (!deferStart) peer.start()
    }

    private fun tcp(socket: Socket): PeerStream {
        socket.keepAlive = true
        socket.tcpNoDelay = true
        return PeerStream(socket)
    }

    private fun PeerStream.write(packet: ByteArray, size: Int, relay: BluetoothRelay? = null) {
        batcher?.let { return it.enqueue(packet, size, relay) }
        codedSender?.let {
            return it.enqueue(packet, size, relay, dnsQuery = dnsCache?.isQuery(packet, size) == true)
        }
        writingSince = nowMs()
        try {
            val peer = wire
            if (peer == null) {
                output.write(packet, 0, size)
                sent += size
            } else {
                sent += peer.write(packet, size)
            }
        } finally {
            writingSince = Long.MIN_VALUE
        }
    }

    private fun PeerStream.read(packet: ByteArray): Int {
        val size = wire?.read(packet) ?: Frames.read(input, packet)
        if (size == ROUTE_REFRESH_REQUESTED) refreshRequested()
        else if (size < 0) fail(Fault.REMOTE_STOP)
        else {
            lastData = nowMs()
            received += size
            routeTable?.count(checkNotNull(wire?.readRoute), received = size)
        }
        return size
    }

    private fun writeRouted(data: ByteArray, ref: RouteRef, current: () -> Boolean): Boolean {
        if (ended) return false
        val start = System.nanoTime()
        writingSince = start / 1_000_000L
        try {
            val count = checkNotNull(wire).writeRouted(data, data.size, ref, dnsMonitor) { !ended && current() }
            if (count <= 0) return false
            sent += count
            routeTable?.let {
                it.metrics.toPeer(ref).wrote(System.nanoTime() - start)
                it.count(ref, sent = count)
            }
            return true
        } finally {
            writingSince = Long.MIN_VALUE
        }
    }

    private fun writeClassicBatch(batch: List<RoutedWrite>) {
        if (ended) return
        val start = System.nanoTime()
        writingSince = start / 1_000_000L
        try {
            val source = classifier
            val approval = source?.currentApproval
            if (source != null && approval == null) return
            checkNotNull(wire).writeClassicBatch(batch, dnsMonitor) {
                !ended && (source == null || source.currentApproval === approval || source.batchCurrent(batch))
            }
            val elapsed = System.nanoTime() - start
            val table = checkNotNull(routeTable)
            var previousAck = false
            for (item in batch) {
                if (!item.sent) continue
                val data = item.bytes
                if (codedRoutes != null && source != null && data[9].toInt() == 17)
                    dnsMonitor?.sent(data, data.size)
                sent += data.size
                table.metrics.toPeer(item.ref).wrote(elapsed)
                table.count(item.ref, sent = data.size)
                val ack = data.size == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(data, 0)
                if (ack && previousAck && ackSavedBytes >= 0) ackSavedBytes += BluetoothProtocol.RECORD_OVERHEAD
                previousAck = ack
            }
        } finally {
            writingSince = Long.MIN_VALUE
        }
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
            } catch (e: RouteHandshake.Rejected) {
                val fault = when (e.reason) {
                    1, 4 -> Fault.ROUTE_DENIED
                    3 -> Fault.ROUTE_TRANSPORT
                    else -> Fault.ROUTE_HANDSHAKE
                }
                fail(fault, e)
            } catch (e: Exception) {
                fail(io.step, e)
            }
        }
    }

    fun start(host: Boolean, network: Network, local: Inet6Address, peer: Inet6Address) {
        if (!host) {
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
        else if (transport == Transport.CODED) tunRetry = CodedTunRetry({ ended })
        track(peer.socket)
        runIo(Fault.BT_AUTH) {
            // Discovery helpers never take a data path. A WG03 provider may
            // accept both a probe and an authenticated standby candidate.
            val allowRoutes = BuildConfig.APP_ROUTES && receiverGate == null && probeTarget == null &&
                (!host || (onRouteRefresh != null && offers.isEmpty()) || standby?.supportsRoutes == true)
            val encrypted = BluetoothProtocol.authenticate(peer, host, transport, code,
                companion = allowCompanion && probeTarget == null, classicRoutes = allowRoutes)
            companionCode = encrypted.companionCode
            if (host) serve(encrypted, relayPort) else receive(encrypted)
        }
    }

    private fun Io.serve(peer: PeerStream, relayPort: Int) {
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
                RouteHandshake.REQUEST -> {
                    step = Fault.ROUTE_HANDSHAKE
                    if ((bluetoothTransport != null && !peer.classicRoutes) ||
                        (mask != 0 && standby?.supportsRoutes != true))
                        RouteHandshake.reject(peer.output, 3)
                    val registry = providerRoutes ?: RouteHandshake.reject(peer.output, 1)
                    routeTable = RouteTable(RouteHandshake.accept(peer.input, peer.output, registry::approve))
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
        if (!admit()) {
            close()
            return
        }
        val bluetooth = bluetoothTransport
        if (bluetooth == Transport.CODED) coded?.admitted()
        step = Fault.RELAY_CONNECT
        val relay = track(Socket())
        relay.connect(InetSocketAddress("127.0.0.1", relayPort), 3000)
        relay.tcpNoDelay = true
        step = Fault.RELAY_ID
        relay.soTimeout = 5000
        val direct = DirectConnector(relay)
        val source = direct.input
        val id = direct.clientId
        relay.soTimeout = 0
        step = Fault.SEND_ID
        val preparing = standby != null && routeTable != null
        val response = ByteBuffer.allocate(if (preparing) 5 else 4).putInt(id)
        if (preparing) response.put(ROUTES_PREPARED.toByte())
        peer.output.write(response.array())
        if (standby != null) {
            // Keep the old transfer alive until B has actually attached its VPN.
            step = Fault.PEER_READ
            peer.readTimeout(8000)
            if (peer.input.readUnsignedByte() != WINDOW_READY) throw IOException("Receiver not ready")
            // Never replace a live path on a probe, grant, relay ID or an
            // abandoned candidate. Retire the previous writer before READY
            // is published on the new one. No mux exists on a losing attempt.
            if (preparing && commitStandby?.invoke() == false) throw IOException("Standby retired")
            peer.readTimeout(0)
        }
        startWire(peer, true, offers, standby)
        if (bluetooth != null) ackSavedBytes = 0L
        routeTable?.let { return serveRoutes(peer, direct, it) }
        activate()
        runIo(Fault.RELAY_READ) {
            val cache = bluetooth?.let { BluetoothRelay(source, it) }
            val incoming = DataInputStream(cache ?: source)
            val buf = ByteArray(65535)
            while (!ended) {
                step = Fault.RELAY_READ
                val n = Frames.read(incoming, buf)
                step = Fault.PEER_WRITE
                // The Coded sender splits downstream TCP on its writer so
                // this reader can queue ACKs behind a large relay packet.
                peer.write(buf, n, cache)
            }
        }
        step = Fault.PEER_READ
        val out = relay.getOutputStream()
        val buf = ByteArray(65535)
        while (!ended) {
            step = Fault.PEER_READ
            val n = peer.read(buf)
            if (ended) return
            if (Frames.allowed(buf, n)) {
                step = Fault.RELAY_WRITE
                // A fast loopback reply can arrive before write() returns.
                codedSender?.observeQuery(buf, n)
                out.write(buf, 0, n)
            } else filtered.incrementAndGet()
        }
    }

    private fun Io.serveRoutes(peer: PeerStream, direct: DirectConnector, table: RouteTable) {
        step = Fault.PEER_WRITE
        val channel = checkNotNull(wire)
        val router = track(RelayMux(checkNotNull(providerRoutes), table,
            { ref, ready -> channel.writeRouteState(ref, ready) }, ::writeRouted, failure = ::fail,
            classicBatch = if (peer.classicRoutes) ::writeClassicBatch else null, coded = codedRoutes))
        mux = router
        router.start(direct)
        activate()
        runIo(Fault.RELAY_READ) {
            val header = ByteArray(20)
            while (!ended) router.receive(direct.ref, Frames.readOwned(direct.input, header))
        }
        step = Fault.PEER_READ
        val packet = ByteArray(65535)
        while (!ended) {
            val size = peer.read(packet)
            if (ended || size < 0) return
            router.submit(checkNotNull(channel.readRoute), packet, size)
        }
    }

    // The service may need its main thread to release the old attempt. Never
    // call it under a lock. Publish the new handle atomically with respect to close().
    private fun claimTunnel(): TunnelSession.Attempt? {
        if (ended) return null
        if (beforeAttach?.invoke() == false) {
            close()
            return null
        }
        return synchronized(this) {
            if (ended) null else attempt ?: vpn.attempt().also { attempt = it }
        }
    }

    private fun rejectWindow(peer: PeerStream) {
        // Withhold ACK so the provider cannot open its relay for this attempt.
        runCatching { peer.socket.close() }
        fail(Fault.WINDOW_CHANGED)
    }

    private fun Io.receive(peer: PeerStream) {
        step = Fault.RECEIVE_ID
        if (receiverRoutes != null) {
            if (!enhanced || receiverGate != null || (bluetoothTransport != null && !peer.classicRoutes) ||
                probeTarget != null || (beforeAttach != null && standby?.supportsRoutes != true))
                return fail(Fault.ROUTE_TRANSPORT)
            step = Fault.ROUTE_HANDSHAKE
        }
        val approval = receiverRoutes?.policy?.approval
        if (receiverRoutes != null && approval == null) return fail(Fault.ROUTE_POLICY)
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
            if (receiverRoutes == null) {
                peer.output.writeByte(WINDOW_ACK)
            } else {
                if (methods.isNotEmpty() && (session?.supportsRoutes != true ||
                        (bluetoothTransport ?: Transport.AWARE) !in methods))
                    return fail(Fault.ROUTE_TRANSPORT)
                routeTable = RouteTable(RouteHandshake.request(peer.input, peer.output,
                    receiverRoutes.policy.requiredKeys), dnsMonitor)
            }
            offered
        } else null
        // After a grant the provider can still lose its Termux connection.
        // Treat a missing client ID like any other transient relay loss.
        step = Fault.RECEIVE_ID
        peer.input.readInt()
        val routedMove = session != null && receiverRoutes != null
        if (receiverRoutes == null) peer.readTimeout(0)
        if (routedMove) {
            step = Fault.ROUTE_HANDSHAKE
            if (peer.input.readUnsignedByte() != ROUTES_PREPARED) throw IOException("Routes not prepared")
            if (receiverRoutes?.policy?.approval !== approval) return fail(Fault.ROUTE_POLICY)
        }
        step = Fault.VPN_START
        val attempt = claimTunnel() ?: return
        val gate = receiverGate?.let { track(it()) }
        if (methods.isNotEmpty() && !ended) onOffers(methods.toSet())
        val ready = if (session != null) CountDownLatch(1) else null
        if (ready == null) startWire(peer, false, methods, null)
        if (tunRetry == null && (bluetoothTransport == null || receiverRoutes != null)) tunRetry = CodedTunRetry({ ended })
        val routing = receiverRoutes?.let { config ->
            // Retain the handshake read timeout through the first Direct
            // advertisement. Do not publish a sender with an empty route
            // table and never hold Direct traffic for the optional VPN.
            if (!routedMove) {
                step = Fault.ROUTE_HANDSHAKE
                if (!checkNotNull(wire).readInitialDirect()) return fail(Fault.REMOTE_STOP)
                peer.readTimeout(0)
                step = Fault.VPN_START
            } else {
                // The classifier exists before attach, but the TUN cannot
                // submit data until A confirms ownership of this attempt.
                startWire(peer, false, methods, session, deferStart = true)
            }
            track(FlowClassifier(config, checkNotNull(routeTable), ::writeRouted, ::fail,
                classicBatch = if (peer.classicRoutes) ::writeClassicBatch else null, coded = codedRoutes,
                resets = PolicyResets(tunRetry, attempt::writeReply))).also { classifier = it }
        }
        // Network answers, cached answers and coalesced copies all use the
        // same TUN attempt and retry budget. Only real replies update latency.
        fun deliver(
            packet: ByteArray, size: Int, synthetic: Boolean = false, binding: RouteFlows.Binding? = null
        ): Boolean {
            if (!attempt.write(packet, size)) {
                val meter = routeTable?.metrics?.fromPeer(binding?.ref)
                meter?.tunBusy()
                val dns = binding == null && dnsCache?.isReply(packet, size) == true
                // Rust advances TCP on handoff. The VPN relay can retransmit,
                // so grant it only one short retry on the shared peer reader.
                // Re-check the exact flow and grant on both sides of the wait.
                val recovered = tunRetry?.retry(attempt, packet, size, dns = dns,
                    vpnTcp = binding?.ref?.id == 1) {
                    binding == null || routing?.canRetry(packet, size, binding) == true
                } == true
                if (!recovered) {
                    if (!ended) {
                        if (dns) dnsMonitor?.deliveryFailed(packet, size)
                        meter?.tunLost()
                        recordDrop(packet)
                    }
                    return false
                }
            }
            if (synthetic) dnsMonitor?.satisfied(packet, size)
            else dnsMonitor?.observe(packet, size, reply = true)
            return true
        }
        fun forward(packet: ByteArray, size: Int) {
            if (ended) return
            var fault = Fault.PEER_WRITE
            try {
                when (val action = dnsCache?.onQuery(packet, size)) {
                    is DnsCache.QueryAction.Cached -> {
                        fault = Fault.VPN_WRITE
                        if (!ended) deliver(action.packet, action.packet.size, synthetic = true)
                    }
                    DnsCache.QueryAction.Coalesced -> Unit
                    else -> {
                        dnsMonitor?.observe(packet, size, reply = false)
                        peer.write(packet, size)
                    }
                }
            } catch (e: Exception) {
                fail(fault, e)
            }
        }
        val send: (ByteArray, Int) -> Unit = ::forward
        val denied = { fail(Fault.VPN_READ) }
        try {
            attempt.attach({ establish()?.let(::AndroidTun) }) { packet, size ->
                // The TUN reader can run as soon as attach installs this sender.
                // READY must precede every packet, heartbeat and control on WG03.
                if (routedMove && ready?.count != 0L) return@attach
                if (ready != null && wire == null) {
                    ready.await()
                    if (wire == null) return@attach
                }
                if (ended) return@attach
                if (Frames.allowed(packet, size)) {
                    if (routing != null) routing.submit(packet, size)
                    else if (gate == null) forward(packet, size)
                    else gate.submit(packet, size, send, denied)
                } else filtered.incrementAndGet()
            }
            if (ready != null) {
                if (ended) return
                step = Fault.PEER_WRITE
                if (routedMove && receiverRoutes?.policy?.approval !== approval) return fail(Fault.ROUTE_POLICY)
                peer.output.writeByte(WINDOW_READY)
                if (routedMove) {
                    step = Fault.ROUTE_HANDSHAKE
                    val channel = checkNotNull(wire)
                    if (!channel.readInitialDirect()) return fail(Fault.REMOTE_STOP)
                    if (receiverRoutes?.policy?.approval !== approval) return fail(Fault.ROUTE_POLICY)
                    peer.readTimeout(0)
                    channel.start()
                    ready.countDown()
                } else startWire(peer, false, methods, session)
            }
        } finally {
            // Only the legacy sender waits on this latch. Routed senders
            // must keep discarding packets on every aborted commit.
            if (!routedMove) ready?.countDown()
        }
        val udp = if (routing == null) null else object : UdpReplySink {
            override fun write(packet: ByteArray) = if (ended) null else attempt.writeReply(packet)
            override fun retryDns(packet: ByteArray, write: () -> Boolean?) =
                dnsMonitor?.pendingReply(packet) == true && tunRetry?.retryRoutedDns(write) == true
            override fun completed(packet: ByteArray, written: Boolean) {
                if (ended) return
                if (written) dnsMonitor?.observe(packet, packet.size, reply = true)
                else {
                    if (codedRoutes != null && dnsCache?.isReply(packet, packet.size) == true)
                        dnsMonitor?.deliveryFailed(packet, packet.size)
                    recordDrop(packet)
                }
            }
        }
        activate(id, session)
        val buf = ByteArray(65535)
        while (!ended) {
            step = Fault.PEER_READ
            val n = peer.read(buf)
            if (ended) return
            if (routing != null) {
                val ref = checkNotNull(checkNotNull(wire).readRoute)
                val accepted = routing.accepts(buf, n, ref, udp) { binding ->
                    if (!ended) {
                        step = Fault.VPN_WRITE
                        deliver(buf, n, binding = binding)
                    } else false
                }
                if (!accepted) filtered.incrementAndGet()
                continue
            }
            val extras = dnsCache?.onReply(buf, n).orEmpty()
            step = Fault.VPN_WRITE
            deliver(buf, n)
            for (extra in extras) {
                if (ended) return
                deliver(extra, extra.size, synthetic = true)
            }
        }
    }
}
