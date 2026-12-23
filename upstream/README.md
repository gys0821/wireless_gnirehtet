# Upstream components

## [Genymobile/gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6)

Copyright (C) 2017 Genymobile · [Apache-2.0](LICENSE.gnirehtet)

[The default build](../scripts/build_relay.sh) uses the Rust relay and `Cargo.lock` from this commit without changes. The ZIP includes the original license and the Rust dependency notices in `arm64/NOTICE.txt`. Both devices use the WGNI Aware APK.

## Optional wireless relay

Only A runs this [experimental patch](wireless-relay.patch). It keeps the CLI, ports, four-byte client ID and IPv4 framing. Both phones can continue using the original relay.

* The downstream allowance starts at 4 KiB per TCP flow and grows up to 32 KiB based on ACK progress. The client's advertised window still applies. The relay charges a shared 64 KiB payload budget before reading upstream sockets, including deferred reads. The last 16 KiB gives previously idle flows a chance to send their first KiB. Returning capacity wakes waiting sockets in order. The 1 MiB output buffer reserves 4 KiB for control and UDP.
* The relay handles simultaneous reconnects, matching duplicate SYNs, overlapping uploads and keepalive probes. An upload FIN closes only the upstream write side so the server can finish its reply. A repeated FIN can recover a lost final response. Duplicate control replies are rate-limited to one per 150 ms per flow.
* Three consecutive duplicate ACKs with an unchanged nonzero window can trigger a repeat of the oldest unacknowledged data on the same connection. The relay repeats up to 4 KiB twice per gap within 30 seconds, without advancing the sequence or exceeding the advertised window. A missing last segment with no subsequent ACKs can still stall. Half-closed flows and flows with outstanding downstream data become eligible for cleanup after 180 seconds without progress.

The cap can limit sustained bulk throughput. Compare the same devices and workload with the default relay. See [test results and limitations in Korean](../docs/transfer-stability.ko.md).

Use Linux, GNU patch, Rust and the [Android build prerequisites](../README.md#local-debug-apk-and-relay-bundle). For offline builds, set `GNIREHTET_SOURCE` to a local Git checkout containing the pinned commit. The preparation script extracts the committed relay tree and ignores working tree edits.

```sh
mkdir -p dist
WGNI_WIRELESS_RELAY=1 bash scripts/build_relay.sh dist/wgni-longrange/arm64
cp termux/relay.sh termux/timed_relay.py upstream/LICENSE.gnirehtet dist/wgni-longrange/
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
