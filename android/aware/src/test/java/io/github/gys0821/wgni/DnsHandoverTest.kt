package io.github.gys0821.wgni

import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// All networking is loopback. The synthetic DNS packets never reach a resolver.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DnsHandoverTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private fun listener() = ServerSocket(0, 2, local).apply { soTimeout = 5000 }
    private val server = listener()
    private val token = StandbySession.movable()
    private val tun = TestTun()
    private val device = object : TunDevice by tun {
        @Volatile var blockedId = -1
        @Volatile var refusals = 0
        override fun write(packet: ByteArray, size: Int): Boolean {
            if (size >= 40 && ByteBuffer.wrap(packet).getShort(28).toInt() == blockedId) {
                refusals++
                return false
            }
            return tun.write(packet, size)
        }
    }
    private val vpn = TunnelSession { fault, _ -> fail(fault.name) }
    private fun newCache() = DnsCache(listOf(InetAddress.getByName("8.8.8.8"))) { 1_000L }
    private val cache = newCache()
    private val first = 51001 to 0x1001
    private val second = 51002 to 0x1002

    init { vpn.attempt().use { it.attach({ device }) { _, _ -> } } }
    @After fun close() { vpn.close(); server.close() }

    private inner class Link(
        method: Transport, old: Link? = null, fresh: Boolean = false, commit: Boolean = true
    ) : Closeable {
        val a = LinkedBlockingQueue<String>()
        private val b = LinkedBlockingQueue<String>()
        val monitor = DnsMonitor(listOf(InetAddress.getByName("8.8.8.8")),
            Handler(Looper.getMainLooper()), coded = method == Transport.CODED) {}
        val host: Transfer = Transfer({ false }, { null }, { a.add("active") },
            { fault, _ -> a.add(fault.name) }, enhanced = true, window = 42,
            offers = setOf(Transport.CLASSIC, Transport.CODED), standby = token,
            onProbe = if (old == null) null else ({ _ -> fail() }), previous = if (fresh) null else old?.host)
        val guest: Transfer = Transfer({ true }, { null }, { b.add("active") },
            { fault, _ -> b.add(fault.name) }, enhanced = true, window = 42,
            dnsMonitor = monitor, dnsCache = when {
                method != Transport.CODED -> null
                old == null -> cache
                else -> newCache()
            },
            tunnel = vpn, standby = token, previous = old?.guest,
            beforeAttach = if (old == null) null else ({ if (commit) old.guest.close(); commit }))

        init {
            listener().use { peer ->
                if (method == Transport.AWARE) {
                    guest.connect(InetSocketAddress(local, peer.localPort)) {}
                    host.bridge(peer.accept(), server.localPort)
                } else {
                    val socket = Socket(local, peer.localPort)
                    val code = "ABCDEFGHJKLMNPQR"
                    guest.bluetooth(PeerStream(socket), false, method, code)
                    host.bluetooth(PeerStream(peer.accept()), true, method, code, server.localPort)
                }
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

    private fun submit(relay: Socket, leader: ByteArray = dns(false, first), waiter: Pair<Int, Int>? = second) {
        tun.send(leader)
        if (waiter != null) tun.send(dns(false, waiter))
        val sentinel = marker(false)
        tun.send(sentinel)
        // The later non-DNS request proves B has consumed both TUN queries.
        val expected = leader + sentinel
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
            assertTrue(result.size <= 3)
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
            tun.dropNext = 1
            assertEquals(listOf(first, second), answer(relay))
            assertEquals(0L, next.guest.sample().dropped)
            // The real reply still goes to its original destination, with no
            // additional fan-out for this already completed transaction.
            assertEquals(listOf(first), answer(relay))
        }
    }

    @Test fun classicAndAwareRetryConfiguredDnsOnlyAndCountAFinalRefusalOnce() {
        for (method in listOf(Transport.CLASSIC, Transport.AWARE)) {
            Link(method).use { link ->
                server.accept().use { relay ->
                    relay.soTimeout = 5000
                    DataOutputStream(relay.getOutputStream()).writeInt(99)
                    link.ready(false)
                    submit(relay, waiter = null)
                    tun.dropNext = 1
                    assertEquals(listOf(first), answer(relay))
                    assertEquals(0L, link.guest.sample().dropped)
                    assertEquals(0, link.monitor.sample().pending)

                    submit(relay, waiter = null)
                    device.refusals = 0
                    device.blockedId = first.second
                    assertTrue(answer(relay).isEmpty())
                    assertTrue(device.refusals in 2..4)
                    assertEquals(1L, link.guest.sample().dropped)
                    assertEquals(1L, link.monitor.sample().tunDrops)
                    assertEquals(0, link.monitor.sample().pending)

                    // Non-DNS traffic and unconfigured resolvers do not
                    // receive even a single retry. Fence with a UDP marker.
                    val id = first.second + 1
                    val other = codedDnsPacket(true, id).apply {
                        ByteBuffer.wrap(this).putInt(12, 0x01010101)
                    }
                    val ordinary = codedDnsPacket(true, id).apply {
                        ByteBuffer.wrap(this).putShort(20, 9000)
                    }
                    device.refusals = 0
                    device.blockedId = id
                    val marker = marker(true)
                    relay.getOutputStream().write(other + ordinary + marker)
                    assertArrayEquals(marker, tun.incoming.poll(5, SECONDS))
                    assertEquals(2, device.refusals)
                    assertEquals(3L, link.guest.sample().dropped)
                    assertEquals(1L, link.monitor.sample().tunDrops)
                    device.blockedId = -1
                }
            }
        }
    }

    @Test fun leaderRetryAfterMoveForwardsAndStillDeliversTheCoalescedAnswer() = withPending { old, relay ->
        Link(Transport.CLASSIC, old).use { next ->
            next.ready(true)
            submit(relay, waiter = null)
            assertEquals(listOf(first, second), answer(relay))
            assertEquals(listOf(first), answer(relay))
        }
    }

    @Test fun changingTheQuestionOnTheNewPathSuppressesOldFanOut() = withPending { old, relay ->
        Link(Transport.CLASSIC, old).use { next ->
            next.ready(true)
            val changed = dns(false, first).apply { this[41] = 'b'.code.toByte() }
            submit(relay, changed, waiter = null)
            assertEquals(listOf(first), answer(relay))
        }
    }

    @Test fun moveBackToLeMatchesBothTheOldAndNewCallerExactlyOnce() = withPending { old, relay ->
        Link(Transport.CLASSIC, old).use { middle ->
            middle.ready(true)
            Link(Transport.CODED, middle).use { next ->
                next.ready(true)
                val third = 51003 to 0x1003
                submit(relay, waiter = third)
                assertEquals(listOf(first, second, third), answer(relay).sortedBy { it.first })
                assertEquals(listOf(first), answer(relay))
            }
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
