package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

// A scripted A peer can stop at each authenticated WG03 boundary. Use the
// real TUN read loop so premature admission, buffering and replay are visible.
class StandbyRoutesTest {
    private val session = StandbySession(routes = true)
    private val policy = RoutePolicy(mapOf(11001 to APP_VPN_KEY))
    private val grants = listOf(RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3))
    private val claims = AtomicInteger()
    private val lookups = AtomicInteger()
    private val events = LinkedBlockingQueue<String>()
    private val consumed = LinkedBlockingQueue<Int>()
    private val tun = TestTun()
    private val device = object : TunDevice by tun {
        override fun read(packet: ByteArray): Int = tun.read(packet).also {
            if (it > 0) consumed.add(packet[it - 1].toInt())
        }
    }
    private val local = InetAddress.getByName("127.0.0.1")
    private val routes = ReceiverRoutes(policy, { _, local, _ ->
        lookups.incrementAndGet()
        if (local.port == 31001) 11001 else 11002
    }, nanoTime = { 0L }) {}
    private fun packet(mark: Int, selected: Boolean = false) = ByteBuffer.allocate(29).apply {
        put(0, 0x45)
        putShort(2, 29)
        put(8, 64)
        put(9, 17)
        putInt(12, 0x0a000002)
        putInt(16, 0xc0000201.toInt())
        putShort(20, if (selected) 31001 else 31002)
        putShort(22, 443)
        putShort(24, 9)
        put(28, mark.toByte())
    }.array()

    private fun exercise(block: (DataInputStream, DataOutputStream, Socket) -> Unit) {
        TunnelSession { _, _ -> events.add("tun failure") }.use { tunnel ->
            val old = tunnel.attempt()
            old.attach({ device }) { _, _ -> events.add("old") }
            val peer = Transfer({ true }, { error("reopened TUN") },
                { events.add("active") }, { fault, _ -> events.add(fault.name) },
                enhanced = true, window = 70, tunnel = tunnel, standby = session, receiverRoutes = routes,
                beforeAttach = { claims.incrementAndGet(); old.close(); true })
            peer.use {
                ServerSocket(0, 2, local).use { listener ->
                    listener.soTimeout = 3000
                    peer.connect(InetSocketAddress(local, listener.localPort)) {}
                    listener.accept().use { a ->
                        a.soTimeout = 3000
                        val input = DataInputStream(a.getInputStream())
                        val output = DataOutputStream(a.getOutputStream())
                        output.writeInt(0x57473033)
                        output.writeLong(70)
                        output.writeByte(7)
                        output.write(session.bytes())
                        assertEquals(RouteHandshake.REQUEST, input.readUnsignedByte())
                        RouteHandshake.accept(input, output) { grants }
                        output.writeInt(37)
                        block(input, output, a)
                        assertFalse(tun.closed)
                    }
                }
            }
        }
        assertTrue(tun.closed)
    }

    @Test fun rejectedPreparationKeepsPreviousSender() = exercise { _, output, _ ->
        output.writeByte(1)
        assertEquals("ROUTE_HANDSHAKE", events.poll(3, SECONDS))
        assertEquals(0, claims.get())
        tun.send(packet(1))
        assertEquals("old", events.poll(3, SECONDS))
    }

    @Test fun invalidatingAndReverifyingTheSamePolicyCancelsPreparation() = exercise { _, output, _ ->
        policy.invalidate()
        assertTrue(policy.resumeVerified(RoutePolicy(mapOf(11001 to APP_VPN_KEY))))
        output.writeByte(0x0e)
        assertEquals("ROUTE_POLICY", events.poll(3, SECONDS))
        assertEquals(0, claims.get())
    }

    @Test fun noPayloadOrOwnerLookupsUntilCommitAndNoEarlyVpnTraffic() = exercise { input, output, socket ->
        output.writeByte(0x0e)
        assertEquals(2, input.readUnsignedByte())
        assertEquals(1, claims.get())
        for (marker in 1..4) {
            tun.send(packet(marker, selected = marker % 2 == 0))
            assertEquals(marker, consumed.poll(3, SECONDS))
        }
        socket.soTimeout = 100
        assertThrows(SocketTimeoutException::class.java) { input.readByte() }
        assertEquals(0, lookups.get())
        assertTrue(events.isEmpty())
        socket.soTimeout = 3000
        val codec = RouteFrameCodec(RouteTable(grants))
        assertTrue(codec.writeState(output, RouteRef(0, 1), true))
        assertEquals("active", events.poll(3, SECONDS))
        tun.send(packet(5, true))
        tun.send(packet(6))
        assertEquals(RouteFrameCodec.DATA, input.readUnsignedByte())
        assertEquals(RouteRef(0, 1), codec.readRef(input))
        assertArrayEquals(packet(6), ByteArray(29).also(input::readFully))
    }

    @Test fun losingCandidateNeverActivatesAfterTakingTunnel() = exercise { input, output, _ ->
        output.writeByte(0x0e)
        assertEquals(2, input.readUnsignedByte())
        output.writeByte(RouteFrameCodec.STATE)
        output.writeShort(1) // A VPN state can never substitute for Direct commit.
        output.writeInt(1)
        output.writeByte(1)
        assertEquals("ROUTE_HANDSHAKE", events.poll(3, SECONDS))
        tun.send(packet(7))
        assertEquals(7, consumed.poll(3, SECONDS))
        assertEquals(0, lookups.get())
        assertTrue(events.isEmpty())
    }

    @Test fun legacyOfferOrMissingCurrentMethodCannotStartRoutedTraffic() {
        for ((header, missing) in listOf(0x57473032 to false, 0x57473033 to false, 0x57473033 to true)) {
            val offered = if (missing) session else StandbySession()
            val peer = Transfer({ true }, { error("unexpected TUN") }, { events.add("active") },
                { fault, _ -> events.add(fault.name) }, enhanced = true, receiverRoutes = routes)
            peer.use {
                ServerSocket(0, 1, local).use { server ->
                    server.soTimeout = 3000
                    peer.connect(InetSocketAddress(local, server.localPort)) {}
                    server.accept().use { a ->
                        DataOutputStream(a.getOutputStream()).apply {
                            writeInt(header)
                            writeLong(70)
                            writeByte(if (missing) 6 else 7)
                            if (header == 0x57473033) write(offered.bytes())
                        }
                        assertEquals("ROUTE_TRANSPORT", events.poll(3, SECONDS))
                        assertFalse(peer.hasRoutes)
                        assertEquals(0, peer.sample().sent)
                    }
                }
            }
        }
    }
}
