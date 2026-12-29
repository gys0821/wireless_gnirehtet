package io.github.gys0821.wgni

import android.net.IpPrefix

// Canonical coverage of the confirmed VPN. Equivalent CIDR decompositions
// compare equal, including overlapping entries and two complementary /1s.
@ConsistentCopyVisibility
internal data class VpnIpv4Routes private constructor(private val ranges: List<LongRange>) {
    val full = ranges.size == 1 && ranges[0].first == 0L && ranges[0].last == 0xffff_ffffL

    // Only immutable packet bytes enter the relay. Never create a socket for
    // a hole in a split route table, even if the OS has a physical default.
    fun coversDestination(packet: ByteArray): Boolean {
        if (packet.size < 20 || packet[0] != 0x45.toByte()) return false
        // Complete coverage is mandatory for the bridge. Keep the header
        // gate for every packet, and retain range lookup for split tables.
        if (full) return true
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
