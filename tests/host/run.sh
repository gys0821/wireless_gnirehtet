#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ -z ${GNIREHTET_LINUX:-} ]]; then
    work=$(mktemp -d)
    trap 'rm -rf -- "$work"' EXIT
    curl --proto '=https' --proto-redir '=https' -fsSL --retry 2 -o "$work/release.zip" \
        https://github.com/Genymobile/gnirehtet/releases/download/v2.5.1/gnirehtet-rust-linux64-v2.5.1.zip
    (cd "$work" && echo 'dee55499ca4fef00ce2559c767d2d8130163736d43fdbce753e923e75309c275  release.zip' | sha256sum -c - && unzip -q release.zip)
    export GNIREHTET_LINUX="$work/gnirehtet-rust-linux64"
fi
python3 relay_smoke.py
python3 test_cleanup.py
python3 test_timed_relay.py
python3 test_route_probe.py
python3 -IB test_nord_profile.py
python3 -IB test_nord_bridge.py
python3 -IB test_release_assets.py
