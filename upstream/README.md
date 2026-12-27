# Upstream components

## [Genymobile/gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6)

Copyright (C) 2017 Genymobile · [Apache-2.0](LICENSE.gnirehtet)

[The build script](../scripts/build_relay.sh) uses the Rust relay and `Cargo.lock` from this commit without changes. The ZIP includes the original license and the Rust dependency notices in `arm64/NOTICE.txt`. Both devices use the WGNI Aware APK.

The [per-app VPN relay](../android/relay-java/) adapts the Java relay from the same commit. WGNI ports the TCP stream buffer, sequence and window handling, and packet checksum logic. A session queue and reply callback replace the listening server and client protocol. The adapted relay binds every channel before connecting, limits memory and idle time, handles TCP retransmissions and half-closes, and uses a 1,500-byte IPv4 MTU. It excludes the CLI, ADB integration, traffic logs and loopback address mapping.

The Java module packages the [Apache 2.0 license](LICENSE.gnirehtet) and [change notice](../android/relay-java/src/main/resources/gnirehtet/NOTICE.txt) under `gnirehtet/` in WGNI Aware and its routing previews.

## [AlphaBs/termux-gnirehtet](https://github.com/AlphaBs/termux-gnirehtet)

The Termux setup follows this project’s example. WGNI distributes no code or binaries from that project.
