package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

internal fun interface RouteOpener {
    fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit): RouteConnector
}

// A source is session-scoped. A connector is owned by one attempt and epoch.
// watch() reports initial availability, then changes until its handle is closed.
internal interface RouteSource : RouteOpener, Closeable {
    val grant: RouteGrant
    fun watch(changed: (Boolean) -> Unit): Closeable {
        changed(true)
        return Closeable {}
    }
    // Capture the grant before queueing work. A delayed open must never
    // acquire, bind to, or revoke the next grant. The same grant may span
    // several attempts, so sources can also check the attempt without locking.
    fun capture(attemptActive: () -> Boolean = { true }): RouteOpener? = this
    override fun close() = Unit
}

internal class RouteRegistry(
    sources: List<RouteSource>,
    val diagnostics: (() -> String)? = null,
    val vpnReapproval: VpnReapproval? = null
) : Closeable {
    private val direct = RouteGrant(APP_DIRECT_KEY, 0, 3)
    private val registered = sources.toList()
    private val entries = listOf(direct) + registered.map { it.grant }
    private val closed = AtomicBoolean()

    init { RouteHandshake.checkGrants(entries) }

    fun approve(keys: Set<String>): List<RouteGrant>? {
        if (closed.get()) return null
        val allowed = entries.filter { it.key in keys }
        return allowed.takeIf { APP_DIRECT_KEY in keys && it.size == keys.size }
    }

    fun source(grant: RouteGrant): RouteSource {
        check(!closed.get())
        return registered.single { it.grant == grant }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) registered.forEach { it.close() }
    }
}

// The legacy four-byte client ID is consumed exactly once during admission.
// Transfer retains the sole reader. Only the direct route worker writes IP.
internal class DirectConnector(private val relay: Socket) : RouteConnector {
    override val ref = RouteRef(0, 1L)
    val input = DataInputStream(relay.getInputStream())
    private val output = relay.getOutputStream()
    val clientId = input.readInt()
    override fun trySend(packet: OwnedPacket): Boolean {
        output.write(packet.bytes)
        return true
    }
    override fun close() = relay.close()
}
