#!/usr/bin/env bash
# Run this script in Termux on device A.
set -euo pipefail
umask 077
# Keep helper programs such as sha256sum in English for this launcher only.
export LC_ALL=C LANGUAGE=C
dir=$(cd "$(dirname "$0")" && pwd)
if [[ $(uname -m) != aarch64 ]] || ! command -v getprop >/dev/null || [[ $(getprop ro.build.version.sdk) -lt 30 ]]; then
    echo 'Termux requires ARM64 and Android 11 or later for this relay.' >&2
    exit 1
fi
cd "$dir/arm64"
sha256sum -c SHA256SUMS
chmod 700 gnirehtet
case "$*" in
    '') [[ $# == 0 ]] || exit 1 ;;
    --timer|--set-pin|--stats|'--timer --stats'|'--stats --timer')
        if ! command -v python3 >/dev/null; then
            echo 'For timed sharing or statistics, install Python in Termux.' >&2
            echo 'pkg install python' >&2
            exit 1
        fi
        exec python3 -I "$dir/timed_relay.py" "$@"
        ;;
    *)
        echo 'Usage · bash relay.sh [--timer] [--stats] | bash relay.sh --set-pin' >&2
        exit 1
        ;;
esac
echo 'Starting relay. In WGNI Aware, tap Allow connections. Press Ctrl+C to stop the relay.'
# The upstream process logs every destination at info level. Do not record that traffic.
./gnirehtet relay >/dev/null 2>&1 || {
    rc=$?
    if [[ "$rc" != 130 ]]; then
        echo 'Relay failed. Run it from the Termux home directory and check that port 31416 is free.' >&2
    fi
    exit "$rc"
}
