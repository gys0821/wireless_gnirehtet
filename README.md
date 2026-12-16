# WGNI Aware 0.5.0

**iPhone → Android · 실기기 시험** — [설치 및 연결 방법](ios/README.ko.md). This branch adds an iPhone provider with embedded gnirehtet and two Android receiver options for ordinary BLE and Wi-Fi Aware. Use the Xcode project in `ios/` and this branch’s APK. Keep the iPhone app in the foreground. Physical interoperability still needs device testing.

## Android → Android

Share internet access from device A with device B over Wi-Fi Aware, Bluetooth Classic or Bluetooth LE Long Range. By default B chooses the connection method. Use a one-time code for a single session or save a fixed code for repeat connections and an optional sharing timer.

**Bluetooth test branch** · Install the same build from `test/bluetooth-0.5.0` on both devices. The app keeps the 0.5.0 version name and version code 11. Update both devices together for adaptive LE Coded requests, assisted switching and Classic connections initiated by A. An earlier test APK can show the same version number and still be incompatible with Auto on the new provider. [Bluetooth test guide · 블루투스 실기기 테스트](docs/bluetooth-test.md)

[Install or update](#install-or-update) · [Language settings](#language-settings) · [Connect](#connect-the-devices) · [Sharing timer](#sharing-timer) · [Connection log](#connection-log) · [Troubleshooting](#troubleshooting) · [Build from source](#build)

```mermaid
flowchart LR
    B["B · Local VPN"] <-->|"Wi-Fi Aware or Bluetooth"| A["A · WGNI"]
    A <-->|"127.0.0.1:31416"| R["A · Termux relay"]
    R <-->|"Termux network route"| S["Internet"]
```

## Requirements

Both devices need **Android 11 or later** and support for the selected [connection method](#connect-the-devices). You can use WGNI without root access, wireless debugging or a separate Gnirehtet APK.

| Device | What to install | What it does |
| --- | --- | --- |
| **A · Provider** | WGNI Aware 0.5.0 APK, [Termux](https://f-droid.org/packages/com.termux/) and the relay in `wgni-aware-0.5.0.zip` | Opens connections using the network available to the Termux relay. Requires 64-bit ARM. Check that `uname -m` in Termux prints `aarch64`. |
| **B · Receiver** | The same APK as A | Sends IPv4 TCP and UDP traffic to A through a local Android VPN. |

**Share codes only with trusted devices.** B can reach private and carrier-grade NAT (CGNAT) destinations on any TCP or UDP port accessible to A’s relay, including internal services exposed through A’s VPN.

## Language settings

Tap the **Settings** gear at the top of the main screen. Under **Language**, choose **System default**, **English**, **Simplified Chinese** or **Korean**. Each device can use a different language. The Termux scripts always display messages in English. You can also set [Receiver DNS](#dns-settings) here while no session is running.

## Install or update

**Upgrading from 0.2.0–0.4.4 or the earlier 0.5.0 preview?** Disconnect B and stop sharing on A. On both devices, install 0.5.0 (version code 11) over the existing app. Choose an APK signed with the same key to keep saved codes and DNS settings. On A, stop the old relay with **Ctrl+C** and extract the new ZIP for both regular and timed sharing. Updating the APK leaves the Termux scripts unchanged. For 0.1.0, follow the [migration guide](docs/clean-install.md) first.

1. Install the same APK on both devices. Find `WGNI-Aware-0.5.0-release.apk` or the [locally built](#build) `WGNI-Aware-0.5.0-debug.apk` inside the relay ZIP. GitHub’s **Code → Download ZIP** contains only source files.
2. On A, install Termux, save `wgni-aware-0.5.0.zip` in Downloads and run this command in Termux. Grant file access when prompted.

   ```sh
   test -d "$HOME/storage/downloads" || termux-setup-storage
   ```

3. Extract the ZIP into the Termux home directory on A. Running it from shared storage can cause permission errors. If you have a `wgni-0.5.0` folder from the earlier preview, rename it first. The `-n` option skips existing files.

   ```sh
   pkg install unzip
   cd "$HOME"
   unzip -n "$HOME/storage/downloads/wgni-aware-0.5.0.zip"
   ```

4. For the regular relay, run this command and leave Termux open after `gnirehtet: OK` and **Starting relay** appear. For [timer controls](#sharing-timer), skip this command and set a [fixed code](#fixed-code) on both devices first.

   ```sh
   bash "$HOME/wgni-0.5.0/relay.sh"
   ```

## Connect the devices

Keep the devices nearby and turn off hotspots and Wi-Fi Direct. On A, WGNI’s default network must be mobile data validated by Android or a VPN that advertises internet access. Wi-Fi alone is unsupported. On B, stop other VPNs and disconnect from Wi-Fi networks. For the first test, disable B’s mobile data so you can verify the shared connection.

**Sharing a VPN from A.** Include both WGNI and Termux in the VPN. Split tunneling can send relay traffic outside the VPN. If the VPN disconnects, sharing may continue over mobile data. Check the expected public IP or an authorized internal site from B before sending sensitive traffic.

1. Select **A · Provider** and keep **Auto · B chooses**. Turn on the radios you want to offer and grant the relevant permissions. A lists the available methods while waiting. Denying temporary Bluetooth visibility excludes Classic for this session if another method is available.
2. Select **B · Receiver** on B and choose **Wi-Fi Aware**, **Bluetooth Classic** or **Bluetooth LE Long Range**. Wi-Fi Aware is the initial receiver choice. Each role remembers its own selection.
3. Choose the same code type under **Pairing method** on both devices and follow the [one-time](#one-time-code) or [fixed code](#fixed-code) steps. A accepts one receiver and keeps the other methods available for that receiver with separate session credentials. To restrict A to one method, choose it explicitly on both devices.

| Connection method | Setup |
| --- | --- |
| Wi-Fi Aware | Keep Wi-Fi on. Grant **Nearby devices** access on Android 13 and later. On Android 11 and 12, grant **Precise location** and turn on Location services. |
| Bluetooth Classic | Allow temporary visibility on A when starting sharing. B searches for the service matching the code. If prompted, B can also allow temporary visibility so A can connect to B. Declining on B still lets B search for A. |
| Bluetooth LE Long Range | Both devices need LE Coded PHY and extended advertising. A advertises the service for this code. B scans automatically and verifies LE Coded in both directions before opening a channel. |

For either Bluetooth method, turn Bluetooth on and keep the devices close for the first connection. Android 12 and later require **Nearby devices** permission. On Android 11, enable Location services and grant **Precise location** on B and on A if you want A to scan for B. Wi-Fi can remain off. Start sharing on A and tap **Connect** on B using the same code and code type. No manual Bluetooth pairing is required. WGNI authenticates and encrypts the connection in the app. Use a randomly generated code shared only with the intended peer.

**Classic visibility** lets other nearby devices discover the phone you make visible. WGNI requests up to five minutes and Android controls the duration. A asks when sharing starts. B may ask when you first connect over Classic or choose Classic during a switch. Existing connections continue when visibility expires. If A is hidden, B can still try a known device or let A find it. You can also tap **Make A visible again** on A.

Classic can use ordinary Bluetooth LE advertisements to help the phones find each other. Internet traffic still uses Classic RFCOMM.

**Long Range** adapts automatically whether A offers only Long Range or uses Auto. B initially requests S=2 for a strong signal and S=8 for a weak or unknown signal. During use, B adjusts its preference as signal and traffic change and can ask A to do the same. The phones stay on LE Coded. Android confirms the PHY in each direction but does not reveal which coding scheme the controller actually uses. Speed and range vary by device and environment. The existing 0.5.0 Termux relay needs no change.

### Apps on B report being offline over Bluetooth

Keep Wi-Fi enabled on both devices and allow the Wi-Fi Aware permissions in the table above. B can stay disconnected from Wi-Fi access points. **Settings → Bluetooth · App connectivity → Automatic Wi-Fi Aware control link** is on by default on supported devices. Change it before starting a session. Both devices need the updated APK.

When an older Android connection check reports no connection, B can use a small, authenticated Wi-Fi Aware link to check that A is reachable. Android can then report this real link to apps. Internet packets still cross the Bluetooth method you selected. Without Aware support, permission or range, Bluetooth continues on its own.

Check **Log → Diagnostics** on B. Compare WGNI VPN status and the legacy Android connection result with **Check internet**. Reopen the affected app after the control link connects. Apps that require a particular network type, disallow VPNs or need more bandwidth may still fail. See [how the link works](docs/how-it-works.md#app-connectivity-on-b).

### Switch while connected

Set A to **Auto · B chooses**. On B, tap **Switch connection method** and choose a supported radio. B can also do this during the 90-second recovery period after a dropped connection. Check that both devices have enabled the chosen radio and granted its permissions. For Classic, allow visibility on B if you want A to try connecting back. This requires BLE advertising on B and scanning on A. A remains the internet provider whichever phone opens the connection.

A keeps lower-power listeners on unused methods. When the link stalls or B asks to switch, A increases standby activity. B authenticates directly on the selected method, even if the old link no longer delivers messages. While the switch is pending, B uses the existing connection and other available methods to help locate A. These short searches require permission and radio support on both devices. Only the selected method can take over internet traffic.

Tap **Cancel switch** on B during discovery or authentication to keep the current connection. If the link has already dropped, B resumes recovery on the original method within its remaining time. The button disappears when Android commits the VPN route to the authenticated target. **Disconnect** still ends the entire session. Android hardware and radio coexistence limit which methods can run together.

B keeps the VPN, DNS settings and sharing deadline. During discovery the current connection can still carry traffic. A successful handover opens a new relay connection, so open TCP sessions may need to reconnect. If setup fails, after 45 seconds B stays on the working method or resumes recovery on the previous one. After 90 seconds without recovery, a one-time session ends and fixed mode resumes normal retries. Check **Log → History** on both devices.

### One-time code

1. Select **One-time code** on both devices. Tap **Start sharing** on A.
2. Enter A’s 16-character code on B, tap **Connect** and approve the VPN request. If setup takes more than two minutes, stop on both devices and try again with a new code.
3. When B shows **Connected**, open a fresh HTTPS page on B. WGNI filters ICMP, loopback traffic and fragmented IPv4 packets, so `ping` cannot verify the connection.

### Fixed code

1. On A, select **Fixed code → Set code → Generate → Save**. Tap **Show** to read the code. You can also enter 16 letters or digits from A–Z and 0–9. The app ignores spaces and letter case.
2. On B, select **Fixed code → Set code**. Enter the same code and tap **Save**. Android Keystore protects the key used to encrypt each role’s code with AES-GCM.
3. To control the timer, follow [Sharing timer](#sharing-timer). For the regular relay, leave **Use --timer relay** off and tap **Allow connections** on A. By default A waits indefinitely and accepts one receiver at a time.
4. Tap **Connect** on B, approve the VPN if prompted and open a new HTTPS page. The first connection attempt has a two-minute timeout.

To revoke a shared code, tap **Stop allowing → Change** on A and save a new code. Update only trusted receivers. **Delete** clears the code for the selected role on the current device.

After a successful fixed-code Classic connection, B saves A’s last verified Bluetooth address and the time in encrypted storage excluded from backups. For seven days, B can use this hint to try a direct connection before searching. Each connection still requires authentication. Changing or deleting B’s fixed code clears the hint. One-time connections keep device information only for the session.

### Sharing timer

Use the 0.5.0 app and [matching ZIP](#install-or-update) on **A**. Save the same [fixed code](#fixed-code) on A and B. Launching the relay with `--timer` lets you start, change or cancel a countdown during sharing. You can also start with no time limit.

1. Stop any previous relay in Termux on A with **Ctrl+C**. Install Python once with `pkg install python`.
2. Run this command before each session and leave Termux open.

   ```sh
   bash "$HOME/wgni-0.5.0/relay.sh" --timer
   ```

3. The first time, choose an **8-digit Relay PIN** and enter it twice in Termux. The digits stay hidden as you type. Keep this PIN on A. B uses only the 16-character fixed code.
4. On A, select **A · Provider → Fixed code → Use --timer relay**. Enter the PIN in **Relay PIN** once. The app saves it encrypted. Next time, leave the field blank to reuse it.
5. For timed sharing, enable **Sharing timer** and select **15 min**, **30 min** or **60 min**, or enter 1–1440 whole minutes. Leave the timer off for unlimited sharing.
6. Tap **Allow connections**. On Android 12 or later, grant **Alarms & reminders** access if prompted, return and retry. Check the countdown or **Timer off** on A, then tap **Connect** on B.

If pairing times out after five minutes or fails five times, rerun the command with the same PIN.

| While A is allowing connections | Result |
| --- | --- |
| Enter minutes and tap **Apply new time** | Replace the remaining time, counting from now. Setting 30 minutes at 09:20 moves the end to 09:50. |
| Tap **Turn off timer** | Cancel automatic shutdown. Sharing and the relay continue without a deadline. |
| Enter minutes and tap **Start timer** | Begin a countdown without reconnecting B. |
| Tap **Stop allowing** or let the timer expire | End sharing and exit the relay script, leaving other Termux sessions open. |

Make changes before expiry and wait for the updated status on A. Standby, screen-off time and reconnection attempts all count. If notifications are enabled, the countdown also appears in the notification. If B missed the stop signal while out of range, tap **Disconnect** on B.

**Change or reset the PIN.** Stop sharing. In Termux run `bash "$HOME/wgni-0.5.0/relay.sh" --set-pin` and enter the new PIN twice. Run `--timer` again and type the new PIN in the app to replace the saved one. **Forget PIN in app** clears only the app’s copy. It leaves the Termux PIN and the fixed code intact.

### DNS settings

Before connecting on B, open **Settings → DNS settings** or tap **DNS settings** on the receiver screen. Choose **Default** (`8.8.8.8`), Google, Cloudflare, Quad9, AdGuard or **Custom** and tap **Save**. For custom DNS, enter one or two IPv4 addresses reachable from Termux on A. Private and CGNAT resolvers require 0.4.1 or later on both devices.

If B shows **DNS response delayed**, a tracked UDP DNS query has waited at least eight seconds for a matching reply. Check internet access from Termux on A and B’s DNS selection. **Log → Diagnostics** shows DNS delays and resolver errors. These checks cover plain UDP port 53 only. WGNI keeps the VPN open. Disconnect B to change the settings.

## Stop and reconnect

- **End sharing.** In one-time mode, tap **Disconnect**. In fixed mode, tap **Stop allowing** on A. If you started the regular relay without `--timer`, also press **Ctrl+C** in Termux on A to stop the relay.
- **Pause only B.** In fixed mode, tap **Disconnect** on B. A returns to standby. Tap **Connect** on B when you want to resume.
- **Recover a dropped connection.** With 0.4.2 or later on both devices, WGNI checks idle links using `PING` and `PONG`. After an unexpected interruption in fixed mode, B keeps its VPN and DNS settings and retries while the same session is available. Tap **Disconnect** to use B’s own network. One-time mode in Auto can recover for up to 90 seconds with the existing session. Once that session ends, start again with a new code.
- **Restart the regular relay.** Run `bash "$HOME/wgni-0.5.0/relay.sh"` on A.

## Connection log

Tap **Log** on either device to open **Connection log**. Diagnostics, history and text exports identify the connection method. Earlier 0.5.0 entries appear as Wi-Fi Aware. For Classic, compare A’s visibility and listening socket with B’s Android search events, candidates, service queries and connection attempts. Both devices can also report BLE assistance and the direction of a reverse connection. A switch records the selected method, assisting radios and any user cancellation.

For Long Range, compare B’s signal strength and coding requests with the traffic counters. B’s received bytes include downloads and its sent bytes include uploads. Check [both directions separately](docs/aware-test.md#11-compare-le-long-range-downloads-and-uploads). The initial bidirectional LE Coded check confirms the radio mode only.

- **History** lists the latest events first. Tap an event to see its details. After a disconnect, compare the first warning or failure before the retries on **both devices**. Match the local times and device roles. Session numbers are local to each device.
- **Diagnostics** shows the current connection and the latest problem with suggested checks. If a page stalls while WGNI still shows **Connected**, compare the last peer response with the last data received. A peer can answer a heartbeat while internet traffic is stalled. Check A’s internet access and relay, then B’s DNS and VPN counters.
- **Check internet** is optional while connected. Confirm each test to send one HTTPS request to Google’s `connectivitycheck.gstatic.com` through WGNI’s default mobile network or VPN on A, or through B’s WGNI VPN. A’s result cannot confirm which route Termux uses. Google sees the public IP address and mobile data charges may apply. If only this site fails, try another HTTPS page.

Each device keeps its last 100 events in private app storage. Diagnostic snapshots can include transfer totals, error codes and screen and power states. Logs and exports omit pairing codes, PINs, Bluetooth and IP addresses, domain names, packet contents and exception messages. **Export** saves a plain text copy to a location you choose in Android. Review the file before sharing. **Clear** deletes this device’s history after confirmation. Sharing continues and exported files and the separate fixed-code address hint remain.

## Troubleshooting

Open **Log → History** on **both devices** before retrying. Keep the pairing code and relay PIN private. If the app loses contact with the `--timer` relay, sharing ends. Run the [timer command](#sharing-timer) again and reuse your PIN. See the [device test checklist](docs/aware-test.md) for diagnostics and the [protocol guide](docs/how-it-works.md#connection-log) for help interpreting the readings.

| Diagnostic | What to check |
| --- | --- |
| `DISCOVERY_SEND`, `DISCOVERY_REPLY` | Discovery messages failed or a reply timed out. Check that A is still waiting for B and move the devices closer. |
| `DATA_UNAVAILABLE` | Android could not open the Wi-Fi Aware data path. Check Wi-Fi Aware availability on both devices. |
| Classic · 0 candidates, 0 SDP queries | Check for a direct or reverse connection first. If neither occurred, compare Android search requests, start and finish events, raw device reports and LE-only results. Follow the [two-phone checklist](docs/aware-test.md#10-test-classic-discovery-and-switching). |
| `BT_PERMISSION`, `BT_SCAN` | Check the permissions above and turn Bluetooth on. For Classic, check temporary visibility on A. After a failed LE scan, wait 30 seconds before retrying. |
| `BT_LISTEN`, `BT_CONNECT`, `BT_AUTH` | Check that A offers the method selected by B, both APKs match and both devices use the same code and code type. Check that A is sharing. |
| `BT_ADVERTISE`, `BT_PHY` | Confirm extended advertising and LE Coded PHY support. Start close together. |
| `BT_LOST` | Check Bluetooth and battery settings on both devices and move closer. |
| `RELAY_CONNECT`, `RELAY_ID` | Verify that the Termux relay is running on A. |
| `VPN_PROTECT`, `VPN_START` | Check VPN permission on B and close other VPNs. |
| `DNS_CONFIG` | Save valid IPv4 addresses or select **Default** on B. |
| `WRITE_STALL` | A write has been blocked for at least 10 seconds on Long Range or five seconds on Wi-Fi Aware and Classic. Compare both devices’ traffic and peer activity. |
| `HEARTBEAT` | No incoming packets or heartbeat signals arrived before the timeout. Check for a blocked send, then compare distance, screen state and battery saving on both devices. |
| `DATA_LOST` | The wireless path closed. Check the other device for the original error. |

<a id="build"></a>

## Build from source

Run these commands at the repository root on Linux x86-64. Install JDK 17, the Android SDK command-line tools, Rustup, Git, Python 3.10+, Bash, curl, zip and unzip. Set `ANDROID_HOME` to the Android SDK directory.

```sh
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.3.13750724"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.3.13750724"
rustup toolchain install 1.85.1
export RUSTUP_TOOLCHAIN=1.85.1
rustup target add aarch64-linux-android
bash scripts/package.sh
(cd dist && sha256sum -c SHA256SUMS-0.5.0)
```

| Output | Use |
| --- | --- |
| `dist/WGNI-Aware-0.5.0-debug.apk` | Install on both devices. |
| `dist/wgni-aware-0.5.0.zip` | Includes the ARM64 relay, APK, guides and licenses for A. |
| `dist/SHA256SUMS-0.5.0` | Verify the SHA-256 checksums of the APK and ZIP. |

The package script signs the APK with a local debug key. Keep the same key for in-place updates. To build just the debug APK, run the [apk workflow](https://github.com/gys0821/wireless_gnirehtet/actions/workflows/apk.yml) in GitHub Actions on a branch containing the desired version and download the `wgni-aware-apk` artifact.

### Tests

```sh
./gradlew :aware:assembleDebug :aware:testDebugUnitTest :aware:lintDebug
python3 scripts/check_apk.py android/aware/build/outputs/apk/debug/aware-debug.apk
bash tests/host/run.sh
```

Run the Android and host tests in sequence because both use local ports `31416` and `31418`. The cleanup tests require the original `dist/wgni-arm64.zip`.

## Credits

- [Genymobile/gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6) — Rust relay · Copyright (C) 2017 Genymobile · Apache-2.0
- [AlphaBs/termux-gnirehtet](https://github.com/AlphaBs/termux-gnirehtet) — Reference for running the relay in Termux
