// The part of Serial.java that Java cannot do: requests to the kernel, and one loop that moves the data of a serial adapter between
// the phone's USB and the pseudo terminal that Linux programs have open. It sleeps while nothing comes in and nothing goes out.
#include <errno.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <poll.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

#define READS 4
#define WRITES 2
#define SIZE 4096

/** Why the loop ended, as in Serial.java. */
enum { CLOSED, STOPPED, GONE };
/** Where the chip tells about its input lines, as in SerialChip.java. */
enum { NOTHING, CDC, PROLIFIC, WCH, FTDI };

/** Shared with Java, which reads the numbers. All zeros at first, which is also what a new mutex looks like. */
struct state {
    volatile jint lines;                                                          // TIOCM_CTS and so on
    volatile jint cts, dsr, ring, carrier, in, out, framing, overrun, parity, breaks;   // how often, since the port was opened
    volatile jint pending;                                                        // writes on their way to the chip
    volatile jint quit, drop, held;                                               // for the loop: end, forget what came in, send nothing
    pthread_mutex_t lock;                                                         // held while data moves from the terminal into a write
};

struct job { unsigned char *data; int busy, full, at, end; struct usbdevfs_urb urb; };

/** A request to the kernel. The buffer is passed on as it is; without one, value is the argument. Returns the result or minus the error number. */
JNIEXPORT jint JNICALL Java_dev_pocketvm_app_Serial_ioctl(JNIEnv *env, jclass cls, jint fd, jint request, jbyteArray buffer, jint value) {
    (void) cls;
    jbyte *b = buffer ? (*env)->GetByteArrayElements(env, buffer, NULL) : NULL;
    int r = b ? ioctl(fd, (unsigned) request, b) : ioctl(fd, (unsigned) request, (long) value), e = errno;
    if (b) (*env)->ReleaseByteArrayElements(env, buffer, b, 0);
    return r < 0 ? -e : r;
}

/** Whether something that a program wrote has not reached the chip yet. */
JNIEXPORT jboolean JNICALL Java_dev_pocketvm_app_Serial_pending(JNIEnv *env, jclass cls, jobject shared, jint tty) {
    (void) cls;
    struct state *s = (*env)->GetDirectBufferAddress(env, shared);
    pthread_mutex_lock(&s->lock);
    struct pollfd p = {tty, POLLIN, 0};
    int more = s->pending > 0 || (poll(&p, 1, 0) > 0 && p.revents & POLLIN);   // while it is held back, that stays so
    pthread_mutex_unlock(&s->lock);
    return (jboolean) more;
}

static int submit(int usb, struct job *j, int type, int endpoint, int n) {
    memset(&j->urb, 0, sizeof j->urb);
    j->urb.type = (unsigned char) type;
    j->urb.endpoint = (unsigned char) endpoint;
    j->urb.buffer = j->data;
    j->urb.buffer_length = n;
    j->urb.usercontext = j;
    j->full = 0;
    return j->busy = ioctl(usb, USBDEVFS_SUBMITURB, &j->urb) == 0;
}

static void lines(struct state *s, int now) {
    int changed = s->lines ^ now;
    if (changed & TIOCM_CTS) s->cts++;
    if (changed & TIOCM_DSR) s->dsr++;
    if (changed & TIOCM_CD) s->carrier++;
    if (changed & s->lines & TIOCM_RI) s->ring++;   // counted when it stops, as Linux does
    s->lines = now;
}

static int pick(int value, int cts, int dsr, int ring, int carrier) {
    return (value & cts ? TIOCM_CTS : 0) | (value & dsr ? TIOCM_DSR : 0) | (value & ring ? TIOCM_RI : 0) | (value & carrier ? TIOCM_CD : 0);
}

/** What the chip reports on the side. */
static void note(struct state *s, int kind, const unsigned char *b, int n, unsigned char *message, int *have) {
    if (kind == PROLIFIC && n > 8) {
        lines(s, pick(b[8], 0x80, 2, 8, 1));
        s->breaks += b[8] >> 2 & 1; s->framing += b[8] >> 4 & 1; s->parity += b[8] >> 5 & 1; s->overrun += b[8] >> 6 & 1;
    } else if (kind == WCH && n > 3) lines(s, pick(~b[2], 1, 2, 4, 8));
    else if (kind == CDC) {   // a message of ten bytes, in pieces when the endpoint is small
        if (*have + n > 16) *have = 0;
        if (n > 16) return;
        memcpy(message + *have, b, (size_t) n);
        *have += n;
        if (*have < 8) return;
        int size = 8 + (message[6] | message[7] << 8);
        if (size > 16) { *have = 0; return; }
        if (*have < size) return;
        if (message[1] == 0x20 && size > 9) {   // SERIAL_STATE
            int v = message[8];
            lines(s, pick(v, 0, 2, 8, 1) | TIOCM_CTS);   // the class does not know CTS
            s->breaks += v >> 2 & 1; s->framing += v >> 4 & 1; s->parity += v >> 5 & 1; s->overrun += v >> 6 & 1;
        }
        *have = 0;
    }
}

/** FTDI's chips put two bytes about the lines in front of every packet. Returns how much is left without them. */
static int strip(struct state *s, unsigned char *b, int n, int packet) {
    int to = 0;
    for (int from = 0; from + 2 <= n; from += packet) {
        int part = n - from < packet ? n - from : packet, errors = b[from + 1];
        lines(s, pick(b[from], 0x10, 0x20, 0x40, 0x80));
        if (part > 2) { s->overrun += errors >> 1 & 1; s->parity += errors >> 2 & 1; s->framing += errors >> 3 & 1; s->breaks += errors >> 4 & 1; }
        memmove(b + to, b + from + 2, (size_t) (part - 2));
        to += part - 2;
    }
    return to;
}

static long now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000 + t.tv_nsec / 1000000; }

JNIEXPORT jint JNICALL Java_dev_pocketvm_app_Serial_pump(JNIEnv *env, jclass cls, jobject shared, jint usb, jint tty, jint wake,
        jint in, jint out, jint packet, jint notes, jint notesSize, jint kind) {
    (void) cls;
    struct state *s = (*env)->GetDirectBufferAddress(env, shared);
    struct job job[READS + WRITES + 1], *reads = job, *writes = job + READS, *side = job + READS + WRITES;
    memset(job, 0, sizeof job);
    unsigned char *all = malloc((READS + WRITES) * SIZE + 1024), message[16];
    if (!all) return GONE;
    for (int i = 0; i < READS + WRITES + 1; i++) job[i].data = all + i * SIZE;
    if (packet < 1 || packet > SIZE) packet = 64;
    if (notesSize > 1024) notesSize = 1024;
    int size = SIZE / packet * packet, next = 0, closed = 0, waits = 0, result = GONE, have = 0, errors = 0, bad = 0;
    long failing = 0, moved = 0;   // since when only errors come, and when the last write was done
    for (int i = 0; i < READS; i++) if (!submit(usb, &reads[i], USBDEVFS_URB_TYPE_BULK, in, size)) goto end;
    if (notes) submit(usb, side, USBDEVFS_URB_TYPE_INTERRUPT, notes, notesSize);

    for (;;) {
        struct job *idle = NULL;
        for (int i = 0; i < WRITES; i++) if (!writes[i].busy) idle = &writes[i];
        int full = reads[next].full;
        if (closed && s->pending <= 0) { result = CLOSED; break; }
        struct pollfd p[3] = {{usb, POLLOUT, 0}, {wake, POLLIN, 0}, {closed ? -1 : tty, (short) ((idle && !s->held ? POLLIN : 0) | (full ? POLLOUT : 0)), 0}};
        // A terminal that every program has closed wakes this loop again and again. It is only of use when there is room to read the rest.
        int left = closed;
        if (!left && !idle && !full) { struct pollfd h = {tty, 0, 0}; if (poll(&h, 1, 0) > 0) { left = 1; p[2].fd = -1; } }
        if (left && !waits) moved = now();
        waits = left;
        long limit = left ? moved + 10000 - now() : -1;
        if (left && limit <= 0) { result = CLOSED; break; }   // nobody takes the rest, such as with the other side's flow control on
        int r = poll(p, 3, (int) limit);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0) break;
        if (p[1].revents) {
            char word[8];
            (void) !read(wake, word, sizeof word);
            if (s->quit) { result = STOPPED; break; }
            if (s->drop) { for (int i = 0; i < READS; i++) reads[i].at = reads[i].end; s->drop = 0; }
        }

        // What the USB side has finished
        if (p[0].revents) {
            struct usbdevfs_urb *u;
            int e = 0;
            while ((e = ioctl(usb, USBDEVFS_REAPURBNDELAY, &u) ? errno : 0) == 0) {
                struct job *j = u->usercontext;
                int status = u->status, n = u->actual_length;
                j->busy = 0;
                if (status == -ENODEV || status == -ESHUTDOWN) goto end;
                if (status == -EPIPE) { unsigned ep = u->endpoint; ioctl(usb, USBDEVFS_CLEAR_HALT, &ep); }
                if (j == side) {
                    if (status == 0) note(s, kind, j->data, n, message, &have);
                    if (status == 0 || ++bad < 5) submit(usb, side, USBDEVFS_URB_TYPE_INTERRUPT, notes, notesSize);
                    continue;
                }
                if (status == 0) errors = 0;
                else {   // a loose contact, or the moment before Android notices that the device is gone
                    if (!errors++) failing = now();
                    if (now() - failing > 2000) goto end;
                    usleep(5000);
                }
                if (j >= writes) {
                    s->out += n;
                    moved = now();
                    pthread_mutex_lock(&s->lock);
                    s->pending--;
                    pthread_mutex_unlock(&s->lock);
                } else {
                    if (kind == FTDI) n = strip(s, j->data, n, packet);
                    s->in += n;
                    j->at = 0; j->end = n; j->full = 1;
                }
            }
            if (e != EAGAIN || p[0].revents & (POLLERR | POLLHUP | POLLNVAL)) goto end;
        }

        // From the adapter to the program. The next read only starts when its data has a place, so a slow program slows the adapter down.
        while (reads[next].full) {
            struct job *j = &reads[next];
            while (j->at < j->end && !closed) {
                ssize_t n = write(tty, j->data + j->at, (size_t) (j->end - j->at));
                if (n > 0) j->at += (int) n;
                else if (n < 0 && errno == EINTR) continue;
                else if (n == 0 || errno == EAGAIN) break;
                else j->at = j->end;   // the program has just closed it
            }
            if (j->at < j->end && !closed) break;
            if (!submit(usb, j, USBDEVFS_URB_TYPE_BULK, in, size)) goto end;
            next = (next + 1) % READS;
        }

        // From the program to the adapter
        if (p[2].revents & (POLLIN | POLLHUP | POLLERR) && idle && (!s->held || p[2].revents & POLLHUP)) {
            pthread_mutex_lock(&s->lock);
            ssize_t n = read(tty, idle->data, SIZE);
            int e = n < 0 ? errno : 0, sent = n > 0 && submit(usb, idle, USBDEVFS_URB_TYPE_BULK, out, (int) n);
            s->pending += sent;
            pthread_mutex_unlock(&s->lock);
            if (n > 0 && !sent) goto end;
            if (n == 0 || (e && e != EAGAIN && e != EINTR)) closed = 1;   // EIO: the last program has closed the terminal
        }
    }
end:
    // The kernel still knows our buffers until every request came back.
    for (int i = 0; i < READS + WRITES + 1; i++) if (job[i].busy) ioctl(usb, USBDEVFS_DISCARDURB, &job[i].urb);
    for (int i = 0; i < READS + WRITES + 1; i++) if (job[i].busy) {
        struct usbdevfs_urb *u;
        while (ioctl(usb, USBDEVFS_REAPURB, &u)) if (errno != EINTR) goto lost;   // the device is gone, and with it every request
        ((struct job *) u->usercontext)->busy = 0;
        i = -1;
    }
lost:
    free(all);
    pthread_mutex_lock(&s->lock);
    s->pending = 0;
    pthread_mutex_unlock(&s->lock);
    return result;
}
