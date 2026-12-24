<img src="assets/icon.png" width="112" align="right" alt="NyxRoot icon">

# NyxRoot

**One-tap, per-boot root for the Realme 5 Pro (RMX1971 / RMX1971EX) on Android 9 build
`RMX1971EX_11_A.20` (`4.9.112-perf+`).**

> **WARNING — experimental kernel exploit for one exact device build.**
> This project targets a locked-bootloader Realme 5 Pro on build `RMX1971EX_11_A.20`.
> It may cause kernel panics, data loss, overheating or an unbootable device if used
> on another build or under low-battery/high-load conditions. Use only on a device you
> own or are explicitly authorized to test. It does not unlock the bootloader, does not
> modify `/system`, and does not persist across reboots. Provided **AS IS**, without
> warranty. Not affiliated with Realme, OPPO, Qualcomm or Google.

## Download and use the app

1. On your phone, open the **[latest release](https://github.com/tobioffice/NyxRoot/releases/latest)**
   and download `nyxroot-manager-v0.1.0.apk`.
2. Tap the downloaded APK to install it. If prompted, allow **Install unknown apps** for
   your browser/file manager. *(The v0.1.0 APK is debug-signed for testing/sideloading.)*
3. Open **NyxRoot** and stay on the **Root** tab.
4. Tap **Root this device** and keep the screen on while it runs. The exploit can take up
   to a minute. If the capture misses, the app reports failure safely—just tap it again.
5. When it succeeds, the status card turns green: **Root active for this boot**. Tap
   **Test su** to confirm `uid=0(root)` and `Permissive`, or tap **Root shell** to run commands.
6. Open the **Apps** tab to choose which apps may use root:
   - Search by app name, package, or UID.
   - Tick **System apps** to include system packages in the list.
   - Flip an app's switch **ON** to allow its UID to request root through
     `/system/xbin/su`; flip it **OFF** to deny future requests.

Everything is done from the app: **no adb commands or separately pushed binaries are
needed**. Root, `rootd`, the `/system/xbin/su` mount, and all app grants last only until
the phone reboots; grants are cleared automatically on the next boot.

<p align="center">
  <img src="assets/screenshots/root-tab.png" width="320" alt="NyxRoot Root tab">
  &nbsp;&nbsp;
  <img src="assets/screenshots/apps-tab.png" width="320" alt="NyxRoot Apps tab">
</p>

### What the app gives you

- **Root tab:** status card, primary **Root this device** button, **Root shell**,
  **Test su**, **Refresh**, and a live exploit output panel.
- **Apps tab:** searchable app list, **System apps** filter, allowed-app counter, and
  per-app root switches.
- **`rootd`** privileged daemon on a local abstract Unix socket (`nyxroot`), authorized
  from kernel-provided `SO_PEERCRED` UIDs.
- Non-setuid **`su` shim** at `/system/xbin/su` (bind-mounted with the stock xbin tools
  preserved). Apps using `/system/xbin/su`, `PATH` lookup, libsu, or a persistent root
  shell work once their UID is allowed.
- The manager app's UID is always an operator, so **Test su** and **Root shell** work
  without adding NyxRoot to its own app list.

### What it does not do

- No bootloader unlock, AVB/verity bypass, kernel image replacement, or persistence.
- Apps hardcoded to `/system/bin/su` only are not handled (the bind mount is on
  `/system/xbin`).
- Revoking a UID blocks future `su` requests; already-running root processes are not killed.
- SELinux is set **permissive** for the whole system while rooted. This is a temporary
  research tradeoff, not a hardened production root solution.
- The exploit capture is probabilistic. If an attempt misses the PTE reclamation, the app
  reports failure safely; tap **Root this device** again.

## Optional: install the APK with adb

If you prefer installing from a computer instead of downloading on the phone:

```sh
adb install -r nyxroot-manager-v0.1.0.apk
```

Then follow steps 3–6 above on the phone. Normal use needs nothing pushed to
`/data/local/tmp`.

## How it works

```
NyxRoot app (dev.nyxroot.manager)
  ├─ stages rootd/su from APK assets into app-private files
  ├─ forks a clean helper process BEFORE creating any exploit mappings
  └─ libnyxroot_exploit.so (same process, worker thread)
       ├─ KGSL orphan → PTE-page capture → physical kernel scan
       ├─ patches anti-root gate: boot_state = 0 (is_unlocked() → true)
       ├─ patches app credentials/caps to uid 0; clears seccomp on worker + helper
       ├─ sets selinux_enforcing = 0
       ├─ copies rootd/su to /data/local/tmp (OPPO blocks exec from /data/data)
       ├─ signals helper: setresuid(0,0,0) → unshare creds → exec /data/local/tmp/rootd
       ├─ restores the app's shared cred to its package UID so the UI stays normal
       └─ restores original PTE entries before returning to Java
  └─ polls rootd, updates the UI, and keeps running as a normal app
```

`rootd` enters the init mount namespace, stages `/system/xbin` plus `su` and bind-mounts it
over `/system/xbin`, binds abstract socket `nyxroot`, and forks a detached daemon. The
manager app talks to `rootd` through Rust JNI (`nativePing`, `nativeExec`, `nativeAllowed`,
`nativeToggle`).

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full exploit chain, exact offsets,
vendor anti-root details and daemon protocol.

## Security model

- Local abstract Unix socket only; no TCP listener.
- Every request is authorized from kernel-provided `SO_PEERCRED`.
- Operator UIDs: `0` (root), `2000` (adb shell), and the installed manager package
  (`dev.nyxroot.manager`) resolved from `/data/system/packages.list`. Operators may run
  commands, manage the allowlist and use `su`.
- Third-party apps may request `su` only if their UID is in the current-boot allowlist.
- The `su` shim is **not setuid**; it runs as the caller and asks `rootd` over the socket.
- Grants are stored in `/data/local/tmp/nyxroot.d/policy` (root-owned `0600`) and reset
  when the kernel boot ID changes.
- Manager identity is package-UID based, not APK-signature pinned. See
  [SECURITY.md](SECURITY.md) for the threat model and known limitations.

## Building from source

Requirements: Linux x86_64, Android NDK r27c, Android SDK (build-tools 35.0.0, platform
android-35), JDK 21, Rust with target `aarch64-linux-android`, `cargo-ndk`, Python 3.

```sh
scripts/build.sh
```

Outputs:

```
build/nyxroot-manager.apk     self-contained manager app (arm64-v8a)
build/bin/nyxroot             optional CLI exploit (developer fallback)
build/bin/rootd               privileged daemon (packaged as APK asset)
build/bin/su                  su shim (packaged as APK asset)
```

The APK includes `libnyxroot_exploit.so`, `libnyxroot_manager.so`, the `rootd`/`su`
assets, and adaptive + legacy launcher icons. See [docs/BUILD.md](docs/BUILD.md) for
build details, signing, and the optional `PUSH_CLI=1` developer CLI fallback.

## Repository layout

```
exploit/nyxroot.c          KGSL orphan + PTE capture + anti-root/seccomp/cred patching
daemon/rootd.c             privileged daemon, policy, su backend, xbin bind mount
daemon/su.c                non-setuid su shim (SCM_RIGHTS fd passing)
app/java/                  Android manager UI (Root / Apps tabs)
app/rust/                  Rust JNI socket bridge (libnyxroot_manager.so)
app/res/                   launcher icon (adaptive + legacy mipmaps)
app/AndroidManifest.xml    package dev.nyxroot.manager, hardwareAccelerated=false
assets/                    icon, social preview, and UI screenshots
profiles/rmx1971-a20.json  exact supported build, offsets and constants
scripts/build.sh           build exploit/daemon/Rust/Java + aapt2 -A assets + sign APK
scripts/deploy.sh          install APK (optional PUSH_CLI=1 for CLI fallback)
docs/                      architecture and build notes
```

## License

Apache-2.0. See [LICENSE](LICENSE).
