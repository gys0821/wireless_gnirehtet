package io.github.gys0821.wgni

// One instance per routed LE direction. The classifier / mux still own every
// packet. This object only accounts for their bounded queues and runs on their
// existing writer, so no ownership decision can age in a second send queue.
internal class CodedRouteWriter(
    host: Boolean,
    maxTx: Int? = null,
    private val resolvers: DnsCache? = null,
    private val retry: CodedTunRetry? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    companion object {
        const val OVERHEAD = RouteFrameCodec.HEADER + BluetoothProtocol.RECORD_OVERHEAD
        private const val MAX_PENDING = 32
        private const val MAX_CREDIT = CodedDnsQueries.MAX_PACKET + OVERHEAD
        private const val MAX_SYN_CREDIT = 256
    }

    enum class Kind { DATA, ACK, DNS, SYN_ACK }
    class Charge(val kind: Kind, val cost: Int, val ready: Long, val reserved: Boolean)

    private val budget = CodedQueueBudget()
    private val download = if (host) CodedTcp(maxTx, routed = true, clock = clock) else null
    private val delays = AckDelays()
    private var credit = MAX_CREDIT
    private var synCredit = MAX_SYN_CREDIT
    private var packets = 0
    private var bytes = 0
    private var reservedAck = false
    private var reservedDns = false

    @Volatile var splitPackets = 0L
        private set
    val tcpLimit get() = download?.limit
    val high get() = (budget.limit / 2).coerceAtMost(12 * 1024)
    fun ackDelay() = delays.sample()
    @Synchronized fun pending() = packets + (if (reservedAck) 1 else 0) + (if (reservedDns) 1 else 0)

    // B uses only the configured resolver parser. In particular, never look
    // up a reply or coalesce a request before or after UID classification.
    fun query(packet: ByteArray, size: Int) =
        CodedDnsQueries.isQuery(packet, size) && resolvers?.isQuery(packet, size) == true

    fun retryDns(packet: ByteArray, write: () -> Boolean?) =
        resolvers?.isReply(packet, packet.size) == true && retry?.retryRoutedDns(write) == true

    fun kind(packet: ByteArray, size: Int, dns: Boolean) = when {
        dns -> Kind.DNS
        size == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(packet, 0) -> Kind.ACK
        download != null && size == 40 && packet[9].toInt() == 6 &&
            packet[32].toInt() == 0x50 && packet[33].toInt() == 0x12 -> Kind.SYN_ACK
        else -> Kind.DATA
    }

    // A: charge while queued, keep in-flight bytes in the mux pressure count.
    // B: the classifier retains its charge until commit. A single complete
    // packet may exceed the byte limit. UDP is never cut to fit the budget.
    @Synchronized fun reserve(kind: Kind, size: Int): Charge? {
        val cost = size + OVERHEAD
        val full = packets >= MAX_PENDING || (packets > 0 && bytes + cost > budget.limit)
        if (!full) {
            packets++
            bytes += cost
        } else if (kind == Kind.ACK && !reservedAck) reservedAck = true
        else if (kind == Kind.DNS && !reservedDns) reservedDns = true
        else return null
        return Charge(kind, cost, if (kind == Kind.ACK) clock() else 0L, full)
    }

    @Synchronized fun release(charge: Charge) {
        if (charge.reserved) {
            if (charge.kind == Kind.ACK) reservedAck = false else reservedDns = false
        } else {
            packets--
            bytes -= charge.cost
        }
    }

    // Writer only. Charge a full authenticated record per promoted DNS or
    // SYN-ACK. One 540-byte DNS packet fits even with the extra route header.
    fun rank(charge: Charge) = when (charge.kind) {
        Kind.ACK -> 2
        Kind.DNS -> if (charge.cost <= credit) 1 else 0
        Kind.SYN_ACK -> if (charge.cost <= minOf(credit, synCredit)) 1 else 0
        Kind.DATA -> 0
    }

    fun record(
        frames: List<RoutedWrite>, first: Charge, promoted: Boolean, send: (List<RoutedWrite>) -> Unit
    ) {
        val start = clock()
        send(frames)
        val end = clock()
        var size = 0
        var acks = 0
        for (frame in frames) if (frame.sent) {
            size += frame.bytes.size + RouteFrameCodec.HEADER
            if (first.kind == Kind.ACK) acks++
        }
        if (size == 0) return
        val cost = size + BluetoothProtocol.RECORD_OVERHEAD
        budget.wrote(cost, end - start)
        if (acks > 0) delays.record((end - first.ready).coerceAtLeast(0), acks, promoted)
        else if (promoted) {
            credit -= cost
            synCredit = (synCredit - cost).coerceAtLeast(0)
        } else {
            credit = minOf(MAX_CREDIT, credit + cost / 8)
            synCredit = minOf(MAX_SYN_CREDIT, synCredit + cost / 8)
        }
    }

    private class Retired : RuntimeException(null, null, false, false)

    // Split only validated downstream TCP data. Each new IP gets the exact
    // same route, epoch and flow/receipt guard as the original. A withdrawn
    // grant is local to this item, and cannot acknowledge the incomplete tail.
    fun download(
        original: RoutedWrite, charge: Charge, beforePart: () -> Unit, send: (List<RoutedWrite>) -> Unit
    ) {
        val data = original.bytes
        try {
            val count = checkNotNull(download).forward(data, data.size, beforePart) { packet, size ->
                if (!original.current()) throw Retired()
                val part = if (packet === data) original
                    else RoutedWrite(packet.copyOf(size), original.ref, original.current)
                record(listOf(part), charge, false, send)
                if (!part.sent) throw Retired()
            }
            if (count > 1) splitPackets++
            original.sent = true
        } catch (_: Retired) {
            original.sent = false
        }
    }
}
