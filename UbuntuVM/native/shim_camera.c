// /dev/videoN for every program of a machine: answers the calls of V4L2, the interface that Linux has for cameras. The camera itself is the app's.
// The program's descriptor is a socket to the app. It becomes readable when a picture is ready, so poll() and select() work as they always do.
// The pictures lie in memory that the app shares. What the program chooses is kept here, so only a few calls have to ask the app (Cameras.java).
#include "shim.h"
#include <errno.h>
#undef errno
#define errno (*__errno_location())
#include <fcntl.h>
#include <linux/videodev2.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <unistd.h>

enum { BUFFERS = 32, APART = 1 << 25, CAPTURE = V4L2_BUF_TYPE_VIDEO_CAPTURE, QUEUED = V4L2_BUF_FLAG_QUEUED, MAPPED = V4L2_BUF_FLAG_MAPPED };

/** What this program knows about a camera that it opened. A place stays for good, and is used again after the program has closed that camera. */
static struct camera {
    struct camera *next;
    unsigned long socket;       // its inode number: descriptors can be copied, and the number of a closed one is soon used for another file
    int fd, number;
    unsigned key;               // the app's number for this opening of the camera
    unsigned kind, w, h, fps, count, priority;
    unsigned round;             // counts the starts and stops, so that nothing from before is taken for new
    int streaming;
    unsigned length[BUFFERS];   // of each part of the shared memory. They lie APART from each other: what is never used takes no memory
    unsigned char state[BUFFERS];
    char about[4000];           // the app's description of the camera: one thing per line, a letter and its values
} *cameras;                     // NULL in nearly every program, which then pays for nothing else in this file

static const struct { unsigned code; const char *name; } formats[] = {
    {V4L2_PIX_FMT_YUYV, "YUYV 4:2:2"}, {V4L2_PIX_FMT_MJPEG, "Motion-JPEG"}, {V4L2_PIX_FMT_NV12, "Y/UV 4:2:0"}, {V4L2_PIX_FMT_YUV420, "Planar YUV 4:2:0"}};
enum { YUYV, MJPG, FORMATS = 4 };
static const unsigned char rates[] = {30, 24, 20, 15, 10, 5};

/** A system call without the C library, because this file also stands in front of its syscall(). An error comes back as a negative number. */
static inline long raw(long n, long a, long b, long c, long d, long e, long f) {
#ifdef __aarch64__
    register long x8 __asm__("x8") = n, x0 __asm__("x0") = a, x1 __asm__("x1") = b, x2 __asm__("x2") = c, x3 __asm__("x3") = d, x4 __asm__("x4") = e, x5 __asm__("x5") = f;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory", "cc");
    return x0;
#else
    long r;
    register long r10 __asm__("r10") = d, r8 __asm__("r8") = e, r9 __asm__("r9") = f;
    __asm__ volatile("syscall" : "=a"(r) : "a"(n), "D"(a), "S"(b), "d"(c), "r"(r10), "r"(r8), "r"(r9) : "rcx", "r11", "memory");
    return r;
#endif
}

static long done(long r) { if (r < 0 && r > -4096) { errno = (int) -r; return -1; } return r; }

static int video(const char *p) {
    static const char start[] = "/dev/video";
    int n = 0;
    if (!p) return -1;
    for (const char *s = start; *s; ) if (*p++ != *s++) return -1;
    if (*p < '0' || *p > '9') return -1;
    for (; *p >= '0' && *p <= '9' && n < 100; p++) n = n * 10 + *p - '0';
    return *p ? -1 : n;
}

static char *digits(char *to, long v) {
    char b[20]; int n = 0;
    if (v < 0) { *to++ = '-'; v = -v; }
    do b[n++] = (char) ('0' + v % 10); while (v /= 10);
    while (n) *to++ = b[--n];
    *to = 0;
    return to;
}

static long value(const char **p) {
    long v = 0; int minus = **p == '-';
    if (minus) ++*p;
    for (; **p >= '0' && **p <= '9'; ++*p) v = v * 10 + **p - '0';
    if (**p == ' ') ++*p;
    return minus ? -v : v;
}

/** The next line of the description that starts with this letter, or NULL. Begins with the line that contains p, or after it. */
static const char *line(const char *p, char letter, int after) {
    if (after) { while (*p && *p != '\n') p++; if (*p) p++; }
    for (; *p; p++) { if (*p == letter) return p + 2; while (*p && *p != '\n') p++; if (!*p) break; }
    return NULL;
}

static void name(char *to, size_t size, const char *p) { size_t i = 0; for (; i < size - 1 && p && p[i] && p[i] != '\n'; i++) to[i] = p[i]; memset(to + i, 0, size - i); }

static struct camera *find(int fd) {
    struct stat st;
    struct camera *c = __atomic_load_n(&cameras, __ATOMIC_ACQUIRE);
    if (!c || raw(SYS_fstat, fd, (long) &st, 0, 0, 0, 0) || (st.st_mode & S_IFMT) != S_IFSOCK) return NULL;
    while (c && c->socket != st.st_ino) c = c->next;
    return c;
}

static int is_open(struct camera *c) { struct stat st; return raw(SYS_fstat, c->fd, (long) &st, 0, 0, 0, 0) == 0 && st.st_ino == c->socket; }

/** Asks the app about an open camera. Returns 0 or an error number. */
static int ask(struct camera *c, const char *what, const long *v, int n, char *out, size_t size, int *fd) {
    char path[24] = "/dev/video", words[7][24];
    const char *q[10] = {"open", path, words[0], what};
    int got;
    digits(path + 10, c->number); digits(words[0], c->key);
    for (int i = 0; i < n; i++) { digits(words[i + 1], v[i]); q[4 + i] = words[i + 1]; }
    return vm_ask(q, 4 + n, out, size, fd, fd ? 1 : 0, &got) < 0 ? errno : fd && got != 1 ? EIO : 0;
}

static void chosen(struct camera *c, const char *p) { if (p) { c->kind = (unsigned) value(&p); c->w = (unsigned) value(&p); c->h = (unsigned) value(&p); c->fps = (unsigned) value(&p); } }

/** Every program can change the format of a camera, and it stays for the next one. The app knows which it is. */
static void refresh(struct camera *c) { char b[64]; if (!c->count && !ask(c, "format", NULL, 0, b, sizeof b, NULL)) chosen(c, b); }

/** Fails while another program uses the camera. */
static int choose(struct camera *c, unsigned kind, unsigned w, unsigned h, unsigned fps) {
    long v[] = {kind, w, h, fps};
    int e = ask(c, "format", v, 4, NULL, 0, NULL);
    if (!e) { c->kind = kind; c->w = w; c->h = h; c->fps = fps; }
    return e;
}

int camera_open(const char *path, int flags) {
    static int lock;
    const char *q[] = {"open", path};
    char about[sizeof cameras->about];
    int before = errno, fd = -1, n, new = 0;
    struct stat st;
    if (vm_ask(q, 2, about, sizeof about, &fd, 1, &n) < 0) return -1;
    if (n != 1 || raw(SYS_fstat, fd, (long) &st, 0, 0, 0, 0)) { errno = EIO; return -1; }
    while (__atomic_exchange_n(&lock, 1, __ATOMIC_ACQUIRE)) raw(SYS_sched_yield, 0, 0, 0, 0, 0, 0);
    struct camera *c = cameras;
    while (c && is_open(c)) c = c->next;
    if (!c) {
        long r = raw(SYS_mmap, 0, sizeof *c, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (r < 0 && r > -4096) { __atomic_store_n(&lock, 0, __ATOMIC_RELEASE); close(fd); errno = ENOMEM; return -1; }
        c = (struct camera *) r; new = 1;
    }
    struct camera *next = c->next;
    memset(c, 0, offsetof(struct camera, about));
    memcpy(c->about, about, sizeof about);
    c->next = new ? cameras : next;
    const char *p = line(about, 'k', 0);
    c->fd = fd; c->number = video(path); c->key = p ? (unsigned) value(&p) : 0; c->priority = V4L2_PRIORITY_DEFAULT;
    chosen(c, line(about, 'f', 0));
    __atomic_store_n(&c->socket, st.st_ino, __ATOMIC_RELEASE);
    if (new) __atomic_store_n(&cameras, c, __ATOMIC_RELEASE);
    __atomic_store_n(&lock, 0, __ATOMIC_RELEASE);
    if (!(flags & O_CLOEXEC)) fcntl(fd, F_SETFD, 0);
    if (flags & O_NONBLOCK) fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
    errno = before;
    return fd;
}

// ---- pictures: sizes, formats and rates ----

static unsigned bytes(unsigned kind, unsigned w, unsigned h) { return kind <= MJPG ? w * h * 2 : w * h * 3 / 2; }

/** Finds the size that is closest to what was asked for. Returns the pictures per second it allows. */
static unsigned closest(struct camera *c, unsigned *w, unsigned *h) {
    long best = -1; unsigned bw = 640, bh = 480, bf = 30;
    for (const char *s = line(c->about, 'h', 0); s; s = line(s, 'h', 1)) {   // sizes that are only for those who know them
        const char *p = s;
        if (value(&p) == *w && value(&p) == *h) return (unsigned) value(&p);
    }
    for (const char *s = line(c->about, 's', 0); s; s = line(s, 's', 1)) {
        const char *p = s;
        long sw = value(&p), sh = value(&p), f = value(&p), dw = sw - (long) *w, dh = sh - (long) *h, off = (dw < 0 ? -dw : dw) + (dh < 0 ? -dh : dh);
        if (best < 0 || off < best) { best = off; bw = (unsigned) sw; bh = (unsigned) sh; bf = (unsigned) f; }
    }
    *w = bw; *h = bh;
    return bf;
}

static void describe(struct v4l2_pix_format *p, unsigned kind, unsigned w, unsigned h) {
    memset(p, 0, sizeof *p);
    p->width = w; p->height = h; p->pixelformat = formats[kind].code; p->field = V4L2_FIELD_NONE;
    p->bytesperline = kind == MJPG ? 0 : kind == YUYV ? 2 * w : w;
    p->sizeimage = bytes(kind, w, h); p->colorspace = V4L2_COLORSPACE_SRGB; p->priv = V4L2_PIX_FMT_PRIV_MAGIC;
}

static int format(struct camera *c, struct v4l2_format *f, int set) {
    if (f->type != CAPTURE) return EINVAL;
    unsigned kind = YUYV, w = f->fmt.pix.width, h = f->fmt.pix.height;
    for (unsigned i = 0; i < FORMATS; i++) if (formats[i].code == f->fmt.pix.pixelformat) kind = i;
    unsigned most = closest(c, &w, &h);
    if (set) {
        if (c->count) return EBUSY;
        refresh(c);
        int e = choose(c, kind, w, h, c->fps > most ? most : c->fps);
        if (e) return e;
    }
    describe(&f->fmt.pix, kind, w, h);
    return 0;
}

static int rate(struct camera *c, struct v4l2_streamparm *s, int set) {
    if (s->type != CAPTURE) return EINVAL;
    refresh(c);
    if (set) {
        struct v4l2_fract t = s->parm.capture.timeperframe;
        if (c->streaming) return EBUSY;
        unsigned w = c->w, h = c->h, most = closest(c, &w, &h), want = t.numerator && t.denominator ? (t.denominator + t.numerator / 2) / t.numerator : 30, best = 0;
        for (unsigned i = 0; i < sizeof rates; i++) {
            unsigned r = rates[i];
            if (r <= most && (!best || (r > want ? r - want : want - r) < (best > want ? best - want : want - best))) best = r;
        }
        int e = choose(c, c->kind, c->w, c->h, best ? best : most);
        if (e) return e;
    }
    memset(&s->parm, 0, sizeof s->parm);
    s->parm.capture.capability = V4L2_CAP_TIMEPERFRAME;
    s->parm.capture.timeperframe.numerator = 1;
    s->parm.capture.timeperframe.denominator = c->fps;
    return 0;
}

static int known(unsigned code) { for (unsigned i = 0; i < FORMATS; i++) if (formats[i].code == code) return 1; return 0; }

static int listed_size(struct camera *c, struct v4l2_frmsizeenum *f) {
    const char *s = line(c->about, 's', 0);
    for (unsigned i = 0; s && i < f->index; i++) s = line(s, 's', 1);
    if (!s || !known(f->pixel_format)) return EINVAL;
    memset(&f->type, 0, sizeof *f - offsetof(struct v4l2_frmsizeenum, type));
    f->type = V4L2_FRMSIZE_TYPE_DISCRETE; f->discrete.width = (unsigned) value(&s); f->discrete.height = (unsigned) value(&s);
    return 0;
}

static int listed_rate(struct camera *c, struct v4l2_frmivalenum *f) {
    unsigned w = f->width, h = f->height, most = closest(c, &w, &h), at = f->index;
    if (!known(f->pixel_format) || w != f->width || h != f->height) return EINVAL;
    for (unsigned i = 0; i < sizeof rates; i++) if (rates[i] <= most && !at--) {
        memset(&f->type, 0, sizeof *f - offsetof(struct v4l2_frmivalenum, type));
        f->type = V4L2_FRMIVAL_TYPE_DISCRETE; f->discrete.numerator = 1; f->discrete.denominator = rates[i];
        return 0;
    }
    return EINVAL;
}

// ---- pictures: the memory and the stream ----

enum { ABILITIES = V4L2_BUF_CAP_SUPPORTS_MMAP | V4L2_BUF_CAP_SUPPORTS_ORPHANED_BUFS };

/** Gets memory for n pictures, each of at least so many bytes, in place of what there was before. */
static int reserve(struct camera *c, unsigned n, unsigned least) {
    refresh(c);
    unsigned length = bytes(c->kind, c->w, c->h);
    if (least > length) length = least;
    long v[] = {n, c->kind, c->w, c->h, ++c->round};
    c->count = 0;
    int e = ask(c, "memory", v, 5, NULL, 0, NULL);
    if (e) return e;
    for (unsigned i = 0; i < n; i++) { c->length[i] = length; c->state[i] = 0; }
    c->count = n;
    return 0;
}

static int buffers(struct camera *c, struct v4l2_requestbuffers *r) {
    r->capabilities = ABILITIES; r->flags = 0; memset(r->reserved, 0, sizeof r->reserved);
    if (r->type != CAPTURE || r->memory != V4L2_MEMORY_MMAP) return EINVAL;
    if (c->streaming) return EBUSY;
    r->count = r->count > BUFFERS ? BUFFERS : r->count == 1 ? 2 : r->count;
    return reserve(c, r->count, 0);
}

/** Adds buffers to those that exist. With none, it only tells what is possible. */
static int more_buffers(struct camera *c, struct v4l2_create_buffers *b) {
    unsigned n = b->count, had = c->count, length = b->format.fmt.pix.sizeimage;
    b->capabilities = ABILITIES; b->flags = 0; memset(b->reserved, 0, sizeof b->reserved);
    if (b->memory != V4L2_MEMORY_MMAP || b->format.type != CAPTURE) return EINVAL;
    b->index = had;
    if (!n) return 0;
    if (length < bytes(c->kind, c->w, c->h) || length > APART) return EINVAL;
    if (n > BUFFERS - had) n = BUFFERS - had;
    if (!n) return ENOBUFS;
    long v[] = {n};
    int e = had ? ask(c, "more", v, 1, NULL, 0, NULL) : reserve(c, n, length);
    if (!e && had) { for (unsigned i = had; i < had + n; i++) { c->length[i] = length; c->state[i] = 0; } c->count = had + n; }
    b->count = n;
    return e;
}

static int buffer(struct camera *c, struct v4l2_buffer *b) {
    if (b->type != CAPTURE || b->index >= c->count) return EINVAL;
    unsigned i = b->index;
    memset(b, 0, sizeof *b);
    b->index = i; b->type = CAPTURE; b->memory = V4L2_MEMORY_MMAP; b->field = V4L2_FIELD_NONE;
    b->length = c->length[i]; b->m.offset = i * APART;
    b->flags = c->state[i] | V4L2_BUF_FLAG_TIMESTAMP_MONOTONIC | V4L2_BUF_FLAG_TSTAMP_SRC_SOE;
    return 0;
}

static int queue(struct camera *c, int fd, struct v4l2_buffer *b) {
    if (b->type != CAPTURE || b->memory != V4L2_MEMORY_MMAP || b->index >= c->count) return EINVAL;
    unsigned m[2] = {b->index, c->round};
    if (__atomic_fetch_or(&c->state[b->index], QUEUED, __ATOMIC_ACQ_REL) & QUEUED) return EINVAL;
    long r = raw(SYS_sendto, fd, (long) m, sizeof m, MSG_NOSIGNAL, 0, 0);
    if (r != sizeof m) { __atomic_fetch_and(&c->state[b->index], ~QUEUED, __ATOMIC_ACQ_REL); return ENODEV; }
    return buffer(c, b);
}

static int dequeue(struct camera *c, int fd, struct v4l2_buffer *b) {
    struct { unsigned index, round, bytes, sequence; long long at; } m;
    if (b->type != CAPTURE || b->memory != V4L2_MEMORY_MMAP) return EINVAL;
    for (;;) {
        if (!__atomic_load_n(&c->streaming, __ATOMIC_ACQUIRE)) return EINVAL;
        long r = raw(SYS_recvfrom, fd, (long) &m, sizeof m, 0, 0, 0);
        if (r == sizeof m && m.round == c->round && m.index < c->count) break;
        if (r == 0) return ENODEV;   // Android took the camera away
        // The app lets the wait end now and then, to notice when another thread has stopped the stream.
        if (r == -EAGAIN && (raw(SYS_fcntl, fd, F_GETFL, 0, 0, 0, 0) & O_NONBLOCK)) return EAGAIN;
        if (r < 0 && r != -EAGAIN && r != -EINTR) return ENODEV;
    }
    __atomic_fetch_and(&c->state[m.index], ~QUEUED, __ATOMIC_ACQ_REL);
    b->index = m.index;
    buffer(c, b);
    b->bytesused = m.bytes; b->sequence = m.sequence;
    b->timestamp.tv_sec = m.at / 1000000000; b->timestamp.tv_usec = m.at % 1000000000 / 1000;
    if (!m.bytes) b->flags |= V4L2_BUF_FLAG_ERROR;
    return 0;
}

static int start(struct camera *c, const int *type) {
    if (*type != CAPTURE) return EINVAL;
    if (c->streaming) return 0;
    if (!c->count) return EINVAL;
    long v[] = {c->fps};
    int e = ask(c, "start", v, 1, NULL, 0, NULL);
    if (!e) __atomic_store_n(&c->streaming, 1, __ATOMIC_RELEASE);
    return e;
}

static int stop(struct camera *c, int fd, const int *type) {
    char b[64];
    if (*type != CAPTURE) return EINVAL;
    __atomic_store_n(&c->streaming, 0, __ATOMIC_RELEASE);
    long v[] = {++c->round};
    if (c->count) ask(c, "stop", v, 1, NULL, 0, NULL);   // afterwards the app writes no more
    while (raw(SYS_recvfrom, fd, (long) b, sizeof b, MSG_DONTWAIT, 0, 0) > 0) { }
    for (int i = 0; i < BUFFERS; i++) __atomic_fetch_and(&c->state[i], ~QUEUED, __ATOMIC_ACQ_REL);
    return 0;
}

// ---- controls, such as zoom and focus ----

struct control { unsigned id, type, flags; long min, max, step, otherwise; const char *at, *name; };

/** Finds a control, or with V4L2_CTRL_FLAG_NEXT_CTRL the one after it. They are in the order of their numbers. */
static int control(struct camera *c, unsigned id, struct control *k) {
    for (const char *s = line(c->about, 'c', 0); s; s = line(s, 'c', 1)) {
        const char *p = s;
        unsigned n = (unsigned) value(&p);
        if (id & V4L2_CTRL_FLAG_NEXT_CTRL ? n <= (id & V4L2_CTRL_ID_MASK) : n != id) continue;
        *k = (struct control) {.id = n, .at = s};
        k->type = (unsigned) value(&p); k->flags = (unsigned) value(&p); k->min = value(&p); k->max = value(&p); k->step = value(&p); k->otherwise = value(&p); k->name = p;
        return 0;
    }
    return EINVAL;
}

/** The text of a menu's entry. Its lines follow the line of the control. */
static const char *entry(const struct control *k, long index) {
    for (const char *s = k->at; ; ) {
        while (*s && *s != '\n') s++;
        if (!*s || *++s != 'm') return NULL;
        const char *p = s + 2;
        if (value(&p) == index) return p;
    }
}

static int check(struct camera *c, unsigned id, int *v, struct control *k, int set) {
    if (control(c, id & V4L2_CTRL_ID_MASK, k)) return EINVAL;
    if (k->type == V4L2_CTRL_TYPE_CTRL_CLASS) return EACCES;   // only a heading
    if (!set) return 0;
    if (k->type == V4L2_CTRL_TYPE_MENU) return *v < k->min || *v > k->max ? ERANGE : entry(k, *v) ? 0 : EINVAL;
    if (k->type == V4L2_CTRL_TYPE_BOOLEAN) *v = !!*v;
    long n = *v < k->min ? k->min : *v > k->max ? k->max : *v;
    *v = (int) (k->min + (n - k->min + k->step / 2) / k->step * k->step);
    if (*v > k->max) *v -= (int) k->step;
    return 0;
}

static int read_control(struct camera *c, unsigned id, int *v) {
    long q[] = {id & V4L2_CTRL_ID_MASK};
    char text[24];
    int e = ask(c, "get", q, 1, text, sizeof text, NULL);
    const char *p = text;
    if (!e) *v = (int) value(&p);
    return e;
}

static int write_control(struct camera *c, unsigned id, int v) { long q[] = {id & V4L2_CTRL_ID_MASK, v}; return ask(c, "set", q, 2, NULL, 0, NULL); }

static int several(struct camera *c, struct v4l2_ext_controls *a, int set, int try) {
    struct control k;
    unsigned which = a->which;
    memset(a->reserved, 0, sizeof a->reserved);
    a->error_idx = a->count;
    if (which == V4L2_CTRL_WHICH_REQUEST_VAL || (set && which == V4L2_CTRL_WHICH_DEF_VAL)) return EINVAL;
    if (!a->count) {   // only asks whether there are controls of this class
        if (!which || which == V4L2_CTRL_WHICH_DEF_VAL) return 0;
        return control(c, which | V4L2_CTRL_FLAG_NEXT_CTRL, &k) || V4L2_CTRL_ID2WHICH(k.id) != which ? EINVAL : 0;
    }
    if (!a->controls) return EFAULT;
    for (unsigned i = 0; i < a->count; i++) {   // nothing is changed unless all of them can be
        struct v4l2_ext_control *x = &a->controls[i];
        if (try) a->error_idx = i;
        if (which && which != V4L2_CTRL_WHICH_DEF_VAL && V4L2_CTRL_ID2WHICH(x->id) != which) return EINVAL;
        int v = x->value, e = check(c, x->id, &v, &k, set);
        if (e) return e;
        x->value = which == V4L2_CTRL_WHICH_DEF_VAL ? (int) k.otherwise : v;
    }
    a->error_idx = a->count;
    if (try || which == V4L2_CTRL_WHICH_DEF_VAL) return 0;
    for (unsigned i = 0; i < a->count; i++) {
        struct v4l2_ext_control *x = &a->controls[i];
        int v = x->value, e = set ? write_control(c, x->id, v) : read_control(c, x->id, &v);
        if (e) { a->error_idx = i; return e; }
        x->value = v;
    }
    return 0;
}

static int query(struct camera *c, struct v4l2_queryctrl *q) {
    struct control k;
    if (control(c, q->id & ~V4L2_CTRL_FLAG_NEXT_COMPOUND, &k)) return EINVAL;
    memset(q, 0, sizeof *q);
    q->id = k.id; q->type = k.type; q->flags = k.flags; name((char *) q->name, sizeof q->name, k.name);
    q->minimum = (int) k.min; q->maximum = (int) k.max; q->step = (int) k.step; q->default_value = (int) k.otherwise;
    return 0;
}

static int query_ext(struct camera *c, struct v4l2_query_ext_ctrl *q) {
    struct control k;
    if (control(c, q->id & ~V4L2_CTRL_FLAG_NEXT_COMPOUND, &k)) return EINVAL;
    memset(q, 0, sizeof *q);
    q->id = k.id; q->type = k.type; q->flags = k.flags; name(q->name, sizeof q->name, k.name);
    q->minimum = k.min; q->maximum = k.max; q->step = (unsigned long) k.step; q->default_value = k.otherwise;
    q->elems = 1; q->elem_size = k.type == V4L2_CTRL_TYPE_CTRL_CLASS ? 0 : 4;
    return 0;
}

static int menu(struct camera *c, struct v4l2_querymenu *m) {
    struct control k;
    const char *t = control(c, m->id, &k) || k.type != V4L2_CTRL_TYPE_MENU ? NULL : entry(&k, m->index);
    if (!t) return EINVAL;
    name((char *) m->name, sizeof m->name, t);
    m->reserved = 0;
    return 0;
}

// ---- the calls ----

static int capabilities(struct camera *c, struct v4l2_capability *q) {
    memset(q, 0, sizeof *q);
    name((char *) q->driver, sizeof q->driver, "vm-camera");
    name((char *) q->card, sizeof q->card, line(c->about, 'n', 0));
    name((char *) q->bus_info, sizeof q->bus_info, line(c->about, 'b', 0));
    q->version = 6 << 16 | 1 << 8;
    q->device_caps = V4L2_CAP_VIDEO_CAPTURE | V4L2_CAP_STREAMING | V4L2_CAP_EXT_PIX_FORMAT;
    q->capabilities = q->device_caps | V4L2_CAP_DEVICE_CAPS;
    return 0;
}

/** The highest priority of all who have this camera open, as far as this program knows. */
static unsigned highest(struct camera *c) {
    unsigned most = c->priority;
    for (struct camera *o = cameras; o; o = o->next) if (o->number == c->number && o->priority > most && is_open(o)) most = o->priority;
    return most;
}

static int whole(struct camera *c, struct v4l2_rect *r) { *r = (struct v4l2_rect) {0, 0, c->w, c->h}; return 0; }

/** Returns 0 or an error number. ENOTTY is Linux's way to say that a device does not know a call. */
static int answer(struct camera *c, int fd, unsigned request, void *a) {
    struct control k;
    switch (request) {
    case VIDIOC_QUERYCAP: return capabilities(c, a);
    case VIDIOC_ENUM_FMT: {
        struct v4l2_fmtdesc *f = a;
        unsigned i = f->index;
        if (f->type != CAPTURE || i >= FORMATS) return EINVAL;
        memset(f, 0, sizeof *f);
        f->index = i; f->type = CAPTURE; f->pixelformat = formats[i].code; f->flags = i == MJPG ? V4L2_FMT_FLAG_COMPRESSED : 0;
        name((char *) f->description, sizeof f->description, formats[i].name);
        return 0;
    }
    case VIDIOC_ENUM_FRAMESIZES: return listed_size(c, a);
    case VIDIOC_ENUM_FRAMEINTERVALS: return listed_rate(c, a);
    case VIDIOC_G_FMT: { struct v4l2_format *f = a; if (f->type != CAPTURE) return EINVAL; refresh(c); describe(&f->fmt.pix, c->kind, c->w, c->h); return 0; }
    case VIDIOC_TRY_FMT: return format(c, a, 0);
    case VIDIOC_S_FMT: return format(c, a, 1);
    case VIDIOC_G_PARM: return rate(c, a, 0);
    case VIDIOC_S_PARM: return rate(c, a, 1);
    case VIDIOC_REQBUFS: return buffers(c, a);
    case VIDIOC_CREATE_BUFS: return more_buffers(c, a);
    case VIDIOC_QUERYBUF: return buffer(c, a);
    case VIDIOC_QBUF: return queue(c, fd, a);
    case VIDIOC_DQBUF: return dequeue(c, fd, a);
    case VIDIOC_STREAMON: return start(c, a);
    case VIDIOC_STREAMOFF: return stop(c, fd, a);
    case VIDIOC_ENUMINPUT: {
        struct v4l2_input *i = a;
        if (i->index) return EINVAL;
        memset(i, 0, sizeof *i);
        name((char *) i->name, sizeof i->name, "Camera"); i->type = V4L2_INPUT_TYPE_CAMERA;
        return 0;
    }
    case VIDIOC_G_INPUT: *(int *) a = 0; return 0;
    case VIDIOC_S_INPUT: return *(int *) a ? EINVAL : 0;
    case VIDIOC_G_PRIORITY: *(unsigned *) a = highest(c); return 0;
    case VIDIOC_S_PRIORITY: if (*(unsigned *) a < V4L2_PRIORITY_BACKGROUND || *(unsigned *) a > V4L2_PRIORITY_RECORD) return EINVAL; if (c->priority < highest(c)) return EBUSY; c->priority = *(unsigned *) a; return 0;
    case VIDIOC_CROPCAP: { struct v4l2_cropcap *r = a; if (r->type != CAPTURE && r->type != V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE) return EINVAL; r->pixelaspect = (struct v4l2_fract) {1, 1}; whole(c, &r->defrect); return whole(c, &r->bounds); }
    case VIDIOC_G_SELECTION: { struct v4l2_selection *s = a; return (s->type != CAPTURE && s->type != V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE) || (s->target != V4L2_SEL_TGT_CROP_DEFAULT && s->target != V4L2_SEL_TGT_CROP_BOUNDS) ? EINVAL : whole(c, &s->r); }
    case VIDIOC_QUERYCTRL: return query(c, a);
    case VIDIOC_QUERY_EXT_CTRL: return query_ext(c, a);
    case VIDIOC_QUERYMENU: return menu(c, a);
    case VIDIOC_G_CTRL: { struct v4l2_control *v = a; int e = check(c, v->id, NULL, &k, 0); return e ? e : read_control(c, v->id, &v->value); }
    case VIDIOC_S_CTRL: { struct v4l2_control *v = a; int e = check(c, v->id, &v->value, &k, 1); return e ? e : write_control(c, v->id, v->value); }
    case VIDIOC_G_EXT_CTRLS: return several(c, a, 0, 0);
    case VIDIOC_S_EXT_CTRLS: return several(c, a, 1, 0);
    case VIDIOC_TRY_EXT_CTRLS: return several(c, a, 1, 1);
    default: return ENOTTY;
    }
}

int camera_ioctl(int fd, unsigned request, void *arg, int *result) {
    struct camera *c;
    if (_IOC_TYPE(request) != 'V' || !(c = find(fd))) return 0;
    int before = errno, e;
    long nothing[32] = {0};   // as large as the largest request
    e = answer(c, fd, request, arg ? arg : nothing);
    if (!arg && e != ENOTTY) e = EFAULT;
    errno = e ? e : before;
    *result = e ? -1 : 0;
    return 1;
}

// ---- what stands in front of the C library ----

SHOW void *vm_mmap(void *at, size_t n, int prot, int flags, int fd, off_t from) __asm__("mmap");
void *vm_mmap(void *at, size_t n, int prot, int flags, int fd, off_t from) {
    struct camera *c = fd >= 0 && cameras ? find(fd) : NULL;
    if (!c) return (void *) done(raw(SYS_mmap, (long) at, (long) n, prot, flags, fd, from));
    int before = errno, memory = -1, e;
    if (!n || n > APART || from % APART || from / APART >= c->count || !(flags & MAP_SHARED)) { errno = EINVAL; return MAP_FAILED; }
    if ((e = ask(c, "map", NULL, 0, NULL, 0, &memory))) { errno = e; return MAP_FAILED; }
    long r = raw(SYS_mmap, (long) at, (long) n, prot, flags, memory, from);
    raw(SYS_close, memory, 0, 0, 0, 0, 0);
    if (r < 0 && r > -4096) return (void *) done(r);
    __atomic_fetch_or(&c->state[from / APART], MAPPED, __ATOMIC_ACQ_REL);
    errno = before;
    return (void *) r;
}
SHOW void *vm_mmap64(void *at, size_t n, int prot, int flags, int fd, off_t from) __asm__("mmap64") __attribute__((alias("mmap")));

// Some programs check once more, after opening it, that they have a device.
static int described(int fd, struct stat *st) {
    int r = (int) done(raw(SYS_fstat, fd, (long) st, 0, 0, 0, 0));
    struct camera *c = r || !cameras || !S_ISSOCK(st->st_mode) ? NULL : find(fd);
    if (c) { st->st_mode = S_IFCHR | 0660; st->st_rdev = makedev(81, (unsigned) c->number); }
    return r;
}
#define FSTAT(name) SHOW int vm_##name(int fd, struct stat *st) __asm__(#name); int vm_##name(int fd, struct stat *st) { return described(fd, st); }
#define FXSTAT(name) SHOW int vm_##name(int v, int fd, struct stat *st) __asm__(#name); int vm_##name(int v, int fd, struct stat *st) { (void) v; return described(fd, st); }
FSTAT(fstat) FSTAT(fstat64) FXSTAT(__fxstat) FXSTAT(__fxstat64)

/**
 * Whether Firefox asks for memory without a name. It wants to open that a second time, read-only, which Android refuses to every app. Its main process
 * notices and uses files instead, but the processes for the pages do not try it, find something else than they expect and end. Without such memory, all of them use files.
 */
static int firefox(const char *name) {
    const char *is = "mozilla-ipc";
    while (*is && *name == *is) { name++; is++; }
    return !*is;
}

// libv4l2, which many programs use for cameras, makes its system calls this way. So does Firefox for its memory.
SHOW long vm_syscall(long n, long a, long b, long c, long d, long e, long f) __asm__("syscall");
long vm_syscall(long n, long a, long b, long c, long d, long e, long f) {
    int r;
    if (n == SYS_ioctl && camera_ioctl((int) a, (unsigned) b, (void *) c, &r)) return r;
    if (n == SYS_mmap) return (long) vm_mmap((void *) a, (size_t) b, (int) c, (int) d, (int) e, f);
    if (n == SYS_openat && video((const char *) b) >= 0) return camera_open((const char *) b, (int) c);
#ifdef SYS_open
    if (n == SYS_open && video((const char *) a) >= 0) return camera_open((const char *) a, (int) b);
#endif
    if (n == SYS_memfd_create && a && firefox((const char *) a)) return done(-ENOSYS);
    return done(raw(n, a, b, c, d, e, f));
}
