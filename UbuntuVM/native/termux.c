// PTY bridge for com.termux.terminal.JNI, built here with 16 KB page alignment.
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static jint fail(JNIEnv *env, const char *msg) {
    jclass c = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (c) (*env)->ThrowNew(env, c, msg);
    return -1;
}

static char **to_argv(JNIEnv *env, jobjectArray a) {
    jsize n = a ? (*env)->GetArrayLength(env, a) : 0;
    char **v = calloc((size_t) n + 1, sizeof(char *));
    if (!v) return NULL;
    for (jsize i = 0; i < n; i++) {
        jstring s = (jstring) (*env)->GetObjectArrayElement(env, a, i);
        const char *u = (*env)->GetStringUTFChars(env, s, NULL);
        if (u) { v[i] = strdup(u); (*env)->ReleaseStringUTFChars(env, s, u); }
        (*env)->DeleteLocalRef(env, s);
    }
    return v;
}

static void free_argv(char **v) {
    if (!v) return;
    for (char **p = v; *p; p++) free(*p);
    free(v);
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_createSubprocess(JNIEnv *env, jclass cls, jstring jcmd,
        jstring jcwd, jobjectArray jargs, jobjectArray jenv, jintArray jpid, jint rows, jint cols) {
    (void) cls;
    int ptm = open("/dev/ptmx", O_RDWR | O_CLOEXEC);
    if (ptm < 0) return fail(env, "Cannot open /dev/ptmx");
    char pts[64];
    if (grantpt(ptm) || unlockpt(ptm) || ptsname_r(ptm, pts, sizeof pts)) { close(ptm); return fail(env, "Cannot set up terminal"); }
    struct termios t;
    if (tcgetattr(ptm, &t) == 0) { t.c_iflag |= IUTF8; t.c_iflag &= ~(tcflag_t) (IXON | IXOFF); tcsetattr(ptm, TCSANOW, &t); }
    struct winsize ws = {.ws_row = (unsigned short) rows, .ws_col = (unsigned short) cols};
    ioctl(ptm, TIOCSWINSZ, &ws);

    const char *cmd = (*env)->GetStringUTFChars(env, jcmd, NULL);
    const char *cwd = (*env)->GetStringUTFChars(env, jcwd, NULL);
    char **argv = to_argv(env, jargs), **envp = to_argv(env, jenv);

    pid_t pid = fork();
    if (pid == 0) {
        sigset_t all;
        sigfillset(&all);
        sigprocmask(SIG_UNBLOCK, &all, NULL);
        for (int s = 1; s < 32; s++) signal(s, SIG_DFL);
        setsid();
        int fd = open(pts, O_RDWR);
        if (fd < 0) _exit(126);
        ioctl(fd, TIOCSCTTY, 0);
        dup2(fd, 0); dup2(fd, 1); dup2(fd, 2);
        DIR *d = opendir("/proc/self/fd");
        if (d) {
            int self = dirfd(d);
            for (struct dirent *e; (e = readdir(d));) { int n = atoi(e->d_name); if (n > 2 && n != self) close(n); }
            closedir(d);
        }
        if (chdir(cwd)) { /* not fatal */ }
        execve(cmd, argv, envp);
        dprintf(2, "Cannot start %s: %s\r\n", cmd, strerror(errno));
        _exit(127);
    }
    (*env)->ReleaseStringUTFChars(env, jcmd, cmd);
    (*env)->ReleaseStringUTFChars(env, jcwd, cwd);
    free_argv(argv); free_argv(envp);
    if (pid < 0) { close(ptm); return fail(env, "fork failed"); }
    jint p = pid;
    (*env)->SetIntArrayRegion(env, jpid, 0, 1, &p);
    return ptm;
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyWindowSize(JNIEnv *env, jclass cls, jint fd, jint rows, jint cols) {
    (void) env; (void) cls;
    struct winsize ws = {.ws_row = (unsigned short) rows, .ws_col = (unsigned short) cols};
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_waitFor(JNIEnv *env, jclass cls, jint pid) {
    (void) env; (void) cls;
    int st = 0;
    while (waitpid(pid, &st, 0) < 0) if (errno != EINTR) return 0;
    return WIFEXITED(st) ? WEXITSTATUS(st) : WIFSIGNALED(st) ? -WTERMSIG(st) : 0;
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_close(JNIEnv *env, jclass cls, jint fd) {
    (void) env; (void) cls;
    close(fd);
}
