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
mode_file="${HOME:?}/.config/wgni/relay.mode"
save=false
action=--timer
if [[ $# -eq 0 ]]; then
    if [[ -e "$mode_file" || -L "$mode_file" ]]; then
        # Both valid settings are seven ASCII characters and a newline.
        if [[ ! -f "$mode_file" || -L "$mode_file" || $(stat -c %s "$mode_file") != 8 ]] ||
            ! IFS= read -r mode < "$mode_file" || [[ $mode != managed && $mode != regular ]]; then
            echo 'Invalid relay setting. Run bash relay.sh --managed or bash relay.sh --regular.' >&2
            exit 1
        fi
    elif [[ -t 0 ]]; then
        echo 'App control supports sharing with or without a timer and stops the relay when sharing ends.'
        echo 'Your choice will be saved. Change it with --managed or --regular.'
        IFS= read -r -p 'Use app-controlled relay? [Y/n] ' answer
        case "$answer" in
            ""|[Yy]|[Yy][Ee][Ss]) mode=managed ;;
            [Nn]|[Nn][Oo]) mode=regular ;;
            *) echo 'Enter Y or N.' >&2; exit 1 ;;
        esac
        save=true
    else
        # Keep existing non-interactive launchers working until the user opts in.
        mode=regular
    fi
elif [[ $# -eq 1 && ( $1 == --managed || $1 == --regular ) ]]; then
    mode=${1#--}
    save=true
elif [[ $# -eq 1 && ( $1 == --timer || $1 == --timer-openvpn || $1 == --set-pin ||
                      $1 == --auto || $1 == --auto-openvpn || $1 == --setup-auto ) ]]; then
    # App launches and setup never change the saved manual launch mode.
    mode=managed
    action=$1
else
    echo 'Usage · bash relay.sh [--managed | --regular | --timer | --timer-openvpn | --set-pin | --setup-auto | --auto | --auto-openvpn]' >&2
    exit 1
fi
if [[ $save == true ]]; then
    # Save the choice even if setup fails. A retry must never silently start an unmanaged relay.
    mkdir -p "${mode_file%/*}"
    tmp=$(mktemp "$mode_file.XXXXXX")
    trap 'rm -f -- "$tmp"' EXIT
    printf '%s\n' "$mode" > "$tmp"
    mv -fT -- "$tmp" "$mode_file"
    trap - EXIT
fi
if [[ $mode == managed ]]; then
    if ! command -v python3 >/dev/null; then
        echo 'For app control, install Python in Termux.' >&2
        echo 'pkg install python' >&2
        exit 1
    fi
    exec python3 -I "$dir/timed_relay.py" "$action"
fi
echo 'Starting relay. In WGNI Aware, tap Allow connections. Press Ctrl+C to stop the relay.'
# The upstream process logs every destination at info level. Do not record that traffic.
./gnirehtet relay >/dev/null 2>&1 || {
    rc=$?
    if [[ "$rc" != 130 ]]; then
        echo 'Relay failed. Run it from the Termux home directory and check that port 31416 is free.' >&2
    fi
    exit "$rc"
}
