"""Run one local relay for one app-controlled sharing session."""

from contextlib import contextmanager
import ctypes
import fcntl
import getpass
import hashlib
import hmac
import os
from pathlib import Path
import re
import secrets
import select
import shutil
import signal
import socket
import stat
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


def write_private(path, data):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    tmp = tempfile.NamedTemporaryFile(dir=path.parent, delete=False)
    try:
        with tmp:
            tmp.write(data)
        os.replace(tmp.name, path)
    finally:
        Path(tmp.name).unlink(missing_ok=True)


def credentials(reset=False, *, interactive=True):
    if PIN_FILE.is_symlink() or (PIN_FILE.exists() and not PIN_FILE.is_file()):
        sys.exit("Expected a private relay PIN file.")
    if PIN_FILE.exists() and not reset:
        data = PIN_FILE.read_bytes()
        if len(data) != 48:
            sys.exit("Reset the PIN with --set-pin.")
        return data[:16], data[16:]
    if not interactive:
        sys.exit("First run bash relay.sh --setup-auto in Termux.")

    def prompt(message):
        if sys.stdin.isatty():
            return getpass.getpass(message)
        return sys.stdin.readline().rstrip("\r\n")

    pin = prompt("Choose an 8-digit relay PIN > ")
    if not re.fullmatch("[0-9]{8}", pin) or pin != prompt("Confirm PIN > "):
        sys.exit("Enter the same 8 digits twice.")
    salt = secrets.token_bytes(16)
    key = hashlib.pbkdf2_hmac("sha256", pin.encode("ascii"), salt, 120_000)
    write_private(PIN_FILE, salt + key)
    print("Relay PIN saved.", flush=True)
    return salt, key


def setup_auto():
    # Only the foreground setup command can change Termux settings.
    if not sys.stdin.isatty():
        sys.exit("Run --setup-auto in an interactive Termux session.")
    path = Path.home() / ".termux" / "termux.properties"
    alternate = Path.home() / ".config" / "termux" / "termux.properties"
    if not (path.exists() or path.is_symlink()) and alternate.exists():
        path = alternate
    if path.is_symlink() or (path.exists() and not path.is_file()):
        sys.exit("Check termux.properties manually. Expected a regular file.")
    data = path.read_bytes() if path.exists() else b""
    # Preserve unrelated properties and comments, including non-ASCII bytes.
    # Termux reads Java properties in order, so the last definition wins.
    setting = re.compile(rb"(?m)^[ \t]*allow-external-apps(?:[ \t]*[=:][ \t]*|[ \t]+)([^\r\n]*)")
    matches = list(setting.finditer(data))
    entry = matches[-1] if matches else None
    if entry and (entry[1].endswith(b"\\") or data[:entry.start()].rstrip(b"\r\n").endswith(b"\\")):
        sys.exit("Check the multiline allow-external-apps setting manually.")
    enabled = entry and entry[1].strip().lower() == b"true"
    print("allow-external-apps=true lets ALL apps granted Termux RUN_COMMAND run commands as Termux.")
    if not enabled:
        if input("Enable this setting? [y/N] ").strip().lower() not in ("y", "yes"):
            sys.exit("Setup cancelled. No settings changed.")
    credentials()
    if not enabled:
        if entry:
            updated = data[:entry.start(1)] + b"true" + data[entry.end(1):]
        else:
            separator = b"\n\n" if data.endswith(b"\\") else b"\n"
            updated = data + (separator if data else b"") + b"allow-external-apps=true\n"
        # Avoid overwriting an edit made while the user was answering prompts.
        if path.is_symlink() or (path.read_bytes() if path.exists() else b"") != data:
            sys.exit("Termux settings changed. Run --setup-auto again.")
        write_private(path, updated)
    reload_settings = shutil.which("termux-reload-settings")
    if not reload_settings or subprocess.call([reload_settings]) != 0:
        print("Restart Termux to load the settings.")
    print("Setup complete. Enable automatic relay startup in WGNI Aware on A.")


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


def openvpn_ticket():
    # Only called after explicit opt-in and successful PIN authentication.
    # A fresh bridge atomically replaces this file. Keep the original inode
    # open so a restarted bridge can never receive a previous session's stop.
    directory = PIN_FILE.parent / "openvpn"
    try:
        if directory.is_symlink():
            return None
        fd = os.open(directory / "bridge.session", os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK)
    except OSError:
        return None
    try:
        entry = os.fstat(fd)
        if (stat.S_ISREG(entry.st_mode) and not entry.st_mode & 0o077
                and entry.st_uid == os.getuid() and entry.st_nlink == 1):
            token = os.pread(fd, 33, 0)
            if re.fullmatch(b"[0-9a-f]{32}", token):
                return fd, token
    except OSError:
        pass
    os.close(fd)
    return None


def stop_bridge(ticket):
    if ticket is None:
        return
    fd, token = ticket
    try:
        if os.pread(fd, 33, 0) == token:
            os.ftruncate(fd, 0)
    except OSError:
        print("Check the OpenVPN bridge in Termux.", file=sys.stderr, flush=True)


def manage(conn, wake, cutoff, deadline):
    # Keep the same child and data sockets while changing the deadline. Never
    # block expiry on a partial frame. An expired session cannot be extended.
    events = [conn, wake, cutoff]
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


def supervise(conn, wake, deadline, ticket):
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
            if select.select([conn, wake, cutoff], [], [], 0)[0]:
                return
            conn.settimeout(1)
            conn.sendall(deadline.to_bytes(8, "big"))
            # Leave a previously running bridge alone if relay startup fails.
            try:
                manage(conn, wake, cutoff, deadline)
            finally:
                stop_bridge(ticket)
        finally:
            child.terminate()
            try:
                child.wait(timeout=1)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()


def pair(wake, credentials, auto, openvpn):
    check_relay_port()
    expires = now_ms() + (15_000 if auto else 300_000)
    with socket.create_server(CONTROL, backlog=1) as server, alarm(expires) as timeout:
        print("Waiting for WGNI Aware (15 s)." if auto else "Waiting for WGNI Aware (5 min).", flush=True)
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
                    ticket = openvpn_ticket() if openvpn else None
                    try:
                        supervise(conn, wake, deadline, ticket)
                    finally:
                        if ticket is not None:
                            os.close(ticket[0])
                    return
        sys.exit("Pairing expired. Run the script again.")


def main():
    action = sys.argv[1:]
    if action not in (["--auto"], ["--auto-openvpn"], ["--timer"], ["--timer-openvpn"],
                      ["--set-pin"], ["--setup-auto"]):
        sys.exit("Use relay.sh to start the relay.")
    auto = action in (["--auto"], ["--auto-openvpn"])
    openvpn = action in (["--auto-openvpn"], ["--timer-openvpn"])
    try:
        if action == ["--setup-auto"]:
            return setup_auto()
        saved = credentials(reset=action == ["--set-pin"], interactive=not auto)
    except (OSError, KeyboardInterrupt, EOFError):
        sys.exit("Could not read or save Termux settings or the relay PIN.")
    if action == ["--set-pin"]:
        return

    # Wake the same select on child exit and terminal signals, even during startup.
    wake, writer = socket.socketpair()
    with wake, writer, PIN_FILE.with_name("relay.lock").open("a") as lock:
        writer.setblocking(False)
        signal.set_wakeup_fd(writer.fileno())
        try:
            # Keep ownership even between closing the control listener and
            # the Rust child binding the data port. Never take over a session.
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            for sig in (signal.SIGINT, signal.SIGHUP, signal.SIGTERM, signal.SIGCHLD):
                signal.signal(sig, lambda *_: None)
            pair(wake, saved, auto, openvpn)
        except OSError as exc:
            sys.exit(f"App-controlled relay failed. Check ports 31416 and 31418. ({exc.errno})")
        finally:
            signal.set_wakeup_fd(-1)


if __name__ == "__main__":
    main()
