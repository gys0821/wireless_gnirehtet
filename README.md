# WGNI Aware 0.7.0

Share internet access from device A with device B over Wi-Fi Aware, Bluetooth Classic or Bluetooth LE Long Range. By default B chooses the connection method. Save the same 16-character fixed code on both devices once. A can then allow repeat connections and set an optional sharing timer.

[Install or update](#install-or-update) · [Per-app VPN](#per-app-vpn) · [앱별 VPN 설정](docs/per-app-vpn.ko.md) · [Bluetooth test guide · 블루투스 실기기 테스트](docs/bluetooth-test.md)

**New in 0.7.0.** B can send selected apps through an external VPN on A while other apps continue through Termux. This option is **off by default**. To use it, install the same APK on both devices and choose Wi-Fi Aware, Bluetooth Classic or Bluetooth LE Long Range. To switch methods from B, set A to **Auto · B chooses**. The existing [0.6.2](https://github.com/gys0821/wireless_gnirehtet/releases/tag/v0.6.2) Termux relay still works.

**Upgrading from 0.6.1?** WGNI now uses [fixed codes](#fixed-code) only. Save the same code on both devices if you previously used one-time codes. The experimental Shizuku test network has been removed. You can keep the existing Termux relay.

B can [manage saved Classic devices](#fixed-code) and [switch automatically after a disconnect](#switch-while-connected). Open **Diagnostics** directly from the main screen.

[Start the relay automatically](#start-the-relay-automatically) · [Language settings](#language-settings) · [Connect](#connect-the-devices) · [Sharing timer](#sharing-timer) · [Connection log](#connection-log) · [Troubleshooting](#troubleshooting) · [Build from source](#build)

```mermaid
flowchart LR
    B["B · Local VPN"] <-->|"Wi-Fi Aware or Bluetooth"| A["A · WGNI"]
    A <-->|"Direct · 127.0.0.1:31416"| R["A · Termux relay"]
    R <-->|"Termux network route"| S["Internet"]
    A <-->|"Selected apps · any supported method"| V["A · WGNI sockets bound to external VPN"]
    V <-->|"VPN route"| S
```

## Requirements

Both devices need **Android 11 or later** and support for the selected [connection method](#connect-the-devices). Sharing requires no root access, wireless debugging or separate Gnirehtet APK.

| Device | What to install | What it does |
| --- | --- | --- |
| **A · Provider** | WGNI Aware 0.7.0 APK, [Termux](https://f-droid.org/packages/com.termux/) and the relay in `wgni-aware-0.7.0.zip` or an existing compatible relay | Runs the Termux relay and optionally shares an external VPN. Requires 64-bit ARM. Check that `uname -m` in Termux prints `aarch64`. |
| **B · Receiver** | The same APK as A | Sends IPv4 TCP and UDP traffic to A through a local Android VPN. |

**Share codes only with trusted devices.** B can reach private and carrier-grade NAT (CGNAT) destinations on any TCP or UDP port accessible to A’s relay, including internal services exposed through A’s VPN.

## Language settings

Tap **Settings** at the top of the main screen. Under **Language**, choose **System default**, **English**, **Simplified Chinese** or **Korean**. Each device can use a different language. The Termux scripts always display messages in English. You can also set [Receiver DNS](#dns-settings) here while no session is running.

## Install or update

This guide describes the **0.7.0** build (Android version code **34**, package `io.github.gys0821.wgni`). Check [GitHub Releases](https://github.com/gys0821/wireless_gnirehtet/releases) for available versions or [build from source](#build). GitHub’s **Code → Download ZIP** contains source files only.

| File | Use |
| --- | --- |
| `WGNI-Aware-0.7.0-release.apk` | Use the release-signed APK on both devices when available. Local debug builds use the `-debug.apk` suffix. |
| `wgni-aware-0.7.0.zip` | Use on A for the ARM64 relay, the same APK, guides and licenses. |
| `SHA256SUMS-0.7.0` | Verify both downloads with `sha256sum -c SHA256SUMS-0.7.0` in the folder containing all three files. |

**Upgrading from 0.2.0 or later?** Disconnect B and stop sharing on A. Android needs the same package and a compatible signing certificate to keep your fixed codes, relay PIN and DNS settings. A local or CI test key can differ from the installed release key. If Android reports a signature mismatch, keep the installed app and obtain a compatible build. Uninstalling removes its private data. For 0.1.0, follow the [migration guide](docs/clean-install.md) first.

**Coming from WGNI Routes?** The earlier `io.github.gys0821.wgni.preview.approutes` preview is a separate app. Stop it on both devices. In WGNI Aware, grant permissions, check the saved codes and set up the app list again. Update A’s external VPN rules to use **WGNI Aware**. Only one copy should share or connect at a time.

1. Install the same 0.7.0 APK on **both devices**. For [automatic relay startup](#start-the-relay-automatically), use the build 32 launcher on A. If that launcher is already installed, keep it and your relay PIN and skip to step 4. If you want to keep a relay from 0.5.0, 0.6.0, 0.6.1 or 0.6.2, skip to step 4 and substitute the existing folder name. Run only one relay.
2. On A, install Termux, save `wgni-aware-0.7.0.zip` in Downloads and run this command in Termux. Grant file access when prompted.

   ```sh
   test -d "$HOME/storage/downloads" || termux-setup-storage
   ```

3. Extract the ZIP into the Termux home directory on A. Running it from shared storage can cause permission errors. If a `wgni-0.7.0` folder already exists, stop the previous relay and rename the old folder first. The `-n` option skips existing files, including older launchers.

   ```sh
   pkg install unzip
   cd "$HOME"
   unzip -n "$HOME/storage/downloads/wgni-aware-0.7.0.zip"
   ```

4. Save the [fixed code](#fixed-code) on both devices. To start and stop the relay from WGNI, follow [automatic startup](#start-the-relay-automatically). To launch it yourself and stop it from WGNI, follow [manual startup](#start-the-relay-manually). For a **regular relay** with manual shutdown, run this command in Termux on A.

   ```sh
   bash "$HOME/wgni-0.7.0/relay.sh"
   ```

   At `Use app-controlled relay? [Y/n]`, enter **n** for regular sharing. Older launchers start the regular relay immediately. Leave Termux open after `gnirehtet: OK` and **Starting relay** appear. If switching back from app control, use `--regular` with the new launcher and tap **Relay settings → Use regular relay** in WGNI on A.

## Connect the devices

Keep the devices nearby and turn off hotspots and Wi-Fi Direct. On A, WGNI’s default network must be mobile data validated by Android or a VPN that advertises internet access. Wi-Fi alone is unsupported. On B, stop other VPNs and disconnect from Wi-Fi networks. For the first test, disable B’s mobile data so you can verify the shared connection.

**Choose how to share A’s connection.** B always uses WGNI’s local Android VPN. Run any external VPN client on A only.

| What B should use | On A | On B |
| --- | --- | --- |
| Regular sharing | Start the Termux relay manually or from WGNI. All forwarded traffic follows Termux’s network. | Leave per-app VPN off. |
| A’s VPN for all forwarded traffic | Include **both WGNI Aware and Termux** in the external VPN. This traditional setup can continue over mobile data if the VPN drops. | Leave per-app VPN off. Verify the exit before sending sensitive traffic. |
| A’s VPN for selected apps | Include **WGNI Aware** and **exclude Termux**. Use the [per-app VPN steps](#per-app-vpn) below. | Choose apps before or during the connection. Use matching methods or Auto on A. |

For the first two modes, follow these steps.

1. Select **A · Provider** and keep **Auto · B chooses**. Turn on the radios you want to offer and grant the relevant permissions. A lists the available methods while waiting. Denying temporary Bluetooth visibility excludes Classic for this session if another method is available.
2. Select **B · Receiver** on B and choose **Wi-Fi Aware**, **Bluetooth Classic** or **Bluetooth LE Long Range**. Wi-Fi Aware is the initial receiver choice. Each role remembers its own selection.
3. Follow the [fixed code setup](#fixed-code) on both devices. A accepts one receiver and keeps the other methods available for that receiver with separate session credentials. To restrict A to one method, choose it explicitly on both devices.

| Connection method | Setup |
| --- | --- |
| Wi-Fi Aware | Keep Wi-Fi on. Grant **Nearby devices** access on Android 13 and later. On Android 11 and 12, grant **Precise location** and turn on Location services. |
| Bluetooth Classic | Allow temporary visibility on A when starting sharing. B searches for the service matching the code. If prompted, B can also allow temporary visibility so A can connect to B. Declining on B still lets B search for A. |
| Bluetooth LE Long Range | Both devices need LE Coded PHY and extended advertising. A advertises the service for this code. B scans automatically and verifies LE Coded in both directions before opening a channel. |

For either Bluetooth method, turn Bluetooth on and keep the devices close for the first connection. Android 12 and later require **Nearby devices** permission. On Android 11, enable Location services and grant **Precise location** on B and on A if you want A to scan for B. Wi-Fi can remain off. Tap **Allow connections** on A and **Connect** on B. No manual Bluetooth pairing is required. WGNI authenticates and encrypts the connection in the app. Use a randomly generated code shared only with the intended peer.

**Classic visibility** lets other nearby devices discover the phone you make visible. WGNI requests up to five minutes and Android controls the duration. On A, choose **Start without visibility (saved B)** for a known device. This keeps the Classic listener available in both Auto and Classic modes. B may ask when you first connect over Classic or choose Classic during a switch. Existing connections continue when visibility expires. If A is hidden, B can still try a known device or let A find it. You can also tap **Make A visible again** on A.

Classic can use ordinary Bluetooth LE advertisements to help the phones find each other. Internet traffic uses Classic RFCOMM. Both phones can group [complete packets](docs/how-it-works.md#3-one-round-trip-to-a-website) before sending them to reduce overhead during uploads and downloads.

**Classic discovery.** If B gets an exact service match from an earlier lookup while waiting for A to connect back, B can try A without closing its own listener. Either direction can succeed. Both still require the same authentication.

**Long Range.** Both phones request **S=8** at all distances. A advertises more often during initial discovery. B can repeat discovery after a temporary connection failure within the original two-minute setup period. For automatic recovery after a disconnect with **Bluetooth LE Long Range** selected on both phones, leave sharing enabled on A.

Android can confirm LE Coded in both directions but cannot report the actual coding scheme. S=8 can reduce throughput and does not guarantee a longer working distance. [Compare range, throughput and recovery on two phones](docs/aware-test.md#11-compare-le-long-range-downloads-and-uploads).

### Per-app VPN

Open **Per-app VPN** on the main screen or at the top of **Settings**. The controls for your current role appear first. Both roles start with VPN sharing off. On A, **Android VPN settings** opens the system settings. During a session, select **View connection diagnostics** to check both routes.

Use this option only with a trusted receiver. A can see the requested route but cannot verify which app on B asked for it. B may be able to reach private services through A’s VPN.

1. **Both phones** — Stop any active WGNI sessions. Save the [same fixed code](#fixed-code). Use **Connection method** on each phone’s main screen. Choose the same method on both phones or select **Auto · B chooses** on A and the initial method on B. To try other methods if the connection drops, enable **Switch automatically on disconnect** on B’s main screen before connecting.
2. **A** — Keep mobile data on. Start the relay in Termux unless you enabled [automatic startup](#start-the-relay-automatically). In the external VPN’s split tunneling settings, include **WGNI Aware** and exclude **Termux**. Connect the VPN and check the server. A policy that blocks Termux outside the VPN prevents the two routes from working together.
3. **A** — In **Per-app VPN**, turn on **Allow per-app VPN requests from B**. Return to the main screen and tap **Allow connections**. With an active VPN, **Automatically reapprove during this session** starts checked by default. Clear it for manual recovery this time. Confirm the current VPN to start sharing.
4. **B** — In **Per-app VPN → B · Receiver**, tap **Choose apps to use the VPN**. Search by name or package in **All apps**. Clear the search, review your choices in **Selected**, then tap **Save and enable**. Return to the main screen, tap **Connect** and grant Android VPN permission.
5. **Both phones** — Check the per-app VPN panel at the top of **Diagnostics**. Once B shows **Ready** for **Direct** and **VPN**, open fresh connections from one selected and one unselected app and [check their public IPv4 addresses](docs/aware-test.md#12-test-per-app-vpn).

**When A’s VPN disconnects**, WGNI blocks the selected traffic while B’s WGNI VPN stays active. Other apps can continue through Termux if the relay and wireless link are working. For manual recovery, reconnect the external VPN on A, check its server and tap **Diagnostics → Approve current VPN**. Start a new request on B. Some apps need a restart. If A starts sharing without a VPN, selected apps stay blocked until A approves one.

**Automatic reapproval by default** is on in the **A · Provider** section. Change it while sharing is stopped to set the initial choice for future sessions. Changing the checkbox in the confirmation dialog affects only that session. Stopping sharing or approving a VPN manually ends automatic reapproval for that session.

The external VPN client on A must reconnect first. WGNI compares the covered IPv4 addresses and the VPN owner information Android supplies. Android can hide the owner, in which case another VPN covering the same addresses may qualify. Even a matching owner does not identify the server or account. Use manual approval when the choice matters. [Recovery checks and limits](docs/how-it-works.md#per-app-vpn-across-wireless-methods)

**Protection ends when B’s WGNI VPN stops**, including after a manual disconnect, permission revocation or process termination. Android can then use B’s other networks. WGNI classifies IPv4 TCP and UDP by the socket owner. Apps sharing a UID take the same route. System DNS and requests made by a different app can travel through Termux. Verify the actual exit and behavior during loss with non-sensitive traffic.

During a split session, open **Diagnostics → Show route performance** on both phones. B shows socket owner lookup times and queue expiry. On A, a crowded VPN queue temporarily pauses TCP reads. Check retransmissions and drops separately. A full queue and an early admission limit have separate counters. B reports the peak per flow and breaks owner lookups down by TCP and UDP. The p95 and p99 figures are approximate upper bounds for local processing times in microseconds. Counters stay in memory for this connection. The VPN relay counters reset when A replaces the relay.

**Change routing from B.** You can also connect with per-app VPN off. On B’s main screen or in **Per-app VPN**, choose apps and tap **Apply and reconnect**. Use **Turn off per-app VPN** to send all apps through Termux, including any blocked apps. Confirm the change. The saved list stays on B. Tap **Turn on per-app VPN** to use it again. While off, **Save list only** leaves traffic unchanged.

While per-app VPN is on, use **Save changes** to edit the list. B keeps the existing stream and TCP bindings for apps that stay on the same route. Open fresh connections for apps that change routes. Turning the feature on or off briefly pauses both routes. WGNI keeps B’s Android VPN. On fixed Wi-Fi Aware it reopens the transfer on the same data path. On Bluetooth and in Auto it authenticates a new stream within the same sharing session. A handover negotiates fresh routes. Selected apps stay blocked until the VPN route is ready. Reopen existing connections after a switch. Long Range works best with small transfers. See the [Classic checks](docs/bluetooth-test.md#classic-per-app-vpn).

If Android updates a selected app, B pauses forwarding and verifies the app’s UID and signing identity. A matching update can reconnect automatically. If verification fails or the app was removed, review the app list on B before retrying. If A denies a live request, forwarding pauses on B. Use **Retry VPN request** within the same sharing session or explicitly turn off per-app VPN to resume ordinary sharing. If A restarts sharing to change its permission, reconnect B to the new session. B cannot change A’s permission, external VPN client or exit server.

### Apps on B report being offline over Bluetooth

On B, end the session and open **Settings → Bluetooth · App connectivity → B · Receiver**. Both Bluetooth methods support an optional Wi-Fi Aware control link. On a fresh install, the link is off on both A and B. In-place updates preserve saved choices, including the older setting shared by both roles. WGNI requests the link only if the older Android connectivity check reports no connection. Internet packets continue over the chosen Bluetooth link even if control setup fails.

* **Wi-Fi Aware control link** uses an authenticated connection to A. Enable Wi-Fi and grant Aware permissions on both devices. Enable **Allow Wi-Fi Aware control links** on A.
* **Off** skips the control link. An in-place update also uses **Off** if B’s previous selection is no longer available.

Check **Diagnostics** on B. Compare control status, the legacy Android connection result and **Check internet**. Reopen the affected app after the control connects. Android validation, app playback and speed depend on the device and the app. See [how the control link works](docs/how-it-works.md#app-connectivity-on-b) and [device tests](docs/bluetooth-test.md#b-앱의-오프라인-표시-확인).

### Switch while connected

**Optional automatic switching.** Keep A on **Auto · B chooses**. Before connecting, choose the initial method on B and enable **Switch automatically on disconnect**. The default is off. If the connection drops, B briefly retries the original method when available, then tries other permitted methods offered by A in this order — Wi-Fi Aware, Bluetooth Classic, Bluetooth LE Long Range. B keeps a working link even if a faster one becomes available.

**Manual switching.** With A in Auto, tap **Switch connection method** on B and choose a supported radio. B can also do this during the 90-second recovery period after a dropped connection. Check that both devices have enabled the chosen radio and granted its permissions. For Classic, allow visibility on B if you want A to try connecting back. This requires BLE advertising on B and scanning on A. A remains the internet provider whichever phone opens the connection.

A keeps lower-power listeners on unused methods. When the link stalls or B asks to switch, A increases standby activity. B authenticates directly on the selected method, even if the old link no longer delivers messages. While the switch is pending, B uses the existing connection and other available methods to help locate A. These short searches require permission and radio support on both devices. Only the selected method can take over internet traffic.

Tap **Cancel switch** on B during discovery or authentication to keep the current connection. If the link has already dropped, B resumes recovery on the original method within its remaining time. The button disappears when Android commits the VPN route to the authenticated target. **Disconnect** still ends the entire session. Android hardware and radio coexistence limit which methods can run together.

B keeps the VPN, DNS settings and sharing deadline. During discovery the current connection can still carry traffic. A successful handover opens a new relay connection, so open TCP sessions may need to reconnect. If a manual switch fails, B stays on the working method or resumes recovery on the previous one after at most 45 seconds. After 90 seconds without recovery, B resumes normal retries. Check **Log** on both devices.

### Fixed code

WGNI 0.7.0 accepts fixed codes only. If an older build offers a choice, select **Fixed code** there. If both devices already have the same code saved for their roles, start at step 3.

1. On A, tap **Set code → Generate → Save**. Tap **Show** to read the code. You can also enter 16 letters or digits from A–Z and 0–9. The app ignores spaces and letter case.
2. On B, tap **Set code**. Enter the same code and tap **Save**. Android Keystore protects the key used to encrypt each role’s code with AES-GCM.
3. For app control, [set up automatic or manual startup](#sharing-timer) once. For a regular relay, leave **Sharing timer** off and tap **Allow connections** on A. By default A waits indefinitely and accepts one receiver at a time.
4. Tap **Connect** on B, approve the VPN if prompted and open a new HTTPS page. The first connection attempt has a two-minute timeout. WGNI filters ICMP, loopback traffic and fragmented IPv4 packets, so `ping` cannot verify the connection.

To revoke a shared code, tap **Stop allowing → Change** on A and save a new code. Update only trusted receivers. **Delete** clears the code for the selected role on the current device.

**Saved Classic devices.** On B, choose **Bluetooth Classic**. Once you save the code, connect over Classic to save A automatically or tap **Save** to enter an address. Tap the current device to open **Saved A devices** and select a provider. Use **Alias** or **Delete** to edit or remove the selected entry. **Connect to saved device** is on by default. If that direct attempt fails, B searches by code. Turn it off to search for a new provider. Every connection still requires authentication.

B encrypts up to 32 addresses and aliases and excludes them from backups. Each entry expires seven days after addition or the latest successful connection. Changing or deleting B’s fixed code clears the list.

### Sharing timer

On **A**, use the app-controlled relay to start, change or cancel a countdown during sharing. **Sharing timer** starts off. Even with no time limit, **Stop allowing** closes the app-controlled relay. The timer applies to the whole sharing session across all connection methods.

Choose how to start the app-controlled relay. Both options require Python in Termux on A. Only automatic startup requires permission to run commands.

#### Start the relay automatically

Enable this only if you trust the WGNI build and the installed scripts. Termux’s `allow-external-apps=true` lets **any app with Termux’s run-command permission** execute commands as Termux, including access to its private files. The permission is broader than launching a relay. [Manual startup](#start-the-relay-manually) keeps app control and the timer without this access.

1. On A, open Termux (`com.termux`) and [install the build 32 launcher](#install-or-update) at `~/wgni-0.7.0/relay.sh`. Stop any existing relay. In Termux, run these commands once.

   ```sh
   pkg install python
   bash "$HOME/wgni-0.7.0/relay.sh" --setup-auto
   ```

2. Enter **y** at `Enable this setting? [y/N]` if prompted and set an **8-digit Relay PIN** if you do not have one. Restart Termux if the script reports a settings reload failure. This setup reuses an existing PIN and leaves the relay stopped.
3. Save the same [fixed code](#fixed-code) on both devices. On A, open **A · Provider → Relay settings**, enable **Start relay automatically** and enter the PIN. Leave the field blank if WGNI already has the matching PIN. Check **Sharing timer** and the duration on the main screen.
4. Tap **Allow connections**. Grant WGNI permission to run commands in Termux if prompted. Complete any alarm, Bluetooth visibility and VPN prompts. If Android returns you to the idle screen, tap **Allow connections** again. Wait until A is ready, then connect B. B never needs Termux or its command permission.
5. For later sessions, tap **Allow connections** on A. WGNI requests a background relay using the installed script. It waits for PIN authentication and relay readiness before accepting B. A failed launch stops this attempt. B reconnecting or switching radios during a session needs no new launch.

**To disable automatic startup**, stop sharing and clear **Start relay automatically**. Revoke WGNI’s Termux run-command permission under Android’s app permissions if you no longer need it. If no other integration needs external commands, set the last active entry to `allow-external-apps=false` in `~/.termux/termux.properties` (or `~/.config/termux/termux.properties` if setup used that file) and run `termux-reload-settings` or restart Termux. Changing the WGNI checkbox alone leaves those permissions in place.

#### Start the relay manually

1. [Install the build 32 launcher](#install-or-update) and save the same [fixed code](#fixed-code) on both devices. Stop any previous relay in Termux with **Ctrl+C**. Install Python once with `pkg install python`.
2. Leave **Start relay automatically** off. Run the launcher in Termux and leave the session open.

   ```sh
   bash "$HOME/wgni-0.7.0/relay.sh"
   ```

3. Press **Enter** at `Use app-controlled relay? [Y/n]`. If you previously chose regular sharing, stop that relay and run `bash "$HOME/wgni-0.7.0/relay.sh" --managed` once. Termux remembers the choice. It reuses any existing **8-digit Relay PIN** or asks you to enter a new one twice. Keep the PIN on A. B uses only the fixed code.
4. In WGNI, select **A · Provider → Relay settings**. Enter the same PIN in **Relay PIN**. WGNI stores the PIN encrypted. An upgrade keeps existing PINs without enabling app control automatically. To reuse one, tap **Use saved PIN** once or enable **Sharing timer** and leave the PIN blank.
5. On A’s main screen, enable **Sharing timer** and choose **15 min**, **30 min** or **60 min**, or enter 1–1440 whole minutes. Leave the timer off for unlimited sharing.
6. Tap **Allow connections**. On Android 12 or later, grant **Alarms & reminders** access if prompted, return and retry. Check the countdown or **Timer off** on A, then tap **Connect** on B.

**Each manual start.** Run `bash "$HOME/wgni-0.7.0/relay.sh"` in Termux and tap **Allow connections** on A. If pairing times out after five minutes or fails five times, rerun the command with the same PIN.

#### Manage the timer

WGNI remembers the last confirmed duration, including **Timer off**, for both startup options. Each timed session starts a fresh countdown. Reconnecting B to the same session keeps the deadline.

| While A is allowing connections | Result |
| --- | --- |
| Enter minutes and tap **Apply new time** | Replace the remaining time, counting from now. Setting 30 minutes at 09:20 moves the end to 09:50. |
| Tap **Turn off timer** | Cancel automatic shutdown. Sharing and the relay continue without a deadline. |
| Enter minutes and tap **Start timer** | Begin a countdown without reconnecting B. |
| Tap **Stop allowing** or let the timer expire | End sharing and exit the relay script, leaving other Termux sessions open. |

Make changes before expiry and wait for the updated status on A. Standby, screen-off time and reconnection attempts all count. If notifications are enabled, the countdown also appears in the notification. If B missed the stop signal while out of range, tap **Disconnect** on B. When B’s WGNI VPN closes, [per-app VPN protection](#per-app-vpn) ends and Android can use B’s other networks.

**Change or reset the PIN.** Stop sharing. In Termux run `bash "$HOME/wgni-0.7.0/relay.sh" --set-pin` and enter the new PIN twice. Enter the new PIN in **Relay settings** before starting the next session. **Forget PIN in app** clears only the app’s copy. It leaves the Termux PIN and the fixed code intact.

**Switch relay modes.** Stop sharing and close any running relay. On build 32, `--managed` and `--regular` each save the selected mode and start it. For manual shutdown, run `bash "$HOME/wgni-0.7.0/relay.sh" --regular` and choose **Relay settings → Use regular relay** on A. A regular relay needs no Python. To use a timer again, start an app-controlled session as above.

**Older launchers.** The 0.6.2 launcher still supports `bash "$HOME/wgni-0.6.2/relay.sh" --timer` for each app-controlled session. Without that flag it starts the regular relay. On build 32, `--timer` runs one app-controlled session and `--set-pin` resets the PIN. Neither changes the saved launch mode.

### DNS settings

Before connecting on B, open **Settings → DNS settings** or tap **DNS settings** on the receiver screen. Choose **Default** (`8.8.8.8`), Google, Cloudflare, Quad9, AdGuard or **Custom** and tap **Save**. For custom DNS, enter one or two IPv4 addresses reachable from Termux on A. Private and CGNAT resolvers require 0.4.1 or later on both devices.

On **LE Long Range**, WGNI keeps a [DNS cache](docs/how-it-works.md#dns-server-selection-and-response-checks) in memory on B. It separates resolvers and drops the cache when the connection ends or switches.

If B shows **DNS response delayed**, a tracked UDP DNS query has waited at least eight seconds for a matching reply. Check internet access from Termux on A, B’s DNS selection and the wireless link. On Long Range, **Diagnostics** separates the latest DNS queue and write time on B from the remaining time to delivery. The warning clears after a valid answer and five seconds without overdue queries. [Test DNS under load](docs/bluetooth-test.md#장거리-le에서-dns-지연-확인). These checks cover plain UDP port 53 only. WGNI keeps the VPN open. Disconnect B to change the settings.

## Stop and reconnect

- **End sharing.** Tap **Stop allowing** on A. The app-controlled relay exits automatically. For a regular relay, also press **Ctrl+C** in Termux on A.
- **Pause only B.** Tap **Disconnect** on B. A returns to standby. Tap **Connect** on B when you want to resume.
- **Recover a dropped connection.** With 0.4.2 or later on both devices, WGNI checks idle links using `PING` and `PONG`. If the wireless link drops while WGNI still controls the VPN, B keeps its VPN and DNS settings and retries while the same session is available. Tap **Disconnect** to use B’s own network.
- **Start a new session.** With [automatic startup](#start-the-relay-automatically), tap **Allow connections** on A. Otherwise restart the launcher with `bash "$HOME/wgni-0.7.0/relay.sh"` if needed. It reuses the saved manual mode.

## Connection log

The main screen has separate **Log** and **Diagnostics** buttons next to **Settings**. Both views and text exports identify the connection method. Older entries without a recorded method appear as Wi-Fi Aware. For Classic, compare A’s visibility and listening socket with B’s Android search events, candidates, service queries and connection attempts. Both devices can also report BLE assistance and the direction of a reverse connection. A switch records the selected method, assisting radios and any user cancellation.

For Long Range, compare B’s signal strength and coding requests with the traffic counters. B’s received bytes include downloads and its sent bytes include uploads. Check [both directions separately](docs/aware-test.md#11-compare-le-long-range-downloads-and-uploads). Note the latest Android scan, GATT and PHY error numbers when available. An earlier error can remain visible after a successful retry.

Both phones can prioritize Long Range TCP ACKs across connections while preserving packet order within each connection. Compare [local ACK send delays](docs/bluetooth-test.md#english-checklist) during simultaneous uploads and downloads.

- **Log** lists the latest events first. Tap an event to see its details. After a disconnect, compare the first warning or failure before the retries on **both devices**. Match the local times and device roles. Session numbers are local to each device.
- **Diagnostics** shows the current connection and the latest problem with suggested checks. If a page stalls while WGNI still shows **Connected**, compare the last peer response with the last data received. A peer can answer a heartbeat while internet traffic is stalled. Check A’s internet access and relay, then B’s DNS and VPN counters.
- **Diagnostics → Check internet** is optional while connected. Confirm each test to send one HTTPS request to Google’s `connectivitycheck.gstatic.com` through WGNI’s default mobile network or VPN on A, or through B’s WGNI VPN. A’s result cannot confirm which route Termux uses. Google sees the public IP address and mobile data charges may apply. If only this site fails, try another HTTPS page.

**Screenshots.** WGNI allows screenshots, including dialogs. Hide visible codes, PINs and device addresses before sharing a capture.

Each device keeps its last 100 events in private app storage. Diagnostic snapshots can include transfer totals, error codes and screen and power states. Logs and exports omit pairing codes, PINs, Bluetooth addresses, device aliases, IP addresses, domain names, packet contents and exception messages. **Export** saves a plain text copy to a location you choose in Android. Review the file before sharing. **Clear** deletes this device’s history after confirmation. Clearing the log leaves your active session, saved Classic devices and exported files intact.

## Troubleshooting

Open **Log** on **both devices** before retrying. Keep the pairing code and relay PIN private. If the app loses contact with the app-controlled relay, sharing ends. [Start another session](#sharing-timer) in the same mode and reuse your PIN. See the [device test checklist](docs/aware-test.md) for diagnostics and the [protocol guide](docs/how-it-works.md#connection-log) for help interpreting the readings.

**Automatic startup failed?** Open Termux once on A. Check that the build 32 script is in `~/wgni-0.7.0`, Python is installed, external commands are enabled and WGNI still holds the Termux permission. Stop any other relay using local port `31416` or `31418`, then check the PIN. If launch timed out, let the pending automatic pairing expire before retrying. If Android blocks background execution or the installed Termux build lacks command support, disable automatic startup and [start manually](#start-the-relay-manually).

| Diagnostic | What to check |
| --- | --- |
| `DISCOVERY_SEND`, `DISCOVERY_REPLY` | Discovery messages failed or a reply timed out. Check that A is still waiting for B and move the devices closer. |
| `DATA_UNAVAILABLE` | Android could not open the Wi-Fi Aware data path. Check Wi-Fi Aware availability on both devices. |
| Classic · 0 candidates, 0 SDP queries | Check for a direct or reverse connection first. If neither occurred, compare Android search requests, start and finish events, raw device reports and LE-only results. Follow the [two-phone checklist](docs/aware-test.md#10-test-classic-discovery-and-switching). |
| `BT_PERMISSION`, `BT_SCAN` | Check the permissions above and turn Bluetooth on. For Classic, check temporary visibility on A. If Android limits repeated LE scans, let B wait for the next scan slot. |
| `BT_LISTEN`, `BT_CONNECT`, `BT_AUTH` | Check that A offers the method selected by B, both APKs match and both devices use the same fixed code. Check that A is sharing. |
| `BT_ADVERTISE`, `BT_PHY` | Confirm extended advertising and LE Coded PHY support. Start close together. |
| `BT_LOST` | Check Bluetooth and battery settings on both devices and move closer. |
| `RELAY_CONNECT`, `RELAY_ID` | Verify that the Termux relay is running on A. |
| `VPN_PROTECT`, `VPN_START` | Check VPN permission on B and close other VPNs. |
| `VPN_REVOKED` | Android revoked WGNI’s VPN permission on B. The receiver session ended and WGNI can no longer block selected apps. Check always-on VPN and automatic VPN connections on B. Run the external VPN on A, then tap **Connect** on B and approve WGNI if prompted. |
| `ROUTE_TRANSPORT`, `ROUTE_DENIED`, `ROUTE_HANDSHAKE` | Check the version on each device, choose compatible methods or Auto on A and allow per-app requests on A. |
| `ROUTE_POLICY` | On B, check the installed apps, save the selection again and reconnect. |
| **VPN blocked** while Direct works | Check A’s current VPN and reapproval status. An increasing `OUTSIDE` count means destinations fall outside the approved IPv4 ranges. `LIMIT` counts packets dropped when the VPN relay has no free slots for new TCP or UDP flows. |
| `DNS_CONFIG` | Save valid IPv4 addresses or select **Default** on B. |
| `WRITE_STALL` | A write has been blocked for at least 10 seconds on Long Range or five seconds on Wi-Fi Aware and Classic. Compare both devices’ traffic and peer activity. |
| `HEARTBEAT` | No incoming packets or heartbeat signals arrived before the timeout. Check for a blocked send, then compare distance, screen state and battery saving on both devices. |
| `DATA_LOST` | The wireless path closed. Check the other device for the original error. |

<a id="build"></a>

## Build from source

For a local debug APK, use JDK 17 and the Android SDK with platform 35 and Build Tools 35.0.0. Run `./gradlew :aware:assembleDebug` at the repository root. The APK is at `android/aware/build/outputs/apk/debug/aware-debug.apk`.

### Local debug APK and relay bundle

Run these commands at the repository root on Linux x86-64. Install JDK 17, the Android SDK command-line tools, Rustup, Git, Python 3.10+, Bash, curl, zip and unzip. Set `ANDROID_HOME` to the Android SDK directory.

```sh
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.3.13750724"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.3.13750724"
rustup toolchain install 1.85.1
export RUSTUP_TOOLCHAIN=1.85.1
rustup target add aarch64-linux-android
bash scripts/package.sh
(cd dist && sha256sum -c SHA256SUMS-0.7.0)
```

| Local build output | Use |
| --- | --- |
| `dist/WGNI-Aware-0.7.0-debug.apk` | Install on both devices for development. |
| `dist/wgni-aware-0.7.0.zip` | Includes the ARM64 relay, debug APK, guides and licenses for A. |
| `dist/SHA256SUMS-0.7.0` | Verify the locally built debug APK and ZIP. |

The package script signs the APK with a local debug key. Keep the same key for in-place updates.

**Side-by-side testing.** Run the [apk workflow](https://github.com/gys0821/wireless_gnirehtet/actions/workflows/apk.yml) and download `wgni-aware-apk`. Install the same `aware-debug.apk` from the ZIP on both phones. The app appears as **WGNI LR Test**. Each run and rerun of the apk workflow uses a separate application ID because hosted runners generate new signing keys. You can keep the installed release and its settings. Stop the other WGNI app before testing, as both use the same relay ports and Android allows only one active VPN per user. Set up permissions and codes separately in the test app.

For a local test build, use `./gradlew -PwgniPreview=lrtest :aware:assembleDebug`. Reuse the same preview identifier and signing key for future updates to that local installation.

**Publishing caution.** Pushing a `v*` tag triggers the Release workflow. CI artifacts produced by `scripts/package.sh` use the build machine’s debug key. The workflows will not overwrite existing assets or update a release containing a non-debug APK. Use the same-key release steps below for a public 0.6.2 upgrade. A checksum check alone cannot establish signing continuity. Compare the signer reported by `apksigner verify --print-certs` for the standalone APK and the copy inside the ZIP against a trusted previous release. Keep test-key builds separate from release updates.

### Same-key release update

Build `./gradlew :aware:assembleRelease` and sign the resulting aligned APK on the machine holding the existing release key. The example assumes Android Build Tools 35.0.0 are on PATH. Keep the keystore outside the checkout. Use a trusted copy of the previous release as the reference.

```sh
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$ALIAS" \
  --out WGNI-Aware-0.7.0-release.apk \
  android/aware/build/outputs/apk/release/aware-release-unsigned.apk
python3 scripts/check_apk.py --update-from WGNI-Aware-0.6.2-release.apk WGNI-Aware-0.7.0-release.apk
```

The check verifies both APKs, requires the same app ID and signing certificates, and checks that the version code increased. It does not evaluate key rotation. Install the checked APK on A and B. An existing 0.6.2 Termux installation can stay in place.

### Tests

```sh
./gradlew :relay-java:test :aware:assembleDebug :aware:testDebugUnitTest :aware:lintDebug
python3 scripts/check_apk.py android/aware/build/outputs/apk/debug/aware-debug.apk
bash tests/host/run.sh
```

Run the Android and host tests in sequence because both use local ports `31416` and `31418`. The cleanup tests require the original `dist/wgni-arm64.zip`.

## Credits

- [carotinoid/wireless_gnirehtet](https://github.com/carotinoid/wireless_gnirehtet/tree/78e2189464fdd818546db0b876590649e430a958) — Bluetooth Classic device management, packet handling and the separate Diagnostics screen
- [Genymobile/gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6) — Rust relay and source for the adapted Java VPN relay · Copyright (C) 2017 Genymobile · Apache-2.0
- [AlphaBs/termux-gnirehtet](https://github.com/AlphaBs/termux-gnirehtet) — Reference for running the relay in Termux
