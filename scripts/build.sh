#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${OUT:-$ROOT/build}"

ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.2.12479018}"
JAVA_HOME="${JAVA_HOME:-$HOME/.local/opt/jdk-21}"
BUILD_TOOLS="${BUILD_TOOLS:-$ANDROID_HOME/build-tools/35.0.0}"
PLATFORM_JAR="${PLATFORM_JAR:-$ANDROID_HOME/platforms/android-35/android.jar}"
CC="${CC:-$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android28-clang}"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$HOME/.cargo/bin:$BUILD_TOOLS:$PATH"
export ANDROID_HOME ANDROID_NDK_HOME

CARGO="${CARGO:-$(command -v cargo || true)}"
CARGO_NDK="${CARGO_NDK:-$HOME/.cargo/bin/cargo-ndk}"

for f in "$CC" "$JAVA_HOME/bin/javac" "$BUILD_TOOLS/aapt2" "$BUILD_TOOLS/d8" \
         "$BUILD_TOOLS/zipalign" "$BUILD_TOOLS/apksigner" "$PLATFORM_JAR" \
         "$CARGO" "$CARGO_NDK"; do
    if [ -z "$f" ] || [ ! -e "$f" ]; then
        echo "missing required tool: ${f:-cargo}" >&2
        exit 1
    fi
done

rm -rf "$OUT"
mkdir -p "$OUT/bin" "$OUT/classes" "$OUT/dex" "$OUT/apk/lib/arm64-v8a" "$OUT/jniLibs" "$OUT/apk/assets"

echo "[1/4] building exploit and daemon"
"$CC" -O2 -Wall -o "$OUT/bin/nyxroot" "$ROOT/exploit/nyxroot.c"
"$CC" -O2 -Wall -Wextra -o "$OUT/bin/rootd" "$ROOT/daemon/rootd.c"
"$CC" -O2 -Wall -Wextra -o "$OUT/bin/su" "$ROOT/daemon/su.c"
"$CC" -O2 -Wall -Wextra -shared -fPIC -DNYXROOT_JNI \
    -o "$OUT/apk/lib/arm64-v8a/libnyxroot_exploit.so" "$ROOT/exploit/nyxroot.c"
chmod 755 "$OUT/bin/nyxroot" "$OUT/bin/rootd" "$OUT/bin/su"
cp "$OUT/bin/rootd" "$OUT/bin/su" "$OUT/apk/assets/"

echo "[2/4] building Rust JNI library"
(
    cd "$ROOT/app/rust"
    "$CARGO" ndk -t arm64-v8a -P 28 -o "$OUT/jniLibs" build --release
)
cp "$OUT/jniLibs/arm64-v8a/libnyxroot_manager.so" "$OUT/apk/lib/arm64-v8a/"

echo "[3/4] compiling Java and dex"
javac -Xlint:-options --release 8 -classpath "$PLATFORM_JAR" -d "$OUT/classes" \
    $(find "$ROOT/app/java" -name '*.java')
jar cf "$OUT/classes.jar" -C "$OUT/classes" .
"$BUILD_TOOLS/d8" --release --lib "$PLATFORM_JAR" --min-api 28 \
    --output "$OUT/dex" "$OUT/classes.jar"
cp "$OUT/dex/classes.dex" "$OUT/apk/classes.dex"
cp "$ROOT/app/AndroidManifest.xml" "$OUT/apk/AndroidManifest.xml"

echo "[4/4] compiling resources and packaging APK"
"$BUILD_TOOLS/aapt2" compile --dir "$ROOT/app/res" -o "$OUT/res.zip"
"$BUILD_TOOLS/aapt2" link -o "$OUT/base.apk" -I "$PLATFORM_JAR" \
    --manifest "$OUT/apk/AndroidManifest.xml" \
    -A "$OUT/apk/assets" \
    --min-sdk-version 28 --target-sdk-version 35 \
    --version-code 1 --version-name 0.1.0 \
    "$OUT/res.zip"

python3 - "$OUT" <<'PY'
import os, sys, zipfile
out = sys.argv[1]
base = os.path.join(out, "base.apk")
tmp = os.path.join(out, "base2.apk")
with zipfile.ZipFile(base, "r") as zin, zipfile.ZipFile(tmp, "w") as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        zi = zipfile.ZipInfo(item.filename, date_time=item.date_time)
        zi.compress_type = item.compress_type
        zi.external_attr = item.external_attr
        zout.writestr(zi, data)
    for path, arc in [
        (os.path.join(out, "apk/classes.dex"), "classes.dex"),
        (os.path.join(out, "apk/lib/arm64-v8a/libnyxroot_manager.so"),
         "lib/arm64-v8a/libnyxroot_manager.so"),
        (os.path.join(out, "apk/lib/arm64-v8a/libnyxroot_exploit.so"),
         "lib/arm64-v8a/libnyxroot_exploit.so"),
    ]:
        zi = zipfile.ZipInfo(arc, date_time=(2020, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.external_attr = 0o644 << 16
        with open(path, "rb") as f:
            zout.writestr(zi, f.read(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
os.replace(tmp, base)
PY

"$BUILD_TOOLS/zipalign" -f -P 16 4 "$OUT/base.apk" "$OUT/aligned.apk"

KS="${KEYSTORE:-$ROOT/.keys/debug.keystore}"
mkdir -p "$(dirname "$KS")"
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -alias "${KEY_ALIAS:-androiddebugkey}" \
        -storepass "${KEYSTORE_PASS:-android}" -keypass "${KEYSTORE_PASS:-android}" \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=NyxRoot,C=US" >/dev/null 2>&1
fi
"$BUILD_TOOLS/apksigner" sign --ks "$KS" \
    --ks-key-alias "${KEY_ALIAS:-androiddebugkey}" \
    --ks-pass "pass:${KEYSTORE_PASS:-android}" \
    --key-pass "pass:${KEYSTORE_PASS:-android}" \
    --out "$OUT/nyxroot-manager.apk" "$OUT/aligned.apk"
"$BUILD_TOOLS/apksigner" verify "$OUT/nyxroot-manager.apk"

ls -lh "$OUT/bin/nyxroot" "$OUT/bin/rootd" "$OUT/bin/su" \
       "$OUT/nyxroot-manager.apk"
