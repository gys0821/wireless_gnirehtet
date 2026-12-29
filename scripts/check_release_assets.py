"""Check the local standalone and combined distributions. Never sign or publish."""

import argparse
import hashlib
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
from zipfile import BadZipFile, ZipFile

ROOT = Path(__file__).resolve().parents[1]
# The provider still calls this exact directory for an in-place upgrade.
# Both the published and device-tested ZIPs contain this ARM64 executable.
BASE = "0.7.0"
RELAY_DIR = "wgni-0.7.0"
ARM64 = "0d826b332ac4d4b08f21249e3c202112cc1ddb1c4527559899ce80039460f18f"
REFERENCE = "19d7dcc90d546d64a822cc226d7341dd00ee2fb121815ed9cf51450dc8485262"


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def contents(archive):
    files = {}
    with ZipFile(archive) as bundle:
        for item in bundle.infolist():
            if item.is_dir():
                continue
            name = PurePosixPath(item.filename)
            require(not name.is_absolute() and ".." not in name.parts and len(name.parts) >= 2
                    and str(name) == item.filename and "\\" not in item.filename, "Invalid bundle path")
            require((item.external_attr >> 16) & 0o170000 in (0, 0o100000), "Non-file ZIP entry")
            require(name not in files, "Duplicate ZIP entry")
            files[name] = bundle.read(item)
    return files


def check_zip_pair(relay, combined, apk, *, baseline=False):
    files = contents(relay)
    full = contents(combined)
    root = PurePosixPath(RELAY_DIR)
    require({p.parts[0] for p in files.keys() | full.keys()} == {RELAY_DIR},
            f"Both ZIPs must use the automatic launcher directory {RELAY_DIR}")
    require(full.pop(root / apk.name, None) == apk.read_bytes(), "Different or missing embedded APK")
    instructions = files.pop(root / "START.md", None)
    require(instructions, "Missing standalone relay instructions")
    require(full.pop(root / "START.md", instructions) == instructions, "Conflicting installation instructions")
    require(full == files, "Relay contents differ between ZIPs")
    allowed = {
        "README.md", "LICENSE.gnirehtet", "arm64/NOTICE.txt", "arm64/gnirehtet",
        "arm64/SHA256SUMS", "relay.sh", "timed_relay.py", "clean-0.1.0.py",
        "legacy-0.1.0.sha256", "SHA256SUMS",
    }
    if not baseline:
        allowed.update({"nord_bridge.py", "nord_profile.py"})
    for name in files:
        path = name.relative_to(root)
        guide = path.parent == PurePosixPath("docs") and path.suffix == ".md"
        require(str(path) in allowed or guide, "Unexpected file in the relay bundle")
    for name in ("README.md", "LICENSE.gnirehtet", "arm64/NOTICE.txt", "docs/per-app-vpn.md"):
        require(files.get(root / name), f"Missing {name}")
    binary = files[root / "arm64/gnirehtet"]
    require(digest(binary) == ARM64, "Unrecognized ARM64 relay executable")
    expected = ARM64 + "  gnirehtet"
    require(files[root / "arm64/SHA256SUMS"].decode().strip() == expected,
            "Invalid ARM64 relay checksum")
    if baseline:
        return
    for name in ("relay.sh", "timed_relay.py", "nord_bridge.py", "nord_profile.py"):
        require(files.get(root / name) == (ROOT / "termux" / name).read_bytes(),
                f"Missing or outdated Termux file {name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--baseline", action="store_true", help="check only the published 0.7.0 baseline")
    mode.add_argument("--update-from", type=Path, metavar="OFFICIAL_070_APK")
    parser.add_argument("--version", help="candidate version, for example 0.7.1")
    args = parser.parse_args()
    if args.baseline and args.version:
        parser.error("The baseline always uses 0.7.0")
    version = BASE if args.baseline else args.version
    if not version or not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        parser.error("Specify a numeric --version for the update")
    directory = args.directory
    apk = directory / f"WGNI-Aware-{version}-release.apk"
    relay = directory / f"WGNI-Termux-{version}-arm64.zip"
    combined = directory / f"wgni-aware-{version}.zip"
    checksums = (directory / f"SHA256SUMS-{version}").read_text().splitlines()
    expected = [f"{digest(f.read_bytes())}  {f.name}" for f in (apk, relay, combined)]
    require(sorted(checksums) == sorted(expected), "SHA256SUMS mismatch")
    require(digest((args.update_from or apk).read_bytes()) == REFERENCE, "Wrong public 0.7.0 APK")
    if args.baseline:
        require(digest(relay.read_bytes()) == "2804bce0f74b83e27a0d538c0bb192119b9a2ae439abb665644ea6e6d141d8f6"
                and digest(combined.read_bytes()) == "cd2538b12be5060c108babaac5f7565b4711e00d4bbeb37db00ff7324b03e267",
                "Wrong public 0.7.0 ZIPs")
    command = [sys.executable, ROOT / "scripts/check_apk.py", apk]
    if args.baseline:
        command.append("--published-070")
    if args.update_from:
        command.extend(["--update-from", args.update_from])
    subprocess.run(command, check=True)
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    tools = Path(sdk) / "build-tools/35.0.0" if sdk else Path()
    subprocess.run([str(tools / "apksigner"), "verify", apk], check=True)
    meta = subprocess.check_output([str(tools / "aapt"), "dump", "badging", apk], text=True)
    require(f"versionName='{version}'" in meta.splitlines()[0] and "application-debuggable" not in meta,
            "Wrong APK version or a debuggable build")
    check_zip_pair(relay, combined, apk, baseline=args.baseline)
    print(f"Verified {version} signed APK, standalone relay, combined ZIP and checksums.")


if __name__ == "__main__":
    try:
        main()
    except (BadZipFile, OSError, KeyError, ValueError) as error:
        sys.exit(f"Invalid release assets · {error}")
