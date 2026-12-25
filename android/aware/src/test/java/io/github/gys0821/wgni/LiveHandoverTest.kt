package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

// Real Transfer/PeerWire/WGB2 on loopback. A second relay connection cannot
// accidentally pass the live move tests: no one would send its client ID.
class LiveHandoverTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private fun listener() = ServerSocket(0, 2, local).apply { soTimeout = 4000 }
    private val server = listener()
    private val token = StandbySession.movable()
    private val tun = TestTun()
    private val vpn = TunnelSession { fault, _ -> fail(fault.name) }
    private val down = relayTcpPacket(400)
    private val up = sealRelayPacket(relayTcpPacket(170).apply {
        ByteBuffer.wrap(this).putInt(12, 0x0a000002).putInt(16, 0xcb007105.toInt())
            .putShort(20, 55100.toShort()).putShort(22, 443)
    })

    init { vpn.attempt().use { it.attach({ tun }) { _, _ -> } } }
    @After fun close() { vpn.close(); server.close() }

    private inner class Link(
        method: Transport = Transport.AWARE, old: Link? = null, session: StandbySession = token,
        provider: Transfer? = old?.host,
        beforeData: () -> Unit = {}, requested: () -> Unit = {},
        clock: () -> Long = { System.nanoTime() / 1_000_000L },
        post: ((Runnable) -> Boolean)? = null, commit: () -> Boolean = { true }
    ) : Closeable {
        val a = LinkedBlockingQueue<String>()
        val b = LinkedBlockingQueue<String>()
        val host: Transfer = Transfer({ false }, { null }, { a.add("active") },
            { fault, _ -> a.add(fault.name) }, enhanced = true, window = 42,
            offers = setOf(Transport.AWARE, Transport.CLASSIC, Transport.CODED), standby = session,
            onProbe = if (old == null) null else ({ _ -> fail() }), previous = provider)
        val guest: Transfer = Transfer({ true }, { null }, { b.add("active") },
            { fault, _ -> b.add(fault.name) }, enhanced = true, window = 42,
            tunnel = vpn, standby = session, previous = old?.guest,
            onMoveRequested = requested, postAttach = post, moveClock = clock,
            beforeAttach = if (old == null) null else ({
                commit().also { if (it) old.guest.close() }
            }))

        init {
            listener().use { peer ->
                if (method.isBluetooth) {
                    val socket = Socket(local, peer.localPort)
                    val code = "ABCDEFGHJKLMNPQR"
                    guest.bluetooth(PeerStream(socket), false, method, code)
                    val conn = peer.accept()
                    val output = object : FilterOutputStream(conn.getOutputStream()) {
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            if (len > 100) beforeData()
                            out.write(b, off, len)
                        }
                    }
                    host.bluetooth(PeerStream(conn, conn.getInputStream(), output), true,
                        method, code, server.localPort)
                } else {
                    guest.connect(InetSocketAddress(local, peer.localPort)) {}
                    host.bridge(peer.accept(), server.localPort)
                }
            }
        }

        fun ready(reused: Boolean = true) {
            assertEquals("active", b.poll(5, TimeUnit.SECONDS))
            assertEquals("active", a.poll(5, TimeUnit.SECONDS))
            assertEquals(reused, host.sample().relayReused)
            assertEquals(reused, guest.sample().relayReused)
        }

        fun relay(id: Int = 99): Socket = server.accept().apply {
            soTimeout = 4000
            DataOutputStream(getOutputStream()).writeInt(id)
            ready(false)
        }

        override fun close() { guest.close(); host.close() }
    }

    private fun Socket.expectUp() {
        val bytes = ByteArray(up.size)
        DataInputStream(getInputStream()).readFully(bytes)
        assertArrayEquals(up, bytes)
    }

    private fun Socket.exchange() {
        tun.send(up)
        expectUp()
        getOutputStream().write(down)
        assertArrayEquals(down, tun.incoming.poll(4, TimeUnit.SECONDS))
    }

    @Test fun twoMovesKeepTheSameRelayPartialFrameAndPausedTunBacklog() {
        Link().use { first ->
            first.relay().use { relay ->
                relay.exchange()
                relay.getOutputStream().write(down, 0, 7)
                Link(Transport.CLASSIC, first) { tun.send(up); true }.use { second ->
                    second.ready()
                    for (task in listOf(second.host, second.guest)) {
                        val move = requireNotNull(task.sample().relayMove)
                        assertEquals(1L, move.hop)
                        assertNull(move.pendingBluetooth)
                        assertTrue(move.drainMs >= 0)
                    }
                    first.host.close()
                    relay.expectUp()
                    relay.getOutputStream().write(down, 7, down.size - 7)
                    assertArrayEquals(down, tun.incoming.poll(4, TimeUnit.SECONDS))
                    Link(Transport.CODED, second).use { third ->
                        third.ready()
                        for (task in listOf(third.host, third.guest)) {
                            val move = requireNotNull(task.sample().relayMove)
                            assertEquals(2L, move.hop)
                            assertNotNull(move.pendingBluetooth)
                        }
                        second.host.close()
                        relay.exchange()
                        assertNull(tun.incoming.poll())
                        assertFalse(tun.closed)
                    }
                }
            }
        }
    }

    @Test fun cancellationAfterSealReturnsBothDirectionsToOriginal() {
        Link().use { original ->
            original.relay().use { relay ->
                Link(Transport.AWARE, original) {
                    tun.send(up)
                    relay.getOutputStream().write(down)
                    false
                }.use { cancelled ->
                    relay.expectUp()
                    assertArrayEquals(down, tun.incoming.poll(4, TimeUnit.SECONDS))
                    assertEquals("PEER_READ", cancelled.a.poll(4, TimeUnit.SECONDS))
                    assertNull(cancelled.host.sample().relayMove)
                    assertNull(cancelled.guest.sample().relayMove)
                    assertNull(cancelled.b.poll())
                    relay.exchange()
                    assertNull(original.a.poll())
                    assertNull(original.b.poll())
                }
            }
        }
    }

    @Test fun elapsedSleepCannotConsumeTheReadyMarginOrCloseTheOriginal() {
        val claims = LinkedBlockingQueue<Runnable>()
        val elapsed = java.util.concurrent.atomic.AtomicLong(100)
        var committed = false
        Link().use { original ->
            original.relay().use { relay ->
                Link(Transport.CLASSIC, original, clock = elapsed::get,
                    post = { claims.offer(it) }, commit = { committed = true; true }).use { next ->
                    val claim = checkNotNull(claims.poll(4, TimeUnit.SECONDS))
                    // Simulate waking just before expiry, ahead of the watchdog.
                    elapsed.addAndGet(7_100)
                    claim.run()
                    assertEquals("VPN_START", next.b.poll(3, TimeUnit.SECONDS))
                    assertEquals("PEER_READ", next.a.poll(3, TimeUnit.SECONDS))
                    assertFalse(committed)
                    relay.exchange()
                }
            }
        }
    }

    @Test fun queuedRouteClaimExpiresWithMoveAndCannotCloseTheOriginal() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requested = CountDownLatch(1)
        val claims = LinkedBlockingQueue<Runnable>()
        var committed = false
        Link(Transport.CODED, beforeData = {
            blocked.countDown()
            check(release.await(8, TimeUnit.SECONDS))
        }).use { original ->
            original.relay().use { relay ->
                relay.getOutputStream().write(down)
                assertTrue(blocked.await(3, TimeUnit.SECONDS))
                Link(Transport.AWARE, original, requested = requested::countDown,
                    post = { claims.offer(it) }, commit = { committed = true; true }).use { next ->
                    assertTrue(requested.await(3, TimeUnit.SECONDS))
                    // Leave less than six seconds for the posted claim. It
                    // would still be pending if the route had a fresh 8 s.
                    Thread.sleep(2_500)
                    release.countDown()
                    val claim = checkNotNull(claims.poll(3, TimeUnit.SECONDS))
                    assertTrue(next.guest.sample().relayReused)
                    assertArrayEquals(down, tun.incoming.poll(1, TimeUnit.SECONDS))
                    assertTrue(next.b.poll(7, TimeUnit.SECONDS) in setOf("PEER_READ", "VPN_START"))
                    assertEquals("PEER_READ", next.a.poll(2, TimeUnit.SECONDS))
                    relay.exchange()
                    claim.run()
                    assertFalse(committed)
                    assertNull(next.b.poll())
                    relay.exchange()
                    assertNull(original.a.poll())
                    assertNull(original.b.poll())
                }
            }
        }
    }

    @Test fun legacyTokenAndMissingProviderUseFreshRelay() {
        for (session in listOf(StandbySession(), token)) {
            Link(session = session).use { original ->
                original.relay().use {
                    val provider = if (session.supportsMove) null else original.host
                    Link(Transport.AWARE, original, session, provider).use { next ->
                        next.relay(100).use { relay -> relay.exchange() }
                    }
                }
            }
        }
    }

    private fun rejectMove(original: Transfer, session: StandbySession = token, direct: Boolean = true,
                           id: Int = 99, hop: Long = 0, fault: Fault = Fault.PEER_READ) {
        val failures = LinkedBlockingQueue<Fault>()
        Transfer({ false }, { null }, { fail() }, { f, _ -> failures.add(f) },
            enhanced = true, window = 42, offers = setOf(Transport.AWARE),
            standby = session, previous = original, onProbe = if (direct) ({ _ -> fail() }) else null
        ).use { candidate ->
            listener().use { peer ->
                Socket(local, peer.localPort).use { guest ->
                    guest.soTimeout = 4000
                    candidate.bridge(peer.accept(), server.localPort)
                    val input = DataInputStream(guest.getInputStream())
                    assertEquals(0x57473033, input.readInt())
                    assertEquals(42L, input.readLong())
                    assertEquals(1, input.readUnsignedByte())
                    val hello = ByteArray(StandbySession.SIZE)
                    input.readFully(hello)
                    assertArrayEquals(session.bytes(), hello)
                    DataOutputStream(guest.getOutputStream()).apply {
                        writeByte(10)
                        writeInt(id)
                        writeLong(hop)
                    }
                    assertEquals(fault, failures.poll(4, TimeUnit.SECONDS))
                }
            }
        }
    }

    @Test fun onlyDirectCapablePeersCanMoveAnExactLiveGeneration() {
        Link().use { original ->
            original.relay().use { relay ->
                rejectMove(original.host, direct = false)
                rejectMove(original.host, StandbySession())
                rejectMove(original.host, StandbySession.movable(), fault = Fault.PEER_CHECK)
                rejectMove(original.host, id = 100, fault = Fault.PEER_CHECK)
                rejectMove(original.host, hop = 1, fault = Fault.PEER_CHECK)
                relay.exchange()
            }
        }
    }
}
