/*
 * Copyright (C) 2017 Genymobile
 * SPDX-License-Identifier: Apache-2.0
 * Modified by WGNI. Connected UDP with bounded, whole datagrams per flow.
 */
package io.github.gys0821.wgni.relay;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.util.ArrayDeque;

final class UdpFlow extends Flow {
    static final long TIMEOUT_MS = 120_000;
    private static final int MAX_PENDING = 16;
    private static final int MAX_PAYLOAD = Ipv4.MTU - 28;
    private final DatagramChannel channel;
    private final ArrayDeque<ByteBuffer> pending = new ArrayDeque<>();

    UdpFlow(VpnRelay relay, SelectionKey selection, Ipv4.Key key) throws IOException {
        super(relay, selection, key);
        channel = (DatagramChannel) selection.channel();
        relay.checkValid();
        channel.connect(key.address());
        relay.checkValid();
        selection.interestOps(SelectionKey.OP_READ);
    }

    @Override void input(Ipv4 packet) throws IOException {
        if (pending.size() == MAX_PENDING) return;
        pending.addLast(packet.payload);
        if (pending.size() == 1) flush();
    }

    private void flush() throws IOException {
        ByteBuffer payload = pending.getFirst();
        relay.checkValid();
        channel.write(payload);
        if (!payload.hasRemaining()) {
            pending.removeFirst();
            activeAt = relay.now();
        }
        selection.interestOps(SelectionKey.OP_READ | (pending.isEmpty() ? 0 : SelectionKey.OP_WRITE));
    }

    @Override void ready(int operations, ByteBuffer data) throws IOException {
        if ((operations & SelectionKey.OP_WRITE) != 0) flush();
        if ((operations & SelectionKey.OP_READ) != 0) {
            // One spare byte distinguishes over-MTU datagrams from exact fits.
            data.clear().limit(MAX_PAYLOAD + 1);
            if (channel.receive(data) != null && data.position() <= MAX_PAYLOAD) {
                activeAt = relay.now();
                relay.emit(key.udp(data.flip()));
            }
        }
    }

    @Override void maintain(long now) {
        if (now - activeAt >= TIMEOUT_MS) close();
    }
}
