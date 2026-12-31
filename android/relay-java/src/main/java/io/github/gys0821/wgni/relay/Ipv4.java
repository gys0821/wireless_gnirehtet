/*
 * Copyright (C) 2017 Genymobile
 * SPDX-License-Identifier: Apache-2.0
 * Modified by WGNI. Combines the IPv4Header and transport checksum operations
 * with strict length checks and standalone reply buffers for the TUN.
 */
package io.github.gys0821.wgni.relay;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;

final class Ipv4 {
    static final int MTU = 1500;
    static final int TCP = 6, UDP = 17;
    static final int FIN = 1, SYN = 2, RST = 4, PSH = 8, ACK = 16;

    final Key key;
    final int seq;
    final int ack;
    final int flags;
    final int window;
    final ByteBuffer payload;

    // Caller enforces the sharing policy (including the destination filter).
    // Here all offsets are checked before the packet can enter the selector.
    static Ipv4 parse(byte[] bytes) {
        if (bytes == null || bytes.length < 28 || bytes.length > MTU || bytes[0] != 0x45) return null;
        ByteBuffer b = ByteBuffer.wrap(bytes);
        if (b.getShort(2) != bytes.length || (b.getShort(6) & 0xbfff) != 0 ||
                b.getShort(22) == 0) return null;
        if (bytes[9] == UDP) {
            if (b.getShort(24) != bytes.length - 20) return null;
            return new Ipv4(b, 28);
        }
        if (bytes[9] != TCP || bytes.length < 40 || b.getShort(20) == 0) return null;
        int header = (bytes[32] & 0xf0) >>> 2;
        if (header < 20 || 20 + header > bytes.length) return null;
        return new Ipv4(b, 20 + header);
    }

    private Ipv4(ByteBuffer b, int offset) {
        key = new Key(b);
        boolean tcp = key.protocol == TCP;
        seq = tcp ? b.getInt(24) : 0;
        ack = tcp ? b.getInt(28) : 0;
        flags = tcp ? b.get(33) & 0xff : 0;
        window = tcp ? b.getShort(34) & 0xffff : 0;
        payload = b.position(offset);
    }

    boolean openingSyn() {
        return (flags & (SYN | ACK | FIN | RST)) == SYN;
    }

    // Ignore scaling and timestamps. The SYN-ACK does not negotiate them.
    int peerMss() {
        int end = payload.position();
        for (int i = 40; i < end;) {
            int option = payload.get(i++) & 0xff;
            if (option == 0 || i == end) break;
            if (option == 1) continue;
            int n = payload.get(i) & 0xff;
            if (n < 2 || i + n - 1 > end) break;
            if (option == 2 && n == 4) {
                int mss = payload.getShort(i + 1) & 0xffff;
                if (mss > 0) return Math.min(mss, MTU - 40);
            }
            i += n - 1;
        }
        return 536;
    }

    static final class Key {
        final int protocol;
        private final int source, destination, ports;

        Key(ByteBuffer header) {
            protocol = header.get(9);
            source = header.getInt(12);
            destination = header.getInt(16);
            ports = header.getInt(20);
        }

        @Override public int hashCode() {
            return ((source * 31 + destination) * 31 + ports) * 31 + protocol;
        }

        @Override public boolean equals(Object value) {
            if (!(value instanceof Key)) return false;
            Key key = (Key) value;
            return source == key.source && destination == key.destination &&
                    ports == key.ports && protocol == key.protocol;
        }

        int destinationPort() {
            return ports & 0xffff;
        }

        InetSocketAddress address() throws UnknownHostException {
            byte[] address = ByteBuffer.allocate(4).putInt(destination).array();
            return new InetSocketAddress(InetAddress.getByAddress(address), destinationPort());
        }

        byte[] udp(ByteBuffer data) {
            ByteBuffer b = response(28 + data.remaining());
            b.putShort(24, (short) (b.capacity() - 20));
            b.position(28).put(data);
            return finish(b, 26);
        }

        byte[] tcp(int seq, int ack, int flags, int window, ByteBuffer data) {
            boolean syn = (flags & SYN) != 0;
            int offset = syn ? 44 : 40;
            ByteBuffer b = response(offset + (data == null ? 0 : data.remaining()));
            b.position(24).putInt(seq).putInt(ack);
            b.put((byte) (syn ? 0x60 : 0x50)).put((byte) flags).putShort((short) window);
            if (syn) b.putInt(40, 0x02040000 | (MTU - 40)); // MSS, no window scaling
            if (data != null) b.position(offset).put(data);
            return finish(b, 36);
        }

        private ByteBuffer response(int size) {
            ByteBuffer b = ByteBuffer.allocate(size);
            b.put(0, (byte) 0x45).putShort(2, (short) size).putShort(6, (short) 0x4000);
            b.put(8, (byte) 64).put(9, (byte) protocol);
            b.putInt(12, destination).putInt(16, source).putInt(20, Integer.rotateLeft(ports, 16));
            return b;
        }

        // Only the TCP header changes. Keep the original sequence, payload,
        // control flags and IP checksum, including on a repeated FIN.
        void refreshAck(byte[] packet, int ack, int window) {
            ByteBuffer b = ByteBuffer.wrap(packet);
            if (b.getInt(28) == ack && b.getShort(34) == (short) window) return;
            b.putInt(28, ack).putShort(34, (short) window).putShort(36, (short) 0);
            transportChecksum(b, 36);
        }

        private byte[] finish(ByteBuffer b, int field) {
            b.putShort(10, checksum(b.array(), 0, 20, 0));
            transportChecksum(b, field);
            return b.array();
        }

        private void transportChecksum(ByteBuffer b, int field) {
            int pseudo = (source >>> 16) + (source & 0xffff) +
                    (destination >>> 16) + (destination & 0xffff) + protocol + b.capacity() - 20;
            byte[] raw = b.array();
            short sum = checksum(raw, 20, raw.length, pseudo);
            b.putShort(field, sum == 0 && protocol == UDP ? (short) 0xffff : sum);
        }
    }

    private static short checksum(byte[] bytes, int start, int end, int sum) {
        int i = start;
        for (; i + 1 < end; i += 2) sum += (bytes[i] & 0xff) << 8 | (bytes[i + 1] & 0xff);
        if (i < end) sum += (bytes[i] & 0xff) << 8;
        while ((sum & ~0xffff) != 0) sum = (sum & 0xffff) + (sum >>> 16);
        return (short) ~sum;
    }
}
