#include "volt.h"

// Everything is drawn as whole lines, and only lines that changed are sent. Touches arrive as mouse clicks (the app's terminal
// sends them when a program asks for them), so every line can say what a touch on it means.

int cols = 80, rows = 24;
char MAIN[32] = "\033[38;2;44;246;179m";
static struct termios before;
static int opened, sized = 1, message;
static char *now[400], *old[400];
static struct { int y, from, to, k; } zones[400];
static int zn;

static void measure(void) {
    struct winsize w;
    if (ioctl(1, TIOCGWINSZ, &w) == 0 && w.ws_col && w.ws_row) { cols = w.ws_col; rows = w.ws_row > 399 ? 399 : w.ws_row; }
    for (int i = 0; i < 400; i++) { free(old[i]); old[i] = NULL; }
}

static void changed(int s) { (void) s; sized = 1; }

void ui_open(void) {
    if (opened) return;
    opened = 1;
    tcgetattr(0, &before);
    struct termios t = before;
    t.c_lflag &= ~(tcflag_t) (ICANON | ECHO | IEXTEN);
    t.c_iflag &= ~(tcflag_t) (ICRNL | IXON);
    t.c_cc[VMIN] = 0; t.c_cc[VTIME] = 0;
    tcsetattr(0, TCSANOW, &t);
    struct sigaction a = {.sa_handler = changed};
    sigaction(SIGWINCH, &a, NULL);
    dprintf(1, "\033[?1049h\033[?25l\033[?1000h\033[?1006h\033[2J");
    measure();
}

void ui_close(void) {
    if (!opened) return;
    opened = 0;
    dprintf(1, "\033[?1006l\033[?1000l\033[?25h\033[?1049l" OFF);
    tcsetattr(0, TCSADRAIN, &before);
}

static int byte(int wait) {
    static unsigned char b[256];
    static int n, at;
    if (at < n) return b[at++];
    struct pollfd p = {0, POLLIN, 0};
    int r = poll(&p, 1, wait);
    if (r <= 0) return -1;
    n = (int) read(0, b, sizeof b); at = 0;
    if (n <= 0) { ui_close(); _exit(0); }   // the terminal is gone
    return b[at++];
}

int key(int wait) {
    if (sized) { sized = 0; measure(); return K_SIZE; }
    int c = byte(wait);
    if (sized) { sized = 0; measure(); return K_SIZE; }
    if (c < 0) return K_NONE;
    if (message) message = 0;
    if (c == '\n') return K_ENTER;
    if (c == 8) return K_BACK;
    if (c != 27) return c;
    c = byte(40);
    if (c < 0) return K_ESC;
    if (c != '[' && c != 'O') return K_ESC;
    int n[4] = {0}, k = 0, touch = 0;
    for (;;) {
        c = byte(40);
        if (c < 0) return K_ESC;
        if (c == '<') touch = 1;
        else if (isdigit(c)) n[k] = n[k] * 10 + c - '0';
        else if (c == ';') { if (k < 3) k++; }
        else break;
    }
    if (touch) {
        if (n[0] == 64) return K_WUP;
        if (n[0] == 65) return K_WDOWN;
        if (c != 'M' || (n[0] & 3) != 0 || n[0] > 3) return K_NONE;
        for (int i = zn - 1; i >= 0; i--) if (zones[i].y == n[2] && zones[i].from <= n[1] && n[1] <= zones[i].to) return zones[i].k;
        return K_NONE;
    }
    switch (c) {
        case 'A': return K_UP; case 'B': return K_DOWN; case 'C': return K_RIGHT; case 'D': return K_LEFT; case 'H': return K_HOME; case 'F': return K_END;
        case '~': return n[0] == 1 || n[0] == 7 ? K_HOME : n[0] == 4 || n[0] == 8 ? K_END : n[0] == 5 ? K_PGUP : n[0] == 6 ? K_PGDN : n[0] == 3 ? K_DEL : K_NONE;
    }
    return K_NONE;
}

static int step(const char *s, int *w) {   // the length of the next character and its width; colours have none
    if (*s == 27) { const char *e = s + 1; if (*e == '[') { e++; while (*e && !isalpha((unsigned char) *e)) e++; } *w = 0; return (int) (e - s) + (*e ? 1 : 0); }
    wchar_t c;
    int n = mbtowc(&c, s, 4);
    if (n <= 0) { *w = -1; return 1; }     // not text: shown as a question mark
    *w = wcwidth(c);
    if (*w < 0) *w = -1;
    return n;
}

int width(const char *s) { int n = 0, w; while (*s) { s += step(s, &w); n += w < 0 ? 1 : w; } return n; }

char *cut(const char *s, int w) {
    static char ring[24][2048];
    static int at;
    char *b = ring[at = (at + 1) % 24], *p = b, *end = b + 2000;
    if (w < 0) w = 0;
    if (w > 1000) w = 1000;
    int full = width(s), n = 0, c;
    int limit = full > w ? w - 1 : w;
    while (*s && p < end) {
        int l = step(s, &c), v = c < 0 ? 1 : c;
        if (v && n + v > limit) break;
        if (c < 0) *p++ = '?'; else { memcpy(p, s, (size_t) l); p += l; }
        s += l; n += v;
    }
    if (full > w && w > 0) { p = stpcpy(p, "\u2026"); n++; }
    while (n++ < w && p < end) *p++ = ' ';
    *p = 0;
    return b;
}

char *bar(int w, double part) {
    static char b[2][700];
    static int k;
    char *p = b[k ^= 1];
    if (part < 0) part = 0;
    if (part > 1) part = 1;
    int n = (int) (part * w + .5);
    if (part > 0 && !n) n = 1;
    p = stpcpy(p, part > .9 ? WARN : MAIN);
    for (int i = 0; i < w; i++) { if (i == n) p = stpcpy(p, LINE); p = stpcpy(p, i < n ? "\u2501" : "\u2500"); }
    strcpy(p, OFF);
    return b[k];
}

char *size(double v) {
    static char b[8][24];
    static int k;
    const char *u[] = {"B", "KB", "MB", "GB", "TB"};
    int i = 0;
    while (v >= 999.5 && i < 4) { v /= 1000; i++; }
    snprintf(b[k = (k + 1) % 8], 24, i && v < 9.95 ? "%.1f %s" : "%.0f %s", v, u[i]);
    return b[k];
}

void row(int y, const char *f, ...) {
    if (y < 1 || y > rows) return;
    char b[4096];
    va_list a; va_start(a, f); vsnprintf(b, sizeof b, f, a); va_end(a);
    free(now[y]);
    now[y] = strdup(width(b) > cols ? cut(b, cols) : b);
}

void zone(int y, int from, int to, int k) { if (zn < 400) { zones[zn].y = y; zones[zn].from = from; zones[zn].to = to; zones[zn++].k = k; } }

void begin(const char *title) {
    for (int i = 0; i < 400; i++) { free(now[i]); now[i] = NULL; }
    zn = 0;
    time_t t = time(NULL);
    char c[16];
    strftime(c, sizeof c, "%H:%M", localtime(&t));
    int home = !strcmp(title, "Volt");
    row(1, " %s" BOLD "%s" OFF BOLD PALE " %s" OFF GREY "%s", MAIN, home ? "\u259f\u259b" : "\u2039", cut(title, cols - (home ? 10 : 9)), c);
    char l[2048] = "";
    for (int i = 0; i < cols - 2 && i < 500; i++) strcat(l, "\u2500");
    row(2, LINE " %s", l);
    if (!home) { zone(1, 1, cols / 2, K_ESC); zone(2, 1, cols / 2, K_ESC); }
}

static void show(void) {
    static char *b;
    static size_t have;
    size_t n = 1;
    for (int y = 1; y <= rows; y++) n += (now[y] ? strlen(now[y]) : 0) + 40;
    if (n > have) b = realloc(b, have = n);
    char *p = b;
    for (int y = 1; y <= rows; y++) {
        const char *s = now[y] ? now[y] : "";
        if (old[y] && !strcmp(old[y], s)) continue;
        p += sprintf(p, "\033[%d;1H%s" OFF "\033[K", y, s);
        free(old[y]); old[y] = strdup(s);
    }
    for (char *q = b; q < p; ) { ssize_t r = write(1, q, (size_t) (p - q)); if (r <= 0) break; q += r; }
}

void end(const char *keys) {   // "e Edit|d Delete": letters in the main colour, each part can be touched
    char l[1024] = "", b[256];
    int x = 2;
    snprintf(b, sizeof b, "%s", keys);
    for (char *s = b, *k; (k = strsep(&s, "|")); ) {
        char *name = strchr(k, ' ');
        if (!name) continue;
        *name++ = 0;
        int code = !strcmp(k, "Enter") ? K_ENTER : !strcmp(k, "Esc") ? K_ESC : !strcmp(k, "Del") ? K_DEL : (unsigned char) *k, w = (int) (strlen(k) + strlen(name)) + 1;
        if (x + w > cols) break;
        zone(rows, x - 1, x + w, code); zone(rows - 1, x - 1, x + w, code);
        snprintf(l + strlen(l), sizeof l - strlen(l), "%s" BOLD "%s" OFF GREY " %s   ", MAIN, k, name);
        x += w + 3;
    }
    if (!message) row(rows, " %s", l);
    show();
}

void toast(const char *f, ...) {
    char b[400];
    va_list a; va_start(a, f); vsnprintf(b, sizeof b, f, a); va_end(a);
    dprintf(1, "\033[%d;1H" OFF " %s\u25cf" OFF PALE " %s" OFF, rows, MAIN, cut(b, cols - 4));
    free(old[rows]); old[rows] = NULL;
    message = 1;
    int k = key(1800);   // long enough to read, and a key ends it
    (void) k;
    message = 0;
}

// ---------------------------------------------------------------- lists

void add(struct list *l, const char *a, const char *b, const char *c, long v) {
    if (l->n == l->max) l->i = realloc(l->i, sizeof *l->i * (size_t) (l->max = l->max * 2 + 32));
    l->i[l->n++] = (struct item) {strdup(a), b ? strdup(b) : NULL, c ? strdup(c) : NULL, v};
}

void empty(struct list *l) { for (int i = 0; i < l->n; i++) { free(l->i[i].a); free(l->i[i].b); free(l->i[i].c); } l->n = 0; }

void draw(struct list *l, int y, int h) {   // on a narrow screen two lines for each: easier to read and to hit with a finger
    int two = 0;
    for (int i = 0; i < l->n && !two; i++) two = l->i[i].b && cols < 76;
    l->lines = two ? 2 : 1;
    int fit = h / l->lines > 0 ? h / l->lines : 1;
    if (l->at >= l->n) l->at = l->n - 1;
    if (l->at < 0) l->at = 0;
    if (l->top > l->at) l->top = l->at;
    if (l->at >= l->top + fit) l->top = l->at - fit + 1;
    if (l->top > l->n - fit) l->top = l->n - fit;
    if (l->top < 0) l->top = 0;
    for (int i = l->top, r = y; i < l->n && i < l->top + fit; i++, r += l->lines) {
        struct item *t = &l->i[i];
        int on = i == l->at, right = t->c ? width(t->c) : 0, left = cols - 4 - (right ? right + 1 : 0);
        const char *back = on ? PICK : "", *edge = on ? "\u258c" : " ";
        if (two || !t->b) row(r, "%s%s%s" OFF "%s" PALE "%s%s" OFF "%s" GREY "%s%s ", back, MAIN, edge, back, cut(t->a, left + 1), right ? " " : "", back, right ? t->c : "", back);
        else { int w = left * 2 / 5; if (w > 34) w = 34; row(r, "%s%s%s" OFF "%s" PALE "%s" OFF "%s" GREY " %s %s ", back, MAIN, edge, back, cut(t->a, w), back, cut(t->b, left - w), right ? t->c : ""); }
        if (two) row(r + 1, "%s%s%s" OFF "%s" GREY "%s ", back, MAIN, edge, back, cut(t->b ? t->b : "", cols - 3));
        for (int k = 0; k < l->lines; k++) zone(r + k, 1, cols, K_ITEM + i);
    }
    if (l->n > fit) {   // where in the list this is
        int len = h * fit / l->n, at = l->n > fit ? (h - (len < 1 ? 1 : len)) * l->top / (l->n - fit) : 0;
        for (int i = 0; i < h; i++) if (i >= at && i < at + (len < 1 ? 1 : len) && y + i < rows && now[y + i]) { char *s = cut(now[y + i], cols - 1); char b[2100]; snprintf(b, sizeof b, "%s" OFF "%s\u2590", s, MAIN); free(now[y + i]); now[y + i] = strdup(b); }
    }
}

int moved(struct list *l, int k) {
    int fit = (rows - 6) / (l->lines ? l->lines : 1), at = l->at;
    switch (k) {
        case K_UP: case 'k': at--; break; case K_DOWN: case 'j': at++; break;
        case K_WUP: at -= 3; break; case K_WDOWN: at += 3; break;
        case K_PGUP: at -= fit; break; case K_PGDN: case ' ': at += fit; break;
        case K_HOME: at = 0; break; case K_END: at = l->n - 1; break;
        default: return 0;
    }
    l->at = at < 0 ? 0 : at >= l->n ? l->n - 1 : at;
    if (l->at < 0) l->at = 0;
    return 1;
}

int picked(struct list *l, int k) { if (k < K_ITEM || k - K_ITEM >= l->n) return k; l->at = k - K_ITEM; return K_ENTER; }

// ---------------------------------------------------------------- questions and texts

static int wrap(const char *s, int w, char lines[][1024], int max) {   // breaks at spaces; "\n" starts a new line
    int n = 0;
    char *copy = strdup(s), *rest = copy;
    for (char *para; n < max && (para = strsep(&rest, "\n")); ) {
        char l[1024] = "";
        for (char *x; (x = strsep(&para, " ")); ) {
            if (*l && width(l) + 1 + width(x) > w) { snprintf(lines[n++], 1024, "%s", l); *l = 0; if (n == max) break; }
            while (width(x) > w && w > 1 && n < max) {   // a word longer than the line
                int k = 0, c = 0, v;
                while (x[k]) { int q = step(x + k, &v); if (c + (v < 0 ? 1 : v) > w) break; c += v < 0 ? 1 : v; k += q; }
                snprintf(lines[n++], 1024, "%.*s", k, x); x += k;
            }
            snprintf(l + strlen(l), sizeof l - strlen(l), "%s%s", *l ? " " : "", x);
        }
        if (n < max) snprintf(lines[n++], 1024, "%s", l);
    }
    free(copy);
    return n;
}

int choose(const char *title, const char *text, const char *options) {
    char b[1024], *o[16];
    int n = 0, at = 0;
    snprintf(b, sizeof b, "%s", options);
    for (char *s = b, *x; n < 16 && (x = strsep(&s, "|")); ) o[n++] = x;
    for (;;) {
        static char l[60][1024];
        int w = cols - 4 > 76 ? 76 : cols - 4, t = text && *text ? wrap(text, w, l, rows - n - 5 > 60 ? 60 : rows - n - 5 < 1 ? 1 : rows - n - 5) : 0, y = 3;
        begin(title);
        if (t) y++;
        for (int i = 0; i < t; i++) row(y++, PALE "  %s", l[i]);
        y++;
        int high = rows - y - 1 >= n * 3 ? 3 : rows - y - 1 >= n * 2 ? 2 : 1;   // as big as the screen allows, for fingers
        for (int i = 0; i < n; i++, y += high) {
            int on = i == at, m = high == 3 ? y + 1 : y;
            char num[8];
            snprintf(num, sizeof num, "%d", i + 1);
            if (high == 3) row(y, " %s%s%s", on ? PICK : "", MAIN, cut(on ? "\u258c" : "", w + 2));
            row(m, " %s%s%s " BOLD "%s" OFF "%s" PALE "  %s", on ? PICK : "", MAIN, on ? "\u258c" : " ", num, on ? PICK : "", cut(o[i], w - 3));
            if (high == 3) row(y + 2, " %s%s%s", on ? PICK : "", MAIN, cut(on ? "\u258c" : "", w + 2));
            for (int r = 0; r < high; r++) zone(y + r, 1, cols, '1' + i);
        }
        end("Esc Back|Enter Choose");
        int k = key(-1);
        if (k == K_ESC || k == 'q' || k == K_LEFT || k == K_BACK) return -1;
        if (k >= '1' && k < '1' + n) return k - '1';
        if (k == K_ENTER || k == K_RIGHT) return at;
        if (k == K_UP || k == K_WUP) at = (at + n - 1) % n;
        if (k == K_DOWN || k == K_WDOWN || k == '\t') at = (at + 1) % n;
    }
}

int ask(const char *title, const char *text, char *b, size_t n, int secret) {
    size_t len = strlen(b);
    dprintf(1, "\033[?1000l");   // a touch opens the keyboard now
    int done = 0;
    while (!done) {
        static char l[20][1024];
        int w = cols - 4 > 76 ? 76 : cols - 4, t = wrap(text, w, l, rows > 24 ? 20 : rows > 14 ? 8 : 3), y = 4;
        begin(title);
        for (int i = 0; i < t; i++) row(y++, PALE "  %s", l[i]);
        y++;
        char dots[256] = "";
        const char *shown = b;
        if (secret) { for (size_t i = 0; i < len && i < 60; i++) if ((b[i] & 0xc0) != 0x80) strcat(dots, "\u2022"); shown = dots; }
        int skip = width(shown) - (w - 4);
        while (skip > 0 && *shown) { int v; shown += step(shown, &v); skip -= v < 0 ? 1 : v; }
        row(y, "  %s\u276f " OFF PALE "%s%s\u2588", MAIN, shown, MAIN);
        char under[1024] = "";
        for (int i = 0; i < w; i++) strcat(under, "\u2500");
        row(y + 1, "  " LINE "%s", under);
        end("Enter Done|Esc Back");
        int k = key(-1);
        if (k == K_ESC) done = -1;
        else if (k == K_ENTER) done = 1;
        else if (k == K_BACK && len) { do len--; while (len && (b[len] & 0xc0) == 0x80); b[len] = 0; }
        else if (k == 21) b[len = 0] = 0;
        else if (k >= 32 && k < 256 && k != 127 && len < n - 1) { b[len++] = (char) k; b[len] = 0; }
    }
    dprintf(1, "\033[?1000h");
    return done > 0 && len;
}

void view(const char *title, char *text, int from_end) {   // a text to scroll through; # at the start of a line makes a heading
    int n = 0, top = from_end ? 1 << 30 : 0, was = 0;
    static char (*l)[1024];
    if (!l) l = malloc(4000 * sizeof *l);
    for (;;) {
        int w = cols - 3 > 90 ? 90 : cols - 3, h = rows - 4;
        if (was != w) { n = wrap(text, w, l, 4000); was = w; }
        if (top > n - h) top = n - h;
        if (top < 0) top = 0;
        begin(title);
        for (int i = 0; i < h && top + i < n; i++) { char *s = l[top + i]; int head = *s == '#'; row(3 + i, "  %s%s", head ? MAIN : PALE, head ? s + 1 + (s[1] == ' ') : s); }
        char pos[40] = "";
        if (n > h) snprintf(pos, sizeof pos, GREY "%d%%", n - h ? top * 100 / (n - h) : 100);
        row(rows - 1, " %s", pos);
        for (int y = 3; y < rows - 2; y++) zone(y, 1, cols, y < rows / 2 ? K_PGUP : K_PGDN);
        end("Esc Back|Enter Close");
        int k = key(-1);
        if (k == K_ESC || k == 'q' || k == K_ENTER || k == K_LEFT || k == K_BACK) return;
        if (k == K_UP || k == 'k') top--;
        if (k == K_DOWN || k == 'j') top++;
        if (k == K_WUP) top -= 3;
        if (k == K_WDOWN) top += 3;
        if (k == K_PGUP) top -= h - 1;
        if (k == K_PGDN || k == ' ') top += h - 1;
        if (k == K_HOME) top = 0;
        if (k == K_END) top = 1 << 30;
    }
}

int outside(const char *title, const char *cmd, int stay) {
    int was = opened;
    ui_close();
    printf("\033[H\033[2J\033[3J %s" BOLD "%s" OFF "\n\n", MAIN, title);
    fflush(stdout);
    void (*i)(int) = signal(SIGINT, SIG_IGN);   // Ctrl C ends the command, not the panel
    pid_t p = fork();
    if (p == 0) { signal(SIGINT, SIG_DFL); execl("/bin/sh", "sh", "-c", cmd, NULL); _exit(127); }
    int s = 0;
    while (waitpid(p, &s, 0) < 0 && errno == EINTR) { }
    signal(SIGINT, i);
    int r = WIFEXITED(s) ? WEXITSTATUS(s) : 128 + WTERMSIG(s);
    if (!was) return r;
    if (!r && !stay) { ui_open(); return r; }
    if (r) printf("\n %s\u25cf" OFF " It ended with an error (%d).", WARN, r); else printf("\n %s\u25cf" OFF " Done.", MAIN);
    printf(GREY " Enter goes back." OFF);
    fflush(stdout);
    ui_open();
    dprintf(1, "\033[?1049l\033[?1000h");   // the output stays in view until the key
    for (int k; (k = key(-1)) != K_ENTER && k != K_ESC && k != 'q' && k != ' '; ) { }
    dprintf(1, "\033[?1049h\033[2J");
    measure();
    return r;
}
