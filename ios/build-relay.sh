#!/usr/bin/env bash
# Compile the pinned upstream relay with a private stream in place of its server.
set -euo pipefail
case "${1:-device}" in
    device|--host|--test) ;;
    *)
        echo "Usage: $0 [--host|--test]" >&2
        exit 2
        ;;
esac
if [[ -n "${GNIREHTET_SOURCE:-}" ]]; then
    GNIREHTET_SOURCE=$(cd "$GNIREHTET_SOURCE" && pwd)
fi
cd "$(dirname "$0")/Relay"
revision=67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6
export CARGO_TARGET_DIR="$PWD/build/cargo"
mkdir -p build/src
checkout=${GNIREHTET_SOURCE:-"$PWD/build/gnirehtet"}
if [[ ! -d "$checkout" && -z "${GNIREHTET_SOURCE:-}" ]]; then
    git clone --quiet --branch v2.5.1 --single-branch --depth=1 \
        https://github.com/Genymobile/gnirehtet.git "$checkout"
fi
# Export directly from the pinned object, even if the local checkout has edits.
git -C "$checkout" archive "$revision:relay-rust/src/relay" | tar -xf - -C build/src
patch -f -s -d build/src -p1 < gnirehtet.patch

case "${1:-device}" in
    device)
        cargo build --locked --release --target aarch64-apple-ios
        cp "$CARGO_TARGET_DIR/aarch64-apple-ios/release/libwgni_relay.a" build/libwgni_relay.a
        echo "Built $PWD/build/libwgni_relay.a"
        ;;
    --host)
        cargo build --locked --release
        cp "$CARGO_TARGET_DIR/release/libwgni_relay.a" build/libwgni_host.a
        echo "Built $PWD/build/libwgni_host.a"
        ;;
    --test)
        cargo test --locked
        ;;
esac
