# WGNI Aware 0.7.0

Share internet access from device A with device B over Wi-Fi Aware, Bluetooth Classic or Bluetooth LE Long Range. By default, B chooses the connection method. Save the same 16-character fixed code on both devices once. A can then allow repeat connections and set an optional sharing timer.

[Install or update](#install-or-update) · [Quick start](#quick-start) · [Termux setup](#termux-setup-on-a) · [Relay commands](#relay-commands) · [Per-app VPN](#per-app-vpn) · [VPN setup guide](docs/per-app-vpn.md) · [Bluetooth tests](docs/bluetooth-test.md)

**Relay app experiment.** This branch adds [optional VPN data usage separation](docs/per-app-vpn.md#optional-wgni-relay-on-a) to 0.7.0. The menu paths below follow this branch. The public 0.7.0 downloads predate the new layout and the optional relay app. Use the [paired test build](#build-from-source) on A. B needs only WGNI Aware. [한국어 사용법](docs/per-app-vpn.ko.md#선택-기능-wgni-relay로-데이터-사용량-분리)

**New in 0.7.0.** B can send selected apps through an external VPN on A while other apps continue through Termux. This option is **off by default** and works across all three connection methods. To let B switch methods, set A to **Auto · B chooses**. A can also [start the relay automatically](#start-the-relay-automatically) and stop it when sharing ends.

The official 0.7.0 APK supports an in-place update from [0.6.2](https://github.com/gys0821/wireless_gnirehtet/releases/tag/v0.6.2). You can keep your existing Termux relay for manual startup.

B can [manage saved Classic devices](#fixed-code) and [switch automatically after a disconnect](#switch-while-connected). Open **Diagnostics** directly from the main screen.

[Language settings](#language-settings) · [Connect](#connect-the-devices) · [Sharing timer](#sharing-timer) · [Connection log](#connection-log) · [Troubleshooting](#troubleshooting) · [Build from source](#build-from-source)

```mermaid
flowchart LR
    B["B · Local VPN"] <-->|"Wi-Fi Aware or Bluetooth"| A["A · WGNI"]
    A <-->|"Direct · 127.0.0.1:31416"| R["A · Termux relay"]
    R <-->|"Termux network route"| S["Internet"]
    A <-->|"Selected apps · any supported method"| V["A · VPN sockets in WGNI Aware or WGNI Relay"]
    V <-->|"VPN route"| S
```

## Requirements

Both devices need **Android 11 or later** and support for the selected [connection method](#connect-the-devices). Sharing requires no root access, wireless debugging or separate Gnirehtet APK.

| Device | What to install | What it does |
| --- | --- | --- |
| **A · Provider** | WGNI Aware 0.7.0 APK, [Termux](https://f-droid.org/packages/com.termux/) and the [ARM64 relay](#install-or-update) or an existing compatible relay | Runs the relay and optionally shares an external VPN. Requires 64-bit ARM. Check that `uname -m` in Termux prints `aarch64`. |
| **B · Receiver** | The same APK as A | Sends IPv4 TCP and UDP traffic to A through a local Android VPN. |

**Share codes only with trusted devices.** B can reach private and carrier-grade NAT (CGNAT) destinations on any TCP or UDP port accessible to A’s relay, including internal services exposed through A’s VPN.

## Language settings

Open **Settings → Language** from the main screen. Choose **System default**, **English**, **Simplified Chinese** or **Korean**. Each device can use a different language. The Termux scripts always display messages in English. You can also set [Receiver DNS](#dns-settings) here while no session is running.

## Install or update

Download the files you need from [WGNI Aware 0.7.0](https://github.com/gys0821/wireless_gnirehtet/releases/tag/v0.7.0). Install the same APK on **both devices**. Only A needs Termux. GitHub’s **Code → Download ZIP** contains source files only.

| File | Use |
| --- | --- |
| [`WGNI-Aware-0.7.0-release.apk`](https://github.com/gys0821/wireless_gnirehtet/releases/download/v0.7.0/WGNI-Aware-0.7.0-release.apk) | Signed Android app for A and B. Choose this alone if A already has a compatible relay. |
| [`WGNI-Termux-0.7.0-arm64.zip`](https://github.com/gys0821/wireless_gnirehtet/releases/download/v0.7.0/WGNI-Termux-0.7.0-arm64.zip) | Standalone relay for A. See `wgni-0.7.0/START.md` inside the archive. Download the APK separately. |
| [`wgni-aware-0.7.0.zip`](https://github.com/gys0821/wireless_gnirehtet/releases/download/v0.7.0/wgni-aware-0.7.0.zip) | Full bundle with the same signed APK, ARM64 relay, guides and licenses. This is the only ZIP needed for a fresh installation. |
| [`SHA256SUMS-0.7.0`](https://github.com/gys0821/wireless_gnirehtet/releases/download/v0.7.0/SHA256SUMS-0.7.0) | SHA-256 checksums for the three downloads above. |

Save the checksum file beside your downloads. In Termux or GNU/Linux, run `sha256sum --ignore-missing -c SHA256SUMS-0.7.0` in that folder. Check for an `OK` line for **each** file you intend to install. The command skips missing or renamed files.

**Upgrading from 0.6.2.** Disconnect B and stop sharing on A. Install the official APK over the current installation on each phone to keep its settings. The Android package (`io.github.gys0821.wgni`) and signing certificate match the public 0.6.2 APK. The version code increases from 16 to 34. Your Termux PIN stays in A’s Termux home directory.

**Test builds and older releases.** Local and CI builds, including some 0.7.0 test builds, may use a different key. If Android reports a signature mismatch, keep the installed app and obtain a compatible build. Uninstalling removes the app’s private data. For 0.1.0, follow the [migration guide](docs/clean-install.md) first. If you used one-time codes in 0.6.1 or earlier, save the same [fixed code](#fixed-code) on both phones. The experimental Shizuku test network has been removed.

**Coming from WGNI Routes?** The earlier `io.github.gys0821.wgni.preview.approutes` preview is a separate app. Stop it on both devices. In WGNI Aware, grant permissions, check the saved codes and set up the app list again. Update A’s external VPN rules to use **WGNI Aware**. Only one copy should share or connect at a time.

## Quick start

1. **Both devices.** [Install the app](#install-or-update). On **A · Provider**, tap **Set code → Generate → Save**. Use **Show** to read the 16-character code. On **B · Receiver**, tap **Set code** and save the same code. Keep it private.
2. **A only.** [Prepare Termux](#prepare-termux) and [install the relay](#install-or-replace-the-relay). For a first connection without a PIN, [start a regular relay](#start-a-regular-relay). For app control, choose [manual](#start-the-relay-manually) or [automatic](#start-the-relay-automatically) startup instead.
3. **A only.** Turn on mobile data, choose **Auto · B chooses** or a specific [connection method](#connect-the-devices) and match **Relay settings** to your startup choice. With app control, you can set a [sharing timer](#sharing-timer) of 1–1440 minutes. Tap **Allow connections**. If an Android permission prompt returns you to the idle screen, tap **Allow connections** again.
4. **B only.** Stop other VPNs, choose a method offered by A, tap **Connect** and approve WGNI’s local VPN. For a first test, turn off mobile data and disconnect from Wi-Fi networks on B. Keep Wi-Fi enabled for Wi-Fi Aware. Open a fresh HTTPS page.
5. **Optional.** To send selected apps through an external VPN on A, follow the [per-app VPN guide](docs/per-app-vpn.md) and [verify both routes](docs/aware-test.md#12-test-per-app-vpn).

## Termux setup on A

**Choose one way to run the relay.** The same commands work for Wi-Fi Aware, Bluetooth Classic, LE Long Range and automatic switching. [Per-app VPN](#per-app-vpn) is a separate setting. Changing the radio or the VPN app list does not require another relay.

| How you want to share | Set up on A | Start each session | Stop the relay |
| --- | --- | --- | --- |
| [Manual, no PIN](#start-a-regular-relay) | Regular relay. No Python or command permission needed. | Run the script, then tap **Allow connections**. | Tap **Stop allowing**, then press **Ctrl+C** in Termux. |
| [Manual, with app control](#start-the-relay-manually) | Python and an 8-digit relay PIN. No command permission needed. | Run the script, then tap **Allow connections**. | Tap **Stop allowing** or let the timer expire. |
| [Automatic, with app control](#start-the-relay-automatically) | Python, relay PIN and Termux command permission. | Just tap **Allow connections**. | Tap **Stop allowing** or let the timer expire. |

Both app-controlled modes work with the [sharing timer](#sharing-timer) on **or off**. Only A needs the relay PIN. Enter it at the private prompt and in WGNI on A. Keep it out of shell commands, screenshots and B’s fixed-code field.

### Prepare Termux

On A, install [Termux](https://f-droid.org/packages/com.termux/) and open it once. Use `com.termux` for automatic startup. Run the blocks separately. A must report `aarch64` and Android SDK `30` or higher.

```sh
uname -m
getprop ro.build.version.sdk
```

```sh
pkg update && pkg install unzip
```

Grant Android file access when prompted. Wait for the Downloads folder to become available before continuing.

```sh
test -d "$HOME/storage/downloads" || termux-setup-storage
```

For either app-controlled mode, install Python once. Skip this step for a regular relay.

```sh
pkg install python
python3 --version
```

### Install or replace the relay

**Already using the build 32 launcher?** The earlier `WGNI-Termux-0.7.0-v32-arm64.zip` launcher still works with the release APK. Keep your PIN and go to [relay commands](#relay-commands). For an older launcher, see [older versions](#older-launchers) or replace it below to enable automatic startup.

Disconnect B, tap **Stop allowing** on A and stop any remaining foreground relay with **Ctrl+C**. Save a trusted ZIP in A’s **Downloads**. Pick **one** filename below, then run the installation block in the **same Termux session**. If Android renamed the file, adjust the name to match.

**Full bundle with the APK**

```sh
bundle="$HOME/storage/downloads/wgni-aware-0.7.0.zip"
```

**Standalone relay**

```sh
bundle="$HOME/storage/downloads/WGNI-Termux-0.7.0-arm64.zip"
```

**Install or update either bundle**

Run the entire block, including the parentheses. It checks the archive and ARM64 binary before backing up the existing folder. [Verify the download](#install-or-update) first. The checks inside the ZIP only detect corruption. The saved PIN and manual launch mode live separately under `~/.config/wgni/`. Keep this directory private and leave it in place.

```sh
(
  set -eu
  unzip -tq "$bundle"
  stage=$(mktemp -d "$HOME/wgni-install.XXXXXX")
  unzip -q "$bundle" -d "$stage"
  new="$stage/wgni-0.7.0"
  target="$HOME/wgni-0.7.0"
  test -f "$new/timed_relay.py"
  grep -q -- '--setup-auto' "$new/relay.sh"
  (cd "$new/arm64" && sha256sum -c SHA256SUMS)
  if [ -e "$target" ] || [ -L "$target" ]; then
    mv "$target" "$stage/previous"
    echo "Backup $stage/previous"
  fi
  mv "$new" "$target"
  if [ ! -e "$stage/previous" ] && [ ! -L "$stage/previous" ]; then
    rmdir "$stage"
  fi
  echo "Installed $target"
)
```

Look for both `gnirehtet: OK` and `Installed`. If either is missing, stop and [check the files](#termux-troubleshooting). The expected launcher is `~/wgni-0.7.0/relay.sh`. Automatic startup uses that exact path. Running from Downloads can fail, and extracting over an existing folder with `unzip -n` can leave the old script in place.

### Relay commands

Run **one command at a time** on A. Stop the previous relay before changing modes. The Termux launcher and WGNI’s **Relay settings** store their choices separately. Match them when you switch.

| Termux command | Effect | What to do on A |
| --- | --- | --- |
| `bash ~/wgni-0.7.0/relay.sh --regular` | Save regular mode and start immediately. | Select **Use regular relay**. Stop the relay with **Ctrl+C**. |
| `bash ~/wgni-0.7.0/relay.sh --managed` | Save app control and wait for WGNI. | Turn off automatic startup and enter the same PIN or tap **Use saved PIN**. |
| `bash ~/wgni-0.7.0/relay.sh` | Start the saved manual mode. On first interactive use, Enter or `y` saves managed mode, `n` saves regular mode. | Use for later manual sessions. Skip this command when automatic startup is on. |
| `bash ~/wgni-0.7.0/relay.sh --timer` | Run one app-controlled session. The saved manual mode stays unchanged. | Set the optional duration in WGNI. The command takes no minutes argument. |
| `bash ~/wgni-0.7.0/relay.sh --setup-auto` | Configure Termux interactively. Reuse the PIN or create one. Exit without starting the relay. | Enable **Start relay automatically** and tap **Allow connections**. |
| `bash ~/wgni-0.7.0/relay.sh --set-pin` | Set or replace the PIN and exit. No old PIN is required. | Enter the new PIN twice in Termux, then enter it in WGNI. |
| `--auto` · WGNI only | WGNI runs `bash ~/wgni-0.7.0/relay.sh --auto` in the background for one session using an existing PIN. | Use `--setup-auto` for setup. Leave `--auto` to the app. |

Only `--regular`, `--managed` and the first interactive choice change the saved manual mode. With no saved mode and no interactive terminal, a no-argument launch uses regular mode once. If you used `--timer` once, match WGNI to your saved mode again before the next manual launch.

### Start a regular relay

For sharing without a PIN, open **A · Provider → Relay settings**. If switching from app control, tap **Use regular relay**. Keep **Start relay automatically** and **Sharing timer** off.

```sh
bash "$HOME/wgni-0.7.0/relay.sh" --regular
```

Wait for `gnirehtet: OK` and `Starting relay`. Leave the terminal running, tap **Allow connections** on A and [connect B](#connect-the-devices). To end sharing, tap **Stop allowing** and then press **Ctrl+C** in that terminal. Disconnecting B alone leaves A available.

### Start the relay manually

For app control without external command permission, [install Python](#prepare-termux) and leave **Start relay automatically** off. Start this mode once on A.

```sh
bash "$HOME/wgni-0.7.0/relay.sh" --managed
```

1. If prompted, choose an **8-digit relay PIN** and enter it twice. Existing PINs are reused. Leave Termux running at `Waiting for WGNI Aware (5 min).`
2. In **A · Provider → Relay settings**, enter that PIN or tap **Use saved PIN** if offered. A matching PIN already selected in WGNI can stay blank. Set the [sharing timer](#sharing-timer) if desired.
3. Within five minutes, tap **Allow connections** on A. Once Termux displays `Relay running`, [connect B](#connect-the-devices). **Stop allowing** ends the relay even with the timer off.

**Later manual starts.** The command below starts your saved regular or app-controlled mode. With app control, tap **Allow connections** within five minutes of the waiting message. If the prompt expires, run the command again.

```sh
bash "$HOME/wgni-0.7.0/relay.sh"
```

**For one app-controlled session only**, use this command in place of the previous one and follow steps 1–3. Even with `--timer`, choose the duration in WGNI. The timer can stay off.

```sh
bash "$HOME/wgni-0.7.0/relay.sh" --timer
```

### Start the relay automatically

Enable this only if you trust the WGNI build and the installed scripts. Termux’s `allow-external-apps=true` lets **any app with Termux’s run-command permission** execute commands as Termux, including access to its private files. [Manual startup](#start-the-relay-manually) keeps app control and the timer without this access.

Run this **once** in an interactive Termux session after [installing Python](#prepare-termux) and the [launcher](#install-or-replace-the-relay).

```sh
bash "$HOME/wgni-0.7.0/relay.sh" --setup-auto
```

1. At `Enable this setting? [y/N]`, enter `y` to consent or press Enter to cancel. The prompt is skipped if already enabled. Set an **8-digit PIN** twice if prompted. Setup reuses an existing PIN. Wait for `Setup complete` and restart Termux if instructed.
2. On A, open **A · Provider → Relay settings**, enable **Start relay automatically** and enter the same PIN. Leave the field blank if the app already has the matching PIN. Choose a [timer](#sharing-timer) or leave it off.
3. Tap **Allow connections**. Grant WGNI permission to run commands in Termux if prompted. Complete any alarm, Bluetooth visibility and VPN prompts. If Android returns you to the idle screen, tap **Allow connections** again. Wait until A is ready, then [connect B](#connect-the-devices).
4. For later sessions, just tap **Allow connections** on A. WGNI starts a background relay and waits for authentication. B reconnecting or switching radios during the same session requires no new launch.

**Disable automatic startup.** Stop sharing and clear **Start relay automatically**. Revoke WGNI’s Termux run-command permission under Android’s app permissions if no longer needed. If no other integration needs external commands, set the last active entry to `allow-external-apps=false` in `~/.termux/termux.properties` (or `~/.config/termux/termux.properties` if setup used that file) and run `termux-reload-settings` or restart Termux. Changing the WGNI checkbox alone leaves those permissions in place.

### Change or reset the relay PIN

Stop sharing and close any remaining relay. To replace a forgotten PIN, run the following command on A. You can choose a new 8-digit PIN without the old one. The fixed code and saved manual mode stay unchanged.

```sh
bash "$HOME/wgni-0.7.0/relay.sh" --set-pin
```

Enter the new PIN twice. After `Relay PIN saved.`, enter it in WGNI’s **Relay PIN** field on A before the next session. **Forget PIN in app** clears only WGNI’s copy. The Termux PIN and A–B fixed code stay intact. To keep your PIN during an update, skip `--set-pin`.

### Older launchers

If you keep a 0.5.0–0.6.2 regular relay, run the script from its existing folder. For example, on 0.6.2 choose **one** of the following. The first starts a regular relay. The second needs Python and starts one app-controlled session. Use [the current launcher](#install-or-replace-the-relay) for automatic startup.

```sh
bash "$HOME/wgni-0.6.2/relay.sh"
```

```sh
bash "$HOME/wgni-0.6.2/relay.sh" --timer
```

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

**Classic visibility** lets other nearby devices discover the phone you make visible. WGNI requests up to five minutes and Android controls the duration. If B has saved A, open **Settings → Bluetooth → A · Provider** on A and enable **Start without visibility (saved B)** before sharing. This keeps the Classic listener available in both Auto and Classic modes. B may ask when you first connect over Classic or choose Classic during a switch. Existing connections continue when visibility expires. If A is hidden, B can still try a known device or let A find it. You can also tap **Make A visible again** on A.

Classic can use ordinary Bluetooth LE advertisements to help the phones find each other. Internet traffic uses Classic RFCOMM. Both phones can group [complete packets](docs/how-it-works.md#3-one-round-trip-to-a-website) before sending them to reduce overhead during uploads and downloads.

**Classic discovery.** If B gets an exact service match from an earlier lookup while waiting for A to connect back, B can try A without closing its own listener. Either direction can succeed. Both still require the same authentication.

**Long Range.** Both phones request **S=8** at all distances. A advertises more often during initial discovery. B can repeat discovery after a temporary connection failure within the original two-minute setup period. For automatic recovery after a disconnect with **Bluetooth LE Long Range** selected on both phones, leave sharing enabled on A.

Android can confirm LE Coded in both directions but cannot report the actual coding scheme. S=8 can reduce throughput and does not guarantee a longer working distance. See [LE Coded range](docs/le-coded-range.md) and [compare throughput and recovery on two phones](docs/aware-test.md#11-compare-le-long-range-downloads-and-uploads).

### Per-app VPN

Open **Settings → Per-app VPN**. The **A · Provider** or **B · Receiver** tab opens for the current role. You can browse the other tab without changing your role or connection method. Both roles start with VPN sharing off. On A, **Android VPN settings** opens the system settings. During a split session, the panel above the tabs shows the live **Direct** and **VPN** routes for this device.

Use this option only with a trusted receiver. A can see the requested route but cannot verify which app on B asked for it. B may be able to reach private services through A’s VPN.

1. **Both phones** — Stop any active WGNI sessions. Save the [same fixed code](#fixed-code). Use **Connection method** on each phone’s main screen. Choose the same method on both phones or select **Auto · B chooses** on A and the initial method on B. To try other methods if the connection drops, enable **Switch automatically on disconnect** on B’s main screen before connecting.
2. **A** — Keep mobile data on. Start the relay in Termux unless you enabled [automatic startup](#start-the-relay-automatically). In the external VPN’s split tunneling settings, include **WGNI Aware** and exclude **Termux**. Connect the VPN and check the server. A policy that blocks Termux outside the VPN prevents the two routes from working together.
3. **A** — In **Settings → Per-app VPN → A · Provider**, turn on **Allow per-app VPN requests from B**. Return to the main screen and tap **Allow connections**. With an active VPN, **Automatically reapprove during this session** starts checked by default. Clear it for manual recovery this time. Confirm the current VPN to start sharing.
4. **B** — In **Settings → Per-app VPN → B · Receiver**, tap **Choose apps to use the VPN**. Search by name or package in **All apps**. Clear the search, review your choices in **Selected**, then tap **Save and enable**. Return to the main screen, tap **Connect** and grant Android VPN permission.
5. **Both phones** — Check the route status in **Settings → Per-app VPN**. Once B shows **Ready** for **Direct** and **VPN**, open fresh connections from one selected and one unselected app and [check their public IPv4 addresses](docs/aware-test.md#12-test-per-app-vpn).

**Optional on this branch.** To have WGNI Relay own the VPN sockets on A, install the matching relay APK on A, include both WGNI apps in the same external VPN and enable **Separate VPN data usage** before sharing. Keep Termux excluded. The relay starts on demand. If it is unavailable, selected traffic stays blocked until recovery. [Check the data counters on your phone](docs/aware-test.md#optional-wgni-relay-on-a).

**When A’s VPN disconnects**, WGNI blocks the selected traffic while B’s WGNI VPN stays active. Other apps can continue through Termux if the relay and wireless link are working. For manual recovery, reconnect the external VPN on A, check its server and tap **Settings → Per-app VPN → Approve current VPN**. Start a new request on B. Some apps need a restart. If A starts sharing without a VPN, selected apps stay blocked until A approves one.

**Automatic reapproval by default** is on in the **A · Provider** section. Change it while sharing is stopped to set the initial choice for future sessions. Changing the checkbox in the confirmation dialog affects only that session. Stopping sharing or approving a VPN manually ends automatic reapproval for that session.

The external VPN client on A must reconnect first. WGNI compares the covered IPv4 addresses and the VPN owner information Android supplies. Android can hide the owner, in which case another VPN covering the same addresses may qualify. Even a matching owner does not identify the server or account. Use manual approval when the choice matters. [Recovery checks and limits](docs/how-it-works.md#per-app-vpn-across-wireless-methods)

**Protection ends when B’s WGNI VPN stops**, including after a manual disconnect, permission revocation or process termination. Android can then use B’s other networks. WGNI classifies IPv4 TCP and UDP by the socket owner. Apps sharing a UID take the same route. System DNS and requests made by a different app can travel through Termux. Verify the actual exit and behavior during loss with non-sensitive traffic.

During a split session, open **Settings → Per-app VPN → Show route performance** on both phones. B shows socket owner lookup times and queue expiry. On A, a crowded VPN queue temporarily pauses TCP reads. Check retransmissions and drops separately. A full queue and an early admission limit have separate counters. B reports the peak per flow and breaks owner lookups down by TCP and UDP. The p95 and p99 figures are approximate upper bounds for local processing times in microseconds. Counters stay in memory for this connection. The VPN relay counters reset when A replaces the relay.

**Change routing from B.** You can also connect with per-app VPN off. On B, open **Settings → Per-app VPN → B · Receiver**, choose apps and tap **Apply and reconnect**. Use **Turn off per-app VPN** to send all apps through Termux, including any blocked apps. Confirm the change. The saved list stays on B. Tap **Turn on per-app VPN** to use it again. While off, **Save list only** leaves traffic unchanged.

While per-app VPN is on, use **Save changes** to edit the list. B keeps the existing stream and TCP bindings for apps that stay on the same route. Open fresh connections for apps that change routes. Turning the feature on or off briefly pauses both routes. WGNI keeps B’s Android VPN. On fixed Wi-Fi Aware it reopens the transfer on the same data path. On Bluetooth and in Auto it authenticates a new stream within the same sharing session. A handover negotiates fresh routes. Selected apps stay blocked until the VPN route is ready. Reopen existing connections after a switch. Long Range works best with small transfers. See the [Classic checks](docs/bluetooth-test.md#classic-per-app-vpn).

If Android updates a selected app, B pauses forwarding and verifies the app’s UID and signing identity. A matching update can reconnect automatically. If verification fails or the app was removed, review the app list on B before retrying. If A denies a live request, forwarding pauses on B. Use **Retry VPN request** on the **B · Receiver** tab within the same sharing session or explicitly turn off per-app VPN to resume ordinary sharing. If A restarts sharing to change its permission, reconnect B to the new session. B cannot change A’s permission, external VPN client or exit server.

### Apps on B report being offline over Bluetooth

On B, end the session and open **Settings → Bluetooth → B · Receiver**. Both Bluetooth methods support an optional Wi-Fi Aware control link. On a fresh install, the link is off on both A and B. In-place updates preserve saved choices, including the older setting shared by both roles. WGNI requests the link only if the older Android connectivity check reports no connection. Internet packets continue over the chosen Bluetooth link even if control setup fails.

* **Wi-Fi Aware control link** uses an authenticated connection to A. Enable Wi-Fi and grant Aware permissions on both devices. On A, open **Settings → Bluetooth → A · Provider** and enable **Allow Wi-Fi Aware control links**.
* **Off** skips the control link. An in-place update also uses **Off** if B’s previous selection is no longer available.

Check **Diagnostics** on B. Compare control status, the legacy Android connection result and **Check internet**. Reopen the affected app after the control connects. Android validation, app playback and speed depend on the device and the app. See [how the control link works](docs/how-it-works.md#app-connectivity-on-b) and [device tests](docs/bluetooth-test.md#english-checklist).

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
3. On A, [start your chosen relay](#relay-commands) and tap **Allow connections**. With automatic startup, tapping **Allow connections** starts the relay for you. By default A waits indefinitely and accepts one receiver at a time.
4. Tap **Connect** on B, approve the VPN if prompted and open a new HTTPS page. The first connection attempt has a two-minute timeout. WGNI filters ICMP, loopback traffic and fragmented IPv4 packets, so `ping` cannot verify the connection.

To revoke a shared code, tap **Stop allowing → Change** on A and save a new code. Update only trusted receivers. **Delete** clears the code for the selected role on the current device.

**Saved Classic devices.** On B, save the fixed code and connect over Classic to save A automatically. To manage devices, disconnect and open **Settings → Bluetooth → B · Receiver**. Tap **Save** to enter an address manually. Tap the current device to open **Saved A devices** and select a provider. Use **Alias** or **Delete** to edit or remove the selected entry. **Connect to saved device** is on by default. If that direct attempt fails, B searches by code. Turn it off to search for a new provider. Every connection still requires authentication.

B encrypts up to 32 addresses and aliases and excludes them from backups. Each entry expires seven days after addition or the latest successful connection. Changing or deleting B’s fixed code clears the list.

### Sharing timer

On **A**, use the app-controlled relay to start, change or cancel a countdown during sharing. **Sharing timer** starts off. Even with no time limit, **Stop allowing** closes the app-controlled relay. The timer applies to the whole sharing session across all connection methods.

[Start the relay manually](#start-the-relay-manually) or [enable automatic startup](#start-the-relay-automatically). On A, enable **Sharing timer** and choose **15 min**, **30 min** or **60 min**, or enter 1–1440 whole minutes. Leave it off for unlimited sharing. Tap **Allow connections**. On Android 12 or later, grant **Alarms & reminders** access if prompted, return and retry. Check the countdown or **Timer off** before connecting B.

#### Manage the timer

WGNI remembers the last confirmed duration, including **Timer off**, for both startup options. Each timed session starts a fresh countdown. Reconnecting B to the same session keeps the deadline.

| While A is allowing connections | Result |
| --- | --- |
| Enter minutes and tap **Apply new time** | Replace the remaining time, counting from now. Setting 30 minutes at 09:20 moves the end to 09:50. |
| Tap **Turn off timer** | Cancel automatic shutdown. Sharing and the relay continue without a deadline. |
| Enter minutes and tap **Start timer** | Begin a countdown without reconnecting B. |
| Tap **Stop allowing** or let the timer expire | End sharing and exit the relay script, leaving other Termux sessions open. |

Make changes before expiry and wait for the updated status on A. Standby, screen-off time and reconnection attempts all count. If notifications are enabled, the countdown also appears in the notification. If B missed the stop signal while out of range, tap **Disconnect** on B. When B’s WGNI VPN closes, [per-app VPN protection](#per-app-vpn) ends and Android can use B’s other networks.

See [relay commands](#relay-commands) to change modes or [reset a lost PIN](#change-or-reset-the-relay-pin).

### DNS settings

Before connecting on B, open **Settings → Receiver DNS**. Choose **Default** (`8.8.8.8`), Google, Cloudflare, Quad9, AdGuard or **Custom** and tap **Save**. For custom DNS, enter one or two IPv4 addresses reachable from Termux on A. Private and CGNAT resolvers require 0.4.1 or later on both devices.

On **LE Long Range**, WGNI keeps a [DNS cache](docs/how-it-works.md#dns-server-selection-and-response-checks) in memory on B. It separates resolvers and drops the cache when the connection ends or switches.

If B shows **DNS response delayed**, a tracked UDP DNS query has waited at least eight seconds for a matching reply. Check internet access from Termux on A, B’s DNS selection and the wireless link. On Long Range, **Diagnostics** separates the latest DNS queue and write time on B from the remaining time to delivery. The warning clears after a valid answer and five seconds without overdue queries. [Test DNS under load](docs/aware-test.md#5-test-dns-settings-and-response-delays). These checks cover plain UDP port 53 only. WGNI keeps the VPN open. Disconnect B to change the settings.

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
- **Diagnostics** shows the current connection and the latest problem with suggested checks. If a page stalls while WGNI still shows **Connected**, compare the last peer response with the last data received. A peer can answer a heartbeat while internet traffic is stalled. Check A’s internet access and relay, then B’s DNS readings. For split traffic, check both routes in **Settings → Per-app VPN**.
- **Diagnostics → Check internet** is optional while connected. Confirm each test to send one HTTPS request to Google’s `connectivitycheck.gstatic.com` through WGNI’s default mobile network or VPN on A, or through B’s WGNI VPN. A’s result cannot confirm which route Termux uses. Google sees the public IP address and mobile data charges may apply. If only this site fails, try another HTTPS page.

**Screenshots.** WGNI allows screenshots, including dialogs. Hide visible codes, PINs and device addresses before sharing a capture.

Each device keeps its last 100 events in private app storage. Diagnostic snapshots can include transfer totals, error codes and screen and power states. Logs and exports omit pairing codes, PINs, Bluetooth addresses, device aliases, IP addresses, domain names, packet contents and exception messages. **Export** saves a plain text copy to a location you choose in Android. Review the file before sharing. **Clear** deletes this device’s history after confirmation. Clearing the log leaves your active session, saved Classic devices and exported files intact.

## Troubleshooting

Open **Log** on **both devices** before retrying. Keep the pairing code and relay PIN private. If the app loses contact with the app-controlled relay, sharing ends. [Start another session](#relay-commands) in the same mode and reuse your PIN. See the [device test checklist](docs/aware-test.md) for diagnostics and the [protocol guide](docs/how-it-works.md#connection-log) for help interpreting the readings.

### Termux troubleshooting

If a command fails on A, check the installed folder before changing the PIN or reinstalling. These checks leave the relay stopped and the PIN hidden. If the first command does not print `Automatic startup supported`, check the installation path and archive version.

```sh
grep -q -- '--setup-auto' "$HOME/wgni-0.7.0/relay.sh" && echo "Automatic startup supported"
(cd "$HOME/wgni-0.7.0/arm64" && sha256sum -c SHA256SUMS)
mode="$HOME/.config/wgni/relay.mode"
if [ -f "$mode" ] && [ ! -L "$mode" ]; then
  grep -Ex 'regular|managed' "$mode" || echo "Invalid relay setting"
fi
```

| Symptom | What to do on A |
| --- | --- |
| ZIP missing or `Permission denied` | Run `ls -1 "$HOME/storage/downloads"`, check the exact filename and grant Termux file access. Run the extracted files from `$HOME`. |
| Checksum error, missing `timed_relay.py` or unrecognized option | Stop. Download the correct trusted bundle, verify it and [replace the launcher](#install-or-replace-the-relay). The source ZIP lacks the built relay. |
| `Invalid relay setting` or the wrong launch mode | Start with `--regular` or `--managed` to save the intended mode. Match WGNI’s **Relay settings**. A missing `relay.mode` is normal before the first manual choice. |
| `Pairing expired` or PIN rejected | Check that both PINs match. The launcher allows up to five attempts within five minutes for manual startup or 15 seconds for automatic startup. Retry with the same launch method or [reset the PIN](#change-or-reset-the-relay-pin). |
| Ports `31416` or `31418` busy | Stop the previous sharing session and any old foreground relay. Wait for a pending automatic launch to expire. Run only one relay. |
| Automatic startup fails | Check `python3 --version`, the exact path, Android’s Termux command permission for WGNI and Termux notifications. Repeat [automatic setup](#start-the-relay-automatically) if needed. If background launch is unavailable, turn it off and [start manually](#start-the-relay-manually). |

### Connection diagnostics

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

Build the pair with isolated package IDs to keep the installed release and its settings. Use the same preview ID and signing key for updates. Install both output APKs on A. The preview of WGNI Aware appears as **WGNI Aware Test**. Stop other copies of WGNI before sharing.

```sh
./gradlew -PwgniPreview=relayapp :aware:assembleDebug :relay-app:assembleDebug
python3 scripts/check_apk.py --preview relayapp android/aware/build/outputs/apk/debug/aware-debug.apk \
    --relay-apk android/relay-app/build/outputs/apk/debug/relay-app-debug.apk
```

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
| `dist/WGNI-Relay-0.7.0-debug.apk` | Optional companion for A. |
| `dist/wgni-aware-0.7.0.zip` | Includes the ARM64 relay, both debug APKs, guides and licenses for A. |
| `dist/SHA256SUMS-0.7.0` | Verify both locally built APKs and the ZIP. |

The package script signs both APKs with a local debug key. Keep that key for updates to your own build. Install the official [release APK](#install-or-update) for updates to public releases.

**Side-by-side testing.** Run the [apk workflow](https://github.com/gys0821/wireless_gnirehtet/actions/workflows/apk.yml) and download `wgni-aware-apk`. Install the same `aware-debug.apk` from the ZIP on both phones. The app appears as **WGNI Aware Test**. For data usage separation install the matching `relay-app-debug.apk` on A as well. Each run and rerun of the apk workflow uses a separate application ID because hosted runners generate new signing keys. You can keep the installed release and its settings. Stop the other WGNI app before testing, as both use the same relay ports and Android allows only one active VPN per user. Set up permissions and codes separately in the test app.

For a local test build, use `./gradlew -PwgniPreview=lrtest :aware:assembleDebug`. Reuse the same preview identifier and signing key for future updates to that local installation.

**Publishing caution.** Pushing a `v*` tag triggers the Release workflow. CI artifacts produced by `scripts/package.sh` use the build machine’s debug key. The workflows will not overwrite existing assets or update a release containing a non-debug APK. Follow the signing steps below when preparing an update to a public release. A checksum check alone cannot establish signing continuity. Compare the signer reported by `apksigner verify --print-certs` for the standalone APK and the copy inside the ZIP against a trusted previous release. Keep test-key builds separate from release updates.

### Same-key release update

Build `./gradlew :aware:assembleRelease :relay-app:assembleRelease` and sign both aligned APKs with the same certificate on the machine holding the existing release key. The example assumes Android Build Tools 35.0.0 are on PATH. Keep the keystore outside the checkout. Use a trusted copy of the previous release as the reference.

```sh
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$ALIAS" \
  --out WGNI-Aware-0.7.0-release.apk \
  android/aware/build/outputs/apk/release/aware-release-unsigned.apk
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$ALIAS" \
  --out WGNI-Relay-0.7.0-release.apk \
  android/relay-app/build/outputs/apk/release/relay-app-release-unsigned.apk
python3 scripts/check_apk.py --update-from WGNI-Aware-0.6.2-release.apk WGNI-Aware-0.7.0-release.apk \
  --relay-apk WGNI-Relay-0.7.0-release.apk
```

The check verifies the relay pairing, compares WGNI Aware’s app ID and certificates with the previous release and checks that its version code increased. It does not evaluate key rotation. Install the checked APK on A and B. An existing 0.6.2 Termux installation can stay in place.

### Tests

```sh
./gradlew :relay-java:test :aware:assembleDebug :aware:testDebugUnitTest :aware:lintDebug \
    :relay-app:assembleDebug :relay-app:testDebugUnitTest :relay-app:lintDebug
python3 scripts/check_apk.py android/aware/build/outputs/apk/debug/aware-debug.apk \
    --relay-apk android/relay-app/build/outputs/apk/debug/relay-app-debug.apk
bash tests/host/run.sh
```

Run the Android and host tests in sequence because both use local ports `31416` and `31418`. The cleanup tests require the original `dist/wgni-arm64.zip`.

## Credits

- [carotinoid/wireless_gnirehtet](https://github.com/carotinoid/wireless_gnirehtet/tree/78e2189464fdd818546db0b876590649e430a958) — Bluetooth Classic device management, packet handling and the separate Diagnostics screen
- [Genymobile/gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6) — Rust relay and source for the adapted Java VPN relay · Copyright (C) 2017 Genymobile · Apache-2.0
- [AlphaBs/termux-gnirehtet](https://github.com/AlphaBs/termux-gnirehtet) — Reference for running the relay in Termux
