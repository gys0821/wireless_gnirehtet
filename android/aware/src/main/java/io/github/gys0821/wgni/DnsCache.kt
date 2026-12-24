package io.github.gys0821.wgni

import android.os.SystemClock
import io.github.gys0821.wgni.CodedDnsQueries.Companion.questionEnd
import io.github.gys0821.wgni.CodedDnsQueries.Companion.skipName
import java.io.Closeable
import java.net.InetAddress

// Lightweight B-side IPv4 UDP/53 DNS cache and in-flight duplicate query coalescer.
// Only ordinary recursive queries and option-free EDNS0 are eligible. Keep
// questions and responses in memory for the lifetime of this LE Coded link.
internal class DnsCache(
    servers: List<InetAddress>,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) : Closeable {
    internal sealed class QueryAction {
        object Forward : QueryAction()
        object Coalesced : QueryAction()
        class Cached(val packet: ByteArray, val negative: Boolean = false) : QueryAction()
    }

    private data class DnsKey(val serverIp: Int, val question: String, val cd: Boolean)

    private data class Waiter(val clientIp: Int, val clientPort: Int, val serverIp: Int, val txId: Int)

    private data class Query(val key: DnsKey, val waiter: Waiter, val ednsLimit: Int)
    private data class Timing(val rttMs: Long, val at: Long)

    private class CacheEntry(
        val payload: ByteArray, val ednsLimit: Int, val expiresAt: Long, val ttlOffsets: List<Int>,
        val negative: Boolean = false
    )

    private data class Pending(var requestedAt: Long, var sentAt: Long? = null, var mayCopy: Boolean = true) {
        fun expired(now: Long) = now - maxOf(requestedAt, sentAt ?: requestedAt) >= IN_FLIGHT_EXPIRE_MS
    }

    private class InFlight(val started: Long, val ednsLimit: Int, first: Waiter) {
        var queued: Waiter? = first
        var sentAt: Long? = null
        var retried = false
        val waiters = linkedMapOf(first to Pending(started))
    }

    private val addresses = resolverIps(servers)

    // Bounded LRU cache (access-order LinkedHashMap).
    private val cache = object : LinkedHashMap<DnsKey, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DnsKey, CacheEntry>?): Boolean =
            size > MAX_ENTRIES
    }

    private val inFlight = LinkedHashMap<DnsKey, InFlight>()
    private val timings = mutableMapOf<Int, Timing>() // At most one per configured resolver.
    private val earlyRetries = mutableMapOf<Int, Long>()
    // The first answer can beat the retry's write callback. Keep accounting
    // separate from the flight so only completed local writes are counted.
    private val queuedRetries = linkedSetOf<Query>()
    // Replies do not echo the client's advertised EDNS size. After tuple
    // reassignment, bypass ambiguous transactions for one response lifetime.
    private val retired = linkedMapOf<Pair<Waiter, DnsKey>, Long>()
    private var nextIpId = 1
    private var closed = false

    @Volatile var hits = 0L
        private set
    @Volatile var coalesced = 0L
        private set
    @Volatile var reforwarded = 0L
        private set
    @Volatile var negativeHits = 0L
        private set

    // Scheduling can also help a query with EDNS options we must never coalesce.
    fun isQuery(packet: ByteArray, size: Int) = queryEnd(packet, size) != null

    fun isReply(packet: ByteArray, size: Int) = isDnsUdp(packet, size, reply = true) &&
        packet[30] < 0 && packIp(packet, 12) in addresses

    private fun queryEnd(packet: ByteArray, size: Int): Int? {
        if (!isDnsUdp(packet, size, reply = false) || packIp(packet, 16) !in addresses ||
            word(packet, 30) and 0xf800 != 0 || word(packet, 32) != 1) return null
        return questionEnd(packet, size)
    }

    // An earlier answer may win the race with the writer. A late callback
    // must not create an entry or arm a retry for a different waiter.
    fun sent(packet: ByteArray, size: Int) {
        if (!isDnsUdp(packet, size, reply = false) || packIp(packet, 16) !in addresses) return
        val query = parseQuery(packet, size) ?: return
        val (key, waiter, ednsLimit) = query
        synchronized(this) {
            if (queuedRetries.remove(query)) reforwarded++
            val flight = inFlight[key] ?: return
            if (flight.queued != waiter || flight.ednsLimit != ednsLimit) return
            val now = clock()
            flight.waiters.getValue(waiter).sentAt = now
            flight.sentAt = now
            flight.queued = null
        }
    }

    private fun allowRetry(server: Int, flight: InFlight, now: Long): Boolean {
        if (flight.queued != null) return false
        val elapsed = now - (flight.sentAt ?: return false)
        if (elapsed >= MAX_RETRY_MS) return true
        if (flight.retried) return false
        val sample = timings[server]
        if (sample != null && now - sample.at < IN_FLIGHT_EXPIRE_MS) {
            return elapsed >= (sample.rttMs * 2).coerceIn(MIN_RETRY_MS, MAX_RETRY_MS)
        }
        // Without a recent RTT, advance only one first retry per resolver
        // per six seconds. Spend nothing on early duplicates or normal retries.
        // A five-second Android retry can fall just short of four seconds
        // on the wire after a slow first write. Accept only that small margin
        // on an actual request. Never queue a timer or another producer.
        if (elapsed < COLD_RETRY_MS &&
            (elapsed < COLD_RETRY_MS - RETRY_MARGIN_MS || now - flight.started < FIRST_REQUERY_MS)) return false
        val previous = earlyRetries[server]
        if (previous != null && now - previous < MAX_RETRY_MS) return false
        earlyRetries[server] = now
        return true
    }

    fun onQuery(packet: ByteArray, size: Int): QueryAction {
        if (!isDnsUdp(packet, size, reply = false) || packet[30] < 0 ||
            packIp(packet, 16) !in addresses) return QueryAction.Forward
        val query = parseQuery(packet, size)
        return acceptQuery(query?.waiter ?: queryWaiter(packet), query, MAX_WAITERS)
    }

    private fun acceptQuery(waiter: Waiter, query: Query?, capacity: Int): QueryAction {
        return synchronized(this) {
            if (closed) return@synchronized QueryAction.Forward
            val now = clock()
            // Even an uncacheable query or local cache hit owns its tuple.
            // Retire any old association before returning on either path.
            pruneInFlight(now, waiter, query)
            if (query == null) return@synchronized QueryAction.Forward
            val key = query.key
            val ednsLimit = query.ednsLimit

            val cached = cache[key]
            if (cached != null) {
                if (now >= cached.expiresAt) {
                    cache.remove(key)
                } else if (cached.ednsLimit == ednsLimit) {
                    hits++
                    if (cached.negative) negativeHits++
                    val remaining = ((cached.expiresAt - now) / 1_000L).toInt()
                    return@synchronized QueryAction.Cached(
                        synthesize(waiter, cached.payload, nextIpId++, cached.ttlOffsets, remaining),
                        cached.negative
                    )
                }
            }

            if (retired.isNotEmpty() && (waiter to key) in retired) return@synchronized QueryAction.Forward
            val existing = inFlight[key]
            if (existing != null) {
                if (existing.ednsLimit != ednsLimit) return@synchronized QueryAction.Forward
                // A retry can cross the original request's 30-second deadline.
                // Expire stale callers independently of newer ones on this flight.
                existing.waiters.entries.removeAll { (id, pending) ->
                    id != existing.queued && pending.expired(now)
                }
                if (existing.waiters.size >= capacity && waiter !in existing.waiters) {
                    return@synchronized QueryAction.Forward
                }
                existing.waiters.getOrPut(waiter) { Pending(now) }.requestedAt = now
                // Only a real retry from Android can go upstream. Never add a
                // second copy behind an unsent query on a congested CoC.
                if (allowRetry(key.serverIp, existing, now)) {
                    existing.queued = waiter
                    existing.retried = true
                    if (queuedRetries.size >= MAX_IN_FLIGHT) queuedRetries.remove(queuedRetries.first())
                    queuedRetries.add(query)
                    return@synchronized QueryAction.Forward
                }
                coalesced++
                return@synchronized QueryAction.Coalesced
            }

            if (capacity > 0 && inFlight.size < MAX_IN_FLIGHT) {
                inFlight[key] = InFlight(now, ednsLimit, waiter)
            }
            QueryAction.Forward
        }
    }

    fun onReply(packet: ByteArray, size: Int) = acceptReply(packet, size, moved = false)

    private fun acceptReply(packet: ByteArray, size: Int, moved: Boolean): List<ByteArray> {
        if (!isReply(packet, size)) return emptyList()
        val srcIp = packIp(packet, 12)

        val flags = word(packet, 30)
        // Standard response: QR=1, OPCODE=0; single question.
        if ((flags and 0xf800) != 0x8000) return emptyList()
        if (word(packet, 32) != 1) return emptyList()

        val end = questionEnd(packet, size) ?: return emptyList()
        val key = keyFor(srcIp, packet, end, flags)
        val incoming = Waiter(
            clientIp = packIp(packet, 16),
            clientPort = word(packet, 22),
            serverIp = srcIp,
            txId = word(packet, 28)
        )
        return synchronized(this) {
            if (closed) return@synchronized emptyList()
            val flight = inFlight[key] ?: return@synchronized emptyList()
            val now = clock()
            // A response may beat its own local write callback. An expired
            // earlier transaction must not consume a still-pending retry.
            if (incoming != flight.queued) {
                val written = flight.waiters[incoming]?.sentAt ?: return@synchronized emptyList()
                if (now - written >= IN_FLIGHT_EXPIRE_MS) return@synchronized emptyList()
            }
            inFlight.remove(key)
            if (size - 28 > maxOf(CLASSIC_DNS_MAX, flight.ednsLimit)) return@synchronized emptyList()
            // Ignore ambiguous RTTs after retransmission, errors and truncation.
            // Smooth each resolver independently and forget stale observations.
            val sent = flight.sentAt
            if (!moved && sent != null && !flight.retried && (flags and 0x020f == 0 || flags and 0x020f == 3)) {
                val elapsed = now - sent
                val old = timings[srcIp]?.takeIf { now - it.at < IN_FLIGHT_EXPIRE_MS }
                timings[srcIp] = Timing(if (old == null) elapsed else (3 * old.rttMs + elapsed) / 4, now)
            }
            val dnsPayload = packet.copyOfRange(28, size)
            if (!moved && flags and 0x0200 == 0 && size <= MAX_CACHED_PACKET) {
                val entry = when {
                    word(packet, 34) == 0 -> negativeEntry(packet, end, size, dnsPayload, flight.ednsLimit, now)
                    flags and 0x0f == 0 -> cacheEntry(packet, end, size, dnsPayload, flight.ednsLimit, now)
                    else -> null
                }
                if (entry != null) cache[key] = entry
            }
            val extras = ArrayList<ByteArray>(flight.waiters.size)
            for ((waiter, pending) in flight.waiters) {
                if (waiter != incoming && !pending.expired(now)) {
                    extras.add(synthesize(waiter, dnsPayload, nextIpId++))
                }
            }
            extras
        }
    }

    // Only a verified live move can carry waiters. Keep the original deadlines,
    // with no cached payloads, retry state, or references to the old transfer.
    internal class PendingReplies private constructor(private val clock: () -> Long) : Closeable {
        private class Group(val key: DnsKey, val limit: Int, val waiters: MutableMap<Waiter, Pending>)
        private val groups = ArrayList<Group>()
        private var nextIpId = 1

        companion object {
            // Both producers are frozen and the old receiver has finished the
            // agreed bytes. A cancelled candidate must leave the source intact.
            fun snapshot(cache: DnsCache?, previous: PendingReplies?, servers: List<InetAddress>?): PendingReplies? {
                val clock = cache?.clock ?: previous?.clock ?: return null
                val copy = PendingReplies(clock)
                val allowed = servers?.let(::resolverIps)
                val now = clock()
                fun save(key: DnsKey, limit: Int, waiters: Map<Waiter, Pending>) {
                    if (waiters.size < 2 || copy.groups.size >= MAX_IN_FLIGHT ||
                        (allowed != null && key.serverIp !in allowed)) return
                    val live = waiters.filterValues { !it.expired(now) }
                    if (live.size < 2 || live.values.none { it.mayCopy } || live.values.none { it.sentAt != null }) return
                    copy.groups.add(Group(key, limit, live.mapValuesTo(LinkedHashMap()) { it.value.copy() }))
                }
                if (cache != null) synchronized(cache) {
                    for ((key, flight) in cache.inFlight) {
                        if (flight.queued == null) save(key, flight.ednsLimit, flight.waiters)
                    }
                }
                if (previous != null) synchronized(previous) {
                    for (group in previous.groups) save(group.key, group.limit, group.waiters)
                }
                return copy.takeIf { it.groups.isNotEmpty() }
            }
        }

        // Serialize reassignment with reply matching on both links. The new
        // request owns its tuple, but an identical retry of a sent request
        // remains evidence for the other old callers until its original expiry.
        @JvmOverloads @Synchronized fun onQuery(
            packet: ByteArray, size: Int, cache: DnsCache? = null
        ): QueryAction {
            if (groups.isEmpty()) return cache?.onQuery(packet, size) ?: QueryAction.Forward
            if (!isDnsUdp(packet, size, reply = false) || packet[30] < 0) return QueryAction.Forward
            val query = parseQuery(packet, size)
            val waiter = query?.waiter ?: queryWaiter(packet)
            for (group in groups) {
                val previous = group.waiters[waiter] ?: continue
                if (previous.sentAt != null && query != null &&
                    group.key == query.key && group.limit == query.ednsLimit) {
                    previous.mayCopy = false
                } else {
                    if (previous.sentAt != null && !previous.expired(clock())) cache?.retire(waiter, group.key)
                    group.waiters.remove(waiter)
                }
            }
            prune()
            if (cache == null || waiter.serverIp !in cache.addresses) return QueryAction.Forward
            // Successive moves must not multiply fan-out. Forward overflow
            // queries normally instead of coalescing more than 16 callers.
            var capacity = MAX_WAITERS
            for (group in groups) {
                if (group.key == query?.key) capacity -= group.waiters.values.count { it.mayCopy }
            }
            return cache.acceptQuery(waiter, query, capacity)
        }

        @JvmOverloads @Synchronized fun onReply(
            packet: ByteArray, size: Int, cache: DnsCache? = null
        ): List<ByteArray> {
            val callers = match(packet, size)
            // A retransmission can belong to a new LE group as well. Consume
            // both, without caching a possibly old answer or measuring its RTT.
            val current = cache?.acceptReply(packet, size, moved = callers != null).orEmpty()
            if (callers.isNullOrEmpty()) return current
            for (copy in current) {
                callers.remove(Waiter(packIp(copy, 16), word(copy, 22), packIp(copy, 12), word(copy, 28)))
            }
            val payload = packet.copyOfRange(28, size)
            return current + callers.map { synthesize(it, payload, nextIpId++) }
        }

        private fun match(packet: ByteArray, size: Int): MutableSet<Waiter>? {
            if (groups.isEmpty() || !isDnsUdp(packet, size, reply = true)) return null
            val flags = word(packet, 30)
            if (flags and 0xf800 != 0x8000 || word(packet, 32) != 1) return null
            val end = questionEnd(packet, size) ?: return null
            val key = keyFor(packIp(packet, 12), packet, end, flags)
            val incoming = Waiter(packIp(packet, 16), word(packet, 22), key.serverIp, word(packet, 28))
            val now = clock()
            var callers: MutableSet<Waiter>? = null
            val it = groups.iterator()
            while (it.hasNext()) {
                val group = it.next()
                if (group.key != key) continue
                val sent = group.waiters[incoming]?.sentAt ?: continue
                if (now - sent >= IN_FLIGHT_EXPIRE_MS || size - 28 > maxOf(CLASSIC_DNS_MAX, group.limit) ||
                    !compatibleReply(packet, end, size, group.limit)) continue
                it.remove()
                if (callers == null) callers = linkedSetOf()
                for ((waiter, pending) in group.waiters) {
                    if (waiter != incoming && pending.mayCopy && !pending.expired(now)) callers.add(waiter)
                }
            }
            return callers
        }

        @Synchronized fun prune() {
            if (groups.isEmpty()) return
            val now = clock()
            groups.removeAll { group ->
                group.waiters.values.removeAll { it.expired(now) }
                group.waiters.size < 2 || group.waiters.values.none { it.mayCopy } ||
                    group.waiters.values.none { it.sentAt != null }
            }
        }

        @Synchronized override fun close() = groups.clear()

        // An EDNS server may omit OPT or advertise its own receive limit.
        // Reject unsolicited OPT and options that the original simple query
        // did not negotiate. Never consume the match on a malformed reply.
        private fun compatibleReply(packet: ByteArray, start: Int, end: Int, limit: Int): Boolean {
            val additional = word(packet, 38)
            val count = word(packet, 34) + word(packet, 36) + additional
            var pos = start
            for (index in 0 until count) {
                val name = pos
                pos = skipName(packet, pos, end) ?: return false
                if (pos + 10 > end) return false
                if (word(packet, pos) == 41) {
                    return limit != NO_EDNS && additional > 0 && index == count - 1 &&
                        basicEdnsLimit(packet, name, end) != null
                }
                pos += 10 + word(packet, pos + 8)
                if (pos > end) return false
            }
            return pos == end
        }
    }

    @Synchronized private fun retire(waiter: Waiter, key: DnsKey) {
        if (closed) return
        if (retired.size >= MAX_IN_FLIGHT) retired.remove(retired.keys.first())
        retired[waiter to key] = clock()
    }

    private fun pruneInFlight(now: Long, waiter: Waiter, query: Query?) {
        if (retired.isNotEmpty()) retired.values.removeAll { now - it >= IN_FLIGHT_EXPIRE_MS }
        val it = inFlight.entries.iterator()
        while (it.hasNext()) {
            val (key, flight) = it.next()
            val sent = flight.sentAt
            if (flight.queued == null && sent != null && now - sent >= IN_FLIGHT_EXPIRE_MS) {
                it.remove()
                continue
            }
            if (query != null && key == query.key && flight.ednsLimit == query.ednsLimit) continue
            val old = flight.waiters.remove(waiter) ?: continue
            if (waiter == flight.queued || old.sentAt != null && !old.expired(now)) retire(waiter, key)
            if (waiter == flight.queued) flight.queued = null
            // The latest retry may have owned this tuple. Restore the last
            // surviving write time or let the next caller become the leader.
            if (old.sentAt != null) {
                flight.sentAt = flight.waiters.values.mapNotNull { it.sentAt }.maxOrNull()
            }
            val latest = flight.sentAt
            if (flight.queued == null && (latest == null || now - latest >= IN_FLIGHT_EXPIRE_MS)) it.remove()
        }
    }

    @Synchronized override fun close() {
        closed = true
        cache.clear()
        inFlight.clear()
        timings.clear()
        earlyRetries.clear()
        queuedRetries.clear()
        retired.clear()
    }

    private companion object {
        const val MAX_ENTRIES = 512
        const val MAX_IN_FLIGHT = 128
        const val MAX_WAITERS = 16
        const val MIN_RETRY_MS = 3_000L
        const val COLD_RETRY_MS = 4_000L
        const val RETRY_MARGIN_MS = 200L
        const val FIRST_REQUERY_MS = 5_000L
        const val MAX_RETRY_MS = 6_000L
        const val IN_FLIGHT_EXPIRE_MS = 30_000L
        const val MAX_TTL_S = 300
        const val MAX_NEGATIVE_TTL_S = 30
        const val CLASSIC_DNS_MAX = 512
        const val NO_EDNS = -1
        const val MAX_CACHED_PACKET = 1500

        fun resolverIps(servers: List<InetAddress>) = servers.mapNotNull { addr ->
            addr.address.takeIf { it.size == 4 }?.let(::packIp)
        }.toHashSet()

        fun synthesize(
            waiter: Waiter, dnsPayload: ByteArray, ipId: Int, ttlOffsets: List<Int> = emptyList(), remainingTtl: Int = 0
        ): ByteArray {
            val total = 28 + dnsPayload.size
            val udpLen = 8 + dnsPayload.size
            val out = ByteArray(total)

            // IPv4 header
            out[0] = 0x45
            putWord(out, 2, total)
            putWord(out, 4, ipId)
            out[8] = 64
            out[9] = 17
            putIp(out, 12, waiter.serverIp)
            putIp(out, 16, waiter.clientIp)
            putWord(out, 10, checksum(out, 0, 20))

            // UDP header
            putWord(out, 20, 53)
            putWord(out, 22, waiter.clientPort)
            putWord(out, 24, udpLen)

            // DNS payload with caller's transaction ID
            dnsPayload.copyInto(out, 28)
            putWord(out, 28, waiter.txId)
            // Reuse the entire answer only until the first record expires.
            for (offset in ttlOffsets) {
                putWord(out, offset, 0)
                putWord(out, offset + 2, remainingTtl)
            }

            // UDP checksum (IPv4 pseudo-header + UDP header + payload)
            val udpSum = checksum(out, 12, total, 17 + udpLen)
            putWord(out, 26, if (udpSum == 0) 0xffff else udpSum)
            return out
        }

        fun isDnsUdp(packet: ByteArray, size: Int, reply: Boolean): Boolean {
            if (size !in 40..packet.size || packet[0] != 0x45.toByte() || packet[9] != 17.toByte()) return false
            if (word(packet, 2) != size || (word(packet, 6) and 0xbfff) != 0) return false
            if (word(packet, 24) != size - 20) return false
            return word(packet, if (reply) 20 else 22) == 53
        }

        fun parseQuery(packet: ByteArray, size: Int): Query? {
            if (word(packet, 32) != 1) return null
            val end = questionEnd(packet, size) ?: return null
            val dstIp = packIp(packet, 16)
            val flags = word(packet, 30)
            // RD, optionally CD. Forward requests with other flags or EDNS options unchanged.
            if (flags != 0x0100 && flags != 0x0110) return null
            if (word(packet, 34) != 0 || word(packet, 36) != 0) return null
            val ednsLimit = when (word(packet, 38)) {
                0 -> if (end == size) NO_EDNS else return null
                1 -> basicEdnsLimit(packet, end, size) ?: return null
                else -> return null
            }
            val key = keyFor(dstIp, packet, end, flags)
            return Query(key, queryWaiter(packet), ednsLimit)
        }

        fun queryWaiter(packet: ByteArray) =
            Waiter(packIp(packet, 12), word(packet, 20), packIp(packet, 16), word(packet, 28))

        // One byte per character keeps label boundaries, exact case (including
        // randomized case), QTYPE and QCLASS intact when the TUN buffer is reused.
        fun keyFor(serverIp: Int, packet: ByteArray, end: Int, flags: Int) =
            DnsKey(serverIp, String(packet, 40, end - 40, Charsets.ISO_8859_1), (flags and 0x10) != 0)

        // A single root OPT record with extended RCODE, version, flags and RDLEN all zero.
        fun basicEdnsLimit(packet: ByteArray, start: Int, end: Int): Int? {
            if (start + 11 != end || packet[start] != 0.toByte() || word(packet, start + 1) != 41) return null
            if (word(packet, start + 5) != 0 || word(packet, start + 7) != 0 || word(packet, start + 9) != 0) return null
            // Match the original advertised value exactly, including zero.
            // Apply the protocol's 512-byte floor only when sizing replies.
            return word(packet, start + 3)
        }

        // RFC 2308: only a bare IN NXDOMAIN or NODATA with one authority
        // SOA and (optionally) a simple negotiated OPT. Keep the exact key,
        // even for NXDOMAIN. Never infer the result for other names or types.
        fun negativeEntry(
            packet: ByteArray, start: Int, end: Int, payload: ByteArray, ednsLimit: Int, now: Long
        ): CacheEntry? {
            val flags = word(packet, 30)
            val rcode = flags and 0x0f
            if ((rcode != 0 && rcode != 3) || flags and 0x0140 != 0x0100 ||
                flags and 0x0480 == 0 || word(packet, start - 2) != 1 || word(packet, 36) != 1) return null

            // Only follow pointers to known label boundaries of completed
            // names. At most four names exist here and the packet is capped.
            val labels = BooleanArray(end)
            val owner = ByteArray(255)
            fun readName(from: Int, limit: Int, zone: Boolean = false): Int? {
                var pos = from
                var expanded = 0
                var resume = -1
                while (pos < limit) {
                    val len = packet[pos].toInt() and 0xff
                    labels[pos] = true
                    if (len and 0xc0 == 0xc0) {
                        if (pos + 2 > limit) return null
                        val target = 28 + (word(packet, pos) and 0x3fff)
                        if (target !in 40 until from || !labels[target]) return null
                        if (resume < 0) resume = pos + 2
                        pos = target
                        continue
                    }
                    if (len > 63 || pos + 1 + len > limit || expanded + 1 + len > 255) return null
                    if (zone) packet.copyInto(owner, expanded, pos, pos + 1 + len)
                    pos += 1 + len
                    expanded += 1 + len
                    if (len == 0) {
                        if (zone) {
                            val suffix = start - 4 - expanded
                            if (suffix < 40 || !labels[suffix]) return null
                            for (i in 0 until expanded) if (owner[i] != packet[suffix + i]) return null
                        }
                        return if (resume < 0) pos else resume
                    }
                }
                return null
            }

            if (readName(40, start - 4) != start - 4) return null
            val rr = readName(start, end, zone = true) ?: return null
            if (rr + 10 > end || word(packet, rr) != 6 || word(packet, rr + 2) != 1) return null
            val data = rr + 10
            val dataEnd = data + word(packet, rr + 8)
            if (dataEnd > end) return null
            // MNAME, RNAME, then SERIAL, REFRESH, RETRY, EXPIRE, MINIMUM.
            val numbers = dataEnd - 20
            val rname = readName(data, numbers) ?: return null
            if (readName(rname, numbers) != numbers) return null
            when (word(packet, 38)) {
                0 -> if (dataEnd != end) return null
                1 -> if (ednsLimit == NO_EDNS || basicEdnsLimit(packet, dataEnd, end) == null) return null
                else -> return null
            }
            val ttl = minOf(MAX_NEGATIVE_TTL_S, readTtl(packet, rr + 4), readTtl(packet, dataEnd - 4))
            if (ttl <= 0) return null
            // Age only the SOA RR TTL, leaving MINIMUM and OPT untouched.
            return CacheEntry(payload, ednsLimit, now + ttl * 1_000L, listOf(rr + 4), negative = true)
        }

        // Cache only complete positive answers. Include authority and additional
        // records when bounding the lifetime, and never age OPT's flag bytes.
        fun cacheEntry(
            packet: ByteArray, start: Int, end: Int, payload: ByteArray, ednsLimit: Int, now: Long
        ): CacheEntry? {
            val answers = word(packet, 34)
            if (answers == 0) return null
            val additional = word(packet, 38)
            val count = answers + word(packet, 36) + additional
            val offsets = mutableListOf<Int>()
            var pos = start
            var minTtl = MAX_TTL_S
            var answered = false
            for (i in 0 until count) {
                val name = pos
                pos = skipName(packet, pos, end) ?: return null
                if (pos + 10 > end) return null
                val type = word(packet, pos)
                if (type == 41) {
                    if (ednsLimit == NO_EDNS || additional == 0 || i != count - 1) return null
                    if (basicEdnsLimit(packet, name, end) == null) return null
                    pos = end
                    break
                }
                if (i < answers && type == word(packet, start - 4) && word(packet, pos + 2) == word(packet, start - 2)) {
                    answered = true
                }
                val ttl = readTtl(packet, pos + 4)
                if (ttl <= 0) return null // Includes TTLs with the reserved high bit set.
                minTtl = minOf(minTtl, ttl)
                offsets.add(pos + 4)
                val length = word(packet, pos + 8)
                if ((type == 1 && length != 4) || (type == 28 && length != 16)) return null
                pos += 10 + length
                if (pos > end) return null
            }
            if (!answered || pos != end) return null
            return CacheEntry(payload, ednsLimit, now + minTtl * 1_000L, offsets)
        }

        fun readTtl(packet: ByteArray, at: Int) = (word(packet, at) shl 16) or word(packet, at + 2)

        fun word(b: ByteArray, at: Int) = ((b[at].toInt() and 0xff) shl 8) or (b[at + 1].toInt() and 0xff)

        fun putWord(b: ByteArray, at: Int, value: Int) {
            b[at] = (value ushr 8).toByte()
            b[at + 1] = value.toByte()
        }

        fun packIp(b: ByteArray, at: Int = 0): Int =
            ((b[at].toInt() and 0xff) shl 24) or
                ((b[at + 1].toInt() and 0xff) shl 16) or
                ((b[at + 2].toInt() and 0xff) shl 8) or
                (b[at + 3].toInt() and 0xff)

        fun putIp(b: ByteArray, at: Int, ip: Int) {
            b[at] = (ip ushr 24).toByte()
            b[at + 1] = (ip ushr 16).toByte()
            b[at + 2] = (ip ushr 8).toByte()
            b[at + 3] = ip.toByte()
        }

        fun checksum(b: ByteArray, start: Int, end: Int, seed: Int = 0): Int {
            var sum = seed.toLong()
            var i = start
            while (i + 1 < end) {
                sum += word(b, i)
                i += 2
            }
            if (i < end) sum += (b[i].toInt() and 0xff) shl 8
            while (sum > 0xffff) sum = (sum and 0xffffL) + (sum ushr 16)
            return sum.toInt() xor 0xffff
        }
    }
}
