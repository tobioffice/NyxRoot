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

## What this gives you

- **Root straight from the app.** Install the APK, open NyxRoot and tap **Root this device**.
  No adb commands, no separately pushed exploit or daemon binaries.
- A modern two-tab manager:
  - **Root** tab: status card, primary root button, **Root shell**, **Test su**, **Refresh**,
    and a live exploit output panel.
  - **Apps** tab: search by name/package/UID, optional **System apps** filter, and per-app
    root switches. Grants apply for the current boot and reset on reboot.
- `rootd`, a small privileged daemon started by the exploit, which listens on a local abstract
  socket (`nyxroot`) and authorizes every request from kernel-provided `SO_PEERCRED` UIDs.
- A non-setuid **`su` shim** exposed at `/system/xbin/su` by bind-mounting a staged copy of
  `/system/xbin` in the init mount namespace. Standard apps using `/system/xbin/su`, `PATH`
  lookup, libsu, or a persistent root shell work once their UID is allowed.
- **Root shell** commands from the app, and **Test su** which runs
  `/system/xbin/su -c "id; getenforce"` as the manager app.

Root is **per boot**. Rebooting removes uid 0, the daemon, the xbin bind mount, SELinux
permissive mode and all app grants.

## What it does not do

- No bootloader unlock, AVB/verity bypass, kernel image replacement or persistence.
- Apps hardcoded to `/system/bin/su` only are not handled (the bind mount is on
  `/system/xbin`).
- Revoking a UID blocks future `su` requests; already-running root processes are not killed.
- SELinux is set **permissive** for the whole system while rooted. This is a temporary
  research tradeoff, not a hardened production root solution.
- The exploit capture is probabilistic. If an attempt misses the PTE reclamation, the app
  reports failure safely; tap **Root this device** again.

## Quick start

### 1. Build

Requirements: Linux x86_64, Android NDK r27c, Android SDK (build-tools 35.0.0, platform
android-35), JDK 21, Rust with target `aarch64-linux-android`, `cargo-ndk`, Python 3.

```sh
scripts/build.sh
```

Outputs:

```
build/bin/nyxroot             optional CLI exploit (developer fallback)
build/bin/rootd               privileged daemon (packaged as APK asset)
build/bin/su                  su shim (packaged as APK asset)
build/nyxroot-manager.apk     self-contained manager app (arm64-v8a)
```

The APK includes `libnyxroot_exploit.so`, `libnyxroot_manager.so`, and the `rootd`/`su`
assets. See [docs/BUILD.md](docs/BUILD.md) for build details and signing.

### 2. Install the app

```sh
adb install -r build/nyxroot-manager.apk
# or: scripts/deploy.sh
```

Normal use needs nothing else pushed to the phone.

### 3. Tap Root this device

Open **NyxRoot** on the phone:

1. On the **Root** tab, tap **Root this device** and keep the screen on. The exploit can take
   up to a minute. If the capture misses, tap it again.
2. When it succeeds, the status card turns green: **Root active for this boot**, and the
   live output shows the exploit log tail.
3. Tap **Test su** to verify `/system/xbin/su` returns `uid=0(root)` and `Permissive`, or use
   **Root shell** for arbitrary commands.

### 4. Allow root for apps

On the **Apps** tab:

1. Search for an app or tick **System apps** to widen the list.
2. Flip its switch **ON**. The header pill shows how many UIDs are allowed.
3. The app can now request root through `/system/xbin/su` until reboot. Flip the switch
   **OFF** to deny future requests.

The manager app's own UID is always an operator, so **Test su** and **Root shell** work
without adding NyxRoot to its own list. Grants are stored in
`/data/local/tmp/nyxroot.d/policy` (root-only `0600`) and are cleared automatically when the
kernel boot ID changes.

### Optional developer CLI fallback

The CLI is only for debugging the exploit without the UI:

```sh
PUSH_CLI=1 scripts/deploy.sh
adb shell 'input keyevent 26'       # optional: screen off
adb shell /data/local/tmp/nyxroot   # retry if the capture misses
```

## How it works

```
NyxRoot app (dev.nyxroot.manager)
  ├─ stages rootd/su into app-private files directory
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
  └─ polls rootd, updates UI, keeps running as a normal app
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
- Manager identity is package-UID based, not APK-signature pinned. See
  [SECURITY.md](SECURITY.md) for the threat model and known limitations.

## Repository layout

```
exploit/nyxroot.c          KGSL orphan + PTE capture + anti-root/seccomp/cred patching
daemon/rootd.c             privileged daemon, policy, su backend, xbin bind mount
daemon/su.c                non-setuid su shim (SCM_RIGHTS fd passing)
app/java/                  Android manager UI (Root / Apps tabs)
app/rust/                  Rust JNI socket bridge (libnyxroot_manager.so)
app/res/                   launcher icon (adaptive + legacy mipmaps)
app/AndroidManifest.xml    package dev.nyxroot.manager, hardwareAccelerated=false
assets/                    icon.svg / icon.png brand assets for GitHub and releases
profiles/rmx1971-a20.json  exact supported build, offsets and constants
scripts/build.sh           build exploit/daemon/Rust/Java + aapt2 -A assets + sign APK
scripts/deploy.sh          install APK (optional PUSH_CLI=1 for CLI fallback)
docs/                      architecture and build notes
```

## License

Apache-2.0. See [LICENSE](LICENSE).
