package io.github.gys0821.wgni

import io.github.gys0821.wgni.relay.VpnRelay
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

// Optional Linux test. Both relays use real UDP sockets on this host.
// Only Android's TUN, socket owner lookup and Network.bindSocket are simulated.
class LocalRelayIntegrationTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val tun = TestTun()
    private val faults = LinkedBlockingQueue<Fault>()
    private val failed: (Fault, Exception?) -> Unit = { fault, _ -> faults.add(fault) }

    private class BoundRoute(private val local: InetAddress) : RouteSource, VpnRelay.Binder {
        override val grant = RouteGrant(APP_VPN_KEY, 1, 3)
        val bound = CopyOnWriteArrayList<DatagramSocket>()
        override fun valid() = true
        override fun bind(socket: Socket) = error("Unexpected TCP bind")
        override fun bind(socket: DatagramSocket) {
            check(!socket.isBound && !socket.isConnected)
            socket.bind(InetSocketAddress(local, 0))
            bound.add(socket)
        }
        override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit) =
            object : RouteConnector {
                override val ref = ref
                private val relay = VpnRelay(this@BoundRoute, reply, failed)
                override fun trySend(packet: OwnedPacket) = relay.trySend(packet.bytes)
                override fun close() = relay.close()
            }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + SECONDS.toNanos(3)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out, faults=$faults" }
            Thread.sleep(10)
        }
    }

    // /proc/net is shared by a network namespace. Match the socket inode to
    // this child to avoid accepting an unrelated listener or UDP sender.
    private fun Process.sockets(protocol: String): List<String> {
        check(isAlive) { "Rust relay exited" }
        // The host JDK has pid(), but Android's compile-time stub omits it.
        val child = File("/proc/${Process::class.java.getMethod("pid").invoke(this)}")
        val descriptors = checkNotNull(child.resolve("fd").listFiles()).mapNotNull { file ->
            try { Files.readSymbolicLink(file.toPath()).toString() }
            catch (_: NoSuchFileException) { null }
        }
        return child.resolve("net/$protocol").readLines().drop(1).mapNotNull { line ->
            val fields = line.trim().split(Regex("\\s+"))
            fields[1].takeIf { "socket:[${fields[9]}]" in descriptors }
        }
    }

    private fun roundTrip(echo: DatagramSocket, port: Int): InetSocketAddress {
        val payload = Random.nextBytes(24)
        val packet = ByteBuffer.allocate(28 + payload.size).apply {
            put(0, 0x45)
            putShort(2, capacity().toShort())
            put(8, 64)
            put(9, 17)
            putInt(12, 0x0a000002)
            put(16, echo.localAddress.address)
            putShort(20, port.toShort())
            putShort(22, echo.localPort.toShort())
            putShort(24, (8 + payload.size).toShort())
            put(28, payload)
            var sum = (0 until 20 step 2).sumOf { getShort(it).toInt() and 65535 }
            while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
            putShort(10, sum.inv().toShort())
        }.array()
        tun.send(packet)
        val received = DatagramPacket(ByteArray(64), 64)
        echo.receive(received)
        // Respond only to the locally generated challenge, never arbitrary input.
        assertEquals(echo.localAddress, received.address)
        assertArrayEquals(payload, received.data.copyOf(received.length))
        echo.send(received)
        val response = checkNotNull(tun.incoming.poll(3, SECONDS)) { "No TUN reply, faults=$faults" }
        assertEquals(checkNotNull(FlowKey.parse(packet, packet.size)),
            FlowKey.parse(response, response.size, reply = true))
        assertArrayEquals(payload, response.copyOfRange(28, response.size))
        return received.socketAddress as InetSocketAddress
    }

    private fun exchange(rust: Process, relayPort: Int, echo: DatagramSocket, medium: Transport) {
        val direct = Random.nextInt(49152, 65535)
        val selected = direct + 1
        val source = BoundRoute(echo.localAddress)
        val ready = CountDownLatch(1)
        val routes = ReceiverRoutes(RoutePolicy(mapOf(10101 to APP_VPN_KEY)),
            owner = { _, local, _ -> if (local.port == selected) 10101 else 10102 },
            nanoTime = { 0L }, status = { if (it) ready.countDown() })
        TunnelSession(failed).use { tunnel ->
            tunnel.attempt().use { it.attach({ tun }) { _, _ -> } }
            Transfer({ false }, { null }, {}, failed, enhanced = true, window = 42,
                providerRoutes = RouteRegistry(listOf(source)), onRouteRefresh = {}).use { host ->
                Transfer({ true }, { null }, {}, failed, enhanced = true,
                    tunnel = tunnel, receiverRoutes = routes).use { peer ->
                    ServerSocket(0, 1, loopback).use { listener ->
                        listener.soTimeout = 3000
                        if (medium.isBluetooth) {
                            val outbound = Socket(loopback, listener.localPort)
                            peer.bluetooth(PeerStream(outbound), false, medium, "ABCDEFGHIJKLMNOP")
                            host.bluetooth(PeerStream(listener.accept()), true, medium,
                                "ABCDEFGHIJKLMNOP", relayPort)
                        } else {
                            peer.connect(listener.localSocketAddress as InetSocketAddress) {}
                            host.bridge(listener.accept(), relayPort)
                        }
                    }
                    assertTrue(ready.await(3, SECONDS))
                    val ordinary = roundTrip(echo, direct)
                    assertTrue(source.bound.isEmpty())
                    assertEquals(ordinary.port, rust.sockets("udp").single().substringAfter(':').toInt(16))
                    val routed = roundTrip(echo, selected)
                    assertEquals(source.bound.single().localSocketAddress, routed)
                    assertNotEquals(ordinary, routed)
                    assertEquals(ordinary, roundTrip(echo, direct))
                    assertEquals(routed, roundTrip(echo, selected))
                    assertEquals(1, source.bound.size)
                    assertTrue(faults.isEmpty())
                    host.requestStop()
                    assertEquals(Fault.REMOTE_STOP, faults.poll(3, SECONDS))
                }
            }
        }
        assertTrue(tun.closed)
        await { source.bound.single().isClosed && rust.sockets("udp").isEmpty() }
    }

    @Test fun twoAppsReachTheSameLocalEchoThroughDistinctRelays() = runRelays(Transport.AWARE)

    @Test fun classicWgb2KeepsTheRustAndJavaSocketsDistinct() = runRelays(Transport.CLASSIC)

    @Test fun codedWgb2KeepsTheRustAndJavaSocketsDistinct() = runRelays(Transport.CODED)

    private fun runRelays(medium: Transport) {
        val dir = System.getenv("GNIREHTET_LINUX")
        assumeTrue("Set GNIREHTET_LINUX to the Rust Linux release directory", !dir.isNullOrBlank())
        val local = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>().firstOrNull { ip ->
                val (a, b, c, d) = ip.address.map { it.toInt() and 255 }
                ip.isSiteLocalAddress && Frames.allowedDestination(a, b, c, d)
            }
        assumeTrue("Requires a private IPv4 address on a local interface", local != null)
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val rust = ProcessBuilder(File(dir, "gnirehtet").absolutePath, "relay", "-p", port.toString())
            .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
        try {
            await { rust.sockets("tcp").isNotEmpty() }
            assertEquals("0100007F:%04X".format(port), rust.sockets("tcp").single())
            DatagramSocket(0, checkNotNull(local)).use { echo ->
                echo.soTimeout = 3000
                exchange(rust, port, echo, medium)
            }
        } finally {
            rust.destroy()
            if (!rust.waitFor(3, SECONDS)) assertTrue(rust.destroyForcibly().waitFor(3, SECONDS))
        }
    }
}
