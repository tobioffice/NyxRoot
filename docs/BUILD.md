# Build and deploy

## Tools

The build script expects:

- Linux x86_64 host with Python 3 (used to package the APK without requiring `zip`).
- Android SDK platform `android-35` and build-tools `35.0.0`.
- Android NDK r27c (`27.2.12479018`).
- JDK 21 (`javac`, `keytool`, `jar`).
- Rust with target `aarch64-linux-android` and `cargo-ndk`.
- `adb` for deployment.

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
build/bin/nyxroot           exploit + cred patch + rootd exec
build/bin/rootd               hardened root daemon
build/bin/su                  non-setuid su shim
build/nyxroot-manager.apk  manager app (arm64-v8a only)
```

The Rust library is built with `opt-level = "z"`, LTO, one codegen unit, panic=abort and
stripped symbols. Linker flags request 16 KiB ELF page alignment; the APK is zipaligned with
`-P 16` and signed (v3 by default for minSdk 28).

## Deploy

```sh
ANDROID_SERIAL=<serial> scripts/deploy.sh
```

This pushes:
- `nyxroot` → `/data/local/tmp/nyxroot`
- `rootd` → `/data/local/tmp/rootd`
- `su` → `/data/local/tmp/su`
- installs `nyxroot-manager.apk` with `adb install -r`

Set `INSTALL_APK=0` to skip installing the APK.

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
