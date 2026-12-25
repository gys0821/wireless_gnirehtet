# WGNI Aware 0.6.2 · How it works

[Setup](../README.md) · [DNS](#dns-server-selection-and-response-checks) · [Reconnection](#standby-and-reconnection) · [Sharing timer](#sharing-timer) · [Diagnostics](#connection-log) · [Source](#source)

The main guide describes the published 0.6.2 APK. See [unreleased transfer changes](#unreleased-transfer-changes) for this branch’s discovery retries, live handover, queue handling and additional diagnostics.

See the [v0.6.0 release guide](https://github.com/gys0821/wireless_gnirehtet/blob/v0.6.0/docs/how-it-works.md) for the previous Classic search and batching behavior and adaptive LE coding.

**When B opens a web page, the Termux relay on A connects to the web server.** The selected wireless link carries packets between the devices. Android routes the outbound sockets according to the network settings for Termux. The diagram shows Wi-Fi Aware, the initial method on B. [Bluetooth setup](#bluetooth-setup) changes how A and B establish the stream before exchanging the session ID.

```mermaid
sequenceDiagram
    participant B as B · WGNI
    participant A as A · WGNI
    participant R as A · Termux
    participant S as Web server
    Note over B,A: Wi-Fi Aware discovery
    B->>A: Request (01 01)
    A-->>B: Ready (02 01)
    Note over B,A: Encrypted Wi-Fi Aware data path
    B->>A: TCP 31417 · Link-local IPv6
    A-->>B: Protocol marker and session ID
    B->>A: Accept session
    A->>R: TCP 127.0.0.1:31416
    R-->>A: 4-byte client ID
    A-->>B: 4-byte client ID
    Note over B: Android VPN / TUN
    B->>A: IPv4 packets over TCP
    A->>R: Filtered IPv4 packets
    R->>S: TCP 443 · Termux network route
    S-->>R: HTTPS response data
    R-->>A: Reconstructed IPv4 packets
    A-->>B: IPv4 packets to TUN
    opt Idle link
        B->>A: PING
        A-->>B: PONG
    end
```

The diagram assumes both devices run the **0.6.2 APK** (version code 16). WGNI [checks idle connections](#idle-link-checks) and [automatically retries](#standby-and-reconnection) after an unexpected disconnection. The [sharing timer](#sharing-timer) adds a local control connection on A. B’s [DNS settings](#dns-server-selection-and-response-checks) still apply.

Open [**Settings → Language**](../README.md#language-settings) to choose **System default**, English, Simplified Chinese or Korean. Android 13 and later sync this choice with the system’s per-app language settings. On Android 11 and 12, WGNI saves it locally. A and B can use different languages. The **Receiver DNS** section on the same screen lets you configure DNS for the next VPN connection on B.

WGNI Aware 0.6.2 uses only the **fixed code** introduced in 0.3.0. If the other device offers a choice, select **Fixed code** on it. Once both devices save a code, A can accept future sessions without generating another one. Tap **Allow connections** on A before B can join. [Fixed code setup](../README.md#fixed-code) · [Standby and reconnection](#standby-and-reconnection)

## 1. How the devices find each other

On A, tap **Allow connections**. WGNI accepts its Android default network if it is validated cellular data or a VPN with `NET_CAPABILITY_INTERNET`. WGNI accepts this VPN capability even when Android has not validated internet access. Wi-Fi alone is unsupported.

**Split tunneling on A.** Android can route WGNI and Termux differently. To share a VPN, include both apps and check the intended destination from B. B can reach private services accessible to the relay. If the VPN disconnects and mobile data becomes the default, sharing may continue outside the VPN.

When you tap **Connect** on B, the app requests Android VPN consent if needed. B creates the VPN interface only after the relay responds.

Each device reads the 16-character code saved for its current role. Wi-Fi Aware uses this code for two purposes.

- **Discovery.** Each device hashes the prefix `wgni-fixed-v1/` followed by the code with SHA-256. Each device takes the first 12 bytes of the hash, encodes them as 24 hexadecimal characters and adds the prefix `wgni-`. A answers discovery requests for this service name. B actively searches for it. A mistyped code will usually cause discovery to time out.
- **Link encryption.** Both devices remove spaces and convert letters to uppercase before supplying the code as the Wi-Fi Aware passphrase. The app keeps the code out of discovery messages. Share it only with the intended peer, since anyone holding it can attempt to connect.

Fixed codes are encrypted separately for each role using AES-GCM with an Android Keystore key. Provider and receiver codes go into separate files excluded from backups. Reusing the code also reuses the discovery name. Choose a randomly generated code. Access relies on knowing the code, without a device identity check. If it leaks, stop allowing connections on A and change the code.

A advertises its protocol version in the discovery service information. With 0.4.2 or later on both devices, B sends `01 01`. A registers its request for the responder side of the data path with Android and replies with `02 01`. Only then does B request its side. A pair that includes an older version uses the original one-byte request `01` and reply `02`. All values are hexadecimal.

**Why you can skip the Wi-Fi list.** The devices communicate directly over Wi-Fi Aware. WGNI never creates an access point, broadcasts an SSID or falls back to a hotspot if discovery fails. Wi-Fi Aware discovery signals can still be detected.

## 2. From the wireless link to the relay

For Wi-Fi Aware, Android supplies link-local IPv6 addresses and identifies the network interface for the data path. These addresses are used only between the two devices. Android selects the frequency band. On Android 13 and later, **Diagnostics** shows the frequency when Android reports channel information.

1. WGNI on A accepts one TCP connection on port `31417` of its Wi-Fi Aware address. It checks that the connecting address matches the peer reported by Android.
2. B calls `Network.bindSocket()` to bind the socket to Wi-Fi Aware, then `VpnService.protect()` to keep the tunnel socket outside the VPN. It then connects to A. Since 0.2.1, WGNI **initializes the socket before requesting protection**. This fixes a failure in 0.2.0 that could disconnect B just after code entry.
3. With 0.4.2 or later on both devices, A sends a protocol marker and an **8-byte session ID** over the encrypted link. During automatic recovery, B accepts only the ID from its previous connection. A waits for B’s acceptance before proceeding. This step is skipped with older peers.
4. A connects to the gnirehtet relay running in Termux on the same device at `127.0.0.1:31416`. The relay sends a **4-byte client ID**. A forwards it to B. The relay assigns this number independently of the pairing code and session ID.
5. After reading all four bytes, B opens **TUN**, Android’s virtual network interface. During recovery it reuses the existing interface. WGNI reads outbound IP packets from TUN and writes returning packets to it.

A displays **Connected** after sending the client ID and, with WG03, receiving B’s readiness confirmation. B displays it when TUN is ready. Neither step tests access to a remote server. To check internet access, disable B’s mobile data and other internet connections, then open a fresh HTTPS page on B. See the [device test checklist](aware-test.md) for more checks.

### Receiver selection and switching

Set A to **Auto · B chooses**. Manual selection on A continues to use WG01 and older Wi-Fi Aware peers can still use the original unframed session. B also understands WG02 providers and their older request and reply controls. Direct switching requires WG03 on both devices.

1. A accepts initial discovery using the shared code. Each candidate gets an independent 32-byte token. The first four bytes identify support for assisted search (ASCII `WGP1`). The remaining 28 bytes are cryptographically random. Over the encrypted connection A sends the WG03 marker, the 8-byte sharing window, a method bitmask (Aware 1, Classic 2, LE Coded 4) and that candidate’s token. B acknowledges with byte 1. Only one authenticated candidate can claim the initial relay. Only that candidate’s token can be used for handovers.
2. A opens standby listeners for the other permitted radios. Each method uses a distinct credential derived from the token with HMAC-SHA256 over `WG03/standby/<method>`, encoded as unpadded URL-safe Base64. The token stays in memory. The discovery identifiers omit the token, window and sharing code.
3. When B chooses a method, B starts discovery on that radio. Byte 7 on the old link is an optional request to increase standby activity. It has no reply and carries no method selection. Even if byte 7 is lost or blocked, the authenticated connection on the selected radio serves as the actual request. B checks the window and token before accepting the new path. A refuses legacy discovery on standby listeners.
4. With a probe-capable token B also tries each other mutually available, permitted standby method once. If the original link drops during selection, it can join the search too. Each probe uses the encrypted standby credential for its own method. After checking the pinned window and token, B sends byte 8 and the target bit in place of the window ACK. A replies with byte 9, refreshes standby and reopens the helper. A probe never claims a relay or a TUN. Older WG03 tokens keep the ordinary selection and boost behavior.
5. During negotiation, the original relay can carry traffic. A creates a new relay client after authenticating the candidate. B waits for its relay ID, updates the VPN route and attaches the existing TUN to the new packet pump. It sends READY (byte 2) before sending packets. A promotes only a candidate that completed this step. The same Termux process and timer remain active. A new relay client can interrupt existing TCP flows.

**Cancellation and scan limits.** B can cancel until the main thread accepts the new VPN route. The service closes the candidate, its helpers and pending retries, then keeps the existing connection or resumes recovery on its original method. Late callbacks cannot replace a newer selection. On a WG02 peer, an ACK already in flight can require reconnecting on the original method with the negotiated rollback secret.

Helper attempts time out after 28 seconds or end when the selection ends. If both Bluetooth modes need discovery, the selected mode has a three-second head start. The other Bluetooth search stops when socket setup starts. B shares its LE scan budget across Long Range discovery, fixed-code recovery, switches and Bluetooth helpers. B limits scan starts to five in 30.5 seconds and defers optional helpers sooner to reserve slots for the selected method. If Android reports that B is scanning too often during Long Range setup, B waits 30.5 seconds before scanning again.

**Standby cost.** Wi-Fi Aware uses solicited publishing. Classic keeps its RFCOMM listener open and can advertise and scan over BLE at reduced power. A starts an outgoing Classic search only when it receives a matching reverse advertisement. LE Coded requests a 1 s advertising interval during low-power standby and 100 ms during fast standby. A retries failed standby listeners after 30 s or 2 s respectively. Android may briefly suspend advertising to change its parameters.

Each phone checks the current transfer about every five seconds. A blocked write can trigger a warning after ten seconds on LE Coded or five seconds on Wi-Fi Aware and Classic. All methods use the same thresholds for a silent peer (30 seconds) and sustained one-way traffic on B (15 seconds). Degradation shortens retries for failed listeners. On Wi-Fi Aware and Classic it also raises standby activity and B can send a hint every 15 seconds. On an active LE Coded path a warning alone leaves the Classic BLE helper at low power. Manual switching, incoming hints from older peers, authenticated probes and actual loss still enable fast standby. Hints last 30 seconds. Local degradation clears after 20 seconds of healthy observations. Standby changes alone never switch a working link.

**Recovery.** Each device counts up to 90 seconds from local detection of an unexpected disconnection. A keeps the same credentials for available radios, including the previous method. By default B retries the previous method until the user chooses another. A manually requested target has up to 45 seconds for discovery and negotiation within the remaining recovery period. If the old link is healthy, failed discovery leaves it in use. When recovery expires, A returns to normal standby and B resumes normal retries. A deliberate stop, VPN revocation or sharing deadline can end the session earlier.

**Switch automatically on disconnect.** This optional setting on B applies after an authenticated WG03 connection drops. If the original method is usable, B gives it an eight-second head start. If a Long Range retry has already found A, the published 0.6.2 build allows up to 12 seconds from the start of negotiation for the PHY check and socket setup. See [Long Range recovery on this branch](#recovering-a-long-range-path) for the revised timing. A scan without a match gets no extension. B also lets an authentication handshake in progress finish within its deadline.

B tries other methods in order of preference — Wi-Fi Aware, Bluetooth Classic, Bluetooth LE Long Range. It allows up to 35 seconds for the first alternative when another one is usable and up to 45 seconds for the last one. Each candidate must be in A’s offer and available with B’s existing permissions. Classic can use a [saved device](#reusing-a-classic-device). B checks the same sharing window and token as for a manual switch. A manual choice or cancellation takes priority. All attempts share the original 90-second recovery period.

### Bluetooth setup

Bluetooth replaces steps 1 and 2 above. A and B derive service UUIDs using HMAC-SHA256 over method-specific labels with the shared code or the selected method’s standby credential. The initial UUID is observable and repeats when the same fixed code is reused. Choose a randomly generated code and share it only with the intended peer.

#### Classic discovery

At sharing start, A requests up to five minutes of visibility if needed. **Start without visibility (saved B)** skips this request in either Auto or Classic mode. A registers its service UUID with an RFCOMM listener. Visibility can expire while the listener remains open. A can renew it manually. B may also offer temporary visibility when you connect over Classic or explicitly switch to it. Declining B’s prompt leaves ordinary discovery available. Background retries never open visibility prompts.

1. **B searches for A.** B checks existing Android bonds for matching cached service UUIDs. A bond alone does not qualify a device. B waits for other Bluetooth inquiries to finish before requesting its own. It prioritizes service hints, phone or computer class and signal strength. Devices initially reported as LE-only can become candidates if Android subsequently reports Classic support.
2. **The searching phone checks services.** Service Discovery Protocol (SDP) requests are spaced at least 1.5 seconds apart, with up to four outstanding. A request times out after seven seconds. A later exact match for a device queried in the current attempt can still count. If SDP returns stale or incomplete data, a cached current service, a corroborated BLE hint or a previous service returned during a switch can justify trying the current RFCOMM UUID. The credential still has to pass authentication.
3. **A can connect back.** When supported, A advertises a role-specific UUID using ordinary BLE 1M and scans for B’s reverse advertisement. B normally searches for 14 seconds first, with up to five extra seconds for the first inquiry or pending replies. If B is discoverable and can advertise, it opens a reverse RFCOMM listener and announces it over BLE. A can then search for B for up to 24 seconds while keeping its own listener open.
4. **Both directions remain available.** B pauses new inquiries and SDP requests during its 24-second reverse window. A pending or late reply can still trigger a forward dial if it comes from a device B queried in this attempt and contains the exact current service UUID. B keeps its reverse listener and advertisement active while dialing, so A can still connect if B’s dial stalls or fails. B tries one outbound socket at a time, with the existing limit of three attempts. No reply restarts the reverse window. If time remains after the window, B can resume its forward search.

The first connected socket ends the competing attempts. Both sides must still authenticate before sharing traffic. A remains the relay provider and B keeps the VPN in either direction.

If another Bluetooth search has recently used a scan slot, B defers the optional BLE scan. It rechecks the shared scan budget when the wait ends. Classic inquiry and reverse advertising can proceed during the wait. Connecting or cancelling removes the pending scan.

The BLE advertisements carry discovery hints. A scan result alone does not supply a Classic address. WGNI checks Android’s device type and bond information and, on Android 15 or later, the address type. BLE assistance can fail or be unavailable while ordinary Classic discovery still works. The [two-phone checklist](aware-test.md#10-test-classic-discovery-and-switching) covers initial connections, switching and empty search results.

#### Reusing a Classic device

Within a session, a successful Classic connection or authenticated probe lets B try the known peer directly. A failed or stalled direct attempt during a switch can fall back to discovery.

B stores up to 32 provider addresses, optional aliases and timestamps. B automatically saves a provider only after Classic authentication, session checks, relay setup and VPN admission. A probe alone cannot create this record. The user can also add an address by hand. The app encrypts the list with AES-GCM using an Android Keystore key and binds it to B’s fixed code. The file is excluded from backups. Entries expire seven days after addition or the latest successful connection. Changing or deleting B’s fixed code clears the list. Clearing the log leaves it intact.

With **Connect to saved device** enabled, B can try the selected address at the start of a Classic connection or switch when Android is free to connect. The first saved-address attempt gets up to eight seconds to open the socket before falling back to discovery. A saved address cannot bypass authentication or a sharing-window check.

#### Bluetooth LE Long Range

**Discovery.** A advertises its service UUID and dynamic channel number (PSM) using connectable extended advertising. It requests high transmit power and LE Coded on both the primary and secondary advertising channels. In 0.6.2, the initial advertising interval is nominally 100 ms (`INTERVAL_LOW`), compared with 250 ms in v0.6.0. The [standby intervals](#receiver-selection-and-switching) stay the same. More frequent advertisements give B more chances to discover A and can use more power while waiting. When Auto initially offers both Bluetooth methods, A opens RFCOMM immediately and runs the Classic BLE helper at low power for the first eight seconds or until the Coded listener fails. This can delay discovery by Classic peers.

**Connection checks.** Each stage is subject to the remaining setup or recovery time.

1. B checks both advertising PHYs and allows up to 15 seconds per GATT connection attempt. For a timeout or certain transient errors before PHY confirmation, including Android status 147, B retries the same device once after 800 ms without scanning again.
2. B has ten seconds to verify the negotiated transmit and receive PHY. B retries once after 1.5 seconds for a transient read error or after three seconds for a missing response, within the same deadline. When two reads overlap, a late failure from one can still be followed by a valid response from the other. Both directions must report LE Coded.
3. B allows up to ten seconds to open the LE L2CAP connection-oriented channel (CoC). It keeps GATT open and stops the link if Android confirms a different PHY in either direction.

B can restart discovery after transient failures before the socket opens. It reads the channel number from a fresh advertisement. The [scan limits](#receiver-selection-and-switching) still apply. Retries and scan delays count toward the original two-minute initial setup deadline. Authentication and the sharing window checks still apply to every connection.

**Transmit coding.** The [0.6.1 base build](https://github.com/gys0821/wireless_gnirehtet/tree/87e113e122270b458ee792d9b67fa60cccf1f7d8) adjusts its requests between S=2 and S=8. In 0.6.2, both phones request **S=8** regardless of signal strength or traffic. B sets its preference during GATT setup and sends an encrypted S=8 hint when both peers support hints. Once the peer authenticates, acknowledges the sharing window and wins admission, A starts the S=8 request asynchronously before opening the relay. Activation also triggers the request if it has yet to start. A keeps its S=8 preference even when an older B sends no hint or requests S=2. These rules also apply after a switch through Auto.

A uses a GATT server on the existing connection. If Android omits the peer notification, A tries the preference after five seconds and can reapply it when the notification arrives. A can retry a transient registration or preference failure once after five seconds. A blocked registration does not start a second worker. Failure to apply this optional preference does not relax B’s mandatory PHY check.

B can repeat its local S=8 request once after a congestion or generic failure callback. It waits at least five seconds, requires the same verified GATT connection and an active transfer, and skips stalls and outstanding RSSI reads. A successful update, an unsupported request, a connection change or 30 seconds without a suitable opportunity cancels the retry.

**Diagnostics.** A shows the last valid advertising power reported by Android. This value applies to advertisements only. B records the first matching advertisement’s signal and discovery time for each scan attempt. B reads signal strength (RSSI) about every five seconds for display. It skips optional reads while writes have stalled for five seconds or the peer has been silent for 20 seconds. After repeated misses B waits 10, 20 and then 30 seconds between attempts. A valid reading restores the usual cadence. WGNI requests neither high connection priority nor a larger ATT MTU. B can display an ATT MTU reported by Android after PHY confirmation. User traffic runs over CoC, which has separate packet size limits.

Android confirms LE Coded but does not reveal which coding scheme each controller applies. S=8 may trade throughput for range. No distance is guaranteed. [Test both directions and discovery at a distance](aware-test.md#11-compare-le-long-range-downloads-and-uploads).

#### Authentication

Once a Bluetooth socket opens, both peers allow up to 35 seconds for the Long Range handshake and 20 seconds for Classic. These limits also apply in Auto and on standby connections. B allows up to 45 seconds to find and open a Long Range standby path. An earlier session or handover deadline still takes priority.

Both methods use Android socket APIs that allow unpaired devices. WGNI supplies authentication and encryption at the application layer. Each WGB2 greeting carries a 32-byte challenge. Long Range peers that support coding hints start with the six ASCII bytes `WGCOD1`. An optional `WGAWR1` marker starts at byte offset 0 for Classic or 6 for Long Range. The remaining bytes are fresh random data, at least 20 bytes per peer. Each peer verifies the other role’s HMAC-SHA256 proof over both greetings, using the existing `WGB2/<method>/fixed/` prefix. B sends a coding or control link request only when both peers advertised the corresponding support.

WGB2 uses HKDF-SHA256 to derive separate AES-256-GCM keys for each direction. An authenticated two-byte length and implicit per-direction sequence number protect each record. A failed proof, invalid record or tag ends the transfer. There is no fallback to the earlier paired protocol.

Each direction reuses fixed buffers. One socket read can supply the length and ciphertext for several records. The receiver authenticates each record separately before delivering its contents. A sends the fields of its WG01, WG02 or WG03 greeting together, then waits for B's reply as before.

Session IDs, relay IDs, IP packets, heartbeats and stop signals all run inside the encrypted stream. Nearby observers may see device identifiers, the service UUID, lengths and timing. A weak code can be guessed offline. The shared-code protocol has no forward secrecy. Use a randomly generated code and change it on both devices if it may have been exposed.

After authentication the devices continue at step 3 with the same session, relay, VPN, DNS monitoring and heartbeat protocol as Wi-Fi Aware. Bluetooth sockets operate outside the IP network. The diagnostics show the selected method and channel, and the receiver reports the initial LE Coded check. See the [device test guide](bluetooth-test.md).

#### App connectivity on B

RFCOMM and LE CoC sockets have no Android `Network`. A VPN can carry working internet traffic while [getActiveNetworkInfo](https://developer.android.com/reference/android/net/ConnectivityManager#getActiveNetworkInfo()) reports no connected underlying network. One example of a client using this check is [AndroidX Media3](https://github.com/androidx/media/blob/release/libraries/common/src/main/java/androidx/media3/common/util/NetworkTypeObserver.java). Other clients can use different criteria. WGNI samples its own VPN ownership, Android internet and validation capabilities, and legacy connectivity independently. The optional HTTPS test measures actual access to one site.

On a fresh install of 0.6.2, the control link is off on both devices. To enable it before connecting, turn on **Allow Wi-Fi Aware control links** on A and select **Wi-Fi Aware control link** on B. The selection applies to both Bluetooth methods, including sessions with Auto on A.

##### Wi-Fi Aware control link

1. If both peers advertise the feature, a separate HKDF expansion of the WGB2 session key material uses the label `Wi-Fi-Aware/companion/v1` with the same `WGB2/<method>/fixed/` prefix. The resulting unpadded URL-safe Base64 string is the Aware passphrase. This session credential is independent of the standby credential and stays in memory.
2. After Bluetooth admission and VPN attachment, B checks the legacy result. While a connected default already exists, B only repeats a local check every 20 seconds. When the result is offline, B sends encrypted control byte 9 to A. The devices request a peer-specific, PSK-protected Aware path with a 25-second setup limit.
3. A listens on its scoped Aware IPv6 address at TCP port 31419 and verifies the peer address. B binds and protects only the control socket. Both sides prove knowledge of their session secret with fresh challenges and role-specific HMACs. B repeats the exchange every 20 seconds. No user traffic, relay IDs or DNS requests use this socket.
4. After the first authenticated exchange, B reports the live control network through [VpnService.setUnderlyingNetworks](https://developer.android.com/reference/android/net/VpnService#setUnderlyingNetworks(android.net.Network%5B%5D). Android controls validation and the result visible to each app. The existing TUN, Bluetooth packet stream, DNS and relay remain in use.
5. If the control path drops, B restores the ordinary Bluetooth setting (`null`) and makes one delayed attempt to restore a previously working control link. A successful manual HTTPS test can trigger another attempt. A switch releases the control path for discovery. Cancelling the switch allows the original link to request it again. VPN recovery still declares an empty network list while disconnected.

The Aware control path consumes extra Wi-Fi power and can have less range than Bluetooth. It requires Wi-Fi Aware support and permissions on both devices. Either side can turn it off in Settings before connecting.

## DNS server selection and response checks

Before connecting on B, tap **DNS settings** on the receiver screen or in **Settings**. Choose a preset or enter one or two IPv4 addresses under **Custom**, then tap **Save**. DNS settings are read-only during a session. See [available servers and input rules](../README.md#dns-settings).

B reads each octet as decimal, strips leading zeros and saves duplicate addresses only once. When B creates the VPN, it calls `VpnService.Builder.addDnsServer()` for each saved address. The default is `8.8.8.8` alone. If you choose other servers, WGNI registers only those addresses. Android chooses which server to query and in what order. Invalid saved addresses disable **Connect** on B or trigger `DNS_CONFIG` at startup. Save a valid selection and reconnect.

**Private (RFC 1918) and CGNAT (`100.64.0.0/10`) DNS servers** require version 0.4.1 or later on both devices. A’s network must have a route to the server. Packets to these ranges are forwarded on every port, so a paired B can reach any internal host that A’s relay can reach.

WGNI excludes `0.0.0.0/8`, loopback (`127.0.0.0/8`), link-local (`169.254.0.0/16`) and addresses whose first octet is 224 or higher. It also excludes B’s TUN address `10.0.0.2` and `10.0.2.2`, which gnirehtet maps to A’s loopback. Version 0.4.1 also accepts documentation and test address ranges excluded in 0.4.0. Saving an address does not verify server reachability.

Forwarded DNS queries follow the same path as other IPv4 packets. A’s relay forwards them to the selected server on UDP or TCP port 53. All three methods encrypt the link between A and B. Choosing an address alone does not encrypt DNS traffic beyond A. Android Private DNS and apps using DNS over HTTPS (DoH) may handle queries differently.

**Long Range DNS cache.** On LE Coded, B temporarily holds DNS questions and answers in memory for this connection. It combines identical plain UDP queries to the same configured resolver, including basic EDNS0 requests with the same advertised size and no options. While a query is queued, a duplicate normally joins the same request. The retry interval starts when the local write completes. The first retry uses twice the recent smoothed round-trip time for that resolver, clamped to 3–6 seconds. With no sample in the last 30 seconds, B can forward the first retry after four seconds. In LR6, if five seconds have elapsed since the original observation, a real first retry can qualify at 3.8 seconds after a delayed write. Each resolver can use that early opportunity once per six seconds. Later retries require six seconds. Only a new query from an app can trigger forwarding. WGNI never generates a DNS retry on its own. Each caller receives a reply with its own port and transaction ID. The [live switch](#keeping-a-live-relay-connection) can retain pending reply matches when the VPN and relay stay the same.

B keeps up to 512 entries per connection. Positive answers use the shortest record TTL or five minutes, whichever comes first. A negative entry requires an empty answer section, NXDOMAIN or NODATA and a single matching SOA. B limits reuse to the shortest of the SOA TTL, its MINIMUM field and 30 seconds. Hits return aged TTLs. The cache excludes zero TTLs, truncated messages and server failures. Changing connections clears the cache. Wi-Fi Aware and Classic forward queries directly.

**Diagnostics.** B tracks up to 128 pending forwarded IPv4 UDP port 53 queries to its configured servers in memory. It matches replies by server, client port and DNS transaction ID after writing them to TUN. On Long Range, a short-lived digest of the wire question distinguishes reuse of the same ID for a different question. Repeated requests for the same question keep the original slow deadline. The monitor ignores TCP and encrypted DNS and never collects query names or generates traffic.

After eight seconds without a match, B shows **Connected · DNS response delayed** and keeps the VPN open. Tracking normally expires after 30 seconds. In LR6 a confirmed queue entry can keep a Long Range request pending for up to 60 seconds from observation. Only the matching write completion grants extra response time. A completed Long Range write, including a retry, grants 30 seconds from that write up to 60 seconds from initial observation. The first local write remains the reference for latency. The live screen separates unsent queries and those awaiting replies from the last completed sample. Expired entries and replies dropped at TUN are counted separately. A reply rejected by TUN retires the corresponding request as a local delivery failure on all three transports. A matching valid answer can clear the warning after all overdue requests are resolved or expire. On Long Range, B also waits for five seconds without another overdue query. It still counts every slow query individually. Expiry by itself cannot clear a warning. A negative answer such as `NXDOMAIN` counts as a valid response. Resolver errors such as `SERVFAIL` and `REFUSED` count separately, even when the response arrives quickly.

Long Range diagnostics show P50, P95 and maximum latency over the last 128 matched network responses delivered to the VPN. The latest breakdown separates B’s queue and local write from the remaining time to delivery. The latter includes both the external DNS path and the return over Bluetooth. If the reply races the write completion, the breakdown is unavailable. Cached and coalesced copies never contribute latency samples. A DNS reply dropped at the VPN retires the tracked request and counts as a local drop.

## 3. One round trip to a website

The diagram above follows a browser on B making an HTTPS connection over TCP port 443.

1. **B captures packets.** WGNI sets the TUN address to `10.0.0.2/32`, the IPv4 default route to `0.0.0.0/0` and the MTU to 1,500 bytes. Android routes IPv4 packets from apps using the VPN into TUN.
2. **B sends packets to A.** B writes allowed IPv4 packets back to back on the encrypted stream. A reads the Total Length field of each IPv4 header to separate packets and checks the packets again before forwarding them to the local relay.
3. **A contacts the server.** The relay identifies each flow by protocol, source and destination addresses, and both ports. For a new TCP flow it opens a socket from A to the web server. It reuses that socket for subsequent data in the flow. UDP flows use UDP sockets. With HTTPS, TLS protects the data all the way from the browser to the web server.
4. **B receives the response.** The relay builds IPv4 packets for B’s original flow. A sends them back to B, which writes them to TUN. Android delivers the response to the browser.

**Wi-Fi Aware downloads in LR7.** On enhanced links A can include following complete IPv4 frames already buffered by its relay reader in the same socket write. It stops at 32 packets, 32 KiB, a malformed or incomplete header, or an incomplete body. A larger first frame travels alone. It never waits to fill a group. No extra bytes, length field or wireless negotiation are added. A pending switch waits for the entire write. Legacy Aware streams keep their original handling.

**Bluetooth uploads and TCP acknowledgements.** When B uploads data, gnirehtet writes it to the destination socket and returns TCP acknowledgements (ACKs) to B. A can pack consecutive 40-byte ACKs already in its loopback read buffer into a single encrypted record. Classic limits a group to eight. Long Range groups up to four from the same TCP connection and sends an ACK at the start of a fresh buffer in its own record. Neither method waits for another ACK to complete a group. WGNI preserves every ACK, including duplicates and window updates. Only unfragmented IPv4 packets with just the TCP ACK flag, no options and no payload qualify.

Each extra ACK in a group saves one two-byte length and one 16-byte authentication tag. Eight ACKs use 338 bytes instead of 464 on the encrypted stream. This saving applies to those ACKs only. The effect on overall speed depends on how often they arrive together and how busy the Bluetooth link is. B still reads packets by IPv4 length and writes each separately to the VPN. This works with earlier WGB2 receivers.

**Classic uploads and downloads.** Each phone can queue up to 65,535 bytes while the previous buffer goes out over RFCOMM. At the start of a new burst, the sender can wait up to 1.5 ms to group complete IPv4 packets. It preserves their order and sends groups of up to 3,942 plaintext bytes in one encrypted record. A larger packet travels alone. Queued control signals can run between groups. On A, a pure ACK ends the wait immediately. It can share a record with data already queued in either order. The limit of eight applies to each consecutive run of pure ACKs. After a successful write, A counts 18 bytes saved for each ACK after the first in each run within the record. The counter excludes savings from combining data with ACKs.

**Long Range downloads.** A checks headers and checksums before splitting large TCP packets from gnirehtet. Only ordinary ACK or PSH+ACK data without options or fragmentation qualifies. The limit per resulting IPv4 packet starts at 1,500 bytes including headers. Repeated slow writes can lower it to 1,024 and then 768 bytes. Sustained faster writes raise it again.

A can trim the current limit by up to 32 bytes to fit the encrypted record, including 18 bytes of WGB2 overhead, to a multiple of the CoC transmit size. It keeps at least 768 bytes and requires fewer estimated socket writes with the same number of TCP segments across the remaining data. The displayed limit is the adaptive upper bound.

Shorter writes give waiting controls a chance to run between segments and let B deliver part of a response to TUN sooner. They also cost more header and authentication bytes. Splitting preserves the TCP byte stream and leaves UDP packets, uploads and the 1,500-byte VPN MTU unchanged. [Compare downloads and uploads](aware-test.md#11-compare-le-long-range-downloads-and-uploads) on the same two phones.

**Long Range ACK priority.** Each phone allows up to 32 pending records. The initial 32 KiB budget adapts to roughly two seconds of completed bulk writes, in steps of 4, 8, 16 and 32 KiB. Two faster sampling windows are needed to grow one step. Three DNS queries within a second cap new admissions at 8 KiB for two seconds. Already queued packets and any lower learned limit are preserved. One extra pure ACK group and one eligible DNS packet can enter a full queue independently. LR6 adds one independent 40-byte SYN-ACK slot on A. For a short interval, slow bulk writes during a DNS burst or an aging queued question can cap admission at 4 KiB. An oversized packet can enter an empty queue. A reads from the relay and B reads from TUN. Between packets, or between segments of a large download on A, a pure ACK can pass queued traffic from another connection. Each phone sends at most one such record before resuming the oldest data. B sends one ACK per record. Each TCP connection keeps its original packet order, including any segments still pending on A.

For example, during a download A can return an ACK for a separate upload before the entire download packet has gone out. The sender cannot interrupt a write already in progress. This scheduling affects established Long Range transfers only. It leaves radio power and discovery unchanged.

**DNS and connection setup.** A can promote a matched UDP DNS reply or a 40-byte SYN-ACK. B can promote a query to a configured resolver and a validated, empty TCP SYN. A SYN cannot displace a waiting DNS turn. After promoting an ACK, B can also send a query of at most 128 IPv4 bytes that has waited at least 1.5 seconds, once per two seconds. A can look ahead for one eligible ACK, SYN-ACK or DNS reply already in the relay buffer behind at most two complete TCP data packets totaling up to 1,500 bytes. The sender checks flow order, fragments and ambiguous headers before committing the reservation. No extra socket reads are performed.

A tracks up to 128 recent questions for 30 seconds, matching reverse endpoints, ID and question. DNS messages up to 512 bytes use the original priority allowance. A larger response requires EDNS(0) and must fit both the query’s advertised size and 1,232 DNS bytes. Each promotion spends its full encrypted size against a 1,278-byte ceiling and uses the ordinary 558-byte allowance up to its cap. SYN and SYN-ACK priority also requires a 256-byte allowance on the sending phone. Ordinary data restores one eighth of the encrypted write size. Packets without priority remain eligible for normal transmission.

**VPN queue pressure on B.** On this branch, B retries eligible TCP packets and UDP DNS replies from configured resolvers on a full nonblocking TUN. The attempts at 1, 4 and 12 ms share a 24 ms wait budget per one-second window. DNS can use at most 12 ms, including cached and coalesced answers on Long Range. A waiting thread releases the VPN lock and never retries on a replacement path. Other UDP traffic keeps its original behavior. Only final drops count toward the existing VPN drop total. The DNS delivery counters are a subset of VPN statistics.

**IPv6 and IPv4.** Wi-Fi Aware uses a TCP connection over IPv6 between the devices. Bluetooth uses its own sockets. In both cases the app traffic is IPv4 TCP or UDP. WGNI filters out packets with IPv4 options, fragments, ICMP, and loopback traffic. This is why `ping` is unsuitable as a connectivity test.

## Idle link checks

WGNI enables TCP keepalive (`SO_KEEPALIVE`) on Wi-Fi Aware sockets. With 0.4.2 or later on both devices, either side queues a `PING` after **20 seconds without receiving anything**. The peer replies with a `PONG`. Ordinary packets and heartbeat signals from the peer both reset the idle timer. With 0.6.2 on both devices, Long Range allows four 15-second waits for a reply. Classic and Wi-Fi Aware allow three 10-second waits. If Android reports a lost data path first, WGNI acts immediately.

A `HEARTBEAT` failure normally occurs about 80 seconds after the last incoming packet on Long Range and 50 seconds on Classic or Wi-Fi Aware. If a Long Range `PING` takes at least a second to leave the local sender and finishes during the last wait, the peer can still get up to 15 seconds to reply. This allowance ends by 95 seconds after the last incoming frame under normal scheduling. A write that stays blocked gets no extension.

During an active WG03 Long Range connection, after 50 seconds without input and at least two completed unanswered PING writes, A can reopen a low-power Long Range standby listener using the same session credential. Input on the original link retires an unclaimed listener at the next check. A keeps the original relay until the admitted replacement sends READY. Controllers that cannot listen or advertise concurrently fall back to regular recovery. Heartbeat and recovery deadlines stay unchanged.

A blocked local write can prevent queued checks from going out. The diagnostics count completed `PING` writes and received `PONG` signals for this connection, so a timeout can occur before all queued checks have been sent. If power saving delays a check, WGNI counts only one interval. If Android ends only discovery, WGNI keeps using the established data path and socket while they remain healthy.

The data and control writers take turns in queue order. A waiting control can run after the current packet or batch finishes, including during a sustained download. A blocked socket still has to return or close.

WGNI inserts heartbeat, switch, coding and stop signals only between IPv4 packets on the encrypted peer stream between A and B. The receiving app consumes these signals locally. They never reach B’s VPN, the Termux relay, DNS resolvers or internet servers. Legacy sessions without control support skip these signals and B’s automatic recovery.

## Standby and reconnection

A accepts one receiver at a time. The table below assumes both devices run 0.6.2.

| Action or event | What the app does |
| --- | --- |
| On both devices, tap **Set code** | On A, tap **Generate** or enter 16 characters, then tap **Save**. Save the same code on B. Neither device needs to discover the other yet. |
| Start the relay and tap **Allow connections** on A | The foreground service listens on the offered methods and monitors WGNI’s default network. By default, A waits indefinitely. A sharing timer limits the entire session. |
| Tap **Connect** on B | B begins discovery. A starts its own setup timer once it selects a peer and requests the data path. |
| Tap **Disconnect** on B or revoke VPN permission | B cancels retries and closes the VPN. A returns to standby with the same code. Tap **Connect** on B to start a new session. |
| Move out of range or temporarily lose Wi-Fi Aware after connecting | A returns to standby. B shows **Reconnecting** and tries to resume the same session once the link is available again. |
| A loses its supported default network | A displays **Waiting for mobile data or VPN** and pauses forwarding until validated cellular data or an internet-capable VPN becomes the default again. |
| The Termux relay stops on A | For a regular relay, A keeps access enabled while you restart the relay. Losing the `--timer` relay ends sharing even with the countdown off. |
| Tap **Stop allowing** on A | A stops listening, cancels retries and sends a stop signal to the connected B. B disconnects if it receives the signal. The code stays saved. |

**Setup timeouts.** B has two minutes for the initial connection. On Wi-Fi Aware, if B receives no reply within five seconds of sending its discovery request, it restarts discovery within the original deadline. A has up to two minutes to complete setup after selecting a peer. The Wi-Fi Aware data path request itself has a 30-second timeout. The two-minute limit ends once connected.

**Automatic recovery.** After a successful connection, B can retry if the link drops. With Auto on A, the 90-second recovery period described above allows switching before normal retries resume.

Long Range retries wait 1, 2, 4, 8 and then 10 seconds between attempts. Further retries stay at 10 seconds. Other methods wait 1, 2, 4, 8, 15 and then 30 seconds. Each recovery attempt allows up to two minutes for discovery and setup. Scan limits, device sleep and Android power saving can delay recovery. Restart sharing manually after process termination or a reboot.

**VPN during recovery.** B keeps TUN and the DNS settings active and drops packets it cannot forward. Traffic resumes through the same TUN once a new path is ready. Apps may have to restart interrupted TCP or UDP sessions. Tap **Disconnect** to use B’s own internet connection.

**Session lifetime.** Each time you tap **Allow connections**, A generates a fresh random session ID. If B lost contact before receiving the stop signal, it may keep retrying. It stops recovery when it sees a different ID on the next connection attempt. If A remains unreachable, stop B manually.

**To rotate the code**, tap **Stop allowing** on A, then **Change**. Set a new code, tap **Save** and update only trusted receivers. **Delete** affects only the selected role on that device. Deleting B’s copy leaves A’s code unchanged.

If something goes wrong, check **Log** on both devices. For example, if B’s VPN stops, A may report `DATA_LOST` or return to standby. If you launched the regular relay without `--timer`, press **Ctrl+C** in Termux on A to stop the relay when you finish sharing.

## Sharing timer

On A, run the installed relay script with `--timer` and select **Use --timer relay**. The [app-controlled relay](../README.md#sharing-timer) listens on `127.0.0.1:31418` for up to five minutes or five attempts. Termux stores a random salt and a PBKDF2-HMAC-SHA256 key in a private file under `~/.config/wgni/`. WGNI saves the 8-digit Relay PIN with Android Keystore encryption, separately from the fixed code. Treat both the PIN and the Termux file as secrets.

The app and script exchange fresh random values and check each other’s HMAC proofs. The first deadline is part of the app’s proof. Neither the PIN nor the fixed code crosses this socket. The script closes its listener after authentication, starts its own relay and verifies the 4-byte client ID on port `31416`. A waits for confirmation before allowing B to connect.

Each countdown uses Android’s `SystemClock.elapsedRealtime()` and an exact wakeup alarm. It starts when A allows connections or applies a new duration. Sleep, standby and retries count. Changing the wall clock leaves the deadline unchanged.

**Apply new time** starts a new countdown from now. **Turn off timer** cancels the deadline while keeping the control connection open. Tap **Start timer** to set a deadline again. A sends an updated deadline in milliseconds as an 8-byte big-endian integer. Zero disables the timer. Termux updates its Linux timer and confirms the value before Android replaces or cancels its alarm. The previous deadline remains in effect until confirmation. If confirmation fails or takes longer than five seconds, A ends sharing. A confirmed change keeps the same relay process, Wi-Fi Aware link and VPN.

At expiry or on **Stop allowing**, A cancels retries, sends a stop signal to a connected peer that supports it and closes the control connection. The script then stops its relay and exits. If the app process dies, the closed connection also triggers cleanup. As a backup, the script uses Linux `CLOCK_BOOTTIME` with one second of grace for the stop signal. Neither side needs to keep the CPU awake throughout the session.

## Connection log

Open [Log](../README.md#connection-log) and tap a warning, failure or retry to review the conditions at that point. Each device records events even while the screen is closed. A records timer changes after relay confirmation. B records a recovery after Android accepts the restored VPN route. Local session numbers group events across retries and are independent of the 8-byte session ID on the wire. Compare A and B by their local times, allowing for differences between clocks.

**Diagnostics** shows the current state and the most recent issue. During a connection WGNI samples existing counters about every five seconds. It logs changes and groups repeated warnings to preserve history. Traffic counters start over with each new transfer attempt. The recent rates describe traffic to and from the peer over the last sampling interval. Long Range also shows rates in kilobits per second. WGNI omits rates after long gaps between samples.

| Reading | How to interpret it |
| --- | --- |
| Setup stage | Discovery, waiting for a reply, requesting the Wi-Fi Aware path and opening the transfer can fail separately. B records the first missed discovery reply and counts further misses during initial setup. |
| Classic visibility and listener | A can be listening while hidden. Android’s reported discoverability and an estimate from the approved duration are displayed separately. |
| Classic search | Compare Android search requests, start and finish events, device reports, LE-only and filtered results with candidate and SDP counts. Zero candidates and zero queries can also occur when dialing a known device or accepting an incoming socket. |
| Classic direction | BLE discovery, reverse listener readiness, A’s reverse searches, RFCOMM attempts and the selected reverse socket describe different stages. Only the selected socket establishes the direction. |
| LE Long Range | Compare the S=8 requests and B’s RSSI with actual send and receive rates. B shows the age of the last valid RSSI and marks it as stale after 15 seconds. A reports the current TCP packet size limit for downloads. Where available, the latest Android scan, GATT connection and PHY error numbers help identify the failing stage. A retry may have succeeded since that error. |
| Long Range packet sizes | ATT MTU and the CoC socket’s maximum send and receive sizes describe separate limits. A counts original TCP packets split for delivery. A zero count is normal if no eligible oversized packet arrived. |
| A’s default network | A can pause on plain Wi-Fi, an unvalidated cellular network, a VPN without internet capability or no default route. The **VPN** label alone does not confirm internet access. A brief change can appear even if the route recovered before the app had to pause. |
| Peer response and data ages | Time since the latest incoming frame includes heartbeat activity. Data age uses ordinary packets only. A peer warning can appear after 30 seconds of silence. |
| Send and receive totals | A blocked write can trigger a warning after 10 seconds on LE Coded or five seconds on Wi-Fi Aware and Classic. On B, continued sending with no incoming data for about 15 seconds can also trigger a warning. Some apps send one-way traffic by design. |
| TCP ACK batching on A | Bytes saved on the encrypted Bluetooth stream during this transfer. The IP totals above still include all ACKs. Zero is normal if they arrive individually. |
| Long Range TCP ACKs on A and B | Each phone reports the total number of pure ACKs sent and the maximum local delay for this transfer attempt. **Prioritized** counts only ACKs that passed older traffic. P95 and P99 cover the most recent 256 ACKs or all samples so far if fewer. Timing starts when an ACK is ready to queue and ends when the local write succeeds. It includes waiting for queue space and excludes the trip to the peer and back. |
| Filtered packets and VPN drops | Filtering covers packets outside WGNI’s forwarding rules. A VPN queue drop means B could not enqueue a returning packet in TUN. Neither count measures radio packet loss. |
| DNS | Pending queries, slow queries, resolver errors and the latest matched response time help distinguish a DNS delay from a stalled peer. |
| Screen, battery saver and device idle | Compare these states across interruptions. A screen-off event alone cannot establish that Android suspended the app. |
| Failure details | WGNI keeps known exception types and system error names when available. For example, `ECONNREFUSED` indicates a refused connection and `ETIMEDOUT` indicates a timeout. |

**Check internet** runs only after confirmation while connected. It sends an HTTPS GET to `https://connectivitycheck.gstatic.com/generate_204` and expects HTTP 204 without following redirects. A uses WGNI’s own Android default network, either validated mobile data or an internet-capable VPN. This check cannot confirm the route used by Termux. B uses the active VPN only if Android identifies WGNI as its owner. If the intended network cannot be verified, WGNI skips the test. Google sees the public IP address and mobile data charges may apply. The result and elapsed time describe one request to one site. Compare with a fresh HTTPS page if the site is unavailable.

WGNI keeps up to 100 events in private storage and translates them on display. History and exports omit codes, PINs, Bluetooth addresses, device aliases, IP addresses, DNS names, packet contents and exception messages. If the last saved session has no end event when WGNI restarts, it can flag an unfinished session. The timestamp marks detection, and the reason for the exit remains unknown. **Export** writes plain text through the Android file picker. **Clear** removes the local history while preserving exported copies, saved settings, the [saved Classic devices](#reusing-a-classic-device) and the running session.

## Unreleased transfer changes

These changes apply to [builds from this branch](../README.md#build). They work with the existing gnirehtet v2.5.1 Termux relay, IPv4 framing and 1,500-byte VPN MTU. An [optional experimental relay](../upstream/README.md#optional-wireless-relay) uses the same interface. See the [device checklist](aware-test.md#12-test-unreleased-transfer-changes) for comparisons with 0.6.2. This section covers changes through LR8. Queue timings from simulations and loopback tests do not establish a change in radio range or device throughput.

### Recovery deadlines and missed Wi-Fi Aware replies

Each device counts its own 90-second WG03 recovery window using elapsed time including deep sleep. On screen wake and during setup, retries, route changes and READY processing, WGNI checks remaining time and ownership. No wakeup alarm is required. A delayed callback cannot acquire a fresh window. The eight-second manual MOVE deadline remains separate.

B sends its request immediately. If the reply is missing, B can repeat the same request after one and three seconds, using the same discovery session and peer. A can send up to three replies in total to matching requests from that peer, using the original message format and a single Android network request. Each send has a local message ID so a late failure for an earlier attempt can be ignored. Android confirming B’s send still leaves B waiting for A’s reply.

Each exchange keeps the five-second reply window and the 30-second data path timeout. Cancellation or an established path stops further retries. If the reply window expires on B, rediscovery continues within the existing setup deadline. Android can still reject setup immediately if permissions are missing. On A, an enhanced request that Android declares unavailable or that receives no path callback within 30 seconds can be retired. A then allows one search of up to five seconds for a fresh enhanced request, within the original setup deadline. A public discovery message alone cannot replace an outstanding or established path. Late callbacks from the old request are ignored.

### Recovering a Long Range path

With automatic switching enabled, B gives the original method an eight-second head start. A matching Long Range advertisement can keep the first GATT attempt in progress through its 15-second timeout after registration. A retry cannot restart the automatic switching grace period. When GATT connects, B retires the 45-second search timer. PHY verification and CoC connection each get up to ten seconds. The selection and overall recovery deadlines still apply. A valid Aware reply can also keep the earlier discovery timer from cutting short the five-second path setup allowance.

During initial setup or a retry, the first PHY reading can arrive while Android is still applying an S=8 request. If that request has shown no error and the first read reports a different PHY, B can use its one remaining read after 1.5 seconds within the same ten-second window. B opens CoC only after a read confirms LE Coded in both directions. A confirmed downgrade after that still closes the path.

A may notice the loss much later than B. If the original Long Range radio is usable, B budgets automatic alternatives to leave the final 20 seconds of its 90-second recovery period for Long Range. For example, after an eight-second search with no match, two available alternatives can each use 31 seconds. If both fail, B can scan again at 70 seconds. With automatic switching off, B keeps retrying the original method throughout recovery unless the user chooses another. Android scan limits still apply. A validated Aware reply near the search deadline can borrow up to five seconds from the time of that reply, at most half the remaining alternative time. The original LE reserve and overall deadline still apply.

While its original CoC still works, A can retry an early standby listener once if Android reports too many advertisers or an internal advertising error. Unsupported features, permission failures and unknown errors receive no such extra attempt.

### Keeping a live relay connection

Each gnirehtet client has its own table of TCP and UDP flows. Keeping B’s VPN open across a switch preserves its routes and DNS settings, but a new relay client has no matching socket for a TCP flow already in progress. With **Auto · B chooses** on A and a working connection, a **manual** switch on B can now keep A’s original client and its sockets. Both devices must support the extension.

1. A advertises support in the existing 32-byte WG03 token with the ASCII prefix `WGP1WGR1` followed by 24 random bytes. The first four bytes still indicate assisted search. An older WG03 receiver can respond with its usual window ACK. A new receiver talking to an older provider also uses the original exchange. WG01 and WG02 stay unchanged.
2. After authenticating the candidate and checking its session ID and token, B can replace its window ACK with `MOVE` (10), its current four-byte relay client ID and an eight-byte handover count. The count starts at zero for a fresh client. A rejects a stale ID or count when it has an active path. If A no longer has the old path, it can reply `MOVE_FRESH` (12) and open a new relay client.
3. To reuse the client, A reserves the relay path and sends `MOVE_ACCEPTED` (11). A pauses forwarding from its single relay reader and B pauses reads from TUN. The old senders finish any current packet and drain their queues. Each side sends its eight-byte IPv4 byte total for the old link over the candidate. Each waits for the other side’s total to match the bytes it has processed locally, including ACK groups and repeated headers from TCP segmentation. Heartbeats, encryption overhead and handshake bytes are excluded.
4. After B finishes the drain, it sends `MOVE_DRAINED` (13). A completes its own drain, checks the confirmation, prevents more writes from the old path and returns the **existing** relay ID. B verifies it before committing the VPN route. The existing TUN resumes without discarding its queued packets. B sends READY (2) before any new traffic. A then gives the new path exclusive use of the original relay reader, including any partially read packet or buffered bytes. Both sides advance the handover count.

Each side stops its local drain checks after four seconds without progress or seven seconds in total. More bytes sent or processed, a smaller backlog or receipt of the peer’s byte total counts as progress. Each device uses one eight-second MOVE deadline through READY. B checks ownership and requires over one second left before and after asking Android to change routes. If that call overruns, B attempts to restore the previous route. A late queued task cannot acquire another eight seconds. Loss of READY after commitment can still interrupt the switch. A new VPN drop, an inconsistent byte count or a lost path can abort the attempt. If the candidate fails before B commits and the old link still works, the old path can resume.

Only a confirmed continuation of the same relay and VPN carries the matches for coalesced DNS questions to approved resolvers. B keeps at most 128 groups with their original 30-second expiry. A retry follows the new path’s policy. If the endpoints, transaction ID, full question, CD flag and EDNS settings match a sent query, its reply can still satisfy the other old callers. A changed question or option invalidates that match. Overlapping LE groups share the 16-caller bound and produce at most one copy per caller. Real replies still reach their original destination. Cached answers and retry state stay on the old link.

B tries reuse once per manual selection. The attempt counts when B starts writing `MOVE` after authentication and session checks. If a candidate fails before this point, the next one can still request reuse. Later retries after a `MOVE` attempt and recovery after a disconnection can use a fresh client. No uncertain packets are replayed into that client. Even a successful switch cannot prevent an external socket or app timeout.

When attaching a fresh client to an existing VPN, B discards stale TUN packets until a nonblocking read reports an empty queue. It can drain another 1,024 packets after the first 1,024. If the final check returns packet 2,049, B discards it and rejects this attempt. The VPN remains available for another try. A successful same-client MOVE skips this drain.

### Sending through a busy Bluetooth link

**Classic.** The sender normally follows arrival order. The staging buffer now targets half a second of completed bulk writes, starting at 65,535 bytes and adapting between 8,192 and 65,535 bytes. Each sample includes at least two writes of 768 plaintext bytes or more and closes after a second of accumulated write time or 65,535 bytes. A slow sample reduces the target immediately. Growth requires two consecutive faster samples and uses the lower of their estimates. An empty buffer still admits one whole packet even when it exceeds the target. Shrinking the target leaves queued packets intact.

On A, two consecutive large writes above 3,942 bytes can trigger TCP segmentation if each takes at least a second, the gap between them is at most ten seconds and the target has fallen to 16 KiB or less. A then uses the [Long Range TCP checks](#3-one-round-trip-to-a-website) on subsequent large packets. Only eligible TCP data is split. B’s uploads, UDP datagrams and packets that fail validation stay intact. A returns to whole packets when the target rises above 16 KiB. A failed write ends the transfer without retrying the record.

With a target of 16 KiB or less, both phones can promote one independent run of ACKs between data batches, even without splitting. A can also do this between TCP segments. The first pending run across both buffers must contain at most eight checksum-valid, 40-byte pure ACKs from one flow. A mixed, damaged or longer run stays in order. An earlier packet or unfinished segment from that flow, a fragment or an unidentified header blocks promotion. The sender preserves duplicates and window updates. Sending ACKs separately can add a record.

**Long Range.** Consecutive small data writes now contribute to the adaptive queue estimate after 768 bytes including record overhead. Intervening ACK, DNS and SYN-ACK writes neither count toward the sample nor erase it. Five seconds without ordinary data clears it. Only data writes earn scheduling credit. The relay reader can buffer two 16 KiB packets, a 1,500-byte TCP prefix and a DNS reply up to 1,260 bytes. Short reads can still leave a control packet outside that buffer.

Once per blocked relay data packet, A can look for one complete pure ACK, validated 40-byte SYN-ACK or matched DNS reply already in memory. Up to two complete, plain TCP data packets totaling at most 1,500 bytes may precede it. An option, fragment, control packet or incomplete frame stops the search. The candidate must be independent of those packets, the blocked packet, the queue and all active or promoted packets. Only after copying it into the reserved slot does A move the intervening bytes, preserving their order. This requires no socket read.

Both senders wake a waiting producer when their queue allowance grows. On Long Range, eligible ACK, DNS, SYN and SYN-ACK traffic has priority. Otherwise a less-served flow can send one record before the oldest packet continues. The required gap in bytes served is the current segment limit or the previous segment’s actual size if smaller. This accounts for shorter segments aligned to the CoC transmit size. Ties follow arrival order. No flow passes its own earlier traffic. Fragments, unrecognized headers and queued priority packets fence the search.

Ordinary competing data packets qualify up to 1,500 bytes including headers. On A, a split download can also yield once to the first segment of a verified independent TCP packet up to 16 KiB if no smaller candidate wins. The queue holds at most one such partially served large competitor. UDP stays whole even when the TCP segment limit is smaller. On A, a TCP candidate above that limit must pass the segmentation checks. After one segment its remaining bytes retain their queue position. Only the first segment ends the packet’s queue residence. A newly arriving ACK can still wait for an entire UDP write.

**Long Range heartbeat.** For unfragmented IPv4 UDP packets larger than 16 KiB with ordinary headers and matching lengths, B or A can record verified progress at 16 KiB boundaries. At heartbeat expiry, progress within the last 30 seconds can allow one wait up to the existing 95-second ceiling since the last complete frame. This shares the delayed PING ceiling. It does not reset peer age, clear missed probes or expose partial packets. Raw socket bytes and local data writes do not qualify.

### Delivering TCP and DNS packets to the VPN

gnirehtet advances the download sequence number when it queues data for its client. If B drops those bytes before Android receives them, the TCP connection from A to the internet server cannot recover the missing bytes on B. A busy VPN can therefore stall one download while other traffic and heartbeats continue.

B now retries eligible TCP packets on **all three methods** if its nonblocking TUN write returns `EAGAIN` without accepting any bytes. B keeps the original packet and attempts delivery at 1, 4 and 12 ms after the refusal. Missed retry times are skipped. Each transfer attempt has a 24 ms wait budget per one-second window. On all three methods, UDP DNS replies from configured resolvers can use up to 12 ms of that budget, including cached and coalesced answers on Long Range. Other UDP traffic gets no retry. A partial write or a different write error still fails the attempt. Retries cannot move to a replacement path.

### Optional relay on A

The [experimental relay](../upstream/README.md#optional-wireless-relay) retains unacknowledged download data. Three consecutive pure duplicate ACKs with an unchanged window or a timer without ACK progress can trigger a repeat of the oldest outstanding bytes, up to 4 KiB within the receiver’s window. The initial timeout defaults to five seconds. Delivery samples give a timeout of smoothed delay plus four deviations and 500 ms, bounded to 2–12 seconds. The timer delay doubles after a repeat.

Both triggers share a limit of two repeats within 30 seconds at one gap and 8 KiB per client per one-second window. A full output buffer defers the repeat until write progress. Only successful queue admission spends the allowance and halves the flow limit, with a 4 KiB floor. Repeats do not advance sequence numbers or supply speed samples. A zero window suspends repeats. A fresh client cannot inherit old data. Slow original deliveries can cause redundant repeats, and persistent loss can still stall a flow.

The relay normally adapts each flow between 4 and 32 KiB within the advertised window. Once at least half the limit is outstanding, feedback for that point within 300 ms doubles the limit. A delay of at least one second halves it. Intermediate delays can allow 25% growth if the flow fills the allowance and feedback stays stable. After two idle seconds with no outstanding data it restarts at up to 8 KiB. Two consecutive small flights below half the limit, each fully acknowledged by a first ACK after at least one second, halve the limit. Pending and unacknowledged data share a 64 KiB client budget. In the final 16 KiB, a flow with nothing outstanding normally gets up to 1 KiB. It can receive up to 2 KiB if the first 48 KiB has been occupied for at least 150 ms, two successive samples each acknowledge at least 1 KiB within 500 ms, no other flow is waiting and at least 10 KiB remains.

LR7 adds a [temporary higher limit](../upstream/README.md#lr7-fast-downloads) for a flow that proves fast delivery. The 64 KiB client budget above describes normal mode. In fast mode the client gets up to 272 KiB including a 16 KiB reserve. The relay retains the receiver's advertised window, retry limits and FIFO wakeups.

With [LR8 on A](../upstream/README.md#lr8-fixed-wi-fi-aware), explicitly selecting Wi-Fi Aware lets a newly approved connection request those higher limits from the first TCP payload. A uses the local source address `127.0.0.2` as a hint. The relay destination, initial client ID and wire format stay the same. Auto can move an existing relay connection onto Bluetooth, so even Auto sessions currently using Aware follow the LR7 policy.

The initial 250 ms interval can renew with LR7 delivery evidence. A clean idle expiry allows another accelerated start. A slow ACK sample, retransmission, closure with outstanding payload or expiry with work still pending returns that client to LR7 behavior for the rest of the connection.

### Reading transfer diagnostics

Use **Diagnostics** during a transfer and compare snapshots in **Log** for the same attempt. The following readings are local to each phone.

| Reading | What it measures |
| --- | --- |
| Aware data writes | Completed data socket writes and complete IPv4 packets per write. Control bytes are excluded. On B, TCP refusal percentages use retry-eligible first attempts. Recovery and drop percentages use refused packets. A retry may still be pending. |
| Aware IP speed | IPv4 bytes including headers and repeats, averaged over a 5–10 second sample in decimal Mbps. Measure [actual file goodput](aware-test.md#lr8) separately. |
| Aware startup on A | Whether the app requested acceleration or used the default address. A rise in `AwareStats starts` on the LR8 relay confirms an accelerated start. |
| Aware setup on B | For a successful direct attempt, the five durations cover discovery and message exchange, network and address acquisition, TCP connect, negotiation through relay ID receipt, then VPN activation. Each includes retries within the stage. Rediscovery starts a new attempt. |
| Aware TCP arrival on B | Time from link activation to the first payload, then elapsed time from that payload to 16, 128 and 256 KiB. These totals include all TCP flows and retransmissions before TUN delivery. |
| Bluetooth send queue | Pending plaintext bytes, the admission target, the peak pending bytes and the bytes still being sent. Reserved Long Range slots and oversized packets can take the queue above the target. |
| Waiting for queue space | Current time blocked before admission. The wait count and maximum cover completed waits on this attempt. P95 and P99 use the last 256 completed waits or fewer if the sample is smaller. |
| Queue entry to first write | Local P95 and P99 from admission to the first send of each original IP packet, over up to 256 packets. Every packet in a batch counts. A segmented TCP packet contributes one sample at its first segment. |
| Last local write | Plaintext size and duration of the most recent completed Bluetooth write. This may represent a batch or one TCP segment. A successful write does not confirm delivery to the peer. |
| Classic and Long Range ACK delay | From the time the sender identifies a pure ACK until its local write completes, including any wait for queue space. It excludes time the ACK spent unread behind another packet. A separate Long Range counter records ACKs admitted from the read buffer while data was blocked. |
| Long Range connection setup | Eligible SYN on B or SYN-ACK on A. Time from the admission attempt or discovery in the read buffer to local write completion. P95 and P99 use the last 256 samples at most. The maximum and number prioritized cover this attempt. |
| Classic TCP packets split on A | Original TCP packets for which all smaller segments were written. A shows the count after the first completed split. |
| Local relay on A | Bytes written to the Termux socket and duration of a write currently blocked there. A separate peer write measures sending over the wireless link. |
| VPN on B | Network bytes successfully delivered to TUN, excluding synthetic answers. Time since the last successful VPN delivery, TCP packets initially refused, recovered packets and final TCP drops. The breakdown counts each final drop once under SYN-ACK, pure ACK, data, FIN/RST or other. Older logs retain the total. |
| VPN reattachment on B | Per VPN session, stale packets discarded, drains reaching 1,024 packets, confirmed empty queues and rejected attachments. Same-client moves do not count. |
| Kept the relay connection during the switch | Successful switches on this relay connection and the last local drain time. For a move from Bluetooth, the pending plaintext byte count is sampled as the drain begins. Verify individual TCP connections separately. |

`QUEUE_STALL`, `WRITE_STALL` and `RELAY_WRITE_STALL` distinguish waits for Bluetooth queue space, a peer write and a local relay write. They use the existing five-second threshold on Aware and Classic and ten seconds on Long Range. Old peaks and time since an idle VPN’s last delivery cannot trigger these warnings. A warning alone does not switch radios.

**Debug builds only.** After a final VPN drop of TCP data, B watches for a cumulative ACK pointing at the first missing byte. If the ACK fails to advance for five seconds after that match, B can report a stalled flow. B keeps only the endpoints, sequence numbers and timing in memory for up to 128 flows with four gaps each. Observations expire after 30 seconds or end earlier on ACK progress, a new SYN, a delivered reset or transfer closure. A FIN alone leaves any outstanding gap visible. Only the aggregate count reaches diagnostics and logs. The observation never triggers a retransmission.

## Source

Open the file links in the [source repository](https://github.com/gys0821/wireless_gnirehtet). The release ZIP omits the source tree.

| Implementation | Responsibility |
| --- | --- |
| [MainActivity.kt](../android/aware/src/main/java/io/github/gys0821/wgni/MainActivity.kt) · [CodeDialogs.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodeDialogs.kt) | Role and connection method selection, code setup and deletion |
| [SettingsActivity.kt](../android/aware/src/main/java/io/github/gys0821/wgni/SettingsActivity.kt) · [AppLanguage.kt](../android/aware/src/main/java/io/github/gys0821/wgni/AppLanguage.kt) | App language and DNS shortcut |
| [ConnectionLog.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ConnectionLog.kt) · [ConnectionLogActivity.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ConnectionLogActivity.kt) | Local event history, export and deletion |
| [DiagnosticsActivity.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DiagnosticsActivity.kt) · [Diagnostics.kt](../android/aware/src/main/java/io/github/gys0821/wgni/Diagnostics.kt) · [QualityWatch.kt](../android/aware/src/main/java/io/github/gys0821/wgni/QualityWatch.kt) | Live diagnostics, snapshots, error classification and quality warnings |
| [InternetCheck.kt](../android/aware/src/main/java/io/github/gys0821/wgni/InternetCheck.kt) | Optional HTTPS reachability check |
| [DnsDialog.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DnsDialog.kt) · [DnsSettings.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DnsSettings.kt) | DNS selection, validation and storage |
| [DnsCache.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DnsCache.kt) | Receiver DNS caching and duplicate query handling on LE Coded |
| [DnsMonitor.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DnsMonitor.kt) | Delayed UDP DNS response notice |
| [FixedCodes.kt](../android/aware/src/main/java/io/github/gys0821/wgni/FixedCodes.kt) | Encrypted storage for fixed codes and the relay PIN |
| [PairCode.kt](../android/aware/src/main/java/io/github/gys0821/wgni/PairCode.kt) | Code generation and service name derivation |
| [AwareLink.kt](../android/aware/src/main/java/io/github/gys0821/wgni/AwareLink.kt) | Discovery, rediscovery and encrypted data path |
| [AutoProvider.kt](../android/aware/src/main/java/io/github/gys0821/wgni/AutoProvider.kt) · [StandbyPolicy.kt](../android/aware/src/main/java/io/github/gys0821/wgni/StandbyPolicy.kt) · [StandbySession.kt](../android/aware/src/main/java/io/github/gys0821/wgni/StandbySession.kt) | Parallel discovery, relay admission and session-bound switching |
| [ClassicLink.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ClassicLink.kt) · [ClassicInquiry.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ClassicInquiry.kt) | Classic socket direction, discovery, SDP queries and retry |
| [ClassicBeacon.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ClassicBeacon.kt) · [ClassicVisibility.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ClassicVisibility.kt) | BLE assistance and visibility status |
| [ClassicDeviceDialogs.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ClassicDeviceDialogs.kt) · [ClassicMemory.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ClassicMemory.kt) | Encrypted, expiring addresses and aliases on B |
| [BluetoothConnector.kt](../android/aware/src/main/java/io/github/gys0821/wgni/BluetoothConnector.kt) · [CodedLink.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodedLink.kt) | RFCOMM, extended advertising, PHY checks and LE L2CAP sockets |
| [CodedPolicy.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodedPolicy.kt) · [CodedProviderPhy.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodedProviderPhy.kt) | S=8 preferences, connection retries and diagnostic signal readings |
| [ClassicBatcher.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ClassicBatcher.kt) | Bounded RFCOMM packet queues and grouping in both directions |
| [ClassicQueueBudget.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ClassicQueueBudget.kt) · [CodedQueueBudget.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodedQueueBudget.kt) · [QueueStats.kt](../android/aware/src/main/java/io/github/gys0821/wgni/QueueStats.kt) | Bluetooth queue limits and producer wait statistics |
| [BluetoothRelay.kt](../android/aware/src/main/java/io/github/gys0821/wgni/BluetoothRelay.kt) | TCP acknowledgement grouping on A |
| [CodedSender.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodedSender.kt) | Long Range ACK priority, per-connection ordering and local send delay on both phones |
| [CodedDnsQueries.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodedDnsQueries.kt) · [CodedTunRetry.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodedTunRetry.kt) | Matching short replies on A and retrying TCP delivery on B |
| [TcpDropWatch.kt](../android/aware/src/main/java/io/github/gys0821/wgni/TcpDropWatch.kt) | Debug-only observation of ACK progress following a final TUN drop |
| [CodedTcp.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodedTcp.kt) | TCP segmentation for Long Range and slow Classic downloads |
| [BluetoothProtocol.kt](../android/aware/src/main/java/io/github/gys0821/wgni/BluetoothProtocol.kt) | Bluetooth service UUID, mutual authentication and encrypted records |
| [LinkService.kt](../android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt) | Standby, retries, VPN setup and cleanup |
| [TimerControls.kt](../android/aware/src/main/java/io/github/gys0821/wgni/TimerControls.kt) | Duration, Relay PIN and alarm access |
| [ShareTimer.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ShareTimer.kt) · [timed_relay.py](../termux/timed_relay.py) | Sharing deadline and relay shutdown |
| [Transfer.kt](../android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt) | Sockets, packet checks and bidirectional transfer |
| [RelaySession.kt](../android/aware/src/main/java/io/github/gys0821/wgni/RelaySession.kt) | Relay ownership and the single reader across a live switch |
| [PeerWire.kt](../android/aware/src/main/java/io/github/gys0821/wgni/PeerWire.kt) | Idle link checks and stop signals |
| [TunnelSession.kt](../android/aware/src/main/java/io/github/gys0821/wgni/TunnelSession.kt) | B’s VPN during recovery |
| [relay.sh](../termux/relay.sh) · [gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay) | Termux relay and outbound sockets |

[Android Wi-Fi Aware](https://developer.android.com/develop/connectivity/wifi/wifi-aware) · [Android VpnService](https://developer.android.com/reference/android/net/VpnService) · [addDnsServer](https://developer.android.com/reference/android/net/VpnService.Builder#addDnsServer(java.net.InetAddress))
