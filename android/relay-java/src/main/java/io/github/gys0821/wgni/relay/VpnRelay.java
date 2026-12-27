/*
 * Copyright (C) 2017 Genymobile
 * SPDX-License-Identifier: Apache-2.0
 * Modified by WGNI. Replaces Relay, Router and Client with a single-epoch
 * selector, a bounded inbox, mandatory socket binding and owned replies.
 */
package io.github.gys0821.wgni.relay;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * One validated VPN route for one epoch. The caller applies the peer and
 * destination policy before enqueueing. All callbacks run on the relay thread.
 * A reply is a fresh IPv4 packet, ready to pass to a non-blocking queue.
 */
public final class VpnRelay implements Closeable {
    public interface Binder {
        void bind(Socket socket) throws IOException;
        void bind(DatagramSocket socket) throws IOException;

        /** Fast, thread-safe check of the captured VPN and epoch. */
        boolean valid();
    }

    // Cap retained packet storage even when socket writes and ACKs stall.
    static final int MAX_PACKETS = 256;
    // Separate TCP and UDP budgets keep one protocol from starving the other.
    static final int MAX_FLOWS = 64;
    private static final int BATCH = 32;
    private static final long TICK_MS = 250;

    private final Binder binder;
    private final Consumer<byte[]> reply;
    private final Runnable failure;
    private final LongSupplier clock;
    private final ArrayDeque<Ipv4> inbox = new ArrayDeque<>();
    private final Thread worker;
    private volatile boolean stopped;
    private volatile boolean failed;
    private volatile Selector selector;

    // Only the selector thread mutates the maps and increments the counter.
    private final Map<Ipv4.Key, Flow> tcpFlows = new HashMap<>();
    private final Map<Ipv4.Key, Flow> udpFlows = new HashMap<>();
    private volatile long capacityDrops;
    private final ByteBuffer scratch = ByteBuffer.allocate(Ipv4.MTU);

    public VpnRelay(Binder binder, Consumer<byte[]> reply, Runnable failure) {
        this(binder, reply, failure, () -> System.nanoTime() / 1_000_000);
    }

    VpnRelay(Binder binder, Consumer<byte[]> reply, Runnable failure, LongSupplier clock) {
        this.binder = Objects.requireNonNull(binder);
        this.reply = Objects.requireNonNull(reply);
        this.failure = Objects.requireNonNull(failure);
        this.clock = Objects.requireNonNull(clock);
        worker = new Thread(this::run, "WGNI VPN relay");
        worker.setDaemon(true);
        worker.start();
    }

    /** Packets dropped after enqueue because the protocol's flow table was full. */
    public long capacityDrops() {
        return capacityDrops;
    }

    /** Ownership of the exact, unprefixed TUN packet transfers on success only. */
    public boolean trySend(byte[] packet) {
        if (stopped) return false;
        Ipv4 input = Ipv4.parse(packet);
        if (input == null) return false;
        try {
            if (!binder.valid()) {
                stop(true);
                return false;
            }
        } catch (RuntimeException e) {
            stop(true);
            return false;
        }
        synchronized (inbox) {
            if (stopped || inbox.size() == MAX_PACKETS) return false;
            inbox.addLast(input);
        }
        wake();
        return true;
    }

    private void wake() {
        Selector current = selector;
        if (current != null) current.wakeup();
    }

    private void stop(boolean error) {
        synchronized (inbox) {
            if (stopped) return;
            failed = error;
            stopped = true;
            inbox.clear();
        }
        wake();
    }

    /** Invalidates queued work immediately. Channel cleanup is on the worker. */
    @Override public void close() {
        stop(false);
    }

    boolean awaitStop(long timeoutMs) throws InterruptedException {
        worker.join(timeoutMs);
        return !worker.isAlive();
    }

    void checkValid() {
        if (stopped || !binder.valid()) throw new IllegalStateException();
    }

    void emit(byte[] packet) {
        checkValid();
        reply.accept(packet);
    }

    long now() {
        return clock.getAsLong();
    }

    private void run() {
        try (Selector opened = Selector.open()) {
            selector = opened;
            try {
                long sweep = now();
                while (!stopped) {
                    checkValid();
                    long time = now();
                    if (time >= sweep) {
                        maintain(tcpFlows, time);
                        maintain(udpFlows, time);
                        sweep = time + TICK_MS;
                    }
                    // A busy peer cannot starve readable sockets or vice versa.
                    int handled = 0;
                    while (handled < BATCH && !stopped) {
                        Ipv4 packet;
                        synchronized (inbox) {
                            packet = inbox.pollFirst();
                        }
                        if (packet == null) break;
                        route(packet);
                        handled++;
                    }
                    if (stopped) break;
                    if (handled == BATCH) opened.selectNow();
                    else opened.select(TICK_MS);
                    for (Iterator<SelectionKey> it = opened.selectedKeys().iterator(); it.hasNext();) {
                        SelectionKey key = it.next();
                        it.remove();
                        if (!key.isValid()) continue;
                        checkValid();
                        Flow flow = (Flow) key.attachment();
                        try {
                            flow.ready(key.readyOps(), scratch);
                        } catch (IOException e) {
                            flow.aborted();
                        }
                        if (!key.isValid()) table(flow.key).remove(flow.key);
                    }
                }
            } finally {
                selector = null;
                closeFlows(tcpFlows);
                closeFlows(udpFlows);
            }
        } catch (IOException | RuntimeException e) {
            // The first stop wins. An intentional close never signals failure.
            stop(true);
        } finally {
            if (failed) failure.run();
        }
    }

    private Map<Ipv4.Key, Flow> table(Ipv4.Key key) {
        return key.protocol == Ipv4.TCP ? tcpFlows : udpFlows;
    }

    private static void closeFlows(Map<Ipv4.Key, Flow> flows) {
        for (Flow flow : flows.values()) flow.close();
        flows.clear();
    }

    private static void maintain(Map<Ipv4.Key, Flow> flows, long time) throws IOException {
        for (Iterator<Flow> it = flows.values().iterator(); it.hasNext();) {
            Flow flow = it.next();
            flow.maintain(time);
            if (!flow.selection.isValid()) it.remove();
        }
    }

    private void route(Ipv4 packet) {
        checkValid();
        Map<Ipv4.Key, Flow> flows = table(packet.key);
        Flow flow = flows.get(packet.key);
        try {
            if (flow == null) {
                if (packet.key.protocol == Ipv4.TCP && !packet.openingSyn()) return;
                if (flows.size() >= MAX_FLOWS) {
                    capacityDrops++;
                    return;
                }
                flow = create(packet);
                flows.put(packet.key, flow);
            }
            flow.input(packet);
        } catch (IOException e) {
            // A destination failure is local to that 5-tuple.
            if (flow != null) flow.aborted();
            else if (packet.openingSyn()) emit(packet.key.tcp(0, packet.seq + 1, Ipv4.RST | Ipv4.ACK, 0, null));
        }
        if (flow != null && !flow.selection.isValid()) flows.remove(packet.key);
    }

    private Flow create(Ipv4 packet) throws IOException {
        boolean tcp = packet.key.protocol == Ipv4.TCP;
        checkValid();
        SelectableChannel channel = tcp ? SocketChannel.open() : DatagramChannel.open();
        boolean attached = false;
        try {
            channel.configureBlocking(false);
            checkValid();
            try {
                if (tcp) binder.bind(((SocketChannel) channel).socket());
                else binder.bind(((DatagramChannel) channel).socket());
            } catch (IOException | RuntimeException e) {
                // Never turn a binding error into an ordinary destination error.
                throw new IllegalStateException();
            }
            checkValid();
            SelectionKey selection = channel.register(selector, 0);
            Flow flow = tcp ? new TcpFlow(this, selection, packet) : new UdpFlow(this, selection, packet.key);
            selection.attach(flow);
            attached = true;
            return flow;
        } finally {
            if (!attached) {
                try {
                    channel.close();
                } catch (IOException ignored) { }
            }
        }
    }
}
