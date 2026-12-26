// Shared by the parts of vm-shim.so. It runs inside every program of a machine, under glibc or musl, and links to neither.
#pragma once
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>
#include <sys/stat.h>

extern int *__errno_location(void);
#undef errno
#define errno (*__errno_location())
extern long syscall(long, ...);
extern void *dlsym(void *, const char *) __attribute__((weak));   // missing in programs that do not use libdl, before glibc 2.34
/** The function of the C library that one of ours stands in front of, or NULL. */
#define NEXT(name) ({ static void *f; if (!f && dlsym) f = dlsym((void *) -1L, name); f; })
#define SHOW __attribute__((visibility("default")))

/** Asks the app for a device. Returns its reply's text length in out and up to max file descriptors in fds, or -1 with errno set. */
int vm_ask(const char *const *args, int argc, char *out, size_t size, int *fds, int max, int *got);

// ---- camera ----
/** Opens /dev/videoN; returns a descriptor or -1. */
int camera_open(const char *path, int flags);
/** Answers an ioctl for a camera. Returns 0 when the descriptor is not a camera; otherwise 1, with the program's result in result. */
int camera_ioctl(int fd, unsigned request, void *arg, int *result);

// ---- the kernel's messages about USB devices ----
/** For the calls of the same names on a netlink socket of that kind. usb_socket: a descriptor or -1. The others: 0 when the socket is another one, otherwise 1. */
struct sockaddr;
struct msghdr;
int usb_socket(int domain, int type, int protocol);
int usb_bind(int fd, const struct sockaddr *a);
int usb_getsockname(int fd, struct sockaddr *a, unsigned *n);
int usb_recvmsg(int fd, struct msghdr *m, int flags, ssize_t *result);

// ---- serial devices: ttyUSBn, ttyACMn, rfcommN ----
/** The same for what a pseudo terminal cannot do itself, such as the DTR and RTS lines. */
int serial_ioctl(int fd, unsigned request, void *arg, int *result);

// ---- the network card ----
/** Answers what Android refuses to tell about a card. Returns like camera_ioctl. */
int net_ioctl(int fd, unsigned request, void *arg, int *result);
/** Opens the lists in /proc/net, and refuses to change the settings in /proc/sys/net. Returns -2 for any other path. */
int net_open(const char *path, int writes);
// ---- the desktop's pictures ----
/** Sends for the screen's server without PRoot looking at it. Returns 0 for every other program, otherwise 1. */
int screen_send(int fd, const void *b, size_t n, int flags, ssize_t *result);
// ---- terminals ----
/** Answers a request that Android has refused, as Linux would. */
int tty_refused(int fd, unsigned request, void *arg);
