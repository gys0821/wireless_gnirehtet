package io.github.gys0821.wgni

import android.net.IpPrefix
import java.nio.ByteBuffer
import java.security.MessageDigest

// Canonical coverage of the confirmed VPN. Equivalent CIDR decompositions
// compare equal, including overlapping entries and two complementary /1s.
@ConsistentCopyVisibility
internal data class VpnIpv4Routes private constructor(private val ranges: List<LongRange>) {
    val full get() = ranges.size == 1 && ranges[0] == 0L..0xffff_ffffL

    // Compare canonical coverage across UIDs without putting route tables in Binder parcels.
    fun fingerprint(): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val pair = ByteBuffer.allocate(8)
        for (range in ranges) {
            pair.clear()
            digest.update(pair.putInt(range.first.toInt()).putInt(range.last.toInt()).array())
        }
        return digest.digest()
    }

    // Only immutable packet bytes enter the relay. Never create a socket for
    // a hole in a split route table, even if the OS has a physical default.
    fun coversDestination(packet: ByteArray): Boolean {
        if (packet.size < 20 || packet[0] != 0x45.toByte()) return false
        val target = ipv4(packet, 16)
        var lo = 0
        var hi = ranges.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val range = ranges[mid]
            when {
                target < range.first -> hi = mid - 1
                target > range.last -> lo = mid + 1
                else -> return true
            }
        }
        return false
    }

    companion object {
        private fun ipv4(bytes: ByteArray, offset: Int): Long {
            var address = 0L
            for (i in offset until offset + 4) {
                address = (address shl 8) or (bytes[i].toLong() and 255)
            }
            return address
        }

        fun from(prefixes: List<IpPrefix>): VpnIpv4Routes {
            require(prefixes.isNotEmpty())
            val sorted = prefixes.map { prefix ->
                val bytes = prefix.address.address
                require(bytes.size == 4 && prefix.prefixLength in 0..32)
                // IpPrefix supplies a masked address. Use Long even for /0.
                val start = ipv4(bytes, 0)
                start until (start + (1L shl (32 - prefix.prefixLength)))
            }.sortedBy { it.first }
            val merged = mutableListOf<LongRange>()
            for (range in sorted) {
                val last = merged.lastOrNull()
                if (last == null || range.first > last.last + 1) {
                    merged.add(range)
                } else if (range.last > last.last) {
                    merged[merged.lastIndex] = last.first..range.last
                }
            }
            return VpnIpv4Routes(merged)
        }
    }
}
