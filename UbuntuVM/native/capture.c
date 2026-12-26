// Records the packets of Linux programs, or of the whole phone, and passes them on. Needs no root and no server.
// Android hands them to the app through a VPN interface (see Capture.java). Behind this VPN there is nothing but the engine below:
// it ends each connection itself and opens the same one from the phone to its real goal, for all of them on one thread.
#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/errqueue.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

enum { FIN = 1, SYN = 2, RST = 4, PSH = 8, ACK = 16 };
enum { TCP = 6, UDP = 17, PING = 1, PING6 = 58, FRAGMENT = 44 };
enum {
    MTU = 1500,
    RING = 1 << 16,         // what one connection may keep in memory for each direction
    RINGS = 1024,           // and all of them together
    FLOWS = 6000, BUCKETS = 4096,
    WAITING = 2048,         // packets from the programs that wait here: the kernel holds only 500 and loses the rest
    BATCH = 128,            // of these are worked on before everyone else gets a turn
    BACKLOG = 8 << 20,      // what a slow reader may lag behind before packets are left out of its recording
    PIECES = 16,            // packets in fragments at the same time
};
enum { ENOUGH = 0, GONE = 1, STOPPED = 2 };   // why a recording ended: as wished, without a reader, or by Android
enum { OURS = 1, FOREIGN = 2 };   // whether a packet belongs to a Linux program or to another app

#define MIN(a, b) ((a) < (b) ? (a) : (b))

struct ring { uint8_t *b; uint32_t at, n; };

/** A TCP connection, or everything that one UDP port or one ping program sends. "Program" is the side of the phone, "far" the real goal. */
struct flow {
    struct flow *same, *older, *newer, *dead;   // same bucket; order of last use; waiting to be freed
    uint8_t proto, v, src[16], dst[16];
    uint16_t sport, dport;
    int fd;
    uint32_t events;        // what epoll watches the far side for
    int64_t used, due;      // milliseconds; due: when to look after it again, or 0
    int ttl;
    uint8_t watched, brief;   // known to epoll; only asked for names so far
    uint8_t owner;
    // ---- TCP only
    uint8_t connecting, answered;   // to the far side; by the program
    uint8_t eof, ended;             // the far side has sent everything; the program has confirmed that
    uint8_t finished, shut;         // the program has sent everything; the far side was told
    uint8_t deaf, broken;           // the far side takes nothing more; it is gone, and only what it had sent is left to deliver
    uint8_t starved;                // waits for memory, because all other connections have it
    uint8_t ack, scaled, shift, probed, tries, slower, dups;
    uint16_t mss;
    uint32_t rcv;           // the next byte expected from the program
    uint32_t una, nxt, max; // to the program: the first byte it has not confirmed, the next one to send, the highest one sent
    uint32_t wnd;           // how much it takes beyond una
    uint32_t told;          // the free space it was last told about
    int64_t since;          // when it began to connect
    struct ring down, up;   // from the far side, and to it
};

/** One recording: a connection to a program that reads packets. */
struct listener {
    struct listener *next;
    int fd, watched, slow, phone;   // phone: wants the packets of all apps
    int64_t until;
    uint32_t snap;
    char *b;
    size_t from, to, size, frame;   // frame: where the block being filled starts, or -1
    uint64_t packets, missed;
    struct test *tests; int count;
    int done, why;
};

/** One step of a filter, in the order in which a stack machine runs them. */
struct test { uint8_t op, dir, proto, v, bits; uint16_t lo, hi; uint8_t a[16]; };
enum { ALL_OF = 1, ANY_OF, NOT, IS_PROTO, IS_V, PORT, NET, SHORTER, LONGER, NEVER };

struct piece { uint8_t v, proto, src[16], dst[16], ttl; uint32_t id, have, total; int64_t at; uint8_t *b, seen[1024]; };

/** A packet from a program. */
struct packet { uint8_t v, proto, ttl; const uint8_t *src, *dst; uint8_t *l4; uint32_t n; };

static struct {
    // ---- shared, under the lock
    pthread_mutex_t lock;
    pthread_cond_t changed;
    int open_port, open_v;     // the user's proxy, which the firewall lets through
    uint8_t open_to[16];
    uint8_t server[8][17];     // the network's name servers, which the firewall lets through at home: 4 or 6, then the address
    int servers;
    int rules, stopped;        // the firewall: which of the rules below are on, and how much they have stopped. Read and written with atomics
    int running, stop, wake;   // running: 1, or 2 while it is ending
    struct listener *joining;
    // ---- only for the engine's thread
    JNIEnv *env;
    jobject service;
    jmethodID protect, linux_;
    int ep, tun, over;
    int wide, owner;   // wide: the tunnel has the packets of all apps; owner: whose packet is being worked on, if that matters
    int64_t now, next, looked;
    struct flow *bucket[BUCKETS], *oldest, *newest, *dead, *acks[BATCH];
    int flows, nacks, spares, rings;
    uint32_t first, waiting;   // the next of the waiting packets, and how many there are
    struct listener *listeners;
    uint8_t *spare[64];
    struct piece *pieces[PIECES];
    uint8_t mine[2][16], real[2][16], known[2];   // the tunnel's own addresses, and the phone's, for IPv4 and IPv6
    uint16_t id;
} E = {.lock = PTHREAD_MUTEX_INITIALIZER, .changed = PTHREAD_COND_INITIALIZER, .wake = -1, .tun = -1};
static struct { uint32_t n; uint8_t b[MTU]; } in[WAITING];   // packets from the programs
static uint8_t out[65536 + 128];                             // the packet to a program

// ---- Small things ----

static uint16_t get16(const void *p) { uint16_t v; memcpy(&v, p, 2); return ntohs(v); }
static uint32_t get32(const void *p) { uint32_t v; memcpy(&v, p, 4); return ntohl(v); }
static void put16(void *p, uint16_t v) { v = htons(v); memcpy(p, &v, 2); }
static void put32(void *p, uint32_t v) { v = htonl(v); memcpy(p, &v, 4); }
static int size(int v) { return v == 4 ? 4 : 16; }
static int64_t clock_ms(void) { struct timespec t; clock_gettime(CLOCK_BOOTTIME, &t); return t.tv_sec * 1000LL + t.tv_nsec / 1000000; }

/** Adds up a checksum. Both processor types are little-endian, and the result comes out right for that. */
static uint64_t add(const uint8_t *p, size_t n, uint64_t s) {
    uint32_t w;
    uint16_t h;
    for (; n >= 4; p += 4, n -= 4) { memcpy(&w, p, 4); s += w; }
    if (n >= 2) { memcpy(&h, p, 2); s += h; p += 2; n -= 2; }
    return n ? s + *p : s;
}
static uint16_t fold(uint64_t s) { while (s >> 16) s = (s & 0xffff) + (s >> 16); return (uint16_t) s; }
static void put_sum(void *p, uint64_t s) { uint16_t c = (uint16_t) ~fold(s); memcpy(p, &c, 2); }

static socklen_t address(struct sockaddr_storage *s, int v, const uint8_t *a, uint16_t port) {
    memset(s, 0, sizeof *s);
    if (v == 4) { struct sockaddr_in *i = (void *) s; i->sin_family = AF_INET; i->sin_port = htons(port); memcpy(&i->sin_addr, a, 4); return sizeof *i; }
    struct sockaddr_in6 *i = (void *) s;
    i->sin6_family = AF_INET6; i->sin6_port = htons(port); memcpy(&i->sin6_addr, a, 16);
    return sizeof *i;
}

static const uint8_t *where(const struct sockaddr_storage *s, uint16_t *port) {
    const struct sockaddr_in *i = (const void *) s; const struct sockaddr_in6 *j = (const void *) s;
    if (port) *port = ntohs(s->ss_family == AF_INET ? i->sin_port : j->sin6_port);
    return s->ss_family == AF_INET ? (const uint8_t *) &i->sin_addr : (const uint8_t *) &j->sin6_addr;
}

/** Lets a socket use the real network. One that cannot must not be used at all: it would come back here, without end. */
static int protect(int fd) {
    jboolean ok = (*E.env)->CallBooleanMethod(E.env, E.service, E.protect, fd);
    if ((*E.env)->ExceptionCheck(E.env)) { (*E.env)->ExceptionClear(E.env); return 0; }
    return ok;
}

// ---- The sockets of Linux programs ----

/** Whether this phone lets a process take a look at another one's sockets. Tried in a process of its own, because Android ends the ones that ask for what they may not. */
static int can_borrow(void) {
    static int known = -1;
    if (known >= 0) return known;
    pid_t p = fork();
    if (p == 0) {
        signal(SIGSYS, SIG_DFL);
        int f = (int) syscall(434 /* pidfd_open */, getpid(), 0);
        _exit(f < 0 || syscall(438 /* pidfd_getfd */, f, f, 0) < 0);
    }
    int st = 1;
    while (p > 0 && waitpid(p, &st, 0) < 0 && errno == EINTR) { }
    return known = p > 0 && WIFEXITED(st) && !WEXITSTATUS(st);
}

/** Shows a function each socket of the app's other processes, until it says 1. Returns that, 0, or -1 when this phone does not allow it. */
static int each_socket(int (*see)(int fd, void *x), void *x) {
    if (!can_borrow()) return -1;
    DIR *all = opendir("/proc");
    struct dirent *e;
    int seen = 0, found = 0;
    ino_t *done = NULL;
    while (all && !found && (e = readdir(all))) {
        int pid = atoi(e->d_name);
        char path[64];
        if (pid <= 0 || pid == getpid()) continue;
        snprintf(path, sizeof path, "/proc/%d/fd", pid);
        DIR *d = opendir(path);
        if (!d) continue;
        int p = -1;
        for (struct dirent *n; !found && (n = readdir(d)); ) {
            char link[64];
            ssize_t l = readlinkat(dirfd(d), n->d_name, link, sizeof link - 1);
            if (l < 9 || memcmp(link, "socket:[", 8)) continue;
            link[l] = 0;
            ino_t node = strtoul(link + 8, NULL, 10);
            int i = 0;
            while (i < seen && done[i] != node) i++;   // several processes share one
            if (i < seen) continue;
            ino_t *more = seen % 256 ? done : realloc(done, (size_t) (seen + 256) * sizeof *done);
            if (!more) continue;
            (done = more)[seen++] = node;
            if (p < 0) p = (int) syscall(434, pid, 0);
            int fd = p < 0 ? -1 : (int) syscall(438, p, atoi(n->d_name), 0);
            if (fd < 0) continue;
            found = see(fd, x);
            close(fd);
        }
        if (p >= 0) close(p);
        closedir(d);
    }
    if (all) closedir(all);
    free(done);
    return found;
}

/** Whether a socket is the one of a ping program with this number. */
static int is_ping(int fd, void *id) {
    int proto = 0;
    uint16_t own = 0;
    socklen_t l = sizeof proto;
    struct sockaddr_storage s;
    if (getsockopt(fd, SOL_SOCKET, SO_PROTOCOL, &proto, &l) || (proto != PING && proto != PING6)) return 0;
    l = sizeof s;
    if (!getsockname(fd, (struct sockaddr *) &s, &l)) where(&s, &own);
    return own == *(uint16_t *) id;
}

/** Whether a connection belongs to a Linux program. Asked only while someone records just those and someone else the whole phone. */
static int owner(int v, int proto, const uint8_t *src, uint16_t sport, const uint8_t *dst, uint16_t dport) {
    if (proto != TCP && proto != UDP) return each_socket(is_ping, &sport) ? OURS : FOREIGN;   // Android does not say
    JNIEnv *e = E.env;
    jbyteArray a = (*e)->NewByteArray(e, size(v)), b = (*e)->NewByteArray(e, size(v));
    if (!a || !b) { (*e)->ExceptionClear(e); return OURS; }
    (*e)->SetByteArrayRegion(e, a, 0, size(v), (const jbyte *) src); (*e)->SetByteArrayRegion(e, b, 0, size(v), (const jbyte *) dst);
    jboolean ours = (*e)->CallBooleanMethod(e, E.service, E.linux_, proto, a, (jint) sport, b, (jint) dport);
    if ((*e)->ExceptionCheck(e)) (*e)->ExceptionClear(e);
    (*e)->DeleteLocalRef(e, a); (*e)->DeleteLocalRef(e, b);
    return ours ? OURS : FOREIGN;
}

// ---- Buffers ----

static int take(struct ring *r) {
    if (r->b) return 1;
    if (E.spares) r->b = E.spare[--E.spares];
    else if (E.rings >= RINGS || !(r->b = malloc(RING))) return 0;
    else E.rings++;
    r->at = r->n = 0;
    return 1;
}

static void give_back(struct ring *r) {
    if (!r->b) return;
    if (E.spares < 64) E.spare[E.spares++] = r->b; else { free(r->b); E.rings--; }
    r->b = NULL; r->n = 0;
}

/** The parts of a ring from a place on, for readv and writev. */
static int parts(struct ring *r, uint32_t from, uint32_t n, struct iovec *v) {
    uint32_t at = (r->at + from) & (RING - 1), first = MIN(n, RING - at);
    v[0].iov_base = r->b + at; v[0].iov_len = first;
    v[1].iov_base = r->b; v[1].iov_len = n - first;
    return n > first ? 2 : 1;
}

static void eat(struct ring *r, uint32_t n) { r->at = (r->at + n) & (RING - 1); r->n -= n; if (!r->n) give_back(r); }

// ---- Recording ----

static int same_net(const uint8_t *a, const uint8_t *b, int bits) {
    int n = bits / 8, rest = bits % 8;
    return !memcmp(a, b, (size_t) n) && (!rest || !((a[n] ^ b[n]) >> (8 - rest)));
}

/** Finds the transport header of a packet as far as it was kept. Returns its place, or -1. frag: whether this is a later fragment. */
static int inside(const uint8_t *b, uint32_t n, int *proto, int *frag) {
    *frag = 0;
    if (n < 20) return -1;
    if (b[0] >> 4 == 4) { *proto = b[9]; *frag = (get16(b + 6) & 0x1fff) != 0; return (b[0] & 15) * 4; }
    if (n < 40) return -1;
    uint32_t at = 40;
    *proto = b[6];
    while ((*proto == 0 || *proto == 43 || *proto == 60 || *proto == FRAGMENT) && at + 8 <= n) {
        int next = b[at];
        if (*proto == FRAGMENT) { *frag = (get16(b + at + 2) & 0xfff8) != 0; at += 8; if (*frag) { *proto = next; return (int) at; } }
        else at += (b[at + 1] + 1U) * 8;
        *proto = next;
    }
    return (int) at;
}

static int wanted(const struct listener *l, const uint8_t *b, uint32_t n, uint32_t full) {
    if (!l->count) return 1;
    int proto = -1, frag, at = inside(b, n, &proto, &frag), v = b[0] >> 4, port = at > 0 && !frag && (proto == TCP || proto == UDP) && (uint32_t) at + 4 <= n;
    uint64_t s = 0;   // the stack: one bit each, the newest lowest
    for (int i = 0; i < l->count; i++) {
        const struct test *t = &l->tests[i];
        int yes = 0;
        switch (t->op) {
            case ALL_OF: s = (s >> 1) & (s | ~1ULL); continue;
            case ANY_OF: s = (s >> 1) | (s & 1); continue;
            case NOT: s ^= 1; continue;
            case IS_PROTO: yes = proto == t->proto; break;
            case IS_V: yes = v == t->v; break;
            case SHORTER: yes = full <= t->lo; break;
            case LONGER: yes = full >= t->lo; break;
            case PORT: if (port && (!t->proto || proto == t->proto)) for (int d = 0; d < 2; d++) if (t->dir != 2 - d) { int p = get16(b + at + 2 * d); yes |= p >= t->lo && p <= t->hi; } break;
            case NET: if (v == t->v) for (int d = 0; d < 2; d++) if (t->dir != 2 - d) yes |= same_net(b + (v == 4 ? 12 + 4 * d : 8 + 16 * d), t->a, t->bits); break;
            default: break;
        }
        s = s << 1 | (unsigned) yes;
    }
    return (int) (s & 1);
}

/** Writes as much to the reader as it takes. Returns -1 when it is gone. */
static int flush(struct listener *l) {
    if (l->frame != (size_t) -1) { put32(l->b + l->frame + 1, (uint32_t) (l->to - l->frame - 5)); l->frame = (size_t) -1; }
    while (l->from < l->to) {
        ssize_t r = send(l->fd, l->b + l->from, l->to - l->from, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        if (r <= 0) return -1;
        l->from += (size_t) r;
    }
    if (l->from == l->to) {
        l->from = l->to = 0; l->slow = 0;
        if (l->size > 1 << 20) { free(l->b); l->b = NULL; l->size = 0; }
    }
    return 0;
}

/** Room for n more bytes. A reader that only lags a little is waited for, so that nothing is missing; one that stands still is not. */
static int room(struct listener *l, size_t n) {
    if (l->from && l->to + n > l->size) {
        memmove(l->b, l->b + l->from, l->to - l->from);
        if (l->frame != (size_t) -1) l->frame -= l->from;
        l->to -= l->from; l->from = 0;
    }
    if (l->to + n <= l->size) return 1;
    if (l->size < BACKLOG) {
        size_t more = l->size ? MIN(l->size * 4, (size_t) BACKLOG) : 1 << 17;
        char *b = realloc(l->b, more);
        if (b) { l->b = b; l->size = more; return 1; }
    }
    if (l->slow) return 0;
    struct pollfd p = {.fd = l->fd, .events = POLLOUT};
    for (int64_t end = clock_ms() + 300, left; l->to - l->from > l->size / 2 && (left = end - clock_ms()) > 0; ) if (poll(&p, 1, (int) left) <= 0 || flush(l)) break;
    if (l->to - l->from <= l->size / 2) return room(l, n);
    l->slow = 1;   // until it has caught up
    return 0;
}

/** A recording shows the phone's real address, not the tunnel's. Corrects the checksums, which cover the addresses. */
static void relabel(uint8_t *b, uint32_t n) {
    int v = b[0] >> 4, k = size(v), six = v == 6;
    if (!E.known[six] || n < (six ? 40U : 20U)) return;
    uint8_t *a = b + (six ? 8 : 12);
    if (memcmp(a, E.mine[six], (size_t) k)) { a += k; if (memcmp(a, E.mine[six], (size_t) k)) return; }
    int proto = -1, frag, at = inside(b, n, &proto, &frag);
    uint64_t change = 0;
    for (int i = 0; i < k; i += 2) { uint16_t o, w; memcpy(&o, a + i, 2); memcpy(&w, E.real[six] + i, 2); change += (uint16_t) ~o; change += w; }
    memcpy(a, E.real[six], (size_t) k);
    if (!six) { uint16_t c; memcpy(&c, b + 10, 2); put_sum(b + 10, (uint16_t) ~c + change); }
    int where = proto == TCP ? 16 : proto == UDP ? 6 : proto == PING6 && six ? 2 : -1;
    if (at < 0 || frag || (uint32_t) (at + 18) > n) return;
    uint16_t c;
    if (where > 0) { memcpy(&c, b + at + where, 2); if (c || proto != UDP) put_sum(b + at + where, (uint16_t) ~c + change); }
    uint8_t *q = b + at + 8;   // an error message quotes the packet it is about
    if (!(proto == PING && !six && (b[at] == 3 || b[at] == 11)) && !(proto == PING6 && six && b[at] < 128)) return;
    if ((uint32_t) at + 8 + (six ? 40 : 20) > n || memcmp(q + (six ? 8 : 12), E.mine[six], (size_t) k)) return;
    memcpy(q + (six ? 8 : 12), E.real[six], (size_t) k);
    if (!six) { memcpy(&c, q + 10, 2); put_sum(q + 10, (uint16_t) ~c + change); return; }   // its two changes cancel each other out
    memcpy(&c, b + at + 2, 2); put_sum(b + at + 2, (uint16_t) ~c + change);
}

static void record(const uint8_t *p, uint32_t n) {
    struct timespec t = {0};
    for (struct listener *l = E.listeners; l; l = l->next) {
        if (E.wide && !l->phone && E.owner == FOREIGN) continue;
        uint32_t keep = MIN(n, l->snap);
        if (!t.tv_sec) clock_gettime(CLOCK_REALTIME, &t);
        if (!room(l, keep + 21)) { l->missed++; continue; }
        int start = l->frame == (size_t) -1;
        char *b = l->b + l->to + (start ? 5 : 0);
        memcpy(b + 16, p, keep);
        relabel((uint8_t *) b + 16, keep);
        if (!wanted(l, (uint8_t *) b + 16, keep, n)) continue;
        uint32_t h[4] = {(uint32_t) t.tv_sec, (uint32_t) (t.tv_nsec / 1000), keep, n};
        memcpy(b, h, 16);
        if (start) { l->b[l->to] = 'o'; l->frame = l->to; l->to += 5; }
        l->to += 16 + keep;
        l->packets++;
    }
}

// ---- To the programs ----

/** Writes an IP header in front of n bytes that go to the program. Returns its length. */
static int head(uint8_t *b, int v, const uint8_t *from, const uint8_t *to, int proto, int ttl, uint32_t n) {
    if (v == 4) {
        b[0] = 0x45; b[1] = 0; put16(b + 2, (uint16_t) (20 + n)); put16(b + 4, ++E.id); put16(b + 6, 0x4000);
        b[8] = (uint8_t) ttl; b[9] = (uint8_t) proto; b[10] = b[11] = 0;
        memcpy(b + 12, from, 4); memcpy(b + 16, to, 4);
        put_sum(b + 10, add(b, 20, 0));
        return 20;
    }
    put32(b, 6U << 28); put16(b + 4, (uint16_t) n); b[6] = (uint8_t) proto; b[7] = (uint8_t) ttl;
    memcpy(b + 8, from, 16); memcpy(b + 24, to, 16);
    return 40;
}

/** Fills in the checksum of a packet at place where of its transport header, and sends it to the program. */
static void deliver(uint8_t *b, int h, uint32_t n, int proto, int where) {
    uint8_t *t = b + h;
    t[where] = t[where + 1] = 0;
    uint64_t s = 0;
    if (proto != PING) {
        uint8_t tail[4] = {0, (uint8_t) proto, (uint8_t) (n >> 8), (uint8_t) n};
        s = h == 20 ? add(b + 12, 8, add(tail, 4, 0)) : add(b + 8, 32, add(tail, 4, 0));
    }
    put_sum(t + where, add(t, n, s));
    if (proto == UDP && !t[where] && !t[where + 1]) t[where] = t[where + 1] = 0xff;
    while (write(E.tun, b, (size_t) h + n) < 0 && errno == EINTR) { }
    record(b, (uint32_t) h + n);
}

/** Tells the program that a packet of its own did not arrive. what: its transport header. */
static void unreachable(int v, const uint8_t *from, const uint8_t *src, const uint8_t *dst, int type, int code, uint32_t info, int proto, const uint8_t *what, uint32_t n) {
    uint8_t *b = out;
    n = MIN(n, v == 4 ? 520U : 1160U);
    int h = v == 4 ? 20 : 40;
    uint8_t *t = b + h;
    t[0] = (uint8_t) type; t[1] = (uint8_t) code; put32(t + 4, info);
    int k = head(t + 8, v, src, dst, proto, 64, n);
    memcpy(t + 8 + k, what, n);
    uint32_t all = 8 + (uint32_t) k + n;
    head(b, v, from, src, v == 4 ? PING : PING6, 64, all);
    deliver(b, h, all, v == 4 ? PING : PING6, 2);
}

static void tcp_out(struct flow *f, int flags, uint32_t seq, uint32_t from, uint32_t n) {
    uint8_t *b = out;
    if (f->owner) E.owner = f->owner;
    int h = f->v == 4 ? 20 : 40, options = 0;
    uint8_t *t = b + h;
    put16(t, f->dport); put16(t + 2, f->sport); put32(t + 4, seq); put32(t + 8, flags & ACK ? f->rcv : 0);
    uint32_t space = RING - f->up.n, w;
    if (flags & SYN) {
        t[20] = 2; t[21] = 4; put16(t + 22, (uint16_t) (MTU - h - 20)); options = 4;
        if (f->scaled) { t[24] = 1; t[25] = 3; t[26] = 3; t[27] = 2; options = 8; }
        w = MIN(space, 65535U);
    } else w = f->scaled ? space >> 2 : MIN(space, 65535U);
    if (!(flags & RST)) f->told = space;
    t[12] = (uint8_t) ((20 + options) / 4 << 4); t[13] = (uint8_t) flags; put16(t + 14, (uint16_t) w); put16(t + 18, 0);
    if (n) { struct iovec v[2]; int k = parts(&f->down, from, n, v); memcpy(t + 20, v[0].iov_base, v[0].iov_len); if (k > 1) memcpy(t + 20 + v[0].iov_len, v[1].iov_base, v[1].iov_len); }
    n += 20U + (uint32_t) options;
    head(b, f->v, f->dst, f->src, TCP, 64, n);
    deliver(b, h, n, TCP, 16);
    f->ack = 0;
}

// ---- Flows ----

static uint32_t hash(int v, int proto, const uint8_t *src, uint16_t sport, const uint8_t *dst, uint16_t dport) {
    uint32_t h = 2166136261U ^ (uint32_t) proto, w;
    for (int i = 0; i < size(v); i += 4) { memcpy(&w, src + i, 4); h = (h ^ w) * 16777619U; if (dst) { memcpy(&w, dst + i, 4); h = (h ^ w) * 16777619U; } }
    h = (h ^ ((uint32_t) sport << 16 | dport)) * 16777619U;
    return (h ^ h >> 15) & (BUCKETS - 1);
}

/** The flow a packet belongs to, or NULL. TCP connections also differ by their goal; for the others dst is NULL. */
static struct flow *find(int v, int proto, const uint8_t *src, uint16_t sport, const uint8_t *dst, uint16_t dport) {
    size_t k = (size_t) size(v);
    for (struct flow *f = E.bucket[hash(v, proto, src, sport, dst, dport)]; f; f = f->same)
        if (f->sport == sport && f->dport == dport && f->v == v && f->proto == proto && !memcmp(f->src, src, k) && (!dst || !memcmp(f->dst, dst, k))) return f;
    return NULL;
}

static void unlink_age(struct flow *f) {
    if (f->older) f->older->newer = f->newer; else E.oldest = f->newer;
    if (f->newer) f->newer->older = f->older; else E.newest = f->older;
}

static void use(struct flow *f) {
    f->used = E.now;
    if (E.newest == f) return;
    unlink_age(f);
    f->newer = NULL; f->older = E.newest;
    if (E.newest) E.newest->newer = f; else E.oldest = f;
    E.newest = f;
}

/** Looks after a flow later. In steps of a tenth of a second, so that many of them are done at once. */
static void remind(struct flow *f, int64_t in) { f->due = (E.now + in + 99) / 100 * 100; if (f->due < E.next) E.next = f->due; }

static void watch(struct flow *f, uint32_t events) {
    if (f->fd < 0 || (f->watched && f->events == events)) return;
    struct epoll_event e = {.events = events, .data.ptr = f};
    epoll_ctl(E.ep, f->watched ? EPOLL_CTL_MOD : EPOLL_CTL_ADD, f->fd, &e);
    f->events = events; f->watched = 1;
}

/** Stops watching altogether: errors are reported even to those who ask for nothing. */
static void look_away(struct flow *f) { if (f->fd >= 0 && f->watched) epoll_ctl(E.ep, EPOLL_CTL_DEL, f->fd, NULL); f->watched = 0; }

static void hang_up(struct flow *f, int hard) {
    if (f->fd < 0) return;
    if (hard) { struct linger l = {1, 0}; setsockopt(f->fd, SOL_SOCKET, SO_LINGER, &l, sizeof l); }
    look_away(f);   // closing is not enough while a process that the app is just starting still has a copy
    close(f->fd);
    f->fd = -1;
}

/** Ends a flow. Its memory stays until everything that may still point to it is done. */
static void drop(struct flow *f, int hard) {
    if (f->dead) return;
    hang_up(f, hard);
    give_back(&f->down); give_back(&f->up);
    struct flow **p = &E.bucket[hash(f->v, f->proto, f->src, f->sport, f->proto == TCP ? f->dst : NULL, f->dport)];
    while (*p != f) p = &(*p)->same;
    *p = f->same;
    unlink_age(f);
    E.flows--;
    f->dead = E.dead ? E.dead : f;   // the last one points to itself
    E.dead = f;
}

/** A new flow with a socket that uses the real network, or NULL with errno. */
static struct flow *begin(struct packet *p, int type, int protocol, uint16_t sport, uint16_t dport) {
    if (E.flows >= FLOWS) {   // the ones without a connection to lose go first
        struct flow *f = E.oldest;
        while (f && f->proto == TCP && !f->connecting) f = f->newer;
        if (!f) { errno = EMFILE; return NULL; }
        drop(f, 1);
    }
    int fd = socket(p->v == 4 ? AF_INET : AF_INET6, type | SOCK_NONBLOCK | SOCK_CLOEXEC, protocol);
    if (fd < 0) return NULL;
    if (!protect(fd)) { close(fd); errno = EPERM; return NULL; }
    struct flow *f = calloc(1, sizeof *f);
    if (!f) { close(fd); return NULL; }
    f->fd = fd; f->v = p->v; f->proto = p->proto; f->sport = sport; f->dport = dport; f->ttl = 64; f->owner = (uint8_t) E.owner;
    memcpy(f->src, p->src, (size_t) size(p->v)); memcpy(f->dst, p->dst, (size_t) size(p->v));
    uint32_t at = hash(f->v, f->proto, f->src, sport, f->proto == TCP ? f->dst : NULL, dport);
    f->same = E.bucket[at]; E.bucket[at] = f;
    f->older = E.newest;
    if (E.newest) E.newest->newer = f; else E.oldest = f;
    E.newest = f;
    f->used = E.now;
    E.flows++;
    watch(f, f->proto == TCP ? EPOLLOUT : EPOLLIN);
    return f;
}

// ---- TCP ----

/** Answers a packet that belongs to no connection. */
static void refuse(struct packet *p, uint32_t seq, uint32_t ack, int flags, uint32_t len) {
    struct flow f = {.v = p->v, .sport = get16(p->l4), .dport = get16(p->l4 + 2)};
    memcpy(f.src, p->src, (size_t) size(p->v)); memcpy(f.dst, p->dst, (size_t) size(p->v));
    f.rcv = seq + len + !!(flags & SYN) + !!(flags & FIN);
    if (flags & ACK) tcp_out(&f, RST, ack, 0, 0); else tcp_out(&f, RST | ACK, 0, 0, 0);
}

static void timer(struct flow *f) {
    uint32_t out = f->nxt - f->una;
    if (f->connecting) return;
    if (f->starved) remind(f, 100);
    else if (out) remind(f, 300LL << f->slower);                          // not confirmed yet
    else if (f->down.n && f->answered) remind(f, 1000LL << f->slower);   // the program does not read
    else remind(f, f->tries ? 10000 : f->finished || !f->answered ? 60000 : 900000);   // only to notice that it is gone
}

/** Sends the program what its window has room for, and the end when there is no more to come. */
static void push(struct flow *f) {
    if (!f->answered || f->ended) return;
    for (;;) {
        uint32_t out = f->nxt - f->una;
        if (out > f->down.n) break;   // even the end is on its way
        uint32_t left = f->down.n - out, free = f->wnd > out ? f->wnd - out : 0, n = MIN(MIN(left, free), f->mss);
        int end = f->eof && n == left;
        if (!n && !end) break;
        if (n < left && n < f->mss && out) break;   // no crumbs: more room comes with the next confirmation
        tcp_out(f, ACK | (n == left && n ? PSH : 0) | (end ? FIN : 0), f->nxt, out, n);
        f->nxt += n + (uint32_t) end;
        if ((int32_t) (f->nxt - f->max) > 0) f->max = f->nxt;
        if (end) break;
    }
    timer(f);
}

static void settle(struct flow *f) {
    if (f->finished && !f->up.n && !f->shut) { if (f->fd >= 0) shutdown(f->fd, SHUT_WR); f->shut = 1; }
    if (f->shut && f->eof) hang_up(f, 0);
    if (f->shut && f->ended) { drop(f, 0); return; }
    if (f->answered && !f->broken) watch(f, (!f->eof && !f->starved && f->down.n < RING ? EPOLLIN : 0) | (f->up.n ? EPOLLOUT : 0));
}

static void cut(struct flow *f) { tcp_out(f, RST | ACK, f->nxt, 0, 0); drop(f, 1); }

/** The far side is gone for good. The program learns it once it has everything that still arrived. */
static void lost(struct flow *f) { if (!f->down.n) { cut(f); return; } f->broken = 1; look_away(f); }

/** Takes in what the far side sends. */
static void pull(struct flow *f) {
    f->starved = 0;
    while (!f->eof && f->down.n < RING) {
        if (!take(&f->down)) { f->starved = 1; timer(f); break; }
        struct iovec v[2];
        uint32_t space = RING - f->down.n;
        ssize_t r = readv(f->fd, v, parts(&f->down, f->down.n, space, v));
        if (r < 0 && errno == EINTR) continue;
        if (r > 0) { f->down.n += (uint32_t) r; use(f); push(f); if ((uint32_t) r < space) break; continue; }
        if (!f->down.n) give_back(&f->down);
        if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        if (r < 0 || f->deaf) { lost(f); return; }
        f->eof = 1;
        push(f);
        break;
    }
    settle(f);
}

/** Sends what waits for the far side. */
static void drain(struct flow *f) {
    while (f->up.n) {
        struct iovec v[2];
        struct msghdr m = {.msg_iov = v};
        m.msg_iovlen = (size_t) parts(&f->up, 0, f->up.n, v);
        ssize_t r = sendmsg(f->fd, &m, MSG_NOSIGNAL);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        if (r < 0) { f->deaf = 1; r = f->up.n; }   // what it sent before that can still be read
        eat(&f->up, (uint32_t) r);
    }
    if (f->told < RING / 2 && RING - f->up.n >= RING / 2) tcp_out(f, ACK, f->nxt, 0, 0);   // there is room again
    settle(f);
}

static void connected(struct flow *f) {
    int err = 0;
    socklen_t l = sizeof err;
    getsockopt(f->fd, SOL_SOCKET, SO_ERROR, &err, &l);
    if (!err) {
        f->connecting = 0;
        look_away(f);   // until the program has confirmed
        tcp_out(f, SYN | ACK, f->una - 1, 0, 0);
        timer(f);
        return;
    }
    if (err == ENETUNREACH || err == EHOSTUNREACH || err == ENETDOWN || err == EADDRNOTAVAIL || err == EACCES || err == EPERM) {
        uint8_t t[8];   // as much of the packet as an error has to quote
        put16(t, f->sport); put16(t + 2, f->dport); put32(t + 4, f->rcv - 1);
        unreachable(f->v, f->dst, f->src, f->dst, f->v == 4 ? 3 : 1, err == EHOSTUNREACH ? (f->v == 4 ? 1 : 3) : 0, 0, TCP, t, sizeof t);
    } else if (err != ETIMEDOUT) tcp_out(f, RST | ACK, 0, 0, 0);
    drop(f, 0);
}

static void tcp_in(struct packet *p) {
    const uint8_t *t = p->l4;
    if (p->n < 20) return;
    uint32_t seq = get32(t + 4), ack = get32(t + 8), off = (uint32_t) (t[12] >> 4) * 4, wnd = get16(t + 14);
    uint16_t sport = get16(t), dport = get16(t + 2);
    int flags = t[13] & 31;
    if (off < 20 || off > p->n) return;
    const uint8_t *data = t + off;
    uint32_t len = p->n - off;
    struct flow *f = find(p->v, TCP, p->src, sport, p->dst, dport);

    if ((flags & (SYN | ACK | RST)) == SYN) {
        if (f && f->rcv == seq + 1) {   // it asks again
            use(f);
            if (f->connecting) remind(f, (E.now - f->since) * 3 / 2 + 3000);
            else if (!f->answered) tcp_out(f, SYN | ACK, f->una - 1, 0, 0);
            return;
        }
        if (f) drop(f, 1);   // the same port again, for a new connection
        if (!(f = begin(p, SOCK_STREAM, 0, sport, dport))) { refuse(p, seq, 0, flags, len); return; }
        f->rcv = seq + 1;
        f->una = f->nxt = f->max = arc4random() + 1;
        f->mss = p->v == 4 ? 536 : 1220;
        for (uint32_t i = 20; i + 1 < off && t[i]; i += t[i] == 1 ? 1 : t[i + 1] < 2 ? 40 : t[i + 1]) {
            if (t[i] == 2 && i + 4 <= off) f->mss = get16(t + i + 2);
            if (t[i] == 3 && i + 3 <= off) { f->scaled = 1; f->shift = MIN(t[i + 2], 14); }
        }
        f->mss = (uint16_t) (f->mss < 64 ? 64 : MIN(f->mss, MTU - (p->v == 4 ? 40 : 60)));
        f->wnd = wnd;
        f->connecting = 1;
        f->since = E.now;
        int on = 1;
        setsockopt(f->fd, IPPROTO_TCP, TCP_NODELAY, &on, sizeof on);   // the program has already decided what goes out when
        struct sockaddr_storage to;
        socklen_t l = address(&to, p->v, p->dst, dport);
        // A program that gives up on connecting says nothing, but one that still wants to asks again: after 1, 3, 7... seconds.
        remind(f, 3000);
        if (connect(f->fd, (struct sockaddr *) &to, l) && errno != EINPROGRESS) {
            if (errno == ECONNREFUSED) tcp_out(f, RST | ACK, 0, 0, 0);
            else unreachable(f->v, f->dst, f->src, f->dst, f->v == 4 ? 3 : 1, 0, 0, TCP, t, p->n);
            drop(f, 0);
        }
        return;
    }
    if (!f) { if (!(flags & RST)) refuse(p, seq, ack, flags, len); return; }
    if (f->connecting) return;
    if (flags & RST) { if (seq - f->rcv < RING) drop(f, 1); return; }
    if (!(flags & ACK) || flags & SYN) return;
    use(f);

    // What the program has received.
    uint32_t got = ack - f->una;
    if (got <= f->max - f->una) {
        uint32_t w = f->scaled ? wnd << f->shift : wnd;
        int first = !f->answered;
        f->answered = 1;
        f->tries = 0;
        if (got) {
            uint32_t n = MIN(got, f->down.n);
            if (n) eat(&f->down, n);
            if (got > n) f->ended = 1;
            f->una = ack;
            if ((int32_t) (f->nxt - ack) < 0) f->nxt = ack;
            f->slower = f->dups = 0;
        } else if (!len && w == f->wnd && f->nxt != f->una && !(flags & FIN) && ++f->dups == 3) f->nxt = f->una;   // one got lost
        if (w > f->wnd) f->slower = 0;
        f->wnd = w;
        if (first || got) settle(f);
        if (f->dead) return;
        push(f);
        if (f->broken && !f->down.n) { cut(f); return; }
    }

    // What it sends.
    uint32_t old = f->rcv - seq;
    if (len || flags & FIN) f->ack = 1;
    if (seq == f->rcv - 1 && len < 2 && !(flags & FIN)) {   // "are you still there?" The far side is then asked the same from now on.
        f->ack = 1;
        if (f->fd >= 0 && !f->up.n && !f->probed) {
            int on = 1, s = 60;
            f->probed = 1;
            setsockopt(f->fd, SOL_SOCKET, SO_KEEPALIVE, &on, sizeof on); setsockopt(f->fd, IPPROTO_TCP, TCP_KEEPIDLE, &s, sizeof s); setsockopt(f->fd, IPPROTO_TCP, TCP_KEEPINTVL, &s, sizeof s);
        }
    }
    if (old <= len && !f->finished) {
        uint32_t n = MIN(len - old, RING - f->up.n), all = n;
        data += old;
        if (n && !f->up.n) {
            ssize_t r = f->deaf || f->broken ? (ssize_t) n : send(f->fd, data, n, MSG_NOSIGNAL);
            if (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) { f->deaf = 1; r = n; }   // pull() then ends it
            if (r > 0) { data += r; n -= (uint32_t) r; f->rcv += (uint32_t) r; }
        }
        if (n && take(&f->up)) {
            struct iovec v[2];
            int k = parts(&f->up, f->up.n, n, v);
            memcpy(v[0].iov_base, data, v[0].iov_len);
            if (k > 1) memcpy(v[1].iov_base, data + v[0].iov_len, v[1].iov_len);
            f->up.n += n; f->rcv += n;
        }
        if (flags & FIN && all == len - old && f->rcv == seq + len) {
            f->rcv++; f->finished = 1;
            tcp_out(f, ACK, f->nxt, 0, 0);   // now, because this may have been the last of it
            timer(f);
        }
        settle(f);
        if (f->dead) return;
    }
    if (f->ack && E.nacks < BATCH) E.acks[E.nacks++] = f;
}

/** Confirms what the programs sent, once for all packets of a round. */
static void confirm(void) {
    for (int i = 0; i < E.nacks; i++) if (!E.acks[i]->dead && E.acks[i]->ack) tcp_out(E.acks[i], ACK, E.acks[i]->nxt, 0, 0);
    E.nacks = 0;
}

static void tcp_far(struct flow *f, uint32_t events) {
    if (f->connecting) { connected(f); return; }
    if (events & EPOLLOUT && f->up.n) { drain(f); if (f->dead) return; }
    if (events & (EPOLLIN | EPOLLERR | EPOLLHUP)) {
        if (!f->eof && !f->starved && f->down.n < RING) pull(f);
        else if (events & (EPOLLERR | EPOLLHUP)) { if (f->eof) lost(f); else look_away(f); }   // settle() goes on once there is room
    }
}

// ---- UDP and ping ----

static void datagram_in(struct packet *p, uint16_t sport, uint16_t dport, const uint8_t *data, uint32_t n) {
    struct flow *f = find(p->v, p->proto, p->src, sport, NULL, 0);
    if (f) use(f);
    else {
        f = p->proto == UDP ? begin(p, SOCK_DGRAM, 0, sport, 0) : begin(p, SOCK_DGRAM, p->v == 4 ? IPPROTO_ICMP : IPPROTO_ICMPV6, sport, 0);
        if (!f) return;
        int on = 1, big = 1 << 19;
        setsockopt(f->fd, SOL_SOCKET, SO_BROADCAST, &on, sizeof on);
        setsockopt(f->fd, SOL_SOCKET, SO_RCVBUF, &big, sizeof big);
        if (p->v == 4) { setsockopt(f->fd, IPPROTO_IP, IP_RECVERR, &on, sizeof on); setsockopt(f->fd, IPPROTO_IP, IP_RECVTTL, &on, sizeof on); }
        else { setsockopt(f->fd, IPPROTO_IPV6, IPV6_RECVERR, &on, sizeof on); setsockopt(f->fd, IPPROTO_IPV6, IPV6_RECVHOPLIMIT, &on, sizeof on); }
        f->brief = 1;
        remind(f, 20000);
    }
    if (dport != 53) f->brief = 0;
    if (p->ttl != f->ttl) {   // traceroute counts on it
        f->ttl = p->ttl;
        if (p->v == 4) setsockopt(f->fd, IPPROTO_IP, IP_TTL, &f->ttl, sizeof f->ttl); else setsockopt(f->fd, IPPROTO_IPV6, IPV6_UNICAST_HOPS, &f->ttl, sizeof f->ttl);
    }
    struct sockaddr_storage to;
    socklen_t l = address(&to, p->v, p->dst, dport);
    for (int i = 0; i < 3; i++) {   // an error of an earlier packet is reported first
        if (sendto(f->fd, data, n, MSG_NOSIGNAL, (struct sockaddr *) &to, l) >= 0 || errno == EAGAIN || errno == EWOULDBLOCK) return;
        if (errno == ENETUNREACH || errno == EHOSTUNREACH || errno == ENETDOWN || errno == EADDRNOTAVAIL) {
            unreachable(p->v, p->dst, p->src, p->dst, p->v == 4 ? 3 : 1, 0, 0, p->proto, p->l4, p->n);
            return;
        }
    }
}

/** An answer such as "no program listens there" or "too many steps", which traceroute lives on. */
static void trouble(struct flow *f) {
    for (int i = 0; i < 64; i++) {
        uint8_t data[1400];
        union { char b[512]; struct cmsghdr align; } c;
        struct sockaddr_storage to;
        struct iovec v = {data + 8, sizeof data - 8};
        struct msghdr m = {.msg_name = &to, .msg_namelen = sizeof to, .msg_iov = &v, .msg_iovlen = 1, .msg_control = &c, .msg_controllen = sizeof c};
        ssize_t n = recvmsg(f->fd, &m, MSG_ERRQUEUE);
        if (n < 0) return;
        for (struct cmsghdr *k = CMSG_FIRSTHDR(&m); k; k = CMSG_NXTHDR(&m, k)) {
            if (!(k->cmsg_level == IPPROTO_IP && k->cmsg_type == IP_RECVERR) && !(k->cmsg_level == IPPROTO_IPV6 && k->cmsg_type == IPV6_RECVERR)) continue;
            const struct sock_extended_err *x = (const void *) CMSG_DATA(k);
            if (x->ee_origin != SO_EE_ORIGIN_ICMP && x->ee_origin != SO_EE_ORIGIN_ICMP6) continue;
            struct sockaddr_storage by;
            memset(&by, 0, sizeof by);
            memcpy(&by, SO_EE_OFFENDER(x), f->v == 4 ? sizeof(struct sockaddr_in) : sizeof(struct sockaddr_in6));
            uint16_t dport;
            const uint8_t *goal = where(&to, &dport);
            uint8_t *t = data + 8;
            uint32_t all = (uint32_t) n;
            if (f->proto == UDP) { t = data; put16(t, f->sport); put16(t + 2, dport); put16(t + 4, (uint16_t) (n + 8)); put16(t + 6, 0); all += 8; }
            else if (n >= 8) {   // the number was changed on the way out, and with it the checksum
                uint16_t c, old, own;
                memcpy(&c, t + 2, 2); memcpy(&old, t + 4, 2);
                put16(t + 4, f->sport);
                memcpy(&own, t + 4, 2);
                put_sum(t + 2, (uint64_t) (uint16_t) ~c + (uint16_t) ~old + own);
            }
            unreachable(f->v, by.ss_family ? where(&by, NULL) : goal, f->src, goal, x->ee_type, x->ee_code, x->ee_info, f->proto, t, all);
        }
    }
}

static void datagram_far(struct flow *f, uint32_t events) {
    E.owner = f->owner;
    if (events & EPOLLERR) trouble(f);
    for (int i = 0; i < 64; i++) {
        int h = f->v == 4 ? 20 : 40, ttl = 64, extra = f->proto == UDP ? 8 : 0;
        uint8_t *t = out + h;
        union { char b[256]; struct cmsghdr align; } c;
        struct sockaddr_storage from;
        struct iovec v = {t + extra, 65535 - 40 - 8};
        struct msghdr m = {.msg_name = &from, .msg_namelen = sizeof from, .msg_iov = &v, .msg_iovlen = 1, .msg_control = &c, .msg_controllen = sizeof c};
        ssize_t n = recvmsg(f->fd, &m, 0);
        if (n < 0) { if (errno == EAGAIN || errno == EWOULDBLOCK) return; continue; }   // an error that trouble() has already passed on
        for (struct cmsghdr *k = CMSG_FIRSTHDR(&m); k; k = CMSG_NXTHDR(&m, k))
            if ((k->cmsg_level == IPPROTO_IP && k->cmsg_type == IP_TTL) || (k->cmsg_level == IPPROTO_IPV6 && k->cmsg_type == IPV6_HOPLIMIT)) memcpy(&ttl, CMSG_DATA(k), sizeof ttl);
        uint16_t port;
        const uint8_t *a = where(&from, &port);
        if (extra) { put16(t, port); put16(t + 2, f->sport); put16(t + 4, (uint16_t) (n + 8)); }
        else { if (n < 8) continue; put16(t + 4, f->sport); }
        use(f);
        head(out, f->v, a, f->src, f->proto, ttl, (uint32_t) n + (uint32_t) extra);
        deliver(out, h, (uint32_t) n + (uint32_t) extra, f->proto, f->proto == UDP ? 6 : 2);
    }
}

// ---- From the programs ----

/** The firewall's rules. HOME: nothing in the user's own network. WEB: only websites, names and the time. NOTHING: no network at all. */
enum { HOME = 1, WEB = 2, NOTHING = 4 };

/** Whether an address is in the network the phone is in, or in another private one, rather than on the internet. */
static int at_home(int v, const uint8_t *a) {
    static const uint8_t mapped[12] = {[10] = 0xff, [11] = 0xff}, nat64[12] = {0, 0x64, 0xff, 0x9b};
    if (v == 6 && (!memcmp(a, mapped, 12) || !memcmp(a, nat64, 12))) { a += 12; v = 4; }   // an IPv4 address written as IPv6
    if (v == 6) {
        static const uint8_t zero[15];
        if ((a[0] & 0xfe) == 0xfc || (a[0] == 0xfe && a[1] & 0x80) || a[0] == 0xff || !memcmp(a, zero, 15)) return 1;
        return E.known[1] && !memcmp(a, E.real[1], 8);   // the other devices at home share the first half of the phone's own
    }
    return a[0] == 0 || a[0] == 10 || a[0] == 127 || (a[0] == 172 && (a[1] & 0xf0) == 16) || (a[0] == 192 && a[1] == 168) || (a[0] == 169 && a[1] == 254)
        || (a[0] == 100 && (a[1] & 0xc0) == 64) || a[0] >= 224 || (E.known[0] && !memcmp(a, E.real[0], 3));
}

/** Whether this is one of the network's name servers. Often that is the router, which is at home. */
static int name_server(int v, const uint8_t *a) {
    int n = __atomic_load_n(&E.servers, __ATOMIC_ACQUIRE);
    for (int i = 0; i < n; i++) if (E.server[i][0] == v && !memcmp(E.server[i] + 1, a, (size_t) size(v))) return 1;
    return 0;
}

/** Whether the firewall stops this packet. Looks at every one, not only at the first of a connection, so a stricter rule also ends what is open. */
static int forbidden(const struct packet *p) {
    int r = __atomic_load_n(&E.rules, __ATOMIC_RELAXED);
    if (!r || E.wide) return 0;   // other apps are none of its business
    if (r & NOTHING) return 1;
    int port = (p->proto == TCP || p->proto == UDP) && p->n >= 4 ? get16(p->l4 + 2) : -1, name = port == 53 || port == 853;
    int proxy = __atomic_load_n(&E.open_port, __ATOMIC_ACQUIRE);
    if (proxy && port == proxy && p->proto == TCP && p->v == E.open_v && !memcmp(p->dst, E.open_to, (size_t) size(p->v))) return 0;
    if ((r & HOME) && at_home(p->v, p->dst) && !(name && name_server(p->v, p->dst))) return 1;
    if ((r & WEB) && !name && port != 80 && port != 443 && !(port == 123 && p->proto == UDP)) return 1;
    return 0;
}

static void sort_out(struct packet *p) {
    if (forbidden(p)) {
        __atomic_add_fetch(&E.stopped, 1, __ATOMIC_RELAXED);
        // The program learns it at once instead of waiting for an answer.
        if (p->proto == UDP && p->n >= 8 && !(p->v == 4 && p->dst[0] >= 224) && !(p->v == 6 && p->dst[0] == 0xff)) unreachable(p->v, p->dst, p->src, p->dst, p->v == 4 ? 3 : 1, p->v == 4 ? 3 : 4, 0, UDP, p->l4, p->n);
        if (p->proto != TCP || p->n < 20) return;
        int flags = p->l4[13] & 31;
        uint32_t off = (uint32_t) (p->l4[12] >> 4) * 4;
        struct flow *f = find(p->v, TCP, p->src, get16(p->l4), p->dst, get16(p->l4 + 2));
        if (f) drop(f, 1);
        if (!(flags & RST) && off >= 20 && off <= p->n) refuse(p, get32(p->l4 + 4), get32(p->l4 + 8), flags, p->n - off);
        return;
    }
    if (p->proto == TCP) tcp_in(p);
    else if (p->proto == UDP && p->n >= 8) { uint32_t n = get16(p->l4 + 4); if (n >= 8 && n <= p->n) datagram_in(p, get16(p->l4), get16(p->l4 + 2), p->l4 + 8, n - 8); }
    else if (p->n >= 8 && ((p->proto == PING && p->v == 4 && p->l4[0] == 8) || (p->proto == PING6 && p->v == 6 && p->l4[0] == 128))) datagram_in(p, get16(p->l4 + 4), 0, p->l4, p->n);
}

/** Puts a packet that came in fragments together again. */
static void collect(struct packet *p, uint32_t id, uint32_t at, int more) {
    struct piece *q = NULL, **free_ = NULL, **old = &E.pieces[0];
    size_t k = (size_t) size(p->v);
    if (at + p->n > 65535 || !p->n || (more && p->n % 8)) return;
    for (int i = 0; i < PIECES; i++) {
        struct piece *x = E.pieces[i];
        if (!x) { if (!free_) free_ = &E.pieces[i]; continue; }
        if (x->id == id && x->v == p->v && x->proto == p->proto && !memcmp(x->src, p->src, k) && !memcmp(x->dst, p->dst, k)) { q = x; old = &E.pieces[i]; break; }
        if (*old && x->at < (*old)->at) old = &E.pieces[i];
    }
    if (!q) {
        if (free_) old = free_; else { free((*old)->b); free(*old); *old = NULL; }
        if (!(q = calloc(1, sizeof *q))) return;
        if (!(q->b = malloc(65536))) { free(q); return; }
        q->id = id; q->v = p->v; q->proto = p->proto; q->ttl = p->ttl; memcpy(q->src, p->src, k); memcpy(q->dst, p->dst, k);
        *old = q;
    }
    q->at = E.now;
    memcpy(q->b + at, p->l4, p->n);
    for (uint32_t i = at / 8; i < (at + p->n + 7) / 8; i++) if (!(q->seen[i / 8] >> (i % 8) & 1)) { q->seen[i / 8] |= (uint8_t) (1 << (i % 8)); q->have++; }
    if (!more) q->total = at + p->n;
    if (!q->total || q->have < (q->total + 7) / 8) return;
    struct packet whole = {q->v, q->proto, q->ttl, q->src, q->dst, q->b, q->total};
    *old = NULL;
    sort_out(&whole);
    free(q->b); free(q);
}

static void from_program(uint8_t *b, uint32_t n) {
    struct packet p = {.v = b[0] >> 4};
    uint32_t id, at = 0, h;
    int more = 0, piece = 0;
    if (p.v == 4 && n >= 20) {
        h = (b[0] & 15U) * 4;
        uint32_t all = get16(b + 2);
        if (h < 20 || all < h || all > n) return;
        n = all;
        p.proto = b[9]; p.ttl = b[8]; p.src = b + 12; p.dst = b + 16;
        id = get16(b + 4); at = (get16(b + 6) & 0x1fffU) * 8; more = b[6] >> 5 & 1; piece = at || more;
    } else if (p.v == 6 && n >= 40) {
        uint32_t all = 40U + get16(b + 4);
        if (all > n) return;
        n = all; h = 40; id = 0;
        p.proto = b[6]; p.ttl = b[7]; p.src = b + 8; p.dst = b + 24;
        if (p.dst[0] == 0xff && (p.src[0] == 0xfe || !p.src[0])) return;   // Android's own housekeeping on the new interface
        while (p.proto == 0 || p.proto == 43 || p.proto == 60 || p.proto == FRAGMENT) {
            if (h + 8 > n) return;
            uint8_t next = b[h];
            if (p.proto == FRAGMENT) { at = get16(b + h + 2) & 0xfff8U; more = b[h + 3] & 1; id = get32(b + h + 4); piece = at || more; h += 8; p.proto = next; if (piece) break; }
            else { h += (b[h + 1] + 1U) * 8; p.proto = next; }
        }
        if (h > n) return;
    } else return;
    if (p.v == 4 && p.proto == 2) return;   // IGMP: housekeeping as well
    p.l4 = b + h; p.n = n - h;
    struct flow *f = NULL;
    uint16_t sport = 0, dport = 0;
    int known = !at && p.n >= 8 && (p.proto == TCP || p.proto == UDP || p.proto == (p.v == 4 ? PING : PING6));
    if (known) {
        if (p.proto == TCP || p.proto == UDP) { sport = get16(p.l4); dport = get16(p.l4 + 2); } else sport = get16(p.l4 + 4);
        f = find(p.v, p.proto, p.src, sport, p.proto == TCP ? p.dst : NULL, p.proto == TCP ? dport : 0);
    }
    // A connection from before the recording still has the phone's own address. It is left alone, see keep().
    if (p.proto == TCP && !at && !f && memcmp(p.src, E.mine[p.v == 6], (size_t) size(p.v))) return;
    E.owner = f ? f->owner : 0;
    if (E.wide && !E.owner && known) for (struct listener *l = E.listeners; l; l = l->next) if (!l->phone) {
        E.owner = owner(p.v, p.proto, p.src, sport, p.dst, dport);
        if (f) f->owner = (uint8_t) E.owner;
        break;
    }
    record(b, n);
    if (piece) collect(&p, id, at, more); else sort_out(&p);
}

// ---- The engine ----

/** What the phone's own address is for the outside world, for IPv4 or IPv6. Nothing is sent. fd: a socket that may use the real network. */
static int own_address(int fd, int v, uint8_t *a) {
    static const uint8_t far4[4] = {192, 0, 2, 1}, far6[16] = {0x20, 1, 0x48, 0x60, 0x48, 0x60, [14] = 0x88, 0x88};
    struct sockaddr_storage s;
    socklen_t l = address(&s, v, v == 4 ? far4 : far6, 9);
    if (connect(fd, (struct sockaddr *) &s, l)) return 0;
    l = sizeof s;
    if (getsockname(fd, (struct sockaddr *) &s, &l)) return 0;
    memcpy(a, where(&s, NULL), (size_t) size(v));
    return 1;
}

static void look_around(void) {
    if (E.looked && E.now - E.looked < 5000) return;
    E.looked = E.now;
    for (int six = 0; six < 2; six++) {
        int fd = socket(six ? AF_INET6 : AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        if (fd < 0) continue;
        if (protect(fd)) E.known[six] = (uint8_t) own_address(fd, six ? 6 : 4, E.real[six]);
        close(fd);
    }
}

static void look_after(struct flow *f) {
    f->due = 0;
    E.owner = f->owner;
    int64_t idle = E.now - f->used;
    if (f->proto != TCP) {
        int64_t limit = f->brief ? 20000 : 180000;
        if (idle >= limit) drop(f, 0); else remind(f, limit - idle);
        return;
    }
    if (f->connecting) { drop(f, 1); return; }   // the program no longer asks
    if (f->starved) { pull(f); return; }
    if (!f->answered || ++f->tries > 12) { cut(f); return; }
    if (f->slower < 5) f->slower++;
    if (f->nxt != f->una && f->wnd) { f->nxt = f->una; push(f); }
    else { tcp_out(f, ACK, f->una - 1, 0, 0); timer(f); }   // makes the program's side answer: with its window, or that it is gone
}

/** Hands the listener back to the thread that waits for it. */
static void leave(struct listener **at, int why) {
    struct listener *l = *at;
    *at = l->next;
    if (l->watched) epoll_ctl(E.ep, EPOLL_CTL_DEL, l->fd, NULL);
    pthread_mutex_lock(&E.lock);
    l->why = why; l->done = 1;
    pthread_cond_broadcast(&E.changed);
    pthread_mutex_unlock(&E.lock);
}

static void welcome(void) {
    uint64_t n;
    (void) !read(E.wake, &n, 8);
    pthread_mutex_lock(&E.lock);
    struct listener *l = E.joining;
    E.joining = NULL;
    if (E.stop) E.over = E.stop;
    pthread_mutex_unlock(&E.lock);
    while (l) {
        struct listener *next = l->next;
        struct epoll_event e = {.events = EPOLLRDHUP, .data.ptr = &E.listeners};
        l->watched = !epoll_ctl(E.ep, EPOLL_CTL_ADD, l->fd, &e);
        l->next = E.listeners; E.listeners = l;
        if (l->until && l->until < E.next) E.next = l->until;
        l = next;
    }
}

/** Everything that is due by now. Runs at most every tenth of a second, and not at all while nothing is waiting. */
static void rounds(void) {
    E.next = INT64_MAX;
    for (struct flow *f = E.oldest, *next; f; f = next) {
        next = f->newer;
        if (f->due && f->due <= E.now) look_after(f);
        if (!f->dead && f->due && f->due < E.next) E.next = f->due;
    }
    for (struct listener **l = &E.listeners; *l; ) {
        if ((*l)->until && (*l)->until <= E.now) { leave(l, ENOUGH); continue; }
        if ((*l)->until && (*l)->until < E.next) E.next = (*l)->until;
        l = &(*l)->next;
    }
}

static void bury(void) {
    while (E.dead) { struct flow *f = E.dead; E.dead = f->dead == f ? NULL : f->dead; free(f); }
}

static void hand_out(void) {
    for (struct listener **l = &E.listeners; *l; ) {
        if ((*l)->from < (*l)->to && flush(*l)) { leave(l, GONE); continue; }
        uint32_t want = EPOLLRDHUP | ((*l)->from < (*l)->to ? EPOLLOUT : 0);
        if ((*l)->watched != (int) want) { struct epoll_event e = {.events = want, .data.ptr = &E.listeners}; epoll_ctl(E.ep, EPOLL_CTL_MOD, (*l)->fd, &e); (*l)->watched = (int) want; }
        l = &(*l)->next;
    }
}

/** Takes out what the kernel holds. That is quick and happens every few steps, so nothing is lost when a program sends or closes a lot at once. */
static void take_waiting(void) {
    while (E.waiting < WAITING) {
        uint32_t i = (E.first + E.waiting) % WAITING;
        ssize_t n = read(E.tun, in[i].b, MTU);
        if (n > 0) { in[i].n = (uint32_t) n; E.waiting++; continue; }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK) E.over = STOPPED;   // Android took the interface away
        break;
    }
}

static void tun_in(void) {
    for (int i = 1; E.waiting && i <= BATCH; i++) {
        from_program(in[E.first].b, in[E.first].n);
        E.first = --E.waiting ? (E.first + 1) % WAITING : 0;
        if (i % 4 == 0) take_waiting();
    }
    confirm();
}

static void work(void) {
    struct epoll_event ev[256];
    while (!E.over) {
        int64_t wait = E.next == INT64_MAX ? -1 : E.next - E.now;
        int n = epoll_wait(E.ep, ev, 256, E.waiting ? 0 : wait < 0 ? (E.next == INT64_MAX ? -1 : 0) : (int) MIN(wait + 1, 3600000));
        E.now = clock_ms();
        int gone = 0;
        for (int i = 0; i < n; i++) {
            void *p = ev[i].data.ptr;
            if (i % 4 == 0) take_waiting();
            if (p == &E.tun) continue;
            if (p == &E.wake) welcome();
            else if (p == &E.listeners) gone |= !!(ev[i].events & (EPOLLRDHUP | EPOLLHUP | EPOLLERR));
            else {
                struct flow *f = p;
                if (f->dead || f->fd < 0) continue;
                if (f->proto == TCP) tcp_far(f, ev[i].events); else datagram_far(f, ev[i].events);
            }
        }
        if (E.waiting) { look_around(); tun_in(); }
        if (gone) for (struct listener **l = &E.listeners; *l; ) {
            struct pollfd q = {.fd = (*l)->fd, .events = POLLRDHUP};
            if (poll(&q, 1, 0) > 0 && q.revents) leave(l, q.revents & (POLLHUP | POLLERR) ? GONE : ENOUGH); else l = &(*l)->next;   // one that only says no more still reads the rest
        }
        if (E.now >= E.next) rounds();
        hand_out();
        bury();
    }
}

/** Sets the firewall's rules, also while the engine runs. Returns how many packets they have stopped so far. */
JNIEXPORT jint JNICALL Java_dev_pocketvm_app_Capture_limit(JNIEnv *env, jclass c, jint rules, jbyteArray open, jint port) {
    (void) c;
    if (rules >= 0) {
        int n = open ? (*env)->GetArrayLength(env, open) : 0;
        __atomic_store_n(&E.open_port, 0, __ATOMIC_RELEASE);   // not while the address changes
        if (n == 4 || n == 16) {
            (*env)->GetByteArrayRegion(env, open, 0, n, (jbyte *) E.open_to);
            E.open_v = n == 4 ? 4 : 6;
            __atomic_store_n(&E.open_port, port, __ATOMIC_RELEASE);
        }
        __atomic_store_n(&E.rules, rules, __ATOMIC_RELEASE);
    }
    return __atomic_load_n(&E.stopped, __ATOMIC_RELAXED);
}

/** The name servers that stay reachable: 17 bytes for each. */
JNIEXPORT void JNICALL Java_dev_pocketvm_app_Capture_servers(JNIEnv *env, jclass c, jbyteArray all) {
    (void) c;
    int n = (*env)->GetArrayLength(env, all) / 17;
    if (n > 8) n = 8;
    __atomic_store_n(&E.servers, 0, __ATOMIC_RELEASE);   // not while they change
    if (n) (*env)->GetByteArrayRegion(env, all, 0, n * 17, (jbyte *) E.server);
    __atomic_store_n(&E.servers, n, __ATOMIC_RELEASE);
}

/** Gets the engine ready for an interface with these addresses. The caller makes sure that there is only one. */
JNIEXPORT void JNICALL Java_dev_pocketvm_app_Capture_start(JNIEnv *env, jclass c, jint tun, jboolean phone, jbyteArray mine4, jbyteArray mine6) {
    (void) c;
    fcntl(tun, F_SETFL, fcntl(tun, F_GETFL) | O_NONBLOCK);
    E.tun = tun; E.wide = phone; E.over = 0; E.first = E.waiting = 0; E.next = INT64_MAX; E.looked = 0; E.now = clock_ms(); E.known[0] = E.known[1] = 0;
    (*env)->GetByteArrayRegion(env, mine4, 0, 4, (jbyte *) E.mine[0]);
    (*env)->GetByteArrayRegion(env, mine6, 0, 16, (jbyte *) E.mine[1]);
    if (E.wake < 0) E.wake = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    E.ep = epoll_create1(EPOLL_CLOEXEC);
    struct epoll_event t = {.events = EPOLLIN, .data.ptr = &E.tun}, w = {.events = EPOLLIN, .data.ptr = &E.wake};
    epoll_ctl(E.ep, EPOLL_CTL_ADD, tun, &t);
    epoll_ctl(E.ep, EPOLL_CTL_ADD, E.wake, &w);
    pthread_mutex_lock(&E.lock);
    E.running = 1; E.stop = 0;
    pthread_mutex_unlock(&E.lock);
}

/** The engine's thread, from start() to stop(). */
JNIEXPORT void JNICALL Java_dev_pocketvm_app_Capture_run(JNIEnv *env, jobject me) {
    E.env = env; E.service = me;
    E.protect = (*env)->GetMethodID(env, (*env)->GetObjectClass(env, me), "protect", "(I)Z");
    E.linux_ = (*env)->GetMethodID(env, (*env)->GetObjectClass(env, me), "linux", "(I[BI[BI)Z");
    work();
    pthread_mutex_lock(&E.lock);
    E.running = 2;   // nobody joins any more
    pthread_mutex_unlock(&E.lock);
    welcome();
    // Programs in the middle of a connection learn at once that it is over, instead of waiting for an answer.
    while (E.oldest) { struct flow *f = E.oldest; if (f->proto == TCP && !f->connecting) tcp_out(f, RST | ACK, f->max, 0, 0); drop(f, 1); }
    bury();
    close(E.tun);   // with it goes the VPN
    E.tun = -1;
    while (E.listeners) { if (E.listeners->from < E.listeners->to) flush(E.listeners); leave(&E.listeners, STOPPED); }
    close(E.ep);
    while (E.spares) { free(E.spare[--E.spares]); E.rings--; }
    for (int i = 0; i < PIECES; i++) if (E.pieces[i]) { free(E.pieces[i]->b); free(E.pieces[i]); E.pieces[i] = NULL; }
    pthread_mutex_lock(&E.lock);
    E.running = E.stop = 0;
    pthread_cond_broadcast(&E.changed);
    pthread_mutex_unlock(&E.lock);
}

static void wake(void) { uint64_t one = 1; if (E.wake >= 0) (void) !write(E.wake, &one, 8); }

/** Ends the engine and waits until it has. */
JNIEXPORT void JNICALL Java_dev_pocketvm_app_Capture_stop(JNIEnv *env, jclass c) {
    (void) env; (void) c;
    pthread_mutex_lock(&E.lock);
    if (E.running == 1) { E.stop = STOPPED; wake(); }
    while (E.running) pthread_cond_wait(&E.changed, &E.lock);
    pthread_mutex_unlock(&E.lock);
}

// ---- Filters, for machines without tcpdump: a useful part of its language ----

struct words { char *w[64]; int n, at; struct test t[64]; int count, bad; };

static struct test *step(struct words *w, int op) { static struct test none; if (w->count == 64) { w->bad = 1; return &none; } struct test *t = &w->t[w->count++]; memset(t, 0, sizeof *t); t->op = (uint8_t) op; return t; }
static const char *peek(struct words *w) { return w->at < w->n ? w->w[w->at] : ""; }
static int is(struct words *w, const char *s) { if (strcmp(peek(w), s)) return 0; w->at++; return 1; }

static int port_number(const char *s) {
    char *end;
    long n = strtol(s, &end, 10);
    if (end != s && !*end) return n >= 0 && n <= 65535 ? (int) n : -1;
    struct servent *e = getservbyname(s, NULL);
    return e ? ntohs((uint16_t) e->s_port) : -1;
}

/** An address, a network such as 10.0.0.0/8, or a name. */
static void place(struct words *w, int dir) {
    char name[256];
    if (w->at >= w->n) { w->bad = 1; return; }
    snprintf(name, sizeof name, "%s", w->w[w->at]);
    char *slash = strchr(name, '/');
    if (slash) *slash++ = 0;
    struct addrinfo hint = {.ai_socktype = SOCK_STREAM, .ai_flags = slash ? AI_NUMERICHOST : 0}, *all = NULL;
    if (getaddrinfo(name, NULL, &hint, &all) || !all) { w->bad = 1; return; }
    int n = 0;
    for (struct addrinfo *i = all; i && n < 16; i = i->ai_next, n++) {
        struct test *t = step(w, NET);
        t->v = i->ai_family == AF_INET ? 4 : 6; t->dir = (uint8_t) dir; t->bits = (uint8_t) (slash ? MIN(atoi(slash), size(t->v) * 8) : size(t->v) * 8);
        memcpy(t->a, where((struct sockaddr_storage *) i->ai_addr, NULL), (size_t) size(t->v));
        if (n) step(w, ANY_OF);
    }
    freeaddrinfo(all);
    w->at++;
}

static void either(struct words *w);

static void one(struct words *w) {
    if (is(w, "not") || is(w, "!")) { one(w); step(w, NOT); return; }
    if (is(w, "(")) { either(w); if (!is(w, ")")) w->bad = 1; return; }
    static const struct { const char *name; uint8_t proto, v; } names[] = {{"tcp", TCP, 0}, {"udp", UDP, 0}, {"icmp", PING, 0}, {"icmp6", PING6, 0}, {"ip", 0, 4}, {"ip6", 0, 6}};
    int proto = 0, dir = 0;
    if (is(w, "arp")) { step(w, NEVER); return; }
    for (size_t i = 0; i < sizeof names / sizeof *names; i++) if (is(w, names[i].name)) {
        const char *n = peek(w);
        if (names[i].v || (strcmp(n, "port") && strcmp(n, "portrange") && strcmp(n, "src") && strcmp(n, "dst"))) {
            struct test *t = step(w, names[i].v ? IS_V : IS_PROTO); t->proto = names[i].proto; t->v = names[i].v;
            return;
        }
        proto = names[i].proto;
        break;
    }
    if (is(w, "src")) dir = 1; else if (is(w, "dst")) dir = 2;
    if (dir == 1 && is(w, "or")) { if (!is(w, "dst")) w->bad = 1; dir = 0; }
    if (is(w, "port") || is(w, "portrange")) {
        char *s = strdup(peek(w)), *dash = strchr(s, '-');
        struct test *t = step(w, PORT);
        if (dash && dash[1] >= '0' && dash[1] <= '9') *dash++ = 0; else dash = s;
        int lo = port_number(s), hi = port_number(dash);
        free(s);
        if (lo < 0 || hi < 0) { w->bad = 1; return; }
        t->proto = (uint8_t) proto; t->dir = (uint8_t) dir; t->lo = (uint16_t) lo; t->hi = (uint16_t) hi;
        w->at++;
        return;
    }
    if (is(w, "less") || is(w, "greater")) { int more = !strcmp(w->w[w->at - 1], "greater"); step(w, more ? LONGER : SHORTER)->lo = (uint16_t) atoi(peek(w)); if (!*peek(w)) w->bad = 1; w->at++; return; }
    if (!is(w, "host")) (void) is(w, "net");
    if (proto) { struct test *t = step(w, IS_PROTO); t->proto = (uint8_t) proto; }
    place(w, dir);
    if (proto) step(w, ALL_OF);
}

static void both(struct words *w) {
    one(w);
    while (!w->bad && w->at < w->n && strcmp(peek(w), "or") && strcmp(peek(w), "||") && strcmp(peek(w), ")")) { (void) (is(w, "and") || is(w, "&&")); one(w); step(w, ALL_OF); }
}

static void either(struct words *w) { both(w); while (!w->bad && (is(w, "or") || is(w, "||"))) { both(w); step(w, ANY_OF); } }

/**
 * Copies packets to a caller of Bridge until it goes away, the time is up or the VPN ends. Blocks. Returns why it ended, or -1 when a word of the filter makes no sense.
 * fd: the caller's socket, which is closed at the end, or -1 to check only the filter; phone: whether it wants the packets of all apps; counts: how many packets it got, and how many it missed; unclear: the word.
 */
JNIEXPORT jint JNICALL Java_dev_pocketvm_app_Capture_listen(JNIEnv *env, jclass c, jint fd, jboolean phone, jint seconds, jint snap, jobjectArray filter, jlongArray counts, jobjectArray unclear) {
    (void) c;
    struct words w = {.n = 0};
    jsize n = (*env)->GetArrayLength(env, filter);
    for (jsize i = 0; i < n && w.n < 64; i++) {
        jstring s = (jstring) (*env)->GetObjectArrayElement(env, filter, i);
        const char *u = (*env)->GetStringUTFChars(env, s, NULL);
        // The words may come as one text, and parentheses may touch them.
        for (const char *p = u; *p && w.n < 64; ) {
            size_t k = strspn(p, " \t");
            p += k;
            if (!*p) break;
            k = *p == '(' || *p == ')' || (*p == '!' && p[1] != '=') ? 1 : strcspn(p, " \t()");
            w.w[w.n++] = strndup(p, k);
            p += k;
        }
        (*env)->ReleaseStringUTFChars(env, s, u);
        (*env)->DeleteLocalRef(env, s);
    }
    if (w.n) { either(&w); if (w.at < w.n) w.bad = 1; }
    if (w.bad) (*env)->SetObjectArrayElement(env, unclear, 0, (*env)->NewStringUTF(env, w.w[MIN(w.at, w.n - 1)]));
    for (int i = 0; i < w.n; i++) free(w.w[i]);
    if (w.bad) { if (fd >= 0) close(fd); return -1; }
    if (fd < 0) return ENOUGH;

    struct listener l = {.fd = fd, .phone = phone, .frame = (size_t) -1, .snap = snap > 0 ? (uint32_t) snap : 262144, .tests = w.t, .count = w.count, .until = seconds > 0 ? clock_ms() + seconds * 1000LL : 0};
    uint32_t start[6] = {0xa1b2c3d4, 2 | 4 << 16, 0, 0, l.snap, 101};   // the head of a pcap file; 101: packets begin with their IP header
    l.size = 1 << 12;
    if (!(l.b = malloc(l.size))) { close(fd); return STOPPED; }
    l.b[0] = 'o'; put32(l.b + 1, sizeof start); memcpy(l.b + 5, start, sizeof start); l.to = 5 + sizeof start;
    pthread_mutex_lock(&E.lock);
    if (E.running == 1) {
        l.next = E.joining; E.joining = &l;
        wake();
        while (!l.done) pthread_cond_wait(&E.changed, &E.lock);
    } else l.why = STOPPED;
    pthread_mutex_unlock(&E.lock);
    if (l.frame != (size_t) -1) put32(l.b + l.frame + 1, (uint32_t) (l.to - l.frame - 5));
    while (l.why != GONE && l.from < l.to) {   // the engine does not wait for a slow reader, but there is time for that now
        ssize_t r = send(fd, l.b + l.from, l.to - l.from, MSG_NOSIGNAL);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) break;
        l.from += (size_t) r;
    }
    free(l.b);
    close(fd);
    jlong k[2] = {(jlong) l.packets, (jlong) l.missed};
    (*env)->SetLongArrayRegion(env, counts, 0, 2, k);
    return l.why;
}

// ---- Connections from before ----

/** Whether a socket belongs to something that a VPN would cut off: a connection that is open, or a server that answers from its own port. */
static int in_use(int fd) {
    int domain = 0, type = 0;
    socklen_t l = sizeof(int);
    struct sockaddr_storage peer, own;
    if (getsockopt(fd, SOL_SOCKET, SO_DOMAIN, &domain, &l) || (domain != AF_INET && domain != AF_INET6)) return 0;
    getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &l);
    uint16_t port = 0;
    l = sizeof peer;
    if (!getpeername(fd, (struct sockaddr *) &peer, &l)) {
        const uint8_t *a = where(&peer, &port);
        if (domain == AF_INET ? a[0] == 127 : IN6_IS_ADDR_LOOPBACK((const struct in6_addr *) a)) return 0;
        return type == SOCK_STREAM || port != 53;
    }
    if (type == SOCK_STREAM) { struct tcp_info i = {0}; l = sizeof i; return !getsockopt(fd, IPPROTO_TCP, TCP_INFO, &i, &l) && i.tcpi_state == 2; }   // still connecting
    l = sizeof own;
    if (type != SOCK_DGRAM || getsockname(fd, (struct sockaddr *) &own, &l)) return 0;
    where(&own, &port);
    return port && port < 32768;
}

struct keeper { JNIEnv *env; jobject me; jmethodID protect; int kept; };

static int keep_one(int fd, void *x) {
    struct keeper *k = x;
    if (in_use(fd) && (*k->env)->CallBooleanMethod(k->env, k->me, k->protect, fd)) k->kept++;
    if ((*k->env)->ExceptionCheck(k->env)) (*k->env)->ExceptionClear(k->env);
    return 0;
}

/** Keeps the connections that programs already have on the network they use now. Returns how many, or -1 when this phone does not allow it. */
JNIEXPORT jint JNICALL Java_dev_pocketvm_app_Capture_keep(JNIEnv *env, jobject me) {
    struct keeper k = {env, me, (*env)->GetMethodID(env, (*env)->GetObjectClass(env, me), "protect", "(I)Z"), 0};
    return each_socket(keep_one, &k) < 0 ? -1 : k.kept;
}

/** Whether the phone can reach the internet over IPv6 now. */
JNIEXPORT jboolean JNICALL Java_dev_pocketvm_app_Capture_six(JNIEnv *env, jclass c) {
    (void) env; (void) c;
    uint8_t a[16];
    int fd = socket(AF_INET6, SOCK_DGRAM | SOCK_CLOEXEC, 0), yes = fd >= 0 && own_address(fd, 6, a);
    if (fd >= 0) close(fd);
    return (jboolean) yes;
}
