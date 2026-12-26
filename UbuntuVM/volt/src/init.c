// The first program of Volt. It starts the system, keeps it running and switches it off.
// It lives in the initrd, not on the user's disk, so nothing the user changes can stop the machine from starting.
//
// Start: drivers -> read-only base (squashfs) -> the user's disk (ext4) -> both laid over each other -> shell. Whatever the
// shell does not need happens at the same time (network) or after the prompt has appeared (compressed memory, services).
// Afterwards it waits for: ended programs, the app (virtio port vm.control), commands (/run/volt/ctl), new devices, the power key.
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/fs.h>
#include <linux/input.h>
#include <linux/loop.h>
#include <linux/netlink.h>
#include <linux/rtc.h>
#include <net/if.h>
#include <net/route.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/resource.h>
#include <sys/signalfd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/swap.h>
#include <sys/syscall.h>
#include <sys/sysinfo.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#define MINT "\033[38;2;44;246;179m"
#define DARK "\033[38;2;18;74;58m"
#define GREY "\033[38;2;139;152;160m"
#define PALE "\033[38;2;226;232;235m"
#define WARN "\033[38;2;255;180;84m"
#define OFF "\033[0m"
#define PATH "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
#ifdef __aarch64__
#define LOADER "ld-musl-aarch64.so.1"
#else
#define LOADER "ld-musl-x86_64.so.1"
#endif
#define EXT4_IOC_RESIZE _IOW('f', 16, uint64_t)

static int con = -1, ctl = -1, state = -1, cols = 80, rows = 24, share, fresh, quick, kept, odd, lit;
static char host[65] = "volt", zone[64], proxy[160], dns[64], ssh[8], address[16];
static char note[4096];         // what happened when, for "volt boot"
static struct utsname un;

// ---------------------------------------------------------------- small helpers

static int64_t ms(void) { struct timespec t; clock_gettime(CLOCK_BOOTTIME, &t); return t.tv_sec * 1000LL + t.tv_nsec / 1000000; }

static void step(const char *f, ...) {
    size_t n = strlen(note);
    if (n > sizeof note - 160) return;
    int64_t t = ms();
    n += (size_t) snprintf(note + n, 32, "%5lld.%03lld  ", (long long) t / 1000, (long long) t % 1000);
    va_list a; va_start(a, f); n += (size_t) vsnprintf(note + n, 120, f, a); va_end(a);
    if (n < sizeof note - 1) strcpy(note + n, "\n");
}

static int put(const char *file, const char *f, ...) {   // writes a small file; for /proc and /sys as well
    char b[2048];
    va_list a; va_start(a, f); int n = vsnprintf(b, sizeof b, f, a); va_end(a);
    int fd = open(file, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return -1;
    int r = write(fd, b, (size_t) n) == n ? 0 : -1;
    close(fd);
    return r;
}

static int get(const char *file, char *b, size_t n) {   // the first line of a small file
    int fd = open(file, O_RDONLY | O_CLOEXEC);
    ssize_t r = fd < 0 ? -1 : read(fd, b, n - 1);
    if (fd >= 0) close(fd);
    b[r > 0 ? r : 0] = 0;
    b[strcspn(b, "\n")] = 0;
    return r > 0 ? 0 : -1;
}

static void put_all(const char *file, const char *text) {   // the whole file or nothing: written beside it first
    char n[100];
    snprintf(n, sizeof n, "%s.new", file);
    int f = open(n, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    size_t l = strlen(text);
    if (f < 0) return;
    int ok = write(f, text, l) == (ssize_t) l && fsync(f) == 0;
    close(f);
    if (ok) rename(n, file); else unlink(n);
}

static void out(const char *f, ...) {
    char b[4096];
    va_list a; va_start(a, f); int n = vsnprintf(b, sizeof b, f, a); va_end(a);
    if (n > (int) sizeof b - 1) n = sizeof b - 1;
    for (char *p = b; con >= 0 && n > 0; ) { ssize_t w = write(con, p, (size_t) n); if (w <= 0) break; p += w; n -= (int) w; }
}

static pid_t child(void) {   // a helper process that behaves like any other program
    pid_t p = fork();
    if (p == 0) { sigset_t s; sigemptyset(&s); sigprocmask(SIG_SETMASK, &s, NULL); signal(SIGPIPE, SIG_DFL); }
    return p;
}

static int ended(pid_t p) { int s; while (waitpid(p, &s, 0) < 0) if (errno != EINTR) return -1; return WIFEXITED(s) ? WEXITSTATUS(s) : 128 + WTERMSIG(s); }

static pid_t quiet(const char *root, const char *cmd) {   // starts a shell command without a screen; root: "" for the running system
    pid_t p = child();
    if (p) return p;
    int n = open("/dev/null", O_RDWR);
    dup2(n, 0); dup2(n, 1); dup2(n, 2);
    if (*root && (chroot(root) || chdir("/"))) _exit(127);
    setenv("PATH", PATH, 1);
    execl("/bin/busybox", "sh", "-c", cmd, NULL);
    _exit(127);
}

static int run(const char *cmd) { return ended(quiet("", cmd)); }

static void word(char *to, size_t n, const char *from) { snprintf(to, n, "%.*s", (int) strcspn(from, " \t\n"), from); }

// ---------------------------------------------------------------- the screen while it starts

static const char *bolt[] = {
    "       \u2597\u259f\u258c  ", "      \u2597\u2588\u2588   ", "     \u2597\u2588\u2588\u258c   ", "   \u2597\u2588\u2588\u2588\u2588\u2588\u2588\u2588\u259b\u2598",
    "  \u259d\u2580\u2580\u2580\u2588\u2588\u2588\u259b\u2598 ", "     \u2590\u2588\u2588\u2598   ", "     \u259f\u259b\u2598    ", "     \u2598      "};

static void glow(int n) {   // the bolt fills with light as the start gets on
    char b[1024] = "";
    if (n > 8) n = 8;
    for (; lit < n; lit++) sprintf(b + strlen(b), "\033[%d;1H%s%s", lit + 2, MINT, bolt[lit]);
    if (*b) out("%s", b);
}

static void status(const char *f, ...) {
    char b[160];
    va_list a; va_start(a, f); vsnprintf(b, sizeof b, f, a); va_end(a);
    out("\033[11;3H%s%.*s\033[K", GREY, cols - 4 > 0 ? cols - 4 : 20, b);
}

static void screen(void) {
    out(OFF "\033[?25l\033[r\033[H\033[2J\033[3J" DARK);
    for (int i = 0; i < 8; i++) out("\033[%d;1H%s", i + 2, bolt[i]);
    out("\033[4;18H" OFF PALE "\033[1mV O L T" OFF);
    lit = 0;
}

static void facts(void) {   // beside the bolt, once everything is there
    struct sysinfo s; sysinfo(&s);
    char l[5][120];
    char v[24] = "";
    get("/etc/volt/release", v, sizeof v);
    un.release[strcspn(un.release, "-")] = 0;
    int64_t t = ms();
    snprintf(l[0], 120, "Volt %s", v);
    snprintf(l[1], 120, "own kernel %s", un.release);
    long cpu = sysconf(_SC_NPROCESSORS_ONLN);
    snprintf(l[2], 120, "%ld processor%s, %lu MB", cpu, cpu == 1 ? "" : "s", s.totalram * s.mem_unit >> 20);
    snprintf(l[3], 120, "ready after %lld.%lld seconds", (long long) t / 1000, (long long) t % 1000 / 100);
    struct statvfs d;
    if (kept && statvfs("/", &d) == 0) snprintf(l[4], 120, "%.1f GB of disk free", (double) d.f_bavail * d.f_frsize / 1e9);
    else snprintf(l[4], 120, odd ? "the disk is not from Volt" : "no disk: nothing is kept");
    for (int i = 0; i < 5; i++) out("\033[%d;17H%s%.*s\033[K", i + 3, i == 0 ? "\033[1m" PALE : i == 4 && !kept ? OFF WARN : OFF GREY, cols - 17, l[i]);
}

// ---------------------------------------------------------------- drivers

static void driver(const char *name) {   // those that are needed before the base can be read
    char p[80];
    snprintf(p, sizeof p, "/m/%s.ko", name);
    int f = open(p, O_RDONLY | O_CLOEXEC);
    if (f < 0) return;
    if (syscall(SYS_finit_module, f, "", 0) && errno != EEXIST) step("driver %s: %s", name, strerror(errno));
    close(f);
    unlink(p);   // gives the memory back
}

static void drivers(const char *names) {
    char b[200], *s = b;
    snprintf(b, sizeof b, "%s", names);
    for (char *n; (n = strsep(&s, " ")); ) driver(n);
}

// ---------------------------------------------------------------- the base and the user's disk

static int base(void) {   // the read-only part of the system: a squashfs file in memory
    int c = open("/dev/loop-control", O_RDWR | O_CLOEXEC), n = c < 0 ? -1 : ioctl(c, LOOP_CTL_GET_FREE), f = open("/base.sqfs", O_RDONLY | O_CLOEXEC);
    char d[24];
    snprintf(d, sizeof d, "/dev/loop%d", n);
    int l = open(d, O_RDONLY | O_CLOEXEC);
    struct loop_config k = {.fd = (uint32_t) f, .block_size = 4096, .info = {.lo_flags = LO_FLAGS_READ_ONLY | LO_FLAGS_AUTOCLEAR}};
    int r = l < 0 || f < 0 || ioctl(l, LOOP_CONFIGURE, &k) || mount(d, "/base", "squashfs", MS_RDONLY | MS_NODEV, NULL) ? -1 : 0;
    if (r) step("base: %s", strerror(errno));
    if (c >= 0) close(c);
    if (l >= 0) close(l);
    if (f >= 0) close(f);
    unlink("/base.sqfs");
    return r;
}

static const char *disk = "/dev/vda";

enum { NONE, EMPTY, OURS, OTHER };

static int look(void) {   // what is on the disk
    static unsigned char b[65536];
    int f = open(disk, O_RDONLY | O_CLOEXEC);
    if (f < 0) return NONE;
    ssize_t n = pread(f, b, sizeof b, 0);
    close(f);
    if (n < (ssize_t) sizeof b) return NONE;
    if (b[1024 + 56] == 0x53 && b[1024 + 57] == 0xef) return OURS;
    for (size_t i = 0; i < sizeof b; i++) if (b[i]) return OTHER;
    return EMPTY;
}

static int busy(const char *text, const char *cmd) {   // runs a tool of the base while the user sees that something happens
    mount("/dev", "/base/dev", NULL, MS_BIND, NULL);
    mount("/proc", "/base/proc", NULL, MS_BIND, NULL);
    pid_t p = quiet("/base", cmd);
    int s, i = 0, w = cols > 60 ? 24 : 12;
    for (pid_t r; (r = waitpid(p, &s, WNOHANG)) == 0 || (r < 0 && errno == EINTR); i++) {
        if (i % 4 == 0) {
            char b[200] = "";
            int k = i / 4 % (w + 4);
            for (int c = 0; c < w; c++) strcat(b, c <= k && c > k - 4 ? "\u2501" : "\u2500");
            status("%s", text);
            out("\033[13;3H" MINT "%s\033[K", b);
        }
        usleep(25000);
    }
    umount2("/base/dev", MNT_DETACH); umount2("/base/proc", MNT_DETACH);
    out("\033[13;1H\033[K\033[11;1H\033[K");
    return WIFEXITED(s) ? WEXITSTATUS(s) : 128;
}

static int attach(void) {   // mounts the disk at /disk
    // noinit_itable: the disk is a sparse file that reads as zeros, writing those zeros would only fill the phone.
    return mount(disk, "/disk", "ext4", MS_NOATIME, "noinit_itable,commit=5");
}

static int open_disk(void) {
    int k = look();
    for (int i = 0; k == NONE && i < 20 && access("/sys/bus/virtio/drivers/virtio_blk", F_OK) == 0 && access("/sys/block/vda", F_OK) == 0; i++) { usleep(20000); k = look(); }
    if (k == NONE) return 0;
    if (k == OTHER) { step("disk: holds something else, left alone"); return -1; }
    if (k == EMPTY) {
        // The disk reads as zeros, so nothing has to be cleared first: this takes a moment, whatever its size.
        int r = busy("Preparing the disk, only this once", "exec mke2fs -q -F -t ext4 -L volt -m 0 -J size=16 -E assume_storage_prezeroed=1,nodiscard /dev/vda");
        step("disk formatted (%d)", r);
        if (r) return -1;
    }
    if (attach() == 0) return 1;
    step("disk: %s, checking it", strerror(errno));
    step("disk checked (%d)", busy("Repairing the disk", "exec e2fsck -f -y /dev/vda"));
    return attach() == 0 ? 1 : -1;
}

static void old(const char *what) {   // sets a folder of the disk aside; it is deleted later, without making anyone wait
    char to[80];
    snprintf(to, sizeof to, "/disk/old/%lld-%d", (long long) time(NULL), (int) ms());
    mkdir("/disk/old", 0700);
    if (rename(what, to) && errno != ENOENT) step("%s: %s", what, strerror(errno));
}

static int root(void) {   // lays the user's changes over the base and makes the result the file system everyone sees
    const char *up = "/disk/system/upper", *work = "/disk/system/work";
    int d = open_disk();
    kept = d == 1; odd = d < 0;
    if (!kept) mount("volt", "/disk", "tmpfs", MS_NOATIME, "size=75%,mode=755");   // works all the same, until it is switched off
    mkdir("/disk/system", 0755);
    if (access("/disk/system/fresh", F_OK) == 0) { fresh = 1; unlink("/disk/system/fresh"); }
    if (fresh) { old(up); old(work); step("started fresh"); }
    mkdir(up, 0755); mkdir(work, 0755); mkdir("/disk/home", 0755);
    if (mkdir("/disk/root", 0700) == 0) step("first start");
    char o[200];
    snprintf(o, sizeof o, "lowerdir=/base,upperdir=%s,workdir=%s,redirect_dir=on", up, work);
    if (mount("volt", "/new", "overlay", MS_NOATIME, o)) {
        step("overlay: %s", strerror(errno));
        old(work); mkdir(work, 0755);   // left behind by a crash in the wrong moment; it holds nothing of the user
        if (mount("volt", "/new", "overlay", MS_NOATIME, o)) { step("overlay again: %s", strerror(errno)); return -1; }
    }
    mkdir("/run/volt/base", 0755);   // the untouched base stays in reach, to put something back
    mount("/base", "/run/volt/base", NULL, MS_MOVE, NULL);
    static const char *move[] = {"/dev", "/proc", "/sys", "/run", "/disk"};
    char to[40];
    for (int i = 0; i < 5; i++) { snprintf(to, sizeof to, "/new%s", move[i]); mkdir(to, 0755); if (mount(move[i], to, NULL, MS_MOVE, NULL)) step("%s: %s", to, strerror(errno)); }
    mount("/new/disk/home", "/new/home", NULL, MS_BIND, NULL);
    mount("/new/disk/root", "/new/root", NULL, MS_BIND, NULL);
    mount("tmp", "/new/tmp", "tmpfs", MS_NOSUID | MS_NODEV | MS_NOATIME, "mode=1777,size=50%");
    if (chdir("/new") || mount("/new", "/", NULL, MS_MOVE, NULL) || chroot(".") || chdir("/")) return -1;
    return 0;
}

// The app was updated and brought a newer base. Its files are in place at once, but the list of installed packages, which is on
// the disk as soon as the user has installed anything, still describes the old ones. So: what the user never touched gets its
// new entry, what the user upgraded or added keeps the own one. The list that came with the last base shows which is which.
#define LIST "/lib/apk/db/installed"

static char *whole(const char *file) {
    int f = open(file, O_RDONLY | O_CLOEXEC);
    struct stat t;
    char *b = f >= 0 && fstat(f, &t) == 0 ? calloc(1, (size_t) t.st_size + 3) : NULL;   // begins with a line break, so that every name has one before it
    if (b) { *b = '\n'; for (size_t n = 0; n < (size_t) t.st_size; ) { ssize_t r = read(f, b + 1 + n, (size_t) t.st_size - n); if (r <= 0) break; n += (size_t) r; } }
    if (f >= 0) close(f);
    return b;
}

static char *block(char *list, const char *name, size_t n) {   // the entry of a package, from its first letter
    for (char *p = list; (p = strstr(p, "\nP:")); p++) if (!strncmp(p + 3, name, n) && p[3 + n] == '\n') { while (p > list && p[-1] != '\n') p--; return p == list ? p + 1 : p; }
    return NULL;
}

static size_t extent(const char *b) { const char *e = strstr(b, "\n\n"); return e ? (size_t) (e - b) + 2 : strlen(b); }

static size_t version(const char *b, const char **v) { const char *p = strstr(b, "\nV:"); *v = p ? p + 3 : ""; return strcspn(*v, "\n"); }

static void renew(void) {
    char *new = whole("/run/volt/base" LIST), *old = whole("/disk/system/base-list");
    if (!new || !kept) return;
    if (old && strcmp(old, new) && access("/disk/system/upper" LIST, F_OK) == 0) {
        char *mine = whole(LIST);
        FILE *f = fopen(LIST ".new", "w"), *w = fopen("/etc/apk/world", "a");
        for (char *b = mine ? mine + 1 : NULL, *e; b && *b; b = e) {
            e = b + extent(b);
            const char *p = strstr(b, "\nP:"), *v, *ov;
            if (!p || p > e) break;
            size_t n = strcspn(p + 3, "\n"), l = version(b, &v);
            char *o = block(old, p + 3, n), *x = block(new, p + 3, n);
            if (o && x && version(o, &ov) == l && !strncmp(v, ov, l)) fwrite(x, 1, extent(x), f); else fwrite(b, 1, (size_t) (e - b), f);
        }
        for (char *b = new + 1, *e; *b; b = e) {   // what the old base did not have at all
            e = b + extent(b);
            char *p = strstr(b, "\nP:");
            if (!p || p > e) break;
            size_t n = strcspn(p + 3, "\n");
            if (block(old, p + 3, n) || (mine && block(mine, p + 3, n))) continue;
            fwrite(b, 1, extent(b), f);
            if (w) fprintf(w, "%.*s\n", (int) n, p + 3);
        }
        if (w) fclose(w);
        char *more = whole("/run/volt/base/lib/apk/db/triggers"), *have = whole("/lib/apk/db/triggers");
        if ((w = fopen("/lib/apk/db/triggers", "a"))) {
            for (char *l; (l = strsep(&more, "\n")); ) if (*l && !strstr(have ? have : "", l)) fprintf(w, "%s\n", l);
            fclose(w);
        }
        if (f && !ferror(f) && fclose(f) == 0) rename(LIST ".new", LIST);
        step("the base is newer than the disk");
    }
    if (!old || strcmp(old, new)) put_all("/disk/system/base-list", new + 1);
}

// ---------------------------------------------------------------- network

static int face(char *name) {   // the first real network card
    struct if_nameindex *l = if_nameindex();
    int ok = 0;
    for (struct if_nameindex *i = l; i && i->if_index && !ok; i++) if (!strncmp(i->if_name, "eth", 3) || !strncmp(i->if_name, "en", 2)) { snprintf(name, IFNAMSIZ, "%s", i->if_name); ok = 1; }
    if (l) if_freenameindex(l);
    return ok;
}

static int answers(const char *server) {   // does this name server answer within a moment?
    static const unsigned char q[] = "\x56\x4d\x01\x00\x00\x01\x00\x00\x00\x00\x00\x00\x06" "alpine" "\x05" "linux" "\x03" "org\x00\x00\x01\x00\x01";
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons(53)};
    if (!inet_aton(server, &a.sin_addr)) return 0;
    int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0), ok = 0;
    connect(s, (struct sockaddr *) &a, sizeof a);
    for (int i = 0; i < 3 && !ok; i++) {
        struct pollfd p = {.fd = s, .events = POLLIN};
        char b[512];
        if (send(s, q, sizeof q - 1, 0) > 0 && poll(&p, 1, 1500) > 0) ok = recv(s, b, sizeof b, 0) > 12;
        if (!ok) usleep(200000);
    }
    close(s);
    return ok;
}

static void servers(const char *list) {
    char b[400] = "", l[128], *s = l;
    snprintf(l, sizeof l, "%s", list);
    for (char *n; (n = strsep(&s, ", ")); ) if (*n) snprintf(b + strlen(b), sizeof b - strlen(b), "nameserver %s\n", n);
    // Through the open folder: the network starts while the file systems still move to their final places.
    int f = openat(state, "resolv.new", O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (f < 0) return;
    if (write(f, b, strlen(b)) > 0) renameat(state, "resolv.new", state, "resolv.conf");
    close(f);
}

// The phone's own name server comes first: it knows the names of the user's network. Not every engine can hand names on to it.
// Until that is clear all are asked at once, so that names work from the first moment.
#define PHONE_DNS "10.0.2.3"
#define PUBLIC_DNS "1.1.1.1 8.8.8.8"
static void names(void) { if (!*dns) servers(answers(PHONE_DNS) ? PHONE_DNS : PUBLIC_DNS); }

// QEMU's network is always the same, so asking for an address (DHCP) would only cost time. Runs beside the start of the rest.
static void network(void) {
    drivers("failover net_failover virtio_net af_packet");
    struct ifreq r = {0};
    int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    strcpy(r.ifr_name, "lo"); r.ifr_flags = IFF_UP | IFF_RUNNING; ioctl(s, SIOCSIFFLAGS, &r);
    for (int i = 0; !face(r.ifr_name); i++) { if (i == 25) _exit(1); usleep(20000); }
    struct sockaddr_in *a = (struct sockaddr_in *) &r.ifr_addr;
    a->sin_family = AF_INET;
    inet_aton("10.0.2.15", &a->sin_addr); ioctl(s, SIOCSIFADDR, &r);
    inet_aton("255.255.255.0", &a->sin_addr); ioctl(s, SIOCSIFNETMASK, &r);
    r.ifr_flags = IFF_UP | IFF_RUNNING; ioctl(s, SIOCSIFFLAGS, &r);
    struct rtentry g = {.rt_flags = RTF_UP | RTF_GATEWAY};
    ((struct sockaddr_in *) &g.rt_dst)->sin_family = ((struct sockaddr_in *) &g.rt_genmask)->sin_family = AF_INET;
    ((struct sockaddr_in *) &g.rt_gateway)->sin_family = AF_INET;
    inet_aton("10.0.2.2", &((struct sockaddr_in *) &g.rt_gateway)->sin_addr);
    int e = ioctl(s, SIOCADDRT, &g) && errno != EEXIST;
    close(s);
    _exit(e ? 2 : 0);
}

// ---------------------------------------------------------------- services: /etc/volt/services, one line each: name on|off command

struct service { char name[32], cmd[400]; int on, once, fails; pid_t pid; int64_t since, next; } sv[48];
static int svs;

static void table(void) {   // the state of every service, for "volt"
    char b[sizeof sv / 2] = "";
    for (int i = 0; i < svs; i++) {
        struct service *v = &sv[i];
        snprintf(b + strlen(b), sizeof b - strlen(b), "%s\t%s\t%s\t%d\t%lld\t%d\t%s\n", v->name, v->on ? "on" : "off",
                 v->pid ? "runs" : v->on || v->once ? "waits" : v->fails ? "failed" : "stopped", v->pid, (long long) v->since / 1000, v->fails, v->cmd);
    }
    int f = open("/run/volt/services.new", O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (f >= 0) { if (write(f, b, strlen(b)) >= 0) rename("/run/volt/services.new", "/run/volt/services"); close(f); }
}

static void start(struct service *v) {
    char log[80];
    mkdir("/var/log/volt", 0755);
    snprintf(log, sizeof log, "/var/log/volt/%s.log", v->name);
    struct stat t;
    if (stat(log, &t) == 0 && t.st_size > 262144) { char o[90]; snprintf(o, sizeof o, "%s.1", log); rename(log, o); }
    pid_t p = child();
    if (p == 0) {
        setsid();
        int f = open(log, O_WRONLY | O_CREAT | O_APPEND, 0640), n = open("/dev/null", O_RDWR);
        dup2(n, 0); dup2(f < 0 ? n : f, 1); dup2(f < 0 ? n : f, 2);
        if (chdir("/root")) { }
        // The settings of the machine (proxy, time zone) reach services the same way as shells.
        char c[600];
        snprintf(c, sizeof c, ". /run/volt/env; exec %s", v->cmd);
        execl("/bin/sh", "sh", "-c", c, NULL);
        _exit(127);
    }
    v->pid = p < 0 ? 0 : p; v->since = ms(); v->next = 0; v->once = 0;
}

static struct service *service(const char *name) { for (int i = 0; i < svs; i++) if (!strcmp(sv[i].name, name)) return &sv[i]; return NULL; }

static void services(void) {   // reads the list again; what runs and has not changed keeps running
    static char b[32768];
    int f = open("/etc/volt/services", O_RDONLY | O_CLOEXEC);
    ssize_t n = f < 0 ? 0 : read(f, b, sizeof b - 1);
    if (f >= 0) close(f);
    b[n > 0 ? n : 0] = 0;
    char seen[48] = {0}, *s = b;
    for (char *l; (l = strsep(&s, "\n")); ) {
        char name[32], on[8]; int at = 0;
        if (sscanf(l, " %31[A-Za-z0-9._-] %7s %n", name, on, &at) < 2 || !at || !l[at] || (strcmp(on, "on") && strcmp(on, "off"))) continue;
        struct service *v = service(name);
        if (!v) { if (svs == 48) break; v = &sv[svs++]; memset(v, 0, sizeof *v); strcpy(v->name, name); }
        seen[v - sv] = 1;
        if (strcmp(v->cmd, l + at) && v->pid) { kill(-v->pid, SIGTERM); v->next = ms() + 300; }
        snprintf(v->cmd, sizeof v->cmd, "%s", l + at);
        int was = v->on;
        v->on = !strcmp(on, "on");
        if (v->on && !was) { v->fails = 0; if (!v->pid) v->next = ms(); }
        if (!v->on && was && v->pid) kill(-v->pid, SIGTERM);
    }
    for (int i = 0; i < svs; i++) if (!seen[i]) { if (sv[i].pid) kill(-sv[i].pid, SIGTERM); sv[i].on = 0; if (!sv[i].pid) { sv[i] = sv[--svs]; seen[i] = seen[svs]; i--; } }
    table();
}

static int64_t due(void) {   // starts what has to start and says when to look again
    int64_t t = ms(), first = -1;
    int any = 0;
    for (int i = 0; i < svs; i++) {
        struct service *v = &sv[i];
        if (v->pid || !(v->on || v->once)) continue;
        if (v->next <= t) { start(v); any = 1; } else if (first < 0 || v->next < first) first = v->next;
    }
    if (any) table();
    return first;
}

static void gone(pid_t p, int s) {   // a service has ended
    for (int i = 0; i < svs; i++) if (sv[i].pid == p) {
        struct service *v = &sv[i];
        int64_t t = ms();
        v->fails = t - v->since > 60000 ? 1 : v->fails + 1;
        if (!v->on) v->fails = WIFSIGNALED(s) || WEXITSTATUS(s) == 0 ? 0 : 1;
        // Something that ends at once is tried again later and later, so that it cannot keep the phone busy.
        if (v->on && v->next < t) v->next = t + (v->fails < 2 ? 1000 : v->fails > 7 ? 60000 : 500LL << v->fails);
        kill(-v->pid, SIGTERM);   // what it left behind
        v->pid = 0; v->since = t;
        table();
        return;
    }
}

// ---------------------------------------------------------------- the user's shell

static pid_t shell;
static int64_t shell_since;

static void window(int c, int r) {
    if (c < 1 || r < 1 || c > 1000 || r > 1000) return;
    cols = c; rows = r;
    struct winsize w = {.ws_col = (unsigned short) c, .ws_row = (unsigned short) r};
    if (con >= 0) ioctl(con, TIOCSWINSZ, &w);   // the kernel tells the program in front
}

static void sane(void) {   // whatever a program left behind
    struct termios t;
    if (tcgetattr(con, &t)) return;
    t.c_iflag = ICRNL | IXON | IUTF8 | IMAXBEL;
    t.c_oflag = OPOST | ONLCR;
    t.c_lflag = ISIG | ICANON | ECHO | ECHOE | ECHOK | ECHOCTL | ECHOKE | IEXTEN;
    t.c_cc[VINTR] = 3; t.c_cc[VQUIT] = 28; t.c_cc[VERASE] = 127; t.c_cc[VKILL] = 21; t.c_cc[VEOF] = 4; t.c_cc[VSTART] = 17; t.c_cc[VSTOP] = 19;
    t.c_cc[VSUSP] = 26; t.c_cc[VREPRINT] = 18; t.c_cc[VWERASE] = 23; t.c_cc[VLNEXT] = 22; t.c_cc[VMIN] = 1; t.c_cc[VTIME] = 0;
    tcsetattr(con, TCSANOW, &t);
}

static void login(int again) {
    shell = child();
    shell_since = ms();
    if (shell) return;
    setsid();
    int f = open("/dev/hvc0", O_RDWR);
    if (f < 0) f = open("/dev/console", O_RDWR);
    ioctl(f, TIOCSCTTY, 1);
    dup2(f, 0); dup2(f, 1); dup2(f, 2);
    if (f > 2) close(f);
    if (again) {   // the last shell was closed: ask, so that "exit" is not an endless loop
        struct termios t, o;
        tcgetattr(0, &o); t = o; t.c_lflag &= ~(tcflag_t) (ICANON | ECHO); tcsetattr(0, TCSANOW, &t);
        out("\r\n" GREY "  The shell has ended. " OFF "Enter" GREY " opens a new one, " OFF "P" GREY " switches Volt off." OFF "\r\n");
        for (char c = 0; read(0, &c, 1) == 1 && c != '\r' && c != '\n' && c != ' '; ) if (c == 'p' || c == 'P') { put("/run/volt/ctl", "poweroff\n"); pause(); }
        tcsetattr(0, TCSANOW, &o);
    }
    clearenv();
    setenv("HOME", "/root", 1); setenv("USER", "root", 1); setenv("LOGNAME", "root", 1); setenv("SHELL", "/bin/bash", 1);
    setenv("TERM", "xterm-256color", 1); setenv("COLORTERM", "truecolor", 1); setenv("LANG", "C.UTF-8", 1); setenv("PATH", PATH, 1);
    if (!again) setenv("VOLT_FIRST", "1", 1);
    if (chdir("/root") && chdir("/")) { }
    execl("/bin/bash", "-bash", NULL);
    execl("/bin/sh", "-sh", NULL);
    // Something essential was deleted. The untouched base still has it, and from there it can be put back.
    out("\r\n" WARN "  The system on the disk is damaged." OFF GREY " This is a rescue shell. " OFF "volt fresh" GREY "\r\n  puts the system back and keeps your files." OFF "\r\n\r\n");
    setenv("PATH", PATH ":/run/volt/base/usr/bin:/run/volt/base/bin:/run/volt/base/sbin", 1);
    execl("/run/volt/base/lib/" LOADER, LOADER, "--library-path", "/run/volt/base/lib:/run/volt/base/usr/lib", "/run/volt/base/bin/bash", "--norc", "--noprofile", "-i", NULL);
    sleep(10);
    _exit(1);
}

// ---------------------------------------------------------------- the app

static char unsent[400];

static void flush(void) {
    ssize_t n = *unsent && ctl >= 0 ? write(ctl, unsent, strlen(unsent)) : 0;
    if (n > 0) memmove(unsent, unsent + n, strlen(unsent + n) + 1);
}

static void tell(const char *f, ...) {   // what cannot be sent yet waits until the app listens
    size_t l = strlen(unsent);
    va_list a; va_start(a, f); vsnprintf(unsent + l, sizeof unsent - l, f, a); va_end(a);
    flush();
}

static void channel(void) {   // the port with the name vm.control
    DIR *d = opendir("/sys/class/virtio-ports");
    for (struct dirent *e; d && ctl < 0 && (e = readdir(d)); ) {
        char p[300], n[64];
        snprintf(p, sizeof p, "/sys/class/virtio-ports/%s/name", e->d_name);
        if (*e->d_name == '.' || get(p, n, sizeof n) || strcmp(n, "vm.control")) continue;
        snprintf(p, sizeof p, "/dev/%s", e->d_name);
        ctl = open(p, O_RDWR | O_NONBLOCK | O_CLOEXEC);
    }
    if (d) closedir(d);
}

static void clock_to(int64_t t) {
    struct timespec n;
    clock_gettime(CLOCK_REALTIME, &n);
    if (t > 1700000000 && llabs(t - n.tv_sec) > 1) { n.tv_sec = t; n.tv_nsec = 0; clock_settime(CLOCK_REALTIME, &n); }
}

static void clock_check(void) {   // the machine stands still while the phone sleeps, its clock chip does not
    static int f = -1;
    struct rtc_time r;
    if (f < 0) f = open("/dev/rtc0", O_RDONLY | O_CLOEXEC);
    if (f < 0 || ioctl(f, RTC_RD_TIME, &r)) return;
    struct tm t = {.tm_sec = r.tm_sec, .tm_min = r.tm_min, .tm_hour = r.tm_hour, .tm_mday = r.tm_mday, .tm_mon = r.tm_mon, .tm_year = r.tm_year};
    clock_to(timegm(&t));
}

static int leave;   // 0, or how to go: RB_POWER_OFF or RB_AUTOBOOT

static void command(char *l, int app) {   // one line from the app or from /run/volt/ctl
    int a, b; long long t; char n[32]; struct service *v;
    l[strcspn(l, "\r\n")] = 0;
    if (sscanf(l, "size %d %d", &a, &b) == 2) window(a, b);
    else if (sscanf(l, "time %lld", &t) == 1) clock_to(t);
    else if (!strcmp(l, "poweroff")) leave = RB_POWER_OFF;
    else if (!strcmp(l, "reboot")) leave = RB_AUTOBOOT;
    else if (app) return;
    else if (!strcmp(l, "ready")) quick = 1;
    else if (!strcmp(l, "reload")) services();
    else if (!strcmp(l, "names")) { if (child() == 0) { names(); _exit(0); } }   // "volt network" asks for a new look
    else if (sscanf(l, "start %31s", n) == 1 && (v = service(n))) { v->once = !v->pid; v->next = 0; v->fails = 0; }
    else if (sscanf(l, "stop %31s", n) == 1 && (v = service(n))) { v->once = 0; if (v->on) { v->on = 0; } if (v->pid) kill(-v->pid, SIGTERM); table(); }
    else if (sscanf(l, "restart %31s", n) == 1 && (v = service(n))) { if (v->pid) { v->next = ms() + 300; kill(-v->pid, SIGTERM); if (!v->on) v->once = 1; } else { v->once = 1; v->next = 0; } }
}

static void lines(int f, int app) {
    static char b[2][1024];
    static size_t n[2];
    ssize_t r;
    while ((r = read(f, b[app] + n[app], sizeof b[0] - 1 - n[app])) > 0) {
        n[app] += (size_t) r;
        b[app][n[app]] = 0;
        char *s = b[app], *e;
        while ((e = strchr(s, '\n'))) { *e = 0; command(s, app); s = e + 1; }
        n[app] = strlen(s);
        if (n[app] >= sizeof b[0] - 1) n[app] = 0;
        memmove(b[app], s, n[app] + 1);
    }
}

// ---------------------------------------------------------------- devices that come and go

static void event(char *b, ssize_t n) {   // a message of the kernel: "add@/devices/..." and then NAME=value, each ended by a zero
    char *what = b, *alias = "", *sub = "", *name = "", *type = "", *dev = "";
    for (char *p = b + strlen(b) + 1; p < b + n; p += strlen(p) + 1) {
        if (!strncmp(p, "MODALIAS=", 9)) alias = p + 9;
        else if (!strncmp(p, "SUBSYSTEM=", 10)) sub = p + 10;
        else if (!strncmp(p, "INTERFACE=", 10)) name = p + 10;
        else if (!strncmp(p, "DEVTYPE=", 8)) type = p + 8;
        else if (!strncmp(p, "DEVNAME=", 8)) dev = p + 8;
    }
    int add = !strncmp(what, "add@", 4), del = !strncmp(what, "remove@", 7);
    if (!add && !del) return;
    if (add && *alias) { if (child() == 0) { execl("/sbin/modprobe", "modprobe", "-bq", alias, NULL); _exit(1); } }
    else if (add && !strcmp(sub, "net") && !strncmp(name, "eth", 3) && strcmp(name, "eth0")) {   // a plugged-in network adapter
        if (child() == 0) { execl("/sbin/udhcpc", "udhcpc", "-i", name, "-b", "-q", "-S", "-t", "8", NULL); _exit(1); }
    } else if (!strcmp(sub, "block") && !strncmp(dev, "sd", 2) && (!strcmp(type, "partition") || !strcmp(type, "disk"))) {   // a USB stick
        if (child() == 0) { setsid(); execl("/usr/lib/volt/stick", "stick", add ? "add" : "remove", dev, type, NULL); _exit(1); }
    }
}

// ---------------------------------------------------------------- what can wait until the prompt is there

static void zram(void) {   // memory that is not used is packed: worth as much again on a small machine
    struct sysinfo s; sysinfo(&s);
    long page = sysconf(_SC_PAGESIZE);
    uint64_t size = (uint64_t) s.totalram * s.mem_unit;
    if (size > 1ull << 30) size = 1ull << 30;
    if (put("/sys/block/zram0/disksize", "%llu", (unsigned long long) size)) return;
    int f = open("/dev/zram0", O_RDWR | O_CLOEXEC);
    char *b = calloc(1, (size_t) page);
    uint32_t h[3] = {1, (uint32_t) (size / (uint64_t) page - 1), 0};
    memcpy(b + 1024, h, sizeof h);
    memcpy(b + page - 10, "SWAPSPACE2", 10);
    if (f >= 0 && write(f, b, (size_t) page) == page) { close(f); swapon("/dev/zram0", SWAP_FLAG_PREFER | 100); }
    put("/proc/sys/vm/swappiness", "100"); put("/proc/sys/vm/page-cluster", "0");
}

static void later(void) {
    setpriority(PRIO_PROCESS, 0, 5);
    run("modprobe -a zram virtio-rng; modprobe -a button evdev; for a in /sys/bus/pci/devices/*/modalias; do [ -e ${a%modalias}driver ] || modprobe -bq $(cat $a); done");
    zram();
    if (kept) {   // the app may have made the disk bigger
        int f = open(disk, O_RDONLY | O_CLOEXEC), d = open("/disk", O_RDONLY | O_CLOEXEC);
        uint64_t bytes = 0;
        struct statvfs v;
        if (f >= 0 && ioctl(f, BLKGETSIZE64, &bytes) == 0 && fstatvfs(d, &v) == 0) {
            uint64_t want = bytes / v.f_frsize, have = 0;
            unsigned char sb[1024];
            if (pread(f, sb, sizeof sb, 1024) == sizeof sb) have = (uint64_t) sb[4] | (uint64_t) sb[5] << 8 | (uint64_t) sb[6] << 16 | (uint64_t) sb[7] << 24;
            if (have && want > have + 1024) ioctl(d, EXT4_IOC_RESIZE, &want);
        }
        close(f); close(d);
    }
    setpriority(PRIO_PROCESS, 0, 19);
    // After a hard stop a list of packages that had just come may be cut off, and apk would refuse to work with it.
    run("[ -e /disk/system/open ] && for f in /var/cache/apk/*.gz; do gzip -t $f || rm -f $f; done; : > /disk/system/open");
    run("[ -d /disk/old ] && rm -rf /disk/old; [ -f /etc/sysctl.conf ] && sysctl -qp; [ -x /etc/volt/start ] && . /run/volt/env && /etc/volt/start");
    _exit(0);
}

static void settings(void) {   // small files that programs look for; all in memory, so a full disk does no harm
    char z[80] = "", l[128];
    FILE *f = fopen("/usr/lib/volt/zones", "r");
    while (f && *zone && fgets(l, sizeof l, f)) { size_t n = strlen(zone); if (!strncmp(l, zone, n) && l[n] == ' ') { word(z, sizeof z, l + n + 1); break; } }
    if (f) fclose(f);
    if (!*z) strcpy(z, "UTC0");
    // The smallest zone file there is: no history, only the rule that counts now. A C library uses that rule from the last
    // change of the clocks on, so there has to be one, in 1901. The first half of the file is for programs of long ago.
    unsigned char h[44] = "TZif2", type[10] = {0, 0, 0, 0, 0, 0, 'U', 'T', 'C', 0}, change[9] = {255, 255, 255, 255, 128, 0, 0, 0, 0};
    int t = open("/run/volt/localtime", O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (t >= 0) {
        h[39] = 1; h[43] = 4;   // one type, four letters
        int bad = write(t, h, 44) < 0 || write(t, type, 10) < 0;
        h[35] = 1;              // one change
        if (!bad && write(t, h, 44) > 0 && write(t, change, 9) > 0 && write(t, type, 10) > 0) dprintf(t, "\n%s\n", z);
        close(t);
    }
    char e[700] = "";
    if (*zone) snprintf(e, sizeof e, "export VOLT_ZONE=%s\n", zone);
    if (*proxy) snprintf(e + strlen(e), sizeof e - strlen(e), "export http_proxy=%s https_proxy=%s ftp_proxy=%s HTTP_PROXY=%s HTTPS_PROXY=%s no_proxy=localhost,127.0.0.1,10.0.2.2\n", proxy, proxy, proxy, proxy, proxy);
    if (*ssh) snprintf(e + strlen(e), sizeof e - strlen(e), "export VOLT_SSH=%s\n", ssh);
    snprintf(e + strlen(e), sizeof e - strlen(e), "export VOLT_KEPT=%d VOLT_SHARE=%d\n", kept, share);
    put("/run/volt/env", "%s", e);
    char own[65];
    if (get("/etc/volt/name", own, sizeof own) == 0 && *own) snprintf(host, sizeof host, "%s", own);
    sethostname(host, strlen(host));
    put("/run/volt/hosts", "127.0.0.1\tlocalhost %s\n::1\tlocalhost\n10.0.2.2\tphone\n", host);
}

// ---------------------------------------------------------------- the end

static void finish(int how) {
    if (how == RB_POWER_OFF) tell("poweroff\n");
    // Out of whatever was on the screen.
    out("\033[?1049l\033[?1000l\033[?1002l\033[?1006l\033[?2004l\033[?25l" OFF "\r\n\r\n  " MINT "\u25cf" OFF " Volt is %s\u2026", how == RB_POWER_OFF ? "switching off" : "starting again");
    for (int i = 0; i < svs; i++) sv[i].on = sv[i].once = 0;
    kill(-1, SIGTERM); kill(-1, SIGHUP); kill(-1, SIGCONT);
    int64_t end = ms() + 3000;
    while (ms() < end) { pid_t p = waitpid(-1, NULL, WNOHANG); if (p < 0 && errno == ECHILD) break; if (p == 0) usleep(20000); }
    kill(-1, SIGKILL);
    for (end = ms() + 1000; ms() < end; ) { pid_t p = waitpid(-1, NULL, WNOHANG); if (p < 0 && errno == ECHILD) break; if (p == 0) usleep(10000); }
    if (chdir("/")) { }
    umount2("/sdcard", MNT_DETACH); umount2("/home", MNT_DETACH); umount2("/root", MNT_DETACH);
    sync();
    if (kept) {
        struct fstrim_range r = {.len = (uint64_t) -1, .minlen = 65536};
        int d = open("/disk", O_RDONLY | O_CLOEXEC);
        // Once a week: space that was freed in here is given back to the phone.
        struct stat t;
        if (stat("/disk/system/trimmed", &t) || time(NULL) - t.st_mtime > 7 * 86400) { if (ioctl(d, FITRIM, &r) == 0) put("/disk/system/trimmed", ""); }
        unlink("/disk/system/open");
        mount(NULL, "/", NULL, MS_REMOUNT | MS_RDONLY, NULL);
        if (mount(NULL, "/disk", NULL, MS_REMOUNT | MS_RDONLY, NULL)) ioctl(d, FIFREEZE, 0);   // something still holds on: at least leave it in order
    }
    sync();
    out(" done.\r\n\033[?25h");
    if (ctl >= 0) close(ctl);
    usleep(20000);   // the last words have to get through the console
    reboot(how);
    for (;;) pause();
}

static void words(void) {   // what the app says on the kernel's command line
    char b[4096], *s = b;
    if (get("/proc/cmdline", b, sizeof b)) return;
    for (char *w; (w = strsep(&s, " ")); ) {
        if (!strncmp(w, "vm.size=", 8)) sscanf(w + 8, "%dx%d", &cols, &rows);
        else if (!strncmp(w, "vm.host=", 8)) {   // only what a name may hold
            size_t n = 0;
            for (char *c = w + 8; *c && n < 63; c++) if (isalnum((unsigned char) *c) || (*c == '-' && n)) host[n++] = *c; else if (n && host[n - 1] != '-') host[n++] = '-';
            if (n) host[n] = 0;
        }
        else if (!strncmp(w, "vm.tz=", 6)) snprintf(zone, sizeof zone, "%s", w + 6);
        else if (!strncmp(w, "vm.proxy=", 9)) snprintf(proxy, sizeof proxy, "%s", w + 9);
        else if (!strncmp(w, "vm.dns=", 7)) snprintf(dns, sizeof dns, "%s", w + 7);
        else if (!strncmp(w, "vm.ssh=", 7)) snprintf(ssh, sizeof ssh, "%s", w + 7);
        else if (!strcmp(w, "vm.share=1")) share = 1;
        else if (!strcmp(w, "vm.fresh=1")) fresh = 1;
    }
}

int main(void) {
    if (getpid() != 1) return 1;
    umask(022);
    mount("dev", "/dev", "devtmpfs", MS_NOSUID | MS_NOATIME, "mode=755");
    mkdir("/dev/pts", 0755); mkdir("/dev/shm", 0755);
    mount("proc", "/proc", "proc", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL);
    mount("sys", "/sys", "sysfs", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL);
    mount("run", "/run", "tmpfs", MS_NOSUID | MS_NODEV, "mode=755");
    mount("pts", "/dev/pts", "devpts", MS_NOSUID | MS_NOEXEC, "gid=5,mode=620,ptmxmode=666");
    mount("shm", "/dev/shm", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777");
    mkdir("/run/volt", 0755); mkdir("/run/lock", 01777);
    state = open("/run/volt", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    put("/proc/sys/kernel/printk", "1 4 1 7");   // messages of the kernel would tear up the screen; "dmesg" has them
    words();
    con = open("/dev/hvc0", O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (con < 0) con = open("/dev/console", O_RDWR | O_NOCTTY | O_CLOEXEC);
    window(cols, rows);
    sane();
    screen();
    uname(&un);
    step("kernel %s", un.release);
    servers(*dns ? dns : PHONE_DNS " " PUBLIC_DNS);

    sigset_t all;
    sigfillset(&all);
    sigprocmask(SIG_SETMASK, &all, NULL);
    pid_t net = child(), files;
    if (net == 0) network();
    if ((files = child()) == 0) { drivers("crc16 mbcache jbd2 ext4"); _exit(0); }
    glow(1);
    drivers("virtio_blk loop squashfs overlay");
    glow(2);
    if (base()) { out("\033[11;3H" WARN "Volt could not be unpacked. Give it more memory." OFF); sleep(20); reboot(RB_POWER_OFF); }
    glow(4);
    ended(files);
    step("base and drivers");
    if (root()) { out("\033[11;3H" WARN "Volt could not start. Erase it in the app and set it up again." OFF); sleep(20); reboot(RB_POWER_OFF); }
    step("files");
    glow(6);
    renew();
    settings();
    channel();
    if (share) {
        run("modprobe -a 9pnet_virtio 9p");
        mkdir("/sdcard", 0755);
        if (mount("phone", "/sdcard", "9p", MS_NOATIME | MS_NOSUID, "trans=virtio,version=9p2000.L,msize=262144,cache=mmap,access=any")) { step("sdcard: %s", strerror(errno)); share = 0; rmdir("/sdcard"); }
    }
    mount("cgroup", "/sys/fs/cgroup", "cgroup2", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL);
    put("/sys/kernel/mm/transparent_hugepage/enabled", "madvise");   // big pages waste the little memory there is
    // Android may end the app at any moment: what was written is on the disk after a few seconds, not after half a minute.
    put("/proc/sys/vm/dirty_expire_centisecs", "300"); put("/proc/sys/vm/dirty_writeback_centisecs", "200");
    put("/proc/sys/net/ipv4/ping_group_range", "0 2147483647");
    mkfifo("/run/volt/ctl", 0600);
    int fifo = open("/run/volt/ctl", O_RDWR | O_NONBLOCK | O_CLOEXEC), sig = signalfd(-1, &all, SFD_NONBLOCK | SFD_CLOEXEC);
    int ev = socket(AF_NETLINK, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, NETLINK_KOBJECT_UEVENT);
    struct sockaddr_nl nl = {.nl_family = AF_NETLINK, .nl_groups = 1};
    bind(ev, (struct sockaddr *) &nl, sizeof nl);
    glow(8);
    facts();
    if (odd) out("\033[11;1H  " WARN "The disk holds something else and was left alone." OFF "\r\n" GREY "  What you do now is lost at the end." OFF);
    else out("\033[11;1H  " MINT "volt" GREY " opens the control panel, " MINT "welcome" GREY "\r\n  tells more." OFF);
    out("\r\n\r\n\033[?25h");
    login(0);
    step("shell started");

    int key[4], keys = 0, told = 0, addressed = 0;
    int64_t checked = ms(), away = 0;
    pid_t rest = 0;
    for (;;) {
        int64_t now = ms(), next = due();
        if (!told && (quick || now - shell_since > 4000)) {   // the prompt is on the screen
            told = 1;
            step("ready");
            put("/run/volt/boot", "%s", note);
            tell("ready\n");
            if (*address) { tell("ip %s\n", address); addressed = 1; }
            if ((rest = child()) == 0) later();
            services();
            continue;
        }
        if (!told) next = shell_since + 4000;
        if (now - checked > 60000 || now < checked) { checked = now; clock_check(); }
        if (leave) finish(leave);
        struct pollfd p[8] = {{sig, POLLIN, 0}, {fifo, POLLIN, 0}, {ev, POLLIN, 0}, {now < away ? -1 : ctl, (short) (*unsent ? POLLIN | POLLOUT : POLLIN), 0}};
        for (int i = 0; i < keys; i++) p[4 + i] = (struct pollfd) {key[i], POLLIN, 0};
        if (now < away && (next < 0 || away < next)) next = away;
        int64_t wait = next < 0 ? 600000 : next - now;
        poll(p, (nfds_t) (4 + keys), wait < 1 ? 1 : wait > 600000 ? 600000 : (int) wait);
        struct signalfd_siginfo si;
        while (read(sig, &si, sizeof si) == sizeof si) {
            if (si.ssi_signo == SIGUSR1 || si.ssi_signo == SIGUSR2) leave = RB_POWER_OFF;   // "halt" and "poweroff" of busybox
            if (si.ssi_signo == SIGTERM || si.ssi_signo == SIGINT) leave = RB_AUTOBOOT;
        }
        int st;
        for (pid_t c; (c = waitpid(-1, &st, WNOHANG)) > 0; ) {
            if (c == shell) { if (!leave) { sane(); login(ms() - shell_since > 1000 || told); } }
            else if (c == net) { if (WIFEXITED(st) && !WEXITSTATUS(st)) { strcpy(address, "10.0.2.15"); if (told && !addressed) { tell("ip %s\n", address); addressed = 1; } if (child() == 0) { names(); _exit(0); } } }
            else if (c == rest) {   // the driver of the power key is there now
                DIR *d = opendir("/sys/class/input");
                for (struct dirent *e; d && keys < 4 && (e = readdir(d)); ) {
                    char f[300], n[64];
                    snprintf(f, sizeof f, "/sys/class/input/%s/device/name", e->d_name);
                    if (strncmp(e->d_name, "event", 5) || get(f, n, sizeof n) || !strcasestr(n, "power")) continue;
                    snprintf(f, sizeof f, "/dev/input/%s", e->d_name);
                    if ((key[keys] = open(f, O_RDONLY | O_NONBLOCK | O_CLOEXEC)) >= 0) keys++;
                }
                if (d) closedir(d);
            } else gone(c, st);
        }
        lines(fifo, 0);
        if (ctl >= 0) {
            lines(ctl, 1);
            away = p[3].revents & POLLHUP && !(p[3].revents & POLLIN) ? ms() + 2000 : 0;   // the app does not listen at the moment
            if (!away) flush();
        }
        static char b[8192];
        for (ssize_t n; (n = recv(ev, b, sizeof b - 1, 0)) > 0; ) { b[n] = 0; if (told) event(b, n); }
        for (int i = 0; i < keys; i++) for (struct input_event e; read(key[i], &e, sizeof e) == sizeof e; ) if (e.type == EV_KEY && e.code == KEY_POWER && e.value == 1) leave = RB_POWER_OFF;
    }
}
