# Upstream components

## [Genymobile/gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6)

Copyright (C) 2017 Genymobile · [Apache-2.0](LICENSE.gnirehtet)

[The default build](../scripts/build_relay.sh) uses the Rust relay and `Cargo.lock` from this commit without changes. The ZIP includes the original license and the Rust dependency notices in `arm64/NOTICE.txt`. Both devices use the WGNI Aware APK.

## Optional wireless relay

Only A runs this [experimental patch](wireless-relay.patch). It repeats a lost SYN-ACK on a matching SYN and can repeat a cumulative ACK for a fully committed upload. It limits the initial unacknowledged download to 4 KiB per flow, adapts to ACK progress and reserves 4 KiB in the client output buffer for empty TCP responses and UDP. When that buffer fills, it restores the deferred packet header and advances the TCP sequence by payload length. The listener handles multiple reconnects queued in the same poll interval. The CLI, ports, four-byte client ID and IPv4 wire format are unchanged. No extra service is required.

The smaller initial window can slow a high-bandwidth path with a long round trip. A download lost at B after all VPN retries can still stall. Compare the same devices and workload with the default relay. See [test results and limitations in Korean](../docs/transfer-stability.ko.md).

Use Linux, GNU patch, Rust and the [Android build prerequisites](../README.md#local-debug-apk-and-relay-bundle). For offline builds, set `GNIREHTET_SOURCE` to a local Git checkout containing the pinned commit. The preparation script extracts the committed relay tree and ignores working tree edits.

```sh
mkdir -p dist
WGNI_WIRELESS_RELAY=1 bash scripts/build_relay.sh dist/wgni-longrange/arm64
cp termux/relay.sh termux/timed_relay.py upstream/LICENSE.gnirehtet dist/wgni-longrange/
(cd dist && zip -qr wgni-longrange.zip wgni-longrange)
```

Stop the running relay before testing. Extract the ZIP in Termux under `$HOME` in a separate folder and run `bash "$HOME/wgni-longrange/relay.sh"`. To switch back, stop this process and run the previous installation's launcher. The existing timer options work with either version.

### Linux verification

Use a new source directory on each run. The optional pressure test needs at least 256 file descriptors and a loopback link fast enough to raise the per-flow allowance. It checks for an actual full-buffer event and fails if the kernel absorbs the entire burst.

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
