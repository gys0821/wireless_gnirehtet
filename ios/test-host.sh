#!/usr/bin/env bash
# Exercise the Android receiver against the actual Swift + Rust provider.
# Only the physical transports are replaced with local byte streams.
set -euo pipefail
cd "$(dirname "$0")/.."

bash ios/build-relay.sh --test
bash ios/build-relay.sh --host
export WGNI_BUILD_HOST=1
swift test --package-path ios
swift build --package-path ios --product WGNIHost
export WGNI_IOS_HOST="$(swift build --package-path ios --show-bin-path)/WGNIHost"
test -x "$WGNI_IOS_HOST"
bash gradlew "$@" :aware:testDebugUnitTest --tests '*IosInteropTest' --rerun
