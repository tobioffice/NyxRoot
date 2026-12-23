#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${OUT:-$ROOT/build}"

ADB=(adb)
if [ -n "${ANDROID_SERIAL:-}" ]; then
    ADB+=(-s "$ANDROID_SERIAL")
fi

APK="$OUT/nyxroot-manager.apk"
if [ ! -e "$APK" ]; then
    echo "missing build output: $APK (run scripts/build.sh first)" >&2
    exit 1
fi

"${ADB[@]}" install -r "$APK"

# Optional developer fallback: CLI exploit at /data/local/tmp/nyxroot.
# Normal use is entirely in-app; this is only for debugging without the UI.
if [ "${PUSH_CLI:-0}" = "1" ]; then
    for f in "$OUT/bin/nyxroot" "$OUT/bin/rootd" "$OUT/bin/su"; do
        if [ ! -e "$f" ]; then
            echo "missing build output: $f (run scripts/build.sh first)" >&2
            exit 1
        fi
    done
    "${ADB[@]}" push "$OUT/bin/nyxroot" /data/local/tmp/nyxroot
    "${ADB[@]}" push "$OUT/bin/rootd" /data/local/tmp/rootd
    "${ADB[@]}" push "$OUT/bin/su" /data/local/tmp/su
    "${ADB[@]}" shell 'chmod 755 /data/local/tmp/nyxroot /data/local/tmp/rootd /data/local/tmp/su; sync'
    echo "installed. Optional CLI fallback: /data/local/tmp/nyxroot"
else
    echo "installed. Open NyxRoot and tap 'Root this device'."
fi
