package io.github.gys0821.wgni

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// The SDP / LE service UUID is public. Authenticate the code and encrypt all
// application data even when the Bluetooth link itself is unpaired.
internal object BluetoothProtocol {
    private val random = SecureRandom()
    private val codingPrefix = "WGCOD1".toByteArray()
    private val companionMarker = "WGAWR1".toByteArray()
    // Keep Classic's existing offset and LE's coding and companion slots.
    // Only a mutually advertised marker permits tagged packets.
    private val classicRoutesMarker = "WGRTE1".toByteArray()
    private val codedRoutesMarker = "WGR2".toByteArray()
    private const val MAX_RECORD = 16384
    private const val TAG_BYTES = 16
    const val RECORD_OVERHEAD = 2 + TAG_BYTES
    private const val NONCE_BYTES = 12

    private fun domain(transport: Transport): String {
        require(transport.isBluetooth)
        return "WGB2/${transport.name}/fixed/"
    }

    private fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, algorithm))
        doFinal(data)
    }

    fun serviceId(transport: Transport, code: String): UUID =
        identifier(code, domain(transport) + "service/")

    // Neither the public forward SDP record nor a BLE advertisement can derive
    // the reverse listener's UUID. WG03 uses the current standby secret here.
    fun reverseId(code: String) = identifier(code, domain(Transport.CLASSIC) + "reverse/")
    fun beaconId(code: String) = identifier(code, domain(Transport.CLASSIC) + "beacon/")

    // Existing fixed-code peers always use this historical label for the
    // outer, public role advertisement. The input is the beacon UUID, never
    // a pairing code. Changing the label would break their scan filters.
    fun beaconRoleId(service: UUID, provider: Boolean): UUID {
        val role = if (provider) "provider" else "reverse"
        return identifier("WGNI/beacon/$role/$service", "WGB2/CLASSIC/once/service/")
    }

    private fun identifier(code: String, label: String): UUID {
        val bytes = hmac(code.toByteArray(), label.toByteArray())
        // RFC 9562 UUIDv8
        bytes[6] = (bytes[6].toInt() and 0x0f or 0x80).toByte()
        bytes[8] = (bytes[8].toInt() and 0x3f or 0x80).toByte()
        return ByteBuffer.wrap(bytes).run { UUID(long, long) }
    }

    fun authenticate(
        peer: PeerStream, host: Boolean, transport: Transport, code: String,
        companion: Boolean = false, classicRoutes: Boolean = false
    ): PeerStream {
        val context = domain(transport)
        val secret = code.toByteArray()
        fun header(provider: Boolean) = (if (provider) "WGB2A" else "WGB2B").toByteArray()
        fun proof(sender: ByteArray, receiver: ByteArray) =
            hmac(secret, (context + "proof/").toByteArray() + sender + receiver)

        // Sender first in each proof prevents reflection. Read exactly the
        // handshake because the first encrypted record may already be queued.
        // Older WGB2 peers accept any 32-byte challenge. Capabilities are
        // covered by both proofs and leave at least 16 fresh random bytes.
        val challenge = ByteArray(32).also(random::nextBytes)
        val coded = transport == Transport.CODED
        if (coded) codingPrefix.copyInto(challenge)
        val companionOffset = if (coded) codingPrefix.size else 0
        if (companion) companionMarker.copyInto(challenge, companionOffset)
        val routeOffset = companionOffset + companionMarker.size
        val routeMarker = if (coded) codedRoutesMarker else classicRoutesMarker
        if (classicRoutes) routeMarker.copyInto(challenge, routeOffset)
        val local = header(host) + challenge
        peer.output.write(local)
        peer.output.flush()
        val remote = ByteArray(local.size).also(peer.input::readFully)
        val expected = header(!host)
        if (!remote.copyOf(expected.size).contentEquals(expected)) throw IOException("Bluetooth hello")
        peer.output.write(proof(local, remote))
        peer.output.flush()
        val received = ByteArray(32).also(peer.input::readFully)
        if (!MessageDigest.isEqual(proof(remote, local), received)) throw IOException("Bluetooth proof")

        // RFC 5869 HKDF-SHA256. Extract with both fresh hellos in A,B order
        // as salt. Each purpose uses one separately labeled expansion block.
        val salt = if (host) local + remote else remote + local
        val prk = hmac(salt, secret)
        fun expand(label: String) = hmac(prk, (context + label).toByteArray() + 1.toByte())
        fun key(senderIsA: Boolean): SecretKeySpec {
            val direction = if (senderIsA) "A-to-B" else "B-to-A"
            return SecretKeySpec(expand("AES-256-GCM/$direction"), "AES")
        }
        fun advertised(marker: ByteArray, offset: Int) =
            marker.indices.all { remote[expected.size + offset + it] == marker[it] }
        val companionCode = if (companion && advertised(companionMarker, companionOffset)) {
            Base64.getUrlEncoder().withoutPadding().encodeToString(expand("Wi-Fi-Aware/companion/v1"))
        } else null
        val records = Records(peer)
        return PeerStream(peer.socket, records.input(key(!host)), records.output(key(host)),
            codedHints = coded && advertised(codingPrefix, 0), companionCode = companionCode, buffered = true,
            classicRoutes = classicRoutes && advertised(routeMarker, routeOffset))
    }

    // Each direction has its own implicit sequence number. Only the big-endian
    // length is sent in clear. Both sequence and length are authenticated.
    private class Direction(private val key: SecretKeySpec, private val mode: Int) {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val aad = ByteBuffer.allocate(NONCE_BYTES + 2)
        private var sequence = 0L

        fun next(size: Int): Cipher {
            if (sequence >= 1L shl 32) throw IOException("Bluetooth key exhausted")
            // The nonce starts with four zero bytes. GCMParameterSpec copies
            // the 12-byte IV. AAD remains nonce || length, in network order.
            aad.putLong(4, sequence++)
            aad.putShort(NONCE_BYTES, size.toShort())
            cipher.init(mode, key, GCMParameterSpec(TAG_BYTES * 8, aad.array(), 0, NONCE_BYTES))
            cipher.updateAAD(aad.array())
            return cipher
        }
    }

    private class Records(private val raw: PeerStream) {
        @Volatile private var failed = false

        // Any partial write, invalid tag or truncation ends both directions.
        // An interrupted record must never be resumed or retried with the same IV.
        private inline fun <T> guarded(block: () -> T): T {
            if (failed) throw IOException("Bluetooth stream failed")
            return try {
                block()
            } catch (e: Exception) {
                failed = true
                runCatching { raw.socket.close() }
                if (e is IOException) throw e
                throw IOException("Bluetooth record", e)
            }
        }

        // Keep separate stream locks and buffers so a blocked read cannot
        // stall writes. Cipher input, output and caller data never overlap.
        fun input(key: SecretKeySpec) = object : InputStream() {
            private val receive = Direction(key, Cipher.DECRYPT_MODE)
            private val encrypted = ByteArray(MAX_RECORD + RECORD_OVERHEAD)
            private var cursor = 0
            private var end = 0
            // Conscrypt can require room for the whole ciphertext including
            // the tag, even though the final plaintext is shorter.
            private val packet = ByteArray(MAX_RECORD + TAG_BYTES)
            private var offset = 0
            private var limit = 0

            // Let a single socket read include the header, payload and any
            // following records. Wait only for the bytes of the current record.
            private fun ensure(count: Int) {
                if (end - cursor >= count) return
                if (cursor > 0) {
                    if (cursor < end) encrypted.copyInto(encrypted, 0, cursor, end)
                    end -= cursor
                    cursor = 0
                }
                while (end < count) {
                    val n = raw.input.read(encrypted, end, encrypted.size - end)
                    if (n < 0) throw EOFException("Bluetooth stream closed")
                    if (n == 0) throw IOException("Empty Bluetooth read")
                    end += n
                }
            }

            private fun fill() {
                if (offset < limit) return
                ensure(2)
                val size = (encrypted[cursor].toInt() and 255) * 256 + (encrypted[cursor + 1].toInt() and 255)
                if (size !in 1..MAX_RECORD) throw IOException("Bluetooth record length")
                val total = size + RECORD_OVERHEAD
                ensure(total)
                // Publish no bytes until doFinal verifies the complete record.
                val written = receive.next(size).doFinal(encrypted, cursor + 2, size + TAG_BYTES, packet, 0)
                if (written != size) throw IOException("Bluetooth plaintext length")
                cursor += total
                limit = written
                offset = 0
            }

            @Synchronized override fun available() = limit - offset

            @Synchronized override fun read() = guarded {
                fill()
                packet[offset++].toInt() and 255
            }

            @Synchronized override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
                if (len == 0) return 0
                return guarded {
                    fill()
                    val count = minOf(len, limit - offset)
                    packet.copyInto(b, off, offset, offset + count)
                    offset += count
                    count
                }
            }
        }

        fun output(key: SecretKeySpec) = object : OutputStream() {
            private val send = Direction(key, Cipher.ENCRYPT_MODE)
            private val frame = ByteArray(MAX_RECORD + RECORD_OVERHEAD)
            private val single = ByteArray(1)

            @Synchronized override fun write(b: Int) {
                single[0] = b.toByte()
                write(single, 0, 1)
            }

            @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
                if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
                var offset = off
                while (offset < off + len) {
                    val size = minOf(MAX_RECORD, off + len - offset)
                    guarded {
                        frame[0] = (size ushr 8).toByte()
                        frame[1] = size.toByte()
                        val written = send.next(size).doFinal(b, offset, size, frame, 2)
                        if (written != size + TAG_BYTES) throw IOException("Bluetooth ciphertext length")
                        raw.output.write(frame, 0, 2 + written)
                    }
                    offset += size
                }
            }

            @Synchronized override fun flush() = guarded { raw.output.flush() }
        }
    }
}
