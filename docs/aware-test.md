# WGNI Aware 0.6.2 · Device test checklist

Sections 1–11 cover the published release. For this branch, see [section 12](#12-test-unreleased-transfer-changes) and the [LR8 startup checks](#lr8).

**A** shares internet access. **B** receives it. **C** is a third device used only to scan for Wi-Fi networks. Install the same [0.6.2 APK](https://github.com/gys0821/wireless_gnirehtet/releases/tag/v0.6.2) (version code 16) on A and B. For comparison, test the [0.6.1 base build](https://github.com/gys0821/wireless_gnirehtet/tree/87e113e122270b458ee792d9b67fa60cccf1f7d8) on the same phones before upgrading or use separate application IDs. Record the version and commit for each run.

For sections 1–9, select **Wi-Fi Aware** on both devices and [save the same fixed code](../README.md#fixed-code). If a comparison build has a code selector, choose **Fixed code**. For sections 1–6, leave **Use --timer relay** off and run the regular relay. See [section 8](#8-check-buttons-settings-and-language) for the interface and [section 9](#9-check-the-connection-log) for the connection log. For Bluetooth, see the [Classic checks](#10-test-classic-discovery-and-switching), [LE Long Range tests](#11-compare-le-long-range-downloads-and-uploads) and [receiver selection and switching](bluetooth-test.md).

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

1. Install the same 0.6.2 APK on both devices and save the same fixed code. Run just one relay in Termux on A. Tap **Allow connections** on A and **Connect** on B. Approve the VPN if prompted.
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
| `B · DNS_CONFIG` | B cannot use the saved DNS addresses. Open **DNS settings**, correct the addresses or select **Default**, then save. |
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

- [ ] Before connecting, open **Settings → DNS settings** in either role. The selection applies to this device when it acts as B. Confirm that only B has the main-screen DNS shortcut. On a fresh install B should list only `8.8.8.8`. Connect and open a new HTTPS page.
- [ ] Disconnect B, select **Cloudflare** and save. Reopen the app and reconnect with the existing fixed code. Verify that the saved DNS choice persists and that editing is disabled while connected.
- [ ] Choose **Custom**. Test one IPv4 address, then two. Enter `001.001.001.001` for **DNS 1** and `1.1.1.1` for **DNS 2**. Verify that only one copy of `1.1.1.1` is saved.
- [ ] Check that the app rejects a blank **DNS 1**, octets above 255, `10.0.0.2`, `10.0.2.2`, loopback and link-local addresses, IPv6, hostnames and addresses with a port.
- [ ] With both devices on 0.6.2, test private and carrier-grade NAT (CGNAT) DNS addresses separately on B. Use test servers reachable from A’s relay. Verify that the servers receive queries from B without another prompt on A. If A’s relay can reach an internal test server through a VPN while WGNI still uses mobile data as its default network, also check HTTPS access from B.
- [ ] If you manage a test DNS server, save only its address. Pause replies on UDP port 53 and send a query from B. After about eight seconds, B should show **Connected · DNS response delayed** and stay connected. In **Diagnostics**, check the slow query count. Restore replies. Allow 30 seconds for unanswered queries to expire, then make a new query. Verify that a matching answer clears the warning.
- [ ] With a controlled resolver, return `SERVFAIL` for a test query. Check for an increase in DNS errors and a last error of RCODE 2. Return `NXDOMAIN` for a different test name. Verify that this negative answer does not increase the error count.
- [ ] Restore **Default** on B and reconnect. If the app reports a DNS configuration error, save a valid address and try again. A successful HTTPS request alone cannot identify which resolver handled the query.

## 6. Test idle connections and automatic recovery

Install 0.6.2 on both devices and connect with a fixed code. Open a fresh HTTPS page on B before and after each test. For any failure, record the time, messages on both devices, screen and power-saving states, and any displayed frequency and retry count. Record whether the connection stayed up or recovered after a break.

- [ ] Leave the devices side by side for 10 minutes without downloads or streaming. In **Diagnostics**, check that the peer response age resets as frames arrive. Then leave both screens off for at least 30 minutes. Wake the devices and check internet access without reconnecting manually. On B, check **Diagnostics** for automatic recoveries and **Log** for warnings during the interval.
- [ ] Take B out of range. Verify that B shows **Reconnecting** and the VPN icon. After more than two minutes, return to range and verify that B reconnects automatically with the same DNS settings. On B, turn Wi-Fi off briefly and back on to test recovery again.
- [ ] With no VPN on A, turn off mobile data. Check **Waiting for mobile data or VPN** and the default network in A’s log. Restore mobile data and verify recovery after Android validates LTE or 5G. Repeat using a VPN over Wi-Fi on A. Disconnect the VPN, confirm that sharing pauses on plain Wi-Fi, then reconnect the VPN and check the route from B.
- [ ] Press **Ctrl+C** in Termux on A. Leave **Allow connections** enabled. Run the installed `relay.sh` once and check that the connection recovers.
- [ ] During recovery, tap **Disconnect** on B. The VPN icon should disappear and B should stay disconnected when back in range. Reconnect and repeat by revoking WGNI’s VPN permission in B’s Android settings.
- [ ] While connected, tap **Stop allowing** on A and check that B disconnects when it receives the signal. Reconnect, move B out of range and stop allowing connections on A. Allow connections again with the same code. When B returns, it should detect the new session and stop recovery. Tap **Connect** on B to join the new session.
- [ ] Attempt the first connection on B before A allows connections. Verify that B times out after two minutes with no VPN left running.
- [ ] If a device running 0.4.1 is available, pair it with a device running 0.6.2 and test both role assignments with **Fixed code** selected on 0.4.1. HTTPS should work. Automatic recovery should stay disabled.

## 7. Test timed sharing

On A, stop the regular relay and follow the [sharing timer instructions](../README.md#sharing-timer). Keep both the PIN and the fixed code out of test notes.

- [ ] Verify that only **A · Provider** offers the timer. With the timer enabled, a blank or invalid duration, a wrong PIN or a missing relay must prevent sharing.
- [ ] Choose an 8-digit PIN starting with zero. Reopen the app and restart the script. Check that the saved PIN works with the input blank. Use `--set-pin` to change it. Verify that the previous PIN fails and the new one works. Forget the PIN in the app and confirm that the fixed code remains.
- [ ] In Termux run `bash "$HOME/wgni-0.6.2/relay.sh" --timer` or substitute your installed relay folder. In WGNI enable **Use --timer relay** and turn off **Sharing timer**. Connect B, enter one minute on A and tap **Start timer**. Enter three minutes and tap **Apply new time**. Verify that B can still open a new page after the first deadline. Shorten it to one minute and check the new countdown.
- [ ] Before expiry, tap **Turn off timer**. Check that the countdown disappears from the app and notification. Wait past the last deadline. Verify that B is still connected and the same relay is running. Restart the timer and verify automatic shutdown.
- [ ] On Android 12 or later, deny **Alarms & reminders** access and verify that timed sharing stays off. Grant access, return and tap **Allow connections** again.
- [ ] Set one minute, lock A and leave B disconnected. After expiry, verify that A has stopped waiting, the notification is gone, Termux shows the prompt and B cannot connect.
- [ ] Set three minutes. Connect B, disconnect it, then reconnect it. Check that A’s countdown keeps running. Lock A and confirm that sharing still ends at the original deadline. Check that B receives the stop signal and closes its VPN.
- [ ] Repeat with mobile data off on A during expiry. Restore data and check that A stays idle. If B missed the stop signal, tap **Disconnect** on B.
- [ ] Tap **Stop allowing** in A’s notification before expiry. Verify that the timed relay exits and an unrelated Termux session stays open. Start a new timed session and check that the previous deadline cannot stop it.
- [ ] Press **Ctrl+C** in the timed Termux session. Verify that A stops allowing connections. Start another timed session, force-stop WGNI on A and verify that the relay exits.

## 8. Check buttons, settings and language

Test on Android 11 or 12 and on Android 13 or later if available. Record the screen size, orientation and Android font size alongside any display issue.

- [ ] Tap **A · Provider** and **B · Receiver** in turn. Only the current role should look selected. Confirm that the primary action and relevant fields change with the role and that there is no code type selector. Close and reopen the app to check the saved role. Verify that each role uses its own saved code.
- [ ] For an in-place update, use builds with the same application ID and signing key. Verify that existing fixed codes still work and that a role without a code requires setup before connecting. Check that **Bluetooth · App connectivity** retains saved choices, including the older setting shared by both roles. On B, verify that an unsupported previous selection becomes **Off**. A [preview APK](../README.md#build) with a different application ID should start with separate settings.
- [ ] Tap **Settings** on the main screen. Under [Language](../README.md#language-settings), select **English**, **Simplified Chinese** and **Korean** in turn. For each language, return to the main screen and reopen Settings. Check labels, fixed-code dialogs, the DNS editor and timer controls. Relaunch and verify that the selected language persists.
- [ ] Select **System default**. Change the device language to another supported language and reopen WGNI. Check that WGNI follows the system. Restore the original device language. Choose different app languages on A and B, then connect.
- [ ] While connected, check that the status panel shows the role, the selection buttons are hidden and DNS editing is disabled. Change the language in Settings and return to the main screen. Verify that the connection and any countdown continue, and that the stop button still works. After disconnecting, confirm that the saved fixed code and DNS choice remain available.
- [ ] On a device that allows screenshots, capture the main screen and the transport, fixed code, DNS and Classic device dialogs using test values. Check that masked fields stay masked. Keep codes and device addresses out of shared screenshots.
- [ ] Check both light and dark themes. Confirm that the countdown appears above the elapsed connection time and that the stop button stays visible while you scroll.
- [ ] Repeat in landscape and with large text. Open the keyboard in the code and timer fields. Check that labels remain readable, buttons do not overlap and every action is reachable by scrolling. With TalkBack on, check the names and selected states of the role and language buttons.

## 9. Check the connection log

- [ ] On a fresh install, verify the main screen shows **Log**, **Diagnostics** and **Settings** in that order. Open each directly. The log should be empty and diagnostics should report no active session. Allow fixed-code connections on A, then reopen the log on A while B connects and disconnects. Confirm that new events appear at the top without reopening the screen.
- [ ] While connected, open **Diagnostics** on both devices and transfer a file on B. Check that the totals increase, the age of the last data received updates and the frequency appears when Android reports it. Return to the main screen and verify that the elapsed time and any countdown remain visible without the detailed readings.
- [ ] Compare [both logs](../README.md#connection-log) after an initial connection, a recovery and a timer change. Check local times, roles and connection methods. Within one device, retries should keep the same session number and a new session should get a new number. Compare the two devices by time.
- [ ] Stop the regular relay during an active transfer. On A, check **Diagnostics** for the most recent issue and suggested checks. In **Log**, tap the event and compare the snapshot, fault identifier and any system error with section 3. After recovery, confirm the old event still shows the original readings.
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
- [ ] **Saved devices.** After connecting over Classic with a fixed code, disconnect both devices. In **Saved A devices** on B, give the provider an alias, add another trusted address and reselect the original device. Restart the app and check the selection and alias. On A, enable **Start without visibility (saved B)** in Auto. Check that B can connect directly. Make A visible again and repeat with **Connect to saved device** off. Verify that B searches instead. Delete one entry, change B’s fixed code and check that the whole list clears.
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

Use two phones that support LE Coded and extended advertising. Keep A in the same spot on cellular data with the regular relay. Disable B’s mobile data and disconnect it from Wi-Fi networks. For the range tests, turn off automatic switching on B and set **Bluetooth · App connectivity → B · Receiver** to **Off**. Use a trusted HTTPS test server over TCP with a non-sensitive file. Disable caching and use the same file, server and test duration across runs. These transfers use A’s data allowance.

- [ ] **Single method.** Select **Bluetooth LE Long Range** on both devices. Start close together. Confirm LE L2CAP CoC and B’s bidirectional LE Coded check in **Diagnostics**.
- [ ] **Measure separately.** Download on B for at least 30 seconds, pause, then upload for at least 30 seconds. Check completed files against their original hashes where supported. Record useful bytes divided by elapsed seconds for each direction. B’s received and sent counters should rise respectively. Allow for protocol overhead and background traffic.
- [ ] **Range during a transfer.** Move only B farther away in measured steps, keeping its orientation constant. At each point, record distance, obstacles, B’s RSSI when available, throughput in each direction, stalls and disconnects. Bring B back along the same path. On 0.6.2, check for S=8 requests even at close range. Record any warning about limited LE adjustments. The 0.6.1 base build may request S=2 near A.
- [ ] **Discovery at a distance.** End sharing and start a new session at each marked distance. Time the interval from tapping **Connect** on B until both phones show **Connected**. Record failed attempts too. Open a fresh HTTPS page to check forwarding. A link established close by may keep working beyond the distance where a new connection succeeds.
- [ ] **Intermittent setup.** At the last position where discovery works, briefly move B farther away as setup begins, then return. If B repeats discovery after a temporary error, check that the two-minute setup timer still runs from the first tap. Compare the first failure and any scan, GATT or PHY error numbers in both logs. Cancel during a retry and verify that B stays disconnected.
- [ ] **Slow downloads.** At a weak but usable position, open a small HTTPS page while downloading a large file. Return closer to A. Check the file hash on completion, A’s TCP split count and any `WRITE_STALL`, `PEER_SLOW` or `HEARTBEAT` events. A write delay alone does not indicate a radio disconnect.
- [ ] **Recovery.** After connecting with a fixed code, move B out of range until the link drops. Keep A sharing. Bring B back and time how long it takes to load a fresh page. Check that the VPN stays open and record the initial fault on both devices. Scan limits can delay a retry. Verify that **Disconnect** stops retries.
- [ ] **Auto.** Restart A with **Auto · B chooses**. Repeat with B choosing Long Range initially, then with B switching from Wi-Fi Aware or Classic. Start each timed transfer after the switch completes. Check the VPN and compare both phones’ diagnostics and history.

Run each case three times per build. Compare connection success counts, time to connect, time to resume traffic and median download and upload rates at the same distances. Near the range limit, also compare disconnects over equal observation periods. Android reports the PHY but cannot verify S=8. The phones, obstacles, interference and A’s internet connection can all affect the results. No minimum range is guaranteed.

## 12. Test unreleased transfer changes

Compare the signed 0.6.2 release with a [preview build](../README.md#build) of this branch. Keep the existing Termux relay and stop the other WGNI app before each run. Record the commit, models, Android versions, distance and screen state. Use the same server, files and internet connection on A. Disable competing internet connections on B. Use non-sensitive test traffic and account for mobile data charges.

### Traffic under load

- [ ] Run downloads, uploads and simultaneous transfers separately on each supported method. Alternate builds between runs. For a longer comparison, run each case three times for ten minutes. Check hashes and useful bytes per second. Count failures, timeouts and disconnects along with successful runs.
- [ ] On Bluetooth, open small uncached HTTPS requests on a separate TCP connection during the bulk transfer. Compare first-byte latency, failed requests and the number of DNS requests taking eight seconds or more. With 100 requests per case, report the 95th percentile alongside the failure count. Use a client that allows you to disable HTTP/3 and automatic retries.
- [ ] Compare [transfer diagnostics](how-it-works.md#reading-transfer-diagnostics) on both devices. Record queue size, target, peak, bytes being sent and local ACK delays. Separate the wait for queue space from time spent in the queue and the local write itself. An ACK can still be waiting behind data the sender has yet to read. A shorter queue is useful only if latency or delivery improves without excessive throughput loss.
- [ ] On Classic, move B to a weaker but usable position during a large download and bring it back. Look for a reduced queue target and later recovery. If A splits large TCP packets, verify file contents and compare small request delays. Segmentation requires repeated slow writes. A fast run may never trigger it.
- [ ] On Long Range, run separate uploads and downloads together. Compare prioritized ACKs and local P95 and P99 delays. Verify that other traffic continues and duplicate ACKs cause no corruption. Classic may advance one independent ACK between verified segments. Check both same-flow order and ACK delays.
- [ ] On all methods, compare TCP refusals on B with recovered packets and final drops. A transfer with zero refusals provides no evidence for the retry policy. Check A’s relay write time separately from the peer write time. Leave the connection idle for a minute and verify that an old queue peak or VPN delivery age alone triggers no stall alert.

### Switching and recovery

- [ ] Use **Auto · B chooses** on A with both phones running the branch. On B, keep one TCP stream open to a test server that records whether it accepted a new connection. Disable automatic reconnect and send numbered messages before, during and after the switch. With the original link working, select **Switch connection method** on B. Verify the [live handover](how-it-works.md#keeping-a-live-relay-connection) indication on both devices, one server connection, and messages received exactly once in order. Verify separately that a fresh HTTPS request works.
- [ ] Switch back using the same stream. Repeat with two matching DNS requests pending on Long Range and verify both ports receive one matching reply. Then cancel another switch during discovery. Check that the original link resumes traffic and late callbacks cannot replace it. Repeat under load and record whether WGNI reused the relay, opened a fresh client or stayed on the original route. Keep a sharing timer running for one trial and check its original deadline.
- [ ] Repeat with one 0.6.2 peer in each role. Check that connections and switches still work without the relay reuse indication. Also repeat after turning off the original radio on B with automatic switching enabled. Measure time to the first successful new request separately from whether the old stream survives.
- [ ] For Wi-Fi Aware, repeat setup near the edge of usable range and record setup successes, missed replies and time to first HTTPS response. Cancel during discovery and verify that a late message cannot reopen the connection. Use the automated tests below to isolate a lost request or reply from other radio failures.

For deterministic checks, run `./gradlew :aware:testDebugUnitTest` at the repository root. `AwareTest` exercises the one- and three-second discovery retries and the five-second reply deadline. `TransferSessionTest` and `CodedTunRetryTest` inject temporary VPN refusals. `ClassicBatcherFlowTest` and `CodedSenderTest` hold the writer to exercise queue pressure and packet order. `LiveHandoverTest` checks relay reuse, cancellation, delayed route callbacks and older tokens. `DnsHandoverTest` covers pending DNS replies during a move. These tests use simulated devices or local streams. The radio measurements above still require two phones.


<a id="lr7"></a>
<a id="lr8"></a>
## Wi-Fi Aware startup, throughput and fallback

1. Compare main with its original relay, LR7 with its relay, and LR8 with its relay. Install the matching APK on both phones and enter the same fixed code. Stop the previous relay and run only one on A. Use separate folders under Termux home. Use `bash relay.sh` for the original or `bash relay.sh --stats` with Python for LR7 and LR8. Select **Wi-Fi Aware** explicitly on both phones. Keep position, frequency, provider connection, DNS, VPN policy and server constant.
2. On B, install Python in Termux, unpack the test kit in a separate folder, and open that folder. Use a direct HTTPS URL for a file you control with a known size and SHA-256. The server must return 200 with Content-Length and no transfer or content encoding. Set URL and SHA256 to the file URL and expected digest. Verify that B's VPN carries Termux traffic by checking the IP counters. Do not start a relay on B.

```sh
python3 measure_download.py "$URL" --sha256 "$SHA256"
python3 measure_download.py "$URL" --sha256 "$SHA256" --streams 4
```

3. Each stream downloads a full copy. The second run uses four times the data. The tool prints verified payload bytes, wall time including setup, decimal Mbps and one file digest. It discards the bytes after hashing. It rejects empty, short, encoded, redirected or mismatched responses. A reference digest also catches identical error pages. Repeat each case three times and compare medians. Save first visits and warm transfers separately. Check TUN refusals, recoveries, final drops and data writes per direction.
4. On LR8, check A's [diagnostics](how-it-works.md#reading-transfer-diagnostics) for the startup request. After a download, allow 30 seconds for a change in [`AwareStats starts`](../upstream/README.md#inspecting-relay-counters-on-a) on A. Record ordinary-address fallback separately. Try the LR8 app with the old relay and the LR7 app with the LR8 relay. Both should connect without the new acceleration.
5. Compare 16, 48 and 256 KiB files and a 1 MiB file. Start a fresh session for each first transfer. On B, record the five setup times separately from the first payload. Exclude previous failed discovery attempts when checking the sum. B's first TCP payload may come from background traffic or a TLS handshake. The 16, 128 and 256 KiB times begin at that first payload and cover the whole path once. Repeat a request after 320 ms and after two idle seconds. Use separate request timings for these repeats and look for `clean_idle` and another `starts` increment on A.
6. Restart A in **Auto · B chooses** and let B select Wi-Fi Aware. During a download, switch to Bluetooth and back. Record the retained relay ID, drain time and Bluetooth backlog where available. Repeat with Classic and LE Coded using a smaller file and the [range checks](#11-compare-le-long-range-downloads-and-uploads). Verify file hashes, stalled flows, DNS delays and disconnects. The `starts` count should stay unchanged during Auto and Bluetooth trials. A high-speed backlog can still take time to drain.
