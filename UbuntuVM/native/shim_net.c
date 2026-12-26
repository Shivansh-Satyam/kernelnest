// The network card. Android lets apps use the network, but not look at it: the kernel refuses to list the cards, to name their hardware
// addresses and to show open connections. The app writes down what Android tells it as a row of netlink messages, in /run/vm/net (Net.java).
// This file answers programs from there, in place of the kernel. In root mode the file does not exist, and the kernel answers itself.
#include "shim.h"
#include <asm/ioctls.h>
#include <errno.h>
#undef errno
#define errno (*__errno_location())
#include <fcntl.h>
#include <ifaddrs.h>
#include <linux/ethtool.h>
#include <linux/genetlink.h>
#include <linux/if_addr.h>
#include <linux/if_link.h>
#include <linux/if_packet.h>
#include <linux/neighbour.h>
#include <linux/netlink.h>
#include <linux/nl80211.h>
#include <linux/rtnetlink.h>
#include <linux/sockios.h>
#include <linux/wireless.h>
#include <net/if.h>
#include <netinet/in.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <unistd.h>

#ifndef SYS_pidfd_getfd
#define SYS_pidfd_getfd 438
#endif

#define FACTS "/run/vm/net"
/** Ports below 1024 are open this much higher. The same number as in PRoot's option -p, which does it for programs that this file does not reach. */
#define HIGHER 2000

// The netlink sockets that tell about plugged-in devices belong to shim_usb.c. In a build without that file these stay empty.
#define OTHER __attribute__((weak, visibility("hidden")))
OTHER int usb_socket(int domain, int type, int protocol);
OTHER int usb_bind(int fd, const struct sockaddr *a);
OTHER int usb_getsockname(int fd, struct sockaddr *a, socklen_t *n);
OTHER int usb_recvmsg(int fd, struct msghdr *m, int flags, ssize_t *result);

extern void *calloc(size_t, size_t);
extern void free(void *);

struct facts { const char *at; size_t size; };

static int load(struct facts *f, const char *file) {
    int e = errno, fd = (int) syscall(SYS_openat, AT_FDCWD, file, O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) { errno = e; return 0; }
    long n = syscall(SYS_lseek, fd, 0L, SEEK_END);
    void *m = n > 0 ? mmap(NULL, (size_t) n, PROT_READ, MAP_PRIVATE, fd, 0) : MAP_FAILED;
    close(fd);
    errno = e;
    if (m == MAP_FAILED) return 0;
    f->at = m;
    f->size = (size_t) n;
    return 1;
}

/** Opens what the app wrote down. Returns 0 in root mode. */
static int look(struct facts *f) { return load(f, FACTS); }

static void done(struct facts *f) { munmap((void *) f->at, f->size); }

/** Goes through the messages of one type, or through all with -1. */
static const struct nlmsghdr *next(const struct facts *f, const struct nlmsghdr *h, int type) {
    const char *p = h ? (const char *) h + NLMSG_ALIGN(h->nlmsg_len) : f->at, *end = f->at + f->size;
    for (; p + sizeof *h <= end; p += NLMSG_ALIGN(h->nlmsg_len)) {
        h = (const void *) p;
        if (h->nlmsg_len < sizeof *h || p + h->nlmsg_len > end) break;
        if (type < 0 || h->nlmsg_type == type) return h;
    }
    return NULL;
}

/** An attribute of a message. fixed: the size of what comes before them. */
static const struct rtattr *attribute(const struct nlmsghdr *h, size_t fixed, int type) {
    const char *p = (const char *) h + NLMSG_HDRLEN + NLMSG_ALIGN(fixed), *end = (const char *) h + h->nlmsg_len;
    while (p + sizeof(struct rtattr) <= end) {
        const struct rtattr *a = (const void *) p;
        if (a->rta_len < sizeof *a || p + a->rta_len > end) break;
        if ((a->rta_type & NLA_TYPE_MASK) == type) return a;
        p += RTA_ALIGN(a->rta_len);
    }
    return NULL;
}

static unsigned number(const struct rtattr *a) { unsigned n = 0; if (a && RTA_PAYLOAD(a) >= 4) memcpy(&n, RTA_DATA(a), 4); return n; }

static const char *name(const struct nlmsghdr *link) { const struct rtattr *a = attribute(link, sizeof(struct ifinfomsg), IFLA_IFNAME); return a ? RTA_DATA(a) : ""; }

/** The message about a card, found by its name or its number. */
static const struct nlmsghdr *card(const struct facts *f, const char *called, int index) {
    const struct nlmsghdr *h = NULL;
    while ((h = next(f, h, RTM_NEWLINK))) if (called ? strncmp(name(h), called, IFNAMSIZ) == 0 : ((struct ifinfomsg *) NLMSG_DATA(h))->ifi_index == index) return h;
    return NULL;
}

/** One line on the program's error output, unless that could be a file that is not meant for it. */
static void tell(const char *s) {
    int e = errno;
    struct stat st;
    long mode = syscall(SYS_fcntl, 2, F_GETFL);
    if (mode >= 0 && syscall(SYS_fstat, 2, &st) == 0 && (S_ISCHR(st.st_mode) || S_ISFIFO(st.st_mode) || (S_ISREG(st.st_mode) && (mode & O_ACCMODE) == O_WRONLY)))
        (void) !write(2, s, strlen(s));
    errno = e;
}

/** For what only works on a rooted phone. */
static int refuse(void) {
    static char told;
    if (!told) tell("Android does not let apps change the phone's network settings. Change them in Android's own Settings.\n");
    told = 1;
    errno = EPERM;
    return -1;
}

/** Adds a text and a number to a string. */
static void append(char *to, const char *text, int n) {
    char d[12], *p = d + 11;
    *p = 0;
    do *--p = (char) ('0' + n % 10); while (n /= 10);
    strcat(strcat(to, text), p);
}

// ---- Wi-Fi ----

struct radio { struct facts all, data; };

/** Passes a question about the Wi-Fi on to the app (Radio.java), and shows the user its explanation if there is one. Returns Linux's error number. On 0, the answer is in r->data, and done(&r->all) frees it. */
static int radio(struct radio *r, const char *how, const char *what, const char *more) {
    static char told;
    const char *args[] = {"wifi", "radio", how, what, more};
    size_t room = 1 << 19;
    char *b = mmap(NULL, room, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (b == MAP_FAILED) return ENOMEM;
    int head[2] = {EIO, 0}, n = vm_ask(args, 5, b, room, NULL, 0, NULL);
    if (n >= 8) memcpy(head, b, 8);
    size_t at = 8 + (((size_t) head[1] + 3) & ~(size_t) 3);
    if (n >= 8 && at > (size_t) n) head[0] = EIO;
    else if (head[1] && !told) { told = 1; tell(b + 8); }
    r->all = (struct facts) {b, room};
    r->data = (struct facts) {b + at, n >= 8 ? (size_t) n - at : 0};
    if (head[0]) done(&r->all);
    return head[0];
}

/** Questions of iwconfig and iwlist. */
static int radio_ioctl(unsigned request, struct iwreq *q, int *out) {
    char at[64] = "/sys/class/net/", number[12] = "", called[IFNAMSIZ + 1] = "";
    struct radio r;
    if (access(FACTS, F_OK)) return 0;
    strncpy(called, q->ifr_name, IFNAMSIZ);
    append(number, "", (int) request);
    int e = access(strcat(strcat(at, called), "/wireless"), F_OK) ? EOPNOTSUPP : radio(&r, "ask", number, called);
    if (!e) {
        const char *b = r.data.at;
        size_t n = r.data.size - 4;
        if (!*b) memcpy(&q->u, b + 4, sizeof q->u);
        else {
            if (n > q->u.data.length) e = E2BIG;   // it then tries again with more room
            else memcpy(q->u.data.pointer, b + 4, n);
            q->u.data.length = (unsigned short) n;
            memcpy(&q->u.data.flags, b + 2, 2);
        }
        done(&r.all);
    }
    if (e) errno = e;
    *out = e ? -1 : 0;
    return 1;
}

// ---- netlink sockets ----
// Each is a datagram socket that is connected to itself. An answer is sent into it as soon as the question arrives, so waiting for it, reading
// it and closing the socket work without further help. The number of a signal that is never sent marks it, also after fork and dup.

#define MARK_ROUTE 61
#define MARK_SOCKETS 60
#define MARK_GENERIC 59   // iw. 62 belongs to shim_usb.c
static char used;

static int kind(int fd) {
    if (!used) return 0;
    long m = syscall(SYS_fcntl, fd, F_GETSIG);
    return m >= MARK_GENERIC && m <= MARK_ROUTE ? (int) m : 0;
}

/** The address that a program gave its socket, for the few that choose one themselves. */
static struct { int fd; unsigned id; } chosen;

static unsigned id(int fd) { return chosen.id && chosen.fd == fd ? chosen.id : (unsigned) getpid(); }

static int answering(int type, int protocol) {
    int mark = protocol == NETLINK_ROUTE ? MARK_ROUTE : protocol == NETLINK_SOCK_DIAG ? MARK_SOCKETS : protocol == NETLINK_GENERIC ? MARK_GENERIC : 0;
    if (!mark || access(FACTS, F_OK)) return -1;
    int s = (int) syscall(SYS_socket, AF_UNIX, SOCK_DGRAM | (type & (SOCK_CLOEXEC | SOCK_NONBLOCK)), 0), room = 1 << 20;
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    socklen_t n = sizeof a;
    if (s < 0) return -1;
    if (syscall(SYS_bind, s, &a, sizeof a.sun_family) || syscall(SYS_getsockname, s, &a, &n) || syscall(SYS_connect, s, &a, n)
            || syscall(SYS_fcntl, s, F_SETSIG, mark)) { close(s); return -1; }
    syscall(SYS_setsockopt, s, SOL_SOCKET, SO_SNDBUF, &room, sizeof room);
    if (chosen.fd == s) chosen.id = 0;
    used = 1;
    return s;
}

struct reply { int fd; unsigned seq, id; size_t n; char b[4096] __attribute__((aligned(8))); };

static void flush(struct reply *r) { if (r->n) syscall(SYS_sendto, r->fd, r->b, r->n, MSG_DONTWAIT | MSG_NOSIGNAL, NULL, 0); r->n = 0; }

static struct nlmsghdr *add(struct reply *r, const struct nlmsghdr *h, size_t len, int type, int flags) {
    if (len > sizeof r->b) { h = NULL; len = NLMSG_HDRLEN; type = NLMSG_NOOP; }   // the app never writes such a long one
    if (r->n + NLMSG_ALIGN(len) > sizeof r->b) flush(r);
    struct nlmsghdr *to = (void *) (r->b + r->n);
    if (h) memcpy(to, h, len);
    else memset(to, 0, NLMSG_ALIGN(len));
    to->nlmsg_len = (unsigned) len;
    to->nlmsg_type = (unsigned short) type;
    to->nlmsg_flags = (unsigned short) flags;
    to->nlmsg_seq = r->seq;
    to->nlmsg_pid = r->id;
    r->n += NLMSG_ALIGN(len);
    return to;
}

static void result(struct reply *r, const struct nlmsghdr *q, int error) {
    flush(r);   // programs wait for the answer and for this one by one
    int all = error && q->nlmsg_len < 2048;   // a refusal repeats the whole question, as the kernel does
    size_t n = all ? q->nlmsg_len : sizeof *q;
    struct nlmsgerr *e = NLMSG_DATA(add(r, NULL, NLMSG_LENGTH(sizeof e->error + n), NLMSG_ERROR, all ? 0 : NLM_F_CAPPED));
    e->error = -error;
    memcpy(&e->msg, q, n);
}

static int same(const unsigned char *a, const unsigned char *b, int bits) {
    int n = bits / 8, rest = bits % 8;
    return memcmp(a, b, (size_t) n) == 0 && (!rest || ((a[n] ^ b[n]) & (0xFF00 >> rest)) == 0);
}

/** The way to one address, as "ip route get" and nmap ask for it. */
static int route(struct reply *r, const struct facts *f, const struct nlmsghdr *q) {
    const struct rtmsg *ask = NLMSG_DATA(q), *best = NULL;
    const struct rtattr *to = attribute(q, sizeof *ask, RTA_DST), *out = attribute(q, sizeof *ask, RTA_OIF), *a;
    const struct nlmsghdr *h = NULL, *way = NULL;
    size_t size = ask->rtm_family == AF_INET6 ? 16 : 4;
    if (!to || RTA_PAYLOAD(to) < size) return EINVAL;
    while ((h = next(f, h, RTM_NEWROUTE))) {
        const struct rtmsg *m = NLMSG_DATA(h);
        if (m->rtm_family != ask->rtm_family || (out && number(out) != number(attribute(h, sizeof *m, RTA_OIF)) && m->rtm_type != RTN_LOCAL)) continue;
        a = attribute(h, sizeof *m, RTA_DST);
        if (a && !same(RTA_DATA(a), RTA_DATA(to), m->rtm_dst_len)) continue;
        if (!best || m->rtm_dst_len > best->rtm_dst_len) { best = m; way = h; }
    }
    if (!way) return ENETUNREACH;
    struct { struct nlmsghdr h; struct rtmsg m; char more[128]; } x = {.m = *best};
    size_t n = NLMSG_LENGTH(sizeof x.m);
    #define PUT(kind, data, len) { struct rtattr *p = (void *) ((char *) &x + n); p->rta_type = kind; p->rta_len = (unsigned short) RTA_LENGTH(len); memcpy(RTA_DATA(p), data, len); n += RTA_ALIGN(p->rta_len); }
    int local = best->rtm_type == RTN_LOCAL, lo = 1;
    unsigned dev = number(attribute(way, sizeof *best, RTA_OIF)), table = best->rtm_table;
    x.m.rtm_dst_len = (unsigned char) (size * 8);
    x.m.rtm_flags = RTM_F_CLONED | (local ? 0x80000000u : 0);
    x.m.rtm_scope = RT_SCOPE_UNIVERSE;
    PUT(RTA_TABLE, &table, 4)
    PUT(RTA_DST, RTA_DATA(to), size)
    if (local) PUT(RTA_OIF, &lo, 4) else PUT(RTA_OIF, &dev, 4)
    if ((a = attribute(way, sizeof *best, RTA_GATEWAY))) PUT(RTA_GATEWAY, RTA_DATA(a), size)
    if (local) PUT(RTA_PREFSRC, RTA_DATA(to), size)
    else if ((a = attribute(way, sizeof *best, RTA_PREFSRC))) PUT(RTA_PREFSRC, RTA_DATA(a), size)
    else {   // the first address of that card that reaches as far
        const struct ifaddrmsg *m;
        for (h = NULL; (h = next(f, h, RTM_NEWADDR)); )
            if ((m = NLMSG_DATA(h))->ifa_index == dev && m->ifa_family == ask->rtm_family && (m->ifa_scope == RT_SCOPE_LINK) == (size == 16 && same(RTA_DATA(to), (const unsigned char *) "\xfe\x80", 10))
                    && (a = attribute(h, sizeof *m, IFA_ADDRESS))) { PUT(RTA_PREFSRC, RTA_DATA(a), size) break; }
    }
    add(r, &x.h, n, RTM_NEWROUTE, 0);
    return 0;
}

static void answer(struct reply *r, const struct nlmsghdr *q) {
    static const unsigned char fixed[] = {sizeof(struct ifinfomsg), sizeof(struct ifaddrmsg), sizeof(struct rtmsg), sizeof(struct ndmsg)};
    int what = (q->nlmsg_type - RTM_BASE) / 4, dump = (q->nlmsg_flags & NLM_F_DUMP) == NLM_F_DUMP, error = EOPNOTSUPP;
    size_t size = q->nlmsg_len - NLMSG_HDRLEN;
    const unsigned char *family = NLMSG_DATA(q);
    struct facts f;
    if (q->nlmsg_type < RTM_BASE) return;
    if ((q->nlmsg_type & 3) != 2) { refuse(); result(r, q, EPERM); return; }   // everything that changes something
    if (size < 1 || !look(&f)) { result(r, q, EINVAL); return; }
    int type = q->nlmsg_type - 2, index = 0;
    const struct nlmsghdr *h = NULL;
    if (type == RTM_NEWLINK || type == RTM_NEWADDR || type == RTM_NEWNEIGH) if (size >= 8) memcpy(&index, family + 4, 4);
    if (dump) {
        while ((h = next(&f, h, type))) {
            const unsigned char *is = NLMSG_DATA(h);
            int dev;
            memcpy(&dev, is + 4, 4);
            if (type != RTM_NEWLINK && *family && *family != *is) continue;
            if (type == RTM_NEWLINK && *family == AF_BRIDGE) continue;
            if (index && type != RTM_NEWLINK && dev != index) continue;
            add(r, h, h->nlmsg_len, type, NLM_F_MULTI);
        }
        add(r, NULL, NLMSG_LENGTH(4), NLMSG_DONE, NLM_F_MULTI);
        done(&f);
        return;
    }
    if (what == 0) {
        const struct rtattr *a = attribute(q, fixed[0], IFLA_IFNAME);
        if (!a) a = attribute(q, fixed[0], IFLA_ALT_IFNAME);
        h = card(&f, !index && a ? RTA_DATA(a) : NULL, index);
        if (h) add(r, h, h->nlmsg_len, type, 0);
        error = h ? 0 : ENODEV;
    } else if (type == RTM_NEWROUTE && size >= sizeof(struct rtmsg)) error = route(r, &f, q);
    else if (type == RTM_NEWNEIGH) {
        const struct rtattr *a = attribute(q, fixed[3], NDA_DST), *b;
        error = ENOENT;
        while (a && error && (h = next(&f, h, type)))
            if ((b = attribute(h, fixed[3], NDA_DST)) && b->rta_len == a->rta_len && memcmp(RTA_DATA(a), RTA_DATA(b), RTA_PAYLOAD(a)) == 0) { add(r, h, h->nlmsg_len, type, 0); error = 0; }
    }
    if (error || (q->nlmsg_flags & NLM_F_ACK)) result(r, q, error);
    done(&f);
}

/** Set while iw waits for the news that its scan is done. */
static char scanning;

static void wireless(struct reply *r, const struct nlmsghdr *q) {
    char hex[561] = "";
    struct radio a;
    int dump = (q->nlmsg_flags & NLM_F_DUMP) == NLM_F_DUMP, e = EMSGSIZE;
    for (size_t i = 0; i < q->nlmsg_len && i < sizeof hex / 2; i++) { unsigned char b = ((const unsigned char *) q)[i]; hex[i * 2] = "0123456789abcdef"[b >> 4]; hex[i * 2 + 1] = "0123456789abcdef"[b & 15]; }
    if (q->nlmsg_len <= sizeof hex / 2) e = radio(&a, "netlink", hex, "");
    if (e) { result(r, q, e); return; }
    for (const struct nlmsghdr *h = NULL; (h = next(&a.data, h, -1)); ) add(r, h, h->nlmsg_len, h->nlmsg_type, dump ? NLM_F_MULTI : 0);
    done(&a.all);
    if (dump) add(r, NULL, NLMSG_LENGTH(4), NLMSG_DONE, NLM_F_MULTI);
    else if (q->nlmsg_flags & NLM_F_ACK) result(r, q, 0);
    if (q->nlmsg_type != GENL_ID_CTRL && ((const struct genlmsghdr *) NLMSG_DATA(q))->cmd == NL80211_CMD_TRIGGER_SCAN) scanning = 1;
}

/** When there is nothing else to read, iw really waits. */
static void scanned(int fd) {
    char b;
    int e = errno;
    struct radio a;
    if (syscall(SYS_recvfrom, fd, &b, 1, MSG_PEEK | MSG_DONTWAIT, NULL, NULL) < 0) {
        scanning = 0;
        if (radio(&a, "wait", "", "") == 0) { syscall(SYS_sendto, fd, a.data.at, a.data.size, MSG_DONTWAIT | MSG_NOSIGNAL, NULL, 0); done(&a.all); }
    }
    errno = e;
}

/** A program sends its questions. */
static ssize_t asked(int fd, int kind, const void *b, size_t n) {
    struct reply r = {.fd = fd, .id = id(fd)};
    const struct nlmsghdr *q = b;
    int e = errno;
    size_t left = n;
    while (left >= sizeof *q && q->nlmsg_len >= sizeof *q && q->nlmsg_len <= left) {
        r.seq = q->nlmsg_seq;
        if (kind == MARK_SOCKETS) result(&r, q, ENOENT);   // ss then reads /proc/net/tcp, see below
        else if (kind == MARK_GENERIC) wireless(&r, q);
        else answer(&r, q);
        size_t step = NLMSG_ALIGN(q->nlmsg_len);
        if (step >= left) break;
        left -= step;
        q = (const void *) ((const char *) q + step);
    }
    flush(&r);
    errno = e;
    return (ssize_t) n;
}

static void from(void *a, socklen_t *n, unsigned id) {
    struct sockaddr_nl k = {.nl_family = AF_NETLINK, .nl_pid = id};
    if (!n) return;
    if (a) memcpy(a, &k, *n < sizeof k ? *n : sizeof k);
    *n = sizeof k;
}

SHOW int vm_socket(int domain, int type, int protocol) __asm__("socket");
int vm_socket(int domain, int type, int protocol) {
    static char told;
    int s = domain == AF_NETLINK ? answering(type, protocol) : -1;
    if (s < 0 && domain == AF_NETLINK && usb_socket) s = usb_socket(domain, type, protocol);
    if (s < 0) s = (int) syscall(SYS_socket, domain, type, protocol);
    if (s < 0 && domain == AF_PACKET && !told && access(FACTS, F_OK) == 0) { told = 1; errno = EPERM; tell("Android does not let apps send or read raw packets. This works only on a rooted phone.\n"); }
    return s;
}

// ---- ports below 1024 ----

/** Whether this is the phone itself, as seen from one of its programs. */
static int here(const struct sockaddr *a) {
    static const unsigned char mapped[12] = {[10] = 0xFF, [11] = 0xFF};
    if (a->sa_family == AF_INET) { unsigned ip = ntohl(((const struct sockaddr_in *) a)->sin_addr.s_addr); return ip >> 24 == 127 || ip == 0; }
    const unsigned char *b = ((const struct sockaddr_in6 *) a)->sin6_addr.s6_addr;
    if (memcmp(b, mapped, 12) == 0) return b[12] == 127;
    for (int i = 0; i < 15; i++) if (b[i]) return 0;
    return b[15] <= 1;
}

typedef union { struct sockaddr a; struct sockaddr_in v4; struct sockaddr_storage room; } address;

/** Copies an address that has one of these ports, with the higher port. Returns the port asked for, or 0 for any other address. */
static int low(const struct sockaddr *a, socklen_t n, address *to, int any) {
    if (!a || n > sizeof *to || !((a->sa_family == AF_INET && n >= sizeof(struct sockaddr_in)) || (a->sa_family == AF_INET6 && n >= 24))) return 0;
    int port = ntohs(((const struct sockaddr_in *) a)->sin_port);   // at the same place in both kinds
    if (port < 1 || port >= 1024 || !(any || here(a)) || access(FACTS, F_OK)) return 0;
    memcpy(to, a, n);
    to->v4.sin_port = htons((unsigned short) (port + HIGHER));
    return port;
}

SHOW int vm_bind(int fd, const struct sockaddr *a, socklen_t n) __asm__("bind");
int vm_bind(int fd, const struct sockaddr *a, socklen_t n) {
    static int told;
    address up;
    if (usb_bind && usb_bind(fd, a)) return 0;
    if (a && n >= sizeof(struct sockaddr_nl) && a->sa_family == AF_NETLINK && kind(fd)) { chosen.fd = fd; chosen.id = ((const struct sockaddr_nl *) a)->nl_pid; return 0; }
    int e = errno, port = low(a, n, &up, 1), r = (int) syscall(SYS_bind, fd, port ? &up.a : a, n);
    errno = r ? errno : e;
    if (port && r == 0 && told != port) {
        char s[160] = "";
        append(s, "Android keeps ports below 1024 to itself, so port ", port);
        append(s, " is open as ", port + HIGHER);
        append(s, ". Programs in this machine can still use ", port);
        told = port;
        tell(strcat(s, ".\n"));
    }
    return r;
}

SHOW int vm_connect(int fd, const struct sockaddr *a, socklen_t n) __asm__("connect");
int vm_connect(int fd, const struct sockaddr *a, socklen_t n) {
    address up;
    if (a && a->sa_family == AF_NETLINK && kind(fd)) return 0;
    if (low(a, n, &up, 0)) a = &up.a;
    int (*f)(int, const struct sockaddr *, socklen_t) = NEXT("connect");
    return f ? f(fd, a, n) : (int) syscall(SYS_connect, fd, a, n);
}

/** The low ports of this phone that this program sends single packets to: their answers come from the higher ports, which would confuse it. */
static unsigned short sent[8];

static const struct sockaddr *raise_(const struct sockaddr *a, socklen_t n, address *up) {
    int port = low(a, n, up, 0);
    if (!port) return a;
    for (int i = 0; i < 8; i++) { if (sent[i] == port) break; if (!sent[i]) { sent[i] = (unsigned short) port; break; } }
    return &up->a;
}

static void lower(void *a, socklen_t n) {
    if (!sent[0] || !a || n < sizeof(struct sockaddr_in) || (((struct sockaddr *) a)->sa_family != AF_INET && ((struct sockaddr *) a)->sa_family != AF_INET6) || !here(a)) return;
    int port = ntohs(((struct sockaddr_in *) a)->sin_port) - HIGHER;
    for (int i = 0; i < 8 && sent[i]; i++) if (sent[i] == port) ((struct sockaddr_in *) a)->sin_port = htons((unsigned short) port);
}

SHOW ssize_t vm_sendto(int fd, const void *b, size_t n, int flags, const struct sockaddr *a, socklen_t l) __asm__("sendto");
ssize_t vm_sendto(int fd, const void *b, size_t n, int flags, const struct sockaddr *a, socklen_t l) {
    address up;
    int k = kind(fd);
    if (k) return asked(fd, k, b, n);
    if (a) a = raise_(a, l, &up);
    ssize_t (*f)(int, const void *, size_t, int, const struct sockaddr *, socklen_t) = NEXT("sendto");
    return f ? f(fd, b, n, flags, a, l) : syscall(SYS_sendto, fd, b, n, flags, a, l);
}

SHOW ssize_t vm_send(int fd, const void *b, size_t n, int flags) __asm__("send");
ssize_t vm_send(int fd, const void *b, size_t n, int flags) {
    ssize_t r;
    if (screen_send(fd, b, n, flags, &r)) return r;
    int k = kind(fd);
    if (k) return asked(fd, k, b, n);
    ssize_t (*f)(int, const void *, size_t, int) = NEXT("send");
    return f ? f(fd, b, n, flags) : syscall(SYS_sendto, fd, b, n, flags, NULL, 0);
}

SHOW ssize_t vm_sendmsg(int fd, const struct msghdr *m, int flags) __asm__("sendmsg");
ssize_t vm_sendmsg(int fd, const struct msghdr *m, int flags) {
    address up;
    struct msghdr copy;
    int k = kind(fd);
    if (k) {
        char b[4096] __attribute__((aligned(8)));
        size_t n = 0;
        for (int i = 0; i < (int) m->msg_iovlen; i++) {   // musl keeps only an int there
            if (n + m->msg_iov[i].iov_len > sizeof b) { errno = EMSGSIZE; return -1; }
            memcpy(b + n, m->msg_iov[i].iov_base, m->msg_iov[i].iov_len);
            n += m->msg_iov[i].iov_len;
        }
        return asked(fd, k, b, n);
    }
    if (m->msg_name) {
        const struct sockaddr *a = raise_(m->msg_name, m->msg_namelen, &up);
        if (a != m->msg_name) { copy = *m; copy.msg_name = (void *) a; m = &copy; }
    }
    ssize_t (*f)(int, const struct msghdr *, int) = NEXT("sendmsg");
    return f ? f(fd, m, flags) : syscall(SYS_sendmsg, fd, m, flags);
}

SHOW ssize_t vm_recvfrom(int fd, void *b, size_t n, int flags, struct sockaddr *a, socklen_t *l) __asm__("recvfrom");
ssize_t vm_recvfrom(int fd, void *b, size_t n, int flags, struct sockaddr *a, socklen_t *l) {
    if (a && kind(fd)) {
        ssize_t r = syscall(SYS_recvfrom, fd, b, n, flags, NULL, NULL);
        if (r >= 0) from(a, l, 0);
        return r;
    }
    socklen_t size = l ? *l : 0;
    ssize_t (*f)(int, void *, size_t, int, struct sockaddr *, socklen_t *) = NEXT("recvfrom");
    ssize_t r = f ? f(fd, b, n, flags, a, l) : syscall(SYS_recvfrom, fd, b, n, flags, a, l);
    if (r >= 0 && a && l) lower(a, *l < size ? *l : size);
    return r;
}

SHOW ssize_t vm_recvmsg(int fd, struct msghdr *m, int flags) __asm__("recvmsg");
ssize_t vm_recvmsg(int fd, struct msghdr *m, int flags) {
    ssize_t r;
    if (usb_recvmsg && usb_recvmsg(fd, m, flags, &r)) return r;
    if (kind(fd)) {
        if (scanning && !(flags & MSG_DONTWAIT)) scanned(fd);
        struct msghdr x = {.msg_iov = m->msg_iov, .msg_iovlen = (unsigned) m->msg_iovlen};
        r = syscall(SYS_recvmsg, fd, &x, flags);
        if (r < 0) return r;
        socklen_t n = m->msg_namelen;
        if (m->msg_name) { from(m->msg_name, &n, 0); m->msg_namelen = n; }
        m->msg_controllen = 0;
        m->msg_flags = x.msg_flags;
        return r;
    }
    socklen_t size = m->msg_namelen;
    ssize_t (*f)(int, struct msghdr *, int) = NEXT("recvmsg");
    r = f ? f(fd, m, flags) : syscall(SYS_recvmsg, fd, m, flags);
    if (r >= 0 && m->msg_name) lower(m->msg_name, m->msg_namelen < size ? m->msg_namelen : size);
    return r;
}

SHOW int vm_getsockname(int fd, struct sockaddr *a, socklen_t *n) __asm__("getsockname");
int vm_getsockname(int fd, struct sockaddr *a, socklen_t *n) {
    if (usb_getsockname && usb_getsockname(fd, a, n)) return 0;
    if (kind(fd)) { from(a, n, id(fd)); return 0; }
    return (int) syscall(SYS_getsockname, fd, a, n);
}

SHOW int vm_setsockopt(int fd, int level, int option, const void *v, socklen_t n) __asm__("setsockopt");
int vm_setsockopt(int fd, int level, int option, const void *v, socklen_t n) {
    // With the small buffers that programs ask for, long answers would not fit into the socket.
    if ((level == SOL_NETLINK || (level == SOL_SOCKET && (option == SO_SNDBUF || option == SO_RCVBUF || option == SO_SNDBUFFORCE || option == SO_RCVBUFFORCE))) && kind(fd)) return 0;
    return (int) syscall(SYS_setsockopt, fd, level, option, v, n);
}

// ---- questions about one card ----

int net_ioctl(int fd, unsigned request, void *arg, int *out) {
    struct facts f;
    struct ifreq *r = arg;
    (void) fd;
    if ((request < 0x8900 || request > 0x89FF) && (request < 0x8B00 || request > 0x8BFF)) return 0;
    switch (request) {
    case SIOCGIFNAME: case SIOCGIFHWADDR: case SIOCETHTOOL: case SIOCGMIIPHY: case SIOCGIFMETRIC: case SIOCGIFMAP: break;
    case SIOCSIFFLAGS: case SIOCSIFADDR: case SIOCSIFDSTADDR: case SIOCSIFBRDADDR: case SIOCSIFNETMASK: case SIOCSIFMETRIC: case SIOCSIFMTU: case SIOCSIFNAME: case SIOCSIFHWADDR: case SIOCSIFTXQLEN:
    case SIOCADDRT: case SIOCDELRT: case SIOCSARP: case SIOCDARP: case SIOCADDMULTI: case SIOCDELMULTI:
        if (access(FACTS, F_OK)) return 0;
        *out = refuse();
        return 1;
    default: return request >= 0x8B00 ? radio_ioctl(request, arg, out) : 0;
    }
    if (!look(&f)) return 0;
    const struct nlmsghdr *k = card(&f, request == SIOCGIFNAME ? NULL : r->ifr_name, r->ifr_ifindex);
    int e = k ? 0 : ENODEV;
    if (k) {
        const struct ifinfomsg *m = NLMSG_DATA(k);
        const struct rtattr *mac = attribute(k, sizeof *m, IFLA_ADDRESS);
        unsigned *cmd = request == SIOCETHTOOL ? (void *) r->ifr_data : NULL;
        if (request == SIOCGIFNAME) strncpy(r->ifr_name, name(k), IFNAMSIZ);
        else if (request == SIOCGIFHWADDR) {
            memset(&r->ifr_hwaddr, 0, sizeof r->ifr_hwaddr);
            r->ifr_hwaddr.sa_family = m->ifi_type;
            if (mac) memcpy(r->ifr_hwaddr.sa_data, RTA_DATA(mac), RTA_PAYLOAD(mac));
        } else if (request == SIOCGIFMETRIC || request == SIOCGIFMAP) memset(&r->ifr_map, 0, sizeof r->ifr_map);
        else if (cmd && *cmd == ETHTOOL_GLINK) ((struct ethtool_value *) cmd)->data = (m->ifi_flags & IFF_RUNNING) != 0;
        else if (cmd && *cmd == ETHTOOL_GDRVINFO) { memset(cmd + 1, 0, sizeof(struct ethtool_drvinfo) - 4); strcpy(((struct ethtool_drvinfo *) cmd)->driver, "android"); }
        else e = EOPNOTSUPP;
    }
    done(&f);
    if (e) errno = e;
    *out = e ? -1 : 0;
    return 1;
}

// ---- the C library's own list ----

struct entry { struct ifaddrs i; union { struct sockaddr_in v4; struct sockaddr_in6 v6; struct sockaddr_ll card; } at, mask, other; struct rtnl_link_stats traffic; char name[IFNAMSIZ]; };

static void put(void *to, int family, const void *ip, unsigned scope) {
    struct sockaddr_in6 *s = to;
    s->sin6_family = (sa_family_t) family;
    if (family == AF_INET) memcpy(&((struct sockaddr_in *) to)->sin_addr, ip, 4);
    else { memcpy(&s->sin6_addr, ip, 16); s->sin6_scope_id = scope; }
}

SHOW int vm_getifaddrs(struct ifaddrs **list) __asm__("getifaddrs");
int vm_getifaddrs(struct ifaddrs **list) {
    struct facts f;
    if (!look(&f)) {
        int (*real)(struct ifaddrs **) = NEXT("getifaddrs");
        if (real) return real(list);
        errno = ENOSYS;
        return -1;
    }
    size_t n = 0;
    const struct nlmsghdr *h = NULL;
    while ((h = next(&f, h, RTM_NEWLINK))) n++;
    while ((h = next(&f, h, RTM_NEWADDR))) n++;
    struct entry *all = n ? calloc(n, sizeof *all) : NULL, *e = all;
    if (n && !all) { done(&f); errno = ENOMEM; return -1; }
    while ((h = next(&f, h, RTM_NEWLINK))) {
        const struct ifinfomsg *m = NLMSG_DATA(h);
        const struct rtattr *a = attribute(h, sizeof *m, IFLA_ADDRESS), *b = attribute(h, sizeof *m, IFLA_BROADCAST), *s = attribute(h, sizeof *m, IFLA_STATS);
        strncpy(e->name, name(h), IFNAMSIZ - 1);
        e->i.ifa_flags = m->ifi_flags;
        e->at.card.sll_family = e->other.card.sll_family = AF_PACKET;
        e->at.card.sll_ifindex = e->other.card.sll_ifindex = m->ifi_index;
        e->at.card.sll_hatype = e->other.card.sll_hatype = m->ifi_type;
        if (a) memcpy(e->at.card.sll_addr, RTA_DATA(a), e->at.card.sll_halen = (unsigned char) RTA_PAYLOAD(a));
        if (b) memcpy(e->other.card.sll_addr, RTA_DATA(b), e->other.card.sll_halen = (unsigned char) RTA_PAYLOAD(b));
        if (s) { memcpy(&e->traffic, RTA_DATA(s), RTA_PAYLOAD(s) < sizeof e->traffic ? RTA_PAYLOAD(s) : sizeof e->traffic); e->i.ifa_data = &e->traffic; }
        e->i.ifa_addr = (void *) &e->at;
        e->i.ifa_broadaddr = (void *) &e->other;
        e++;
    }
    while ((h = next(&f, h, RTM_NEWADDR))) {
        const struct ifaddrmsg *m = NLMSG_DATA(h);
        const struct nlmsghdr *k = card(&f, NULL, (int) m->ifa_index);
        const struct rtattr *a = attribute(h, sizeof *m, IFA_ADDRESS), *b = attribute(h, sizeof *m, IFA_BROADCAST);
        unsigned char mask[16] = {0};
        if (!k || !a) continue;
        for (int i = 0; i < m->ifa_prefixlen; i++) mask[i / 8] |= (unsigned char) (0x80 >> i % 8);
        strncpy(e->name, name(k), IFNAMSIZ - 1);
        e->i.ifa_flags = ((struct ifinfomsg *) NLMSG_DATA(k))->ifi_flags;
        put(&e->at, m->ifa_family, RTA_DATA(a), m->ifa_scope == RT_SCOPE_LINK ? m->ifa_index : 0);
        put(&e->mask, m->ifa_family, mask, 0);
        e->i.ifa_addr = (void *) &e->at;
        e->i.ifa_netmask = (void *) &e->mask;
        if (b) { put(&e->other, m->ifa_family, RTA_DATA(b), 0); e->i.ifa_broadaddr = (void *) &e->other; }
        e++;
    }
    for (struct entry *x = all; x < e; x++) { x->i.ifa_name = x->name; x->i.ifa_next = x + 1 < e ? &(x + 1)->i : NULL; }
    done(&f);
    *list = all ? &all->i : NULL;
    return 0;
}

SHOW void vm_freeifaddrs(struct ifaddrs *list) __asm__("freeifaddrs");
void vm_freeifaddrs(struct ifaddrs *list) {
    if (access(FACTS, F_OK)) { void (*real)(struct ifaddrs *) = NEXT("freeifaddrs"); if (real) real(list); return; }
    free(list);
}

SHOW struct if_nameindex *vm_if_nameindex(void) __asm__("if_nameindex");
struct if_nameindex *vm_if_nameindex(void) {
    struct facts f;
    if (!look(&f)) { struct if_nameindex *(*real)(void) = NEXT("if_nameindex"); if (real) return real(); errno = ENOSYS; return NULL; }
    size_t n = 1, i = 0;
    const struct nlmsghdr *h = NULL;
    while ((h = next(&f, h, RTM_NEWLINK))) n++;
    struct if_nameindex *all = calloc(n, sizeof *all + IFNAMSIZ);
    char *names = (char *) (all + n);
    while (all && (h = next(&f, h, RTM_NEWLINK))) {
        all[i].if_index = (unsigned) ((struct ifinfomsg *) NLMSG_DATA(h))->ifi_index;
        all[i].if_name = strncpy(names + i * IFNAMSIZ, name(h), IFNAMSIZ - 1);
        i++;
    }
    done(&f);
    if (!all) errno = ENOBUFS;
    return all;
}

SHOW void vm_if_freenameindex(struct if_nameindex *all) __asm__("if_freenameindex");
void vm_if_freenameindex(struct if_nameindex *all) {
    if (access(FACTS, F_OK)) { void (*real)(struct if_nameindex *) = NEXT("if_freenameindex"); if (real) real(all); return; }
    free(all);
}

SHOW char *vm_if_indextoname(unsigned index, char *to) __asm__("if_indextoname");
char *vm_if_indextoname(unsigned index, char *to) {
    struct facts f;
    if (!look(&f)) { char *(*real)(unsigned, char *) = NEXT("if_indextoname"); if (real) return real(index, to); errno = ENXIO; return NULL; }
    const struct nlmsghdr *h = card(&f, NULL, (int) index);
    if (h) strncpy(to, name(h), IFNAMSIZ); else errno = ENXIO;
    done(&f);
    return h ? to : NULL;
}

SHOW unsigned vm_if_nametoindex(const char *called) __asm__("if_nametoindex");
unsigned vm_if_nametoindex(const char *called) {
    struct facts f;
    if (!look(&f)) { unsigned (*real)(const char *) = NEXT("if_nametoindex"); if (real) return real(called); errno = ENODEV; return 0; }
    const struct nlmsghdr *h = card(&f, called, 0);
    unsigned n = h ? (unsigned) ((struct ifinfomsg *) NLMSG_DATA(h))->ifi_index : 0;
    if (!n) errno = ENODEV;
    done(&f);
    return n;
}

// ---- open connections ----
// Android has closed the kernel's lists in /proc/net. A program may still look at the sockets of the same app's other programs, one by one, and
// those are all programs of the machine. So whoever opens one of the lists gets one that is made at that moment, in a file without a name.

#define LISTENING "/run/vm/listening"
struct listening { unsigned long inode; int family; address at; };

struct list { int to, family, type, protocol, program, pid, lines, known; size_t n; struct facts older; unsigned long seen[1024]; char b[4096]; };

static void empty(struct list *l) { for (size_t at = 0; at < l->n; ) { ssize_t w = write(l->to, l->b + at, l->n - at); if (w <= 0) break; at += (size_t) w; } l->n = 0; }

static void text(struct list *l, const char *s) { size_t n = strlen(s); if (l->n + n > sizeof l->b) empty(l); memcpy(l->b + l->n, s, n); l->n += n; }

/** A number the way the kernel prints it, and what follows it. */
static void figure(struct list *l, unsigned long v, unsigned base, int width, const char *after) {
    char t[24], *p = t + 23;
    *p = 0;
    do *--p = "0123456789ABCDEF"[v % base]; while (v /= base);
    while (t + 23 - p < width) *--p = base == 16 ? '0' : ' ';
    text(l, p);
    text(l, after);
}

static void place(struct list *l, const address *a) {
    unsigned w[4];
    int n = l->family == AF_INET ? 1 : 4;
    memcpy(w, n == 1 ? (const void *) &a->v4.sin_addr : &((const struct sockaddr_in6 *) a)->sin6_addr, (size_t) n * 4);
    for (int i = 0; i < n; i++) figure(l, w[i], 16, 8, i < n - 1 ? "" : ":");
    figure(l, ntohs(a->v4.sin_port), 16, 4, " ");
}

static int option(int fd, int what) { int v = -1; socklen_t n = sizeof v; return syscall(SYS_getsockopt, fd, SOL_SOCKET, what, &v, &n) ? -1 : v; }

static void line(struct list *l, unsigned long inode, const address *me, const address *other, int state, unsigned out, unsigned in) {
    figure(l, (unsigned long) l->lines++, 10, l->type == SOCK_STREAM ? 4 : 5, ": ");
    place(l, me);
    place(l, other);
    figure(l, (unsigned long) state, 16, 2, " ");
    figure(l, out, 16, 8, ":");
    figure(l, in, 16, 8, " 00:00000000 00000000     0        0 ");
    figure(l, inode, 10, 1, l->type == SOCK_STREAM ? " 1 0000000000000000 100 0 0 10 0\n" : " 2 0000000000000000 0\n");
}

static void socket_(struct list *l, int fd, unsigned long inode) {
    address me = {0}, other = {0};
    socklen_t n = sizeof me, m = sizeof other;
    int type = option(fd, SO_TYPE), waits = option(fd, SO_ACCEPTCONN) > 0;
    if (option(fd, SO_DOMAIN) != l->family || (l->type && (type != l->type || option(fd, SO_PROTOCOL) != l->protocol)) || syscall(SYS_getsockname, fd, &me, &n)) return;
    int joined = syscall(SYS_getpeername, fd, &other, &m) == 0;
    if (l->family == AF_UNIX) {
        char *path = ((struct sockaddr_un *) &me)->sun_path;
        me.room.__data[sizeof me - sizeof(sa_family_t) - 1] = 0;
        text(l, "0000000000000000: 00000002 00000000 ");
        figure(l, waits ? 0x10000 : 0, 16, 8, " ");
        figure(l, (unsigned long) type, 16, 4, waits || !joined ? " 01 " : " 03 ");
        figure(l, inode, 10, 5, n <= sizeof(sa_family_t) ? "" : *path ? " " : " @");
        if (n > sizeof(sa_family_t)) text(l, *path ? path : path + 1);
        text(l, "\n");
        return;
    }
    unsigned char info[8] = {0};   // its first byte is the state
    unsigned out = 0, in = 0;
    int state = joined ? 1 : 7;
    n = sizeof info;
    if (type == SOCK_STREAM && syscall(SYS_getsockopt, fd, IPPROTO_TCP, 11, info, &n) == 0) state = info[0];
    if (state == 7 && !me.v4.sin_port) return;   // made, and not used yet: the kernel does not list those either
    if (!waits) { syscall(SYS_ioctl, fd, SIOCOUTQ, &out); syscall(SYS_ioctl, fd, SIOCINQ, &in); }
    line(l, inode, &me, &other, state, out, in);
}

/** One of the open files of the program l->pid. */
static void file(struct list *l, int n) {
    char at[64] = "", to[40];
    append(at, "/proc/", l->pid);
    append(at, "/fd/", n);
    long size = syscall(SYS_readlinkat, AT_FDCWD, at, to, sizeof to - 1);
    if (size < 9 || memcmp(to, "socket:[", 8)) return;
    unsigned long inode = 0;
    for (const char *p = to + 8; *p >= '0' && *p <= '9' && p < to + size; p++) inode = inode * 10 + (unsigned long) (*p - '0');
    for (int i = 0; i < l->known; i++) if (l->seen[i] == inode) return;   // shared by two programs
    if (l->known < 1024) l->seen[l->known++] = inode;
    int fd = (int) syscall(SYS_pidfd_getfd, l->program, n, 0);
    if (fd >= 0) { socket_(l, fd, inode); close(fd); return; }
    const struct listening *k = (const void *) l->older.at;
    if (k && l->type == SOCK_STREAM) for (size_t i = 0; i < l->older.size / sizeof *k; i++)
        if (k[i].inode == inode && k[i].family == l->family) { static const address none; line(l, inode, &k[i].at, &none, 10, 0, 0); return; }
}

/** Calls back for everything in a folder whose name is a number. */
static void each(struct list *l, const char *folder, void (*what)(struct list *, int)) {
    struct { unsigned long long inode, next; unsigned short size; unsigned char type; char name[]; } *d;
    char b[2048] __attribute__((aligned(8)));
    int dir = (int) syscall(SYS_openat, AT_FDCWD, folder, O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
    if (dir < 0) return;
    for (long n; (n = syscall(SYS_getdents64, dir, b, sizeof b)) > 0; )
        for (long at = 0; at < n; at += d->size) {
            d = (void *) (b + at);
            int v = 0;
            const char *p = d->name;
            while (*p >= '0' && *p <= '9') v = v * 10 + *p++ - '0';
            if (!*p) what(l, v);
        }
    close(dir);
}

static void program(struct list *l, int pid) {
    char at[64] = "";
    append(at, "/proc/", l->pid = pid);
    l->program = (int) syscall(SYS_pidfd_open, pid, 0);
    each(l, strcat(at, "/fd"), file);
    if (l->program >= 0) close(l->program);
}

int net_open(const char *path, int writes) {
    static const struct { char name[6]; unsigned char family, type, protocol; } lists[] = {{"tcp", AF_INET, SOCK_STREAM, IPPROTO_TCP}, {"tcp6", AF_INET6, SOCK_STREAM, IPPROTO_TCP}, {"udp", AF_INET, SOCK_DGRAM, IPPROTO_UDP},
            {"udp6", AF_INET6, SOCK_DGRAM, IPPROTO_UDP}, {"icmp", AF_INET, SOCK_DGRAM, IPPROTO_ICMP}, {"icmp6", AF_INET6, SOCK_DGRAM, IPPROTO_ICMPV6}, {"unix", AF_UNIX, 0, 0}};
    if (!path || strncmp(path, "/proc/", 6)) return -2;
    if (writes && strncmp(path + 6, "sys/net/", 8) == 0 && access(FACTS, F_OK) == 0) return refuse();
    const char *what = strncmp(path + 6, "net/", 4) == 0 ? path + 10 : strncmp(path + 6, "self/net/", 9) == 0 ? path + 15 : NULL;
    if (!what || access(FACTS, F_OK)) return -2;
    char real[64] = "/proc/net/";
    if (strlen(what) > 40) return -2;
    strcat(real, what);
    int head = (int) syscall(SYS_openat, AT_FDCWD, real, O_RDONLY | O_CLOEXEC, 0);
    if (head < 0) return -1;
    for (size_t i = 0; i < sizeof lists / sizeof *lists; i++) if (strcmp(what, lists[i].name) == 0) {
        struct list l;
        memset(&l, 0, offsetof(struct list, seen));
        l.to = (int) syscall(SYS_memfd_create, what, 1);
        if (l.to < 0) l.to = (int) syscall(SYS_openat, AT_FDCWD, "/tmp", O_TMPFILE | O_RDWR | O_CLOEXEC, 0600);
        if (l.to < 0) break;
        l.family = lists[i].family; l.type = lists[i].type; l.protocol = lists[i].protocol;
        ssize_t n = read(head, l.b, sizeof l.b);   // its first line comes from the app
        l.n = n > 0 ? (size_t) n : 0;
        load(&l.older, LISTENING);
        each(&l, "/proc", program);
        empty(&l);
        if (l.older.at) done(&l.older);
        close(head);
        syscall(SYS_lseek, l.to, 0L, SEEK_SET);
        errno = 0;
        return l.to;
    }
    return head;
}

/** Kernels before 5.6 cannot show one program's sockets to another. For them, programs that wait for connections leave a note. */
SHOW int vm_listen(int fd, int waiting) __asm__("listen");
int vm_listen(int fd, int waiting) {
    int r = (int) syscall(SYS_listen, fd, waiting), e = errno;
    if (r == 0 && syscall(SYS_pidfd_getfd, -1, 0, 0) < 0 && errno == ENOSYS && access(FACTS, F_OK) == 0) {
        struct listening k = {.family = option(fd, SO_DOMAIN)};
        struct stat st;
        socklen_t n = sizeof k.at;
        int to = k.family == AF_INET || k.family == AF_INET6 ? (int) syscall(SYS_openat, AT_FDCWD, LISTENING, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600) : -1;
        if (to >= 0 && syscall(SYS_fstat, fd, &st) == 0 && syscall(SYS_getsockname, fd, &k.at, &n) == 0) { k.inode = st.st_ino; (void) !write(to, &k, sizeof k); }
        if (to >= 0) close(to);
    }
    errno = e;
    return r;
}

// Most programs read these lists with fopen, and the C library does not go through "open" for it.
typedef struct stream stream;
extern stream *fdopen(int, const char *);

static stream *opened(const char *path, const char *mode, stream *(*real)(const char *, const char *)) {
    int fd = net_open(path, *mode != 'r' || mode[1] == '+' || (mode[1] && mode[2] == '+'));
    if (fd == -2) {
        if (real) return real(path, mode);
        // Before glibc 2.34 a program without libdl cannot look up the real one. This does the same.
        int flags = *mode == 'r' ? O_RDONLY : *mode == 'w' ? O_WRONLY | O_CREAT | O_TRUNC : *mode == 'a' ? O_WRONLY | O_CREAT | O_APPEND : -1;
        if (flags < 0) { errno = EINVAL; return NULL; }
        for (const char *m = mode + 1; *m && *m != ','; m++) {
            if (*m == '+') flags = (flags & ~O_ACCMODE) | O_RDWR;
            if (*m == 'x') flags |= O_EXCL;
            if (*m == 'e') flags |= O_CLOEXEC;
        }
        fd = (int) syscall(SYS_openat, AT_FDCWD, path, flags, 0666);
    }
    if (fd < 0) return NULL;
    stream *f = fdopen(fd, mode);
    if (!f) close(fd);
    return f;
}

#define FOPEN(name) SHOW stream *vm_##name(const char *path, const char *mode) __asm__(#name); stream *vm_##name(const char *path, const char *mode) { return opened(path, mode, NEXT(#name)); }
FOPEN(fopen) FOPEN(fopen64)
