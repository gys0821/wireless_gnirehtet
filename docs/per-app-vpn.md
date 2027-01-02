# WGNI Aware 0.7.0 · Per-app VPN

Choose which apps on **B (Receiver)** use the external VPN on **A (Provider)**. Other apps use Termux on A. The selection works across Wi-Fi Aware, Bluetooth Classic and Bluetooth LE Long Range. It starts off when you upgrade from 0.6.2.

**B always uses WGNI’s local Android VPN to capture traffic.** Run the external VPN client on A only. If B’s WGNI VPN stops, Android can use B’s other networks, including for selected apps. Stop sensitive activity before disconnecting or letting a sharing timer expire.

This guide uses the menu paths in the `feature/relay-app` test build. Open **Settings → Per-app VPN**. The tab for your current role opens first. Select **A · Provider** for sharing permissions and Relay, or **B · Receiver** for the app list and retries. Browsing either tab leaves the device role and wireless method unchanged. During a split session, the panel above the tabs shows this device’s routes. Use **Diagnostics** on the main screen to check internet access and review the latest issue.

## Optional WGNI Relay on A

The `feature/relay-app` test build adds **Separate VPN data usage**. Leave it off for the original 0.7.0 behavior with no extra APK. The official 0.7.0 downloads do not include this option.

1. Stop sharing. On A, install WGNI Aware and WGNI Relay from the [same build](../README.md#build-from-source) in the same Android user profile. B only needs WGNI Aware. The isolated **WGNI Aware Test** installation needs its own permissions and fixed code.
2. On A, include **both WGNI apps** in the external VPN, exclude **Termux** and reconnect that VPN. Keep using the normal Termux relay for Direct.
3. In **Settings → Per-app VPN → A · Provider**, turn on **Allow per-app VPN requests from B** and **Separate VPN data usage**. Approve the VPN when sharing and select apps on B as usual. WGNI binds to the helper automatically. There is no additional PIN, VPN profile or start button.

WGNI Relay opens the selected TCP and UDP sockets under its own Android UID. [Measure the result on your device](aware-test.md#optional-wgni-relay-on-a). Android data attribution can vary with the OS and VPN. The external VPN can retain tunnel overhead and WGNI Aware can still use mobile data for diagnostics.

### Check both apps and the relay on A

- In **WGNI Aware → Settings → Per-app VPN → A · Provider**, check the detected Relay version and build, then tap **Open WGNI Relay**. This works before enabling separate usage and while sharing. If the button is missing, check that the matching Relay is installed and enabled in the same Android profile.
- In **WGNI Relay**, check both versions and recognition of the signed Aware app. Tap **Open WGNI Aware** to return. Update hints compare the installed apps with the paired builds. Older compatible builds can still connect.
- **External VPN available** means Relay sees an eligible VPN. **Idle** means no active relay session. A request from Aware changes the state to **Connecting**. After VPN and socket checks succeed and the relay starts, **Connected** shows elapsed time. Remote servers may still be unreachable. Opening either app leaves the sharing and approval settings intact.
- **Connection log** keeps the latest 100 events locally with timestamps, local session numbers and available error codes. It omits addresses, packet contents and selected app names. A missing session end is timestamped when discovered on the next launch. **Save** writes a text file to the location you choose. **Clear** asks for confirmation and leaves active connections and exported files intact.

If the companion becomes unavailable, selected traffic stays blocked while the ordinary Termux path can continue. Restore the matching app and VPN, then wait for automatic reapproval or use **Settings → Per-app VPN → Approve current VPN** on A. Removing the APK preserves the setting. To use the internal relay again, stop sharing and disable **Separate VPN data usage** explicitly.

**VPN compatibility.** WGNI uses Android’s default VPN for each app. It does not require OpenVPN. Changing the protocol in a client such as NordVPN can change the network or the IPv4 routes. Both WGNI apps need access to the same VPN with the approved IPv4 coverage.

**Reading the status on A.** Compare the live status in **Settings → Per-app VPN** with the time of the most recent issue in **Diagnostics**. In a past issue, `SOCKETS_OK` describes the state just before the block. `PARTIAL` means that the VPN covers only part of IPv4. `OUTSIDE` counts packets rejected for falling outside that coverage.

| Most recent issue | What to check |
|---|---|
| `HELPER_BLOCKED` | Android blocked WGNI Relay. Check background data and battery restrictions on A. |
| `HELPER_DEFAULT_CHANGED`, `HELPER_NETWORK_LOST`, `HELPER_CAPABILITIES`, `HELPER_ROUTES` | The default network, VPN identity or capabilities, or IPv4 coverage changed or could no longer be verified for WGNI Relay. Check both apps’ VPN access and when the VPN reconnected. |
| `HELPER_BIND_TCP`, `HELPER_BIND_UDP` | WGNI Relay could not bind a socket to the approved VPN. |
| `HELPER_SERVICE`, `HELPER_CHANNEL`, `HELPER_CONTROL`, `HELPER_ENGINE` | The Android service disconnected, the local channel closed, the control queue filled up, or the socket relay stopped, respectively. |
| `HELPER_LOST` | No detailed status arrived. This alone cannot establish whether the VPN disconnected or Android stopped the app. |

## Install or update

1. Disconnect B and stop sharing on A. Stop any separate WGNI Routes or P0 test sessions.
2. Install the official 0.7.0 APK on both devices. Its package is `io.github.gys0821.wgni`, version code 34. The official 0.6.2 APK uses the same signing certificate, so install over it to keep settings and the fixed code. If Android reports a signature conflict, keep the installed app while checking the source of the APK. Some local test builds use a different key.
3. The WGNI Routes fix4 preview uses a separate package. Its permissions, code and app list do not transfer. Save the same fixed code on both phones in WGNI Aware. Grant the permissions for your chosen connection method.
4. On A, [install or update the Termux relay](../README.md#install-or-update). The build 32 launcher already supports automatic start and retains its PIN. The older 0.6.2 launcher still works for manual startup. Stop any existing relay before replacing it. If `$HOME/wgni-0.7.0` exists, rename it before extracting the new files.

## Choose how to share

The **Direct** route follows whatever network Termux uses on A. For separate exits, A’s VPN client must support split tunneling and permit Termux to use mobile data while the VPN is connected. Check any setting that blocks connections outside the VPN.

| Desired result on B | Apps covered by A’s external VPN | Per-app VPN in WGNI |
| --- | --- | --- |
| Ordinary internet sharing | Turn the external VPN off or exclude both WGNI Aware and Termux | Off |
| Share A’s VPN for all forwarded traffic | Include both WGNI Aware and Termux | Off |
| Only selected apps use A’s VPN | **Include WGNI Aware and exclude Termux** | Allow requests on A and enable on B |
| Use a separate app for selected VPN traffic | **Include WGNI Aware and WGNI Relay and exclude Termux** | Also enable **Separate VPN data usage** on A |

When all traffic follows Termux, it can switch to mobile data if A’s external VPN drops. The blocking behavior for selected apps requires per-app VPN to be on.

## Start the relay on A

Relay control works independently of per-app VPN and the wireless method. Only A needs Termux. The relay PIN stays on A and is separate from the fixed code shared with B.

### Regular relay

For manual startup and shutdown without a PIN, run the following command on A and choose **Use regular relay** in **Relay settings**.

```sh
bash "$HOME/wgni-0.7.0/relay.sh" --regular
```

The launcher remembers this choice. Press **Ctrl+C** in Termux to stop the regular relay. With the 0.6.2 launcher use `bash "$HOME/wgni-0.6.2/relay.sh"` for regular sharing or add `--timer` each time for app control.

### Manual start with automatic stop

Leave **Start relay automatically** off. Stop the previous relay, then run these commands in Termux on A.

```sh
pkg install python
bash "$HOME/wgni-0.7.0/relay.sh" --managed
```

Set an eight-digit PIN if prompted. In WGNI’s **Relay settings**, enter that PIN or choose **Use saved PIN**. The launcher remembers managed mode. Before subsequent sessions, run `bash "$HOME/wgni-0.7.0/relay.sh"` once and tap **Allow connections**.

### Automatic start and stop

Automatic start is off by default. Enabling `allow-external-apps=true` lets **any app granted command access** run commands in Termux and access its private files. Grant this permission only to trusted apps. Manual start avoids this permission.

1. Stop the old relay. Use Termux (`com.termux`) with the launcher in its home directory at `wgni-0.7.0/relay.sh`. Run the setup once.

   ```sh
   pkg install python
   bash "$HOME/wgni-0.7.0/relay.sh" --setup-auto
   ```

2. Enter **y** at `Enable this setting? [y/N]` only if you accept the permission implications. Set an eight-digit PIN twice if you have none. Restart Termux if the settings could not be reloaded.
3. On **A · Provider → Relay settings**, enable **Start relay automatically**. Enter the same PIN or leave the field blank to reuse the one already saved. To replace a forgotten PIN, run `bash "$HOME/wgni-0.7.0/relay.sh" --set-pin` and enter the new PIN in WGNI too.
4. Tap **Allow connections** when ready to share. Grant Termux command access to WGNI if Android prompts. If you had to open alarm settings and sharing did not start, tap **Allow connections** again. Check the launcher path, Python, permissions, PIN and any old relay if startup fails.

To disable automatic start, stop sharing and turn off the switch. Revoke command access separately in Android’s app permissions. If no other app needs it, set the last active `allow-external-apps` entry to `false` in the Termux settings file used during setup, usually `~/.termux/termux.properties` or `~/.config/termux/termux.properties`. Run `termux-reload-settings` or restart Termux.

Both app-controlled modes stop the relay when A taps **Stop allowing**, even without a timer. Set **Sharing timer** to 1–1440 minutes or leave it off for unlimited sharing. WGNI remembers the last applied setting and starts a fresh countdown with each new sharing session. Reconnecting B or switching radios during a session keeps the original deadline.

## Connect the devices

1. **On A**, enable mobile data and the wireless method. Connect the external VPN, verify the server and check that it includes WGNI Aware and excludes Termux. In **Settings → Per-app VPN → A · Provider**, turn on **Allow per-app VPN requests from B**. Only allow a trusted B. It can reach private networks through the VPN, and A cannot independently identify the app behind each request.
2. **On A’s main screen**, select a fixed method or **Auto · B chooses**. Start the relay manually if needed. Tap **Allow connections** and approve the current VPN. Leave **Automatically reapprove during this session** checked to restore access after a matching VPN reconnects. If you started sharing before connecting the external VPN, connect it and tap **Settings → Per-app VPN → Approve current VPN**.
3. **On B**, stop other VPNs. From the main screen, choose the same method as A or your initial method if A uses Auto. Open **Settings → Per-app VPN → B · Receiver → Choose apps to use the VPN**. Search **All apps** by name or package. Clear the search, review **Selected** and tap **Save and enable**.
4. **On B’s main screen**, tap **Connect** and grant Android VPN permission. Check **Settings → Per-app VPN** on both devices. Once **Direct** and **VPN** both show **Ready** on B, [verify the exits](#verify-the-exits-and-recovery) with fresh requests.

### Approval and reconnection

A’s **Allow per-app VPN requests from B** starts off. When enabled, A confirms the VPN for each new sharing session. **Automatic reapproval by default** starts on. Change that default while sharing is stopped. The confirmation checkbox applies only to the current session. Manual approval during recovery turns off automatic reapproval for the rest of that session.

The external VPN client must reconnect first. Configure automatic reconnection and server selection in that client. WGNI checks IPv4 route coverage and the VPN owner information Android provides. If Android hides the owner, a different VPN with the same coverage could qualify. Even a matching owner cannot identify a particular account or server. Choose manual approval if those details matter.

## Change routing on B while connected

A can allow VPN requests while B starts with ordinary sharing. On B, open **Settings → Per-app VPN → B · Receiver** to change routing.

| Action | Control on B | Effect |
| --- | --- | --- |
| Enable for the first time | Choose apps, select **Turn on per-app VPN after saving**, then **Apply and reconnect** | B requests a VPN route from A. |
| Edit an active selection | Choose apps and tap **Save changes** | Removed apps use Termux. Open new connections for apps that changed routes. |
| Disable | Confirm **Turn off per-app VPN** | **All apps, including blocked apps, can use Termux.** The selection stays saved. |
| Edit while off | Clear **Turn on per-app VPN after saving** and tap **Save list only** | Current transfers continue. |
| Enable again | Tap **Turn on per-app VPN** | WGNI verifies the saved selection before applying it. |

Editing the active list keeps the same stream. Apps with unchanged identity and route retain their connections and queued traffic. For an app added or removed, WGNI requests closure of its previous TCP connections. Fresh requests use its new route. If that app keeps using an old UDP port and stops responding, restart just that app.

Turning the feature on or off keeps B’s Android VPN open while WGNI reconnects the transfer. Fixed Wi-Fi Aware reuses the data path. Bluetooth and Auto authenticate a new stream in the same session. **Both routes may pause briefly.** Wait for the connection to resume and send new requests. B cannot start A’s external VPN, select its server or grant itself permission.

## Switch wireless methods

Choose the method on each device’s main screen. Before connecting, use **Settings → Bluetooth** to manage A’s visibility, B’s saved devices and the optional Wi-Fi Aware control link for each role. To switch during a session, use **Auto · B chooses** on A. On B, choose the initial method and optionally enable **Switch automatically on disconnect** before connecting. This setting controls wireless recovery only.

On B, use **Switch connection method** to select another method A offers. The existing path can carry traffic while the new one is prepared. Both routes may pause during handover. Selected traffic stays blocked until the new VPN route is approved.

If the link drops, automatic switching can try other available methods. After 90 seconds without recovery, B with per-app VPN enabled pauses forwarding. If A is still in the original sharing session, open **Settings → Per-app VPN → B · Receiver** and tap **Retry VPN request**. If A restarted sharing, disconnect B and reconnect.

Long Range requires LE Coded PHY support on both devices. It suits small requests. Per-app routing adds route information and avoids sharing DNS responses across apps. Under load, latency and packet loss can increase. Prefer Wi-Fi Aware for large transfers. See the [Long Range guide](le-coded-range.md).

## Troubleshoot blocked or paused traffic

| What you see on B | What to check |
| --- | --- |
| **Direct** is **Ready**, **VPN** is **Blocked** | Check A’s external VPN, split tunneling and approval. When the VPN reconnects, wait for automatic reapproval or review the server and tap **Settings → Per-app VPN → Approve current VPN** on A. Keep B connected. |
| All forwarding pauses after a change | A may have denied the route, or setup may have failed three times in a row. Verify A’s permission and retry within the same session. Turn off per-app VPN only if every app may use Termux. |
| Forwarding pauses after an app update | B checks the package, UID and signing identity while keeping its VPN active. A matching update can resume automatically. After removal or a failed check, review and save the selection again. |
| Android cannot verify socket owners | WGNI drops affected packets. Three consecutive lookup errors pause forwarding. Check VPN permission and retry. |
| The session ends with `VPN_REVOKED` in the log | Android revoked B’s WGNI VPN permission. **Blocking has ended.** Stop sensitive traffic until you reconnect and verify the routes. |

After `VPN_REVOKED`, check Android’s VPN and always-on settings on B. Ad blockers, firewalls and secure Wi-Fi apps can also start a VPN. The log alone cannot identify the cause. Android allows one active VPN per user profile. If an organization requires another VPN in that profile, test with another device. A’s automatic reapproval cannot restore B’s permission. Verify that A is still sharing, tap **Connect** on B and approve WGNI when prompted.

## Verify the exits and recovery

1. First try ordinary sharing with per-app VPN off. Check the saved code, **Settings → Receiver DNS** on B, the connection method and web access.
2. On A, find a public IPv4 lookup service that works in both a VPN-covered app and an excluded app. Record which result belongs to each exit. If resolution fails or both addresses match, the comparison is inconclusive.
3. Disable mobile data on B and disconnect it from ordinary Wi-Fi networks. Leave Wi-Fi enabled for Wi-Fi Aware. Select only one of two different browsers on B for the VPN. Make fresh requests to the same working service in both. Each should match the corresponding exit on A.
4. Disconnect **only A’s external VPN**. Keep A’s mobile data, relay and sharing active. Keep B’s WGNI VPN connected. Once the VPN route shows **Blocked**, a new direct request should succeed and a new selected request should fail. Ignore cached pages and old connections. If a selected app returns the direct address, stop using the connection.
5. Reconnect A’s external VPN. Look for **VPN sharing automatically reapproved** on A and **Ready** for the VPN route on B. If manual approval is needed, verify the server on A and tap **Settings → Per-app VPN → Approve current VPN**. Open a new connection from the selected browser and verify the VPN exit again.

WGNI classifies unfragmented IPv4 TCP and UDP traffic with a verifiable socket owner in B’s current user profile. Apps sharing a UID share a route. System DNS and requests made on behalf of an app follow the actual socket owner. Browser checks sample only those requests. They cannot rule out every possible leak. [More device checks](aware-test.md#12-test-per-app-vpn)

## Read route performance

Open **Settings → Per-app VPN → Show route performance** on both devices while sending traffic on both routes. Send and receive directions are relative to the device you are viewing.

- **B, outgoing.** Peak queue depth is per flow. Previously successful UDP flows can queue up to 32 packets. Under pressure the admission limit drops to 16 and then 8. Established TCP flows can queue up to 16.
- **B, incoming.** UDP replies stay ordered within each route. While checking an owner, B can still process TCP replies, VPN blocking notices and the other route. Each route holds up to 256 replies or 384 KiB, including the reply under review. Changes to that app’s identity or route, interrupted approval, a different flow or a new TUN invalidate stale replies. If TUN temporarily fills on Wi-Fi Aware or Bluetooth Classic, B can retry a matching DNS reply from a configured resolver. Each retry rechecks the owner and route within the original 100 ms deadline.
- **Full** means the queue filled. **Limited early** preserves room for TCP or another route, or limits a flow that has waited too long. **Expired** includes the 100 ms owner check limit or the overall wait limit. Classic can recheck the same owner twice while waiting to send, with a total pre-send limit of two seconds. An Android lookup itself can take longer than 100 ms. **Rejected** includes unverifiable ownership or approval. Unclassified packets cannot fall back to Direct.
- **A, queues.** The 64-slot queue for a route and the 256-slot VPN relay inbox each reserve the last eight slots for TCP. UDP traffic such as DNS and QUIC may be limited first. A full TCP queue can still delay or prevent new connections.
- **A, VPN socket limits.** Both relays allow 64 TCP and 64 UDP sockets. They reclaim answered DNS sockets after five idle seconds or sooner under pressure. Up to eight additional sockets are available for DNS queries if the UDP budget stays full. `LIMIT` counts packets dropped at the socket limit across both protocols.
- **A, socket setup.** Each VPN relay prepares one new TCP or UDP socket at a time, separately from existing transfers. Setup expires after two seconds including queue time. Up to 248 UDP packets can wait for binding or the first send. A spare worker can service new requests while a canceled Android bind returns. New connections can still time out if both workers are blocked. Revoked approval or failed binding never triggers a direct retry.
- **Wi-Fi Aware with separate data usage.** A keeps replies already in transit when it asks WGNI Relay to pause TCP reads. The normal 64 slots can accommodate up to 128 additional TCP responses during a pause and eight additional small DNS responses matched to queries. The reader continues processing status and closure notices. Further packets can still be dropped. If the first data retry falls during a pause, the relay can defer it once until 600 ms after the original send.
- **VPN TCP retries.** Both relays on A update the acknowledgment and receive window to account for uploads since the original transmission. If a write to B’s tunnel fails and the server immediately aborts the same connection, B checks the sequence numbers against the missed segment. On an exact match it delivers the reset at the last contiguous position. The app must open a new connection.
- **DNS response delayed.** Canceling a query before it is written to the per-app route leaves no pending warning for that query. The eight-second threshold still applies to transmitted requests. Retries keep the original deadline.
- **Zero receive window.** For Wi-Fi Aware VPN connections with outstanding or pending data or EOF, the relay checks whether B can receive again. Probes start after at least one second and back off to at most 60 seconds apart. Normal transmission resumes when the window reopens.
- **VPN route withdrawal.** B sends a local reset for TCP sockets on the withdrawn VPN route. Direct connections and new sockets stay separate. Apps must open new connections after the VPN route is reapproved.
- **Bluetooth Classic and LE Coded with separate data usage.** The app channel reserves space for write confirmations and cancellations. Data queue limits and the protocol between devices are unchanged.
- **Wi-Fi Aware VPN downloads.** The initial TCP download window is 60 KiB for one connection or 32 KiB each for multiple connections. Acknowledged data can grow each window up to 65,535 bytes. Loss reduces the window and the receiver’s advertised limit always applies. Three qualifying duplicate acknowledgments trigger fast retransmission. The initial timeout is one second. Subsequent base timeouts use the local acknowledgment round trip and range from 200 ms to four seconds. Repeated timeouts back off to at most eight seconds. Both relays use these changes. Bluetooth and UDP retain their existing behavior.
- **TCP read pauses** on A mean that WGNI temporarily slowed reads until the VPN response queue drained. Compare retransmission and drop counts before inferring loss. **Flow table cleanups** measure expiry scans across both routes. **Flow table full** counts failed additions separately from the VPN relay’s own flow limit.
- **p95 and p99** estimate upper bounds for 95% and 99% of local operations in microseconds. For example, 128 µs is 0.128 ms. New TCP and UDP owner checks have separate figures. Counts over 5, 20 and 100 ms overlap. Measure internet round-trip time separately.

These counters stay in memory for the current connection. **Current VPN relay** resets when A replaces the relay. Counters exclude app names, UIDs, addresses and packet contents and are omitted from exported logs.
