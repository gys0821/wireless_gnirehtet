package io.github.gys0821.wgni

import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

// Independent reference, folding after every byte and building the
// TCP pseudo-header explicitly, including for odd payload sizes.
private fun checksum(bytes: ByteArray): Int {
    var sum = 0
    bytes.forEachIndexed { i, b ->
        val value = b.toInt() and 255
        sum += if (i % 2 == 0) value shl 8 else value
        if (sum > 65535) sum -= 65535
    }
    return sum xor 65535
}

private fun tcpChecksum(bytes: ByteArray): Int {
    val length = bytes.size - 20
    val input = ByteBuffer.allocate(12 + length)
        .put(bytes, 12, 8).put(0).put(6).putShort(length.toShort())
        .put(bytes, 20, length)
    return checksum(input.array())
}

internal fun sealRelayPacket(bytes: ByteArray): ByteArray {
    val buffer = ByteBuffer.wrap(bytes)
    buffer.putShort(10, 0).putShort(36, 0)
    buffer.putShort(10, checksum(bytes.copyOf(20)).toShort())
    buffer.putShort(36, tcpChecksum(bytes).toShort())
    return bytes
}

internal fun relayTcpPacket(size: Int, flags: Int = 0x18, df: Boolean = true): ByteArray {
    val buffer = ByteBuffer.allocate(size)
        .put(0x45).put(0x2e).putShort(size.toShort()).putShort(0xfffe.toShort())
        .putShort((if (df) 0x4000 else 0).toShort()).put(51).put(6).putShort(0)
        .putInt(0xcb007105.toInt()).putInt(0x0a000002)
        .putShort(443).putShort(55100.toShort()).putInt(0xffffff00.toInt()).putInt(0x89675522.toInt())
        .put(0x50).put(flags.toByte()).putShort(0xffff.toShort()).putShort(0).putShort(0)
    for (i in 40 until size) buffer.put(((i * 29 + 101) xor (i ushr 4)).toByte())
    return sealRelayPacket(buffer.array())
}

internal fun codedSynPacket(
    port: Short = 444,
    options: ByteArray = byteArrayOf(2, 4, 5, 0xb4.toByte(), 4, 2, 8, 10, 0, 0, 0, 1, 0, 0, 0, 0, 1, 3, 3, 7)
): ByteArray {
    val bytes = relayTcpPacket(40 + options.size, 2)
    ByteBuffer.wrap(bytes).putShort(20, port).putInt(28, 0)
    bytes[32] = ((20 + options.size) * 4).toByte()
    options.copyInto(bytes, 40)
    return sealRelayPacket(bytes)
}

class CodedTcpTest {
    private var now = 0L
    private val download = CodedTcp { now }

    @Test fun onlyCompleteOpeningPacketsWithIntactChecksumsQualify() {
        val syn = codedSynPacket()
        val reply = relayTcpPacket(40, 0x12)
        for ((bytes, fromRelay) in listOf(syn to false, codedSynPacket(options = byteArrayOf()) to false,
            reply to true)) {
            assertTrue(CodedTcp.validSyn(bytes.copyOf(65535), bytes.size, fromRelay))
            assertFalse(CodedTcp.validSyn(bytes, bytes.size + 1, fromRelay))
            assertFalse(CodedTcp.validSyn(bytes, bytes.size, !fromRelay))
            for (index in listOf(10, 36)) {
                val broken = bytes.clone().apply { this[index] = (this[index].toInt() xor 1).toByte() }
                assertFalse(CodedTcp.validSyn(broken, broken.size, fromRelay))
            }
            for ((index, value) in listOf(0 to 0x46, 6 to 0x20, 7 to 1, 32 to 0x51, 33 to 3, 38 to 1)) {
                val broken = sealRelayPacket(bytes.clone().apply { this[index] = value.toByte() })
                assertFalse(CodedTcp.validSyn(broken, broken.size, fromRelay))
            }
        }
        assertFalse(CodedTcp.validSyn(relayTcpPacket(41, 0x12), 41, true))
        val data = sealRelayPacket(syn.clone().apply { this[32] = 0x50 })
        assertFalse(CodedTcp.validSyn(data, data.size, false))
    }

    @Test fun openingOptionsAreBoundedAndNeverInferredFromTrailingBufferBytes() {
        for (options in listOf(byteArrayOf(1, 1, 0, 0), byteArrayOf(2, 4, 5, 64), byteArrayOf(4, 2, 1, 1))) {
            val p = codedSynPacket(options = options)
            assertTrue(CodedTcp.validSyn(p, p.size, false))
        }
        for (options in listOf(byteArrayOf(0, 0, 0, 1), byteArrayOf(1, 1, 1, 2), byteArrayOf(1, 1, 2, 4),
            byteArrayOf(2, 4, 0, 0), byteArrayOf(3, 3, 15, 0), byteArrayOf(4, 2, 4, 2),
            byteArrayOf(8, 4, 0, 0), byteArrayOf(34, 4, 0, 0), byteArrayOf(2, 0, 1, 1))) {
            val p = codedSynPacket(options = options)
            assertFalse(CodedTcp.validSyn(p.copyOf(65535), p.size, false))
        }
    }

    private fun sample(vararg delays: Long) {
        val frame = relayTcpPacket(768)
        for (delay in delays) {
            assertEquals(1, download.forward(frame, frame.size) { _, _ -> now += delay })
        }
    }

    @Test fun twoLongWritesInFourReduceOneStepAndIdleClearsTheHistory() {
        sample(999, 999, 1000, 999, 999, 999, 1000)
        assertEquals(1500, download.limit)
        now += 5_000
        sample(1000, 999, 999)
        assertEquals(1500, download.limit)
        sample(1000)
        assertEquals(1024, download.limit)
        sample(5000)
        assertEquals(1024, download.limit)
        sample(5000, 5000, 5000)
        assertEquals(768, download.limit)
        assertEquals(1500, CodedTcp().limit)
    }

    @Test fun recoveryRequiresEightConsecutiveQuickWritesAndTwoSecondsPerStep() {
        sample(1000, 1000, 1000, 1000)
        repeat(7) { sample(400) }
        assertEquals(768, download.limit)
        sample(401)
        repeat(7) { sample(400) }
        assertEquals(768, download.limit)
        now += 5_000
        sample(400)
        assertEquals(768, download.limit)
        repeat(7) { sample(400) }
        assertEquals(1024, download.limit)
        repeat(8) { sample(200) }
        assertEquals(1024, download.limit)
        sample(400)
        assertEquals(1500, download.limit)
    }

    @Test fun limitChangesWithinOneRelayPacketPreservePayloadSequenceFlagsAndChecksums() {
        checkChangingLimits(download, 1024)
    }

    @Test fun recomputesAlignmentWhenTheAdaptiveLimitFallsOrRecoversMidPacket() {
        checkChangingLimits(CodedTcp(maxTx = 1024) { now }, 1006)
    }

    private fun checkChangingLimits(download: CodedTcp, medium: Int) {
        val input = relayTcpPacket(32_767)
        val original = input.clone()
        val caps = listOf(1500, 1500, medium, medium) + List(8) { 768 } + List(8) { medium }
        var offset = 40
        var index = 0
        val count = download.forward(input, input.size) { segment, size ->
            assertEquals(minOf(caps.getOrNull(index) ?: 1500, input.size - offset + 40), size)
            val frame = segment.copyOf(size)
            val end = offset + size - 40
            assertEquals(0, checksum(frame.copyOf(20)))
            assertEquals(0, tcpChecksum(frame))
            val header = ByteBuffer.wrap(frame)
            assertEquals(size, header.getShort(2).toInt() and 0xffff)
            assertEquals((0xfffe + index).toShort(), header.getShort(4))
            assertEquals((0xffffff00L + offset - 40).toInt(), header.getInt(24))
            assertEquals(if (end == input.size) 0x18 else 0x10, frame[33].toInt())
            assertArrayEquals(original.copyOfRange(offset, end), frame.copyOfRange(40, size))
            now += if (index < 4) 1_000L else 250L
            offset = end
            index++
        }
        assertEquals(index, count)
        assertEquals(input.size, offset)
        assertEquals(1500, download.limit)
        assertArrayEquals(original, input)
    }

    private fun segments(maxTx: Int?, size: Int = 16_384, cap: Int = 1500): List<Int> {
        val sender = CodedTcp(maxTx) { now }
        val slow = relayTcpPacket(768)
        repeat(when (cap) { 1500 -> 0; 1024 -> 2; else -> 4 }) {
            sender.forward(slow, slow.size) { _, _ -> now += 1_000 }
        }
        val packet = relayTcpPacket(size)
        val sizes = mutableListOf<Int>()
        sender.forward(packet, size) { _, n ->
            sizes.add(n)
            now += 500 // Neither raise nor lower the adaptive limit.
        }
        assertEquals(cap, sender.limit)
        return sizes
    }

    @Test fun fitsEncryptedRecordsToCocWithoutAddingHeadersOrChangingTheAdaptiveLimit() {
        val before = segments(null, cap = 1024)
        val after = segments(1024, cap = 1024)
        assertEquals(List(16) { 1024 } + 640, before)
        assertEquals(List(16) { 1006 } + 928, after)
        assertEquals(after, segments(512, cap = 1024))
        assertEquals(17_330, after.sumOf { it + BluetoothProtocol.RECORD_OVERHEAD })
        fun writes(sizes: List<Int>) = sizes.sumOf { (it + BluetoothProtocol.RECORD_OVERHEAD + 1023) / 1024 }
        assertEquals(33, writes(before))
        assertEquals(17, writes(after))
    }

    @Test fun skipsAlignmentForInvalidSizesLargeTrimsAndTheMinimumSegment() {
        val before = segments(null)
        for (tx in listOf(Int.MIN_VALUE, -1, 0, 16, 512, 1485, 1518, 65535, Int.MAX_VALUE)) {
            assertEquals("maxTx=$tx", before, segments(tx))
        }
        assertEquals(1468, segments(1486).first()) // Exactly 32 bytes can be trimmed.
        assertEquals(segments(null, cap = 768), segments(768, cap = 768))
        assertEquals(listOf(1500), segments(1500, size = 1500))
    }

    @Test fun rejectsExtraTcpRecordsAndSavingsCancelledByTheTail() {
        // Trimming the 18-byte overflow would turn two full packets into three.
        assertEquals(listOf(1500, 1500), segments(1500, size = 2960))
        // 1518 + 125 becomes 1500 + 143. Both need 14 underlying writes.
        assertEquals(listOf(1500, 107), segments(125, size = 1567))
    }

    @Test fun timeSpentSendingOtherAcksDoesNotReduceTheSegmentLimit() {
        val packet = relayTcpPacket(16_384)
        var gaps = 0
        val count = download.forward(packet, packet.size, { gaps++; now += 1_200 }) { _, _ -> now += 20 }
        assertEquals(12, count)
        assertEquals(count - 1, gaps)
        assertEquals(1500, download.limit)
    }

    @Test fun excludesTinyTailsAndIneligiblePacketsFromWriteHistory() {
        val udp = relayTcpPacket(1500).apply { this[9] = 17 }
        repeat(2) {
            unchanged(udp, delay = 1000)
            unchanged(relayTcpPacket(1500).apply { this[40] = 0 }, delay = 1000)
        }
        assertEquals(1500, download.limit)
        sample(1000, 1000, 1000, 1000)
        repeat(8) {
            unchanged(udp, delay = 300)
            unchanged(relayTcpPacket(40, flags = 0x10), delay = 300)
            unchanged(relayTcpPacket(767), delay = 300)
        }
        assertEquals(768, download.limit)
        val sizes = mutableListOf<Int>()
        val frame = relayTcpPacket(1500)
        download.forward(frame, frame.size) { _, n -> sizes.add(n) }
        assertEquals(listOf(768, 768, 44), sizes)
    }

    @Test fun splitsRelayPacketsAtMtuPreservingBytesAndWrappingSequenceAndId() {
        for (size in listOf(1501, 2959, 2960, 2961, 16383, 16384, 65535)) {
            for (flags in listOf(0x10, 0x18)) {
                val input = relayTcpPacket(size, flags, df = flags == 0x18).copyOf(65535)
                input.fill(0x5a, size)
                val original = input.clone()
                var offset = 40
                var index = 0
                val count = download.forward(input, size) { segment, n ->
                    val end = minOf(size, offset + 1460)
                    assertEquals(40 + end - offset, n)
                    val frame = segment.copyOf(n)
                    assertEquals(0, checksum(frame.copyOf(20)))
                    assertEquals(0, tcpChecksum(frame))
                    val expected = original.copyOf(n)
                    original.copyInto(expected, 40, offset, end)
                    ByteBuffer.wrap(expected)
                        .putShort(2, n.toShort())
                        .putShort(4, (0xfffe + index).toShort())
                        .putInt(24, (0xffffff00L + offset - 40).toInt())
                        .put(33, (if (end == size) flags else 0x10).toByte())
                    assertArrayEquals(sealRelayPacket(expected), frame)
                    offset = end
                    index++
                }
                assertEquals((size - 40 + 1459) / 1460, count)
                if (size == 16384) assertEquals(12, count)
                assertEquals(index, count)
                assertEquals(size, offset)
                assertArrayEquals(original, input)
            }
        }
    }

    private fun unchanged(input: ByteArray, size: Int = input.size, delay: Long = 0) {
        val original = input.clone()
        var calls = 0
        val count = download.forward(input, size) { sent, n ->
            assertSame(input, sent)
            assertEquals(size, n)
            now += delay
            calls++
        }
        assertEquals(1, calls)
        assertEquals(1, count)
        assertArrayEquals(original, input)
    }

    @Test fun smallAndTruncatedFramesPassThrough() {
        unchanged(ByteArray(0))
        for (size in listOf(40, 1499, 1500)) unchanged(relayTcpPacket(size).copyOf(16384), size)
        unchanged(relayTcpPacket(16384), 16383)
        unchanged(relayTcpPacket(16384).copyOf(16385))
    }

    @Test fun skipsUdpFragmentsOptionsReservedBitsAndUnsupportedFlags() {
        val udp = relayTcpPacket(2001)
        ByteBuffer.wrap(udp).put(9, 17).putShort(24, 1981).putShort(26, 0)
        unchanged(sealRelayPacket(udp))
        for ((at, value) in listOf(
            0 to 0x46, 0 to 0x65, 6 to 0x80, 6 to 0x20, 7 to 1,
            32 to 0x60, 32 to 0x51, 32 to 0x40, 39 to 1,
            33 to 0, 33 to 8, 33 to 0x12, 33 to 0x19, 33 to 0x14,
            33 to 0x30, 33 to 0x50, 33 to 0x90
        )) {
            unchanged(sealRelayPacket(relayTcpPacket(2001).apply { this[at] = value.toByte() }))
        }
    }

    @Test fun doesNotRepairCorruptHeadersPayloadOrPseudoHeader() {
        for (at in listOf(10, 36, 40, 2000)) {
            unchanged(relayTcpPacket(2001).apply { this[at] = (this[at].toInt() xor 1).toByte() })
        }
        val stale = relayTcpPacket(2001)
        val buffer = ByteBuffer.wrap(stale).put(15, 7).putShort(10, 0)
        buffer.putShort(10, checksum(stale.copyOf(20)).toShort())
        unchanged(stale)
    }

    @Test fun sendFailureStopsBeforeTheNextSegment() {
        val error = IOException("closed")
        var calls = 0
        val caught = assertThrows(IOException::class.java) {
            download.forward(relayTcpPacket(16384), 16384) { _, _ ->
                calls++
                if (calls == 2) throw error
            }
        }
        assertSame(error, caught)
        assertEquals(2, calls)
    }
}
