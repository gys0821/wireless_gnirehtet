"""Exercise the timed Termux launcher with a real Linux relay."""

import hashlib
import hmac
import os
from pathlib import Path
import pty
import select
import shutil
import signal
import socket
import subprocess
import tempfile
import time
import unittest

TERMUX = Path(__file__).resolve().parents[2] / "termux"
CONTROL = ("127.0.0.1", 31418)
RELAY = ("127.0.0.1", 31416)


def now_ms():
    return time.clock_gettime_ns(time.CLOCK_BOOTTIME) // 1_000_000


@unittest.skipUnless(
    os.environ.get("GNIREHTET_LINUX"),
    "Set GNIREHTET_LINUX or run tests/host/run.sh",
)
class TimedRelayTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        for name in ("relay.sh", "timed_relay.py"):
            shutil.copy(TERMUX / name, self.home)
        for name, output in [("getprop", "35"), ("uname", "aarch64")]:
            exe = self.home / name
            exe.write_text("#!/bin/sh\necho " + output + "\n")
            exe.chmod(0o700)
        arm = self.home / "arm64"
        arm.mkdir()
        relay = arm / "gnirehtet"
        shutil.copy(Path(os.environ["GNIREHTET_LINUX"]) / "gnirehtet", relay)
        self.checksum(relay)

        self.pin = "00123456"
        self.env = dict(
            os.environ,
            HOME=str(self.home),
            LC_ALL="C",
            PATH=f"{self.home}:{os.environ['PATH']}",
        )
        self.pin_file = self.home / ".config" / "wgni" / "relay.pin"
        self.mode_file = self.pin_file.with_name("relay.mode")

    def checksum(self, relay):
        digest = hashlib.sha256(relay.read_bytes()).hexdigest()
        relay.with_name("SHA256SUMS").write_text(f"{digest}  gnirehtet\n")

    def stub_relay(self, exit_code):
        relay = self.home / "arm64" / "gnirehtet"
        relay.write_text(f"#!/bin/sh\nexit {exit_code}\n")
        self.checksum(relay)

    def launch(self, *args):
        return subprocess.run(
            [shutil.which("bash"), "relay.sh", *args], cwd=self.home, env=self.env,
            stdin=subprocess.DEVNULL, capture_output=True, timeout=4,
        )

    def set_pin(self, first, second):
        return subprocess.run(
            ["bash", "relay.sh", "--set-pin"],
            cwd=self.home,
            env=self.env,
            input=f"{first}\n{second}\n".encode(),
            capture_output=True,
            timeout=4,
        )

    def start(self, option="--timer", first_run=False):
        stdin = subprocess.PIPE
        if first_run:
            tty, stdin = pty.openpty()
            self.addCleanup(os.close, tty)
        self.process = subprocess.Popen(
            ["bash", "relay.sh"] + ([option] if option else []),
            cwd=self.home,
            env=self.env,
            stdin=stdin,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        self.addCleanup(self.stop)
        prompts = []
        if first_run:
            os.close(stdin)
            prompts = [
                (b"Use app-controlled relay? [Y/n]", b"\n"),
                (b"Choose an 8-digit relay PIN", self.pin.encode() + b"\n"),
                (b"Confirm PIN", self.pin.encode() + b"\n"),
            ]
        else:
            if not self.pin_file.exists():
                self.process.stdin.write(f"{self.pin}\n{self.pin}\n".encode())
            self.process.stdin.close()
        output = b""
        # getpass can write prompts directly to the tty instead of stderr.
        channels = [self.process.stdout.fileno()]
        if first_run:
            channels.append(tty)
        while ready := select.select(channels, [], [], 4)[0]:
            chunk = os.read(ready[0], 4096)
            if not chunk:
                break
            output += chunk
            if prompts and prompts[0][0] in output:
                os.write(tty, prompts.pop(0)[1])
            if b"Waiting for WGNI Aware" in output:
                self.assertFalse(prompts)
                self.assertIn(b"gnirehtet: OK", output)
                self.assertNotRegex(output.decode(), r"[\u3400-\u9fff]")
                self.assertNotIn(self.pin.encode(), output)
                return
        self.fail("Relay did not start")

    def stop(self):
        if self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(3)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(3)
        self.process.stdout.close()

    def request(self, pin, deadline):
        control = socket.create_connection(CONTROL, timeout=4)
        self.addCleanup(control.close)
        hello = b"WGT2" + os.urandom(32)
        control.sendall(hello)
        with control.makefile("rb") as stream:
            challenge, proof = stream.read(48), stream.read(32)
        key = hashlib.pbkdf2_hmac("sha256", pin.encode(), challenge[:16], 120_000)
        if pin == self.pin:
            self.assertEqual(
                proof, hmac.digest(key, b"S" + hello + challenge, "sha256")
            )
        value = deadline.to_bytes(8, "big")
        control.sendall(
            value + hmac.digest(key, b"C" + hello + challenge + value, "sha256")
        )
        return control

    def reject(self, pin, deadline):
        with self.request(pin, deadline) as control:
            self.assertEqual(control.recv(1), b"")

    def connect(self, deadline):
        control = self.request(self.pin, deadline)
        with control.makefile("rb") as stream:
            self.assertEqual(stream.read(8), deadline.to_bytes(8, "big"))
        with (
            socket.create_connection(RELAY, timeout=2) as relay,
            relay.makefile("rb") as stream,
        ):
            self.assertEqual(len(stream.read(4)), 4)
        self.assert_closed(CONTROL)
        return control

    def assert_closed(self, endpoint):
        with self.assertRaises(ConnectionRefusedError):
            socket.create_connection(endpoint, timeout=1).close()

    def assert_stopped(self):
        self.process.wait(5)
        self.assert_closed(RELAY)
        self.assert_closed(CONTROL)

    def test_first_interactive_launch_and_saved_mode(self):
        self.shorten_minimum()
        self.start(None, first_run=True)
        self.assertEqual(self.mode_file.read_bytes(), b"managed\n")
        self.assertEqual(self.mode_file.stat().st_mode & 0o777, 0o600)
        saved_pin = self.pin_file.read_bytes()
        self.assert_closed(RELAY)
        self.connect(0).close()
        self.assert_stopped()
        self.stop()
        # Same command now starts without prompts and accepts a timer.
        self.start(None)
        self.assertEqual(self.pin_file.read_bytes(), saved_pin)
        with self.connect(now_ms() + 1000) as control:
            self.assertEqual(control.recv(1), b"")
        self.assert_stopped()

    def test_explicit_modes_and_one_off_commands(self):
        self.assertEqual(self.set_pin(self.pin, self.pin).returncode, 0)
        saved_pin = self.pin_file.read_bytes()
        self.start("--managed")
        self.connect(0).close()
        self.assert_stopped()
        self.stop()
        self.assertEqual(self.mode_file.read_bytes(), b"managed\n")
        self.assertEqual(self.pin_file.read_bytes(), saved_pin)
        binary = self.home / "arm64" / "gnirehtet"
        binary.rename(self.home / "original")
        self.stub_relay(0)
        for args in (["--regular"], []):
            result = self.launch(*args)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn(b"Starting relay.", result.stdout)
        self.assertEqual(self.pin_file.read_bytes(), saved_pin)
        (self.home / "original").replace(binary)
        self.checksum(binary)
        self.assertEqual(self.set_pin(self.pin, self.pin).returncode, 0)
        self.start("--timer")
        self.connect(0).close()
        self.assert_stopped()
        self.assertEqual(self.mode_file.read_bytes(), b"regular\n")

    def test_interactive_opt_out_needs_no_pin(self):
        self.stub_relay(0)
        tty, stdin = pty.openpty()
        self.addCleanup(os.close, tty)
        self.addCleanup(os.close, stdin)
        os.write(tty, b"n\n")
        result = subprocess.run(
            ["bash", "relay.sh"], cwd=self.home, env=self.env,
            stdin=stdin, capture_output=True, timeout=4,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(b"Starting relay.", result.stdout)
        self.assertEqual(self.mode_file.read_bytes(), b"regular\n")
        self.assertFalse(self.pin_file.exists())

    def test_invalid_settings_and_missing_python_never_start_regular_relay(self):
        self.stub_relay(0)
        self.mode_file.parent.mkdir(parents=True)
        for data in (b"", b"regular", b"regular\nmanaged\n", b"unknown\n"):
            self.mode_file.write_bytes(data)
            result = self.launch()
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(b"Invalid relay setting", result.stderr)
            self.assertNotIn(b"Starting relay.", result.stdout)
        # Simulate a fresh Termux with coreutils installed and no Python.
        for command in ("dirname", "sha256sum", "chmod", "stat", "mkdir", "mktemp", "mv", "rm"):
            (self.home / command).symlink_to(shutil.which(command))
        self.env["PATH"] = str(self.home)
        for args in (["--managed"], []):
            result = self.launch(*args)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(b"pkg install python", result.stderr)
            self.assertNotIn(b"Starting relay.", result.stdout)
        self.assertEqual(self.mode_file.read_bytes(), b"managed\n")

    def test_busy_ports_block_pairing_without_stopping_existing_listener(self):
        self.assertEqual(self.set_pin(self.pin, self.pin).returncode, 0)
        for port in (RELAY, CONTROL):
            with socket.create_server(port) as busy:
                result = self.launch("--managed")
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(b"Check ports", result.stderr)
                self.assertNotIn(b"Waiting for WGNI Aware", result.stdout)
                self.assertTrue(busy.getsockopt(socket.SOL_SOCKET, socket.SO_ACCEPTCONN))
            self.assert_closed(RELAY)
            self.assert_closed(CONTROL)

    def test_failed_child_never_acknowledges_startup(self):
        self.stub_relay(1)
        self.start("--managed")
        self.reject(self.pin, 0)
        self.assert_stopped()
        self.assertNotEqual(self.process.returncode, 0)

    def test_english_launcher_output_with_localized_environment(self):
        self.env.update(LC_ALL="C.UTF-8", LANGUAGE="zh_CN:zh")
        # Check the locale even on hosts without translation catalogs.
        (self.home / "getprop").write_text(
            '#!/bin/sh\n[ "$LC_ALL" = C ] && [ "$LANGUAGE" = C ] || exit 1\necho 35\n'
        )
        pin = self.set_pin(self.pin, self.pin)
        self.assertEqual(pin.returncode, 0, pin.stderr)
        self.assertEqual(pin.stdout.splitlines(), [b"gnirehtet: OK", b"Relay PIN saved."])
        self.assertFalse(pin.stderr)
        self.start()
        with self.connect(0):
            self.assertTrue(select.select([self.process.stdout], [], [], 4)[0])
            self.assertEqual(
                self.process.stdout.readline(), b"Relay running. Press Ctrl+C to stop.\n"
            )
        self.assert_stopped()

        # Exit immediately after launching the regular relay.
        self.stub_relay(0)
        self.assertFalse(self.mode_file.exists())
        normal = self.launch()
        self.assertFalse(self.mode_file.exists())
        self.assertEqual(normal.returncode, 0, normal.stderr)
        self.assertIn(b"Starting relay.", normal.stdout)
        self.assertNotRegex(normal.stdout.decode(), r"[\u3400-\u9fff]")
        self.assertFalse(normal.stderr)

    def test_requires_valid_pin_and_deadline_then_stops_on_eof(self):
        self.start()
        wrong = f"{(int(self.pin) + 1) % 100_000_000:08d}"
        self.reject(wrong, now_ms() + 60_000)
        self.reject(self.pin, now_ms() - 1)
        self.reject(self.pin, now_ms() + 86_500_000)
        self.assert_closed(RELAY)
        self.connect(now_ms() + 60_000).close()
        self.assert_stopped()
        self.assertEqual(self.process.returncode, 0)

    def test_rejects_five_failed_attempts(self):
        self.start()
        for _ in range(5):
            self.reject("10000000", 0)
        self.assert_stopped()

    def shorten_minimum(self):
        # Shorten the minimum only in the temporary copy. Keep the real clock.
        script = self.home / "timed_relay.py"
        script.rename(self.home / "companion.py")
        script.write_text(
            "import sys, pathlib\n"
            "sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))\n"
            "import companion\n"
            "companion.MIN_REMAINING_MS = 0\n"
            "sys.exit(companion.main())\n"
        )

    def test_deadline_stops_relay_while_control_is_open(self):
        self.shorten_minimum()
        self.start()
        deadline = now_ms() + 1_000
        with self.connect(deadline) as control:
            self.assertEqual(control.recv(1), b"")
            self.assertGreaterEqual(now_ms(), deadline)
        self.assert_stopped()
        self.assertEqual(self.process.returncode, 0)

    def test_reuses_saved_pin_and_rejects_failed_changes(self):
        self.start()
        saved = self.pin_file.read_bytes()
        self.assertNotIn(self.pin.encode(), saved)
        self.assertEqual(self.pin_file.stat().st_mode & 0o777, 0o600)
        self.connect(0).close()
        self.assert_stopped()
        self.stop()
        for pair in [
            ("0123456", "0123456"),
            ("1234567a", "1234567a"),
            ("12345678", "00000000"),
        ]:
            self.assertNotEqual(self.set_pin(*pair).returncode, 0)
            self.assertEqual(self.pin_file.read_bytes(), saved)
        self.start()
        self.connect(0).close()
        self.assert_stopped()
        self.stop()
        old, self.pin = self.pin, "00000011"
        self.assertEqual(self.set_pin(self.pin, self.pin).returncode, 0)
        self.start()
        self.reject(old, 0)
        self.connect(0).close()
        self.assert_stopped()

    def change(self, control, deadline):
        data = deadline.to_bytes(8, "big")
        control.sendall(data)
        with control.makefile("rb") as stream:
            self.assertEqual(stream.read(8), data)

    def test_can_disable_and_enable_without_restarting_relay(self):
        self.shorten_minimum()
        self.start()
        with (
            self.connect(now_ms() + 1000) as control,
            socket.create_connection(RELAY, timeout=2) as data,
        ):
            self.assertEqual(len(data.recv(4)), 4)
            self.change(control, now_ms() + 2000)
            self.change(control, 0)
            self.assertFalse(select.select([data, control], [], [], 3.1)[0])
            self.change(control, now_ms() + 60_000)
            end = now_ms() + 500
            self.change(control, end)
            control.sendall(b"\x00")
            self.assertEqual(control.recv(1), b"")
            self.assertGreaterEqual(now_ms(), end)
        self.assert_stopped()

    def test_expired_session_cannot_be_revived_during_grace_period(self):
        self.shorten_minimum()
        self.start()
        with self.connect(0) as control:
            self.change(control, now_ms() + 300)
            time.sleep(0.4)
            control.sendall(bytes(8))
            self.assertEqual(control.recv(1), b"")
        self.assert_stopped()

    def test_signal_stops_own_relay(self):
        self.start()
        with self.connect(now_ms() + 60_000):
            self.process.send_signal(signal.SIGTERM)
            self.assert_stopped()

    def test_forced_supervisor_exit_does_not_orphan_relay(self):
        self.start()
        with self.connect(now_ms() + 60_000) as control:
            self.process.kill()
            self.assertEqual(control.recv(1), b"")
            self.process.wait(3)
            for _ in range(100):
                try:
                    socket.create_connection(RELAY, timeout=1).close()
                except ConnectionRefusedError:
                    break
                except ConnectionResetError:
                    pass
                time.sleep(0.01)
            self.assert_closed(RELAY)

    def test_leaves_existing_listener_alone(self):
        self.start()
        with socket.create_server(RELAY) as busy:
            self.reject(self.pin, now_ms() + 60_000)
            self.process.wait(5)
            self.assert_closed(CONTROL)
            with socket.create_connection(RELAY, timeout=1):
                self.assertTrue(
                    busy.getsockopt(socket.SOL_SOCKET, socket.SO_ACCEPTCONN)
                )


if __name__ == "__main__":
    unittest.main(verbosity=2)
