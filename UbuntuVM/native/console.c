// A terminal session of the app that shows one of the extra terminals of the virtual machine. It only passes bytes between its own terminal
// and the socket on which QEMU offers that one. The guest draws and echoes everything itself.
#include <errno.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <termios.h>
#include <unistd.h>

static int put(int fd, const char *b, ssize_t n) {
    while (n > 0) { ssize_t r = write(fd, b, (size_t) n); if (r < 0 && errno == EINTR) continue; if (r <= 0) return -1; b += r; n -= r; }
    return 0;
}

int main(int argc, char **argv) {
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    if (argc < 2 || strlen(argv[1]) >= sizeof a.sun_path) return 2;
    strcpy(a.sun_path, argv[1]);
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0 || connect(s, (struct sockaddr *) &a, sizeof a)) { fprintf(stderr, "The virtual machine does not answer.\n"); return 1; }
    struct termios t;
    if (tcgetattr(0, &t) == 0) { cfmakeraw(&t); tcsetattr(0, TCSANOW, &t); }
    char b[16384];
    for (;;) {
        struct pollfd p[2] = {{.fd = 0, .events = POLLIN}, {.fd = s, .events = POLLIN}};
        if (poll(p, 2, -1) < 0) { if (errno == EINTR) continue; return 1; }
        for (int i = 0; i < 2; i++) if (p[i].revents) { ssize_t n = read(p[i].fd, b, sizeof b); if (n <= 0 || put(i ? 1 : s, b, n)) return 0; }
    }
}
