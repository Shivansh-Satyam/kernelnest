// The desktop's pictures. PRoot stops a program at every call that could name a socket, looks at it and lets it go on. The screen's server
// sends each picture in thousands of small pieces, so most of the time went into that. Its connection to the app needs no such look,
// and PRoot lets a plain write or read pass.
#include "shim.h"
#include <errno.h>
#undef errno
#define errno (*__errno_location())
#include <fcntl.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

extern char *program_invocation_short_name __attribute__((weak));

/** Whether this is the screen's server and the socket one that can be written to like a file. Such a socket never waits from then on, which is what the server asks for with every call. */
static int direct(int fd) {
    static char known[256];   // 1: yes, 2: no. The server has a handful of connections.
    static int server;
    if (!server) server = &program_invocation_short_name && program_invocation_short_name && !strcmp(program_invocation_short_name, "Xtigervnc") ? 1 : 2;
    if (server == 2 || fd < 0 || fd >= (int) sizeof known) return 0;
    if (!known[fd]) {
        int family = 0, type = 0; socklen_t n = sizeof family, m = sizeof type;
        int ok = !syscall(SYS_getsockopt, fd, SOL_SOCKET, SO_DOMAIN, &family, &n) && !syscall(SYS_getsockopt, fd, SOL_SOCKET, SO_TYPE, &type, &m) && family == AF_UNIX && type == SOCK_STREAM;
        known[fd] = ok ? 1 : 2;
    }
    if (known[fd] == 2) return 0;
    long flags = syscall(SYS_fcntl, fd, F_GETFL);   // asked every time, as the number may belong to a new connection
    return flags >= 0 && ((flags & O_NONBLOCK) || !syscall(SYS_fcntl, fd, F_SETFL, flags | O_NONBLOCK));
}

int screen_send(int fd, const void *b, size_t n, int flags, ssize_t *result) {
    if (flags != MSG_DONTWAIT || !direct(fd)) return 0;
    *result = syscall(SYS_write, fd, b, n);
    return 1;
}
