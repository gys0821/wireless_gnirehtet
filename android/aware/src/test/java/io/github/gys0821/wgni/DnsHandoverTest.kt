package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

// All networking is loopback. The synthetic DNS packets never reach a resolver.
class DnsHandoverTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private fun listener() = ServerSocket(0, 2, local).apply { soTimeout = 5000 }
    private val server = listener()
    private val token = StandbySession.movable()
    private val tun = TestTun()
    private val vpn = TunnelSession { fault, _ -> fail(fault.name) }
    private val cache = DnsCache(listOf(InetAddress.getByName("8.8.8.8"))) { 1_000L }
    private val first = 51001 to 0x1001
    private val second = 51002 to 0x1002

    init { vpn.attempt().use { it.attach({ tun }) { _, _ -> } } }
    @After fun close() { vpn.close(); server.close() }

    private inner class Link(
        method: Transport, old: Link? = null, fresh: Boolean = false, commit: Boolean = true
    ) : Closeable {
        val a = LinkedBlockingQueue<String>()
        private val b = LinkedBlockingQueue<String>()
        val host: Transfer = Transfer({ false }, { null }, { a.add("active") },
            { fault, _ -> a.add(fault.name) }, enhanced = true, window = 42,
            offers = setOf(Transport.CLASSIC, Transport.CODED), standby = token,
            onProbe = if (old == null) null else ({ _ -> fail() }), previous = if (fresh) null else old?.host)
        val guest: Transfer = Transfer({ true }, { null }, { b.add("active") },
            { fault, _ -> b.add(fault.name) }, enhanced = true, window = 42,
            dnsCache = if (method == Transport.CODED) cache else null,
            tunnel = vpn, standby = token, previous = old?.guest,
            beforeAttach = if (old == null) null else ({ if (commit) old.guest.close(); commit }))

        init {
            listener().use { peer ->
                val socket = Socket(local, peer.localPort)
                val code = "ABCDEFGHJKLMNPQR"
                guest.bluetooth(PeerStream(socket), false, method, code)
                host.bluetooth(PeerStream(peer.accept()), true, method, code, server.localPort)
            }
        }

        fun ready(reused: Boolean) {
            assertEquals("active", b.poll(9, SECONDS))
            assertEquals("active", a.poll(9, SECONDS))
            assertEquals(reused, host.sample().relayReused)
            assertEquals(reused, guest.sample().relayReused)
        }

        override fun close() { guest.close(); host.close() }
    }

    // The existing test helper generates valid IPv4/UDP packets with a zero
    // UDP checksum. A transport port change leaves the IP checksum intact.
    private fun dns(reply: Boolean, client: Pair<Int, Int>) =
        codedDnsPacket(reply, client.second).apply {
            ByteBuffer.wrap(this).putShort(if (reply) 22 else 20, client.first.toShort())
        }

    private fun marker(reply: Boolean) = codedDnsPacket(reply, 999).apply {
        ByteBuffer.wrap(this).putShort(if (reply) 20 else 22, 9000)
    }

    private fun submit(relay: Socket) {
        tun.send(dns(false, first))
        tun.send(dns(false, second))
        val sentinel = marker(false)
        tun.send(sentinel)
        // The later non-DNS request proves B has consumed both TUN queries.
        val expected = dns(false, first) + sentinel
        val upstream = ByteArray(expected.size)
        DataInputStream(relay.getInputStream()).readFully(upstream)
        assertArrayEquals(expected, upstream)
    }

    private fun answer(relay: Socket): List<Pair<Int, Int>> {
        val sentinel = marker(true)
        relay.getOutputStream().write(dns(true, first) + sentinel)
        val result = mutableListOf<Pair<Int, Int>>()
        // Transfer delivers all coalesced replies before processing the next
        // frame. A marker gives positive evidence without a sleep or a timeout.
        while (true) {
            val next = requireNotNull(tun.incoming.poll(5, SECONDS)) { "Missing UDP marker" }
            if (next.contentEquals(sentinel)) return result
            val packet = ByteBuffer.wrap(next)
            assertEquals(53, packet.getShort(20).toInt() and 65535)
            result.add((packet.getShort(22).toInt() and 65535) to (packet.getShort(28).toInt() and 65535))
            assertTrue(result.size <= 2)
        }
    }

    private fun withPending(block: (Link, Socket) -> Unit) {
        Link(Transport.CODED).use { original ->
            server.accept().use { relay ->
                relay.soTimeout = 5000
                DataOutputStream(relay.getOutputStream()).writeInt(99)
                original.ready(false)
                submit(relay)
                assertEquals(1L, cache.coalesced)
                assertEquals(0L, original.guest.sample().dropped)
                block(original, relay)
            }
        }
    }

    @Test fun lateReplyOnReusedRelayReachesBothWaitersExactlyOnce() = withPending { old, relay ->
        Link(Transport.CLASSIC, old).use { next ->
            next.ready(true)
            old.host.close()
            assertEquals(listOf(first, second), answer(relay))
            assertEquals(0L, next.guest.sample().dropped)
            // The real reply still goes to its original destination, with no
            // additional fan-out for this already completed transaction.
            assertEquals(listOf(first), answer(relay))
        }
    }

    @Test fun cancelledMoveLeavesBothWaitersOnOriginalLink() = withPending { old, relay ->
        Link(Transport.CLASSIC, old, commit = false).use { next ->
            assertEquals("PEER_READ", next.a.poll(9, SECONDS))
            assertEquals(listOf(first, second), answer(relay))
            assertEquals(0L, old.guest.sample().dropped)
        }
    }

    @Test fun freshRelayCannotInheritAnOldWaiter() = withPending { old, _ ->
        Link(Transport.CLASSIC, old, fresh = true).use { next ->
            server.accept().use { relay ->
                relay.soTimeout = 5000
                DataOutputStream(relay.getOutputStream()).writeInt(100)
                next.ready(false)
                assertEquals(listOf(first), answer(relay))
            }
        }
    }
}
