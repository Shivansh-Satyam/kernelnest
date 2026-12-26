// A pseudo terminal for /dev/rfcommN. Java can open /dev/ptmx, but not take the steps that make its other end usable.
#include <jni.h>
#include <sys/ioctl.h>
#include <termios.h>

/** Unlocks the other end of the terminal and returns its number, as in /dev/pts/5, or -1. It starts out passing on every byte unchanged. */
JNIEXPORT jint JNICALL Java_dev_pocketvm_app_Bluetooth_unlock(JNIEnv *env, jclass cls, jint master) {
    (void) env; (void) cls;
    int off = 0, n = -1;
    struct termios t;
    if (ioctl(master, TIOCSPTLCK, &off) || ioctl(master, TIOCGPTN, &n) || tcgetattr(master, &t)) return -1;
    cfmakeraw(&t);
    cfsetspeed(&t, B115200);
    return tcsetattr(master, TCSANOW, &t) ? -1 : n;
}
