package io.github.gys0821.wgni

import io.github.gys0821.wgni.VpnBindProbe.Event
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class VpnBindProbeTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val target = InetSocketAddress(local, 12345)
    private val clock = AtomicLong()

    private class FakeVpn : VpnBindProbe.Vpn {
        lateinit var report: (Event) -> Unit
        var watchCount = 0
        val closed = CountDownLatch(1)
        val started = CountDownLatch(1)
        val stream = CopyOnWriteArrayList<Socket>()
        val datagram = CopyOnWriteArrayList<DatagramSocket>()
        var onBind: () -> Unit = {}

        override fun watch(report: (Event) -> Unit) {
            watchCount++
            this.report = report
        }

        fun ready() {
            report(Event.AVAILABLE)
            report(Event.IPV4_DEFAULT)
            report(Event.VPN_INTERNET)
            report(Event.UNBLOCKED)
        }

        override fun bind(socket: Socket) {
            assertFalse(socket.isConnected)
            stream.add(socket)
            started.countDown()
            onBind()
        }

        override fun bind(socket: DatagramSocket) {
            assertFalse(socket.isConnected)
            datagram.add(socket)
            started.countDown()
            onBind()
        }

        override fun close() = closed.countDown()

        fun awaitClose() {
            assertTrue(closed.await(3, SECONDS))
            assertTrue(stream.all { it.isClosed })
            assertTrue(datagram.all { it.isClosed })
        }
    }

    private fun VpnBindProbe.awaitCounts(tcp: String, udp: String = tcp) {
        repeat(300) {
            val lines = summary().lines()
            if (tcp in lines[1] && udp in lines[2]) return
            Thread.sleep(10)
        }
        fail(summary())
    }

    @Test fun invalidEndpointsNeverRegisterOrOpenChannels() {
        for (address in listOf(InetSocketAddress(local, 0), InetSocketAddress("::1", 80),
            InetSocketAddress.createUnresolved("test.invalid", 80))) {
            val vpn = FakeVpn()
            VpnBindProbe(vpn, address).use {
                it.start()
                vpn.awaitClose()
                assertEquals(0, vpn.watchCount)
                assertTrue(it.summary().startsWith("Invalid target"))
            }
        }
    }

    @Test fun noIoBeforeExplicitUnblockedAndNoAutomaticRestartAfterInvalidation() {
        for (event in listOf(Event.NO_VPN, Event.NO_ROUTE, Event.BLOCKED, Event.LOST, Event.REPLACED)) {
            val vpn = FakeVpn()
            VpnBindProbe(vpn, target, clock::get).use { probe ->
                probe.start()
                vpn.report(Event.AVAILABLE)
                vpn.report(Event.VPN_INTERNET)
                vpn.report(Event.IPV4_DEFAULT)
                assertFalse(vpn.started.await(50, MILLISECONDS))
                vpn.report(event)
                vpn.ready()
                probe.start()
                vpn.awaitClose()
                assertTrue(probe.summary().startsWith(event.name))
                assertTrue(vpn.stream.isEmpty() && vpn.datagram.isEmpty())
                assertEquals(1, vpn.watchCount)
            }
        }
    }

    @Test fun replacementDuringBindingClosesUnconnectedSocket() {
        val vpn = FakeVpn()
        vpn.onBind = { vpn.report(Event.REPLACED) }
        VpnBindProbe(vpn, target, clock::get).use { probe ->
            probe.start()
            vpn.ready()
            vpn.awaitClose()
            assertFalse(vpn.stream.single().isConnected)
            assertTrue(vpn.datagram.isEmpty())
            assertTrue(probe.summary().startsWith("REPLACED"))
        }
    }

    @Test fun bindFailuresNeverConnectAndRateAndRuntimeAreBounded() {
        val vpn = FakeVpn()
        vpn.onBind = { throw IOException("sensitive detail") }
        VpnBindProbe(vpn, target, clock::get).use { probe ->
            probe.start()
            vpn.ready()
            vpn.ready()
            probe.awaitCounts("bindFail=2")
            clock.set(1_999)
            Thread.sleep(100)
            assertEquals(2, vpn.stream.size)
            assertEquals(2, vpn.datagram.size)
            clock.set(2_000)
            probe.awaitCounts("bindFail=4")
            clock.set(120_000)
            vpn.awaitClose()
            assertTrue(probe.summary().startsWith("Time limit"))
            assertFalse(probe.summary().contains("sensitive detail"))
            assertTrue(vpn.stream.all { !it.isConnected })
            assertTrue(vpn.datagram.all { !it.isConnected })
            assertEquals(4, vpn.stream.size)
        }
    }

    private val ids = mutableSetOf<String>()

    private fun checkRequest(data: ByteArray): Boolean {
        val line = String(data, Charsets.US_ASCII)
        assertTrue(line.matches(Regex("WGNI-P0 V [A-Za-z0-9_-]{1,48}\\n")))
        assertTrue(ids.add(line))
        return "-TP" in line || "-UP" in line
    }

    private fun echoTcp(socket: Socket): Boolean {
        socket.soTimeout = 3_000
        val bytes = ByteArrayOutputStream()
        while (bytes.size() < 80) {
            val next = socket.getInputStream().read()
            assertTrue(next >= 0)
            bytes.write(next)
            if (next == 10) break
        }
        val data = bytes.toByteArray()
        val persistent = checkRequest(data)
        socket.getOutputStream().write(data)
        return persistent
    }

    private fun echoUdp(socket: DatagramSocket, corruptFresh: Boolean = false) {
        val packet = DatagramPacket(ByteArray(80), 80)
        socket.receive(packet)
        val persistent = checkRequest(packet.data.copyOf(packet.length))
        if (!persistent && corruptFresh) packet.length++ // Valid prefix with one extra byte
        socket.send(packet)
    }

    @Test fun sameEndpointVerifiesBothTransportsAndDiscardsMalformedOrMissingEchoes() {
        val vpn = FakeVpn()
        ServerSocket(0, 4, local).use { server ->
            server.soTimeout = 3_000
            val address = InetSocketAddress(local, server.localPort)
            DatagramSocket(address).use { datagram ->
                datagram.soTimeout = 3_000
                VpnBindProbe(vpn, address, clock::get).use { probe ->
                    probe.start()
                    vpn.ready()
                    server.accept().use { first ->
                        server.accept().use { second ->
                            val persistent = if (echoTcp(first)) first else second
                            assertEquals(persistent === second, echoTcp(second))
                            repeat(2) { echoUdp(datagram) }
                            probe.awaitCounts("try=2 echo=2 reused=0")
                            clock.set(2_000)
                            server.accept().use { fresh ->
                                assertFalse(echoTcp(fresh))
                                assertTrue(echoTcp(persistent))
                                repeat(2) { echoUdp(datagram, corruptFresh = true) }
                                probe.awaitCounts("try=4 echo=4 reused=1", "try=4 echo=3 reused=1 fail=1")
                                assertEquals(3, vpn.stream.size)
                                assertEquals(3, vpn.datagram.size)
                                assertEquals(8, ids.size)
                                clock.set(4_000)
                                // Let both UDP probes reach the server without a reply.
                                repeat(2) { datagram.receive(DatagramPacket(ByteArray(80), 80)) }
                                clock.set(5_500)
                                probe.awaitCounts("try=6", "lost=2")
                                vpn.report(Event.LOST)
                                vpn.ready()
                                vpn.awaitClose()
                                val final = probe.summary()
                                assertTrue(final.startsWith("LOST"))
                                assertFalse(final.contains("127.0.0.1"))
                                assertFalse(final.contains("WGNI-P0"))
                                probe.close()
                                assertEquals(final, probe.summary())
                            }
                        }
                    }
                }
            }
        }
    }
}
