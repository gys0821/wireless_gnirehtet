"""Check packaged transport components and reject removed features."""

import argparse
from pathlib import Path
import sys
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("apk", type=Path)
parser.add_argument("--route-probe", action="store_true", help="require the isolated P0 APK")
args = parser.parse_args()

with zipfile.ZipFile(args.apk) as apk:
    if any("shizuku" in name.lower() for name in apk.namelist()):
        sys.exit("Unexpected Shizuku asset in APK")
    manifest = apk.read("AndroidManifest.xml").lower()
    if any("shizuku".encode(encoding) in manifest for encoding in ("utf-8", "utf-16le")):
        sys.exit("Unexpected Shizuku manifest entry in APK")
    code = b"".join(apk.read(name) for name in apk.namelist() if name.endswith(".dex"))
    # Check both the merged manifest and all dex files. In particular, debug
    # alone does not identify a lab build: package.sh distributes debug APKs.
    for name in ("RouteProbeApplication", "RouteProbeActivity", "io.github.gys0821.wgni.preview.routeprobe",
                 "io.github.gys0821.wgni.probe.x", "io.github.gys0821.wgni.probe.y"):
        # Match the string-pool terminator so a preview called routeprobe2
        # does not look like the reserved P0 application ID.
        present = any((name.lower() + "\0").encode(enc) in manifest for enc in ("utf-8", "utf-16le"))
        if present != args.route_probe:
            sys.exit(f"Wrong P0 manifest contents · {name}")
    for name in (b"RouteProbeApplication;", b"RouteProbeActivity;", b"VpnBindProbe;", b"ConnectionOwnerProbe;",
                 b"getConnectionOwnerUid", b"WGNI-P0 "):
        if (name in code) != args.route_probe:
            sys.exit(f"Wrong P0 code contents · {name!r}")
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
print(
    "Aware, saved Classic devices, RFCOMM, range-first LE Coded, WGB2, automatic switching, "
    "diagnostics, logs and fixed codes present. "
    "No known Shizuku, hotspot, Wi-Fi Direct, tethering or explicit bonding entry points."
)
