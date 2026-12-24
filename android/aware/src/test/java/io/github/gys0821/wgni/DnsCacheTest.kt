package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class DnsCacheTest {
    private val primary = InetAddress.getByName("1.1.1.1")
    private val secondary = InetAddress.getByName("1.0.0.1")
    private val other = InetAddress.getByName("8.8.8.8")
    private val client = InetAddress.getByName("10.0.0.2")
    private var now = 1_000L

    private fun newCache() = DnsCache(listOf(primary, secondary)) { now }

    private fun encodeName(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (label in name.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        return out.toByteArray()
    }

    private fun udpIpv4(src: InetAddress, dst: InetAddress, srcPort: Int, dstPort: Int, payload: ByteArray): ByteArray {
        val total = 28 + payload.size
        val udpLen = 8 + payload.size
        val out = ByteArray(total)
        val buf = ByteBuffer.wrap(out)
        buf.put(0x45).put(0).putShort(total.toShort()).putShort(1).putShort(0).put(64).put(17).putShort(0)
        buf.put(src.address).put(dst.address)
        buf.putShort(srcPort.toShort()).putShort(dstPort.toShort()).putShort(udpLen.toShort()).putShort(0)
        buf.put(payload)
        buf.putShort(10, ipChecksum(out, 0, 20).toShort())
        val udpSum = udpChecksum(out)
        buf.putShort(26, (if (udpSum == 0) 0xffff else udpSum).toShort())
        return out
    }

    private fun query(
        name: String,
        qtype: Int = 1,
        txId: Int = 0x1234,
        clientPort: Int = 51000,
        server: InetAddress = primary,
        edns: Boolean = false,
        cd: Boolean = false
    ): ByteArray {
        val dns = ByteArrayOutputStream()
        val flags = 0x0100 or if (cd) 0x0010 else 0
        dns.write(byteArrayOf(
            (txId ushr 8).toByte(), txId.toByte(),
            (flags ushr 8).toByte(), flags.toByte(),
            0, 1, 0, 0, 0, 0, 0, if (edns) 1 else 0
        ))
        dns.write(encodeName(name))
        dns.write(byteArrayOf((qtype ushr 8).toByte(), qtype.toByte(), 0, 1))
        if (edns) {
            // Minimal OPT RR (root name 0, type 41, class 1232, ttl 0, rdlen 0)
            dns.write(byteArrayOf(0, 0, 41, 0x04, 0xd0.toByte(), 0, 0, 0, 0, 0, 0))
        }
        return udpIpv4(client, server, clientPort, 53, dns.toByteArray())
    }

    private fun reply(
        name: String,
        qtype: Int = 1,
        txId: Int = 0x1234,
        clientPort: Int = 51000,
        server: InetAddress = primary,
        rcode: Int = 0,
        ttl: Int = 120,
        tc: Boolean = false,
        cd: Boolean = false,
        extraPad: Int = 0,
        secondTtl: Int? = null,
        edns: Boolean = false
    ): ByteArray {
        val dns = ByteArrayOutputStream()
        val flags = 0x8180 or (if (tc) 0x0200 else 0) or (if (cd) 0x0010 else 0) or (rcode and 0x0f)
        val ttls = if (rcode == 0) listOfNotNull(ttl, secondTtl) else emptyList()
        dns.write(byteArrayOf(
            (txId ushr 8).toByte(), txId.toByte(),
            (flags ushr 8).toByte(), flags.toByte(),
            0, 1, 0, ttls.size.toByte(), 0, 0, 0, if (edns) 1 else 0
        ))
        dns.write(encodeName(name))
        dns.write(byteArrayOf((qtype ushr 8).toByte(), qtype.toByte(), 0, 1))
        for (recordTtl in ttls) {
            // Pointer to question name at offset 12 (0xc00c)
            val rdLen = 4 + extraPad
            dns.write(byteArrayOf(
                0xc0.toByte(), 0x0c,
                (qtype ushr 8).toByte(), qtype.toByte(),
                0, 1,
                (recordTtl ushr 24).toByte(), (recordTtl ushr 16).toByte(),
                (recordTtl ushr 8).toByte(), recordTtl.toByte(),
                (rdLen ushr 8).toByte(), rdLen.toByte(),
                93, 184.toByte(), 216.toByte(), 34
            ))
            if (extraPad > 0) dns.write(ByteArray(extraPad) { 0x42 })
        }
        if (edns) dns.write(byteArrayOf(0, 0, 41, 0x04, 0xd0.toByte(), 0, 0, 0, 0, 0, 0))
        return udpIpv4(server, client, 53, clientPort, dns.toByteArray())
    }

    // Query name: missing.test, zone: test. Both names in SOA RDATA use
    // pointers, one to the question suffix and one to the SOA owner.
    private fun negativeReply(
        rcode: Int = 3, ttl: Int = 120, minimum: Int = 12, edns: Boolean = false, cd: Boolean = false
    ): ByteArray {
        val dns = ByteBuffer.allocate(256)
        val flags = 0x8180 or rcode or (if (cd) 0x10 else 0)
        dns.putShort(0x1234).putShort(flags.toShort()).putShort(1).putShort(0).putShort(1)
            .putShort(if (edns) 1 else 0).put(encodeName("missing.test")).putShort(1).putShort(1)
        val owner = dns.position()
        dns.putShort(0xc014.toShort()).putShort(6).putShort(1).putInt(ttl).putShort(33)
            .put(2).put("ns".toByteArray()).putShort(0xc014.toShort())
            .put(5).put("admin".toByteArray()).putShort((0xc000 or owner).toShort())
            .putInt(1).putInt(2).putInt(3).putInt(4).putInt(minimum)
        if (edns) dns.put(0).putShort(41).putShort(4096).putInt(0).putShort(0)
        return udpIpv4(primary, client, 53, 51000, dns.array().copyOf(dns.position()))
    }

    private fun ipChecksum(b: ByteArray, start: Int, end: Int): Int {
        var sum = 0
        var i = start
        while (i + 1 < end) {
            sum += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
            i += 2
        }
        if (i < end) sum += (b[i].toInt() and 0xff) shl 8
        while (sum > 0xffff) sum = (sum and 0xffff) + (sum ushr 16)
        return sum xor 0xffff
    }

    private fun udpChecksum(packet: ByteArray): Int {
        val udpLen = packet.size - 20
        val pseudo = ByteBuffer.allocate(12 + udpLen)
            .put(packet, 12, 8).put(0).put(17).putShort(udpLen.toShort())
            .put(packet, 20, udpLen)
            .array()
        return ipChecksum(pseudo, 0, pseudo.size)
    }

    private fun word(b: ByteArray, at: Int) = ((b[at].toInt() and 0xff) shl 8) or (b[at + 1].toInt() and 0xff)

    @Test fun cachesValidReplyWithAgedTtlsAndValidChecksums() {
        val cache = newCache()
        val q1 = query("Example.COM", txId = 0x1111, clientPort = 50001)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q1, q1.size))

        val r1 = reply("Example.COM", txId = 0x1111, clientPort = 50001, ttl = 120, secondTtl = 10)
        assertTrue(cache.onReply(r1, r1.size).isEmpty())

        now += 9_000
        val q2 = query("Example.COM", txId = 0x2222, clientPort = 50002)
        val hit = cache.onQuery(q2, q2.size) as DnsCache.QueryAction.Cached
        assertEquals(1L, cache.hits)
        val out = hit.packet
        assertEquals(0, ipChecksum(out, 0, 20))
        assertEquals(0, udpChecksum(out))
        assertArrayEquals(primary.address, out.copyOfRange(12, 16))
        assertArrayEquals(client.address, out.copyOfRange(16, 20))
        assertEquals(53, word(out, 20))
        assertEquals(50002, word(out, 22))
        assertEquals(0x2222, word(out, 28))

        // Both records expire with the shorter TTL. Each A record is 16 bytes.
        assertEquals(1, ByteBuffer.wrap(out).getInt(out.size - 26))
        assertEquals(1, ByteBuffer.wrap(out).getInt(out.size - 10))
        now += 1_000
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q2, q2.size))
    }

    @Test fun coalescesInFlightDuplicatesAndFansOutReplies() {
        val cache = newCache()
        val q1 = query("api.example.org", txId = 0x0001, clientPort = 52001, server = primary)
        val q2 = query("api.example.org", txId = 0x0002, clientPort = 52002)

        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q1, q1.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q2, q2.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q2, q2.size))
        assertEquals(2L, cache.coalesced)

        val r1 = reply("api.example.org", txId = 0x0001, clientPort = 52001, server = primary, ttl = 600)
        val extras = cache.onReply(r1, r1.size)
        // Only one extra reply for the repeated query.
        assertEquals(1, extras.size)
        val synth = extras.single()
        assertEquals(0, ipChecksum(synth, 0, 20))
        assertEquals(0, udpChecksum(synth))
        assertArrayEquals(primary.address, synth.copyOfRange(12, 16))
        assertEquals(52002, word(synth, 22))
        assertEquals(0x0002, word(synth, 28))

        // High TTL (600s) clamped to 300s max.
        now += 299_000
        assertTrue(cache.onQuery(q2, q2.size) is DnsCache.QueryAction.Cached)
        now += 1_000
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q2, q2.size))
    }

    private fun pendingQueries(written: Boolean = true, edns: Boolean = false): DnsCache {
        val cache = newCache()
        val first = query("late.test", edns = edns)
        val second = query("late.test", clientPort = 51001, txId = 2, edns = edns)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(first, first.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(second, second.size))
        if (written) cache.sent(first, first.size)
        return cache
    }

    @Test fun movesOnlyWrittenGroupsForTheSameResolverAndKeepsTheOriginalExpiry() {
        val cache = pendingQueries()
        fun copy(source: DnsCache, server: InetAddress = primary) =
            DnsCache.PendingReplies.snapshot(source, null, listOf(server))
        assertNull(copy(pendingQueries(written = false)))
        assertNull(copy(cache, secondary))
        now += 20_000
        val pending = requireNotNull(copy(cache))
        cache.close()
        now += 9_999
        val next = requireNotNull(DnsCache.PendingReplies.snapshot(null, pending, listOf(primary)))
        pending.close()
        val r = reply("late.test")
        now++
        assertTrue(next.onReply(r, r.size).isEmpty())
        next.prune()
        assertNull(DnsCache.PendingReplies.snapshot(null, next, listOf(primary)))
    }

    @Test fun movedWaitersRequireTheExactSentReplyAndNeverConsumeUnrelatedAnswers() {
        val pending = requireNotNull(DnsCache.PendingReplies.snapshot(pendingQueries(), null, listOf(primary)))
        for (bad in listOf(reply("Late.test"), reply("late.test", qtype = 28), reply("late.test", cd = true),
            reply("late.test", txId = 1), reply("late.test", clientPort = 51001),
            reply("late.test", clientPort = 51001, txId = 2), reply("late.test", server = secondary),
            reply("late.test", edns = true), reply("late.test", extraPad = 512))) {
            assertTrue(pending.onReply(bad, bad.size).isEmpty())
        }
        val r = reply("late.test")
        val copy = pending.onReply(r, r.size).single()
        assertEquals(51001, word(copy, 22))
        assertEquals(2, word(copy, 28))
        assertEquals(0, ipChecksum(copy, 0, 20))
        assertEquals(0, udpChecksum(copy))
        assertTrue(pending.onReply(r, r.size).isEmpty())
    }

    @Test fun exactLeaderRetryStillMatchesOnceWithoutExtendingOldDeadlines() {
        val original = pendingQueries(edns = true)
        fun move() = requireNotNull(DnsCache.PendingReplies.snapshot(original, null, listOf(primary)))
        val live = move()
        val expires = move()
        val q = query("late.test", edns = true)
        val r = reply("late.test", edns = true)
        now += 29_999
        for (pending in listOf(live, expires)) repeat(2) {
            assertSame(DnsCache.QueryAction.Forward, pending.onQuery(q, q.size))
        }
        val copy = live.onReply(r, r.size).single()
        assertEquals(51001, word(copy, 22))
        assertEquals(2, word(copy, 28))
        assertEquals(0, udpChecksum(copy))
        assertTrue(live.onReply(r, r.size).isEmpty())
        now++
        assertTrue(expires.onReply(r, r.size).isEmpty())
    }

    @Test fun leaderTupleReuseWithDifferentQuestionOrOptionsInvalidatesTheMatch() {
        val source = pendingQueries(edns = true)
        val q = query("late.test", edns = true)
        val r = reply("late.test", edns = true)
        val changed = listOf(query("Late.test", edns = true), query("late.test", qtype = 28, edns = true),
            query("late.test", cd = true, edns = true), query("late.test"),
            q.clone().apply { this[size - 8] = 2 }, // EDNS size
            q.clone().apply { this[size - 4] = 0x80.toByte() }, // DO
            q.clone().apply { this[31] = 0x20 }, // AD
            q.clone().apply { this[size - 1] = 1 }, // unknown options
            q.clone().apply { this[41] = 'x'.code.toByte() })
        for (variant in changed) {
            val pending = requireNotNull(DnsCache.PendingReplies.snapshot(source, null, listOf(primary)))
            pending.onQuery(q, q.size)
            pending.onQuery(variant, variant.size)
            pending.onQuery(q, q.size) // Cannot resurrect an invalidated binding.
            assertTrue(pending.onReply(r, r.size).isEmpty())
        }
    }

    @Test fun retryAndNewLeCallersConsumeEveryMatchingGroupOnceEvenAcrossAnotherMove() {
        val q = query("late.test")
        val q3 = query("late.test", txId = 3, clientPort = 51003)
        val r = reply("late.test")
        for (moveAgain in listOf(false, true)) {
            val pending = requireNotNull(DnsCache.PendingReplies.snapshot(pendingQueries(), null, listOf(primary)))
            val cache = newCache()
            assertSame(DnsCache.QueryAction.Forward, pending.onQuery(q, q.size, cache))
            cache.sent(q, q.size)
            assertSame(DnsCache.QueryAction.Coalesced, pending.onQuery(q3, q3.size, cache))
            val moved = if (moveAgain) {
                requireNotNull(DnsCache.PendingReplies.snapshot(cache, pending, listOf(primary))).also {
                    pending.close()
                    cache.close()
                }
            } else pending
            val current = if (moveAgain) null else cache
            val extras = moved.onReply(r, r.size, current)
            assertEquals(listOf(2, 3), extras.map { word(it, 28) }.sorted())
            assertTrue(moved.onReply(r, r.size, current).isEmpty())
            if (!moveAgain) {
                // No late response copied into the new path's cache.
                assertSame(DnsCache.QueryAction.Forward, pending.onQuery(q, q.size, cache))
            }
        }
    }

    @Test fun advertisedEdnsSizesRemainDistinctEvenBelowTheReplySizeFloor() {
        fun withLimit(limit: Int, txId: Int = 0x1234) = query("late.test", txId = txId, edns = true).apply {
            ByteBuffer.wrap(this).putShort(size - 8, limit.toShort())
        }
        val source = newCache()
        val q = withLimit(0)
        val other = withLimit(0, 2)
        val r = reply("late.test", edns = true)
        source.onQuery(q, q.size)
        source.sent(q, q.size)
        assertSame(DnsCache.QueryAction.Coalesced, source.onQuery(other, other.size))
        for (retry in listOf(q, withLimit(1), withLimit(512), query("late.test"))) {
            val pending = requireNotNull(DnsCache.PendingReplies.snapshot(source, null, listOf(primary)))
            pending.onQuery(retry, retry.size)
            assertEquals(if (retry === q) 1 else 0, pending.onReply(r, r.size).size)
        }
    }

    @Test fun callersWhoAlsoRetryOnTheNewPathAreNotSynthesizedTwice() {
        val pending = requireNotNull(DnsCache.PendingReplies.snapshot(pendingQueries(), null, listOf(primary)))
        val cache = newCache()
        val q = query("late.test")
        val q2 = query("late.test", txId = 2, clientPort = 51001)
        val r = reply("late.test")
        assertSame(DnsCache.QueryAction.Forward, pending.onQuery(q, q.size, cache))
        assertSame(DnsCache.QueryAction.Coalesced, pending.onQuery(q2, q2.size, cache))
        cache.sent(q, q.size)
        assertEquals(2, word(pending.onReply(r, r.size, cache).single(), 28))
        assertTrue(pending.onReply(r, r.size, cache).isEmpty())
    }

    @Test fun freshAndInheritedWaitersShareTheFanOutBound() {
        val pending = requireNotNull(DnsCache.PendingReplies.snapshot(pendingQueries(), null, listOf(primary)))
        val cache = newCache()
        val q = query("late.test")
        assertSame(DnsCache.QueryAction.Forward, pending.onQuery(q, q.size, cache))
        cache.sent(q, q.size)
        for (id in 3..17) {
            val another = query("late.test", txId = id)
            val expected = if (id <= 16) DnsCache.QueryAction.Coalesced else DnsCache.QueryAction.Forward
            assertSame(expected, pending.onQuery(another, another.size, cache))
        }
        val r = reply("late.test")
        assertEquals((2..16).toList(), pending.onReply(r, r.size, cache).map { word(it, 28) }.sorted())
    }

    @Test fun newQueriesOwnReusedIdsAndPortsEvenWithDifferentEdnsSettings() {
        val cache = pendingQueries(edns = true)
        val r = reply("late.test", edns = true)
        val moved = requireNotNull(DnsCache.PendingReplies.snapshot(cache, null, listOf(primary)))
        val unknown = r.clone().apply { this[size - 3] = 1 }
        assertTrue(moved.onReply(unknown, unknown.size).isEmpty())
        assertEquals(1, moved.onReply(r, r.size).size)
        val pending = requireNotNull(DnsCache.PendingReplies.snapshot(cache, null, listOf(primary)))
        val reuse = query("different.test", clientPort = 51001, txId = 2)
        pending.onQuery(reuse, reuse.size)
        assertTrue(pending.onReply(r, r.size).isEmpty())
        // Snapshotting did not steal ownership from a cancelled candidate.
        assertEquals(1, cache.onReply(r, r.size).size)
        assertNull(DnsCache.PendingReplies.snapshot(cache, null, listOf(primary)))
    }

    @Test fun reusedCoalescedTupleCannotReceiveOldCopiesEvenOnCacheHitsOrUnsupportedQueries() {
        val oldReply = reply("late.test")
        val edns = query("late.test", txId = 2, clientPort = 51001, edns = true)
        val local = query("cached.test", txId = 2, clientPort = 51001)
        val freshQuery = query("fresh.test", txId = 2, clientPort = 51001)
        for (reuse in listOf(
            local, freshQuery,
            query("late.test", qtype = 28, txId = 2, clientPort = 51001),
            query("late.test", cd = true, txId = 2, clientPort = 51001), edns,
            edns.clone().apply { this[size - 4] = 0x80.toByte() },
            edns.clone().apply { this[31] = 0x20 }
        )) {
            val cache = pendingQueries()
            val seed = query("cached.test", txId = 3)
            cache.onQuery(seed, seed.size)
            val seeded = reply("cached.test", txId = 3)
            cache.onReply(seeded, seeded.size)
            val result = cache.onQuery(reuse, reuse.size)
            if (reuse === local) assertTrue(result is DnsCache.QueryAction.Cached)
            else assertSame(DnsCache.QueryAction.Forward, result)
            assertTrue(cache.onReply(oldReply, oldReply.size).isEmpty())
            if (reuse === freshQuery) {
                val follower = query("fresh.test", txId = 4)
                assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(follower, follower.size))
                val fresh = reply("fresh.test", txId = 2, clientPort = 51001)
                assertEquals(4, word(cache.onReply(fresh, fresh.size).single(), 28))
            }
        }
    }

    @Test fun invalidatedLeaderCannotPoisonANewFlightOrBlockAnotherLeader() {
        val original = query("late.test", edns = true)
        val changed = original.clone().apply { this[size - 8] = 2 }
        val late = reply("late.test", edns = true)
        for (written in listOf(false, true)) {
            val cache = pendingQueries(written, edns = true)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(changed, changed.size))
            cache.sent(original, original.size) // Late callback must be harmless.
            cache.sent(changed, changed.size)
            val next = query("late.test", txId = 3, edns = true)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(next, next.size))
            assertTrue(cache.onReply(late, late.size).isEmpty())
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(original, original.size))
            val other = query("late.test", txId = 4, edns = true)
            assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(other, other.size))
            val answer = reply("late.test", txId = 3, edns = true)
            assertEquals(4, word(cache.onReply(answer, answer.size).single(), 28))
        }
    }

    @Test fun movedAndActiveGroupsBothLoseAnUncacheableReassignedTuple() {
        val pending = requireNotNull(DnsCache.PendingReplies.snapshot(pendingQueries(), null, listOf(primary)))
        val cache = newCache()
        val current = query("new.test", txId = 4)
        val same = query("new.test", txId = 5)
        val old = query("late.test", txId = 2, clientPort = 51001)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(current, current.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(same, same.size))
        val ad = same.clone().apply { this[31] = 0x20 }
        assertSame(DnsCache.QueryAction.Forward, pending.onQuery(ad, ad.size, cache))
        val otherAd = old.clone().apply { this[31] = 0x20 }
        assertSame(DnsCache.QueryAction.Forward, pending.onQuery(otherAd, otherAd.size, cache))
        for (r in listOf(reply("late.test"), reply("new.test", txId = 4))) {
            assertTrue(pending.onReply(r, r.size, cache).isEmpty())
        }
    }

    @Test fun reassigningTheLatestRetryPreservesOlderLiveLeaderAndClearsAmbiguityAfterThirtySeconds() {
        val cache = pendingQueries()
        val retry = query("late.test", txId = 2, clientPort = 51001)
        val reuse = query("fresh.test", txId = 2, clientPort = 51001)
        val next = query("late.test", txId = 3)
        now += 5_000
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(retry, retry.size))
        cache.sent(retry, retry.size)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(reuse, reuse.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(next, next.size))
        val late = reply("late.test", txId = 2, clientPort = 51001)
        assertTrue(cache.onReply(late, late.size).isEmpty())
        val first = reply("late.test", ttl = 1)
        assertEquals(3, word(cache.onReply(first, first.size).single(), 28))
        now += 29_999
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(retry, retry.size))
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(retry, retry.size))
        now++
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(retry, retry.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(retry, retry.size))
    }

    @Test fun allowsReforwardAfterSilenceAndNotifiesOriginalLeaderWhenRetryAnswers() {
        val cache = newCache()
        val q1 = query("slow.example.net", txId = 0x0010, clientPort = 53001, server = primary)
        val q2 = query("slow.example.net", txId = 0x0020, clientPort = 53002)

        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q1, q1.size))
        now += 7_000
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q2, q2.size))
        cache.sent(q1, q1.size)
        now += 3_799
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q2, q2.size))
        now += 1
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q2, q2.size))
        cache.sent(q2, q2.size)

        // Reply arrives for q2; q1 (original leader) receives synthesized fan-out reply.
        val r2 = reply("slow.example.net", txId = 0x0020, clientPort = 53002)
        val extras = cache.onReply(r2, r2.size)
        assertEquals(1, extras.size)
        assertArrayEquals(primary.address, extras.single().copyOfRange(12, 16))
        assertEquals(53001, word(extras.single(), 22))
        assertEquals(0x0010, word(extras.single(), 28))
    }

    @Test fun expiredFirstAnswerCannotConsumeARetryQueuedAcrossItsDeadline() {
        val cache = newCache()
        val name = "queued.test"
        val first = query(name, txId = 1)
        val retry = query(name, txId = 2)
        val newer = query(name, txId = 3)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(first, first.size))
        cache.sent(first, first.size)
        now += 28_000
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(retry, retry.size))
        now += 3_000
        val stale = reply(name, txId = 1)
        assertTrue(cache.onReply(stale, stale.size).isEmpty())
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(newer, newer.size))
        now += 1_000
        cache.sent(retry, retry.size)
        now += 1_000
        val answer = reply(name, txId = 2)
        val extras = cache.onReply(answer, answer.size)
        assertEquals(3, word(extras.single(), 28))
    }

    @Test fun recognizesOnlyConfiguredResolverPacketsAndIntactQuestionsForPriority() {
        val cache = newCache()
        val q = query("priority.test", edns = true)
        val r = reply("priority.test", server = secondary)
        assertTrue(cache.isQuery(q, q.size))
        assertTrue(cache.isReply(r, r.size))
        assertFalse(cache.isReply(q, q.size))
        assertFalse(cache.isQuery(r, r.size))
        val dnssec = q.copyOf().apply { this[size - 4] = 0x80.toByte() }
        assertTrue(cache.isQuery(dnssec, dnssec.size))
        repeat(2) { assertSame(DnsCache.QueryAction.Forward, cache.onQuery(dnssec, dnssec.size)) }
        for (bad in listOf(
            query("priority.test", server = other), q.copyOf().apply { this[23] = 54 },
            q.copyOf().apply { this[30] = 0x81.toByte() }, q.copyOf().apply { this[40] = 64 },
            q.copyOf().apply { this[6] = 0x20 }, q.copyOf().apply { this[33] = 0 }
        )) assertFalse(cache.isQuery(bad, bad.size))
        for (bad in listOf(
            reply("priority.test", server = other), r.copyOf().apply { this[21] = 54 },
            r.copyOf().apply { this[30] = 1 }, r.copyOf().apply { this[24] = 1 }
        )) assertFalse(cache.isReply(bad, bad.size))
        assertFalse(cache.isQuery(q, q.size - 1))
        assertFalse(cache.isReply(r, 0))
    }

    @Test fun wrongCallbacksAndLongBlockedWritesNeverTriggerARetry() {
        val cache = newCache()
        val name = "slow.example.net"
        val q = query(name, edns = true)
        val retry = query(name, txId = 7, edns = true)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
        for (wrong in listOf(
            query(name), retry, query(name, clientPort = 53000, edns = true),
            query(name, server = secondary, edns = true), query(name, cd = true, edns = true),
            query(name, qtype = 28, edns = true), query("different.test", edns = true)
        )) cache.sent(wrong, wrong.size)
        now += 35_000
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(retry, retry.size))
        cache.sent(q, q.size)
        now += 6_000
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(retry, retry.size))
        cache.sent(q, q.size) // Late callback for the original receipt.
        now += 7_000
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q, q.size))
        cache.sent(retry, retry.size)
        now += 5_999
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q, q.size))
        now++
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
    }

    @Test fun retryFollowsRecentUnambiguousResolverRttAndBacksOffOnAnotherLoss() {
        val cache = newCache()
        fun sample(name: String, rtt: Long) {
            val q = query(name)
            val r = reply(name)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
            now += 4_000 // Time in the local writer is excluded.
            cache.sent(q, q.size)
            now += rtt
            cache.onReply(r, r.size)
        }
        fun verify(name: String, delay: Long, server: InetAddress = primary) {
            val q = query(name, server = server)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
            cache.sent(q, q.size)
            now += delay - 1
            assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q, q.size))
            now++
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
            cache.sent(q, q.size)
            now += 5_999
            assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q, q.size))
            now++
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
            cache.sent(q, q.size)
            val r = reply(name, server = server)
            cache.onReply(r, r.size) // Ambiguous, so no RTT update.
        }
        sample("fast.test", 1_000)
        verify("first.test", 3_000)
        sample("slower.test", 5_000) // EWMA (3*1s + 5s)/4 = 2s.
        verify("second.test", 4_000)
        verify("isolated.test", 4_000, secondary)
        now += 30_000
        verify("stale.test", 4_000)
    }

    @Test fun errorOrAnswerBeforeWriteCompletionDoesNotShortenFutureRetries() {
        val cache = newCache()
        for (name in listOf("error.test", "racing.test")) {
            val q = query(name)
            val r = reply(name, rcode = if (name == "error.test") 2 else 0)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
            if (name == "error.test") cache.sent(q, q.size)
            cache.onReply(r, r.size)
            cache.sent(q, q.size)
        }
        val q = query("new.test")
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
        cache.sent(q, q.size)
        now += 3_999
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q, q.size))
        now++
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
    }

    @Test fun coldBudgetIsPerResolverAndOnlySpendsOnAnEarlyFirstRetry() {
        val cache = newCache()
        val first = query("first.test", txId = 1)
        val second = query("second.test", txId = 2)
        val third = query("third.test", txId = 3, server = secondary)
        val later = query("later.test", txId = 4)
        fun send(q: ByteArray) {
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
            cache.sent(q, q.size)
        }
        for (q in listOf(first, second, third)) send(q)
        now += 3_999
        for (q in listOf(first, second, third)) assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q, q.size))
        now++
        send(first)
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(second, second.size))
        send(third)
        now += 2_000
        send(second)
        send(later)
        now += 3_999
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(first, first.size))
        now++
        send(first) // Six seconds after its retry.
        send(later) // The six-second retries did not spend the next cold budget.
        assertEquals(5L, cache.reforwarded)
    }

    @Test fun coldRetryMarginOnlyAppliesAfterFiveSecondsAndSpendsTheResolverBudget() {
        val cache = newCache()
        val first = query("first.test", txId = 1)
        val second = query("second.test", txId = 2)
        for (q in listOf(first, second)) assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
        now += 1_200
        for (q in listOf(first, second)) cache.sent(q, q.size)
        now += 3_799
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(first, first.size))
        now++
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(first, first.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(first, first.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(second, second.size))
        cache.sent(first, first.size)
        now += 2_000
        val r = reply("first.test", txId = 1)
        cache.onReply(r, r.size)
        assertTrue(cache.onQuery(first, first.size) is DnsCache.QueryAction.Cached)
        assertEquals(1L, cache.reforwarded)
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(second, second.size))
        now += 200
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(second, second.size))
    }

    @Test fun coldRetryNeverBorrowsMoreThanTwoHundredMillisecondsOrPrecedesFiveSeconds() {
        for (writeDelay in listOf(1_100L, 1_201L)) {
            val cache = newCache()
            val q = query("slow.test")
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
            now += writeDelay
            cache.sent(q, q.size)
            now += (if (writeDelay == 1_100L) 4_999 else 5_000) - writeDelay
            assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q, q.size))
            now++
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
        }
    }

    @Test fun originalAnswerAtFiveAndAHalfSecondsWinsOnceAndRetryCountsOnlyAfterWrite() {
        val cache = pendingQueries()
        val retry = query("late.test", txId = 2, clientPort = 51001)
        val old = reply("late.test")
        val repeated = reply("late.test", txId = 2, clientPort = 51001)
        now += 5_000
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(retry, retry.size))
        assertEquals(0L, cache.reforwarded)
        now += 500
        assertEquals(2, word(cache.onReply(old, old.size).single(), 28))
        repeat(2) { cache.sent(retry, retry.size) }
        assertEquals(1L, cache.reforwarded)
        assertTrue(cache.onReply(repeated, repeated.size).isEmpty())
        assertTrue(cache.onQuery(retry, retry.size) is DnsCache.QueryAction.Cached)
    }

    @Test fun delayedOriginalAndRetryProduceOnlyOneSetOfCopiesAtTheMargin() {
        val cache = pendingQueries(written = false)
        val original = query("late.test")
        val retry = query("late.test", txId = 2, clientPort = 51001)
        now += 1_200
        cache.sent(original, original.size)
        now += 3_800
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(retry, retry.size))
        cache.sent(retry, retry.size)
        now += 500
        val r = reply("late.test")
        assertEquals(2, word(cache.onReply(r, r.size).single(), 28))
        val repeated = reply("late.test", txId = 2, clientPort = 51001)
        assertTrue(cache.onReply(repeated, repeated.size).isEmpty())
        assertEquals(1L, cache.reforwarded)
    }

    @Test fun ignoresUnsolicitedMismatchedAndExpiredRepliesWithoutConsumingAValidFlight() {
        val cache = newCache()
        val name = "match.example.org"
        val q1 = query(name)
        val q2 = query(name, txId = 7, clientPort = 51001)
        val r1 = reply(name)
        assertTrue(cache.onReply(r1, r1.size).isEmpty())
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q1, q1.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q2, q2.size))
        for (bad in listOf(
            reply(name, txId = 7), reply(name, clientPort = 51001),
            reply(name, txId = 7, clientPort = 51001), // This waiter was never forwarded.
            reply(name, server = secondary), reply(name, cd = true), reply(name, qtype = 28)
        )) {
            assertTrue(cache.onReply(bad, bad.size).isEmpty())
        }
        assertEquals(1, cache.onReply(r1, r1.size).size)
        now += 120_000
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q1, q1.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q2, q2.size))
        cache.sent(q1, q1.size)
        now += 30_000
        assertTrue(cache.onReply(r1, r1.size).isEmpty())
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q1, q1.size))
    }

    @Test fun isolatesResolversAndExactWireQuestionsForCacheAndCoalescing() {
        val name = "a.b.test"
        // A literal dot inside one label has a different meaning from two labels.
        val literalDot = query(name).apply {
            this[40] = 3
            this[42] = '.'.code.toByte()
        }
        val q1 = query(name, txId = 9)
        val r1 = reply(name, txId = 9)
        for (otherQuery in listOf(
            query(name, txId = 9, server = secondary), query("A.b.test"), literalDot,
            query(name, qtype = 28), query(name, cd = true)
        )) {
            val cache = newCache()
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q1, q1.size))
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(otherQuery, otherQuery.size))
            assertTrue(cache.onReply(r1, r1.size).isEmpty())
            assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(otherQuery, otherQuery.size))
            assertTrue(cache.onQuery(q1, q1.size) is DnsCache.QueryAction.Cached)
        }
    }

    @Test fun forwardsOverflowInsteadOfDroppingAnUntrackedWaiter() {
        val cache = newCache()
        val name = "busy.example.org"
        for (id in 1..17) {
            val q = query(name, txId = id)
            val expected = if (id in 2..16) DnsCache.QueryAction.Coalesced else DnsCache.QueryAction.Forward
            assertSame(expected, cache.onQuery(q, q.size))
        }
        val extra = reply(name, txId = 17)
        assertTrue(cache.onReply(extra, extra.size).isEmpty())
        val leader = reply(name, txId = 1)
        assertEquals(15, cache.onReply(leader, leader.size).size)
    }

    @Test fun cachesOnlyExactNegativeAnswersAgedByBothSoaFieldsAndTheLocalCap() {
        for (rcode in listOf(0, 3)) for ((ttl, minimum, lifetime) in listOf(
            Triple(8, 15, 8), Triple(90, 12, 12), Triple(120, 100, 30)
        )) {
            val cache = newCache()
            val name = "missing.test"
            val q = query(name, edns = true, cd = true)
            val r = negativeReply(rcode, ttl, minimum, edns = true, cd = true)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
            cache.sent(q, q.size)
            cache.onReply(r, r.size)
            val same = query(name, txId = 9, clientPort = 52002, edns = true, cd = true)
            now += 2_500
            val hit = cache.onQuery(same, same.size) as DnsCache.QueryAction.Cached
            assertTrue(hit.negative)
            assertEquals(1L, cache.hits)
            assertEquals(1L, cache.negativeHits)
            assertEquals(0, ipChecksum(hit.packet, 0, 20))
            assertEquals(0, udpChecksum(hit.packet))
            assertEquals(9, word(hit.packet, 28))
            assertEquals(52002, word(hit.packet, 22))
            assertEquals(rcode, word(hit.packet, 30) and 0xf)
            assertEquals(lifetime - 3, ByteBuffer.wrap(hit.packet).getInt(q.size - 11 + 6))
            assertEquals(minimum, ByteBuffer.wrap(hit.packet).getInt(r.size - 15))
            assertArrayEquals(r.takeLast(11).toByteArray(), hit.packet.takeLast(11).toByteArray())
            for (other in listOf(
                query(name, cd = true), query(name, edns = true),
                query("Missing.test", edns = true, cd = true),
                query(name, edns = true, cd = true, server = secondary),
                query(name, qtype = 28, edns = true, cd = true),
                q.clone().apply { this[size - 8] = 2 }, q.clone().apply { this[size - 4] = 0x80.toByte() }
            )) assertSame(DnsCache.QueryAction.Forward, cache.onQuery(other, other.size))
            assertEquals(1L, cache.negativeHits)
            now += lifetime * 1_000L - 2_500
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(same, same.size))
        }
    }

    @Test fun refusesNegativeCachingWhenAuthorityOrOptCannotBeVerified() {
        val plain = query("missing.test")
        val rr = plain.size
        val data = rr + 12
        for (bad in listOf(
            negativeReply(rcode = 2), negativeReply(rcode = 5), negativeReply(ttl = 0),
            negativeReply(minimum = 0), negativeReply(ttl = Int.MIN_VALUE),
            negativeReply(minimum = -1), negativeReply(edns = true), // Unsolicited OPT.
            negativeReply().apply { this[30] = 0x83.toByte() }, // TC.
            negativeReply().apply { this[31] = 0xc3.toByte() }, // Reserved Z.
            negativeReply().apply { this[37] = 2 },
            negativeReply().apply { this[rr + 3] = 2 }, // NS, not SOA.
            negativeReply().apply { this[rr + 5] = 3 }, // Wrong class.
            negativeReply().apply { this[rr + 11] = 32 }, // Short RDATA.
            negativeReply().apply { this[rr + 11] = 34 },
            negativeReply().apply { this[rr + 1] = 13 }, // Pointer into a label.
            negativeReply().apply { this[rr + 1] = (rr - 28).toByte() }, // Loop.
            negativeReply().apply { this[data] = 64 },
            negativeReply().apply { this[data + 5] = 63 }, // RNAME crosses into SERIAL.
            negativeReply().apply { this[data + 12] = (data - 29).toByte() }, // Pointer into RDLENGTH.
            negativeReply().let { answer ->
                // Unrelated SOA zone with an otherwise valid name.
                val dns = answer.copyOfRange(28, rr) + encodeName("unrelated.test") +
                    answer.copyOfRange(rr + 2, answer.size)
                udpIpv4(primary, client, 53, 51000, dns)
            }
        )) {
            val cache = newCache()
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(plain, plain.size))
            cache.onReply(bad, bad.size)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(plain, plain.size))
            assertEquals(0L, cache.negativeHits)
        }
        val edns = query("missing.test", edns = true)
        for (offset in listOf(6, 5, 4, 1)) { // Extended RCODE, version, flags, RDLENGTH.
            val cache = newCache()
            cache.onQuery(edns, edns.size)
            val bad = negativeReply(edns = true).apply { this[size - offset] = 1 }
            cache.onReply(bad, bad.size)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(edns, edns.size))
        }
    }

    @Test fun neverCachesUnprovenNegativeErrorsTruncatedMalformedOrExpiredRecords() {
        val name = "bad.example.org"
        val q = query(name)
        for (bad in listOf(
            reply(name, rcode = 3), reply(name, rcode = 2), reply(name, rcode = 5), reply(name, tc = true),
            reply(name, ttl = 0), reply(name, ttl = Int.MIN_VALUE + 60), reply(name, extraPad = 1),
            reply(name).apply { this[35] = 2 }, // Claims a second answer that is missing.
            reply(name).apply { this[size - 5] = 64 } // Invalid RDLENGTH.
        )) {
            val cache = newCache()
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
            cache.onReply(bad, bad.size)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
        }
    }

    @Test fun isolatesBasicEdnsAndForwardsUnsupportedFlagsAndOptions() {
        val cache = newCache()
        val name = "edns.example.org"
        val edns = query(name, txId = 9, edns = true)
        val plain = query(name, txId = 7)
        val smaller = query(name, txId = 8, edns = true).apply {
            this[size - 8] = 2
            this[size - 7] = 0
        }
        val dnssec = smaller.copyOf().apply { this[size - 4] = 0x80.toByte() }
        val options = smaller.copyOf().apply { this[size - 1] = 1 }
        val ad = plain.copyOf().apply { this[31] = 0x20 }
        val variants = listOf(plain, smaller, dnssec, options, ad)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(edns, edns.size))
        for (q in variants) assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
        val answer = reply(name, txId = 9, edns = true)
        assertTrue(cache.onReply(answer, answer.size).isEmpty())
        now += 1_000
        val hit = cache.onQuery(edns, edns.size) as DnsCache.QueryAction.Cached
        assertEquals(0, udpChecksum(hit.packet))
        assertArrayEquals(answer.takeLast(11).toByteArray(), hit.packet.takeLast(11).toByteArray())
        for (q in variants) assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
    }

    @Test fun ignoresOversizedRepliesOtherServersAndClosedCache() {
        val cache = newCache()
        val q = query("big.example.com")
        val duplicate = query("big.example.com", txId = 2)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(duplicate, duplicate.size))
        val bigReply = reply("big.example.com", extraPad = 600)
        assertTrue(cache.onReply(bigReply, bigReply.size).isEmpty())
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))

        val otherServer = query("example.com", server = other)
        repeat(2) { assertSame(DnsCache.QueryAction.Forward, cache.onQuery(otherServer, otherServer.size)) }

        cache.close()
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
        assertTrue(cache.onReply(bigReply, bigReply.size).isEmpty())
    }
}
