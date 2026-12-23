// SPDX-License-Identifier: Apache-2.0
//
// rootd — per-boot privileged daemon for NyxRoot (RMX1971 A.20).
//
// Security model:
//   - Listens only on a local abstract Unix socket (no TCP).
//   - Every request is authorized from SO_PEERCRED (kernel-provided peer UID).
//   - Operator UIDs: root (0), adb shell (2000), and the installed manager app
//     package (ADMIN_PACKAGE, resolved from /data/system/packages.list).
//   - Third-party apps may only request a root shell ("R") if their UID is in the
//     allowlist managed by the manager app. Grants are per UID.
//   - Policy file is root-owned (0600) under /data/local/tmp/rootd.
//
// Usage:
//   rootd serve
//   rootd client "<cmd>"         (operator command; forwards output + exit status)
//   rootd shell                  (operator PTY shell relay)
//   rootd list                   (print allowlist)
//   rootd allow <uid> <package>
//   rootd deny <uid>
#define _GNU_SOURCE
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stddef.h>
#include <limits.h>
#include <dirent.h>
#include <poll.h>
#include <termios.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <grp.h>
#include <sched.h>

#ifndef ADMIN_PACKAGE
#define ADMIN_PACKAGE "dev.nyxroot.manager"
#endif
#ifndef POLICY_DIR
#define POLICY_DIR "/data/local/tmp/nyxroot.d"
#endif
#define POLICY_FILE POLICY_DIR "/policy"
#define POLICY_BOOT_ID POLICY_DIR "/boot_id"
#define XBIN_STAGE POLICY_DIR "/xbin"
#define SU_SOURCE "/data/local/tmp/su"
#define SETUP_STATUS POLICY_DIR "/su.status"
#define MAX_ALLOW 512
#define OUT_MAX (64u << 20)
#define CMD_MAX (16u << 20)

struct allowed_entry {
    uid_t uid;
    char pkg[128];
};
static struct allowed_entry g_allowed[MAX_ALLOW];
static int g_nallowed;

static const char *sock_name(void) {
    const char *e = getenv("ROOTD_SOCK");
    return (e && *e) ? e : "nyxroot";
}

static socklen_t make_sockaddr(struct sockaddr_un *sa) {
    const char *name = sock_name();
    size_t n = strlen(name);
    if (n > sizeof(sa->sun_path) - 2) n = sizeof(sa->sun_path) - 2;
    memset(sa, 0, sizeof(*sa));
    sa->sun_family = AF_UNIX;
    sa->sun_path[0] = '\0';
    memcpy(sa->sun_path + 1, name, n);
    return (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
}

static int read_full(int fd, void *buf, size_t n) {
    unsigned char *p = buf;
    while (n) {
        ssize_t r = read(fd, p, n);
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (r == 0) return -1;
        p += r; n -= (size_t)r;
    }
    return 0;
}

static int write_full(int fd, const void *buf, size_t n) {
    const unsigned char *p = buf;
    while (n) {
        ssize_t r = write(fd, p, n);
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        p += r; n -= (size_t)r;
    }
    return 0;
}

static int read_u32(int fd, uint32_t *v) { return read_full(fd, v, 4); }
static int write_u32(int fd, uint32_t v) { return write_full(fd, &v, 4); }

/* ---------- allowlist policy ---------- */

static void ensure_policy_dir(void) {
    if (mkdir(POLICY_DIR, 0700) < 0 && errno != EEXIST) return;
    chown(POLICY_DIR, 0, 0);
    chmod(POLICY_DIR, 0700);
}

static void sanitize_pkg(char *dst, size_t cap, const char *src, size_t len) {
    size_t j = 0;
    if (len >= cap) len = cap - 1;
    for (size_t i = 0; i < len && j + 1 < cap; i++) {
        unsigned char c = (unsigned char)src[i];
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
            (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-')
            dst[j++] = (char)c;
        else
            dst[j++] = '_';
    }
    dst[j] = '\0';
    if (j == 0 && cap > 1) strcpy(dst, "unknown");
}

static void reset_policy_if_new_boot(void) {
    char cur[64] = "";
    FILE *bf = fopen("/proc/sys/kernel/random/boot_id", "r");
    if (!bf) return;
    if (!fgets(cur, sizeof(cur), bf)) { fclose(bf); return; }
    fclose(bf);
    char *nl = strchr(cur, '\n');
    if (nl) *nl = '\0';
    if (!cur[0]) return;

    char old[64] = "";
    FILE *of = fopen(POLICY_BOOT_ID, "r");
    if (of) {
        if (fgets(old, sizeof(old), of)) {
            char *nl2 = strchr(old, '\n');
            if (nl2) *nl2 = '\0';
        }
        fclose(of);
    }
    if (strcmp(cur, old) == 0) return;

    /* New boot: clear all app grants. */
    unlink(POLICY_FILE);
    int fd = open(POLICY_BOOT_ID, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd >= 0) {
        (void)!write(fd, cur, strlen(cur));
        (void)!write(fd, "\n", 1);
        (void)fchown(fd, 0, 0);
        (void)fchmod(fd, 0600);
        close(fd);
    }
}

static void load_policy(void) {
    g_nallowed = 0;
    FILE *f = fopen(POLICY_FILE, "r");
    if (!f) return;
    char line[256];
    while (fgets(line, sizeof(line), f)) {
        unsigned uid;
        char pkg[128];
        if (sscanf(line, "%u %127s", &uid, pkg) == 2 && g_nallowed < MAX_ALLOW) {
            g_allowed[g_nallowed].uid = (uid_t)uid;
            strncpy(g_allowed[g_nallowed].pkg, pkg, sizeof(g_allowed[0].pkg) - 1);
            g_allowed[g_nallowed].pkg[sizeof(g_allowed[0].pkg) - 1] = '\0';
            g_nallowed++;
        }
    }
    fclose(f);
}

static int save_policy(void) {
    ensure_policy_dir();
    const char *tmp = POLICY_FILE ".tmp";
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) return -1;
    char line[256];
    for (int i = 0; i < g_nallowed; i++) {
        int n = snprintf(line, sizeof(line), "%u %s\n",
                         (unsigned)g_allowed[i].uid, g_allowed[i].pkg);
        if (n < 0 || write_full(fd, line, (size_t)n) < 0) {
            close(fd); unlink(tmp); return -1;
        }
    }
    fsync(fd);
    close(fd);
    chown(tmp, 0, 0);
    chmod(tmp, 0600);
    if (rename(tmp, POLICY_FILE) < 0) { unlink(tmp); return -1; }
    return 0;
}

static int policy_is_allowed(uid_t uid) {
    for (int i = 0; i < g_nallowed; i++)
        if (g_allowed[i].uid == uid) return 1;
    return 0;
}

static int policy_set(uid_t uid, int allow, const char *pkg, size_t pkglen) {
    int idx = -1;
    for (int i = 0; i < g_nallowed; i++) {
        if (g_allowed[i].uid == uid) { idx = i; break; }
    }
    if (!allow) {
        if (idx >= 0) {
            g_allowed[idx] = g_allowed[g_nallowed - 1];
            g_nallowed--;
            return save_policy();
        }
        return 0;
    }
    if (idx < 0) {
        if (g_nallowed >= MAX_ALLOW) return -1;
        idx = g_nallowed++;
    }
    g_allowed[idx].uid = uid;
    sanitize_pkg(g_allowed[idx].pkg, sizeof(g_allowed[idx].pkg), pkg, pkglen);
    return save_policy();
}

static size_t policy_format(char *buf, size_t cap) {
    size_t used = 0;
    for (int i = 0; i < g_nallowed && used + 1 < cap; i++) {
        int n = snprintf(buf + used, cap - used, "%u %s\n",
                         (unsigned)g_allowed[i].uid, g_allowed[i].pkg);
        if (n < 0) break;
        used += (size_t)n;
        if (used >= cap) { used = cap - 1; break; }
    }
    if (cap) buf[used] = '\0';
    return used;
}

/* Make a non-setuid su shim visible at /system/xbin/su by bind-mounting a
 * staged copy of /system/xbin in the init mount namespace (rootd runs there).
 * The root mount is shared:1, so the mount propagates to zygote and app
 * namespaces. Original /system/xbin tools are preserved in the staging dir. */
static int rm_rf_path(const char *path) {
    struct stat st;
    if (lstat(path, &st) < 0) return 0;
    if (S_ISDIR(st.st_mode)) {
        DIR *d = opendir(path);
        if (d) {
            struct dirent *de;
            while ((de = readdir(d))) {
                if (!strcmp(de->d_name, ".") || !strcmp(de->d_name, "..")) continue;
                char child[PATH_MAX];
                snprintf(child, sizeof(child), "%s/%s", path, de->d_name);
                rm_rf_path(child);
            }
            closedir(d);
        }
        return rmdir(path);
    }
    return unlink(path);
}

static int copy_file_simple(const char *src, const char *dst, mode_t mode) {
    int in = open(src, O_RDONLY);
    if (in < 0) return -1;
    int out = open(dst, O_WRONLY | O_CREAT | O_TRUNC, mode);
    if (out < 0) { close(in); return -1; }
    char buf[32768];
    int rc = 0;
    for (;;) {
        ssize_t n = read(in, buf, sizeof(buf));
        if (n < 0) { if (errno == EINTR) continue; rc = -1; break; }
        if (n == 0) break;
        if (write_full(out, buf, (size_t)n) < 0) { rc = -1; break; }
    }
    fchmod(out, mode);
    close(out);
    close(in);
    return rc;
}

static int copy_tree_dir(const char *src, const char *dst) {
    DIR *d = opendir(src);
    if (!d) return -1;
    struct dirent *de;
    int rc = 0;
    while ((de = readdir(d))) {
        if (!strcmp(de->d_name, ".") || !strcmp(de->d_name, "..")) continue;
        char sp[PATH_MAX], dp[PATH_MAX];
        snprintf(sp, sizeof(sp), "%s/%s", src, de->d_name);
        snprintf(dp, sizeof(dp), "%s/%s", dst, de->d_name);
        struct stat st;
        if (lstat(sp, &st) < 0) continue;
        if (S_ISDIR(st.st_mode)) {
            if (mkdir(dp, (st.st_mode & 0777) ? (st.st_mode & 0777) : 0755) < 0) { rc = -1; break; }
            chmod(dp, st.st_mode & 0777);
            if (copy_tree_dir(sp, dp) < 0) { rc = -1; break; }
        } else if (S_ISLNK(st.st_mode)) {
            char target[PATH_MAX];
            ssize_t n = readlink(sp, target, sizeof(target) - 1);
            if (n < 0) { rc = -1; break; }
            target[n] = '\0';
            unlink(dp);
            if (symlink(target, dp) < 0) { rc = -1; break; }
        } else if (S_ISREG(st.st_mode)) {
            if (copy_file_simple(sp, dp, st.st_mode & 0777) < 0) { rc = -1; break; }
        }
    }
    closedir(d);
    return rc;
}

static void write_setup_status(const char *msg) {
    int fd = open(SETUP_STATUS, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd >= 0) {
        write_full(fd, msg, strlen(msg));
        if (msg[0] && msg[strlen(msg) - 1] != '\n') write_full(fd, "\n", 1);
        close(fd);
        chown(SETUP_STATUS, 0, 0);
        chmod(SETUP_STATUS, 0644);
    }
}

static void enter_init_mountns(void) {
    int nfd = open("/proc/1/ns/mnt", O_RDONLY);
    if (nfd >= 0) {
        setns(nfd, CLONE_NEWNS);   /* no-op if already in init mount ns */
        close(nfd);
    }
}

static int setup_su_mount(void) {
    ensure_policy_dir();
    /* Remove a stale NyxRoot bind mount from an earlier rootd in this boot. */
    umount2("/system/xbin", MNT_DETACH);
    rm_rf_path(XBIN_STAGE);
    if (mkdir(XBIN_STAGE, 0755) < 0 && errno != EEXIST) {
        write_setup_status("error: mkdir xbin staging");
        return -1;
    }
    if (copy_tree_dir("/system/xbin", XBIN_STAGE) < 0) {
        write_setup_status("error: copy /system/xbin");
        return -1;
    }
    char su_dst[PATH_MAX];
    snprintf(su_dst, sizeof(su_dst), "%s/su", XBIN_STAGE);
    if (copy_file_simple(SU_SOURCE, su_dst, 0755) < 0) {
        write_setup_status("error: copy /data/local/tmp/su");
        return -1;
    }
    chmod(su_dst, 0755);
    chown(su_dst, 0, 0);
    chmod(XBIN_STAGE, 0755);
    chown(XBIN_STAGE, 0, 0);
    if (mount(XBIN_STAGE, "/system/xbin", NULL, MS_BIND, NULL) < 0) {
        char msg[160];
        snprintf(msg, sizeof(msg), "error: mount xbin: %s", strerror(errno));
        write_setup_status(msg);
        return -1;
    }
    write_setup_status("ok");
    return 0;
}

/* Resolve the manager app's UID from the package list (root-readable). */
static int find_package_uid(const char *pkg) {
    FILE *f = fopen("/data/system/packages.list", "r");
    if (!f) return -1;
    char line[1024], name[256];
    unsigned uid;
    int found = -1;
    while (fgets(line, sizeof(line), f)) {
        if (sscanf(line, "%255s %u", name, &uid) == 2 && !strcmp(name, pkg)) {
            found = (int)uid;
            break;
        }
    }
    fclose(f);
    return found;
}

static int is_operator(uid_t uid) {
    if (uid == 0 || uid == 2000) return 1;
    int mgr = find_package_uid(ADMIN_PACKAGE);
    return mgr >= 0 && uid == (uid_t)mgr;
}

/* ---------- child helpers ---------- */

static void drop_to_clean_root(void) {
    setgroups(0, NULL);
    setgid(0);
    setuid(0);
}

static void set_root_env(void) {
    setenv("PATH", "/system/bin:/system/xbin:/vendor/bin:/product/bin:/system/sbin:/sbin", 1);
    setenv("HOME", "/data/local/tmp", 1);
    setenv("USER", "root", 1);
    setenv("LOGNAME", "root", 1);
    setenv("SHELL", "/system/bin/sh", 1);
}

/* Run /system/bin/sh -c cmd with stdout+stderr captured. */
static int run_sh_capture(const char *cmd, uint32_t *out_status,
                          char **out_buf, size_t *out_len) {
    int pfd[2];
    if (pipe(pfd) < 0) return -1;
    pid_t pid = fork();
    if (pid < 0) { close(pfd[0]); close(pfd[1]); return -1; }
    if (pid == 0) {
        close(pfd[0]);
        dup2(pfd[1], 1);
        dup2(pfd[1], 2);
        if (pfd[1] > 2) close(pfd[1]);
        int dn = open("/dev/null", O_RDONLY);
        if (dn >= 0) { dup2(dn, 0); if (dn > 2) close(dn); }
        setsid();
        drop_to_clean_root();
        set_root_env();
        chdir("/");
        execl("/system/bin/sh", "sh", "-c", cmd, (char *)NULL);
        dprintf(2, "rootd: exec sh: %s\n", strerror(errno));
        _exit(127);
    }
    close(pfd[1]);

    size_t cap = 8192, outlen = 0;
    char *out = malloc(cap);
    int discard = (out == NULL);
    char tmp[8192];
    for (;;) {
        ssize_t n = read(pfd[0], tmp, sizeof(tmp));
        if (n < 0) { if (errno == EINTR) continue; break; }
        if (n == 0) break;
        if (!discard) {
            if (outlen + (size_t)n > OUT_MAX) {
                discard = 1;
                free(out); out = NULL; outlen = 0;
            } else {
                if (outlen + (size_t)n > cap) {
                    size_t ncap = cap;
                    while (ncap < outlen + (size_t)n) ncap *= 2;
                    if (ncap > OUT_MAX) ncap = OUT_MAX;
                    char *no = realloc(out, ncap);
                    if (!no) {
                        discard = 1; free(out); out = NULL; outlen = 0;
                    } else { out = no; cap = ncap; }
                }
                if (!discard) {
                    memcpy(out + outlen, tmp, (size_t)n);
                    outlen += (size_t)n;
                }
            }
        }
    }
    close(pfd[0]);
    int st = 0;
    if (waitpid(pid, &st, 0) < 0) st = 0;
    *out_status = WIFEXITED(st) ? (uint32_t)WEXITSTATUS(st)
                 : WIFSIGNALED(st) ? (uint32_t)(128 + WTERMSIG(st)) : 255u;
    *out_buf = out;
    *out_len = out ? outlen : 0;
    return 0;
}

/* ---------- socket receive with optional passed fds ---------- */

static int recv_op_with_fds(int c, uint8_t *op, int fds[3], int *nfds) {
    *nfds = 0;
    struct msghdr msg;
    struct iovec iov;
    char cbuf[CMSG_SPACE(sizeof(int) * 8)];
    memset(&msg, 0, sizeof(msg));
    memset(cbuf, 0, sizeof(cbuf));
    iov.iov_base = op;
    iov.iov_len = 1;
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);
    ssize_t r;
    do { r = recvmsg(c, &msg, MSG_CMSG_CLOEXEC); } while (r < 0 && errno == EINTR);
    if (r <= 0) return -1;
    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
            size_t count = (cm->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            int *rfds = (int *)CMSG_DATA(cm);
            for (size_t i = 0; i < count; i++) {
                if (*nfds < 3) fds[(*nfds)++] = rfds[i];
                else close(rfds[i]);
            }
        }
    }
    return 0;
}

/* ---------- su request ---------- */

static void handle_su_request(int c, int fds[3], int nfds, uid_t peer_uid) {
    uint32_t argc = 0;
    if (read_u32(c, &argc) < 0 || argc == 0 || argc > 64) goto fail;
    char *argv[66];
    memset(argv, 0, sizeof(argv));
    size_t total = 0;
    for (uint32_t i = 0; i < argc; i++) {
        uint32_t len = 0;
        if (read_u32(c, &len) < 0 || len > 4096 || total + len > 65536) goto fail;
        char *s = malloc((size_t)len + 1);
        if (!s) goto fail;
        if (len && read_full(c, s, len) < 0) { free(s); goto fail; }
        s[len] = '\0';
        argv[i] = s;
        total += len;
    }
    uint32_t cwdlen = 0;
    if (read_u32(c, &cwdlen) < 0 || cwdlen > 4096) goto fail;
    char *cwd = malloc((size_t)cwdlen + 1);
    if (!cwd) goto fail;
    if (cwdlen && read_full(c, cwd, cwdlen) < 0) { free(cwd); goto fail; }
    cwd[cwdlen] = '\0';

    int allowed = (is_operator(peer_uid) || policy_is_allowed(peer_uid));
    if (!allowed) {
        if (nfds >= 3 && fds[2] >= 0) {
            char msg[128];
            int n = snprintf(msg, sizeof(msg),
                             "rootd: root access denied for uid %u\n", (unsigned)peer_uid);
            if (n > 0) (void)!write(fds[2], msg, (size_t)n);
        }
        write_u32(c, 126);
        for (int i = 0; i < nfds; i++) close(fds[i]);
        for (uint32_t i = 0; i < argc; i++) free(argv[i]);
        free(cwd);
        return;
    }
    if (nfds < 3) {
        write_u32(c, 126);
        for (int i = 0; i < nfds; i++) close(fds[i]);
        for (uint32_t i = 0; i < argc; i++) free(argv[i]);
        free(cwd);
        return;
    }

    pid_t pid = fork();
    if (pid < 0) {
        write_u32(c, 126);
        close(fds[0]); close(fds[1]); close(fds[2]);
        for (uint32_t i = 0; i < argc; i++) free(argv[i]);
        free(cwd);
        return;
    }
    if (pid == 0) {
        close(c);
        dup2(fds[0], 0);
        dup2(fds[1], 1);
        dup2(fds[2], 2);
        for (int i = 0; i < nfds; i++) {
            if (fds[i] > 2) close(fds[i]);
        }
        setsid();
        if (isatty(0)) ioctl(0, TIOCSCTTY, 0);
        drop_to_clean_root();
        set_root_env();
        if (cwd[0] && chdir(cwd) < 0) chdir("/");
        execvp(argv[0], argv);
        dprintf(2, "rootd: exec %s: %s\n", argv[0], strerror(errno));
        _exit(127);
    }
    for (int i = 0; i < nfds; i++) close(fds[i]);
    int st = 0;
    waitpid(pid, &st, 0);
    uint32_t status = WIFEXITED(st) ? (uint32_t)WEXITSTATUS(st)
                    : WIFSIGNALED(st) ? (uint32_t)(128 + WTERMSIG(st)) : 255u;
    write_u32(c, status);
    for (uint32_t i = 0; i < argc; i++) free(argv[i]);
    free(cwd);
    return;

fail:
    for (int i = 0; i < nfds; i++) close(fds[i]);
    write_u32(c, 126);
}

/* ---------- client request handler ---------- */

static void handle_client(int c, uid_t peer_uid) {
    uint8_t op = 0;
    int fds[3] = {-1, -1, -1};
    int nfds = 0;
    if (recv_op_with_fds(c, &op, fds, &nfds) < 0) return;

    /* Each connection is handled in a forked child; reload the file-backed
     * allowlist so policy updates and su checks see the latest state. */
    load_policy();

    if (op == 'R') {
        handle_su_request(c, fds, nfds, peer_uid);
        return;
    }
    for (int i = 0; i < nfds; i++) close(fds[i]);

    int operator = is_operator(peer_uid);
    if (!operator) {
        if (op == 'C') {
            const char *msg = "rootd: permission denied\n";
            uint32_t hdr[2] = {126u, (uint32_t)strlen(msg)};
            write_full(c, hdr, sizeof(hdr));
            write_full(c, msg, strlen(msg));
        }
        return;
    }

    if (op == 'C') {
        uint32_t len = 0;
        if (read_u32(c, &len) < 0 || len > CMD_MAX) return;
        char *cmd = malloc((size_t)len + 1);
        if (!cmd) return;
        if (len && read_full(c, cmd, len) < 0) { free(cmd); return; }
        cmd[len] = '\0';
        uint32_t status = 126;
        char *out = NULL;
        size_t outlen = 0;
        if (run_sh_capture(cmd, &status, &out, &outlen) < 0) {
            const char *msg = "rootd: failed to run command\n";
            status = 126;
            out = strdup(msg);
            outlen = out ? strlen(out) : 0;
        }
        uint32_t hdr[2] = {status, (uint32_t)outlen};
        write_full(c, hdr, sizeof(hdr));
        if (out && outlen) write_full(c, out, outlen);
        free(out);
        free(cmd);
        return;
    }

    if (op == 'S') {
        uint16_t wsz[2] = {24, 80};
        if (read_full(c, wsz, sizeof(wsz)) < 0) return;
        int master = posix_openpt(O_RDWR | O_NOCTTY);
        if (master < 0) return;
        if (grantpt(master) < 0 || unlockpt(master) < 0) { close(master); return; }
        char *sn = ptsname(master);
        if (!sn) { close(master); return; }
        int slave = open(sn, O_RDWR | O_NOCTTY);
        if (slave < 0) { close(master); return; }
        struct winsize ws;
        memset(&ws, 0, sizeof(ws));
        ws.ws_row = wsz[0] ? wsz[0] : 24;
        ws.ws_col = wsz[1] ? wsz[1] : 80;
        ioctl(master, TIOCSWINSZ, &ws);
        pid_t sp = fork();
        if (sp < 0) { close(master); close(slave); return; }
        if (sp == 0) {
            close(c);
            close(master);
            setsid();
            ioctl(slave, TIOCSCTTY, 0);
            dup2(slave, 0); dup2(slave, 1); dup2(slave, 2);
            if (slave > 2) close(slave);
            signal(SIGHUP, SIG_DFL);
            signal(SIGPIPE, SIG_DFL);
            signal(SIGCHLD, SIG_DFL);
            drop_to_clean_root();
            set_root_env();
            if (!getenv("TERM")) setenv("TERM", "xterm", 1);
            execl("/system/bin/sh", "sh", "-i", (char *)NULL);
            _exit(127);
        }
        close(slave);
        int c_open = 1;
        unsigned char buf[4096];
        for (;;) {
            struct pollfd pfds[2];
            pfds[0].fd = c_open ? c : -1;
            pfds[0].events = POLLIN;
            pfds[0].revents = 0;
            pfds[1].fd = master;
            pfds[1].events = POLLIN;
            pfds[1].revents = 0;
            int r = poll(pfds, 2, -1);
            if (r < 0) { if (errno == EINTR) continue; break; }
            if (c_open && (pfds[0].revents & (POLLIN | POLLHUP | POLLERR))) {
                ssize_t n = read(c, buf, sizeof(buf));
                if (n < 0) { if (errno == EINTR) continue; break; }
                if (n == 0) {
                    c_open = 0;
                } else if (write_full(master, buf, (size_t)n) < 0) {
                    break;
                }
            }
            if (pfds[1].revents & (POLLIN | POLLHUP | POLLERR)) {
                ssize_t n = read(master, buf, sizeof(buf));
                if (n < 0) { if (errno == EINTR) continue; break; }
                if (n == 0) break;
                if (write_full(c, buf, (size_t)n) < 0) break;
            }
        }
        close(master);
        int st = 0;
        waitpid(sp, &st, WNOHANG);
        return;
    }

    if (op == 'L') {
        char *txt = malloc((size_t)MAX_ALLOW * 160 + 1);
        if (!txt) return;
        size_t n = policy_format(txt, (size_t)MAX_ALLOW * 160 + 1);
        uint32_t st = 0;
        uint32_t len = (uint32_t)n;
        write_u32(c, st);
        write_u32(c, len);
        if (n) write_full(c, txt, n);
        free(txt);
        return;
    }

    if (op == 'T') {
        uint32_t uid = 0, pkglen = 0;
        uint8_t allow = 0;
        if (read_u32(c, &uid) < 0 || read_full(c, &allow, 1) < 0 ||
            read_u32(c, &pkglen) < 0 || pkglen > 127) {
            write_u32(c, 1);
            return;
        }
        char pkg[128];
        if (pkglen && read_full(c, pkg, pkglen) < 0) { write_u32(c, 1); return; }
        pkg[pkglen] = '\0';
        if (uid == 0 || uid == 2000) {
            write_u32(c, 1);
            return;
        }
        uint32_t rc = (policy_set((uid_t)uid, allow ? 1 : 0, pkg, pkglen) == 0) ? 0u : 2u;
        write_u32(c, rc);
        return;
    }
}

/* ---------- daemon ---------- */

static int do_serve(void) {
    enter_init_mountns();
    ensure_policy_dir();
    reset_policy_if_new_boot();
    load_policy();
    setup_su_mount();

    int ls = socket(AF_UNIX, SOCK_STREAM, 0);
    if (ls < 0) { perror("rootd socket"); return 1; }
    struct sockaddr_un sa;
    socklen_t sl = make_sockaddr(&sa);
    if (bind(ls, (struct sockaddr *)&sa, sl) < 0) {
        fprintf(stderr, "rootd: bind(%s): %s\n", sock_name(), strerror(errno));
        return 1;
    }
    if (listen(ls, 16) < 0) { perror("rootd listen"); return 1; }

    pid_t p = fork();
    if (p < 0) { perror("rootd fork"); return 1; }
    if (p > 0) _exit(0);

    setsid();
    signal(SIGHUP, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);
    signal(SIGCHLD, SIG_IGN);
    int dn = open("/dev/null", O_RDWR);
    if (dn >= 0) {
        dup2(dn, 0); dup2(dn, 1); dup2(dn, 2);
        if (dn > 2) close(dn);
    }
    int of = open("/proc/self/oom_score_adj", O_WRONLY);
    if (of >= 0) { const char *v = "-900"; (void)!write(of, v, strlen(v)); close(of); }

    for (;;) {
        int c = accept(ls, NULL, NULL);
        if (c < 0) {
            if (errno == EINTR || errno == ECONNABORTED) continue;
            _exit(1);
        }
        struct ucred cred;
        socklen_t clen = sizeof(cred);
        if (getsockopt(c, SOL_SOCKET, SO_PEERCRED, &cred, &clen) < 0) {
            close(c);
            continue;
        }
        pid_t h = fork();
        if (h == 0) {
            close(ls);
            signal(SIGCHLD, SIG_DFL);
            handle_client(c, cred.uid);
            _exit(0);
        }
        close(c);
    }
}

/* ---------- CLI clients ---------- */

static int connect_daemon(void) {
    struct sockaddr_un sa;
    socklen_t sl = make_sockaddr(&sa);
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    if (s < 0) { perror("rootd socket"); return -1; }
    if (connect(s, (struct sockaddr *)&sa, sl) < 0) {
        fprintf(stderr, "rootd: connect(%s): %s\n", sock_name(), strerror(errno));
        close(s);
        return -1;
    }
    return s;
}

static int do_client(const char *cmd) {
    int s = connect_daemon();
    if (s < 0) return 2;
    size_t len = strlen(cmd);
    if (len > CMD_MAX) { fprintf(stderr, "rootd: command too long\n"); close(s); return 2; }
    uint8_t op = 'C';
    uint32_t l = (uint32_t)len;
    if (write_full(s, &op, 1) < 0 || write_full(s, &l, 4) < 0 ||
        (len && write_full(s, cmd, len) < 0)) {
        fprintf(stderr, "rootd: send failed\n"); close(s); return 2;
    }
    uint32_t hdr[2];
    if (read_full(s, hdr, sizeof(hdr)) < 0) {
        fprintf(stderr, "rootd: short response\n"); close(s); return 2;
    }
    uint32_t status = hdr[0], olen = hdr[1];
    char *buf = malloc(olen ? olen : 1);
    if (!buf) { close(s); return 2; }
    if (olen && read_full(s, buf, olen) < 0) {
        fprintf(stderr, "rootd: truncated output\n"); free(buf); close(s); return 2;
    }
    if (olen) fwrite(buf, 1, olen, stdout);
    fflush(stdout);
    free(buf);
    close(s);
    return (int)(status & 0xff);
}

static int do_shell(void) {
    int s = connect_daemon();
    if (s < 0) return 2;
    uint16_t wsz[2] = {24, 80};
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    if (isatty(STDIN_FILENO) && ioctl(STDIN_FILENO, TIOCGWINSZ, &ws) == 0 &&
        ws.ws_row && ws.ws_col) {
        wsz[0] = ws.ws_row;
        wsz[1] = ws.ws_col;
    }
    uint8_t op = 'S';
    if (write_full(s, &op, 1) < 0 || write_full(s, wsz, sizeof(wsz)) < 0) {
        close(s);
        return 2;
    }
    struct termios orig;
    int raw = 0;
    if (isatty(STDIN_FILENO) && tcgetattr(STDIN_FILENO, &orig) == 0) {
        struct termios t = orig;
        cfmakeraw(&t);
        if (tcsetattr(STDIN_FILENO, TCSANOW, &t) == 0) raw = 1;
    }
    int stdin_open = 1;
    char buf[4096];
    for (;;) {
        struct pollfd pfds[2];
        pfds[0].fd = stdin_open ? STDIN_FILENO : -1;
        pfds[0].events = POLLIN;
        pfds[0].revents = 0;
        pfds[1].fd = s;
        pfds[1].events = POLLIN;
        pfds[1].revents = 0;
        int r = poll(pfds, 2, -1);
        if (r < 0) { if (errno == EINTR) continue; break; }
        if (pfds[1].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(s, buf, sizeof(buf));
            if (n <= 0) break;
            if (write_full(STDOUT_FILENO, buf, (size_t)n) < 0) break;
        }
        if (stdin_open && (pfds[0].revents & (POLLIN | POLLHUP))) {
            ssize_t n = read(STDIN_FILENO, buf, sizeof(buf));
            if (n <= 0) {
                shutdown(s, SHUT_WR);
                stdin_open = 0;
            } else if (write_full(s, buf, (size_t)n) < 0) {
                break;
            }
        }
    }
    if (raw) tcsetattr(STDIN_FILENO, TCSANOW, &orig);
    close(s);
    return 0;
}

static int do_list(void) {
    int s = connect_daemon();
    if (s < 0) return 2;
    uint8_t op = 'L';
    if (write_full(s, &op, 1) < 0) { close(s); return 2; }
    uint32_t hdr[2];
    if (read_full(s, hdr, sizeof(hdr)) < 0) { close(s); return 2; }
    if (hdr[0] != 0 || hdr[1] > MAX_ALLOW * 160 + 1) { close(s); return 1; }
    char *buf = malloc(hdr[1] ? hdr[1] : 1);
    if (!buf) { close(s); return 2; }
    if (hdr[1] && read_full(s, buf, hdr[1]) < 0) { free(buf); close(s); return 2; }
    if (hdr[1]) fwrite(buf, 1, hdr[1], stdout);
    free(buf); close(s);
    return 0;
}

static int do_toggle(uint32_t uid, int allow, const char *pkg) {
    int s = connect_daemon();
    if (s < 0) return 2;
    size_t plen = pkg ? strlen(pkg) : 0;
    if (plen > 127) plen = 127;
    uint8_t op = 'T';
    uint8_t a = allow ? 1 : 0;
    uint32_t pl = (uint32_t)plen;
    if (write_full(s, &op, 1) < 0 || write_u32(s, uid) < 0 ||
        write_full(s, &a, 1) < 0 || write_u32(s, pl) < 0 ||
        (plen && write_full(s, pkg, plen) < 0)) {
        close(s); return 2;
    }
    uint32_t rc = 1;
    if (read_u32(s, &rc) < 0) { close(s); return 2; }
    close(s);
    return rc == 0 ? 0 : 1;
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    if (argc >= 2 && !strcmp(argv[1], "serve")) return do_serve();
    if (argc >= 3 && !strcmp(argv[1], "client")) return do_client(argv[2]);
    if (argc >= 2 && !strcmp(argv[1], "shell")) return do_shell();
    if (argc >= 2 && !strcmp(argv[1], "list")) return do_list();
    if (argc >= 3 && !strcmp(argv[1], "allow"))
        return do_toggle((uint32_t)strtoul(argv[2], NULL, 10), 1,
                         argc >= 4 ? argv[3] : "unknown");
    if (argc >= 3 && !strcmp(argv[1], "deny"))
        return do_toggle((uint32_t)strtoul(argv[2], NULL, 10), 0, "");
    fprintf(stderr,
            "usage: rootd serve | client <cmd> | shell | list | allow <uid> <pkg> | deny <uid>\n");
    return 2;
}
