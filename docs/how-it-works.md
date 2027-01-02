# WGNI Aware 0.7.1 · How it works

[Setup](../README.md) · [Per-app VPN](#per-app-vpn-across-wireless-methods) · [DNS](#dns-server-selection-and-response-checks) · [Reconnection](#standby-and-reconnection) · [Sharing timer](#sharing-timer) · [Diagnostics](#connection-log) · [Source](#source)

See the [v0.6.0 release guide](https://github.com/gys0821/wireless_gnirehtet/blob/v0.6.0/docs/how-it-works.md) for the previous Classic search and batching behavior and adaptive LE coding.

**By default, the Termux relay on A connects to the web server when B opens a page.** Android routes those sockets according to Termux’s network settings. The diagram shows ordinary sharing over Wi-Fi Aware. The optional [per-app VPN](#per-app-vpn-across-wireless-methods) adds a separate relay inside WGNI on A for apps selected on B. [Bluetooth setup](#bluetooth-setup) changes how A and B establish the stream before exchanging the session ID.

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

The diagram assumes both devices run the **0.7.1 APK** (version code 42). WGNI [checks idle connections](#idle-link-checks) and [automatically retries](#standby-and-reconnection) after an unexpected disconnection. The [sharing timer](#sharing-timer) adds a local control connection on A. B’s [DNS settings](#dns-server-selection-and-response-checks) still apply.

Open [**Settings → Language**](../README.md#language-settings) to choose **System default**, English, Simplified Chinese or Korean. Android 13 and later sync this choice with the system’s per-app language settings. On Android 11 and 12, WGNI saves it locally. A and B can use different languages. On B, open **Settings → Receiver DNS** to configure DNS for the next VPN connection.

WGNI Aware 0.7.1 uses only the **fixed code** introduced in 0.3.0. If the other device offers a choice, select **Fixed code** on it. Once both devices save a code, A can accept future sessions without generating another one. Tap **Allow connections** on A before B can join. [Fixed code setup](../README.md#fixed-code) · [Standby and reconnection](#standby-and-reconnection)

## 1. How the devices find each other

On A, tap **Allow connections**. WGNI accepts its Android default network if it is validated cellular data or a VPN with `NET_CAPABILITY_INTERNET`. WGNI accepts this VPN capability even when Android has not validated internet access. Wi-Fi alone is unsupported.

**Choosing A’s exit.** Android can route WGNI and Termux differently. To send all forwarded traffic through a VPN, leave per-app VPN off and include both apps in A’s external VPN. In that mode, sharing may continue over mobile data when the VPN disconnects. To separate apps, include WGNI Aware and exclude Termux. Only share with a trusted B because it can reach private services available to A’s relays.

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

### Per-app VPN across wireless methods

This [optional configuration](../README.md#per-app-vpn) starts off. Both devices can select the same method (Wi-Fi Aware, Bluetooth Classic or Bluetooth LE Long Range). A can also offer **Auto · B chooses**. B uses its existing Android VPN to capture traffic. A runs a separate external VPN client. A switch changes the wireless carrier and renegotiates both routes. It cannot grant permission to share a VPN.

```mermaid
flowchart LR
    X["Selected app on B"] --> T["B · WGNI TUN and socket owner lookup"]
    Y["Other app on B"] --> T
    T -->|"Route ID and generation over Aware or Bluetooth"| M["A · WGNI"]
    T -->|"Unknown owner or blocked route"| D["Drop"]
    M -->|"Direct · 0"| R["A · Termux Rust relay"]
    M -->|"VPN · 1"| J["A · Java relay inside WGNI Aware or WGNI Relay"]
    R --> N["Termux network"]
    J -->|"Bound TCP and UDP sockets"| V["Approved external VPN"]
```

**Negotiation.** In step 3 above, B sends a versioned request for `direct` and `android-vpn` in place of the ordinary WG01 acknowledgment. A must have permission to share the VPN. The request contains no app names, UIDs or signing certificates. A checks the requested routes and returns their IDs and supported protocols. An incompatible peer or rejected request cannot silently switch B to ordinary forwarding. The Termux relay and its client ID remain necessary even if B selects every listed app.

**Turning per-app VPN on or off.** On a fixed, enhanced Wi-Fi Aware stream, B can end the current transfer with control byte `0x0d` at a frame boundary. This includes the ordinary WG01 stream. B detaches the sender and keeps its TUN open. A listens again on the same Aware data path. On fixed Bluetooth, both peers must first advertise support in WGB2. They use the same terminal control and authenticate a new RFCOMM or LE CoC connection before exchanging a fresh WG01 window and grants. Auto uses the authenticated WG03 standby path. B checks the pinned sharing window on the replacement stream and sends either an ordinary acknowledgment or a fresh route request. Existing route IDs, queues and socket-owner decisions do not carry over. A keeps the original sharing permission and approval policy. The control cannot approve an exit. A denied live request pauses all forwarding on B until a retry or explicit switch to Termux. When enabling VPN on a live connection, three failed attempts also restore these controls. Ordinary radio recovery can still retry automatically.

**Editing an active list.** B checks the new selection on a worker. It keeps the same stream, TUN and route generations. For a UID with the same route and verified package identities, B preserves existing bindings, pending outgoing packets and queued UDP replies in order with their original deadlines. An owner lookup for an app that moved cannot hold up the remaining selected apps’ UDP replies. A suspended approval cannot transfer queued work to a fresh policy.

B retires bindings for changed UIDs and cancels their pending DNS observations. It also retires pending DNS on loss of a route generation. A retired request never counts as a successful answer. B discards moved application data and queues only TCP reset metadata for the retired connections, up to 128 entries per path. The existing writer attempts one cleanup per turn, notifying Android through the original TUN attempt and A through the old approved route. The empty resets let the VPN relay release sockets without waiting for their idle timeout. A newer binding supersedes a queued reset. Cleanup is best effort under congestion. A UDP tuple cannot migrate to a different route. Use a fresh socket. Editing an inactive list does not send a control.

**Route state.** Both routes start blocked. B waits for the initial Direct ready frame before allowing packets through the sender. The VPN route has a separate gate. A advertises each route’s availability separately. Data in either direction carries a seven-byte header with a frame type, a 16-bit route ID and a 32-bit generation number. A change of generation invalidates older traffic for that route. WGNI strips the header before handing a packet to a relay or TUN. Classic can pack several individually tagged IPs into one encrypted record. It skips stale members and credits only completed writes. On Long Range the sender accounts for the route header on every TCP fragment and checks the grant and flow before each write. A withdrawal can interrupt a split packet. The writer also checks for pending route state changes between fragments.

**App identity.** B stores the selected package names and signing information, then resolves their UIDs for the active session. B checks socket ownership for new TCP connections and each UDP datagram, and rechecks the owner of UDP replies. Unresolved packets are dropped. Different apps sharing a UID use the same policy. System DNS and delegated requests follow the owner of the actual socket. A trusts B’s route choice and cannot identify the originating app. On replacement of a selected package, B retires the sender and retains the existing TUN. Automatic recovery requires matching package, UID and signing identity plus fresh route negotiation. Removal or a failed check pauses forwarding. Three consecutive owner lookup exceptions also pause forwarding. An Android permission error remains terminal.

**Outbound limits on B.** B can hold up to 256 packets and 512 KiB. The 100 ms owner deadline begins before Android resolves the owner. On Aware it also bounds time to start forwarding. On Classic and Long Range a queue wait can trigger up to two fresh owner checks on the original flow. The UID, verified app identities and route generation must still match, with no break in approval. The sender discards work aged two seconds or more before starting a write. A late lookup still invalidates conflicting owners, then B discards expired work before copying it into the queue. Android may take longer than 100 ms to return. A new flow can queue eight packets. An existing binding can queue up to 16 while pressure is low. An established UDP flow that has already sent data can queue up to 32 when its oldest pending packet is younger than 5 ms. New admissions fall back to 16 at 128 packets or 256 KiB, then eight at 192 packets or 384 KiB. Growth resumes after draining below 160 packets and 320 KiB, then below 96 packets and 192 KiB. A head age of 20 ms also limits the flow to eight. These transitions preserve queued data, the TCP opening reserve and the original TCP recovery thresholds.

**UDP replies on B.** On a routed transfer, the peer reader keeps processing TCP and route state while a separate worker for each route rechecks UDP owners in arrival order. Each route can hold 256 replies or 384 KiB, counting the one under review. Each reply has 100 ms including queue time and the live Android lookup. A full queue or timeout discards the reply. The final nonblocking TUN write requires the original owner, flow binding, route generation and TUN attempt, with current approval for that same app and route. An observed change of UDP owner still isolates the tuple. Android UID checks cannot distinguish a socket that changes hands and returns to its first owner entirely between observations.

**Sharing a queue on A.** For traffic arriving from B, each mixed route keeps the last eight of its 64 waiting slots available to TCP. The Java VPN relay reserves eight of its 256 input slots in the same way. All waiting packets count toward each threshold. UDP may be refused earlier during a burst. TCP data can use the reserve, so new connections may still fail when TCP fills the queue. Both input queues preserve arrival order. New VPN destinations can wait for a bind while established connections continue.

**Flow limits.** One quarter of the shared outbound budgets and the 8,192 active UDP slots is reserved across eligible routes. UDP entries expire after 120 seconds. The VPN TCP relay allows two hours of inactivity and recognizes valid idle probes. The route tables allow another minute for a final reset. During TUN congestion a VPN TCP reply gets at most one 1 ms retry from the shared retry budget, subject to the same binding and approval.

**VPN checks on A.** A tracks the confirmed default Android VPN, its internet capability, Android’s blocked status and its IPv4 routes. The approved address set may consist of several unicast prefixes. A drops destinations outside that set. On Android 13 and later a reported IPv4 exclusion or other non-unicast route blocks the VPN route. Before announcing readiness, A verifies that it can bind both TCP and UDP sockets. It also binds each real destination socket to the approved network before connecting. The Java relay has separate budgets of 64 TCP and 64 UDP sockets, including pending binds.

**DNS sockets on A.** Both the built-in VPN relay and WGNI Relay use the same policy. A resolver can see a different source port for every query. Keeping every answered socket open for two minutes can exhaust the UDP budget even when the resolver replies immediately. The relay tracks up to 16 outstanding transaction IDs on each standard single-question UDP/53 socket. Once all have answers and no writes remain, the socket expires after five idle seconds or can be reclaimed earlier under pressure. Unanswered queries, mixed traffic and tracking overflow keep the ordinary 120-second idle timeout. Up to eight additional sockets can open for DNS queries if the ordinary budget stays full. These rules leave the route bindings and owner checks on both devices intact.

**Long Range with per-app VPN.** An adaptive byte budget bounds queued data. A reserved ACK and a reserved DNS slot allow progress when data saturates the queue. Priority is bounded by credits and order within each flow. B checks the configured resolver only to identify DNS for scheduling and short TUN retries. The shared DNS response cache and query merging are disabled for routed traffic. A keeps DNS hints local to a route generation. Slow links may require extra UID checks and can still lose packets when the deadline expires.

**Bluetooth VPN TCP.** A counts queued and in-progress replies against a variable pressure threshold. Classic uses 3–24 KiB. Long Range uses half its current byte budget, capped at 12 KiB. The VPN TCP relay limits unacknowledged bytes to 24 KiB for one flow and 12 KiB per flow for several. While a segment awaits local output, the sender suppresses duplicate retries. The first ACK timer after a completed write uses a 1–4 second estimate with bounded backoff on loss. An outstanding local handoff has a 12-second limit. These controls apply to both routed Bluetooth methods.

**Opening VPN sockets on A.** One worker per active relay prepares unconnected TCP and UDP sockets in order, with two workers available across relay generations. Preparation has a two-second deadline including wait time. Pending sockets count against the flow limits. At most 248 UDP packets can wait across all pending sockets and the socket currently draining. The relay drains up to 32 per turn in order while servicing existing connections. It checks the original grant again immediately before connecting. On cancellation, expiry or loss of approval the socket cannot join another generation. An expired or canceled bind releases its place in the relay queue immediately. A worker that is still inside Android retains its own socket until the call returns. The spare worker can prepare a new destination in the meantime. If both workers are blocked, pending requests can still time out. A genuine VPN binding failure still blocks the VPN route.

**Loss and reapproval.** A revokes the current VPN route on loss, replacement, changed coverage, Android blocking or a binding failure. A closes the old VPN sockets. The Direct route can continue while the relay and wireless link are healthy. On B, selected traffic stays blocked while WGNI’s VPN is running. Once the external VPN returns, A can tap **Settings → Per-app VPN → Approve current VPN**. A new generation requires fresh sockets. A reused UDP address and port combination can remain blocked for the rest of the transfer attempt.

**Automatic reapproval.** In **Settings → Per-app VPN → A · Provider**, permission to share starts off. **Automatic reapproval by default** starts on and controls the initial state of **Automatically reapprove during this session**. The dialog appears with that choice only when the current VPN is available. A must confirm the VPN for each new session. Changing the checkbox in the dialog leaves the stored default intact. Starting without an active VPN grants no automatic approval.

The external client must restore the VPN first. After Android reports a usable candidate, WGNI compares its IPv4 coverage and available owner UID with the initial approval. WGNI checks again after about one second. If checks or binding fail, the next waits are two, four and eight seconds. After repeated failures, manual approval or a change in network conditions may be needed. Successful manual approval and stopping sharing both end automatic reapproval for the current session.

Android can hide a VPN’s owner. When it does so for both observations, a different VPN with the same IPv4 coverage can qualify. WGNI cannot verify the server, account or routing inside the external VPN. **B’s protection ends when its WGNI VPN closes**, including after permission loss or process termination. See [the two-device tests](aware-test.md#12-test-per-app-vpn) before relying on either exit.

### Separate socket ownership on A

The provider fixes the relay choice at the start of sharing. Direct and the wireless protocol stay unchanged. By default the VPN Java relay runs in WGNI Aware. With **Separate VPN data usage**, the same engine runs in a bound service in the optional WGNI Relay APK. Its Android UID owns the outbound TCP and UDP sockets. Moving the sockets changes what Android can attribute to each UID. The OS and external VPN determine the final counters.

WGNI Aware checks the paired package, signature, service permission, protocol version and distinct UID. A signature permission protects the service. The service checks the calling UID against the expected signed client for each request. A single Binder transaction transfers a private socket endpoint, the approved network handle, a digest of the normalized IPv4 ranges and the Bluetooth Classic mode flag. No listening port or additional VPN service is involved.

The companion checks its own default VPN, internet capability, block status and IPv4 coverage, then binds a TCP and a UDP test socket before reporting readiness. Both apps filter destinations against the approved ranges. The helper binds every outbound socket to that VPN and watches for loss or changes independently. Disconnection, invalid framing or revoked approval retires the channel. The existing reapproval rules apply to a fresh channel. No packet falls back to another backend.

The duplex channel carries framed IPv4 packets and control messages. Each direction has a bounded write queue with space reserved for control. Classic read pauses and wireless write completions cross the channel so the TCP engine can account for local queuing. An ACK or a closed flow cancels the corresponding pending write. Relay statistics are sampled asynchronously and may trail the current flow counts.

### Receiver selection and switching

Set A to **Auto · B chooses**. Manual selection on A continues to use WG01 and older Wi-Fi Aware peers can still use the original unframed session. B also understands WG02 providers and their older request and reply controls. Direct switching requires WG03 on both devices.

1. A accepts initial discovery using the shared code. Each candidate gets an independent 32-byte token. The first four bytes identify support for assisted search (ASCII `WGP1`). A route-capable session adds `WGR2` in bytes 4–7 and retains 24 random bytes. The original probe-only form retains 28 random bytes. Over the encrypted connection A sends the WG03 marker, the 8-byte sharing window, a method bitmask (Aware 1, Classic 2, LE Coded 4) and that candidate’s token. B acknowledges ordinary sharing with byte 1. For per-app sharing B requires `WGR2` and requests both routes instead. Only one authenticated candidate can claim the initial relay. Only that candidate’s token can be used for handovers.
2. A opens standby listeners for the other permitted radios. Each method uses a distinct credential derived from the token with HMAC-SHA256 over `WG03/standby/<method>`, encoded as unpadded URL-safe Base64. The token stays in memory. The discovery identifiers omit the token, window and sharing code.
3. When B chooses a method, B starts discovery on that radio. Byte 7 on the old link is an optional request to increase standby activity. It has no reply and carries no method selection. Even if byte 7 is lost or blocked, the authenticated connection on the selected radio serves as the actual request. B checks the window and token before accepting the new path. A refuses legacy discovery on standby listeners.
4. With a probe-capable token B also tries each other mutually available, permitted standby method once. If the original link drops during selection, it can join the search too. Each probe uses the encrypted standby credential for its own method. After checking the pinned window and token, B sends byte 8 and the target bit in place of the window ACK. A replies with byte 9, refreshes standby and reopens the helper. A probe never claims a relay or a TUN. Older WG03 tokens keep the ordinary selection and boost behavior.
5. During negotiation, the original relay can carry traffic. A creates a new relay client after authenticating the candidate. B waits for its relay ID, updates the VPN route and attaches the existing TUN to the new packet pump. It sends READY (byte 2) before sending packets. A promotes only a candidate that completed this step. The same Termux process and timer remain active. A new relay client can interrupt existing TCP flows.
6. For per-app routing the token, window, method and route grant must all match before B gives the new stream its TUN. A appends `0x0e` to the relay client ID to indicate preparation. B attaches a closed sender and returns READY. A retires the previous writer and publishes the new route states. Until the Direct state arrives and the policy is checked again, B discards packets. The VPN route still needs its own positive state. A failed candidate cannot reuse another stream’s grants, queue or UID bindings.

**Cancellation and scan limits.** B can cancel until the main thread accepts the new VPN route. The service closes the candidate, its helpers and pending retries, then keeps the existing connection or resumes recovery on its original method. Late callbacks cannot replace a newer selection. On a WG02 peer, an ACK already in flight can require reconnecting on the original method with the negotiated rollback secret.

Helper attempts time out after 28 seconds or end when the selection ends. If both Bluetooth modes need discovery, the selected mode has a three-second head start. The other Bluetooth search stops when socket setup starts. B shares its LE scan budget across Long Range discovery, fixed-code recovery, switches and Bluetooth helpers. B limits scan starts to five in 30.5 seconds and defers optional helpers sooner to reserve slots for the selected method. If Android reports that B is scanning too often during Long Range setup, B waits 30.5 seconds before scanning again.

**Standby cost.** Wi-Fi Aware uses solicited publishing. Classic keeps its RFCOMM listener open and can advertise and scan over BLE at reduced power. A starts an outgoing Classic search only when it receives a matching reverse advertisement. LE Coded requests a 1 s advertising interval during low-power standby and 100 ms during fast standby. A retries failed standby listeners after 30 s or 2 s respectively. Android may briefly suspend advertising to change its parameters.

Each phone checks the current transfer about every five seconds. A blocked write can trigger a warning after ten seconds on LE Coded or five seconds on Wi-Fi Aware and Classic. All methods use the same thresholds for a silent peer (30 seconds) and sustained one-way traffic on B (15 seconds). Degradation shortens retries for failed listeners. On Wi-Fi Aware and Classic it also raises standby activity and B can send a hint every 15 seconds. On an active LE Coded path a warning alone leaves the Classic BLE helper at low power. Manual switching, incoming hints from older peers, authenticated probes and actual loss still enable fast standby. Hints last 30 seconds. Local degradation clears after 20 seconds of healthy observations. Standby changes alone never switch a working link.

**Recovery.** Each device counts up to 90 seconds from local detection of an unexpected disconnection. A keeps the same credentials for available radios, including the previous method. By default B retries the previous method until the user chooses another. A manually requested target has up to 45 seconds for discovery and negotiation within the remaining recovery period. If the old link is healthy, failed discovery leaves it in use. When recovery expires, A returns to normal standby and B resumes normal retries. A deliberate stop, VPN revocation or sharing deadline can end the session earlier.

**Switch automatically on disconnect.** This optional setting on B applies after an authenticated WG03 connection drops. If the original method is usable, B gives it an eight-second head start. If a Long Range retry has already found A, B can wait up to 12 seconds from the start of negotiation for the PHY check and socket setup. A scan without a match gets no extension. B also lets an authentication handshake in progress finish within its deadline.

B tries other methods in order of preference — Wi-Fi Aware, Bluetooth Classic, Bluetooth LE Long Range. It allows up to 35 seconds for the first alternative when another one is usable and up to 45 seconds for the last one. Each candidate must be in A’s offer and available with B’s existing permissions. Classic can use a [saved device](#reusing-a-classic-device). B checks the same sharing window and token as for a manual switch. A manual choice or cancellation takes priority. All attempts share the original 90-second recovery period. This also applies to a radio loss during a routing change. Once the deadline expires with per-app VPN enabled, B keeps the TUN and pauses traffic. An explicit retry can discover A again with the original code. The original sharing window is still required. A new sharing session requires a new connection.

### Bluetooth setup

Bluetooth replaces steps 1 and 2 above. A and B derive service UUIDs using HMAC-SHA256 over method-specific labels with the shared code or the selected method’s standby credential. The initial UUID is observable and repeats when the same fixed code is reused. Choose a randomly generated code and share it only with the intended peer.

#### Classic discovery

At sharing start, A requests up to five minutes of visibility if needed. In **Settings → Bluetooth → A · Provider**, **Start without visibility (saved B)** skips this request in either Auto or Classic mode. A registers its service UUID with an RFCOMM listener. Visibility can expire while the listener remains open. A can renew it manually. B may also offer temporary visibility when you connect over Classic or explicitly switch to it. Declining B’s prompt leaves ordinary discovery available. Background retries never open visibility prompts.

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

With **Connect to saved device** enabled under **Settings → Bluetooth → B · Receiver**, B can try the selected address at the start of a Classic connection or switch when Android is free to connect. The first saved-address attempt gets up to eight seconds to open the socket before falling back to discovery. A saved address cannot bypass authentication or a sharing-window check.

#### Bluetooth LE Long Range

**Discovery.** A advertises its service UUID and dynamic channel number (PSM) using connectable extended advertising. It requests high transmit power and LE Coded on both the primary and secondary advertising channels. Since 0.6.2, the initial advertising interval is nominally 100 ms (`INTERVAL_LOW`), compared with 250 ms in v0.6.0. The [standby intervals](#receiver-selection-and-switching) stay the same. More frequent advertisements give B more chances to discover A and can use more power while waiting. When Auto initially offers both Bluetooth methods, A opens RFCOMM immediately and runs the Classic BLE helper at low power for the first eight seconds or until the Coded listener fails. This can delay discovery by Classic peers.

**Connection checks.** Each stage is subject to the remaining setup or recovery time.

1. B checks both advertising PHYs and allows up to 15 seconds per GATT connection attempt. For a timeout or certain transient errors before PHY confirmation, including Android status 147, B retries the same device once after 800 ms without scanning again.
2. B has ten seconds to verify the negotiated transmit and receive PHY. B retries once after 1.5 seconds for a transient read error or after three seconds for a missing response, within the same deadline. When two reads overlap, a late failure from one can still be followed by a valid response from the other. Both directions must report LE Coded.
3. B allows up to ten seconds to open the LE L2CAP connection-oriented channel (CoC). It keeps GATT open and stops the link if Android confirms a different PHY in either direction.

B can restart discovery after transient failures before the socket opens. It reads the channel number from a fresh advertisement. The [scan limits](#receiver-selection-and-switching) still apply. Retries and scan delays count toward the original two-minute initial setup deadline. Authentication and the sharing window checks still apply to every connection.

**Transmit coding.** The [0.6.1 base build](https://github.com/gys0821/wireless_gnirehtet/tree/87e113e122270b458ee792d9b67fa60cccf1f7d8) adjusts its requests between S=2 and S=8. Since 0.6.2, both phones request **S=8** regardless of signal strength or traffic. B sets its preference during GATT setup and sends an encrypted S=8 hint when both peers support hints. Once the peer authenticates, acknowledges the sharing window and wins admission, A starts the S=8 request asynchronously before opening the relay. Activation also triggers the request if it has yet to start. A keeps its S=8 preference even when an older B sends no hint or requests S=2. These rules also apply after a switch through Auto.

A uses a GATT server on the existing connection. If Android omits the peer notification, A tries the preference after five seconds and can reapply it when the notification arrives. A can retry a transient registration or preference failure once after five seconds. A blocked registration does not start a second worker. Failure to apply this optional preference does not relax B’s mandatory PHY check.

B can repeat its local S=8 request once after a congestion or generic failure callback. It waits at least five seconds, requires the same verified GATT connection and an active transfer, and skips stalls and outstanding RSSI reads. A successful update, an unsupported request, a connection change or 30 seconds without a suitable opportunity cancels the retry.

**Diagnostics.** A shows the last valid advertising power reported by Android. This value applies to advertisements only. B records the first matching advertisement’s signal and discovery time for each scan attempt. B reads signal strength (RSSI) about every five seconds for display. It skips optional reads while writes have stalled for five seconds or the peer has been silent for 20 seconds. After repeated misses B waits 10, 20 and then 30 seconds between attempts. A valid reading restores the usual cadence. WGNI requests neither high connection priority nor a larger ATT MTU. B can display an ATT MTU reported by Android after PHY confirmation. User traffic runs over CoC, which has separate packet size limits.

Android confirms LE Coded but does not reveal which coding scheme each controller applies. S=8 may trade throughput for range. No distance is guaranteed. [Test both directions and discovery at a distance](aware-test.md#11-compare-le-long-range-downloads-and-uploads).

#### Authentication

Once a Bluetooth socket opens, both peers allow up to 35 seconds for the Long Range handshake and 20 seconds for Classic. These limits also apply in Auto and on standby connections. B allows up to 45 seconds to find and open a Long Range standby path. An earlier session or handover deadline still takes priority.

Both methods use Android socket APIs that allow unpaired devices. WGNI supplies authentication and encryption at the application layer. Each WGB2 greeting carries a 32-byte challenge. Long Range peers that support coding hints start with the six ASCII bytes `WGCOD1`. An optional `WGAWR1` marker starts at byte offset 0 for Classic or 6 for Long Range. Classic can advertise `WGRTE1` at offset 6 and Long Range can advertise `WGR2` at offset 12, even without a control link. Mutual support allows route negotiation and refresh. Sharing still requires consent on A. The remaining bytes are fresh random data, at least 16 bytes per peer. Each peer verifies the other role’s HMAC-SHA256 proof over both greetings, using the existing `WGB2/<method>/fixed/` prefix. B sends a coding or control link request only when both peers advertised the corresponding support.

WGB2 uses HKDF-SHA256 to derive separate AES-256-GCM keys for each direction. An authenticated two-byte length and implicit per-direction sequence number protect each record. A failed proof, invalid record or tag ends the transfer. There is no fallback to the earlier paired protocol.

Each direction reuses fixed buffers. One socket read can supply the length and ciphertext for several records. The receiver authenticates each record separately before delivering its contents. A sends the fields of its WG01, WG02 or WG03 greeting together, then waits for B's reply as before.

Session IDs, relay IDs, IP packets, heartbeats and stop signals all run inside the encrypted stream. Nearby observers may see device identifiers, the service UUID, lengths and timing. A weak code can be guessed offline. The shared-code protocol has no forward secrecy. Use a randomly generated code and change it on both devices if it may have been exposed.

After authentication the devices continue at step 3 with the same session, relay, VPN, DNS monitoring and heartbeat protocol as Wi-Fi Aware. Bluetooth sockets operate outside the IP network. The diagnostics show the selected method and channel, and the receiver reports the initial LE Coded check. See the [device test guide](bluetooth-test.md).

#### App connectivity on B

RFCOMM and LE CoC sockets have no Android `Network`. A VPN can carry working internet traffic while [getActiveNetworkInfo](https://developer.android.com/reference/android/net/ConnectivityManager#getActiveNetworkInfo()) reports no connected underlying network. One example of a client using this check is [AndroidX Media3](https://github.com/androidx/media/blob/release/libraries/common/src/main/java/androidx/media3/common/util/NetworkTypeObserver.java). Other clients can use different criteria. WGNI samples its own VPN ownership, Android internet and validation capabilities, and legacy connectivity independently. The optional HTTPS test measures actual access to one site.

Since 0.6.2, fresh installations start with the control link off on both devices. To enable it before connecting, turn on **Allow Wi-Fi Aware control links** on A and select **Wi-Fi Aware control link** on B. The selection applies to both Bluetooth methods, including sessions with Auto on A.

##### Wi-Fi Aware control link

1. If both peers advertise the feature, a separate HKDF expansion of the WGB2 session key material uses the label `Wi-Fi-Aware/companion/v1` with the same `WGB2/<method>/fixed/` prefix. The resulting unpadded URL-safe Base64 string is the Aware passphrase. This session credential is independent of the standby credential and stays in memory.
2. After Bluetooth admission and VPN attachment, B checks the legacy result. While a connected default already exists, B only repeats a local check every 20 seconds. When the result is offline, B sends encrypted control byte 9 to A. The devices request a peer-specific, PSK-protected Aware path with a 25-second setup limit.
3. A listens on its scoped Aware IPv6 address at TCP port 31419 and verifies the peer address. B binds and protects only the control socket. Both sides prove knowledge of their session secret with fresh challenges and role-specific HMACs. B repeats the exchange every 20 seconds. No user traffic, relay IDs or DNS requests use this socket.
4. After the first authenticated exchange, B reports the live control network through [VpnService.setUnderlyingNetworks](https://developer.android.com/reference/android/net/VpnService#setUnderlyingNetworks(android.net.Network%5B%5D). Android controls validation and the result visible to each app. The existing TUN, Bluetooth packet stream, DNS and relay remain in use.
5. If the control path drops, B restores the ordinary Bluetooth setting (`null`) and makes one delayed attempt to restore a previously working control link. A successful manual HTTPS test can trigger another attempt. A switch releases the control path for discovery. Cancelling the switch allows the original link to request it again. VPN recovery still declares an empty network list while disconnected.

The Aware control path consumes extra Wi-Fi power and can have less range than Bluetooth. It requires Wi-Fi Aware support and permissions on both devices. Before connecting, either side can turn it off in its role tab under **Settings → Bluetooth**.

## DNS server selection and response checks

Before connecting on B, open **Settings → Receiver DNS**. Choose a preset or enter one or two IPv4 addresses under **Custom**, then tap **Save**. DNS settings are read-only during a session. See [available servers and input rules](../README.md#dns-settings).

B reads each octet as decimal, strips leading zeros and saves duplicate addresses only once. When B creates the VPN, it calls `VpnService.Builder.addDnsServer()` for each saved address. The default is `8.8.8.8` alone. If you choose other servers, WGNI registers only those addresses. Android chooses which server to query and in what order. Invalid saved addresses disable **Connect** on B or trigger `DNS_CONFIG` at startup. Save a valid selection and reconnect.

**Private (RFC 1918) and CGNAT (`100.64.0.0/10`) DNS servers** require version 0.4.1 or later on both devices. A’s network must have a route to the server. Packets to these ranges are forwarded on every port, so a paired B can reach any internal host that A’s relay can reach.

WGNI excludes `0.0.0.0/8`, loopback (`127.0.0.0/8`), link-local (`169.254.0.0/16`) and addresses whose first octet is 224 or higher. It also excludes B’s TUN address `10.0.0.2` and `10.0.2.2`, which gnirehtet maps to A’s loopback. Version 0.4.1 also accepts documentation and test address ranges excluded in 0.4.0. Saving an address does not verify server reachability.

Forwarded DNS queries follow the same rules as other IPv4 packets. A’s relay forwards ordinary DNS to the selected server on UDP or TCP port 53. With per-app VPN enabled, a system resolver’s socket can follow Direct even when the requesting app uses the VPN. All three methods encrypt the link between A and B. Choosing an address alone does not encrypt DNS traffic beyond A. Android Private DNS and apps using DNS over HTTPS (DoH) may handle queries differently.

**Long Range DNS cache.** With per-app VPN off on LE Coded, B temporarily holds DNS questions and answers in memory for this connection. It combines identical plain UDP queries to the same configured resolver, including basic EDNS0 requests with the same advertised size and no options. While a query is queued, a duplicate normally joins the same request. The retry interval starts when the local write completes. The first retry uses twice the recent smoothed round-trip time for that resolver, clamped to 3–6 seconds. Without a fresh sample, or after a retry, B uses six seconds. Only a new query from an app can trigger forwarding. WGNI never generates a DNS retry on its own. Each caller receives a reply with its own port and transaction ID.

B reuses up to 512 positive answers for the shortest record TTL or five minutes, whichever comes first. A cache hit reports the remaining lifetime. Zero-TTL, negative, truncated and error replies stay out of the cache. Changing connections clears the cache. Wi-Fi Aware and Classic forward queries directly.

**Diagnostics.** B tracks up to 128 pending forwarded IPv4 UDP port 53 queries to its configured servers in memory. It matches replies by server, client port and DNS transaction ID after writing them to TUN. Repeated requests with the same key keep the original deadline. The monitor ignores TCP and encrypted DNS and never collects query names or generates traffic.

After eight seconds without a match, B shows **Connected · DNS response delayed** and keeps the VPN open. Entries expire after 30 seconds. A matching valid answer can clear the warning after all overdue requests are resolved or expire. On Long Range, B also waits for five seconds without another overdue query. It still counts every slow query individually. Expiry by itself cannot clear a warning. A negative answer such as `NXDOMAIN` counts as a valid response. Resolver errors such as `SERVFAIL` and `REFUSED` count separately, even when the response arrives quickly.

Long Range diagnostics show P50, P95 and maximum latency over the last 128 matched network responses delivered to the VPN. The latest breakdown separates B’s queue and local write from the remaining time to delivery. The latter includes both the external DNS path and the return over Bluetooth. If the reply races the write completion, the breakdown is unavailable. Cached and coalesced copies never contribute latency samples. A DNS reply dropped at the VPN retires the tracked request and counts as a local drop.

## 3. One round trip to a website

The first diagram follows a browser on B making an HTTPS connection over TCP port 443 with per-app VPN off.

1. **B captures packets.** WGNI sets the TUN address to `10.0.0.2/32`, the IPv4 default route to `0.0.0.0/0` and the MTU to 1,500 bytes. Android routes IPv4 packets from apps using the VPN into TUN.
2. **B sends packets to A.** B writes allowed IPv4 packets back to back on the encrypted stream. A reads the Total Length field of each IPv4 header to separate packets and checks the packets again before forwarding them to the local relay.
3. **A contacts the server.** The relay identifies each flow by protocol, source and destination addresses, and both ports. For a new TCP flow it opens a socket from A to the web server. It reuses that socket for subsequent data in the flow. UDP flows use UDP sockets. With HTTPS, TLS protects the data all the way from the browser to the web server.
4. **B receives the response.** The relay builds IPv4 packets for B’s original flow. A sends them back to B, which writes them to TUN. Android delivers the response to the browser.

**Bluetooth uploads and TCP acknowledgements.** When B uploads data, gnirehtet writes it to the destination socket and returns TCP acknowledgements (ACKs) to B. A can pack consecutive 40-byte ACKs already in its loopback read buffer into a single encrypted record. Classic limits a group to eight. Long Range groups up to four from the same TCP connection and sends an ACK at the start of a fresh buffer in its own record. Neither method waits for another ACK to complete a group. WGNI preserves every ACK, including duplicates and window updates. Only unfragmented IPv4 packets with just the TCP ACK flag, no options and no payload qualify.

Each extra ACK in a group saves one two-byte length and one 16-byte authentication tag. Eight ACKs use 338 bytes instead of 464 on the encrypted stream. This saving applies to those ACKs only. The effect on overall speed depends on how often they arrive together and how busy the Bluetooth link is. B still reads packets by IPv4 length and writes each separately to the VPN. This works with earlier WGB2 receivers.

**Classic uploads and downloads.** Each phone can queue up to 65,535 bytes while the previous buffer goes out over RFCOMM. At the start of a new burst, the sender can wait up to 1.5 ms to group complete IPv4 packets. It preserves their order and sends groups of up to 3,942 plaintext bytes in one encrypted record. A larger packet travels alone. Queued control signals can run between groups. On A, a pure ACK ends the wait immediately. It can share a record with data already queued in either order. The limit of eight applies to each consecutive run of pure ACKs. After a successful write, A counts 18 bytes saved for each ACK after the first in each run within the record. The counter excludes savings from combining data with ACKs.

**Long Range downloads.** A checks headers and checksums before splitting large TCP packets from gnirehtet. Only ordinary ACK or PSH+ACK data without options or fragmentation qualifies. The limit per resulting IPv4 packet starts at 1,500 bytes including headers. Repeated slow writes can lower it to 1,024 and then 768 bytes. Sustained faster writes raise it again.

A can trim the current limit by up to 32 bytes to fit the encrypted record, including 18 bytes of WGB2 overhead, to a multiple of the CoC transmit size. It keeps at least 768 bytes and requires fewer estimated socket writes with the same number of TCP segments across the remaining data. The displayed limit is the adaptive upper bound.

Shorter writes give waiting controls a chance to run between segments and let B deliver part of a response to TUN sooner. They also cost more header and authentication bytes. Splitting preserves the TCP byte stream and leaves UDP packets, uploads and the 1,500-byte VPN MTU unchanged. [Compare downloads and uploads](aware-test.md#11-compare-le-long-range-downloads-and-uploads) on the same two phones.

**Long Range ACK priority.** Each phone allows up to 32 pending records. The initial 32 KiB budget adapts to roughly two seconds of completed bulk writes, in steps of 4, 8, 16 and 32 KiB. Two faster sampling windows are needed to grow one step. One extra pure ACK group and one eligible DNS packet can enter a full queue independently. An oversized packet can enter an empty queue. A reads from the relay and B reads from TUN. Between packets, or between segments of a large download on A, a pure ACK can pass queued traffic from another connection. Each phone sends at most one such record before resuming the oldest data. B sends one ACK per record. Each TCP connection keeps its original packet order, including any segments still pending on A.

For example, during a download A can return an ACK for a separate upload before the entire download packet has gone out. The sender cannot interrupt a write already in progress. This scheduling affects established Long Range transfers only. It leaves radio power and discovery unchanged.

**DNS and connection setup.** When no eligible ACK is waiting, B can promote a UDP/53 query to a configured resolver. A can promote a matched DNS reply or a 40-byte SYN-ACK. DNS messages up to 512 bytes qualify. A matches reverse endpoints and transaction ID once against up to 128 queries less than 30 seconds old. A priority record spends its encrypted size from a 558-byte budget. SYN-ACK bursts also retain a 256-byte limit. Each ordinary write restores one eighth of its encrypted size, rounded down. Unknown headers, fragments and earlier packets in the same flow prevent overtaking. A packet already being written or still unread cannot be rescheduled.

**VPN queue pressure on B.** On Wi-Fi Aware and Long Range, B retries TCP replies from the Termux relay when the nonblocking TUN is full. Long Range also retries UDP DNS replies from configured resolvers. With per-app routing on Wi-Fi Aware and Bluetooth Classic, a matching reply to a pending query can use the same retry budget. B rechecks the owner, approval and binding on every retry within the original 100 ms deadline. The attempts at 1, 4 and 12 ms share a 24 ms wait budget per one-second window, including cached and coalesced answers. A waiting thread releases the VPN lock and never retries on a replacement path. The Java VPN relay handles its own TCP retransmissions. Only final drops count toward the VPN drop total. The DNS delivery counters are a subset of VPN statistics.

**IPv6 and IPv4.** Wi-Fi Aware uses a TCP connection over IPv6 between the devices. Bluetooth uses its own sockets. In both cases the app traffic is IPv4 TCP or UDP. WGNI filters out packets with IPv4 options, fragments, ICMP, and loopback traffic. This is why `ping` is unsuitable as a connectivity test.

## Idle link checks

WGNI enables TCP keepalive (`SO_KEEPALIVE`) on Wi-Fi Aware sockets. With 0.4.2 or later on both devices, either side queues a `PING` after **20 seconds without receiving anything**. The peer replies with a `PONG`. Ordinary packets and heartbeat signals from the peer both reset the idle timer. With 0.7.1 on both devices, Long Range allows four 15-second waits for a reply. Classic and Wi-Fi Aware allow three 10-second waits. If Android reports a lost data path first, WGNI acts immediately.

A `HEARTBEAT` failure normally occurs about 80 seconds after the last incoming packet on Long Range and 50 seconds on Classic or Wi-Fi Aware. If a Long Range `PING` takes at least a second to leave the local sender and finishes during the last wait, the peer can still get up to 15 seconds to reply. This allowance ends by 95 seconds after the last incoming frame under normal scheduling. A write that stays blocked gets no extension.

During an active WG03 Long Range connection, after 50 seconds without input and at least two completed unanswered PING writes, A can reopen a low-power Long Range standby listener using the same session credential. Input on the original link retires an unclaimed listener at the next check. A keeps the original relay until the admitted replacement sends READY. Controllers that cannot listen or advertise concurrently fall back to regular recovery. Heartbeat and recovery deadlines stay unchanged.

A blocked local write can prevent queued checks from going out. The diagnostics count completed `PING` writes and received `PONG` signals for this connection, so a timeout can occur before all queued checks have been sent. If power saving delays a check, WGNI counts only one interval. If Android ends only discovery, WGNI keeps using the established data path and socket while they remain healthy.

The data and control writers take turns in queue order. A waiting control can run after the current packet or batch finishes, including during a sustained download. A blocked socket still has to return or close.

WGNI inserts heartbeat, switch, coding and stop signals only between IPv4 packets on the encrypted peer stream between A and B. The receiving app consumes these signals locally. They never reach B’s VPN, the Termux relay, DNS resolvers or internet servers. Legacy sessions without control support skip these signals and B’s automatic recovery.

## Standby and reconnection

A accepts one receiver at a time. The table below assumes both devices run 0.7.1.

| Action or event | What the app does |
| --- | --- |
| On both devices, tap **Set code** | On A, tap **Generate** or enter 16 characters, then tap **Save**. Save the same code on B. Neither device needs to discover the other yet. |
| Tap **Allow connections** on A after preparing the relay | The foreground service listens on the offered methods and monitors WGNI’s default network. By default, A waits indefinitely. A sharing timer limits the entire session. |
| Tap **Connect** on B | B begins discovery. A starts its own setup timer once it selects a peer and requests the data path. |
| Tap **Disconnect** on B or revoke VPN permission | B cancels retries and closes the VPN. A returns to standby with the same code. Tap **Connect** on B to start a new session. |
| Move out of range or temporarily lose Wi-Fi Aware after connecting | A returns to standby. B shows **Reconnecting** and tries to resume the same session once the link is available again. |
| A loses its supported default network during ordinary sharing | A displays **Waiting for mobile data or VPN** and pauses forwarding until validated cellular data or an internet-capable VPN becomes the default again. |
| A loses the external VPN during active per-app sharing | A blocks the VPN route. A working Direct route and wireless link can stay open. [Reapproval](#per-app-vpn-across-wireless-methods) restores the VPN route independently. |
| The Termux relay stops on A | For a regular relay, A keeps access enabled while you restart the relay. Losing the app-controlled relay ends sharing even with the countdown off. |
| Tap **Stop allowing** on A | A stops listening, cancels retries and sends a stop signal to the connected B. B disconnects if it receives the signal. The code stays saved. |

**Setup timeouts.** B has two minutes for the initial connection. On Wi-Fi Aware, if B receives no reply within five seconds of sending its discovery request, it restarts discovery within the original deadline. A has up to two minutes to complete setup after selecting a peer. The Wi-Fi Aware data path request itself has a 30-second timeout. The two-minute limit ends once connected.

**Automatic recovery.** After a successful connection, B can retry if the link drops. With Auto on A, the 90-second recovery period described above allows switching before normal retries resume.

Long Range retries wait 1, 2, 4, 8 and then 10 seconds between attempts. Further retries stay at 10 seconds. Other methods wait 1, 2, 4, 8, 15 and then 30 seconds. Each recovery attempt allows up to two minutes for discovery and setup. Scan limits, device sleep and Android power saving can delay recovery. Restart sharing manually after process termination or a reboot.

**VPN during recovery.** B keeps TUN and the DNS settings active and drops packets it cannot forward. Traffic resumes through the same TUN once a new path is ready. Apps may have to restart interrupted TCP or UDP sessions. Tap **Disconnect** to use B’s own internet connection.

**Session lifetime.** Each time you tap **Allow connections**, A generates a fresh random session ID. If B lost contact before receiving the stop signal, it may keep retrying. It stops recovery when it sees a different ID on the next connection attempt. If A remains unreachable, stop B manually.

**To rotate the code**, tap **Stop allowing** on A, then **Change**. Set a new code, tap **Save** and update only trusted receivers. **Delete** affects only the selected role on that device. Deleting B’s copy leaves A’s code unchanged.

If something goes wrong, check **Log** on both devices. For example, if B’s VPN stops, A may report `DATA_LOST` or return to standby. If you launched the regular relay, press **Ctrl+C** in Termux on A to stop the relay when you finish sharing.

## Sharing timer

**Optional automatic startup on A.** The [one-time setup](../README.md#start-the-relay-automatically) uses `relay.sh --setup-auto` in an interactive Termux session. It reuses or registers the relay PIN and asks for consent before enabling external commands. Android separately requires `com.termux.permission.RUN_COMMAND`. A user must opt in on A. B cannot request a launch. Sharing an external VPN still requires A’s separate approval.

For a new automatic session, A checks the local ports and requests a background task from `com.termux.app.RunCommandService`. WGNI uses a fixed Bash executable and the installed `/data/data/com.termux/files/home/wgni-0.7.0/relay.sh` script with `--auto`. The command carries no PIN, fixed code, timer value or B-supplied argument. An occupied data or control port blocks startup. WGNI waits for the local control listener, then authenticates. A timeout or unsuccessful authentication ends the attempt. Reconnection and wireless handover within the same sharing session keep the same supervisor.

**Manual startup.** On A, the 0.7.0 launcher asks whether to use the [app-controlled relay](../README.md#sharing-timer) on its first interactive run without arguments. It saves the choice in `~/.config/wgni/relay.mode` independently of the PIN. A noninteractive launch with no saved choice uses the regular relay. `--managed` and `--regular` save and start the requested mode. `--timer`, `--set-pin`, `--setup-auto` and `--auto` leave that setting unchanged. An invalid mode file or missing Python in app-controlled mode stops startup.

The app remembers successful setup on A and the last confirmed duration, including zero for no countdown. A PIN saved before upgrading does not enable app control by itself. With automatic startup off, run the launcher in Termux for each new app-controlled sharing session. With the countdown off, the control connection stays open so you can start a timer later or shut down the relay from the app. The regular relay runs independently and requires manual shutdown.

The app-controlled launcher checks that the data port is available and listens on `127.0.0.1:31418` for up to 15 seconds with `--auto` or five minutes when started manually. Pairing ends after five unsuccessful attempts even if time remains. Termux stores a random salt and a PBKDF2-HMAC-SHA256 key in `~/.config/wgni/relay.pin`. WGNI saves the 8-digit Relay PIN with Android Keystore encryption, separately from the fixed code. Treat both the PIN and the Termux credentials file as secrets.

The app and script exchange fresh random values and check each other’s HMAC proofs. The first deadline is part of the app’s proof. Neither the PIN nor the fixed code crosses this socket. The script closes its listener after authentication, starts its own relay and verifies the 4-byte client ID on port `31416`. A waits for confirmation before allowing B to connect.

Each countdown uses Android’s `SystemClock.elapsedRealtime()` and an exact wakeup alarm. It starts when A allows connections or applies a new duration. Sleep, standby and retries count. Changing the wall clock leaves the deadline unchanged.

**Apply new time** starts a new countdown from now. **Turn off timer** cancels the deadline while keeping the control connection open. Tap **Start timer** to set a deadline again. A sends an updated deadline in milliseconds as an 8-byte big-endian integer. Zero disables the timer. Termux updates its Linux timer and confirms the value before Android replaces or cancels its alarm. The previous deadline remains in effect until confirmation. If confirmation fails or takes longer than five seconds, A ends sharing. A confirmed change keeps the same relay process, wireless link and VPN.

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
| Per-app VPN | In **Settings → Per-app VPN**, A’s `SOCKETS_OK` confirms socket binding. `OUTSIDE` counts packets outside the approved address ranges and `LIMIT` appears after capacity drops. Both counts span the sharing session. During a block the displayed IPv4 coverage reflects the previous approval. |
| Direct and VPN traffic | The counters measure the peer link. A can drop a packet after B counts it as sent. On B, an unknown socket owner means WGNI could not classify a packet. Neither these counts nor the internet check identifies the public exit address. |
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

## Source

These links open the [0.7.1 source tree](https://github.com/gys0821/wireless_gnirehtet/tree/v0.7.1) on GitHub.

| Implementation | Responsibility |
| --- | --- |
| [MainActivity.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/MainActivity.kt) · [CodeDialogs.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/CodeDialogs.kt) | Role and connection method selection, code setup and deletion |
| [SettingsActivity.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/SettingsActivity.kt) · [AppLanguage.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/AppLanguage.kt) | Language, Bluetooth, DNS and per-app VPN settings |
| [ConnectionLog.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/ConnectionLog.kt) · [ConnectionLogActivity.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/ConnectionLogActivity.kt) | Local event history, export and deletion |
| [DiagnosticsActivity.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/DiagnosticsActivity.kt) · [Diagnostics.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/Diagnostics.kt) · [QualityWatch.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/QualityWatch.kt) | Live diagnostics, snapshots, error classification and quality warnings |
| [InternetCheck.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/InternetCheck.kt) | Optional HTTPS reachability check |
| [DnsDialog.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/DnsDialog.kt) · [DnsSettings.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/DnsSettings.kt) | DNS selection, validation and storage |
| [DnsCache.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/DnsCache.kt) | Receiver DNS caching and duplicate query handling on LE Coded |
| [DnsMonitor.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/DnsMonitor.kt) | Delayed UDP DNS response notice |
| [FixedCodes.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/FixedCodes.kt) | Encrypted storage for fixed codes and the relay PIN |
| [PairCode.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/PairCode.kt) | Code generation and service name derivation |
| [AwareLink.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/AwareLink.kt) | Discovery, rediscovery and encrypted data path |
| [AutoProvider.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/AutoProvider.kt) · [StandbyPolicy.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/StandbyPolicy.kt) · [StandbySession.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/StandbySession.kt) | Parallel discovery, relay admission and session-bound switching |
| [ClassicLink.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/ClassicLink.kt) · [ClassicInquiry.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/ClassicInquiry.kt) | Classic socket direction, discovery, SDP queries and retry |
| [ClassicBeacon.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/ClassicBeacon.kt) · [ClassicVisibility.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/ClassicVisibility.kt) | BLE assistance and visibility status |
| [ClassicDeviceDialogs.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/ClassicDeviceDialogs.kt) · [ClassicMemory.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/ClassicMemory.kt) | Encrypted, expiring addresses and aliases on B |
| [BluetoothConnector.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/BluetoothConnector.kt) · [CodedLink.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/CodedLink.kt) | RFCOMM, extended advertising, PHY checks and LE L2CAP sockets |
| [CodedPolicy.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/CodedPolicy.kt) · [CodedProviderPhy.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/CodedProviderPhy.kt) | S=8 preferences, connection retries and diagnostic signal readings |
| [ClassicBatcher.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/ClassicBatcher.kt) | Bounded RFCOMM packet queues and grouping in both directions |
| [BluetoothRelay.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/BluetoothRelay.kt) | TCP acknowledgement grouping on A |
| [CodedSender.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/CodedSender.kt) | Long Range ACK priority, per-connection ordering and local send delay on both phones |
| [CodedDnsQueries.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/CodedDnsQueries.kt) · [CodedTunRetry.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/CodedTunRetry.kt) | Matching short replies on A and retrying TCP delivery on B |
| [CodedTcp.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/CodedTcp.kt) | TCP segmentation for Long Range downloads |
| [BluetoothProtocol.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/BluetoothProtocol.kt) | Bluetooth service UUID, mutual authentication and encrypted records |
| [LinkService.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt) | Standby, retries, VPN setup and cleanup |
| [TermuxRelay.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/TermuxRelay.kt) | Optional Termux startup on A |
| [TimerControls.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/TimerControls.kt) | Duration, Relay PIN and alarm access |
| [ShareTimer.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/ShareTimer.kt) · [timed_relay.py](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/termux/timed_relay.py) | Sharing deadline and relay shutdown |
| [Transfer.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt) | Sockets, packet checks and bidirectional transfer |
| [AppRouteResolver.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/AppRouteResolver.kt) · [FlowClassifier.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/FlowClassifier.kt) | App identity and routing on B |
| [RouteHandshake.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/RouteHandshake.kt) · [RouteFrameCodec.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/RouteFrameCodec.kt) · [RelayMux.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/RelayMux.kt) | Route negotiation, framing and dispatch on A |
| [RoutingApplication.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/appRoutes/java/io/github/gys0821/wgni/RoutingApplication.kt) · [VpnRelay.java](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/relay-java/src/main/java/io/github/gys0821/wgni/relay/VpnRelay.java) | VPN monitoring, reapproval and network-bound relay sockets on A |
| [RelayService.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/relay-app/src/main/java/io/github/gys0821/wgni/helper/RelayService.kt) · [RelayVpn.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/relay-app/src/main/java/io/github/gys0821/wgni/helper/RelayVpn.kt) | Optional WGNI Relay service and independent VPN checks on A |
| [PeerWire.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/PeerWire.kt) | Idle link checks and stop signals |
| [TunnelSession.kt](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/android/aware/src/main/java/io/github/gys0821/wgni/TunnelSession.kt) | B’s VPN during recovery |
| [relay.sh](https://github.com/gys0821/wireless_gnirehtet/blob/v0.7.1/termux/relay.sh) · [gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay) | Termux relay and outbound sockets |

[Android Wi-Fi Aware](https://developer.android.com/develop/connectivity/wifi/wifi-aware) · [Android VpnService](https://developer.android.com/reference/android/net/VpnService) · [addDnsServer](https://developer.android.com/reference/android/net/VpnService.Builder#addDnsServer(java.net.InetAddress))
