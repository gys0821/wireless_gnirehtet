# Per-app VPN through OpenVPN and Termux

This guide covers the **development branch**. The [published 0.7.0 release](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.0/docs/per-app-vpn.md) predates the bridge requirement.

On **A (provider)**, Termux opens both the ordinary internet connections and the encrypted OpenVPN connection to one NordVPN server. On **B (receiver)**, WGNI uses Android’s local VPN to capture traffic. B selects which apps use A’s protected route. Other apps use **Direct**. Both routes work over Wi-Fi Aware, Bluetooth Classic, LE Long Range and automatic switching.

Choose your role and wireless method on the main screen. Open **Settings → Per-app VPN** for all WGNI VPN controls for that role, including changes during sharing. **Diagnostics** reports route status and performance.

**Only share with a trusted B.** B can reach private services available through A. A cannot independently identify which app asked for each route. **Protection ends when B’s WGNI VPN stops.** Android can then use other networks, including after permission loss, disconnection or timer expiry.

## Install or update

**Upgrade A first.** An updated A accepts 0.7.0 receivers and still requires the protected bridge for their VPN traffic. An updated B can share ordinary traffic with a 0.7.0 provider, but its per-app request cannot use that provider. Pause sensitive traffic until A is updated, B’s WGNI VPN is active and both exits are verified. Turning off per-app VPN explicitly allows all apps to use Direct.

1. Stop sharing, disconnect OpenVPN and stop any previous relay and bridge. Use matching [development APK and Termux bundle files](../README.md#local-debug-apk-and-relay-bundle). Follow [the relay installation steps](../README.md#install-or-replace-the-relay) on A. The launcher stays at `~/wgni-0.7.0/relay.sh`. Keep the existing `~/.config/wgni/` directory to preserve your relay PIN and manual launch mode.
2. On A, install [OpenVPN for Android by Arne Schwabe](https://play.google.com/store/apps/details?id=de.blinkt.openvpn) (`de.blinkt.openvpn`) and [Termux](https://f-droid.org/packages/com.termux/). Stop other VPN clients. The shared VPN requires the Termux bridge and the profile below. Connecting an unrelated Android VPN on A cannot substitute for pairing.
3. Confirm that ordinary sharing works with per-app VPN off and the same [fixed code](../README.md#fixed-code) on both devices. Stop sharing before pairing. Keep A’s mobile data on and leave Termux outside the VPN. If a mandatory policy blocks Termux outside the VPN, use a device that permits this setup.

**Coming from OpenVPN Test 38 or another preview?** The production app ID is `io.github.gys0821.wgni`. Separate apps have independent permissions, codes and app lists. Pair again using the app you plan to use, import a new profile and update Allowed Apps. Never run the preview bridge and this bridge simultaneously. A local debug key cannot replace a public release signed with a different key.

## Pair the bridge on A

Choose **A · Provider** on the main screen. With sharing stopped, open **Settings → Per-app VPN** and turn on **Allow per-app VPN requests from B**. This reveals the OpenVPN setup controls. Review automatic reapproval here before starting a session.

Obtain an official NordVPN **OpenVPN TCP** profile and manual service credentials from [Nord Account](https://my.nordaccount.com/). The converter accepts one public IPv4 endpoint on TCP 80 or 443 and trusts the supplied certificate authority. Use the provider’s original file. Save it as `nord.ovpn` in Downloads.

In Termux, grant storage access if prompted and check the installed files.

```sh
pkg install python
test -d "$HOME/storage/downloads" || termux-setup-storage
ls ~/wgni-0.7.0/nord_{bridge,profile}.py
```

After granting access, check the source profile and start the interactive setup.

```sh
python3 -I ~/wgni-0.7.0/nord_bridge.py check &&
python3 -I ~/wgni-0.7.0/nord_bridge.py setup
```

At the hidden prompt, copy the 64-character code from **Settings → Per-app VPN** in WGNI on A and paste it into Termux. Clear the clipboard afterward. Keep the code private. Only enter the eight-digit relay PIN for relay control and the 16-character fixed code for device pairing. Enter NordVPN service credentials only in OpenVPN for Android.

`PROFILE_OK` confirms that the converter accepts the source. `READY` means it wrote `WGNI-local.ovpn` in Downloads. Each successful setup replaces the proxy credential, so repeat the import even if the filename stays the same. The bridge stores its private configuration under `~/.config/wgni/openvpn/`. Keep this directory and the exported profile out of logs, sync folders and screenshots.

## Import WGNI-local.ovpn

Open **OpenVPN for Android** from A’s VPN settings or the Android launcher. Import **WGNI-local.ovpn** and give the profile a distinct name. Choose the OpenVPN 2.x engine if offered. Check the profile before connecting.

| Setting | Required value |
| --- | --- |
| Allowed Apps | Use the VPN only for selected apps. Manually select **WGNI Aware only** on A. Leave Termux and previous previews unchecked. For a side-by-side build, select that exact WGNI test app instead. |
| IPv4 routing | **Use default Route** off. **Custom Routes** contains `0.0.0.0/1 128.0.0.0/1`. **Excluded Networks** empty. **Ignore pushed routes** off. |
| Bypass and address families | App bypass and local network bypass off. Block unused address families, including IPv6. |
| Server and HTTP proxy | Single remote `127.0.0.1:1`, proxy `127.0.0.1:31420`. Keep the imported `X-WGNI` header, route filters and certificate checks. Turn off system proxy detection. |

Delete the exported file from Downloads after import. If the app drops a required option, stop and review the import. Keep the real remote endpoint exclusively in Termux. The two /1 routes cover the entire IPv4 space while avoiding a single /0 that can interfere with Wi-Fi Aware. This can change Android’s inbound isolation across WGNI’s UID. A `FULL` report alone cannot distinguish these route layouts.

## Start the relay on A

Start the bridge **before** connecting OpenVPN. Keep this Termux session running.

```sh
python3 -I ~/wgni-0.7.0/nord_bridge.py run
```

After pairing, you can also start the bridge from **Settings → Per-app VPN** while sharing is stopped. This option requires [automatic relay startup](../README.md#start-the-relay-automatically) and Termux command access. Start it only once. When the bridge is waiting, connect the imported profile in OpenVPN for Android, approve Android’s prompt and enter your service credentials. Check the stream from a second Termux session.

```sh
python3 -I ~/wgni-0.7.0/nord_bridge.py status
```

`UP` confirms a live outer stream. Verify the connected server in OpenVPN too. The **ordinary relay** is still required. Choose one startup method.

| Method | Action |
| --- | --- |
| [Regular relay](../README.md#start-a-regular-relay), no PIN | In a second terminal run `bash ~/wgni-0.7.0/relay.sh --regular`. Stop the relay and bridge separately. |
| Manual startup and coordinated shutdown | With automatic startup off, run `bash ~/wgni-0.7.0/relay.sh --timer-openvpn`. Use the same relay PIN on A. The timer is optional. |
| [Automatic launcher](../README.md#start-the-relay-automatically) | Set up command access and the PIN once. With VPN sharing enabled, **Allow connections** launches the managed relay using `--auto-openvpn`. |

The two OpenVPN launcher modes can stop the bridge present when the relay PIN was authenticated. Replacing that bridge during sharing leaves the new process independent. The standard `--timer`, `--managed` and `--auto` commands manage only the ordinary relay.

## Connect the devices

1. **A** — Choose a fixed method or **Auto · B chooses** on the main screen. Tap **Allow connections** and confirm the intended VPN.
2. **B** — Leave other VPNs off. Match A’s method or select the initial method if A uses Auto. In **Settings → Per-app VPN**, choose apps by name or package, review **Selected**, then save and enable.
3. **B** — Tap **Connect** and grant Android VPN permission. Once **Direct** and **VPN** both show **Ready**, [verify the exits](#verify-the-exits-and-recovery) using fresh requests.

### Approval and reconnection

A’s sharing permission starts off. Automatic reapproval defaults to on. A must still approve sharing at the start of each session. After an outage, restart the bridge in Termux if needed and reconnect the profile in OpenVPN. WGNI can reapprove a matching route. For manual recovery, verify the server, then use **Settings → Per-app VPN** on A to approve the restored connection. Manual approval ends automatic reapproval for that session.

WGNI checks full IPv4 coverage, available VPN owner information and authenticated bridge status. Loss detection is asynchronous. Android can hide the VPN owner. The bridge cannot prove which account or profile Android is using. Choose manual approval when identity matters.

## Change routing on B while connected

A can allow VPN requests while B starts with ordinary sharing. B can then use **Settings → Per-app VPN** to change routing.

| Action | Control on B | Effect |
| --- | --- | --- |
| Enable for the first time | Choose apps, select **Turn on per-app VPN after saving**, then **Apply and reconnect** | B requests a VPN route from A. |
| Edit an active selection | Choose apps and tap **Save changes** | Removed apps use Direct. Open new connections for apps that changed routes. |
| Disable | Confirm **Turn off per-app VPN** | **All apps, including blocked apps, can use Direct.** The selection stays saved. |
| Edit while off | Clear **Turn on per-app VPN after saving** and tap **Save list only** | Current transfers continue. |
| Enable again | Tap **Turn on per-app VPN** | WGNI verifies the saved selection before applying it. |

Editing the active list keeps the same stream. Existing TCP connections can continue for apps that keep their route. Restart an app if it keeps using an old UDP port after a route change.

Turning the feature on or off keeps B’s Android VPN open while WGNI reconnects the transfer. Fixed Wi-Fi Aware reuses the data path. Bluetooth and Auto authenticate a new stream in the same session. **Both routes may pause briefly.** Wait for the connection to resume and send new requests. B cannot start A’s external VPN, select its server or grant itself permission.

## Switch wireless methods

Choose the method on each device’s main screen. To switch during a session, use **Auto · B chooses** on A. On B, choose the initial method and optionally enable **Switch automatically on disconnect** before connecting. This setting controls wireless recovery only.

On B, use **Switch connection method** to select another method A offers. The existing path can carry traffic while the new one is prepared. Both routes may pause during handover. Selected traffic stays blocked until the new VPN route is approved.

If the link drops, automatic switching can try other available methods. After 90 seconds without recovery, B with per-app VPN enabled pauses forwarding. Use **Settings → Per-app VPN → Retry VPN request** only if A is still in the original sharing session. If A restarted sharing, disconnect B and reconnect.

Long Range requires LE Coded PHY support on both devices. It suits small requests. Per-app routing adds route information and avoids sharing DNS responses across apps. Under load, latency and packet loss can increase. Prefer Wi-Fi Aware for large transfers. See the [Long Range guide](le-coded-range.md).

## Troubleshoot blocked or paused traffic

| What you see | What to check |
| --- | --- |
| Connection to a 0.7.0 provider fails with per-app VPN enabled | Install the current app and matching Termux bundle on A first. |
| A shows a saved code before sharing | WGNI has a local code. Check the stream separately in Termux with `python3 -I ~/wgni-0.7.0/nord_bridge.py status`. |
| Pairing is missing or rejected | Stop sharing and any previous bridge. Verify the WGNI app on A, pair again and import the new file. |
| A cannot find or verify OpenVPN for Android | Check that OpenVPN for Android is installed and enabled in A’s user profile. Stop other VPNs and use the imported profile. |
| The stream stays unavailable or pending | Check that the bridge is running and OpenVPN is using the latest exported profile. Avoid conflicting services on A’s ports 31419 and 31420. |
| **Direct** is **Ready**, **VPN** is **Blocked** | Check A’s bridge, imported profile, Allowed Apps and both IPv4 routes. After recovery, wait for automatic reapproval or review the server and approve the connection in **Settings → Per-app VPN** on A. Keep B connected. |
| All forwarding pauses after a change | A may have denied the route, or setup may have failed three times in a row. Check A’s permission, then retry in **Settings → Per-app VPN** on B during the same session. Turn off per-app VPN only if every app may use Direct. |
| Forwarding pauses after an app update | B checks the package, UID and signing identity while keeping its VPN active. A matching update can resume automatically. After removal or a failed check, review and save the selection again. |
| Android cannot verify socket owners | WGNI drops affected packets. Three consecutive lookup errors pause forwarding. Check VPN permission and retry. |
| The session ends with `VPN_REVOKED` in the log | Android revoked B’s WGNI VPN permission. **Blocking has ended.** Stop sensitive traffic until you reconnect and verify the routes. |

After `VPN_REVOKED`, check Android’s VPN and always-on settings on B. Ad blockers, firewalls and secure Wi-Fi apps can also start a VPN. The log alone cannot identify the cause. Android allows one active VPN per user profile. If an organization requires another VPN in that profile, test with another device. A’s automatic reapproval cannot restore B’s permission. Verify that A is still sharing, tap **Connect** on B and approve WGNI when prompted.

## Verify the exits and recovery

1. Choose a working public IPv4 lookup service you trust. A request shares your address with that service. Use an excluded browser on A to record the mobile exit. For an independent VPN reference, temporarily include a test browser in the OpenVPN profile before sharing, connect and record its exit. Then restore **only WGNI Aware**, reconnect and check the server. If an address changes or both exits match, the comparison is inconclusive.
2. Disable B’s mobile data and disconnect from ordinary Wi-Fi networks. Keep Wi-Fi enabled for Wi-Fi Aware. Use two browsers with different UIDs on B. Select one, make fresh requests in both, then swap the selection and repeat. The exits should follow the selected apps.
3. Keep B’s WGNI VPN and selection active. Disconnect only A’s OpenVPN profile while both browsers make new requests. The selected app must lose connectivity and the other must retain the ordinary exit. Reconnect the profile and check automatic or manual approval. Use new connections after recovery.
4. Repeat while stopping only the bridge from another Termux session. Keep the ordinary relay and sharing active.

   ```sh
   python3 -I ~/wgni-0.7.0/nord_bridge.py stop
   ```

5. Leave the bridge stopped while OpenVPN retries. A retained VPN icon is possible. The protected route must stay unavailable. Restart the bridge, reconnect the profile if necessary and verify both exits again. **Stop sharing immediately if a selected app reaches the ordinary exit.**

To measure mobile usage on A, compare changes for Termux, WGNI, OpenVPN and the device total during idle, Direct-only and selected-only transfers of similar size. Keep the same SIM and reporting period. Allow time for Android to refresh its counters. Compare the bridge’s TCP counts before and after each transfer. Android may redistribute VPN usage and account separately for overhead. The bridge cannot guarantee exact attribution or carrier billing.

When you finish, disconnect B, stop sharing on A and disconnect OpenVPN. End any independent ordinary relay with **Ctrl+C** and use the bridge stop command above if needed. Stop automatic retries in OpenVPN.

WGNI classifies unfragmented IPv4 TCP and UDP traffic with a verifiable socket owner in B’s current user profile. Apps sharing a UID share a route. System DNS and requests made on behalf of an app follow the actual socket owner. Browser checks sample only those requests. They cannot rule out every possible leak. [More device checks](aware-test.md#12-test-per-app-vpn)

## Read route performance

Open **Diagnostics → Show route performance** on both devices while sending traffic on both routes. Send and receive directions are relative to the device you are viewing.

- **B, outgoing.** Peak queue depth is per flow. Previously successful UDP flows can queue up to 32 packets. Under pressure the admission limit drops to 16 and then 8. Established TCP flows can queue up to 16.
- **B, incoming.** UDP replies stay ordered within each route. While checking an owner, B can still process TCP replies, VPN blocking notices and the other route. Each route holds up to 256 replies or 384 KiB, including the reply under review. Changing policy, approval, flow identity or TUN invalidates stale replies.
- **Full** means the queue filled. **Limited early** preserves room for TCP or another route, or limits a flow that has waited too long. **Expired** includes the 100 ms owner check limit or the overall wait limit. Classic can recheck the same owner twice while waiting to send, with a total pre-send limit of two seconds. An Android lookup itself can take longer than 100 ms. **Rejected** includes unverifiable ownership or approval. Unclassified packets cannot fall back to Direct.
- **A, queues.** The 64-slot queue for a route and the 256-slot VPN relay inbox each reserve the last eight slots for TCP. UDP traffic such as DNS and QUIC may be limited first. A full TCP queue can still delay or prevent new connections.
- **A, socket setup.** Each VPN relay prepares one new TCP or UDP socket at a time, separately from existing transfers. Setup expires after two seconds including queue time. Up to 248 UDP packets can wait for binding or the first send. Slow Android bind calls may delay other new connections. Revoked approval or failed binding never triggers a direct retry.
- **TCP read pauses** on A mean that WGNI temporarily slowed reads until the VPN response queue drained. Compare retransmission and drop counts before inferring loss. **Flow table cleanups** measure expiry scans across both routes. **Flow table full** counts failed additions separately from the VPN relay’s own flow limit.
- **p95 and p99** estimate upper bounds for 95% and 99% of local operations in microseconds. For example, 128 µs is 0.128 ms. New TCP and UDP owner checks have separate figures. Counts over 5, 20 and 100 ms overlap. Measure internet round-trip time separately.

These counters stay in memory for the current connection. **Current VPN relay** resets when A replaces the relay. Counters exclude app names, UIDs, addresses and packet contents and are omitted from exported logs.
