"""Check packaged DEX files for Wi-Fi Aware, unbonded Bluetooth and WGB2."""

from pathlib import Path
import sys
import zipfile

with zipfile.ZipFile(Path(sys.argv[1])) as apk:
    code = b"".join(apk.read(name) for name in apk.namelist() if name.endswith(".dex"))
    for symbol in (
        b"startLocalOnlyHotspot",
        b"startTethering",
        b"startSoftAp",
        b"setWifiApEnabled",
        b"WifiP2pManager",
        b"HotspotService;",
        b"createBond",
        b"removeBond",
        b"setPairingConfirmation",
    ):
        if symbol in code:
            sys.exit(f"Unexpected network API in APK · {symbol!r}")
    for symbol in (
        b"WifiAwareManager",
        b"setPskPassphrase",
        b"IosAwareLink;",
        b"_wgni._tcp",
        b"initiateBootstrappingRequest",
        b"initiatePairingRequest",
        b"IosBleLink;",
        b"readCharacteristic",
        b"IOS_BLE",
        b"IOS_AWARE",
        b"VpnService",
        b"startDiscovery",
        # Existing bonds can provide a service UUID hint. WGNI never requests Bluetooth bonding.
        b"getBondedDevices",
        b"android.bluetooth.adapter.action.DISCOVERY_STARTED",
        b"startAdvertising",
        b"ClassicBeacon;",
        b"ClassicInquiry;",
        b"fetchUuidsWithSdp",
        b"android.bluetooth.adapter.action.REQUEST_DISCOVERABLE",
        b"listenUsingInsecureRfcommWithServiceRecord",
        b"createInsecureRfcommSocketToServiceRecord",
        b"listenUsingInsecureL2capChannel",
        b"createInsecureL2capChannel",
        # Unbonded sockets require authenticated encryption in the app.
        # Protocol and transfer tests verify its actual use on the wire.
        b"WGB2/",
        b"HmacSHA256",
        b"AES-256-GCM/",
        b"AES/GCM/NoPadding",
        b"startAdvertisingSet",
        b"setPreferredPhy",
        b"readPhy",
        b"CodedPolicy;",
        b"CodedProviderPhy;",
        b"CodedTcp;",
        b"requestMtu",
        b"requestConnectionPriority",
        b"readRemoteRssi",
        b"WGCOD1",
        b"WGAWR1",
        b"BluetoothCompanion;",
        b"setUnderlyingNetworks",
    ):
        if symbol not in code:
            sys.exit(f"Missing transport component · {symbol!r}")
print(
    "Android and iPhone Aware, BLE CoC, RFCOMM, WGB2 and Aware control symbols present. "
    "No known hotspot, Wi-Fi Direct, tethering or explicit bonding entry points."
)
