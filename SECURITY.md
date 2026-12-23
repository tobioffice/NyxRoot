# Security policy and threat model

## Supported configuration

Only the stock Realme 5 Pro build checked by `nyxroot --check`:

- `ro.product.model`: `RMX1971`
- `ro.build.display.id`: `RMX1971EX_11_A.20`
- `ro.build.version.ota`: `RMX1971EX_11.A.20_2010_202007162042`
- kernel release: `4.9.112-perf+`
- 4 KiB pages, 39-bit VA

Running on any other build is unsupported. `nyxroot` aborts before touching KGSL if the
model, kernel release or build marker does not match. `nyxroot --check` prints the detected
values and exits without exploiting.

## Trust model (per boot)

1. **Bootstrap is operator-driven.** `nyxroot` is run from an adb shell (UID 2000). It
   exploits a vendor kernel bug to obtain UID 0 and sets SELinux permissive. Once running,
   the system is not security-hardened; this is a research/temporary-root project.
2. **rootd authentication.** The daemon listens on a local abstract Unix socket
   `nyxroot`. Every connection is identified by `SO_PEERCRED` (kernel-supplied UID/PID);
   request payloads never select their own identity.
3. **Roles.**
   - Operator: UID 0, UID 2000 (adb shell), or the UID of package
     `dev.nyxroot.manager` as listed in `/data/system/packages.list`.
   - Operators may run root commands/PTY shells (`C`/`S`) and list/modify policy (`L`/`T`).
   - Any other UID may only send a `su` request (`R`). It is allowed iff its UID is in
     `/data/local/tmp/nyxroot.d/policy` and then gets a root shell.
4. **su shim.** `/system/xbin/su` is an ordinary 0755 executable, not setuid. It connects to
   rootd, sends argv/cwd and its stdin/stdout/stderr via `SCM_RIGHTS`, and waits for the root
   child's exit status. The daemon cleans supplementary groups and sets uid/gid 0.
5. **Policy storage.** `/data/local/tmp/nyxroot.d` is root-owned mode 0700; `policy` is mode
   0600. Each handler reloads the policy file, so changes take effect immediately.

## Known limitations

- **SELinux is permissive.** Any app can connect to the socket; authorization relies entirely
  on rootd's UID checks.
- **Manager identity is package-UID based.** rootd resolves `dev.nyxroot.manager` from
  `/data/system/packages.list`; it does not pin the APK signing certificate. Install the
  manager APK before bootstrapping root; do not install an untrusted app with the same package
  name. If an APK-signature pin is wanted, build both from a controlled release key and add a
  manager certificate check.
- **Policy changes are last-writer-wins.** Concurrent `allow`/`deny` requests can race; the
  manager UI serializes its own requests.
- **No revocation of running root shells.** Removing an allowlist entry only blocks future
  `su` requests. A root app can also read/write anything once granted, including the manager
  and daemon.
- **`/system/bin/su` is not provided.** Only `/system/xbin/su` (and PATH lookup) works.
- **Debug build key.** `scripts/build.sh` generates `.keys/debug.keystore` outside version
  control. Do not distribute debug-signed APKs as releases; use your own release keystore via
  `KEYSTORE`, `KEY_ALIAS`, `KEYSTORE_PASS`.
- **Per-boot only.** Rebooting removes root, SELinux permissive, the daemon, the bind mount
  and the abstract socket. Files under `/data/local/tmp` and the policy file persist.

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
