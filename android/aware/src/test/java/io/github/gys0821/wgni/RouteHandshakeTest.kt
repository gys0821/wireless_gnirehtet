package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RouteHandshakeTest {
    private val direct = RouteGrant(APP_DIRECT_KEY, 0, 3)
    private val vpn = RouteGrant(APP_VPN_KEY, 1, 3)
    private val keys = setOf(APP_DIRECT_KEY, APP_VPN_KEY)
    private val d = byteArrayOf(6) + APP_DIRECT_KEY.toByteArray()
    private val v = byteArrayOf(11) + APP_VPN_KEY.toByteArray()
    private val request = byteArrayOf(2, 2) + d + v // REQUEST already consumed
    private val grant = byteArrayOf(11, 2, 2) + d + byteArrayOf(0, 0, 3) + v + byteArrayOf(0, 1, 3)

    private fun input(bytes: ByteArray) = DataInputStream(bytes.inputStream())
    private fun output() = DataOutputStream(ByteArrayOutputStream())

    @Test fun exchangeLeavesTheFollowingRelayIdUntouched() {
        val provider = ByteArrayOutputStream()
        val approved = RouteHandshake.accept(input(request), DataOutputStream(provider)) {
            assertEquals(keys, it)
            listOf(direct, vpn)
        }
        assertArrayEquals(grant, provider.toByteArray())
        val receiver = ByteArrayOutputStream()
        val replies = input(grant + byteArrayOf(1, 2, 3, 4))
        assertEquals(approved, RouteHandshake.request(replies, DataOutputStream(receiver), keys))
        assertArrayEquals(byteArrayOf(10) + request, receiver.toByteArray())
        assertEquals(0x01020304, replies.readInt())
    }

    @Test fun providerAcceptsLegacyReceiverAfterCheckingBothRouteKeys() {
        val oldRequest = request.clone().apply { this[0] = 1 }
        val oldGrant = grant.clone().apply { this[1] = 1 }
        val provider = ByteArrayOutputStream()
        val approved = RouteHandshake.accept(input(oldRequest), DataOutputStream(provider)) {
            assertEquals(keys, it)
            listOf(direct, vpn)
        }
        assertEquals(listOf(direct, vpn), approved)
        assertArrayEquals(oldGrant, provider.toByteArray())
        assertEquals(4, assertThrows(RouteHandshake.Rejected::class.java) {
            RouteHandshake.accept(input(oldRequest), output()) { null }
        }.reason)
    }

    @Test fun receiverRequestsBridgedVpnAndNeverRetriesWithAnUnbridgedProvider() {
        val oldGrant = grant.clone().apply { this[1] = 1 }
        for (reply in listOf(oldGrant, byteArrayOf(12, 2))) {
            val receiver = ByteArrayOutputStream()
            assertThrows(IOException::class.java) {
                RouteHandshake.request(input(reply), DataOutputStream(receiver), keys)
            }
            assertArrayEquals(byteArrayOf(10) + request, receiver.toByteArray())
        }
    }

    @Test fun rejectionClosesNegotiationInBothDirections() {
        for (reason in 1..4) {
            val bytes = ByteArrayOutputStream()
            val out = DataOutputStream(bytes)
            val rejected = assertThrows(RouteHandshake.Rejected::class.java) {
                when (reason) {
                    2 -> RouteHandshake.accept(input(byteArrayOf(3)), out) { error("Bad version") }
                    4 -> RouteHandshake.accept(input(request), out) { null }
                    else -> RouteHandshake.reject(out, reason)
                }
            }
            assertEquals(reason, rejected.reason)
            assertArrayEquals(byteArrayOf(12, reason.toByte()), bytes.toByteArray())
            assertEquals(reason, assertThrows(RouteHandshake.Rejected::class.java) {
                RouteHandshake.request(input(bytes.toByteArray()), output(), keys)
            }.reason)
        }
    }

    @Test fun malformedRequestsNeverReachApproval() {
        val invalid = listOf(
            byteArrayOf(1, 0), byteArrayOf(1, 33), byteArrayOf(1, 1, 65), byteArrayOf(1, 1, 0),
            byteArrayOf(1, 2) + d + d, byteArrayOf(1, 1, 1, 65), byteArrayOf(1, 1, 1, -1),
            byteArrayOf(1, 1, 1, 97)
        ) + request.indices.map { request.copyOf(it) }
        for (bytes in invalid) {
            assertThrows(IOException::class.java) {
                RouteHandshake.accept(input(bytes), output()) { error("Invalid request") }
            }
        }
    }

    @Test fun localInvalidSelectionsWriteNothing() {
        for (bad in listOf(emptySet(), setOf(APP_VPN_KEY), keys + "", keys + "Test", keys + "a/b",
            keys + "a".repeat(65), keys + (1..31).map { "test.$it" })) {
            val bytes = ByteArrayOutputStream()
            assertThrows(IOException::class.java) {
                RouteHandshake.request(input(grant), DataOutputStream(bytes), bad)
            }
            assertEquals(0, bytes.size())
        }
    }

    @Test fun grantsAreAllOrNothingAndCheckCodesAndCapabilities() {
        val invalid = listOf(
            byteArrayOf(12, 5), byteArrayOf(11, 2), byteArrayOf(1), // legacy peer
            grant.clone().apply { this[2] = 1 }, grant.clone().apply { this[2] = 3 },
            grant.clone().apply { this[3] = 65 }, grant.clone().apply { this[3] = 0 },
            grant.clone().apply { this[14] = 'x'.code.toByte() },
            grant.clone().apply { this[11] = 1 }, grant.clone().apply { this[lastIndex - 1] = 2 },
            grant.clone().apply { this[lastIndex] = 0 }, grant.clone().apply { this[lastIndex] = 4 }
        ) + grant.indices.map { grant.copyOf(it) }
        for (response in invalid) {
            assertThrows(IOException::class.java) { RouteHandshake.request(input(response), output(), keys) }
        }
        for (bad in listOf(listOf(direct), listOf(direct, direct), listOf(direct, vpn.copy(key = "test.tcp")))) {
            val bytes = ByteArrayOutputStream()
            assertThrows(IOException::class.java) {
                RouteHandshake.accept(input(request), DataOutputStream(bytes)) { bad }
            }
            assertEquals(0, bytes.size())
        }
    }

    @Test fun maximumCountsLengthsAndUnsignedIdsRoundTrip() {
        val extra = (0..30).map { RouteGrant("test._-$it".padEnd(64, 'a'), 65534 - it, 1) }
        val all = listOf(direct) + extra
        val names = all.map { it.key }.toSet()
        val bytes = ByteArrayOutputStream()
        val message = byteArrayOf(1, 32) + names.fold(byteArrayOf()) { acc, key ->
            acc + byteArrayOf(key.length.toByte()) + key.toByteArray()
        }
        RouteHandshake.accept(input(message), DataOutputStream(bytes)) { all.reversed() }
        val sent = ByteArrayOutputStream()
        val grants = RouteHandshake.request(input(bytes.toByteArray()), DataOutputStream(sent), names)
        assertEquals(all.reversed(), grants)
        assertArrayEquals(byteArrayOf(10) + message, sent.toByteArray())
    }
}
