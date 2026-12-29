#!/usr/bin/env bash
# Linux x86_64 with Android SDK, NDK and the Rust aarch64-linux-android target.
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
./gradlew :aware:assembleDebug
output=android/aware/build/outputs/apk/debug
version=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["elements"][0]["versionName"])' "$output/output-metadata.json")
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
# Keep this path in sync with TermuxRelay, the setup commands and in-place upgrades.
relay_dir=wgni-0.7.0
stage="$work/$relay_dir"
mkdir -p dist "$stage"
apk="WGNI-Aware-$version-debug.apk"
zipname="wgni-aware-$version.zip"
cp "$output/aware-debug.apk" "$stage/$apk"
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify "$stage/$apk"
python3 scripts/check_apk.py "$stage/$apk"
bash scripts/build_relay.sh "$stage/arm64"
cp README.md termux/{relay.sh,timed_relay.py,nord_bridge.py,nord_profile.py} upstream/LICENSE.gnirehtet "$stage/"
cp termux/clean-0.1.0.py termux/legacy-0.1.0.sha256 "$stage/"
mkdir "$stage/docs"
cp docs/aware-test.md docs/bluetooth-test.md docs/clean-install.md docs/how-it-works.md docs/le-coded-range.md docs/per-app-vpn.md "$stage/docs/"
(
    cd "$work"
    zip -qr "$zipname" "$relay_dir"
    unzip -tq "$zipname"
)
cp "$stage/$apk" "$work/$zipname" dist/
(cd dist && sha256sum "$apk" "$zipname" >"SHA256SUMS-$version" && cat "SHA256SUMS-$version")
