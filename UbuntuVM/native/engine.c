// Loaded into QEMU (LD_PRELOAD), which hands a machine's folder to its guest over 9p. All those files belong to the app, and Android lets an
// app neither give files away nor make hard links or device nodes. The guest is a full Linux system that needs all three, so this library
// - shows every file as root's, and remembers another owner (and device nodes) in the file's extended attribute "user.vm",
// - lets root pass where the mode bits of the app's own files say no,
// - reads and writes hard links in PRoot's format: NAME -> DIR/.l2s.NAME0001 -> DIR/.l2s.NAME0001.0002, where the last number counts the names,
//   so that a machine can change between the two ways of running,
// - gives QEMU's network the phone's name servers (Android has no /etc/resolv.conf), and keeps its USB part from looking for devices itself,
// - keeps a safe test away from the phone itself: servers of other apps on 127.0.0.1 or on one of the phone's own addresses.
#include <dirent.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/xattr.h>
#include <unistd.h>

#define KEY "user.vm"
#define HIDDEN ".l2s."
#define SHOW __attribute__((visibility("default")))
typedef struct { unsigned uid, gid, type; unsigned long dev; } Owner;   // type: S_IFCHR or S_IFBLK for a device node, otherwise 0

static const char *root, *dns;   // the machine's folder, and a file in the format of /etc/resolv.conf
static size_t rootlen;
static dev_t device;
static int apart;   // a safe test: port of the proxy that it may use on the phone, or -1 for none; 0 if this is not a test
static pthread_mutex_t links = PTHREAD_MUTEX_INITIALIZER;   // held while the parts of a hard link change, and while one is followed

__attribute__((constructor)) static void start(void) {
    struct stat st;
    prctl(PR_SET_PDEATHSIG, SIGTERM);   // never outlives the app
    dns = getenv("VM_DNS");
    root = getenv("VM_ROOT");
    if (getenv("VM_APART")) { apart = atoi(getenv("VM_APART")); if (apart < 1 || apart > 65535) apart = -1; }
    if (root && syscall(SYS_newfstatat, AT_FDCWD, root, &st, 0) == 0) { rootlen = strlen(root); device = st.st_dev; } else root = NULL;
    int (*option)(void *, int, ...) = (int (*)(void *, int, ...)) dlsym(RTLD_DEFAULT, "libusb_set_option");
    if (option) option(NULL, 2);   // LIBUSB_OPTION_NO_DEVICE_DISCOVERY: Android refuses it, and the app hands over opened devices
}

// The C library's own functions call each other by name (rename() calls renameat(), for example), so in this file only system calls avoid the
// replacements below, which would wait for a lock that is already held.
static int real_stat(int dir, const char *name, struct stat *st, int flags) { return (int) syscall(SYS_newfstatat, dir, name, st, flags); }

static ssize_t real_link(int dir, const char *name, char *to) {
    ssize_t n = syscall(SYS_readlinkat, dir, name, to, PATH_MAX - 1);
    if (n >= 0) to[n] = 0;
    return n;
}

static int real_unlink(const char *path) { return (int) syscall(SYS_unlinkat, AT_FDCWD, path, 0); }
static int real_rename(const char *from, const char *to) { return (int) syscall(SYS_renameat, AT_FDCWD, from, AT_FDCWD, to); }
static int real_symlink(const char *to, const char *path) { return (int) syscall(SYS_symlinkat, to, AT_FDCWD, path); }

static void at(char *path, int dir, const char *name) { if (dir == AT_FDCWD || *name == '/') snprintf(path, PATH_MAX, "%s", name); else snprintf(path, PATH_MAX, "/proc/self/fd/%d/%s", dir, name); }

// ---- What root may do ----

typedef struct { char path[PATH_MAX]; mode_t mode; int lent; } Lent;

/** Adds the mode bits that keep the app out of a file or folder of its own, for as long as one operation takes. */
static int lend(Lent *l, int dir, const char *name) {
    struct stat st;
    l->lent = 0;
    if (dir == AT_FDCWD && !*name) return 0;
    at(l->path, dir, name);
    if (!root || real_stat(AT_FDCWD, l->path, &st, *name ? AT_SYMLINK_NOFOLLOW : 0) || st.st_dev != device || st.st_uid != getuid() || S_ISLNK(st.st_mode)) return 0;
    mode_t need = S_ISDIR(st.st_mode) ? 0700 : 0600;
    l->mode = st.st_mode & 07777;
    return l->lent = (st.st_mode & need) != need && chmod(l->path, l->mode | need) == 0;
}

static void give_back(Lent *l) { int e = errno; if (l->lent) chmod(l->path, l->mode); errno = e; }

/** Tries something in a folder again if only its mode bits were in the way. */
#define IN_FOLDER(dir, call) __extension__ ({ long r_ = (call); if (r_ < 0 && errno == EACCES) { Lent f_; if (lend(&f_, dir, "")) { r_ = (call); give_back(&f_); } else errno = EACCES; } r_; })

static int real_open(int dir, const char *name, int flags, mode_t mode) {
    int fd = (int) syscall(SYS_openat, dir, name, flags, mode);
    if (fd >= 0 || errno != EACCES) return fd;
    Lent folder, file;
    int any = lend(&folder, dir, "");
    any |= lend(&file, dir, name);
    errno = EACCES;
    if (any) fd = (int) syscall(SYS_openat, dir, name, flags, mode);
    give_back(&file);
    give_back(&folder);
    return fd;
}

/** Whether this is one of PRoot's hard links; then to is the file name that all its names point to. The caller holds the lock. */
static int linked(int dir, const char *name, char *to) {
    if (!root || !strncmp(name, HIDDEN, 5) || real_link(dir, name, to) <= 0) return 0;
    char *last = strrchr(to, '/');
    return last && strncmp(last + 1, HIDDEN, 5) == 0;
}

/** The file behind a hard link, and how many names it has, or 0. */
static int names(const char *to, char *file) {
    ssize_t n = real_link(AT_FDCWD, to, file);
    return n < 5 ? 0 : atoi(file + n - 4);
}

/** Changes the count that is part of the file's name. Without names the file goes. */
static int count(const char *to, int by) {
    char file[PATH_MAX], next[PATH_MAX], tmp[PATH_MAX + 8];
    int n = names(to, file);
    if (!n) return -1;
    if (n + by <= 0) { real_unlink(to); return real_unlink(file); }
    snprintf(next, sizeof next, "%.*s%04d", (int) strlen(file) - 4, file, n + by);
    snprintf(tmp, sizeof tmp, "%s.new", to);
    real_unlink(tmp);
    if (real_symlink(next, tmp) || real_rename(file, next)) { int e = errno; real_unlink(tmp); errno = e; return -1; }
    return real_rename(tmp, to);
}

// ---- Owners ----

static int read_owner(const char *path, int fd, Owner *o) {
    char v[80], *p = v;
    ssize_t n = path ? lgetxattr(path, KEY, v, sizeof v - 1) : fgetxattr(fd, KEY, v, sizeof v - 1);
    if (n < 0 && errno == EACCES) {
        Lent l;
        snprintf(v, sizeof v, "/proc/self/fd/%d", fd);
        if (lend(&l, AT_FDCWD, path ? path : v)) { n = lgetxattr(l.path, KEY, v, sizeof v - 1); give_back(&l); }
    }
    memset(o, 0, sizeof *o);
    if (n <= 0) return 0;
    v[n] = 0;
    o->uid = (unsigned) strtoul(p, &p, 10); o->gid = (unsigned) strtoul(p, &p, 10); o->type = (unsigned) strtoul(p, &p, 10); o->dev = strtoul(p, &p, 10);
    return 1;
}

static void write_owner(const char *path, const Owner *o) {
    char v[80];
    Lent l;
    size_t n = !o->uid && !o->gid && !o->type ? 0 : (size_t) snprintf(v, sizeof v, "%u %u %u %lu", o->uid, o->gid, o->type, o->dev);
    int again = (n ? lsetxattr(path, KEY, v, n, 0) : lremovexattr(path, KEY)) && errno == EACCES && lend(&l, AT_FDCWD, path);
    if (again) { if (n) lsetxattr(path, KEY, v, n, 0); else lremovexattr(path, KEY); give_back(&l); }
}

static void show(struct stat *st, const char *path, int fd) {
    Owner o;
    int e = errno;
    st->st_uid = st->st_gid = 0;
    if (root && st->st_dev == device && (S_ISREG(st->st_mode) || S_ISDIR(st->st_mode)) && read_owner(path, fd, &o)) {
        st->st_uid = o.uid; st->st_gid = o.gid;
        if (o.type) { st->st_mode = (st->st_mode & 07777) | o.type; st->st_rdev = o.dev; }
    }
    errno = e;
}

SHOW int fstatat(int dir, const char *name, struct stat *st, int flags) {
    char path[PATH_MAX], file[PATH_MAX];
    int r = (int) IN_FOLDER(dir, real_stat(dir, name, st, flags));
    if (r) return r;
    if (S_ISLNK(st->st_mode) && (flags & AT_SYMLINK_NOFOLLOW)) {
        struct stat behind;
        pthread_mutex_lock(&links);
        int n = linked(dir, name, path) ? names(path, file) : 0;
        int e = errno;
        if (n && real_stat(AT_FDCWD, file, &behind, AT_SYMLINK_NOFOLLOW) == 0) { *st = behind; st->st_nlink = (nlink_t) n; show(st, file, -1); }
        else { errno = e; show(st, NULL, -1); }
        pthread_mutex_unlock(&links);
        return 0;
    }
    at(path, dir, name);
    show(st, path, -1);
    return 0;
}

SHOW int fstat(int fd, struct stat *st) {
    int r = (int) syscall(SYS_fstat, fd, st);
    if (r == 0) show(st, NULL, fd);
    return r;
}

SHOW int fchownat(int dir, const char *name, uid_t uid, gid_t gid, int flags) {
    char path[PATH_MAX], file[PATH_MAX];
    struct stat st;
    Owner o;
    (void) flags;
    if (real_stat(dir, name, &st, AT_SYMLINK_NOFOLLOW)) return -1;
    at(path, dir, name);
    if (S_ISLNK(st.st_mode)) {   // a plain link's own owner matters to nobody
        pthread_mutex_lock(&links);
        int n = linked(dir, name, file) ? names(file, path) : 0;
        pthread_mutex_unlock(&links);
        if (!n) return 0;
    }
    read_owner(path, -1, &o);
    if (uid != (uid_t) -1) o.uid = uid;
    if (gid != (gid_t) -1) o.gid = gid;
    write_owner(path, &o);
    return 0;
}

SHOW int mknodat(int dir, const char *name, mode_t mode, dev_t dev) {
    if (!S_ISCHR(mode) && !S_ISBLK(mode)) return (int) IN_FOLDER(dir, syscall(SYS_mknodat, dir, name, mode, dev));
    int fd = real_open(dir, name, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, mode & 0777);
    if (fd < 0) return -1;
    close(fd);
    char path[PATH_MAX];
    at(path, dir, name);
    write_owner(path, &(Owner) {0, 0, mode & S_IFMT, dev});
    return 0;
}

SHOW int mkdirat(int dir, const char *name, mode_t mode) { return (int) IN_FOLDER(dir, syscall(SYS_mkdirat, dir, name, mode)); }
SHOW int symlinkat(const char *to, int dir, const char *name) { return (int) IN_FOLDER(dir, syscall(SYS_symlinkat, to, dir, name)); }

// ---- Hard links ----

static int open_at(int dir, const char *name, int flags, mode_t mode) {
    char to[PATH_MAX];
    int link = 0, fd = -1, note = (flags & (O_NOFOLLOW | O_PATH | O_DIRECTORY)) == (O_NOFOLLOW | O_PATH);   // that would open the link itself
    if (!note) {
        fd = real_open(dir, name, flags, mode);
        if (fd >= 0 || errno != ELOOP || !(flags & O_NOFOLLOW)) return fd;
    }
    pthread_mutex_lock(&links);
    link = linked(dir, name, to);
    if (link) fd = real_open(AT_FDCWD, to, flags & ~(O_NOFOLLOW | O_CREAT), 0);
    pthread_mutex_unlock(&links);
    if (link) return fd;
    if (note) return real_open(dir, name, flags, mode);
    errno = ELOOP;
    return -1;
}

SHOW int vm_openat(int dir, const char *name, int flags, ...) __asm__("openat");
int vm_openat(int dir, const char *name, int flags, ...) {
    va_list l; va_start(l, flags); mode_t mode = flags & (O_CREAT | __O_TMPFILE) ? va_arg(l, mode_t) : 0; va_end(l);
    return open_at(dir, name, flags, mode);
}
SHOW int vm_openat_2(int dir, const char *name, int flags) __asm__("__openat_2");
int vm_openat_2(int dir, const char *name, int flags) { return open_at(dir, name, flags, 0); }

SHOW int linkat(int from, const char *old, int dir, const char *name, int flags) {
    char to[PATH_MAX], file[PATH_MAX], folder[PATH_MAX], fd[40];   // PRoot writes whole paths into its links
    struct stat st, behind;
    int r = -1;
    (void) flags;
    if (real_stat(from, old, &st, AT_SYMLINK_NOFOLLOW)) return -1;
    if (S_ISDIR(st.st_mode) || !root) { errno = EPERM; return -1; }
    pthread_mutex_lock(&links);
    if (real_stat(dir, name, &behind, AT_SYMLINK_NOFOLLOW) == 0) { errno = EEXIST; goto end; }
    if (S_ISLNK(st.st_mode)) {
        if (!linked(from, old, to)) {   // another name for a symbolic link: a second one that says the same
            if (real_link(from, old, to) > 0) r = (int) syscall(SYS_symlinkat, to, dir, name);
            goto end;
        }
        if (count(to, 1)) goto end;
    } else {
        snprintf(fd, sizeof fd, "/proc/self/fd/%d", from);
        if (real_link(AT_FDCWD, fd, folder) < 0) goto end;
        int i = 0;
        do if (snprintf(to, sizeof to, "%s/" HIDDEN "%s%04d", folder, old, ++i) >= PATH_MAX - 16 || i > 999) { errno = ENAMETOOLONG; goto end; }
        while (real_stat(AT_FDCWD, to, &st, AT_SYMLINK_NOFOLLOW) == 0);
        snprintf(file, sizeof file, "%s.0002", to);
        // The file and a link to its new place change places in one step, so the old name always works.
        if (real_symlink(file, to)) goto end;
        if (real_symlink(to, file) || syscall(SYS_renameat2, from, old, AT_FDCWD, file, 2 /* RENAME_EXCHANGE */)) { int e = errno; real_unlink(file); real_unlink(to); errno = e; goto end; }
    }
    r = (int) syscall(SYS_symlinkat, to, dir, name);
    if (r) { int e = errno; count(to, -1); errno = e; }
end:
    pthread_mutex_unlock(&links);
    return r;
}

SHOW int unlinkat(int dir, const char *name, int flags) {
    char to[PATH_MAX];
    if (flags & AT_REMOVEDIR) return (int) IN_FOLDER(dir, syscall(SYS_unlinkat, dir, name, flags));
    pthread_mutex_lock(&links);
    int link = linked(dir, name, to), r = (int) IN_FOLDER(dir, syscall(SYS_unlinkat, dir, name, flags));
    if (link && r == 0) count(to, -1);
    pthread_mutex_unlock(&links);
    return r;
}

SHOW int renameat(int from, const char *old, int dir, const char *name) {
    char to[PATH_MAX], mine[PATH_MAX];
    int r = 0;
    pthread_mutex_lock(&links);
    int link = linked(dir, name, to);
    // Two names of one file: Linux then does nothing at all.
    if (!link || !linked(from, old, mine) || strcmp(to, mine)) {
        r = (int) IN_FOLDER(dir, IN_FOLDER(from, syscall(SYS_renameat, from, old, dir, name)));
        if (link && r == 0) count(to, -1);
    }
    pthread_mutex_unlock(&links);
    return r;
}

SHOW int utimensat(int dir, const char *name, const struct timespec *t, int flags) {
    char to[PATH_MAX];
    if (name && (flags & AT_SYMLINK_NOFOLLOW)) {
        pthread_mutex_lock(&links);
        int link = linked(dir, name, to), r = link ? (int) syscall(SYS_utimensat, AT_FDCWD, to, t, 0) : 0;
        pthread_mutex_unlock(&links);
        if (link) return r;
    }
    return (int) syscall(SYS_utimensat, dir, name, t, flags);
}

/** Links made by programs under PRoot can hold the folder's name in Android. */
static ssize_t read_link(int dir, const char *name, char *b, size_t size) {
    ssize_t n = syscall(SYS_readlinkat, dir, name, b, size);
    if (root && n > (ssize_t) rootlen && !memcmp(b, root, rootlen) && b[rootlen] == '/') { n -= (ssize_t) rootlen; memmove(b, b + rootlen, (size_t) n); }
    return n;
}
SHOW ssize_t readlinkat(int dir, const char *name, char *b, size_t size) { return read_link(dir, name, b, size); }
SHOW ssize_t vm_readlinkat_chk(int dir, const char *name, char *b, size_t size, size_t all) __asm__("__readlinkat_chk");
ssize_t vm_readlinkat_chk(int dir, const char *name, char *b, size_t size, size_t all) { return read_link(dir, name, b, size < all ? size : all); }

SHOW struct dirent *readdir(DIR *d) {
    static struct dirent *(*next)(DIR *);
    char to[PATH_MAX];
    if (!next) next = (struct dirent *(*)(DIR *)) dlsym(RTLD_NEXT, "readdir");
    struct dirent *e;
    while ((e = next(d)) && root && !strncmp(e->d_name, HIDDEN, 5)) { }
    if (e && root && e->d_type == DT_LNK) {
        int was = errno;
        pthread_mutex_lock(&links);
        if (linked(dirfd(d), e->d_name, to)) e->d_type = DT_REG;
        pthread_mutex_unlock(&links);
        errno = was;
    }
    return e;
}

// ---- A safe test and the phone ----

typedef int (*Connect)(int, const struct sockaddr *, socklen_t);
static Connect real_connect(void) { static Connect next; if (!next) next = (Connect) dlsym(RTLD_NEXT, "connect"); return next; }

/** Whether an address is the phone itself. A packet to one of its own addresses would also come from there, so the kernel tells without sending anything. */
static int phone(const struct sockaddr *a, socklen_t n) {
    struct sockaddr_in v4;
    struct sockaddr_storage me;
    socklen_t size = sizeof me;
    int e = errno, own = 0;
    if (!apart || !a || (a->sa_family != AF_INET && a->sa_family != AF_INET6)) return 0;
    if (a->sa_family == AF_INET6) {
        const struct sockaddr_in6 *six = (const struct sockaddr_in6 *) a;
        if (n < sizeof *six) return 0;
        if (IN6_IS_ADDR_LOOPBACK(&six->sin6_addr) || IN6_IS_ADDR_UNSPECIFIED(&six->sin6_addr) || IN6_IS_ADDR_MULTICAST(&six->sin6_addr)) return 1;
        if (IN6_IS_ADDR_V4MAPPED(&six->sin6_addr) || IN6_IS_ADDR_V4COMPAT(&six->sin6_addr)) {
            memset(&v4, 0, sizeof v4);
            v4.sin_family = AF_INET;
            v4.sin_port = six->sin6_port;
            memcpy(&v4.sin_addr, six->sin6_addr.s6_addr + 12, 4);
            return phone((struct sockaddr *) &v4, sizeof v4);
        }
    } else {
        const struct sockaddr_in *four = (const struct sockaddr_in *) a;
        if (n < sizeof *four) return 0;
        unsigned to = ntohl(four->sin_addr.s_addr);
        if (to >> 28 >= 14) return 1;   // to a whole group, which programs on the phone can belong to
        if (to >> 24 == 127 || to >> 24 == 0) return !(to == INADDR_LOOPBACK && ntohs(four->sin_port) == apart);
    }
    int s = socket(a->sa_family, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (s >= 0 && !real_connect()(s, a, n) && !getsockname(s, (struct sockaddr *) &me, &size))
        own = a->sa_family == AF_INET ? ((struct sockaddr_in *) &me)->sin_addr.s_addr == ((const struct sockaddr_in *) a)->sin_addr.s_addr
                : !memcmp(&((struct sockaddr_in6 *) &me)->sin6_addr, &((const struct sockaddr_in6 *) a)->sin6_addr, 16);
    if (s >= 0) close(s);
    errno = e;
    return own;
}

SHOW int connect(int fd, const struct sockaddr *a, socklen_t n) {
    if (phone(a, n)) { errno = ECONNREFUSED; return -1; }
    return real_connect()(fd, a, n);
}

SHOW ssize_t sendto(int fd, const void *data, size_t size, int flags, const struct sockaddr *a, socklen_t n) {
    static ssize_t (*next)(int, const void *, size_t, int, const struct sockaddr *, socklen_t);
    if (!next) next = (ssize_t (*)(int, const void *, size_t, int, const struct sockaddr *, socklen_t)) dlsym(RTLD_NEXT, "sendto");
    if (phone(a, n)) { errno = ECONNREFUSED; return -1; }
    return next(fd, data, size, flags, a, n);
}

// ---- Name servers ----

static const char *config(const char *path) { size_t n = dns && path ? strlen(path) : 0; return n > 16 && !strcmp(path + n - 16, "/etc/resolv.conf") ? dns : path; }

SHOW FILE *fopen(const char *path, const char *mode) {
    static FILE *(*next)(const char *, const char *);
    if (!next) next = (FILE *(*)(const char *, const char *)) dlsym(RTLD_NEXT, "fopen");
    return next(config(path), mode);
}

SHOW int stat(const char *path, struct stat *st) { return real_stat(AT_FDCWD, config(path), st, 0); }
