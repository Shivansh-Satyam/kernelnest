// Preloaded into every program of a machine. Opening one of the phone's devices, such as /dev/video0 or a USB device,
// asks the app for it: Android only gives hardware to apps, and only after the user allowed it. Everything else passes through untouched.
#include "shim.h"
#include <errno.h>
#undef errno
#define errno (*__errno_location())
#include <fcntl.h>
#include <linux/stat.h>
#include <stdarg.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <sys/vfs.h>
#include <unistd.h>

static int starts(const char *s, const char *with) { while (*with) if (*s++ != *with++) return 0; return 1; }

static int number(const char *s) { int n = 0; if (*s < '0' || *s > '9') return -1; for (; *s >= '0' && *s <= '9'; s++) n = n * 10 + *s - '0'; return *s ? -1 : n; }

/** The device number Linux would give this path, or 0 when it is not one of ours. */
static dev_t device(const char *p) {
    if (!p || !starts(p, "/dev/")) return 0;
    p += 5;
    int n;
    if (starts(p, "video") && (n = number(p + 5)) >= 0) return makedev(81, n);
    if (starts(p, "ttyUSB") && (n = number(p + 6)) >= 0) return makedev(188, n);
    if (starts(p, "ttyACM") && (n = number(p + 6)) >= 0) return makedev(166, n);
    if (starts(p, "rfcomm") && (n = number(p + 6)) >= 0) return makedev(216, n);
    if (starts(p, "bus/usb/") && p[8] && p[9] && p[10] && p[11] == '/' && (n = number(p + 12)) > 0)
        return makedev(189, ((p[8] - '0') * 100 + (p[9] - '0') * 10 + p[10] - '0' - 1) * 128 + n - 1);
    return 0;
}

static int all(int s, char *b, size_t n) {
    while (n) { ssize_t r = read(s, b, n); if (r < 0 && errno == EINTR) continue; if (r <= 0) return -1; b += r; n -= (size_t) r; }
    return 0;
}

int vm_ask(const char *const *args, int argc, char *out, size_t size, int *fds, int max, int *got) {
    char q[600];
    size_t n = 4;
    for (int i = 0; i < argc; i++) { size_t l = strlen(args[i]) + 1; if (n + l > sizeof q) { errno = ENAMETOOLONG; return -1; } memcpy(q + n, args[i], l); n += l; }
    q[0] = 0; q[1] = 0; q[2] = (char) ((n - 4) >> 8); q[3] = (char) (n - 4);
    struct sockaddr_un a = {.sun_family = AF_UNIX, .sun_path = "/run/vm/sock"};
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0), code = ENODEV, len = -1;
    if (got) *got = 0;
    if (s < 0) return -1;
    if (connect(s, (struct sockaddr *) &a, sizeof a) || send(s, q, n, MSG_NOSIGNAL) != (ssize_t) n) { close(s); errno = ENODEV; return -1; }
    for (;;) {
        char h[5];
        union { char b[CMSG_SPACE(8 * sizeof(int))]; struct cmsghdr align; } c;
        struct iovec v = {h, 5};
        struct msghdr m = {.msg_iov = &v, .msg_iovlen = 1, .msg_control = &c, .msg_controllen = sizeof c};
        ssize_t r = recvmsg(s, &m, MSG_CMSG_CLOEXEC | MSG_WAITALL);
        if (r < 0 && errno == EINTR) continue;
        if (r < 1 || (r < 5 && all(s, h + r, (size_t) (5 - r)))) break;
        struct cmsghdr *k = CMSG_FIRSTHDR(&m);   // the app always sends them together, in one
        if (k && k->cmsg_level == SOL_SOCKET && k->cmsg_type == SCM_RIGHTS)
            for (size_t i = 0; i < (k->cmsg_len - CMSG_LEN(0)) / sizeof(int); i++) {
                int fd; memcpy(&fd, CMSG_DATA(k) + i * sizeof(int), sizeof fd);
                if (got && *got < max) fds[(*got)++] = fd; else close(fd);
            }
        size_t left = (size_t) (unsigned char) h[1] << 24 | (size_t) (unsigned char) h[2] << 16 | (size_t) (unsigned char) h[3] << 8 | (unsigned char) h[4];
        if (h[0] == 'x') { unsigned char x; if (left == 1 && !all(s, (char *) &x, 1)) { code = x; if (!x && len < 0) len = 0; } break; }
        int keep = h[0] == 'f' && size;
        size_t at = 0;
        while (left) {
            char skip[256];
            size_t part = keep && at < size - 1 ? (left < size - 1 - at ? left : size - 1 - at) : (left < sizeof skip ? left : sizeof skip);
            int into = keep && at < size - 1;
            if (all(s, into ? out + at : skip, part)) goto end;
            if (into) at += part;
            left -= part;
        }
        if (keep) { out[at] = 0; len = (int) at; }
    }
end:
    close(s);
    if (code == 0 && len >= 0) return len;
    if (got) while (*got > 0) close(fds[--*got]);
    errno = code ? code : EIO;
    return -1;
}

/** Opens one of the phone's devices. Returns -2 for any other path. */
static int phone(const char *path, int flags) {
    if (!device(path)) return net_open(path, (flags & O_ACCMODE) != O_RDONLY);
    if (path[5] == 'v') return camera_open(path, flags);
    // A machine in root mode sees the phone's own devices. The descriptors of a USB device are in its file here, so reading them asks nobody.
    struct stat st;
    if (syscall(SYS_newfstatat, AT_FDCWD, path, &st, 0) || S_ISCHR(st.st_mode) || (path[5] == 'b' && (flags & O_ACCMODE) == O_RDONLY)) return -2;
    const char *q[] = {"open", path, syscall(SYS_geteuid) ? "user" : "root"};
    char text[64];
    int fd = -1, n;
    if (vm_ask(q, 3, text, sizeof text, &fd, 1, &n) < 0) return -1;
    if (n != 1) { errno = EIO; return -1; }
    if (!(flags & O_CLOEXEC)) fcntl(fd, F_SETFD, 0);
    if (flags & O_NONBLOCK) fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
    return fd;
}

#define MODE mode_t mode = 0; if (flags & (O_CREAT | __O_TMPFILE)) { va_list l; va_start(l, flags); mode = va_arg(l, mode_t); va_end(l); }
#ifndef __O_TMPFILE
#define __O_TMPFILE 020000000
#endif
#define OPEN(name) SHOW int vm_##name(const char *path, int flags, ...) __asm__(#name); int vm_##name(const char *path, int flags, ...) { MODE int r = phone(path, flags); return r != -2 ? r : (int) syscall(SYS_openat, AT_FDCWD, path, flags, mode); }
#define OPENAT(name) SHOW int vm_##name(int dir, const char *path, int flags, ...) __asm__(#name); int vm_##name(int dir, const char *path, int flags, ...) { MODE int r = phone(path, flags); return r != -2 ? r : (int) syscall(SYS_openat, dir, path, flags, mode); }
#define OPEN_2(name) SHOW int vm_##name(const char *path, int flags) __asm__(#name); int vm_##name(const char *path, int flags) { int r = phone(path, flags); return r != -2 ? r : (int) syscall(SYS_openat, AT_FDCWD, path, flags, 0); }
#define OPENAT_2(name) SHOW int vm_##name(int dir, const char *path, int flags) __asm__(#name); int vm_##name(int dir, const char *path, int flags) { int r = phone(path, flags); return r != -2 ? r : (int) syscall(SYS_openat, dir, path, flags, 0); }
OPEN(open) OPEN(open64) OPENAT(openat) OPENAT(openat64) OPEN_2(__open_2) OPEN_2(__open64_2) OPENAT_2(__openat_2) OPENAT_2(__openat64_2)

// The placeholders for the devices are plain files. Programs check for a character device before they open one.
static int seen(int dir, const char *path, struct stat *st, int flags) {
    int r = (int) syscall(SYS_newfstatat, dir, path, st, flags);
    dev_t d = r == 0 ? device(path) : 0;
    if (d) { st->st_mode = S_IFCHR | 0660; st->st_rdev = d; st->st_size = 0; }
    return r;
}
#define STAT(name, follow) SHOW int vm_##name(const char *path, struct stat *st) __asm__(#name); int vm_##name(const char *path, struct stat *st) { return seen(AT_FDCWD, path, st, follow); }
#define XSTAT(name, follow) SHOW int vm_##name(int v, const char *path, struct stat *st) __asm__(#name); int vm_##name(int v, const char *path, struct stat *st) { (void) v; return seen(AT_FDCWD, path, st, follow); }
#define STATAT(name) SHOW int vm_##name(int dir, const char *path, struct stat *st, int flags) __asm__(#name); int vm_##name(int dir, const char *path, struct stat *st, int flags) { return seen(dir, path, st, flags); }
#define XSTATAT(name) SHOW int vm_##name(int v, int dir, const char *path, struct stat *st, int flags) __asm__(#name); int vm_##name(int v, int dir, const char *path, struct stat *st, int flags) { (void) v; return seen(dir, path, st, flags); }
STAT(stat, 0) STAT(lstat, AT_SYMLINK_NOFOLLOW) STAT(stat64, 0) STAT(lstat64, AT_SYMLINK_NOFOLLOW)
XSTAT(__xstat, 0) XSTAT(__lxstat, AT_SYMLINK_NOFOLLOW) XSTAT(__xstat64, 0) XSTAT(__lxstat64, AT_SYMLINK_NOFOLLOW)
STATAT(fstatat) STATAT(fstatat64) XSTATAT(__fxstatat) XSTATAT(__fxstatat64)
SHOW int vm_statx(int dir, const char *path, int flags, unsigned mask, struct statx *st) __asm__("statx");
int vm_statx(int dir, const char *path, int flags, unsigned mask, struct statx *st) {
    int (*f)(int, const char *, int, unsigned, struct statx *) = NEXT("statx");
    int r = f ? f(dir, path, flags, mask, st) : (int) syscall(SYS_statx, dir, path, flags, mask, st);
    dev_t d = r == 0 ? device(path) : 0;
    if (d) { st->stx_mode = S_IFCHR | 0660; st->stx_rdev_major = major(d); st->stx_rdev_minor = minor(d); st->stx_size = 0; }
    return r;
}

// Some programs, such as lm-sensors, only read /sys when it is the kernel's own file system. Here it is a folder that the app fills.
static int space(const char *path, struct statfs *st) {
    int r = (int) syscall(SYS_statfs, path, st);
    if (r == 0 && starts(path, "/sys") && (path[4] == '/' || !path[4])) st->f_type = 0x62656572;
    return r;
}
#define STATFS(name) SHOW int vm_##name(const char *path, struct statfs *st) __asm__(#name); int vm_##name(const char *path, struct statfs *st) { return space(path, st); }
STATFS(statfs) STATFS(statfs64) STATFS(__statfs)

// musl passes the request as an int, glibc as a long: only 32 bits of it mean anything.
SHOW int vm_ioctl(int fd, unsigned long request, ...) __asm__("ioctl");
int vm_ioctl(int fd, unsigned long request, ...) {
    va_list l; va_start(l, request); void *arg = va_arg(l, void *); va_end(l);
    int r;
    if (camera_ioctl(fd, (unsigned) request, arg, &r) || serial_ioctl(fd, (unsigned) request, arg, &r)) return r;
    if (net_ioctl(fd, (unsigned) request, arg, &r)) return r;
    r = (int) syscall(SYS_ioctl, fd, request, arg);
    return r == -1 && errno == EACCES ? tty_refused(fd, (unsigned) request, arg) : r;
}
