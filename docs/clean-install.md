# WGNI Aware · Migration from 0.1.0

Use [WGNI Aware 0.7.1 (build 42)](../README.md#install-or-update) on both phones. Keep the 0.7.0 Termux relay on A if you already have it. [WGNI Relay 1.0 (build 9)](per-app-vpn.md#optional-wgni-relay-on-a) is optional and runs alongside Termux on A for separate VPN data usage.

**Upgrading from 0.2.0 or later?** Skip the 0.1.0 cleanup. Tap **Disconnect** on B and stop sharing on A. Follow [Install or update](../README.md#install-or-update) on both devices. Android requires the same package and a compatible signing certificate for an in-place update. This keeps saved fixed codes, the relay PIN and DNS settings. Local or CI test keys can differ from the installed release key. If the signatures conflict, keep the installed app until you have a compatible APK. Uninstalling deletes its private settings.

**Used the WGNI Routes preview?** Stop the preview on both devices. WGNI Aware uses `io.github.gys0821.wgni` and has separate settings from `io.github.gys0821.wgni.preview.approutes`. Check or set the fixed code on each device, grant permissions and recreate any app selections. Update A’s external VPN app list to point to WGNI Aware.

To enable automatic startup or save your preferred relay mode in Termux, stop any older relay on A with **Ctrl+C** and [extract the 0.7.1 ZIP](#3-extract-the-new-files-on-a). You can also keep a 0.5.0, 0.6.0, 0.6.1 or 0.6.2 relay for regular sharing. Substitute your existing folder name in the commands.

- For [automatic startup](../README.md#start-the-relay-automatically), use the launcher at `~/wgni-0.7.0/relay.sh` and run `bash "$HOME/wgni-0.7.0/relay.sh" --setup-auto` once. Review the command permission before enabling it. A starts and stops the relay from WGNI even when the sharing timer is off.
- For regular sharing, run `bash ~/wgni-0.7.0/relay.sh` and answer **n** if asked about app control. Stop this relay manually.
- For automatic relay shutdown with or without a countdown, follow the [sharing timer instructions](../README.md#sharing-timer). The older 0.6.2 launcher still accepts `--timer` for each session.
- On each device, tap **Settings → Language**. Choose **System default**, **English**, **Simplified Chinese** or **Korean**. See [language settings](../README.md#language-settings).
- Adjust [DNS settings](../README.md#dns-settings) on B if needed, then connect with a [fixed code](../README.md#fixed-code). After a successful connection, B [tries to reconnect automatically](../README.md#stop-and-reconnect) if the link drops while A still allows connections.
- [Per-app VPN](../README.md#per-app-vpn) starts off on new installations. To use it, choose the same wireless method on both phones or use **Auto · B chooses** on A and select a starting method on B. Include WGNI Aware in A’s external VPN, exclude Termux and approve B’s requests. Before connecting, open **Settings → Per-app VPN → B · Receiver** to pick the apps on B. A must confirm the active VPN when starting each session. Automatic reapproval is preselected in this dialog. Clear it for one session or turn off **Automatic reapproval by default** in A’s per-app VPN settings. The external VPN client handles reconnection.

**Migrating from 0.1.0?** Follow the steps below. A shares internet access with B. Both devices need Android 11 or later. This walkthrough uses Wi-Fi Aware. You can also [connect over Bluetooth](../README.md#connect-the-devices). A also needs the 64-bit ARM build of Termux. Keep Termux and its data.

| Device | Remove from 0.1.0 | Install for 0.7.1 |
| --- | --- | --- |
| A | Old WGNI helper, `wgni` command and associated files | WGNI Aware 0.7.1 APK and the ARM64 Termux relay |
| B | Gnirehtet VPN app used for testing | The same WGNI Aware 0.7.1 APK |

**Check the ZIP name.** This walkthrough uses `WGNI-Termux-0.7.1-arm64.zip` for the relay and cleanup tool. The earlier `wgni-aware-arm64.zip` lacks the tool. Both `wgni-arm64.zip` and `WGNI-debug.apk` belong to 0.1.0.

## 1. End the old session

1. On A, press **Ctrl+C** in the Termux session running the old relay. You can tap **CTRL** on the extra keys row, then press **C**. If you cannot find the session, run `wgni stop` in another Termux session. Check that `wgni status` reports no active session. If the command is missing, skip it without reinstalling.
2. On A, use the old WGNI helper to stop its local Wi-Fi network. If it is already off, leave it off.
3. On B, open **Settings → VPN → Gnirehtet → Disconnect**. Disable always-on VPN for Gnirehtet if enabled. Leave other VPNs and device management policies intact.
4. On B, open **Developer options → Wireless debugging → Paired devices**. Forget only the pairing with A used for the old WGNI test. Turn off wireless debugging if you enabled it solely for that test. If the old SSID is still in the saved Wi-Fi networks, forget just that entry. Keep other pairings and ADB settings.

## 2. Uninstall the old Android apps

- **A** — Under **Settings → Apps**, uninstall the old WGNI helper (`io.github.gys0821.wgni`). Version 0.7.1 uses the same package name. If you already installed WGNI Aware 0.2.0 or later, keep it and follow the upgrade instructions above.
- **B** — Under **Settings → Apps**, uninstall Gnirehtet (`com.genymobile.gnirehtet`). It may have no app drawer icon. If you still use it over USB, you can keep it with its VPN disconnected.
- **Keep Termux installed and leave its storage intact.** Uninstalling it or clearing its storage also deletes other projects, settings and keys.

## 3. Extract the new files on A

Save `WGNI-Termux-0.7.1-arm64.zip` and `SHA256SUMS-0.7.1` in Downloads. [Choose the APK and verify the downloads](../README.md#install-or-update) before extracting. In Termux, run these commands and grant storage access if prompted.

```bash
cd "$HOME"
test -d "$HOME/storage/downloads" || termux-setup-storage
```

Extract the archive in the Termux home directory. Running executables from Downloads can cause permission errors. The 0.7.1 ZIP keeps the `wgni-0.7.0` folder for automatic startup. The `-n` option preserves existing files. If `~/wgni-0.7.0` already exists, inspect and rename that directory before extracting the ZIP. The cleanup tool leaves this directory untouched.

```bash
pkg install unzip
cd "$HOME"
unzip -n "$HOME/storage/downloads/WGNI-Termux-0.7.1-arm64.zip"
cd "$HOME/wgni-0.7.0"
(cd arm64 && sha256sum -c SHA256SUMS)
```

Check for `gnirehtet: OK` before continuing.

## 4. Clean up the old Termux files on A

The 0.1.0 installer included Python. Run `pkg install python` if you see `python: command not found`. The regular relay runs without Python. The app-controlled relay requires Python even with the timer off.

**Preview the cleanup first.** This command leaves all files in place.

```bash
python "$HOME/wgni-0.7.0/clean-0.1.0.py"
```

Review the listed files under these three paths.

- `$PREFIX/bin/wgni` — old launcher
- `~/.wgni/` — relay, APK, session script and settings
- `~/wgni/` — files extracted from the old ZIP

If the tool reports an active session or a conflict on port `31416`, stop the old relay with **Ctrl+C**. If another program holds the port, identify it before proceeding. The tool never kills processes.

**Run the next commands only after checking the preview.** The `--apply` option deletes the verified 0.1.0 files. The last command previews what remains.

```bash
python "$HOME/wgni-0.7.0/clean-0.1.0.py" --apply
hash -r
python "$HOME/wgni-0.7.0/clean-0.1.0.py"
```

`Verified files: 0` means there are no more files eligible for automatic cleanup. Modified files, custom builds, files installed elsewhere and personal files may remain. Keep the directories even if the tool flags them for review. The new version ignores those paths. Leave `~/.android`, shared packages and Downloads intact.

## 5. Install 0.7.1 on both devices

1. Install the same [WGNI Aware APK](../README.md#install-or-update) on **both devices**. Allow installs from the file manager only if prompted, then revoke the permission.
2. On both devices, open **Settings** and check that **About WGNI** shows version 0.7.1, build 42. Tap **Settings → Language** on each device to [choose a language](../README.md#language-settings). Keep Wi-Fi enabled and turn off mobile hotspots and Wi-Fi Direct. The app discovers the other device automatically. Skip manual pairing in Wi-Fi settings.
3. On A, use validated mobile data or an internet-capable VPN as WGNI’s default network. Wi-Fi alone is unsupported. For the first test, leave per-app VPN off. To [share A’s VPN for all forwarded traffic](../README.md#connect-the-devices), include both WGNI Aware and Termux. On B, disable mobile data and disconnect from other internet connections for the test. Keep Wi-Fi enabled on both devices.
4. If Wi-Fi Aware is temporarily unavailable, check Wi-Fi, location services, battery saver and other wireless sharing features, then reopen the app. Devices without Wi-Fi Aware can use a supported Bluetooth method. WGNI has no hotspot fallback.

## 6. Connect with a fixed code

Before connecting, open **Settings → Receiver DNS** on B. Choose a server and tap **Save**. If you [enter a custom DNS server](../README.md#dns-settings) on a private network or in the CGNAT range, make sure A can reach it.

For this regular sharing test, run the launcher **once** in Termux on A. Enter **n** at `Use app-controlled relay? [Y/n]` and leave that session open. If you previously chose app control, [switch back to the regular relay](../README.md#sharing-timer) first.

```bash
bash "$HOME/wgni-0.7.0/relay.sh"
```

1. Select **A · Provider** on A and **B · Receiver** on B. Choose **Wi-Fi Aware** on both devices. [Save the same code](../README.md#fixed-code) on both devices before the first connection.
2. Tap **Allow connections** on A and **Connect** on B. Grant **Nearby devices** on Android 13 or later. On Android 11 and 12, grant **Precise location** and turn on location services. Approve the VPN request on B. If setup times out after two minutes, check the saved codes and retry.
3. Open a fresh HTTPS page and download a file on B. For VPN sharing, verify the expected public IP or an authorized internal site from B. Mobile data charges may apply on A. WGNI does not support `ping`. Version 0.7.1 works without wireless debugging, `wgni pair`, `wgni connect`, `wgni start` or a separate `gnirehtet.apk`.
4. When finished, tap **Disconnect** on B and **Stop allowing** on A. Press **Ctrl+C** in Termux on A. For later sessions, run the relay again and reconnect using the saved code.

## Verify the installation

| Check | Expected result |
| --- | --- |
| Wi-Fi list | Refresh the list on a third device before starting, while A waits for B, during a transfer and after stopping. No WGNI access point appears. |
| Internet on B | With other internet connections disabled, fresh HTTPS requests succeed only while WGNI is connected. |
| [Connection log](../README.md#connection-log) | On the main screen, tap **Log** for recent events or **Diagnostics** for the current status and most recent issue. |

Use the [device test checklist](aware-test.md) to record results and test idle connections, automatic recovery and the [optional timer](../README.md#sharing-timer) on physical devices running 0.7.1. Before relying on app separation, [verify each route and test loss of A’s VPN](aware-test.md#12-test-per-app-vpn). Protection ends when B’s WGNI VPN stops.
