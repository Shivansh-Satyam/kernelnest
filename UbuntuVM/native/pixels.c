// Turns the camera's pictures into what Linux programs expect: upright, cut to the asked shape, in the asked size and format. Used by Cameras.java.
#include <jni.h>
#include <stdint.h>
#include <string.h>

typedef uint8_t u8;
enum { YUYV, MJPG, NV12, YU12, NV21 };   // the first four as in shim_camera.c; NV21 with all 256 levels is what Android's JPEG encoder takes

/** One of the three planes of a picture. step: bytes from one value to the next, as the two colour planes are often mixed. */
struct plane { const u8 *p; int stride, step, w, h; };

/** Copies a part of a plane so that it stands upright: turned clockwise by 0, 90, 180 or 270 degrees, and mirrored afterwards if asked. */
static void upright(struct plane s, int turn, int mirror, u8 *restrict to, int w, int h) {
    // Where the first value comes from, and how far the source moves for one step to the right and one step down.
    long right = turn == 0 ? s.step : turn == 180 ? -s.step : turn == 90 ? -(long) s.stride : s.stride, down = turn == 0 ? s.stride : turn == 180 ? -(long) s.stride : turn == 90 ? s.step : -s.step;
    const u8 *from = s.p + (turn == 90 || turn == 180 ? (long) (s.h - 1) * s.stride : 0) + (turn == 180 || turn == 270 ? (long) (s.w - 1) * s.step : 0);
    if (mirror) { from += right * (w - 1); right = -right; }
    if (right == 1) { for (int y = 0; y < h; y++) memcpy(to + (long) y * w, from + down * y, (size_t) w); return; }
    if (right == 2) { for (int y = 0; y < h; y++) { const u8 *a = from + down * y; u8 *restrict b = to + (long) y * w; for (int x = 0; x < w; x++) b[x] = a[2 * x]; } return; }
    enum { B = 16 };   // small squares, because walking down a whole column would miss the processor's cache at every step
    for (int y0 = 0; y0 < h; y0 += B) for (int x0 = 0; x0 < w; x0 += B) {
        int y1 = y0 + B < h ? y0 + B : h, x1 = x0 + B < w ? x0 + B : w;
        for (int y = y0; y < y1; y++) { const u8 *a = from + down * y + right * x0; u8 *b = to + (long) y * w + x0; for (int x = x0; x < x1; x++, a += right) *b++ = *a; }
    }
}

/** One row of a plane in a new size. across: for each value the place in the source, in 1/256. */
static const u8 *resize(const u8 *p, int w, int h, int to_w, int to_h, int row, const int *across, u8 *restrict mix, u8 *restrict out) {
    if (w == to_w && h == to_h) return p + (long) row * w;
    long at = ((2L * row + 1) * h * 128) / to_h - 128;
    if (at < 0) at = 0;
    int y = (int) (at >> 8), f = (int) (at & 255);
    if (y >= h - 1) { y = h - 1; f = 0; }
    const u8 *a = p + (long) y * w, *b = f ? a + w : a;
    for (int x = 0; x < w; x++) mix[x] = (u8) ((a[x] * (256 - f) + b[x] * f + 128) >> 8);
    mix[w] = mix[w - 1];
    for (int x = 0; x < to_w; x++) { int s = across[x], i = s >> 8, g = s & 255; out[x] = (u8) ((mix[i] * (256 - g) + mix[i + 1] * g + 128) >> 8); }
    return out;
}

static void places(int *across, int w, int to_w) {
    for (int x = 0; x < to_w; x++) { long at = ((2L * x + 1) * w * 128) / to_w - 128, last = (long) (w - 1) << 8; across[x] = (int) (at < 0 ? 0 : at > last ? last : at); }
}

// Cameras of phones use all 256 levels. Video in Linux keeps some at both ends free, unless it is JPEG.
static inline u8 luma(u8 v) { return (u8) ((v * 220 + 4224) >> 8); }
static inline u8 colour(u8 v) { return (u8) ((v * 225 + 4096) >> 8); }

static void yuyv(u8 *restrict to, const u8 *restrict y, const u8 *restrict u, const u8 *restrict v, int pairs) {
    for (int i = 0; i < pairs; i++) { to[4 * i] = luma(y[2 * i]); to[4 * i + 1] = colour(u[i]); to[4 * i + 2] = luma(y[2 * i + 1]); to[4 * i + 3] = colour(v[i]); }
}
static void lumas(u8 *restrict to, const u8 *restrict y, int n) { for (int i = 0; i < n; i++) to[i] = luma(y[i]); }
static void colours(u8 *restrict to, const u8 *restrict c, int n) { for (int i = 0; i < n; i++) to[i] = colour(c[i]); }
static void mixed(u8 *restrict to, const u8 *restrict a, const u8 *restrict b, int n) { for (int i = 0; i < n; i++) { to[2 * i] = colour(a[i]); to[2 * i + 1] = colour(b[i]); } }
static void mixed_full(u8 *restrict to, const u8 *restrict a, const u8 *restrict b, int n) { for (int i = 0; i < n; i++) { to[2 * i] = a[i]; to[2 * i + 1] = b[i]; } }

/** work: room for the upright picture and a few rows. Returns the number of bytes written. */
static int convert(struct plane *s, int turn, int mirror, u8 *work, u8 *out, int w, int h, int kind) {
    // The largest part from the middle that has the asked shape, in upright measures. Even numbers, as two by two pixels share a colour.
    int sideways = turn % 180 != 0, uw = sideways ? s[0].h : s[0].w, uh = sideways ? s[0].w : s[0].h, cw = uw, ch = uh;
    if ((long) uw * h > (long) uh * w) cw = (int) ((long) uh * w / h); else ch = (int) ((long) uw * h / w);
    if (cw > w && cw - w < 4) cw = w;   // the same shape but for rounding: no need to resize
    if (ch > h && ch - h < 4) ch = h;
    cw &= ~1; ch &= ~1;
    int x = ((sideways ? uh - ch : uw - cw) / 2) & ~1, y = ((sideways ? uw - cw : uh - ch) / 2) & ~1, sw = sideways ? ch : cw, sh = sideways ? cw : ch;
    const u8 *p[3];
    for (int i = 0; i < 3; i++) {
        int half = i > 0, pw = cw >> half, ph = ch >> half;
        struct plane part = {s[i].p + (long) (y >> half) * s[i].stride + (long) (x >> half) * s[i].step, s[i].stride, s[i].step, sw >> half, sh >> half};
        if (!turn && !mirror && part.step == 1 && part.stride == pw) p[i] = part.p;
        else { upright(part, turn, mirror, work, pw, ph); p[i] = work; work += (long) pw * ph; }
    }
    int *across = (int *) (((uintptr_t) work + 7) & ~(uintptr_t) 7), *half_across = across + w;
    u8 *mix = (u8 *) (half_across + w / 2), *row = mix + cw + 2, *ru = row + w, *rv = ru + w / 2;
    places(across, cw, w); places(half_across, cw / 2, w / 2);
    int rows = kind == YUYV ? h : h / 2;   // of colour
    for (int j = 0; j < h; j++) {
        const u8 *a = resize(p[0], cw, ch, w, h, j, across, mix, row);
        if (kind == YUYV) {
            const u8 *u = resize(p[1], cw / 2, ch / 2, w / 2, h / 2, j / 2, half_across, mix, ru), *v = resize(p[2], cw / 2, ch / 2, w / 2, h / 2, j / 2, half_across, mix, rv);
            yuyv(out + (long) j * w * 2, a, u, v, w / 2);
        } else if (kind == NV21) memcpy(out + (long) j * w, a, (size_t) w);
        else lumas(out + (long) j * w, a, w);
    }
    if (kind == YUYV) return w * h * 2;
    out += (long) w * h;
    for (int j = 0; j < rows; j++) {
        const u8 *u = resize(p[1], cw / 2, ch / 2, w / 2, h / 2, j, half_across, mix, ru), *v = resize(p[2], cw / 2, ch / 2, w / 2, h / 2, j, half_across, mix, rv);
        if (kind == NV12) mixed(out + (long) j * w, u, v, w / 2);
        else if (kind == NV21) mixed_full(out + (long) j * w, v, u, w / 2);
        else { colours(out + (long) j * (w / 2), u, w / 2); colours(out + (long) (h / 2 + j) * (w / 2), v, w / 2); }
    }
    return w * h * 3 / 2;
}

/** Writes to the memory at address to, or into the array when there is one. */
JNIEXPORT jint JNICALL Java_dev_pocketvm_app_Cameras_convert(JNIEnv *env, jclass cls, jobject y, jobject u, jobject v, jint stride, jint colourStride, jint step,
        jint sw, jint sh, jint turn, jboolean mirror, jobject work, jlong to, jbyteArray array, jint w, jint h, jint kind) {
    (void) cls;
    struct plane s[3] = {{(*env)->GetDirectBufferAddress(env, y), stride, 1, sw, sh}, {(*env)->GetDirectBufferAddress(env, u), colourStride, step, sw / 2, sh / 2},
            {(*env)->GetDirectBufferAddress(env, v), colourStride, step, sw / 2, sh / 2}};
    u8 *room = (*env)->GetDirectBufferAddress(env, work), *out = array ? (*env)->GetPrimitiveArrayCritical(env, array, NULL) : (u8 *) (intptr_t) to;
    int n = s[0].p && s[1].p && s[2].p && room && out ? convert(s, turn, mirror, room, out, w, h, kind) : 0;
    if (array && out) (*env)->ReleasePrimitiveArrayCritical(env, array, out, 0);
    return n;
}

JNIEXPORT void JNICALL Java_dev_pocketvm_app_Cameras_copy(JNIEnv *env, jclass cls, jbyteArray from, jint n, jlong to) {
    (void) cls;
    (*env)->GetByteArrayRegion(env, from, 0, n, (jbyte *) (intptr_t) to);
}
