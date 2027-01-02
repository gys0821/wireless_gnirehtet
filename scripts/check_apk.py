"""Check packaged transport components and reject removed features."""

import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("apk", type=Path)
parser.add_argument("--relay-apk", type=Path, help="verify the matching signed WGNI Relay APK")
parser.add_argument("--update-from", type=Path, metavar="OLD_APK",
                    help="require a higher version code and the same package and signing certificates")
variant = parser.add_mutually_exclusive_group()
variant.add_argument("--route-probe", action="store_true", help="require the isolated P0 APK")
variant.add_argument("--app-routes", action="store_true", help="require the per-app routing preview APK")
variant.add_argument("--preview", metavar="ID", help="require a generic preview with the specified ID")
args = parser.parse_args()
if args.preview is not None and (
    not re.fullmatch(r"[a-z][a-z0-9]{0,31}", args.preview) or args.preview in {"approutes", "routeprobe"}
):
    parser.error("Invalid or reserved generic preview ID")

namespace = "io.github.gys0821.wgni"
preview = "routeprobe" if args.route_probe else "approutes" if args.app_routes else args.preview
expected_package = f"{namespace}.preview.{preview}" if preview else namespace
relay_namespace = f"{namespace}.helper"
relay_package = f"{expected_package}.helper"
relay_permission = f"{relay_package}.BIND_RELAY"
routing = not args.route_probe
if args.relay_apk and not routing:
    parser.error("P0 does not use WGNI Relay")


def android_tool(name):
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    tool = Path(sdk) / "build-tools/35.0.0" / name if sdk else None
    if not tool or not tool.is_file():
        tool = shutil.which(name)
    if not tool:
        sys.exit(f"Set ANDROID_HOME to an SDK with Build Tools 35.0.0 or put {name} on PATH")
    return tool


def signers(apk):
    result = subprocess.run([android_tool("apksigner"), "verify", "--print-certs", apk],
                            stdout=subprocess.PIPE, text=True)
    certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$",
                       result.stdout, re.MULTILINE)
    if result.returncode or not certs:
        sys.exit(f"Expected a verified APK signature: {apk}")
    return sorted(certs)


def check_update(previous, candidate):
    # Check same-key updates only. Do not infer continuity from an APK name
    # or accept a new signing key without separately verifying its lineage.
    def identity(apk):
        info = subprocess.check_output([android_tool("aapt"), "dump", "badging", apk], text=True)
        meta = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)'", info, re.MULTILINE)
        if not meta or meta[1] != expected_package:
            sys.exit(f"Wrong package for update: {apk}")
        return int(meta[2]), signers(apk)

    old, before = identity(previous)
    new, after = identity(candidate)
    if new <= old:
        sys.exit("The update must increase versionCode")
    if before != after:
        sys.exit("Signing certificates differ. Keep the installed app and use the original signing key.")
    print(f"{expected_package} · Matching signing certificates · versionCode {old} → {new}")


def read_manifest(apk, package_name):
    # A shared class namespace cannot identify the installed application.
    # Read the actual package, activity flags and visibility scope from the
    # compiled manifest using the same Android Build Tools as package.sh.
    aapt = android_tool("aapt")
    tree = subprocess.check_output(
        [aapt, "dump", "xmltree", apk, "AndroidManifest.xml"], text=True
    )
    package = re.search(r'^ +A: package="([^"]+)"', tree, re.MULTILINE)
    if not package or package[1] != package_name:
        sys.exit(f"Expected application ID {package_name}")
    if "android:sharedUserId(" in tree:
        sys.exit(f"Expected a separate application UID: {apk}")
    return tree


def sections(tree, tag):
    # AAPT indents the child attributes and elements of each XML node.
    return [m.group() for m in re.finditer(rf"^( +)E: (?:{tag}) .*(?:\n\1 +.*)*", tree, re.MULTILINE)]


def attribute(section, key):
    # Ignore attributes on nested elements, e.g. a service's metadata.
    node = section.split("E: ", 2)[1]
    value = re.search(rf'android:{key}\(0x[0-9a-f]+\)=(?:"([^"]*)"|\(type 0x[0-9a-f]+\)(0x[0-9a-f]+))',
                      node)
    if value:
        return value[1] if value[1] is not None else int(value[2], 16)
    return None


def check_installation():
    tree = read_manifest(args.apk, expected_package)

    permissions = [attribute(node, "name") for node in sections(tree, r"uses-permission[^ ]*")]
    relay_permissions = [name for name in permissions if name and name.endswith(".BIND_RELAY")]
    if relay_permissions != ([relay_permission] if routing else []):
        sys.exit("Unexpected WGNI Relay binding permission")

    activities = ["RouteProbeActivity"] if args.route_probe else ["AppRouteActivity", "VpnSettingsActivity"]
    for activity in activities:
        nodes = [node for node in sections(tree, "activity") if f'"{namespace}.{activity}"' in node]
        if len(nodes) != 1 or not re.search(
            r"android:exported\(0x[0-9a-f]+\)=\(type 0x12\)0x0\b", nodes[0]
        ):
            sys.exit(f"Expected one non-exported {activity}")

    queries = sections(tree, "queries")
    if len(queries) != 1:
        sys.exit("Expected one package visibility declaration")
    elements = sorted(re.findall(r" +E: ([^ ]+) ", queries[0]))
    names = sorted(re.findall(r'android:name\(0x[0-9a-f]+\)="([^"]+)"', queries[0]))
    if args.route_probe:
        if elements != ["package", "package", "queries"] or names != [
            f"{namespace}.probe.x", f"{namespace}.probe.y"
        ]:
            sys.exit("P0 must query only the two probe clients")
    elif elements != ["action", "category", "intent", "package", "package", "queries"] or names != [
        "android.intent.action.MAIN", "android.intent.category.LAUNCHER", "com.termux", relay_package
    ]:
        sys.exit("Only launcher activities, Termux and WGNI Relay may be queried")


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


def check_notices(apk, required):
    notices = {
        "gnirehtet/LICENSE.txt": "upstream/LICENSE.gnirehtet",
        "gnirehtet/NOTICE.txt": "android/relay-java/src/main/resources/gnirehtet/NOTICE.txt",
    }
    for name, original_path in notices.items():
        if (name in apk.namelist()) != required:
            sys.exit(f"Wrong relay attribution contents · {name}")
        if required:
            original = Path(__file__).resolve().parents[1] / original_path
            if apk.read(name) != original.read_bytes():
                sys.exit(f"Unexpected relay attribution text · {name}")


def check_relay():
    tree = read_manifest(args.relay_apk, relay_package)
    if signers(args.apk) != signers(args.relay_apk):
        sys.exit("WGNI Aware and WGNI Relay must have matching signing certificates")
    permissions = {attribute(node, "name") for node in sections(tree, r"uses-permission[^ ]*")}
    if permissions != {"android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE"}:
        sys.exit("WGNI Relay must request only internet and network state access")
    declared = sections(tree, "permission")
    if (len(declared) != 1 or attribute(declared[0], "name") != relay_permission
            or attribute(declared[0], "protectionLevel") != 2):  # PROTECTION_SIGNATURE
        sys.exit("WGNI Relay must declare a signature-only binding permission")
    queries = sections(tree, "queries")
    if (len(queries) != 1 or re.findall(r" +E: ([^ ]+) ", queries[0]) != ["queries", "package"]
            or attribute(sections(queries[0], "package")[0], "name") != expected_package):
        sys.exit("WGNI Relay must query only its paired WGNI Aware app")
    services = sections(tree, "service")
    if (len(services) != 1 or attribute(services[0], "name") != f"{relay_namespace}.RelayService"
            or attribute(services[0], "permission") != relay_permission
            or attribute(services[0], "exported") != 0xffffffff or attribute(services[0], "enabled") == 0
            or attribute(services[0], "isolatedProcess") or "E: intent-filter " in services[0]):
        sys.exit("Expected one protected WGNI Relay service for explicit binding")
    metadata = {attribute(item, "name"): attribute(item, "value") for item in sections(services[0], "meta-data")}
    if metadata != {f"{namespace}.RELAY_CLIENT": expected_package, f"{namespace}.RELAY_PROTOCOL": 1}:
        sys.exit("WGNI Relay has a mismatched client ID or protocol")
    activities = sections(tree, "activity")
    if (sections(tree, "receiver|provider|activity-alias") or "android.net.VpnService" in tree
            or len(activities) != 1 or attribute(activities[0], "name") != f"{relay_namespace}.StatusActivity"
            or attribute(activities[0], "exported") != 0xffffffff or attribute(activities[0], "enabled") == 0
            or "android.intent.action.MAIN" not in activities[0] or "android.intent.category.LAUNCHER" not in activities[0]):
        sys.exit("Unexpected WGNI Relay manifest components")
    with zipfile.ZipFile(args.relay_apk) as apk:
        check_notices(apk, True)
        code = b"".join(apk.read(name) for name in apk.namelist() if name.endswith(".dex"))
        check_code(code, True, b"RelayService;", b"RelayHost;", b"VpnRelay;", b"bindSocket")
        check_code(code, False, b"VpnService;", b"com.termux.RUN_COMMAND", b"Shizuku")
    print(f"{relay_package} · Signed relay verified for {expected_package}")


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
               b"VpnEgressMonitor;", b"VpnIpv4Routes;", b"RemoteVpnConnector;", b"RelayBinding;")
    if routing:
        check_code(code, True, b"AppRouteActivity;", b"FlowClassifier;", b"RelayMux;", b"RelayInstallation;",
                   b"VPN_AUTO_REAPPROVED", b"appRouteAutoReapprove")
    check_notices(apk, routing)
    # Older fixed-code peers use this exact public advertisement label for
    # Classic role discovery. No authentication or code selection uses it.
    if b"/once/" in code.replace(b"WGB2/CLASSIC/once/service/", b""):
        sys.exit("Unexpected one-time pairing domain in APK")
    for symbol in (
        b"WGAWR1",
        b"BluetoothCompanion;",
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
        b"setUnderlyingNetworks",
    ):
        if symbol not in code:
            sys.exit(f"Missing transport component · {symbol!r}")
if args.update_from:
    check_update(args.update_from, args.apk)
if args.relay_apk:
    check_relay()
print(expected_package, "·", "Per-app VPN and relay notices verified." if routing else "Isolated P0 verified.")
print(
    "Aware, saved Classic devices, RFCOMM, range-first LE Coded, WGB2, automatic switching, "
    "diagnostics, logs and fixed codes present. "
    "No known Shizuku, hotspot, Wi-Fi Direct, tethering or explicit bonding entry points."
)
