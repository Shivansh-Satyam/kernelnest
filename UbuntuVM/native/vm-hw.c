// The command behind vm-camera, vm-wifi and the others inside a machine. It passes its arguments to the app and shows the answer.
// Built as a static program, so one file works in every Linux system. The format of the conversation is described in Bridge.java.
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <termios.h>
#include <unistd.h>

static int s;

static int put(int fd, const char *b, size_t n) {
    while (n) {
        ssize_t r = write(fd, b, n);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        b += r; n -= (size_t) r;
    }
    return 0;
}

static int get(char *b, size_t n) {
    while (n) {
        ssize_t r = read(s, b, n);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        b += r; n -= (size_t) r;
    }
    return 0;
}

static void *input(void *x) {   // only when the app asks for it, so that it never takes keys meant for the shell
    char b[65536];
    ssize_t r;
    while ((r = read(0, b, sizeof b)) > 0 && put(s, b, (size_t) r) == 0) { }
    shutdown(s, SHUT_WR);
    return x;
}

/** Ctrl+C tells the app to finish, for example to complete a video file. The second one ends this program at once. */
static void finish(int signal_) { shutdown(s, SHUT_WR); signal(signal_, SIG_DFL); }

/** Opens a file for the app, which sees other paths than this machine's user does. It gets a byte with the error number, and the descriptor with it. */
static int hand(const char *path, int flags) {
    int fd = open(path, flags | O_CLOEXEC, 0666);
    char e = fd < 0 ? (char) errno : 0;
    union { char b[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } c = {{0}};
    struct iovec v = {&e, 1};
    struct msghdr m = {.msg_iov = &v, .msg_iovlen = 1};
    if (fd >= 0) {
        m.msg_control = &c; m.msg_controllen = sizeof c;
        struct cmsghdr *k = CMSG_FIRSTHDR(&m);
        k->cmsg_level = SOL_SOCKET; k->cmsg_type = SCM_RIGHTS; k->cmsg_len = CMSG_LEN(sizeof fd);
        memcpy(CMSG_DATA(k), &fd, sizeof fd);
    }
    ssize_t r = sendmsg(s, &m, 0);
    if (fd >= 0) close(fd);
    return r == 1 ? 0 : -1;
}

/** For a conversation with another machine, every key goes to the other side as it is. */
static struct termios before;
static void restore(void) { tcsetattr(0, TCSADRAIN, &before); }
static void stopped(int signal_) { restore(); signal(signal_, SIG_DFL); raise(signal_); }
static void raw(void) {
    if (tcgetattr(0, &before)) return;
    struct termios t = before;
    cfmakeraw(&t);
    atexit(restore);
    signal(SIGTERM, stopped);
    signal(SIGHUP, stopped);
    tcsetattr(0, TCSADRAIN, &t);
}

int main(int argc, char **argv) {
    const char *self = strrchr(argv[0], '/');
    self = self ? self + 1 : argv[0];
    int link = strncmp(self, "vm-", 3) == 0 && strcmp(self, "vm-hw") != 0;   // vm-wifi scan is the same as vm-hw wifi scan
    size_t n = link ? strlen(self + 3) + 1 : 0;
    for (int i = 1; i < argc; i++) n += strlen(argv[i]) + 1;
    char *all = malloc(n + 5), *p = all + 4;
    if (!all) return 1;
    if (link) p = stpcpy(p, self + 3) + 1;
    for (int i = 1; i < argc; i++) p = stpcpy(p, argv[i]) + 1;
    uint32_t len = htonl((uint32_t) n);
    memcpy(all, &len, 4);

    signal(SIGPIPE, SIG_IGN);
    struct sockaddr_un a = {.sun_family = AF_UNIX, .sun_path = "/run/vm/sock"};
    s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0 || connect(s, (struct sockaddr *) &a, sizeof a) || put(s, all, n + 4)) {
        fprintf(stderr, "The Virtual Machine app does not answer. Close this machine and open it again.\n");
        return 69;
    }
    static char b[1 << 20];
    char h[5];
    while (get(h, 5) == 0) {
        uint32_t left;
        memcpy(&left, h + 1, 4);
        left = ntohl(left);
        if (h[0] == 'x') return get(b, 1) == 0 ? (unsigned char) b[0] : 1;
        if (h[0] == 'p' || h[0] == 'w') {
            if (left >= sizeof b || get(b, left)) return 1;
            b[left] = 0;
            if (hand(b, h[0] == 'p' ? O_RDONLY | O_NONBLOCK : O_RDWR | O_CREAT | O_TRUNC)) return 1;
            continue;
        }
        if (h[0] == 'i') { pthread_t t; pthread_create(&t, NULL, input, NULL); }
        if (h[0] == 'c') { signal(SIGINT, finish); signal(SIGTERM, finish); }
        if (h[0] == 'r') raw();
        while (left) {
            size_t part = left < sizeof b ? left : sizeof b;
            if (get(b, part)) return 1;
            if ((h[0] == 'o' || h[0] == 'e') && put(h[0] == 'o' ? 1 : 2, b, part)) return 141;   // the reader is gone, as after "| head"
            left -= (uint32_t) part;
        }
    }
    return 1;
}
