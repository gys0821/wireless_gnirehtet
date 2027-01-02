# Bluetooth LE Long Range · Connection and transfer behavior

**A** provides internet access. **B** receives it. For an initial range test, save the same fixed code on both phones and choose **Bluetooth LE Long Range** on both main screens. This isolates the LE link from Bluetooth Classic discovery. To test switching, repeat with **Auto · B chooses** on A.

**Range depends on both directions.** B may see A’s advertisements at a distance where A cannot receive B’s connection request. Measure the distance at which a new connection succeeds separately from the distance at which an existing connection keeps transferring data. The tests below measured processing and send order. They did not establish a gain in radio range or battery life.

This guide covers the changes introduced in 0.6.2 relative to [commit 87482d4](https://github.com/gys0821/wireless_gnirehtet/tree/87482d4bf05f98ff90e1a96462dba54593fcd990) with the unmodified gnirehtet v2.5.1 relay. The changes retained the WGB2 record format, WG01–WG03 control values, Android permissions and VPN MTU. The [per-app VPN section](#per-app-vpn-in-070) describes the routing changes introduced in 0.7.0.

## What to measure first

| Symptom | Mechanism to check | Measurement and trade-off |
| --- | --- | --- |
| A nearby connection survives a walk, but starting at a distance fails | Initial Classic discovery activity in Auto | Record the first failed stage and first HTTPS success. Classic may take longer to connect. |
| Auto drops more often than fixed LE | Classic activity while LE is weak | Compare disconnects per hour and throughput in both directions. Switching to Classic may take longer. |
| A new page stalls during a download | Priority for DNS, TCP acknowledgments and SYN-ACKs | Check DNS delays over eight seconds and time to first byte. Same-flow packets may wait longer. |
| One TCP connection stalls after a VPN drop counter rises | Short retries when B’s TUN interface is busy | Compare recovered writes and final drops. Other traffic and control messages may wait briefly. |
| Writes stall only with particular phones | A’s L2CAP socket transmit size | Compare write duration, file completion and energy use. Some socket sizes offer no benefit. |
| A coding preference request fails after connection | One additional S=8 request on B | Compare PHY status codes and link survival. The retry adds a GATT operation. |
| Only B notices a loss promptly | Earlier LE advertising by A in Auto | Check whether a new HTTPS request succeeds before recovery expires. Advertising can compete with the old link. |

## Radio discovery and coding

A sends connectable extended advertisements with LE Coded on the primary and secondary channels. For initial discovery, it requests a 100 ms interval and high advertising power. B requests a low-latency scan filtered by service UUID. Advertising power does not establish the transmit power used for data after connection.

B uses GATT to verify that **both transmit and receive PHYs are Coded** before opening an LE L2CAP credit-based channel (CoC). B requests S=8 during setup. A requests it after authentication and admission. A failed scan or initial handshake never reaches A’s request.

S=8 uses more symbols to tolerate errors and occupies the channel longer. Nominal coded data rates are 125 kbit/s at S=8 and 500 kbit/s at S=2. Headers, bidirectional exchanges, retransmissions and connection scheduling reduce usable throughput. Android accepts a [PHY preference](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-11.0.0_r1/core/java/android/bluetooth/BluetoothGatt.java#L924-L943). Its Coded callback cannot confirm the actual coding scheme in either direction.

### Retrying the coding preference

After `GATT_CONNECTION_CONGESTED` or `GATT_FAILURE` on a PHY update, B can retry once. A later successful Coded update cancels the pending retry. The callback can also reflect a change made by the peer.

The retry requires the same GATT connection, authentication and confirmed Coded PHYs in both directions. It can run 5–30 seconds after failure. B skips the attempt while reading signal strength, after a write stall of at least five seconds or after 20 seconds without receiving data. Permission failures, unsupported devices and replaced connections are ineligible. The original ten-second PHY verification deadline still applies.

Check A’s last valid advertising power in dBm and B’s time to the first matching advertisement. Scan time includes scanner registration and excludes any wait for permission to start another scan under the scan rate limit. Treat a signal reading older than 15 seconds as stale. B’s RSSI mainly describes the A-to-B direction. Swap phone positions and roles and repeat with and without obstructions.

### Reducing interference in Auto

When A opens both Bluetooth methods, it starts Classic discovery aids in low-power mode for the first eight seconds. RFCOMM listens immediately. A can increase Classic activity earlier if the Coded listener fails. B keeps its limit of five scan registrations per 30.5 seconds.

A weak but live LE link alone no longer increases Classic discovery activity. Low-power advertising, permitted scans, RFCOMM and listener recovery remain available. Explicit switches, authenticated discovery assistance and link loss can still trigger intensive standby. A also honors older peers’ requests. Discovery mode changes are rate-limited to 16-second intervals, and intensive standby lasts 30 seconds. Distinguish the time a switch was requested from the time the radio actually restarted.

## Why short requests can stall

The ordinary path uses the Termux relay on A.

```text
B app ↔ Android VPN/TUN ↔ WGNI on B ↔ WGB2 over LE CoC ↔ WGNI on A ↔ local TCP ↔ gnirehtet ↔ internet
```

After connecting to `127.0.0.1:31416`, WGNI on A reads a four-byte client ID and then uses the IPv4 total length to locate packet boundaries. WGB2 authenticates and encrypts Bluetooth records. Control messages travel between packets.

[gnirehtet’s TCP implementation](https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay/tcp_connection.rs) opens a separate socket to the server. On upload, the relay acknowledges bytes written to A’s outgoing socket. That acknowledgment does not confirm that the remote application has read them. On download, the relay reads within B’s receive window. A delayed acknowledgment from B can prevent further reads. Preserving order within a flow is essential.

### Queue limits and priority

In ordinary LE mode each direction can queue 32 regular packets, plus reserved room for an acknowledgment group and an eligible DNS packet. A byte budget starts at 32 KiB and adjusts to 4, 8, 16 or 32 KiB based on recent large writes, aiming for roughly two seconds of queued data. Recovery requires two measurement periods before each increase. An empty queue can accept one complete packet larger than the limit.

A can group up to four consecutive pure acknowledgments from one flow. B sends them individually. Only 40-byte IPv4/TCP packets with the ACK flag alone and no options or payload qualify. A packet still waiting to be read behind a blocked enqueue cannot receive priority. Reported ACK delay excludes this earlier wait.

At a packet or TCP segment boundary, the sender prefers an eligible pure acknowledgment from another flow. Otherwise B can promote a UDP/53 query to a configured resolver. A can promote a matching DNS response or a 40-byte SYN-ACK. Only one record can move ahead at each opportunity before regular data proceeds. A write in progress finishes first. The sender checks protocol, addresses and ports and preserves order within each flow. It avoids skipping over fragments and ambiguous headers.

A priority budget covers up to 512 DNS bytes, 28 bytes of IPv4 and UDP headers and 18 bytes of WGB2 overhead. SYN-ACKs have an additional 256-byte cap. Promoted records consume their full cost. Ordinary data replenishes one eighth of the record length, rounded down.

For prioritization, A tracks up to 128 queries younger than 30 seconds. A reply must match reversed addresses and ports, the transaction ID, response flag and UDP length. Each match is consumed once. This tracker keeps no query names or packet bodies. Large responses, DNS over HTTPS and QUIC get no DNS priority.

### Send-order experiment

A JVM test held the first write of a 16,384-byte IPv4/TCP packet, queued shorter packets and resumed the writer. The test compared the baseline and the updated sender, with no maximum socket transmit size supplied. It verified the reassembled payload and ordering. Times below divide bytes written **before the response starts** by an assumed 2,048 bytes per second.

| Queued packet | Earlier bytes, baseline | Earlier bytes, updated | Calculated wait |
| --- | ---: | ---: | ---: |
| One 69-byte DNS reply on another flow | 17,040 | 1,518 | 8.320 s → 0.741 s |
| One 40-byte SYN-ACK on another flow | 17,040 | 1,518 | 8.320 s → 0.741 s |
| Other-flow ACK in a mixed queue | 1,518 | 1,518 | 0.741 s → 0.741 s |
| DNS reply in the mixed queue | 17,156 | 3,094 | 8.377 s → 1.511 s |
| SYN-ACK in the mixed queue | 17,243 | 4,699 | 8.419 s → 2.294 s |
| Download’s own ACK in the mixed queue | 17,098 | 17,243 | 8.349 s → 8.419 s |

The mixed queue received DNS, SYN-ACK, the other flow’s ACK and the download’s own ACK in that order. Both variants sent 17,301 bytes. The download’s own ACK waited 145 extra bytes, about 71 ms. Check ACK p95 and p99 alongside file completion time.

The calculation includes the first write and excludes OS buffering, radio retries, internet delay, the other direction’s queue and transmission of the response itself. For a single short response at an assumed 8 KiB/s, wait fell from 2.080 to 0.185 seconds. At 1 KiB/s, adaptive segmentation gave 17.094 and 1.482 seconds respectively. These figures describe write order under simulated conditions.

### Repeated DNS delay warnings

A separate comparison against [commit 44ed565](https://github.com/gys0821/wireless_gnirehtet/tree/44ed565) repeated each queue scenario five times. At the same assumed 2 KiB/s, a query on B queued behind twelve 1,500-byte TCP packets waited 8.89 seconds before the change and 0.74 seconds afterward. A 217-byte DNS reply on A during a 16 KiB download went from 8.32 to 0.74 seconds.

For ordinary LE sharing, B measures the interval for forwarding a repeated app query from the actual send completion. With a recent sample from the last 30 seconds, the interval is twice the resolver’s smoothed round-trip time, bounded to 3–6 seconds. Without a sample or after a retry, the interval is six seconds. WGNI does not originate extra queries.

A query becomes slow after eight seconds. A successful reply followed by five seconds without outstanding slow queries clears the warning. B reports the median, p95 and maximum delay for up to 128 recent actual replies. Cache hits and copies distributed to merged requests are excluded. Long queue or write times point to congestion on B. Delay after sending includes A’s internet access, the return path and delivery to the local VPN.

## Avoiding drops and long writes

### When B’s TUN is busy

A nonblocking write to the Android VPN interface can return `EAGAIN`. A gap at this stage can stall TCP because the relay has already advanced its sequence number. In a Linux relay experiment, a 65,536-byte download with a 32,768-byte receive window produced IP packets of 16,384, 16,384 and 120 bytes. Three duplicate acknowledgments at the start of that window produced no further packet for two seconds. Acknowledging the full window allowed the next window through. This reproduced the relationship between acknowledgment progress and relay reads in three runs. It did not measure Android drop frequency.

For eligible TCP packets and UDP replies from configured DNS servers, ordinary LE mode retries the same pending write at 1, 4 and 12 ms after the first failure. The wait budget is 24 ms per second. Scheduling may extend actual elapsed time. WGNI checks for shutdown or path replacement and never repeats a successful or partial write. Cached and merged DNS replies share this budget. Other UDP packets drop immediately. Check recovered deliveries, final drops and any delay in control messages.

### Segmenting downloads on A

A splits only eligible, checksum-verified TCP downloads without IP fragmentation or options, with ACK or PSH+ACK flags. The maximum IPv4 packet length steps down from 1,500 to 1,024 to 768 bytes if two of the last four writes take at least a second. Eight consecutive writes of at most 400 ms and two elapsed seconds allow a one-step increase. Local write completion does not confirm peer receipt.

For 16,344 payload bytes and a fixed cap `C`, the number of segments is `ceil(16344 / (C - 40))`. Ordinary WGB2 adds a two-byte length and 16-byte tag to each segment.

| IPv4 cap | Segments | WGB2 bytes | First full record at 2 KiB/s |
| ---: | ---: | ---: | ---: |
| 1,500 | 12 | 17,040 | 741 ms |
| 1,024 | 17 | 17,330 | 509 ms |
| 768 | 23 | 17,678 | 384 ms |

The smallest cap adds about 3.74% to the total bytes and may change B’s ACK load. For a reported CoC transmit size `M` of 23–65,535 bytes, Android [can split L2CAP writes](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-11.0.0_r1/core/java/android/bluetooth/BluetoothSocket.java#L562-L588). In ordinary mode A considers `floor((C + 18) / M) × M - 18` as a smaller cap. It must remain at least 768 bytes and within 32 bytes of the current cap. A uses it only if the remaining data needs the same number of records and fewer estimated socket writes.

With `C = M = 1024`, a 1,006-byte cap reduces the calculated lower-level writes from 33 to 17 while keeping 17 records and 17,330 bytes. At `M = 672`, no adjustment applies. Actual radio packets and energy use depend on the controller, segmentation and channel credits. The VPN MTU, ATT MTU, UDP datagrams and uploads from B stay unchanged.

## Recovery when B detects loss first

With no received data, LE normally waits 20 seconds and then four intervals of 15 seconds each. A late final ping can extend the total from about 80 to about 95 seconds. Each device starts its own 90-second WG03 recovery window on detecting loss. If B detects loss immediately while A waits, B might have only ten seconds left, or none, when A resumes advertising.

In Auto, A can advertise the same session again while keeping the old LE path. This requires at least 50 seconds of silence and two pings actually written. A checks about every five seconds. Resumed traffic closes any unapproved candidate at the next check. A failed listener or advertisement is not reopened repeatedly during the same period of silence.

A still checks the sharing session and token, admits one candidate and waits for READY before handover. Stopping or timer expiry takes precedence. A new relay client can interrupt existing TCP connections even while B’s Android VPN remains active.

## Per-app VPN in 0.7.0

With [per-app VPN](per-app-vpn.md) on, selected traffic goes through A’s approved VPN relay and other traffic through Termux. On 0.7.1, [WGNI Relay](per-app-vpn.md#optional-wgni-relay-on-a) can run the VPN relay under a separate Android UID on A. The wireless format stays the same. Each routed frame carries seven additional bytes of route information. A single frame in a WGB2 record therefore has 25 bytes of overhead before lower-level headers. The calculations above use the ordinary 18-byte record overhead.

The routed LE writer uses the existing classifier and relay queues. It accounts for route headers in byte limits, priority and segmentation. Each TCP segment retains the original route and approval checks. B uses the configured resolver parser without cross-app DNS caching or query merging. Switching or reconnecting requires fresh route approval. A blocked VPN route cannot send selected traffic over Direct while B’s WGNI VPN and per-app policy remain active.

## Compare two devices in the field

Use the [Bluetooth checklist](bluetooth-test.md) and the [Long Range transfer checks](aware-test.md#11-compare-le-long-range-downloads-and-uploads). Keep the same phones, height, orientation, obstructions, screen and power settings, server and internet connection on A. First disable other internet paths on B, automatic switching and the optional Wi-Fi Aware control link. Repeat in quiet and congested 2.4 GHz conditions. Exclude addresses, codes, domain names and packet contents from shared logs.

| Test | Procedure | Record |
| --- | --- | --- |
| Initial connection | Alternate baseline and candidate builds for 20 fresh attempts each at short range, just inside the boundary, at the boundary and beyond it. | Time and successes at advertisement, GATT, bidirectional Coded PHY, CoC, authentication and first HTTPS request. Count failures in the denominator. |
| Sustained range | Connect nearby and walk the same route in both directions. Repeat three ten-minute sessions per point for upload, download and simultaneous traffic. | Useful throughput, file hashes, disconnects per hour, write stalls, ACK p95 and p99, TUN drops and battery use. |
| Responsiveness | During a large transfer, issue fresh HTTPS requests over separate connections and UDP DNS queries to a server you control. | DNS delays over eight seconds, median and p95 time to first byte, queue wait, write duration and total file time. |
| Recovery | Compare fixed LE with Auto, bilateral loss with one-sided detection, and successful switches with cancellation. | Time from last receipt to recovery, new HTTPS success within the deadline, survival of old TCP connections and Classic handover delay. |

For an example reporting rule, use the farthest point with at least 18 successful first HTTPS requests out of 20 for initial range. For sustained range, require verified files and uninterrupted progress in both directions for all three runs. Repeat borderline results on another day and phone pair. Report counts and sample sizes together. Discard results if data integrity, flow order, authentication or cancellation fails.

The historical validation included Linux relay integration and JVM loopback tests for WG01, WG02 and WG03 with A and B roles reversed. Those tests exercised TCP segmentation, checksums and ordering, DNS, rejected switches and normal shutdown with simulated radio and TUN interfaces. Real radio range, energy use and device-specific behavior still need physical testing.
