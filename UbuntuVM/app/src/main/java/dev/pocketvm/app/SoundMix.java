package dev.pocketvm.app;

import android.os.Process;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What all programs play together, for a program that records it or shows its level. Android mixes the sound itself and does not give it back,
 * so it is mixed here a second time, but only while somebody listens. The microphone has no part in this.
 */
final class SoundMix implements Runnable {
    private static final class Voice { long at; double part; float left, right; }

    private static final List<SoundMix> ALL = new CopyOnWriteArrayList<>();
    private static final int METER = 8000;   // Hz. Enough to find the loudest moment

    private final Pcm pcm;
    private final boolean levels;
    private final int only, rate, step;   // which stream or -1 for all of them, frames per second in here, and how many of them are handled at once
    private final int out;                // how many frames the program gets from them
    private final SoundIn.Listener to;
    private final float[] sum;
    private final Map<Object, Voice> voices = new IdentityHashMap<>();
    private long head;                    // the next frame that goes out
    private boolean corked, over;
    volatile float gain = 1;

    /** levels: pcm.rate() times per second only the loudest value is wanted. */
    SoundMix(Pcm pcm, boolean levels, int only, boolean corked, SoundIn.Listener to) {
        this.pcm = pcm; this.levels = levels; this.only = only; this.corked = corked; this.to = to;
        rate = levels ? METER : pcm.rate();
        // Some meters want 144 values per second, and drawing every one of them would keep the processor busy. They get 25 different ones.
        out = levels ? Math.max(1, pcm.rate() / 25) : rate / 50;
        step = levels ? Math.max(1, (int) ((long) METER * out / pcm.rate())) : out;
        sum = new float[2 * Math.max(rate, 4 * step)];
    }

    void start() { ALL.add(this); new Thread(this, "sound-mix").start(); }

    synchronized void cork(boolean on) { corked = on; notify(); }

    synchronized void close() { over = true; notify(); }

    static boolean wanted() { return !ALL.isEmpty(); }

    /** The next piece of a stream, as Android gets it. index: the stream's number in PulseAudio. */
    static void add(Object stream, int index, ByteBuffer b, boolean floats, int channels, int rate, float gain) {
        for (SoundMix m : ALL) if (m.only < 0 || m.only == index) m.add(stream, b, floats, channels, rate, gain);
    }

    private synchronized void add(Object stream, ByteBuffer b, boolean floats, int channels, int from, float gain) {
        if (corked) return;
        int size = floats ? 4 : 2, frames = b.remaining() / size / channels, length = sum.length / 2;
        Voice v = voices.computeIfAbsent(stream, s -> new Voice());
        if (v.at < head || v.at > head + length / 2) { v.at = head + 2L * step; v.part = 0; }   // it is new, or it paused
        // The rates differ, so most values lie between two frames. Frame -1 is the last one of the piece before.
        for (double each = (double) from / rate; v.part < frames - 1; v.part += each) {
            int i = (int) Math.floor(v.part), at = (int) (v.at++ % length) * 2;
            float f = (float) (v.part - i), l = i < 0 ? v.left : get(b, floats, i * channels), r = i < 0 ? v.right : get(b, floats, i * channels + channels - 1);
            if (f > 0) { l += f * (get(b, floats, (i + 1) * channels) - l); r += f * (get(b, floats, (i + 1) * channels + channels - 1) - r); }
            if (v.at > head + length) return;
            sum[at] += l * gain;
            sum[at + 1] += r * gain;
        }
        v.part -= frames;
        v.left = get(b, floats, (frames - 1) * channels);
        v.right = get(b, floats, (frames - 1) * channels + channels - 1);
    }

    private static float get(ByteBuffer b, boolean floats, int i) { return floats ? b.getFloat(4 * i) : b.getShort(2 * i) / 32768f; }

    @Override public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        int size = pcm.frame() / pcm.channels();
        byte[] b = new byte[out * pcm.frame()];
        float[] piece = new float[2 * step];
        try {
            float before = 0;
            for (long start = 0, n = 0; ; ) {
                synchronized (this) {
                    while (corked && !over) { wait(); start = 0; }
                    if (over) break;
                    if (start == 0) { start = System.nanoTime(); n = 0; }
                    int at = (int) (head % (sum.length / 2)) * 2, k = Math.min(piece.length, sum.length - at);
                    System.arraycopy(sum, at, piece, 0, k);
                    System.arraycopy(sum, 0, piece, k, piece.length - k);
                    Arrays.fill(sum, at, at + k, 0);
                    Arrays.fill(sum, 0, piece.length - k, 0);
                    head += step;
                    voices.values().removeIf(v -> v.at < head - rate);
                }
                if (levels) {
                    float most = 0;
                    for (float v : piece) most = Math.max(most, Math.abs(v));
                    for (int p = 0; p < b.length; p += size) pcm.put(b, p, most * gain);
                    if (most > 0 || before > 0) to.heard(b, b.length);   // a meter that rests costs nothing
                    before = most;
                } else {
                    for (int f = 0, p = 0; f < out; f++) for (int c = 0; c < pcm.channels(); c++, p += size)
                        pcm.put(b, p, gain * (pcm.channels() == 1 ? (piece[2 * f] + piece[2 * f + 1]) / 2 : c < 2 ? piece[2 * f + c] : 0));
                    to.heard(b, b.length);
                }
                long wait = start + ++n * step * 1_000_000_000L / rate - System.nanoTime();
                if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
            }
        } catch (InterruptedException e) { /* over */ }
        ALL.remove(this);
    }
}
