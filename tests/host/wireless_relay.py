"""Loopback TCP checks for the optional wireless Linux relay build."""

import os
import re
import signal
import subprocess
import sys
import tempfile
import time
from contextlib import ExitStack
from pathlib import Path
from select import select
from socket import AF_INET, SHUT_WR, SOCK_DGRAM, IPPROTO_TCP, SO_RCVBUF, SOL_SOCKET, TCP_NODELAY, create_connection, inet_aton, socket
from struct import pack, unpack

if not __debug__:
    sys.exit("Run the wireless relay test without Python -O.")

LOOPBACK = "127.0.0.1"
# Like relay_smoke.py, use gnirehtet's mapping of 10.0.2.2 to 127.0.0.1.
SRC, DST = map(inet_aton, ("10.0.0.2", "10.0.2.2"))
SYN, ACK, PUSH = 2, 16, 8
MASK = 0xffffffff
PORT = 33441
INITIAL = 4096


def checksum(buf):
    buf += b"\0" * (len(buf) % 2)
    total = sum(unpack("!%dH" % (len(buf) // 2), buf))
    while total >> 16:
        total = (total & 65535) + (total >> 16)
    return (~total) & 65535


def tcp(port, seq, ack, flags=ACK, data=b"", window=32768):
    t = pack("!HHIIBBHHH", PORT, port, seq & MASK, ack & MASK, 80, flags, window, 0, 0) + data
    check = checksum(SRC + DST + pack("!BBH", 0, 6, len(t)) + t)
    h = pack("!BBHHHBBH4s4s", 69, 0, 20 + len(t), 7, 0, 64, 6, 0, SRC, DST)
    h = h[:10] + pack("!H", checksum(h)) + h[12:]
    return h + t[:16] + pack("!H", check) + t[18:]


def read(sock, size):
    # Avoid a buffered file object so select() sees every unexpected reply.
    data = bytearray()
    while len(data) < size:
        part = sock.recv(size - len(data))
        assert part, "unexpected EOF"
        data.extend(part)
    return bytes(data)


def reply(tunnel, ip=None):
    ip = ip or read(tunnel, 20)
    size = int.from_bytes(ip[2:4], "big")
    assert ip[0] == 0x45 and ip[9] == 6 and ip[12:] == DST + SRC and size >= 40
    assert checksum(ip) == 0
    segment = read(tunnel, size - 20)
    assert checksum(DST + SRC + pack("!BBH", 0, 6, len(segment)) + segment) == 0
    port, client, seq, ack, offset, flags = unpack("!HHIIBB", segment[:14])
    assert client == PORT and offset == 0x50
    return port, seq, ack, flags, segment[20:]


def quiet(*sockets, seconds=0.04):
    ready = select(sockets, [], [], seconds)[0]
    assert not ready, f"unexpected data or close on {ready}"


def open_flow(ctx, tunnel, isn=100, retry_syn=False, window=32768):
    listener = ctx.enter_context(socket())
    listener.bind((LOOPBACK, 0))
    listener.listen()
    listener.settimeout(4)
    port = listener.getsockname()[1]
    syn = tcp(port, isn, 0, SYN, window=window)
    tunnel.sendall(syn)
    server = ctx.enter_context(listener.accept()[0])
    server.settimeout(4)
    first = reply(tunnel)
    assert first == (port, first[1], (isn + 1) & MASK, SYN | ACK, b"")
    if retry_syn:
        # Simulate losing the original SYN-ACK at B. A burst must produce a
        # single repeat with the same sequence and no new server connection.
        time.sleep(0.2)
        tunnel.sendall(syn * 3)
        assert reply(tunnel) == first
        quiet(tunnel, listener, seconds=0.2)
        tunnel.sendall(syn)
        assert reply(tunnel) == first
        quiet(tunnel, listener)
    ack = (first[1] + 1) & MASK
    tunnel.sendall(tcp(port, isn + 1, ack, window=window))
    return port, server, ack


def control_loss(ctx, tunnel):
    # The first upload crosses the TCP sequence wrap.
    start = 0xfffffff8
    port, server, ack = open_flow(ctx, tunnel, start - 1, retry_syn=True)
    end = start

    def upload(data):
        nonlocal end
        original = tcp(port, end, ack, PUSH | ACK, data)
        tunnel.sendall(original)
        assert read(server, len(data)) == data
        end = (end + len(data)) & MASK
        assert reply(tunnel) == (port, ack, end, ACK, b"")
        return original

    first = upload(b"first payload")
    last = upload(b"next payload")
    # An older segment is fully covered. Repeat only the latest cumulative
    # ACK, once per burst, and allow another after the 150 ms limiter resets.
    time.sleep(0.2)
    tunnel.sendall(first * 3)
    assert reply(tunnel) == (port, ack, end, ACK, b"")
    quiet(tunnel, server, seconds=0.2)
    tunnel.sendall(last)
    assert reply(tunnel) == (port, ack, end, ACK, b"")
    quiet(tunnel, server, seconds=0.2)
    # Test after the limiter reopens so it cannot mask an ACK loop.
    tunnel.sendall(tcp(port, start, ack) + tcp(port, end, ack))
    quiet(tunnel, server)
    # An overlap elicits only the committed ACK. A future segment is silent.
    tunnel.sendall(tcp(port, end - 2, ack, PUSH | ACK, b"overlap")
                   + tcp(port, end + 1, ack, PUSH | ACK, b"future"))
    assert reply(tunnel) == (port, ack, end, ACK, b"")
    quiet(tunnel, server, seconds=0.2)
    tunnel.sendall(tcp(port, end - 1, ack) * 3)
    assert reply(tunnel) == (port, ack, end, ACK, b"")
    quiet(tunnel, server, seconds=0.2)
    tunnel.sendall(tcp(port, end - 1, ack + 1) + tcp(port, end, ack))
    quiet(tunnel, server)
    upload(b"still connected")
    quiet(tunnel, server)
    print("PASS · SYN-ACK and cumulative ACK recovery, no repeated upload or ACK loop")


def half_close(ctx, tunnel):
    port, server, base = open_flow(ctx, tunnel, 0xfffffffb)
    body = b"question"
    fin = tcp(port, 0xfffffffc, base, PUSH | ACK | 1, body)
    tunnel.sendall(fin)
    assert read(server, len(body)) == body and server.recv(1) == b""
    first = (port, base, 5, ACK, b"")
    assert reply(tunnel) == first
    tunnel.sendall(fin * 3)
    assert reply(tunnel) == first
    quiet(tunnel)
    server.sendall(b"answer")
    server.shutdown(SHUT_WR)
    assert reply(tunnel) == (port, base, 5, PUSH | ACK, b"answer")
    end = (base + 6) & MASK
    last = (port, end, 5, ACK | 1, b"")
    assert reply(tunnel) == last
    time.sleep(0.2)
    tunnel.sendall(tcp(port, 4, end, ACK | 1) * 3)
    assert reply(tunnel) == last
    quiet(tunnel)
    tunnel.sendall(tcp(port, 5, end + 1))
    quiet(tunnel)
    print("PASS · Upload FIN, server EOF and final response, bounded duplicate FIN recovery")


def server_fin_loss(ctx, tunnel):
    port, server, base = open_flow(ctx, tunnel)
    server.sendall(b"done")
    server.shutdown(SHUT_WR)
    assert reply(tunnel) == (port, base, 101, PUSH | ACK, b"done")
    end = (base + 4) & MASK
    fin = port, end, 101, ACK | 1, b""
    assert reply(tunnel) == fin
    # ACK only the body. A closed receive window postpones the FIN timer.
    tunnel.sendall(tcp(port, 101, end, window=0))
    quiet(tunnel, seconds=.15)
    tunnel.sendall(tcp(port, 101, end))
    quiet(tunnel, seconds=1.25)
    assert reply(tunnel) == fin
    tunnel.sendall(tcp(port, 101, end + 1))
    # Server half-close keeps the upload open and consumes one sequence only.
    tunnel.sendall(tcp(port, 101, end + 1, PUSH | ACK | 1, b"ok"))
    assert read(server, 2) == b"ok" and server.recv(1) == b""
    assert reply(tunnel) == (port, (end + 1) & MASK, 104, ACK, b"")
    quiet(tunnel)
    print("PASS · Lost server FIN recovered at same sequence after window reopen")


def paused_half_close(ctx, tunnel):
    port, server, base = open_flow(ctx, tunnel)
    tunnel.sendall(tcp(port, 101, base, ACK | 1, window=0))
    assert reply(tunnel) == (port, base, 102, ACK, b"")
    assert server.recv(1) == b""
    server.sendall(b"answer")
    server.shutdown(SHUT_WR)
    quiet(tunnel, seconds=0.15)
    tunnel.sendall(tcp(port, 102, base, window=32768))
    assert reply(tunnel) == (port, base, 102, PUSH | ACK, b"answer")
    assert reply(tunnel) == (port, (base + 6) & MASK, 102, ACK | 1, b"")
    tunnel.sendall(tcp(port, 102, base + 7))
    quiet(tunnel)
    print("PASS · Server EOF while the download window is closed")


def gap(ctx, tunnel):
    port, server, base = open_flow(ctx, tunnel)
    data = bytes(range(256)) * 16
    server.sendall(data)
    assert reply(tunnel) == (port, base, 101, PUSH | ACK, data)
    # A window update is not a duplicate ACK. Resend only unacknowledged
    # bytes, respecting the receiver's current advertised window.
    ack = tcp(port, 101, base + 256, window=901)
    tunnel.sendall(ack * 3)
    quiet(tunnel)
    repeat = (port, (base + 256) & MASK, 101, PUSH | ACK, data[256:1157])
    for _ in range(2):
        tunnel.sendall(ack * 3)
        assert reply(tunnel) == repeat
        quiet(tunnel, seconds=0.2)
    tunnel.sendall(ack * 6)
    quiet(tunnel)
    tunnel.sendall(tcp(port, 101, base + len(data)))
    server.sendall(b"tail")
    assert reply(tunnel) == (port, (base + len(data)) & MASK, 101, PUSH | ACK, b"tail")
    print("PASS · Bounded duplicate ACK recovery, partial prefix, no extra sequence advance")


def downloads(ctx, tunnel):
    # Each flow uses its own server port. Expect arbitrary interleaving and
    # packet boundaries but exact per-flow bytes and sequence numbers.
    flows = [open_flow(ctx, tunnel) for _ in range(4)]
    bases = {port: base for port, _, base in flows}
    received = dict.fromkeys(bases, 0)
    bodies = {}
    for i, (port, server, _) in enumerate(flows):
        body = b"".join(pack("!I", (i << 24) + j) for j in range(6001))
        bodies[port] = body
        server.sendall(body)

    def receive_to(target):
        while min(received.values()) < target:
            port, seq, ack, flags, data = reply(tunnel)
            offset = received[port]
            assert seq == (bases[port] + offset) & MASK and ack == 101
            assert flags == PUSH | ACK and data
            assert data == bodies[port][offset:offset + len(data)]
            received[port] += len(data)
            assert received[port] <= target, (port, received[port], target)

    def acknowledge(count, window=32768):
        tunnel.sendall(b"".join(tcp(port, 101, base + count, window=window)
                                for port, base in bases.items()))

    receive_to(INITIAL)
    quiet(tunnel)
    acknowledge(INITIAL)
    receive_to(3 * INITIAL)  # A quick cumulative ACK doubles the next allowance.
    quiet(tunnel, seconds=1.1)
    acknowledge(3 * INITIAL)  # A slow ACK halves it again.
    receive_to(4 * INITIAL)
    quiet(tunnel)
    acknowledge(3 * INITIAL + 512)  # A small advance releases exactly 512 bytes.
    partial = 4 * INITIAL + 512
    receive_to(partial)
    quiet(tunnel)
    acknowledge(partial, window=0)
    quiet(tunnel)
    acknowledge(partial, window=997)
    receive_to(partial + 997)
    quiet(tunnel)
    # Finish with a small advertised window to exercise repeated reopening.
    size = len(next(iter(bodies.values())))
    count = partial + 997
    while count < size:
        acknowledge(count, window=2048)
        count = min(count + 2048, size)
        receive_to(count)
    acknowledge(count)
    quiet(tunnel)
    print("PASS · Four 4 KiB first flights, fast/slow/partial ACKs, zero window, exact downloads")


def fast_download(ctx, tunnel):
    # No delay is injected. Each flow must prove its own fast delivery
    # beyond the 60 KiB setup used by the ordinary pressure test.
    flows = [open_flow(ctx, tunnel) for _ in range(9)]
    positions = {}
    for port, server, base in flows[:4]:
        for size in (4096, 8192, 16384, 32768, 8192):
            server.sendall(b"w" * size)
            remaining = size
            while remaining:
                p, seq, ack, flags, data = reply(tunnel)
                assert (p, seq, ack, flags) == (port, base, 101, PUSH | ACK)
                assert 0 < len(data) <= remaining and data == b"w" * len(data)
                remaining -= len(data)
                base = (base + len(data)) & MASK
            tunnel.sendall(tcp(port, 101, base, window=65535))
        positions[port] = base

    for _, server, _ in flows[:4]:
        server.sendall(b"f" * 65535)
    totals = dict.fromkeys(positions, 0)
    tunnel.settimeout(1)
    while min(totals.values()) < 65535:
        p, seq, ack, flags, data = reply(tunnel)
        assert (seq, ack, flags) == ((positions[p] + totals[p]) & MASK, 101, PUSH | ACK)
        assert data and data == b"f" * len(data)
        totals[p] += len(data)
        assert totals[p] <= 65535
    # Hold 262140 bytes behind closed windows past the fast lease.
    # Before any old bytes drain, four idle flows should get a single KiB.
    tunnel.sendall(b"".join(tcp(p, 101, base, window=0) for p, base in positions.items()))
    quiet(tunnel, seconds=.32)
    for p, server, base in flows[4:8]:
        server.sendall(b"s" * 1024)
        assert reply(tunnel) == (p, base, 101, PUSH | ACK, b"s" * 1024)
        tunnel.sendall(tcp(p, 101, base + 1024))
        if p == flows[4][0]:
            server.sendall(b"r" * 128)
            quiet(tunnel)  # Immediate ACK cannot buy another turn.
    waiter, other, start = flows[-1]
    other.sendall(b"n" * INITIAL)
    quiet(tunnel)
    tunnel.sendall(b"".join(tcp(p, 101, positions[p] + totals[p]) for p in positions))
    # The third full ACK can release just one byte of reserve before the
    # fourth returns all the bulk credit. Packet boundaries are immaterial.
    first, _, base = flows[4]
    expected = {first: ((base + 1024) & MASK, b"r" * 128), waiter: (start, b"n" * INITIAL)}
    while expected:
        p, seq, ack, flags, data = reply(tunnel)
        offset, body = expected[p]
        assert (seq, ack, flags) == (offset, 101, PUSH | ACK)
        assert data and data == body[:len(data)]
        next_seq = (offset + len(data)) & MASK
        if len(data) == len(body):
            del expected[p]
            tunnel.sendall(tcp(p, 101, next_seq))
        else:
            expected[p] = (next_seq, body[len(data):])
    quiet(tunnel)
    print("PASS · Four full windows, bounded small replies during downshift and FIFO resumption")


def shared_budget(ctx, tunnel):
    # Saturate the 48 KiB bulk allowance first. Sixteen more idle flows
    # can each carry a short response before the shared 64 KiB limit.
    flows = [open_flow(ctx, tunnel) for _ in range(30)]
    for i, (port, server, base) in enumerate(flows[:28]):
        body = bytes([i]) * (INITIAL if i < 12 else 1024)
        server.sendall(body)
        assert reply(tunnel) == (port, base, 101, PUSH | ACK, body)

    # Both are now readable but parked. Releasing just the first KiB must
    # wake the first waiter even while bulk remains blocked. A reset returns
    # its outstanding bytes and wakes the next waiter without another ACK.
    for i in (28, 29):
        flows[i][1].sendall(bytes([i]) * 1024)
        quiet(tunnel)
    for i, flags in ((28, ACK), (29, 4)):
        donor, _, offset = flows[i - 16]
        tunnel.sendall(tcp(donor, 101, offset + 1024, flags))
        port, _, base = flows[i]
        assert reply(tunnel) == (port, base, 101, PUSH | ACK, bytes([i]) * 1024)
        quiet(tunnel)
    print("PASS · 48 KiB bulk plus short responses, FIFO wakeup on ACK and reset")


def timer_recovery(ctx, tunnel):
    # Warm the timing estimate, then withhold ACKs on three unrelated
    # flows. Repeats must use the right prefix and respect a closed window.
    flows = [open_flow(ctx, tunnel) for _ in range(3)]
    expected = {}
    for i, (port, server, base) in enumerate(flows):
        server.sendall(b"warm")
        assert reply(tunnel) == (port, base, 101, PUSH | ACK, b"warm")
        base = (base + 4) & MASK
        tunnel.sendall(tcp(port, 101, base))
        data = bytes((i,)) * (4096 if i == 0 else 99)
        server.sendall(data)
        packet = (port, base, 101, PUSH | ACK, data)
        assert reply(tunnel) == packet
        if i == 0:
            tunnel.sendall(tcp(port, 101, base) * 2)
        elif i == 2:
            tunnel.sendall(tcp(port, 101, base, window=0))
            paused = packet
            continue
        expected[port] = packet
    quiet(tunnel, seconds=1.25)
    for _ in range(2):
        packet = reply(tunnel)
        assert packet == expected.pop(packet[0])
        tunnel.sendall(tcp(packet[0], 101, packet[1] + len(packet[4])))
    quiet(tunnel, seconds=.2)
    # Reopening a zero window rearms the deadline at the same ACK.
    tunnel.sendall(tcp(paused[0], 101, paused[1], window=51))
    quiet(tunnel, seconds=.2)
    assert reply(tunnel) == paused[:4] + (paused[4][:51],)
    tunnel.sendall(tcp(paused[0], 101, paused[1] + 99))
    quiet(tunnel)
    print("PASS · Timer recovery with zero or two duplicate ACKs, closed and reopened window")


def partial_gap(ctx, tunnel):
    port, server, base = open_flow(ctx, tunnel)
    server.sendall(b"w" * INITIAL)
    assert reply(tunnel) == (port, base, 101, PUSH | ACK, b"w" * INITIAL)
    base = (base + INITIAL) & MASK
    tunnel.sendall(tcp(port, 101, base))
    body = b"a" * INITIAL + b"b" * INITIAL
    server.sendall(body + b"tail")
    assert reply(tunnel) == (port, base, 101, PUSH | ACK, body)
    tunnel.sendall(tcp(port, 101, base) * 3)
    assert reply(tunnel) == (port, base, 101, PUSH | ACK, body[:INITIAL])
    # The second half has no three duplicates. Acknowledge the repeat only.
    tunnel.sendall(tcp(port, 101, base + INITIAL))
    quiet(tunnel, seconds=1.2)
    assert reply(tunnel) == (port, (base + INITIAL) & MASK, 101, PUSH | ACK, body[INITIAL:])
    tunnel.sendall(tcp(port, 101, base + len(body)))
    assert reply(tunnel) == (port, (base + len(body)) & MASK, 101, PUSH | ACK, b"tail")
    tunnel.sendall(tcp(port, 101, base + len(body) + 4))
    print("PASS · Missing 8 KiB recovered in two exact prefixes before releasing new data")


def shared_progress(ctx, tunnel):
    flows = [open_flow(ctx, tunnel) for _ in range(3)]
    held = []
    for (port, server, base), limit in zip(flows, (32768, 16384)):
        for size in ((4096, 8192, 16384, 32768) if limit == 32768 else (4096, 8192, 16384)):
            server.sendall(b"d" * size)
            remaining = size
            while remaining:
                p, seq, ack, flags, data = reply(tunnel)
                assert (p, seq, ack, flags) == (port, base, 101, PUSH | ACK)
                assert data == b"d" * len(data) and 0 < len(data) <= remaining
                remaining -= len(data)
                base = (base + len(data)) & MASK
            if size == limit:
                break
            tunnel.sendall(tcp(port, 101, base))
        held.append(tcp(port, 101, base))
    port, server, base = flows[-1]
    server.sendall(b"x" * 8192)
    for size in (1024, 1024, 2048, 2048, 2048):
        assert reply(tunnel) == (port, base, 101, PUSH | ACK, b"x" * size)
        quiet(tunnel, seconds=.18)
        base = (base + size) & MASK
        tunnel.sendall(tcp(port, 101, base))
    tunnel.sendall(b"".join(held))
    quiet(tunnel)
    print("PASS · Healthy flow advances 1/1/2/2/2 KiB at 180 ms while two stalled flows hold 48 KiB")


def udp_route(ctx, tunnel):
    udp = ctx.enter_context(socket(AF_INET, SOCK_DGRAM))
    udp.bind((LOOPBACK, 0))
    udp.settimeout(4)
    header = pack("!BBHHHBBH4s4s", 69, 0, 29, 7, 0, 64, 17, 0, SRC, DST)
    tunnel.sendall(header[:10] + pack("!H", checksum(header)) + header[12:]
                   + pack("!HHHH", PORT, udp.getsockname()[1], 9, 0) + b"?")
    query, peer = udp.recvfrom(100)
    assert query == b"?"
    return udp, peer


def fill_udp(udp, peer):
    for i in range(1536):
        udp.sendto(b"x" * 8192, peer)
        if i % 8 == 7:
            time.sleep(0.001)
    time.sleep(0.1)


def dns_burst(tunnel):
    # Non-recursive root questions sent only to a loopback address. No DNS
    # service needed. Use separate ports to tolerate asynchronous ICMP errors.
    target = inet_aton("127.29.44.53")
    ip = pack("!BBHHHBBH4s4s", 69, 0, 45, 7, 0, 64, 17, 0, SRC, target)
    ip = ip[:10] + pack("!H", checksum(ip)) + ip[12:]
    question = pack("!HHHHHHBHH", 1, 0, 1, 0, 0, 0, 0, 1, 1)
    start = time.monotonic()
    tunnel.sendall(b"".join(ip + pack("!HHHH", PORT + i, 53, 25, 0) + question
                            for i in range(3)))
    quiet(tunnel)
    return start


def dns_starters(ctx, tunnel):
    flows = [open_flow(ctx, tunnel) for _ in range(6)]
    bases = {port: base for port, _, base in flows}
    start = dns_burst(tunnel)
    for _, server, _ in flows:
        server.sendall(b"d" * INITIAL)

    def starter():
        port, seq, ack, flags, data = reply(tunnel)
        assert (seq, ack, flags, data) == (bases.pop(port), 101, PUSH | ACK, b"d" * 1460)
        return port, seq

    first, seq = starter()
    starter()
    quiet(tunnel, seconds=.08)
    # A duplicate is not progress. One byte of progress releases one slot.
    tunnel.sendall(tcp(first, 101, seq))
    quiet(tunnel)
    tunnel.sendall(tcp(first, 101, seq + 1, window=0))
    starter()
    quiet(tunnel)
    # No more input. The selector itself must unpark every remaining flow.
    for _ in range(3):
        starter()
    assert .5 <= time.monotonic() - start < 2
    assert not bases
    quiet(tunnel)
    print("PASS · DNS burst limits six fresh flows to two starts, wakes on ACK and deadline")


def aware_client(ctx, address, source="127.0.0.2"):
    tunnel = ctx.enter_context(create_connection(address, 4, source_address=(source, 0)))
    tunnel.setsockopt(IPPROTO_TCP, TCP_NODELAY, 1)
    read(tunnel, 4)
    return tunnel


def aware_ack_tail(address):
    with ExitStack() as ctx:
        tunnel = aware_client(ctx, address)
        port, server, base = open_flow(ctx, tunnel, window=65535)
        size = 48 * 1024
        server.sendall(b"t" * size)
        seen = first = 0
        while seen < size:
            p, seq, ack, flags, body = reply(tunnel)
            assert (p, seq, ack, flags) == (port, (base + seen) & MASK, 101, PUSH | ACK)
            assert body and body == b"t" * len(body)
            seen += len(body)
            if not first:
                first = seen
        # All packets were sent before the first ACK. No further payload
        # can provide another timing sample before the delayed tail ACK.
        assert 0 < first < seen == size
        tunnel.sendall(tcp(port, 101, base + first, window=65535))
        quiet(tunnel, seconds=.12)
        tunnel.sendall(tcp(port, 101, base + size, window=65535))
        fresh, peer, offset = open_flow(ctx, tunnel, window=65535)
        peer.sendall(b"x" * (INITIAL * 2))
        p, seq, ack, flags, data = reply(tunnel)
        assert (p, seq, ack, flags) == (fresh, offset, 101, PUSH | ACK)
        assert data == b"x" * INITIAL, ("late tail ACK", first, seen, len(data))
        quiet(tunnel)
    print("PASS · Slow cumulative tail ACK cancels Aware startup after a quick first ACK")


def aware_dns_backoff(address):
    with ExitStack() as ctx:
        tunnel = aware_client(ctx, address)
        port, server, base = open_flow(ctx, tunnel)
        flows = [open_flow(ctx, tunnel) for _ in range(6)]
        bases = {p: seq for p, _, seq in flows}
        dns_burst(tunnel)
        server.sendall(b"a" * 1024)
        assert reply(tunnel) == (port, base, 101, PUSH | ACK, b"a" * 1024)
        quiet(tunnel, seconds=.12)
        tunnel.sendall(tcp(port, 101, base + 1024))
        # Use the SYN-ACK as a barrier before making all six sockets readable.
        open_flow(ctx, tunnel)
        for _, peer, _ in flows:
            peer.sendall(b"d" * INITIAL)
        for _ in range(2):
            p, seq, ack, flags, data = reply(tunnel)
            assert (seq, ack, flags, data) == (bases.pop(p), 101, PUSH | ACK, b"d" * 1460)
        quiet(tunnel, seconds=.08)
    print("PASS · Aware backoff during a DNS burst restores the two-start gate")


def aware_startup(address):
    # All clients connect to the same listener. Only A's explicit Aware
    # hint on the outer loopback socket may opt in to a large first flight.

    def first_flight(ctx, tunnel, count, expected, size=65536):
        flows = [open_flow(ctx, tunnel, window=65535) for _ in range(count)]
        bases = {p: base for p, _, base in flows}
        bodies = {p: bytes([i]) * size for i, (p, _, _) in enumerate(flows)}
        for p, server, _ in flows:
            server.sendall(bodies[p])
        # Withhold all ACKs. Validate each flow independently of packet
        # boundaries and interleaving, including a possible sequence wrap.
        seen = dict.fromkeys(bases, 0)
        while min(seen.values()) < expected:
            p, seq, ack, flags, data = reply(tunnel)
            offset = seen[p]
            assert (seq, ack, flags) == ((bases[p] + offset) & MASK, 101, PUSH | ACK)
            assert data and data == bodies[p][offset:offset + len(data)]
            seen[p] += len(data)
            assert seen[p] <= expected, (p, seen[p], expected)
        quiet(tunnel)

    with ExitStack() as ctx:
        fixed = aware_client(ctx, address)
        normal = aware_client(ctx, address, LOOPBACK)
        other = aware_client(ctx, address, "127.0.0.5")
        first_flight(ctx, fixed, 4, 65535)
        first_flight(ctx, normal, 4, INITIAL)
        first_flight(ctx, other, 1, INITIAL)
    print("PASS · Four full Aware windows isolated from concurrent ordinary and unknown clients")

    with ExitStack() as ctx:
        tunnel = aware_client(ctx, address)
        dns_burst(tunnel)
        first_flight(ctx, tunnel, 6, INITIAL, size=INITIAL)
    with ExitStack() as ctx:
        tunnel = aware_client(ctx, address)
        port, server, base = open_flow(ctx, tunnel, window=0)
        server.sendall(b"w" * INITIAL)
        quiet(tunnel)
        tunnel.sendall(tcp(port, 101, base, window=1733))
        assert reply(tunnel) == (port, base, 101, PUSH | ACK, b"w" * 1733)
        quiet(tunnel)
    print("PASS · Fixed Aware bypasses DNS start limits and respects zero and small windows")

    # A 1 KiB reply cannot qualify for LR7's sustained fast mode. Only a
    # clean ACK can preserve startup eligibility across a 250 ms lease.
    for case in ("clean", "missing", "slow", "repeat", "reset"):
        with ExitStack() as ctx:
            tunnel = aware_client(ctx, address)
            port, server, base = open_flow(ctx, tunnel, window=65535)
            body = b"r" * 1024
            server.sendall(body)
            packet = port, base, 101, PUSH | ACK, body
            assert reply(tunnel) == packet
            if case == "repeat":
                tunnel.sendall(tcp(port, 101, base, window=65535) * 3)
                assert reply(tunnel) == packet
            if case == "slow":
                quiet(tunnel, seconds=.12)
            if case == "reset":
                tunnel.sendall(tcp(port, 101, base, flags=4))
                assert server.recv(1) == b""
            elif case != "missing":
                tunnel.sendall(tcp(port, 101, base + len(body), window=65535))
            if case in ("clean", "missing", "reset"):
                quiet(tunnel, seconds=.32)
            first_flight(ctx, tunnel, 1, 65535 if case == "clean" else INITIAL)
    print("PASS · Aware idle restart, fallback after missing or late ACK, retransmission and reset")


def udp_expiry(ctx, tunnel):
    udp, peer = udp_route(ctx, tunnel)
    fill_udp(udp, peer)
    markers = [bytes([i]) * 1100 for i in range(14)]
    for marker in markers:
        udp.sendto(marker, peer)
    # The first refused marker expires without any stream writes. Reading
    # resumes before a second one can expire, retaining the rest in order.
    time.sleep(1.25)
    received = []
    while select([tunnel], [], [], .15)[0]:
        ip = read(tunnel, 20)
        assert ip[9] == 17
        payload = read(tunnel, int.from_bytes(ip[2:4], "big") - 20)[8:]
        if payload != b"x" * 8192:
            received.append(payload)
    assert any(received == markers[:i] + markers[i + 1:] for i in range(len(markers)))
    udp.sendto(b"fresh", peer)
    assert read(tunnel, 33)[28:] == b"fresh"
    quiet(tunnel)
    print("PASS · Persistent saturation expires one blocked response, resumes its socket")


def saturation(ctx, tunnel):
    # With a shared flight cap, TCP alone cannot fill the 1 MiB output
    # queue. Preload independent UDP datagrams, then overlap an upload ACK
    # and a blocked download which share the packetizer.
    port, server, base = open_flow(ctx, tunnel)
    stalled, peer_socket, start = open_flow(ctx, tunnel)
    prefix = bytes(range(256)) * 16
    peer_socket.sendall(prefix)
    replay = (stalled, start, 101, PUSH | ACK, prefix)
    assert reply(tunnel) == replay
    udp, peer = udp_route(ctx, tunnel)
    tiny, destination = udp_route(ctx, tunnel)
    closing, remote, end = open_flow(ctx, tunnel)
    paused, closed, fin = open_flow(ctx, tunnel)
    payload = b"x" * 8192
    fill_udp(udp, peer)
    # Small packets on one socket must retain FIFO order across a full
    # client buffer. More than one full-size datagram worth forces a refusal.
    markers = [bytes([i]) * 1100 for i in range(14)]
    for marker in markers:
        udp.sendto(marker, peer)
    time.sleep(.05)
    # A second socket uses the <1128 B remainder down to <32 B. Even
    # ACK/FIN (40 B) cannot be enqueued. Stop the server half first.
    for _ in range(48):
        tiny.sendto(b"tiny", destination)
    time.sleep(.05)
    remote.shutdown(SHUT_WR)
    closed.shutdown(SHUT_WR)
    time.sleep(.05)
    tunnel.sendall(tcp(paused, 101, fin, window=0))
    # The pending first send and the requested repeat must both wait for
    # the writable event. Only a successful repeat may use an attempt.
    dup = tcp(stalled, 101, start)
    tunnel.sendall(dup * 3)
    server.sendall(b"d" * INITIAL)
    time.sleep(0.1)
    tunnel.sendall(tcp(port, 101, base, PUSH | ACK, b"u", window=0))
    assert read(server, 1) == b"u"
    time.sleep(0.05)
    tunnel.sendall(tcp(port, 102, base, PUSH | ACK, b"v", window=0))
    assert read(server, 1) == b"v"
    time.sleep(.05)
    repeated = 0
    controls = []
    received = []
    while select([tunnel], [], [], 0.2)[0]:
        ip = read(tunnel, 20)
        if ip[9] == 17:
            datagram = read(tunnel, int.from_bytes(ip[2:4], "big") - 20)[8:]
            if datagram not in (payload, b"tiny"):
                received.append(datagram)
            continue
        packet = reply(tunnel, ip)
        if packet == replay:
            repeated += 1
        else:
            controls.append(packet)
    assert sorted(controls) == sorted([(port, base, 103, ACK, b""),
                                       (closing, end, 101, ACK | 1, b"")]), controls
    tunnel.sendall(tcp(closing, 101, end + 1, ACK | 1))
    assert reply(tunnel) == (closing, (end + 1) & MASK, 102, ACK, b"")
    # A FIN held behind a zero window cannot block the opposite-direction
    # ACK. Only reopening releases the original FIN, at the original sequence.
    tunnel.sendall(tcp(paused, 101, fin, PUSH | ACK, b"a", window=0))
    assert read(closed, 1) == b"a"
    assert reply(tunnel) == (paused, fin, 102, ACK, b"")
    tunnel.sendall(tcp(paused, 102, fin))
    assert reply(tunnel) == (paused, fin, 102, ACK | 1, b"")
    tunnel.sendall(tcp(paused, 102, fin + 1))
    assert received == markers, "UDP response lost, duplicated or reordered"
    assert repeated == 1
    tunnel.sendall(dup * 3)
    assert reply(tunnel) == replay
    quiet(tunnel, seconds=.2)
    tunnel.sendall(dup * 3)
    quiet(tunnel)
    tunnel.sendall(tcp(stalled, 101, start + len(prefix)))
    for offset, size in ((0, 1000), (1000, INITIAL - 1000)):
        tunnel.sendall(tcp(port, 103, base + offset, window=size))
        assert reply(tunnel) == (port, (base + offset) & MASK, 103, PUSH | ACK, b"d" * size)
        quiet(tunnel)
    tunnel.sendall(tcp(port, 103, base + INITIAL))
    server.sendall(b"tail")
    assert reply(tunnel) == (port, (base + INITIAL) & MASK, 103, PUSH | ACK, b"tail")
    quiet(tunnel)
    print("PASS · Full buffer, ordered UDP resume, TCP writable retry, deferred body and refreshed ACK")


def pressure(ctx, tunnel):
    # Warm each flow up separately, then withhold reads while 6 MiB of
    # replies compete for one shared 64 KiB payload allowance.
    bases, bodies, servers = {}, {}, {}
    for index in range(96):
        port, server, base = open_flow(ctx, tunnel)
        server.setsockopt(IPPROTO_TCP, TCP_NODELAY, 1)
        block = bytes([index]) * 65535
        for size in (4096, 8192, 16384, 32768):
            server.sendall(block[:size])
            seen = 0
            while seen < size:
                p, seq, ack, flags, body = reply(tunnel)
                assert (p, seq, ack, flags) == (port, base, 101, PUSH | ACK)
                assert body and body == block[:len(body)]
                base = (base + len(body)) & MASK
                seen += len(body)
            tunnel.sendall(tcp(port, 101, base, window=65535))
        bases[port], bodies[port], servers[port] = base, block + b"tail", server

    for p, server in servers.items():
        server.sendall(bodies[p])
    time.sleep(0.2)
    # Uploads must still work while some downstream flows are parked.
    tunnel.sendall(b"".join(tcp(p, 101, base, PUSH | ACK, b"a", window=65535)
                            for p, base in bases.items()))
    for server in servers.values():
        assert read(server, 1) == b"a"
    received = dict.fromkeys(bases, 0)
    acked = set()
    finished = 0
    before_resume = 0
    while finished < len(bases):
        p, seq, ack, flags, body = reply(tunnel)
        offset = received[p]
        assert seq == (bases[p] + offset) & MASK and ack in (101, 102)
        if ack == 102:
            if p not in acked:
                acked.add(p)
                if len(acked) == len(bases):
                    assert 0 < before_resume <= 65536
                    tunnel.sendall(b"".join(tcp(q, 102, bases[q] + n, window=65535)
                                            for q, n in received.items() if n))
        if not body:
            assert flags == ACK
            continue
        assert flags == PUSH | ACK and body == bodies[p][offset:offset + len(body)]
        received[p] += len(body)
        if len(acked) < len(bases):
            before_resume += len(body)
            assert before_resume <= 65536
        else:
            tunnel.sendall(tcp(p, 102, bases[p] + received[p], window=65535))
        if received[p] == len(bodies[p]):
            finished += 1
    assert acked == bases.keys()
    quiet(tunnel)
    print(f"PASS · {len(bases)} full-duplex flows and {sum(received.values())} bytes after warmup")


def connect(proc, address):
    for _ in range(60):
        if proc.poll() is not None:
            raise RuntimeError("Relay exited")
        try:
            return create_connection(address, 4)
        except ConnectionRefusedError:
            time.sleep(0.05)
    raise RuntimeError("Relay startup timed out")


def queued_reconnects(proc, address):
    # Test only this child relay on Linux. Queue several connections before
    # one readiness event, as can happen during rapid discovery and retries.
    with ExitStack() as ctx:
        proc.send_signal(signal.SIGSTOP)
        try:
            _, status = os.waitpid(proc.pid, os.WUNTRACED)
            assert os.WIFSTOPPED(status)
            peers = [ctx.enter_context(create_connection(address, 4)) for _ in range(4)]
        finally:
            proc.send_signal(signal.SIGCONT)
        ids = [int.from_bytes(read(peer, 4), "big") for peer in peers]
        assert ids == list(range(ids[0], ids[0] + len(peers)))
    print("PASS · All queued reconnects received their four-byte IDs")


def aware_stats(binary):
    # A new process so the first change does not wait for the 30 s interval.
    with socket() as temp:
        temp.bind((LOOPBACK, 0))
        address = temp.getsockname()
    with tempfile.TemporaryFile() as log:
        proc = subprocess.Popen([str(binary), "relay", "-p", str(address[1])],
                                env=dict(os.environ, WGNI_UDP_STATS="1"),
                                stdout=log, stderr=subprocess.STDOUT)
        try:
            with ExitStack() as ctx:
                with connect(proc, address) as probe:
                    read(probe, 4)
                tunnel = ctx.enter_context(create_connection(address, 4, source_address=("127.0.0.2", 0)))
                read(tunnel, 4)
                dns_burst(tunnel)
                port, server, base = open_flow(ctx, tunnel, window=65535)
                server.sendall(b"s" * INITIAL)
                assert reply(tunnel) == (port, base, 101, PUSH | ACK, b"s" * INITIAL)
                tunnel.sendall(tcp(port, 101, base + INITIAL))
                quiet(tunnel, seconds=.1)
        finally:
            proc.terminate()
            proc.wait(timeout=3)
        log.seek(0)
        lines = log.read().splitlines()
    assert all(re.fullmatch(rb"[0-9:. -]+ INFO (?:Tcp|Udp|Aware)Stats: (?:[a-z_]+=\d+ ?)+", line)
               for line in lines)
    aware = [line for line in lines if b"AwareStats" in line]
    assert len(aware) == 1 and aware[0].endswith(
        b"starts=1 clean_idle=0 slow_ack=0 retransmit=0 expired_busy=0 aborted=0 dns_bypass=1")
    print("PASS · Fixed Aware reports the first start and DNS bypass with numeric counters")


def stats_only(binary):
    with socket() as temp:
        temp.bind((LOOPBACK, 0))
        address = temp.getsockname()
    with tempfile.TemporaryFile() as log:
        proc = subprocess.Popen([str(binary), "relay", "-p", str(address[1])],
                                env=dict(os.environ, WGNI_UDP_STATS="1"),
                                stdout=log, stderr=subprocess.STDOUT)
        try:
            with ExitStack() as ctx:
                tunnel = ctx.enter_context(connect(proc, address))
                tunnel.setsockopt(SOL_SOCKET, SO_RCVBUF, 8192)
                read(tunnel, 4)
                port, server, base = open_flow(ctx, tunnel)
                server.sendall(b"s" * INITIAL)
                assert reply(tunnel) == (port, base, 101, PUSH | ACK, b"s" * INITIAL)
                tunnel.sendall(tcp(port, 101, base + INITIAL))
                udp, peer = udp_route(ctx, tunnel)
                fill_udp(udp, peer)
                for _ in range(16):
                    udp.sendto(b"old" * 400, peer)
                time.sleep(.05)
            # Disconnect while a response is parked. The old deadline must
            # neither terminate the selector nor leak data to the next client.
            with connect(proc, address) as replacement:
                read(replacement, 4)
                quiet(replacement, seconds=1.1)
        finally:
            proc.terminate()
            proc.wait(timeout=3)
        log.seek(0)
        lines = log.read().splitlines()
    # An initial zero snapshot does not consume the 30-second interval.
    # No other logger targets, addresses or query contents may appear.
    names = (b"send_would_block send_retries send_recovered send_errors read_errors "
             b"queue_drops client_drops client_deferred client_recovered client_expired").split()
    pattern = rb"[0-9:. -]+ INFO UdpStats: " + b" ".join(k + rb"=(\d+)" for k in names)
    assert len(lines) == 4
    tcp_names = (b"unacked_bytes peak_unacked_bytes limit_hits ack_samples last_ack_ms "
                 b"max_ack_ms fast_clients fast_entries fast_exits").split()
    tcp_pattern = rb"[0-9:. -]+ INFO TcpStats: " + b" ".join(k + rb"=(\d+)" for k in tcp_names)
    tcp_rows = [re.fullmatch(tcp_pattern, line).groups() for line in lines if b"TcpStats" in line]
    assert len(tcp_rows) == 2 and all(n == b"0" for n in tcp_rows[0])
    assert tcp_rows[1][:3] == (b"4096", b"4096", b"1")
    snapshots = [re.fullmatch(pattern, line).groups() for line in lines if b"UdpStats" in line]
    assert len(snapshots) == 2
    assert all(n == b"0" for n in snapshots[0])
    assert int(snapshots[1][names.index(b"client_drops")]) > 0
    print("PASS · Clean reconnect with pending UDP and numeric-only zero and changed counters")


def main():
    binary = Path(os.environ["GNIREHTET_LINUX"]) / "gnirehtet"
    with socket() as temp:
        temp.bind((LOOPBACK, 0))
        address = temp.getsockname()
    tests = [control_loss, downloads, half_close, paused_half_close, server_fin_loss, gap, shared_budget,
             timer_recovery, partial_gap, shared_progress, fast_download]
    if os.environ.get("WGNI_TEST_RELAY_PRESSURE") == "1":
        tests.extend([pressure, saturation, udp_expiry])
    tests.append(dns_starters)
    with tempfile.TemporaryFile() as log:
        proc = subprocess.Popen([str(binary), "relay", "-p", str(address[1])],
                                stdout=log, stderr=subprocess.STDOUT)
        try:
            for test in tests:
                with ExitStack() as ctx:
                    if test in (pressure, saturation, udp_expiry):
                        tunnel = ctx.enter_context(socket())
                        tunnel.settimeout(4)
                        tunnel.setsockopt(SOL_SOCKET, SO_RCVBUF, 8192)
                        tunnel.connect(address)
                    else:
                        tunnel = ctx.enter_context(connect(proc, address))
                    tunnel.setsockopt(IPPROTO_TCP, TCP_NODELAY, 1)
                    read(tunnel, 4)  # gnirehtet client ID
                    test(ctx, tunnel)
            aware_startup(address)
            aware_ack_tail(address)
            aware_dns_backoff(address)
            queued_reconnects(proc, address)
        finally:
            proc.terminate()
            proc.wait(timeout=3)
        if pressure in tests:
            log.seek(0)
            output = log.read()
            count = output.count(b"Client buffer full")
            assert count > 0, "Kernel buffered the entire burst, deferred path untested"
            # A UDP refusal is counted separately from a deferred TCP write.
            # The first report is immediate. Later increments can be batched.
            reports = re.findall(rb"UdpStats.*client_drops=(\d+)", output)
            assert reports and int(reports[-1]) > 0, "Missing UDP client saturation counter"
            print(f"PASS · {count} TCP deferrals and at least {int(reports[-1])} UDP drops reported")
            stats_only(binary)
            aware_stats(binary)


if __name__ == "__main__":
    main()
