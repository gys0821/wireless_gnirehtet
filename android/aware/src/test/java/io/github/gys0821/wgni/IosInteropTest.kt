package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

// Set WGNI_IOS_HOST to the Swift host executable to exercise the provider,
// including the embedded gnirehtet relay. Loopback replaces only the radio.
class IosInteropTest {
    private val code = "ABCDEFGHJKLMNPQR"
    private val tun = byteArrayOf(10, 0, 0, 2)

    @Test fun ble() = exercise(Transport.IOS_BLE, "05ad9948-e914-89e9-97d4-f142d47a3ebe")

    @Test fun aware() = exercise(Transport.IOS_AWARE, "2932f407-731e-8fa6-937a-b877686f803a")

    private fun exercise(method: Transport, expected: String) {
        val service = BluetoothProtocol.serviceId(method, code, false)
        assertEquals(expected, service.toString())
        assertNotEquals(service, BluetoothProtocol.serviceId(method, code, true))
        assertNotEquals(service, BluetoothProtocol.serviceId(Transport.CODED, code, false))
        assertTrue(method.selectable(host = false))
        assertFalse(method.selectable(host = true))
        assertNull(WireMethods.bit(method))

        val executable = System.getenv("WGNI_IOS_HOST") ?: return
        // The production filters reject loopback and gnirehtet's 10.0.2.2.
        // Bind the echo endpoints on a real local address without bypassing them.
        val address = NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp }
            .flatMap { it.inetAddresses.asSequence() }.filterIsInstance<Inet4Address>()
            .firstOrNull {
                val (a, b, c, d) = it.address.map { octet -> octet.toInt() and 255 }
                Frames.allowedDestination(a, b, c, d)
            } ?: error("The relay test requires a non-loopback IPv4 address")

        val process = ProcessBuilder(executable, method.name).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val port = FutureTask { process.inputStream.bufferedReader().readLine().toInt() }
            thread(isDaemon = true) { port.run() }
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port.get(10, SECONDS)), 5000)
                socket.soTimeout = 5000
                val peer = BluetoothProtocol.authenticate(PeerStream(socket), false, method, code, false)
                assertEquals(0x57473031, peer.input.readInt()) // WG01
                peer.input.readLong() // sharing window
                peer.output.writeByte(1)
                assertEquals(0, peer.input.readInt()) // first gnirehtet client ID
                peer.output.writeByte(1) // PING
                assertEquals(2, peer.input.readUnsignedByte())
                udp(peer, address)
                tcp(peer, address) {
                    // Shut down before the TCP echo endpoint can send a FIN.
                    peer.output.writeByte(3)
                    assertTrue("Provider did not honor STOP", process.waitFor(5, SECONDS))
                    assertEquals(0, process.exitValue())
                }
            }
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, SECONDS)
            process.inputStream.close()
            process.outputStream.close()
        }
    }

    private fun udp(peer: PeerStream, address: Inet4Address) {
        DatagramSocket(0, address).use { echo ->
            echo.soTimeout = 5000
            val payload = "WGNI UDP echo".toByteArray()
            val segment = ByteBuffer.allocate(8 + payload.size)
                .putShort(33442.toShort()).putShort(echo.localPort.toShort())
                .putShort((8 + payload.size).toShort()).putShort(0).put(payload)
            peer.output.write(packet(address, 17, segment.array()))
            val data = DatagramPacket(ByteArray(512), 512)
            echo.receive(data)
            assertEquals(address, data.address)
            assertArrayEquals(payload, data.data.copyOf(data.length))
            echo.send(data)
            val reply = response(peer, address, 17, echo.localPort, 33442)
            assertArrayEquals(payload, reply.copyOfRange(28, reply.size))
        }
    }

    private fun tcp(peer: PeerStream, address: Inet4Address, finish: () -> Unit) {
        ServerSocket(0, 1, address).use { listener ->
            listener.soTimeout = 5000
            fun send(seq: Int, ack: Int, flags: Int, data: ByteArray = byteArrayOf()) {
                val segment = ByteBuffer.allocate(20 + data.size)
                    .putShort(33441.toShort()).putShort(listener.localPort.toShort())
                    .putInt(seq).putInt(ack).put(0x50).put(flags.toByte())
                    .putShort(32768.toShort()).putShort(0).putShort(0).put(data)
                peer.output.write(packet(address, 6, segment.array()))
            }
            fun receive() = response(peer, address, 6, listener.localPort, 33441)
            send(100, 0, 2) // SYN
            listener.accept().use { echo ->
                echo.soTimeout = 5000
                assertEquals(address, echo.inetAddress)
                val synAck = ByteBuffer.wrap(receive())
                assertEquals(0x12, synAck.get(33).toInt() and 0x12)
                assertEquals(101, synAck.getInt(28))
                val ack = synAck.getInt(24) + 1
                send(101, ack, 0x10)
                val payload = "WGNI TCP echo".toByteArray()
                send(101, ack, 0x18, payload)
                val data = ByteArray(payload.size)
                DataInputStream(echo.getInputStream()).readFully(data)
                assertArrayEquals(payload, data)
                echo.getOutputStream().write(data)
                val received = ByteArrayOutputStream()
                // gnirehtet may send an empty ACK before the response.
                for (i in 0..payload.size) {
                    val reply = receive()
                    val start = 20 + (reply[32].toInt() ushr 4 and 15) * 4
                    received.write(reply, start, reply.size - start)
                    if (received.size() >= payload.size) break
                }
                assertArrayEquals(payload, received.toByteArray())
                finish()
            }
        }
    }

    private fun packet(address: Inet4Address, protocol: Int, segment: ByteArray): ByteArray {
        val size = 20 + segment.size
        val buffer = ByteBuffer.allocate(size)
            .put(0x45).put(0).putShort(size.toShort()).putShort(7).putShort(0)
            .put(64).put(protocol.toByte()).putShort(0).put(tun).put(address.address).put(segment)
        val packet = buffer.array()
        buffer.putShort(10, checksum(packet, 0, 20).toShort())
        val sum = checksum(packet, 12, size, protocol + segment.size)
        if (protocol == 6) buffer.putShort(36, sum.toShort())
        else buffer.putShort(26, (if (sum == 0) 0xffff else sum).toShort())
        assertTrue(Frames.allowed(packet, size))
        return packet
    }

    private fun response(
        peer: PeerStream, address: Inet4Address, protocol: Int, srcPort: Int, dstPort: Int
    ): ByteArray {
        val frame = ByteArray(65535)
        val length = Frames.read(peer.input, frame)
        assertEquals(0, checksum(frame, 0, 20))
        assertEquals(protocol, frame[9].toInt())
        assertArrayEquals(address.address + tun, frame.copyOfRange(12, 20))
        val buffer = ByteBuffer.wrap(frame)
        assertEquals(srcPort.toShort(), buffer.getShort(20))
        assertEquals(dstPort.toShort(), buffer.getShort(22))
        return frame.copyOf(length)
    }

    private fun checksum(packet: ByteArray, start: Int, end: Int, seed: Int = 0): Int {
        var sum = seed
        for (i in start until end) {
            val value = packet[i].toInt() and 255
            sum += if (i % 2 == 0) value shl 8 else value
        }
        while (sum > 0xffff) sum = (sum and 0xffff) + (sum ushr 16)
        return sum xor 0xffff
    }
}
