# NyxRoot

**Per-boot, app-managed root for the Realme 5 Pro (RMX1971 / RMX1971EX) on Android 9 build `RMX1971EX_11_A.20` (`4.9.112-perf+`).**

> **WARNING — experimental kernel exploit for one exact device build.**
> This project targets a locked-bootloader Realme 5 Pro on build `RMX1971EX_11_A.20`.
> It may cause kernel panics, data loss, overheating or an unbootable device if used
> on another build or under low-battery/high-load conditions. Use only on a device you
> own or are explicitly authorized to test. It does not unlock the bootloader, does not
> modify `/system`, and does not persist across reboots. Provided **AS IS**, without
> warranty. Not affiliated with Realme, OPPO, Qualcomm or Google.

## What this gives you

- Temporary **per-boot uid=0** on the exact stock A.20 build via CVE-2021-1905 (KGSL page UAF).
- A hardened userspace root daemon (`rootd`) started immediately after the credential patch.
- A tiny **Rust-powered Android manager app** (debug APK ~161 KB, arm64 only):
  - lists installed apps with a per-UID root toggle;
  - root console;
  - one-tap **Test su**.
- A non-setuid **`su` shim** exposed at `/system/xbin/su` by bind-mounting a staged copy of
  `/system/xbin` (the four stock xbin tools are preserved). Standard apps that look up `su`
  through `PATH`, `/system/xbin/su`, libsu, or open a persistent root shell work while the app's
  UID is allowed.
- `rootd` runs in the init mount namespace, so mounts performed by root apps are visible to the
  system. `chroot` works with the full capability set.

## What it does not do

- No bootloader unlock, no kernel patching, no AVB/verity bypass, no persistence across reboot.
- Apps hardcoded to `/system/bin/su` only are not handled. The bind mount is on `/system/xbin`,
  because `/system/bin` cannot be replaced cleanly without overlayfs.
- The manager app **cannot bootstrap root by itself**: before the exploit runs, SELinux is
  enforcing and no privileged daemon exists. Run the exploit once per boot from an adb shell;
  after that, manage root grants from the app.
- Revoking a UID blocks future `su` requests; already-running root processes are not killed.
- SELinux is set **permissive** for the whole system as part of the exploit. That is a temporary
  research tradeoff, not production security.

## Quick start

### 1. Build

Requirements: Linux x86_64, Android NDK r27c, Android SDK (build-tools 35.0.0, platform
android-35), JDK 21, Rust with target `aarch64-linux-android`, `cargo-ndk`, Python 3.

```sh
scripts/build.sh
```

Outputs:

```
build/bin/nyxroot
build/bin/rootd
build/bin/su
build/nyxroot-manager.apk
```

See [docs/BUILD.md](docs/BUILD.md) for environment variables, signing and reproducibility.

### 2. Deploy once per boot (or after rebuilding)

```sh
ANDROID_SERIAL=<your-device-serial> scripts/deploy.sh
```

This pushes `/data/local/tmp/{nyxroot,rootd,su}` and installs `nyxroot-manager.apk`.

### 3. Bootstrap root for this boot

Keep the screen off and battery healthy if possible:

```sh
adb shell 'input keyevent 26'   # optional: screen off
adb shell /data/local/tmp/nyxroot
```

The exploit prints diagnostics. On success it prints `[ROOT] launching root daemon`.
If the target page was reclaimed as a data page instead of a PTE page, the run ends without
root — just rerun `nyxroot`. The capture is probabilistic.

Verify:

```sh
adb shell '/data/local/tmp/rootd client "id; getenforce"'
adb shell -t '/data/local/tmp/rootd shell'      # interactive root PTY shell
```

### 4. Grant root to an app

Open **NyxRoot** on the device:

1. The status line should say **rootd: online**.
2. Filter for an app, tap its switch **ON**.
3. Force-stop/relaunch the target app so it re-detects `/system/xbin/su`.
4. For a quick check, toggle **NyxRoot** itself ON and tap **Test su**. Expected output:
   `uid=0(root) gid=0(root) groups=0(root)` and `Permissive`.
5. Use the **Root console** for arbitrary root commands from the app.

Policy is stored in `/data/local/tmp/nyxroot.d/policy` (root-owned, 0600) and survives
reboots, but the daemon and root itself are per-boot. You must rerun `nyxroot` after every
reboot.

## How it works

```
nyxroot (adb shell, uid 2000)
  └─ deterministic KGSL orphan → PTE-page capture → physical kernel scan
       ├─ patch current cred (uid/gid=0, full caps)
       ├─ selinux_enforcing = 0
       ├─ restore original PTE page, free ballast
       └─ exec rootd serve
            ├─ bind-mounts staged /system/xbin (with su) from init mount ns
            ├─ abstract Unix socket nyxroot, SO_PEERCRED auth
            ├─ per-UID allowlist (manager-only policy edits)
            └─ su shim (in app context) → rootd passes stdio FDs with SCM_RIGHTS
                 → rootd validates UID → spawns root shell, returns exit status
```

The full exploit chain, structural offsets and the arm64 `MAP_PRIVATE`/COW pitfall are
documented in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Security model

- Local abstract Unix socket only; no TCP listener.
- Every request is authenticated from kernel-provided `SO_PEERCRED`.
- Operator UIDs: `0` (root), `2000` (adb shell), and the installed manager package
  (`dev.nyxroot.manager`) resolved from `/data/system/packages.list`.
- Third-party apps only get `su` if their UID is in the allowlist.
- The `su` shim is **not setuid**; it runs with the caller's UID and asks `rootd`.
- The manager app authorizes by package UID, not by APK-signature pinning. See
  [SECURITY.md](SECURITY.md) for the threat model and known limitations.

## Repository layout

```
exploit/nyxroot.c     KGSL orphan + PTE capture + cred patch + rootd launch
daemon/rootd.c          hardened privileged daemon, policy, su backend, xbin bind mount
daemon/su.c             non-setuid su shim (SCM_RIGHTS fd passing)
app/                    Android manager: Java UI + Rust JNI cdylib
profiles/rmx1971-a20.json  exact supported build, offsets and constants
scripts/build.sh        build everything with NDK + cargo-ndk + SDK tools
scripts/deploy.sh       push binaries and install APK
docs/                   architecture, build and usage notes
```

## License

Apache-2.0. See [LICENSE](LICENSE).
