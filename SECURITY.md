# Security policy and threat model

## Supported configuration

Only the stock Realme 5 Pro build checked by the app/CLI:

- `ro.product.model`: `RMX1971`
- `ro.build.display.id`: `RMX1971EX_11_A.20`
- `ro.build.version.ota`: `RMX1971EX_11.A.20_2010_202007162042`
- kernel release: `4.9.112-perf+`
- 4 KiB pages, 39-bit VA

Running on any other build is unsupported. The exploit aborts before touching KGSL if the
model, kernel release or build marker does not match.

## Trust model (per boot)

1. **Bootstrap is app-driven.** The user installs `dev.nyxroot.manager`, opens it and taps
   **Root this device**. The app's JNI exploit obtains UID 0, starts `rootd` from a clean
   helper process, then restores the app's own credentials to its package UID. No adb shell
   or separately pushed daemon binaries are required. The device must already be authorized
   for USB/ADB installation or the APK sideloaded by the owner.
2. **rootd authentication.** The daemon listens on a local abstract Unix socket `nyxroot`.
   Every connection is identified by `SO_PEERCRED` (kernel-supplied UID/PID); request
   payloads never select their own identity.
3. **Roles.**
   - Operator: UID 0, UID 2000 (adb shell), or the UID of package
     `dev.nyxroot.manager` as listed in `/data/system/packages.list`. Operators may run
     root commands/PTY shells (`C`/`S`), list/modify policy (`L`/`T`), and use `su` (`R`).
     The manager app being an operator is what makes **Test su** and **Root shell** work.
   - Any other UID may send a `su` request (`R`), allowed only if its UID is in the
     current-boot policy.
4. **su shim.** `/system/xbin/su` is an ordinary 0755 executable, not setuid. It connects to
   rootd, sends argv/cwd and stdin/stdout/stderr via `SCM_RIGHTS`, and waits for the root
   child's exit status. The daemon cleans supplementary groups and sets uid/gid 0.
5. **Policy storage.** `/data/local/tmp/nyxroot.d` is root-owned mode 0700; `policy` is mode
   0600 and updated via temp file + rename + fsync. Each handler reloads the policy file.
   On a new kernel boot (`/proc/sys/kernel/random/boot_id` change), rootd deletes the
   policy and records the new boot ID, so app grants reset every boot.
6. **Per-boot bypasses.** The exploit writes the kernel `boot_state` global to 0 to skip the
   OPPO anti-root syscall wrapper and sets `selinux_enforcing` to 0. Both are in-memory
   changes only and disappear on reboot.

## Known limitations

- **SELinux is permissive while rooted.** Any app can connect to the socket; authorization
  relies entirely on rootd's UID checks.
- **Manager identity is package-UID based.** rootd resolves `dev.nyxroot.manager` from
  `/data/system/packages.list`; it does not pin the APK signing certificate. Install the
  manager APK before rooting; do not install an untrusted app with the same package name.
  If an APK-signature pin is wanted, build both from a controlled release key and add a
  manager certificate check.
- **Policy changes are last-writer-wins.** Concurrent `allow`/`deny` requests can race; the
  manager UI serializes its own requests.
- **No revocation of running root shells.** Removing an allowlist entry only blocks future
  `su` requests. A root app can read/write anything once granted, including the manager
  and daemon.
- **`/system/bin/su` is not provided.** Only `/system/xbin/su` (and PATH lookup) works.
- **Debug build key.** `scripts/build.sh` generates `.keys/debug.keystore` outside version
  control. Do not distribute debug-signed APKs as releases; use your own release keystore via
  `KEYSTORE`, `KEY_ALIAS`, `KEYSTORE_PASS`.
- **Per-boot only, with kernel-exploit risk.** Rebooting removes root, SELinux permissive,
  the daemon, the bind mount, the abstract socket and app grants. The exploit relies on a
  vendor kernel memory-corruption bug and can cause panics or data loss, especially on a
  worn battery or unsupported build. The PTE capture is probabilistic; failed attempts are
  reported without leaving root.

## Reporting

Please use GitHub private vulnerability reporting (Security → Report a vulnerability) for
issues in this project, such as:

- a rootd authorization/policy bypass (e.g. an unallowed UID gaining `C`/`S`/`R`);
- manager authentication confusion or token/policy injection;
- su shim privilege or protocol bugs;
- build/release integrity issues.

Do **not** attach firmware images, boot dumps, serial numbers, IMEIs, keystores or personal
logs. Already-public vulnerabilities in vendor kernels or the CVE itself are out of scope for
this project's security reports.
