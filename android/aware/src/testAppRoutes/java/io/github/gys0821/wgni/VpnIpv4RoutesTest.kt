package io.github.gys0821.wgni

import android.net.IpPrefix
import java.net.InetAddress
import java.nio.ByteBuffer
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35])
class VpnIpv4RoutesTest {
    private fun address(ip: Int) = InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(ip).array())
    private fun packet(ip: Int) = ByteBuffer.allocate(28).put(0, 0x45).putInt(16, ip).array()

    @Test fun fullRangeExceptOneAddressCannotBeMistakenForDefault() {
        val hole = 0xc0000201.toInt()
        // At each level take the sibling of the prefix containing the hole.
        val pieces = (1..32).map { IpPrefix(address(hole xor (1 shl (32 - it))), it) }
        val covered = VpnIpv4Routes.from(pieces + IpPrefix(address(0x0a000002), 32))
        assertFalse(covered.full)
        for (ip in listOf(0, Int.MAX_VALUE, Int.MIN_VALUE, hole - 1, hole + 1, -1)) {
            assertTrue(covered.coversDestination(packet(ip)))
        }
        assertFalse(covered.coversDestination(packet(hole)))
        val full = VpnIpv4Routes.from(pieces + IpPrefix(address(hole), 32))
        assertTrue(full.full)
        assertEquals(VpnIpv4Routes.from(listOf(IpPrefix(address(0), 0))), full)
        assertFalse(full.coversDestination(ByteArray(0)))
        assertFalse(full.coversDestination(packet(1).apply { this[0] = 0x60 }))
    }

    @Test fun fullCoverageStillRequiresAnIpv4HeaderWithoutOptions() {
        val both = VpnIpv4Routes.from(listOf(IpPrefix(address(0), 1), IpPrefix(address(Int.MIN_VALUE), 1)))
        assertTrue(both.full)
        for (ip in listOf(0, Int.MAX_VALUE, Int.MIN_VALUE, -1)) {
            val data = packet(ip)
            assertTrue(both.coversDestination(data))
            assertFalse(both.coversDestination(data.copyOf(19)))
            for (first in listOf(0x44, 0x46, 0x60)) {
                data[0] = first.toByte()
                assertFalse(both.coversDestination(data))
            }
        }
    }

    @Test fun mergedLookupMatchesIndividualAndroidPrefixes() {
        val random = Random(33)
        val prefixes = (1..33).map { IpPrefix(address(random.nextInt()), random.nextInt(4, 33)) }
        val coverage = VpnIpv4Routes.from(prefixes.shuffled(random))
        val targets = List(512) { random.nextInt() } + prefixes.map { ByteBuffer.wrap(it.address.address).int }
        for (ip in targets) {
            val destination = address(ip)
            assertEquals(prefixes.any { it.contains(destination) }, coverage.coversDestination(packet(ip)))
        }
    }
}
