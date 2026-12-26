package dev.pocketvm.app;

/**
 * How a program's samples are laid out: PulseAudio's number for their format, how many frames make a second, and the place of each channel's speaker
 * (also in PulseAudio's numbers). A frame is one sample of every channel.
 */
record Pcm(int format, int rate, int... places) {
    static final int U8 = 0, ALAW = 1, ULAW = 2, S16LE = 3, S16BE = 4, F32LE = 5, F32BE = 6, S32LE = 7, S32BE = 8, S24LE = 9, S24BE = 10, S24IN32LE = 11, S24IN32BE = 12;
    static final String[] FORMATS = {"u8", "aLaw", "uLaw", "s16le", "s16be", "float32le", "float32be", "s32le", "s32be", "s24le", "s24be", "s24-32le", "s24-32be"};
    static final String[] PLACES = {"mono", "front-left", "front-right", "front-center", "rear-center", "rear-left", "rear-right", "lfe", "front-left-of-center", "front-right-of-center",
            "side-left", "side-right", "aux0", "aux1", "aux2", "aux3", "aux4", "aux5", "aux6", "aux7", "aux8", "aux9", "aux10", "aux11", "aux12", "aux13", "aux14", "aux15", "aux16", "aux17",
            "aux18", "aux19", "aux20", "aux21", "aux22", "aux23", "aux24", "aux25", "aux26", "aux27", "aux28", "aux29", "aux30", "aux31", "top-center", "top-front-left", "top-front-right",
            "top-front-center", "top-rear-left", "top-rear-right", "top-rear-center"};
    private static final int[] SIZES = {1, 1, 1, 2, 2, 4, 4, 4, 4, 3, 3, 4, 4};
    private static final int AUX = 12, TOP = 44;

    static Pcm of(int format, int channels, int rate) { return new Pcm(format, rate, usual(channels)); }

    /** The order in which Linux programs send this many channels if they do not say. */
    static int[] usual(int channels) {
        int[] p = new int[channels], known = {1, 2, 5, 6, 3, 7, 10, 11};
        for (int i = 0; i < channels; i++) p[i] = channels == 1 ? 0 : channels == 3 && i == 2 ? 3 : channels <= 8 && channels != 7 ? known[i] : AUX + i % 32;
        return p;
    }

    boolean valid() {
        if (format < 0 || format >= SIZES.length || rate < 1 || rate > 384_000 || places.length < 1 || places.length > 32) return false;
        for (int p : places) if (p < 0 || p >= PLACES.length) return false;
        return true;
    }

    int channels() { return places.length; }
    int frame() { return SIZES[format] * places.length; }
    long micros(long bytes) { return bytes / frame() * 1_000_000 / rate; }
    long bytes(long micros) { return (micros * rate + 999_999) / 1_000_000 * frame(); }

    /** Whether this needs no mixing: one channel for all speakers, or left and right. */
    boolean plain() { return places.length == 1 ? places[0] == 0 || places[0] == 3 : places.length == 2 && places[0] == 1 && places[1] == 2; }

    /** What part of each channel goes to the left and to the right speaker: left of channel 0, right of channel 0, left of channel 1... */
    float[] stereo() {
        float[] m = new float[2 * places.length];
        float left = 0, right = 0, side = 0.7071f;
        for (int i = 0; i < places.length; i++) {
            int p = places[i];
            float l, r;
            switch (p) {
                case 0 -> l = r = 1;
                case 1 -> { l = 1; r = 0; }
                case 2 -> { l = 0; r = 1; }
                case 5, 8, 10, TOP + 1, TOP + 4 -> { l = side; r = 0; }
                case 6, 9, 11, TOP + 2, TOP + 5 -> { l = 0; r = side; }
                case 7 -> l = r = 0;   // the deep tones for a subwoofer would only make a phone's speaker rattle
                case 3, 4, TOP, TOP + 3, TOP + 6 -> l = r = side;
                default -> { l = (p - AUX) % 2 == 0 ? 1 : 0; r = 1 - l; }
            }
            left += m[2 * i] = l;
            right += m[2 * i + 1] = r;
        }
        float most = Math.max(left, right);
        if (most > 1) for (int i = 0; i < m.length; i++) m[i] /= most;   // so that all channels together are never too loud
        return m;
    }

    /** One sample as a number from -1 to 1. at: its first byte. */
    float get(byte[] b, int at) {
        return switch (format) {
            case U8 -> ((b[at] & 255) - 128) / 128f;
            case ALAW -> alaw(b[at]) / 32768f;
            case ULAW -> ulaw(b[at]) / 32768f;
            case S16LE -> (short) (b[at] & 255 | b[at + 1] << 8) / 32768f;
            case S16BE -> (short) (b[at + 1] & 255 | b[at] << 8) / 32768f;
            case F32LE -> Float.intBitsToFloat(little(b, at));
            case F32BE -> Float.intBitsToFloat(big(b, at));
            case S32LE -> little(b, at) / 2147483648f;
            case S32BE -> big(b, at) / 2147483648f;
            case S24LE -> ((b[at] & 255) << 8 | (b[at + 1] & 255) << 16 | b[at + 2] << 24) / 2147483648f;
            case S24BE -> ((b[at + 2] & 255) << 8 | (b[at + 1] & 255) << 16 | b[at] << 24) / 2147483648f;
            case S24IN32LE -> (little(b, at) << 8) / 2147483648f;
            default -> (big(b, at) << 8) / 2147483648f;
        };
    }

    /** The other way round. */
    void put(byte[] b, int at, float v) {
        v = Math.max(-1, Math.min(1, v));
        switch (format) {
            case U8 -> b[at] = (byte) (128 + Math.min(127, Math.round(v * 128)));
            case ALAW -> b[at] = toAlaw(Math.round(v * 32767));
            case ULAW -> b[at] = toUlaw(Math.round(v * 32767));
            case S16LE -> { int i = Math.min(32767, Math.round(v * 32768)); b[at] = (byte) i; b[at + 1] = (byte) (i >> 8); }
            case S16BE -> { int i = Math.min(32767, Math.round(v * 32768)); b[at + 1] = (byte) i; b[at] = (byte) (i >> 8); }
            case F32LE -> little(b, at, Float.floatToRawIntBits(v));
            case F32BE -> little(b, at, Integer.reverseBytes(Float.floatToRawIntBits(v)));
            case S32LE -> little(b, at, whole(v));
            case S32BE -> little(b, at, Integer.reverseBytes(whole(v)));
            case S24LE -> { int i = whole(v); b[at] = (byte) (i >> 8); b[at + 1] = (byte) (i >> 16); b[at + 2] = (byte) (i >> 24); }
            case S24BE -> { int i = whole(v); b[at + 2] = (byte) (i >> 8); b[at + 1] = (byte) (i >> 16); b[at] = (byte) (i >> 24); }
            case S24IN32LE -> little(b, at, whole(v) >> 8);
            default -> little(b, at, Integer.reverseBytes(whole(v) >> 8));
        }
    }

    /** The bytes of silence are not zero in every format. */
    byte silence() { return format == U8 ? (byte) 0x80 : format == ALAW ? (byte) 0xd5 : format == ULAW ? (byte) 0xff : 0; }

    private static int whole(float v) { return (int) Math.min(Integer.MAX_VALUE, Math.round(v * 2147483648.0)); }
    private static int little(byte[] b, int at) { return b[at] & 255 | (b[at + 1] & 255) << 8 | (b[at + 2] & 255) << 16 | b[at + 3] << 24; }
    private static int big(byte[] b, int at) { return Integer.reverseBytes(little(b, at)); }
    private static void little(byte[] b, int at, int v) { b[at] = (byte) v; b[at + 1] = (byte) (v >> 8); b[at + 2] = (byte) (v >> 16); b[at + 3] = (byte) (v >> 24); }

    // The two formats of telephone lines (ITU-T G.711): a sign, a power of two and four more bits.
    private static int alaw(byte b) {
        int v = b ^ 0x55, e = v >> 4 & 7, m = v & 15, x = e == 0 ? m * 16 + 8 : (m * 16 + 264) << e - 1;
        return (v & 0x80) != 0 ? x : -x;
    }

    private static int ulaw(byte b) {
        int v = ~b, x = ((v & 15) * 8 + 132 << (v >> 4 & 7)) - 132;
        return (v & 0x80) != 0 ? -x : x;
    }

    private static byte toAlaw(int s) {
        int sign = s >= 0 ? 0x80 : 0, a = Math.min(32767, Math.abs(s)), e = a < 256 ? 0 : 24 - Integer.numberOfLeadingZeros(a);
        return (byte) ((sign | e << 4 | (e == 0 ? a >> 4 : a >> e + 3) & 15) ^ 0x55);
    }

    private static byte toUlaw(int s) {
        int sign = s < 0 ? 0x80 : 0, a = Math.min(32635, Math.abs(s)) + 132, e = 24 - Integer.numberOfLeadingZeros(a);
        return (byte) ~(sign | e << 4 | a >> e + 3 & 15);
    }
}
