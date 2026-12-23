# Architecture

## 1. Exploit: KGSL orphan → PTE capture → root

Target: RMX1971 A.20, arm64, 4 KiB pages, 39-bit VA (`PAGE_OFFSET = 0xffffffc000000000`),
kernel `4.9.112-perf+`.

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

No timing race is needed for the orphan step.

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

### 1.3 Forge PTEs and locate the kernel

- Template flags are taken from the captured PTE; `PA_MASK = 0x0000FFFFFFFFF000ULL`.
- Forked PTE entries are written through the orphan GPU alias with `CP_MEM_WRITE` while
  the process is pinned to CPU 0. The target physical range `0x80000000..0x86000000` is
  scanned in 64 KiB steps for the arm64 Image magic `0x644d5241` at `+0x38`.
- Offsets are relative to the Image base (`_text` physical; observed `0x80080000`):
  - `linux_banner 0x1180078`
  - `memstart_addr 0x180e060` (signed s64, randomized per boot)
  - `selinux_enforcing 0x1ff4000`
  - `init_task 0x1d9b800`
  - `init_cred 0x1da9c28`
- Validation before any write:
  - `init_cred` at its physical page shows usage, uid/euid = 0, full cap sets in
    `cap_permitted/effective/bset = 0x3fffffffff`.
  - `init_task` has pid 0, `real_cred == cred` pointing into the kernel image mapping,
    and a linear-map `tasks.next`.
  - Kernel physical/virtual conversion: for linear-map pointers (bit 38 set),
    `phys = (va & ~PAGE_OFFSET) + memstart_addr`.

### 1.4 Walk tasks, patch current creds

- Walk `init_task.tasks` (`task+0x4f0`), matching `pid` at `task+0x5f0` against `getpid()`.
- `real_cred` at `task+0x7a8`, `cred` at `task+0x7b0`.
- Verify the cred looks like our shell cred (`uid == euid == 2000`) before writing.
- Write zeros at `cred+0x4..0x27` (uid/gid/suid/sgid/euid/egid/fsuid/fsgid/securebits),
  zero `cap_inheritable`/`cap_ambient`, and set `cap_permitted`/`cap_effective`/`cap_bset`
  to `0x3fffffffff` (full set through `CAP_LAST_CAP = 37`).
- Set `selinux_enforcing = 0`.
- Verify with raw `getuid/geteuid` syscalls and libc.

### 1.5 Critical arm64 COW pitfall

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

### 1.6 Restore and handoff

- Restore all 512 original PTE entries via GPU, evict/clean first, then `mprotect(PROT_NONE)`
  and `mprotect(PROT_READ|PROT_WRITE)` to flush TLB.
- Close KGSL mappings/fd, unmap the multi-GB spray/ballast/thrash VMAs, then `execl` rootd.
- Doing the disarm/cleanup before fork/exec prevents rmap teardown on forged PTEs.

## 2. rootd

- `serve`: creates `/data/local/tmp/nyxroot.d` (0700), loads policy, stages
  `/system/xbin` into `/data/local/tmp/nyxroot.d/xbin`, copies `su` from
  `/data/local/tmp/su`, bind-mounts the staged directory over `/system/xbin` in rootd's
  init mount namespace (`shared:1`). The mount propagates to zygote64/zygote32 and app
  mount namespaces; stock xbin tools remain visible from the copy.
- Binds abstract socket `nyxroot`, forks and detaches a daemon child (setsid, stdio to
  `/dev/null`, oom_score_adj -900).
- Accept loop records `SO_PEERCRED`, forks a handler per connection.
- Handlers reload policy from file before each request.

### Protocol (all little-endian, same-device)

| Op | Allowed from | Payload | Response |
|----|--------------|---------|----------|
| `C` | operator | `u32 len`, command bytes | `u32 status`, `u32 outlen`, output |
| `S` | operator | `u16 rows`, `u16 cols` | raw PTY stream |
| `L` | operator | — | `u32 0`, `u32 len`, policy text |
| `T` | operator | `u32 uid`, `u8 allow`, `u32 pkglen`, pkg bytes | `u32 rc` |
| `R` | any uid (allowlist) | op byte sent with 3 fds via `SCM_RIGHTS`; then `argc`, args, cwd | `u32 exit status` |

Operator UIDs: 0, 2000, and the UID of package `dev.nyxroot.manager` from
`/data/system/packages.list`.

### su shim

`/system/xbin/su` (not setuid) parses common options (`-c`, `-s`, `-v`, `--mount-master`,
`-m`, `-p`, login `-`, `0`/`root` user, etc.) and sends:
- final argv (`/system/bin/sh`, `-c`, joined command for `-c`; or shell; or explicit command),
- caller cwd,
- stdin/stdout/stderr via `SCM_RIGHTS`.

rootd checks the caller UID against the allowlist (or 0/2000), forks a child that does
`setsid()`, `TIOCSCTTY` if stdin is a TTY, `setgroups(0)/setgid(0)/setuid(0)`, sets root
environment, `chdir(cwd)`, `execvp(argv)`, waits, and returns the exit status. Separate
stdio fds and a persistent shell process satisfy libsu-style probing and interactive use.

## 3. Manager app

- Java `MainActivity` uses platform widgets (no AndroidX): app list with Switch, search,
  console, Test su. Package: `dev.nyxroot.manager`.
- Rust `cdylib` (`libnyxroot_manager.so`) implements the abstract-socket protocol and
  exposes JNI methods `nativeExec`, `nativeAllowed`, `nativeToggle`, `nativePing`.
- Manager package UID is resolved by rootd from `packages.list`; policy edits and console
  commands are allowed only for that UID (plus operator shell/root).
- Toggle → `T` op → atomic policy file update → subsequent `su` requests see the change.
