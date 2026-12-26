// The kernel tells programs about plugging in and out through a netlink socket, which Android keeps from apps. Without one, libusb does
// not even start. So the app is the sender here: it gives the program one end of a socket pair and writes to the other (Usb.java).
#include "shim.h"
#include <fcntl.h>
#include <linux/netlink.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/vfs.h>
#include <unistd.h>

#ifndef F_SETSIG
#define F_SETSIG 10
#define F_GETSIG 11
#endif
/** The number of a signal that is never sent marks these sockets, also after fork and dup. */
#define MARK 62
#define SYSFS 0x62656572

static char used;

static int ours(int fd) { return used && syscall(SYS_fcntl, fd, F_GETSIG) == MARK; }

int usb_socket(int domain, int type, int protocol) {
    if (domain != AF_NETLINK || protocol != NETLINK_KOBJECT_UEVENT) return -1;
    const char *q[] = {"open", "/dev/usb-events"};
    int e = errno, s = -1, n;
    if (vm_ask(q, 2, NULL, 0, &s, 1, &n) < 0 || n != 1) { errno = e; return -1; }   // the real call then says why not
    syscall(SYS_fcntl, s, F_SETSIG, MARK);
    if (!(type & SOCK_CLOEXEC)) syscall(SYS_fcntl, s, F_SETFD, 0);
    if (type & SOCK_NONBLOCK) syscall(SYS_fcntl, s, F_SETFL, syscall(SYS_fcntl, s, F_GETFL) | O_NONBLOCK);
    used = 1;
    return s;
}

int usb_bind(int fd, const struct sockaddr *a) {
    if (!a || a->sa_family != AF_NETLINK || !ours(fd)) return 0;
    // Without a running udev its library listens to no group at all. The app sends what udev would.
    char group = ((const struct sockaddr_nl *) a)->nl_groups == 1 ? 1 : 2;
    syscall(SYS_sendto, fd, &group, 1, MSG_NOSIGNAL, NULL, 0);
    return 1;
}

static void from(struct sockaddr *a, socklen_t *n, unsigned id, unsigned groups) {
    struct sockaddr_nl k = {.nl_family = AF_NETLINK, .nl_pid = id, .nl_groups = groups};
    if (a) memcpy(a, &k, *n < sizeof k ? *n : sizeof k);
    *n = sizeof k;
}

int usb_getsockname(int fd, struct sockaddr *a, socklen_t *n) {
    if (!ours(fd)) return 0;
    from(a, n, (unsigned) getpid(), 0);
    return 1;
}

int usb_recvmsg(int fd, struct msghdr *m, int flags, ssize_t *result) {
    if (!ours(fd)) return 0;
    void *name = m->msg_name;
    socklen_t n = m->msg_namelen;
    *result = syscall(SYS_recvmsg, fd, m, flags);
    if (*result < 0) return 1;
    // Programs only believe the kernel, or udev, which runs as root.
    int udev = *result > 8 && m->msg_iovlen && m->msg_iov[0].iov_len > 7 && memcmp(m->msg_iov[0].iov_base, "libudev", 8) == 0;
    if (name) from(name, &n, 0, udev ? 2 : 1);
    m->msg_name = name;
    m->msg_namelen = name ? n : 0;
    struct cmsghdr *k = CMSG_FIRSTHDR(m);   // there is only one
    struct ucred root = {0};
    if (k && k->cmsg_level == SOL_SOCKET && k->cmsg_type == SCM_CREDENTIALS) memcpy(CMSG_DATA(k), &root, sizeof root);
    return 1;
}

// Newer programs look at the open folder, not at its name, to see whether /sys is the kernel's.
static int inside(int fd, struct statfs *st) {
    int r = (int) syscall(SYS_fstatfs, fd, st), e = errno;
    char link[] = "/proc/self/fd/0000000000", to[64], *p = link + 24;
    if (r || fd < 0) return r;
    int n = fd;
    do *--p = (char) ('0' + n % 10); while (n /= 10);
    memmove(link + 14, p, strlen(p) + 1);
    ssize_t len = syscall(SYS_readlinkat, AT_FDCWD, link, to, sizeof to);
    if (len >= 4 && memcmp(to, "/sys", 4) == 0 && (len == 4 || to[4] == '/')) st->f_type = SYSFS;
    errno = e;
    return r;
}
#define FSTATFS(name) SHOW int vm_##name(int fd, struct statfs *st) __asm__(#name); int vm_##name(int fd, struct statfs *st) { return inside(fd, st); }
FSTATFS(fstatfs) FSTATFS(fstatfs64) FSTATFS(__fstatfs)

// ---- The four calls themselves. shim_net.c stands in front of the same ones for the network: only one file can. ----
SHOW int vm_socket(int domain, int type, int protocol) __asm__("socket") __attribute__((weak));
int vm_socket(int domain, int type, int protocol) { int s = usb_socket(domain, type, protocol); return s >= 0 ? s : (int) syscall(SYS_socket, domain, type, protocol); }

SHOW int vm_bind(int fd, const struct sockaddr *a, socklen_t n) __asm__("bind") __attribute__((weak));
int vm_bind(int fd, const struct sockaddr *a, socklen_t n) { return usb_bind(fd, a) ? 0 : (int) syscall(SYS_bind, fd, a, n); }

SHOW int vm_getsockname(int fd, struct sockaddr *a, socklen_t *n) __asm__("getsockname") __attribute__((weak));
int vm_getsockname(int fd, struct sockaddr *a, socklen_t *n) { return usb_getsockname(fd, a, n) ? 0 : (int) syscall(SYS_getsockname, fd, a, n); }

SHOW ssize_t vm_recvmsg(int fd, struct msghdr *m, int flags) __asm__("recvmsg") __attribute__((weak));
ssize_t vm_recvmsg(int fd, struct msghdr *m, int flags) {
    ssize_t r;
    if (usb_recvmsg(fd, m, flags, &r)) return r;
    ssize_t (*f)(int, struct msghdr *, int) = NEXT("recvmsg");   // the C library's own can be cancelled by pthread_cancel
    return f ? f(fd, m, flags) : syscall(SYS_recvmsg, fd, m, flags);
}
