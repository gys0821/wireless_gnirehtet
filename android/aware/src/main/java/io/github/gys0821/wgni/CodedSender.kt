package io.github.gys0821.wgni

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.concurrent.thread

// Local latency from admission attempt (including backpressure) through a
// completed peer write. No addresses or packet contents leave the sender.
internal data class AckDelay(
    val count: Long, val prioritized: Long, val p95Ms: Long, val p99Ms: Long, val maxMs: Long
) {
    companion object {
        const val WINDOW = QueueStats.WINDOW
    }
}

internal class AckDelays {
    private val delays = QueueDelayWindow()
    private var prioritized = 0L

    @Synchronized fun record(ms: Long, acks: Int, priority: Boolean) {
        delays.record(ms, acks)
        if (priority) prioritized += acks
    }

    @Synchronized fun sample(): AckDelay? {
        if (delays.count == 0L) return null
        val (p95, p99) = delays.percentiles()
        return AckDelay(delays.count, prioritized, p95, p99, delays.max)
    }
}

// One producer (A's relay or B's TUN) and one writer per active CoC. Only
// complete plaintext packets can change order. PeerWire still arbitrates
// controls at every record boundary and owns the encrypted stream.
internal class CodedSender(
    host: Boolean,
    private val send: (packet: ByteArray, size: Int, saved: Int) -> Int,
    private val failure: (Exception) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    maxTx: Int? = null
) : Closeable {
    private companion object {
        const val MAX_PENDING = 32
        const val MAX_CREDIT = CodedDnsQueries.MAX_PACKET + BluetoothProtocol.RECORD_OVERHEAD
        const val MAX_EDNS_CREDIT = CodedDnsQueries.MAX_REPLY + BluetoothProtocol.RECORD_OVERHEAD
        const val MAX_SYN_CREDIT = 256
        const val SYN_REPEAT_MS = 30_000L
        const val MAX_RELAY_TCP = 16_384
        const val BONUS_QUERY_BYTES = 128
        const val BONUS_WAIT_MS = 1_500L
        const val BONUS_COOLDOWN_MS = 2_000L
    }

    private enum class Kind { DATA, ACK, SYN, DNS, FIFO }
    // A sender only sees one direction. Store at most 32 pairs of endpoints
    // and initial sequence numbers for this attempt, never packet references.
    private data class SynKey(val addresses: Long, val portsAndSequence: Long)
    private val recentSyn = LinkedHashMap<SynKey, Long>()
    // Fairness state is shared only while this flow has queued or active packets.
    private class Flow {
        var served = 0L // DATA bytes, touched only by the writer
    }
    private class Packet(
        val bytes: ByteArray, val kind: Kind, val flow: Flow?, val reserved: Boolean,
        val admitted: Long, val ready: Long = admitted
    ) {
        var remaining = bytes.size
        var lastSegment = 0
        var split: CodedTcp.Split? = null
        var checkedLarge = false
    }
    private val lock = Object()
    private val queue = ArrayList<Packet>(MAX_PENDING + 3)
    private val budget = CodedQueueBudget()
    private val metrics = QueueMetrics(clock)
    // Count regular admissions separately from the overflow slots.
    private var queuedPackets = 0
    private var queuedBytes = 0
    private var reservedBytes = 0
    // Keep the original flow visible until its final segment has left.
    // A priority write can be in flight alongside that original packet.
    private var active: Packet? = null
    private var promoted: Packet? = null
    // A promoted first segment keeps its original slot until its tail
    // fits in one record. This also fences every later packet of its flow.
    private var retained = false
    private var bufferedAcks = 0L
    @Volatile private var closed = false
    private val download = if (host) CodedTcp(maxTx, clock) else null
    private val queries = if (host) CodedDnsQueries(clock) else null
    // All priority DNS and opening TCP records draw from the same DATA earnings.
    // The larger bucket covers one EDNS reply without increasing the burst
    // allowed for ordinary DNS or SYNs. Only the writer spends credit.
    private var credit = MAX_CREDIT
    private var ednsCredit = MAX_EDNS_CREDIT
    private var synCredit = MAX_SYN_CREDIT
    private var nextBonus = Long.MIN_VALUE
    @Volatile var bufferedDns = 0L
        private set
    @Volatile var largeDns = 0L
        private set
    @Volatile var bonusDns = 0L
        private set
    val tcpLimit get() = download?.limit
    @Volatile var splitPackets = 0L
        private set
    private val delays = AckDelays()
    private val handshakeDelays = AckDelays()
    fun ackDelay() = delays.sample()
    fun handshakeDelay() = handshakeDelays.sample()
    fun pending() = synchronized(lock) { queue.size - if (retained) 1 else 0 }
    fun queueWaitMs() = metrics.queueWaitMs()
    private fun queued() = queuedBytes + reservedBytes - if (retained) checkNotNull(promoted).remaining else 0
    private fun inFlight() = (active?.remaining ?: 0) + (promoted?.remaining ?: 0)
    // Plaintext remaining, including the single producer blocked on space.
    // Extra headers of future TCP segments are unknown until split time.
    fun outstandingBytes() = synchronized(lock) {
        queued() + inFlight() + metrics.waitingBytes
    }
    private fun admissionLimit(now: Long) = budget.limitAt(now, queue.firstOrNull { it.kind == Kind.DNS }?.admitted)
    fun queueStats(): QueueStats = synchronized(lock) {
        metrics.sample(admissionLimit(clock()), queued(), inFlight(), bufferedAcks)
    }

    // A handover freezes the producer before checking this. Closing discards
    // pending packets and must never be mistaken for a successful drain.
    fun isDrained() = synchronized(lock) {
        !closed && !metrics.waiting && active == null && queue.isEmpty()
    }

    init {
        thread(name = "WGNI LE sender", isDaemon = true) {
            try {
                loop()
            } catch (e: Exception) {
                if (!closed) {
                    close()
                    failure(e)
                }
            }
        }
    }

    fun observeQuery(packet: ByteArray, size: Int) {
        if (queries == null || size !in 40..packet.size || packet[9].toInt() != 17) return
        synchronized(lock) {
            if (!closed && queries.observe(packet, size)) budget.dnsQuery(clock())
        }
    }

    private fun synKey(packet: ByteArray, size: Int): SynKey? {
        if (!CodedTcp.validSyn(packet, size, reply = download != null)) return null
        val ip = ByteBuffer.wrap(packet)
        return SynKey(ip.getLong(12), ip.getLong(20))
    }

    private fun fresh(key: SynKey): Boolean {
        val last = recentSyn[key] ?: return true
        return clock() - last >= SYN_REPEAT_MS
    }

    private fun remember(key: SynKey) {
        recentSyn.remove(key)
        if (recentSyn.size == MAX_PENDING) recentSyn.remove(recentSyn.keys.first())
        recentSyn[key] = clock()
    }

    // The admission callback runs under the queue lock before publication.
    // Its argument is the identity of the immutable copy used for this write.
    @JvmOverloads fun enqueue(
        packet: ByteArray, size: Int, relay: BluetoothRelay? = null, dnsQuery: Boolean = false,
        onAdmitted: ((ByteArray) -> Unit)? = null
    ) {
        if (size <= 0 || Frames.completeSize(packet, 0, size) != size) throw IOException("Invalid IPv4 frame")
        val ack = size == BluetoothRelay.ACK_SIZE && BluetoothRelay.isAck(packet, 0)
        val opening = size >= 40 && packet[9].toInt() == 6 && packet[33].toInt() and 2 != 0
        val ready = if (ack || opening) clock() else 0L
        // Only the producer touches the relay's read-ahead buffer. Each ACK
        // group belongs to one flow and keeps the original order and bytes.
        val n = if (ack && download != null && relay != null) relay.appendAcks(packet, size) else size
        val key = if (opening) synKey(packet, size) else null
        synchronized(lock) {
            // Match at arrival, before backpressure can let a future query
            // retroactively qualify an unsolicited response.
            val kind = when {
                ack -> Kind.ACK
                key != null && fresh(key) -> Kind.SYN
                opening -> Kind.FIFO
                queries == null -> if (dnsQuery && CodedDnsQueries.isQuery(packet, size)) Kind.DNS else Kind.DATA
                packet[9].toInt() == 17 && queries.consume(packet, size) -> Kind.DNS
                else -> Kind.DATA
            }
            if (queries == null && kind == Kind.DNS && !closed) budget.dnsQuery(clock())
            // Reserve at most one ACK group, one DNS packet, and on A
            // one 40-byte SYN-ACK. B's SYNs use ordinary admission space.
            val overflow = ack || kind == Kind.DNS || (kind == Kind.SYN && download != null)
            var reserved = false
            while (!closed && queue.isNotEmpty() &&
                (queuedPackets >= MAX_PENDING || queuedBytes + n > admissionLimit(clock()))) {
                if (overflow && queue.none { it.reserved && it.kind == kind }) {
                    reserved = true
                    break
                }
                // One attempt per blocked packet, even if another dequeue
                // wakes us before there is space for the whole packet.
                if (!metrics.waiting && download != null && relay != null && kind == Kind.DATA) {
                    lookAhead(relay, packet, size)
                }
                metrics.beginWait(n)
                try {
                    // A short-lived DNS cap can expire even if no packet
                    // left the queue. Do not poll a genuinely full queue.
                    if (queuedPackets < MAX_PENDING && queuedBytes + n <= budget.limit)
                        lock.wait(2_000L)
                    else lock.wait()
                } catch (e: InterruptedException) {
                    metrics.cancelWait()
                    throw e
                }
            }
            if (closed) return
            metrics.endWait()
            val bytes = packet.copyOf(n)
            onAdmitted?.invoke(bytes)
            if (kind == Kind.SYN) remember(checkNotNull(key))
            val flow = if (opening && key == null) null else flowFor(bytes)
            queue.add(Packet(bytes, kind, flow, reserved, clock(), ready))
            if (kind == Kind.DNS && n > CodedDnsQueries.MAX_PACKET) largeDns++
            if (reserved) reservedBytes += n
            else {
                queuedPackets++
                queuedBytes += n
            }
            metrics.staged(queued())
            if (queue.size == 1) lock.notifyAll()
        }
    }

    // Under lock. Intern the five-tuple within the bounded queue so scheduling
    // can compare flow identities even if the current packet has been split.
    private fun flowFor(bytes: ByteArray): Flow? {
        if (!BluetoothRelay.canIdentify(bytes)) return null
        fun matches(p: Packet) = p.flow != null && BluetoothRelay.sameFlow(p.bytes, bytes)
        return active?.takeIf(::matches)?.flow ?: promoted?.takeIf(::matches)?.flow
            ?: queue.firstOrNull(::matches)?.flow ?: Flow()
    }

    // Called under lock with a nonempty queue. Take at most one record into
    // its existing overflow slot. No socket I/O or retained relay.buf reference.
    private fun lookAhead(relay: BluetoothRelay, blocked: ByteArray, size: Int) {
        if (!BluetoothRelay.canIdentify(blocked, size)) return
        relay.takeBufferedControl { bytes, offset, length ->
            val kind = when {
                bytes[offset + 9].toInt() == 17 -> Kind.DNS
                bytes[offset + 33].toInt() == 0x12 -> Kind.SYN
                else -> Kind.ACK
            }
            fun barrier(earlier: Packet) =
                earlier.flow == null || BluetoothRelay.sameFlow(earlier.bytes, bytes, offset)
            if (BluetoothRelay.sameFlow(blocked, bytes, offset) ||
                active?.let(::barrier) == true || promoted?.let(::barrier) == true ||
                queue.any { barrier(it) || it.reserved && it.kind == kind }) return@takeBufferedControl false

            val ready = clock()
            val copy = bytes.copyOfRange(offset, offset + length)
            if (kind == Kind.SYN) {
                val key = synKey(copy, length) ?: return@takeBufferedControl false
                if (!fresh(key)) return@takeBufferedControl false
                remember(key)
            }
            fun reserve(): Boolean {
                // No active or queued packet can have this flow after the checks above.
                queue.add(Packet(copy, kind, Flow(), reserved = true, admitted = clock(), ready = ready))
                reservedBytes += length
                if (kind == Kind.ACK) bufferedAcks++
                if (kind == Kind.DNS) {
                    bufferedDns++
                    if (length > CodedDnsQueries.MAX_PACKET) largeDns++
                }
                metrics.staged(queued())
                return true
            }
            if (kind == Kind.DNS) queries?.consume(copy, length, ::reserve) == true else reserve()
        }
    }

    private fun remove(index: Int): Packet {
        val packet = queue.removeAt(index)
        if (packet.reserved) reservedBytes -= packet.bytes.size
        else {
            queuedPackets--
            queuedBytes -= packet.remaining
        }
        lock.notifyAll()
        return packet
    }

    private fun loop() {
        while (true) {
            val next = synchronized(lock) {
                active = null
                while (!closed && queue.isEmpty()) lock.wait()
                if (closed) return
                remove(0).also { active = it }
            }
            if (next.kind == Kind.ACK) {
                writeAcks(next, false)
                continue
            }
            // Pin the oldest packet. Only an overdue short query on B may
            // use a second turn, immediately after a promoted ACK.
            prioritize(next)
            sendData(next, pinned = true)
        }
    }

    private fun sendData(next: Packet, pinned: Boolean) {
        val data = next.bytes
        val split = next.split
        if (split != null) {
            // A promoted packet gets one record. If its tail later reaches
            // the FIFO head it takes over as the pinned original.
            split.sendNext { part, n -> writeData(next, part, n) }
            while (pinned && split.hasNext) {
                prioritize(next)
                split.sendNext { part, n -> writeData(next, part, n) }
            }
        } else if (download != null && data.size >= CodedTcp.MIN_SEGMENT) {
            download.forward(data, data.size, { prioritize(next) }) { part, n ->
                writeData(next, part, n)
            }
        } else writeData(next, data, data.size)
    }

    private fun writeData(original: Packet, packet: ByteArray, n: Int) {
        write(original, packet, n)
        // FIFO DNS and SYN-ACK records must not finance later promotions.
        if (original.kind != Kind.DATA) return
        original.flow?.let { it.served += n }
        val earned = (n + BluetoothProtocol.RECORD_OVERHEAD) / 8
        credit = minOf(MAX_CREDIT, credit + earned)
        ednsCredit = minOf(MAX_EDNS_CREDIT, ednsCredit + earned)
        synCredit = minOf(MAX_SYN_CREDIT, synCredit + earned)
    }

    private fun affordable(packet: Packet): Boolean {
        val cost = packet.bytes.size + BluetoothProtocol.RECORD_OVERHEAD
        return cost <= ednsCredit && minOf(cost, MAX_CREDIT) <= credit &&
            (packet.kind != Kind.SYN || cost <= synCredit)
    }

    private fun writePriority(packet: Packet, bonus: Boolean = false) {
        write(packet, priority = true, bonus = bonus)
        val cost = packet.bytes.size + BluetoothProtocol.RECORD_OVERHEAD
        credit = (credit - cost).coerceAtLeast(0)
        ednsCredit -= cost
        synCredit = (synCredit - cost).coerceAtLeast(0)
    }

    // On B an ongoing stream of ACKs could otherwise delay every query
    // until FIFO service. Keep ACK first and allow one short, aged query
    // before the pinned DATA. No second search after this write.
    private fun afterAck(original: Packet) {
        if (download != null || original.kind != Kind.DATA) return
        val query = synchronized(lock) {
            val now = clock()
            if (closed || now < nextBonus || original.flow == null) return
            for (i in queue.indices) {
                val p = queue[i]
                if (p.flow == null) break
                if (p.kind != Kind.DNS || p.bytes.size > BONUS_QUERY_BYTES ||
                    now - p.admitted < BONUS_WAIT_MS || !affordable(p) ||
                    p.flow === original.flow || (0 until i).any { queue[it].flow === p.flow }) continue
                promoted = remove(i)
                break
            }
            promoted ?: return
        }
        writePriority(query, bonus = true)
    }

    private fun prioritize(original: Packet) {
        val next = synchronized(lock) {
            if (closed || queue.isEmpty() || original.flow == null) return
            var reply = -1
            var protectEarlier = original.kind != Kind.DATA
            for (i in queue.indices) {
                val candidate = queue[i]
                // Unknown headers and fragments are FIFO barriers. For a
                // split packet the original flow stays active until its tail.
                if (candidate.flow == null) break
                if (candidate.kind == Kind.DNS || (download == null && candidate.kind == Kind.ACK))
                    protectEarlier = true
                if (candidate.kind == Kind.SYN && protectEarlier) continue
                if (candidate.kind != Kind.ACK) {
                    if (candidate.kind == Kind.DATA || candidate.kind == Kind.FIFO || !affordable(candidate)) continue
                    // B must not spend a DNS turn on an opening SYN.
                    if (reply >= 0 && !(download == null && candidate.kind == Kind.DNS &&
                            queue[reply].kind == Kind.SYN)) continue
                }
                if (original.flow === candidate.flow) continue
                if ((0 until i).any { queue[it].flow === candidate.flow }) continue
                reply = i
                // Even a later eligible pure ACK wins this boundary.
                if (candidate.kind == Kind.ACK) break
            }
            if (reply < 0 && original.kind == Kind.DATA) reply = fairData(original, original.flow)
            if (reply < 0) return
            val candidate = queue[reply]
            retained = candidate.split != null && candidate.remaining > checkNotNull(download).limit
            if (!retained) remove(reply)
            promoted = candidate
            candidate
        }
        if (next.kind == Kind.ACK) {
            writeAcks(next, true)
            afterAck(original)
        } else if (next.kind == Kind.DATA) sendData(next, pinned = false)
        else writePriority(next)
    }

    // Only after priority traffic has had its turn. Among independent flow
    // heads lagging by a segment, serve the fewest bytes first (FIFO ties).
    // Never pass a queued control or barrier. An SDU-aligned segment may
    // be slightly shorter than the nominal cap and still earns a turn.
    private fun fairData(original: Packet, pinned: Flow): Int {
        val lastSegment = original.lastSegment
        val limit = download?.limit ?: CodedTcp.MTU
        val quantum = if (lastSegment == 0) limit else minOf(limit, lastSegment)
        if (pinned.served < quantum) return -1
        var best = -1
        var large = -1
        var least = Long.MAX_VALUE
        for (i in queue.indices) {
            val candidate = queue[i]
            val flow = candidate.flow ?: break
            if (candidate.kind != Kind.DATA) break
            if (flow === pinned || flow.served >= least || pinned.served - flow.served < quantum) continue
            if ((0 until i).any { queue[it].flow === flow }) continue
            if (candidate.bytes.size > CodedTcp.MTU) {
                if (large < 0 && candidate.bytes.size <= MAX_RELAY_TCP && candidate.bytes[9].toInt() == 6)
                    large = i
                continue
            }
            // UDP stays one complete datagram. Larger TCP candidates must
            // pass the same integrity checks as an ordinary split download.
            if (candidate.bytes[9].toInt() == 6 && candidate.remaining > limit && candidate.split == null) {
                candidate.split = download?.splitForTurn(candidate.bytes) ?: continue
            }
            best = i
            least = flow.served
            if (least == 0L) break
        }
        // Preserve all existing small DATA turns. A split download may
        // yield one extra first segment to a large independent TCP flow.
        // Check one candidate per original. Only one such array (<=16 KiB)
        // can be partially served in the entire queue until its FIFO turn.
        if (best >= 0 || large < 0 || download == null || lastSegment == 0 || original.checkedLarge) return best
        if (queue.any { it.bytes.size > CodedTcp.MTU && it.split != null }) return -1
        original.checkedLarge = true
        val candidate = queue[large]
        candidate.split = download.splitForTurn(candidate.bytes) ?: return -1
        return large
    }

    private fun writeAcks(packet: Packet, priority: Boolean) {
        val count = packet.bytes.size / BluetoothRelay.ACK_SIZE
        write(packet, packets = count, priority = priority)
    }

    private fun write(
        original: Packet, packet: ByteArray = original.bytes, n: Int = packet.size,
        packets: Int = 1, priority: Boolean = false, bonus: Boolean = false
    ) {
        val start = synchronized(lock) {
            if (closed) throw IOException("Closed")
            val now = clock()
            // A partially promoted packet can become the FIFO head later.
            // Only the first segment ends its queue residence.
            if (original.remaining == original.bytes.size) {
                metrics.dispatch(original.admitted, now, packets)
            }
            now
        }
        val saved = (packets - 1) * BluetoothProtocol.RECORD_OVERHEAD
        if (closed || send(packet, n, saved) == 0) {
            // PeerWire returns zero when a stop races the sender.
            close()
            throw IOException("Closed")
        }
        val finish = clock()
        val elapsed = finish - start
        synchronized(lock) {
            if (closed) throw IOException("Closed")
            if (bonus) {
                bonusDns++
                nextBonus = finish + BONUS_COOLDOWN_MS
            }
            if (original.kind == Kind.ACK) delays.record(finish - original.ready, packets, priority)
            if (original.kind == Kind.SYN) handshakeDelays.record(finish - original.ready, 1, priority)
            metrics.wrote(n, elapsed)
            val before = original.remaining
            // Only the last segment retires the original IPv4 + TCP headers.
            if (n < before) {
                original.remaining = before - n + 40
                original.lastSegment = n
            } else {
                original.remaining = 0
                if (before < original.bytes.size) splitPackets++
            }
            if (original === promoted) {
                promoted = null
                if (retained) {
                    retained = false
                    queuedBytes -= before - original.remaining
                    metrics.staged(queued())
                    if (metrics.waiting) lock.notifyAll()
                }
            }
            val previous = budget.limit
            budget.wrote(n + BluetoothProtocol.RECORD_OVERHEAD, elapsed, original.kind == Kind.DATA, start)
            // A DNS cap may also have expired during a segment write.
            if (metrics.waiting && (budget.limit > previous ||
                    queuedBytes + metrics.waitingBytes <= admissionLimit(finish))) lock.notifyAll()
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            queries?.clear()
            recentSyn.clear()
            queue.clear()
            queuedPackets = 0
            queuedBytes = 0
            reservedBytes = 0
            active = null
            promoted = null
            retained = false
            metrics.cancelWait()
            lock.notifyAll()
        }
    }
}
