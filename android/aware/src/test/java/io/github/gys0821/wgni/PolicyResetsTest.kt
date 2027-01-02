package io.github.gys0821.wgni

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class PolicyResetsTest {
    private val vpn = RouteRef(1, 1)
    private val direct = RouteRef(0, 1)
    private val key = FlowKey(6, 51101, 0xc0000201.toInt(), 443)
    private val resets = PolicyResets { true }
    private val old = RoutePolicy(mapOf(1 to APP_VPN_KEY))
    private val next = RoutePolicy(mapOf(2 to APP_VPN_KEY))
    private val flows = RouteFlows()

    private fun packet(seq: Int, flags: Int, length: Int = 40): ByteArray =
        ByteBuffer.allocate(length).putShort(2, length.toShort()).putInt(24, seq)
            .put(32, 0x50).put(33, flags.toByte()).array()

    private fun checkReset(reset: PolicyResets.Reset, client: Boolean, flags: Int, seq: Int, ack: Int = 0) {
        val data = resets.packet(reset, client)
        val ip = ByteBuffer.wrap(data)
        assertEquals(40, data.size)
        assertEquals(key, FlowKey.parse(data, data.size, reply = client))
        assertEquals(flags, data[33].toInt())
        assertEquals(seq, ip.getInt(24))
        assertEquals(ack, ip.getInt(28))
        fun sum(start: Int, end: Int) = (start until end step 2).sumOf { ip.getShort(it).toInt() and 65535 }
        assertEquals(0, sum(0, 20) % 65535)
        assertEquals(0, (sum(12, 40) + 6 + 20) % 65535)
    }

    @Test fun retiringAnOpeningSynAcknowledgesOnlyTheOriginalConnection() {
        val binding = checkNotNull(flows.admit(key, packet(-1, 2), vpn, 1))
        flows.policyChanged(old, next, resets)
        val reset = checkNotNull(resets.take())
        assertTrue(flows.stillRetired(key, binding))
        checkReset(reset, true, 0x14, 0, 0)
        checkReset(reset, false, 4, 0)
        val fresh = checkNotNull(flows.admit(key, packet(11, 2), direct, 1))
        assertFalse(flows.stillRetired(key, binding))
        flows.remove(key, fresh)
        assertFalse(flows.stillRetired(key, binding))
    }

    @Test fun establishedResetUsesNextSequencesAcrossWrapAndRetransmission() {
        val binding = checkNotNull(flows.admit(key, packet(100, 2), vpn, 1))
        flows.observe(key, binding, packet(-4, 0x12), true)
        flows.observe(key, binding, packet(-3, 0x18, 50), true)
        flows.observe(key, binding, packet(101, 0x18, 45), false)
        flows.observe(key, binding, packet(-3, 0x18, 46), true)
        flows.policyChanged(old, next, resets)
        val reset = checkNotNull(resets.take())
        checkReset(reset, true, 4, 7)
        checkReset(reset, false, 4, 106)
    }

    @Test fun localResetIsNeverRepeatedOnSuccessOrDetachmentAndUsesSharedBudget() {
        var now = 0L
        val retry = CodedTunRetry({ false }, { now }) { now += it }
        val reset = PolicyResets.Reset(key, RouteFlows.Binding(vpn, 1, 123, 0), true)
        var result: Boolean? = null
        var writes = 0
        val sender = PolicyResets(retry) { writes++; result }
        assertNull(sender.notifyClient(reset) { true })
        result = true
        assertEquals(true, sender.notifyClient(reset) { true })
        assertEquals(2, writes)
        assertEquals(0L, now)
        result = false
        repeat(25) { assertEquals(false, sender.notifyClient(reset) { true }) }
        assertEquals(24L, now)
        assertEquals(2 + 25 + 24, writes)
        assertFalse(retry.retryRoutedDns { true })
    }

    @Test fun directCleanupCannotStarveVpnOrGrowWithoutBound() {
        repeat(512) { resets.add(key.copy(localPort = 10000 + it), RouteFlows.Binding(direct, 1, it, 0)) }
        resets.add(key, RouteFlows.Binding(vpn, 1, 1, 0))
        assertEquals(vpn, resets.take()?.binding?.ref)
        repeat(128) { assertEquals(direct, resets.take()?.binding?.ref) }
        assertFalse(resets.pending)
    }
}
