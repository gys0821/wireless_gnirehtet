# WGNI Aware 0.7.1 · Device test checklist

**A** shares internet access. **B** receives it. **C** only scans for Wi-Fi networks. Install the same [WGNI Aware 0.7.1 APK](../README.md#install-or-update) (build 42) on A and B. Use the 0.7.0 Termux launcher on A for automatic startup. Older relays, including 0.6.2, support the regular sharing tests. Stop any WGNI Routes preview first. Record the version and commit for each run.

For a baseline, run [0.7.0](https://github.com/gys0821/wireless_gnirehtet/releases/tag/v0.7.0) before upgrading. Use a matching signer for an in-place update. A local or CI build with a different test key needs a separate application ID for side-by-side testing. For the older Bluetooth comparison in section 11, see the [0.6.1 base build](https://github.com/gys0821/wireless_gnirehtet/tree/87e113e122270b458ee792d9b67fa60cccf1f7d8).

Leave **Per-app VPN** off on both devices for sections 1–11. [Section 12](#12-test-per-app-vpn) covers the optional split configuration. For sections 1–9, select **Wi-Fi Aware** on both devices and [save the same fixed code](../README.md#fixed-code). If a comparison build has a code selector, choose **Fixed code**. For sections 1–6, run the regular relay on A. Answer **n** at the 0.7.0 launcher’s first prompt or start it with `--regular`. If switching back from app control, choose **Relay settings → Use regular relay** on A. See [section 8](#8-check-buttons-settings-and-language) for the interface and [section 9](#9-check-the-connection-log) for the connection log. For Bluetooth, see the [Classic checks](#10-test-classic-discovery-and-switching), [LE Long Range tests](#11-compare-le-long-range-downloads-and-uploads) and [receiver selection and switching](bluetooth-test.md).

## 1. Check the Wi-Fi network list

On A and B, leave Wi-Fi on and turn off mobile hotspots and Wi-Fi Direct. Before starting WGNI, record the networks in C’s Wi-Fi settings. Refresh the list several times at each stage. Check whether any new network, including a hidden one, appears and disappears as WGNI starts and stops. You can run this test without installing 0.1.0.

| Stage | New network on C? | Status on A and B |
| --- | --- | --- |
| Before starting WGNI | | |
| A allows connections | | |
| B connects with the saved code | | |
| B transfers data over the internet | | |
| Wrong code, failed connection or timeout | | |
| After stopping and restarting WGNI | | |

**Pass** if no WGNI access point appears at any stage. Wi-Fi Aware discovery frames may still be detectable by other equipment. On devices without Wi-Fi Aware support, verify that WGNI cannot start a Wi-Fi Aware connection.

## 2. Test internet access

**Start with validated mobile data on A and no VPN.** Mobile data charges may apply. Record the model and Android version of both devices. Keep pairing codes and personal identifiers out of the test notes. Section 6 covers recovery.

- [ ] On B, turn off mobile data and disconnect from Wi-Fi networks. Keep Wi-Fi enabled. Confirm that a fresh HTTPS request fails before connecting.
- [ ] Allow connections on A. Save a different code on B and verify that the connection fails. Restore the matching code on B.
- [ ] Connect using the correct code. On B, verify DNS resolution and open a new HTTPS page. Download an uncached file and check its size and hash.
- [ ] Turn off mobile data on A and verify that internet transfers stop. Restore mobile data, check that B reconnects and repeat the test.
- [ ] Stop the relay on A and verify that internet transfers stop. Restart the relay, check that B reconnects and repeat the test.
- [ ] With plain Wi-Fi as WGNI’s default network on A, verify that sharing cannot start. Repeat with an internet-capable default VPN on A that includes WGNI and Termux. Check **Diagnostics** on A for **VPN** and verify the expected public IP or an authorized internal site from B.
- [ ] If the VPN supports split tunneling, exclude Termux for a separate test with non-sensitive traffic. The route on B can change or fail even while A reports **VPN**. Restore the original VPN settings afterward.

## 3. Diagnose a disconnect during setup

1. Install the same 0.7.1 APK on both devices and save the same fixed code. Run just one relay in Termux on A. Tap **Allow connections** on A and **Connect** on B. Approve the VPN if prompted.
2. When B shows the VPN icon, open a new HTTPS page with all other internet connections on B disabled.
3. If the test fails, open **Log** on both devices. Tap the first warning or failure near the time of the interruption. Compare the setup stage, status and diagnostic identifier with the table below. Record both models, Android versions and whether the VPN icon appeared on B. **Never record the 16-character code or relay PIN.**

| Diagnostic | What to check |
| --- | --- |
| `AWARE_SESSION`, `DISCOVERY_ENDED` | Android ended the Wi-Fi Aware session or discovery. |
| `DISCOVERY_SEND`, `DISCOVERY_REPLY` | Android could not send a discovery message, or B found A but timed out waiting for its reply. Verify that A is still sharing. |
| `DATA_UNAVAILABLE`, `DATA_LOST` | The Wi-Fi Aware data path failed to open or closed. Compare both logs because a failure on one device can disconnect the other. |
| `A · LISTEN`, `A · ACCEPT`, `A · PEER_CHECK` | A opens a listening port on Wi-Fi Aware, accepts B’s connection and verifies B’s address. |
| `B · NETWORK_BIND`, `B · VPN_PROTECT`, `B · TCP_CONNECT` | B binds the socket to Wi-Fi Aware, excludes it from the VPN and connects to A. |
| `A · RELAY_CONNECT`, `A · RELAY_ID` | A connects to the local relay and reads its 4-byte client ID. |
| `A · SEND_ID`, `B · RECEIVE_ID` | A sends B the session information or relay ID. Check both logs for handshake errors. |
| `HEARTBEAT` | No incoming frame arrived before the timeout. Check for a blocked send and compare the peer activity, PING and PONG counts and power states on both devices. |
| `B · REMOTE_STOP`, `B · WINDOW_CHANGED` | B received a stop signal or detected that A ended the previous session during recovery. Tap **Allow connections** on A if needed, then **Connect** on B. |
| `B · DNS_CONFIG` | B cannot use the saved DNS addresses. Open **Settings → Receiver DNS**, correct the addresses or select **Default**, then save. |
| `B · VPN_START` | Check VPN authorization on B and whether another VPN is running. |
| `B · VPN_ROUTE` | Android could not associate the existing VPN with the restored Wi-Fi Aware link. Check whether the next retry succeeds. |
| `PEER_READ`, `PEER_WRITE`, `RELAY_READ`, `RELAY_WRITE`, `VPN_READ`, `VPN_WRITE` | A packet read or write failed on the indicated connection or interface. |

Diagnostics show the device role, failed operation and, when available, exception type and system error. They omit the pairing code, addresses and exception message. If the Termux prompt has yet to return, the relay may still be running. Check A’s diagnostics to see whether it received the 4-byte response.

### Why 0.2.0 could disconnect

Version 0.2.0 showed the same disconnect message for Wi-Fi Aware shutdowns, socket failures and VPN I/O errors. B called `VpnService.protect()` on a new socket before Android’s [Socket implementation](https://github.com/LineageOS/android_libcore/blob/lineage-22.2/ojluni/src/main/java/java/net/Socket.java#L1898) had created a file descriptor. When [VpnService](https://github.com/LineageOS/android_frameworks_base/blob/lineage-22.2/core/java/android/net/VpnService.java#L269) passed the initial value of `-1` to [netd](https://github.com/LineageOS/android_system_netd/blob/lineage-22.2/client/NetdClient.cpp#L99), netd rejected it. B stopped before reaching A’s listening port.

Since 0.2.1, B first calls [Network.bindSocket()](https://github.com/LineageOS/android_packages_modules_Connectivity/blob/lineage-22.2/framework/src/android/net/Network.java#L400) to initialize the socket. If VPN protection then fails, B skips the TCP connection attempt.

## 4. Test fixed codes

Follow the [fixed code setup instructions](../README.md#fixed-code). Keep the code private throughout the test.

- [ ] On A, tap **Set code** or **Change**, then **Generate** and **Save**. Save the same code on B. Reopen both apps and verify that the code stays hidden.
- [ ] Start the relay on A and tap **Allow connections**. Leave A’s screen off for five minutes. On B, disable other internet connections, tap **Connect** and open a new HTTPS page.
- [ ] On B, tap **Disconnect** and immediately reconnect. Repeat three times without touching A.
- [ ] In A’s notification, tap **Stop allowing**. Verify that the connection ends and B cannot reconnect until A allows connections again.
- [ ] On A, change the fixed code and allow connections again. Confirm that B cannot connect with the old code. Save the new fixed code on B and connect.
- [ ] Tap **Stop allowing** on A and delete the fixed code. Confirm that A cannot allow connections without a code. Check that B still has its own copy. Restore the matching code on A and repeat the network list and internet access checks in sections 1 and 2.

## 5. Test DNS settings and response delays

Before testing [DNS settings](../README.md#dns-settings), record the Android Private DNS and browser Secure DNS (DoH) settings on B. Temporarily turn both off for plain DNS tests and restore them afterward. Use uncached domain names and an app that uses the Android system resolver.

- [ ] Before connecting, open **Settings → Receiver DNS** in either role. The selection applies to this device when it acts as B. Confirm the main screen has no DNS shortcut in either role. On a fresh install B should list only `8.8.8.8`. Connect and open a new HTTPS page.
- [ ] Disconnect B, select **Cloudflare** and save. Reopen the app and reconnect with the existing fixed code. Verify that the saved DNS choice persists and that editing is disabled while connected.
- [ ] Choose **Custom**. Test one IPv4 address, then two. Enter `001.001.001.001` for **DNS 1** and `1.1.1.1` for **DNS 2**. Verify that only one copy of `1.1.1.1` is saved.
- [ ] Check that the app rejects a blank **DNS 1**, octets above 255, `10.0.0.2`, `10.0.2.2`, loopback and link-local addresses, IPv6, hostnames and addresses with a port.
- [ ] With both devices on 0.7.1, test private and carrier-grade NAT (CGNAT) DNS addresses separately on B. Use test servers reachable from A’s relay. Verify that the servers receive queries from B without another prompt on A. If A’s relay can reach an internal test server through a VPN while WGNI still uses mobile data as its default network, also check HTTPS access from B.
- [ ] If you manage a test DNS server, save only its address. Pause replies on UDP port 53 and send a query from B. After about eight seconds, B should show **Connected · DNS response delayed** and stay connected. In **Diagnostics**, check the slow query count. Restore replies. Allow 30 seconds for unanswered queries to expire, then make a new query. Verify that a matching answer clears the warning.
- [ ] With a controlled resolver, return `SERVFAIL` for a test query. Check for an increase in DNS errors and a last error of RCODE 2. Return `NXDOMAIN` for a different test name. Verify that this negative answer does not increase the error count.
- [ ] Restore **Default** on B and reconnect. If the app reports a DNS configuration error, save a valid address and try again. A successful HTTPS request alone cannot identify which resolver handled the query.

## 6. Test idle connections and automatic recovery

Install 0.7.1 on both devices and connect with a fixed code. Open a fresh HTTPS page on B before and after each test. For any failure, record the time, messages on both devices, screen and power-saving states, and any displayed frequency and retry count. Record whether the connection stayed up or recovered after a break.

- [ ] Leave the devices side by side for 10 minutes without downloads or streaming. In **Diagnostics**, check that the peer response age resets as frames arrive. Then leave both screens off for at least 30 minutes. Wake the devices and check internet access without reconnecting manually. On B, check **Diagnostics** for automatic recoveries and **Log** for warnings during the interval.
- [ ] Take B out of range. Verify that B shows **Reconnecting** and the VPN icon. After more than two minutes, return to range and verify that B reconnects automatically with the same DNS settings. On B, turn Wi-Fi off briefly and back on to test recovery again.
- [ ] With no VPN on A, turn off mobile data. Check **Waiting for mobile data or VPN** and the default network in A’s log. Restore mobile data and verify recovery after Android validates LTE or 5G. Repeat using a VPN over Wi-Fi on A. Disconnect the VPN, confirm that sharing pauses on plain Wi-Fi, then reconnect the VPN and check the route from B.
- [ ] Press **Ctrl+C** in Termux on A. Leave **Allow connections** enabled. Run the installed `relay.sh` once and check that the connection recovers.
- [ ] During recovery, tap **Disconnect** on B. The VPN icon should disappear and B should stay disconnected when back in range. Reconnect and repeat by revoking WGNI’s VPN permission in B’s Android settings.
- [ ] While connected, tap **Stop allowing** on A and check that B disconnects when it receives the signal. Reconnect, move B out of range and stop allowing connections on A. Allow connections again with the same code. When B returns, it should detect the new session and stop recovery. Tap **Connect** on B to join the new session.
- [ ] Attempt the first connection on B before A allows connections. Verify that B times out after two minutes with no VPN left running.
- [ ] If a device running 0.4.1 is available, pair it with a device running 0.7.1 and test both role assignments with **Fixed code** selected on 0.4.1. HTTPS should work. Automatic recovery should stay disabled.

## 7. Test timed sharing

For the manual tests, keep **Start relay automatically** off. On A, stop the regular relay and follow the [sharing timer instructions](../README.md#sharing-timer). Use the 0.7.0 launcher with `--managed` once if you previously chose regular sharing. Launch `bash "$HOME/wgni-0.7.0/relay.sh"` before each new session. Keep both the PIN and the fixed code out of test notes.

- [ ] On a fresh setup, press Enter at `Use app-controlled relay? [Y/n]`. Check that only **A · Provider** offers **Sharing timer** and **Relay settings**. The timer should start off. Expand **Relay settings** and verify that only the current Termux launch command appears. Check that the external command warning appears only with automatic startup enabled. With the timer enabled, a blank or invalid duration, a wrong PIN or a missing relay must prevent sharing.
- [ ] In WGNI’s **Relay PIN** field, test typing, pasting and deleting digits. Verify the counter moves between `0/8` and `8/8` and a ninth digit cannot be entered.
- [ ] Choose an 8-digit PIN starting with zero. Reopen the app and restart the script. Check that the saved PIN works with the input blank. Use `--set-pin` to change it. Verify that the previous PIN fails and the new one works. Forget the PIN in the app and confirm that the fixed code remains.
- [ ] On upgrade with an existing PIN, verify that regular sharing remains available without app control. Start the app-controlled launcher and choose **Relay settings → Use saved PIN** once. Leave the countdown off and allow connections. Repeat from a regular setup by enabling **Sharing timer** with a duration and leaving the PIN field blank.
- [ ] After successful setup, reopen WGNI and run the launcher without flags. Verify that it remembers app control. With **Sharing timer** off, tap **Allow connections** and connect B. **Stop allowing** should return Termux to the prompt. Restart the launcher and repeat with the timer off.
- [ ] While B is connected, enter one minute on A and tap **Start timer**. Enter three minutes and tap **Apply new time**. Verify that B can still open a new page after the first deadline. Shorten it to one minute and check the new countdown.
- [ ] Before expiry, tap **Turn off timer**. Check that the countdown disappears from the app and notification. Wait past the last deadline. Verify that B is still connected and the same relay is running. Restart the timer and verify automatic shutdown.
- [ ] Reopen WGNI and check that the last confirmed duration is selected. Start a new session and verify that it gets the full duration. Turn off the timer, wait for confirmation, stop sharing and reopen WGNI. Verify that the timer stays off.
- [ ] On Android 12 or later, deny **Alarms & reminders** access and verify that timed sharing stays off. Grant access, return and tap **Allow connections** again.
- [ ] Set one minute, lock A and leave B disconnected. After expiry, verify that A has stopped waiting, the notification is gone, Termux shows the prompt and B cannot connect.
- [ ] Set three minutes. Connect B, disconnect it, then reconnect it. Check that A’s countdown keeps running. Lock A and confirm that sharing still ends at the original deadline. Check that B receives the stop signal and closes its VPN.
- [ ] Repeat with mobile data off on A during expiry. Restore data and check that A stays idle. If B missed the stop signal, tap **Disconnect** on B.
- [ ] Tap **Stop allowing** in A’s notification before expiry. Verify that the timed relay exits and an unrelated Termux session stays open. Start a new timed session and check that the previous deadline cannot stop it.
- [ ] Press **Ctrl+C** in the timed Termux session. Verify that A stops allowing connections. Start another timed session, force-stop WGNI on A and verify that the relay exits.
- [ ] With app control still configured, start only a regular relay using `--regular`. Try to share with a timer. WGNI should refuse to start. In **Relay settings**, choose **Use regular relay**, leave the timer off and start sharing. Check that **Stop allowing** leaves the relay running. Stop it with **Ctrl+C**.
- [ ] Try `--timer` for one app-controlled session with the same PIN and verify automatic shutdown. Run the script without flags again. It should still start the regular relay. Restore **Use regular relay** on A for the following regular sharing tests.

### Optional automatic startup on A

Use the [automatic startup instructions](../README.md#start-the-relay-automatically) on a trusted device. Record the Android and Termux versions. Test with Wi-Fi Aware, Classic, Long Range and Auto. Stop all relays before each successful launch test.

- [ ] On upgrade, verify that automatic startup is off even with a saved PIN. Decline external commands during setup. Check that the existing Termux settings survive. Repeat setup with consent and verify reuse of the PIN.
- [ ] On A, enable **Start relay automatically**. On **Allow connections**, deny the Termux permission. Confirm A stays idle, no relay starts and B cannot connect. Grant the permission, retry if needed and confirm a successful launch without entering a Termux command. B should never request Termux permission.
- [ ] With a regular relay already listening on port `31416`, attempt automatic startup. Repeat with a manually started supervisor waiting on `31418`. A must refuse sharing and leave the existing process alone. Close it before retrying.
- [ ] Test an incorrect PIN, an unavailable launcher and disabled external commands separately. Confirm that a failed or timed-out launch offers no connection and no regular fallback. Restore the settings and correct PIN. Cancel while starting, allow the short automatic pairing window to expire and verify that no relay remains. Then start again.
- [ ] With the countdown off, connect B and open a fresh page. Disconnect B and reconnect. In Auto, switch methods while a timer is running. Confirm the original deadline stays in effect and there is only one relay. End sharing by tapping **Stop allowing** and again by timer expiry. Each time, verify a new session starts from WGNI alone and other Termux sessions stay open.
- [ ] Repeat [section 12](#12-test-per-app-vpn) with automatic startup. Verify that a new session still requires VPN approval on A. Loss of the external VPN should block the selected traffic while ordinary traffic continues. Repeat after disabling relay startup and switching to manual control. Restore the regular setup for the following tests.

## 8. Check buttons, settings and language

Test on Android 11 or 12 and on Android 13 or later if available. Record the screen size, orientation and Android font size alongside any display issue.

- [ ] Tap **A · Provider** and **B · Receiver** in turn. Only the current role should look selected. Confirm that the primary action and relevant fields change with the role and that there is no code type selector. Tap the information button next to the selected method to check its requirements. Close and reopen the app to check the saved role. Verify that each role uses its own saved code.
- [ ] Open **Set code** in each role and test typing, pasting and deleting. Check the count from `0/16` to `16/16`. Spaces between groups should not count. A seventeenth character should not fit. On A, **Generate** should fill all 16 positions.
- [ ] For an in-place update, use builds with the same application ID and signing key. Verify that existing fixed codes still work and that a role without a code requires setup before connecting. Check that **Settings → Bluetooth** retains A’s visibility preference and B’s saved Classic devices. A [preview APK](../README.md#build-from-source) with a different application ID should start with separate settings.
- [ ] Tap **Settings** on the main screen. Verify that **Network** lists **Per-app VPN**, **Receiver DNS** and **Bluetooth**. Under **App**, check the version shown under **About WGNI**. Open [Language](../README.md#language-settings) and select **English**, **Simplified Chinese** and **Korean** in turn. For each language, return to the main screen and reopen Settings. Check labels, fixed-code dialogs, the DNS editor and timer controls. Relaunch and verify that the selected language persists.
- [ ] Select **System default**. Change the device language to another supported language and reopen WGNI. Check that WGNI follows the system. Restore the original device language. Choose different app languages on A and B, then connect.
- [ ] While connected, verify the method and role appear once. The selection buttons and setup prompts should be hidden and DNS editing disabled. Change the language in Settings and return to the main screen. Verify that the connection and any countdown continue, and that the stop button still works. After disconnecting, confirm that the saved fixed code and DNS choice remain available.
- [ ] On a device that allows screenshots, capture the main screen and the transport, fixed code, DNS and Classic device dialogs using test values. Check that masked fields stay masked. Keep codes and device addresses out of shared screenshots.
- [ ] Check both light and dark themes. Confirm that the countdown appears above the elapsed connection time and that the stop button stays visible while you scroll.
- [ ] Repeat in landscape and with large text. Open the keyboard in the code and timer fields. Check that labels remain readable, buttons do not overlap and every action is reachable by scrolling. With TalkBack on, check the names and selected states of the role and language buttons.

### Resizable windows

Run **Android layout checks** on a branch with the workflow to capture fresh Android 15 screenshots of the isolated preview. Check both apps in split screen on a tablet as well. The workflow also opens the code editor, log and diagnostics and checks the size of the three main navigation buttons.

- [ ] Check the connection banner in both themes, first with no code, then while waiting, connected and reporting an error. Make sure that the countdown, elapsed time and any warning are legible. On a phone, confirm that long messages have room to wrap and that the start or stop button stays within reach.
- [ ] At normal font size, resize the usable window through 720 dp in both directions. Confirm that the connection controls and setup form sit side by side when wide. Expand the relay settings and scroll the form without moving the connection action. Check both roles and verify that large text brings back the stacked layout sooner.
- [ ] While connected, compare the wide screen’s transfer totals with **Diagnostics**. Rotate the tablet and check that the session continues. In WGNI Relay, scroll the history independently of the status.
- [ ] In **Per-app VPN** on B, open the app picker. Enter a search term, change the window width and check that the query and selection survive. With the keyboard open, verify that you can reach the list and save or cancel.
- [ ] Select an older log event. Check that the selection and details still match when new events appear. Shrink the window and verify that tapping an event now opens a dialog.

## 9. Check the connection log

- [ ] On a fresh install, verify the main screen shows **Log**, **Diagnostics** and **Settings** in that order. Open each directly. The empty log should hide **Clear**. Diagnostics should show no active session and hide **Most recent issue**. Allow fixed-code connections on A, then reopen the log on A while B connects and disconnects. Confirm that new events appear at the top without reopening the screen.
- [ ] While connected, open **Diagnostics** on both devices and transfer a file on B. Check that the totals increase, the age of the last data received updates and the frequency appears when Android reports it. Return to the main screen and verify that the elapsed time and any countdown remain visible without the detailed readings.
- [ ] Compare [both logs](../README.md#connection-log) after an initial connection, a recovery and a timer change. Check local times, roles and connection methods. Within one device, retries should keep the same session number and a new session should get a new number. Compare the two devices by time.
- [ ] Stop the regular relay during an active transfer. On A, open **Diagnostics → Most recent issue → View details** and check the suggested steps. In **Log**, tap the event and compare the snapshot, fault identifier and any system error with section 3. After recovery, confirm the old event still shows the original readings.
- [ ] While connected, tap **Check internet** in **Diagnostics** and cancel. Verify that no result is recorded. If you agree to contact Google’s test site, repeat and tap **Run check** on A and B in turn. A checks WGNI’s own default mobile network or VPN, which may differ from the route used by Termux. Check the network named in each prompt and verify the outcome and duration in **Log**. If the site fails, try an unrelated HTTPS page.
- [ ] Force-stop WGNI during a test session after several events have been saved. Reopen it and check for a missing end record if Android stopped the process without a closing event. The time should reflect detection on reopening. A normal disconnect should leave a closing event instead.
- [ ] Restart the app and check that history persists. Switch between English, Simplified Chinese and Korean. Verify that the log is readable in each language and the event order stays the same.
- [ ] After more than 100 events, verify that only the newest 100 remain. Use **Export** to save a plain text file in a local folder. Check both the history and file for the expected readings. Confirm that neither contains pairing codes, PINs, Bluetooth addresses, device aliases, IP addresses, domain names, packet contents or raw exception messages.
- [ ] While connected, tap **Clear** on A and cancel. Verify that history remains. Repeat and confirm. Only A’s history should clear. Check that B’s log is unchanged and B can still open a fresh HTTPS page.

## 10. Test Classic discovery and switching

Use two nearby, unpaired phones with the same APK. Start the regular relay and select **Auto · B chooses** on A. Turn Bluetooth on, close Android’s Bluetooth settings and grant [scanning and advertising permissions](../README.md#connect-the-devices). Disable B’s mobile data and disconnect it from Wi-Fi networks. Leave Wi-Fi on for Wi-Fi Aware. After each run, compare **Log** by time on both phones and open a fresh HTTPS page on B.

- [ ] **Forward connection.** Tap **Allow connections** and allow A’s visibility request. Connect over Classic on B and decline B’s optional visibility prompt. Look for a Classic listener on A, a service query or direct attempt on B and RFCOMM on both phones.
- [ ] **Reverse connection from a cold start.** Save a fresh fixed code on both phones. Let A’s initial visibility expire while it waits for B. Check that A is still listening. Select Classic on B, tap **Connect** and allow B to be visible. Leave A hidden. Look for the reverse evidence below.
- [ ] **Overlapping attempts.** Allow visibility on both phones. If B receives an exact match from an earlier SDP query while advertising its reverse listener, check the dial count and the final socket direction. A can still connect to B if B’s outbound dial stalls or fails. Verify that one authenticated connection takes over and that cancelling the switch prevents a late reply from starting another attempt.
- [ ] **Switch to Classic.** Use a fresh fixed code for each run so B has no saved address hint. Connect over Wi-Fi Aware or LE Long Range. After A’s visibility expires, choose **Switch connection method → Bluetooth Classic** on B. Allow B’s optional prompt if shown. Verify that the VPN stays open, both phones show Classic and B can load a new page. Repeat from Wi-Fi Aware, this time turning off only B’s Wi-Fi and selecting Classic during the 90-second recovery period.
- [ ] **Saved devices.** After connecting over Classic with a fixed code, disconnect both devices. On B, open **Settings → Bluetooth → B · Receiver**. Tap the current device to see **Saved A devices**. Give the provider an alias, add another trusted address and reselect the original device. Restart the app and check the selection and alias. On A, select Auto and enable **Skip visibility if B has saved A** under **Settings → Bluetooth → A · Provider**. Check that B can connect directly. Make A visible again and repeat with **Connect to saved device** off. Verify that B searches instead. Delete one entry, change B’s fixed code and check that the whole list clears.
- [ ] **Direct connection fallback.** Make A visible. On B, select a saved provider that is powered off. With **Connect to saved device** on, verify that B tries the saved address, then discovers and authenticates the available A with the current code. Repeat with mismatched codes and confirm that B cannot use the relay.
- [ ] **Traffic in both directions.** Transfer a non-sensitive file over Classic in each direction, compare file hashes and check the send and receive totals on both phones. During a separate large transfer, start and cancel a switch. Verify the transfer continues and a new HTTPS page opens.
- [ ] **Automatic switching on B.** Start A in Auto and allow temporary visibility. Enable **Switch automatically on disconnect** on B and connect over Wi-Fi Aware. Turn off Wi-Fi on B. Check for a switch to Classic, the same VPN and a working HTTPS page. Restore Wi-Fi and verify the link stays on Classic. Turn Bluetooth off on B and check for a switch back to Wi-Fi Aware. Repeat with Classic unavailable and Long Range supported. Cancel during discovery and verify B retries the original method within the original recovery period. Repeat with automatic switching disabled and verify that only a manual choice changes the method.

To verify a **reverse connection**, check for B’s visible RFCOMM listener and BLE advertisement, then A’s matching BLE detection and reverse search. Look for the selected RFCOMM connection **from A to B**. A matching advertisement alone only shows discovery. If B reached A first, the ordinary connection may have won. Record that outcome separately. If no connection succeeds, check both logs before renewing A’s visibility and retrying.

### Interpreting 0 candidates and 0 SDP queries

Read the Classic search details for the same attempt, including the selected target during a switch. The two zeros count candidates and service queries. They say nothing about the code until the phones reach authentication.

| Evidence | What to check |
| --- | --- |
| A listening, a known device dial or a reverse socket | These paths can skip a local search. Check the RFCOMM direction, authentication and the final active method. |
| Search busy or requests without a start event | Close other Bluetooth searches. Check permissions and Bluetooth on the scanning phone. Android can omit a start event, so also check raw reports. |
| Start with no results yet | Wait for completion or the attempt deadline. Compare the final snapshot. |
| Finished with zero device reports | Check the other phone’s actual visibility. An estimate uses the time Android granted. Move closer and retry with visibility renewed. |
| Device reports but no candidates | Compare LE-only and filtered counts. A BLE detection does not establish that Android can reach the device over Classic. |

If a switch fails while the old link works, verify that B can still use it after the 45-second switch window. During recovery, the remaining 90-second budget can shorten that window. Keep device addresses, codes and PINs out of test notes.

## 11. Compare LE Long Range downloads and uploads

Use two phones that support LE Coded and extended advertising. Keep A in the same spot on cellular data with the regular relay. Disable B’s mobile data and disconnect it from Wi-Fi networks. For the range tests, turn off automatic switching on B. Use a trusted HTTPS test server over TCP with a non-sensitive file. Disable caching and use the same file, server and test duration across runs. These transfers use A’s data allowance.

- [ ] **Single method.** Select **Bluetooth LE Long Range** on both devices. Start close together. Confirm LE L2CAP CoC and B’s bidirectional LE Coded check in **Diagnostics**.
- [ ] **Measure separately.** Download on B for at least 30 seconds, pause, then upload for at least 30 seconds. Check completed files against their original hashes where supported. Record useful bytes divided by elapsed seconds for each direction. B’s received and sent counters should rise respectively. Allow for protocol overhead and background traffic.
- [ ] **Range during a transfer.** Move only B farther away in measured steps, keeping its orientation constant. At each point, record distance, obstacles, B’s RSSI when available, throughput in each direction, stalls and disconnects. Bring B back along the same path. On 0.7.1, check for S=8 requests even at close range. Record any warning about limited LE adjustments. The 0.6.1 base build may request S=2 near A.
- [ ] **Discovery at a distance.** End sharing and start a new session at each marked distance. Time the interval from tapping **Connect** on B until both phones show **Connected**. Record failed attempts too. Open a fresh HTTPS page to check forwarding. A link established close by may keep working beyond the distance where a new connection succeeds.
- [ ] **Intermittent setup.** At the last position where discovery works, briefly move B farther away as setup begins, then return. If B repeats discovery after a temporary error, check that the two-minute setup timer still runs from the first tap. Compare the first failure and any scan, GATT or PHY error numbers in both logs. Cancel during a retry and verify that B stays disconnected.
- [ ] **Slow downloads.** At a weak but usable position, open a small HTTPS page while downloading a large file. Return closer to A. Check the file hash on completion, A’s TCP split count and any `WRITE_STALL`, `PEER_SLOW` or `HEARTBEAT` events. A write delay alone does not indicate a radio disconnect.
- [ ] **Recovery.** After connecting with a fixed code, move B out of range until the link drops. Keep A sharing. Bring B back and time how long it takes to load a fresh page. Check that the VPN stays open and record the initial fault on both devices. Scan limits can delay a retry. Verify that **Disconnect** stops retries.
- [ ] **Auto.** Restart A with **Auto · B chooses**. Repeat with B choosing Long Range initially, then with B switching from Wi-Fi Aware or Classic. Start each timed transfer after the switch completes. Check the VPN and compare both phones’ diagnostics and history.

Run each case three times per build. Compare connection success counts, time to connect, time to resume traffic and median download and upload rates at the same distances. Near the range limit, also compare disconnects over equal observation periods. Android reports the PHY but cannot verify S=8. The phones, obstacles, interference and A’s internet connection can all affect the results. No minimum range is guaranteed.

## 12. Test per-app VPN

Use two trusted phones and non-sensitive requests. Keep B’s Wi-Fi radio on, disconnect from internet access points and turn off B’s mobile data. Leave B’s other VPN clients stopped. Keep A’s mobile data, Wi-Fi Aware and one Termux relay running throughout the test.

### Check the controls before connecting

1. Choose **Wi-Fi Aware** under **Connection method** on each phone’s main screen. Record B’s **Switch automatically on disconnect** setting. Check that the main screen has no per-app VPN controls. Open **Settings → Per-app VPN** and verify that the current role’s tab is selected. Switch tabs and rotate the phone. Only the chosen tab’s options should be visible. Confirm the method picker and automatic switching checkbox appear only on the main screen. After returning, verify that both phones still show Wi-Fi Aware and B’s automatic switching setting is unchanged.
2. On a fresh installation or an upgrade from 0.6.2, confirm that **Allow VPN requests from B** is off on A and that B’s app selection is off. A previous 0.7.0 installation may already have these enabled. Record the original choices.
3. On A, allow per-app requests. **Auto-reapprove by default** should start on unless previously changed. With A’s external VPN connected, tap **Allow connections**. Confirm that **Auto-approve reconnects this session** is checked, then cancel. No sharing session should start.
4. Turn off **Auto-reapprove by default** on A. Leave and reopen the page, then start sharing again. The prompt should now start unchecked. Check it once, cancel and reopen the prompt. The choice should still start unchecked. Cancel and restore the default to on.

### Establish two known exits

1. On A, [configure the external VPN](../README.md#per-app-vpn) to include WGNI Aware and a test browser and exclude **Termux**. Verify that the VPN is connected. For all-traffic sharing, WGNI and Termux would both be included.
2. Use an HTTPS service you trust that reports the caller’s public IPv4 address. The service sees your address. In A’s browser, record the VPN exit as **V**. From a separate Termux session on A, make a fresh IPv4 request to the same service and record the ordinary exit as **D**. If D and V match, the test cannot distinguish the routes. Recheck both after network changes.
3. On B, choose two independent browsers with different Android UIDs. Two tabs in one browser share a policy. Disable browser proxies for the test and avoid cached pages.
4. In **Settings → Per-app VPN → B · Receiver → Choose apps for VPN**, use **All apps** to find browser **X** by name or package. Select only X. Search for browser **Y** and confirm that Y is unselected. Clear the search, then check that **Selected** shows only X and a count of one. Tap **Save and enable**.

### Check isolation and recovery

| Test | Expected evidence |
| --- | --- |
| Start sharing on A. Keep **Auto-approve reconnects this session** checked and approve the VPN. Connect B and load the same IPv4 check in X and Y. | In **Settings → Per-app VPN**, A indicates automatic reapproval and B shows both routes ready. Tap **Show route performance** during traffic and check that counters refresh. X reports V and Y reports D. |
| Keep making fresh requests from both apps. Disconnect only A’s external VPN. Leave WGNI running. | B’s VPN route becomes blocked. X’s new requests fail. Y continues to report D on the same Wi-Fi Aware link. A keeps the ordinary relay active. |
| Restore the same VPN without reopening WGNI on A. Use a new connection in X. | Once IPv4 coverage and the available owner information match, A logs automatic reapproval and repeats its socket checks. X reports the current V and Y still reports D. |
| Change the VPN’s IPv4 coverage on A while sharing. Restore the original coverage. | Different coverage requires manual approval or restoration of the matching VPN. If A still has automatic consent, WGNI rechecks the restored match. |
| Disconnect B and stop sharing on A. Start a new session, clearing the checkbox only in A’s confirmation dialog. Reconnect B. Disconnect and restore A’s external VPN. | X stays blocked while Y reports D. In **Settings → Per-app VPN → Approve current VPN** on A, cancel once and verify X stays blocked. Approve the VPN and confirm a fresh request from X reports V. |
| Stop both ends and start sharing on A again. | The confirmation checkbox starts checked again. A one-session override leaves the saved default intact. |
| During an active fixed Wi-Fi Aware session with X selected, start a long TCP download in a third, unselected app. Change the selection to Y on B and tap **Save changes**. | The third app can continue the download on its existing connection. X reports D and Y reports V on new sockets. B keeps its WGNI VPN and A keeps the same sharing session. |
| Update the selected browser in place with the same signing identity and UID. Separately, remove it while connected. | B retains its WGNI VPN. After a matching update B requests fresh routes. After removal B pauses until the list is reviewed or the user explicitly turns off per-app routing. |
| On B, confirm **Turn off per-app VPN**. Edit the inactive list to select X and tap **Save list only**. Then tap **Turn on per-app VPN**. | Both browsers report D while off. Saving the inactive list does not interrupt traffic. After enabling, X reports V and Y reports D. |
| Start ordinary fixed Wi-Fi Aware sharing with A’s permission disabled and B’s feature off. Enable the saved list on B. | B pauses forwarding and offers **Retry VPN request** under **Settings → Per-app VPN → B · Receiver**. Neither browser can start a new request. Confirming **Turn off per-app VPN** restores D for both and preserves the list. |
| Keep A’s mobile data active and start a new session without an external VPN. Connect B, then restore the VPN on A. | A’s initial prompt has no automatic reapproval checkbox. Selected apps stay blocked until A approves the VPN manually. After approval, disconnect and restore the VPN again. A must approve again in this session. |
| Start another session with permission for per-app requests disabled on A and B’s selection still enabled. Also test Auto on A. | B cannot establish the requested routes. No automatic downgrade to ordinary forwarding occurs. |

Repeat with [fixed Bluetooth and Auto](bluetooth-test.md#long-range-and-auto-per-app-vpn). Include a switch during VPN loss and a loss during refresh. If a routed Auto attempt times out, keep the TUN, explicitly retry in the same sharing window and check that a different window is rejected.

Repeat the split test with [app control](#7-test-timed-sharing) on A. Start a timer, disconnect only A’s external VPN, then change and cancel the countdown. Check that X stays blocked, Y can still reach D and B keeps its WGNI VPN. Restore A’s VPN and verify X reaches V again. Start a new countdown and switch wireless methods in Auto. Confirm the deadline stays in effect and the relay exits at expiry. Stop making test requests when B’s WGNI VPN closes.

Record request start and finish times and compare the logs on both devices. A selected app reporting D during a confirmed block is a failure. If both apps stall, check for relay, mobile data or wireless loss before judging isolation. A cached page, an in-flight reply, a peer heartbeat or **Check internet** alone cannot prove the exit. Use new sockets after recovery, especially for UDP.

**Scope.** These HTTPS checks cover only the requests observed. To check UDP or look for packets that left without a reply, compare request identifiers and source addresses in logs on an authorized test endpoint. System DNS can use the ordinary route. Android can hide the VPN owner, so another VPN with matching IPv4 coverage may be approved automatically. WGNI cannot detect a server or account change inside the same VPN app. Stopping B’s WGNI VPN ends its protection.

After testing, disconnect B and stop sharing on A. Restore the original per-app VPN settings on both phones, including A’s default for reapproval. Restore the original external VPN and browser settings.

### Edit the VPN list during a transfer

Start a download in X and select both X and Y for the VPN. Leave a third app on Direct. While X is receiving data, remove Y, save, then add Y again. Repeat the edit several times. Verify X keeps receiving data and can open new VPN connections, the third app stays on Direct and B keeps the same WGNI session. Test fresh requests from Y against each expected exit. Its original TCP connection can close and an old UDP port must never cross exits. Check A’s socket count and `LIMIT` and compare B’s DNS warnings with any actual unanswered requests. Repeat with separation off and on.

### DNS under sustained VPN use

With a test resolver you control, send at least 128 sequential UDP/53 queries from X in under two minutes. Open a fresh source port per query and wait for the matching reply. Verify the VPN exit at the resolver and compare A’s `LIMIT` before and after. Repeat with separation on and off. With a responsive resolver, expect replies beyond query 64 and no new socket-limit drops. System DNS can follow a different owner, so browser navigation alone cannot verify this case.

If B shows **DNS response delayed**, check A’s VPN status and the next event in both connection logs. The eight-second warning keeps the session open. A VPN block, peer timeout or wireless disconnect is a separate event.

### Optional WGNI Relay on A

On A, install [WGNI Aware 0.7.1 (build 42) and WGNI Relay 1.0 (build 9)](per-app-vpn.md#optional-wgni-relay-on-a). Reuse X, Y, V and D from the split test above. Keep mobile data as A’s uplink. Use non-sensitive test transfers within your data allowance.

1. With separation **off**, record the mobile data counters on A for WGNI Aware, WGNI Relay, Termux and the external VPN. Download a known-size file over a fresh connection in X. Record elapsed time, public exit and counter changes after Android refreshes its statistics.
2. Stop sharing. In **Settings → Per-app VPN → A · Provider**, check the Relay build and tap **Open WGNI Relay**. Verify that Relay recognizes Aware and shows **Idle**, then tap **Open WGNI Aware**. Turn separation **on**. Include both WGNI apps in the VPN and exclude Termux. Repeat the transfer in X. Verify **Connected**, elapsed time and a new entry in Relay’s **Connection log**. Look for the increase to move from WGNI Aware to WGNI Relay. Compare Y separately with the same file. Expect V for X and D for Y, with Y using Termux. Record device model, Android build, VPN app, timings and actual counter deltas. Tunnel overhead, diagnostic checks and reporting delays can affect totals.
3. Disable automatic reapproval for the session. Force-stop WGNI Relay during a transfer. Verify that new requests in X fail and Y keeps D. Restore the companion and reapprove on A. Verify fresh TCP and UDP requests. Repeat with WGNI Relay excluded from the VPN while WGNI Aware is included. X must stay blocked.
4. Remove the companion with separation enabled. Check that the choice persists and no internal relay takes over. Turn separation off explicitly while idle and repeat the original split test. Then reinstall the matching companion, enable separation and repeat with Bluetooth Classic, LE Long Range and a wireless switch.

To compare performance with separation on and off, keep the endpoint, file, radio, mobile signal and number of trials consistent. Record different VPN servers or protocols as additional variables. Compare setup steps, first connection time, throughput, recovery time and failed requests as well as the data counters.
