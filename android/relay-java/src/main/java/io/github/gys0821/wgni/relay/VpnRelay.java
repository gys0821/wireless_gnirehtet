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
import java.nio.channels.CancelledKeyException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * One validated VPN route for one epoch. The caller applies the peer and
 * destination policy before enqueueing. The captured policy is immutable and
 * any change must invalidate the binder. Only binding runs off the selector.
 * The selector owns connections, packet order and reply/failure callbacks.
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
    // Keep name resolution possible even with 64 long-lived UDP sessions.
    static final int DNS_RESERVE = 8;
    private static final int DNS_PORT = 53;
    private static final int BATCH = 32;
    static final long BIND_MS = 2000;
    // One SYN per reserved TCP slot. Share one inbox-sized UDP allowance
    // across all pending binds, including the socket being drained.
    static final int MAX_BIND_DATAGRAMS = MAX_PACKETS - TCP_RESERVE;

    // One live job per relay. A spare worker permits a fresh request or
    // epoch to proceed while a canceled native bind unwinds.
    private static final ThreadPoolExecutor BINDERS = binders();

    private static ThreadPoolExecutor binders() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(2), job -> {
                    Thread thread = new Thread(job, "WGNI VPN bind");
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private final Binder binder;
    private final Consumer<byte[]> reply;
    private final BiConsumer<byte[], Handoff> classic;
    private final Runnable failure;
    private final LongSupplier clock;
    private final int dnsPort;
    private final ArrayDeque<Ipv4> inbox = new ArrayDeque<>();
    private final AtomicBoolean readPaused = new AtomicBoolean();
    private final Thread worker;
    private volatile boolean stopped;
    private volatile boolean failed;
    private volatile Selector selector;

    // Only the selector thread owns the maps, the window and the deadline.
    private final Map<Ipv4.Key, Flow> tcpFlows = new HashMap<>();
    private final Map<Ipv4.Key, Flow> udpFlows = new HashMap<>();
    private final LinkedHashMap<Ipv4.Key, Binding> waiting = new LinkedHashMap<>();
    private Binding binding;
    private int pendingTcp;
    private int pendingUdp;
    private int extraPackets;
    private Flow draining;
    private ArrayDeque<Ipv4> datagrams = new ArrayDeque<>(0);
    private long drainDeadline;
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
        this(binder, reply, failure, clock, null, DNS_PORT);
    }

    // Loopback tests can use an ephemeral port without binding privileged port 53.
    VpnRelay(Binder binder, Consumer<byte[]> reply, Runnable failure, LongSupplier clock, int dnsPort) {
        this(binder, reply, failure, clock, null, dnsPort);
    }

    /** Classic only. SYN, FIN and data carry one ticket per transmission. The
     * writer checks current() at commit and calls finish() after write or drop.
     * ACK-only, reset and UDP replies have no retransmission timer or ticket. */
    public static VpnRelay classic(Binder binder, BiConsumer<byte[], Handoff> output, Runnable failure) {
        return classic(binder, output, failure, () -> System.nanoTime() / 1_000_000);
    }

    static VpnRelay classic(Binder binder, BiConsumer<byte[], Handoff> output, Runnable failure,
                            LongSupplier clock) {
        Objects.requireNonNull(output);
        return new VpnRelay(binder, bytes -> output.accept(bytes, null), failure, clock, output, DNS_PORT);
    }

    private VpnRelay(Binder binder, Consumer<byte[]> reply, Runnable failure, LongSupplier clock,
                     BiConsumer<byte[], Handoff> classic, int dnsPort) {
        this.dnsPort = dnsPort;
        this.classic = classic;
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

    /** UDP overflow, expired preparation or oversized incoming datagram. */
    public long udpDrops() { return udpDrops; }

    void droppedDatagram() { udpDrops++; }

    // The selector alone changes flows and timers. Completion can only
    // postpone the next ACK timer, so the writer need not wake the selector.
    public final class Handoff {
        private final SelectionKey selection;
        final long queuedAt = now();
        private volatile boolean canceled;
        private volatile long result = PENDING;

        private Handoff(SelectionKey selection) {
            this.selection = selection;
        }

        /** Includes the lifetime of the original TCP socket, even if its
         * address and port have since been reused by a different flow. */
        public boolean current() {
            return !stopped && !canceled && selection.isValid() && pending()
                    && now() < expires() && binder.valid();
        }

        public void finish(boolean sent) {
            if (pending()) result = sent ? now() : DROPPED;
        }

        // Registered and invoked on the selector only. A remote radio writer
        // also needs to invalidate queued retransmissions on ACK or flow close.
        private Runnable onCancel;
        public void onCancel(Runnable listener) {
            if (canceled) listener.run();
            else onCancel = listener;
        }

        void cancel() {
            if (canceled) return;
            canceled = true;
            if (onCancel != null) onCancel.run();
        }
        boolean pending() { return result == PENDING; }
        long expires() { return queuedAt + LOCAL_WRITE_MS; }
        long writtenAt() { return result; }
    }

    static final long LOCAL_WRITE_MS = 12_000;
    static final long PENDING = Long.MIN_VALUE;
    static final long DROPPED = Long.MIN_VALUE + 1;

    Handoff handoff(SelectionKey selection) {
        return classic == null ? null : new Handoff(selection);
    }

    void emitTcp(byte[] packet, Handoff handoff, boolean retry) {
        if (retry) retransmissions++;
        if (handoff == null) emit(packet.clone());
        else {
            checkValid();
            classic.accept(packet.clone(), handoff);
        }
    }

    // The mux may call this on the selector itself, or on the response writer.
    // Only the selector changes interest sets. Do not block it on the mux.
    public void setReadPaused(boolean paused) {
        if (readPaused.getAndSet(paused) != paused && Thread.currentThread() != worker) wake();
    }

    boolean readPaused() { return readPaused.get(); }
    boolean aware() { return classic == null; }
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
        if (!binder.valid() || stopped) throw new IllegalStateException();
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
                    // Give a newly bound UDP socket at most one batch, then
                    // service existing traffic in both directions. Even if all
                    // new input joins the same FIFO it must shrink each turn.
                    int budget = BATCH;
                    if (draining != null) {
                        drainDatagrams();
                        budget = BATCH / 2;
                    }
                    int handled = 0;
                    while (handled < budget && !stopped) {
                        Ipv4 packet;
                        synchronized (inbox) {
                            packet = inbox.pollFirst();
                        }
                        if (packet == null) break;
                        route(packet);
                        handled++;
                    }
                    if (stopped) break;
                    serviceBindings();
                    if (stopped) break;
                    updateTcpReads();
                    if (handled == budget || draining != null) opened.selectNow();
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
                        } catch (IOException | CancelledKeyException e) {
                            flow.aborted();
                        }
                        updated(flow);
                    }
                }
            } finally {
                selector = null;
                for (Binding pending : waiting.values()) pending.cancel();
                waiting.clear();
                draining = null;
                datagrams.clear();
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
        if (tcpCount == 0 && udpCount == 0 && waiting.isEmpty()) nextMaintenance = Long.MAX_VALUE;
    }

    // One full 60 KiB window fits in the downstream queue. Two such bursts
    // do not. Never retract data in flight when a second TCP socket arrives.
    private void updateTcpReads() {
        int window = tcpFlows.size() == 1 ? 60 : 32;
        // Keep enough room for RFCOMM bursts but limit data committed to
        // a slow radio. The mux applies an additional shared byte limit.
        if (classic != null) window = tcpFlows.size() == 1 ? 24 : 12;
        window = readPaused() ? 0 : window * 1024;
        if (window == downloadWindow) return;
        downloadWindow = window;
        // A socket can close between checking its key and changing interests.
        // Retire it here without invalidating other sockets in the same VPN.
        for (Iterator<Flow> it = tcpFlows.values().iterator(); it.hasNext();) {
            TcpFlow flow = (TcpFlow) it.next();
            try {
                flow.interests();
            } catch (CancelledKeyException e) {
                flow.aborted();
            }
            if (!flow.selection.isValid()) {
                it.remove();
                publishCounts();
            }
        }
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
        // Identical timeouts and insertion order let us stop at the first live job.
        for (Iterator<Binding> it = waiting.values().iterator(); it.hasNext();) {
            Binding job = it.next();
            if (job.deadline > time) {
                nextMaintenance = job.deadline;
                break;
            }
            it.remove();
            release(job);
            reject(job);
        }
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
        if (flow != null) {
            if (flow == draining) {
                if (datagramsFull()) droppedDatagram();
                else datagrams.addLast(packet);
                return;
            }
            try {
                flow.input(packet);
            } catch (IOException | CancelledKeyException e) {
                flow.aborted();
            }
            updated(flow);
            return;
        }
        boolean tcp = packet.key.protocol == Ipv4.TCP;
        Binding job = waiting.get(packet.key);
        if (job != null) {
            if (tcp) {
                // There is no SYN-ACK yet. Retransmitted SYNs need no second
                // socket. A reset or different ISN invalidates the old job.
                if ((packet.flags & Ipv4.RST) != 0 ||
                        ((packet.flags & Ipv4.SYN) != 0 && packet.seq != job.first.seq)) {
                    waiting.remove(packet.key);
                    release(job);
                    job.cancel();
                    if ((packet.flags & Ipv4.RST) == 0) reset(job.first);
                }
            } else if (datagramsFull()) {
                droppedDatagram();
            } else {
                job.extra.addLast(packet);
                extraPackets++;
            }
            return;
        }
        if (tcp && !packet.openingSyn()) return;
        if (flows.size() + (tcp ? pendingTcp : pendingUdp) >= MAX_FLOWS) {
            // A batch can cross a deadline. Count pending binds against the
            // same limits, and never evict UDP with an outstanding request.
            maintainIfDue();
            int limit = MAX_FLOWS;
            if (!tcp && udpFlows.size() + pendingUdp >= MAX_FLOWS) {
                reclaimAnsweredDns();
                if (packet.key.destinationPort() == dnsPort && UdpFlow.dnsQueryId(packet.payload) >= 0) {
                    limit += DNS_RESERVE;
                }
            }
            if (flows.size() + (tcp ? pendingTcp : pendingUdp) >= limit) {
                capacityDrops++;
                return;
            }
        }
        if (!tcp && datagramsFull()) {
            droppedDatagram();
            return;
        }
        job = new Binding(packet);
        waiting.put(packet.key, job);
        if (tcp) pendingTcp++;
        else pendingUdp++;
        nextMaintenance = Math.min(nextMaintenance, job.deadline);
    }

    private void reclaimAnsweredDns() {
        // A completed burst may occupy both the reserve and a general
        // slot. Free at most DNS_RESERVE + 1 sockets to admit one new flow.
        do {
            Flow oldest = null;
            for (Flow flow : udpFlows.values()) {
                if (flow != draining && ((UdpFlow) flow).answeredDns()
                        && (oldest == null || flow.activeAt < oldest.activeAt)) oldest = flow;
            }
            if (oldest == null) return;
            oldest.close();
            updated(oldest);
        } while (udpFlows.size() + pendingUdp >= MAX_FLOWS);
    }

    private boolean datagramsFull() {
        return pendingUdp + extraPackets + datagrams.size() >= MAX_BIND_DATAGRAMS;
    }

    private void drainDatagrams() {
        if (draining.selection.isValid() && now() < drainDeadline) {
            try {
                for (int i = 0; i < BATCH && !datagrams.isEmpty(); i++) {
                    draining.input(datagrams.getFirst());
                    datagrams.removeFirst();
                }
            } catch (IOException | CancelledKeyException e) {
                draining.aborted();
            }
            updated(draining);
            if (draining.selection.isValid() && !datagrams.isEmpty()) return;
        }
        udpDrops += datagrams.size();
        datagrams.clear();
        draining = null;
    }

    private void release(Binding job) {
        if (job.tcp) pendingTcp--;
        else pendingUdp--;
        extraPackets -= job.extra.size();
    }

    private void reset(Ipv4 packet) {
        emit(packet.key.tcp(0, packet.seq + 1, Ipv4.RST | Ipv4.ACK, 0, null));
    }

    private void reject(Binding job) {
        if (!job.tcp) udpDrops += 1 + job.extra.size();
        job.cancel();
        if (job.tcp) reset(job.first);
    }

    // Drain at most one completed job per turn, then run the normal selector
    // cycle even if many new destinations are waiting.
    private void serviceBindings() {
        if (binding != null) {
            if (!binding.done || (!binding.tcp && draining != null)) return;
            Binding job = binding;
            binding = null;
            if (waiting.remove(job.first.key, job)) {
                release(job);
                attach(job);
            }
        }
        if (stopped || waiting.isEmpty()) return;
        binding = waiting.values().iterator().next();
        try {
            BINDERS.execute(binding);
        } catch (RejectedExecutionException e) {
            // Never run a bind on the selector and never connect unbound.
            stop(true);
        }
    }

    private void attach(Binding job) {
        SelectableChannel channel = job.prepared;
        job.prepared = null; // Ownership has transferred to the selector.
        Flow flow = null;
        boolean attached = false;
        try {
            checkValid();
            if (channel == null || job.deadline <= now()) {
                reject(job);
                return;
            }
            SelectionKey selection = channel.register(selector, 0);
            Ipv4 packet = job.first;
            flow = job.tcp ? new TcpFlow(this, selection, packet)
                    : new UdpFlow(this, selection, packet.key, job.deadline,
                            packet.key.destinationPort() == dnsPort);
            selection.attach(flow);
            table(packet.key).put(packet.key, flow);
            attached = true;
            publishCounts();
            if (job.tcp) ((TcpFlow) flow).connect(job.deadline);
            else {
                draining = flow;
                drainDeadline = job.deadline;
                datagrams = job.extra;
                datagrams.addFirst(packet);
            }
        } catch (IOException | CancelledKeyException e) {
            // A destination failure is local to that 5-tuple.
            if (flow != null) flow.aborted();
            else reject(job);
        } finally {
            // A failed constructor/registration has no map owner to close it.
            // An unchecked failure after attachment also closes the entire map.
            if (!attached) discard(channel);
            else updated(flow);
        }
    }

    private static void discard(SelectableChannel channel) {
        if (channel == null) return;
        try {
            channel.close();
        } catch (IOException ignored) { }
    }

    void checkConnect(long deadline) throws IOException {
        long time = now();
        checkValid();
        if (time >= deadline) throw new IOException("VPN socket preparation expired");
    }

    private final class Binding implements Runnable {
        final Ipv4 first;
        final boolean tcp;
        final long deadline = now() + BIND_MS;
        final ArrayDeque<Ipv4> extra = new ArrayDeque<>(0); // selector only
        private volatile boolean canceled;
        volatile boolean done;
        private SelectableChannel prepared;

        Binding(Ipv4 packet) {
            first = packet;
            tcp = first.key.protocol == Ipv4.TCP;
        }

        // Selector only. A canceled job must not hold up the FIFO until
        // Android returns. Remove queued work so repeated timeouts cannot
        // fill the pool. A running bind still owns and closes its descriptor.
        synchronized void cancel() {
            canceled = true;
            if (binding == this) {
                binding = null;
                BINDERS.remove(this);
            }
            discard(prepared);
            prepared = null;
            extra.clear();
        }

        private boolean live() {
            if (canceled || stopped) return false;
            checkValid();
            return !canceled && !stopped && now() < deadline;
        }

        @Override public void run() {
            SelectableChannel channel = null;
            try {
                if (!live()) return;
                channel = tcp ? SocketChannel.open() : DatagramChannel.open();
                channel.configureBlocking(false);
                if (!live()) return;
                try {
                    if (tcp) binder.bind(((SocketChannel) channel).socket());
                    else binder.bind(((DatagramChannel) channel).socket());
                } catch (IOException e) {
                    // A binding failure invalidates this epoch, even for UDP.
                    throw new IllegalStateException(e);
                }
                if (!live()) return;
                synchronized (this) {
                    if (!canceled && !stopped) {
                        prepared = channel;
                        channel = null;
                    }
                }
            } catch (IOException ignored) {
                // Opening failed before binding. Fail just this destination.
            } catch (RuntimeException e) {
                discard(channel);
                channel = null;
                stop(true);
            } finally {
                discard(channel);
                done = true;
                wake();
            }
        }
    }
}
