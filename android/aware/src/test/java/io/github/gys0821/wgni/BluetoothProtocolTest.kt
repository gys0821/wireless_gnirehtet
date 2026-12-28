package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class BluetoothProtocolTest {
    private val code = "ABCDEFGHJKLMNPQR"
    private val message = "WG01 confidential test payload".toByteArray()

    @Test fun publicServiceIdsAreStableAndScoped() {
        val id = BluetoothProtocol.serviceId(Transport.CLASSIC, code)
        assertEquals("b82f5db4-db60-8fc1-9e0b-897b85418adb", id.toString())
        assertEquals("22b97cb9-477e-810c-af8f-5ddaf09d6636", BluetoothProtocol.serviceId(Transport.CODED, code).toString())
        assertEquals("52bf83cf-ff2f-8d0a-bb92-246413317e5b", BluetoothProtocol.reverseId(code).toString())
        val beacon = BluetoothProtocol.beaconId(code)
        assertEquals("e4b08a47-e9fb-8e9a-8b00-3200d0c29e17", beacon.toString())
        assertEquals("e95f0298-07c8-8d94-98d3-d97366d7d46b",
            BluetoothProtocol.beaconRoleId(beacon, provider = true).toString())
        assertEquals("9254a037-8ff0-8e9d-a533-74aab3619434",
            BluetoothProtocol.beaconRoleId(beacon, provider = false).toString())
        assertNotEquals(id, BluetoothProtocol.serviceId(Transport.CLASSIC, code.reversed()))
    }

    // By default fragment every read, even the proof and tag.
    // Tests can substitute, reorder, concatenate and truncate records in flight.
    private class Channel(val tamper: Boolean = false, val alterGreeting: Int? = null) : OutputStream() {
        val sent = ByteArrayOutputStream()
        val pending = LinkedBlockingQueue<ByteArray>()
        var writeBuffer: ByteArray? = null
        var readBuffer: ByteArray? = null
        var reads = 0
        var maxRead = 3
        var interruptWrite = false
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(bytes: ByteArray, offset: Int, size: Int) {
            writeBuffer = bytes
            if (interruptWrite) {
                sent.write(bytes, offset, 1)
                throw IOException("Partial write")
            }
            val chunk = bytes.copyOfRange(offset, offset + size)
            if (alterGreeting != null && sent.size() == 0) chunk[alterGreeting]++
            if (tamper && sent.size() == 37) chunk[0] = chunk[0].inc()
            sent.write(chunk)
            pending.add(chunk)
        }

        val input = object : InputStream() {
            private var part = byteArrayOf().inputStream()
            private fun current(): InputStream {
                if (part.available() == 0) {
                    val bytes = pending.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("Missing bytes")
                    part = bytes.inputStream()
                }
                return part
            }
            override fun read(): Int {
                reads++
                return current().read()
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                readBuffer = b
                return current().read(b, off, minOf(maxRead, len))
            }
        }
    }

    private inner class Session(
        transport: Transport = Transport.CLASSIC, peerTransport: Transport = transport,
        peerCode: String = code, peerHost: Boolean = false, tamper: Boolean = false,
        companion: Boolean = false, peerCompanion: Boolean = companion, alterGreeting: Int? = null,
        routes: Boolean = false, peerRoutes: Boolean = routes
    ) {
        val toA = Channel(tamper, alterGreeting)
        val toB = Channel()
        var closedB = false
        val rawA = PeerStream(Closeable {}, toA.input, toB)
        val rawB = PeerStream(Closeable { closedB = true }, toB.input, toA)
        val resultA: Result<PeerStream>
        val resultB: Result<PeerStream>
        val a get() = resultA.getOrThrow()
        val b get() = resultB.getOrThrow()

        init {
            val host = FutureTask {
                runCatching { BluetoothProtocol.authenticate(rawA, true, transport, code, companion, routes) }
            }
            thread(isDaemon = true) { host.run() }
            resultB = runCatching {
                BluetoothProtocol.authenticate(rawB, peerHost, peerTransport, peerCode, peerCompanion, peerRoutes)
            }
            resultA = host.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun mutualProofWorksOnBothBearersAndCannotBeReplayed() {
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            val s = Session(transport)
            assertSame(s.rawA.socket, s.a.socket)
            assertSame(s.rawB.socket, s.b.socket)
            val recorded = s.toA.sent.toByteArray()
            val replay = PeerStream(Closeable {}, recorded.inputStream(), ByteArrayOutputStream())
            assertThrows(IOException::class.java) {
                BluetoothProtocol.authenticate(replay, true, transport, code)
            }
            s.a.output.write(message)
            s.b.output.write(message)
            val first = s.toB.pending.single()
            assertFalse(first.contentEquals(s.toA.pending.single()))
            assertFalse(s.toA.sent.toString("ISO-8859-1").contains(code))
            assertFalse(s.toB.sent.toString("ISO-8859-1").contains(message.toString(Charsets.US_ASCII)))
            assertArrayEquals(message, ByteArray(message.size).also(s.a.input::readFully))
            assertArrayEquals(message, ByteArray(message.size).also(s.b.input::readFully))
            s.a.output.write(message)
            assertFalse(first.contentEquals(s.toB.pending.single()))
        }
    }

    @Test fun wrongCodeRoleBearerAndModifiedProofAreRejected() {
        for (s in listOf(Session(peerCode = code.reversed()),
            Session(peerHost = true), Session(peerTransport = Transport.CODED))) {
            assertTrue(s.resultA.exceptionOrNull() is IOException)
            assertTrue(s.resultB.exceptionOrNull() is IOException)
        }
        assertTrue(Session(tamper = true).resultA.exceptionOrNull() is IOException)
    }

    @Test fun classicRoutesRequireMutualSupportAndCoexistWithTheCompanion() {
        for (method in listOf(Transport.CLASSIC, Transport.CODED)) {
            for (a in listOf(false, true)) for (b in listOf(false, true)) {
                val s = Session(method, companion = true, routes = a, peerRoutes = b)
                for (stream in listOf(s.a, s.b)) {
                    assertEquals(a && b && method == Transport.CLASSIC, stream.classicRoutes)
                    assertNotNull(stream.companionCode)
                    assertEquals(method == Transport.CODED, stream.codedHints)
                }
                s.b.output.write(message)
                assertArrayEquals(message, ByteArray(message.size).also(s.a.input::readFully))
            }
        }
        val altered = Session(routes = true, alterGreeting = 11)
        assertTrue(altered.resultA.exceptionOrNull() is IOException)
        assertTrue(altered.resultB.exceptionOrNull() is IOException)
    }

    @Test fun classicRoutesKeepEightAckEnvelopesInsideOneAuthenticatedRecord() {
        val s = Session(routes = true)
        val direct = RouteRef(0, 1)
        val vpn = RouteRef(1, 1)
        fun readyTable() = RouteTable(listOf(RouteGrant(APP_DIRECT_KEY, 0, 3),
            RouteGrant(APP_VPN_KEY, 1, 3))).apply { update(direct, true); update(vpn, true) }
        val items = List(8) { index ->
            RoutedWrite(relayTcpPacket(40, flags = 0x10), if (index % 2 == 0) direct else vpn) { true }
        }
        PeerWire(s.a, {}, { throw it }, routes = readyTable(), host = true).use { writer ->
            PeerWire(s.b, {}, { throw it }, routes = readyTable()).use { reader ->
                writer.start()
                reader.start()
                writer.writeClassicBatch(items)
                assertTrue(items.all { it.sent })
                assertEquals(394, s.toB.pending.single().size)
                val buf = ByteArray(40)
                for (item in items) {
                    assertEquals(40, reader.read(buf))
                    assertEquals(item.ref, reader.readRoute)
                    assertArrayEquals(item.bytes, buf)
                }
            }
        }
    }

    @Test fun awareCompanionRequiresBothPeersAndPreservesLegacyRecordsAndCoding() {
        for (method in listOf(Transport.CLASSIC, Transport.CODED)) {
            for (a in listOf(false, true)) for (b in listOf(false, true)) {
                val s = Session(method, companion = a, peerCompanion = b)
                for (peer in listOf(s.a, s.b)) {
                    assertEquals(a && b, peer.companionCode != null)
                    assertEquals(method == Transport.CODED, peer.codedHints)
                }
                val key = originalKey(s, method, "A-to-B")
                s.a.output.write(message)
                assertArrayEquals(originalRecord(key, 0L, message), s.toB.pending.single())
                assertArrayEquals(message, ByteArray(message.size).also(s.b.input::readFully))
            }
        }
    }

    @Test fun awareCompanionIsProofBoundAndDerivesOneFreshPassphrasePerSession() {
        val passphrases = mutableSetOf<String>()
        for (method in listOf(Transport.CLASSIC, Transport.CODED)) {
            val start = if (method == Transport.CODED) 11 else 5
            val altered = Session(method, companion = true, alterGreeting = start)
            assertTrue(altered.resultA.exceptionOrNull() is IOException)
            assertTrue(altered.resultB.exceptionOrNull() is IOException)
            repeat(2) {
                val s = Session(method, companion = true)
                val passphrase = requireNotNull(s.a.companionCode)
                assertTrue(passphrase == s.b.companionCode)
                assertTrue(passphrase.matches(Regex("[A-Za-z0-9_-]{43}")))
                assertTrue(passphrases.add(passphrase))
                val expected = expandedKey(s, method, "Wi-Fi-Aware/companion/v1")
                assertTrue(expected.contentEquals(Base64.getUrlDecoder().decode(passphrase)))
                for (channel in listOf(s.toA, s.toB)) {
                    val bytes = channel.sent.toByteArray()
                    assertEquals(37 + 32, bytes.size)
                    assertArrayEquals("WGAWR1".toByteArray(), bytes.copyOfRange(start, start + 6))
                    assertFalse(channel.sent.toString("ISO-8859-1").contains(passphrase))
                }
                assertFalse(s.a.toString().contains(passphrase))
                assertFalse(s.b.toString().contains(passphrase))
            }
        }
    }

    @Test fun boundedRecordsSpanLargeWritesAndPreserveTheByteStream() {
        val s = Session()
        val bytes = ByteArray(65537) { it.toByte() }
        s.a.output.write(bytes, 1, 65535)
        assertEquals(4, s.toB.pending.size)
        assertTrue(s.toB.pending.all { it.size <= 16384 + 18 })
        s.a.output.writeByte(3)
        val combined = s.toB.pending.fold(byteArrayOf()) { result, frame -> result + frame }
        s.toB.pending.clear()
        s.toB.pending.add(combined)
        val actual = ByteArray(bytes.size)
        s.b.input.readFully(actual, 1, 65535)
        assertArrayEquals(bytes, actual)
        assertEquals(3, s.b.input.readUnsignedByte())
    }

    @Test fun bulkReadsRetainCompleteRecordsAndCompactPartialHeadersOrBodies() {
        for (split in listOf(1, 11)) {
            val s = Session()
            val channel = s.toB.apply { maxRead = Int.MAX_VALUE; reads = 0 }
            fun frame(bytes: ByteArray): ByteArray {
                s.a.output.write(bytes)
                return channel.pending.remove()
            }
            fun expect(bytes: ByteArray, reads: Int) {
                assertArrayEquals(bytes, ByteArray(bytes.size).also(s.b.input::readFully))
                assertEquals(reads, channel.reads)
                assertEquals(0, s.b.input.available())
            }
            val full = ByteArray(16384) { it.toByte() }
            val control = byteArrayOf(2)
            val single = frame(full)
            val burst = frame(message) + frame(control)
            val tail = frame(full)
            val last = frame(control)
            val invalid = frame(message).apply { this[lastIndex]++ }
            channel.pending.add(single)
            channel.pending.add(burst + tail.copyOf(split))
            channel.pending.add(tail.copyOfRange(split, tail.size))
            // Send the valid frame first, followed by a bad tag in the same read.
            channel.pending.add(last + invalid)
            expect(full, 1)
            expect(message, 2)
            expect(control, 2)
            expect(full, 3)
            expect(control, 4)
            assertThrows(IOException::class.java) { s.b.input.read() }
            assertTrue(s.closedB)
            assertEquals(4, channel.reads)
        }
    }

    // Independently reproduce the original WGB2 bytes, including its two
    // updateAAD calls. A round trip alone would miss matching format changes.
    private fun expandedKey(s: Session, transport: Transport, label: String): ByteArray {
        fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, algorithm))
            doFinal(data)
        }
        val salt = s.toB.sent.toByteArray().copyOf(37) + s.toA.sent.toByteArray().copyOf(37)
        val info = "WGB2/${transport.name}/fixed/$label".toByteArray()
        return hmac(hmac(salt, code.toByteArray()), info + 1.toByte())
    }

    private fun originalKey(s: Session, transport: Transport, direction: String) =
        SecretKeySpec(expandedKey(s, transport, "AES-256-GCM/$direction"), "AES")

    private fun originalRecord(key: SecretKeySpec, sequence: Long, data: ByteArray): ByteArray {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(sequence).array()
        val header = ByteBuffer.allocate(2).putShort(data.size.toShort()).array()
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
            updateAAD(nonce)
            updateAAD(header)
            header + doFinal(data)
        }
    }

    @Test fun alternatingRecordSizesReuseBoundedBuffersAndMatchOriginalWireBytes() {
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            val s = Session(transport)
            val forward = originalKey(s, transport, "A-to-B")
            val reverse = originalKey(s, transport, "B-to-A")
            var previousWrite: ByteArray? = null
            var previousRead: ByteArray? = null
            val lengths = listOf(16384, 1, 257, 2, 1500, 255, 256, 16383, 1, 16384)
            for ((index, size) in lengths.withIndex()) {
                val data = ByteArray(size) { (it + index).toByte() }
                s.a.output.write(byteArrayOf())
                if (size == 1) s.a.output.writeByte(data[0].toInt())
                else s.a.output.write(byteArrayOf(42) + data, 1, size)
                assertArrayEquals(originalRecord(forward, index.toLong(), data), s.toB.pending.single())
                val actual = ByteArray(size + 2) { 42 }
                actual[1] = s.b.input.readByte()
                assertEquals(size - 1, s.b.input.available())

                // Leave plaintext pending on B while using the opposite direction.
                s.b.output.writeByte(index)
                assertArrayEquals(originalRecord(reverse, index.toLong(), byteArrayOf(index.toByte())), s.toA.pending.single())
                assertEquals(index, s.a.input.readUnsignedByte())
                if (size > 1) assertEquals(size - 1, s.b.input.read(actual, 2, size))
                assertArrayEquals(byteArrayOf(42) + data + byteArrayOf(42), actual)
                assertEquals(0, s.b.input.available())

                val write = requireNotNull(s.toB.writeBuffer)
                val read = requireNotNull(s.toB.readBuffer)
                assertTrue(write.size <= 16384 + 18 && read.size <= 16384 + 18)
                assertNotSame(write, s.toA.readBuffer)
                assertNotSame(read, s.toA.writeBuffer)
                if (index > 0) {
                    assertSame(previousWrite, write)
                    assertSame(previousRead, read)
                }
                previousWrite = write
                previousRead = read
            }
        }
    }

    @Test fun tagFailureAfterBufferReuseCannotExposeOldOrUnauthenticatedPlaintext() {
        val s = Session(Transport.CODED)
        val full = ByteArray(16384) { it.toByte() }
        s.a.output.write(full)
        assertArrayEquals(full, ByteArray(full.size).also(s.b.input::readFully))
        s.a.output.writeByte(3)
        s.toB.pending.single().apply { this[lastIndex]++ }
        s.a.output.write(message)
        val target = ByteArray(full.size) { 42 }
        assertThrows(IOException::class.java) { s.b.input.read(target) }
        assertTrue(target.all { it == 42.toByte() })
        assertEquals(0, s.b.input.available())
        assertTrue(s.closedB)
        assertThrows(IOException::class.java) { s.b.input.read() }
        assertThrows(IOException::class.java) { s.b.output.writeByte(1) }
        assertEquals(1, s.toB.pending.size)
    }

    @Test fun interruptedWriteNeverRetriesOrResumesAnotherRecord() {
        val s = Session()
        val before = s.toA.sent.size()
        s.toA.interruptWrite = true
        assertThrows(IOException::class.java) { s.b.output.write(ByteArray(32768)) }
        s.toA.interruptWrite = false
        assertTrue(s.closedB)
        assertThrows(IOException::class.java) { s.b.output.write(message) }
        assertThrows(IOException::class.java) { s.b.input.read() }
        assertEquals(before + 1, s.toA.sent.size())
    }

    @Test fun badLengthCiphertextTagAndTruncationFailClosedBeforeExposingBytes() {
        for (change in listOf<(ByteArray) -> ByteArray>(
            { byteArrayOf(0, 0) }, { byteArrayOf(0x40, 1) },
            { it.apply { this[1]-- } }, { it.apply { this[2]++ } },
            { it.apply { this[lastIndex]++ } }, { it.copyOf(it.size - 1) }
        )) {
            val s = Session()
            s.a.output.write(message)
            s.toB.pending.add(change(s.toB.pending.remove()))
            s.toB.pending.add(byteArrayOf()) // EOF for truncated records
            val actual = ByteArray(message.size)
            assertThrows(IOException::class.java) { s.b.input.read(actual) }
            assertArrayEquals(ByteArray(message.size), actual)
            assertTrue(s.closedB)
            assertThrows(IOException::class.java) { s.b.input.read() }
            assertThrows(IOException::class.java) { s.b.output.write(1) }
        }
    }

    @Test fun recordsCannotBeReplayedReorderedReflectedOrMovedBetweenSessions() {
        val s = Session()
        s.a.output.write(message)
        val first = s.toB.pending.single()
        s.b.input.readFully(ByteArray(message.size))
        s.toB.pending.add(first)
        assertThrows(IOException::class.java) { s.b.input.read() }
        s.toA.pending.add(first)
        assertThrows(IOException::class.java) { s.a.input.read() }

        val next = Session()
        next.toB.pending.add(first)
        assertThrows(IOException::class.java) { next.b.input.read() }
        val skipped = Session()
        skipped.a.output.write(message)
        skipped.a.output.write(message)
        skipped.toB.pending.remove()
        assertThrows(IOException::class.java) { skipped.b.input.read() }
    }
}
