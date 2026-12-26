// Serial ports: /dev/ttyUSB0 and /dev/ttyACM0. What a program holds is a pseudo terminal; the chip is in the hands of the app (Serial.java).
// Android forbids most requests that only make sense for a serial port, so these go to the app. The rest works as it is.
#include "shim.h"
#include <errno.h>
#undef errno
#define errno (*__errno_location())
#include <fcntl.h>
#include <linux/serial.h>
#include <stdarg.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

/** The app marks its terminals where a terminal keeps nothing: this and the parity and size that it cannot have, then the number of the port. */
#define MARK 0xA0

/** What the kernel keeps for a terminal. */
struct kept { unsigned in, out, control, local; unsigned char line, cc[19]; };
/** The same in both C libraries, under their name termios. */
struct theirs { unsigned in, out, control, local; unsigned char line, cc[32]; unsigned came, goes; };

/** The number of the port, 0 for everything else, or -1 for one that was unplugged. */
static int port(int fd, struct kept *t) {
    int e = errno, r = syscall(SYS_ioctl, fd, TCGETS, t) ? errno == EIO ? -1 : 0 : (t->cc[17] & 0xF8) == MARK ? t->cc[18] : 0;
    errno = e;
    return r;
}

static char *text(char b[12], unsigned n) { char *p = b + 11; *p = 0; do *--p = (char) ('0' + n % 10); while (n /= 10); return p; }

static unsigned number(const char **s) { unsigned n = 0; while (**s == ' ') ++*s; for (; **s >= '0' && **s <= '9'; ++*s) n = n * 10 + (unsigned) (**s - '0'); return n; }

/** Asks the app about a port. Returns -1 with errno set if that fails. */
static int ask(int id, char *answer, size_t size, const char *what, int n, ...) {
    char at[24] = "/dev/tty:", b[7][12];
    const char *q[9] = {"open", at, what};
    strcpy(at + 9, text(b[6], (unsigned) id));
    va_list l;
    va_start(l, n);
    for (int i = 0; i < n; i++) q[3 + i] = text(b[i], va_arg(l, unsigned));
    va_end(l);
    return vm_ask(q, 3 + n, answer, size, NULL, 0, NULL) < 0 ? -1 : 0;
}

static unsigned speed(int id, unsigned control) {
    static const unsigned all[] = {0, 50, 75, 110, 134, 150, 200, 300, 600, 1200, 1800, 2400, 4800, 9600, 19200, 38400, 57600, 115200, 230400, 460800, 500000, 576000,
            921600, 1000000, 1152000, 1500000, 2000000, 2500000, 3000000, 3500000, 4000000};
    unsigned n = control & 15;
    if (!(control & 0x1000)) return all[n];
    if (n) return all[15 + n];
    char s[16];   // a speed that has no name
    const char *p = s;
    return ask(id, s, sizeof s, "speed", 0) ? 0 : number(&p);
}

/** Puts back what the kernel does not let a terminal have. */
static void honest(struct kept *t) {
    t->control = (t->control & ~0x130u) | (t->cc[17] & 3u) << 4 | (t->cc[17] & 4u) << 6;
    t->cc[17] = t->cc[18] = 0;
}

static int set(int fd, int id, const struct kept *want, unsigned fast, int when) {
    struct kept t = *want;
    t.cc[17] = (unsigned char) (MARK | (t.control >> 6 & 4) | (t.control >> 4 & 3));
    t.cc[18] = (unsigned char) id;
    if (ask(id, NULL, 0, "set", 6, when, t.in, t.control, fast, t.cc[8], t.cc[9])) return -1;
    return (int) syscall(SYS_ioctl, fd, TCSETS + when, &t);
}

int serial_ioctl(int fd, unsigned q, void *arg, int *result) {
    static const unsigned char ours[] = {1, 2, 3, 4, 9, 10, 11, 12, 13, 0x15, 0x16, 0x17, 0x18, 0x1E, 0x1F, 0x25, 0x27, 0x28, 0x2A, 0x2B, 0x2C, 0x2D, 0x40, 0x5C, 0x5D};
    if ((q >> 8 & 255) != 'T' || !memchr(ours, (int) (q & 255), sizeof ours)) return 0;
    struct kept t;
    int id = port(fd, &t), r = 0, *n = arg;
    unsigned v = (unsigned) (unsigned long) arg, *words = arg;
    char s[160];
    const char *p = s;
    if (!id) return 0;
    if (id < 0) { errno = EIO; *result = -1; return 1; }
    switch (q) {
        case TCGETS: honest(&t); memcpy(arg, &t, sizeof t); break;
        case TCGETS2: honest(&t); memcpy(arg, &t, sizeof t); words[9] = words[10] = speed(id, t.control); break;
        case TCSETS: case TCSETSW: case TCSETSF: memcpy(&t, arg, sizeof t); r = set(fd, id, &t, speed(id, t.control), (int) (q - TCSETS)); break;
        case TCSETS2: case TCSETSW2: case TCSETSF2: memcpy(&t, arg, sizeof t); r = set(fd, id, &t, (t.control & 0x100F) == 0x1000 ? words[10] : speed(id, t.control), (int) (q - TCSETS2)); break;
        case TCSBRK: r = v ? ask(id, NULL, 0, "drain", 0) : ask(id, NULL, 0, "pause", 1, 250); break;
        case TCSBRKP: r = ask(id, NULL, 0, "pause", 1, v ? v * 100 : 250); break;
        case TIOCSBRK: r = ask(id, NULL, 0, "hold", 1, 1); break;
        case TIOCCBRK: r = ask(id, NULL, 0, "hold", 1, 0); break;
        case TCXONC:
            if (v < 2) r = ask(id, NULL, 0, "stop", 1, !v);
            else r = v < 4 && write(fd, &t.cc[v == 2 ? 9 : 8], 1) == 1 ? 0 : -1;   // asks the other side to stop, or to go on
            break;
        case TCFLSH: r = v == 1 ? 0 : ask(id, NULL, 0, "drop", 0); if (!r) r = (int) syscall(SYS_ioctl, fd, TCFLSH, arg); break;
        case TIOCEXCL: case TIOCNXCL: r = ask(id, NULL, 0, "mine", 1, q == TIOCEXCL); break;
        case TIOCGEXCL: r = ask(id, s, sizeof s, "mine", 1, 2); if (!r) *n = (int) number(&p); break;
        case TIOCMGET: r = ask(id, s, sizeof s, "lines", 0); if (!r) *n = (int) number(&p); break;
        case TIOCMBIS: case TIOCMBIC: case TIOCMSET: r = ask(id, NULL, 0, q == TIOCMBIS ? "raise" : q == TIOCMBIC ? "lower" : "put", 1, *n); break;
        case TIOCMIWAIT: r = ask(id, NULL, 0, "wait", 1, v); break;
        case TIOCGSERIAL: {
            struct serial_struct *i = arg;
            r = ask(id, s, sizeof s, "quick", 1, 2);
            if (r) break;
            memset(i, 0, sizeof *i);
            i->flags = number(&p) ? ASYNC_LOW_LATENCY : 0;
            i->line = (int) number(&p);
            i->close_delay = 50;
            i->closing_wait = 3000;
            break;
        }
        case TIOCSSERIAL: r = ask(id, NULL, 0, "quick", 1, (((struct serial_struct *) arg)->flags & ASYNC_LOW_LATENCY) != 0); break;
        case TIOCGICOUNT: {
            struct serial_icounter_struct *c = arg;
            r = ask(id, s, sizeof s, "counts", 0);
            if (r) break;
            memset(c, 0, sizeof *c);
            int *to[] = {&c->cts, &c->dsr, &c->rng, &c->dcd, &c->rx, &c->tx, &c->frame, &c->overrun, &c->parity, &c->brk};
            for (int i = 0; i < 10; i++) *to[i] = (int) number(&p);
            break;
        }
        default: return 0;
    }
    *result = r;
    return 1;
}

// The C library sends these requests itself, past the "ioctl" above.
static int control(int fd, unsigned q, unsigned long v) { int r; return serial_ioctl(fd, q, (void *) v, &r) ? r : (int) syscall(SYS_ioctl, fd, q, v); }

SHOW int vm_tcdrain(int fd) __asm__("tcdrain");
int vm_tcdrain(int fd) { return control(fd, TCSBRK, 1); }
SHOW int vm_tcsendbreak(int fd, int ms) __asm__("tcsendbreak");
int vm_tcsendbreak(int fd, int ms) { return ms > 0 ? control(fd, TCSBRKP, (unsigned long) (ms + 99) / 100) : control(fd, TCSBRK, 0); }
SHOW int vm_tcflush(int fd, int which) __asm__("tcflush");
int vm_tcflush(int fd, int which) { return control(fd, TCFLSH, (unsigned long) which); }
SHOW int vm_tcflow(int fd, int what) __asm__("tcflow");
int vm_tcflow(int fd, int what) { return control(fd, TCXONC, (unsigned long) what); }

/** Programs lock a port to keep others out. Android forbids that for terminals: the app keeps the locks of its ports, and for another terminal it is no reason to give up. */
SHOW int vm_flock(int fd, int how) __asm__("flock");
int vm_flock(int fd, int how) {
    int e = errno, id, r = (int) syscall(SYS_flock, fd, how);
    struct kept t;
    if (!r || errno != EACCES) return r;
    if ((id = port(fd, &t)) > 0) r = ask(id, NULL, 0, "lock", 1, how);
    else if (!id && syscall(SYS_ioctl, fd, TCGETS, &t) == 0) r = 0;
    else errno = id ? EIO : EACCES;
    if (!r) errno = e;
    return r;
}

/** Whether moving data from or to this may take any time. */
static int waits(int fd) {
    struct stat st;
    return syscall(SYS_fstat, fd, &st) == 0 && (S_ISCHR(st.st_mode) || S_ISSOCK(st.st_mode)) && !(syscall(SYS_fcntl, fd, F_GETFL) & O_NONBLOCK);
}

// Newer versions of cat move data with splice. While that waits for a port, the kernel holds the lock of the pipe in between. PRoot looks at every new pipe and would wait
// for the same lock, and with it every program of the machine. Told that it is not possible, programs read and write instead.
SHOW ssize_t vm_splice(int in, void *from, int out, void *to, size_t n, unsigned flags) __asm__("splice") __attribute__((weak));
ssize_t vm_splice(int in, void *from, int out, void *to, size_t n, unsigned flags) {
    if (!(flags & SPLICE_F_NONBLOCK) && (waits(in) || waits(out))) { errno = EINVAL; return -1; }
    return syscall(SYS_splice, in, from, out, to, n, flags);
}

SHOW int vm_tcgetattr(int fd, struct theirs *t) __asm__("tcgetattr");
int vm_tcgetattr(int fd, struct theirs *t) {
    int (*f)(int, struct theirs *) = NEXT("tcgetattr");
    int r;
    if (f) r = f(fd, t);
    else {   // an older library, which keeps the names of the speeds in these two
        memset(t, 0, sizeof *t);
        r = (int) syscall(SYS_ioctl, fd, TCGETS, t);
        t->came = t->goes = t->control & 0x100F;
    }
    if (r || (t->cc[17] & 0xF8) != MARK) return r;
    int id = t->cc[18];
    honest((struct kept *) t);
    if ((t->control & 0x100F) == 0x1000) t->came = t->goes = speed(id, t->control);
    return 0;
}

SHOW int vm_tcsetattr(int fd, int when, const struct theirs *t) __asm__("tcsetattr");
int vm_tcsetattr(int fd, int when, const struct theirs *t) {
    struct kept now;
    int id = port(fd, &now);
    if (id > 0 && when >= 0 && when < 3) return set(fd, id, (const struct kept *) t, (t->control & 0x100F) == 0x1000 ? t->goes : speed(id, t->control), when);
    int (*f)(int, int, const struct theirs *) = NEXT("tcsetattr");
    if (f) return f(fd, when, t);
    if (when < 0 || when > 2) { errno = EINVAL; return -1; }
    return (int) syscall(SYS_ioctl, fd, TCSETS + when, t);
}
