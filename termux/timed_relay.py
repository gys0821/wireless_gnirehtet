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


def check_relay_port():
    with socket.socket() as check:
        check.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        check.bind(RELAY)


def supervise(conn, wake, deadline):
    # Another launcher may have started during the five-minute pairing window.
    check_relay_port()

    # Give the app one second to send STOP to B before the independent cutoff.
    with alarm(deadline + 1000 if deadline else 0) as cutoff:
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
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            preexec_fn=follow_parent,
        )
        try:
            if not ready(child) or (deadline and now_ms() >= deadline):
                sys.exit("Relay failed to start.")
            manage(conn, wake, cutoff, deadline)
        finally:
            child.terminate()
            try:
                child.wait(timeout=1)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()


def pair(wake, credentials):
    check_relay_port()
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
                    supervise(conn, wake, deadline)
                    return
        sys.exit("Pairing expired. Run the script again.")


def main():
    reset = sys.argv[1:] == ["--set-pin"]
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
            pair(wake, saved)
        except OSError as exc:
            sys.exit(f"App-controlled relay failed. Check ports 31416 and 31418. ({exc.errno})")
        finally:
            signal.set_wakeup_fd(-1)


if __name__ == "__main__":
    main()
