package io.github.gys0821.wgni

import java.io.IOException
import java.util.Collections

internal data class RouteSample(val ready: Boolean, val sent: Long, val received: Long)

internal fun RouteGrant.supports(protocol: Int) = when (protocol) {
    6 -> caps and 1 != 0
    17 -> caps and 2 != 0
    else -> false
}

// One immutable grant set per attempt. A grant alone never makes a route ready.
internal class RouteTable(grants: List<RouteGrant>, dns: DnsMonitor? = null) {
    val grants: List<RouteGrant> = Collections.unmodifiableList(ArrayList(grants))
    init { RouteHandshake.checkGrants(this.grants) }
    val metrics = RouteMetrics()
    val flows = RouteFlows(this.grants, metrics, dns)

    private class Entry(val grant: RouteGrant) {
        var current: RouteRef? = null
        var ready = false
        var sent = 0L
        var received = 0L

        fun usable(protocol: Int) = if (ready && grant.supports(protocol)) current else null
    }

    private val byId = this.grants.associate { it.id to Entry(it) }
    private var tcp = emptyMap<String, RouteRef>()
    private var udp = emptyMap<String, RouteRef>()

    fun registered(id: Int) = id in byId

    @Synchronized fun count(ref: RouteRef, sent: Int = 0, received: Int = 0) {
        val entry = byId.getValue(ref.id)
        if (sent > 0) metrics.toPeer(ref).packet()
        if (received > 0) metrics.fromPeer(ref).packet()
        entry.sent += sent
        entry.received += received
    }

    @Synchronized fun sample() = byId.values.associate {
        it.grant.key to RouteSample(it.ready, it.sent, it.received)
    }

    // The classifier captures a snapshot at submission, before the UID lookup.
    @Synchronized fun readyRoutes(protocol: Int): Map<String, RouteRef> = when (protocol) {
        6 -> tcp
        17 -> udp
        else -> emptyMap()
    }

    fun resolve(key: String, protocol: Int): RouteRef? = readyRoutes(protocol)[key]

    private fun snapshot(protocol: Int) = buildMap {
        for (entry in byId.values) entry.usable(protocol)?.let { put(entry.grant.key, it) }
    }

    @Synchronized fun permits(ref: RouteRef, protocol: Int) = byId[ref.id]?.usable(protocol) == ref

    @Synchronized fun advances(ref: RouteRef, ready: Boolean): Boolean {
        val entry = byId[ref.id] ?: throw IOException("Unknown route")
        if (ref.epoch !in 1L..0xffff_ffffL) throw IOException("Invalid route epoch")
        val previous = entry.current ?: return true
        if (previous == ref && ready != entry.ready) throw IOException("Conflicting route state")
        return ref.epoch > previous.epoch
    }

    @Synchronized fun update(ref: RouteRef, ready: Boolean): Boolean {
        if (!advances(ref, ready)) return false
        val entry = byId.getValue(ref.id)
        // Retire old flows before publishing a new snapshot. Lock order is
        // table then flows. The flow store never calls back into this table.
        flows.routeChanged(ref, ready)
        entry.current = ref
        entry.ready = ready
        tcp = snapshot(6)
        udp = snapshot(17)
        return true
    }
}
