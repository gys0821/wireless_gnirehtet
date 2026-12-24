#!/usr/bin/env bash
# Build the pinned relay for ARM64 Termux. Wireless experiments are opt-in.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
if [[ -n ${GNIREHTET_SOURCE:-} ]]; then
    GNIREHTET_SOURCE=$(cd "$GNIREHTET_SOURCE" && pwd)
    export GNIREHTET_SOURCE
fi
out=${1:?output directory required}
mkdir -p "$out"
out=$(cd "$out" && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"

target=aarch64-linux-android
export CARGO_TARGET_DIR="$work/target"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
test -x "$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER" || {
    echo 'Set ANDROID_NDK_HOME to an Android NDK for Linux x86_64.' >&2
    exit 1
}
bash "$root/scripts/prepare_relay.sh" source
manifest=source/relay-rust/Cargo.toml
cargo build -j 2 --manifest-path "$manifest" --release --locked --target "$target"
install -m 700 "$CARGO_TARGET_DIR/$target/release/gnirehtet" "$out/gnirehtet"
(cd "$out" && sha256sum gnirehtet >SHA256SUMS)

cargo metadata --format-version 1 --locked --offline --filter-platform "$target" \
    --manifest-path "$manifest" > deps.json
python3 - "$out/NOTICE.txt" <<'PY'
import json
from pathlib import Path
import sys

with open(sys.argv[1], "w", encoding="utf-8") as notice:
    for dep in json.loads(Path("deps.json").read_text())["packages"]:
        if dep["name"] == "gnirehtet":
            continue
        print(dep["name"], dep["version"], dep["license"], file=notice)
        folder = Path(dep["manifest_path"]).parent
        licenses = sorted(folder.glob("LICENSE*"))
        if not licenses:
            sys.exit(f"Missing license · {dep['name']}")
        for path in licenses:
            print(path.read_text(), file=notice)
PY
if [[ ${WGNI_WIRELESS_RELAY:-0} == 1 ]]; then
    cp "$root/upstream/wireless-relay.patch" "$out/"
    printf '\nWGNI experimental relay. Modified gnirehtet v2.5.1 TCP and UDP forwarding and buffering. See wireless-relay.patch.\n' >> "$out/NOTICE.txt"
fi
