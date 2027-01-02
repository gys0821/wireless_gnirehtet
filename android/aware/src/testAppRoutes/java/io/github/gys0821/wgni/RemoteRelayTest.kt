package io.github.gys0821.wgni

import android.net.IpPrefix
import io.github.gys0821.wgni.relay.VpnRelay
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Same client, framing, server, Java selector and real destination sockets as
// production. Substitute a local stream for Binder's AF_UNIX descriptor and
// record the binding calls rather than relying on an Android VPN on the host.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteRelayTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val routes = VpnIpv4Routes.from(listOf(IpPrefix(local, 32)))
    private val tcp = AtomicInteger()
    private val udp = AtomicInteger()
    private val binder = object : VpnRelay.Binder {
        override fun valid() = true
        override fun bind(socket: Socket) {
            check(!socket.isConnected)
            tcp.incrementAndGet()
        }
        override fun bind(socket: DatagramSocket) {
            check(!socket.isConnected)
            udp.incrementAndGet()
        }
    }
    private val outside = AtomicLong()
    private val lost = CountDownLatch(1)
    private val hostClosed = CountDownLatch(1)
    private val active = AtomicBoolean(true)
    private val replies = LinkedBlockingQueue<ByteArray>()
    private val tickets = LinkedBlockingQueue<ClassicReplies.Receipt>()

    private fun sockets(test: (Socket, Socket) -> Unit) {
        ServerSocket(0, 1, local).use { listener ->
            Socket(local, listener.localPort).use { client ->
                listener.accept().use { helper ->
                    client.tcpNoDelay = true
                    helper.tcpNoDelay = true
                    test(client, helper)
                }
            }
        }
    }

    private fun Socket.stream() = RelayStream(getInputStream(), getOutputStream(), ::close)

    private fun client(pipe: RelayStream, classic: Boolean = false): RemoteVpnConnector {
        val reply: (ByteArray) -> Unit = if (classic) ClassicReplies { packet, receipt ->
            if (receipt != null) tickets.add(receipt)
            replies.add(packet)
        } else { packet -> replies.add(packet) }
        return RemoteVpnConnector(RouteRef(1, 2), routes, outside, active::get, reply,
            { _, broken -> if (broken) lost.countDown() }, pipe)
    }

    private fun connected(classic: Boolean = false, test: (RemoteVpnConnector, RelayHost) -> Unit) {
        sockets { a, b ->
            RelayHost(b.stream(), binder, classic, routes::coversDestination, hostClosed::countDown).use { host ->
                host.start()
                client(a.stream(), classic).use { client ->
                    client.start()
                    test(client, host)
                }
                assertTrue(hostClosed.await(3, SECONDS))
            }
        }
    }

    private fun request(port: Int, tcp: Boolean = false, ack: Int? = null) =
        ByteBuffer.allocate(if (tcp) 40 else 32).apply {
            put(0, 0x45)
            putShort(2, capacity().toShort())
            put(8, 64)
            put(9, if (tcp) 6 else 17)
            putInt(12, 0x0a000002)
            putInt(16, 0x7f000001)
            putShort(20, 31234)
            putShort(22, port.toShort())
            if (tcp) {
                putInt(24, if (ack == null) 99 else 100)
                putInt(28, ack ?: 0)
                put(32, 0x50)
                put(33, if (ack == null) 2 else 16)
                putShort(34, (-1).toShort())
            } else {
                putShort(24, 12)
                putInt(28, 0x12345678)
            }
        }.array()

    private fun waitUntil(test: () -> Boolean) {
        val deadline = System.nanoTime() + SECONDS.toNanos(3)
        while (!test()) {
            assertTrue("Timed out", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    @Test fun udpRoundTripAndStatisticsStayWithinApprovedGeneration() = connected { client, host ->
        DatagramSocket(0, local).use { echo ->
            echo.soTimeout = 3000
            val request = request(echo.localPort)
            assertFalse(client.trySend(OwnedPacket(request.clone().apply { this[19] = 2 })))
            assertEquals(1L, outside.get())
            assertTrue(client.trySend(OwnedPacket(request)))
            val wire = DatagramPacket(ByteArray(32), 32)
            echo.receive(wire)
            assertEquals(4, wire.length)
            echo.send(wire)
            val response = checkNotNull(replies.poll(3, SECONDS))
            assertArrayEquals(request.copyOfRange(28, 32), response.copyOfRange(28, 32))
            assertEquals(1, udp.get())
            assertEquals(0, tcp.get())
            waitUntil { client.relayStats()?.udp == 1 }
            host.close()
            assertTrue(lost.await(3, SECONDS))
            assertTrue(client.closed)
            assertFalse(client.trySend(OwnedPacket(request)))
        }
    }

    @Test fun repeatedLiveEditsReleaseHelperSocketsWithoutReplacingTheChannel() = connected { client, _ ->
        val table = RouteTable(listOf(RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3)))
        table.update(RouteRef(0, 1), true)
        table.update(client.ref, true)
        fun both() = RoutePolicy(mapOf(1 to APP_VPN_KEY, 2 to APP_VPN_KEY))
        val config = ReceiverRoutes(both(), { _, address, _ -> if (address.port == 31000) 1 else 2 },
            nanoTime = { 0L })
        val failures = LinkedBlockingQueue<Fault>()
        val retired = LinkedBlockingQueue<Int>()
        // As in the pressure fixture, map the wire's test IP to loopback
        // only between the receiver classifier and the local relay client.
        FlowClassifier(config, table, { bytes, ref, current ->
            check(client.ref == ref)
            current() && client.trySend(OwnedPacket(ByteBuffer.wrap(bytes.clone()).putInt(16, 0x7f000001).array()))
        }, { fault, _ -> failures.add(fault) }, resets = PolicyResets { bytes ->
            retired.offer(checkNotNull(FlowKey.parse(bytes, bytes.size, reply = true)).localPort)
        }).use { classifier ->
            ServerSocket(0, 4, local).use { server ->
                server.soTimeout = 3000
                fun send(port: Int, ack: Int? = null) {
                    val bytes = ByteBuffer.wrap(request(server.localPort, true, ack))
                        .putInt(16, 0xc0000201.toInt()).putShort(20, port.toShort()).array()
                    classifier.submit(bytes, bytes.size)
                }
                fun receive(port: Int): ByteBuffer {
                    val bytes = checkNotNull(replies.poll(3, SECONDS))
                    val packet = ByteBuffer.wrap(bytes).putInt(12, 0xc0000201.toInt())
                    assertEquals(port, packet.getShort(22).toInt())
                    assertTrue(classifier.accepts(bytes, bytes.size, client.ref))
                    return packet
                }
                fun connect(port: Int): Socket {
                    send(port)
                    val syn = receive(port)
                    assertEquals(0x12, syn.get(33).toInt())
                    send(port, syn.getInt(24) + 1)
                    return server.accept()
                }
                connect(31000).use { kept ->
                    // More edits than the relay's total TCP socket limit.
                    repeat(70) { i ->
                        val port = 31001 + i
                        connect(port).use {
                            waitUntil { client.relayStats()?.tcp == 2 }
                            assertTrue(classifier.updatePolicy(RoutePolicy(mapOf(1 to APP_VPN_KEY))))
                            assertEquals(port, retired.poll(3, SECONDS))
                            waitUntil { client.relayStats()?.tcp == 1 }
                            assertTrue(classifier.updatePolicy(both()))
                        }
                    }
                    kept.getOutputStream().write(42)
                    assertEquals(42, receive(31000).get(40).toInt())
                    assertEquals(0L, client.capacityDrops)
                    assertEquals(71, tcp.get())
                    assertFalse(client.closed)
                    assertTrue(failures.isEmpty())
                }
            }
        }
    }

    @Test fun bluetoothWriteReceiptAndRemoteFlowControlSurviveThePipe() = connected(true) { client, _ ->
        ServerSocket(0, 1, local).use { server ->
            server.soTimeout = 3000
            val port = server.localPort
            assertTrue(client.trySend(OwnedPacket(request(port, true))))
            server.accept().use { socket ->
                val syn = ByteBuffer.wrap(checkNotNull(replies.poll(3, SECONDS)))
                assertEquals(0x12, syn.get(33).toInt())
                val first = checkNotNull(tickets.poll(3, SECONDS))
                assertTrue(first.current())
                first.finish(true)
                assertFalse(first.current())
                val next = syn.getInt(24) + 1
                client.setReadPaused(true)
                assertTrue(client.trySend(OwnedPacket(request(port, true, next))))
                socket.getOutputStream().write(byteArrayOf(1, 2, 3))
                assertNull(replies.poll(150, java.util.concurrent.TimeUnit.MILLISECONDS))
                client.setReadPaused(false)
                val body = checkNotNull(replies.poll(3, SECONDS))
                assertArrayEquals(byteArrayOf(1, 2, 3), body.copyOfRange(40, body.size))
                val data = checkNotNull(tickets.poll(3, SECONDS))
                assertTrue(data.current())
                // A late ACK for a queued copy invalidates its handoff at the writer.
                assertTrue(client.trySend(OwnedPacket(request(port, true, next + 3))))
                waitUntil { !data.current() }
                data.finish(false)
                assertEquals(1, tcp.get())
                active.set(false)
                assertFalse(client.trySend(OwnedPacket(request(port, true))))
            }
        }
    }

    @Test fun helperRejectsOutOfScopeInputEvenIfClientValidationWasSkipped() = sockets { a, b ->
        RelayHost(b.stream(), binder, false, routes::coversDestination, hostClosed::countDown).use { host ->
            host.start()
            DataOutputStream(a.getOutputStream()).apply {
                val bytes = request(443).apply { this[19] = 2 }
                writeShort(bytes.size)
                write(bytes)
            }
            assertTrue(hostClosed.await(3, SECONDS))
            assertEquals(0, udp.get())
        }
    }

    @Test fun stalledHelperPausesFourDownloadsAndResumesWithoutRetransmissions() = sockets { a, b ->
        val block = AtomicBoolean()
        val release = CountDownLatch(1)
        val output = object : FilterOutputStream(b.getOutputStream()) {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (block.get()) check(release.await(5, SECONDS))
                out.write(bytes, offset, length)
            }
        }
        val stream = RelayStream(b.getInputStream(), output, b::close)
        val remotes = mutableListOf<Socket>()
        try {
            RelayHost(stream, binder, false, routes::coversDestination, hostClosed::countDown).use { host ->
                host.start()
                client(a.stream()).use { client ->
                    client.start()
                    ServerSocket(0, 4, local).use { server ->
                        server.soTimeout = 3000
                        val next = IntArray(4)
                        fun send(i: Int, ack: Int? = null) {
                            val packet = request(server.localPort, true, ack)
                            ByteBuffer.wrap(packet).putShort(20, (31000 + i).toShort())
                            assertTrue(client.trySend(OwnedPacket(packet)))
                        }
                        for (i in next.indices) {
                            send(i)
                            remotes.add(server.accept())
                            val syn = ByteBuffer.wrap(checkNotNull(replies.poll(3, SECONDS)))
                            assertEquals(0x12, syn.get(33).toInt())
                            next[i] = syn.getInt(24) + 1
                            send(i, next[i])
                        }
                        // No download has reached the client yet, so the
                        // wireless mux cannot signal pressure on its own.
                        block.set(true)
                        val size = 32 * 1024
                        remotes.forEach { it.getOutputStream().write(ByteArray(size)) }
                        waitUntil { stream.locallyPaused }
                        assertTrue(replies.isEmpty())
                        release.countDown()
                        val received = IntArray(next.size)
                        while (received.any { it < size }) {
                            val packet = ByteBuffer.wrap(checkNotNull(replies.poll(3, SECONDS)))
                            val i = packet.getShort(22).toInt() - 31000
                            assertEquals(next[i], packet.getInt(24))
                            val count = packet.capacity() - 40
                            assertTrue(count > 0)
                            next[i] += count
                            val before = received[i]
                            received[i] += count
                            if (before / 8192 != received[i] / 8192) send(i, next[i])
                        }
                        assertArrayEquals(IntArray(next.size) { size }, received)
                        waitUntil { client.relayStats() != null }
                        assertEquals(0L, checkNotNull(client.relayStats()).retransmissions)
                        assertFalse(stream.locallyPaused)
                    }
                }
            }
        } finally {
            release.countDown()
            remotes.forEach { it.close() }
        }
    }

    @Test fun stalledAwareWriterPreservesFourDownloadsWhilePauseIsInTransit() =
        stallAwareWriter(cancel = false)

    @Test fun closingWhileAwareWriterAndPauseAreStalledReleasesHelper() =
        stallAwareWriter(cancel = true)

    @Test fun longerAwareStallKeepsInFlightRepliesUntilTheWriterResumes() =
        stallAwareWriter(cancel = false, holdControl = false)

    private fun stallAwareWriter(cancel: Boolean, holdControl: Boolean = true) = sockets { a, b ->
        val pressure = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ready = LinkedBlockingQueue<RouteRef>()
        val faults = LinkedBlockingQueue<Fault>()
        val remotes = mutableListOf<Socket>()
        val testIp = 0xc0000201.toInt()
        // Keep the helper producing replies after the mux asks it to stop.
        // Data may already be in flight when PAUSE reaches the other process.
        val outbound = object : FilterOutputStream(a.getOutputStream()) {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (holdControl && pressure.count == 0L) check(release.await(5, SECONDS))
                out.write(bytes, offset, length)
            }
        }
        val source = object : RouteSource {
            override val grant = RouteGrant(APP_VPN_KEY, 1, 3)
            override fun open(ref: RouteRef, reply: (ByteArray) -> Unit, failed: () -> Unit): RouteConnector {
                // Only the destination socket sees loopback. The mux sees a
                // normal routable test address in both directions.
                val client = RemoteVpnConnector(ref, routes, outside, active::get, { bytes ->
                    reply(ByteBuffer.wrap(bytes).putInt(12, testIp).array())
                }, { _, broken -> if (broken) { lost.countDown(); failed() } },
                    RelayStream(a.getInputStream(), outbound, a::close))
                client.start()
                return object : VpnConnector by client {
                    override fun trySend(packet: OwnedPacket): Boolean {
                        val bytes = ByteBuffer.wrap(packet.bytes.clone()).putInt(16, 0x7f000001).array()
                        return client.trySend(OwnedPacket(bytes))
                    }
                    override fun setReadPaused(paused: Boolean) {
                        if (paused) pressure.countDown()
                        client.setReadPaused(paused)
                    }
                }
            }
        }
        val direct = object : RouteConnector {
            override val ref = RouteRef(0, 1)
            override fun trySend(packet: OwnedPacket): Boolean = error("Unexpected Direct packet")
            override fun close() = Unit
        }
        val registry = RouteRegistry(listOf(source))
        val table = RouteTable(checkNotNull(registry.approve(setOf(APP_DIRECT_KEY, APP_VPN_KEY))))
        val mux = RelayMux(registry, table, { ref, up ->
            table.update(ref, up)
            if (up && ref.id == 1) ready.add(ref)
        }, { bytes, _, current ->
            if (bytes.size > 40 && bytes[33].toInt() == 0x18) check(release.await(5, SECONDS))
            current() && replies.offer(bytes)
        }, { fault, _ -> faults.add(fault) })
        val host = RelayHost(b.stream(), binder, false, routes::coversDestination, hostClosed::countDown)
        try {
            host.start()
            mux.start(direct)
            val vpn = checkNotNull(ready.poll(3, SECONDS))
            ServerSocket(0, 4, local).use { server ->
                server.soTimeout = 3000
                val next = IntArray(4)
                fun send(i: Int, ack: Int? = null) {
                    val packet = ByteBuffer.wrap(request(server.localPort, true, ack)
                        .copyOf(if (ack == null) 44 else 40))
                    packet.putInt(16, testIp).putShort(20, (31000 + i).toShort())
                    if (ack == null) packet.putShort(2, 44).put(32, 0x60).putInt(40, 0x020405b4) // MSS 1460
                    mux.submit(vpn, packet.array(), packet.capacity())
                }
                for (i in next.indices) {
                    send(i)
                    remotes.add(server.accept())
                    val syn = ByteBuffer.wrap(checkNotNull(replies.poll(3, SECONDS)))
                    assertEquals(0x12, syn.get(33).toInt())
                    next[i] = syn.getInt(24) + 1
                    send(i, next[i])
                }
                // Four 32 KiB initial windows already exceed 64 mux slots.
                // A second window must also pass once the writer resumes.
                val data = List(4) { i -> ByteArray(65536) { (it * 7 + i).toByte() } }
                remotes.forEachIndexed { i, remote -> remote.getOutputStream().write(data[i]) }
                assertTrue(pressure.await(3, SECONDS))
                Thread.sleep(if (holdControl) 150L else 350L)
                assertTrue(replies.isEmpty())
                assertEquals(0L, table.metrics.sample().vpn.toPeer.full)
                if (cancel) {
                    mux.close()
                    assertTrue(hostClosed.await(3, SECONDS))
                    assertTrue(replies.isEmpty())
                } else {
                    release.countDown()
                    val received = IntArray(4)
                    while (received.indices.any { received[it] < data[it].size }) {
                        val packet = ByteBuffer.wrap(checkNotNull(replies.poll(3, SECONDS)))
                        val i = packet.getShort(22).toInt() - 31000
                        assertEquals(next[i], packet.getInt(24))
                        val n = packet.capacity() - 40
                        assertTrue(n > 0)
                        val offset = received[i]
                        assertArrayEquals(data[i].copyOfRange(offset, offset + n),
                            packet.array().copyOfRange(40, packet.capacity()))
                        next[i] += n
                        received[i] += n
                        if (offset / 8192 != received[i] / 8192) send(i, next[i])
                    }
                    waitUntil { mux.relayStats() != null }
                    assertEquals(0L, checkNotNull(mux.relayStats()).retransmissions)
                    assertEquals(0L, mux.discarded)
                }
                assertEquals(1L, lost.count)
                assertTrue(faults.isEmpty())
            }
        } finally {
            release.countDown()
            mux.close()
            host.close()
            registry.close()
            remotes.forEach { it.close() }
        }
    }

    @Test fun missingResumeDoesNotHideUdpOrHelperLoss() = sockets { a, b ->
        val out = DataOutputStream(b.getOutputStream())
        out.writeShort(RelayFrame.READY)
        out.writeInt(RelayContract.VERSION)
        client(a.stream()).use { client ->
            client.start()
            assertTrue(client.bufferedTcpReplies)
            client.setReadPaused(true)
            val data = request(443, true)
            repeat(20) {
                out.writeShort(data.size)
                out.write(data)
            }
            val udp = request(53)
            out.writeShort(udp.size)
            out.write(udp)
            b.shutdownOutput()
            // No TCP pause should block the IPC reader or hide EOF.
            assertTrue(lost.await(2, SECONDS))
            repeat(20) { assertArrayEquals(data, replies.remove()) }
            assertArrayEquals(udp, replies.remove())
            assertTrue(client.closed)
        }
    }

    @Test fun localDrainAndPeerResumeCannotOverrideEachOthersPause() = sockets { a, b ->
        b.soTimeout = 3000
        val input = DataInputStream(b.getInputStream())
        a.stream().use { stream ->
            val changes = LinkedBlockingQueue<Boolean>()
            stream.onReadPressure { changes.add(it) }
            val packet = request(443, true)
            repeat(47) { assertTrue(stream.packet(packet)) }
            assertTrue(changes.isEmpty())
            assertTrue(stream.packet(packet))
            assertTrue(changes.remove())
            stream.setPeerPaused(true)
            stream.setPeerPaused(false)
            assertTrue(changes.isEmpty())
            stream.setPeerPaused(true)
            stream.start({ _, _ -> }, {})
            repeat(48) { RelayFrame.readPacket(input, input.readUnsignedShort()) }
            waitUntil { !stream.locallyPaused }
            assertTrue(changes.isEmpty())
            stream.setPeerPaused(false)
            assertFalse(changes.remove())
            assertTrue(changes.isEmpty())
        }
    }

    @Test fun stalledWriterKeepsLatestPressureWithoutLosingPacketsOrBluetoothReceipts() = sockets { a, b ->
        b.soTimeout = 3000
        val input = DataInputStream(b.getInputStream())
        a.stream().use { stream ->
            // Hold the writer at startup so all transitions occur with the
            // data queue full. A second reader can still be draining replies.
            val packet = request(443, true)
            repeat(64) { assertTrue(stream.packet(packet)) }
            repeat(256) {
                stream.control(RelayFrame.PAUSE)
                stream.control(RelayFrame.RESUME)
            }
            stream.control(RelayFrame.STATS)
            for (id in 1..128) {
                val result = if (id % 2 == 0) RelayFrame.SENT else RelayFrame.DROPPED
                stream.control(result) { it.writeInt(id) }
            }
            assertTrue(stream.open)
            assertFalse(stream.packet(packet))
            stream.start({ _, _ -> }, {})
            repeat(64) {
                assertArrayEquals(packet, RelayFrame.readPacket(input, input.readUnsignedShort()))
            }
            assertEquals(RelayFrame.RESUME, input.readUnsignedShort())
            assertEquals(RelayFrame.STATS, input.readUnsignedShort())
            for (id in 1..128) {
                assertEquals(if (id % 2 == 0) RelayFrame.SENT else RelayFrame.DROPPED, input.readUnsignedShort())
                assertEquals(id, input.readInt())
            }
            // Once the update was written, a later transition needs its own frame.
            stream.control(RelayFrame.PAUSE)
            assertEquals(RelayFrame.PAUSE, input.readUnsignedShort())
            assertTrue(stream.open)
        }
    }

    @Test fun stalledChannelReservesSpaceForTcpAndControlThenClosesOnReceiptOverflow() {
        val count = AtomicInteger()
        RelayStream(java.io.ByteArrayInputStream(byteArrayOf()), java.io.ByteArrayOutputStream(),
            { count.incrementAndGet() }).use { stream ->
            // No writer started, the queue cannot drain during this test.
            stream.onReadPressure {}
            repeat(55) { assertTrue(stream.packet(request(53))) }
            assertFalse(stream.locallyPaused)
            assertTrue(stream.packet(request(53)))
            assertTrue(stream.locallyPaused)
            assertFalse(stream.packet(request(53)))
            repeat(8) { assertTrue(stream.packet(request(443, true))) }
            assertFalse(stream.packet(request(443, true)))
            stream.control(RelayFrame.PAUSE)
            stream.control(RelayFrame.STATS)
            for (id in 1..128) stream.control(RelayFrame.SENT) { it.writeInt(id) }
            assertTrue(stream.open)
            stream.control(RelayFrame.DROPPED) { it.writeInt(129) }
            assertFalse(stream.open)
            assertEquals(RelayFailure.CONTROL, stream.failure)
        }
        assertEquals(1, count.get())
    }

    @Test fun stalledHelperCanCancelAllOutstandingBluetoothWrites() = sockets { a, b ->
        b.soTimeout = 3000
        val input = DataInputStream(b.getInputStream())
        a.stream().use { stream ->
            val packet = request(443, true)
            for (id in 65..128) assertTrue(stream.packet(packet, id))
            assertFalse(stream.packet(packet))
            // The first 64 replies have already left. The rest are queued.
            for (id in 1..128) stream.control(RelayFrame.CANCEL) { it.writeInt(id) }
            assertTrue(stream.open)
            stream.start({ _, _ -> }, {})
            for (id in 65..128) {
                assertEquals(packet.size or RelayFrame.TRACKED, input.readUnsignedShort())
                assertEquals(id, input.readInt())
                assertArrayEquals(packet, RelayFrame.readPacket(input, packet.size))
            }
            for (id in 1..128) {
                assertEquals(RelayFrame.CANCEL, input.readUnsignedShort())
                assertEquals(id, input.readInt())
            }
            assertTrue(stream.open)
        }
    }

    @Test fun onlyKnownStatusCodesSurviveAndTheFirstCloseWins() {
        assertNull(RelayFailure.decode(null))
        assertNull(RelayFailure.decode("Remote error: 10.0.0.1"))
        assertNull(RelayFailure.decode("WGNI/BLOCKED extra"))
        for (reason in RelayFailure.entries) {
            assertEquals(reason, RelayFailure.decode("Remote error: " + reason.tag))
            var released = false
            val stream = RelayStream(java.io.ByteArrayInputStream(byteArrayOf()),
                java.io.ByteArrayOutputStream(), { released = true }) {
                check(!released)
                reason
            }
            stream.close()
            stream.abort(RelayFailure.SERVICE)
            assertTrue(released)
            assertEquals(reason, stream.failure)
        }
    }

    @Test fun badVersionAndUnexpectedFrameFailClosed() {
        sockets { a, b ->
            DataOutputStream(b.getOutputStream()).apply {
                writeShort(RelayFrame.READY)
                writeInt(RelayContract.VERSION + 1)
            }
            client(a.stream()).use { client ->
                assertThrows(java.io.IOException::class.java) { client.start() }
                assertTrue(client.closed)
            }
        }
        sockets { a, b ->
            val writer = DataOutputStream(b.getOutputStream())
            writer.writeShort(RelayFrame.READY)
            writer.writeInt(RelayContract.VERSION)
            val ended = CountDownLatch(1)
            RemoteVpnConnector(RouteRef(1, 2), routes, outside, { true }, { fail() },
                { _, broken -> if (broken) ended.countDown() }, a.stream()).use { client ->
                client.start()
                writer.writeShort(1600)
                assertTrue(ended.await(3, SECONDS))
                assertTrue(client.closed)
            }
        }
    }
}
