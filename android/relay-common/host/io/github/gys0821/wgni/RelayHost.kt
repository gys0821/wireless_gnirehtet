package io.github.gys0821.wgni

import io.github.gys0821.wgni.relay.VpnRelay
import java.io.Closeable
import java.io.DataInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

// Exactly one VpnRelay per approved channel. The selector and all internet
// sockets live in the helper UID. WGNI keeps the wireless writer and TUN.
internal class RelayHost(
    private val stream: RelayStream, private val binder: VpnRelay.Binder,
    private val classic: Boolean, private val permits: (ByteArray) -> Boolean,
    private val closed: () -> Unit
) : Closeable {
    private val stopped = AtomicBoolean()
    private val pending = ConcurrentHashMap<Int, VpnRelay.Handoff>()
    private var nextTicket = 0
    private var relay: VpnRelay? = null

    @Synchronized fun start() {
        if (stopped.get()) return
        check(relay == null && binder.valid())
        val failed = Runnable { stop(RelayFailure.ENGINE) }
        val engine = if (classic) VpnRelay.classic(binder, ::reply, failed)
            else VpnRelay(binder, { reply(it, null) }, failed)
        relay = engine
        stream.onReadPressure(engine::setReadPaused)
        stream.control(RelayFrame.READY) { it.writeInt(RelayContract.VERSION) }
        stream.start({ code, input -> receive(engine, code, input) }, ::close)
    }

    private fun reply(packet: ByteArray, ticket: VpnRelay.Handoff?) {
        if (ticket == null) {
            stream.packet(packet)
            return
        }
        // Called only from the selector. Never retain an unbounded table
        // when the wireless writer stalls or the receiver stops replying.
        if (pending.size >= 128 || nextTicket == Int.MAX_VALUE) {
            ticket.finish(false)
            return
        }
        val id = ++nextTicket
        pending[id] = ticket
        if (!stream.packet(packet, id)) {
            pending.remove(id)
            ticket.finish(false)
            return
        }
        ticket.onCancel {
            if (pending.remove(id) != null) {
                stream.control(RelayFrame.CANCEL) { it.writeInt(id) }
            }
        }
    }

    private fun receive(engine: VpnRelay, code: Int, input: DataInputStream) {
        when (code) {
            in RelayFrame.sizes -> {
                val packet = RelayFrame.readPacket(input, code)
                // Recheck on the UID that will actually create the socket.
                check(permits(packet))
                engine.trySend(packet)
            }
            RelayFrame.PAUSE, RelayFrame.RESUME -> stream.setPeerPaused(code == RelayFrame.PAUSE)
            RelayFrame.SENT, RelayFrame.DROPPED -> {
                check(classic)
                // An ACK can retire a queued ticket just before completion.
                pending.remove(input.readInt())?.finish(code == RelayFrame.SENT)
            }
            RelayFrame.STATS -> stream.control(RelayFrame.STATS) {
                val limited = engine.inboxLimited()
                it.writeInt(engine.tcpCount())
                it.writeInt(engine.udpCount())
                it.writeInt(engine.peakInbox())
                it.writeLong(engine.retransmissions())
                it.writeLong(engine.inboxDrops())
                it.writeLong(engine.udpDrops())
                it.writeLong(engine.capacityDrops())
                it.writeLong(limited)
            }
            else -> error("Unknown relay request")
        }
    }

    override fun close() = stop(null)

    private fun stop(reason: RelayFailure?) {
        if (!stopped.compareAndSet(false, true)) return
        synchronized(this) { relay?.close() }
        stream.abort(reason)
        pending.clear()
        closed()
    }
}
