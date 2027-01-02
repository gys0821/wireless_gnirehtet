package io.github.gys0821.wgni

import io.github.gys0821.wgni.relay.VpnRelay
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

// Real loopback TCP sockets and production mux/relay. Only this test adapter
// rewrites the test IP to loopback and restores it before the mux sees replies.
class VpnPressureIntegrationTest {
    private class Source : RouteSource, VpnRelay.Binder {
        override val grant = RouteGrant(APP_VPN_KEY, 1, 3)
        val paused = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        lateinit var relay: VpnRelay

        override fun valid() = true
        override fun bind(socket: Socket) = check(!socket.isConnected)
        override fun bind(socket: DatagramSocket) = error("Unexpected UDP")

        override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit): RouteConnector {
            val restore: (ByteArray) -> Unit = if (reply is ClassicReplies) {
                ClassicReplies { packet, receipt ->
                    ByteBuffer.wrap(packet).putInt(12, 0xc0000201.toInt())
                    reply.offer(packet, receipt)
                }
            } else { packet ->
                ByteBuffer.wrap(packet).putInt(12, 0xc0000201.toInt())
                reply(packet)
            }
            relay = vpnRelay(this, restore, failed)
            return object : RouteConnector, FlowControlledRoute {
                override val ref = ref
                override fun trySend(packet: OwnedPacket): Boolean {
                    val copy = packet.bytes.clone()
                    ByteBuffer.wrap(copy).putInt(16, 0x7f000001)
                    return relay.trySend(copy)
                }
                override fun close() = relay.close()
                override fun setReadPaused(paused: Boolean) {
                    relay.setReadPaused(paused)
                    if (paused) this@Source.paused.countDown() else resumed.countDown()
                }
            }
        }
    }

    private class Download(val index: Int) {
        val payload = Random(index).nextBytes(65536)
        val result = ByteArray(payload.size)
        var next = 0
        var offset = 0
        var segments = 0

        fun request(port: Int, syn: Boolean = false): ByteArray {
            val size = if (syn) 44 else 40
            return ByteBuffer.allocate(size).apply {
                put(0, 0x45)
                putShort(2, size.toShort())
                put(8, 64)
                put(9, 6)
                putInt(12, 0x0a000002)
                putInt(16, 0xc0000201.toInt())
                putShort(20, (31000 + index).toShort())
                putShort(22, port.toShort())
                putInt(24, if (syn) 99 else 100)
                putInt(28, next)
                put(32, if (syn) 0x60 else 0x50)
                put(33, if (syn) 2 else 16)
                putShort(34, (-1).toShort())
                if (syn) putInt(40, 0x020405b4) // MSS 1460
            }.array()
        }
    }

    @Test fun editingOneUidReleasesItsVpnSocketsAndKeepsAnotherSelectedAppOnline() {
        val source = Source()
        val registry = RouteRegistry(listOf(source))
        val grants = checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY)))
        val provider = RouteTable(grants)
        val receiver = RouteTable(grants)
        val wire = LinkedBlockingQueue<ByteArray>()
        val resets = LinkedBlockingQueue<ByteArray>()
        val route = LinkedBlockingQueue<RouteRef>()
        val faults = LinkedBlockingQueue<Fault>()
        val direct = object : RouteConnector {
            override val ref = RouteRef(0, 1)
            override fun trySend(packet: OwnedPacket) = error("Unexpected fallback")
            override fun close() = Unit
        }
        val mux = RelayMux(registry, provider, { ref, up ->
            provider.update(ref, up)
            receiver.update(ref, up)
            if (up && ref.id == 1) route.add(ref)
        }, { bytes, _, current -> current() && wire.offer(bytes) }, { fault, _ -> faults.add(fault) })
        val sockets = mutableListOf<Socket>()
        val both = RoutePolicy(mapOf(1 to APP_VPN_KEY, 2 to APP_VPN_KEY))
        val config = ReceiverRoutes(both, { _, local, _ -> if (local.port in 31001..31063) 1 else 2 },
            nanoTime = { 0L })
        try {
            mux.start(direct)
            val vpn = checkNotNull(route.poll(3, SECONDS))
            FlowClassifier(config, receiver, { bytes, ref, current ->
                check(vpn == ref)
                current() && run { mux.submit(ref, bytes, bytes.size); true }
            }, { fault, _ -> faults.add(fault) }, resets = PolicyResets { resets.offer(it) }).use { app ->
                ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                    server.soTimeout = 3000
                    fun send(packet: ByteArray) = app.submit(packet, packet.size)
                    fun receive(): ByteArray {
                        val bytes = checkNotNull(wire.poll(3, SECONDS)) { "No reply, faults=$faults" }
                        assertTrue(app.accepts(bytes, bytes.size, vpn))
                        return bytes
                    }
                    fun open(index: Int) {
                        val flow = Download(index)
                        send(flow.request(server.localPort, syn = true))
                        sockets.add(server.accept())
                        val reply = ByteBuffer.wrap(receive())
                        assertEquals(0x12, reply.get(33).toInt())
                        flow.next = reply.getInt(24) + 1
                        send(flow.request(server.localPort))
                    }
                    for (index in 0..63) open(index)
                    assertEquals(64, source.relay.tcpCount())
                    assertTrue(app.updatePolicy(RoutePolicy(mapOf(2 to APP_VPN_KEY))))
                    val retired = (1..63).map {
                        val packet = checkNotNull(resets.poll(3, SECONDS))
                        assertEquals(4, packet[33].toInt())
                        checkNotNull(FlowKey.parse(packet, packet.size, reply = true)).localPort
                    }
                    assertEquals((31001..31063).toSet(), retired.toSet())
                    val deadline = System.nanoTime() + SECONDS.toNanos(3)
                    while (source.relay.tcpCount() > 1 && System.nanoTime() < deadline) Thread.sleep(2)
                    assertEquals(1, source.relay.tcpCount())
                    sockets.first().getOutputStream().write(77)
                    assertEquals(77, receive().last().toInt())
                    open(64)
                    assertEquals(2, source.relay.tcpCount())
                    assertEquals(0L, source.relay.capacityDrops())
                    assertEquals(0L, mux.discarded)
                    assertTrue(faults.isEmpty())
                }
            }
        } finally {
            mux.close()
            registry.close()
            sockets.forEach { it.close() }
        }
    }

    @Test fun blockedWriterPausesAndResumesThreeDownloadsWithoutLosingTcpData() = downloads(false)

    @Test fun classicHoldsThreeDownloadsPastFirstTimeoutAndResumesWithoutDuplicatingData() = downloads(true)

    private fun downloads(classic: Boolean) {
        val source = Source()
        val registry = RouteRegistry(listOf(source))
        val table = RouteTable(checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY))))
        val wire = LinkedBlockingQueue<ByteArray>()
        val barrier = CountDownLatch(1)
        val route = LinkedBlockingQueue<RouteRef>()
        val faults = LinkedBlockingQueue<Fault>()
        val direct = object : RouteConnector {
            override val ref = RouteRef(0, 1)
            override fun trySend(packet: OwnedPacket) = error("Unexpected fallback")
            override fun close() = Unit
        }
        val mux = RelayMux(registry, table, { ref, up ->
            table.update(ref, up)
            if (up && ref.id == 1) route.add(ref)
        }, { bytes, ref, current ->
            check(ref.id == 1)
            if (bytes[33].toInt() == 0x18) check(barrier.await(5, SECONDS))
            current() && wire.offer(bytes)
        }, { fault, _ -> faults.add(fault) }, classicBatch = if (!classic) null else { batch ->
            if (batch.any { it.bytes[33].toInt() == 0x18 }) check(barrier.await(5, SECONDS))
            for (frame in batch) {
                check(frame.ref.id == 1)
                frame.sent = frame.current() && wire.offer(frame.bytes)
            }
        })
        val sockets = mutableListOf<Socket>()
        try {
            mux.start(direct)
            val ref = checkNotNull(route.poll(3, SECONDS))
            fun response() = ByteBuffer.wrap(checkNotNull(wire.poll(3, SECONDS)) { "No reply, faults=$faults" })
            val downloads = List(3) { Download(it) }
            ServerSocket(0, 3, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 3000
                fun send(packet: ByteArray) = mux.submit(ref, packet, packet.size)
                for (flow in downloads) {
                    send(flow.request(server.localPort, syn = true))
                    sockets.add(server.accept())
                    val syn = response()
                    assertEquals(0x12, syn.get(33).toInt())
                    flow.next = syn.getInt(24) + 1
                    send(flow.request(server.localPort))
                }
                // Stop the writer until the mux applies transport-specific pressure.
                for (flow in downloads) sockets[flow.index].getOutputStream().write(flow.payload)
                assertTrue(source.paused.await(3, SECONDS))
                if (classic) {
                    // The original timer would have enqueued three duplicate segments.
                    assertNull(wire.poll(1200, java.util.concurrent.TimeUnit.MILLISECONDS))
                    assertEquals(0L, source.relay.retransmissions())
                }
                assertTrue(wire.isEmpty())
                barrier.countDown()
                assertTrue(source.resumed.await(3, SECONDS))
                while (downloads.any { it.offset < it.result.size }) {
                    val packet = response()
                    val flow = downloads[packet.getShort(22).toInt() - 31000]
                    assertEquals(0x18, packet.get(33).toInt())
                    assertEquals(flow.next, packet.getInt(24))
                    val length = packet.capacity() - 40
                    packet.position(40)
                    packet.get(flow.result, flow.offset, length)
                    flow.offset += length
                    flow.next += length
                    if (++flow.segments % 4 == 0 || flow.offset == flow.result.size)
                        send(flow.request(server.localPort))
                }
            }
            for (flow in downloads) assertArrayEquals(flow.payload, flow.result)
            assertTrue(faults.isEmpty())
            assertEquals(0L, mux.discarded)
            assertEquals(0L, source.relay.inboxDrops())
            assertEquals(0L, source.relay.retransmissions())
            val stats = table.metrics.sample().vpn.toPeer
            assertTrue(stats.pauses > 0)
            assertTrue(stats.peak <= 48)
        } finally {
            barrier.countDown()
            mux.close()
            registry.close()
            sockets.forEach { it.close() }
        }
    }
}
