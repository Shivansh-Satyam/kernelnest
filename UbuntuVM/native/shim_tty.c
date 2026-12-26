// Android forbids programs most requests to a terminal other than its size and its settings, and does it with an error that no program expects:
// pyserial, for one, gives up. This answers them as Linux does. /dev/rfcommN is such a terminal too, and there the control lines count as always on,
// because Android tells nothing about them.
#include "shim.h"
#include <errno.h>
#undef errno
#define errno (*__errno_location())
#include <fcntl.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>

/** Whether terminal /dev/pts/n belongs to a Bluetooth connection. The app keeps a file for each of them. */
static int serial(unsigned n) {
    char path[40] = "/run/vm/rfcomm/", digits[12];
    int at = 15, d = 0;
    do digits[d++] = (char) ('0' + n % 10); while (n /= 10);
    while (d) path[at++] = digits[--d];
    return syscall(SYS_faccessat, AT_FDCWD, path, 0) == 0;
}

/** What Linux would have said to a request that Android has just refused. */
int tty_refused(int fd, unsigned request, void *arg) {
    struct stat st;
    if (syscall(SYS_fstat, fd, &st) || !S_ISCHR(st.st_mode) || major(st.st_rdev) != 136) { errno = EACCES; return -1; }
    switch (request) {
        case TCSBRK: case TCSBRKP: case TIOCSBRK: case TIOCCBRK: case TCXONC: case TIOCEXCL: case TIOCNXCL: return 0;   // nothing to wait for, no line to break
        case TIOCMGET: if (!serial(minor(st.st_rdev))) break; *(int *) arg = TIOCM_DTR | TIOCM_RTS | TIOCM_CTS | TIOCM_DSR | TIOCM_CAR; return 0;
        case TIOCMSET: case TIOCMBIS: case TIOCMBIC: if (serial(minor(st.st_rdev))) return 0; break;
    }
    errno = ENOTTY;
    return -1;
}

// The C library sends these without calling its own ioctl. Weak, so that another part of the shim may have its own.
extern int ioctl(int, int, ...);
#define WEAK __attribute__((visibility("default"), weak))
WEAK int vm_tcdrain(int fd) __asm__("tcdrain");
int vm_tcdrain(int fd) { return ioctl(fd, TCSBRK, 1); }
WEAK int vm_tcsendbreak(int fd, int time) __asm__("tcsendbreak");
int vm_tcsendbreak(int fd, int time) { (void) time; return ioctl(fd, TCSBRK, 0); }
WEAK int vm_tcflow(int fd, int what) __asm__("tcflow");
int vm_tcflow(int fd, int what) { return ioctl(fd, TCXONC, what); }

/** Programs lock a serial port so that no second one disturbs them. Android does not allow that for a terminal, and it is no reason to give up. */
WEAK int vm_flock(int fd, int what) __asm__("flock");
int vm_flock(int fd, int what) {
    int r = (int) syscall(SYS_flock, fd, what);
    return r == -1 && errno == EACCES ? tty_refused(fd, TIOCEXCL, 0) : r;
}

// Newer versions of cat move data with splice. While that waits for a terminal or a connection, the kernel holds the lock of the pipe that it fills. PRoot looks at
// every new pipe, would wait for the same lock, and with it every program of the machine. Told that it is not possible, programs read and write instead.
SHOW ssize_t vm_splice(int in, void *from, int out, void *to, size_t n, unsigned flags) __asm__("splice");
ssize_t vm_splice(int in, void *from, int out, void *to, size_t n, unsigned flags) {
    struct stat st;
    if (!(flags & SPLICE_F_NONBLOCK) && syscall(SYS_fstat, in, &st) == 0 && (S_ISCHR(st.st_mode) || S_ISSOCK(st.st_mode)) && !(syscall(SYS_fcntl, in, F_GETFL) & O_NONBLOCK)) { errno = EINVAL; return -1; }
    return syscall(SYS_splice, in, from, out, to, n, flags);
}
