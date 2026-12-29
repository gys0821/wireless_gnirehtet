/*
 * Copyright (C) 2017 Genymobile
 * SPDX-License-Identifier: Apache-2.0
 * Modified by WGNI. Adapted TCPConnection for a bounded nonblocking TUN
 * path, including retransmission, half-close and VPN epoch checks.
 */
package io.github.gys0821.wgni.relay;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.security.SecureRandom;
import java.util.ArrayDeque;

import static io.github.gys0821.wgni.relay.Ipv4.*;

final class TcpFlow extends Flow {
    static final long CONNECT_MS = 15_000;
    // Expire before B's route binding so the client can receive the final RST.
    static final long IDLE_MS = 2 * 60 * 60_000L;
    private static final int UPLOAD_WINDOW = 32_768;
    private static final int MAX_SEGMENTS = 64;
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final class Sent {
        final int end;
        final byte[] packet;
        VpnRelay.Handoff handoff;
        boolean repeated;

        Sent(int end, byte[] packet) {
            this.end = end;
            this.packet = packet;
        }
    }

    private final SocketChannel channel;
    // Connecting, download-only and half-closed sockets need no upload buffer.
    private StreamBuffer upload;
    private final ArrayDeque<Sent> unacked = new ArrayDeque<>();
    private final int syn;
    private final int mss;
    private int receiveNext; // client bytes actually written to the remote socket
    private int sendNext = RANDOM.nextInt();
    private int acknowledged = sendNext;
    private int peerWindow;
    private boolean established;
    private boolean pendingFin;
    private boolean uploadEnded;
    private boolean downloadEnded;
    private long retryAt;
    private int retries;
    private long rto = 1_000;
    private long smoothed;
    private long variation;

    TcpFlow(VpnRelay relay, SelectionKey selection, Ipv4 first) {
        super(relay, selection, first.key);
        channel = (SocketChannel) selection.channel();
        syn = first.seq;
        receiveNext = syn + 1;
        peerWindow = first.window;
        mss = first.peerMss();
    }

    void connect(long deadline) throws IOException {
        InetSocketAddress destination = key.address();
        relay.checkConnect(deadline);
        boolean connected = channel.connect(destination);
        relay.checkValid();
        if (connected) send(SYN | ACK, null);
        interests();
    }

    @Override void input(Ipv4 packet) throws IOException {
        if ((packet.flags & RST) != 0) {
            close();
            return;
        }
        if ((packet.flags & SYN) != 0) {
            // A different ISN cannot inherit an old destination socket.
            if (packet.seq != syn) aborted();
            else if (!established && !unacked.isEmpty()) {
                Sent first = unacked.getFirst();
                // A repeated SYN cannot pull a second copy into a stalled
                // RFCOMM queue. Keep the pre-existing Aware fast response.
                if (first.handoff == null || !first.handoff.pending()) transmit(first, true);
            }
            return;
        }
        if (!channel.isConnected() || (packet.flags & ACK) == 0) return;
        if (packet.seq != receiveNext + queuedUpload()) {
            if (established) {
                // An idle peer probes at SND.NXT - 1 without consuming sequence
                // space. Other stray ACKs and retransmits must not extend the lease.
                if (packet.flags == ACK && !packet.payload.hasRemaining() &&
                        packet.seq == receiveNext - 1 && packet.ack == sendNext &&
                        unacked.isEmpty() && queuedUpload() == 0 &&
                        !pendingFin && !uploadEnded && !downloadEnded) activeAt = relay.now();
                ack();
            }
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
            Sent last = null;
            while (!unacked.isEmpty() && acknowledged - unacked.getFirst().end >= 0) {
                last = unacked.removeFirst();
                if (last.handoff != null) last.handoff.cancel();
            }
            if (last != null && last.handoff != null && !last.repeated && retries == 0)
                sampleRtt(last.handoff.writtenAt());
            retries = 0;
            retryAt = activeAt + rto;
        }

        // The final handshake ACK can carry data. Never ACK queued bytes
        // before the destination socket has accepted them.
        if (packet.payload.hasRemaining() || (packet.flags & FIN) != 0) {
            if (uploadEnded || pendingFin || packet.payload.remaining() > uploadWindow()) {
                ack();
            } else {
                if (packet.payload.hasRemaining()) {
                    if (upload == null) upload = new StreamBuffer(UPLOAD_WINDOW);
                    upload.readFrom(packet.payload);
                }
                pendingFin = (packet.flags & FIN) != 0;
                if (pendingFin && queuedUpload() == 0) finishUpload();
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
        // A reply earlier in this selected set (even the ACK above) can
        // trigger backpressure before the next interest-set refresh.
        if ((operations & SelectionKey.OP_READ) != 0 && !relay.readPaused() && remainingWindow() > 0) {
            relay.checkValid();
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
        upload = null;
        ack();
    }

    private int queuedUpload() {
        return upload == null ? 0 : upload.size();
    }

    private int uploadWindow() {
        return UPLOAD_WINDOW - queuedUpload();
    }

    private void ack() {
        relay.emit(key.tcp(sendNext, receiveNext, ACK, uploadWindow(), null));
    }

    private void send(int flags, ByteBuffer payload) {
        int size = payload != null ? payload.remaining() : 1; // SYN and FIN each consume one
        byte[] packet = key.tcp(sendNext, receiveNext, flags, uploadWindow(), payload);
        sendNext += size;
        if (unacked.isEmpty()) retryAt = relay.now() + rto;
        Sent segment = new Sent(sendNext, packet);
        unacked.addLast(segment);
        transmit(segment, false);
    }

    private void transmit(Sent segment, boolean repeat) {
        segment.repeated |= repeat;
        segment.handoff = relay.handoff(selection);
        relay.emitTcp(segment.packet, segment.handoff, repeat);
    }

    // Sample only unambiguous acknowledgments after the local write.
    // Keep the original one-second minimum and bounded retry backoff.
    private void sampleRtt(long writtenAt) {
        if (writtenAt == VpnRelay.PENDING || writtenAt == VpnRelay.DROPPED) return;
        long sample = Math.max(1, activeAt - writtenAt);
        if (smoothed == 0) {
            smoothed = sample;
            variation = sample / 2;
        } else {
            variation = (3 * variation + Math.abs(smoothed - sample)) / 4;
            smoothed = (7 * smoothed + sample) / 8;
        }
        rto = Math.max(1_000, Math.min(4_000, smoothed + 4 * variation));
    }

    private long delay() {
        return Math.min(8_000, rto << Math.min(3, retries));
    }

    private long nextRetry() {
        VpnRelay.Handoff handoff = unacked.getFirst().handoff;
        if (handoff == null) return retryAt;
        long writtenAt = handoff.writtenAt();
        if (writtenAt == VpnRelay.PENDING) return Math.min(handoff.expires(), retryAt);
        if (writtenAt == VpnRelay.DROPPED) return retryAt;
        return Math.max(retryAt, writtenAt + delay());
    }

    private int remainingWindow() {
        return Math.min(relay.downloadWindow(), peerWindow) - (sendNext - acknowledged);
    }

    void interests() {
        if (uploadEnded && downloadEnded && unacked.isEmpty()) {
            close();
            return;
        }
        int ops = channel.isConnectionPending() ? SelectionKey.OP_CONNECT : 0;
        if (established && !downloadEnded && remainingWindow() > 0 && unacked.size() < MAX_SEGMENTS)
            ops |= SelectionKey.OP_READ;
        if (queuedUpload() != 0) ops |= SelectionKey.OP_WRITE;
        selection.interestOps(ops);
    }

    @Override void close() {
        super.close();
        for (Sent segment : unacked) {
            if (segment.handoff != null) segment.handoff.cancel();
        }
    }

    @Override void aborted() {
        close();
        relay.emit(key.tcp(sendNext, receiveNext, RST | ACK, 0, null));
    }

    @Override long deadline() {
        long expiry = activeAt + (established ? IDLE_MS : CONNECT_MS);
        return unacked.isEmpty() ? expiry : Math.min(expiry, nextRetry());
    }

    @Override void maintain(long now) {
        if (now - activeAt >= (established ? IDLE_MS : CONNECT_MS)) {
            aborted();
        } else if (!unacked.isEmpty() && now >= nextRetry()) {
            Sent first = unacked.getFirst();
            VpnRelay.Handoff handoff = first.handoff;
            if (handoff != null && handoff.pending()) {
                // Recheck at most once a second. A stuck writer cannot retain
                // a socket indefinitely. Closing invalidates all its tickets.
                if (now >= handoff.expires()) aborted();
                else retryAt = now + 1_000;
                return;
            }
            // A local completion racing this sweep can postpone a timeout.
            if (now < nextRetry()) return;
            if (retries >= 5) {
                aborted();
                return;
            }
            retries++;
            retryAt = now + delay();
            transmit(first, true);
        }
    }
}
