/*
 * Copyright (C) 2017 Genymobile
 * SPDX-License-Identifier: Apache-2.0
 * Modified by WGNI. Adapted TCPConnection for a bounded nonblocking TUN
 * path, including retransmission, half-close and VPN epoch checks.
 */
package io.github.gys0821.wgni.relay;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.security.SecureRandom;
import java.util.ArrayDeque;

import static io.github.gys0821.wgni.relay.Ipv4.*;

final class TcpFlow extends Flow {
    static final long CONNECT_MS = 15_000;
    static final long IDLE_MS = 300_000;
    private static final int WINDOW = 32_768;
    private static final int MAX_SEGMENTS = 64;
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final class Sent {
        final int end;
        final byte[] packet;

        Sent(int end, byte[] packet) {
            this.end = end;
            this.packet = packet;
        }
    }

    private final SocketChannel channel;
    private final StreamBuffer upload = new StreamBuffer(WINDOW);
    private final ArrayDeque<Sent> unacked = new ArrayDeque<>();
    private final int syn;
    private final int mss;
    private int receiveNext; // client bytes actually written to the remote socket
    private int sendNext = RANDOM.nextInt();
    private int acknowledged = sendNext;
    private int peerWindow;
    private boolean initiated;
    private boolean established;
    private boolean pendingFin;
    private boolean uploadEnded;
    private boolean downloadEnded;
    private long retryAt;
    private int retries;

    TcpFlow(VpnRelay relay, SelectionKey selection, Ipv4 first) {
        super(relay, selection, first.key);
        channel = (SocketChannel) selection.channel();
        syn = first.seq;
        receiveNext = syn + 1;
        peerWindow = first.window;
        mss = first.peerMss();
    }

    @Override void input(Ipv4 packet) throws IOException {
        if (!initiated) {
            initiated = true;
            relay.checkValid();
            boolean connected = channel.connect(key.address());
            relay.checkValid();
            if (connected) send(SYN | ACK, null);
            interests();
            return;
        }
        if ((packet.flags & RST) != 0) {
            close();
            return;
        }
        if ((packet.flags & SYN) != 0) {
            // A different ISN cannot inherit an old destination socket.
            if (packet.seq != syn) aborted();
            else if (!established && !unacked.isEmpty()) relay.emit(unacked.getFirst().packet.clone());
            return;
        }
        if (!channel.isConnected() || (packet.flags & ACK) == 0) return;
        if (packet.seq != receiveNext + upload.size()) {
            if (established) ack();
            return;
        }
        // Bounded windows keep signed differences unambiguous through 32-bit wrap.
        if (packet.ack - sendNext > 0 || packet.ack - acknowledged < 0) return;
        if (!established && packet.ack != sendNext) return;
        established = true;
        activeAt = relay.now();
        peerWindow = packet.window;
        if (packet.ack != acknowledged) {
            acknowledged = packet.ack;
            while (!unacked.isEmpty() && acknowledged - unacked.getFirst().end >= 0) unacked.removeFirst();
            retries = 0;
            retryAt = activeAt + 1_000;
        }

        // The final handshake ACK can carry data. Never ACK queued bytes
        // before the destination socket has accepted them.
        if (packet.payload.hasRemaining() || (packet.flags & FIN) != 0) {
            if (uploadEnded || pendingFin || packet.payload.remaining() > upload.remaining()) {
                ack();
            } else {
                upload.readFrom(packet.payload);
                pendingFin = (packet.flags & FIN) != 0;
                if (pendingFin && upload.isEmpty()) finishUpload();
            }
        }
        interests();
    }

    @Override void ready(int operations, ByteBuffer data) throws IOException {
        if ((operations & SelectionKey.OP_CONNECT) != 0) {
            relay.checkValid();
            boolean connected = channel.finishConnect();
            relay.checkValid();
            if (connected) send(SYN | ACK, null);
        }
        if ((operations & SelectionKey.OP_WRITE) != 0) {
            relay.checkValid();
            int written = upload.writeTo(channel);
            if (written > 0) {
                activeAt = relay.now();
                receiveNext += written;
                if (pendingFin && upload.isEmpty()) finishUpload();
                else ack();
            }
        }
        if ((operations & SelectionKey.OP_READ) != 0) {
            data.clear().limit(Math.min(remainingWindow(), mss));
            int count = channel.read(data);
            if (count < 0) {
                downloadEnded = true;
                send(ACK | FIN, null);
            } else if (count > 0) {
                activeAt = relay.now();
                send(ACK | PSH, data.flip());
            }
        }
        interests();
    }

    private void finishUpload() throws IOException {
        relay.checkValid();
        channel.shutdownOutput();
        receiveNext++;
        pendingFin = false;
        uploadEnded = true;
        ack();
    }

    private void ack() {
        relay.emit(key.tcp(sendNext, receiveNext, ACK, upload.remaining(), null));
    }

    private void send(int flags, ByteBuffer payload) {
        int size = payload != null ? payload.remaining() : 1; // SYN and FIN each consume one
        byte[] packet = key.tcp(sendNext, receiveNext, flags, upload.remaining(), payload);
        sendNext += size;
        if (unacked.isEmpty()) retryAt = relay.now() + 1_000;
        unacked.addLast(new Sent(sendNext, packet));
        relay.emit(packet.clone());
    }

    private int remainingWindow() {
        return Math.min(WINDOW, peerWindow) - (sendNext - acknowledged);
    }

    private void interests() {
        if (uploadEnded && downloadEnded && unacked.isEmpty()) {
            close();
            return;
        }
        int ops = channel.isConnectionPending() ? SelectionKey.OP_CONNECT : 0;
        if (established && !downloadEnded && remainingWindow() > 0 && unacked.size() < MAX_SEGMENTS)
            ops |= SelectionKey.OP_READ;
        if (!upload.isEmpty()) ops |= SelectionKey.OP_WRITE;
        selection.interestOps(ops);
    }

    @Override void aborted() {
        close();
        relay.emit(key.tcp(sendNext, receiveNext, RST | ACK, 0, null));
    }

    @Override void maintain(long now) {
        if (now - activeAt >= (established ? IDLE_MS : CONNECT_MS)) {
            aborted();
        } else if (!unacked.isEmpty() && now >= retryAt) {
            if (retries >= 5) {
                aborted();
                return;
            }
            retryAt = now + (1_000L << Math.min(3, ++retries));
            relay.emit(unacked.getFirst().packet.clone());
        }
    }
}
