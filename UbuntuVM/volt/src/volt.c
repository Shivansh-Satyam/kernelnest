// volt: the control panel of Volt, and small commands for scripts and for people who prefer to type.
// Also answers as welcome, poweroff, reboot, halt and shutdown.
#include "volt.h"

int get(const char *file, char *b, size_t n) {   // the first line
    int fd = open(file, O_RDONLY | O_CLOEXEC);
    ssize_t r = fd < 0 ? -1 : read(fd, b, n - 1);
    if (fd >= 0) close(fd);
    b[r > 0 ? r : 0] = 0;
    b[strcspn(b, "\n")] = 0;
    return r > 0 ? 0 : -1;
}

char *all(const char *file, size_t max) {   // never NULL, to be freed
    size_t n = 0, have = max < 65536 ? max + 1 : 65536;
    char *b = malloc(have + 1);
    int fd = *file ? open(file, O_RDONLY | O_CLOEXEC) : -1;
    for (ssize_t r; fd >= 0 && n < max; n += (size_t) r) {
        if (n == have) b = realloc(b, (have *= 2) + 1);
        r = read(fd, b + n, have - n);
        if (r <= 0) break;
    }
    if (fd >= 0) close(fd);
    b[n] = 0;
    return b;
}

int put(const char *file, const char *f, ...) {
    char b[8192];
    va_list a; va_start(a, f); int n = vsnprintf(b, sizeof b, f, a); va_end(a);
    int fd = open(file, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return -1;
    int r = write(fd, b, (size_t) n) == n ? 0 : -1;
    close(fd);
    return r;
}

int tell(const char *f, ...) {
    char b[600];
    va_list a; va_start(a, f); int n = vsnprintf(b, sizeof b - 1, f, a); va_end(a);
    b[n++] = '\n';
    int fd = open("/run/volt/ctl", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    int r = fd >= 0 && write(fd, b, (size_t) n) == n ? 0 : -1;
    if (fd >= 0) close(fd);
    return r;
}

char *quote(const char *s) {
    static char ring[4][PATH_MAX * 2];
    static int k;
    char *b = ring[k = (k + 1) % 4], *p = b, *end = b + sizeof ring[0] - 8;
    for (*p++ = '\''; *s && p < end; s++) if (*s == '\'') p = stpcpy(p, "'\\''"); else *p++ = *s;
    strcpy(p, "'");
    return b;
}

int have(const char *program) {
    char b[1024], p[1200], *s = b;
    const char *path = getenv("PATH");
    snprintf(b, sizeof b, "%s", path ? path : "/usr/sbin:/usr/bin:/sbin:/bin");
    for (char *d; (d = strsep(&s, ":")); ) { snprintf(p, sizeof p, "%s/%s", d, program); if (access(p, X_OK) == 0) return 1; }
    return 0;
}

// Changes one line of a small file, the one that begins with name, and keeps the rest. line NULL: takes it out.
static void edit(const char *file, const char *name, const char *line, const char *stop) {
    char *s = all(file, 1 << 16), *b = malloc(strlen(s) + 1200), *p = b, *rest = s, to[200];
    size_t n = strlen(name);
    int done = 0;
    for (char *l; rest && *rest && (l = strsep(&rest, "\n")); ) {
        if (!strncmp(l, name, n) && strchr(stop, l[n])) { if (line && !done) p += sprintf(p, "%s\n", line); done = 1; }
        else p += sprintf(p, "%s\n", l);
    }
    if (line && !done) p += sprintf(p, "%s\n", line);
    snprintf(to, sizeof to, "%s.new", file);
    int fd = open(to, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd >= 0) { int ok = write(fd, b, (size_t) (p - b)) == p - b; close(fd); if (ok) rename(to, file); else unlink(to); }
    free(s); free(b);
}

void setting(const char *name, const char *value) { char b[300]; snprintf(b, sizeof b, "%s='%s'", name, value); edit("/etc/volt/look", name, b, "="); }

int service_line(const char *name, const char *state, const char *cmd) {   // cmd NULL: as it was, "": out of the list
    char now[500] = "", b[600];
    if (!cmd) {
        char *s = all("/etc/volt/services", 1 << 16), *rest = s, n[40], on[8]; int at;
        for (char *l; (l = strsep(&rest, "\n")); ) if (at = 0, sscanf(l, " %39s %7s %n", n, on, &at) >= 2 && at && !strcmp(n, name)) snprintf(now, sizeof now, "%s", l + at);
        free(s);
        if (!*now) return -1;
        cmd = now;
    }
    snprintf(b, sizeof b, "%-10s %-4s %s", name, state, cmd);
    edit("/etc/volt/services", name, *cmd ? b : NULL, " \t");
    return tell("reload");
}

void look(void) {   // the colour from the settings
    char *s = all("/etc/volt/look", 4096), *p = strstr(s, "VOLT_MAIN='"); int r, g, b;
    if (p && sscanf(p + 11, "%d;%d;%d", &r, &g, &b) == 3) snprintf(MAIN, sizeof MAIN, "\033[38;2;%d;%d;%dm", r & 255, g & 255, b & 255);
    free(s);
}

// apk reads its whole index for every question, which takes ten seconds on a phone. So what people search for is kept in a form
// that takes no time: once after every new index, all packages with a line for each.
#define LIST "/var/cache/volt/packages"

char *packages_all(void) {
    static const char *const parts[] = {"-doc", "-dbg", "-openrc", "-pyc", "-lang", "-static", "-completion", "-systemd", NULL};   // nobody looks for these
    char f[8][300], cmd[400]; int n = 0; time_t newest = 0; struct stat t;
    DIR *d = opendir("/var/cache/apk");
    for (struct dirent *e; d && n < 8 && (e = readdir(d)); ) {
        snprintf(f[n], sizeof f[0], "/var/cache/apk/%s", e->d_name);
        if (!strncmp(e->d_name, "APKINDEX", 8) && stat(f[n], &t) == 0) { if (t.st_ctime > newest) newest = t.st_ctime; n++; }
    }
    if (d) closedir(d);
    if (!n) return NULL;
    if (stat(LIST, &t) || t.st_ctime < newest) {
        mkdir("/var/cache/volt", 0755);
        FILE *o = fopen(LIST ".new", "w");
        for (int i = 0; o && i < n; i++) {
            snprintf(cmd, sizeof cmd, "tar -xzOf %s APKINDEX", f[i]);
            FILE *p = popen(cmd, "r");
            char *l = NULL, name[128] = "", what[400] = "", cmds[4096] = ""; size_t max = 0;
            for (ssize_t r; p && (r = getline(&l, &max, p)) > 0; ) {
                if (l[r - 1] == '\n') l[r - 1] = 0;
                if (*l == 'P') snprintf(name, sizeof name, "%s", l + 2);
                else if (*l == 'T') snprintf(what, sizeof what, "%s", l + 2);
                else if (*l == 'p') for (char *c = l, *q = cmds; (c = strstr(c, "cmd:")) && q < cmds + sizeof cmds - 200; ) { c += 4; size_t k = strcspn(c, "= "); if (k < 100) { memcpy(q, c, k); q += k; *q++ = ' '; *q = 0; } }
                else if (!*l) {
                    int drop = !*name;
                    for (int k = 0; parts[k] && !drop; k++) { size_t a = strlen(name), b = strlen(parts[k]); drop = a > b && !strcmp(name + a - b, parts[k]); }
                    if (!drop) fprintf(o, "%s\t%s\t%s\n", name, what, cmds);
                    *name = *what = *cmds = 0;
                }
            }
            free(l);
            if (p) pclose(p);
        }
        if (!o || ferror(o) | fclose(o) || rename(LIST ".new", LIST)) { unlink(LIST ".new"); return NULL; }
    }
    return all(LIST, 1 << 26);
}

// ---------------------------------------------------------------- commands

static void info(void) {
    static const char *bolt[] = {"       \u2597\u259f\u258c  ", "      \u2597\u2588\u2588   ", "     \u2597\u2588\u2588\u258c   ", "   \u2597\u2588\u2588\u2588\u2588\u2588\u2588\u2588\u259b\u2598",
        "  \u259d\u2580\u2580\u2580\u2588\u2588\u2588\u259b\u2598 ", "     \u2590\u2588\u2588\u2598   ", "     \u259f\u259b\u2598    ", "     \u2598      "};
    struct utsname u; uname(&u);
    struct sysinfo s; sysinfo(&s);
    struct statvfs d; statvfs("/", &d);
    char v[24], t[8][120] = {""}, *m = all("/proc/meminfo", 4096), *a = strstr(m, "MemAvailable:");
    double total = (double) s.totalram * s.mem_unit, free_ = a ? atof(a + 13) * 1024 : 0;
    free(m);
    get("/etc/volt/release", v, sizeof v);
    snprintf(t[1], 120, BOLD PALE "Volt %s" OFF GREY " on %s", v, u.nodename);
    snprintf(t[2], 120, "own kernel %s, %s", u.release, u.machine);
    snprintf(t[3], 120, "%ld processors, load %.2f", sysconf(_SC_NPROCESSORS_ONLN), (double) s.loads[0] / 65536);
    snprintf(t[4], 120, "%s of %s memory in use", size(total - free_), size(total));
    snprintf(t[5], 120, "%s of %s disk free", size((double) d.f_bavail * d.f_frsize), size((double) d.f_blocks * d.f_frsize));
    snprintf(t[6], 120, "up for %ld h %ld min", s.uptime / 3600, s.uptime % 3600 / 60);
    for (int i = 0; i < 8; i++) printf("%s%s" OFF GREY "   %s" OFF "\n", MAIN, bolt[i], t[i]);
}

static void welcome(void) {   // five things that can be done
    printf("\n %sWelcome to Volt.%s This is a complete Linux with its own kernel.\n\n", MAIN, OFF);
    const char *l[][2] = {{"volt", "the control panel. Numbers, arrows and touch all work."}, {"apk add git", "installs a program, here git. There are 28000 of them."}, {"nano notes.txt", "writes a text. The keys are at the bottom of its screen."},
        {"volt files", "your files. They stay when Volt is switched off."}, {"poweroff", "switches Volt off."}};
    struct winsize w = {0};
    ioctl(1, TIOCGWINSZ, &w);
    for (int i = 0; i < 5; i++) if (w.ws_col && w.ws_col < 74) printf("  %s%s%s\n    %s%s%s\n", MAIN, l[i][0], OFF, GREY, l[i][1], OFF); else printf("  %s%-16s%s%s%s%s\n", MAIN, l[i][0], OFF, GREY, l[i][1], OFF);
    printf("\n");
}

static int yes(const char *f, ...) {   // Enter means yes, any other key no
    va_list a; va_start(a, f); vfprintf(stderr, f, a); va_end(a);
    fprintf(stderr, GREY "  Enter: yes   other key: no " OFF);
    struct termios o, t;
    if (tcgetattr(0, &o)) return 0;
    t = o; t.c_lflag &= ~(tcflag_t) (ICANON | ECHO); tcsetattr(0, TCSAFLUSH, &t);
    char c = 0;
    if (read(0, &c, 1) != 1) c = 0;
    tcsetattr(0, TCSAFLUSH, &o);
    fprintf(stderr, "\n");
    return c == '\n' || c == '\r' || c == 'y' || c == 'Y';
}

static void provider(char *list, const char *cmd, char *pkg) {   // the package with this command: the one of the same name, or else the one with the shortest name
    for (char *l; (l = strsep(&list, "\n")); ) {
        char *what = strchr(l, '\t'), *cmds = what ? strchr(what + 1, '\t') : NULL;
        if (!cmds) continue;
        *what = 0;
        size_t n = strlen(cmd);
        for (char *p = cmds; (p = strstr(p, cmd)); p += n) if (!isgraph((unsigned char) p[-1]) && !isgraph((unsigned char) p[n]) && (!*pkg || !strcmp(l, cmd) || (strcmp(pkg, cmd) && strlen(l) < strlen(pkg)))) { snprintf(pkg, 128, "%s", l); break; }
    }
}

static int missing(char **v) {   // called by the shell for a command that does not exist
    static const char *const other[][2] = {
        {"systemctl", "Volt has its own services. Type: volt services"}, {"service", "Volt has its own services. Type: volt services"}, {"rc-service", "Volt has its own services. Type: volt services"},
        {"rc-update", "Volt has its own services. Type: volt services"}, {"journalctl", "What services say is under: volt services"}, {"yum", "Volt installs programs with: apk add NAME"}, {"dnf", "Volt installs programs with: apk add NAME"},
        {"pacman", "Volt installs programs with: apk add NAME"}, {"dpkg", "Volt installs programs with: apk add NAME"}, {"snap", "Volt installs programs with: apk add NAME"}, {"brew", "Volt installs programs with: apk add NAME"}, {NULL, NULL}};
    const char *name = v[0];
    if (!strcmp(name, "sudo") || !strcmp(name, "doas")) {
        if (getuid() == 0) { if (!v[1]) return 0; fprintf(stderr, GREY "You are root already, so %s is not needed." OFF "\n", name); execvp(v[1], v + 1); return missing(v + 1); }
    }
    for (int i = 0; other[i][0]; i++) if (!strcmp(name, other[i][0])) { fprintf(stderr, "%s\n", other[i][1]); return 127; }
    for (const char *p = name; *p; p++) if (!isalnum((unsigned char) *p) && !strchr("._+-", *p)) { fprintf(stderr, "%s: not found\n", name); return 127; }
    fprintf(stderr, BOLD "%s" OFF " is not installed.", name);
    char c[400], pkg[128] = "", *list = NULL;
    provider(all("/usr/lib/volt/commands", 65536), name, pkg);   // the best known ones are known without the index
    if (!*pkg && !(list = packages_all())) {
        if (getuid()) { fprintf(stderr, "\n"); return 127; }
        if (!yes(" Look for it in Alpine's packages?")) return 127;
        if (system("apk update -q") || !(list = packages_all())) { fprintf(stderr, "The list of packages did not come. Is the phone online?\n"); return 127; }
        fprintf(stderr, BOLD "%s" OFF ":", name);
    }
    if (!*pkg) provider(list, name, pkg);
    if (!*pkg) { fprintf(stderr, " No package has it. The panel can search by topic: volt packages\n"); return 127; }
    if (getuid()) { fprintf(stderr, " root can install it: apk add %s\n", pkg); return 127; }
    if (!yes(" Install the package %s%s%s?", MAIN, pkg, OFF)) return 127;
    snprintf(c, sizeof c, "apk add %s", quote(pkg));
    if (system(c)) return 127;
    execvp(name, v);
    return 127;
}

static int leave(const char *how) {
    if (tell("%s", how)) { fprintf(stderr, "Only root can do that.\n"); return 1; }
    for (;;) pause();
}

int main(int argc, char **argv) {
    setlocale(LC_ALL, "");
    if (!strcmp(setlocale(LC_CTYPE, NULL), "C")) setlocale(LC_CTYPE, "C.UTF-8");
    const char *self = strrchr(argv[0], '/'), *c = argc > 1 ? argv[1] : NULL, *n = argc > 2 ? argv[2] : NULL;
    self = self ? self + 1 : argv[0];
    look();
    if (!strcmp(self, "welcome")) { welcome(); return 0; }
    if (!strcmp(self, "reboot") || (!strcmp(self, "shutdown") && c && !strcmp(c, "-r"))) return leave("reboot");
    if (!strcmp(self, "poweroff") || !strcmp(self, "halt") || !strcmp(self, "shutdown")) return leave("poweroff");
    if (!c) { if (isatty(0) && isatty(1)) return !page(NULL); info(); return 0; }
    if (!strcmp(c, "poweroff") || !strcmp(c, "reboot")) return leave(c);
    if (!strcmp(c, "info")) { info(); return 0; }
    if (!strcmp(c, "boot")) { char *s = all("/run/volt/boot", 8192); fputs(s, stdout); free(s); return 0; }
    if (!strcmp(c, "missing") && n) return missing(argv + 2);
    if (!strcmp(c, "reload")) return tell("reload") != 0;
    if ((!strcmp(c, "on") || !strcmp(c, "off")) && n) {
        if (service_line(n, c, NULL)) { fprintf(stderr, "There is no service with the name %s. \"volt services\" shows them.\n", n); return 1; }
        return !strcmp(c, "off") ? tell("stop %s", n) != 0 : 0;
    }
    if ((!strcmp(c, "start") || !strcmp(c, "stop") || !strcmp(c, "restart")) && n) return tell("%s %s", c, n) != 0;
    if (!strcmp(c, "add") && argc > 3) {
        char b[400] = "";
        for (int i = 3; i < argc; i++) snprintf(b + strlen(b), sizeof b - strlen(b), "%s%s", *b ? " " : "", argv[i]);
        return service_line(n, "on", b) != 0;
    }
    if (!strcmp(c, "remove") && n) return service_line(n, "off", "") != 0;
    if (!strcmp(c, "log") && n) { char f[200]; snprintf(f, sizeof f, "/var/log/volt/%.99s.log", n); char *s = all(f, 1 << 20); fputs(s, stdout); free(s); return 0; }
    if (!strcmp(c, "services") && !isatty(1)) { char *s = all("/run/volt/services", 65536); fputs(s, stdout); free(s); return 0; }
    if (!strcmp(c, "fresh")) {
        if (!yes("Remove all installed programs and all settings and start again? Your files stay.")) return 1;
        if (put("/disk/system/fresh", "\n")) { fprintf(stderr, "Only root can do that.\n"); return 1; }
        return leave("reboot");
    }
    if (*c != '-' && isatty(0) && isatty(1) && page(c)) return 0;
    printf("volt                     the control panel\n"
           "volt PAGE                opens one page: load files network packages services storage users settings help\n"
           "volt info                what this machine is\n"
           "volt add NAME COMMAND    a new service: runs at every start, and again when it ends\n"
           "volt on|off NAME         start a service with Volt, or not any more\n"
           "volt start|stop|restart NAME      only for now\n"
           "volt log NAME            what a service has said\n"
           "volt fresh               starts again as on the first day, your files stay\n"
           "volt boot                how long the start took\n");
    return *c == '-' ? 0 : 1;
}
