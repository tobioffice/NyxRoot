# Build and deploy

## Tools

The build script expects:

- Linux x86_64 host with Python 3 (used only to add `classes.dex` and the JNI `.so`
  libraries to the APK after `aapt2 link`).
- Android SDK platform `android-35` and build-tools `35.0.0`.
- Android NDK r27c (`27.2.12479018`).
- JDK 21 (`javac`, `keytool`, `jar`).
- Rust with target `aarch64-linux-android` and `cargo-ndk`.
- `adb` for installation.

Defaults can be overridden with environment variables:

```sh
ANDROID_HOME=...        # default ~/Android/Sdk
ANDROID_NDK_HOME=...    # default $ANDROID_HOME/ndk/27.2.12479018
JAVA_HOME=...           # default ~/.local/opt/jdk-21
BUILD_TOOLS=...         # default $ANDROID_HOME/build-tools/35.0.0
PLATFORM_JAR=...        # default $ANDROID_HOME/platforms/android-35/android.jar
CC=...                  # default NDK aarch64-linux-android28-clang
CARGO=...               # default cargo
KEYSTORE=...            # default .keys/debug.keystore (gitignored)
KEY_ALIAS=androiddebugkey
KEYSTORE_PASS=android
OUT=build
scripts/build.sh
```

## Build outputs

```
build/bin/nyxroot             optional CLI exploit (developer fallback)
build/bin/rootd               hardened root daemon (packaged as APK asset)
build/bin/su                  non-setuid su shim (packaged as APK asset)
build/nyxroot-manager.apk     self-contained manager app (arm64-v8a)
```

The APK contains:

- `classes.dex`
- `lib/arm64-v8a/libnyxroot_manager.so` (Rust JNI socket bridge)
- `lib/arm64-v8a/libnyxroot_exploit.so` (exploit + rootd launcher)
- `assets/rootd`, `assets/su` (included via `aapt2 link -A`)

The Rust library is built with `opt-level = "z"`, LTO, one codegen unit, panic=abort and
stripped symbols. Linker flags request 16 KiB ELF page alignment; the APK is zipaligned with
`-P 16` and signed (v3 by default for minSdk 28).

**Asset packaging note:** `rootd` and `su` must be included with `aapt2 link -A`. Adding
`assets/*` with Python `zipfile` after linking produced APK entries that Android's
`AssetManager` read as zero bytes on the target device.

## Install / deploy

Normal use needs only the APK:

```sh
adb install -r build/nyxroot-manager.apk
# or: ANDROID_SERIAL=<serial> scripts/deploy.sh
```

Open NyxRoot, go to the **Root** tab, and tap **Root this device**. No adb commands or
pre-pushed exploit/daemon binaries are needed on the phone.

Optional developer CLI fallback:

```sh
PUSH_CLI=1 scripts/deploy.sh
adb shell /data/local/tmp/nyxroot
```

`PUSH_CLI=1` pushes `nyxroot`, `rootd` and `su` to `/data/local/tmp` for debugging without
the UI. The app path stages `rootd`/`su` itself.

## Signing for releases

Do not distribute debug-signed APKs. Generate a release keystore outside the repository:

```sh
keytool -genkeypair -keystore my-release.jks -alias release \
  -storepass '...' -keypass '...' -keyalg RSA -keysize 3072 -validity 10000
KEYSTORE=$PWD/my-release.jks KEY_ALIAS=release KEYSTORE_PASS='...' scripts/build.sh
```

Keep `.keys/`, keystores and `build/` out of version control (they are in `.gitignore`).

## Reproducibility notes

- C binaries: NDK r27c clang, API level 28. Build paths are not embedded by default.
- Rust: dependencies are pinned in `app/rust/Cargo.lock`; target is
  `aarch64-linux-android`, API 28, NDK r27c.
- Java: `javac --release 8` against `android-35/android.jar`; dexed by d8 `--min-api 28`.
- Package signing is non-deterministic by nature; compare unsigned APK contents or use
  reproducible build tooling if you need bit-identical releases.
- No vendor firmware, boot images, extracted kernels or signing keys are required to build
  or included in this repository.
