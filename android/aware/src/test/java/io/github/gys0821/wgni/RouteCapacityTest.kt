package io.github.gys0821.wgni

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class RouteCapacityTest {
    private val direct = RouteRef(0, 1)
    private val vpn = RouteRef(1, 2)
    private val next = RouteRef(1, 4)
    private val table = RouteTable(listOf(
        RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3),
        RouteGrant("udp.only", 2, 2)
    )).apply { update(direct, true); update(vpn, true) }
    private val flows = table.flows
    private fun key(port: Int) = FlowKey(6, port, 0xc0000201.toInt(), 443)
    private fun packet(seq: Int, flags: Int) =
        ByteBuffer.allocate(40).putInt(24, seq).put(33, flags.toByte()).array()

    private fun admit(port: Int, ref: RouteRef, seq: Int = 1, flags: Int = 2): RouteFlows.Binding? {
        val p = packet(seq, flags)
        val key = key(port)
        return flows.admit(key, p, ref, 10001 + ref.id)?.also { flows.observe(key, it, p, false) }
    }

    @Test fun spentVpnEpochReleasesCapacityWithoutDelayingDirectOrNewVpnTcp() {
        // Same 8,192 attempts as the original failure. The second half
        // must no longer be able to exhaust the other route's reservation.
        repeat(8192) { assertEquals(it < 4096, admit(10000 + it, vpn) != null) }
        assertEquals(4096L, table.metrics.sample().tcpFull)
        assertEquals(0L, table.metrics.sample().udpFull)
        val live = checkNotNull(admit(20001, direct))
        table.update(RouteRef(1, 3), false)
        assertNull(flows.current(key(10000)))
        assertNull(admit(10000, vpn, seq = 2))
        assertSame(live, flows.current(key(20001)))
        assertNotNull(admit(20002, direct))
        table.update(next, true)
        assertNull(admit(10000, next, flags = 16))
        assertNull(admit(10000, next))
        assertNull(admit(10000, direct))
        repeat(4096) { assertNotNull(admit(10000 + it, next, seq = 2)) }
        assertNull(admit(19000, next))
        assertNotNull(admit(20003, direct))
    }

    @Test fun replacementResetAndRejectedHandoffReleaseExactlyOneReservation() {
        repeat(4096) { assertNotNull(admit(10000 + it, direct)) }
        assertNull(admit(20000, direct))
        assertNotNull(admit(10000, direct, seq = 3))
        assertNull(admit(20000, direct))
        assertNotNull(admit(10000, vpn, seq = 4))
        val reset = checkNotNull(admit(20000, direct))
        flows.observe(key(20000), reset, packet(2, 4), true)
        val syn = packet(1, 2)
        val failed = checkNotNull(flows.admit(key(21000), syn, direct, -1))
        flows.rejected(key(21000), failed, syn)
        flows.remove(key(21000), failed)
        assertNotNull(admit(22000, direct))
        assertNull(admit(23000, direct))
    }

    private fun udp(port: Int) = key(port).copy(protocol = 17)

    @Test fun fullUdpRouteLeavesOtherRouteSpaceAndReclaimsExpiredBindingsUnderPressure() {
        var clock = 0L
        val metrics = RouteMetrics()
        val store = RouteFlows(table.grants.take(2), metrics) { clock }
        store.routeChanged(vpn, true)
        store.routeChanged(direct, true)
        val data = ByteArray(29)
        fun admit(port: Int, ref: RouteRef) = store.admit(udp(port), data, ref, 10001 + ref.id)
        repeat(8192) { assertEquals(it < 7168, admit(10000 + it, vpn) != null) }
        repeat(1024) { assertNotNull(admit(20000 + it, direct)) }
        assertNull(admit(22000, direct))
        assertEquals(1L, metrics.sample().sweeps.count)
        clock = 119_999
        repeat(100) { assertNull(admit(22000, direct)) }
        assertEquals(2L, metrics.sample().sweeps.count)
        clock = 120_000
        assertNotNull(admit(22000, direct))
        assertEquals(3L, metrics.sample().sweeps.count)
        assertNull(admit(10000, direct))
        assertNull(admit(10000, vpn))
    }

    @Test fun udpEpochReleasesCapacityButQuarantinesOldTuples() {
        val data = ByteArray(29)
        val store = RouteFlows(table.grants.take(2))
        store.routeChanged(vpn, true)
        store.routeChanged(direct, true)
        repeat(7168) { assertNotNull(store.admit(udp(10000 + it), data, vpn, 10001)) }
        assertNull(store.admit(udp(20000), data, vpn, 10001))
        store.routeChanged(RouteRef(1, 3), false)
        assertNull(store.current(udp(10000)))
        store.routeChanged(next, true)
        assertNull(store.admit(udp(10000), data, next, 10001))
        assertNull(store.admit(udp(10000), data, direct, 10003))
        repeat(7168) { assertNotNull(store.admit(udp(20000 + it), data, next, 10001)) }
        assertNotNull(store.admit(udp(30000), data, direct, 10003))
    }

    @Test fun udpAndTcpIdleDeadlinesKeepActiveAndHalfClosedFlowsUntilProviderTimeout() {
        var clock = 0L
        val store = RouteFlows { clock }
        val udpKey = udp(1111)
        val data = ByteArray(29)
        val datagram = checkNotNull(store.admit(udpKey, data, vpn, 10001))
        val established = checkNotNull(store.admit(key(1111), packet(1, 2), vpn, 10001))
        val half = checkNotNull(store.admit(key(2222), packet(1, 2), direct, 10003))
        store.observe(key(2222), half, packet(2, 17), false)
        clock = 119_999
        assertSame(datagram, store.current(udpKey))
        clock = 120_000
        assertNull(store.current(udpKey))
        clock = 7_200_000
        assertSame(half, store.current(key(2222)))
        assertSame(established, store.current(key(1111)))
        store.observe(key(1111), established, packet(2, 16), true)
        clock = 7_260_000
        assertNull(store.current(key(2222)))
        assertSame(established, store.current(key(1111)))
        clock += 7_200_000
        assertNull(store.current(key(1111)))
    }

    @Test fun queuedRetransmittedSynCannotRecreateAResetBinding() {
        val syn = packet(1, 2)
        val key = key(1111)
        val original = checkNotNull(flows.admit(key, syn, vpn, 10001))
        flows.observe(key, original, packet(2, 4), true)
        assertNull(flows.admit(key, syn, vpn, 10001, original))
        assertNull(flows.current(key))
        assertNotNull(flows.admit(key, syn, vpn, 10001))
    }
}
