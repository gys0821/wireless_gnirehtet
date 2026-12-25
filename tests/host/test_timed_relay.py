"""Exercise the timed Termux launcher with a real Linux relay."""

import hashlib
import hmac
import os
from pathlib import Path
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
        digest = hashlib.sha256(relay.read_bytes()).hexdigest()
        (arm / "SHA256SUMS").write_text(f"{digest}  gnirehtet\n")

        self.pin = "00123456"
        self.env = dict(
            os.environ,
            HOME=str(self.home),
            LC_ALL="C",
            PATH=f"{self.home}:{os.environ['PATH']}",
        )
        self.pin_file = self.home / ".config" / "wgni" / "relay.pin"

    def set_pin(self, first, second):
        return subprocess.run(
            ["bash", "relay.sh", "--set-pin"],
            cwd=self.home,
            env=self.env,
            input=f"{first}\n{second}\n".encode(),
            capture_output=True,
            timeout=4,
        )

    def start(self, *options):
        self.process = subprocess.Popen(
            ["bash", "relay.sh", "--timer", *options],
            cwd=self.home,
            env=self.env,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
        )
        self.addCleanup(self.stop)
        if not self.pin_file.exists():
            self.process.stdin.write(f"{self.pin}\n{self.pin}\n".encode())
        self.process.stdin.close()
        output = b""
        while select.select([self.process.stdout], [], [], 4)[0]:
            chunk = os.read(self.process.stdout.fileno(), 4096)
            if not chunk:
                break
            output += chunk
            if b"Waiting for WGNI Aware" in output:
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
        arm = self.home / "arm64"
        relay = arm / "gnirehtet"
        relay.write_text("#!/bin/sh\nexit 0\n")
        digest = hashlib.sha256(relay.read_bytes()).hexdigest()
        (arm / "SHA256SUMS").write_text(f"{digest}  gnirehtet\n")
        normal = subprocess.run(
            ["bash", "relay.sh"], cwd=self.home, env=self.env, capture_output=True, timeout=4,
        )
        self.assertEqual(normal.returncode, 0, normal.stderr)
        self.assertIn(b"Starting relay.", normal.stdout)
        self.assertNotRegex(normal.stdout.decode(), r"[\u3400-\u9fff]")
        self.assertFalse(normal.stderr)

    def test_only_complete_stats_are_printed_and_only_on_request(self):
        # Simulate both the original verbose logger and malformed records.
        prefix = b"2026-02-07 01:02:03.004 INFO UdpStats: "
        counters = (
            b"send_would_block=1 send_retries=2 send_recovered=3 send_errors=4 "
            b"read_errors=5 queue_drops=6 client_drops=7 client_deferred=8 "
            b"client_recovered=9 client_expired=10"
        )
        line = prefix + counters + b"\n"
        tcp = (
            b"unacked_bytes=4096 peak_unacked_bytes=65535 limit_hits=8 ack_samples=5 "
            b"last_ack_ms=20 max_ack_ms=55 fast_clients=1 fast_entries=3 fast_exits=2"
        )
        tcp_line = prefix.replace(b"UdpStats", b"TcpStats") + tcp + b"\n"
        aware = (b"starts=7 clean_idle=1 slow_ack=2 retransmit=1 "
                 b"expired_busy=1 aborted=1 dns_bypass=12")
        aware_line = prefix.replace(b"UdpStats", b"AwareStats") + aware + b"\n"
        private = b"client.example.invalid:31416"
        output = b"".join([
            private + b"\n", private + line, line.replace(b"=10", b"=" + private),
            line[:-1] + b" " + private + b"\n", b"X" * 512 + line,
            line.replace(b"=10", b"=" + b"3" * 21), line,
            tcp_line.replace(b"=20 ", b"=" + private + b" "),
            tcp_line.replace(b"=20 ", b"=-20 "), tcp_line.replace(b"=20 ", b"=20.0 "),
            b"Y" * 512 + tcp_line, tcp_line[:-1] + b" " + private + b"\n",
            prefix + tcp + b"\n", tcp_line, aware_line,
            aware_line.replace(b"=12", b"=" + private),
            aware_line.replace(b"=12", b"=-12"), b"X" * 512 + aware_line,
            aware_line[:-1] + b" " + private + b"\n", tcp_line[:-1],
        ])
        arm = self.home / "arm64"
        relay = arm / "gnirehtet"
        relay.write_text(
            "#!/usr/bin/env python3\nimport os\n"
            f"os.write(1, {output!r})\nos.write(2, {private!r})\n"
        )
        digest = hashlib.sha256(relay.read_bytes()).hexdigest()
        (arm / "SHA256SUMS").write_text(f"{digest}  gnirehtet\n")
        for opts in ([], ["--stats"]):
            run = subprocess.run(
                ["bash", "relay.sh", *opts], cwd=self.home, env=self.env,
                capture_output=True, timeout=4,
            )
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertEqual(run.stderr, b"")
            self.assertNotIn(private, run.stdout)
            expected = [b"UdpStats " + counters, b"TcpStats " + tcp, b"AwareStats " + aware]
            self.assertEqual(run.stdout.splitlines()[2:], expected if opts else [])
            self.assertFalse(self.pin_file.exists())

    def test_rejects_invalid_option_combinations(self):
        for options in (["--set-pin", "--stats"], ["--stats", "--stats"], ["--bogus"]):
            run = subprocess.run(
                ["bash", "relay.sh", *options], cwd=self.home, env=self.env,
                capture_output=True, timeout=3,
            )
            self.assertNotEqual(run.returncode, 0)
            self.assertFalse(self.pin_file.exists())

    def test_stats_preserve_timer_and_suppress_normal_logs(self):
        self.shorten_minimum()
        self.start("--stats")
        with self.connect(0) as control:
            self.change(control, now_ms() + 400)
            self.assertEqual(control.recv(1), b"")
        self.assert_stopped()
        self.assertEqual(self.process.returncode, 0)
        output = self.process.stdout.read()
        self.assertNotIn(self.pin.encode(), output)
        self.assertNotIn(b"127.0.0.1", output)
        lines = output.splitlines()
        self.assertIn(b"Relay running. Press Ctrl+C to stop.", lines)
        if os.environ.get("WGNI_TEST_WIRELESS_RELAY") == "1":
            self.assertTrue(any(line.startswith(b"UdpStats send_would_block=0 ") for line in lines))
            self.assertIn(b"TcpStats unacked_bytes=0 ", output)
        else:
            self.assertNotIn(b"UdpStats ", output)
            self.assertNotIn(b"TcpStats ", output)

    def test_plain_stats_can_be_stopped_without_pin(self):
        self.process = subprocess.Popen(
            ["bash", "relay.sh", "--stats"], cwd=self.home, env=self.env,
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        )
        self.addCleanup(self.stop)
        until = time.monotonic() + 4
        while True:
            try:
                with socket.create_connection(RELAY, timeout=1) as data:
                    self.assertEqual(len(data.recv(4)), 4)
                break
            except ConnectionRefusedError:
                if time.monotonic() >= until:
                    self.fail("Regular relay did not start")
                time.sleep(0.02)
        self.assertFalse(self.pin_file.exists())
        self.process.send_signal(signal.SIGINT)
        self.assert_stopped()
        self.assertEqual(self.process.returncode, 0)
        output = self.process.stdout.read()
        self.assertNotIn(b"127.0.0.1", output)
        self.assertNotIn(b"TunnelServer", output)
        if os.environ.get("WGNI_TEST_WIRELESS_RELAY") == "1":
            self.assertIn(b"UdpStats send_would_block=0 ", output)
            self.assertIn(b"TcpStats unacked_bytes=0 ", output)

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
