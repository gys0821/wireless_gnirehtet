package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class TransferSessionTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val window = Long.MIN_VALUE + 17
    private val a = LinkedBlockingQueue<String>()
    private val b = LinkedBlockingQueue<String>()
    private val quality = LinkedBlockingQueue<Boolean>()
    private val methods = setOf(Transport.AWARE, Transport.CLASSIC)
    private fun listener() = ServerSocket(0, 2, local).apply { soTimeout = 3000 }
    private fun <T> LinkedBlockingQueue<T>.next() = poll(3, TimeUnit.SECONDS)

    private fun provider(
        enhanced: Boolean, offers: Set<Transport> = emptySet(), admit: () -> Boolean = { true }
    ) = Transfer(
        protect = { false }, establish = { null },
        active = { a.add("active") }, failure = { fault, _ -> a.add(fault.name) },
        enhanced = enhanced, window = if (enhanced) window else null,
        admit = admit, offers = offers, onSwitch = { a.add("request $it") }
    )

    private fun receiver(enhanced: Boolean, previous: Long?, session: TunnelSession? = null) = Transfer(
        protect = { true }, establish = { b.add("unexpected VPN"); null },
        active = { b.add("active") }, failure = { fault, _ -> b.add(fault.name) },
        enhanced = enhanced, window = previous, accepted = { b.add(it.toString()) }, tunnel = session,
        checkQuality = { quality.add(true) }, onOffers = { b.add("offers $it") },
        onSwitch = { b.add("accepted $it") }, onRejected = { b.add("rejected $it") }
    )

    private val udp = ByteArray(31).apply {
        this[0] = 0x45
        this[3] = 31
        this[9] = 17
        this[16] = 8
        this[25] = 11
        // Control values inside a packet are data.
        byteArrayOf(1, 2, 3).copyInto(this, 28)
    }
    private val tcp = ByteArray(1500).apply {
        this[0] = 0x45
        this[2] = (size ushr 8).toByte()
        this[3] = size.toByte()
        this[9] = 6
        this[16] = 8
        this[32] = 0x50
    }

    @Test fun enhancedReattachesSameWindowAndDistinguishesStopFromDisconnect() = exchange(true)
    @Test fun legacyTransfersBareIpv4WithoutHeartbeatOrWindow() = exchange(false)

    @Test fun classicAndCodedStreamsAuthenticateCountTrafficAndReattachTheSameVpn() {
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) exchange(true, transport)
    }

    @Test fun switchingFromAwareToBluetoothKeepsTheVpnAndWindow() = exchange(true, auto = true)

    @Test fun reverseClassicAuthenticatesAndCarriesUdpAndTcpAcrossReconnect() =
        exchange(true, Transport.CLASSIC, providerDials = true)

    @Test fun receiverCanSwitchFromAwareToReverseClassicOnTheSameVpn() =
        exchange(true, auto = true, providerDials = true)

    private fun negotiate(host: Transfer, guest: Transfer, target: Transport) {
        assertFalse(host.requestSwitch(target))
        assertFalse(guest.requestSwitch(Transport.CODED))
        assertFalse(host.rejectSwitch(target))
        assertTrue(guest.requestSwitch(target))
        assertFalse(guest.requestSwitch(target))
        assertEquals("request $target", a.next())
        assertNull(b.poll())
        assertFalse(host.confirmSwitch(methods.single { it != target }) { a.add("wrong") })
        assertTrue(host.rejectSwitch(target))
        assertEquals("rejected $target", b.next())

        // A rejection leaves the stream usable. Only a matching ACK commits B.
        assertTrue(guest.requestSwitch(target))
        assertEquals("request $target", a.next())
        assertTrue(host.confirmSwitch(target) { a.add("sent") })
        assertEquals("sent", a.next())
        assertEquals("accepted $target", b.next())
        assertFalse(host.rejectSwitch(target))
        assertFalse(guest.requestSwitch(target))
    }

    // Expose only Bluetooth-like streams with short reads, no TCP socket options.
    private fun stream(socket: Socket) = PeerStream(Closeable { socket.close() },
        object : FilterInputStream(socket.getInputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(13, len))
        }, socket.getOutputStream())

    private val code = "ABCDEFGHJKLMNPQR"

    private fun exchange(
        enhanced: Boolean, initial: Transport? = null, auto: Boolean = false, providerDials: Boolean = false
    ) {
        val tun = TestTun()
        // During a persistent refusal, reject all attempts for TCP and let
        // the next UDP packet through regardless of how many retries fit.
        val device = object : TunDevice by tun {
            @Volatile var refuseTcp = false
            override fun write(packet: ByteArray, size: Int) =
                if (refuseTcp && packet[9].toInt() == 6) false else tun.write(packet, size)
        }
        TunnelSession { fault, _ -> b.add(fault.name) }.use { session ->
            session.attempt().use { it.attach({ device }) { _, _ -> } }
            repeat(if (enhanced) 2 else 1) { round ->
                val previous = if (round == 0) null else window
                val transport = if (auto && round == 1) Transport.CLASSIC else initial
                provider(enhanced, if (auto) methods else emptySet()).use { host ->
                    receiver(enhanced, previous, session).use { guest ->
                        listener().use { server ->
                            lateinit var outbound: Socket
                            val inbound: Socket
                            if (transport == null) {
                                guest.connect(InetSocketAddress(local, server.localPort)) { outbound = it }
                                inbound = server.accept()
                                host.bridge(inbound, server.localPort)
                            } else {
                                outbound = Socket(local, server.localPort)
                                inbound = server.accept()
                                // Reversing the socket must never reverse WGB2 roles or move the relay to B.
                                val (aSocket, bSocket) = if (providerDials) outbound to inbound else inbound to outbound
                                guest.bluetooth(stream(bSocket), false, transport, code)
                                host.bluetooth(stream(aSocket), true, transport, code, server.localPort)
                            }
                            server.accept().use { relay ->
                                relay.soTimeout = 3000
                                DataOutputStream(relay.getOutputStream()).writeInt(0x03020100)
                                assertEquals("active", a.next())
                                if (auto) assertEquals("offers $methods", b.next())
                                if (enhanced) assertEquals(window.toString(), b.next())
                                assertEquals("active", b.next())
                                if (auto) negotiate(host, guest, if (round == 0) Transport.CLASSIC else Transport.AWARE)
                                else assertFalse(guest.requestSwitch(Transport.CLASSIC))
                                for (socket in listOf(outbound, inbound)) {
                                    assertEquals(transport == null, socket.keepAlive)
                                    assertEquals(transport == null, socket.tcpNoDelay)
                                }
                                for (transfer in listOf(host, guest)) {
                                    if (enhanced) assertTrue(requireNotNull(transfer.lastResponseMs()) >= 0)
                                    else assertNull(transfer.lastResponseMs())
                                    val sample = transfer.sample()
                                    assertEquals(enhanced, sample.peerAgeMs != null)
                                    assertNull(sample.dataAgeMs)
                                    assertNull(sample.awareDownload)
                                    assertEquals(0L, sample.sent)
                                    assertEquals(0L, sample.received)
                                    assertEquals(0L, sample.dropped)
                                    assertNull(sample.tcpDrops)
                                    assertEquals(0L, sample.filtered)
                                    assertEquals(0L, sample.writeMs)
                                }
                                assertEquals(if (transport == null) 1 else 0, guest.sample().tcpAttempts)
                                assertEquals(0, host.sample().tcpAttempts)
                                assertEquals(if (transport == null) null else 0L, host.sample().ackSavedBytes)
                                assertNull(guest.sample().ackSavedBytes)
                                tun.send(udp.copyOf().apply { this[16] = 127 })
                                tun.send(udp)
                                tun.send(tcp)
                                val received = ByteArray(udp.size + tcp.size)
                                DataInputStream(relay.getInputStream()).readFully(received)
                                assertArrayEquals(udp + tcp, received)
                                relay.getOutputStream().apply {
                                    write(udp, 0, 7)
                                    write(udp.copyOfRange(7, udp.size) + udp + tcp)
                                }
                                repeat(2) { assertArrayEquals(udp, tun.incoming.next()) }
                                assertArrayEquals(tcp, tun.incoming.next())
                                val bytes = udp.size.toLong()
                                assertEquals(bytes + tcp.size, host.sample().received)
                                assertNotNull(host.sample().dataAgeMs)
                                assertEquals(1L, guest.sample().filtered)
                                assertEquals(2 * bytes + tcp.size, guest.sample().received)
                                assertNotNull(guest.sample().dataAgeMs)
                                assertNull(quality.poll())

                                // A saturated TUN loses two packets. Only the first drop
                                // signals the monitor, and each transfer starts at zero.
                                tun.dropNext = 2
                                relay.getOutputStream().write(udp + udp + udp)
                                assertEquals(true, quality.next())
                                assertArrayEquals(udp, tun.incoming.next())
                                assertEquals(2L, guest.sample().dropped)
                                if (transport != null) assertEquals(0L, host.sample().ackSavedBytes)
                                assertEquals(bytes + tcp.size, guest.sample().sent)
                                assertEquals(5 * bytes + tcp.size, guest.sample().received)
                                if (transport == null) {
                                    assertEquals(2L, guest.sample().awareWrites)
                                    assertEquals(2L, guest.sample().awarePackets)
                                    assertEquals(1L, guest.sample().awareTunTcp)
                                    val start = requireNotNull(guest.sample().awareDownload)
                                    assertTrue(start.firstMs >= 0)
                                    assertNull(start.at16Ms)
                                    assertNull(host.sample().awareDownload)
                                    assertNull(host.sample().awareTunTcp)
                                    val down = host.sample()
                                    assertEquals(6L, down.awarePackets)
                                    // Socket read boundaries vary. Legacy links never group.
                                    assertTrue(requireNotNull(down.awareWrites) in 2L..6L)
                                    if (!enhanced) assertEquals(6L, down.awareWrites)
                                } else for (sample in listOf(host.sample(), guest.sample())) {
                                    assertNull(sample.awareWrites)
                                    assertNull(sample.awarePackets)
                                    assertNull(sample.awareTunTcp)
                                    assertNull(sample.awareDownload)
                                }
                                assertNull(quality.poll())
                                assertNull(tun.incoming.poll())
                                if (round == 0) {
                                    verifyRelayDownload(relay, tun, transport)
                                    if (transport == null) assertNotNull(guest.sample().awareDownload?.at16Ms)
                                    val delay = host.sample().ackDelay
                                    if (transport != null) {
                                        assertEquals(9L, delay?.count)
                                        assertEquals(0L, delay?.prioritized)
                                    } else assertNull(delay)
                                } else assertNull(host.sample().ackDelay)
                                assertNull(guest.sample().ackDelay)
                                // A transient TUN refusal must not lose or duplicate
                                // a TCP packet or count the successful retry as a drop.
                                val data = relayTcpPacket(400)
                                tun.dropNext = 1
                                relay.getOutputStream().write(data + udp)
                                assertArrayEquals(data, tun.incoming.next())
                                assertArrayEquals(udp, tun.incoming.next())
                                assertEquals(2L, guest.sample().dropped)
                                assertEquals(1L, guest.sample().tunTcpRefused)
                                assertEquals(1L, guest.sample().tunTcpRecovered)
                                if (transport == null) {
                                    // A later fragment carries protocol 6 but has no eligible TCP header.
                                    val fragment = data.copyOf().apply { this[6] = 0; this[7] = 1 }
                                    relay.getOutputStream().write(fragment)
                                    assertArrayEquals(fragment, tun.incoming.next())
                                    // One earlier TCP, ten more in round zero, one retried once.
                                    assertEquals(if (round == 0) 12L else 2L, guest.sample().awareTunTcp)
                                }
                                assertEquals(0L, guest.sample().tunTcpDropped)
                                assertNull(guest.sample().tcpDrops)
                                assertNotNull(guest.sample().tunAgeMs)
                                assertEquals(bytes + tcp.size, host.sample().relayWritten)
                                assertNull(quality.poll())
                                device.refuseTcp = true
                                verifyFinalTcpDrops(relay, tun, guest)
                                device.refuseTcp = false
                                assertNull(host.sample().tcpDrops)
                                if (round == 1) host.requestStop()
                                host.close()
                                assertEquals(if (round == 1) "REMOTE_STOP" else "PEER_READ", b.next())
                                assertNull(a.poll())
                            }
                        }
                    }
                }
                assertFalse(tun.closed)
            }
        }
        assertTrue(tun.closed)
        assertNull(b.poll())
    }

    private fun verifyFinalTcpDrops(relay: Socket, tun: TestTun, guest: Transfer) {
        val synAck = relayTcpPacket(40, flags = 0x12)
        val ack = relayTcpPacket(40, flags = 0x10)
        val data = relayTcpPacket(400)
        relay.getOutputStream().write(synAck + ack + data + udp)
        // Delivery of the trailing datagram proves that B finished processing
        // every TCP packet, even if earlier retries used all the wait budget.
        assertArrayEquals(udp, tun.incoming.next())
        assertNull(tun.incoming.poll())
        val sample = guest.sample()
        assertEquals(4L, sample.tunTcpRefused)
        assertEquals(1L, sample.tunTcpRecovered)
        assertEquals(3L, sample.tunTcpDropped)
        assertEquals(5L, sample.dropped) // Includes the two earlier UDP drops.
        assertEquals(TcpDropStats(synAck = 1, ack = 1, data = 1), sample.tcpDrops)
    }

    private fun verifyRelayDownload(relay: Socket, tun: TestTun, method: Transport?) {
        // Run a full gnirehtet-sized packet through both real Transfer
        // instances. The following UDP packet must retain its boundary.
        val large = relayTcpPacket(16_384)
        val ack = relayTcpPacket(40, flags = 0x10)
        val burst = List(9) { ack }.reduce(ByteArray::plus)
        relay.getOutputStream().write(burst + large + udp)
        repeat(9) { assertArrayEquals(ack, tun.incoming.next()) }
        if (method == Transport.CODED) {
            var offset = 40
            var datagrams = 0
            repeat(13) {
                val ip = requireNotNull(tun.incoming.next())
                // The independent datagram may pass between segments. It
                // must arrive whole, exactly once, after the first segment.
                if (ip[9].toInt() == 17) {
                    assertTrue(offset > 40)
                    assertArrayEquals(udp, ip)
                    datagrams++
                    return@repeat
                }
                assertEquals(6, ip[9].toInt())
                assertTrue(ip.size in 41..1500)
                assertEquals(0xffffff00.toInt() + offset - 40, java.nio.ByteBuffer.wrap(ip).getInt(24))
                val end = offset + ip.size - 40
                assertArrayEquals(large.copyOfRange(offset, end), ip.copyOfRange(40, ip.size))
                offset = end
            }
            assertEquals(1, datagrams)
            assertEquals(large.size, offset)
        } else {
            assertArrayEquals(large, tun.incoming.next())
            assertArrayEquals(udp, tun.incoming.next())
        }
    }

    @Test fun deniedAdmissionClosesOnlyThatCandidateBeforeOpeningTheRelay() {
        for (enhanced in listOf(false, true)) {
            provider(enhanced, methods) { a.add("admit"); false }.use { host ->
                listener().use { server ->
                    Socket(local, server.localPort).use { socket ->
                        socket.soTimeout = 3000
                        host.bridge(server.accept(), server.localPort)
                        val input = DataInputStream(socket.getInputStream())
                        if (enhanced) {
                            assertEquals(0x57473032, input.readInt())
                            assertEquals(window, input.readLong())
                            assertEquals(3, input.readUnsignedByte())
                            assertNull(a.poll())
                            socket.getOutputStream().write(1)
                        }
                        assertEquals("admit", a.next())
                        assertEquals(-1, input.read())
                        server.soTimeout = 100
                        assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
                        assertNull(a.poll())
                    }
                }
            }
        }
    }

    @Test fun invalidSwitchMasksCannotStartVpnOrReceiveAnAck() {
        for (invalid in listOf(0, 8, 255)) {
            receiver(true, null).use { guest ->
                listener().use { server ->
                    guest.connect(InetSocketAddress(local, server.localPort)) {}
                    server.accept().use { host ->
                        host.soTimeout = 3000
                        DataOutputStream(host.getOutputStream()).apply {
                            writeInt(0x57473032)
                            writeLong(window)
                            writeByte(invalid)
                        }
                        assertEquals("RECEIVE_ID", b.next())
                        guest.close()
                        assertEquals(-1, host.getInputStream().read())
                        assertNull(b.poll())
                    }
                }
            }
        }
    }

    @Test fun wrongBluetoothCodeFailsBeforeTheRelayOrVpnOpens() {
        rejectWrongCode(Transport.CODED, providerDials = false)
    }

    @Test fun reverseClassicRejectsWrongCodeBeforeTheRelayOrVpnOpens() {
        rejectWrongCode(Transport.CLASSIC, providerDials = true)
    }

    private fun rejectWrongCode(method: Transport, providerDials: Boolean) {
        provider(true, methods) { a.add("unexpected admit"); true }.use { host ->
            receiver(true, null).use { guest ->
                listener().use { server ->
                    val outbound = Socket(local, server.localPort)
                    val inbound = server.accept()
                    val (aSocket, bSocket) = if (providerDials) outbound to inbound else inbound to outbound
                    guest.bluetooth(stream(bSocket), false, method, code.reversed())
                    host.bluetooth(stream(aSocket), true, method, code, server.localPort)
                    assertEquals("BT_AUTH", a.next())
                    assertEquals("BT_AUTH", b.next())
                    server.soTimeout = 100
                    assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
                }
            }
        }
    }

    @Test fun unencryptedWindowAckCannotOpenTheRelayAfterValidBluetoothProofs() {
        provider(true).use { host ->
            listener().use { server ->
                Socket(local, server.localPort).use { socket ->
                    socket.soTimeout = 3000
                    host.bluetooth(stream(server.accept()), true, Transport.CLASSIC, code, server.localPort)
                    val raw = stream(socket)
                    val secure = BluetoothProtocol.authenticate(raw, false, Transport.CLASSIC, code)
                    assertEquals(0x57473031, secure.input.readInt())
                    assertEquals(window, secure.input.readLong())
                    // Correct length and ACK byte, forged authentication tag.
                    raw.output.write(byteArrayOf(0, 1, 1) + ByteArray(16))
                    assertEquals("PEER_READ", a.next())
                    assertEquals(0L, host.sample().received)
                    server.soTimeout = 100
                    assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
                }
            }
        }
    }

    @Test fun changedWindowCannotStartEitherEndpointOrContactRelay() {
        provider(true, methods) { a.add("unexpected admit"); true }.use { host ->
            receiver(true, window + 1).use { guest ->
                listener().use { server ->
                    guest.connect(InetSocketAddress(local, server.localPort)) {}
                    host.bridge(server.accept(), server.localPort)
                    assertEquals("WINDOW_CHANGED", b.next())
                    assertEquals("PEER_READ", a.next())
                    assertNull(b.poll())
                    assertNull(a.poll())
                }
            }
        }
    }

    @Test fun closeInterruptsUnacknowledgedHandshakeWithoutStartingRelay() {
        provider(true).use { host ->
            listener().use { server ->
                Socket(local, server.localPort).use { peer ->
                    peer.soTimeout = 3000
                    host.bridge(server.accept(), server.localPort)
                    val input = DataInputStream(peer.getInputStream())
                    assertEquals(0x57473031, input.readInt())
                    assertEquals(window, input.readLong())
                    host.close()
                    assertEquals(-1, input.read())
                    assertNull(a.poll())
                }
            }
        }
    }

    @Test fun codedDnsCacheCoalescesInFlightQueriesAndServesCachedRepliesLocally() {
        val dnsServer = InetAddress.getByName("1.1.1.1")
        val clientIp = InetAddress.getByName("10.0.0.2")
        fun dnsPacket(reply: Boolean, txId: Int, clientPort: Int): ByteArray {
            val qname = byteArrayOf(7) + "example".toByteArray() + byteArrayOf(3) + "com".toByteArray() + byteArrayOf(0)
            val dns = if (!reply) {
                byteArrayOf((txId ushr 8).toByte(), txId.toByte(), 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0) +
                    qname + byteArrayOf(0, 1, 0, 1)
            } else {
                byteArrayOf((txId ushr 8).toByte(), txId.toByte(), 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0) +
                    qname + byteArrayOf(0, 1, 0, 1, 0xc0.toByte(), 0x0c, 0, 1, 0, 1, 0, 0, 0, 120, 0, 4, 93, 184.toByte(), 216.toByte(), 34)
            }
            val total = 28 + dns.size
            val udpLen = 8 + dns.size
            val src = if (reply) dnsServer else clientIp
            val dst = if (reply) clientIp else dnsServer
            val srcPort = if (reply) 53 else clientPort
            val dstPort = if (reply) clientPort else 53
            return ByteArray(total).apply {
                this[0] = 0x45
                this[2] = (total ushr 8).toByte(); this[3] = total.toByte()
                this[8] = 64; this[9] = 17
                src.address.copyInto(this, 12); dst.address.copyInto(this, 16)
                this[20] = (srcPort ushr 8).toByte(); this[21] = srcPort.toByte()
                this[22] = (dstPort ushr 8).toByte(); this[23] = dstPort.toByte()
                this[24] = (udpLen ushr 8).toByte(); this[25] = udpLen.toByte()
                dns.copyInto(this, 28)
            }
        }

        val tun = TestTun()
        val cache = DnsCache(listOf(dnsServer)) { 1_000L }
        TunnelSession { fault, _ -> b.add(fault.name) }.use { session ->
            session.attempt().use { it.attach({ tun }) { _, _ -> } }
            provider(true).use { host ->
                Transfer(
                    protect = { true }, establish = { null },
                    active = { b.add("active") }, failure = { fault, _ -> b.add(fault.name) },
                    dnsCache = cache, enhanced = true, window = null, checkQuality = { quality.add(true) },
                    accepted = { b.add(it.toString()) }, tunnel = session
                ).use { guest ->
                    listener().use { server ->
                        val outbound = Socket(local, server.localPort)
                        val inbound = server.accept()
                        guest.bluetooth(stream(outbound), false, Transport.CODED, code)
                        host.bluetooth(stream(inbound), true, Transport.CODED, code, server.localPort)
                        server.accept().use { relay ->
                            relay.soTimeout = 3000
                            DataOutputStream(relay.getOutputStream()).writeInt(0x03020100)
                            assertEquals("active", a.next())
                            assertEquals(window.toString(), b.next())
                            assertEquals("active", b.next())

                            val q1 = dnsPacket(false, 0x1001, 51001)
                            val q2 = dnsPacket(false, 0x1002, 51002)
                            tun.send(q1)
                            tun.send(q2)
                            tun.send(udp)

                            // Wait for a later non-DNS packet so q2 must be processed before r1.
                            val received = ByteArray(q1.size + udp.size)
                            DataInputStream(relay.getInputStream()).readFully(received)
                            assertArrayEquals(q1 + udp, received)
                            assertEquals(1L, cache.coalesced)

                            // An unrelated TCP ACK still reaches the TUN and is counted
                            // once, even as the next DNS reply fans out to both waiters.
                            val downAck = relayTcpPacket(40, flags = 0x10)
                            val r1 = dnsPacket(true, 0x1001, 51001)
                            relay.getOutputStream().write(downAck + r1)
                            assertArrayEquals(downAck, tun.incoming.next())
                            val first = tun.incoming.next()
                            val second = tun.incoming.next()
                            assertEquals(1L, host.sample().ackDelay?.count)
                            assertNotNull(first)
                            assertNotNull(second)
                            val ports = setOf(
                                ((first!![22].toInt() and 0xff) shl 8) or (first[23].toInt() and 0xff),
                                ((second!![22].toInt() and 0xff) shl 8) or (second[23].toInt() and 0xff)
                            )
                            assertEquals(setOf(51001, 51002), ports)

                            // Third query hits local cache without touching the relay.
                            val q3 = dnsPacket(false, 0x1003, 51003)
                            tun.send(q3)
                            val cached = tun.incoming.next()
                            assertNotNull(cached)
                            assertEquals(51003, ((cached!![22].toInt() and 0xff) shl 8) or (cached[23].toInt() and 0xff))
                            assertEquals(0x1003, ((cached[28].toInt() and 0xff) shl 8) or (cached[29].toInt() and 0xff))
                            assertEquals(1L, cache.coalesced)
                            assertEquals(1L, cache.hits)
                            assertEquals(received.size.toLong(), guest.sample().sent)
                            val fromNetwork = (downAck.size + r1.size).toLong()
                            assertEquals(fromNetwork, guest.sample().tunDelivered)

                            // Only the ACK and UDP should reach the relay. Receiving the
                            // UDP also confirms the writer has finished counting the ACK.
                            val upAck = sealRelayPacket(downAck.clone().apply {
                                clientIp.address.copyInto(this, 12)
                                dnsServer.address.copyInto(this, 16)
                            })
                            tun.send(upAck)
                            tun.send(udp)
                            val forwarded = ByteArray(upAck.size + udp.size)
                            DataInputStream(relay.getInputStream()).readFully(forwarded)
                            assertArrayEquals(upAck + udp, forwarded)
                            assertEquals(1L, guest.sample().ackDelay?.count)

                            // Retry the same cached response without another wire query.
                            tun.dropNext = 1
                            tun.send(q3)
                            val retried = requireNotNull(tun.incoming.next())
                            assertArrayEquals(cached.copyOfRange(20, cached.size), retried.copyOfRange(20, retried.size))
                            assertEquals(0L, guest.sample().dropped)
                            assertNull(quality.poll())
                            // Persistent backpressure still counts as one final drop.
                            tun.dropNext = 4
                            tun.send(q3)
                            assertEquals(true, quality.next())
                            assertEquals(1L, guest.sample().dropped)
                            assertNull(guest.sample().tcpDrops)
                            assertEquals(3L, cache.hits)
                            assertEquals(fromNetwork, guest.sample().tunDelivered)
                            assertEquals((received.size + forwarded.size).toLong(), guest.sample().sent)
                            assertNull(tun.incoming.poll())
                            host.requestStop()
                            host.close()
                            assertEquals("REMOTE_STOP", b.next())
                        }
                    }
                }
            }
        }
    }
}
