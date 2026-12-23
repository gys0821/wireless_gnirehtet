#!/usr/bin/env bash
# Extract only the pinned tree. An existing local mirror can be used offline.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
dest=${1:?new source directory required}
commit=67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6
case ${WGNI_WIRELESS_RELAY:-0} in
    0|1) ;;
    *) echo 'WGNI_WIRELESS_RELAY must be 0 or 1' >&2; exit 1 ;;
esac
mkdir -- "$dest"
if [[ -n ${GNIREHTET_SOURCE:-} ]]; then
    git -C "$GNIREHTET_SOURCE" archive "$commit" relay-rust | tar -x -C "$dest"
else
    git clone -q --branch v2.5.1 --single-branch --depth=1 \
        https://github.com/Genymobile/gnirehtet.git "$dest"
    test "$(git -C "$dest" rev-parse HEAD)" = "$commit"
fi
if [[ ${WGNI_WIRELESS_RELAY:-0} == 1 ]]; then
    patch -s -d "$dest" -p1 --batch --forward --fuzz=0 < "$root/upstream/wireless-relay.patch"
fi
