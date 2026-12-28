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
    private static final int MAX_PENDING = 16;
    private static final int MAX_PAYLOAD = Ipv4.MTU - 28;
    private final DatagramChannel channel;
    private ArrayDeque<ByteBuffer> pending;

    UdpFlow(VpnRelay relay, SelectionKey selection, Ipv4.Key key, long deadline) throws IOException {
        super(relay, selection, key);
        channel = (DatagramChannel) selection.channel();
        InetSocketAddress destination = key.address();
        relay.checkConnect(deadline);
        channel.connect(destination);
        relay.checkValid();
        selection.interestOps(SelectionKey.OP_READ);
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
        channel.write(payload);
        if (payload.hasRemaining()) return false;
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
                    relay.emit(key.udp(data.flip()));
                }
            }
        }
    }

    @Override long deadline() {
        return activeAt + TIMEOUT_MS;
    }

    @Override void maintain(long now) {
        if (now - activeAt >= TIMEOUT_MS) close();
    }
}
