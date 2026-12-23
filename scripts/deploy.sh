#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${OUT:-$ROOT/build}"

ADB=(adb)
if [ -n "${ANDROID_SERIAL:-}" ]; then
    ADB+=(-s "$ANDROID_SERIAL")
fi

for f in "$OUT/bin/nyxroot" "$OUT/bin/rootd" "$OUT/bin/su" "$OUT/nyxroot-manager.apk"; do
    if [ ! -e "$f" ]; then
        echo "missing build output: $f (run scripts/build.sh first)" >&2
        exit 1
    fi
done

"${ADB[@]}" push "$OUT/bin/nyxroot" /data/local/tmp/nyxroot
"${ADB[@]}" push "$OUT/bin/rootd" /data/local/tmp/rootd
"${ADB[@]}" push "$OUT/bin/su" /data/local/tmp/su
"${ADB[@]}" shell 'chmod 755 /data/local/tmp/nyxroot /data/local/tmp/rootd /data/local/tmp/su; sync'

if [ "${INSTALL_APK:-1}" = "1" ]; then
    "${ADB[@]}" install -r "$OUT/nyxroot-manager.apk"
fi

echo "deployed. On the device, run /data/local/tmp/nyxroot once per boot."
