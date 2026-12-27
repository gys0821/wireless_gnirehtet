package io.github.gys0821.wgni.relay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Test;

import static io.github.gys0821.wgni.relay.Ipv4.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

public class VpnRelayTest {
    // The relay package tests use real loopback sockets. No Android destination
    // policy is relaxed, and no public internet endpoint is contacted.
    private static final int CLIENT = 0x0a000002;
    private static final int SERVER = 0x7f000001;
    private static final int PORT = 35100;
    private static final int ISN = -4;

    private final InetAddress local;
    private final FakeBinder binder = new FakeBinder();
    private final AtomicLong clock = new AtomicLong();
    private final AtomicInteger failures = new AtomicInteger();
    private final LinkedBlockingQueue<byte[]> replies = new LinkedBlockingQueue<>();
    private VpnRelay relay;

    public VpnRelayTest() throws IOException {
        local = InetAddress.getByName("127.0.0.1");
    }

    private static final class FakeBinder implements VpnRelay.Binder {
        volatile boolean valid = true;
        volatile boolean reject;
        Runnable duringBind = () -> {};
        final List<Socket> tcp = new CopyOnWriteArrayList<>();
        final List<DatagramSocket> udp = new CopyOnWriteArrayList<>();

        @Override public boolean valid() {
            return valid;
        }

        @Override public void bind(Socket socket) throws IOException {
            tcp.add(socket);
            assertFalse(socket.isConnected());
            duringBind.run();
            if (reject) throw new IOException("unavailable");
        }

        @Override public void bind(DatagramSocket socket) {
            udp.add(socket);
            assertFalse(socket.isConnected());
            duringBind.run();
            if (reject) throw new SecurityException("unavailable");
        }

        boolean closed() {
            return tcp.stream().allMatch(Socket::isClosed) && udp.stream().allMatch(DatagramSocket::isClosed);
        }
    }

    private void start() {
        relay = new VpnRelay(binder, replies::add, failures::incrementAndGet, clock::get);
    }

    @After public void cleanup() throws Exception {
        if (relay == null) return;
        relay.close();
        relay.close();
        assertTrue(relay.awaitStop(3000));
        assertTrue(binder.closed());
        assertFalse(relay.trySend(udp(5000, PORT, new byte[] {1})));
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean());
    }

    private DatagramSocket datagrams() throws IOException {
        DatagramSocket server = new DatagramSocket(0, local);
        server.setSoTimeout(3000);
        return server;
    }

    private ServerSocket listener() throws IOException {
        ServerSocket server = new ServerSocket(0, 4, local);
        server.setSoTimeout(3000);
        return server;
    }

    private static DatagramPacket receive(DatagramSocket server) throws IOException {
        DatagramPacket request = new DatagramPacket(new byte[MTU], MTU);
        server.receive(request);
        return request;
    }

    private static ByteBuffer outgoing(int protocol, int clientPort, int port, int size) {
        ByteBuffer b = ByteBuffer.allocate(size);
        b.put(0, (byte) 0x45).putShort(2, (short) size).put(8, (byte) 64).put(9, (byte) protocol);
        b.putInt(12, CLIENT).putInt(16, SERVER).putShort(20, (short) clientPort).putShort(22, (short) port);
        return b;
    }

    private static byte[] udp(int port, int clientPort, byte[] body) {
        ByteBuffer b = outgoing(UDP, clientPort, port, 28 + body.length);
        b.putShort(24, (short) (8 + body.length)).position(28).put(body);
        return b.array();
    }

    private static byte[] tcp(int port, int seq, int ack, int flags, int window, byte... data) {
        int offset = (flags & SYN) != 0 ? 44 : 40;
        ByteBuffer b = outgoing(TCP, PORT, port, offset + data.length);
        b.putInt(24, seq).putInt(28, ack).put(32, (byte) (offset == 44 ? 0x60 : 0x50));
        b.put(33, (byte) flags).putShort(34, (short) window);
        if (offset == 44) b.putInt(40, 0x020405b4);
        b.position(offset).put(data);
        return b.array();
    }

    private static int folded(byte[] packet, int start, int end, int seed) {
        for (int i = start; i < end; i++) {
            seed += (packet[i] & 255) << (i % 2 == 0 ? 8 : 0);
            seed = (seed >>> 16) + (seed & 0xffff);
        }
        return seed;
    }

    private ByteBuffer reply(int protocol, int port) throws Exception {
        byte[] packet = replies.poll(3, SECONDS);
        assertNotNull("Timed out waiting for packet", packet);
        assertTrue(packet.length <= MTU);
        ByteBuffer b = ByteBuffer.wrap(packet);
        assertEquals(0x45, packet[0]);
        assertEquals(packet.length, b.getShort(2));
        assertEquals(protocol, packet[9]);
        assertEquals(SERVER, b.getInt(12));
        assertEquals(CLIENT, b.getInt(16));
        assertEquals(port, b.getShort(20) & 0xffff);
        assertEquals(PORT, b.getShort(22) & 0xffff);
        if (protocol == UDP) assertEquals(packet.length - 20, b.getShort(24));
        assertEquals(0xffff, folded(packet, 0, 20, 0));
        int pseudo = folded(packet, 12, 20, protocol + packet.length - 20);
        assertEquals(0xffff, folded(packet, 20, packet.length, pseudo));
        return b;
    }

    @Test public void udpReusesBoundChannelAndRejectsTruncatedDatagrams() throws Exception {
        start();
        try (DatagramSocket server = datagrams()) {
            int port = server.getLocalPort();
            byte[] data = {7, 11, 23};
            assertTrue(relay.trySend(udp(port, PORT, data)));
            DatagramPacket input = receive(server);
            assertArrayEquals(data, Arrays.copyOf(input.getData(), input.getLength()));
            server.send(new DatagramPacket(new byte[1500], 1500, input.getSocketAddress()));
            byte[] maximum = new byte[1472];
            maximum[1471] = 42;
            server.send(new DatagramPacket(maximum, maximum.length, input.getSocketAddress()));
            ByteBuffer first = reply(UDP, port);
            assertArrayEquals(maximum, Arrays.copyOfRange(first.array(), 28, first.capacity()));
            assertTrue(relay.trySend(udp(port, PORT, data)));
            DatagramPacket second = receive(server);
            assertEquals(input.getSocketAddress(), second.getSocketAddress());
            server.send(second);
            assertArrayEquals(data, Arrays.copyOfRange(reply(UDP, port).array(), 28, 31));
            assertEquals(42, first.get(1499));
            assertEquals(1, binder.udp.size());
            assertEquals(0, failures.get());
        }
    }

    @Test public void tcpHandshakeDataFinAndSegmentedDownloadAcrossSequenceWrap() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket remote = server.accept()) {
                remote.setSoTimeout(3000);
                ByteBuffer synAck = reply(TCP, port);
                assertEquals(SYN | ACK, synAck.get(33));
                assertEquals(ISN + 1, synAck.getInt(28));
                assertEquals(0x020405b4, synAck.getInt(40));
                int next = synAck.getInt(24) + 1;
                byte[] data = {1, 2, 3, 4, 5};
                assertTrue(relay.trySend(tcp(port, ISN + 1, next, ACK | PSH | FIN, 32000, data)));
                assertArrayEquals(data, remote.getInputStream().readAllBytes());
                int clientSeq = ISN + 2 + data.length;
                assertEquals(clientSeq, reply(TCP, port).getInt(28));
                byte[] large = new byte[4913];
                for (int i = 0; i < large.length; i++) large[i] = (byte) i;
                remote.getOutputStream().write(large);
                remote.shutdownOutput();
                ByteArrayOutputStream delivered = new ByteArrayOutputStream();
                boolean fin;
                do {
                    ByteBuffer down = reply(TCP, port);
                    assertEquals(next, down.getInt(24));
                    assertEquals(clientSeq, down.getInt(28));
                    fin = (down.get(33) & FIN) != 0;
                    assertEquals(fin ? FIN | ACK : PSH | ACK, down.get(33));
                    int n = down.capacity() - 40;
                    delivered.write(down.array(), 40, n);
                    next += n + (fin ? 1 : 0);
                    assertTrue(relay.trySend(tcp(port, clientSeq, next, ACK, 32000)));
                } while (!fin);
                assertArrayEquals(large, delivered.toByteArray());
                await(binder::closed);
                assertEquals(1, binder.tcp.size());
                assertEquals(0, failures.get());
            }
        }
    }

    @Test public void tcpWindowAndRetransmissionPreserveReplyOwnership() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 3)));
            try (Socket remote = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                assertTrue(relay.trySend(tcp(port, ISN + 1, next, ACK, 3)));
                remote.getOutputStream().write(new byte[] {1, 2, 3, 4, 5, 6});
                ByteBuffer first = reply(TCP, port);
                assertEquals(43, first.capacity());
                assertEquals(1, first.get(40));
                first.put(40, (byte) 9);
                clock.set(1_100);
                ByteBuffer retry = reply(TCP, port);
                assertEquals(next, retry.getInt(24));
                assertEquals(1, retry.get(40));
                assertTrue(relay.trySend(tcp(port, ISN + 1, next + 3, ACK, 3)));
                assertEquals(4, reply(TCP, port).get(40));
                assertTrue(relay.trySend(tcp(port, ISN + 1, next + 6, RST, 3)));
                await(binder::closed);
                assertEquals(0, failures.get());
            }
        }
    }

    @Test public void refusedDestinationResetsOnlyThatFlow() throws Exception {
        start();
        int closed;
        try (ServerSocket server = listener()) {
            closed = server.getLocalPort();
        }
        assertTrue(relay.trySend(tcp(closed, ISN, 0, SYN, 32000)));
        assertEquals(RST | ACK, reply(TCP, closed).get(33));
        try (DatagramSocket server = datagrams()) {
            assertTrue(relay.trySend(udp(server.getLocalPort(), PORT, new byte[] {4})));
            server.send(receive(server));
            assertEquals(4, reply(UDP, server.getLocalPort()).get(28));
            assertEquals(0, failures.get());
        }
    }

    @Test public void tcpBindExceptionClosesBeforeConnectAndFailsExactlyOnce() throws Exception {
        binder.reject = true;
        start();
        try (ServerSocket server = listener()) {
            assertTrue(relay.trySend(tcp(server.getLocalPort(), ISN, 0, SYN, 32768)));
            assertTrue(relay.awaitStop(3000));
            assertEquals(1, failures.get());
            assertEquals(1, binder.tcp.size());
            assertFalse(binder.tcp.get(0).isConnected());
            assertTrue(binder.closed());
            server.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, server::accept);
        }
    }

    @Test public void udpBindExceptionNeverSends() throws Exception {
        binder.reject = true;
        start();
        try (DatagramSocket server = datagrams()) {
            assertTrue(relay.trySend(udp(server.getLocalPort(), PORT, new byte[] {42})));
            assertTrue(relay.awaitStop(3000));
            assertEquals(1, failures.get());
            assertTrue(binder.closed());
            server.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, () -> receive(server));
        }
    }

    @Test public void revocationDuringBindAndBeforeChannelCreation() throws Exception {
        binder.duringBind = () -> binder.valid = false;
        start();
        assertTrue(relay.trySend(tcp(23456, ISN, 0, SYN, 4096)));
        assertTrue(relay.awaitStop(3000));
        assertFalse(binder.tcp.get(0).isConnected());
        assertTrue(binder.closed());
        assertEquals(1, failures.get());
        start();
        assertFalse(relay.trySend(tcp(23456, ISN, 0, SYN, 4096)));
        assertTrue(relay.awaitStop(3000));
        assertEquals(2, failures.get());
        assertEquals(1, binder.tcp.size());
    }

    @Test public void revocationDiscardsLateReplyAndStopsLiveSocket() throws Exception {
        start();
        try (DatagramSocket server = datagrams()) {
            assertTrue(relay.trySend(udp(server.getLocalPort(), PORT, new byte[] {42})));
            DatagramPacket request = receive(server);
            binder.valid = false;
            server.send(request);
            assertTrue(relay.awaitStop(3000));
            assertEquals(1, failures.get());
            assertTrue(replies.isEmpty());
            assertTrue(binder.closed());
        }
    }

    @Test public void saturatedQueueRejectsAndCloseCancelsBehindAnInProgressBind() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        binder.duringBind = () -> {
            entered.countDown();
            try {
                if (!resume.await(3, SECONDS)) throw new IllegalStateException();
            } catch (InterruptedException error) {
                throw new AssertionError(error);
            }
        };
        start();
        try (DatagramSocket server = datagrams()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(udp(port, PORT, new byte[] {7})));
            assertTrue(entered.await(3, SECONDS));
            for (int i = 0; i < VpnRelay.MAX_PACKETS; i++)
                assertTrue(relay.trySend(udp(port, PORT, new byte[1472])));
            assertFalse(relay.trySend(udp(port, PORT, new byte[] {5})));
            relay.close();
            relay.close();
            resume.countDown();
            assertTrue(relay.awaitStop(3000));
            assertEquals(1, binder.udp.size());
            assertTrue(binder.closed());
            assertEquals(0, failures.get());
            server.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, () -> receive(server));
        } finally {
            resume.countDown();
        }
    }

    @Test public void flowLimitAndIdleCleanupPermitANewBoundChannel() throws Exception {
        start();
        try (DatagramSocket server = datagrams()) {
            int port = server.getLocalPort();
            for (int i = 0; i < VpnRelay.MAX_FLOWS; i++) {
                assertTrue(relay.trySend(udp(port, PORT + i, new byte[] {(byte) i})));
                assertEquals(i, receive(server).getData()[0]);
            }
            assertTrue(relay.trySend(udp(port, PORT + 100, new byte[] {2})));
            server.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, () -> receive(server));
            assertEquals(VpnRelay.MAX_FLOWS, binder.udp.size());
            clock.set(UdpFlow.TIMEOUT_MS + 1_000);
            await(binder::closed);
            server.setSoTimeout(3000);
            assertTrue(relay.trySend(udp(port, PORT + 100, new byte[] {3})));
            assertEquals(3, receive(server).getData()[0]);
            assertEquals(VpnRelay.MAX_FLOWS + 1, binder.udp.size());
            assertEquals(0, failures.get());
        }
    }

    @Test public void fullUdpTableAllowsTcpAndKeepsExistingDatagramsOnTheirSockets() throws Exception {
        start();
        try (DatagramSocket server = datagrams(); ServerSocket tcpServer = listener()) {
            int udpPort = server.getLocalPort();
            for (int i = 0; i < VpnRelay.MAX_FLOWS; i++) {
                assertTrue(relay.trySend(udp(udpPort, PORT + i, new byte[] {(byte) i})));
                assertEquals(i, receive(server).getData()[0]);
            }
            assertEquals(0, relay.capacityDrops());
            int originalPort = binder.udp.get(0).getLocalPort();
            // Queue admission succeeds. The selector rejects only this new UDP tuple.
            assertTrue(relay.trySend(udp(udpPort, PORT + VpnRelay.MAX_FLOWS, new byte[] {99})));
            int tcpPort = tcpServer.getLocalPort();
            assertTrue(relay.trySend(tcp(tcpPort, ISN, 0, SYN, 32000)));
            try (Socket remote = tcpServer.accept()) {
                remote.setSoTimeout(3000);
                ByteBuffer synAck = reply(TCP, tcpPort);
                assertEquals(SYN | ACK, synAck.get(33));
                assertTrue(relay.trySend(tcp(tcpPort, ISN + 1, synAck.getInt(24) + 1, ACK, 32000, (byte) 9)));
                assertEquals(9, remote.getInputStream().read());
                assertEquals(1, relay.capacityDrops());
                assertEquals(1, binder.tcp.size());
                assertTrue(relay.trySend(udp(udpPort, PORT, new byte[] {100})));
                DatagramPacket next = receive(server);
                assertEquals(100, next.getData()[0]);
                assertEquals(originalPort, next.getPort());
                assertEquals(VpnRelay.MAX_FLOWS, binder.udp.size());
                assertEquals(1, relay.capacityDrops());
                assertEquals(0, failures.get());
            }
        }
    }

    @Test public void malformedPacketsAndNonSynTcpNeverOpenDestinationSockets() throws Exception {
        start();
        assertFalse(relay.trySend(null));
        assertFalse(relay.trySend(new byte[19]));
        assertFalse(relay.trySend(udp(1234, PORT, new byte[1473])));
        for (int offset : new int[] {0, 3, 6, 7, 9, 25}) {
            byte[] packet = udp(1234, PORT, new byte[] {7});
            packet[offset] ^= 1;
            assertFalse(relay.trySend(packet));
        }
        byte[] badOffset = tcp(23456, 1, 0, SYN, 0);
        badOffset[32] = (byte) 0xf0;
        assertFalse(relay.trySend(badOffset));
        assertTrue(relay.trySend(tcp(23456, 1, 0, ACK, 0)));
        try (DatagramSocket server = datagrams()) {
            assertTrue(relay.trySend(udp(server.getLocalPort(), PORT, new byte[] {7})));
            receive(server);
            assertTrue(binder.tcp.isEmpty());
            assertEquals(1, binder.udp.size());
        }
    }
}
