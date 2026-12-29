#!/usr/bin/env bash
# Build an isolated Wi-Fi Aware per-app routing preview. No release or publication.
set -euo pipefail
cd "$(dirname "$0")/.."
tools="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0"
./gradlew "$@" -PwgniPreview=approutes -PwgniAppRoutes=true \
    :aware:assembleDebug :relay-app:assembleDebug :route-client:assembleXDebug :route-client:assembleYDebug

# With a Gradle init script that relocates build directories, read artifacts
# from the same WGNI_BUILD_ROOT/<project> instead of android/<project>/build.
aware=android/aware/build
helper=android/relay-app/build
clients=android/route-client/build
if [[ -n ${WGNI_BUILD_ROOT:-} ]]; then
    aware="$WGNI_BUILD_ROOT/aware"
    helper="$WGNI_BUILD_ROOT/relay-app"
    clients="$WGNI_BUILD_ROOT/route-client"
fi

mkdir -p dist
work=$(mktemp -d dist/routes.XXXXXXXX)
trap 'rm -rf -- "$work"' EXIT
cp "$aware/outputs/apk/debug/aware-debug.apk" "$work/WGNI-Routes.apk"
cp "$helper/outputs/apk/debug/relay-app-debug.apk" "$work/WGNI-Relay.apk"
python3 scripts/check_apk.py --app-routes "$work/WGNI-Routes.apk" --relay-apk "$work/WGNI-Relay.apk"
for client in x y; do
    cp "$clients/outputs/apk/$client/debug/route-client-$client-debug.apk" \
        "$work/WGNI-P0-${client^^}.apk"
done

signer=
for apk in "$work"/*.apk; do
    cert=$("$tools/apksigner" verify --print-certs "$apk" | awk '/Signer #1 certificate SHA-256 digest:/{print $NF}')
    if [[ -z $cert || ( -n $signer && $cert != "$signer" ) ]]; then
        echo "Missing or inconsistent APK signer" >&2
        exit 1
    fi
    signer=$cert
done
cp tests/host/route_probe.py docs/per-app-vpn-preview.ko.md \
    android/relay-java/src/main/resources/gnirehtet/NOTICE.txt "$work/"
cp upstream/LICENSE.gnirehtet "$work/LICENSE.txt"
archive=WGNI-Routes-preview.zip
(
    cd "$work"
    files=(WGNI-Routes.apk WGNI-Relay.apk WGNI-P0-X.apk WGNI-P0-Y.apk route_probe.py per-app-vpn-preview.ko.md LICENSE.txt NOTICE.txt)
    sha256sum "${files[@]}" > SHA256SUMS
    zip -q "$archive" "${files[@]}" SHA256SUMS
    unzip -tq "$archive"
)
mv "$work/$archive" dist/
echo "Built dist/$archive"
