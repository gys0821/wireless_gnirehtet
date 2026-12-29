"""Check packaged transport components and reject removed features."""

import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("apk", type=Path)
parser.add_argument("--update-from", type=Path, metavar="OLD_APK",
                    help="require a higher version code and the same package and signing certificates")
variant = parser.add_mutually_exclusive_group()
variant.add_argument("--published-070", action="store_true", help="check the pinned pre-bridge release")
variant.add_argument("--route-probe", action="store_true", help="require the isolated P0 APK")
variant.add_argument("--app-routes", action="store_true", help="require the per-app routing preview APK")
variant.add_argument("--preview", metavar="ID", help="require a generic preview with the specified ID")
args = parser.parse_args()
if args.published_070 and (args.update_from or hashlib.sha256(args.apk.read_bytes()).hexdigest() !=
                           "19d7dcc90d546d64a822cc226d7341dd00ee2fb121815ed9cf51450dc8485262"):
    parser.error("Only the exact published 0.7.0 APK can use the pre-bridge checks")
if args.preview is not None and (
    not re.fullmatch(r"[a-z][a-z0-9]{0,31}", args.preview) or args.preview in {"approutes", "routeprobe"}
):
    parser.error("Invalid or reserved generic preview ID")

namespace = "io.github.gys0821.wgni"
preview = "routeprobe" if args.route_probe else "approutes" if args.app_routes else args.preview
expected_package = f"{namespace}.preview.{preview}" if preview else namespace
routing = not args.route_probe


def android_tool(name):
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    tool = Path(sdk) / "build-tools/35.0.0" / name if sdk else None
    if not tool or not tool.is_file():
        tool = shutil.which(name)
    if not tool:
        sys.exit(f"Set ANDROID_HOME to an SDK with Build Tools 35.0.0 or put {name} on PATH")
    return tool


def check_update(previous, candidate):
    # Check same-key updates only. Do not infer continuity from an APK name
    # or accept a new signing key without separately verifying its lineage.
    def identity(apk):
        info = subprocess.check_output([android_tool("aapt"), "dump", "badging", apk], text=True)
        meta = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)'", info, re.MULTILINE)
        if not meta or meta[1] != expected_package:
            sys.exit(f"Wrong package for update: {apk}")
        result = subprocess.run([android_tool("apksigner"), "verify", "--print-certs", apk],
                                stdout=subprocess.PIPE, text=True)
        certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$",
                           result.stdout, re.MULTILINE)
        if result.returncode or not certs:
            sys.exit(f"Update requires a verified signature: {apk}")
        return int(meta[2]), sorted(certs)

    old, before = identity(previous)
    new, after = identity(candidate)
    if new <= old:
        sys.exit("The update must increase versionCode")
    if before != after:
        sys.exit("Signing certificates differ. Keep the installed app and use the original signing key.")
    print(f"{expected_package} · Matching signing certificates · versionCode {old} → {new}")


def check_installation():
    # A shared class namespace cannot identify the installed application.
    # Read the actual package, activity flags and visibility scope from the
    # compiled manifest using the same Android Build Tools as package.sh.
    aapt = android_tool("aapt")
    tree = subprocess.check_output(
        [aapt, "dump", "xmltree", args.apk, "AndroidManifest.xml"], text=True
    )
    package = re.search(r'^ +A: package="([^"]+)"', tree, re.MULTILINE)
    if not package or package[1] != expected_package:
        sys.exit(f"Expected application ID {expected_package}")

    def sections(tag):
        # AAPT indents the child attributes and elements of each XML node.
        for node in re.finditer(rf"^( +)E: {tag} .*(?:\n\1 +.*)*", tree, re.MULTILINE):
            yield node.group()

    activities = ["RouteProbeActivity"] if args.route_probe else ["AppRouteActivity", "VpnSettingsActivity"]
    for activity in activities:
        nodes = [node for node in sections("activity") if f'"{namespace}.{activity}"' in node]
        if len(nodes) != 1 or not re.search(
            r"android:exported\(0x[0-9a-f]+\)=\(type 0x12\)0x0\b", nodes[0]
        ):
            sys.exit(f"Expected one non-exported {activity}")

    queries = list(sections("queries"))
    if len(queries) != 1:
        sys.exit("Expected one package visibility declaration")
    elements = sorted(re.findall(r" +E: ([^ ]+) ", queries[0]))
    names = sorted(re.findall(r'android:name\(0x[0-9a-f]+\)="([^"]+)"', queries[0]))
    if args.route_probe:
        if elements != ["package", "package", "queries"] or names != [
            f"{namespace}.probe.x", f"{namespace}.probe.y"
        ]:
            sys.exit("P0 must query only the two probe clients")
    elif args.published_070:
        if elements != ["action", "category", "intent", "package", "queries"] or names != [
            "android.intent.action.MAIN", "android.intent.category.LAUNCHER", "com.termux"
        ]:
            sys.exit("Unexpected package queries in 0.7.0")
    elif elements != ["action", "category", "intent", "package", "package", "queries"] or names != [
        "android.intent.action.MAIN", "android.intent.category.LAUNCHER", "com.termux", "de.blinkt.openvpn"
    ]:
        sys.exit("Only launcher activities, Termux and OpenVPN for Android may be queried")


def check_manifest(manifest, expected, *names):
    for name in names:
        # Match the string-pool terminator so a preview called routeprobe2
        # does not look like the reserved P0 application ID.
        present = any((name.lower() + "\0").encode(enc) in manifest for enc in ("utf-8", "utf-16le"))
        if present != expected:
            sys.exit(f"Wrong manifest contents · {name}")


def check_code(code, expected, *symbols):
    for symbol in symbols:
        if (symbol in code) != expected:
            sys.exit(f"Wrong code contents · {symbol!r}")


with zipfile.ZipFile(args.apk) as apk:
    if any("shizuku" in name.lower() for name in apk.namelist()):
        sys.exit("Unexpected Shizuku asset in APK")
    manifest = apk.read("AndroidManifest.xml").lower()
    if any("shizuku".encode(encoding) in manifest for encoding in ("utf-8", "utf-16le")):
        sys.exit("Unexpected Shizuku manifest entry in APK")
    code = b"".join(apk.read(name) for name in apk.namelist() if name.endswith(".dex"))
    # Check both the merged manifest and all dex files. In particular, debug
    # alone does not identify a lab build: package.sh distributes debug APKs.
    check_installation()
    check_manifest(manifest, False, "android.permission.QUERY_ALL_PACKAGES")
    check_manifest(manifest, routing, "com.termux.permission.RUN_COMMAND")
    if routing:
        check_code(code, True, b"com.termux.app.RunCommandService", b"com.termux.RUN_COMMAND_ARGUMENTS",
                   b"/data/data/com.termux/files/home/wgni-0.7.0/relay.sh", b"--auto")
    check_manifest(manifest, args.route_probe, "RouteProbeApplication", "RouteProbeActivity",
                   "io.github.gys0821.wgni.preview.routeprobe", "io.github.gys0821.wgni.probe.x",
                   "io.github.gys0821.wgni.probe.y")
    check_manifest(manifest, routing, "RoutingApplication", "AppRouteActivity", "VpnSettingsActivity")
    check_manifest(manifest, args.app_routes, "io.github.gys0821.wgni.preview.approutes")
    check_code(code, True, b"getConnectionOwnerUid")
    check_code(code, args.route_probe, b"RouteProbeApplication;", b"RouteProbeActivity;",
               b"VpnBindProbe;", b"ConnectionOwnerProbe;", b"WGNI-P0 ")
    check_code(code, routing, b"RoutingApplication;", b"VpnRelay;", b"AndroidVpnConnector;",
               b"VpnEgressMonitor;", b"VpnIpv4Routes;")
    if routing:
        check_code(code, True, b"AppRouteActivity;", b"FlowClassifier;", b"RelayMux;",
                   b"VPN_AUTO_REAPPROVED", b"appRouteAutoReapprove")
        check_code(code, not args.published_070, b"OpenVpnProvider;", b"BridgeProbe;", b"--auto-openvpn",
                   b"/data/data/com.termux/files/home/wgni-0.7.0/nord_bridge.py")
        check_code(code, False, b"TermuxAccounting;", b"wgni-accounting", b"/wgni-0.7.0-nord/")
    notices = {
        "gnirehtet/LICENSE.txt": "upstream/LICENSE.gnirehtet",
        "gnirehtet/NOTICE.txt": "android/relay-java/src/main/resources/gnirehtet/NOTICE.txt",
    }
    for name, original_path in notices.items():
        if (name in apk.namelist()) != routing:
            sys.exit(f"Wrong relay attribution contents · {name}")
        if routing:
            original = Path(__file__).resolve().parents[1] / original_path
            if apk.read(name) != original.read_bytes():
                sys.exit(f"Unexpected relay attribution text · {name}")
    # Older fixed-code peers use this exact public advertisement label for
    # Classic role discovery. No authentication or code selection uses it.
    if b"/once/" in code.replace(b"WGB2/CLASSIC/once/service/", b""):
        sys.exit("Unexpected one-time pairing domain in APK")
    for symbol in (
        b"rikka/shizuku",
        b"Shizuku",
        b"ITestLink;",
        b"TestLinkService;",
        b"TestNetworkRequest;",
        b"VirtualControl;",
        b"VirtualProbe;",
        b"wgni-v2",
        b"StandardLink;",
        b"StandardDiscovery;",
        b"startLocalOnlyHotspot",
        b"startTethering",
        b"startSoftAp",
        b"setWifiApEnabled",
        b"WifiP2pManager",
        b"HotspotService;",
        b"createBond",
        b"removeBond",
        b"requestMtu",
        b"requestConnectionPriority",
        b"setPairingConfirmation",
    ):
        if symbol in code:
            sys.exit(f"Unexpected component in APK · {symbol!r}")
    for symbol in (
        b"WifiAwareManager",
        b"wgni-fixed-v1",
        b"setPskPassphrase",
        b"VpnService",
        b"startDiscovery",
        # Existing bonds can provide a service UUID hint. WGNI never pairs devices.
        b"getBondedDevices",
        b"android.bluetooth.adapter.action.DISCOVERY_STARTED",
        b"startAdvertising",
        b"ClassicBeacon;",
        b"ClassicInquiry;",
        b"ClassicMemory;",
        b"ClassicBatcher;",
        b"savedClassic",
        b"ClassicDeviceDialogs;",
        b"StandbySession;",
        b"receiver_auto_switch",
        b"AUTO_SWITCH",
        b"DiagnosticsActivity;",
        b"ConnectionLogActivity;",
        b"fetchUuidsWithSdp",
        b"android.bluetooth.adapter.action.REQUEST_DISCOVERABLE",
        b"listenUsingInsecureRfcommWithServiceRecord",
        b"createInsecureRfcommSocketToServiceRecord",
        b"listenUsingInsecureL2capChannel",
        b"createInsecureL2capChannel",
        # Unbonded sockets require authenticated encryption in the app.
        # Protocol and transfer tests verify its actual use on the wire.
        b"WGB2/",
        b"/fixed/",
        b"HmacSHA256",
        b"AES-256-GCM/",
        b"AES/GCM/NoPadding",
        b"startAdvertisingSet",
        b"setPreferredPhy",
        b"readPhy",
        b"CodedPolicy;",
        b"CodedProviderPhy;",
        b"CodedTcp;",
        b"CodedSender;",
        b"CodedDnsQueries;",
        b"CodedTunRetry;",
        b"readRemoteRssi",
        b"WGCOD1",
        b"WGAWR1",
        b"BluetoothCompanion;",
        b"setUnderlyingNetworks",
    ):
        if symbol not in code:
            sys.exit(f"Missing transport component · {symbol!r}")
if args.update_from:
    check_update(args.update_from, args.apk)
print(expected_package, "·", "Per-app VPN and relay notices verified." if routing else "Isolated P0 verified.")
print(
    "Aware, saved Classic devices, RFCOMM, range-first LE Coded, WGB2, automatic switching, "
    "diagnostics, logs and fixed codes present. "
    "No known Shizuku, hotspot, Wi-Fi Direct, tethering or explicit bonding entry points."
)
