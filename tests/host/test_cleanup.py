"""Run the real 0.1.0 installer and cleanup in a throwaway Termux-like home."""

import fcntl
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
ARCHIVE = ROOT / "dist/wgni-arm64.zip"


@unittest.skipUnless(ARCHIVE.exists(), "Requires the original 0.1.0 distribution")
class CleanupTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.prefix = self.home / "prefix"
        self.bin = self.prefix / "bin"
        self.bin.mkdir(parents=True)
        for name, output in [
            ("pkg", ""),
            ("getprop", "35"),
            ("uname", "aarch64"),
            ("adb", "mock-adb"),
        ]:
            exe = self.bin / name
            exe.write_text("#!/bin/sh\necho " + output + "\n")
            exe.chmod(0o700)
        self.env = dict(
            os.environ,
            HOME=str(self.home),
            PREFIX=str(self.prefix),
            ADB=str(self.bin / "adb"),
            PATH=str(self.bin) + ":" + os.environ["PATH"],
        )
        with zipfile.ZipFile(ARCHIVE) as archive:
            archive.extractall(self.home)
        subprocess.run(
            ["bash", "wgni/termux/setup/install.sh"],
            cwd=self.home,
            env=self.env,
            check=True,
            capture_output=True,
        )
        self.runtime = self.home / ".wgni"
        (self.runtime / "target.json").write_text(
            json.dumps({"serial": "192.168.1.8:44000", "owned": True, "id": "d" * 64})
        )
        self.launcher = self.bin / "wgni"
        self.tool = ROOT / "termux/clean-0.1.0.py"

    def clean(self, *args, ok=True):
        result = subprocess.run(
            ["python", str(self.tool), *args],
            cwd=self.home,
            env=self.env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(result.returncode == 0, ok, result.stdout + result.stderr)
        return result.stdout

    def test_preview_then_remove_only_legacy(self):
        keep = [
            self.home / ".android/adbkey",
            self.home / "wgni-aware/relay.sh",
            self.bin / "adb",
        ]
        for path in keep:
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(b"unchanged")
        before = {p: p.read_bytes() for p in self.home.rglob("*") if p.is_file()}
        self.assertIn(str(self.launcher), self.clean())
        self.assertEqual(
            before, {p: p.read_bytes() for p in self.home.rglob("*") if p.is_file()}
        )
        self.clean("--apply")
        for path in [self.launcher, self.runtime, self.home / "wgni"]:
            self.assertFalse(path.exists(), path)
        for path in keep:
            self.assertEqual(path.read_bytes(), b"unchanged")
        result = self.clean("--apply")
        self.assertIn("Verified files: 0", result.splitlines())

    def test_unknown_and_modified_files_survive(self):
        files = [self.launcher, self.runtime / "mine.txt", self.home / "wgni/README.md"]
        for file in files:
            file.write_text("mine")
        self.clean("--apply")
        for file in files:
            self.assertEqual(file.read_text(), "mine")

    def test_symlink_refused(self):
        self.launcher.unlink()
        self.launcher.symlink_to(self.bin / "adb")
        self.clean("--apply", ok=False)
        self.assertTrue(self.launcher.is_symlink())
        self.assertTrue(self.runtime.exists())

    def test_session_or_port_in_use(self):
        with (self.runtime / "lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.clean("--apply", ok=False)
        # Allow a second suite to run while the previous relay's closed
        # connections are in TIME_WAIT. This still creates a live listener.
        with socket.create_server(("127.0.0.1", 31416)):
            self.clean("--apply", ok=False)
        self.assertTrue(self.launcher.is_file())
        self.assertTrue(self.runtime.exists())


if __name__ == "__main__":
    unittest.main(verbosity=2)
