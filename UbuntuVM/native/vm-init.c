// The first program of a machine that runs with its own kernel in the app's virtual machine (Engine.java). It starts from a memory disk,
// loads the few modules that are needed to reach the machine's folder over 9p, and makes that folder the root of the system. Then it is
// either a small init of its own (a shell within seconds), or starts systemd and serves the terminals beside it as "vm-init agent".
// The app talks to it over a virtio serial port in lines of text: size COLUMNS ROWS [TERMINAL], open TERMINAL COLUMNS ROWS, close TERMINAL,
// poweroff, time SECONDS. It answers ready, ip ADDRESS, poweroff, failed REASON.
// Built as a static program, so one file works in every Linux system.
#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <net/if.h>
#include <net/route.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/signalfd.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#define TERMINALS 6
typedef struct { pid_t pid; int cols, rows, wanted; time_t begun; } Terminal;

static Terminal terminals[TERMINALS];
static char cmdline[4096], environment[16][300];
static int control = -1, ready, agent;

static void put(const char *path, const char *text) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd >= 0) { if (write(fd, text, strlen(text)) < 0) { /* not offered by this kernel */ } close(fd); }
}

static int get(const char *path, char *b, size_t size) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    ssize_t n = 0, r;
    if (fd < 0) { *b = 0; return -1; }
    while ((size_t) n < size - 1 && (r = read(fd, b + n, size - 1 - (size_t) n)) > 0) n += r;
    close(fd);
    b[n] = 0;
    return (int) n;
}

/** The value of vm.NAME=... in the kernel's command line. */
static const char *option(const char *name, char *b, size_t size) {
    char key[40];
    size_t n = (size_t) snprintf(key, sizeof key, "vm.%s=", name);
    for (const char *p = cmdline; (p = strstr(p, key)); p += n)
        if (p == cmdline || p[-1] == ' ') { p += n; size_t l = strcspn(p, " \n"); if (l >= size) l = size - 1; memcpy(b, p, l); b[l] = 0; return b; }
    return NULL;
}

static int attach(const char *what, const char *where, const char *type, unsigned long flags, const char *data) { mkdir(where, 0755); return mount(what, where, type, flags, data); }

static int exists(const char *path) { struct stat st; return lstat(path, &st) == 0; }

static void tell(const char *line) { if (control >= 0 && write(control, line, strlen(line)) < 0) { /* the app is not listening right now */ } }

static void power(int how) { sync(); reboot(how); for (;;) pause(); }

static void fail(const char *why) {
    char line[300];
    dprintf(1, "\r\n\033[1;31mThis machine could not start with its own kernel.\033[0m\r\n%s\r\n", why);
    snprintf(line, sizeof line, "failed %s\n", why);
    tell(line);
    usleep(300000);
    power(RB_POWER_OFF);
}

// ---- Starting from the memory disk ----

static void modules(void) {
    char list[8192], path[300];
    get("/m/list", list, sizeof list);
    for (char *n = strtok(list, "\n"); n; n = strtok(NULL, "\n")) {
        snprintf(path, sizeof path, "/m/%s", n);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        size_t l = strlen(n);
        if (fd >= 0) { syscall(SYS_finit_module, fd, "", l > 3 && !strcmp(n + l - 3, ".ko") ? 0 : 4 /* the kernel unpacks it */); close(fd); }
        unlink(path);
    }
}

static int ask(int s, unsigned long request, const char *name, const char *address) {
    struct ifreq r = {0};
    strncpy(r.ifr_name, name, IFNAMSIZ - 1);
    if (address) { struct sockaddr_in *a = (struct sockaddr_in *) &r.ifr_addr; a->sin_family = AF_INET; inet_pton(AF_INET, address, &a->sin_addr); }
    else r.ifr_flags = IFF_UP | IFF_RUNNING;
    return ioctl(s, request, &r);
}

/** QEMU's own small network always has the same addresses, so there is nothing to ask for. */
static void network(void) {
    int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    ask(s, SIOCSIFFLAGS, "lo", NULL);
    for (int i = 0; i < 40 && !exists("/sys/class/net/eth0"); i++) usleep(50000);
    if (ask(s, SIOCSIFADDR, "eth0", "10.0.2.15") == 0) {
        ask(s, SIOCSIFNETMASK, "eth0", "255.255.255.0");
        ask(s, SIOCSIFFLAGS, "eth0", NULL);
        struct rtentry r = {.rt_flags = RTF_UP | RTF_GATEWAY};
        struct sockaddr_in *to = (struct sockaddr_in *) &r.rt_dst, *mask = (struct sockaddr_in *) &r.rt_genmask, *via = (struct sockaddr_in *) &r.rt_gateway;
        to->sin_family = mask->sin_family = via->sin_family = AF_INET;
        inet_pton(AF_INET, "10.0.2.2", &via->sin_addr);
        ioctl(s, SIOCADDRT, &r);
    }
    close(s);
}

static void find_control(void) {
    char name[64], path[300];
    DIR *d = opendir("/sys/class/virtio-ports");
    for (struct dirent *e; d && control < 0 && (e = readdir(d)); ) {
        snprintf(path, sizeof path, "/sys/class/virtio-ports/%s/name", e->d_name);
        if (get(path, name, sizeof name) > 0 && !strncmp(name, "vm.control", 10)) { snprintf(path, sizeof path, "/dev/%s", e->d_name); control = open(path, O_RDWR | O_NONBLOCK | O_CLOEXEC); }
    }
    if (d) closedir(d);
}

/** Things in the machine's folder that only make sense under PRoot are covered up while this kernel runs. */
static void cover(int systemd) {
    char list[1024], own[300], real[300];
    put("/run/vm/none", "");
    if (exists("/etc/ld.so.preload")) mount("/run/vm/none", "/etc/ld.so.preload", NULL, MS_BIND, NULL);
    option("real", list, sizeof list);
    for (char *n = strtok(list, ","); n; n = strtok(NULL, ",")) {
        snprintf(own, sizeof own, "/usr/local/bin/%s", n);
        if (!exists(own)) continue;
        for (int i = 0; i < 2; i++) { snprintf(real, sizeof real, "/usr/%s/%s", i ? "sbin" : "bin", n); if (exists(real)) { mount(real, own, NULL, MS_BIND, NULL); break; } }
    }
    // A login shell sets its own search path. Without systemd its poweroff command would find nobody to talk to, so this program's goes first.
    char text[4096];
    if (!systemd && get("/etc/profile.d/virtual-machine.sh", text, sizeof text - 40) >= 0) {
        strcat(text, "\nPATH=/run/vm/bin:$PATH\n");
        put("/run/vm/profile", text);
        mount("/run/vm/profile", "/etc/profile.d/virtual-machine.sh", NULL, MS_BIND, NULL);
    }
    if (systemd && exists("/usr/sbin/policy-rc.d")) {   // here packages may start their services
        put("/run/vm/policy", "#!/bin/sh\nexit 0\n");
        chmod("/run/vm/policy", 0755);
        mount("/run/vm/policy", "/usr/sbin/policy-rc.d", NULL, MS_BIND, NULL);
    }
}

static void copy(const char *from, const char *to) {
    char b[65536];
    int in = open(from, O_RDONLY | O_CLOEXEC), out = open(to, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0755);
    for (ssize_t n; in >= 0 && out >= 0 && (n = read(in, b, sizeof b)) > 0; ) if (write(out, b, (size_t) n) != n) break;
    close(in); close(out);
}

/** Makes the machine's folder the root. The copy of this program in /run/vm serves poweroff and the agent. */
static void enter(void) {
    int r = -1;
    for (int i = 0; i < 100 && r; i++) { r = attach("root", "/new", "9p", MS_NOATIME, "trans=virtio,version=9p2000.L,msize=512000,cache=loose,noxattr"); if (r) usleep(50000); }
    if (r) fail(errno == ENODEV ? "Its kernel has no support for shared folders (9p)." : "Its folder could not be attached.");
    if (!exists("/new/bin/sh")) fail("Its folder holds no complete Linux system.");
    attach("run", "/new/run", "tmpfs", MS_NOSUID | MS_NODEV, "mode=755,size=50%");
    mkdir("/new/run/vm", 0755); mkdir("/new/run/vm/bin", 0755);
    copy("/init", "/new/run/vm/init");
    unlink("/init"); unlink("/m/list"); rmdir("/m");
    for (int i = 0; i < 3; i++) { const char *n[] = {"/proc", "/sys", "/dev"}; char to[20]; snprintf(to, sizeof to, "/new%s", n[i]); mkdir(to, 0755); mount(n[i], to, NULL, MS_MOVE, NULL); }
    if (chdir("/new") || mount(".", "/", NULL, MS_MOVE, NULL) || chroot(".") || chdir("/")) fail("Its folder could not become the root.");
}

/** The machine's identity. While it has none, systemd takes every start for the first one and switches services back to how the distribution wants them. */
static void identity(void) {
    unsigned char id[16];
    char text[40] = "";
    if (get("/etc/machine-id", text, sizeof text) >= 33 || syscall(SYS_getrandom, id, sizeof id, 0) != sizeof id) return;
    id[6] = (id[6] & 15) | 0x40; id[8] = (id[8] & 63) | 0x80;   // the form of a random UUID
    for (int i = 0; i < 16; i++) snprintf(text + 2 * i, 4, "%02x\n", id[i]);
    put("/etc/machine-id", text);
}

static void write_unit(const char *name, const char *text) { char p[200]; snprintf(p, sizeof p, "/run/systemd/system/%s", name); put(p, text); }

static void systemd(void) {
    // These would redo at every start what the packages already did, or wait for hardware that is not there.
    static const char *skip[] = {"systemd-hwdb-update.service", "ldconfig.service", "systemd-journal-catalog-update.service", "systemd-update-done.service", "systemd-networkd-wait-online.service",
        "NetworkManager-wait-online.service", "systemd-udev-settle.service", "systemd-firstboot.service", "systemd-machine-id-commit.service", "getty@tty1.service", "serial-getty@hvc0.service", "console-getty.service",
        "lightdm.service", "gdm3.service", "sddm.service", "plymouth-start.service", "ModemManager.service", "smartmontools.service", "apt-daily.timer", "apt-daily-upgrade.timer", "man-db.timer", "e2scrub_all.timer", "fstrim.timer", "systemd-timesyncd.service"};
    char to[200];
    mkdir("/run/systemd", 0755); mkdir("/run/systemd/system", 0755); mkdir("/run/systemd/system/sysinit.target.wants", 0755);
    for (size_t i = 0; i < sizeof skip / sizeof *skip; i++) { snprintf(to, sizeof to, "/run/systemd/system/%s", skip[i]); if (symlink("/dev/null", to)) { /* already there */ } }
    write_unit("vm-agent.service", "[Unit]\nDescription=Terminals of the Virtual Machine app\nDefaultDependencies=no\nConflicts=shutdown.target\nBefore=shutdown.target\n"
            "[Service]\nExecStart=/run/vm/init agent\nRestart=always\nKillMode=mixed\nTimeoutStopSec=5\nIgnoreSIGPIPE=no\nOOMPolicy=continue\n");
    if (symlink("../vm-agent.service", "/run/systemd/system/sysinit.target.wants/vm-agent.service")) { /* already there */ }
    mkdir("/run/systemd/system/ifupdown-pre.service.d", 0755);   // the network is up already, and this waits for all hardware first
    write_unit("ifupdown-pre.service.d/vm.conf", "[Service]\nExecStart=\nExecStart=/bin/true\n");
    const char *at[] = {"/usr/lib/systemd/systemd", "/lib/systemd/systemd", "/sbin/init"};
    if (control >= 0) close(control);
    for (int i = 0; i < 3; i++) execl(at[i], "/sbin/init", (char *) NULL);
    fail("Its systemd could not be started.");
}

// ---- Terminals ----

static void tty_name(int n, char *b, size_t size) { snprintf(b, size, "/dev/hvc%d", n); }

static void size(int n, int cols, int rows) {
    char tty[20];
    if (n < 0 || n >= TERMINALS || cols < 1 || rows < 1) return;
    terminals[n].cols = cols; terminals[n].rows = rows;
    tty_name(n, tty, sizeof tty);
    int fd = open(tty, O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC);
    struct winsize w = {.ws_col = (unsigned short) cols, .ws_row = (unsigned short) rows};
    if (fd >= 0) { ioctl(fd, TIOCSWINSZ, &w); close(fd); }
}

/** Gives the calling process a terminal of its own, with the usual settings. */
static void take(int n) {
    char tty[20];
    tty_name(n, tty, sizeof tty);
    setsid();
    int fd = open(tty, O_RDWR);
    if (fd < 0) _exit(1);
    ioctl(fd, TIOCSCTTY, 1);
    struct termios t;
    if (tcgetattr(fd, &t) == 0) {
        t.c_iflag = ICRNL | IUTF8; t.c_oflag = OPOST | ONLCR; t.c_cflag = (t.c_cflag & CBAUD) | CS8 | CREAD | CLOCAL; t.c_lflag = ISIG | ICANON | ECHO | ECHOE | ECHOK | ECHOCTL | ECHOKE | IEXTEN;
        cc_t c[NCCS] = {[VINTR] = 3, [VQUIT] = 28, [VERASE] = 127, [VKILL] = 21, [VEOF] = 4, [VMIN] = 1, [VSTART] = 17, [VSTOP] = 19, [VSUSP] = 26, [VREPRINT] = 18, [VDISCARD] = 15, [VWERASE] = 23, [VLNEXT] = 22};
        memcpy(t.c_cc, c, sizeof c);
        tcsetattr(fd, TCSANOW, &t);
    }
    if (terminals[n].cols) { struct winsize w = {.ws_col = (unsigned short) terminals[n].cols, .ws_row = (unsigned short) terminals[n].rows}; ioctl(fd, TIOCSWINSZ, &w); }
    dup2(fd, 0); dup2(fd, 1); dup2(fd, 2);
    if (fd > 2) close(fd);
}

static void fresh_signals(void) { sigset_t none; sigemptyset(&none); sigprocmask(SIG_SETMASK, &none, NULL); for (int i = 1; i < 32; i++) signal(i, SIG_DFL); }

static char **make_environment(void) {
    static char *e[20];
    char v[256];
    int n = 0;
#define ADD(...) do { snprintf(environment[n], sizeof *environment, __VA_ARGS__); e[n] = environment[n]; n++; } while (0)
    ADD("HOME=/root"); ADD("USER=root"); ADD("LOGNAME=root"); ADD("SHELL=%s", exists("/bin/bash") ? "/bin/bash" : "/bin/sh"); ADD("LANG=C.UTF-8"); ADD("TERM=xterm-256color"); ADD("COLORTERM=truecolor");
    ADD("PATH=%s/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games", agent ? "" : "/run/vm/bin:");
    if (option("tz", v, sizeof v)) ADD("TZ=%s", v);
    if (option("proxy", v, sizeof v)) { ADD("http_proxy=%s", v); ADD("https_proxy=%s", v); ADD("HTTP_PROXY=%s", v); ADD("HTTPS_PROXY=%s", v); }
    e[n] = NULL;
    return e;
}

static void begin(int n) {
    Terminal *t = &terminals[n];
    t->begun = time(NULL);
    t->pid = fork();
    if (t->pid) return;
    fresh_signals();
    take(n);
    if (chdir("/root")) { /* any folder will do */ }
    const char *shell = exists("/bin/bash") ? "/bin/bash" : "/bin/sh";
    execle(shell, shell[5] == 'b' ? "-bash" : "-sh", (char *) NULL, make_environment());
    _exit(127);
}

static void run(const char *const *command, int wait) {
    pid_t p = fork();
    if (p == 0) {
        fresh_signals();
        setsid();
        int fd = open("/dev/null", O_RDWR);
        dup2(fd, 0); dup2(fd, 1); dup2(fd, 2);
        execve(command[0], (char *const *) command, make_environment());
        _exit(127);
    }
    if (wait) while (waitpid(p, NULL, 0) < 0 && errno == EINTR) { }
}

// ---- The end ----

static void down(int how) {
    if (agent) { run((const char *[]) {"/bin/systemctl", how == RB_AUTOBOOT ? "reboot" : "poweroff", NULL}, 0); return; }
    dprintf(1, "\r\n\033[0mTurning off\r\n");
    if (how != RB_AUTOBOOT) tell("poweroff\n");
    kill(-1, SIGTERM); kill(-1, SIGHUP); kill(-1, SIGCONT);
    for (int i = 0; i < 60; i++) { pid_t p; while ((p = waitpid(-1, NULL, WNOHANG)) > 0) { } if (p < 0) break; usleep(50000); }
    kill(-1, SIGKILL);
    sync();
    umount2("/sdcard", MNT_DETACH);
    mount(NULL, "/", NULL, MS_REMOUNT | MS_RDONLY, NULL);
    power(how);
}

/** poweroff, reboot, halt and shutdown, when this program is the init. The signals are those of busybox, whose commands then work as well. */
static int command(const char *name, int argc, char **argv) {
    int again = !strcmp(name, "reboot");
    for (int i = 1; i < argc; i++) if (!strcmp(argv[i], "-r")) again = 1;
    return kill(1, again ? SIGTERM : SIGUSR2) ? 1 : 0;
}

// ---- The loop ----

static void order(char *line) {
    int a = 0, b = 0, c = 0;
    long long t;
    if (sscanf(line, "size %d %d %d", &a, &b, &c) >= 2) size(c, a, b);
    else if (sscanf(line, "open %d %d %d", &a, &b, &c) == 3 && a > 0 && a < TERMINALS) { size(a, b, c); terminals[a].wanted = 1; if (!terminals[a].pid) begin(a); else kill(terminals[a].pid, SIGWINCH); }
    else if (sscanf(line, "close %d", &a) == 1 && a > 0 && a < TERMINALS) { terminals[a].wanted = 0; if (terminals[a].pid > 0) { kill(-terminals[a].pid, SIGHUP); kill(-terminals[a].pid, SIGCONT); } }
    else if (sscanf(line, "time %lld", &t) == 1 && t > 1000000000) { struct timeval v = {.tv_sec = (time_t) t}, now; gettimeofday(&now, NULL); if (llabs((long long) now.tv_sec - t) > 1) settimeofday(&v, NULL); }
    else if (!strncmp(line, "poweroff", 8)) down(RB_POWER_OFF);
}

static void ended(pid_t p) {
    for (int n = 0; n < TERMINALS; n++) if (terminals[n].pid == p) {
        terminals[n].pid = 0;
        if (n > 0 && terminals[n].wanted) { char line[40]; snprintf(line, sizeof line, "closed %d\n", n); terminals[n].wanted = 0; tell(line); }
        if (n) return;
        if (time(NULL) - terminals[0].begun < 2) sleep(1);   // a broken shell must not keep the processor busy
        dprintf(1, "\r\n\033[2mThe machine is still on. Type poweroff to turn it off.\033[0m\r\n");
        begin(0);
    }
}

static void serve(int signals) {
    char b[512];
    size_t have = 0;
    int up = 0;
    begin(0);
    for (;;) {
        if (control < 0) find_control();
        struct pollfd p[2] = {{.fd = signals, .events = POLLIN}, {.fd = control, .events = POLLIN}};
        // While the app is not connected the port reports that all the time, so it is only looked at now and then.
        poll(p, up && control >= 0 ? 2 : 1, up ? -1 : 200);
        if (!up && control >= 0) { struct pollfd q = {.fd = control, .events = POLLIN}; poll(&q, 1, 0); up = !(q.revents & POLLHUP); if (up) { tell("ready\nip 10.0.2.15\n"); ready = 1; } }
        if (up && (p[1].revents & (POLLIN | POLLHUP))) {
            ssize_t n = read(control, b + have, sizeof b - 1 - have);
            if (n <= 0) up = n < 0 && errno == EAGAIN && !(p[1].revents & POLLHUP);
            else {
                have += (size_t) n; b[have] = 0;
                for (char *end; (end = strchr(b, '\n')); ) { *end = 0; order(b); have -= (size_t) (end + 1 - b); memmove(b, end + 1, have + 1); }
                if (have >= sizeof b - 1) have = 0;
            }
        }
        struct signalfd_siginfo s;
        while (read(signals, &s, sizeof s) == sizeof s) {
            if (s.ssi_signo == SIGCHLD) { for (pid_t c; (c = waitpid(-1, NULL, WNOHANG)) > 0; ) ended(c); }
            else if (agent) { if (s.ssi_signo == SIGTERM) { tell("poweroff\n"); for (int n = 0; n < TERMINALS; n++) if (terminals[n].pid) kill(-terminals[n].pid, SIGHUP); exit(0); } }
            else if (s.ssi_signo == SIGUSR1 || s.ssi_signo == SIGUSR2 || s.ssi_signo == SIGPWR) down(RB_POWER_OFF);
            else if (s.ssi_signo == SIGTERM || s.ssi_signo == SIGINT) down(RB_AUTOBOOT);
        }
    }
}

int main(int argc, char **argv) {
    const char *self = strrchr(argv[0], '/');
    self = self ? self + 1 : argv[0];
    agent = argc > 1 && !strcmp(argv[1], "agent");
    if (getpid() != 1 && !agent) return command(self, argc, argv);

    if (!agent) {
        attach("proc", "/proc", "proc", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL);
        attach("sys", "/sys", "sysfs", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL);
        attach("dev", "/dev", "devtmpfs", MS_NOSUID, "mode=0755");
    }
    get("/proc/cmdline", cmdline, sizeof cmdline);
    char v[256];
    if (option("size", v, sizeof v)) sscanf(v, "%dx%d", &terminals[0].cols, &terminals[0].rows);
    if (!agent) {
        modules();
        for (int i = 0; i < 100 && !exists("/dev/hvc0"); i++) usleep(20000);
        int fd = open("/dev/hvc0", O_RDWR | O_NOCTTY);
        if (fd >= 0) { dup2(fd, 0); dup2(fd, 1); dup2(fd, 2); if (fd > 2) close(fd); }
        find_control();
        int full = option("mode", v, sizeof v) && !strcmp(v, "systemd");
        enter();
        if (option("host", v, sizeof v)) sethostname(v, strlen(v));
        network();
        attach("devpts", "/dev/pts", "devpts", MS_NOSUID | MS_NOEXEC, "gid=5,mode=620,ptmxmode=666");
        attach("shm", "/dev/shm", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777");
        cover(full);
        identity();
        if (option("share", v, sizeof v)) attach("phone", "/sdcard", "9p", MS_NOATIME | MS_NOSUID | MS_NODEV, "trans=virtio,version=9p2000.L,msize=512000,cache=mmap,noxattr,access=any");
        put("/proc/sys/vm/dirty_expire_centisecs", "300");   // little is lost when Android ends the app without a warning
        put("/proc/sys/vm/dirty_writeback_centisecs", "100");
        if (full) systemd();
        attach("tmp", "/tmp", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777,size=50%");
        attach("cgroup2", "/sys/fs/cgroup", "cgroup2", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL);
        mount("debugfs", "/sys/kernel/debug", "debugfs", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL);
        const char *names[] = {"poweroff", "reboot", "halt", "shutdown"};
        for (int i = 0; i < 4; i++) { char to[40]; snprintf(to, sizeof to, "/run/vm/bin/%s", names[i]); if (symlink("../init", to)) { /* already there */ } }
        if (symlink("/proc/self/fd", "/dev/fd") || symlink("/proc/self/fd/0", "/dev/stdin") || symlink("/proc/self/fd/1", "/dev/stdout") || symlink("/proc/self/fd/2", "/dev/stderr")) { /* already there */ }
        umask(022);
        reboot(RB_DISABLE_CAD);   // Ctrl+Alt+Del becomes a signal
    }
    sigset_t mask;
    sigemptyset(&mask);
    for (int s[] = {SIGCHLD, SIGUSR1, SIGUSR2, SIGTERM, SIGINT, SIGPWR}, i = 0; i < 6; i++) sigaddset(&mask, s[i]);
    sigprocmask(SIG_BLOCK, &mask, NULL);
    int signals = signalfd(-1, &mask, SFD_CLOEXEC | SFD_NONBLOCK);
    if (!agent) {
        // What udev does for this machine: load drivers for what is plugged in later, with their firmware. Last, so that the shell comes first.
        static const char *late[] = {"/bin/sh", "-c", "sleep 1; for d in /usr/lib/systemd/systemd-udevd /lib/systemd/systemd-udevd /sbin/udevd; do [ -x $d ] && { $d --daemon; udevadm trigger --action=add; break; }; done; [ -x /etc/rc.local ] && exec /etc/rc.local", NULL};
        run(late, 0);
    }
    serve(signals);
}
