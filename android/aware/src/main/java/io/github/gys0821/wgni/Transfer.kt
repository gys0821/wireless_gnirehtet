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

// The upstream protocol starts with a 4-byte relay ID, then bare IPv4 packets.
// Validate lengths before forwarding a peer's stream to the local relay.
internal object Frames {
    private fun byte(b: Byte) = b.toInt() and 255
    private fun length(buf: ByteArray) = byte(buf[2]) * 256 + byte(buf[3])

    fun read(input: DataInputStream, buf: ByteArray): Int {
        input.readFully(buf, 0, 20)
        val size = length(buf)
        if (byte(buf[0]) shr 4 != 4 || size !in 20..buf.size) throw IOException("IPv4 length")
        input.readFully(buf, 20, size - 20)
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
    val ackSavedBytes: Long? = null
)

internal class Transfer(
    private val protect: (Socket) -> Boolean,
    private val establish: () -> ParcelFileDescriptor?,
    private val active: () -> Unit,
    private val failure: (Fault, Exception?) -> Unit,
    private val dnsMonitor: DnsMonitor? = null,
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
    private val onProbeReady: (() -> Unit)? = null
) : Closeable {
    private val offers = offers.toSet()
    private val workers = Executors.newFixedThreadPool(2)
    private val resources = mutableListOf<Closeable>()
    private val vpn = tunnel ?: TunnelSession(::fail)
    private var attempt = if (beforeAttach == null && probeTarget == null && onProbe == null) vpn.attempt() else null
    @Volatile private var ended = false
    @Volatile private var wire: PeerWire? = null
    // The radio owner keeps lifetime control, including on a handover. A
    // short-lived helper never reaches activateCoded or sends a coding hint.
    private var coded: CodedLink? = null
    @Volatile private var codingHints = false
    @Volatile var companionCode: String? = null
        private set
    @Volatile private var splitPackets = 0L
    val codedStats get() = coded?.stats?.copy(split = splitPackets)

    fun activateCoded(event: (LogEvent) -> Unit) {
        if (!ended) coded?.activate(codingHints, { wire?.requestCoding(it) == true }, event)
    }

    fun tuneCoded(now: Long, sample: TrafficSample) {
        if (!ended) coded?.tune(now, sample)
    }

    // Each field has a single writer. The UI can sample without acquiring any
    // socket or TUN locks, even if a packet has been blocked for several seconds.
    @Volatile private var sent = 0L
    @Volatile private var received = 0L
    @Volatile private var filtered = 0L
    @Volatile private var dropped = 0L
    @Volatile private var tcpAttempts = 0
    @Volatile private var lastData = Long.MIN_VALUE
    @Volatile private var writingSince = Long.MIN_VALUE
    @Volatile private var ackSavedBytes = -1L
    private var nextDropNotice = Long.MIN_VALUE
    private fun nowMs() = System.nanoTime() / 1_000_000L

    fun sample(): TrafficSample {
        val peer = wire
        val now = nowMs()
        fun age(start: Long) = if (start == Long.MIN_VALUE) null else (now - start).coerceAtLeast(0)
        return TrafficSample(
            sent, received, filtered, dropped, peer?.lastResponseMs(), age(lastData),
            peer?.pings ?: 0, peer?.pongs ?: 0, tcpAttempts, age(writingSince) ?: 0L,
            ackSavedBytes.takeIf { it >= 0 }
        )
    }

    fun lastResponseMs(): Long? = wire?.lastResponseMs()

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
        wire?.requestStop()
    }

    // Socket closure, heartbeat expiry and a blocked writer can race. Report
    // just the first cause and suppress errors after a deliberate stop.
    @Synchronized private fun fail(fault: Fault, error: Exception? = null) {
        if (ended) return
        ended = true
        failure(fault, error)
    }

    @Synchronized private fun activate(id: Long? = null, session: StandbySession? = null) {
        if (ended) return
        session?.let(onStandby)
        id?.let(accepted)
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
        dnsMonitor?.close()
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
            onCoding = if (host && stream.codedHints) { value -> coded?.peerCoding(value) } else null)
        codingHints = stream.codedHints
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

    private fun PeerStream.write(packet: ByteArray, size: Int, relay: BluetoothRelay? = null) {
        writingSince = nowMs()
        try {
            val peer = wire
            if (peer == null) {
                output.write(packet, 0, size)
                sent += size
            } else {
                val bytes = peer.write(packet, size, relay)
                // Only a completed batch of equal-sized ACKs can exceed size.
                if (bytes > size) ackSavedBytes += (bytes / size - 1) * BluetoothProtocol.RECORD_OVERHEAD
                sent += bytes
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

    internal fun connect(endpoint: InetSocketAddress, bind: (Socket) -> Unit) =
        connectStream(endpoint, bind, null)

    // NAN pairing authenticates a device. Prove the WGNI code separately
    // before trusting the stream, including on a previously paired device.
    internal fun connectIosAware(endpoint: InetSocketAddress, code: String, bind: (Socket) -> Unit) {
        check(enhanced)
        connectStream(endpoint, bind, code)
    }

    private fun connectStream(
        endpoint: InetSocketAddress, bind: (Socket) -> Unit, iosCode: String?
    ) = runIo(Fault.NETWORK_BIND) {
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
            val stream = tcp(socket)
            if (iosCode == null) receive(stream) else {
                step = Fault.IOS_AUTH
                stream.readTimeout(15_000)
                receive(BluetoothProtocol.authenticate(stream, false, Transport.IOS_AWARE, iosCode, false),
                    requireWG01 = true)
            }
            return@runIo
        }
    }

    internal fun bridge(client: Socket, relayPort: Int = RELAY_PORT) = runIo(Fault.PEER_CHECK) {
        serve(tcp(track(client)), relayPort)
    }

    // Own the socket before scheduling work so even an immediate stop closes it.
    @Synchronized fun bluetooth(
        peer: PeerStream, host: Boolean, transport: Transport, code: String, fixed: Boolean,
        relayPort: Int = RELAY_PORT, radio: CodedLink? = null
    ) {
        check(enhanced && transport.isBluetooth)
        check(radio == null || transport == Transport.CODED)
        coded = radio
        track(peer.socket)
        runIo(if (transport.isIos) Fault.IOS_AUTH else Fault.BT_AUTH) {
            val encrypted = BluetoothProtocol.authenticate(peer, host, transport, code, fixed,
                companion = allowCompanion && probeTarget == null)
            companionCode = encrypted.companionCode
            if (host) serve(encrypted, relayPort, transport) else receive(encrypted, requireWG01 = transport.isIos)
        }
    }

    private fun Io.serve(peer: PeerStream, relayPort: Int, bluetooth: Transport? = null) {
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
        step = Fault.RELAY_CONNECT
        val relay = track(Socket())
        relay.connect(InetSocketAddress("127.0.0.1", relayPort), 3000)
        relay.tcpNoDelay = true
        step = Fault.RELAY_ID
        relay.soTimeout = 5000
        val source = relay.getInputStream()
        val id = DataInputStream(source).readInt()
        relay.soTimeout = 0
        step = Fault.SEND_ID
        peer.output.writeInt(id)
        if (standby != null) {
            // Keep the old transfer alive until B has actually attached its VPN.
            step = Fault.PEER_READ
            peer.readTimeout(8000)
            if (peer.input.readUnsignedByte() != WINDOW_READY) throw IOException("Receiver not ready")
            peer.readTimeout(0)
        }
        startWire(peer, true, offers, standby != null)
        if (bluetooth != null) ackSavedBytes = 0L
        activate()
        runIo(Fault.RELAY_READ) {
            val cache = bluetooth?.let { BluetoothRelay(source, it) }
            val incoming = DataInputStream(cache ?: source)
            val buf = ByteArray(65535)
            while (!ended) {
                step = Fault.RELAY_READ
                val n = Frames.read(incoming, buf)
                step = Fault.PEER_WRITE
                // gnirehtet can emit 16 KiB IP frames. On Coded, let B
                // deliver each smaller TCP segment to TUN as it arrives and
                // release the shared writer between authenticated frames.
                if (bluetooth == Transport.CODED && n > CodedTcp.MTU) {
                    val count = CodedTcp.forward(buf, n) { segment, size ->
                        if (!ended) peer.write(segment, size)
                    }
                    if (count > 1 && !ended) splitPackets++
                } else peer.write(buf, n, cache)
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
                out.write(buf, 0, n)
            } else filtered++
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

    private fun Io.receive(peer: PeerStream, requireWG01: Boolean = false) {
        step = Fault.RECEIVE_ID
        if (probeTarget != null && (window == null || standby?.supportsProbe != true)) return rejectWindow(peer)
        if (!enhanced && standby != null) return rejectWindow(peer)
        peer.readTimeout(8000)
        var methods = emptySet<Transport>()
        var session: StandbySession? = null
        val id = if (enhanced) {
            val header = peer.input.readInt()
            if (requireWG01 && header != WINDOW_HELLO) throw IOException("Expected iPhone WG01")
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
            peer.output.writeByte(WINDOW_ACK)
            offered
        } else null
        // Unmodified gnirehtet client ID.
        peer.input.readInt()
        peer.readTimeout(0)
        step = Fault.VPN_START
        val attempt = claimTunnel() ?: return
        if (methods.isNotEmpty() && !ended) onOffers(methods.toSet())
        val ready = if (session != null) CountDownLatch(1) else null
        if (ready == null) startWire(peer, false, methods, false)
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
                    try {
                        dnsMonitor?.observe(packet, size, reply = false)
                        peer.write(packet, size)
                    } catch (e: Exception) {
                        fail(Fault.PEER_WRITE, e)
                    }
                } else filtered++
            }
            if (ready != null) {
                if (ended) return
                step = Fault.PEER_WRITE
                peer.output.writeByte(WINDOW_READY)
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
            step = Fault.VPN_WRITE
            if (attempt.write(buf, n)) {
                dnsMonitor?.observe(buf, n, reply = true)
            } else {
                dropped++
                val now = nowMs()
                if (now >= nextDropNotice) {
                    nextDropNotice = now + 5_000
                    checkQuality()
                }
            }
        }
    }
}
