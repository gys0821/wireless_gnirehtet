/*
 * Copyright (C) 2017 Genymobile
 * SPDX-License-Identifier: Apache-2.0
 * Modified by WGNI. Connected UDP with bounded, whole datagrams per flow.
 */
package io.github.gys0821.wgni.relay;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.util.ArrayDeque;

final class UdpFlow extends Flow {
    static final long TIMEOUT_MS = 120_000;
    static final long ANSWERED_DNS_MS = 5_000;
    static final int MAX_DNS_IDS = 16;
    private static final int MAX_PENDING = 16;
    private static final int MAX_PAYLOAD = Ipv4.MTU - 28;
    private final DatagramChannel channel;
    private ArrayDeque<ByteBuffer> pending;

    // Only the selector accesses these. Null means ordinary UDP semantics.
    private short[] dnsIds;
    private int outstanding;
    private boolean answered;

    UdpFlow(VpnRelay relay, SelectionKey selection, Ipv4.Key key, long deadline, boolean dnsPort)
            throws IOException {
        super(relay, selection, key);
        if (dnsPort) dnsIds = new short[MAX_DNS_IDS];
        channel = (DatagramChannel) selection.channel();
        InetSocketAddress destination = key.address();
        relay.checkConnect(deadline);
        channel.connect(destination);
        relay.checkValid();
        selection.interestOps(SelectionKey.OP_READ);
    }

    // Recognize standard queries with one question. A root question is at
    // least five bytes after the DNS header (name, QTYPE and QCLASS).
    static int dnsQueryId(ByteBuffer data) {
        int offset = data.position();
        if (data.remaining() < 17 || (data.get(offset + 2) & 0xf8) != 0
                || data.getShort(offset + 4) != 1) return -1;
        return data.getShort(offset) & 0xffff;
    }

    private void sentQuery(int queryId) {
        answered = false;
        if (queryId < 0) {
            dnsIds = null;
            return;
        }
        short id = (short) queryId;
        for (int i = 0; i < outstanding; i++) {
            if (dnsIds[i] == id) return; // Retransmission.
        }
        // Fall back to the normal timeout rather than forget an in-flight ID.
        if (outstanding == dnsIds.length) dnsIds = null;
        else dnsIds[outstanding++] = id;
    }

    private void receivedAnswer(ByteBuffer data) {
        if (data.remaining() < 12 || (data.get(2) & 0xf8) != 0x80) return;
        short id = data.getShort(0);
        for (int i = 0; i < outstanding; i++) {
            if (dnsIds[i] == id) {
                dnsIds[i] = dnsIds[--outstanding];
                answered = outstanding == 0;
                return;
            }
        }
    }

    boolean answeredDns() {
        return answered && pending == null;
    }

    @Override void input(Ipv4 packet) throws IOException {
        // Most datagrams are accepted immediately. Only a blocked socket
        // needs queue storage or a change to its selector interests.
        if (pending == null) {
            if (write(packet.payload)) return;
            pending = new ArrayDeque<>(MAX_PENDING);
            selection.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
        } else if (pending.size() == MAX_PENDING) {
            relay.droppedDatagram();
            return;
        }
        pending.addLast(packet.payload);
    }

    private boolean write(ByteBuffer payload) throws IOException {
        relay.checkValid();
        int queryId = dnsIds == null ? -1 : dnsQueryId(payload);
        channel.write(payload);
        if (payload.hasRemaining()) return false;
        if (dnsIds != null) sentQuery(queryId);
        activeAt = relay.now();
        return true;
    }

    @Override void ready(int operations, ByteBuffer data) throws IOException {
        if ((operations & SelectionKey.OP_WRITE) != 0 && write(pending.getFirst())) {
            pending.removeFirst();
            if (pending.isEmpty()) {
                pending = null;
                selection.interestOps(SelectionKey.OP_READ);
            }
        }
        if ((operations & SelectionKey.OP_READ) != 0) {
            // One spare byte distinguishes over-MTU datagrams from exact fits.
            data.clear().limit(MAX_PAYLOAD + 1);
            if (channel.receive(data) != null) {
                if (data.position() > MAX_PAYLOAD) relay.droppedDatagram();
                else {
                    activeAt = relay.now();
                    data.flip();
                    if (dnsIds != null) receivedAnswer(data);
                    relay.emit(key.udp(data));
                }
            }
        }
    }

    @Override long deadline() {
        return activeAt + (answeredDns() ? ANSWERED_DNS_MS : TIMEOUT_MS);
    }

    @Override void maintain(long now) {
        if (now >= deadline()) close();
    }
}
