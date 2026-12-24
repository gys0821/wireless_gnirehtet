"""Exercise the receiver-side goodput tool with a local file server."""

import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import subprocess
import sys
import threading
import unittest

SCRIPT = Path(__file__).resolve().parents[2] / "termux" / "measure_download.py"
BODY = bytes(range(251)) * 400
DIGEST = hashlib.sha256(BODY).hexdigest()


class File(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        path = self.path.split("?")[0]
        # None of the four requests may finish until all have arrived.
        different = path == "/mixed" and self.server.rendezvous.wait(timeout=5) == 0
        self.send_response(302 if path == "/redirect" else 200)
        if path != "/unknown":
            self.send_header("Content-Length", str(len(BODY)))
        if path == "/compressed":
            self.send_header("Content-Encoding", "gzip")
        self.end_headers()
        content = BODY[:-1] + b"!" if different else BODY
        self.wfile.write(content[:-1] if path == "/short" else content)


class DownloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        server = ThreadingHTTPServer(("127.0.0.1", 0), File)
        cls.gate = server.rendezvous = threading.Barrier(4)
        cls.addClassCleanup(server.server_close)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        cls.addClassCleanup(thread.join)
        cls.addClassCleanup(server.shutdown)
        cls.base = f"http://127.0.0.1:{server.server_port}"

    def check_url(self, path, *options):
        result = subprocess.run(
            [sys.executable, "-I", str(SCRIPT), self.base + path + "?token=private", *options],
            timeout=10, capture_output=True, text=True,
        )
        self.assertNotIn("private", result.stdout + result.stderr)
        self.assertNotIn("127.0.0.1", result.stdout + result.stderr)
        return result

    def test_verified_size_and_hash_per_stream(self):
        for n in (1, 4):
            run = self.check_url("/file", "--streams", str(n), "--sha256", DIGEST.upper())
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertIn(f"streams={n} bytes={n * len(BODY)} ", run.stdout)
            self.assertIn(" Mbps=", run.stdout)
            self.assertIn(f"sha256={DIGEST}", run.stdout)

    def test_four_concurrent_downloads_must_match_even_without_a_reference_hash(self):
        run = self.check_url("/mixed", "--streams", "4")
        self.assertFalse(self.gate.broken)
        self.assertNotEqual(run.returncode, 0)
        self.assertEqual(run.stdout, "")

    def test_never_publish_partial_results(self):
        for path in ("/short", "/redirect", "/unknown", "/compressed", "/file"):
            with self.subTest(path=path):
                run = self.check_url(path, "--sha256", "0" * 64 if path == "/file" else DIGEST)
                self.assertNotEqual(run.returncode, 0)
                self.assertEqual(run.stdout, "")


if __name__ == "__main__":
    unittest.main(verbosity=2)
