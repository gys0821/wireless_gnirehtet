# WGNI Aware 0.7.1 preparation

Development checklist for the [Termux-backed OpenVPN route](per-app-vpn.md). Use the checks below before distributing a candidate. The latest published release is 0.7.0.

## Evidence and scope

The source base is v0.7.0 at `5761f296d470fa0680f1ab17ba8f4fdd63b75913`. The device report concerns the isolated OpenVPN Test 38 APK with the Fix3 ARM64 Termux ZIP. A connected with OpenVPN already running after regenerating the profile. This is evidence for Wi-Fi Aware on that setup. The report does not establish carrier billing, every reconnect path or absence of DNS and IP leaks.

| Reference | SHA-256 |
| --- | --- |
| Public 0.7.0 APK | `19d7dcc90d546d64a822cc226d7341dd00ee2fb121815ed9cf51450dc8485262` |
| Public signing certificate | `e63e3df07eeb4f113fee8dcee769e2fa1629083a7440ff4e68d51205c1d0482e` |
| OpenVPN Test 38 APK | `b8b28560f48ac394d5872b582a80788511082d75ebcd73adc129a35650997162` |
| Termux Fix3 ZIP | `4de89e803bcec2b033923eb32eccb7423c7e8cd825c610f1875d0069410c8f9d` |
| Common ARM64 relay | `0d826b332ac4d4b08f21249e3c202112cc1ddb1c4527559899ce80039460f18f` |

## Design and migration

- Keep **Direct** over the Termux Rust relay. The only shared VPN provider is OpenVPN for Android over the authenticated local Termux bridge. A generic default Android VPN cannot enable sharing on its own. There is no alternate unprotected provider or WireGuard selector.
- Keep the app list, UID checks, routing controls, relay PIN, saved launch mode and fixed codes. Centralize VPN controls for each role in **Settings → Per-app VPN**. The connection method stays on the main screen. The main screen handles per-session confirmation. Diagnostics reports status.
- Upgrade A first. The provider accepts earlier route requests from B on 0.7.0 under the new approval checks. An updated B requires a provider that supports the new handshake when per-app VPN is enabled. Verify that it refuses a 0.7.0 A for per-app VPN without silently granting Direct. Ordinary sharing is compatible.
- Keep the fixed launcher path `~/wgni-0.7.0/relay.sh` and the ARM64 binary above. The two OpenVPN-specific launcher modes scope shutdown to the bridge present when PIN authentication succeeds. An ordinary session or failed PIN must leave the bridge alone.
- A preview user must pair the official app with the new bridge and import a fresh profile. In OpenVPN for Android, include only the official WGNI Aware app and exclude Termux. Keep bridge state separate from the preview and any credentials outside the delivery files.
- Keep the provider-specific Android client, challenge protocol, pairing and status in the OpenVPN adapter. A future provider such as WireGuard would need its own transport, authentication, configuration and device checks before exposure in the UI. The current TCP bridge accepts only supported NordVPN OpenVPN TCP profiles. The outer connection is TCP even when a selected app sends UDP traffic inside it.

## Release requirements

1. Verify provider consent, clock expiry, stream replacement, fresh socket binding and complete IPv4 coverage across all methods. Test Android redaction of VPN owner identity. Recheck B’s policy after app updates, switching and VPN permission revocation.
2. Prepare English release notes, setup guidance and both release ZIPs. Verify localized controls in English, Korean and Simplified Chinese. Keep the old socket accounting helper and all local state out of the delivery files.
3. Use application ID `io.github.gys0821.wgni`, the existing release signer and a higher version code than the public release. The proposed patch is 0.7.1 (39). Check in-place updates from 0.7.0 on Android 11 and 15, including settings and permissions.
4. Review the release workflow before pushing a tag. The current v* trigger can publish debug artifacts. Build from a clean revision, sign the release APK offline, verify the standalone and embedded APKs and stage the three assets and SHA256SUMS for review. Publishing is a separate action.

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
| Existing installations | Ordinary sharing works without OpenVPN, the bridge or new pairing. PIN, app rules, timer, DNS and direct operation survive. |
| Aware, Classic and LE Coded | Start with OpenVPN already up. Repeat connect and disconnect. Verify selected and ordinary apps use their intended external addresses. |
| Automatic switching | Change transport with active selected TCP and UDP flows. Repeat during an outage. No stale grant or ordinary-route fallback. |
| Loss and recovery | Stop the bridge, change the server, lose the VPN and replace the Android network separately. Ordinary traffic survives. Selected traffic cannot use Direct. Old flows and approvals expire. A new grant requires the configured consent and live checks. |
| Leakage and identity | Test DNS, TCP, UDP, IPv6, stale sockets, missing app, visible wrong owner, redacted owner and partial coverage. Also test B VPN permission revocation. Distinguish Android behavior after VPN removal from enforcement inside an active WGNI session. |
| OpenVPN profile | Check each /1 and absence of /0 in the imported profile. Keep LAN and app bypass off and unused families blocked. Test the device's inbound isolation since split routes may change it for all sockets of WGNI's UID. |
| Accounting | Record deltas on A for Termux, WGNI, OpenVPN and total mobile data over idle, Direct-only and selected-only intervals. Repeat after counters settle. Record overhead and possible VPN attribution adjustments. Do not promise exact billing attribution. |
| Performance | Compare 0.7.0, ordinary sharing and bridged VPN sharing under matched conditions. Record throughput, connection latency, p95 response time, drops, recovery time and idle cost by method. Separate external TCP-over-TCP effects from regressions in the shared transport. |
| Rollback | Stop both sessions and the bridge. Verify ordinary sharing with per-app VPN explicitly disabled and the previous relay settings restored. Do not require uninstalling or downgrading the official app. |
