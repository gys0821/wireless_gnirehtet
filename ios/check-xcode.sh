#!/usr/bin/env bash
# Compile and link device builds without a signing identity. Run on macOS.
set -euo pipefail
cd "$(dirname "$0")"
if [[ ! -s Relay/build/libwgni_relay.a ]]; then
    bash build-relay.sh
fi

build_scheme() {
    xcodebuild -project WGNI.xcodeproj -scheme "$1" -configuration "$2" \
        -destination 'generic/platform=iOS' -sdk iphoneos CODE_SIGNING_ALLOWED=NO build
}

build_scheme WGNI-BLE BLE
build_scheme WGNI Debug
