"""Validate the release ZIP rules with temporary files. No signing key required."""

from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from check_release_assets import check_zip_pair, digest


class AssetTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.home = Path(directory.name)
        self.directory = "wgni-0.7.0"
        binary = patch("check_release_assets.ARM64", digest(b"relay"))
        binary.start()
        self.addCleanup(binary.stop)
        self.apk = self.home / "example.apk"
        self.apk.write_bytes(b"sample")
        self.files = {
            "README.md": b"readme", "LICENSE.gnirehtet": b"license",
            "arm64/gnirehtet": b"relay", "arm64/NOTICE.txt": b"notice",
            "arm64/SHA256SUMS": (digest(b"relay") + "  gnirehtet\n").encode(),
            "docs/per-app-vpn.md": b"vpn",
        }
        for name in ("relay.sh", "timed_relay.py", "nord_bridge.py", "nord_profile.py"):
            self.files[name] = (ROOT / "termux" / name).read_bytes()

    def bundle(self, name, entries):
        path = self.home / name
        with ZipFile(path, "w") as archive:
            for filename, data in entries.items():
                archive.writestr(self.directory + "/" + filename, data)
        return path

    def check(self, **combined_changes):
        relay = self.bundle("relay.zip", {**self.files, "START.md": b"setup"})
        combined = self.bundle("full.zip", {**self.files, self.apk.name: b"sample", **combined_changes})
        check_zip_pair(relay, combined, self.apk)

    def test_matching_assets(self):
        self.check()

    def test_inconsistent_apk_or_bundle(self):
        for entry in (self.apk.name, "arm64/gnirehtet", "nord_profile.py"):
            with self.subTest(entry=entry), self.assertRaises(ValueError):
                self.check(**{entry: b"unexpected"})

    def test_missing_or_stale_scripts_in_both_archives(self):
        for name in ("nord_bridge.py", "nord_profile.py"):
            original = self.files.pop(name)
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.check()
            self.files[name] = b"older"
            with self.subTest(stale=name), self.assertRaises(ValueError):
                self.check()
            self.files[name] = original

    def test_invalid_arm64_checksum(self):
        self.files["arm64/SHA256SUMS"] = b"incorrect"
        with self.assertRaises(ValueError):
            self.check()

    def test_replacing_both_binary_and_checksum_is_rejected(self):
        self.files["arm64/gnirehtet"] = b"different"
        self.files["arm64/SHA256SUMS"] = (digest(b"different") + "  gnirehtet").encode()
        with self.assertRaises(ValueError):
            self.check()

    def test_both_archives_must_match_the_launch_path(self):
        self.directory = "wgni-0.6.2"
        with self.assertRaises(ValueError):
            self.check()

    def test_exclude_local_state_and_preview_binary(self):
        for name in ("WGNI-local.ovpn", "../file", "bridge.json", "relay.pin", "arm64/wgni-accounting"):
            self.files[name] = b"unwanted"
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.check()
            del self.files[name]


if __name__ == "__main__":
    unittest.main()
