package io.github.gys0821.wgni

import java.nio.ByteBuffer
import java.security.MessageDigest

// A's sender lock serializes the peer reader (queries) and the relay reader
// (replies). Keep a digest of each wire question, never names or packet buffers.
internal class CodedDnsQueries(private val clock: () -> Long) {
    companion object {
        const val MAX_PACKET = 20 + 8 + 512
        const val MAX_REPLY = 20 + 8 + 1232
        private const val MAX_PENDING = 128
        private const val EXPIRE_MS = 30_000L

        // B checks the configured resolver before it flags a query. Verify
        // the envelope again here so only bounded UDP/53 can use the slot.
        fun isQuery(packet: ByteArray, size: Int) = size <= MAX_PACKET && matches(packet, size, false) &&
            questionEnd(packet, size) != null

        private fun ByteArray.word(i: Int) = (this[i].toInt() and 255) * 256 + (this[i + 1].toInt() and 255)

        private fun matches(packet: ByteArray, size: Int, reply: Boolean) =
            size in 40..packet.size && packet[0].toInt() == 0x45 && packet[9].toInt() == 17 &&
                packet.word(6) and 0xbfff == 0 && packet.word(2) == size && packet.word(24) == size - 20 &&
                packet.word(if (reply) 20 else 22) == 53 && packet.word(32) == 1 &&
                packet.word(30) and 0xf800 == (if (reply) 0x8000 else 0)

        // Uncompressed wire name (at most 255 bytes), QTYPE and QCLASS.
        fun questionEnd(packet: ByteArray, size: Int): Int? {
            val end = skipName(packet, 40, size) ?: return null
            return (end + 4).takeIf { it <= size }
        }

        // RR owners may end in a backwards pointer. Never follow it. At
        // offset 40 there is no earlier name, so questions cannot compress.
        fun skipName(packet: ByteArray, start: Int, end: Int): Int? {
            if (start !in 40 until end || end > packet.size) return null
            var pos = start
            while (pos < end && pos - start < 255) {
                val len = packet[pos].toInt() and 255
                if (len == 0) return pos + 1
                if (len and 0xc0 == 0xc0) {
                    if (pos + 2 > end) return null
                    val target = 28 + (packet.word(pos) and 0x3fff)
                    return if (target in 40 until start) pos + 2 else null
                }
                if (len > 63) return null
                pos += 1 + len
            }
            return null
        }

        // Only extend priority for a complete EDNS(0) exchange. Validate
        // record and option boundaries without interpreting their payloads.
        private fun ByteArray.optLimit(start: Int, size: Int): Int {
            if (start + 11 > size || this[start].toInt() != 0 || word(start + 1) != 41 ||
                word(start + 5) != 0 || word(start + 7) and 0x7fff != 0 ||
                start + 11 + word(start + 9) != size) return 0
            var pos = start + 11
            while (pos < size) {
                if (pos + 4 > size) return 0
                pos += 4 + word(pos + 2)
            }
            return if (pos == size) word(start + 3) else 0
        }

        private fun ByteArray.ednsReply(start: Int, size: Int): Boolean {
            if (word(38) == 0 || word(30) and 0x0200 != 0) return false
            var pos = start
            val count = word(34) + word(36) + word(38)
            repeat(count - 1) {
                pos = skipName(this, pos, size) ?: return false
                if (pos + 10 > size || word(pos) == 41) return false
                pos += 10 + word(pos + 8)
            }
            // The server's own advertised receive limit can differ.
            return optLimit(pos, size) > 0
        }
    }

    // The server port is always 53. Put the directions in the same order.
    private data class Key(val client: Int, val server: Int, val port: Short, val id: Short)
    private data class Query(val at: Long, val question: ByteArray, val limit: Int)
    private val pending = LinkedHashMap<Key, Query>()
    private val digest = MessageDigest.getInstance("SHA-256")

    private fun key(packet: ByteArray, reply: Boolean): Key {
        val ip = ByteBuffer.wrap(packet)
        return Key(ip.getInt(if (reply) 16 else 12), ip.getInt(if (reply) 12 else 16),
            ip.getShort(if (reply) 22 else 20), ip.getShort(28))
    }

    private fun question(packet: ByteArray, end: Int): ByteArray {
        digest.update(packet, 40, end - 40)
        return digest.digest()
    }

    fun observe(packet: ByteArray, size: Int): Boolean {
        if (size > MAX_PACKET || !matches(packet, size, false)) return false
        val end = questionEnd(packet, size) ?: return false
        val key = key(packet, false)
        val now = clock()
        pending.remove(key) // A retransmission refreshes its place in insertion order.
        val entries = pending.entries.iterator()
        while (entries.hasNext()) {
            val oldest = entries.next()
            if (pending.size < MAX_PENDING && now - oldest.value.at < EXPIRE_MS) break
            entries.remove()
        }
        val limit = if (packet.word(34) == 0 && packet.word(36) == 0 && packet.word(38) == 1)
            packet.optLimit(end, size) else 0
        pending[key] = Query(now, question(packet, end), limit)
        return true
    }

    // An ordinary arrival consumes its match even when over the limit. A
    // speculative read must leave both bytes and match for the normal reader
    // unless the sender actually copies and reserves the response under lock.
    @JvmOverloads fun consume(packet: ByteArray, size: Int, reserve: (() -> Boolean)? = null): Boolean {
        if (!matches(packet, size, true)) return false
        val key = key(packet, true)
        val query = pending[key] ?: return false
        val end = questionEnd(packet, size) ?: return false
        if (!query.question.contentEquals(question(packet, end))) return false
        val eligible = clock() - query.at < EXPIRE_MS && (size <= MAX_PACKET ||
            size <= MAX_REPLY && size - 28 <= query.limit && packet.ednsReply(end, size))
        if (reserve != null && (!eligible || !reserve())) return false
        pending.remove(key)
        return eligible
    }

    fun clear() = pending.clear()
}
