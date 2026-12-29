# WGNI Aware 0.7.1 preparation

This branch is a development baseline. The installed UI, application ID, version 0.7.0 (34), session protocol and ordinary relay launcher are unchanged. The new monitor dependency is supplied by tests only. Do not distribute a build from this stage.

## Evidence and scope

The source base is v0.7.0 at `5761f296d470fa0680f1ab17ba8f4fdd63b75913`. The device report concerns the isolated OpenVPN Test 38 APK with the Fix3 ARM64 Termux ZIP. A connected with OpenVPN already running after regenerating the profile. This is evidence for Wi-Fi Aware on that setup. The report does not establish carrier billing, every reconnect path or absence of DNS and IP leaks.

| Reference | SHA-256 |
| --- | --- |
| Public 0.7.0 APK | `19d7dcc90d546d64a822cc226d7341dd00ee2fb121815ed9cf51450dc8485262` |
| Public signing certificate | `e63e3df07eeb4f113fee8dcee769e2fa1629083a7440ff4e68d51205c1d0482e` |
| OpenVPN Test 38 APK | `b8b28560f48ac394d5872b582a80788511082d75ebcd73adc129a35650997162` |
| Termux Fix3 ZIP | `4de89e803bcec2b033923eb32eccb7423c7e8cd825c610f1875d0069410c8f9d` |
| Common ARM64 relay | `0d826b332ac4d4b08f21249e3c202112cc1ddb1c4527559899ce80039460f18f` |

The patch will offer a choice on A. In the existing mode, WGNI uses the approved Android VPN for selected flows. In the optional mode, OpenVPN for Android carries the same selected traffic and connects through an authenticated loopback proxy in Termux. Termux opens the encrypted outer TCP connection to one NordVPN endpoint. A's ordinary traffic relay continues separately. B keeps its app selection and per-app VPN switch. No change is planned to the peer protocol, packet batching, queues, app ownership lookup or Bluetooth transport.

## Prepared code

- The profile converter is byte-identical to Fix3. Use an official NordVPN TCP 80 or 443 profile. The supplied CA must come from a trusted source. Preserve server certificate verification and TLS protection. The generated remote is loopback only. Keep the two /1 routes via the VPN gateway and filter conflicting server routes. A full IPv4 coverage report alone cannot distinguish a /0 from two /1 routes.
- The Termux bridge now keeps credentials, lock and shutdown ticket under `~/.config/wgni/openvpn/`. A fresh setup is required. Existing `nord38.*`, relay PIN and mode remain separate. Running both bridges together is unsupported because they use the same loopback ports.
- The Android monitor accepts an optional bridge. It requires two authenticated UP samples for the same external TCP session, checks freshness on the data path and revokes old connections and approval tickets on a change. Probes run off the packet path. The validity limit is 4.8 seconds. Detection is asynchronous.
- The bridge path requires complete IPv4 coverage. The ordinary provider can still use partial IPv4 coverage with per-destination filtering. A missing owner application or a visible UID mismatch blocks bridge use. Android may redact the owner UID. An authenticated outer stream alone cannot establish the VPN profile identity, public exit IP or Android usage attribution.
- The denied cross-UID socket transfer helper from builds 35–37, its JNI code, privileged tagging, fallback UI and retry paths are excluded.

## Implementation order

1. Add the provider choice in per-app VPN settings on A. Default existing installations to the ordinary mode. Permit a change only while idle and capture the mode with session consent. Recheck consent after asynchronous actions. Preserve B's app list, approval preferences, fixed codes, saved Bluetooth peers and timers. A missing or invalid bridge configuration must keep the selected route blocked. Never silently select a different mode.
2. Connect the production registry to the optional monitor. Keep the standard path free of pairing and background probes. Use private, non-backed-up pairing storage and explicit copy consent on A. Keep secrets, endpoints and app names out of logs, exported diagnostics, intents and command arguments. Limit A's own internet probe to ordinary mode. Confirm package visibility for OpenVPN for Android on API 30 and 35. If a query is needed, name only that package and update the manifest test.
3. Preserve the ordinary launcher at `~/wgni-0.7.0/relay.sh` for existing automatic startup. Use the same installation root for both new ZIPs. Only take ownership of a bridge for an explicitly opted-in managed session after PIN authentication. Bind timer shutdown to that session's ticket. Standard, failed authentication and old sessions must never stop an unrelated or replaced bridge. Preserve regular, manual PIN, managed and automatic relay workflows.
4. Update English setup documentation, release notes and both ZIP variants together. Add English, Korean and Chinese in-app text. A user migrating from the preview must create a fresh pairing code in the official app, run setup, import the new file, select only WGNI Aware in Allowed Apps, exclude Termux, then remove the exported file. The preview and official packages cannot share Android private data. Do not request removal of a working preview before verification.
5. Build a candidate with application ID `io.github.gys0821.wgni`, proposed version 0.7.1 (39), and the existing release signer. Keep minSdk 30 and targetSdk 35. Install over public 0.7.0 on Android 11 and 15 and compare settings and permissions before and after. Test A upgraded with B still on 0.7.0, the reverse pairing, and both upgraded.
6. Replace the debug packaging and publication path before pushing any release tag. The current release workflow reacts to v* tags. The current package script uses assembleDebug and omits the OpenVPN scripts. Build from a clean revision, sign the release APK offline, verify the standalone and embedded APKs, then stage the three assets and SHA256SUMS for review. Publishing is a separate action.

## Verification

Run the host and Android suites sequentially. They may share TCP port 31416. The original cleanup fixture belongs in `dist/wgni-arm64.zip`. Set GNIREHTET_LINUX to the directory of the verified Linux test relay for the Android integration tests.

```sh
bash tests/host/run.sh
./gradlew :relay-java:test :aware:testDebugUnitTest :aware:assembleRelease
python3 scripts/check_apk.py android/aware/build/outputs/apk/release/aware-release-unsigned.apk
python3 scripts/check_release_assets.py --baseline /path/to/published-0.7.0
```

After the signed candidate and both release ZIPs exist, run the following command from the candidate source checkout. It checks publication artifacts and signing identity. Use the installation and device checks below for behavior.

```sh
python3 scripts/check_release_assets.py /path/to/candidate --version 0.7.1 \
  --update-from /path/to/published-0.7.0/WGNI-Aware-0.7.0-release.apk
```

| Device check | Pass condition |
| --- | --- |
| Existing installations | Standard mode works without OpenVPN, Python bridge or new pairing. PIN, app rules, timer, DNS and direct operation survive. |
| Aware, Classic and LE Coded | Start with OpenVPN already up. Repeat connect and disconnect. Verify selected and ordinary apps use their intended external addresses. |
| Automatic switching | Change transport with active selected TCP and UDP flows. Repeat during an outage. No stale grant or ordinary-route fallback. |
| Loss and recovery | Stop the bridge, change the server, lose the VPN and replace the Android network separately. Ordinary traffic survives. Selected traffic cannot use Direct. Old flows and approvals expire. A new grant requires the configured consent and live checks. |
| Leakage and identity | Test DNS, TCP, UDP, IPv6, stale sockets, missing app, visible wrong owner, redacted owner and partial coverage. Also test B VPN permission revocation. Distinguish Android behavior after VPN removal from enforcement inside an active WGNI session. |
| OpenVPN profile | Check each /1 and absence of /0 in the imported profile. Keep LAN and app bypass off and unused families blocked. Test the device's inbound isolation since split routes may change it for all sockets of WGNI's UID. |
| Accounting | Record deltas on A for Termux, WGNI, OpenVPN and total mobile data over idle, Direct-only and selected-only intervals. Repeat after counters settle. Record overhead and possible VPN attribution adjustments. Do not promise exact billing attribution. |
| Performance | Compare like-for-like 0.7.0, bridge off and bridge on. Record throughput, connection latency, p95 response time, drops, recovery time and idle cost by method. Separate external TCP-over-TCP effects from regressions in the shared transport. |
| Rollback | Stop both sessions before changing mode. Return to the ordinary mode and previous relay settings. Recheck split tunneling and reapprove the intended VPN. Do not require uninstalling or downgrading the official app. |
