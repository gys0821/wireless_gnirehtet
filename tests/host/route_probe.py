"""WGNI P0 controlled echo server and Termux direct-path client. Python stdlib only."""

import argparse
import ipaddress
import re
import selectors
import socket
import sys
import time
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor


LINE = re.compile(rb"WGNI-P0 ([DVXY]) ([a-zA-Z0-9_-]{1,48})\n")
MAX_LINE = len(b"WGNI-P0 X ") + 48 + 1
MAX_CLIENTS = 32
MAX_EGRESSES = 64
IDLE = 6.0
TIMEOUT = 1.5
INTERVAL = 2.0


def log(message):
    print(message, flush=True)


class Evidence:
    """Retain source addresses in memory only for the lifetime of this server."""

    def __init__(self, emit):
        self.emit = emit
        self.started = time.monotonic()
        self.names = {}
        self.counts = Counter()

    def accept(self, source, protocol, line):
        match = LINE.fullmatch(line)
        if not match:
            return False
        if source not in self.names:
            if len(self.names) >= MAX_EGRESSES:
                return False
            self.names[source] = f"E{len(self.names) + 1}"
        name = self.names[source]
        role = match[1].decode("ascii")
        key = (role, protocol, name)
        self.counts[key] += 1
        # Only the lane and round of D/V are useful. Never log a supplied ID.
        suffix = re.search(rb"-([TU][PN][1-9][0-9]{0,2})$", match[2])
        number = f" request={suffix[1].decode('ascii')}" if role in "DV" and suffix else ""
        self.emit(f"+{time.monotonic() - self.started:.2f}s {role} {protocol} {name}"
                  f"{number} count={self.counts[key]}")
        return True


def serve(bind, port, *, emit=log, ready=None, stop=None, reuse_test=False):
    evidence = Evidence(emit)
    clients = {}
    held = None
    with (socket.socket() as listener, socket.socket(type=socket.SOCK_DGRAM) as udp,
          selectors.DefaultSelector() as events):
        listener.bind((bind, port))
        endpoint = listener.getsockname()
        udp.bind(endpoint)
        listener.listen(MAX_CLIENTS)
        for sock in (listener, udp):
            sock.setblocking(False)
            events.register(sock, selectors.EVENT_READ)

        def close(conn):
            events.unregister(conn)
            del clients[conn]
            conn.close()

        def read_tcp(conn):
            data = conn.recv(MAX_LINE + 1)
            if not data:
                return close(conn)
            pending, expiry = clients[conn]
            pending += data
            while b"\n" in pending:
                line, _, pending = pending.partition(b"\n")
                line += b"\n"
                if not evidence.accept(conn.getpeername()[0], "TCP", line):
                    return close(conn)
                conn.sendall(line)
                expiry = time.monotonic() + IDLE
            # Partial bytes cannot extend the timeout or grow the buffer unboundedly.
            if len(pending) >= MAX_LINE:
                return close(conn)
            clients[conn] = pending, expiry

        emit(f"Listening on TCP and UDP port {endpoint[1]}. Egress aliases reset on restart.")
        if ready:
            ready(endpoint)
        try:
            while stop is None or not stop.is_set():
                for key, _ in events.select(0.2):
                    sock = key.fileobj
                    try:
                        if sock is listener:
                            conn, _ = listener.accept()
                            if len(clients) >= MAX_CLIENTS:
                                conn.close()
                                continue
                            conn.setblocking(False)
                            events.register(conn, selectors.EVENT_READ)
                            clients[conn] = b"", time.monotonic() + IDLE
                        elif sock is udp:
                            data, peer = udp.recvfrom(MAX_LINE + 1)
                            if not evidence.accept(peer[0], "UDP", data):
                                continue
                            if reuse_test and data.startswith(b"WGNI-P0 X "):
                                # Keep only one synthetic datagram. Release it only to
                                # its original endpoint if a Y arrives on the same tuple.
                                held = peer, data, time.monotonic() + 12
                                emit("reuse: holding X for up to 12s")
                                continue
                            if reuse_test and data.startswith(b"WGNI-P0 Y "):
                                if held and held[0] == peer and time.monotonic() < held[2]:
                                    udp.sendto(held[1], held[0])
                                    held = None
                                    emit("reuse: released X, suppressed Y echo")
                                    continue
                                emit("reuse: no matching X, normal Y echo")
                            udp.sendto(data, peer)
                        else:
                            read_tcp(sock)
                    except OSError:
                        # Drop a blocked response instead of queuing writes.
                        if sock in clients:
                            close(sock)
                now = time.monotonic()
                if held and now >= held[2]:
                    held = None
                    emit("reuse: expired X")
                for conn, (_, expiry) in list(clients.items()):
                    if now >= expiry:
                        close(conn)
        finally:
            for conn in list(clients):
                close(conn)
            for (role, protocol, name), count in sorted(evidence.counts.items()):
                emit(f"total {role} {protocol} {name} count={count}")


class Lane:
    def __init__(self, tag):
        self.tag = tag
        self.tcp = tag[0] == "T"
        self.persistent = tag[1] == "P"
        self.sock = None
        self.attempts = self.echoes = self.reused = 0

    def close(self):
        if self.sock is not None:
            self.sock.close()
            self.sock = None

    def request(self, endpoint, run_id, deadline):
        self.attempts += 1
        line = f"WGNI-P0 D {run_id}-{self.tag}{self.attempts}\n".encode("ascii")
        reused = self.sock is not None

        def budget():
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise socket.timeout()
            self.sock.settimeout(remaining)

        ok = False
        try:
            if not reused:
                self.sock = socket.socket(type=socket.SOCK_STREAM if self.tcp else socket.SOCK_DGRAM)
                budget()
                self.sock.connect(endpoint)
            budget()
            self.sock.sendall(line)
            response = b""
            while len(response) < len(line):
                budget()
                chunk = self.sock.recv(MAX_LINE + 1)
                if not chunk:
                    break
                response += chunk
                if not self.tcp or b"\n" in response:
                    break
            ok = response == line
            if ok:
                self.echoes += 1
                self.reused += int(reused)
            return ok
        except OSError:
            return False
        finally:
            if not ok or not self.persistent:
                self.close()


def direct(endpoint, rounds, *, emit=log, interval=INTERVAL):
    lanes = [Lane(tag) for tag in ("TP", "TN", "UP", "UN")]
    run_id = uuid.uuid4()
    started = time.monotonic()
    try:
        with ThreadPoolExecutor(max_workers=4) as workers:
            for i in range(rounds):
                time.sleep(max(0, started + i * interval - time.monotonic()))
                deadline = time.monotonic() + TIMEOUT
                jobs = [workers.submit(lane.request, endpoint, run_id, deadline) for lane in lanes]
                results = [f"{lane.tag}={'ok' if job.result() else 'fail'}"
                           for lane, job in zip(lanes, jobs)]
                emit(f"+{time.monotonic() - started:.2f}s D round={i + 1} " + " ".join(results))
    finally:
        for lane in lanes:
            lane.close()
            emit(f"D {lane.tag} try={lane.attempts} echo={lane.echoes} reused={lane.reused}"
                 f" fail={lane.attempts - lane.echoes}")
    return all(lane.echoes == rounds for lane in lanes)


def ipv4(value):
    try:
        address = ipaddress.IPv4Address(value)
    except ValueError:
        raise argparse.ArgumentTypeError("Supply a numeric IPv4 address.") from None
    if address.is_unspecified or address.is_multicast or address.is_reserved:
        raise argparse.ArgumentTypeError("Supply an explicit unicast IPv4 address.")
    return str(address)


def main():
    warning = "Use a controlled host and firewall TCP and UDP to your test sources. Bind an explicit IPv4."
    parser = argparse.ArgumentParser(description=__doc__, epilog=warning)
    modes = parser.add_subparsers(dest="mode", required=True)
    server = modes.add_parser("serve", help="echo only WGNI P0 lines", description=warning)
    server.add_argument("--reuse-test", action="store_true",
                        help="UDP only: hold X until Y reuses its endpoint. Suppress that Y echo.")
    client = modes.add_parser("direct", help="run D in Termux outside the VPN",
                              description="T/U = TCP/UDP, P/N = persistent/new. Two seconds per round.")
    for mode in (server, client):
        mode.add_argument("ip", type=ipv4, metavar="BIND_IP" if mode is server else "SERVER_IP")
        mode.add_argument("--port", type=int, default=31417, help="TCP and UDP port (default 31417)")
    client.add_argument("--rounds", type=int, default=60, help="1 to 60 (default 60)")
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("port must be 1 to 65535")
    if args.mode == "serve":
        serve(args.ip, args.port, reuse_test=args.reuse_test)
    else:
        if not 1 <= args.rounds <= 60:
            parser.error("rounds must be 1 to 60")
        return 0 if direct((args.ip, args.port), args.rounds) else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
    except OSError:
        sys.exit("Socket or output error. Check local addresses, ports and permissions.")
