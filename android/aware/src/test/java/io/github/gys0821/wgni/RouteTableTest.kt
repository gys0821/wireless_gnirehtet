package io.github.gys0821.wgni

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RouteTableTest {
    private val direct = RouteGrant(APP_DIRECT_KEY, 0, 3)
    private val vpn = RouteGrant(APP_VPN_KEY, 1, 3)
    private val extra = RouteGrant("test.tcp", 2, 1)

    @Test fun registryFreezesMembershipAndStopsApprovingWhenSharingEnds() {
        var closed = 0
        val connector = object : RouteSource {
            override val grant = extra
            override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit) =
                error("Approval must not open a connector")
            override fun close() { closed++ }
        }
        val registered = mutableListOf(connector)
        val registry = RouteRegistry(registered)
        registered.clear()
        val keys = setOf(direct.key, extra.key)
        assertEquals(listOf(direct, extra), registry.approve(keys))
        assertNull(registry.approve(keys + vpn.key))
        assertSame(connector, registry.source(extra))
        registry.close()
        registry.close()
        assertEquals(1, closed)
        assertNull(registry.approve(keys))
        assertThrows(IllegalStateException::class.java) { registry.source(extra) }
    }

    @Test fun reconnectKeepsKeysButCannotUseAnOldIdOrSnapshot() {
        val grants = mutableListOf(direct, vpn, extra)
        val first = RouteTable(grants)
        grants[2] = extra.copy(id = 257)
        val second = RouteTable(grants)
        val old = RouteRef(2, 1)
        val fresh = RouteRef(257, 1)
        assertEquals(extra, first.grants[2])
        first.update(old, true)
        val snapshot = first.readyRoutes(6)
        assertSame(snapshot, first.readyRoutes(6))
        assertEquals(old, snapshot[extra.key])
        assertNull(second.resolve(extra.key, 6))
        second.update(fresh, true)
        assertEquals(fresh, second.resolve(extra.key, 6))
        assertFalse(second.permits(old, 6))
        assertFalse(first.permits(fresh, 6))
        assertFalse(second.permits(fresh, 17))
        assertNull(second.resolve(extra.key, 17))
        assertFalse(second.permits(fresh, 1))
        assertNull(second.resolve("unknown", 6))
        first.update(old.copy(epoch = 2), false)
        assertEquals(old, snapshot[extra.key])
        assertNull(first.resolve(extra.key, 6))
    }

    @Test fun statesOnlyAdvanceIndependentlyAndNeverWrap() {
        val routes = RouteTable(listOf(direct, vpn))
        val general = RouteRef(0, 1)
        val chosen = RouteRef(1, 1)
        assertTrue(routes.registered(0))
        assertFalse(routes.permits(general, 6))
        assertTrue(routes.update(general, true))
        assertTrue(routes.update(chosen, false))
        assertFalse(routes.update(chosen, false))
        assertThrows(IOException::class.java) { routes.update(chosen, true) }
        val latest = chosen.copy(epoch = 0xffff_ffffL)
        assertTrue(routes.update(latest, true))
        assertFalse(routes.update(chosen, false))
        assertFalse(routes.permits(chosen, 17))
        assertTrue(routes.permits(latest, 17))
        assertTrue(routes.permits(general, 6))
        for (bad in listOf(RouteRef(2, 1), RouteRef(1, 0), RouteRef(1, 0x1_0000_0000L))) {
            assertThrows(IOException::class.java) { routes.update(bad, false) }
        }
    }

    @Test fun fixedAndReservedIdsDuplicateKeysAndCapabilitiesAreValidatedBeforeUse() {
        for (bad in listOf(
            listOf(vpn), listOf(direct.copy(id = 2)), listOf(direct, vpn.copy(id = 2)),
            listOf(direct, extra.copy(id = 1)), listOf(direct, extra.copy(id = 65535)),
            listOf(direct, extra.copy(caps = 0)), listOf(direct, extra.copy(caps = 5)),
            listOf(direct, extra, extra.copy(key = "second")), listOf(direct, extra, extra.copy(id = 257))
        )) assertThrows(IOException::class.java) { RouteTable(bad) }
    }
}
