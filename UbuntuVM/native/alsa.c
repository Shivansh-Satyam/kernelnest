// The way of ALSA programs, such as aplay, to the phone's speaker and microphone: /etc/asound.conf makes this file the device "default".
// It speaks PulseAudio's protocol to the app (see Pulse.java), but only the few words needed here. ALSA's own plugin for that would bring 100 MB of other packages.
// Like the shim it runs under glibc and musl and links to neither. It only needs libasound, whose interface for plugins is written down here.
#include "shim.h"
#include <errno.h>
#undef errno
#define errno (*__errno_location())
#include <fcntl.h>
#include <poll.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

// ---- libasound ----

typedef struct { void *addr; unsigned first, step; } area;
typedef struct io io;
typedef struct {
    int (*start)(io *), (*stop)(io *);
    long (*pointer)(io *), (*transfer)(io *, const area *, unsigned long, unsigned long);
    int (*close)(io *), (*hw_params)(io *, void *), (*hw_free)(io *), (*sw_params)(io *, void *), (*prepare)(io *), (*drain)(io *), (*pause)(io *, int), (*resume)(io *);
    int (*poll_descriptors_count)(io *), (*poll_descriptors)(io *, struct pollfd *, unsigned), (*poll_revents)(io *, struct pollfd *, unsigned, unsigned short *);
    void (*dump)(io *, void *);
    int (*delay)(io *, long *);
} io_calls;
struct io {
    unsigned version; const char *name; unsigned flags; int poll_fd; unsigned poll_events, mmap_rw;
    const io_calls *callback; void *private_data; void *pcm;
    int stream, state; volatile unsigned long appl_ptr, hw_ptr; int nonblock;
    int access, format; unsigned channels, rate; unsigned long period_size, buffer_size;
};
extern int snd_pcm_ioplug_create(io *, const char *, int stream, int mode), snd_pcm_ioplug_delete(io *);
extern int snd_pcm_ioplug_set_param_minmax(io *, int type, unsigned min, unsigned max), snd_pcm_ioplug_set_param_list(io *, int type, unsigned n, const unsigned *list);
extern int snd_pcm_sw_params_get_avail_min(const void *, unsigned long *);

typedef struct ctl ctl;
typedef struct {
    void (*close)(ctl *);
    int (*elem_count)(ctl *), (*elem_list)(ctl *, unsigned, void *);
    unsigned long (*find_elem)(ctl *, const void *);
    void (*free_key)(ctl *, unsigned long);
    int (*get_attribute)(ctl *, unsigned long, int *, unsigned *, unsigned *), (*get_integer_info)(ctl *, unsigned long, long *, long *, long *);
    void *other[3];   // 64 bits and lists
    int (*read_integer)(ctl *, unsigned long, long *);
    void *other2[4];
    int (*write_integer)(ctl *, unsigned long, long *);
    void *other3[4];
    void (*subscribe_events)(ctl *, int);
    int (*read_event)(ctl *, void *, unsigned *);
    void *poll[3];
} ctl_calls;
struct ctl {
    unsigned version; int card_idx; char id[16], driver[16], name[32], longname[80], mixername[80]; int poll_fd;
    const ctl_calls *callback; void *private_data, *handle; int nonblock, subscribed; void *tlv;
};
extern int snd_ctl_ext_create(ctl *, const char *, int mode), snd_ctl_ext_delete(ctl *);
extern void snd_ctl_elem_id_set_interface(void *, int), snd_ctl_elem_id_set_name(void *, const char *);
extern const char *snd_ctl_elem_id_get_name(const void *);

enum { ACCESS, FORMAT, CHANNELS, RATE, PERIOD_BYTES, BUFFER_BYTES, PERIODS };

/** ALSA's number of a sample format, PulseAudio's, and the bytes of a sample. */
static const unsigned char FORMATS[][3] = {{2, 3, 2}, {14, 5, 4}, {10, 7, 4}, {32, 9, 3}, {6, 11, 4}, {3, 4, 2}, {1, 0, 1}, {15, 6, 4}, {11, 8, 4}, {33, 10, 3}, {7, 12, 4}, {21, 1, 1}, {20, 2, 1}};
#define COUNT(a) (sizeof a / sizeof *(a))

// ---- The conversation with the app ----

enum { REPLY = 2, CREATE_PLAYBACK, DELETE_PLAYBACK, CREATE_RECORD, DELETE_RECORD, AUTH = 8, SET_NAME, DRAIN = 12, LATENCY = 14, SINK_INFO = 21, SOURCE_INFO = 23, SUBSCRIBE = 35, SINK_VOLUME, SOURCE_VOLUME = 38,
    SINK_MUTE, SOURCE_MUTE, CORK_PLAYBACK, REQUEST = 61, PLAYBACK_KILLED = 64, RECORD_KILLED, EVENT, CORK_RECORD = 58 };

typedef struct {
    int fd; unsigned tag; int gone;
    unsigned char in[1500]; unsigned got;   // the last answer, without its first two numbers
    unsigned long asked;                     // bytes that the app wants to have, in total
    unsigned skip;                           // bytes of a sound packet that were not fetched yet
    unsigned char *ring; unsigned long size, wrote, read;   // what was recorded and not yet taken
    int changed;                             // a volume did
} talk;

typedef struct { unsigned char b[1000]; unsigned n; } words;

static void raw(words *w, unsigned v, int bytes) { while (bytes--) w->b[w->n++] = (unsigned char) (v >> 8 * bytes); }
static void num(words *w, unsigned v) { w->b[w->n++] = 'L'; raw(w, v, 4); }
static void yes(words *w, int v) { w->b[w->n++] = v ? '1' : '0'; }
static void text(words *w, const char *s) {
    if (!s) { w->b[w->n++] = 'N'; return; }
    size_t l = strlen(s) + 1;
    w->b[w->n++] = 't';
    memcpy(w->b + w->n, s, l);
    w->n += (unsigned) l;
}
static void property(words *w, const char *key, const char *value) {
    unsigned l = (unsigned) strlen(value) + 1;
    text(w, key); num(w, l);
    w->b[w->n++] = 'x'; raw(w, l, 4);
    memcpy(w->b + w->n, value, l);
    w->n += l;
}

static int put(talk *t, const void *b, size_t n) {
    const char *p = b;
    while (n) {
        ssize_t r = send(t->fd, p, n, MSG_NOSIGNAL);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) { t->gone = 1; return -ENODEV; }
        p += r; n -= (size_t) r;
    }
    return 0;
}

static int get(talk *t, void *b, size_t n) {
    char *p = b;
    while (n) {
        ssize_t r = recv(t->fd, p, n, 0);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) { t->gone = 1; return -ENODEV; }
        p += r; n -= (size_t) r;
    }
    return 0;
}

static void begin(words *w, talk *t, int what) { w->n = 20; num(w, (unsigned) what); num(w, ++t->tag); }

static int say(talk *t, words *w) {
    unsigned n = w->n;
    w->n = 0;
    raw(w, n - 20, 4); raw(w, ~0u, 4); raw(w, 0, 4); raw(w, 0, 4); raw(w, 0, 4);
    return put(t, w->b, n);
}

static unsigned number(const unsigned char *b) { return (unsigned) b[0] << 24 | (unsigned) b[1] << 16 | (unsigned) b[2] << 8 | b[3]; }

/** Reads the next packet. Returns the tag of an answer, 0 for something else, or an error below 0. */
static int hear(talk *t) {
    unsigned char h[20];
    if (t->gone) return -ENODEV;
    if (!t->skip) {
        if (get(t, h, 20)) return -ENODEV;
        unsigned n = number(h), keep = n < sizeof t->in ? n : sizeof t->in;
        if (number(h + 4) != ~0u) t->skip = n;
        else {
            if (n < 10 || get(t, t->in, keep)) return -ENODEV;
            for (unsigned char waste[256]; n > keep; ) { unsigned part = n - keep < sizeof waste ? n - keep : sizeof waste; if (get(t, waste, part)) return -ENODEV; n -= part; }
            unsigned what = number(t->in + 1), tag = number(t->in + 6);
            t->got = keep;
            if (what == REQUEST && keep >= 20) t->asked += number(t->in + 16);
            if (what == PLAYBACK_KILLED || what == RECORD_KILLED) t->gone = 1;
            if (what == EVENT) t->changed = 1;
            if (what == REPLY) return (int) tag;
            return what == 0 ? -(int) number(t->in + 11) - 1000 : 0;
        }
    }
    unsigned long at = t->size ? t->wrote % t->size : 0, room = t->size - (t->wrote - t->read), n = t->skip;
    if (n > room) n = room;
    if (n > t->size - at) n = t->size - at;
    if (n && get(t, t->ring + at, n)) return -ENODEV;
    t->wrote += n;
    t->skip -= (unsigned) n;
    return 0;
}

/** Sends a question and waits for its answer, which is then in t->in from byte 10 on. */
static int ask(talk *t, words *w) {
    int e = say(t, w);
    if (e) return e;
    for (int r; (r = hear(t)) != (int) t->tag; ) {
        if (r == -1001) {
            static const char why[] = "The microphone is switched off for Linux, or Android does not allow it. The app shows it under Settings > Hardware.\n";
            if (write(STDERR_FILENO, why, sizeof why - 1) < 0) return -EACCES;
            return -EACCES;
        }
        if (r < 0) return r < -1000 ? -EINVAL : r;
        if (t->skip) t->read = t->wrote;   // sound nobody takes must not block the way
    }
    return 0;
}

/** Fetches what has arrived, without waiting. */
static void pump(talk *t) {
    struct pollfd p = {t->fd, POLLIN, 0};
    while (!t->gone && !(t->skip && t->wrote - t->read >= t->size) && poll(&p, 1, 0) > 0) hear(t);
}

static int call(talk *t) {
    words w;
    struct sockaddr_un a = {.sun_family = AF_UNIX, .sun_path = "/run/vm/pulse"};
    if ((t->fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0)) < 0) return -errno;
    if (connect(t->fd, (struct sockaddr *) &a, sizeof a)) { close(t->fd); return -ENODEV; }
    begin(&w, t, AUTH);
    num(&w, 33);
    w.b[w.n++] = 'x'; raw(&w, 256, 4);
    memset(w.b + w.n, 0, 256); w.n += 256;
    int e = ask(t, &w);
    if (!e) {
        char me[64] = "ALSA program";
        int f = open("/proc/self/comm", O_RDONLY | O_CLOEXEC);
        ssize_t n = f < 0 ? 0 : read(f, me, sizeof me - 1);
        if (f >= 0) close(f);
        if (n > 1) me[n - 1] = 0;
        begin(&w, t, SET_NAME);
        w.b[w.n++] = 'P'; property(&w, "application.name", me); text(&w, NULL);
        e = ask(t, &w);
    }
    if (e) close(t->fd);
    return e;
}

// ---- Playing and recording ----

typedef struct {
    io io; talk t;
    int ready;                      // an eventfd that is readable while the program has something to do
    int open; unsigned channel, frame;
    unsigned long first, sent;      // what the app wanted at the start, and all that it got
    unsigned long at;               // the position in frames that ALSA was told
    unsigned long least;            // frames that make it worth waking the program
} stream;

static int playing(stream *s) { return s->io.stream == 0; }

/** The bytes the program may write, or can read. */
static unsigned long room(stream *s) {
    if (!playing(s)) return s->t.wrote - s->t.read;
    unsigned long waiting = s->sent - (s->t.asked - s->first), all = s->io.buffer_size * s->frame;
    return waiting < all ? all - waiting : 0;
}

static int mark(stream *s) {
    int now = s->t.gone || (s->open && room(s) >= s->least * s->frame);
    unsigned long long v = 1;
    if (now) { if (write(s->ready, &v, 8) < 0) return 1; }
    else if (read(s->ready, &v, 8) < 0) return 0;
    return now;
}

static int cork(stream *s, int on) {
    words w;
    begin(&w, &s->t, playing(s) ? CORK_PLAYBACK : CORK_RECORD);
    num(&w, s->channel); yes(&w, on);
    return s->open ? say(&s->t, &w) : -EBADFD;
}

static int stop(io *i) {
    stream *s = i->private_data;
    if (!s->open) return 0;
    words w;
    begin(&w, &s->t, playing(s) ? DELETE_PLAYBACK : DELETE_RECORD);
    num(&w, s->channel);
    s->open = 0;
    ask(&s->t, &w);
    s->t.read = s->t.wrote;
    mark(s);
    return 0;
}

static int prepare(io *i) {
    stream *s = i->private_data;
    static const unsigned char PLACES[] = {1, 2, 5, 6, 3, 7, 10, 11};   // front, rear, center, bass, side
    stop(i);
    unsigned f = 0, c = i->channels, all, part, none = ~0u;
    while (f < COUNT(FORMATS) - 1 && FORMATS[f][0] != i->format) f++;
    s->frame = FORMATS[f][2] * c;
    all = (unsigned) i->buffer_size * s->frame;
    part = i->rate / 100 < i->period_size ? i->rate / 100 : (unsigned) i->period_size;
    words w;
    begin(&w, &s->t, playing(s) ? CREATE_PLAYBACK : CREATE_RECORD);
    w.b[w.n++] = 'a'; raw(&w, FORMATS[f][1], 1); raw(&w, c, 1); raw(&w, i->rate, 4);
    w.b[w.n++] = 'm'; raw(&w, c, 1);
    for (unsigned k = 0; k < c; k++) raw(&w, c == 1 ? 0 : c == 3 && k == 2 ? 3 : PLACES[k], 1);
    num(&w, none); text(&w, NULL);
    num(&w, none);          // as much as fits may wait
    yes(&w, 1);             // it begins with start()
    if (playing(s)) { num(&w, all); num(&w, s->frame); num(&w, part * s->frame); num(&w, 0); w.b[w.n++] = 'v'; raw(&w, 1, 1); raw(&w, 65536, 4); }
    else num(&w, part * s->frame);
    for (int k = 0; k < 9; k++) yes(&w, 0);
    w.b[w.n++] = 'P'; property(&w, "media.name", "ALSA"); text(&w, NULL);
    if (playing(s)) { for (int k = 0; k < 7; k++) yes(&w, 0); w.b[w.n++] = 'B'; raw(&w, 0, 1); }
    else {
        num(&w, none);
        for (int k = 0; k < 3; k++) yes(&w, 0);
        w.b[w.n++] = 'B'; raw(&w, 0, 1); w.b[w.n++] = 'v'; raw(&w, 1, 1); raw(&w, 65536, 4);
        for (int k = 0; k < 5; k++) yes(&w, 0);
        if (s->t.size != all) { free(s->t.ring); s->t.ring = malloc(all); s->t.size = s->t.ring ? all : 0; }
        s->t.wrote = s->t.read = 0;
        if (!s->t.size) return -ENOMEM;
    }
    s->t.asked = 0;
    int e = ask(&s->t, &w);
    if (e) return e;
    s->channel = number(s->t.in + 11);
    s->first = s->t.asked = playing(s) ? number(s->t.in + 21) : 0;
    s->sent = s->at = 0;
    if (!s->least) s->least = i->period_size;
    s->open = 1;
    mark(s);
    return 0;
}

static int start(io *i) { return cork(i->private_data, 0); }
static int halt(io *i, int on) { return cork(i->private_data, on); }

static long pointer(io *i) {
    stream *s = i->private_data;
    pump(&s->t);
    mark(s);
    if (s->t.gone) return -ENODEV;
    if (!s->open) return (long) (s->at % i->buffer_size);
    unsigned long now = (playing(s) ? s->t.asked - s->first : s->t.wrote) / s->frame;
    if (playing(s) && now > s->sent / s->frame) now = s->sent / s->frame;
    // ALSA cannot tell a whole round from none, so the rest of such a step waits for the next call.
    if (now - s->at >= i->buffer_size) now = s->at + i->buffer_size - 1;
    s->at = now;
    return (long) (now % i->buffer_size);
}

static long transfer(io *i, const area *a, unsigned long offset, unsigned long n) {
    stream *s = i->private_data;
    char *b = (char *) a->addr + (a->first + a->step * offset) / 8;
    unsigned long left = n * s->frame, most = 65520 / s->frame * s->frame;
    if (!s->open) return -EBADFD;
    if (playing(s)) while (left) {
        unsigned part = (unsigned) (left < most ? left : most);
        words w = {.n = 0};
        raw(&w, part, 4); raw(&w, s->channel, 4); raw(&w, 0, 4); raw(&w, 0, 4); raw(&w, 0, 4);
        if (put(&s->t, w.b, 20) || put(&s->t, b, part)) return -ENODEV;
        b += part; left -= part; s->sent += part;
    } else {
        talk *t = &s->t;
        if (left > t->wrote - t->read) left = (t->wrote - t->read) / s->frame * s->frame;
        n = left / s->frame;
        while (left) {
            unsigned long at = t->read % t->size, part = left < t->size - at ? left : t->size - at;
            memcpy(b, t->ring + at, part);
            b += part; left -= part; t->read += part;
        }
        pump(t);
    }
    mark(s);
    return (long) n;
}

static int drain(io *i) {
    stream *s = i->private_data;
    if (!playing(s) || !s->open) return 0;
    words w;
    int e = cork(s, 0);   // a short sound may not have begun yet
    begin(&w, &s->t, DRAIN);
    num(&w, s->channel);
    return e ? e : ask(&s->t, &w);
}

static int delay(io *i, long *frames) {
    stream *s = i->private_data;
    if (!s->open) { *frames = 0; return 0; }
    if (!playing(s)) { pump(&s->t); *frames = (long) ((s->t.wrote - s->t.read) / s->frame) + i->rate / 50; return 0; }
    words w;
    begin(&w, &s->t, LATENCY);
    num(&w, s->channel); w.b[w.n++] = 'T'; raw(&w, 0, 4); raw(&w, 0, 4);
    int e = ask(&s->t, &w);
    if (e) return e;
    // the time in Android's hands (at byte 10), and how much is still in the app: written (47) less read (56)
    unsigned long us = number(s->t.in + 15), waits = number(s->t.in + 52) - number(s->t.in + 61);
    *frames = (long) ((unsigned long long) us * i->rate / 1000000 + (unsigned) waits / s->frame);
    return 0;
}

static int sw_params(io *i, void *p) {
    stream *s = i->private_data;
    unsigned long n = 0;
    if (snd_pcm_sw_params_get_avail_min(p, &n) == 0 && n) s->least = n < i->buffer_size ? n : i->buffer_size;
    mark(s);
    return 0;
}

static int hw_free(io *i) { ((stream *) i->private_data)->least = 0; return stop(i); }

static int over(io *i) {
    stream *s = i->private_data;
    close(s->t.fd); close(s->ready);
    free(s->t.ring); free(s);
    return 0;
}

static int poll_count(io *i) { (void) i; return 2; }
static int poll_list(io *i, struct pollfd *p, unsigned space) {
    stream *s = i->private_data;
    if (space < 2) return -EINVAL;
    p[0] = (struct pollfd) {s->t.fd, POLLIN, 0};
    p[1] = (struct pollfd) {s->ready, POLLIN, 0};
    return 2;
}
static int poll_events(io *i, struct pollfd *p, unsigned n, unsigned short *events) {
    stream *s = i->private_data;
    (void) p; (void) n;
    pump(&s->t);
    *events = s->t.gone ? POLLERR : mark(s) ? playing(s) ? POLLOUT : POLLIN : 0;
    return 0;
}

static const io_calls CALLS = {start, stop, pointer, transfer, over, NULL, hw_free, sw_params, prepare, drain, halt, NULL, poll_count, poll_list, poll_events, NULL, delay};

SHOW char __snd_pcm_vm_open_dlsym_pcm_001;   // tells ALSA for which of its versions this was made
SHOW int _snd_pcm_vm_open(void **pcm, const char *name, void *root, void *conf, int direction, int mode) {
    (void) root; (void) conf;
    stream *s = calloc(1, sizeof *s);
    if (!s) return -ENOMEM;
    s->ready = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    int e = s->ready < 0 ? -errno : call(&s->t);
    if (e) { if (s->ready >= 0) close(s->ready); free(s); return e; }
    s->io = (io) {.version = 0x010001, .name = "The phone's sound", .poll_fd = s->ready, .poll_events = POLLIN, .callback = &CALLS, .private_data = s};
    if ((e = snd_pcm_ioplug_create(&s->io, name, direction, mode)) < 0) { over(&s->io); return e; }
    unsigned access = 3, formats[COUNT(FORMATS)];
    for (unsigned k = 0; k < COUNT(FORMATS); k++) formats[k] = FORMATS[k][0];
    snd_pcm_ioplug_set_param_list(&s->io, ACCESS, 1, &access);
    snd_pcm_ioplug_set_param_list(&s->io, FORMAT, COUNT(FORMATS), formats);
    snd_pcm_ioplug_set_param_minmax(&s->io, CHANNELS, 1, direction == 0 ? 8 : 2);
    snd_pcm_ioplug_set_param_minmax(&s->io, RATE, 4000, 192000);
    snd_pcm_ioplug_set_param_minmax(&s->io, PERIOD_BYTES, 128, 1 << 20);
    snd_pcm_ioplug_set_param_minmax(&s->io, BUFFER_BYTES, 4096, 4 << 20);
    snd_pcm_ioplug_set_param_minmax(&s->io, PERIODS, 2, 1024);
    *pcm = s->io.pcm;
    return 0;
}

// ---- The volume, for alsamixer and amixer ----

typedef struct { ctl ctl; talk t; unsigned told; } mixer;

static const char *const CONTROLS[] = {"Master Playback Volume", "Master Playback Switch", "Capture Volume", "Capture Switch"};

/** Asks for the volume and the switch of the speaker (0) or of the microphone (2). */
static int look(mixer *m, unsigned long which, long *volume, long *on) {
    words w;
    begin(&w, &m->t, which < 2 ? SINK_INFO : SOURCE_INFO);
    num(&w, which < 2 ? 0 : 1); text(&w, NULL);
    int e = ask(&m->t, &w);
    if (e) return e;
    unsigned p = 15;   // after the number come two texts, the format, the places of the channels, and the module
    for (int k = 0; k < 2; k++) while (p < m->t.got && m->t.in[p++]) { }
    p += 7 + 2 + m->t.in[p + 8] + 5;
    if (p + 12 > m->t.got || m->t.in[p] != 'v') return -EIO;
    *volume = (long) ((number(m->t.in + p + 2) * 100ull + 32768) / 65536);
    *on = m->t.in[p + 2 + 4 * m->t.in[p + 1]] == '0';
    return 0;
}

static int elem_count(ctl *c) { (void) c; return COUNT(CONTROLS); }
static int elem_list(ctl *c, unsigned n, void *id) {
    (void) c;
    if (n >= COUNT(CONTROLS)) return -EINVAL;
    snd_ctl_elem_id_set_interface(id, 2);
    snd_ctl_elem_id_set_name(id, CONTROLS[n]);
    return 0;
}
static unsigned long find_elem(ctl *c, const void *id) {
    (void) c;
    const char *name = snd_ctl_elem_id_get_name(id);
    for (unsigned k = 0; k < COUNT(CONTROLS); k++) if (strcmp(name, CONTROLS[k]) == 0) return k;
    return ~0ul;
}
static int get_attribute(ctl *c, unsigned long key, int *type, unsigned *access, unsigned *count) { (void) c; *type = key % 2 ? 1 : 2; *access = 3; *count = 1; return 0; }
static int get_integer_info(ctl *c, unsigned long key, long *min, long *max, long *step) { (void) c; (void) key; *min = 0; *max = 100; *step = 0; return 0; }
static int read_integer(ctl *c, unsigned long key, long *value) {
    long volume, on;
    int e = look(c->private_data, key, &volume, &on);
    if (!e) *value = key % 2 ? on : volume;
    return e;
}
static int write_integer(ctl *c, unsigned long key, long *value) {
    static const int WHAT[] = {SINK_VOLUME, SINK_MUTE, SOURCE_VOLUME, SOURCE_MUTE};
    mixer *m = c->private_data;
    long now, x;
    int e = read_integer(c, key, &now);
    if (e || now == *value) return e;
    words w;
    begin(&w, &m->t, WHAT[key]);
    num(&w, key < 2 ? 0 : 1); text(&w, NULL);
    x = *value;
    if (key % 2) yes(&w, !x);
    else { w.b[w.n++] = 'v'; raw(&w, 1, 1); raw(&w, (unsigned) ((x * 65536 + 50) / 100), 4); }
    e = ask(&m->t, &w);
    return e ? e : 1;
}
static void subscribe_events(ctl *c, int on) {
    mixer *m = c->private_data;
    words w;
    begin(&w, &m->t, SUBSCRIBE);
    num(&w, on ? 3 : 0);   // speakers and microphones
    ask(&m->t, &w);
}
/** After a change every control may have a new value. */
static int read_event(ctl *c, void *id, unsigned *mask) {
    mixer *m = c->private_data;
    pump(&m->t);
    if (m->t.gone) return -ENODEV;
    if (m->t.changed) { m->t.changed = 0; m->told = 0; }
    if (m->told >= COUNT(CONTROLS)) return -EAGAIN;
    elem_list(c, m->told++, id);
    *mask = 1;
    return 1;
}
static void close_mixer(ctl *c) { mixer *m = c->private_data; close(m->t.fd); free(m); }

static const ctl_calls MIXER = {.close = close_mixer, .elem_count = elem_count, .elem_list = elem_list, .find_elem = find_elem, .get_attribute = get_attribute, .get_integer_info = get_integer_info,
    .read_integer = read_integer, .write_integer = write_integer, .subscribe_events = subscribe_events, .read_event = read_event};

SHOW char __snd_ctl_vm_open_dlsym_control_001;
SHOW int _snd_ctl_vm_open(void **handle, const char *name, void *root, void *conf, int mode) {
    (void) root; (void) conf;
    mixer *m = calloc(1, sizeof *m);
    if (!m) return -ENOMEM;
    int e = call(&m->t);
    if (e) { free(m); return e; }
    m->told = COUNT(CONTROLS);
    m->ctl = (ctl) {.version = 0x010000, .id = "phone", .driver = "VirtualMachine", .name = "Phone", .longname = "The phone's speaker and microphone", .mixername = "Phone",
        .poll_fd = m->t.fd, .callback = &MIXER, .private_data = m};
    if ((e = snd_ctl_ext_create(&m->ctl, name, mode)) < 0) { close_mixer(&m->ctl); return e; }
    *handle = m->ctl.handle;
    return 0;
}
