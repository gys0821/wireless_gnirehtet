#!/usr/bin/env python3
"""One authenticated local OpenVPN TCP stream to one NordVPN server."""
import argparse
import asyncio
import contextlib
import fcntl
import getpass
import hmac
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from nord_profile import SERVER_PORTS, convert

HOST = "127.0.0.1"
CONTROL = 31419
PORT = 31420
READ_TIMEOUT = 150
WRITE_TIMEOUT = 30
CLOSE_TIMEOUT = 2
# Keep preview credentials and bridge shutdown tickets separate. The regular
# Termux relay also stores its PIN and launch mode in the parent directory.
ROOT = Path.home() / ".config" / "wgni" / "openvpn"
CONFIG = ROOT / "bridge.json"
LOCK = ROOT / "bridge.lock"
TICKET = ROOT / "bridge.session"
ZERO = "0" * 32


def mac(key, body):
    return hmac.digest(key, body, "sha256").hex().encode()


def proxy_token(key):
    return mac(key, b"WGNI-PROXY-1")


def profile(source, port, key):
    # Losing the proxy option still leaves only a loopback destination.
    base, endpoint = convert(source, 1)
    return (base.rstrip() + f"\nhttp-proxy {HOST} {port}\n"
            f"http-proxy-option CUSTOM-HEADER X-WGNI {proxy_token(key).decode()}\n", endpoint)


def allowed(head, token):
    if len(head) > 4096 or not head.endswith(b"\r\n\r\n"):
        return False
    first, *fields = head[:-4].split(b"\r\n")
    if first not in (b"CONNECT 127.0.0.1:1 HTTP/1.0", b"CONNECT 127.0.0.1:1 HTTP/1.1"):
        return False
    seen = set()
    for field in fields:
        name, sep, value = field.partition(b":")
        name = name.lower()
        if (not sep or name in seen or not re.fullmatch(rb"[a-z0-9-]+", name)
                or not re.fullmatch(rb"[ -~]*", value)):
            return False
        seen.add(name)
        value = value.strip()
        if name == b"x-wgni":
            if not hmac.compare_digest(value, token):
                return False
        elif name == b"host":
            if value not in (b"127.0.0.1", b"127.0.0.1:1"):
                return False
        elif name not in (b"user-agent", b"proxy-connection", b"connection", b"accept"):
            return False
    return b"x-wgni" in seen


async def first_reset(reader):
    prefix = await reader.readexactly(2)
    length = int.from_bytes(prefix, "big")
    if not 9 <= length <= 4096:
        raise ValueError()
    packet = await reader.readexactly(length)
    if packet[0] not in (0x38, 0x50):  # OpenVPN control reset V2 / V3
        raise ValueError()
    return prefix + packet


IO_ERRORS = (OSError, ValueError, asyncio.TimeoutError, asyncio.IncompleteReadError, asyncio.LimitOverrunError)


class Bridge:
    def __init__(self, remote, port, key, access=None, *, remote_port=443):
        if type(remote_port) is not int or remote_port not in SERVER_PORTS:
            raise ValueError("Invalid VPN endpoint port. Run setup again.")
        self.remote = remote
        self.remote_port = remote_port
        self.port = port
        self.key = key
        self.token = proxy_token(access if access is not None else key)
        self.busy = self.active = False
        self.epoch = ZERO
        self.sent = self.received = 0
        self.pending = self.control_pending = 0
        self.state = "WAIT"

    async def control(self, reader, writer):
        self.control_pending += 1
        try:
            if self.control_pending > 6:
                return
            line = await asyncio.wait_for(reader.readexactly(102), 2)
            if not re.fullmatch(rb"WG1 [0-9a-f]{32} [0-9a-f]{64}\n", line):
                return
            body = line[:36]
            if not hmac.compare_digest(line[37:-1], mac(self.key, body)):
                return
            status = body + f" {self.state} {self.epoch} {self.sent} {self.received}".encode()
            writer.write(status + b" " + mac(self.key, status) + b"\n")
            await asyncio.wait_for(writer.drain(), 1)
        except IO_ERRORS:
            pass
        finally:
            self.control_pending -= 1
            writer.close()

    async def pump(self, src, dst, outbound):
        # Keep one idle watchdog per direction instead of scheduling and
        # cancelling two timers for every chunk of a busy TCP stream.
        loop = asyncio.get_running_loop()
        task = asyncio.current_task()
        deadline = loop.time() + READ_TIMEOUT

        def check_idle():
            nonlocal watchdog
            if loop.time() >= deadline:
                task.cancel()
            else:
                watchdog = loop.call_at(deadline, check_idle)

        watchdog = loop.call_at(deadline, check_idle)
        try:
            while True:
                data = await src.read(65536)
                if not data:
                    return
                dst.write(data)
                # An empty TCP transport buffer cannot be flow-controlled.
                # Still drain to detect a closed transport on the fast path.
                if dst.transport.get_write_buffer_size():
                    deadline = loop.time() + WRITE_TIMEOUT
                    await asyncio.wait_for(dst.drain(), WRITE_TIMEOUT)
                else:
                    await dst.drain()
                deadline = loop.time() + READ_TIMEOUT
                if outbound:
                    self.sent += len(data)
                else:
                    self.received += len(data)
                    self.active = True
                    self.state = "UP"
        finally:
            watchdog.cancel()

    async def tunnel(self, reader, writer):
        self.pending += 1
        try:
            if self.pending > 8:
                return
            head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 4)
            if not allowed(head, self.token):
                writer.write(b"HTTP/1.0 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
                return
            if self.busy:
                writer.write(b"HTTP/1.0 503 Busy\r\nContent-Length: 0\r\n\r\n")
                return
            self.busy = True
            try:
                await self.forward(reader, writer)
            finally:
                self.active = self.busy = False
                self.epoch = ZERO
                self.state = "WAIT"
        except IO_ERRORS:
            pass
        finally:
            self.pending -= 1
            writer.close()

    async def forward(self, reader, writer):
        writer.write(b"HTTP/1.0 200 Connection established\r\n\r\n")
        await writer.drain()
        first = await asyncio.wait_for(first_reset(reader), 10)
        self.state = "DIAL"
        upstream, out = await asyncio.wait_for(
            asyncio.open_connection(self.remote, self.remote_port, family=socket.AF_INET), 15)
        self.epoch = secrets.token_hex(16)
        tasks = []
        graceful = False
        try:
            out.write(first)
            await asyncio.wait_for(out.drain(), 10)
            self.sent += len(first)
            tasks = [asyncio.create_task(self.pump(reader, out, True)),
                     asyncio.create_task(self.pump(upstream, writer, False))]
            done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            # wait() returns normally even on watchdog cancellation or a
            # failed drain. Only an orderly EOF may flush the last bytes.
            graceful = all(not t.cancelled() and t.exception() is None for t in done)
        finally:
            self.active = False
            self.state = "WAIT"
            for task in tasks:
                task.cancel()
            # Retire the upstream before releasing busy. Never let an old
            # queue keep flushing behind the replacement OpenVPN stream.
            if graceful:
                out.close()
            else:
                out.transport.abort()
            try:
                await asyncio.gather(*tasks, return_exceptions=True)
                if graceful:
                    await asyncio.wait_for(out.wait_closed(), CLOSE_TIMEOUT)
            except IO_ERRORS:
                out.transport.abort()
            except asyncio.CancelledError:
                out.transport.abort()
                raise


def atomic_write(path, data):
    fd, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "w") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(name, path)
    finally:
        with contextlib.suppress(FileNotFoundError):
            os.unlink(name)


def read_source(source):
    with source.open("rb") as f:
        raw = f.read(131073)
    if len(raw) > 131072:
        raise ValueError("Profile too large")
    return raw.decode("utf-8-sig")


def check(source):
    # Exercise the same parser without opening a socket or touching credentials.
    _, (_, remote_port) = convert(read_source(source), 1)
    print(f"PROFILE_OK · TCP {remote_port} · one public IPv4 · loopback only · IPv4 /1 + /1")


def setup(source):
    access = secrets.token_bytes(32)
    text, (remote, remote_port) = profile(read_source(source), PORT, access)
    if not sys.stdin.isatty():
        raise ValueError("Run setup interactively in Termux")
    secret = getpass.getpass("Paste the OpenVPN code from WGNI Aware on A (hidden) > ").strip()
    if not re.fullmatch(r"[0-9a-fA-F]{64}", secret):
        raise ValueError("Expected the 64-character code from WGNI Aware")
    output = Path.home() / "storage" / "downloads" / "WGNI-local.ovpn"
    if output.resolve() == source.resolve() or output.is_symlink():
        raise ValueError("Use the original Nord profile and a separate output file")
    config = {"remote": remote, "remote_port": remote_port, "key": secret.lower(), "access": access.hex()}
    atomic_write(output, text)
    atomic_write(CONFIG, json.dumps(config))
    print(f"READY · TCP {remote_port} · IPv4 /1 + /1 · Import WGNI-local.ovpn in OpenVPN for Android, then delete the exported file.")
    print("Check Custom Routes, keep bypass off and select only WGNI Aware in Allowed Apps. Exclude Termux.")


def load():
    if (CONFIG.is_symlink() or not CONFIG.is_file() or CONFIG.stat().st_mode & 0o077
            or CONFIG.stat().st_uid != os.getuid()):
        raise ValueError("Run setup first. Config must be private.")
    conf = json.loads(CONFIG.read_text())
    addr = ipaddress.IPv4Address(conf["remote"])
    if not addr.is_global or addr.is_multicast or addr.is_reserved:
        raise ValueError("Invalid VPN endpoint")
    for field in ("key", "access"):
        if not re.fullmatch("[0-9a-f]{64}", conf[field]):
            raise ValueError("Invalid local credentials")
    # Original build 38 accepted only TCP 443 and omitted the port.
    return Bridge(str(addr), PORT, bytes.fromhex(conf["key"]), bytes.fromhex(conf["access"]),
                  remote_port=conf.get("remote_port", 443))


async def run(bridge):
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGHUP, signal.SIGTERM):
        loop.add_signal_handler(sig, stop.set)
    # Server.close() closes listeners only. In Python 3.12+ wait_closed()
    # then waits for every accepted socket, including a live VPN or a client
    # that never finished the initial request. Retire those sessions first.
    clients = {}

    def track(handler):
        async def connected(reader, writer):
            if stop.is_set():
                writer.transport.abort()
                return
            task = asyncio.current_task()
            clients[task] = writer
            try:
                await handler(reader, writer)
                # Keep a stalled close visible to shutdown until it completes.
                await asyncio.wait_for(writer.wait_closed(), CLOSE_TIMEOUT)
            except IO_ERRORS:
                writer.transport.abort()
            finally:
                clients.pop(task, None)
        return connected

    async with await asyncio.start_server(track(bridge.control), HOST, CONTROL, limit=256, backlog=8) as control, \
            await asyncio.start_server(track(bridge.tunnel), HOST, PORT, limit=8192, backlog=8) as tunnel:
        token = secrets.token_hex(16)
        # Always publish a new inode. A managed relay may still hold the
        # previous session open and signal it by truncating that old file.
        atomic_write(TICKET, token)
        print(f"WAIT · TCP {bridge.remote_port} · Connect WGNI-local in OpenVPN for Android. Keep this process running.", flush=True)
        previous = "WAIT"
        try:
            while not stop.is_set():
                try:
                    if TICKET.read_bytes() != token.encode("ascii"):
                        break
                except FileNotFoundError:
                    break
                if previous != bridge.state:
                    previous = bridge.state
                    print(f"{previous} · outer TCP TX {bridge.sent} B / RX {bridge.received} B", flush=True)
                try:
                    await asyncio.wait_for(stop.wait(), 1)
                except asyncio.TimeoutError:
                    pass
        finally:
            stop.set()
            control.close()
            tunnel.close()
            for task, writer in clients.items():
                writer.transport.abort()
                task.cancel()
            await asyncio.gather(*clients, return_exceptions=True)
            with contextlib.suppress(FileNotFoundError):
                TICKET.unlink()


def status(bridge):
    body = b"WG1 " + secrets.token_hex(16).encode()
    with socket.create_connection((HOST, CONTROL), timeout=2) as s:
        s.sendall(body + b" " + mac(bridge.key, body) + b"\n")
        with s.makefile("rb") as f:
            line = f.readline(256)
    payload, _, sig = line.rstrip(b"\n").rpartition(b" ")
    if not payload.startswith(body + b" ") or not hmac.compare_digest(sig, mac(bridge.key, payload)):
        raise ValueError("Bridge authentication failed")
    _, _, state, _, sent, received = payload.decode().split()
    print(f"{state} · outer TCP TX {sent} B / RX {received} B")


def main():
    os.umask(0o077)
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("action", choices=["check", "setup", "run", "status", "stop"])
    p.add_argument("source", nargs="?", type=Path)
    args = p.parse_args()
    source = args.source or Path.home() / "storage" / "downloads" / "nord.ovpn"
    if args.action == "check":
        return check(source)
    ROOT.mkdir(parents=True, exist_ok=True, mode=0o700)
    if args.action == "stop":
        TICKET.unlink(missing_ok=True)
        return
    if args.action == "status":
        return status(load())
    with LOCK.open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            sys.exit("Bridge already running. Use status or stop first.")
        if args.action == "setup":
            return setup(source)
        asyncio.run(run(load()))


if __name__ == "__main__":
    try:
        main()
    except (KeyboardInterrupt, EOFError):
        sys.exit("Cancelled.")
    except (KeyError, TypeError, UnicodeError, json.JSONDecodeError):
        sys.exit("Invalid profile or configuration. Run setup again.")
    except ValueError as exc:
        sys.exit(str(exc))
    except OSError as exc:
        sys.exit(f"Bridge unavailable (errno {exc.errno}). Check files, permissions and ports 31419/31420.")
