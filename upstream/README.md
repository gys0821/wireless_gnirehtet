# Upstream components

## [Genymobile/gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6)

Copyright (C) 2017 Genymobile · [Apache-2.0](LICENSE.gnirehtet)

[The default build](../scripts/build_relay.sh) uses the Rust relay and `Cargo.lock` from this commit without changes. The ZIP includes the original license and the Rust dependency notices in `arm64/NOTICE.txt`. Both devices use the WGNI Aware APK.

## Optional wireless relay

Only A runs this [experimental patch](wireless-relay.patch). It keeps the CLI, ports, four-byte client ID and IPv4 framing. Both phones can continue using the original relay.

* The relay commits a UDP dequeue after a full datagram write. A temporary `WouldBlock` keeps the head for the next writable event. Short writes and permanent errors close that socket. The first changed `UdpStats` report appears immediately. Subsequent changes are reported at most once per 30 seconds. Totals distinguish blocked sends, retries, recoveries, socket errors, outgoing queue refusals and incoming client drops. When the client buffer fills, the relay can hold one complete IPv4 response per UDP socket, up to 1,500 bytes each and 16 responses or 16 KiB total per client. It pauses reads on those sockets and retries up to four responses after a positive output write. The one-second deadline also runs without traffic. Responses over budget or past their deadline can still be lost.
* Outside fast mode, three standard UDP/53 queries within a second temporarily constrain the first TCP payload of a new or idle flow to 1,460 bytes per flow. This applies to first reads started in the next two seconds. The first ACK that advances the payload restores normal operation. For the first 600 ms of a burst, two new or idle flows per client may start at once. An advancing ACK or released slot lets another waiting flow start. If two distinct starters each have all 1,460 bytes acknowledged within 30 ms on their first advancing ACK, the remaining slots open early. The 1,460-byte limit still applies. Additional queries cannot extend this short gate. Each client has its own query timestamps. The relay receives no radio type, so this optional behavior can affect any transport using the modified binary.
* A TCP flow normally starts with 4 KiB of downstream payload and grows to at most 32 KiB as ACKs advance. The advertised receive window still applies. After two seconds with no data outstanding, the next burst starts at most at 8 KiB. Two consecutive short flights that each take at least a second to acknowledge also halve the allowance, down to 4 KiB.
* In the normal mode the relay charges up to 64 KiB of payload per client before reading upstream sockets, including deferred reads. The last 16 KiB serves flows with no outstanding data. A normal grant from that reserve is 1 KiB. After two first ACKs each advance at least 1 KiB within 500 ms, a flow may take 2 KiB if the first 48 KiB has remained occupied for at least 150 ms, no other socket is waiting and at least 8 KiB will remain. Returning capacity wakes waiting sockets in order. The 1 MiB output buffer reserves 4 KiB for control and UDP.
* The relay handles simultaneous reconnects, matching duplicate SYNs, overlapping uploads and keepalive probes. An upload FIN closes only the upstream write side so the server can finish its reply. When output is full, the relay can defer a cumulative ACK or FIN until the buffer drains. An accepted FIN advances the sequence once. With no earlier payload outstanding, a lost FIN can be repeated at the same sequence number up to twice within the retry window. Duplicate control replies are rate-limited to one per 150 ms per flow.
* Three consecutive duplicate ACKs with an unchanged nonzero window or a lack of ACK progress can trigger a repeat of the oldest unacknowledged data. The timer starts at 5 seconds. After unambiguous feedback, it uses the smoothed delivery time plus four deviations and 500 ms, clamped to 2–12 seconds. A second timer waits twice as long. No payload is repeated while the receive window is closed.
* Both triggers share a limit of two accepted repeats per gap within 30 seconds and 8 KiB per client per one-second interval. Each repeat covers at most 4 KiB on the same connection, respects the advertised window and preserves the sequence position. A full output buffer defers the repeat until writable without consuming an attempt. Half-closed flows and flows with outstanding downstream data become eligible for cleanup after 180 seconds without progress.

### LR7 fast downloads

The relay receives no transport label. On a single flow it requires at least 64 KiB of acknowledged TCP payload within 250 ms and at least three clean delivery samples of at most 80 ms each. A sample ends when a cumulative ACK covers the marked new data. Retransmitted bytes cannot qualify. The flow can then use the full advertised 16-bit window and the client can use 256 KiB for bulk plus 16 KiB for short responses. New or unproven flows still start conservatively. Fast mode bypasses the DNS start restrictions for that client.

Fresh evidence is required to renew the 250 ms interval. A slow sample, actual retransmission or expiry restores normal limits for subsequent reads. Bytes already in flight or reserved remain charged. If at least 64 KiB is still charged at that transition, up to four distinct idle flows may each reserve one turn of at most 1 KiB. Total use must stay within both the transition backlog plus 4 KiB and the 272 KiB absolute maximum. These turns expire once use falls below 64 KiB. Cancellation or a short read does not refund a turn. A full client can still block new replies until space opens.

### Inspecting UDP counters on A

With the LR7 binary, run `bash relay.sh --stats` or `bash relay.sh --timer --stats` in the extracted Termux directory. Both diagnostic modes require Python. The regular `bash relay.sh` command still works without it. Only the patched binary supports this counter format. Both launchers suppress ordinary relay traffic logs.

An initial zero line for each supported group confirms that the binary supports the counters. The first change is reported immediately. Changed totals then appear at most once every 30 seconds. `client_deferred` counts responses held for output space, `client_recovered` counts successful later admission, and `client_expired` counts timeouts already included in `client_drops`. These process totals include UDP on all ports. A successful enqueue cannot confirm delivery to the VPN.

LR7 also reports numeric `TcpStats`. The process totals span relay clients. `unacked_bytes` and `peak_unacked_bytes` count accepted downstream payload still awaiting acknowledgment and its high-water mark. They exclude deferred reads and duplicate transmissions. `limit_hits` counts local restrictions on reads, including DNS starts. `ack_samples`, `last_ack_ms` and `max_ack_ms` describe downstream delivery to B and ACK return, including queues. `fast_clients` counts currently accelerated clients. `fast_entries` and `fast_exits` count transitions. Totals can miss a brief peak between reports except where a maximum is explicitly kept.

The cap can limit sustained bulk throughput. Compare the same devices and workload with the default relay. See [test results and limitations in Korean](../docs/transfer-stability.ko.md).

Use Linux, GNU patch, Rust and the [Android build prerequisites](../README.md#local-debug-apk-and-relay-bundle). For offline builds, set `GNIREHTET_SOURCE` to a local Git checkout containing the pinned commit. The preparation script extracts the committed relay tree and ignores working tree edits.

```sh
mkdir -p dist
WGNI_WIRELESS_RELAY=1 bash scripts/build_relay.sh dist/wgni-longrange/arm64
cp termux/relay.sh termux/timed_relay.py termux/measure_download.py upstream/LICENSE.gnirehtet dist/wgni-longrange/
(cd dist && zip -qr wgni-longrange.zip wgni-longrange)
```

Stop the running relay before testing. Extract the ZIP in Termux under `$HOME` in a separate folder and run `bash "$HOME/wgni-longrange/relay.sh"`. To switch back, stop this process and run the previous installation's launcher. The existing timer options work with either version.

### Linux verification

Use a new source directory on each run. The optional pressure test needs at least 256 file descriptors and a loopback link fast enough to raise the per-flow allowance. It checks 96 concurrent flows and separately fills the relay queue with local UDP traffic to exercise deferred delivery through a closed and reopened window.

```sh
work=$(mktemp -d)
WGNI_WIRELESS_RELAY=1 bash scripts/prepare_relay.sh "$work/source"
export CARGO_TARGET_DIR="$work/target"
manifest="$work/source/relay-rust/Cargo.toml"
cargo test --locked --release --manifest-path "$manifest" -- --include-ignored
cargo build --locked --release --manifest-path "$manifest"
GNIREHTET_LINUX="$work/target/release" WGNI_TEST_WIRELESS_RELAY=1 \
    WGNI_TEST_RELAY_PRESSURE=1 bash tests/host/run.sh
```

## [AlphaBs/termux-gnirehtet](https://github.com/AlphaBs/termux-gnirehtet)

The Termux setup follows this project’s example. WGNI distributes no code or binaries from that project.
