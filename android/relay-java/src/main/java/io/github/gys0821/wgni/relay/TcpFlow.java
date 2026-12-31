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
    private static final int DUP_ACKS = 3;
    private static final long AWARE_MIN_RTO_MS = 200;
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final class Sent {
        final int end;
        final int bytes;
        final long sentAt;
        final byte[] packet;
        VpnRelay.Handoff handoff;
        boolean repeated;

        Sent(int end, int bytes, long sentAt, byte[] packet) {
            this.end = end;
            this.bytes = bytes;
            this.sentAt = sentAt;
            this.packet = packet;
        }
    }

    private final SocketChannel channel;
    // Connecting, download-only and half-closed sockets need no upload buffer.
    private StreamBuffer upload;
    private final ArrayDeque<Sent> unacked = new ArrayDeque<>();
    private final AwareWindow window = new AwareWindow();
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
    private long persistAt;
    private long persistDelay;
    private int retries;
    private long rto = 1_000;
    private long smoothed;
    private long variation;
    private int duplicates;
    private boolean recovering;
    private boolean fastRecovery;
    private int recoveryEnd;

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
        int previousWindow = peerWindow;
        peerWindow = packet.window;
        if (packet.ack != acknowledged) {
            progress(packet.ack);
        } else if (relay.aware()) {
            // A window update, upload or probe isn't evidence of a hole.
            // Require enough later data to account for all three duplicates.
            if (!recovering && packet.flags == ACK && !packet.payload.hasRemaining()
                    && peerWindow > 0 && peerWindow == previousWindow
                    && unacked.size() - (downloadEnded ? 1 : 0) > DUP_ACKS) {
                if (++duplicates == DUP_ACKS) {
                    beginRecovery(true);
                    retryAt = activeAt + rto;
                    transmit(unacked.getFirst(), true);
                }
            } else duplicates = 0;
        }

        if (relay.aware()) {
            if (peerWindow > 0 || (downloadEnded && unacked.isEmpty())) {
                if (persistDelay != 0) retries = 0;
                persistDelay = 0;
            } else if (!unacked.isEmpty()) {
                startPersist(activeAt);
            }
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

    private void beginRecovery(boolean fast) {
        // Snapshot the flight once. Retries and partial ACKs may not start
        // another round of fast retransmits or repeatedly cut the window.
        duplicates = 0;
        recovering = true;
        fastRecovery = fast;
        recoveryEnd = sendNext;
        window.loss();
    }

    private void progress(int ack) {
        acknowledged = ack;
        duplicates = 0;
        Sent last = null;
        int data = 0;
        while (!unacked.isEmpty() && acknowledged - unacked.getFirst().end >= 0) {
            last = unacked.removeFirst();
            data += last.bytes;
            if (last.handoff != null) last.handoff.cancel();
        }
        // Karn's rule also covers a cumulative ACK spanning a retransmission.
        // Aware measures the local ACK path, including both IPC queues.
        if (last != null && !recovering && !last.repeated && retries == 0) {
            if (last.handoff != null) sampleRtt(last.handoff.writtenAt());
            else if (relay.aware()) sampleRtt(last.sentAt);
        }
        retries = 0;
        retryAt = activeAt + rto;
        if (!relay.aware()) return;
        // The last outstanding byte can be ACKed with the window still
        // closed. Only new socket readiness should restart probes then.
        if (unacked.isEmpty()) persistDelay = 0;
        if (!recovering) {
            // Credit only complete, newly retired payload. No SYN, FIN,
            // duplicate or artificially subdivided ACK can add credit.
            if (data > 0) window.acknowledged(data);
        } else if (acknowledged - recoveryEnd >= 0) {
            recovering = false;
        } else if (fastRecovery && last != null && last.end == acknowledged && peerWindow > 0) {
            // A partial cumulative ACK exposes another hole. Repair at most
            // one new segment per retired head, only in the original flight.
            Sent next = unacked.getFirst();
            if (next.bytes > 0 && !next.repeated) transmit(next, true);
        }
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
        if ((operations & SelectionKey.OP_READ) != 0 && watchZeroWindow()) {
            // Readiness means data or EOF is waiting. Leave it on the socket
            // and disarm OP_READ until the peer advertises room again.
            startPersist(relay.now());
        } else if ((operations & SelectionKey.OP_READ) != 0 && !relay.readPaused() && remainingWindow() > 0) {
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
        long now = relay.now();
        if (unacked.isEmpty()) retryAt = now + rto;
        Sent segment = new Sent(sendNext, payload == null ? 0 : size, now, packet);
        unacked.addLast(segment);
        transmit(segment, false);
    }

    private void transmit(Sent segment, boolean repeat) {
        segment.repeated |= repeat;
        segment.handoff = relay.handoff(selection);
        // A bidirectional transfer can advance the upload by more than
        // one receive window during loss recovery. Replaying the old ACK
        // can then invalidate the entire segment (RFC 5961 section 5.2).
        // emitTcp hands off a clone, so the selector still owns this copy.
        if (repeat && established) key.refreshAck(segment.packet, receiveNext, uploadWindow());
        relay.emitTcp(segment.packet, segment.handoff, repeat);
    }

    // Bluetooth measures only completed writes and retains its one-second floor.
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
        long floor = relay.aware() ? AWARE_MIN_RTO_MS : 1_000;
        rto = Math.max(floor, Math.min(4_000, smoothed + 4 * variation));
    }

    private long delay() {
        return Math.min(8_000, rto << retries);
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
        int limit = relay.downloadWindow();
        if (relay.aware() && limit > 0) limit = window.limit(limit);
        return Math.min(limit, peerWindow) - (sendNext - acknowledged);
    }

    private boolean watchZeroWindow() {
        return peerWindow == 0 && relay.aware() && persistDelay == 0 && relay.downloadWindow() > 0;
    }

    private void startPersist(long now) {
        if (persistDelay != 0) return; // Repeated zero-window ACKs must not restart the timer.
        persistDelay = Math.max(1_000, rto);
        persistAt = now + persistDelay;
    }

    void interests() {
        if (uploadEnded && downloadEnded && unacked.isEmpty()) {
            close();
            return;
        }
        int ops = channel.isConnectionPending() ? SelectionKey.OP_CONNECT : 0;
        if (established && !downloadEnded && (remainingWindow() > 0 || watchZeroWindow())
                && unacked.size() < MAX_SEGMENTS)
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
        if (persistDelay != 0) return Math.min(expiry, persistAt);
        return unacked.isEmpty() ? expiry : Math.min(expiry, nextRetry());
    }

    @Override void maintain(long now) {
        if (now - activeAt >= (established ? IDLE_MS : CONNECT_MS)) {
            aborted();
        } else if (persistDelay != 0) {
            // A window update can be lost even when all data was ACKed.
            // Probe just before SND.UNA without consuming bytes, spending
            // the data retry budget, or extending the idle lease ourselves.
            if (now < persistAt) return;
            relay.emit(key.tcp(acknowledged - 1, receiveNext, ACK, uploadWindow(), null));
            persistDelay = Math.min(60_000, persistDelay * 2);
            persistAt = now + persistDelay;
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
            if (relay.aware() && first.bytes > 0) {
                // A paused queue may still hold the original. Give it until
                // the second minimum-RTO deadline (200 + 400 ms), measured
                // from the original send. A stuck pause cannot renew this.
                long drainBy = first.sentAt + 3 * AWARE_MIN_RTO_MS;
                if (!first.repeated && now < drainBy && relay.readPaused()) {
                    retryAt = drainBy;
                    return;
                }
                // A delayed batch of in-order ACKs can follow a radio stall.
                // A timeout alone is no evidence of additional holes.
                if (!recovering) beginRecovery(false);
                else fastRecovery = false;
            }
            retries++;
            retryAt = now + delay();
            transmit(first, true);
        }
    }
}
