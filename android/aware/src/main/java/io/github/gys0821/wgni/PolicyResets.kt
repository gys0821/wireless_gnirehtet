package io.github.gys0821.wgni

import java.nio.ByteBuffer

// Close moved sockets on their original route. A withdrawn VPN epoch
// permits only a local notification, never another write to the peer.
internal class PolicyResets(
    private val retry: CodedTunRetry? = null, private val tun: (ByteArray) -> Boolean?
) {
    private companion object {
        const val MAX_PER_ROUTE = 128
        const val CLIENT = 0x0a000002
    }
    class Reset(val key: FlowKey, val binding: RouteFlows.Binding, val localOnly: Boolean)

    // Both the route reader and classifier can retire sockets. Keep separate
    // bounds so a busy Direct route cannot consume the VPN's cleanup slots.
    private val vpn = ArrayDeque<Reset>()
    private val direct = ArrayDeque<Reset>()
    @Volatile var pending = false
        private set

    @Synchronized fun add(key: FlowKey, binding: RouteFlows.Binding, localOnly: Boolean = false) {
        val queue = if (binding.ref.id == 1) vpn else direct
        if (queue.size < MAX_PER_ROUTE) queue.addLast(Reset(key, binding, localOnly))
        pending = true
    }

    @Synchronized fun take(): Reset? {
        val next = vpn.removeFirstOrNull() ?: direct.removeFirstOrNull()
        pending = vpn.isNotEmpty() || direct.isNotEmpty()
        return next
    }

    fun notifyClient(reset: Reset, current: () -> Boolean): Boolean? {
        // The final TCP reply may still be committing to the TUN. The
        // classifier writer holds no queue or routing locks while waiting.
        val bytes = synchronized(reset.binding) { packet(reset, toClient = true) }
        if (!current()) return null
        val result = tun(bytes)
        if (result != false || retry == null) return result
        return retry.retryReset { if (current()) tun(bytes) else null }
    }

    // SYN-SENT requires an ACK covering the SYN. For established sockets
    // the RST sequence is the receiving end's next expected sequence.
    fun packet(reset: Reset, toClient: Boolean): ByteArray {
        val key = reset.key
        val flow = reset.binding
        val ip = ByteBuffer.allocate(40)
        ip.put(0, 0x45).putShort(2, 40).put(8, 64).put(9, 6)
        ip.putInt(12, if (toClient) key.remoteIp else CLIENT)
        ip.putInt(16, if (toClient) CLIENT else key.remoteIp)
        ip.putShort(20, (if (toClient) key.remotePort else key.localPort).toShort())
        ip.putShort(22, (if (toClient) key.localPort else key.remotePort).toShort())
        ip.putInt(24, if (toClient) flow.serverNext else flow.clientNext)
        val connecting = toClient && !flow.serverKnown
        if (connecting) ip.putInt(28, flow.initialSeq + 1)
        ip.put(32, 0x50).put(33, if (connecting) 0x14 else 0x04)
        ip.putShort(10, checksum(ip, 0, 20, 0))
        ip.putShort(36, checksum(ip, 12, 40, 6 + 20))
        return ip.array()
    }

    private fun checksum(ip: ByteBuffer, start: Int, end: Int, seed: Int): Short {
        var sum = seed
        for (i in start until end step 2) sum += ip.getShort(i).toInt() and 0xffff
        while (sum > 0xffff) sum = (sum and 0xffff) + (sum ushr 16)
        return sum.inv().toShort()
    }
}
