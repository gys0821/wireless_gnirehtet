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
import java.util.concurrent.atomic.AtomicBoolean;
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
    private static final int TCP_RESERVE = 8;
    // Separate TCP and UDP budgets keep one protocol from starving the other.
    static final int MAX_FLOWS = 64;
    private static final int BATCH = 32;

    private final Binder binder;
    private final Consumer<byte[]> reply;
    private final Runnable failure;
    private final LongSupplier clock;
    private final ArrayDeque<Ipv4> inbox = new ArrayDeque<>();
    private final AtomicBoolean readPaused = new AtomicBoolean();
    private final Thread worker;
    private volatile boolean stopped;
    private volatile boolean failed;
    private volatile Selector selector;

    // Only the selector thread owns the maps, the window and the deadline.
    private final Map<Ipv4.Key, Flow> tcpFlows = new HashMap<>();
    private final Map<Ipv4.Key, Flow> udpFlows = new HashMap<>();
    private int downloadWindow;
    private long nextMaintenance = Long.MAX_VALUE;
    private volatile int tcpCount;
    private volatile int udpCount;
    private volatile long capacityDrops;
    private volatile long retransmissions;
    private volatile long udpDrops;
    // Producers update these counters under the inbox lock.
    private volatile int peakInbox;
    private volatile long inboxDrops;
    private volatile long inboxLimited;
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

    public int tcpCount() { return tcpCount; }
    public int udpCount() { return udpCount; }
    public int peakInbox() { return peakInbox; }
    public long inboxDrops() { return inboxDrops; }
    /** Subset of inboxDrops rejected early to leave room for TCP. */
    public long inboxLimited() { return inboxLimited; }
    public long retransmissions() { return retransmissions; }

    /** Full per-socket UDP send queue or oversized incoming datagram. */
    public long udpDrops() { return udpDrops; }

    void droppedDatagram() { udpDrops++; }

    void retransmit(byte[] packet) {
        retransmissions++;
        emit(packet.clone());
    }

    // The mux may call this on the selector itself, or on the response writer.
    // Only the selector changes interest sets. Do not block it on the mux.
    public void setReadPaused(boolean paused) {
        if (readPaused.getAndSet(paused) != paused && Thread.currentThread() != worker) wake();
    }

    boolean readPaused() { return readPaused.get(); }
    int downloadWindow() { return downloadWindow; }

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
        boolean first;
        synchronized (inbox) {
            if (stopped) return false;
            // Keep one FIFO and cap total depth, even with concurrent callers.
            int depth = inbox.size();
            if (depth == MAX_PACKETS || (input.key.protocol == Ipv4.UDP && depth >= MAX_PACKETS - TCP_RESERVE)) {
                inboxDrops++;
                if (depth < MAX_PACKETS) inboxLimited++;
                return false;
            }
            first = depth == 0;
            inbox.addLast(input);
            if (inbox.size() > peakInbox) peakInbox = inbox.size();
        }
        // A non-empty inbox is drained to empty or followed by selectNow().
        if (first) wake();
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
                while (!stopped) {
                    checkValid();
                    maintainIfDue();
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
                    updateTcpReads();
                    if (handled == BATCH) opened.selectNow();
                    else if (nextMaintenance == Long.MAX_VALUE) opened.select();
                    else opened.select(Math.max(1L, nextMaintenance - now()));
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
                        updated(flow);
                    }
                }
            } finally {
                selector = null;
                closeFlows(tcpFlows);
                closeFlows(udpFlows);
                publishCounts();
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

    private void publishCounts() {
        tcpCount = tcpFlows.size();
        udpCount = udpFlows.size();
        if (tcpCount == 0 && udpCount == 0) nextMaintenance = Long.MAX_VALUE;
    }

    // One full 60 KiB window fits in the downstream queue. Two such bursts
    // do not. Never retract data in flight when a second TCP socket arrives.
    private void updateTcpReads() {
        int window = readPaused() ? 0 : (tcpFlows.size() == 1 ? 60 : 32) * 1024;
        if (window == downloadWindow) return;
        downloadWindow = window;
        for (Flow flow : tcpFlows.values()) ((TcpFlow) flow).interests();
    }

    // Keep an early bound on the next timer. Extending a flow deadline may
    // cause one early sweep, but never a full scan for each packet.
    private void updated(Flow flow) {
        if (flow.selection.isValid()) {
            nextMaintenance = Math.min(nextMaintenance, flow.deadline());
        } else {
            table(flow.key).remove(flow.key);
            publishCounts();
        }
    }

    private void maintainIfDue() {
        long time = now();
        if (time < nextMaintenance) return;
        nextMaintenance = Long.MAX_VALUE;
        maintain(tcpFlows, time);
        maintain(udpFlows, time);
        publishCounts();
    }

    private void maintain(Map<Ipv4.Key, Flow> flows, long time) {
        for (Iterator<Flow> it = flows.values().iterator(); it.hasNext();) {
            Flow flow = it.next();
            if (flow.deadline() <= time) flow.maintain(time);
            if (!flow.selection.isValid()) it.remove();
            else nextMaintenance = Math.min(nextMaintenance, flow.deadline());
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
                    // A bind earlier in this batch can cross a deadline. Only
                    // reclaim expired sockets, preserving every live endpoint.
                    maintainIfDue();
                    if (flows.size() >= MAX_FLOWS) {
                        capacityDrops++;
                        return;
                    }
                }
                flow = create(packet);
                flows.put(packet.key, flow);
                publishCounts();
            }
            flow.input(packet);
        } catch (IOException e) {
            // A destination failure is local to that 5-tuple.
            if (flow != null) flow.aborted();
            else if (packet.openingSyn()) emit(packet.key.tcp(0, packet.seq + 1, Ipv4.RST | Ipv4.ACK, 0, null));
        }
        if (flow != null) updated(flow);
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
