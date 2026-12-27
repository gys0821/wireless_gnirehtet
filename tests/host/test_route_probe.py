"""Offline checks for the P0 echo format, accounting and Termux probes."""

import argparse
import queue
import socket
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from unittest.mock import patch

import route_probe as probe


@contextmanager
def server(log, **options):
    ready = queue.Queue()
    stop = threading.Event()
    with ThreadPoolExecutor(max_workers=1) as worker:
        future = worker.submit(probe.serve, "127.0.0.1", 0, emit=log.append, ready=ready.put,
                               stop=stop, **options)
        try:
            yield ready.get(timeout=3)
        finally:
            stop.set()
            future.result(timeout=3)


class RouteProbeTest(unittest.TestCase):
    def test_egress_aliases_across_roles_and_transports(self):
        log = []
        evidence = probe.Evidence(log.append)
        self.assertTrue(evidence.accept("192.0.2.1", "TCP", b"WGNI-P0 D private-TP4\n"))
        self.assertTrue(evidence.accept("192.0.2.2", "UDP", b"WGNI-P0 V private-UN5\n"))
        self.assertTrue(evidence.accept("192.0.2.1", "UDP", b"WGNI-P0 V private-UP6\n"))
        self.assertTrue(evidence.accept("192.0.2.1", "TCP", b"WGNI-P0 X private-TP4\n"))
        self.assertIn("D TCP E1 request=TP4 count=1", log[0])
        self.assertIn("V UDP E2 request=UN5 count=1", log[1])
        self.assertIn("V UDP E1 request=UP6 count=1", log[2])
        self.assertIn("X TCP E1 count=1", log[3])
        self.assertNotIn("private", "".join(log))
        self.assertNotIn("192.0.", "".join(log))
        with patch.object(probe, "MAX_EGRESSES", 2):
            self.assertFalse(evidence.accept("192.0.2.3", "TCP", b"WGNI-P0 D a\n"))

    def test_only_exact_test_envelopes(self):
        evidence = probe.Evidence(lambda _: self.fail("Invalid input was logged"))
        for line in (b"", b"WGNI-P0 X \n", b"WGNI-P0 Z a\n", b"WGNI-P0 D x\r\n",
                     b"WGNI-P0 Y invalid!", b"WGNI-P0 X a\nWGNI-P0 Y a\n",
                     b"WGNI-P0 D " + b"x" * 49 + b"\n", b"WGNI-P0 D \xff\n"):
            self.assertFalse(evidence.accept("127.0.0.1", "UDP", line))
        self.assertFalse(evidence.names)
        for invalid in ("0.0.0.0", "255.255.255.255", "224.0.0.1", "example.com", "::1"):
            with self.assertRaises(argparse.ArgumentTypeError):
                probe.ipv4(invalid)

    def test_tcp_fragmentation_pipelining_and_invalid_close(self):
        log = []
        first = b"WGNI-P0 X " + b"x" * 48 + b"\n"
        second = b"WGNI-P0 Y b\n"
        with server(log) as endpoint, socket.create_connection(endpoint, timeout=2) as conn:
            conn.sendall(first[:5])
            conn.sendall(first[5:] + second)
            with conn.makefile("rb") as replies:
                self.assertEqual(replies.readline(), first)
                self.assertEqual(replies.readline(), second)
                conn.sendall(b"WGNI-P0 V BAD!\n")
                self.assertEqual(replies.readline(), b"")
        self.assertIn("total X TCP E1 count=1", log)
        self.assertIn("total Y TCP E1 count=1", log)

    def test_udp_drops_truncated_prefix_and_wrong_role(self):
        log = []
        with server(log) as endpoint, socket.socket(type=socket.SOCK_DGRAM) as conn:
            conn.settimeout(0.3)
            conn.connect(endpoint)
            conn.send(b"WGNI-P0 D " + b"x" * 48 + b"\nmore")
            conn.send(b"WGNI-P0 Z z\n")
            with self.assertRaises(socket.timeout):
                conn.recv(128)
            data = b"WGNI-P0 X uX_1-z\n"
            conn.send(data)
            self.assertEqual(conn.recv(128), data)
        self.assertIn("total X UDP E1 count=1", log)

    def test_reuse_releases_only_to_original_udp_endpoint_once(self):
        log = []
        with (server(log, reuse_test=True) as endpoint,
              socket.socket(type=socket.SOCK_DGRAM) as first,
              socket.socket(type=socket.SOCK_DGRAM) as other):
            for conn in (first, other):
                conn.connect(endpoint)
                conn.settimeout(1)
            x, y = b"WGNI-P0 X u1\n", b"WGNI-P0 Y u2\n"
            first.send(x)
            first.settimeout(0.2)
            with self.assertRaises(socket.timeout):
                first.recv(128)
            other.send(y)
            self.assertEqual(other.recv(128), y)
            first.settimeout(1)
            first.send(y)
            self.assertEqual(first.recv(128), x)
            first.send(b"WGNI-P0 Y u3\n")
            self.assertEqual(first.recv(128), b"WGNI-P0 Y u3\n")
        self.assertEqual(log.count("reuse: released X, suppressed Y echo"), 1)

    def test_termux_fresh_and_persistent(self):
        log = []
        with server(log) as endpoint:
            self.assertTrue(probe.direct(endpoint, 3, emit=log.append, interval=0))
        for tag in ("TP", "TN", "UP", "UN"):
            reused = 2 if tag[1] == "P" else 0
            self.assertIn(f"D {tag} try=3 echo=3 reused={reused} fail=0", log)
        self.assertIn("total D TCP E1 count=6", log)
        self.assertIn("total D UDP E1 count=6", log)
        self.assertNotIn("127.0.0.1", "".join(log))

    def test_termux_wrong_echo_discards_socket(self):
        with patch.object(probe.socket, "socket") as create:
            create.return_value.recv.return_value = b"WGNI-P0 D stale\n"
            for tag in ("TP", "UP"):
                lane = probe.Lane(tag)
                self.assertFalse(lane.request(("127.0.0.1", 31417), "id", float("inf")))
                self.assertIsNone(lane.sock)
                self.assertEqual(lane.echoes, 0)
                self.assertEqual(lane.attempts, 1)
            self.assertEqual(create.return_value.close.call_count, 2)


if __name__ == "__main__":
    unittest.main()
