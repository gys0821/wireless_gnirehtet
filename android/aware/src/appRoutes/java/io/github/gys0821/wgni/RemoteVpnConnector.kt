package io.github.gys0821.wgni

import java.io.DataInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

// A channel belongs to exactly one approved attempt. Dropping the channel
// never selects the internal VPN connector or the ordinary Termux path.
internal class RemoteVpnConnector(
    override val ref: RouteRef,
    private val routes: VpnIpv4Routes,
    private val outside: AtomicLong,
    private val permitted: () -> Boolean,
    private val reply: (ByteArray) -> Unit,
    private val retired: (VpnConnector, Boolean) -> Unit,
    private val pipe: RelayStream
) : VpnConnector {
    override val bufferedTcpReplies get() = reply !is ClassicReplies
    private val stopped = AtomicBoolean()
    private val ready = CountDownLatch(1)
    private val pending = ConcurrentHashMap.newKeySet<Int>()
    private val sampling = AtomicBoolean()
    @Volatile private var sample: RelayStats? = null
    override val closed get() = stopped.get() || !pipe.open
    override val capacityDrops get() = sample?.capacityDrops ?: 0L

    fun start() {
        try {
            pipe.start(::receive) { finish(true) }
            awaitRelay(ready, 4, ::valid)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun valid() = !closed && permitted()

    private fun receive(code: Int, input: DataInputStream) {
        check(valid())
        if (ready.count != 0L) {
            check(code == RelayFrame.READY && input.readInt() == RelayContract.VERSION)
            ready.countDown()
            return
        }
        when (code) {
            RelayFrame.CANCEL -> pending.remove(input.readInt())
            RelayFrame.STATS -> {
                sample = RelayStats(input.readInt(), input.readInt(), input.readInt(),
                    input.readLong(), input.readLong(), input.readLong(), input.readLong(), input.readLong())
                sampling.set(false)
            }
            in RelayFrame.sizes -> {
                val packet = RelayFrame.readPacket(input, code)
                // Keep consuming UDP, diagnostics and EOF even when the radio
                // stalls. The mux holds in-flight TCP under its route binding.
                if (valid()) reply(packet)
            }
            else -> {
                check(reply is ClassicReplies && code and RelayFrame.TRACKED != 0)
                val id = input.readInt()
                val packet = RelayFrame.readPacket(input, code xor RelayFrame.TRACKED)
                check(id > 0 && pending.size < 128 && pending.add(id))
                val receipt = ClassicReplies.Receipt({ valid() && id in pending }) { sent ->
                    if (pending.remove(id) && valid()) {
                        pipe.control(if (sent) RelayFrame.SENT else RelayFrame.DROPPED) { it.writeInt(id) }
                    }
                }
                if (valid()) reply.offer(packet, receipt)
            }
        }
    }

    override fun trySend(packet: OwnedPacket): Boolean {
        if (!valid() || ready.count != 0L) return false
        if (!routes.coversDestination(packet.bytes)) {
            outside.incrementAndGet()
            return false
        }
        return pipe.packet(packet.bytes)
    }

    override fun setReadPaused(paused: Boolean) {
        if (valid()) pipe.control(if (paused) RelayFrame.PAUSE else RelayFrame.RESUME)
    }

    // Diagnostics read the latest sample without stalling the radio or UI.
    override fun relayStats(): RelayStats? {
        if (!valid()) return null
        if (sampling.compareAndSet(false, true)) pipe.control(RelayFrame.STATS)
        return sample
    }

    private fun finish(broken: Boolean) {
        if (!stopped.compareAndSet(false, true)) return
        pipe.close()
        pending.clear()
        ready.countDown()
        retired(this, broken)
    }

    override fun close() = finish(false)
}
