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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Test;

import static io.github.gys0821.wgni.relay.Ipv4.*;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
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
        volatile Runnable duringBind = () -> {};
        volatile Runnable duringCheck = () -> {};
        final AtomicInteger checks = new AtomicInteger();
        final List<Socket> tcp = new CopyOnWriteArrayList<>();
        final List<DatagramSocket> udp = new CopyOnWriteArrayList<>();

        @Override public boolean valid() {
            checks.incrementAndGet();
            duringCheck.run();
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

    private static final class Gate implements Runnable, AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);

        @Override public void run() {
            entered.countDown();
            try {
                if (!resume.await(10, SECONDS)) throw new IllegalStateException("gate timed out");
            } catch (InterruptedException error) {
                throw new AssertionError(error);
            }
        }

        void awaitEntry() throws InterruptedException {
            assertTrue(entered.await(3, SECONDS));
        }

        void release() {
            resume.countDown();
        }

        @Override public void close() {
            release();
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
        server.setReceiveBufferSize(1024 * 1024);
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
        return reply(protocol, port, PORT);
    }

    private ByteBuffer reply(int protocol, int port, int clientPort) throws Exception {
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
        assertEquals(clientPort, b.getShort(22) & 0xffff);
        if (protocol == UDP) assertEquals(packet.length - 20, b.getShort(24));
        assertEquals(0xffff, folded(packet, 0, 20, 0));
        int pseudo = folded(packet, 12, 20, protocol + packet.length - 20);
        assertEquals(0xffff, folded(packet, 20, packet.length, pseudo));
        return b;
    }

    @Test public void noFlowsSleepUntilTheNextInputAndCloseWakesAnIdleSelector() throws Exception {
        start();
        await(() -> binder.checks.get() > 0);
        int idle = binder.checks.get();
        for (int i = 0; i < 3; i++) {
            relay.setReadPaused(false); // Identical notifications should not wake the worker.
            Thread.sleep(260);
        }
        assertTrue(binder.checks.get() - idle <= 1);
        try (DatagramSocket server = datagrams()) {
            assertTrue(relay.trySend(udp(server.getLocalPort(), PORT, new byte[] {9})));
            assertEquals(9, receive(server).getData()[0]);
            assertEquals(1, relay.udpCount());
            assertEquals(0, relay.tcpCount());
            assertEquals(1, relay.peakInbox());
            relay.close();
            assertTrue(relay.awaitStop(3000));
            assertEquals(0, relay.udpCount());
            assertEquals(0, failures.get());
        }
    }

    @Test public void pauseFromReplyKeepsUploadAndUdpLiveThenResumesWithoutNewInput() throws Exception {
        AtomicBoolean pause = new AtomicBoolean(true);
        relay = new VpnRelay(binder, packet -> {
            if (packet.length > 44 && pause.getAndSet(false)) relay.setReadPaused(true);
            replies.add(packet);
        }, failures::incrementAndGet, clock::get);
        try (ServerSocket server = listener(); DatagramSocket datagrams = datagrams()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 65535)));
            try (Socket remote = server.accept()) {
                remote.setSoTimeout(3000);
                int next = reply(TCP, port).getInt(24) + 1;
                assertTrue(relay.trySend(tcp(port, ISN + 1, next, ACK, 65535)));
                byte[] body = new byte[8192];
                for (int i = 0; i < body.length; i++) body[i] = (byte) i;
                remote.getOutputStream().write(body);
                int size = downloadSegment(port, next, body, 0);
                assertTrue(size < body.length);
                assertTrue(relay.trySend(tcp(port, ISN + 1, next + size, ACK, 65535, (byte) 42)));
                assertEquals(42, remote.getInputStream().read());
                ByteBuffer ack = reply(TCP, port);
                assertEquals(ACK, ack.get(33));
                assertEquals(ISN + 2, ack.getInt(28));
                int target = datagrams.getLocalPort();
                assertTrue(relay.trySend(udp(target, PORT, new byte[] {7})));
                datagrams.send(receive(datagrams));
                assertEquals(7, reply(UDP, target).get(28));
                assertNull(replies.poll(100, MILLISECONDS));
                for (int i = 0; i < 25; i++) {
                    relay.setReadPaused(false);
                    relay.setReadPaused(true);
                }
                relay.setReadPaused(false);
                while (size < body.length) size += downloadSegment(port, next, body, size);
                assertEquals(body.length, size);
                assertEquals(0, failures.get());
            }
        }
    }

    private int downloadSegment(int port, int initial, byte[] expected, int offset) throws Exception {
        ByteBuffer b = reply(TCP, port);
        assertEquals(initial + offset, b.getInt(24));
        assertEquals(ACK | PSH, b.get(33));
        int bytes = b.capacity() - 40;
        assertTrue(bytes > 0 && offset + bytes <= expected.length);
        assertArrayEquals(Arrays.copyOfRange(expected, offset, offset + bytes),
                Arrays.copyOfRange(b.array(), 40, b.capacity()));
        return bytes;
    }

    @Test public void downloadWindowFollowsLiveTcpCountWithoutExpandingUploadOrLosingInflightBytes()
            throws Exception {
        start();
        try (ServerSocket server = listener(); ServerSocket other = listener()) {
            int port = server.getLocalPort();
            int second = other.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 65535)));
            try (Socket remote = server.accept()) {
                ByteBuffer syn = reply(TCP, port);
                assertEquals(32768, syn.getShort(34) & 0xffff);
                int next = syn.getInt(24) + 1;
                assertTrue(relay.trySend(tcp(port, ISN + 1, next, ACK, 65535)));
                byte[] body = new byte[65535];
                for (int i = 0; i < body.length; i++) body[i] = (byte) i;
                int size = 0;
                assertTrue(relay.trySend(tcp(second, ISN, 0, SYN, 65535)));
                try (Socket concurrent = other.accept()) {
                    int otherNext = reply(TCP, second).getInt(24) + 1;
                    assertTrue(concurrent.isConnected());
                    assertTrue(relay.trySend(tcp(second, ISN + 1, otherNext, ACK, 65535)));
                    assertEquals(2, relay.tcpCount());
                    remote.getOutputStream().write(body);
                    while (size < 32768) size += downloadSegment(port, next, body, size);
                    assertEquals(32768, size);
                    assertNull(replies.poll(100, MILLISECONDS));
                    assertTrue(relay.trySend(tcp(second, ISN + 1, otherNext, RST, 65535)));
                    await(() -> relay.tcpCount() == 1); // Avoid racing the reset with a remote FIN.
                }
                // Shrinking the table should re-arm reads without an extra ACK.
                while (size < 61440) size += downloadSegment(port, next, body, size);
                assertEquals(1, relay.tcpCount());
                assertEquals(61440, size);
                assertNull(replies.poll(100, MILLISECONDS));

                // The smaller window may now be less than outstanding data.
                assertTrue(relay.trySend(tcp(second, ISN, 0, SYN, 65535)));
                try (Socket concurrent = other.accept()) {
                    assertTrue(concurrent.isConnected());
                    reply(TCP, second);
                    assertTrue(relay.trySend(tcp(port, ISN + 1, next + 1460, ACK, 65535)));
                    assertNull(replies.poll(100, MILLISECONDS));
                    assertTrue(relay.trySend(tcp(port, ISN + 1, next + size, ACK, 65535)));
                    while (size < body.length) size += downloadSegment(port, next, body, size);
                    assertEquals(body.length, size);
                }
                assertEquals(0, failures.get());
            }
        }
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
            assertEquals(1, relay.udpDrops());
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

    private final LinkedBlockingQueue<VpnRelay.Handoff> tickets = new LinkedBlockingQueue<>();

    private void startClassic() {
        relay = VpnRelay.classic(binder, (bytes, ticket) -> {
            if (ticket != null) tickets.add(ticket);
            replies.add(bytes);
        }, failures::incrementAndGet, clock::get);
    }

    // A real upload and its ACK give a deterministic selector fence between
    // clock jumps even if the socket was already selected when we woke it.
    private void uploadByte(Socket peer, int port, int sequence, int ack) throws Exception {
        assertTrue(relay.trySend(tcp(port, sequence, ack, ACK, 32000, (byte) 91)));
        assertEquals(91, peer.getInputStream().read());
        assertEquals(ACK, reply(TCP, port).get(33));
    }

    // Wait for each byte to produce its own outstanding segment. The clock
    // stays frozen so only ACK processing can trigger a fast retransmission.
    private byte[][] outstanding(Socket peer, int port, int next, int count) throws Exception {
        peer.setTcpNoDelay(true);
        peer.setSoTimeout(3000);
        byte[][] sent = new byte[count][];
        for (int i = 0; i < count; i++) {
            peer.getOutputStream().write(41 + i);
            ByteBuffer packet = reply(TCP, port);
            assertEquals(next + i, packet.getInt(24));
            assertEquals(41 + i, packet.get(40));
            sent[i] = packet.array();
        }
        return sent;
    }

    private void acks(int port, int seq, int ack, int window, int count) {
        for (int i = 0; i < count; i++)
            assertTrue(relay.trySend(tcp(port, seq, ack, ACK, window)));
    }

    private void checkAck(int port, int seq, int ack) throws Exception {
        ByteBuffer packet = reply(TCP, port);
        assertEquals(40, packet.capacity());
        assertEquals(ACK, packet.get(33));
        assertEquals(seq, packet.getInt(24));
        assertEquals(ack, packet.getInt(28));
    }

    // reply() independently verifies both checksums. Only the upload ACK
    // and TCP checksum may change here: every upload has drained by now.
    private void checkRetry(int port, byte[] original, int ack) throws Exception {
        ByteBuffer retry = reply(TCP, port);
        byte[] expected = original.clone();
        ByteBuffer.wrap(expected).putInt(28, ack).putShort(36, retry.getShort(36));
        assertArrayEquals(expected, retry.array());
    }

    @Test public void awareRetryAcknowledgesProgressBeyondOneUploadWindow() throws Exception {
        start();
        bidirectionalLoss(false);
    }

    @Test public void classicRetryAcknowledgesProgressBeyondOneUploadWindow() throws Exception {
        startClassic();
        bidirectionalLoss(true);
    }

    private void bidirectionalLoss(boolean tracked) throws Exception {
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                ByteBuffer syn = reply(TCP, port);
                int next = syn.getInt(24) + 1;
                int maxWindow = syn.getShort(34) & 0xffff;
                if (tracked) tickets.remove().finish(true);
                int seq = ISN + 1;
                acks(port, seq, next, 32000, 1);
                byte[] lost = outstanding(peer, port, next, 1)[0];
                if (tracked) tickets.remove().finish(true);

                // Drop the download while uploading beyond the receiver's
                // acceptable ACK range (RFC 5961 section 5.2). ISN wraps too.
                byte[] block = new byte[1460];
                for (int i = 0; i < 48; i++) {
                    assertTrue(relay.trySend(tcp(port, seq, next, ACK, 32000, block)));
                    seq += block.length;
                    assertArrayEquals(block, peer.getInputStream().readNBytes(block.length));
                    ByteBuffer uploadAck;
                    do {
                        uploadAck = reply(TCP, port);
                        assertEquals(ACK, uploadAck.get(33));
                        maxWindow = Math.max(maxWindow, uploadAck.getShort(34) & 0xffff);
                    } while (uploadAck.getInt(28) != seq);
                }
                assertTrue(seq - ByteBuffer.wrap(lost).getInt(28) > maxWindow);
                clock.set(1_100);
                relay.setReadPaused(true);
                checkRetry(port, lost, seq);
                if (tracked) tickets.remove().finish(true);
                uploadByte(peer, port, seq, next + 1);
                assertEquals(1, relay.retransmissions());
                assertEquals(0, failures.get());
            }
        }
    }

    @Test public void retryOfLostFinIncludesTheLatestUploadAck() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                peer.setSoTimeout(3000);
                int next = reply(TCP, port).getInt(24) + 1;
                acks(port, ISN + 1, next, 32000, 1);
                peer.shutdownOutput();
                ByteBuffer fin = reply(TCP, port);
                assertEquals(ACK | FIN, fin.get(33));
                uploadByte(peer, port, ISN + 1, next);
                clock.set(1_100);
                relay.setReadPaused(true);
                checkRetry(port, fin.array(), ISN + 2);
                uploadByte(peer, port, ISN + 2, next + 1);
            }
        }
    }

    @Test public void awareProbesForLostWindowUpdateAfterAllBytesWereAcknowledged() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 1)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                acks(port, ISN + 1, next, 1, 1);
                peer.getOutputStream().write(new byte[] {41, 42});
                assertEquals(41, reply(TCP, port).get(40));
                next++;
                // An upload forces a selector turn while the second download
                // byte waits in the socket behind a closed receive window.
                assertTrue(relay.trySend(tcp(port, ISN + 1, next, ACK, 0, (byte) 7)));
                checkAck(port, next, ISN + 2);
                peer.setSoTimeout(3000);
                assertEquals(7, peer.getInputStream().read());
                acks(port, ISN, next, 1, 1); // bad sequence cannot reopen it
                checkAck(port, next, ISN + 2);
                clock.set(1_000);
                acks(port, ISN + 2, next + 1, 1, 1); // ACK beyond SND.NXT
                checkAck(port, next - 1, ISN + 2);
                acks(port, ISN + 2, next, 1, 1);
                ByteBuffer second = reply(TCP, port);
                assertEquals(next, second.getInt(24));
                assertEquals(42, second.get(40));
                uploadByte(peer, port, ISN + 2, next + 1);
                clock.set(65_000);
                uploadByte(peer, port, ISN + 3, next + 1);
                assertEquals(0, relay.retransmissions());
            }
        }
    }

    @Test public void classicZeroWindowWaitsForPeerUpdateWithoutAwareProbes() throws Exception {
        startClassic();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 0)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                tickets.remove().finish(true);
                peer.getOutputStream().write(42);
                acks(port, ISN + 1, next, 0, 1);
                acks(port, ISN - 1, next, 0, 1);
                checkAck(port, next, ISN + 1);
                clock.set(65_000);
                acks(port, ISN + 1, next, 1, 1);
                assertEquals(42, reply(TCP, port).get(40));
                assertTrue(tickets.remove().current());
            }
        }
    }

    @Test public void acknowledgingLastByteAtZeroWindowStopsIdleProbes() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 1)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                acks(port, ISN + 1, next, 1, 1);
                outstanding(peer, port, next, 1);
                acks(port, ISN + 1, next, 0, 1);
                acks(port, ISN + 1, next + 1, 0, 1);
                // Invalid sequence numbers force a current ACK without
                // changing the peer window or the idle timer.
                acks(port, ISN - 1, next + 1, 0, 1);
                checkAck(port, next + 1, ISN + 1);
                clock.set(65_000);
                for (int i = 0; i < 2; i++) {
                    acks(port, ISN - 1, next + 1, 0, 1);
                    checkAck(port, next + 1, ISN + 1);
                }
                assertEquals(0, relay.retransmissions());
            }
        }
    }

    @Test public void awareZeroWindowBackoffDoesNotExhaustOutstandingDataRetries() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 1)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                acks(port, ISN + 1, next, 1, 1);
                byte[] sent = outstanding(peer, port, next, 1)[0];
                acks(port, ISN + 1, next, 0, 1);
                acks(port, ISN - 1, next, 1, 1); // fence the zero-window update
                checkAck(port, next + 1, ISN + 1);
                long due = 0;
                for (int seconds : new int[]{1, 2, 4, 8, 16, 32, 60, 60}) {
                    due += seconds * 1_000L;
                    clock.set(due - 1);
                    acks(port, ISN + 1, next - 1, 10, 1); // stale ACK cannot cancel persist
                    acks(port, ISN - 1, next, 0, 1);
                    checkAck(port, next + 1, ISN + 1);
                    clock.set(due);
                    acks(port, ISN + 1, next, 0, 1);
                    checkAck(port, next - 1, ISN + 1);
                }
                assertEquals(0, relay.retransmissions());
                acks(port, ISN + 1, next, 1, 1);
                assertArrayEquals(sent, reply(TCP, port).array());
                uploadByte(peer, port, ISN + 1, next + 1);
                assertEquals(1, relay.retransmissions());
            }
        }
    }

    @Test public void awareFastRetransmitRepairsConsecutiveHolesOncePerHead() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                int seq = ISN + 1;
                acks(port, seq, next, 32000, 1);
                byte[][] sent = outstanding(peer, port, next, 6);
                // Two holes followed by four out-of-order segments.
                acks(port, seq, next, 32000, 3);
                assertArrayEquals(sent[0], reply(TCP, port).array());
                acks(port, seq, next, 32000, 30);
                acks(port, seq, next + 1, 32000, 1);
                assertArrayEquals(sent[1], reply(TCP, port).array());
                acks(port, seq, next + 1, 32000, 30);
                uploadByte(peer, port, seq++, next + sent.length);
                assertEquals(2, relay.retransmissions());
                // Another flight can recover independently.
                next += sent.length;
                byte[][] more = outstanding(peer, port, next, 4);
                acks(port, seq, next, 32000, 3);
                assertArrayEquals(more[0], reply(TCP, port).array());
                uploadByte(peer, port, seq, next + more.length);
                assertEquals(3, relay.retransmissions());
                assertEquals(0, failures.get());
            }
        }
    }

    @Test public void windowChangesAndUploadsAreNotDuplicateAcks() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                int seq = ISN + 1;
                acks(port, seq, next, 32000, 1);
                byte[][] sent = outstanding(peer, port, next, 4);
                acks(port, seq, next, 32000, 2);
                acks(port, seq, next, 31000, 3);
                acks(port, seq, next, 0, 6);
                acks(port, seq, next, 32000, 3);
                acks(port, seq, next + 100, 32000, 4);
                uploadByte(peer, port, seq++, next);
                acks(port, seq, next, 32000, 2);
                uploadByte(peer, port, seq++, next);
                assertEquals(0, relay.retransmissions());
                acks(port, seq, next, 32000, 3);
                checkRetry(port, sent[0], seq);
                uploadByte(peer, port, seq, next + sent.length);
                assertEquals(1, relay.retransmissions());
            }
        }
    }

    @Test public void awareRtoBacksOffAndIgnoresAmbiguousCumulativeAck() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                int seq = ISN + 1;
                clock.set(20);
                acks(port, seq, next, 32000, 1);
                byte[][] sent = outstanding(peer, port, next, 2);
                acks(port, seq, next, 32000, 10); // Too little data for three later arrivals.
                clock.set(219);
                uploadByte(peer, port, seq++, next);
                assertEquals(0, relay.retransmissions());
                clock.set(220);
                acks(port, seq, next, 32000, 1);
                checkRetry(port, sent[0], seq);
                clock.set(619);
                uploadByte(peer, port, seq++, next);
                assertEquals(1, relay.retransmissions());
                clock.set(620);
                acks(port, seq, next, 32000, 1);
                checkRetry(port, sent[0], seq);
                // Acknowledges both the repeated head and a fresh tail. No
                // RTT sample from either, so the next RTO stays at 200 ms.
                clock.set(1199);
                next += sent.length;
                uploadByte(peer, port, seq++, next);
                byte[][] more = outstanding(peer, port, next, 1);
                clock.set(1399);
                acks(port, seq, next, 32000, 1);
                assertArrayEquals(more[0], reply(TCP, port).array());
                assertEquals(3, relay.retransmissions());
            }
        }
    }

    @Test public void awarePauseDefersFirstRetryOnlyUntilAbsoluteDrainDeadline() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                int seq = ISN + 1;
                clock.set(10);
                acks(port, seq, next, 32000, 1);
                byte[][] sent = outstanding(peer, port, next, 1);
                relay.setReadPaused(true);
                clock.set(210);
                uploadByte(peer, port, seq++, next);
                clock.set(609);
                uploadByte(peer, port, seq++, next);
                assertEquals(0, relay.retransmissions());
                clock.set(610);
                acks(port, seq, next, 32000, 1);
                checkRetry(port, sent[0], seq);
                assertEquals(1, relay.retransmissions());
            }
        }
    }

    @Test public void delayedInOrderAcksAfterTimeoutDoNotReplayTheWholeWindow() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                int seq = ISN + 1;
                clock.set(10);
                acks(port, seq, next, 32000, 1);
                byte[][] sent = outstanding(peer, port, next, 6);
                clock.set(230);
                acks(port, seq, next, 32000, 1);
                assertArrayEquals(sent[0], reply(TCP, port).array());
                for (int i = 1; i < sent.length; i++) acks(port, seq, next + i, 32000, 1);
                uploadByte(peer, port, seq, next + sent.length);
                assertEquals(1, relay.retransmissions());
            }
        }
    }

    @Test public void awareLongAckPathRaisesTimeoutAboveTheFloor() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                clock.set(250);
                acks(port, ISN + 1, next, 32000, 1);
                byte[][] sent = outstanding(peer, port, next, 1);
                // First RTT 250 ms, variation 125 ms, timeout 750 ms.
                clock.set(999);
                uploadByte(peer, port, ISN + 1, next);
                assertEquals(0, relay.retransmissions());
                clock.set(1000);
                relay.setReadPaused(true);
                checkRetry(port, sent[0], ISN + 2);
            }
        }
    }

    @Test public void classicKeepsWriteTicketsAndOneSecondMinimumOnDuplicateAcks() throws Exception {
        startClassic();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                int next = reply(TCP, port).getInt(24) + 1;
                tickets.remove().finish(true);
                acks(port, ISN + 1, next, 32000, 1);
                byte[][] sent = outstanding(peer, port, next, 4);
                for (byte[] ignored : sent) tickets.remove().finish(true);
                acks(port, ISN + 1, next, 32000, 10);
                clock.set(999);
                uploadByte(peer, port, ISN + 1, next);
                assertEquals(0, relay.retransmissions());
                clock.set(1000);
                relay.setReadPaused(true);
                checkRetry(port, sent[0], ISN + 2);
                assertTrue(tickets.remove().current());
            }
        }
    }

    @Test public void classicRetryStartsAfterWriteAndLateAckCancelsQueuedCopy() throws Exception {
        startClassic();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                peer.setSoTimeout(3000);
                int next = reply(TCP, port).getInt(24) + 1;
                tickets.remove().finish(true);
                assertTrue(relay.trySend(tcp(port, ISN + 1, next, ACK, 32000)));
                peer.getOutputStream().write(42);
                byte[] first = reply(TCP, port).array();
                VpnRelay.Handoff pending = tickets.remove();
                clock.set(1_000);
                uploadByte(peer, port, ISN + 1, next);
                assertTrue(pending.current());
                assertEquals(0, relay.retransmissions());
                clock.set(1_600);
                pending.finish(true);
                clock.set(2_599);
                uploadByte(peer, port, ISN + 2, next);
                assertEquals(0, relay.retransmissions());
                clock.set(2_600);
                relay.setReadPaused(true);
                checkRetry(port, first, ISN + 3);
                VpnRelay.Handoff retry = tickets.remove();
                assertTrue(retry.current());
                assertEquals(1, relay.retransmissions());
                clock.set(5_000);
                uploadByte(peer, port, ISN + 3, next);
                assertTrue(retry.current());
                uploadByte(peer, port, ISN + 4, next + 1);
                assertFalse(retry.current());
                retry.finish(false);
                clock.set(9_000);
                uploadByte(peer, port, ISN + 5, next + 1);
                assertEquals(1, relay.retransmissions());
            }
        }
    }

    @Test public void classicPendingSynAckExpiresWithoutDuplicatesAndClosesOnlyThatSocket() throws Exception {
        startClassic();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            byte[] syn = tcp(port, ISN, 0, SYN, 32000);
            assertTrue(relay.trySend(syn));
            try (Socket peer = server.accept()) {
                peer.setSoTimeout(3000);
                assertEquals(SYN | ACK, reply(TCP, port).get(33));
                VpnRelay.Handoff held = tickets.remove();
                clock.set(1_001);
                assertTrue(relay.trySend(syn));
                // A separately bound UDP request confirms the SYN was processed
                // without relying on an absence-of-output timeout.
                try (DatagramSocket serverUdp = datagrams()) {
                    assertTrue(relay.trySend(udp(serverUdp.getLocalPort(), PORT, new byte[] {42})));
                    assertEquals(42, receive(serverUdp).getData()[0]);
                    assertEquals(0, relay.retransmissions());
                    assertTrue(held.current());
                    clock.set(VpnRelay.LOCAL_WRITE_MS);
                    assertFalse(held.current());
                    relay.setReadPaused(true);
                    assertEquals(RST | ACK, reply(TCP, port).get(33));
                    assertEquals(-1, peer.getInputStream().read());
                    assertEquals(0, relay.retransmissions());
                    assertTrue(relay.trySend(udp(serverUdp.getLocalPort(), PORT, new byte[] {43})));
                    assertEquals(43, receive(serverUdp).getData()[0]);
                    assertEquals(0, failures.get());
                }
            }
        }
    }

    @Test public void classicMeasuresWrittenRttAndRecoversDroppedDelivery() throws Exception {
        startClassic();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket peer = server.accept()) {
                peer.setSoTimeout(3000);
                int next = reply(TCP, port).getInt(24) + 1;
                tickets.remove().finish(true);
                clock.set(600); // first sample 600 ms yields RTO 1800 ms
                assertTrue(relay.trySend(tcp(port, ISN + 1, next, ACK, 32000)));
                peer.getOutputStream().write(17);
                byte[] first = reply(TCP, port).array();
                tickets.remove().finish(false); // dropped locally, never a second copy in flight
                clock.set(2_399);
                uploadByte(peer, port, ISN + 1, next);
                assertEquals(0, relay.retransmissions());
                clock.set(2_400);
                relay.setReadPaused(true);
                checkRetry(port, first, ISN + 2);
                VpnRelay.Handoff retry = tickets.remove();
                assertTrue(retry.current());
                binder.valid = false;
                assertFalse(retry.current());
                assertFalse(relay.trySend(tcp(port, ISN + 2, next, ACK, 32000)));
                assertTrue(relay.awaitStop(3000));
                assertEquals(1, failures.get());
            }
        }
    }

    @Test public void classicCapsUnacknowledgedDownloadAndResumesOnAck() throws Exception {
        startClassic();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 65535)));
            try (Socket peer = server.accept()) {
                peer.setSoTimeout(3000);
                int next = reply(TCP, port).getInt(24) + 1;
                tickets.remove().finish(true);
                assertTrue(relay.trySend(tcp(port, ISN + 1, next, ACK, 65535)));
                peer.getOutputStream().write(new byte[24 * 1024 + 17]);
                int sent = 0;
                while (sent < 24 * 1024) {
                    ByteBuffer segment = reply(TCP, port);
                    assertEquals(next + sent, segment.getInt(24));
                    sent += segment.capacity() - 40;
                    tickets.remove().finish(true);
                }
                assertEquals(24 * 1024, sent);
                uploadByte(peer, port, ISN + 1, next);
                assertTrue(relay.trySend(tcp(port, ISN + 2, next + sent, ACK, 65535)));
                assertEquals(57, reply(TCP, port).capacity());
                assertTrue(tickets.remove().current());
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
                relay.setReadPaused(true); // Wake the selector after the clock jump.
                ByteBuffer retry = reply(TCP, port);
                assertEquals(1, relay.retransmissions());
                assertEquals(next, retry.getInt(24));
                assertEquals(1, retry.get(40));
                relay.setReadPaused(false);
                assertTrue(relay.trySend(tcp(port, ISN + 1, next + 3, ACK, 3)));
                assertEquals(4, reply(TCP, port).get(40));
                assertTrue(relay.trySend(tcp(port, ISN + 1, next + 6, RST, 3)));
                await(binder::closed);
                assertEquals(0, failures.get());
            }
        }
    }

    @Test public void keepaliveRenewsOnlyAValidatedIdleTcpConnection() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            // After the SYN and a byte of upload, SND.NXT wraps to zero.
            assertTrue(relay.trySend(tcp(port, -2, 0, SYN, 32000)));
            try (Socket remote = server.accept()) {
                remote.setSoTimeout(3000);
                int next = reply(TCP, port).getInt(24) + 1;
                assertTrue(relay.trySend(tcp(port, -1, next, ACK, 32000, (byte) 7)));
                assertEquals(7, remote.getInputStream().read());
                assertEquals(0, reply(TCP, port).getInt(28));

                // The previous five-minute cutoff fired even with these probes.
                for (int minute = 1; minute <= 4; minute++) {
                    clock.set(minute * 60_000L);
                    assertTrue(relay.trySend(tcp(port, -1, next, ACK, 32000)));
                    ByteBuffer response = reply(TCP, port);
                    assertEquals(ACK, response.get(33));
                    assertEquals(0, response.getInt(28));
                }

                // Other out-of-order packets can elicit an ACK but must not
                // renew this lease. In particular a stale payload is not a probe.
                clock.set(300_000);
                for (byte[] stray : new byte[][] {
                        tcp(port, -2, next, ACK, 32000),
                        tcp(port, -1, next - 1, ACK, 32000),
                        tcp(port, -1, next + 1, ACK, 32000),
                        tcp(port, -1, next, FIN | ACK, 32000),
                        tcp(port, -1, next, ACK, 32000, (byte) 8)
                }) {
                    assertTrue(relay.trySend(stray));
                    assertEquals(ACK, reply(TCP, port).get(33));
                }

                long deadline = 240_000L + 2 * 60 * 60_000L;
                clock.set(deadline - 1);
                assertTrue(relay.trySend(tcp(port, -2, next, ACK, 32000)));
                assertEquals(ACK, reply(TCP, port).get(33));
                clock.set(deadline);
                relay.setReadPaused(true);
                assertEquals(RST | ACK, reply(TCP, port).get(33));
                assertEquals(-1, remote.getInputStream().read());
                await(() -> relay.tcpCount() == 0);
                assertEquals(0, failures.get());
            }
        }
    }

    @Test public void quietTcpStillCarriesDataAfterTheFormerIdleLimit() throws Exception {
        start();
        try (ServerSocket server = listener()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket remote = server.accept()) {
                remote.setSoTimeout(3000);
                int next = reply(TCP, port).getInt(24) + 1;
                assertTrue(relay.trySend(tcp(port, ISN + 1, next, ACK, 32000, (byte) 4)));
                assertEquals(4, remote.getInputStream().read());
                assertEquals(ISN + 2, reply(TCP, port).getInt(28));
                clock.set(600_001);
                // Force maintenance before the first post-idle payload.
                assertTrue(relay.trySend(tcp(port, ISN, next, ACK, 32000)));
                assertEquals(ACK, reply(TCP, port).get(33));
                remote.getOutputStream().write(99);
                assertEquals(99, reply(TCP, port).get(40));
                assertTrue(relay.trySend(tcp(port, ISN + 2, next + 1, ACK, 32000, (byte) 5)));
                assertEquals(5, remote.getInputStream().read());
                assertEquals(ISN + 3, reply(TCP, port).getInt(28));
                assertEquals(1, binder.tcp.size());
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

    @Test public void cancelledKeyDuringPauseResetsOnlyThatTcpSocket() throws Exception {
        start();
        try (ServerSocket first = listener(); ServerSocket second = listener()) {
            int port = first.getLocalPort();
            int kept = second.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket closing = first.accept()) {
                int ack = reply(TCP, port).getInt(24) + 1;
                assertTrue(relay.trySend(tcp(port, ISN + 1, ack, ACK, 32000)));
                assertTrue(relay.trySend(tcp(kept, ISN, 0, SYN, 32000)));
                try (Socket remote = second.accept()) {
                    remote.setSoTimeout(3000);
                    int next = reply(TCP, kept).getInt(24) + 1;
                    assertTrue(relay.trySend(tcp(kept, ISN + 1, next, ACK, 32000, (byte) 5)));
                    assertEquals(5, remote.getInputStream().read());
                    assertEquals(ISN + 2, reply(TCP, kept).getInt(28));

                    // Cancel just one registration, with no packet for that
                    // flow to remove it before the next interest-set change.
                    binder.tcp.get(0).close();
                    relay.setReadPaused(true);
                    assertEquals(RST | ACK, reply(TCP, port).get(33));
                    await(() -> relay.tcpCount() == 1);
                    closing.setSoTimeout(3000);
                    assertEquals(-1, closing.getInputStream().read());
                    remote.getOutputStream().write(9);
                    relay.setReadPaused(false);
                    assertEquals(9, reply(TCP, kept).get(40));
                    assertEquals(2, binder.tcp.size());
                    assertEquals(0, failures.get());
                }
            }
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

    @Test public void saturatedQueueReservesTcpSpaceAndCloseDiscardsAllQueuedPackets() throws Exception {
        // Hold the selector itself. A bind no longer prevents it draining input.
        try (DatagramSocket server = datagrams(); Gate paused = new Gate()) {
            relay = new VpnRelay(binder, packet -> paused.run(), failures::incrementAndGet, clock::get);
            int port = server.getLocalPort();
            assertTrue(relay.trySend(udp(port, PORT, new byte[] {7})));
            server.send(receive(server));
            paused.awaitEntry();
            for (int i = 0; i < VpnRelay.MAX_PACKETS - 8; i++)
                assertTrue(relay.trySend(udp(port, PORT, new byte[1472])));
            for (int i = 0; i < 8; i++)
                assertFalse(relay.trySend(udp(port, PORT + i, new byte[] {5})));
            assertEquals(248, relay.peakInbox());
            assertEquals(8, relay.inboxLimited());
            assertEquals(8, relay.inboxDrops());
            for (int i = 0; i < 8; i++)
                assertTrue(relay.trySend(tcp(45000 + i, ISN, 0, SYN, 1024)));
            assertFalse(relay.trySend(tcp(45008, ISN, 0, SYN, 1024)));
            assertFalse(relay.trySend(udp(port, PORT, new byte[] {5})));
            assertEquals(VpnRelay.MAX_PACKETS, relay.peakInbox());
            assertEquals(8, relay.inboxLimited());
            assertEquals(10, relay.inboxDrops());
            assertEquals(0, relay.capacityDrops());
            relay.close();
            relay.close();
            paused.release();
            assertTrue(relay.awaitStop(3000));
            assertEquals(1, binder.udp.size());
            assertTrue(binder.tcp.isEmpty());
            assertTrue(binder.closed());
            assertEquals(0, failures.get());
            server.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, () -> receive(server));
        }
    }

    @Test public void revokeAfterRegistrationPreventsTcpConnectAndUdpSend() throws Exception {
        binder.duringCheck = () -> {
            if (binder.tcp.stream().anyMatch(socket -> socket.getChannel().isRegistered()) ||
                    binder.udp.stream().anyMatch(socket -> socket.getChannel().isRegistered())) binder.valid = false;
        };
        try (ServerSocket tcp = listener(); DatagramSocket udp = datagrams()) {
            start();
            assertTrue(relay.trySend(tcp(tcp.getLocalPort(), ISN, 0, SYN, 1024)));
            assertTrue(relay.awaitStop(3000));
            assertFalse(binder.tcp.get(0).isConnected());
            assertTrue(binder.closed());
            assertEquals(1, failures.get());
            binder.valid = true;
            start();
            assertTrue(relay.trySend(udp(udp.getLocalPort(), PORT, new byte[] {9})));
            assertTrue(relay.awaitStop(3000));
            assertFalse(binder.udp.get(0).isConnected());
            assertTrue(binder.closed());
            assertEquals(2, failures.get());
            tcp.setSoTimeout(150);
            udp.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, tcp::accept);
            assertThrows(SocketTimeoutException.class, () -> receive(udp));
            assertTrue(replies.isEmpty());
        }
    }

    @Test public void withdrawalAtFinalDeadlineReadPreventsConnect() throws Exception {
        AtomicInteger registeredReads = new AtomicInteger();
        // First registered-clock read initializes the flow. The next one
        // checks the bind deadline immediately before connecting.
        relay = new VpnRelay(binder, replies::add, failures::incrementAndGet, () -> {
            if (!binder.tcp.isEmpty() && binder.tcp.get(0).getChannel().isRegistered() &&
                    registeredReads.incrementAndGet() == 2) binder.valid = false;
            return clock.get();
        });
        try (ServerSocket server = listener()) {
            assertTrue(relay.trySend(tcp(server.getLocalPort(), ISN, 0, SYN, 32000)));
            assertTrue(relay.awaitStop(3000));
            assertEquals(1, failures.get());
            assertFalse(binder.valid);
            assertTrue(binder.closed());
            assertTrue(replies.isEmpty());
            server.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, server::accept);
        }
    }

    @Test public void heldBindLeavesEstablishedTcpUploadAckAndDownloadLive() throws Exception {
        start();
        try (ServerSocket server = listener(); ServerSocket next = listener(); Gate gate = new Gate()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            try (Socket remote = server.accept()) {
                remote.setSoTimeout(3000);
                int ack = reply(TCP, port).getInt(24) + 1;
                assertTrue(relay.trySend(tcp(port, ISN + 1, ack, ACK, 32000)));
                binder.duringBind = gate;
                int second = next.getLocalPort();
                assertTrue(relay.trySend(tcp(second, ISN, 0, SYN, 32000)));
                gate.awaitEntry();
                assertTrue(relay.trySend(tcp(second, ISN, 0, SYN, 32000)));
                assertTrue(relay.trySend(tcp(port, ISN + 1, ack, ACK | PSH, 32000, (byte) 41)));
                assertEquals(41, remote.getInputStream().read());
                assertEquals(ISN + 2, reply(TCP, port).getInt(28));
                remote.getOutputStream().write(78);
                assertEquals(78, reply(TCP, port).get(40));
                assertFalse(binder.tcp.get(1).isConnected());
                gate.release();
                try (Socket client = next.accept()) {
                    assertTrue(client.isConnected());
                    assertEquals(SYN | ACK, reply(TCP, second).get(33));
                }
                assertEquals(2, binder.tcp.size());
                assertEquals(0, failures.get());
            }
        }
    }

    @Test public void freshUdpJoinsTailWhileOlderDatagramsDrainAndEstablishedSocketProgresses() throws Exception {
        start();
        try (DatagramSocket server = datagrams(); Gate gate = new Gate()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(udp(port, PORT + 1, new byte[] {7})));
            int livePort = receive(server).getPort();
            binder.duringBind = gate;
            assertTrue(relay.trySend(udp(port, PORT, new byte[] {0})));
            gate.awaitEntry();
            int limit = VpnRelay.MAX_BIND_DATAGRAMS;
            for (int i = 1; i <= limit; i++)
                assertTrue(relay.trySend(udp(port, PORT, new byte[] {(byte) i})));
            await(() -> relay.udpDrops() == 1);
            AtomicBoolean appended = new AtomicBoolean();
            // Inject into the inbox on the selector immediately after UDP
            // connect. All 248 old packets must precede fresh same-flow data.
            binder.duringCheck = () -> {
                if (binder.udp.get(1).isConnected() && appended.compareAndSet(false, true)) {
                    assertTrue(relay.trySend(udp(port, PORT + 1, new byte[] {8})));
                    for (int i = 0; i < 32; i++)
                        assertTrue(relay.trySend(udp(port, PORT, new byte[] {(byte) (limit + i)})));
                }
            };
            gate.release();
            int oldSocketPosition = -1;
            int expected = 0;
            for (int i = 0; i < limit + 33; i++) {
                DatagramPacket packet = receive(server);
                if (packet.getPort() == livePort) {
                    assertEquals(8, packet.getData()[0]);
                    oldSocketPosition = i;
                } else {
                    assertEquals((byte) expected++, packet.getData()[0]);
                }
            }
            assertEquals(32, oldSocketPosition);
            assertEquals(limit + 32, expected);
            assertEquals(1, relay.udpDrops());
            assertEquals(2, binder.udp.size());
            assertEquals(0, failures.get());
        }
    }

    @Test public void withdrawalWhileDrainingStopsRemainingDatagrams() throws Exception {
        start();
        try (DatagramSocket server = datagrams(); Gate gate = new Gate()) {
            int port = server.getLocalPort();
            binder.duringBind = gate;
            assertTrue(relay.trySend(udp(port, PORT, new byte[] {0})));
            gate.awaitEntry();
            for (int i = 1; i <= VpnRelay.MAX_BIND_DATAGRAMS; i++)
                assertTrue(relay.trySend(udp(port, PORT, new byte[] {(byte) i})));
            await(() -> relay.udpDrops() == 1);
            AtomicInteger checks = new AtomicInteger();
            binder.duringCheck = () -> {
                if (binder.udp.get(0).isConnected() && checks.incrementAndGet() == 40) binder.valid = false;
            };
            gate.release();
            assertTrue(relay.awaitStop(3000));
            assertTrue(binder.closed());
            assertEquals(1, failures.get());
            server.setSoTimeout(150);
            int n = 0;
            try {
                while (true) {
                    DatagramPacket packet = receive(server);
                    assertEquals((byte) n++, packet.getData()[0]);
                }
            } catch (SocketTimeoutException end) {
                assertTrue(n > 32 && n <= 40);
            }
        }
    }

    @Test public void heldBindPreservesBoundedUdpOrderAndSeparateProtocolLimits() throws Exception {
        start();
        try (DatagramSocket server = datagrams(); ServerSocket tcpServer = listener(); Gate gate = new Gate()) {
            binder.duringBind = gate;
            int port = server.getLocalPort();
            int tcpPort = tcpServer.getLocalPort();
            assertTrue(relay.trySend(udp(port, PORT, new byte[] {0})));
            gate.awaitEntry();
            for (int i = 1; i <= VpnRelay.MAX_FLOWS; i++)
                assertTrue(relay.trySend(udp(port, PORT + i, new byte[] {(byte) (i + 64)})));
            await(() -> relay.capacityDrops() == 1);
            int firstCount = VpnRelay.MAX_BIND_DATAGRAMS - VpnRelay.MAX_FLOWS + 1;
            for (int i = 1; i <= firstCount; i++)
                assertTrue(relay.trySend(udp(port, PORT, new byte[] {(byte) i})));
            await(() -> relay.udpDrops() == 1);
            assertFalse(binder.udp.get(0).isConnected());
            assertTrue(relay.trySend(tcp(tcpPort, ISN, 0, SYN, 32000)));
            gate.release();
            for (int i = 0; i < firstCount; i++)
                assertEquals((byte) i, receive(server).getData()[0]);
            for (int i = 1; i < VpnRelay.MAX_FLOWS; i++)
                assertEquals(i + 64, receive(server).getData()[0]);
            try (Socket remote = tcpServer.accept()) {
                assertTrue(remote.isConnected());
                assertEquals(SYN | ACK, reply(TCP, tcpPort).get(33));
            }
            assertEquals(VpnRelay.MAX_FLOWS, binder.udp.size());
            assertEquals(1, relay.udpDrops());
            assertEquals(0, failures.get());
        }
    }

    @Test public void closeDoesNotWaitForBindAndNoQueuedSocketOpensAfterClose() throws Exception {
        start();
        try (DatagramSocket server = datagrams(); Gate gate = new Gate()) {
            binder.duringBind = gate;
            int port = server.getLocalPort();
            assertTrue(relay.trySend(udp(port, PORT, new byte[] {7})));
            gate.awaitEntry();
            assertTrue(relay.trySend(udp(port, PORT, new byte[] {8})));
            assertTrue(relay.trySend(tcp(45000, ISN, 0, SYN, 1024)));
            relay.close();
            assertTrue(relay.awaitStop(3000));
            assertFalse(binder.udp.get(0).isConnected());
            gate.release();
            await(binder::closed);
            assertEquals(1, binder.udp.size());
            assertTrue(binder.tcp.isEmpty());
            assertTrue(replies.isEmpty());
            assertEquals(0, failures.get());
            server.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, () -> receive(server));
        }
    }

    @Test public void resetCancelsHeldBindAndReplacementCannotInheritTheOldSocket() throws Exception {
        start();
        try (ServerSocket server = listener(); DatagramSocket datagrams = datagrams(); Gate gate = new Gate()) {
            int port = server.getLocalPort();
            int udpPort = datagrams.getLocalPort();
            assertTrue(relay.trySend(udp(udpPort, PORT, new byte[] {1})));
            receive(datagrams);
            binder.duringBind = gate;
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            gate.awaitEntry();
            binder.duringBind = () -> {};
            assertTrue(relay.trySend(tcp(port, ISN, 0, RST, 32000)));
            assertTrue(relay.trySend(tcp(port, ISN + 100, 0, SYN, 32000)));
            // Same inbox, established UDP as a fence for processing the reset.
            assertTrue(relay.trySend(udp(udpPort, PORT, new byte[] {2})));
            assertEquals(2, receive(datagrams).getData()[0]);
            try (Socket client = server.accept()) {
                assertTrue(client.isConnected());
                assertEquals(ISN + 101, reply(TCP, port).getInt(28));
            }
            assertEquals(2, binder.tcp.size());
            gate.release();
            await(binder.tcp.get(0)::isClosed);
            assertFalse(binder.tcp.get(0).isConnected());
            assertEquals(0, failures.get());
        }
    }

    @Test public void differentIsnAbortsPendingSynAndRequiresAFreshAttempt() throws Exception {
        start();
        try (ServerSocket server = listener(); Gate gate = new Gate()) {
            int port = server.getLocalPort();
            binder.duringBind = gate;
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            gate.awaitEntry();
            assertTrue(relay.trySend(tcp(port, ISN + 10, 0, SYN, 32000)));
            ByteBuffer reset = reply(TCP, port);
            assertEquals(RST | ACK, reset.get(33));
            assertEquals(ISN + 1, reset.getInt(28));
            gate.release();
            await(binder::closed);
            assertFalse(binder.tcp.get(0).isConnected());
            assertTrue(relay.trySend(tcp(port, ISN + 10, 0, SYN, 32000)));
            try (Socket client = server.accept()) {
                assertTrue(client.isConnected());
                assertEquals(ISN + 11, reply(TCP, port).getInt(28));
            }
            assertEquals(2, binder.tcp.size());
            assertEquals(0, failures.get());
        }
    }

    @Test public void expiredNativeBindDoesNotBlockFreshDnsOrTcp() throws Exception {
        try (DatagramSocket dns = datagrams(); ServerSocket server = listener(); Gate gate = new Gate()) {
            startWithDns(dns);
            int port = server.getLocalPort();
            binder.duringBind = gate;
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            gate.awaitEntry();
            binder.duringBind = () -> {};
            clock.set(VpnRelay.BIND_MS);
            relay.setReadPaused(true);
            assertEquals(RST | ACK, reply(TCP, port).get(33));

            // The expired bind still owns its descriptor and has not returned.
            answer(dns, PORT, query(dns, PORT, 42));
            assertTrue(relay.trySend(tcp(port, ISN + 10, 0, SYN, 32000)));
            try (Socket remote = server.accept()) {
                assertTrue(remote.isConnected());
                assertEquals(ISN + 11, reply(TCP, port).getInt(28));
                assertFalse(binder.tcp.get(0).isClosed());
                gate.release();
                await(binder.tcp.get(0)::isClosed);
                assertFalse(binder.tcp.get(0).isConnected());
                assertEquals(0, failures.get());
            }
        }
    }

    @Test public void repeatedBindTimeoutsDoNotAccumulateQueuedJobsOrStopEstablishedTraffic() throws Exception {
        start();
        try (DatagramSocket server = datagrams(); Gate first = new Gate(); Gate second = new Gate()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(udp(port, PORT, new byte[] {1})));
            receive(server);
            for (int i = 1; i <= 6; i++) {
                if (i == 1) binder.duringBind = first;
                if (i == 2) binder.duringBind = second;
                assertTrue(relay.trySend(udp(port, PORT + i, new byte[] {2})));
                if (i == 1) first.awaitEntry();
                if (i == 2) second.awaitEntry();
                // Fence the new request with a packet on the existing socket.
                assertTrue(relay.trySend(udp(port, PORT, new byte[] {(byte) (10 + i)})));
                assertEquals(10 + i, receive(server).getData()[0]);
                clock.addAndGet(VpnRelay.BIND_MS);
                relay.setReadPaused(i % 2 == 1);
                int expired = i;
                await(() -> relay.udpDrops() == expired);
            }
            // Two native calls can remain blocked. Queued jobs must expire
            // without starting more threads or consuming the next free slot.
            assertEquals(3, binder.udp.size());
            binder.duringBind = () -> {};
            first.release();
            await(binder.udp.get(1)::isClosed);
            assertTrue(relay.trySend(udp(port, PORT + 1, new byte[] {99})));
            assertEquals(99, receive(server).getData()[0]);
            assertEquals(4, binder.udp.size());
            // A genuine bind failure still revokes the entire VPN epoch.
            binder.reject = true;
            second.release();
            assertTrue(relay.awaitStop(3000));
            assertTrue(binder.closed());
            assertEquals(1, failures.get());
        }
    }

    @Test public void expiryDiscardsPendingTcpAndAllUdpBeforeLateBindReturns() throws Exception {
        start();
        try (ServerSocket server = listener(); DatagramSocket datagrams = datagrams(); Gate gate = new Gate()) {
            int port = server.getLocalPort();
            int udpPort = datagrams.getLocalPort();
            binder.duringBind = gate;
            assertTrue(relay.trySend(tcp(port, ISN, 0, SYN, 32000)));
            gate.awaitEntry();
            // Fill the shared pool with three tuples. An unrelated, canceled
            // pending SYN provides a fence so the inbox has room for part two.
            int total = VpnRelay.MAX_BIND_DATAGRAMS + 1;
            for (int i = 0; i < total; i++) {
                if (i == 128) {
                    int other = port == 65535 ? port - 1 : port + 1;
                    assertTrue(relay.trySend(tcp(other, ISN, 0, SYN, 32000)));
                    assertTrue(relay.trySend(tcp(other, ISN + 1, 0, SYN, 32000)));
                    assertEquals(RST | ACK, reply(TCP, other).get(33));
                }
                assertTrue(relay.trySend(udp(udpPort, PORT + i % 3, new byte[] {(byte) i})));
            }
            await(() -> relay.udpDrops() == 1);
            clock.set(VpnRelay.BIND_MS);
            relay.setReadPaused(true);
            assertEquals(RST | ACK, reply(TCP, port).get(33));
            await(() -> relay.udpDrops() == total);
            gate.release();
            await(binder::closed);
            assertFalse(binder.tcp.get(0).isConnected());
            assertTrue(binder.udp.isEmpty());
            assertTrue(relay.trySend(udp(udpPort, PORT, new byte[] {99})));
            assertEquals(99, receive(datagrams).getData()[0]);
            assertEquals(0, failures.get());
        }
    }

    private void startWithDns(DatagramSocket dns) {
        relay = new VpnRelay(binder, replies::add, failures::incrementAndGet, clock::get, dns.getLocalPort());
    }

    private void fillUdp(DatagramSocket server, int count) throws IOException {
        for (int i = 0; i < count; i++) {
            assertTrue(relay.trySend(udp(server.getLocalPort(), PORT + i, new byte[] {(byte) i})));
            assertEquals(i, receive(server).getData()[0]);
        }
    }

    private DatagramPacket query(DatagramSocket dns, int clientPort, int id) throws IOException {
        byte[] question = {(byte) (id >>> 8), (byte) id, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0,
                1, 'a', 0, 0, 1, 0, 1};
        assertTrue(relay.trySend(udp(dns.getLocalPort(), clientPort, question)));
        DatagramPacket request = receive(dns);
        assertArrayEquals(question, Arrays.copyOf(request.getData(), request.getLength()));
        return request;
    }

    private void answer(DatagramSocket dns, int clientPort, DatagramPacket request) throws Exception {
        request.getData()[2] |= (byte) 0x80; // QR=1, NOERROR, no answers
        dns.send(request);
        ByteBuffer response = reply(UDP, dns.getLocalPort(), clientPort);
        assertEquals(ByteBuffer.wrap(request.getData()).getShort(), response.getShort(28));
    }

    @Test public void answeredDnsOnFreshSourcePortsDoesNotExhaustUdpSlots() throws Exception {
        try (DatagramSocket dns = datagrams()) {
            startWithDns(dns);
            for (int i = 0; i < 2 * VpnRelay.MAX_FLOWS; i++) {
                answer(dns, PORT + i, query(dns, PORT + i, i));
            }
            assertEquals(0, relay.capacityDrops());
            assertTrue(relay.udpCount() <= VpnRelay.MAX_FLOWS);
            assertEquals(2 * VpnRelay.MAX_FLOWS, binder.udp.size());
            clock.set(UdpFlow.ANSWERED_DNS_MS + 1);
            relay.setReadPaused(true);
            await(() -> relay.udpCount() == 0);
            assertTrue(binder.closed());
        }
    }

    @Test public void saturatedUdpTableAllowsOnlyBoundedExtraDnsQueries() throws Exception {
        try (DatagramSocket dns = datagrams(); DatagramSocket server = datagrams()) {
            startWithDns(dns);
            fillUdp(server, VpnRelay.MAX_FLOWS);
            assertTrue(relay.trySend(udp(dns.getLocalPort(), PORT + 100, new byte[] {1})));
            await(() -> relay.capacityDrops() == 1);
            DatagramPacket first = query(dns, PORT, 10);
            for (int i = 1; i < VpnRelay.DNS_RESERVE; i++) query(dns, PORT + i, 10 + i);
            assertEquals(VpnRelay.MAX_FLOWS + VpnRelay.DNS_RESERVE, relay.udpCount());
            int next = PORT + VpnRelay.DNS_RESERVE;
            assertTrue(relay.trySend(udp(dns.getLocalPort(), next,
                    Arrays.copyOf(first.getData(), first.getLength()))));
            await(() -> relay.capacityDrops() == 2);
            answer(dns, PORT, first);
            answer(dns, next, query(dns, next, 99));
            assertEquals(VpnRelay.MAX_FLOWS + VpnRelay.DNS_RESERVE, relay.udpCount());
            assertEquals(2, relay.capacityDrops());
            assertTrue(binder.udp.get(VpnRelay.MAX_FLOWS).isClosed());
            assertFalse(binder.udp.get(0).isClosed());
        }
    }

    @Test public void ordinaryUdpCanReclaimCompletedDnsBurstIncludingReserve() throws Exception {
        try (DatagramSocket dns = datagrams(); DatagramSocket server = datagrams()) {
            startWithDns(dns);
            fillUdp(server, VpnRelay.MAX_FLOWS - 1);
            DatagramPacket[] burst = new DatagramPacket[VpnRelay.DNS_RESERVE + 1];
            for (int i = 0; i < burst.length; i++) burst[i] = query(dns, PORT + i, i);
            for (int i = 0; i < burst.length; i++) answer(dns, PORT + i, burst[i]);
            assertEquals(VpnRelay.MAX_FLOWS + VpnRelay.DNS_RESERVE, relay.udpCount());
            assertTrue(relay.trySend(udp(server.getLocalPort(), PORT + 100, new byte[] {9})));
            assertEquals(9, receive(server).getData()[0]);
            assertEquals(VpnRelay.MAX_FLOWS, relay.udpCount());
            assertEquals(0, relay.capacityDrops());
            assertFalse(binder.udp.get(0).isClosed());
        }
    }

    @Test public void dnsFlowKeepsAllOutstandingIdsUntilTheirResponsesArrive() throws Exception {
        try (DatagramSocket dns = datagrams(); DatagramSocket server = datagrams()) {
            startWithDns(dns);
            DatagramPacket first = query(dns, PORT, 41);
            DatagramPacket second = query(dns, PORT, 42);
            assertEquals(first.getSocketAddress(), second.getSocketAddress());
            answer(dns, PORT, second);
            answer(dns, PORT, second); // A duplicate response does not complete the first query.
            clock.set(UdpFlow.ANSWERED_DNS_MS + 1);
            assertTrue(relay.trySend(udp(server.getLocalPort(), PORT, new byte[] {9})));
            assertEquals(9, receive(server).getData()[0]);
            assertFalse(binder.udp.get(0).isClosed());
            answer(dns, PORT, first);
            clock.addAndGet(UdpFlow.ANSWERED_DNS_MS + 1);
            relay.setReadPaused(true);
            await(() -> relay.udpCount() == 1);
            assertTrue(binder.udp.get(0).isClosed());
            assertFalse(binder.udp.get(1).isClosed());
        }
    }

    @Test public void mixedTrafficAndDnsTrackerOverflowKeepOrdinaryUdpTimeout() throws Exception {
        try (DatagramSocket dns = datagrams()) {
            startWithDns(dns);
            answer(dns, PORT, query(dns, PORT, 0));
            assertTrue(relay.trySend(udp(dns.getLocalPort(), PORT, new byte[] {7})));
            assertEquals(7, receive(dns).getData()[0]);

            DatagramPacket[] burst = new DatagramPacket[UdpFlow.MAX_DNS_IDS + 1];
            for (int i = 0; i < burst.length; i++) burst[i] = query(dns, PORT + 1, i);
            for (DatagramPacket request : burst) answer(dns, PORT + 1, request);
            clock.set(UdpFlow.ANSWERED_DNS_MS + 1);
            query(dns, PORT + 2, 0); // Wait for the selector to process the clock jump.
            assertEquals(3, relay.udpCount());
            clock.set(UdpFlow.TIMEOUT_MS);
            relay.setReadPaused(true);
            await(() -> relay.udpCount() == 1);
            assertFalse(binder.udp.get(2).isClosed());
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
            relay.setReadPaused(true); // Real select() cannot observe a fake clock jump.
            await(binder::closed);
            await(() -> relay.udpCount() == 0);
            server.setSoTimeout(3000);
            assertTrue(relay.trySend(udp(port, PORT + 100, new byte[] {3})));
            assertEquals(3, receive(server).getData()[0]);
            assertEquals(VpnRelay.MAX_FLOWS + 1, binder.udp.size());
            assertEquals(0, failures.get());
        }
    }

    @Test public void udpPressureRechecksExpiryAfterSlowBindWithinOneBatch() throws Exception {
        start();
        try (DatagramSocket server = datagrams()) {
            int port = server.getLocalPort();
            assertTrue(relay.trySend(udp(port, PORT, new byte[] {0})));
            DatagramPacket first = receive(server);
            for (int i = 1; i < VpnRelay.MAX_FLOWS - 1; i++) {
                assertTrue(relay.trySend(udp(port, PORT + i, new byte[] {(byte) i})));
                assertEquals(i, receive(server).getData()[0]);
            }
            // The last send must have recorded its timestamp before the jump.
            server.send(first);
            assertEquals(0, reply(UDP, port).get(28));
            // A valid late response refreshes just this socket. Waiting for the
            // read also ensures the following two sends share a fresh batch.
            clock.set(90_000);
            server.send(first);
            assertEquals(0, reply(UDP, port).get(28));
            int firstPort = first.getPort();
            clock.set(UdpFlow.TIMEOUT_MS - 1);
            binder.duringBind = () -> {
                if (binder.udp.size() == VpnRelay.MAX_FLOWS) {
                    // The original sockets expire as the last slot is bound.
                    clock.set(UdpFlow.TIMEOUT_MS);
                    assertTrue(relay.trySend(udp(port, PORT + 101, new byte[] {101})));
                }
            };
            assertTrue(relay.trySend(udp(port, PORT + 100, new byte[] {100})));
            assertEquals(100, receive(server).getData()[0]);
            await(() -> relay.capacityDrops() != 0 || binder.udp.size() > VpnRelay.MAX_FLOWS);
            assertEquals(0, relay.capacityDrops());
            assertEquals(101, receive(server).getData()[0]);
            assertEquals(3, relay.udpCount());
            assertTrue(relay.trySend(udp(port, PORT, new byte[] {2})));
            assertEquals(firstPort, receive(server).getPort());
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
