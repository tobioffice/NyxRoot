// SPDX-License-Identifier: Apache-2.0
//
// NyxRoot su shim. Runs with the caller's UID (no setuid bit), connects to
// rootd over the local abstract socket, authenticates via SO_PEERCRED on the
// daemon side, passes stdio FDs with SCM_RIGHTS, and waits for the root child's
// exit status. rootd enforces the per-app allowlist.
#define _GNU_SOURCE
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <stddef.h>
#include <limits.h>
#include <sys/socket.h>
#include <sys/un.h>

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

static int write_u32(int fd, uint32_t v) { return write_full(fd, &v, 4); }

static int read_u32(int fd, uint32_t *v) {
    unsigned char *p = (unsigned char *)v;
    size_t n = 4;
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

static int ensure_fd(int fd) {
    if (fcntl(fd, F_GETFD) >= 0) return fd;
    int dn = open("/dev/null", O_RDWR);
    if (dn < 0) return -1;
    if (dn != fd) {
        dup2(dn, fd);
        close(dn);
    }
    return fd;
}

static void usage(void) {
    fprintf(stderr,
            "usage: su [options] [user [command [args...]]]\n"
            "options: -c <cmd>  -s <shell>  -v  -h\n");
}

int main(int argc, char **argv) {
    const char *shell = "/system/bin/sh";
    char *cmd = NULL;
    char *rest[64];
    int nrest = 0;
    int i = 1;

    while (i < argc) {
        char *a = argv[i];
        if (!strcmp(a, "-v") || !strcmp(a, "-V") || !strcmp(a, "--version")) {
            puts("NyxRoot su 0.1");
            return 0;
        }
        if (!strcmp(a, "-h") || !strcmp(a, "--help")) {
            usage();
            return 0;
        }
        if (!strcmp(a, "-c")) {
            if (i + 1 >= argc) {
                fprintf(stderr, "su: -c requires a command\n");
                return 2;
            }
            size_t total = 1;
            for (int j = i + 1; j < argc; j++) total += strlen(argv[j]) + 1;
            cmd = malloc(total);
            if (!cmd) return 2;
            cmd[0] = '\0';
            for (int j = i + 1; j < argc; j++) {
                if (j > i + 1) strcat(cmd, " ");
                strcat(cmd, argv[j]);
            }
            i = argc;
            break;
        }
        if (!strcmp(a, "-s")) {
            if (i + 1 >= argc) {
                fprintf(stderr, "su: -s requires a shell\n");
                return 2;
            }
            shell = argv[i + 1];
            i += 2;
            continue;
        }
        if (!strcmp(a, "--")) { i++; break; }
        if (!strcmp(a, "-")) { i++; continue; }
        if (a[0] == '-' && a[1]) { i++; continue; }
        if (nrest == 0 && (!strcmp(a, "0") || !strcmp(a, "root"))) {
            i++;
            continue;
        }
        break;
    }
    while (i < argc && nrest < 60) rest[nrest++] = argv[i++];

    char *args[70];
    int nargs = 0;
    if (cmd) {
        args[nargs++] = (char *)shell;
        args[nargs++] = (char *)"-c";
        args[nargs++] = cmd;
    } else if (nrest > 0) {
        for (int j = 0; j < nrest && nargs < 69; j++) args[nargs++] = rest[j];
    } else {
        args[nargs++] = (char *)shell;
    }
    args[nargs] = NULL;

    ensure_fd(0);
    ensure_fd(1);
    ensure_fd(2);

    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    if (s < 0) { perror("su socket"); return 127; }
    struct sockaddr_un sa;
    socklen_t sl = make_sockaddr(&sa);
    if (connect(s, (struct sockaddr *)&sa, sl) < 0) {
        fprintf(stderr, "su: rootd daemon not running (%s)\n", strerror(errno));
        close(s);
        return 127;
    }

    char op = 'R';
    int fds[3] = {0, 1, 2};
    struct iovec iov;
    iov.iov_base = &op;
    iov.iov_len = 1;
    char cbuf[CMSG_SPACE(sizeof(fds))];
    memset(cbuf, 0, sizeof(cbuf));
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(fds));
    memcpy(CMSG_DATA(cm), fds, sizeof(fds));

    ssize_t sent;
    do { sent = sendmsg(s, &msg, 0); } while (sent < 0 && errno == EINTR);
    if (sent != 1) {
        fprintf(stderr, "su: failed to contact rootd\n");
        close(s);
        return 127;
    }

    char cwd[PATH_MAX];
    if (!getcwd(cwd, sizeof(cwd))) strcpy(cwd, "/");
    size_t cwdlen = strlen(cwd);

    if (write_u32(s, (uint32_t)nargs) < 0) goto send_fail;
    for (int j = 0; j < nargs; j++) {
        size_t len = strlen(args[j]);
        if (write_u32(s, (uint32_t)len) < 0 || (len && write_full(s, args[j], len) < 0))
            goto send_fail;
    }
    if (write_u32(s, (uint32_t)cwdlen) < 0 ||
        (cwdlen && write_full(s, cwd, cwdlen) < 0)) goto send_fail;

    uint32_t status = 127;
    if (read_u32(s, &status) < 0) {
        fprintf(stderr, "su: rootd did not respond\n");
        close(s);
        free(cmd);
        return 127;
    }
    close(s);
    free(cmd);
    return (int)(status & 0xff);

send_fail:
    fprintf(stderr, "su: failed to send request\n");
    close(s);
    free(cmd);
    return 127;
}
