package io.github.gys0821.wgni

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicLong

// Pin the available epochs before lookup. A UDP datagram has no connection
// identifier linking it to a later owner of the same ports.
internal class FlowClassifier(
    private val receiver: ReceiverRoutes,
    private val routes: RouteTable,
    private val write: (ByteArray, RouteRef, () -> Boolean) -> Boolean,
    private val failed: (Fault, Exception) -> Unit,
    private val nanoTime: () -> Long = receiver.nanoTime
) : Closeable {
    private class Pending(
        val data: ByteArray, val ready: Map<String, RouteRef>, val start: Long, val udpUid: Int?
    ) {
        var cancelled = false
    }
    private val owners = Executors.newSingleThreadScheduledExecutor { Thread(it, "WGNI app owners") }
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "WGNI app packets") }
    private val queues = mutableMapOf<FlowKey, ArrayDeque<Pending>>()
    private val flows = RouteFlows()
    private var packets = 0
    private var bytes = 0
    @Volatile private var closed = false
    private val drops = AtomicLong()
    private val unknown = AtomicLong()
    val discarded get() = drops.get()
    val unresolved get() = unknown.get()

    fun submit(packet: ByteArray, size: Int) {
        if (closed) return
        val start = nanoTime()
        val key = FlowKey.parse(packet, size)
        if (key == null) {
            drops.incrementAndGet()
            return
        }
        val ready = routes.readyRoutes(key.protocol)
        // Look up UDP on the TUN read path, outside all locks. Never let a
        // worker backlog or a second lookup reassign an earlier datagram.
        val udpUid = if (key.protocol == 17) {
            val uid = try { key.owner(receiver.owner) } catch (e: Exception) {
                stop(Fault.VPN_READ, e)
                return
            }
            if (uid < 0 || !flows.checkUdpOwner(key, uid)) {
                if (uid < 0) unknown.incrementAndGet()
                drops.incrementAndGet()
                return
            }
            uid
        } else null
        enqueue(key, packet, size, ready, start, udpUid)
    }

    @Synchronized private fun enqueue(
        key: FlowKey, packet: ByteArray, size: Int,
        ready: Map<String, RouteRef>, start: Long, udpUid: Int?
    ) {
        if (closed) return
        val queue = queues[key]
        if (key.protocol == 6 && key.opens(packet)) {
            // Invalidate an older connection even if this SYN is blocked,
            // expires or cannot be queued. Do not mix two pending opens.
            val seq = key.tcpSequence(packet)
            if (queue?.any { !it.cancelled && key.opens(it.data) && key.tcpSequence(it.data) != seq } == true) {
                queue.forEach { it.cancelled = true }
            }
            flows.current(key)?.let { if (it.initialSeq != seq) flows.remove(key, it) }
        }
        if (packets >= 256 || bytes + size > 512 * 1024 || (queue?.size ?: 0) >= 8) {
            drops.incrementAndGet()
            // Established TCP can retransmit the excess packet. Keep both
            // its binding and the packets already admitted in this run.
            if (key.protocol == 6 && !key.resets(packet) && flows.current(key) != null) return
            queue?.forEach { it.cancelled = true }
            forgetTcp(key)
            return
        }
        val entry = Pending(packet.copyOf(size), ready, start, udpUid)
        packets++
        bytes += size
        if (queue == null) {
            queues[key] = ArrayDeque<Pending>().apply { addLast(entry) }
            dispatch(key, entry)
        } else queue.addLast(entry)
    }

    private fun forgetTcp(key: FlowKey) {
        if (key.protocol == 6) flows.current(key)?.let { flows.remove(key, it) }
    }

    private fun discard(key: FlowKey, queue: ArrayDeque<Pending>) {
        queues.remove(key)
        drops.addAndGet(queue.size.toLong())
        packets -= queue.size
        for (item in queue) bytes -= item.data.size
        if (queue.any { key.resets(it.data) }) forgetTcp(key)
    }

    @Synchronized private fun live(item: Pending) =
        !closed && !item.cancelled && nanoTime() - item.start < 100_000_000L

    @Synchronized private fun pending(key: FlowKey, item: Pending): Boolean {
        if (queues[key]?.first() !== item) return false
        if (live(item)) return true
        advance(key, item, false)
        return false
    }

    @Synchronized private fun advance(key: FlowKey, item: Pending, sent: Boolean) {
        val queue = queues[key] ?: return
        if (queue.first() !== item) return
        if (!sent) {
            drops.incrementAndGet()
            if (key.resets(item.data)) forgetTcp(key)
        }
        queue.removeFirst()
        packets--
        bytes -= item.data.size
        // A replacement SYN may already be waiting behind the old run.
        while (queue.firstOrNull()?.cancelled == true) {
            drops.incrementAndGet()
            packets--
            bytes -= queue.removeFirst().data.size
        }
        val next = queue.firstOrNull()
        if (next == null) queues.remove(key) else dispatch(key, next)
    }

    // Only the head runs. Both workers share the same packet/byte limits,
    // but a slow SYN owner lookup cannot block an established TCP stream.
    private fun dispatch(key: FlowKey, item: Pending) {
        if (key.protocol == 6 && key.opens(item.data) && flows.current(key) == null)
            owners.execute { lookupSyn(key, item) }
        else writer.execute { forward(key, item, item.udpUid) }
    }

    private fun lookupSyn(key: FlowKey, item: Pending, retry: Boolean = false) {
        if (!pending(key, item)) return
        val uid = try { key.owner(receiver.owner) } catch (e: Exception) {
            stop(Fault.VPN_READ, e)
            return
        }
        synchronized(this) {
            if (!pending(key, item)) return
            when {
                uid >= 0 -> writer.execute { forward(key, item, uid) }
                !retry -> owners.schedule({ lookupSyn(key, item, true) }, 20, MILLISECONDS)
                else -> {
                    unknown.incrementAndGet()
                    discard(key, queues.getValue(key))
                }
            }
        }
    }

    private fun forward(key: FlowKey, item: Pending, owner: Int?) {
        try {
            if (!pending(key, item)) return
            val data = item.data
            // Only an owner-checked SYN can bootstrap TCP state.
            val uid = owner ?: flows.current(key)?.uid ?: return advance(key, item, false)
            val routeKey = receiver.policy.keyFor(uid)
            val ref = item.ready[routeKey]
            if (ref == null || !routes.permits(ref, key.protocol)) {
                return advance(key, item, false)
            }
            val binding = flows.admit(key, data, ref, uid) ?: return advance(key, item, false)
            val sent = write(data, ref) {
                live(item) && flows.current(key) === binding && routes.permits(ref, key.protocol)
            }
            if (sent) flows.observe(key, binding, data, reply = false)
            else flows.rejected(key, binding, data)
            advance(key, item, sent)
        } catch (e: Exception) {
            stop(Fault.PEER_WRITE, e)
        }
    }

    // Recheck the destination owner of delayed UDP responses as well. The
    // kernel may have reassigned the port before the new app sent a packet.
    fun accepts(packet: ByteArray, size: Int, ref: RouteRef): Boolean {
        if (closed) return false
        val key = FlowKey.parse(packet, size, reply = true) ?: return false
        val binding = flows.current(key) ?: return false
        if (binding.ref != ref || !routes.permits(ref, key.protocol)) return false
        if (key.protocol == 17) {
            val current = try { key.owner(receiver.owner) } catch (e: Exception) {
                stop(Fault.VPN_READ, e)
                return false
            }
            if (current != binding.uid) {
                if (current >= 0) flows.quarantine(key)
                return false
            }
        }
        if (closed || flows.current(key) !== binding || !routes.permits(ref, key.protocol)) return false
        flows.observe(key, binding, packet, reply = true)
        return true
    }

    private fun stop(fault: Fault, error: Exception) {
        if (closed) return
        close()
        failed(fault, error)
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        queues.clear()
        packets = 0
        bytes = 0
        owners.shutdownNow()
        writer.shutdownNow()
    }
}
