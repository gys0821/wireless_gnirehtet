#!/usr/bin/env bash
# Build an isolated lab bundle. No release, Termux relay rebuild or publication.
set -euo pipefail
cd "$(dirname "$0")/.."
tools="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0"
./gradlew "$@" -PwgniPreview=routeprobe -PwgniRouteProbe=true \
    :aware:assembleDebug :route-client:assembleXDebug :route-client:assembleYDebug

mkdir -p dist
work=$(mktemp -d dist/p0.XXXXXXXX)
trap 'rm -rf -- "$work"' EXIT
cp android/aware/build/outputs/apk/debug/aware-debug.apk "$work/WGNI-P0.apk"
python3 scripts/check_apk.py --route-probe "$work/WGNI-P0.apk"
for client in x y; do
    cp "android/route-client/build/outputs/apk/$client/debug/route-client-$client-debug.apk" \
        "$work/WGNI-P0-${client^^}.apk"
done

# WGNI refuses helpers signed by a different key. Catch mixed build
# directories here, before the user gets a bundle that cannot arm.
signer=
for apk in "$work"/*.apk; do
    cert=$("$tools/apksigner" verify --print-certs "$apk" | awk '/Signer #1 certificate SHA-256 digest:/{print $NF}')
    if [[ -z $cert || ( -n $signer && $cert != "$signer" ) ]]; then
        echo "Missing or inconsistent APK signer" >&2
        exit 1
    fi
    signer=$cert
done
cp tests/host/route_probe.py docs/per-app-vpn-p0.ko.md docs/per-app-vpn-plan.ko.md "$work/"
(
    cd "$work"
    sha256sum ./*.apk route_probe.py ./*.md > SHA256SUMS
    zip -q WGNI-P0.zip ./*.apk route_probe.py ./*.md SHA256SUMS
    unzip -tq WGNI-P0.zip
)
mv "$work/WGNI-P0.zip" dist/
echo "Built dist/WGNI-P0.zip"
