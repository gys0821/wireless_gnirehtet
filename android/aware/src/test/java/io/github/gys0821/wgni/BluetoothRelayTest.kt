package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class BluetoothRelayTest {
    private val ack = relayTcpPacket(40, flags = 0x10)
    private val buf = ByteArray(65535)

    @Test fun awareGroupsOnlyCompleteBufferedFramesWithoutReadingAhead() {
        val first = relayTcpPacket(1500)
        val large = relayTcpPacket(16_384)
        val burst = first + ack + large
        val invalid = ack.clone().apply { this[0] = 0x4f } // IHL exceeds total length
        for (tail in listOf(byteArrayOf(), ack.copyOf(13), first.copyOf(1499),
            invalid + ack, byteArrayOf(1) + ack)) {
            var reads = 0
            val source = object : InputStream() {
                override fun available() = error("Unexpected estimate")
                override fun read() = error("Unexpected single byte read")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    check(++reads == 1) { "Waited for more data" }
                    return (burst + tail).also { it.copyInto(b, off) }.size
                }
            }
            val relay = BluetoothRelay(source, Transport.AWARE)
            val incoming = DataInputStream(relay)
            val out = object : ByteArrayOutputStream() {
                var calls = 0
                override fun write(b: ByteArray, off: Int, len: Int) {
                    calls++
                    super.write(b, off, len)
                }
            }
            val stream = PeerStream(Closeable {}, byteArrayOf().inputStream(), out)
            PeerWire(stream, {}, { fail() }, host = true).use { wire ->
                assertEquals(burst.size, wire.write(buf, Frames.read(incoming, buf), relay))
                assertEquals(3, relay.awarePackets)
                assertEquals(1, out.calls)
                assertArrayEquals(burst, out.toByteArray())
                incoming.readFully(buf, 0, tail.size)
                assertArrayEquals(tail, buf.copyOf(tail.size))
                assertEquals(1, reads)
            }
        }
    }

    @Test fun awareBoundsPacketsBytesAndDestinationWithoutSplittingLargeDatagrams() {
        val large = relayTcpPacket(16_384)
        val jumbo = relayTcpPacket(65_535)
        for ((burst, packets) in listOf(List(32) { ack }.reduce(ByteArray::plus) to 32,
            (large + large) to 2, jumbo to 1)) {
            val relay = BluetoothRelay((burst + ack).inputStream(), Transport.AWARE)
            val incoming = DataInputStream(relay)
            assertEquals(burst.size, relay.appendFrames(buf, Frames.read(incoming, buf)))
            assertEquals(packets, relay.awarePackets)
            assertArrayEquals(burst, buf.copyOf(burst.size))
            assertEquals(40, relay.appendFrames(buf, Frames.read(incoming, buf)))
            assertEquals(1, relay.awarePackets)
            assertArrayEquals(ack, buf.copyOf(40))
            assertEquals(-1, incoming.read())
        }
        val small = ByteArray(79)
        val relay = BluetoothRelay((ack + ack).inputStream(), Transport.AWARE)
        val incoming = DataInputStream(relay)
        repeat(2) {
            assertEquals(40, relay.appendFrames(small, Frames.read(incoming, small)))
            assertEquals(1, relay.awarePackets)
        }
    }

    @Test fun unreadAwareFramesFollowTheCurrentPathAndOnlyTheHostMayAppend() {
        val data = relayTcpPacket(64)
        val bytes = data + data + data + data + data
        val relay = BluetoothRelay(bytes.inputStream(), Transport.AWARE)
        val input = DataInputStream(relay)
        val out = ByteArrayOutputStream()
        fun stream() = PeerStream(Closeable {}, byteArrayOf().inputStream(), out)
        PeerWire(stream(), {}, { fail() }, host = false).use { wire ->
            assertEquals(64, wire.write(buf, Frames.read(input, buf), relay))
        }
        PeerWire(stream(), {}, { fail() }, host = true).use { wire ->
            for (method in listOf(Transport.CLASSIC, Transport.CODED, Transport.AWARE)) {
                val size = Frames.read(input, buf)
                relay.transport(method)
                assertEquals(if (method == Transport.AWARE) 128 else 64, wire.write(buf, size, relay))
            }
            assertArrayEquals(bytes, out.toByteArray())
            assertEquals(-1, input.read())
        }
    }

    @Test fun boundedBurstsRetainEveryAckAndLeaveLargeFramesForNormalHandling() {
        val acks = List(9) { i -> ack.clone().apply { this[31] = (i / 2).toByte() } }
        val large = relayTcpPacket(16_384)
        val bytes = acks.reduce(ByteArray::plus) + large + ack
        for ((method, limit) in listOf(Transport.CLASSIC to 8, Transport.CODED to 4)) {
            val relay = BluetoothRelay(bytes.inputStream(), method)
            val incoming = DataInputStream(relay)
            val out = ByteArrayOutputStream()
            val stream = PeerStream(Closeable {}, byteArrayOf().inputStream(), out)
            PeerWire(stream, {}, { fail() }, host = true).use { wire ->
                var left = acks.size
                while (left > 0) {
                    val n = Frames.read(incoming, buf)
                    assertEquals(40, n)
                    val leading = method == Transport.CODED && left == acks.size
                    val count = if (leading) 1 else minOf(left, limit)
                    assertEquals(40 * count, wire.write(buf, n, relay))
                    left -= count
                }
                assertArrayEquals(acks.reduce(ByteArray::plus), out.toByteArray())
                assertEquals(large.size, Frames.read(incoming, buf))
                assertArrayEquals(large, buf.copyOf(large.size))
                val last = Frames.read(incoming, buf)
                assertEquals(40, wire.write(buf, last, relay))
                assertEquals(-1, incoming.read())
            }
        }
    }

    @Test fun codedDeliversTheFirstAckOfEachFreshReadBeforeTheGroup() {
        val chunk = ack + ack + ack
        val source = object : InputStream() {
            override fun read() = error("Unexpected single byte read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                chunk.copyInto(b, off)
                return chunk.size
            }
        }
        val relay = BluetoothRelay(source, Transport.CODED)
        val incoming = DataInputStream(relay)
        repeat(3) {
            assertEquals(40, relay.appendAcks(buf, Frames.read(incoming, buf)))
            assertEquals(80, relay.appendAcks(buf, Frames.read(incoming, buf)))
        }
    }

    @Test fun singletonAndPartialNextFrameNeverTriggerAnExtraSocketRead() {
        for (split in 0 until ack.size) {
            var reads = 0
            val source = object : InputStream() {
                override fun available() = 65535 // Must not trust kernel estimates.
                override fun read() = error("Unexpected single byte read")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val bytes = when (++reads) {
                        1 -> ack + ack.copyOf(split)
                        2 -> ack.copyOfRange(split, ack.size)
                        else -> error("Unexpected read")
                    }
                    bytes.copyInto(b, off)
                    return bytes.size
                }
            }
            val relay = BluetoothRelay(source, Transport.CLASSIC)
            val incoming = DataInputStream(relay)
            repeat(2) {
                val size = Frames.read(incoming, buf)
                assertEquals(40, relay.appendAcks(buf, size))
                assertArrayEquals(ack, buf.copyOf(40))
                assertEquals(it + 1, reads)
            }
        }
    }

    @Test fun codedLookAheadNeverReadsPastItsOwnBufferOrSkipsAnIncompleteAck() {
        for (split in 0 until ack.size) {
            var reads = 0
            val source = object : InputStream() {
                override fun available() = 65535
                override fun read() = error("Unexpected single byte read")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val bytes = when (++reads) {
                        1 -> ack + ack.copyOf(split)
                        2 -> ack.copyOfRange(split, ack.size)
                        else -> error("Unexpected read")
                    }
                    bytes.copyInto(b, off)
                    return bytes.size
                }
            }
            val relay = BluetoothRelay(source, Transport.CODED)
            val input = DataInputStream(relay)
            assertEquals(40, Frames.read(input, buf))
            relay.takeBufferedAck { _, _ -> error("Incomplete ACK") }
            assertEquals(1, reads)
            assertEquals(40, Frames.read(input, buf))
            assertArrayEquals(ack, buf.copyOf(40))
        }
    }

    private fun data(size: Int, port: Short = 444) = sealRelayPacket(
        relayTcpPacket(size).apply { ByteBuffer.wrap(this).putShort(20, port) }
    )

    // A packet read has already filled the cache. No second read is
    // permitted during look-ahead, even when the next frame is truncated.
    private fun checkAhead(prefix: ByteArray, found: Boolean, ackBytes: Int = 40, accept: Boolean = true) {
        val held = data(100)
        val tail = if (ackBytes == 40) data(101) else byteArrayOf()
        val input = held + prefix + ack.copyOf(ackBytes) + tail
        var reads = 0
        val source = object : InputStream() {
            override fun read(): Int = error("Unexpected single byte read")
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                if (++reads > 1) return -1
                input.copyInto(bytes, off)
                return input.size
            }
        }
        val relay = BluetoothRelay(source, Transport.CODED)
        val stream = DataInputStream(relay)
        assertEquals(held.size, Frames.read(stream, buf))
        var attempts = 0
        relay.takeBufferedAck { bytes, offset ->
            attempts++
            assertArrayEquals(ack, bytes.copyOfRange(offset, offset + ack.size))
            accept
        }
        assertEquals(if (found) 1 else 0, attempts)
        assertEquals(1, reads)
        // A move must expose exactly the original prefix and suffix.
        relay.transport(Transport.AWARE)
        val expected = if (found && accept) prefix + tail else input.copyOfRange(held.size, input.size)
        assertArrayEquals(expected, stream.readBytes())
    }

    @Test fun codedAckMayPassTwoPlainTcpPacketsWithinOneMtuOnlyOnAcceptance() {
        val a = data(100)
        val b = data(1400, 445)
        for (accept in listOf(false, true)) {
            checkAhead(a, true, accept = accept)
            checkAhead(a + b, true, accept = accept)
            checkAhead(a + data(1401), false, accept = accept)
            checkAhead(a + a + a, false, accept = accept)
        }
        for (n in 0..39) checkAhead(a + b, false, ackBytes = n)
    }

    @Test fun codedAckStopsAtSameFlowOptionsControlPacketsAndUnclearHeaders() {
        val ordinary = data(100)
        val barriers = listOf(
            data(100, 443), codedDnsPacket(false),
            ordinary.clone().apply { this[0] = 0x46 },
            ordinary.clone().apply { this[6] = 0x20 },
            ordinary.clone().apply { this[7] = 1 },
            ordinary.clone().apply { this[32] = 0x60 },
            ordinary.clone().apply { this[33] = 0x11 },
            ordinary.clone().apply { this[33] = 0x12 },
            ordinary.clone().apply { this[33] = 0x14 },
            ordinary.clone().apply { this[39] = 1 },
            ordinary.clone().apply { this[2] = 0x7f }
        )
        for (barrier in barriers) {
            checkAhead(ordinary + barrier, false)
            checkAhead(barrier + ordinary, false)
        }
    }

    @Test fun readAheadLeavesBoundedRoomForAnAckAfterAFullRelayDownload() {
        val large = relayTcpPacket(16_384)
        for (preceding in listOf(0, 40, 160, 540, 1500, 1501, 1540, 16_384, 16_385, 16_424, 19_104, 19_105)) {
            val prefix = if (preceding == 0) byteArrayOf() else relayTcpPacket(preceding)
            val source = (prefix + large + ack).inputStream()
            val relay = BluetoothRelay(source, Transport.CODED)
            val input = DataInputStream(relay)
            if (preceding > 0) assertEquals(preceding, Frames.read(input, buf))
            assertEquals(large.size, Frames.read(input, buf))
            val left = source.available()
            var taken = false
            relay.takeBufferedAck { bytes, offset ->
                assertArrayEquals(ack, bytes.copyOfRange(offset, offset + ack.size))
                taken = true
                true
            }
            assertEquals(preceding <= 19_104, taken)
            assertEquals(left, source.available()) // No refill for a partial or absent ACK.
            if (!taken) {
                assertEquals(ack.size, Frames.read(input, buf))
                assertArrayEquals(ack, buf.copyOf(ack.size))
            }
            assertEquals(-1, input.read())
        }
    }

    @Test fun readAheadFitsOneEdnsReplyAfterTwoFullDownloadsAndAMtuOfPlainData() {
        val large = data(16_384)
        val prefix = data(100) + data(1400)
        val dns = codedEdnsPacket(true, size = 1260)
        for (accept in listOf(false, true)) {
            val source = (large + large + prefix + dns + ack).inputStream()
            val relay = BluetoothRelay(source, Transport.CODED)
            val input = DataInputStream(relay)
            repeat(2) { assertEquals(large.size, Frames.read(input, buf)) }
            assertEquals(ack.size, source.available())
            var attempts = 0
            relay.takeBufferedControl { bytes, offset, size ->
                attempts++
                assertArrayEquals(dns, bytes.copyOfRange(offset, offset + size))
                accept
            }
            assertEquals(1, attempts)
            assertEquals(ack.size, source.available())
            relay.transport(Transport.AWARE)
            assertArrayEquals(if (accept) prefix + ack else prefix + dns + ack, input.readBytes())
        }
    }

    @Test fun partialOrUnexpectedUdpNeverMovesNorRefillsTheBuffer() {
        val dns = codedEdnsPacket(true, size = 1260)
        val sample = data(100)
        val invalid = listOf(
            dns.copyOf(39), dns.copyOf(40), dns.copyOf(1259), codedEdnsPacket(true, size = 1261),
            dns.clone().apply { this[6] = 0x20 }, dns.clone().apply { this[7] = 1 },
            dns.clone().apply { this[21] = 54 }, dns.clone().apply { this[24] = 0 },
            dns.clone().apply { this[30] = 1 }, sample + sample + sample + dns, data(1501) + dns
        )
        for (tail in invalid) {
            var reads = 0
            val source = object : InputStream() {
                override fun read() = error("Unexpected single byte read")
                override fun available() = error("Unexpected estimate")
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    if (++reads > 1) return -1
                    return (sample + tail).also { it.copyInto(bytes, off) }.size
                }
            }
            val relay = BluetoothRelay(source, Transport.CODED)
            val input = DataInputStream(relay)
            assertEquals(sample.size, Frames.read(input, buf))
            relay.takeBufferedControl { _, _, _ -> error("Invalid DNS candidate") }
            assertEquals(1, reads)
            input.readFully(buf, 0, tail.size)
            assertArrayEquals(tail, buf.copyOf(tail.size))
        }
    }

    @Test fun transportChangesKeepUnreadPacketsAndApplyNewBatchLimitsImmediately() {
        val data = relayTcpPacket(100)
        val bytes = data + List(14) { ack }.reduce(ByteArray::plus) + data
        val relay = BluetoothRelay(bytes.inputStream(), Transport.CLASSIC)
        val input = DataInputStream(relay)
        assertEquals(data.size, Frames.read(input, buf))
        fun next() = relay.appendAcks(buf, Frames.read(input, buf))
        relay.transport(Transport.CODED)
        assertEquals(4 * 40, next())
        relay.transport(Transport.AWARE)
        relay.takeBufferedAck { _, _ -> error("Aware must not look ahead") }
        assertEquals(40, next())
        relay.transport(Transport.CLASSIC)
        relay.takeBufferedAck { _, _ -> error("Classic must not look ahead") }
        assertEquals(8 * 40, next())
        relay.transport(Transport.CODED)
        relay.takeBufferedAck { _, _ -> false }
        assertEquals(40, next())
        relay.takeBufferedAck { _, _ -> error("Data is not an ACK") }
        assertEquals(data.size, Frames.read(input, buf))
        assertArrayEquals(data, buf.copyOf(data.size))
        assertEquals(-1, input.read())
    }

    @Test fun neverCombinesControlFlagsDataFragmentsOrInvalidFrames() {
        val invalid = ack.clone().apply { this[0] = 3 }
        for (other in listOf(ack.clone().apply { this[9] = 17 }, relayTcpPacket(40, flags = 0x12),
            relayTcpPacket(41, flags = 0x10), ack.clone().apply { this[7] = 1 },
            ack.clone().apply { this[6] = 0x20 }, ack.clone().apply { this[32] = 0x60 }, invalid)) {
            val relay = BluetoothRelay((ack + other + ack).inputStream(), Transport.CLASSIC)
            val incoming = DataInputStream(relay)
            fun next() = relay.appendAcks(buf, Frames.read(incoming, buf))
            assertEquals(40, next())
            if (other === invalid) assertThrows(IOException::class.java) { next() }
            else {
                assertEquals(other.size, next())
                assertArrayEquals(other, buf.copyOf(other.size))
                assertEquals(40, next())
            }
        }
    }
}
