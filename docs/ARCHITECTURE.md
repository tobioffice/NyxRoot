# Architecture

## 1. Exploit: KGSL orphan → PTE capture → root

Target: RMX1971 A.20, arm64, 4 KiB pages, 39-bit VA (`PAGE_OFFSET = 0xffffffc000000000`),
kernel `4.9.112-perf+`. The exploit runs in-process inside the manager app via JNI
(`libnyxroot_exploit.so`); the CLI binary `nyxroot` uses the same code path.

### 1.1 Deterministic KGSL orphan

1. Allocate an order-0 KGSL object `E` (`GPUOBJ_ALLOC`, 4 KiB, WB/CPU-mappable).
2. `mmap(E, XP)`; then `munmap(XP)`. The GPU mapping at XP remains while user `useraddr`
   is cleared.
3. Try `mmap(E, XC)` at a different address. `kgsl_mmu_map` fails because the memdesc is
   still `MAPPED`; its error path calls `kgsl_mmu_put_gpuaddr()`, which zeroes
   `memdesc.gpuaddr` while leaving the XP GPU page-table entry in place.
4. `GPUOBJ_FREE(E)`: since `memdesc.gpuaddr == 0`, XP is never unmapped, and the backing
   physical page is returned to the KGSL pool. XP is now a dangling GPU virtual alias to
   a freed 4 KiB page.

No timing race is needed for the orphan step. Because the app process's KGSL context shares
SVM reservations across runs, each attempt creates its orphan at a distinct slot
(`0xb0000000 + slot * 0x01000000`, 56 slots) and frees the VA range afterwards.

### 1.2 Reclaiming the page as a PTE page

- Drain the KGSL order-1 (8 KiB) pool with 8192 live objects so pool-shrinker scans reach
  the order-0 pool, then drain order-0 with 65536 live 4 KiB objects.
- Free 112 prefilled pages so the target lands near depth 111, then allocate `E` and free
  it; free the remaining 65424 order-0 objects behind it.
- Allocate ~64 MB batches of ballast until the zone is below its low watermark.
- Start 8 spray threads; each writes page 0 of every second 2 MiB chunk in a 128 GiB
  `MAP_NORESERVE` private VMA (allocating data pages and leaf PTE pages), while the main
  thread pushes another 64 MB of ballast. Direct reclaim and the KGSL pool shrinker free
  the target page, and a subsequent page-table allocation can claim it.

The target page is read back through the orphan GPU alias after cache thrash. Expected
results:

- A PTE page for a 2 MiB chunk has one present entry (`...f53` low bits; template e.g.
  `0x00e800021128bf53`) when only page 0 was touched.
- If the target is captured as a normal data page, the run ends cleanly; rerun.

Ownership is proven by GPU-writing `0` to entry 0 and scanning `mincore()` over the spray
chunks until a 2 MiB chunk reports its first page non-resident.

While running as an unprivileged app with SELinux enforcing, `/proc/zoneinfo` is denied.
The exploit falls back to `/proc/meminfo` (`MemFree / 4` pages) with the A.20 low-watermark
sum `25496` pages.

### 1.3 Forge PTEs and locate the kernel

- Template flags are taken from the captured PTE; `PA_MASK = 0x0000FFFFFFFFF000ULL`.
- PTE entries are written through the orphan GPU alias with `CP_MEM_WRITE` while the
  process is pinned to CPU 0. The target physical range `0x80000000..0x86000000` is
  scanned in 64 KiB steps for the arm64 Image magic `0x644d5241` at `+0x38`.
- Offsets are relative to the Image base (`_text` physical; observed `0x80080000`):
  - `linux_banner 0x1180078`
  - `memstart_addr 0x180e060` (signed s64, randomized per boot)
  - `oppo_root_check 0x1aa90` (vendor syscall anti-root wrapper)
  - `oppo_root_check_succ 0x1ab80`
  - `oppo_root_reboot 0x1acfc`
  - `is_unlocked 0x1ad54`
  - `init_task 0x1d9b800`
  - `boot_state 0x1d9f1f0`
  - `init_cred 0x1da9c28`
  - `selinux_enforcing 0x1ff4000`
- Validation before any write:
  - `init_cred` at its physical page shows usage, uid/euid = 0, full cap sets in
    `cap_permitted/effective/bset = 0x3fffffffff`.
  - `init_task` has pid 0, `real_cred == cred` pointing into the kernel image mapping,
    and a linear-map `tasks.next`.
  - Kernel physical/virtual conversion: for linear-map pointers (bit 38 set),
    `phys = (va & ~PAGE_OFFSET) + memstart_addr`.

### 1.4 Critical arm64 COW pitfall

The captured page table belongs to a `MAP_PRIVATE` anonymous VMA. `mprotect(PROT_READ)`
then `mprotect(PROT_READ|PROT_WRITE)` applies `PAGE_COPY` on arm64, which leaves the PTE
read-only (`PTE_RDONLY`). A store through such a PTE takes a write fault and `do_wp_page()`
copies the kernel page into a **private anonymous page**, so the write silently misses the
credential page.

`map_phys_pages_w()` avoids this for write mappings:

1. `mprotect()` the range to flush stale TLB entries (while the VMA is writable).
2. Evict the resulting dirty PTE cache lines with a 32 MiB CPU cache thrash.
3. GPU-write the final PTEs using the captured anon PTE template (writable: `PTE_WRITE`,
   `PTE_DIRTY`, `PTE_RDONLY` clear).
4. First access to the VA performs a fresh page walk and maps the physical page writable.

Read-only mappings use the simpler GPU-write → mprotect sequence.

### 1.5 Vendor anti-root bypass

The A.20 kernel wraps syscall dispatch with `oppo_root_check`. After a syscall it compares
the caller's uid/euid/fsuid with the values saved on entry. If a thread entered as non-root
and exits as uid 0, the wrapper calls `is_unlocked()`:

- `is_unlocked()` returns true when the global `boot_state` (`image + 0x1d9f1f0`) is `0`
  (normally set when `androidboot.verifiedbootstate=orange`).
- If it returns false, the wrapper calls `oppo_root_check_succ` (printk + 5 s sleep) and
  then `oppo_root_reboot`, which triggers a PS_HOLD reset.

The app is multithreaded, so many threads may be inside syscalls when the credential page
is patched. Before changing any uid, the exploit writes `boot_state = 0` through the
physical mapping, making `is_unlocked()` true and causing the wrapper to skip the uid
check for the rest of the boot. Without this write the device resets ~5 seconds after root.

### 1.6 Task walk, seccomp, credentials and helper handoff

The zygote app seccomp filter kills privileged syscalls (`mount`, `umount2`, `setns`,
`setuid`, …) with SIGSYS. The exploit locates and clears seccomp for two tasks:

- The exploit worker thread: walk `init_task.tasks` (`task+0x4f0`) to find the app leader
  (`pid` at `task+0x5f0` == `getpid()`), then walk its `thread_group` list
  (`task+0x6a0`, `thread_node` at `task+0x6b0`) matching `gettid()` (raw syscall 178).
- A **clean helper process** forked at the very start of the exploit, before any KGSL or
  spray mappings exist. The helper blocks on a pipe; it is matched by its PID in
  `init_task.tasks`.

For each task, clear `TIF_SECCOMP` (bit 11 in `thread_info.flags` at `task+0`) and set
`seccomp.mode = 0` (`task+0x860`). Both must be changed: leaving `TIF_SECCOMP` set with
mode 0 trips a kernel BUG.

Credential layout (`struct cred`):

```
0x00 usage        0x04 uid   0x08 gid   0x0c suid  0x10 sgid
0x14 euid         0x18 egid  0x1c fsuid 0x20 fsgid 0x24 securebits
0x28 cap_inheritable  0x30 cap_permitted  0x38 cap_effective
0x40 cap_bset         0x48 cap_ambient
```

- The app's original 0x60 credential bytes are saved before patching.
- The app cred is patched in-place: uid/gid/euid/egid/suid/sgid/fsuid/fsgid = 0,
  securebits/ambient/inheritable = 0, permitted/effective/bset = `0x3fffffffff`.
- `fork()` copies credentials (`copy_creds`), so the blocked helper has its own cred copy.
  The exploit reads the helper task's `cred` pointer (`task+0x7b0`) and patches that cred
  struct to root as well.
- `selinux_enforcing` is set to 0 before the helper is released.

Because the helper was forked before PTE forging, it has a clean page table. **Forking
after forged PTEs are installed is fatal**: the child inherits Poisoned PTEs, and its
exec/exit walks them, corrupting page refcounts (`bad_page`, `BUG: Bad page map`) and
resetting the device.

OPPO also ships an `execve_block` hook that rejects execution from `/data/data` and `/data`
with `EPERM`; `/data/local/tmp` is allowed. The app therefore stages `rootd`/`su` in its
private files directory before the exploit, and after gaining root the exploit copies them
to `/data/local/tmp/rootd` and `/data/local/tmp/su` (unlink + fresh inode avoids ETXTBSY).
It then signals the helper, which calls `setgroups(0)`, `setresgid(0,0,0)`,
`setresuid(0,0,0)` (creating its own root cred copy), writes an ack byte, and executes
`/data/local/tmp/rootd serve`.

Only after the ack does the parent write the saved original credential bytes back to the
app's cred page and confirm `getuid()/geteuid() == app UID`. This keeps all app threads
as the normal package UID, so Android's WindowManager/Binder calls (including Toasts)
remain valid. The parent waits for the rootd outer process and then returns to Java.
Finally, the exploit restores the original 512 PTE entries, flushes TLBs and unmaps the
spray/ballast/thrash/KGSL mappings before returning. No fork or exec occurs while forged
PTEs exist.

## 2. rootd

`rootd serve`:

1. `enter_init_mountns()`: `setns(open("/proc/1/ns/mnt"), CLONE_NEWNS)`.
2. `ensure_policy_dir()`: `/data/local/tmp/nyxroot.d` mode 0700 root.
3. `reset_policy_if_new_boot()`: compares `/proc/sys/kernel/random/boot_id` with the
   stored id; on a new boot it removes the policy file so app grants reset.
4. Loads `/data/local/tmp/nyxroot.d/policy` (`<uid> <package>` lines).
5. `setup_su_mount()`: copies `/system/xbin` into `/data/local/tmp/nyxroot.d/xbin`, copies
   `/data/local/tmp/su` into it, and bind-mounts the staged directory over `/system/xbin`
   in the init mount namespace (`shared:1`). Stock xbin tools remain visible from the copy.
6. Binds abstract socket `nyxroot`, forks a detached daemon child (setsid, stdio to
   `/dev/null`, oom_score_adj -900), and accepts connections. Each connection is handled
   by a forked child.

### Protocol (all little-endian, same-device)

| Op | Allowed from | Payload | Response |
|----|--------------|---------|----------|
| `C` | operator | `u32 len`, command bytes | `u32 status`, `u32 outlen`, output |
| `S` | operator | `u16 rows`, `u16 cols` | raw PTY stream |
| `L` | operator | — | `u32 0`, `u32 len`, policy text |
| `T` | operator | `u32 uid`, `u8 allow`, `u32 pkglen`, pkg bytes | `u32 rc` |
| `R` | operator or allowed UID | op byte sent with 3 fds via `SCM_RIGHTS`; then `argc`, args, cwd | `u32 exit status` |

Operator UIDs: 0, 2000, and the UID of package `dev.nyxroot.manager` resolved from
`/data/system/packages.list`. The manager package is an operator for every operation,
including `su` (`R`), so **Test su** works without explicitly toggling NyxRoot.

### su shim

`/system/xbin/su` (not setuid) parses common options (`-c`, `-s`, `-v`, `--mount-master`,
`-m`, `-p`, login `-`, `0`/`root` user, etc.) and sends:
- final argv (`/system/bin/sh -c <joined command>`, shell, or explicit command),
- caller cwd,
- stdin/stdout/stderr via `SCM_RIGHTS`.

rootd checks the caller UID against operator or allowlist. For allowed callers it forks a
child that does `setsid()`, `TIOCSCTTY` if stdin is a TTY, `setgroups(0)/setgid(0)/setuid(0)`,
sets root environment, `chdir(cwd)`, `execvp(argv)`, waits, and returns the exit status.

## 3. Manager app

- Package `dev.nyxroot.manager`; `android:hardwareAccelerated="false"` (no GPU/EGL
  interference; the only GPU fd is the exploit's KGSL fd).
- Java `MainActivity` uses platform widgets only (no AndroidX):
  - sticky header with NyxRoot branding and a segmented **Root / Apps** tab control.
  - **Root** tab: elevated status card, primary root button, Root shell / Test su / Refresh
    buttons, and a live output log panel.
  - **Apps** tab: allowed-count pill, search field (name/package/UID), System apps filter,
    and a rounded ListView with icon, package/UID subtitle, and per-app Switch.
- Java stages `assets/rootd` and `assets/su` to the app's private files directory, calls
  `nativeRunExploit(logPath, 200, daemonDir)`, then polls `nativePing()`.
- **Asset packaging:** `aapt2 link -A` packages `rootd`/`su` as real APK assets.
  Python zipfile injection of `assets/*` produced entries that `AssetManager` read as
  0 bytes on this build, so only `classes.dex` and the two JNI `.so` files are added by
  the post-link Python zip step.
- Rust `cdylib` (`libnyxroot_manager.so`) implements the abstract-socket protocol and
  exposes `nativeExec`, `nativeAllowed`, `nativeToggle`, `nativePing`.
- Toggle → `T` op → rootd updates policy atomically → subsequent `su` requests use it.
