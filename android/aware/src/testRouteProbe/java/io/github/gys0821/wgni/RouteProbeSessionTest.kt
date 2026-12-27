package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class RouteProbeSessionTest {
    private val target = InetSocketAddress("192.0.2.1", 31417)

    @Test fun onlyNumericAllowedTargets() {
        assertEquals(target, probeEndpoint("192.0.2.1", "31417"))
        for (ip in listOf("example.org", "127.0.0.1", "10.0.0.2", "10.0.2.2", "224.0.0.1", "::1", "1.2.3.256"))
            assertNull(probeEndpoint(ip, "31417"))
        for (port in listOf("0", "-1", "65536", ""))
            assertNull(probeEndpoint("192.0.2.1", port))
    }

    private fun syn(port: Int) = ByteArray(40).apply {
        this[0] = 0x45
        this[3] = 40
        this[9] = 6
        this[12] = 10
        this[15] = 2
        target.address.address.copyInto(this, 16)
        this[20] = (port shr 8).toByte()
        this[21] = port.toByte()
        this[22] = (target.port shr 8).toByte()
        this[23] = target.port.toByte()
        this[32] = 0x50
        this[33] = 2
    }

    // Exercise the real receiver TUN pump, owner worker, window handshake and peer
    // framing. An excluded, mismatched or unowned packet must not precede the SYN.
    @Test fun onlyAdmittedPacketsReachTheUnmodifiedPeerAndLostPermissionIsFatal() {
        val tun = TestTun()
        val events = LinkedBlockingQueue<String>()
        val gate = ConnectionOwnerProbe(target, 10101, 10102, { _, local, _ ->
            when (local.port) {
                33001 -> 10101
                32002 -> -1
                32003 -> throw SecurityException()
                else -> 10101
            }
        }, { 0L })
        TunnelSession { fault, _ -> events.add(fault.name) }.use { tunnel ->
            tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
            Transfer(protect = { true }, establish = { null }, tunnel = tunnel,
                active = { events.add("ready") }, failure = { fault, _ -> events.add(fault.name) },
                enhanced = true, receiverGate = { gate }).use { transfer ->
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                    transfer.connect(server.localSocketAddress as InetSocketAddress) {}
                    server.soTimeout = 3000
                    server.accept().use { peer ->
                        peer.soTimeout = 3000
                        val input = DataInputStream(peer.getInputStream())
                        val output = DataOutputStream(peer.getOutputStream())
                        output.writeInt(0x57473031)
                        output.writeLong(123L)
                        assertEquals(1, input.readUnsignedByte())
                        output.writeInt(42)
                        assertEquals("ready", events.poll(3, SECONDS))
                        tun.send(syn(32000).apply { this[19] = 2 })
                        tun.send(syn(33001))
                        tun.send(syn(32002))
                        tun.send(syn(32001))
                        assertArrayEquals(syn(32001), ByteArray(40).also(input::readFully))
                        val limit = System.nanoTime() + SECONDS.toNanos(3)
                        while ("pending=0 " !in gate.summary() && System.nanoTime() < limit) Thread.sleep(5)
                        assertTrue(gate.summary(), "unknown=1/40B" in gate.summary())
                        assertTrue("Y→X=1" in gate.summary())
                        tun.send(syn(32003))
                        assertEquals(Fault.VPN_READ.name, events.poll(3, SECONDS))
                        assertEquals(40L, transfer.sample().sent)
                        assertEquals(0, input.available())
                    }
                }
            }
        }
        assertTrue("fatal=1" in gate.summary())
    }
}
