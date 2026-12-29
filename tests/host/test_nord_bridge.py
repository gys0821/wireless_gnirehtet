"""Exercise the Termux OpenVPN bridge over real loopback sockets, without a VPN account."""

import asyncio
import contextlib
import hmac
import io
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "termux"))
import nord_bridge
from nord_bridge import Bridge

LOCAL = "127.0.0.1"
CONNECT = b"CONNECT 127.0.0.1:1 HTTP/1.0\r\n"
# A synthetic OpenVPN TCP hard-reset client v2 frame. No real credentials or packets.
RESET = b"\x00\x20\x38" + bytes(range(1, 32))


def mac(key, msg):
    return hmac.digest(key, msg, "sha256").hex().encode()


async def bounded(awaitable):
    return await asyncio.wait_for(awaitable, 3)


async def close(writer):
    writer.close()
    with contextlib.suppress(ConnectionError):
        await bounded(writer.wait_closed())


async def until_closed(reader):
    try:
        return await bounded(reader.read())
    except ConnectionResetError:
        return b""


class ConfigurationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.home = Path(temporary.name)
        self.config = self.home / "storage-test.json"
        replacement = patch.object(nord_bridge, "CONFIG", self.config)
        replacement.start()
        self.addCleanup(replacement.stop)

    def test_preview_and_standard_relay_state_are_not_adopted_or_stopped(self):
        root = self.home / ".config" / "wgni"
        root.mkdir(parents=True)
        contents = {
            "nord38.json": json.dumps(dict(remote="8.8.8.8", remote_port=80,
                                           key=secrets.token_hex(32), access=secrets.token_hex(32))),
            "nord38.session": secrets.token_hex(16),
            "relay.mode": "managed",
            "relay.pin": "existing relay settings",
        }
        for name, value in contents.items():
            nord_bridge.atomic_write(root / name, value)

        def command(action):
            return subprocess.run([sys.executable, "-IB", nord_bridge.__file__, action],
                                  env=dict(os.environ, HOME=str(self.home)),
                                  capture_output=True, text=True, timeout=5)

        stopped = command("stop")
        self.assertEqual(stopped.returncode, 0, stopped.stderr)
        for name, value in contents.items():
            self.assertEqual((root / name).read_text(), value)
        status = command("status")
        self.assertNotEqual(status.returncode, 0)
        self.assertIn("Run setup first", status.stderr)
        self.assertNotIn(contents["nord38.session"], status.stdout + status.stderr)

    def test_private_config_and_credential_rotation(self):
        key = secrets.token_hex(32)
        source = self.home / "nord.ovpn"
        source.write_text("input")
        exports = self.home / "storage" / "downloads"
        exports.mkdir(parents=True)
        out = io.StringIO()
        # Only the profile parser is substituted. The converter has separate tests.
        def convert(text, port):
            self.assertEqual((text, port), ("input", 1))
            return "remote 127.0.0.1 1\n", ("8.8.8.8", 443)

        with patch.object(Path, "home", return_value=self.home), \
                patch.object(nord_bridge, "convert", side_effect=convert), \
                patch.object(nord_bridge.getpass, "getpass", return_value=key), \
                patch.object(sys.stdin, "isatty", return_value=True), \
                contextlib.redirect_stdout(out):
            nord_bridge.setup(source)
            first = nord_bridge.load()
            nord_bridge.setup(source)
            second = nord_bridge.load()
        self.assertEqual(second.key.hex(), key)
        self.assertNotEqual(first.token, second.token)
        self.assertEqual(self.config.stat().st_mode & 0o077, 0)
        profile = (exports / "WGNI-local.ovpn").read_text()
        self.assertNotIn(key, profile + out.getvalue())
        self.assertIn("only WGNI Aware", out.getvalue())
        self.assertNotIn("WGNI OpenVPN Test", out.getvalue())
        self.assertNotIn("8.8.8.8", profile)
        self.assertIn("remote 127.0.0.1 1\n", profile)
        self.assertIn(f"http-proxy 127.0.0.1 {nord_bridge.PORT}\n", profile)
        self.assertIn(f"CUSTOM-HEADER X-WGNI {second.token.decode()}\n", profile)
        self.assertNotIn(second.token.decode(), out.getvalue())

    def test_old_config_defaults_to_443_and_invalid_port_is_never_coerced(self):
        config = dict(remote="8.8.8.8", key=secrets.token_hex(32), access=secrets.token_hex(32))
        nord_bridge.atomic_write(self.config, json.dumps(config))
        self.assertEqual(nord_bridge.load().remote_port, 443)
        for wrong in (None, "80", 80.0, True, 0, 8080, 65536, [80, 443]):
            with self.subTest(wrong=wrong), self.assertRaises(ValueError):
                nord_bridge.atomic_write(self.config, json.dumps(dict(config, remote_port=wrong)))
                nord_bridge.load()

    def test_untrusted_config_and_non_public_endpoints_rejected(self):
        config = dict(remote="8.8.8.8", key=secrets.token_hex(32), access=secrets.token_hex(32))
        nord_bridge.atomic_write(self.config, json.dumps(config))
        self.config.chmod(0o644)
        with self.assertRaises(ValueError):
            nord_bridge.load()
        target = self.config.with_name("linked-config")
        self.config.rename(target)
        target.chmod(0o600)
        self.config.symlink_to(target)
        with self.assertRaises(ValueError):
            nord_bridge.load()
        for addr in ("127.0.0.1", "10.1.0.1", "169.254.2.6", "239.255.0.5", "::1", "localhost"):
            with self.subTest(endpoint=addr):
                nord_bridge.atomic_write(self.config, json.dumps(dict(config, remote=addr)))
                with self.assertRaises(ValueError):
                    nord_bridge.load()


class BridgeTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.key = secrets.token_bytes(32)
        self.access = secrets.token_bytes(32)
        self.token = mac(self.access, b"WGNI-PROXY-1")
        self.auth = b"X-WGNI: " + self.token + b"\r\n"
        self.request = CONNECT + self.auth + b"Host: 127.0.0.1\r\n\r\n"
        self.bridge = Bridge(LOCAL, 0, self.key, self.access)
        self.peers = asyncio.Queue()
        self.upstream = await self.listen(self.accept_peer)
        self.bridge.remote_port = self.upstream
        self.tunnel = await self.listen(self.bridge.tunnel)
        self.control = await self.listen(self.bridge.control)

    async def listen(self, callback):
        server = await asyncio.start_server(callback, LOCAL, 0, limit=8192)
        self.addAsyncCleanup(server.wait_closed)
        self.addCleanup(server.close)
        return server.sockets[0].getsockname()[1]

    def accept_peer(self, reader, writer):
        self.addAsyncCleanup(close, writer)
        self.peers.put_nowait((reader, writer))

    async def connect(self, port):
        reader, writer = await bounded(asyncio.open_connection(LOCAL, port))
        self.addAsyncCleanup(close, writer)
        return reader, writer

    async def status(self):
        nonce = secrets.token_hex(16).encode()
        challenge = b"WG1 " + nonce
        reader, writer = await self.connect(self.control)
        writer.write(challenge + b" " + mac(self.key, challenge) + b"\n")
        reply = await bounded(reader.readline())
        self.assertTrue(reply.endswith(b"\n"))
        data, signature = reply.rstrip(b"\n").rsplit(b" ", 1)
        self.assertEqual(signature, mac(self.key, data))
        prefix, echoed, state, epoch, sent, received = data.split(b" ")
        self.assertEqual((prefix, echoed), (b"WG1", nonce))
        self.assertRegex(epoch, rb"^[0-9a-f]{32}$")
        return state, epoch, int(sent), int(received)

    async def open_tunnel(self, request=None):
        reader, writer = await self.connect(self.tunnel)
        writer.write(request or self.request)
        reply = await bounded(reader.readuntil(b"\r\n\r\n"))
        self.assertEqual(reply.split()[1], b"200")
        return reader, writer

    async def establish(self):
        client, sender = await self.open_tunnel()
        sender.write(RESET)
        peer, receiver = await bounded(self.peers.get())
        self.assertEqual(await bounded(peer.readexactly(len(RESET))), RESET)
        receiver.write(b"\x00\x03\x40ab")
        self.assertEqual(await bounded(client.readexactly(5)), b"\x00\x03\x40ab")
        return client, sender, peer, receiver

    async def test_pump_reuses_its_timeout_and_preserves_every_drain(self):
        # Keep the stream buffered to measure scheduled work, not wall time
        # or the host kernel's socket buffer size.
        data = bytes(range(256)) * 8192
        source = asyncio.StreamReader()
        source.feed_data(data)
        source.feed_eof()

        class Sink:
            def __init__(self):
                self.transport = self
                self.output = bytearray()
                self.drains = 0

            def get_write_buffer_size(self):
                return 0

            def write(self, part):
                self.output.extend(part)

            async def drain(self):
                self.drains += 1

        sink = Sink()
        loop = asyncio.get_running_loop()
        with patch.object(loop, "call_at", wraps=loop.call_at) as timers:
            await self.bridge.pump(source, sink, True)
        self.assertEqual(sink.output, data)
        self.assertEqual(self.bridge.sent, len(data))
        self.assertEqual(sink.drains, 32)
        self.assertLessEqual(timers.call_count, 2)

    async def test_pump_bounds_idle_reads_and_backpressured_writes(self):
        class Blocked:
            def __init__(self):
                self.transport = self

            def get_write_buffer_size(self):
                return 100000

            def write(self, part):
                pass

            async def drain(self):
                await asyncio.Event().wait()

        for outbound in (False, True):
            with self.subTest(outbound=outbound), \
                    patch.object(nord_bridge, "READ_TIMEOUT", 150 if outbound else .05), \
                    patch.object(nord_bridge, "WRITE_TIMEOUT", .05):
                source = asyncio.StreamReader()
                if outbound:
                    source.feed_data(b"blocked")
                task = asyncio.create_task(self.bridge.pump(source, Blocked(), outbound))
                try:
                    done, _ = await asyncio.wait([task], timeout=1)
                    self.assertTrue(done, "Blocked pump did not stop")
                    self.assertTrue(task.cancelled() or isinstance(task.exception(), asyncio.TimeoutError))
                finally:
                    task.cancel()
                    await asyncio.gather(task, return_exceptions=True)
                self.assertEqual((self.bridge.sent, self.bridge.received), (0, 0))
                self.assertFalse(self.bridge.active)

    async def test_stalled_upstream_cannot_flush_after_the_next_stream_starts(self):
        class Upstream:
            def __init__(self):
                self.transport = self
                self.sent = bytearray()
                self.aborted = False
                self.closed = False

            def write(self, data):
                self.sent.extend(data)

            def get_write_buffer_size(self):
                return len(self.sent) - len(RESET)

            async def drain(self):
                if self.get_write_buffer_size():
                    await asyncio.Event().wait()

            def close(self):
                self.closed = True

            async def wait_closed(self):
                await asyncio.Event().wait()

            def abort(self):
                self.aborted = True

        for eof in (False, True):
            with self.subTest(eof=eof):
                out = Upstream()
                client, sender = await self.connect(self.tunnel)
                with patch.object(asyncio, "open_connection", return_value=(asyncio.StreamReader(), out)), \
                        patch.object(nord_bridge, "WRITE_TIMEOUT", .05), \
                        patch.object(nord_bridge, "CLOSE_TIMEOUT", .05):
                    if eof:
                        # Drain was below the high water mark but queued bytes
                        # prevent a graceful close from finishing.
                        async def below_limit():
                            pass
                        out.drain = below_limit
                    sender.write(self.request + RESET + b"pending")
                    if eof:
                        sender.write_eof()
                    self.assertIn(b" 200 ", await bounded(client.readuntil(b"\r\n\r\n")))
                    self.assertEqual(await until_closed(client), b"")
                self.assertEqual(out.sent, RESET + b"pending")
                self.assertTrue(out.aborted)
                self.assertEqual(out.closed, eof)
                self.assertFalse(self.bridge.active or self.bridge.busy)
                self.assertEqual(self.bridge.state, "WAIT")
        await self.establish()
        self.assertEqual((await self.status())[0], b"UP")

    async def test_managed_stop_closes_live_stream_and_partial_clients_before_return(self):
        # Python 3.12+ waits for accepted streams on server shutdown. Exercise
        # a live OpenVPN session and incomplete control/proxy requests together.
        ports = {}
        start_server = asyncio.start_server
        async def ephemeral(handler, host, port, **options):
            server = await start_server(handler, host, 0, **options)
            ports[port] = server.sockets[0].getsockname()[1]
            return server

        with tempfile.TemporaryDirectory() as tmp, patch.object(asyncio, "start_server", ephemeral), \
                patch.object(asyncio.get_running_loop(), "add_signal_handler"), \
                patch.object(nord_bridge, "TICKET", Path(tmp) / "bridge.session"), \
                contextlib.redirect_stdout(io.StringIO()):
            runner = asyncio.create_task(nord_bridge.run(self.bridge))
            writers = []
            try:
                for _ in range(200):
                    if nord_bridge.TICKET.exists() or runner.done():
                        break
                    await asyncio.sleep(.01)
                self.assertTrue(nord_bridge.TICKET.exists())
                self.tunnel = ports[nord_bridge.PORT]
                self.control = ports[nord_bridge.CONTROL]
                client, sender, peer, receiver = await self.establish()
                writers.extend([sender, receiver])
                pending, incomplete = await self.connect(self.tunnel)
                writers.append(incomplete)
                incomplete.write(b"CONN")
                probe, partial = await self.connect(self.control)
                writers.append(partial)
                partial.write(b"WG1 ")
                self.assertEqual((await self.status())[0], b"UP")
                self.assertEqual((self.bridge.pending, self.bridge.control_pending), (2, 1))
                # The timer supervisor truncates the authenticated session's inode.
                nord_bridge.TICKET.write_bytes(b"")
                done, _ = await asyncio.wait([runner], timeout=2.5)
                self.assertTrue(done, "Bridge shutdown stalled with open clients")
                await runner
                self.assertFalse(self.bridge.active or self.bridge.busy)
                self.assertEqual((self.bridge.pending, self.bridge.control_pending), (0, 0))
                self.assertFalse(nord_bridge.TICKET.exists())
                for stream in (client, peer, pending, probe):
                    self.assertEqual(await until_closed(stream), b"")
                for port in (self.control, self.tunnel):
                    with self.assertRaises(ConnectionRefusedError):
                        await bounded(asyncio.open_connection(LOCAL, port))
            finally:
                for writer in writers:
                    writer.close()
                runner.cancel()
                await asyncio.gather(runner, return_exceptions=True)

    async def test_dial_uses_only_the_selected_tcp_port(self):
        for port in (80, 443):
            reader, writer = await self.open_tunnel()
            self.bridge.remote_port = port
            with patch.object(asyncio, "open_connection", side_effect=ConnectionRefusedError) as dial:
                writer.write(RESET)
                self.assertEqual(await bounded(reader.read()), b"")
                dial.assert_awaited_once_with(LOCAL, port, family=socket.AF_INET)
            self.assertFalse(self.bridge.active)
            self.assertFalse(self.bridge.busy)

    async def test_auth_target_and_header_failures_never_contact_upstream(self):
        for label, request in (
            ("missing", CONNECT + b"\r\n"),
            ("wrong", CONNECT + b"X-WGNI: " + b"0" * 64 + b"\r\n\r\n"),
            ("control key", self.request.replace(self.token, mac(self.key, b"WGNI-PROXY-1"))),
            ("duplicate", CONNECT + self.auth * 2 + b"\r\n"),
            ("mixed case duplicate", CONNECT + self.auth + self.auth.lower() + b"\r\n"),
            ("wrong host", self.request.replace(b"127.0.0.1:1", b"127.0.0.2:1")),
            ("wrong port", self.request.replace(b":1 ", b":443 ")),
            ("Host mismatch", CONNECT + self.auth + b"Host: 127.0.0.2\r\n\r\n"),
            ("bad field", CONNECT + self.auth + b"x: one\x00two\r\n\r\n"),
            ("get", self.request.replace(b"CONNECT ", b"GET ")),
            ("smuggling", CONNECT + self.auth + b"Content-Length: 42\r\n\r\n"),
            ("chunked", CONNECT + self.auth + b"Transfer-Encoding: chunked\r\n\r\n"),
            ("oversized", CONNECT + self.auth + b"X-Pad: " + b"0" * 9000 + b"\r\n\r\n"),
        ):
            with self.subTest(case=label):
                reader, writer = await self.connect(self.tunnel)
                writer.write(request + RESET)
                reply = await until_closed(reader)
                self.assertNotIn(b" 200 ", reply)
                self.assertNotIn(self.token, reply)
                self.assertTrue(self.peers.empty())
        self.assertFalse(self.bridge.active)

    async def test_proxy_token_cannot_authenticate_control(self):
        for nonce, key in (
            (secrets.token_hex(16).encode(), bytes.fromhex(self.token.decode())),
            (secrets.token_hex(16).encode(), self.access),
            (b"0" * 31, self.key),
            (b"q" * 32, self.key),
        ):
            challenge = b"WG1 " + nonce
            reader, writer = await self.connect(self.control)
            writer.write(challenge + b" " + mac(key, challenge) + b"\n")
            writer.write_eof()
            self.assertNotIn(b"WG1 ", await until_closed(reader))
        self.assertEqual((await self.status())[0], b"WAIT")
        self.assertTrue(self.peers.empty())

    async def test_wrong_and_truncated_openvpn_records_fail_closed(self):
        for body in (b"\x00\x00", b"\x10\x01", RESET[:2] + b"\x20" + RESET[3:], RESET[:6]):
            reader, writer = await self.open_tunnel()
            writer.write(body)
            writer.write_eof()
            await until_closed(reader)
            self.assertTrue(self.peers.empty())
            self.assertFalse(self.bridge.active)

    async def test_http_11_pipelined_reset_v3(self):
        request = (b"CONNECT 127.0.0.1:1 HTTP/1.1\r\nHost: 127.0.0.1:1\r\n"
                   b"User-Agent: OpenVPN\r\n" + self.auth.lower() + b"\r\n")
        reset3 = RESET[:2] + b"\x50" + RESET[3:]
        client, sender = await self.open_tunnel(request + reset3)
        peer, receiver = await bounded(self.peers.get())
        self.assertEqual(await bounded(peer.readexactly(len(reset3))), reset3)
        await close(receiver)
        await until_closed(client)
        self.assertFalse(self.bridge.active)

    async def test_fragmented_first_record_and_bidirectional_bytes(self):
        self.assertEqual((await self.status())[0], b"WAIT")
        reader, writer = await self.open_tunnel(CONNECT + self.auth + b"\r\n")
        self.assertTrue(self.peers.empty())
        for fragment in (RESET[:1], RESET[1:7], RESET[7:]):
            writer.write(fragment)
            await writer.drain()
            await asyncio.sleep(0)
        peer, receiver = await bounded(self.peers.get())
        self.assertEqual(await bounded(peer.readexactly(len(RESET))), RESET)
        self.assertFalse(self.bridge.active)
        self.assertNotEqual((await self.status())[0], b"UP")

        outgoing = bytes(range(256)) * 1025
        incoming = b"\x00\x03\x40ab" + outgoing[::-1]
        writer.write(outgoing)
        receiver.write(incoming)
        self.assertEqual(await bounded(peer.readexactly(len(outgoing))), outgoing)
        self.assertEqual(await bounded(reader.readexactly(len(incoming))), incoming)
        state, epoch, sent, received = await self.status()
        self.assertEqual(state, b"UP")
        self.assertTrue(self.bridge.active)
        self.assertEqual((sent, received), (len(RESET) + len(outgoing), len(incoming)))
        self.assertEqual((self.bridge.sent, self.bridge.received), (sent, received))
        self.assertEqual((await self.status())[1], epoch)

    async def test_second_connection_does_not_replace_first_and_recovery_is_fresh(self):
        client, sender, peer, receiver = await self.establish()
        before = await self.status()
        self.assertEqual(before[0], b"UP")
        other, attempted = await self.connect(self.tunnel)
        attempted.write(self.request + RESET)
        await until_closed(other)
        self.assertTrue(self.peers.empty())
        sender.write(b"live")
        self.assertEqual(await bounded(peer.readexactly(4)), b"live")
        self.assertEqual((await self.status())[1], before[1])

        await close(receiver)
        await until_closed(client)
        self.assertFalse(self.bridge.active)
        self.assertNotEqual((await self.status())[0], b"UP")
        client, sender, peer, receiver = await self.establish()
        after = await self.status()
        self.assertEqual(after[0], b"UP")
        self.assertNotEqual(before[1], after[1])
        await close(sender)
        await until_closed(peer)
        self.assertFalse(self.bridge.active)

    async def test_refused_upstream_never_becomes_ready_and_can_retry(self):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as unused:
            unused.bind((LOCAL, 0))
            self.bridge.remote_port = unused.getsockname()[1]
            reader, writer = await self.open_tunnel()
            writer.write(RESET)
            await until_closed(reader)
            self.assertFalse(self.bridge.active)
            self.assertNotEqual((await self.status())[0], b"UP")
            self.assertTrue(self.peers.empty())
        self.bridge.remote_port = self.upstream
        await self.establish()
        self.assertEqual((await self.status())[0], b"UP")


if __name__ == "__main__":
    unittest.main()
