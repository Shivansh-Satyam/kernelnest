#include "volt.h"

// ---------------------------------------------------------------- what the machine is doing

static struct { double cpu, load[3]; long total, free, swap, swapfree; double down, up; double disk, diskfree; long uptime; int hist[120], n; char ip[40]; } now;

struct proc { int pid, uid, nice; char state, name[40]; long rss; unsigned long long t; double cpu; };
static struct proc *ps, *was;
static int pn, wn;

static double clock_s(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (double) t.tv_sec + (double) t.tv_nsec / 1e9; }

static void measure(void) {
    static unsigned long long idle0, all0; static double t0, down0, up0;
    char *s = all("/proc/stat", 4096);
    unsigned long long v[8] = {0}, sum = 0;
    sscanf(s, "cpu %llu %llu %llu %llu %llu %llu %llu %llu", v, v + 1, v + 2, v + 3, v + 4, v + 5, v + 6, v + 7);
    free(s);
    for (int i = 0; i < 8; i++) sum += v[i];
    double t = clock_s();
    if (sum > all0) now.cpu = all0 ? 1 - (double) (v[3] + v[4] - idle0) / (double) (sum - all0) : 0;
    if (now.cpu < 0) now.cpu = 0;
    idle0 = v[3] + v[4]; all0 = sum;
    if (now.n == 120) memmove(now.hist, now.hist + 1, 119 * sizeof *now.hist), now.n--;
    now.hist[now.n++] = (int) (now.cpu * 100);
    s = all("/proc/meminfo", 4096);
    long avail = 0;
    for (char *l = s, *e; l && *l; l = e ? e + 1 : NULL) {
        e = strchr(l, '\n');
        sscanf(l, "MemTotal: %ld", &now.total); sscanf(l, "MemAvailable: %ld", &avail); sscanf(l, "SwapTotal: %ld", &now.swap); sscanf(l, "SwapFree: %ld", &now.swapfree);
    }
    free(s);
    now.free = avail;
    s = all("/proc/net/dev", 8192);
    double down = 0, up = 0;
    for (char *l = strtok(s, "\n"); l; l = strtok(NULL, "\n")) { char n[32]; double a, b; if (sscanf(l, " %31[^:]: %lf %*f %*f %*f %*f %*f %*f %*f %lf", n, &a, &b) == 3 && strcmp(n, "lo")) down += a, up += b; }
    free(s);
    if (t0) now.down = (down - down0) / (t - t0), now.up = (up - up0) / (t - t0);
    if (now.down < 0) now.down = 0;
    if (now.up < 0) now.up = 0;
    down0 = down; up0 = up; t0 = t;
    struct statvfs d;
    if (statvfs("/", &d) == 0) now.disk = (double) d.f_blocks * d.f_frsize, now.diskfree = (double) d.f_bavail * d.f_frsize;
    s = all("/proc/uptime", 64); now.uptime = atol(s); free(s);
    s = all("/proc/loadavg", 64); sscanf(s, "%lf %lf %lf", now.load, now.load + 1, now.load + 2); free(s);
    s = all("/proc/net/fib_trie", 65536);   // the machine's own address
    *now.ip = 0;
    char last[40] = "";
    for (char *l = strtok(s, "\n"); l; l = strtok(NULL, "\n")) {
        char a[40];
        if (sscanf(l, " |-- %39s", a) == 1) strcpy(last, a);
        else if (strstr(l, "/32 host LOCAL") && strncmp(last, "127.", 4)) { strcpy(now.ip, last); break; }
    }
    free(s);
}

static void processes(void) {
    static double t0;
    double t = clock_s(), dt = t - t0;
    long tick = sysconf(_SC_CLK_TCK), cpus = sysconf(_SC_NPROCESSORS_ONLN), pagekb = sysconf(_SC_PAGESIZE) / 1024;
    free(was); was = ps; wn = pn; ps = calloc(1024, sizeof *ps); pn = 0;
    DIR *d = opendir("/proc");
    for (struct dirent *e; d && pn < 1024 && (e = readdir(d)); ) {
        if (!isdigit((unsigned char) *e->d_name)) continue;
        char f[64], *c, *r;
        snprintf(f, sizeof f, "/proc/%.12s/stat", e->d_name);
        char *s = all(f, 1024);
        struct proc *p = &ps[pn];
        unsigned long long u = 0, k = 0; long nice = 0, flags = 0;
        if ((c = strchr(s, '(')) && (r = strrchr(s, ')')) && sscanf(r + 2, "%c %*d %*d %*d %*d %*d %ld %*u %*u %*u %*u %llu %llu %*d %*d %*d %ld %*d %*d %*u %*u %ld", &p->state, &flags, &u, &k, &nice, &p->rss) >= 5 && !(flags & 0x200000)) {
            p->pid = atoi(s); p->t = u + k; p->nice = (int) nice; p->rss *= pagekb;
            snprintf(p->name, sizeof p->name, "%.*s", (int) (r - c - 1), c + 1);
            for (int i = 0; i < wn; i++) if (was[i].pid == p->pid) { if (p->t >= was[i].t && dt > 0) p->cpu = (double) (p->t - was[i].t) / (double) tick / dt / (double) cpus; break; }
            struct stat st;
            f[strlen(f) - 5] = 0;
            p->uid = stat(f, &st) == 0 ? (int) st.st_uid : -1;
            pn++;
        }
        free(s);
    }
    if (d) closedir(d);
    t0 = t;
}

static char *graph(int w) {   // the last minutes of the processor
    static char b[1024];
    const char *u[] = {"\u2581", "\u2582", "\u2583", "\u2584", "\u2585", "\u2586", "\u2587", "\u2588"};
    char *p = stpcpy(b, LINE);
    int n = now.n < w ? now.n : w;
    for (int i = n; i < w; i++) p = stpcpy(p, u[0]);
    p = stpcpy(p, MAIN);
    for (int i = now.n - n; i < now.n; i++) p = stpcpy(p, u[now.hist[i] * 7 / 100 > 7 ? 7 : now.hist[i] * 7 / 100]);
    strcpy(p, OFF);
    return b;
}

static char *period(long s) {
    static char b[40];
    if (s < 3600) snprintf(b, sizeof b, "%ld min", s / 60); else if (s < 86400) snprintf(b, sizeof b, "%ld h %ld min", s / 3600, s % 3600 / 60); else snprintf(b, sizeof b, "%ld days %ld h", s / 86400, s % 86400 / 3600);
    return b;
}

// The picture of a page with live numbers is renewed every two seconds, and more rarely when nobody has touched it for a while.
static int live(void) { static double last; static int k; double t = clock_s(); if (!last) last = t; k = key(t - last < 120 ? 2000 : 10000); if (k) last = clock_s(); return k; }

static int gauges(int y, int full) {
    int w = cols - 32 > 40 ? 40 : cols - 32 < 6 ? 6 : cols - 32;
    row(y++, GREY "  Processor " OFF "%s " PALE "%3.0f %%", graph(w), now.cpu * 100);
    row(y++, GREY "  Memory    " OFF "%s " PALE "%s " GREY "of %s", bar(w, 1 - (double) now.free / (double) (now.total ? now.total : 1)), size((double) (now.total - now.free) * 1024), size((double) now.total * 1024));
    if (full && now.swap) row(y++, GREY "  Packed    " OFF "%s " PALE "%s", bar(w, (double) (now.swap - now.swapfree) / (double) now.swap), size((double) (now.swap - now.swapfree) * 1024));
    row(y++, GREY "  Disk      " OFF "%s " PALE "%s " GREY "of %s", bar(w, now.disk ? 1 - now.diskfree / now.disk : 0), size(now.disk - now.diskfree), size(now.disk));
    return y;
}

// ---------------------------------------------------------------- 1 programs that run

static int by_memory;
static int order(const void *x, const void *y) {
    const struct proc *a = x, *b = y;
    if (by_memory || a->cpu == b->cpu) return a->rss == b->rss ? a->pid - b->pid : a->rss < b->rss ? 1 : -1;
    return a->cpu < b->cpu ? 1 : -1;
}

static const char *user(int uid) {
    static char n[40];
    char *s = all("/etc/passwd", 65536);
    snprintf(n, sizeof n, "%d", uid);
    for (char *l = strtok(s, "\n"); l; l = strtok(NULL, "\n")) { char a[40]; int u; if (sscanf(l, "%39[^:]:%*[^:]:%d", a, &u) == 2 && u == uid) { strcpy(n, a); break; } }
    free(s);
    return n;
}

static void programs(void) {
    static struct list l;
    int fresh = 1, kept = 0;
    measure(); processes();
    for (;;) {
        if (fresh) {
            measure(); processes();
            qsort(ps, (size_t) pn, sizeof *ps, order);
            empty(&l);
            for (int i = 0; i < pn; i++) {
                char f[40], c[64], *s;
                snprintf(f, sizeof f, "/proc/%d/cmdline", ps[i].pid);
                int fd = open(f, O_RDONLY); char b[400] = ""; ssize_t n = fd < 0 ? 0 : read(fd, b, sizeof b - 1);
                if (fd >= 0) close(fd);
                for (ssize_t k = 0; k + 1 < n; k++) if (!b[k] || b[k] == '\n') b[k] = ' ';
                s = *b ? b : ps[i].name;
                snprintf(c, sizeof c, "%s%5.1f %%" GREY " %7s", ps[i].cpu >= .005 ? MAIN : GREY, ps[i].cpu * 100, size((double) ps[i].rss * 1024));
                char two[600];
                snprintf(two, sizeof two, "%d  %s", ps[i].pid, s);
                add(&l, ps[i].name, two, c, ps[i].pid);
                if (ps[i].pid == kept) l.at = i;
            }
            fresh = 0;
        }
        begin("Programs and load");
        int y = gauges(3, 1);
        row(y++, GREY "  %d programs, up for %s, load %.2f", pn, period(now.uptime), now.load[0]);
        y++;
        draw(&l, y, rows - y - 1);
        end(by_memory ? "Esc Back|p By processor|x End" : "Esc Back|m By memory|x End");
        int k = live();
        if (k == K_NONE) { kept = l.n ? (int) l.i[l.at].v : 0; if (l.at == 0) kept = 0; fresh = 1; continue; }
        k = picked(&l, k);
        if (moved(&l, k)) continue;
        if (k == K_ESC || k == 'q' || k == K_LEFT || k == K_BACK) return;
        if (k == 'm' || k == 'p') { by_memory = k == 'm'; l.at = 0; fresh = 1; }
        if ((k == K_ENTER || k == 'x' || k == K_DEL) && l.n) {
            int pid = (int) l.i[l.at].v, me = pid == 1 || pid == getpid() || pid == getppid();
            char t[900], f[40], st[8] = "";
            struct proc *p = NULL;
            for (int i = 0; i < pn; i++) if (ps[i].pid == pid) p = &ps[i];
            if (!p) continue;
            *st = p->state; snprintf(f, sizeof f, "/proc/%d", pid);
            snprintf(t, sizeof t, "%s\nNumber %d, user %s, %s, priority %d%s", l.i[l.at].b, pid, user(p->uid), *st == 'R' ? "working" : *st == 'T' ? "stopped" : *st == 'D' ? "waits for the disk" : "waits", p->nice, me ? "\nVolt itself needs this one." : "");
            int c = choose(p->name, t, "End it|End it by force|Give it less processor time|Give it more processor time|Back");
            if (c == 0 && !me) { kill(pid, SIGTERM); toast("Asked %s to end", p->name); }
            if (c == 1 && !me) { kill(pid, SIGKILL); toast("%s was ended", p->name); }
            if ((c == 0 || c == 1) && me) toast("This one has to stay");
            if (c == 2 || c == 3) { setpriority(PRIO_PROCESS, (id_t) pid, c == 2 ? 10 : -5); toast("Done"); }
            fresh = 1;
        }
    }
}

// ---------------------------------------------------------------- 2 files

static char here[PATH_MAX], held[PATH_MAX];
static int moving, hidden;

struct entry { char name[256]; struct stat s; int dir; };
static int names(const void *x, const void *y) { const struct entry *a = x, *b = y; return a->dir != b->dir ? b->dir - a->dir : strcasecmp(a->name, b->name); }

static void files(void) {
    static struct list l;
    char from[256] = "", path[PATH_MAX + 300];
    if (!*here && !getcwd(here, sizeof here)) strcpy(here, "/root");
    int fresh = 1;
    for (;;) {
        if (fresh) {
            DIR *d = opendir(here);
            if (!d) { toast("%s cannot be opened: %s", here, strerror(errno)); strcpy(here, "/"); d = opendir(here); }
            struct entry *e = NULL;
            int n = 0, max = 0;
            for (struct dirent *f; d && (f = readdir(d)); ) {
                if (!strcmp(f->d_name, ".") || !strcmp(f->d_name, "..") || (*f->d_name == '.' && !hidden)) continue;
                if (n == max) e = realloc(e, sizeof *e * (size_t) (max = max * 2 + 64));
                snprintf(e[n].name, sizeof e[n].name, "%s", f->d_name);
                snprintf(path, sizeof path, "%s/%s", here, f->d_name);
                if (lstat(path, &e[n].s)) continue;
                struct stat t;
                e[n].dir = S_ISDIR(e[n].s.st_mode) || (S_ISLNK(e[n].s.st_mode) && stat(path, &t) == 0 && S_ISDIR(t.st_mode));
                n++;
            }
            if (d) closedir(d);
            if (n) qsort(e, (size_t) n, sizeof *e, names);
            empty(&l);
            l.at = 0;
            if (strcmp(here, "/")) add(&l, "..", "one folder up", "", -1);
            for (int i = 0; i < n; i++) {
                char a[600], b[300], when[32];
                time_t t = e[i].s.st_mtime;
                strftime(when, sizeof when, time(NULL) - t < 86400 * 300 ? "%d %b %H:%M" : "%d %b %Y", localtime(&t));
                const char *c = e[i].dir ? MAIN : S_ISLNK(e[i].s.st_mode) ? "\033[38;2;110;200;255m" : e[i].s.st_mode & 0111 ? "\033[38;2;255;214;120m" : PALE;
                snprintf(a, sizeof a, "%s%s%s", c, e[i].name, e[i].dir ? "/" : "");
                snprintf(b, sizeof b, "%s", when);
                add(&l, a, b, e[i].dir ? "" : size((double) e[i].s.st_size), i);
                l.i[l.n - 1].v = e[i].dir ? 1 : S_ISREG(e[i].s.st_mode) ? 2 : 3;
                if (!strcmp(e[i].name, from)) l.at = l.n - 1;
            }
            free(e);
            fresh = 0; *from = 0;
        }
        struct statvfs v;
        begin("Files");
        row(3, "  " PALE "%s", cut(here, cols - 4));
        int places = 0;
        char p[300];
        snprintf(p, sizeof p, "  %sh" GREY " Home   %s/" GREY " All   ", MAIN, MAIN);
        zone(4, 2, 9, 'h'); zone(4, 10, 16, '/');
        if (access("/sdcard", F_OK) == 0) { snprintf(p + strlen(p), sizeof p - strlen(p), "%ss" GREY " Phone   ", MAIN); zone(4, 17, 25, 's'); places = 1; }
        if (*held) { const char *b = strrchr(held, '/'); snprintf(p + strlen(p), sizeof p - strlen(p), "%sp" GREY " Put %s here", MAIN, cut(b ? b + 1 : held, width(b ? b + 1 : held) > cols - 40 ? cols - 40 : width(b ? b + 1 : held))); zone(4, places ? 26 : 17, cols, 'p'); }
        else if (statvfs(here, &v) == 0) snprintf(p + strlen(p), sizeof p - strlen(p), "%s free", size((double) v.f_bavail * v.f_frsize));
        row(4, "%s", p);
        draw(&l, 6, rows - 7);
        if (!l.n) row(6, GREY "   This folder is empty.");
        end(cols < 56 ? "Esc Back|n New|. Hidden" : "Esc Back|Enter Open|n New|e Edit|r Rename|c Copy|m Move|d Delete|. Hidden");
        int k = picked(&l, key(-1));
        if (moved(&l, k)) continue;
        char *name = NULL; int kind = 0;
        if (l.n) { kind = (int) l.i[l.at].v; name = l.i[l.at].a; while (*name == 27) name = strchr(name, 'm') + 1; }
        char file[300] = "";
        if (name && kind > 0) { snprintf(file, sizeof file, "%s", name); if (kind == 1) file[strlen(file) - 1] = 0; }
        snprintf(path, sizeof path, "%s/%s", strcmp(here, "/") ? here : "", file);
        if (k == K_ESC || k == 'q') return;
        if (k == 'h') { strcpy(here, getenv("HOME") ? getenv("HOME") : "/root"); fresh = 1; continue; }
        if (k == '/') { strcpy(here, "/"); fresh = 1; continue; }
        if (k == 's' && places) { strcpy(here, "/sdcard"); fresh = 1; continue; }
        if (k == '.') { hidden = !hidden; snprintf(from, sizeof from, "%.255s", file); fresh = 1; continue; }
        if (k == K_BACK || k == K_LEFT || ((k == K_ENTER || k == K_RIGHT) && kind == -1)) {   // up, with the mark on where we came from
            char *s = strrchr(here, '/');
            if (s && strcmp(here, "/")) { snprintf(from, sizeof from, "%.255s", s + 1); *s = 0; if (!*here) strcpy(here, "/"); fresh = 1; }
            continue;
        }
        if (k == 'n') {
            char b[200] = "";
            int c = choose("New", here, "A text file|A folder");
            if (c >= 0 && ask(c ? "New folder" : "New text file", "What should it be called?", b, sizeof b, 0)) {
                snprintf(path, sizeof path, "%s/%s", strcmp(here, "/") ? here : "", b);
                if (c) { if (mkdir(path, 0755)) toast("Not possible: %s", strerror(errno)); }
                else { char cmd[PATH_MAX * 2]; snprintf(cmd, sizeof cmd, "nano %s", quote(path)); ui_close(); if (system(cmd)) { } ui_open(); }
                snprintf(from, sizeof from, "%s", b); fresh = 1;
            }
            continue;
        }
        if (k == 'p' && *held) {
            const char *b = strrchr(held, '/');
            char cmd[PATH_MAX * 4], to[PATH_MAX + 300];
            snprintf(to, sizeof to, "%s/%s", strcmp(here, "/") ? here : "", b ? b + 1 : held);
            if (!strcmp(to, held)) { toast("It is here already"); continue; }
            if (!strncmp(to, held, strlen(held)) && to[strlen(held)] == '/') { toast("A folder cannot go into itself"); continue; }
            if (access(to, F_OK) == 0 && choose("It exists already", to, "Replace it|Leave it") != 0) continue;
            snprintf(cmd, sizeof cmd, "%s -- %s %s/ 2>/dev/null", moving ? "mv -f" : "cp -a", quote(held), quote(here));
            begin("Files"); row(4, PALE "  %s, this can take a moment", moving ? "Moving" : "Copying"); end("");
            if (system(cmd)) toast("It did not work. Is there enough room?"); else { snprintf(from, sizeof from, "%.255s", b ? b + 1 : held); if (moving) *held = 0; }
            fresh = 1;
            continue;
        }
        if (!*file) continue;
        if (kind == 1 && (k == K_ENTER || k == K_RIGHT)) { if (strlen(path) < sizeof here) strcpy(here, path); fresh = 1; continue; }
        if (k == K_ENTER || k == K_RIGHT) {
            struct stat s;
            char t[900];
            stat(path, &s);
            snprintf(t, sizeof t, "%s\n%s, belongs to %s, rights %o", path, size((double) s.st_size), user((int) s.st_uid), s.st_mode & 07777);
            int c = choose(file, t, s.st_mode & 0111 ? "Read|Edit|Rename|Copy|Move|Delete|Run it" : "Read|Edit|Rename|Copy|Move|Delete|Allow it to run");
            k = c < 0 ? 0 : "verCmdx"[c];
            if (k == 'C') k = 'c';
            if (k == 'x') {
                if (s.st_mode & 0111) { char cmd[PATH_MAX * 2 + 40]; snprintf(cmd, sizeof cmd, "cd %s && %s", quote(here), quote(path)); outside(file, cmd, 1); }
                else { chmod(path, s.st_mode | 0111); toast("It can be run now"); }
                snprintf(from, sizeof from, "%.255s", file); fresh = 1;
            }
        }
        if (k == 'v') {
            char *s = all(path, 1 << 20);
            int odd = 0;
            for (char *q = s; *q && q < s + 2000; q++) if ((unsigned char) *q < 32 && *q != '\n' && *q != '\t' && *q != '\r') { if (*q == 27) continue; odd++; }
            if (odd) { free(s); char cmd[PATH_MAX * 2]; snprintf(cmd, sizeof cmd, "hexdump -C %s | head -4000 > /tmp/.volt-view", quote(path)); if (system(cmd)) { } s = all("/tmp/.volt-view", 1 << 19); unlink("/tmp/.volt-view"); }
            for (char *q = s; *q; q++) if (*q == '\t') *q = ' '; else if (*q == '\r' || *q == 27) *q = ' ';
            view(file, *s ? s : "This file is empty.", 0);
            free(s);
        }
        if (k == 'e') { char cmd[PATH_MAX * 2]; snprintf(cmd, sizeof cmd, "nano %s", quote(path)); ui_close(); if (system(cmd)) { } ui_open(); snprintf(from, sizeof from, "%.255s", file); fresh = 1; }
        if (k == 'r') {
            char b[256], to[PATH_MAX + 300];
            snprintf(b, sizeof b, "%.255s", file);
            if (ask("Rename", file, b, sizeof b, 0) && strcmp(b, file)) {
                snprintf(to, sizeof to, "%s/%s", strcmp(here, "/") ? here : "", b);
                if (access(to, F_OK) == 0) toast("There is something with this name already");
                else if (strchr(b, '/') || rename(path, to)) toast("Not possible: %s", strchr(b, '/') ? "a name has no /" : strerror(errno));
                else snprintf(from, sizeof from, "%s", b);
                fresh = 1;
            }
        }
        if (k == 'c' || k == 'm') { snprintf(held, sizeof held, "%.4095s", path); moving = k == 'm'; toast("Go to the folder it should %s, then p", moving ? "move to" : "be copied to"); }
        if (k == 'd' || k == K_DEL) {
            char t[900], cmd[PATH_MAX * 2];
            snprintf(t, sizeof t, "%s\n%s", path, kind == 1 ? "The folder and everything in it will be gone." : "It will be gone, there is no way back.");
            if (choose("Delete?", t, "Delete|Keep") == 0) {
                snprintf(cmd, sizeof cmd, "rm -rf -- %s", quote(path));
                if (!strcmp(path, "/sdcard") || !strcmp(path, "/disk") || !strcmp(path, "/proc") || !strcmp(path, "/sys") || !strcmp(path, "/dev") || !strcmp(path, "/run")) toast("This one has to stay");
                else if (system(cmd)) toast("Not everything could be deleted");
                fresh = 1;
            }
        }
    }
}

// ---------------------------------------------------------------- 3 network

static void owner(const char *inode, char *b, size_t n) {   // which program holds this connection
    char want[40], p[320], t[64];
    snprintf(want, sizeof want, "socket:[%s]", inode);
    *b = 0;
    DIR *d = opendir("/proc");
    for (struct dirent *e; d && !*b && (e = readdir(d)); ) {
        if (!isdigit((unsigned char) *e->d_name)) continue;
        snprintf(p, sizeof p, "/proc/%s/fd", e->d_name);
        DIR *f = opendir(p);
        for (struct dirent *x; f && (x = readdir(f)); ) {
            snprintf(p, sizeof p, "/proc/%.20s/fd/%.20s", e->d_name, x->d_name);
            ssize_t r = readlink(p, t, sizeof t - 1);
            if (r > 0) { t[r] = 0; if (!strcmp(t, want)) { snprintf(p, sizeof p, "/proc/%.20s/comm", e->d_name); get(p, b, n); break; } }
        }
        if (f) closedir(f);
    }
    if (d) closedir(d);
}

static void listeners(struct list *l) {
    static const char *f[] = {"/proc/net/tcp", "/proc/net/tcp6", "/proc/net/udp", "/proc/net/udp6"};
    char seen[4096] = "";
    for (int i = 0; i < 4; i++) {
        char *s = all(f[i], 1 << 18), *save = NULL;
        for (char *x = strtok_r(s, "\n", &save); x; x = strtok_r(NULL, "\n", &save)) {
            char addr[40], inode[24], a[80], b[120], who[40], tag[24]; unsigned port, state;
            if (sscanf(x, " %*d: %39[0-9A-F]:%x %*x:%*x %x %*x:%*x %*x:%*x %*x %*d %*d %23s", addr, &port, &state, inode) != 4 || state != (i < 2 ? 10u : 7u)) continue;
            snprintf(tag, sizeof tag, "|%s%u|", i < 2 ? "t" : "u", port);
            if (strstr(seen, tag) || (i > 1 && port == 68)) continue;
            snprintf(seen + strlen(seen), sizeof seen - strlen(seen), "%s", tag);
            owner(inode, who, sizeof who);
            int local = !strcmp(addr, "0100007F") || !strcmp(addr, "00000000000000000000000001000000");
            snprintf(a, sizeof a, "Port %u", port);
            snprintf(b, sizeof b, "%s%s%s", *who ? who : "unknown", i < 2 ? "" : ", UDP", local ? ", only for this machine" : "");
            add(l, a, b, "", port);
        }
        free(s);
    }
}

static void network(void) {
    static struct list l;
    char result[80] = "", dns[200] = "", *s = all("/etc/resolv.conf", 4096);
    for (char *x = strtok(s, "\n"); x; x = strtok(NULL, "\n")) { char a[60]; if (sscanf(x, "nameserver %59s", a) == 1) snprintf(dns + strlen(dns), sizeof dns - strlen(dns), "%s%s", *dns ? ", " : "", a); }
    free(s);
    FILE *test = NULL;
    double t0 = 0;
    for (;;) {
        measure();
        empty(&l); listeners(&l);
        if (!*result && !test) { test = popen("wget -q -T 6 -O /dev/null http://dl-cdn.alpinelinux.org/alpine/last-updated 2>&1; echo $?", "r"); t0 = clock_s(); if (test) fcntl(fileno(test), F_SETFL, O_NONBLOCK); }
        begin("Network");
        int y = 3;
        const char *proxy = getenv("http_proxy"), *ssh = getenv("VOLT_SSH");
        row(y++, GREY "  This machine " PALE "%s", *now.ip ? now.ip : "no address");
        row(y++, GREY "  The phone    " PALE "10.0.2.2" GREY ", also as \"phone\"");
        row(y++, GREY "  Names from   " PALE "%s", dns);
        if (proxy) row(y++, GREY "  Proxy        " PALE "%s", proxy);
        row(y++, GREY "  Internet     %s%s", strstr(result, "works") ? MAIN : *result ? WARN : GREY, *result ? result : "looking\u2026");
        row(y++, GREY "  Right now    " PALE "\u2193 %s/s  \u2191 %s/s", size(now.down), size(now.up));
        y++;
        row(y++, BOLD PALE "  Programs others can connect to");
        if (!l.n) row(y, GREY "  None at the moment.");
        draw(&l, y, rows - y - 3);
        if (ssh) row(rows - 2, GREY "  From the phone: " PALE "ssh -p %s root@127.0.0.1", ssh);
        else row(rows - 2, GREY "  Port 22 opens with SSH, under Users and SSH.");
        end("Esc Back|t Test|c Connections|l Look up");
        int k = test ? key(300) : live();
        if (test) {
            char b[16];
            ssize_t n = read(fileno(test), b, sizeof b - 1);
            if (n > 0) { b[n] = 0; if (atoi(b) == 0 && isdigit((unsigned char) b[n - 2])) snprintf(result, sizeof result, "works (%.0f ms)", (clock_s() - t0) * 1000); else strcpy(result, "no answer. Is the phone online?"); }
            if (n >= 0) { pclose(test); test = NULL; }
        }
        k = picked(&l, k);
        if (moved(&l, k)) continue;
        if (k == K_ESC || k == 'q' || k == K_LEFT || k == K_BACK) { if (test) pclose(test); return; }
        if (k == 't' && !test) { *result = 0; tell("names"); }
        if (k == 'c') { FILE *f = popen("netstat -tun | tail -n +3 | awk '{print $5 \"  \" $6}' | sort | uniq", "r"); char b[8192] = ""; size_t n = f ? fread(b, 1, sizeof b - 1, f) : 0; b[n] = 0; if (f) pclose(f); view("Open connections", *b ? b : "There are none.", 0); }
        if (k == 'l') { char b[200] = ""; if (ask("Look up a name", "Which computer or web site?", b, sizeof b, 0)) { char c[600]; snprintf(c, sizeof c, "nslookup %s", quote(b)); outside(b, c, 1); } }
    }
}

// ---------------------------------------------------------------- 4 packages

static char *installed;   // all names, each between line breaks

static void learn(void) {
    free(installed);
    char *s = all("/lib/apk/db/installed", 1 << 24);
    if (!*s) { free(s); s = all("/usr/lib/apk/db/installed", 1 << 24); }
    installed = malloc(strlen(s) + 3);
    char *p = installed;
    *p++ = '\n';
    for (char *l = s; l && *l; ) { char *e = strchr(l, '\n'); size_t n = e ? (size_t) (e - l) : strlen(l); if (!strncmp(l, "P:", 2)) { memcpy(p, l + 2, n - 2); p += n - 2; *p++ = '\n'; } l = e ? e + 1 : NULL; }
    *p = 0;
    free(s);
}

static int there(const char *name) { char b[200]; snprintf(b, sizeof b, "\n%s\n", name); return strstr(installed, b) != NULL; }

static int index_there(void) {   // the list of all packages: fetched once, and again when it is old
    DIR *d = opendir("/var/cache/apk");
    int ok = 0;
    for (struct dirent *e; d && (e = readdir(d)); ) if (!strncmp(e->d_name, "APKINDEX", 8)) ok = 1;
    if (d) closedir(d);
    return ok || outside("Fetching the list of packages", "apk update", 0) == 0;
}

static void one_package(const char *name, const char *text) {
    char c[600];
    int is = there(name);
    int k = choose(name, *text ? text : "A program for Volt.", is ? "Remove|What is in it|Back" : "Install|More about it|Back");
    if (k == 0) { snprintf(c, sizeof c, "apk %s %s", is ? "del" : "add", quote(name)); outside(is ? "Removing" : "Installing", c, 1); learn(); }
    if (k == 1) { snprintf(c, sizeof c, is ? "apk info -L %s | tail -n +2" : "apk info -dws %s", quote(name)); FILE *f = popen(c, "r"); char *b = calloc(1, 1 << 18); if (f) { b[fread(b, 1, (1 << 18) - 1, f)] = 0; pclose(f); } view(name, *b ? b : "Nothing to show.", 0); free(b); }
}

static void mark(struct list *l) {
    char m[48];
    snprintf(m, sizeof m, "%s\u25cf", MAIN);
    for (int i = 0; i < l->n; i++) { free(l->i[i].c); l->i[i].c = strdup(there(l->i[i].a) ? m : " "); }
}

static void found(const char *title, struct list *l) {   // a list of packages to pick from
    mark(l);
    for (l->at = l->top = 0;;) {
        begin(title);
        row(3, GREY "  %d packages, " "%s\u25cf" GREY " is installed", l->n, MAIN);
        draw(l, 5, rows - 6);
        if (!l->n) row(5, PALE "  Nothing was found. Try a shorter word.");
        end("Esc Back|Enter Open");
        int k = picked(l, key(-1));
        if (moved(l, k)) continue;
        if (k == K_ESC || k == 'q' || k == K_LEFT || k == K_BACK) return;
        if ((k == K_ENTER || k == K_RIGHT) && l->n) { one_package(l->i[l->at].a, l->i[l->at].b ? l->i[l->at].b : ""); mark(l); }
    }
}

static int better(const void *x, const void *y) { const struct item *a = x, *b = y; return a->v != b->v ? (a->v < b->v ? -1 : 1) : strcmp(a->a, b->a); }

static void search(void) {
    static struct list l;
    char b[80] = "";
    if (!ask("Search for packages", "A word such as python, editor or music.", b, sizeof b, 0) || !index_there()) return;
    empty(&l);
    begin("Packages"); row(4, PALE "  Looking for %s", b); end("");
    char *list = packages_all(), *rest = list;
    size_t n = strlen(b);
    for (char *x; (x = strsep(&rest, "\n")) && l.n < 3000; ) {
        char *what = strchr(x, '\t'), *cmds = what ? strchr(what + 1, '\t') : NULL;
        if (!cmds) continue;
        *what++ = 0; *cmds++ = 0;
        // first the name itself, then names that begin with the word, names with it, commands, descriptions
        int rank = !strcasecmp(x, b) ? 0 : !strncasecmp(x, b, n) ? 1 : strcasestr(x, b) ? 2 : strcasestr(cmds, b) ? 3 : strcasestr(what, b) ? 4 : -1;
        if (rank >= 0) add(&l, x, what, " ", rank * 1000L + (long) strlen(x));
    }
    free(list);
    if (l.n) qsort(l.i, (size_t) l.n, sizeof *l.i, better);
    found(b, &l);
}

static void packages(void) {
    static struct list l;
    learn();
    for (;;) {
        int n = 0;
        for (char *p = installed; *p; p++) n += *p == '\n';
        char t[120];
        snprintf(t, sizeof t, "%d are installed. Alpine Linux has some 28000 more, all free.", n - 1);
        switch (choose("Packages", t, "Search|Good to have|What is installed|Bring everything up to date")) {
            case 0: search(); break;
            case 1: {
                empty(&l);
                char *s = all("/usr/lib/volt/picks", 65536), *save = NULL;
                for (char *x = strtok_r(s, "\n", &save); x; x = strtok_r(NULL, "\n", &save)) { char *d = strchr(x, ' '); if (*x == '#' || !d) continue; *d++ = 0; while (*d == ' ') d++; add(&l, x, d, " ", 0); }
                free(s);
                if (index_there()) found("Good to have", &l);
                break; }
            case 2: {   // what the user asked for, not what came along
                empty(&l);
                char *s = all("/etc/apk/world", 65536), *save = NULL;
                for (char *x = strtok_r(s, "\n", &save); x; x = strtok_r(NULL, "\n", &save)) { x[strcspn(x, "<>=~@")] = 0; add(&l, x, "", " ", 0); }
                free(s);
                s = all("/lib/apk/db/installed", 1 << 24);   // their descriptions
                for (int i = 0; i < l.n; i++) { char w[200]; snprintf(w, sizeof w, "\nP:%s\n", l.i[i].a); char *p = strstr(s, w), *q = p ? strstr(p + 1, "\nT:") : NULL; if (q) { free(l.i[i].b); l.i[i].b = strndup(q + 3, strcspn(q + 3, "\n")); } }
                free(s);
                found("Installed", &l);
                break; }
            case 3: outside("Bringing everything up to date", "apk update && apk upgrade", 1); learn(); break;
            default: return;
        }
    }
}

// ---------------------------------------------------------------- 5 services

struct serv { char name[40], on[8], state[16], cmd[400]; int pid, fails; long since; };

static int service_list(struct serv *v, int max) {
    char *s = all("/run/volt/services", 65536), *save = NULL;
    int n = 0;
    for (char *x = strtok_r(s, "\n", &save); x && n < max; x = strtok_r(NULL, "\n", &save))
        if (sscanf(x, "%39[^\t]\t%7[^\t]\t%15[^\t]\t%d\t%ld\t%d\t%399[^\n]", v[n].name, v[n].on, v[n].state, &v[n].pid, &v[n].since, &v[n].fails, v[n].cmd) == 7) n++;
    free(s);
    return n;
}

static void new_service(void) {   // the usual ones are known, with the options that keep them in the foreground
    char *s = all("/usr/lib/volt/daemons", 16384), *save = NULL, names[900] = "", *found_n[14], *found_c[14];
    int n = 0;
    for (char *x = strtok_r(s, "\n", &save); x && n < 13; x = strtok_r(NULL, "\n", &save)) {   // name program command
        char *p = strchr(x, ' '), *c = p ? strchr(p + 1, ' ') : NULL;
        if (*x == '#' || !c) continue;
        *p++ = 0; *c++ = 0;
        if (!have(p)) continue;
        struct serv v[48]; int m = service_list(v, 48), dup = 0;
        for (int i = 0; i < m; i++) dup |= !strcmp(v[i].name, x);
        if (dup) continue;
        found_n[n] = x; found_c[n++] = c;
        snprintf(names + strlen(names), sizeof names - strlen(names), "%s|", x);
    }
    strcat(names, "Another command");
    int c = choose("New service", n ? "These are installed and can run all the time." : "A service is a program that runs all the time, such as a web server. Install one under Packages, or give a command.", names);
    if (c >= 0 && c < n) { service_line(found_n[c], "on", found_c[c]); toast("%s starts with Volt from now on", found_n[c]); }
    if (c == n) {
        char a[32] = "", b[300] = "";
        if (ask("New service", "A short name for it, without spaces.", a, sizeof a, 0) && ask(a, "The command. It has to stay in the foreground, so that Volt can watch over it.", b, sizeof b, 0)) {
            for (char *p = a; *p; p++) if (!isalnum((unsigned char) *p) && !strchr("._-", *p)) *p = '-';
            service_line(a, "on", b);
            toast("%s starts with Volt from now on", a);
        }
    }
    free(s);
}

static void services(void) {
    static struct list l;
    struct serv v[48];
    for (;;) {
        int n = service_list(v, 48), at = l.at;
        struct sysinfo si; sysinfo(&si);
        empty(&l);
        for (int i = 0; i < n; i++) {
            char c[80], b[500];
            int run = !strcmp(v[i].state, "runs"), bad = !strcmp(v[i].state, "failed") || (!strcmp(v[i].state, "waits") && v[i].fails > 1);
            snprintf(c, sizeof c, "%s%s", run ? MAIN : bad ? BAD : GREY, run ? "\u25cf runs" : bad ? "\u25cf fails" : !strcmp(v[i].state, "waits") ? "\u25cf starts" : "\u25cb off");
            snprintf(b, sizeof b, "%s, %s", !strcmp(v[i].on, "on") ? "starts with Volt" : "only when asked", v[i].cmd);
            add(&l, v[i].name, b, c, i);
        }
        add(&l, "+ New service", "a program that runs all the time", "", -1);
        l.at = at;
        begin("Services");
        row(3, GREY "  Programs that Volt starts and watches over.");
        draw(&l, 5, rows - 6);
        end("Esc Back|Enter Open|n New");
        int k = picked(&l, live());
        if (moved(&l, k)) continue;
        if (k == K_ESC || k == 'q' || k == K_LEFT || k == K_BACK) return;
        if (k == 'n' || ((k == K_ENTER || k == K_RIGHT) && l.i[l.at].v < 0)) { new_service(); continue; }
        if (k == K_ENTER || k == K_RIGHT) {
            struct serv *x = &v[l.i[l.at].v];
            int run = x->pid > 0, on = !strcmp(x->on, "on");
            char t[900], o[200], f[80];
            snprintf(t, sizeof t, "%s\n%s%s%s", x->cmd, run ? "Runs for " : "Does not run", run ? period(si.uptime - x->since) : "", x->fails > 1 ? ". It has ended several times, the log may say why." : "");
            snprintf(o, sizeof o, "%s|%s|What it says (log)|Remove from this list", run ? "Start again" : "Start now", on ? "Switch off" : "Always start with Volt");
            snprintf(f, sizeof f, "/var/log/volt/%s.log", x->name);
            int c = choose(x->name, t, o);
            if (c == 0) { tell("%s %s", run ? "restart" : "start", x->name); toast("Done"); }
            if (c == 1) { service_line(x->name, on ? "off" : "on", NULL); if (on) tell("stop %s", x->name); toast(on ? "%s is off" : "%s starts with Volt from now on", x->name); }
            if (c == 2) { char *s = all(f, 1 << 18); for (char *q = s; *q; q++) if (*q == '\t' || *q == '\r' || *q == 27) *q = ' '; view(x->name, *s ? s : "It has not said anything yet.", 1); free(s); }
            if (c == 3 && choose("Remove?", "The program itself stays installed.", "Remove|Keep") == 0) service_line(x->name, "off", "");
        }
    }
}

// ---------------------------------------------------------------- 6 storage

static void biggest(void) {
    static struct list l;
    char at[PATH_MAX] = "/", line[PATH_MAX + 40];
    for (;;) {
        begin("What takes up room"); row(4, PALE "  Adding up %s", cut(at, cols - 14)); end("");
        char c[PATH_MAX * 2];
        snprintf(c, sizeof c, "cd %s && { ls -A | while read -r f; do case \"$PWD/$f\" in //proc|//sys|//dev|//run|//disk|//sdcard|//tmp) ;; *) du -skx \"$f\" 2>/dev/null ;; esac; done; } | sort -rn | head -60", quote(at));
        FILE *f = popen(c, "r");
        empty(&l);
        while (f && fgets(line, sizeof line, f)) { char *t = strchr(line, '\t'); if (!t) continue; *t++ = 0; t[strcspn(t, "\n")] = 0; add(&l, t, NULL, size(atof(line) * 1024), 0); }
        if (f) pclose(f);
        for (int done = 0; !done; ) {
            begin("What takes up room");
            row(3, "  " PALE "%s", cut(at, cols - 4));
            draw(&l, 5, rows - 6);
            end("Esc Back|Enter Open");
            int k = picked(&l, key(-1));
            if (moved(&l, k)) continue;
            if (k == K_ESC || k == 'q') return;
            if (k == K_BACK || k == K_LEFT) { char *s = strrchr(at, '/'); if (!strcmp(at, "/")) return; if (s == at) s[1] = 0; else *s = 0; done = 1; }
            if ((k == K_ENTER || k == K_RIGHT) && l.n) {
                char p[PATH_MAX + 300]; struct stat s;
                snprintf(p, sizeof p, "%s/%s", strcmp(at, "/") ? at : "", l.i[l.at].a);
                if (stat(p, &s) == 0 && S_ISDIR(s.st_mode) && strlen(p) < sizeof at) { strcpy(at, p); done = 1; } else toast("This is a file. Files can delete it.");
            }
        }
    }
}

static void storage(void) {
    for (;;) {
        measure();
        char t[300];
        const char *kept = getenv("VOLT_KEPT");
        snprintf(t, sizeof t, "%s of %s in use, %s free.%s", size(now.disk - now.diskfree), size(now.disk), size(now.diskfree), kept && *kept == '0' ? " This machine has no disk: what you change is gone when it is switched off." : " The app can make this disk bigger.");
        switch (choose("Storage", t, "What takes up room|Tidy up|Give free space back to the phone|Start fresh")) {
            case 0: biggest(); break;
            case 1: {
                double before = now.diskfree;
                if (system("rm -rf /var/cache/apk/* /var/cache/volt /var/log/volt/*.1 ~/.cache 2>/dev/null; find /tmp -mindepth 1 -maxdepth 1 -mtime +1 -exec rm -rf {} + 2>/dev/null; sync")) { }
                measure();
                toast("%s more free", size(now.diskfree > before ? now.diskfree - before : 0));
                break; }
            case 2: toast(system("fstrim /disk 2>/dev/null") ? "The app does not support this yet" : "Done. The phone has the space back."); break;
            case 3:
                if (choose("Start fresh?", "Removes all programs you installed and all settings, and starts Volt again as on the first day.\nYour files in the home folder stay.", "Start fresh|Leave it") == 0) { put("/disk/system/fresh", "\n"); tell("reboot"); ui_close(); puts("  Volt starts again."); pause(); }
                break;
            default: return;
        }
    }
}

// ---------------------------------------------------------------- 7 users and SSH

static int password_set(const char *who) {
    char *s = all("/etc/shadow", 65536), w[60];
    snprintf(w, sizeof w, "\n%s:$", who);
    int r = strstr(s, w) != NULL || !strncmp(s, w + 1, strlen(w) - 1);
    free(s);
    return r;
}

static int password(const char *who) {
    char a[100] = "", b[100] = "", t[120];
    snprintf(t, sizeof t, "A new password for %s.", who);
    if (!ask("Password", t, a, sizeof a, 1)) return 0;
    if (!ask("Password", "Once more, to be sure.", b, sizeof b, 1)) return 0;
    if (strcmp(a, b)) { toast("The two were not the same"); return 0; }
    FILE *f = popen("chpasswd >/dev/null 2>&1", "w");
    if (f) fprintf(f, "%s:%s\n", who, a);
    memset(a, 0, sizeof a); memset(b, 0, sizeof b);
    int ok = f && pclose(f) == 0;
    toast(ok ? "The password is set" : "That did not work");
    return ok;
}

static int ssh_on(void) { struct serv v[48]; int n = service_list(v, 48); for (int i = 0; i < n; i++) if (!strcmp(v[i].name, "ssh")) return !strcmp(v[i].on, "on"); return 0; }

static void ssh(void) {
    if (ssh_on()) { service_line("ssh", "off", NULL); tell("stop ssh"); toast("SSH is off"); return; }
    if (!password_set("root")) {
        if (choose("SSH needs a password", "Anyone who can reach this machine could log in otherwise. Choose a password for root.", "Set a password|Back") != 0 || !password("root")) return;
    }
    if (!have("dropbear") && !have("sshd")) outside("Installing the SSH server", "apk add dropbear", 0);
    if (have("dropbear")) service_line("ssh", "on", "/usr/sbin/dropbear -F -E -R -p 22");
    else if (have("sshd")) { if (system("ssh-keygen -A >/dev/null 2>&1; mkdir -p /var/empty")) { } service_line("ssh", "on", "/usr/sbin/sshd -D -e -o PermitRootLogin=yes"); }
    else { toast("Without the package there is no SSH"); return; }
    const char *p = getenv("VOLT_SSH");
    char t[300];
    if (p) snprintf(t, sizeof t, "SSH is on.\nFrom a program on the phone: ssh -p %s root@127.0.0.1", p);
    else snprintf(t, sizeof t, "SSH is on, at port 22 of this machine.\nThe app decides whether the phone and others can reach it.");
    choose("SSH", t, "Good");
}

static void users(void) {
    static struct list l;
    for (;;) {
        int at = l.at;
        empty(&l);
        char b[300], c[60];
        int on = ssh_on();
        snprintf(c, sizeof c, "%s%s", on ? MAIN : GREY, on ? "\u25cf on" : "\u25cb off");
        add(&l, "SSH", "log in from another program or computer", c, -2);
        char *s = all("/etc/passwd", 65536), *save = NULL;
        for (char *x = strtok_r(s, "\n", &save); x; x = strtok_r(NULL, "\n", &save)) {
            char n[60], h[200]; int u;
            if (sscanf(x, "%59[^:]:%*[^:]:%d:%*d:%*[^:]:%199[^:]", n, &u, h) != 3 && sscanf(x, "%59[^:]:%*[^:]:%d:%*d::%199[^:]", n, &u, h) != 3) continue;
            if (u && (u < 1000 || u > 60000)) continue;
            snprintf(b, sizeof b, "%s, files in %s", u ? "may change its own files" : "may do everything", h);
            add(&l, n, b, password_set(n) ? "password" : "no password", u);
        }
        free(s);
        add(&l, "+ New user", "for somebody else, or for trying things out safely", "", -1);
        l.at = at;
        begin("Users and SSH");
        draw(&l, 4, rows - 5);
        end("Esc Back|Enter Open|n New user");
        int k = picked(&l, key(-1));
        if (moved(&l, k)) continue;
        if (k == K_ESC || k == 'q' || k == K_LEFT || k == K_BACK) return;
        long v = l.i[l.at].v;
        if (k == 'n') v = -1; else if (k != K_ENTER && k != K_RIGHT) continue;
        if (v == -2) ssh();
        else if (v == -1) {
            char n[32] = "", cmd[200];
            if (!ask("New user", "A short name in small letters.", n, sizeof n, 0)) continue;
            int ok = isalpha((unsigned char) *n);
            for (char *p = n; *p; p++) { *p = (char) tolower((unsigned char) *p); if (!isalnum((unsigned char) *p) && !strchr("_-", *p)) ok = 0; }
            if (!ok) { toast("Only letters and digits, beginning with a letter"); continue; }
            snprintf(cmd, sizeof cmd, "adduser -D -s /bin/bash %s >/dev/null 2>&1", n);
            if (system(cmd)) { toast("This name is taken or not possible"); continue; }
            password(n);
        } else {
            char who[60], t[200], o[200], cmd[300];
            snprintf(who, sizeof who, "%.59s", l.i[l.at].a);
            snprintf(t, sizeof t, "%s", v ? "To work as this user type: su - and the name." : "This is you. root is the user that may do everything.");
            snprintf(o, sizeof o, "Set the password%s", v ? "|Delete this user and its files" : "");
            int a = choose(who, t, o);
            if (a == 0) password(who);
            if (a == 1 && choose("Delete?", "The user and all of its files will be gone.", "Delete|Keep") == 0) { snprintf(cmd, sizeof cmd, "deluser --remove-home %s >/dev/null 2>&1", quote(who)); toast(system(cmd) ? "That did not work" : "%s is gone", who); }
        }
    }
}

// ---------------------------------------------------------------- 8 settings, 9 help, 0 power

static void settings(void) {
    for (;;) {
        char h[65] = "", t[200];
        gethostname(h, sizeof h);
        snprintf(t, sizeof t, "This machine is called %s.%s%s", h, getenv("VOLT_ZONE") ? " Its clock follows the phone: " : "", getenv("VOLT_ZONE") ? getenv("VOLT_ZONE") : "");
        switch (choose("Settings", t, "Colour|Name of this machine|Own commands at the start|My shell settings")) {
            case 0: {
                static const char *c[] = {"44;246;179", "110;200;255", "255;190;92", "255;130;170", "190;150;255", "226;232;235"};
                int k = choose("Colour", "For the prompt and for this panel.", "Mint|Ice|Amber|Rose|Violet|White");
                if (k >= 0) { setting("VOLT_MAIN", c[k]); look(); toast("New shells use it too"); }
                break; }
            case 1: {
                char b[64];
                snprintf(b, sizeof b, "%.63s", h);
                if (ask("Name of this machine", "Letters, digits and hyphens. Leave it empty to take the app's name again.", b, sizeof b, 0) || !*b) {
                    for (char *p = b; *p; p++) if (!isalnum((unsigned char) *p) && *p != '-') *p = '-';
                    if (*b) { put("/etc/volt/name", "%s\n", b); if (sethostname(b, strlen(b))) { } } else unlink("/etc/volt/name");
                    toast(*b ? "Volt is called %s now" : "From the next start on it has the app's name%s", *b ? b : "");
                }
                break; }
            case 2:
                if (access("/etc/volt/start", F_OK)) { put("/etc/volt/start", "#!/bin/sh\n# These commands run at every start of Volt, after the prompt has appeared.\n\n"); chmod("/etc/volt/start", 0755); }
                ui_close(); if (system("nano /etc/volt/start")) { } ui_open();
                break;
            case 3: ui_close(); if (system("nano ~/.bashrc")) { } ui_open(); toast("New shells use it"); break;
            default: return;
        }
    }
}

static void help(void) { char *s = all("/usr/lib/volt/help", 1 << 17); view("Help", s, 0); free(s); }

static void power(void) {
    int k = choose("Power", "Everything that runs is ended properly first.", "Switch Volt off|Start again|Back");
    if (k == 0 || k == 1) { ui_close(); tell(k ? "reboot" : "poweroff"); pause(); }
}

// ---------------------------------------------------------------- the first page

static void (*const pages[])(void) = {power, programs, files, network, packages, services, storage, users, settings, help};
static const char *const titles[] = {"Power", "Programs", "Files", "Network", "Packages", "Services", "Storage", "Users and SSH", "Settings", "Help"};

static void home(void) {
    int at = 1;
    for (measure();;) {
        measure();
        begin("Volt");
        int y = gauges(4, 0);
        row(y++, GREY "  Network   " PALE " %s  " GREY "\u2193 " PALE "%s/s  " GREY "\u2191 " PALE "%s/s", *now.ip ? now.ip : "off", size(now.down), size(now.up));
        y++;
        int across = cols >= 88 ? 5 : cols >= 66 ? 3 : 2, lines = (10 + across - 1) / across, high = rows - y - 1 >= lines * 3 ? 3 : rows - y - 1 >= lines * 2 ? 2 : 1, w = (cols - 2) / across;
        for (int l = 0; l < lines; l++) {
            char b[3][3000] = {" ", " ", " "};
            for (int c = 0; c < across; c++) {
                int i = l * across + c + 1;
                if (i > 10) break;
                int n = i % 10, on = n == at;
                char edge[400] = "";
                for (int k = 0; k < w - 3; k++) strcat(edge, "\u2500");
                const char *col = on ? MAIN : LINE;
                if (high == 3) {
                    snprintf(b[0] + strlen(b[0]), 1000, "%s\u256d%s\u256e " OFF, col, edge);
                    snprintf(b[1] + strlen(b[1]), 1000, "%s\u2502%s " BOLD "%s%d" OFF "%s" PALE " %s" OFF "%s\u2502 " OFF, col, on ? PICK : "", MAIN, n, on ? PICK : "", cut(titles[n], w - 6), col);
                    snprintf(b[2] + strlen(b[2]), 1000, "%s\u2570%s\u256f " OFF, col, edge);
                } else snprintf(b[0] + strlen(b[0]), 1000, "%s %s" BOLD "%d" OFF "%s" PALE " %s" OFF, on ? PICK : "", MAIN, n, on ? PICK : "", cut(titles[n], w - 4));
                for (int r = 0; r < high; r++) zone(y + r, 2 + c * w, 1 + (c + 1) * w, '0' + n);
            }
            for (int r = 0; r < high; r++) row(y + r, "%s", b[r]);
            y += high;
        }
        end("Enter Open|q Close");
        int k = live(), i = at ? at : 10;
        if (k >= '0' && k <= '9') { at = k - '0'; pages[at](); continue; }
        if (k == 'q' || k == K_ESC) return;
        if (k == K_ENTER) { pages[at](); continue; }
        if (k == K_UP && i > across) i -= across;
        if (k == K_DOWN && i + across <= 10) i += across;
        if (k == K_LEFT && i > 1) i--;
        if ((k == K_RIGHT || k == '\t') && i < 10) i++;
        at = i % 10;
    }
}

int page(const char *name) {
    static const char *const n[] = {"power", "load", "files", "network", "packages", "services", "storage", "users", "settings", "help"};
    void (*f)(void) = NULL;
    if (!name) f = home;
    for (int i = 0; name && i < 10; i++) if (!strncmp(n[i], name, strlen(name))) f = pages[i];
    if (name && (!strcmp(name, "top") || !strcmp(name, "programs"))) f = programs;
    if (name && !strcmp(name, "ssh")) f = users;
    if (!f) return 0;
    look();
    ui_open(); f(); ui_close();
    return 1;
}
