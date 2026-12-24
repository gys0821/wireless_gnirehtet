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


def open_flow(ctx, tunnel, isn=100, retry_syn=False):
    listener = ctx.enter_context(socket())
    listener.bind((LOOPBACK, 0))
    listener.listen()
    listener.settimeout(4)
    port = listener.getsockname()[1]
    syn = tcp(port, isn, 0, SYN)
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
    tunnel.sendall(tcp(port, isn + 1, ack))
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
    udp = ctx.enter_context(socket(AF_INET, SOCK_DGRAM))
    udp.bind((LOOPBACK, 0))
    udp.settimeout(4)
    payload = b"x" * 8192
    header = pack("!BBHHHBBH4s4s", 69, 0, 29, 7, 0, 64, 17, 0, SRC, DST)
    tunnel.sendall(header[:10] + pack("!H", checksum(header)) + header[12:]
                   + pack("!HHHH", PORT, udp.getsockname()[1], 9, 0) + b"?")
    query, peer = udp.recvfrom(100)
    assert query == b"?"
    for i in range(1536):
        udp.sendto(payload, peer)
        if i % 8 == 7:
            time.sleep(0.001)
    time.sleep(0.1)
    # The pending first send and the requested repeat must both wait for
    # the writable event. Only a successful repeat may use an attempt.
    dup = tcp(stalled, 101, start)
    tunnel.sendall(dup * 3)
    server.sendall(b"d" * INITIAL)
    time.sleep(0.1)
    tunnel.sendall(tcp(port, 101, base, PUSH | ACK, b"u", window=0))
    assert read(server, 1) == b"u"
    time.sleep(0.05)
    repeated = 0
    while select([tunnel], [], [], 0.2)[0]:
        ip = read(tunnel, 20)
        if ip[9] == 17:
            assert read(tunnel, int.from_bytes(ip[2:4], "big") - 20)[8:] == payload
            continue
        packet = reply(tunnel, ip)
        if packet == replay:
            repeated += 1
        else:
            assert packet == (port, base, 102, ACK, b"")
    assert repeated == 1
    tunnel.sendall(dup * 3)
    assert reply(tunnel) == replay
    quiet(tunnel, seconds=.2)
    tunnel.sendall(dup * 3)
    quiet(tunnel)
    tunnel.sendall(tcp(stalled, 101, start + len(prefix)))
    for offset, size in ((0, 1000), (1000, INITIAL - 1000)):
        tunnel.sendall(tcp(port, 102, base + offset, window=size))
        assert reply(tunnel) == (port, (base + offset) & MASK, 102, PUSH | ACK, b"d" * size)
        quiet(tunnel)
    tunnel.sendall(tcp(port, 102, base + INITIAL))
    server.sendall(b"tail")
    assert reply(tunnel) == (port, (base + INITIAL) & MASK, 102, PUSH | ACK, b"tail")
    quiet(tunnel)
    print("PASS · Full buffer, writable retry, two accepted repeats, deferred body and refreshed ACK")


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


def main():
    binary = Path(os.environ["GNIREHTET_LINUX"]) / "gnirehtet"
    with socket() as temp:
        temp.bind((LOOPBACK, 0))
        address = temp.getsockname()
    tests = [control_loss, downloads, half_close, paused_half_close, gap, shared_budget,
             timer_recovery, partial_gap, shared_progress]
    if os.environ.get("WGNI_TEST_RELAY_PRESSURE") == "1":
        tests.extend([pressure, saturation])
    with tempfile.TemporaryFile() as log:
        proc = subprocess.Popen([str(binary), "relay", "-p", str(address[1])],
                                stdout=log, stderr=subprocess.STDOUT)
        try:
            for test in tests:
                with ExitStack() as ctx:
                    if test in (pressure, saturation):
                        tunnel = ctx.enter_context(socket())
                        tunnel.settimeout(4)
                        tunnel.setsockopt(SOL_SOCKET, SO_RCVBUF, 8192)
                        tunnel.connect(address)
                    else:
                        tunnel = ctx.enter_context(connect(proc, address))
                    tunnel.setsockopt(IPPROTO_TCP, TCP_NODELAY, 1)
                    read(tunnel, 4)  # gnirehtet client ID
                    test(ctx, tunnel)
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


if __name__ == "__main__":
    main()
