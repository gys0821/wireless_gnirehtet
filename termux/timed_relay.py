"""Run one local relay for one app-controlled sharing session."""

from contextlib import contextmanager
import ctypes
import getpass
import hashlib
import hmac
import os
from pathlib import Path
import re
import secrets
import select
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time

LIBC = ctypes.CDLL(None, use_errno=True)
PR_SET_PDEATHSIG = 1
TFD_TIMER_ABSTIME = 1
CONTROL = ("127.0.0.1", 31418)
RELAY = ("127.0.0.1", 31416)
BINARY = Path(__file__).resolve().parent / "arm64" / "gnirehtet"
BOOT_CLOCK = getattr(time, "CLOCK_BOOTTIME", 7)
MIN_REMAINING_MS = 50_000
MAX_REMAINING_MS = 86_400_000
PIN_FILE = Path.home() / ".config" / "wgni" / "relay.pin"


def credentials(reset):
    if PIN_FILE.exists() and not reset:
        data = PIN_FILE.read_bytes()
        if len(data) != 48:
            sys.exit("Reset the PIN with --set-pin.")
        return data[:16], data[16:]

    def prompt(message):
        if sys.stdin.isatty():
            return getpass.getpass(message)
        return sys.stdin.readline().rstrip("\r\n")

    pin = prompt("Choose an 8-digit relay PIN > ")
    if not re.fullmatch("[0-9]{8}", pin) or pin != prompt("Confirm PIN > "):
        sys.exit("Enter the same 8 digits twice.")
    salt = secrets.token_bytes(16)
    key = hashlib.pbkdf2_hmac("sha256", pin.encode("ascii"), salt, 120_000)
    PIN_FILE.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=PIN_FILE.parent, delete=False) as tmp:
        tmp.write(salt + key)
    os.replace(tmp.name, PIN_FILE)
    print("Relay PIN saved.", flush=True)
    return salt, key


def now_ms():
    return time.clock_gettime_ns(BOOT_CLOCK) // 1_000_000


@contextmanager
def alarm(deadline_ms):
    # Match Android elapsedRealtime across suspend. Older Python versions lack
    # os.timerfd_create, so use the 64-bit Linux/Android itimerspec directly.
    fd = LIBC.timerfd_create(BOOT_CLOCK, os.O_CLOEXEC)
    if fd < 0:
        raise OSError(ctypes.get_errno(), "timerfd_create")
    try:
        set_alarm(fd, deadline_ms)
        yield fd
    finally:
        os.close(fd)


def set_alarm(fd, deadline_ms):
    # An all-zero it_value disarms the timer without closing its file descriptor.
    seconds, ms = divmod(deadline_ms, 1000)
    spec = (ctypes.c_long * 4)(0, 0, seconds, ms * 1_000_000)
    if LIBC.timerfd_settime(fd, TFD_TIMER_ABSTIME, ctypes.byref(spec), None) < 0:
        raise OSError(ctypes.get_errno(), "timerfd_settime")


def valid(deadline, now):
    return deadline == 0 or MIN_REMAINING_MS <= deadline - now <= MAX_REMAINING_MS


def authenticate(conn, credentials, expires):
    # Prove both sides know the PIN without sending it. Bind the first deadline
    # to fresh nonces from both peers so a recorded request cannot be reused.
    salt, key = credentials
    limit = min(expires, now_ms() + 10_000)

    def read(size):
        buf = bytearray()
        while len(buf) < size:
            remaining = limit - now_ms()
            if remaining <= 0:
                raise TimeoutError
            conn.settimeout(remaining / 1000)
            data = conn.recv(size - len(buf))
            if not data:
                raise ConnectionError
            buf.extend(data)
        return bytes(buf)

    hello = read(36)
    if not hello.startswith(b"WGT2"):
        return None
    challenge = salt + secrets.token_bytes(32)
    transcript = hello + challenge
    conn.sendall(challenge + hmac.digest(key, b"S" + transcript, "sha256"))
    value, proof = read(8), read(32)
    expected = hmac.digest(key, b"C" + transcript + value, "sha256")
    deadline = int.from_bytes(value, "big")
    now = now_ms()
    if secrets.compare_digest(proof, expected) and now < limit and valid(deadline, now):
        return deadline
    return None


def manage(conn, wake, cutoff, deadline):
    # Keep the same child and data sockets while changing the deadline. Never
    # block expiry on a partial frame. An expired session cannot be extended.
    events = [conn, wake, cutoff]
    if select.select(events, [], [], 0)[0]:
        return
    conn.settimeout(1)
    conn.sendall(deadline.to_bytes(8, "big"))
    print("Relay running. Press Ctrl+C to stop.", flush=True)
    frame = bytearray()
    while True:
        readable = select.select(events, [], [])[0]
        if wake in readable or cutoff in readable:
            return
        data = conn.recv(8 - len(frame))
        if not data:
            return
        frame.extend(data)
        if len(frame) == 8:
            now = now_ms()
            requested = int.from_bytes(frame, "big")
            if (deadline and now >= deadline) or not valid(requested, now):
                return
            deadline = requested
            set_alarm(cutoff, deadline + 1000 if deadline else 0)
            conn.sendall(frame)
            frame.clear()


def ready(child):
    # Verify the four-byte client ID before confirming startup to the app.
    until = now_ms() + 2000
    while child.poll() is None and now_ms() < until:
        try:
            with socket.create_connection(RELAY, timeout=0.5) as probe:
                with probe.makefile("rb") as reply:
                    return len(reply.read(4)) == 4 and child.poll() is None
        except ConnectionRefusedError:
            time.sleep(0.05)
    return False


# Match the complete, fixed Rust logger schema. Even an older binary that
# ignores WGNI_UDP_STATS must never expose traffic logs to the terminal.
def stats_schema(name, fields):
    keys = fields.split()
    pattern = re.compile(
        rb"[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3} INFO "
        + name + b": " + b" ".join(key + rb"=([0-9]{1,20})" for key in keys) + rb"\n"
    )
    return name, keys, pattern


_STATS = (
    stats_schema(
        b"UdpStats",
        b"send_would_block send_retries send_recovered send_errors read_errors "
        b"queue_drops client_drops client_deferred client_recovered client_expired",
    ),
    stats_schema(
        b"TcpStats",
        b"unacked_bytes peak_unacked_bytes limit_hits ack_samples last_ack_ms "
        b"max_ack_ms fast_clients fast_entries fast_exits",
    ),
    stats_schema(
        b"AwareStats",
        b"starts clean_idle slow_ack retransmit expired_busy aborted dns_bypass",
    ),
)


def show_stats(stream):
    # Bound memory even for a malformed line. A suffix after an oversized
    # line is not an independent record. Never print the raw input.
    with stream:
        partial = False
        output = True
        while chunk := stream.readline(512):
            skip = partial or not output
            partial = not chunk.endswith(b"\n")
            if skip:
                continue
            for name, keys, pattern in _STATS:
                match = pattern.fullmatch(chunk)
                if match is None:
                    continue
                fields = [k + b"=" + v for k, v in zip(keys, match.groups())]
                try:
                    os.write(1, name + b" " + b" ".join(fields) + b"\n")
                except OSError:
                    output = False  # continue draining even if the terminal closes
                break


@contextmanager
def relay_process(stats):
    parent = os.getpid()

    # If Android kills this supervisor, the kernel must stop its child too.
    # Check for a parent death between fork and prctl in this single-threaded script.
    def follow_parent():
        if (
            LIBC.prctl(PR_SET_PDEATHSIG, signal.SIGKILL, 0, 0, 0)
            or os.getppid() != parent
        ):
            os._exit(1)

    child = subprocess.Popen(
        [BINARY, "relay"],
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE if stats else subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        env=dict(os.environ, WGNI_UDP_STATS="1" if stats else "0"),
        preexec_fn=follow_parent,
    )
    reader = None
    try:
        # The timer and control socket must remain responsive even if output
        # is slow. Start the only worker after the child has been spawned.
        if stats:
            reader = threading.Thread(target=show_stats, args=(child.stdout,), daemon=True)
            reader.start()
        yield child
    finally:
        if child.poll() is None:
            child.terminate()
            try:
                child.wait(timeout=1)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()
        if reader is not None:
            reader.join(timeout=0.5)


def supervise(conn, wake, deadline, stats):
    with socket.socket() as check:
        check.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        check.bind(RELAY)

    # Give the app one second to send STOP to B before the independent cutoff.
    with alarm(deadline + 1000 if deadline else 0) as cutoff, relay_process(stats) as child:
        if not ready(child) or (deadline and now_ms() >= deadline):
            sys.exit("Relay failed to start.")
        manage(conn, wake, cutoff, deadline)


def pair(wake, credentials, stats):
    expires = now_ms() + 300_000
    with socket.create_server(CONTROL, backlog=1) as server, alarm(expires) as timeout:
        print("Waiting for WGNI Aware (5 min).", flush=True)
        server.setblocking(False)
        for _ in range(5):
            events = select.select([wake, timeout, server], [], [])[0]
            if wake in events:
                return
            if timeout in events:
                break
            try:
                conn, _ = server.accept()
            except (BlockingIOError, ConnectionAbortedError):
                continue
            with conn:
                try:
                    deadline = authenticate(conn, credentials, expires)
                except OSError:
                    continue
                if deadline is not None:
                    server.close()
                    supervise(conn, wake, deadline, stats)
                    return
        sys.exit("Pairing expired. Run the script again.")


def main():
    args = sys.argv[1:]
    if args == ["--stats"]:
        print("Starting relay. Press Ctrl+C to stop.", flush=True)
        try:
            with relay_process(True) as child:
                status = child.wait()
        except KeyboardInterrupt:
            return
        except OSError:
            sys.exit("Relay failed to start.")
        if status not in (0, -signal.SIGINT):
            sys.exit("Relay failed. Check that port 31416 is free.")
        return
    reset = args == ["--set-pin"]
    if not reset and args not in (["--timer"], ["--timer", "--stats"], ["--stats", "--timer"]):
        sys.exit("Invalid relay options.")
    try:
        saved = credentials(reset)
    except (OSError, KeyboardInterrupt, EOFError):
        sys.exit("Could not read or save the relay PIN.")
    if reset:
        return

    # Wake the same select on child exit and terminal signals, even during startup.
    wake, writer = socket.socketpair()
    with wake, writer:
        writer.setblocking(False)
        signal.set_wakeup_fd(writer.fileno())
        try:
            for sig in (signal.SIGINT, signal.SIGHUP, signal.SIGTERM, signal.SIGCHLD):
                signal.signal(sig, lambda *_: None)
            pair(wake, saved, "--stats" in args)
        except OSError as exc:
            sys.exit(f"Timed relay failed. Check ports 31416 and 31418. ({exc.errno})")
        finally:
            signal.set_wakeup_fd(-1)


if __name__ == "__main__":
    main()
