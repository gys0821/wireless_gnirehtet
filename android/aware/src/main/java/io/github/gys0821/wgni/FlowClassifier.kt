package io.github.gys0821.wgni

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicLong

// One worker per TUN attempt. Never block its TUN reader on Binder, a retry,
// or a congested peer. Pin the available epochs at submission, before lookup.
internal class FlowClassifier(
    private val receiver: ReceiverRoutes,
    private val routes: RouteTable,
    private val write: (ByteArray, RouteRef, () -> Boolean) -> Boolean,
    private val failed: (Fault, Exception) -> Unit,
    private val nanoTime: () -> Long = receiver.nanoTime
) : Closeable {
    private class Pending(
        val data: ByteArray, val ready: Map<String, RouteRef>, val start: Long
    ) {
        var cancelled = false
    }
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "WGNI app owners") }
    private val queues = mutableMapOf<FlowKey, ArrayDeque<Pending>>()
    private val flows = RouteFlows()
    private var packets = 0
    private var bytes = 0
    @Volatile private var closed = false
    private val drops = AtomicLong()
    private val unknown = AtomicLong()
    val discarded get() = drops.get()
    val unresolved get() = unknown.get()

    @Synchronized fun submit(packet: ByteArray, size: Int) {
        if (closed) return
        val start = nanoTime()
        val key = FlowKey.parse(packet, size)
        if (key == null) {
            drops.incrementAndGet()
            return
        }
        val queue = queues[key]
        if (queue?.first()?.cancelled == true || packets >= 256 ||
            bytes + size > 512 * 1024 || (queue?.size ?: 0) >= 8) {
            drops.incrementAndGet()
            // Keep the cancelled head charged against the limit until its
            // scheduled job exits. Repeated overflows cannot grow the executor.
            queue?.first()?.cancelled = true
            forgetTcp(key)
            return
        }
        val entry = Pending(packet.copyOf(size), routes.readyRoutes(key.protocol), start)
        packets++
        bytes += size
        if (queue == null) {
            queues[key] = ArrayDeque<Pending>().apply { addLast(entry) }
            worker.execute { classify(key, entry) }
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
        forgetTcp(key)
    }

    @Synchronized private fun pending(key: FlowKey, item: Pending): Boolean {
        val queue = queues[key] ?: return false
        if (closed || queue.first() !== item) return false
        if (!item.cancelled && nanoTime() - item.start < 100_000_000L) return true
        discard(key, queue)
        return false
    }

    @Synchronized private fun advance(key: FlowKey, item: Pending, sent: Boolean) {
        val queue = queues[key] ?: return
        if (queue.first() !== item) return
        if (item.cancelled) return discard(key, queue)
        if (!sent) drops.incrementAndGet()
        queue.removeFirst()
        packets--
        bytes -= item.data.size
        val next = queue.firstOrNull()
        if (next == null) queues.remove(key) else worker.execute { classify(key, next) }
    }

    private fun classify(key: FlowKey, item: Pending, retry: Boolean = false) {
        var fault = Fault.VPN_READ
        try {
            if (!pending(key, item)) return
            val data = item.data
            val cached = flows.current(key)
            val uid = if (key.protocol == 17) key.owner(receiver.owner)
            else if (key.opens(data)) {
                if (cached != null && cached.initialSeq == key.tcpSequence(data)) cached.uid
                else {
                    // Invalidate a previous connection even if the new SYN's
                    // route turns out to be blocked or its owner is unknown.
                    forgetTcp(key)
                    key.owner(receiver.owner)
                }
            } else {
                // Only a SYN may create TCP state. A packet from an old TUN
                // connection must never bootstrap a new route.
                cached?.uid ?: return advance(key, item, false)
            }
            if (!pending(key, item)) return
            if (uid < 0) {
                synchronized(this) {
                    if (!pending(key, item)) return
                    if (!retry) worker.schedule({ classify(key, item, true) }, 20, MILLISECONDS)
                    else {
                        unknown.incrementAndGet()
                        discard(key, queues.getValue(key))
                    }
                }
                return
            }
            if (key.protocol == 17 && cached != null && cached.uid != uid) {
                flows.quarantine(key)
                return advance(key, item, false)
            }
            val routeKey = receiver.policy.keyFor(uid)
            val ref = item.ready[routeKey]
            if (ref == null || !routes.permits(ref, key.protocol)) {
                return advance(key, item, false)
            }
            val binding = flows.admit(key, data, ref, uid) ?: return advance(key, item, false)
            fault = Fault.PEER_WRITE
            val sent = write(data, ref) {
                pending(key, item) && flows.current(key) === binding && routes.permits(ref, key.protocol)
            }
            if (sent) flows.observe(key, binding, data, reply = false)
            else forgetTcp(key)
            advance(key, item, sent)
        } catch (e: Exception) {
            stop(fault, e)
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
        worker.shutdownNow()
    }
}
