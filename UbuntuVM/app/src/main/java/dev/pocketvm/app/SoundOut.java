package dev.pocketvm.app;

import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * One program's sound on its way to the phone. The bytes wait in a queue that follows PulseAudio's rules, and a thread hands them to an AudioTrack.
 * Android mixes all tracks, converts their rates and sends them to the speaker, the headphones or Bluetooth.
 * The track exists only while something plays and a few seconds longer, so that a silent program costs nothing.
 */
final class SoundOut implements Runnable {
    /** What the program wants to know. Called while this object is locked, so nothing in here may wait. */
    interface Listener {
        /** There is room for this many more bytes. */
        default void wants(int bytes) { }
        /** Everything was played and nothing new came. at: how far it got. */
        default void dry(long at) { }
        default void started() { }
        /** More came than fits. */
        default void lost() { }
        /** Everything that came before {@link #drain} was heard. */
        default void drained(int tag) { }
    }

    /** ms: how long an idle track is kept, how long a gap may be before what is left gets played out, and what is too long for a signal. */
    private static final int KEEP = 3000, SHORT = 100, LONG = 3000;
    private static final long LEAST = 40_000, MOST = 250_000;   // us of sound in Android's hands
    static final AudioAttributes MEDIA = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();

    final Pcm pcm;
    /** Its number in PulseAudio. */
    int index = -1;
    private final Listener to;
    /** How much may wait in total, how much should wait, how much must be there to start, and the least worth asking for. In bytes. */
    int most, wanted, begin, least;
    /** How much of the delay is Android's part, in us. */
    long delay;

    private byte[] ring = new byte[1 << 15];
    private long read, write, oldest;   // positions in bytes since the start; what was read stays in the ring until it is overwritten
    private long missing;               // bytes that the program was not yet asked for
    private boolean corked, held, lasts, filling, dry = true, flush, over;
    private int drain = -1;

    private AudioTrack track;
    private final AudioTimestamp stamp = new AudioTimestamp();
    private boolean playing, asFloat;
    private long written, heard;        // frames given to this track, and how many of them were heard when it was last asked
    private long resumed, ends;         // when it began to play (ns), and when it has played out after stop() (ms), or 0
    private long retry, dryFrom, wetFrom;
    private int glitches;

    private float gain = 1;             // for the whole track, by Android
    private float[] mix;                // for each channel, by this app; null when the bytes can go as they are
    private ByteBuffer out;

    SoundOut(Pcm pcm, boolean corked, Listener to) { this.pcm = pcm; this.corked = corked; this.to = to; volume(null, false); }

    void start() { new Thread(this, "sound-out").start(); }

    /** Agrees on the sizes as PulseAudio does. -1: no wish. adjust: the wanted size includes Android's part. early: ask for small amounts in time. */
    synchronized void sizes(int most, int wanted, int begin, int least, boolean adjust, boolean early) {
        int f = pcm.frame(), before = this.wanted;
        most = most == -1 ? 4 << 20 : most < 0 || most > 16 << 20 ? 16 << 20 : Math.max(most, f);
        if (wanted < 0) wanted = (int) pcm.bytes(2_000_000);
        wanted = Math.min(Math.max(wanted, f), most);
        if (least < 0) least = (int) Math.min(pcm.bytes(20_000), wanted / 4 / f * f);
        least = Math.max(least, f);
        wanted = Math.max(wanted, least + f);
        long all = pcm.micros(wanted), step = pcm.micros(least), room = Math.max(0, all - 2 * step);
        delay = Math.max(LEAST, Math.min(MOST, early ? step : adjust ? room / 2 : room));
        if (adjust && !early && all >= delay) all -= delay;
        all = Math.max(all, 2 * step);
        if (pcm.bytes(all) != pcm.bytes(pcm.micros(wanted))) wanted = (int) pcm.bytes(all);
        if (wanted <= least) wanted = 2 * least + f;
        int top = wanted + f - least;
        this.most = Math.max(most, wanted);
        this.wanted = wanted;
        this.least = least;
        this.begin = begin < 0 || begin > top ? top : begin;
        missing += wanted - before;
        if (before == 0) filling = this.begin > 0;
        else ask();
        if (track != null && ends == 0) track.setBufferSizeInFrames(frames());
    }

    /** What the program should send at once. */
    synchronized int first() { int n = (int) missing; missing = 0; return n; }

    /** New bytes. from: 0 they follow the last ones by this distance, 1 they belong to this position, 2 they are this far ahead of what is played now. */
    synchronized void data(long distance, int from, byte[] b, int at, int n) {
        long pos = from == 1 ? distance : (from == 2 ? read : write) + distance;
        if (from == 1 || from == 2) missing -= pos - write;
        if (pos + n - read > most) to.lost();
        else {
            fit((int) (pos + n - read));
            for (long p = Math.max(write, read); p < pos; p++) ring[(int) p & ring.length - 1] = pcm.silence();
            int late = (int) Math.max(0, Math.min(n, read - pos));   // came after its time was over
            for (int i = late; i < n; ) {
                int p = (int) (pos + i) & ring.length - 1, k = Math.min(n - i, ring.length - p);
                System.arraycopy(b, at + i, ring, p, k);
                i += k;
            }
            write = pos + n;
            oldest = Math.max(oldest, write - ring.length);
        }
        ask();
        notify();
    }

    /** Makes the ring big enough, with some room for what a pause may bring back. */
    private void fit(int waiting) {
        long need = waiting + pcm.bytes(MOST + LEAST);
        if (need <= ring.length) return;
        byte[] bigger = new byte[Integer.highestOneBit((int) need) << 1];
        for (long p = oldest; p < write; ) {
            int a = (int) p & ring.length - 1, z = (int) p & bigger.length - 1, k = (int) Math.min(write - p, Math.min(ring.length - a, bigger.length - z));
            System.arraycopy(ring, a, bigger, z, k);
            p += k;
        }
        ring = bigger;
    }

    private void ask() {
        if (missing <= 0 || missing < least && !filling) return;
        int n = (int) missing;
        missing = 0;
        to.wants(n);
    }

    synchronized void cork(boolean on) {
        if (corked == on) return;
        corked = on;
        if (on) dry = true; else if (drain < 0) filling = begin > 0;
        if (held && !on) Sound.lasting(this, true);   // the user wants to hear it now
        ask();
        notify();
    }

    boolean corked() { return corked; }

    /** The phone needs the speaker for something else, such as a call. The program does not notice more than that time stands still. */
    synchronized void hold(boolean on) { held = on; notify(); }

    synchronized void flush() {
        flush = true;
        missing += Math.max(0, write - read);   // it may be asked for again
        write = read;
        filling = begin > 0;
        ask();
        notify();
    }

    /** Starts even if less came than agreed. */
    synchronized void trigger() { if (write > read) filling = false; notify(); }

    synchronized void refill() { filling = begin > 0; ask(); notify(); }

    synchronized void drain(int tag) { if (drain >= 0) to.drained(drain); drain = tag; notify(); }

    synchronized void close() { over = true; notify(); }

    /** volume: one number per channel in PulseAudio's scale, where 65536 is the full volume. null: full. */
    synchronized void volume(int[] volume, boolean muted) {
        float[] g = new float[pcm.channels()];
        boolean same = true;
        for (int i = 0; i < g.length; i++) {
            g[i] = volume == null ? 1 : (float) Math.pow((volume[volume.length == g.length ? i : 0] & 0xffffffffL) / 65536.0, 3);
            same &= g[i] == g[0];
        }
        boolean simple = same && g[0] <= 1;
        gain = muted ? 0 : simple ? g[0] : 1;
        if (simple && pcm.plain() && (pcm.format() == Pcm.S16LE || pcm.format() == Pcm.F32LE)) mix = null;
        else {
            int outs = pcm.plain() ? pcm.channels() : 2;
            float[] m = pcm.plain() ? outs == 1 ? new float[]{1} : new float[]{1, 0, 0, 1} : pcm.stereo();
            if (!simple) for (int i = 0; i < m.length; i++) m[i] *= g[i / outs];
            mix = m;
        }
        if (track != null) track.setVolume(gain);
    }

    /** For the program's clock: us of sound in Android's hands, how far it wrote, how far it was read, bytes since it fell silent or since it began, and whether it plays. */
    synchronized long[] timing() {
        boolean on = !dry && !corked && !held;
        long waits = track == null ? 0 : (written - heard()) * 1_000_000 / pcm.rate();
        return new long[]{waits, write, read, on ? 0 : dryFrom == 0 ? 0 : pcm.bytes((SystemClock.uptimeMillis() - dryFrom) * 1000), on ? read - wetFrom : 0, on ? 1 : 0};
    }

    @Override public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        byte[] b = new byte[Math.max(1, pcm.rate() / (delay < 100_000 ? 100 : 50)) * pcm.frame()];
        try {
            for (int n; (n = next(b)) > 0; ) if (!play(b, n)) Thread.sleep(pcm.micros(n) / 1000);   // without a track the time has to pass all the same
        } catch (InterruptedException e) { /* over */ }
        synchronized (this) { giveBack(false); }
    }

    /** Waits until there is something to play, and fetches it. 0: the program is gone. */
    private synchronized int next(byte[] b) throws InterruptedException {
        long idle = 0, quiet = 0;   // since when there was nothing to do, and since when silence is played because the program wants the time to go on
        while (!over) {
            long now = SystemClock.uptimeMillis();
            if (flush) {
                flush = false;
                oldest = read;
                if (track != null) { track.pause(); track.flush(); written = heard = ends = 0; playing = false; }
            }
            if (corked || held) {
                if (playing && ends == 0) { heard(); track.pause(); playing = false; }
                if (idle == 0) idle = now;
                rest(idle + KEEP - now);
                continue;
            }
            int have = (int) Math.min(b.length, (write - read) / pcm.frame() * pcm.frame());
            if (filling && have > 0 && (write - read >= begin || drain >= 0)) filling = false;
            boolean silence = have <= 0 && begin == 0 && drain < 0;
            if (silence && quiet == 0) quiet = now;
            if (have > 0 && !filling || silence && now - quiet < 2 * KEEP) {
                if (ends > now) { wait(ends - now); continue; }   // what came before has to be heard first
                ready(now);
                if (have > 0) {
                    int p = (int) read & ring.length - 1, k = Math.min(have, ring.length - p);
                    System.arraycopy(ring, p, b, 0, k);
                    System.arraycopy(ring, 0, b, k, have - k);
                    if (dry) { dry = false; wetFrom = read; to.started(); }
                    quiet = 0;
                    if (!lasts && read - wetFrom > pcm.bytes(LONG * 1000L)) { lasts = true; Sound.lasting(this, true); }
                } else {
                    Arrays.fill(b, 0, have = b.length, pcm.silence());
                    if (!dry) { dry = true; dryFrom = now; to.dry(read); }
                }
                read += have;
                missing += have;
                written += have / pcm.frame();
                ask();
                return have;
            }
            if (idle == 0) idle = now;
            if (track != null && playing && ends == 0) {
                long left = (written - heard()) * 1000 / pcm.rate();
                if (drain < 0 && left > 0 && now - idle < SHORT && !silence) { wait(Math.max(1, Math.min(left, idle + SHORT - now))); continue; }
                track.stop();   // it plays the rest, even if that is too short for a normal start
                ends = now + left + 1;
            }
            if (ends > now) { wait(ends - now); continue; }
            if (drain >= 0) { int tag = drain; drain = -1; dry = true; dryFrom = now; filling = begin > 0; to.drained(tag); ask(); continue; }
            if (!dry) { dry = true; dryFrom = now; filling = begin > 0; to.dry(read); ask(); continue; }
            if (silence) {   // the time goes on, but one look per second is enough
                if (track != null) giveBack(false);
                wait(1000);
                long gone = pcm.bytes((SystemClock.uptimeMillis() - now) * 1000);
                read += gone;
                missing += gone;
                ask();
            } else rest(idle + KEEP - now);
        }
        return 0;
    }

    /** Nothing to do for so many ms. Then the track is given back, and only a new event ends the wait. */
    private void rest(long ms) throws InterruptedException {
        if (track == null) wait(); else if (ms > 0) wait(ms); else giveBack(true);
    }

    /** keep: what the track did not play yet is played by the next one. */
    private void giveBack(boolean keep) {
        if (lasts && (over || !held)) { lasts = false; Sound.lasting(this, false); }
        if (track == null) return;
        if (keep && ends == 0) {
            long back = Math.min(read - oldest, (written - heard()) * pcm.frame());
            read -= back;
            missing -= back;
        }
        track.release();
        track = null;
        playing = false;
        written = heard = ends = 0;
        VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, false);
    }

    private int frames() { return (int) (delay * pcm.rate() / 1_000_000); }

    /** Makes sure that a track plays. If Android has none to give, the program still goes on, without sound. */
    private void ready(long now) {
        if (ends != 0) { track.flush(); written = heard = ends = 0; playing = false; }
        if (track == null && now >= retry) {
            int rate = pcm.rate(), mask = pcm.plain() && pcm.channels() == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            asFloat = pcm.format() > Pcm.S16BE;
            int frame = (asFloat ? 4 : 2) * (mask == AudioFormat.CHANNEL_OUT_MONO ? 1 : 2);
            try {
                AudioFormat format = new AudioFormat.Builder().setEncoding(asFloat ? AudioFormat.ENCODING_PCM_FLOAT : AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build();
                boolean quick = delay < 60_000;
                track = new AudioTrack.Builder().setAudioAttributes(MEDIA).setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(quick ? AudioTrack.PERFORMANCE_MODE_LOW_LATENCY : AudioTrack.PERFORMANCE_MODE_NONE)
                        .setBufferSizeInBytes(Math.max(AudioTrack.getMinBufferSize(rate, mask, format.getEncoding()), 2 * frames() * frame)).build();
                track.setBufferSizeInFrames(frames());
                track.setVolume(gain);
                written = heard = 0;
                glitches = 0;
                VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, true);
            } catch (UnsupportedOperationException | IllegalArgumentException e) {
                Log.w("SoundOut", "no track for " + rate + " Hz", e);
                track = null;
                retry = now + 1000;
            }
        }
        if (track != null && !playing) { track.play(); playing = true; resumed = System.nanoTime(); }
    }

    /** How many frames of this track were heard by now. Android says so once it knows; before that, what it fetched and a usual delay have to do. */
    private long heard() {
        if (ends != 0) return written - Math.max(0, ends - SystemClock.uptimeMillis()) * pcm.rate() / 1000;
        if (!playing) return heard;
        long h, now = System.nanoTime();
        // Both counters may start again from zero after 2^32 frames.
        if (track.getTimestamp(stamp) && stamp.nanoTime > resumed) h = written - (written - stamp.framePosition & 0xffffffffL) + (now - stamp.nanoTime) * pcm.rate() / 1_000_000_000;
        else h = written - (written - track.getPlaybackHeadPosition() & 0xffffffffL) - pcm.rate() / 25;
        return heard = Math.max(heard, Math.min(written, h));
    }

    /** Hands the bytes to Android, which takes them as soon as there is room. */
    private boolean play(byte[] b, int n) {
        AudioTrack t;
        ByteBuffer o;
        synchronized (this) {
            if ((t = track) == null) return false;
            int frames = n / pcm.frame(), outs = mix == null || pcm.plain() ? pcm.channels() : 2, size = asFloat ? 4 : 2, all = frames * outs * size;
            if (out == null || out.capacity() < all) out = ByteBuffer.allocateDirect(all).order(ByteOrder.LITTLE_ENDIAN);
            o = out;
            o.clear();
            if (mix == null) o.put(b, 0, n);
            else for (int f = 0, sample = pcm.frame() / pcm.channels(); f < frames; f++) for (int c = 0; c < outs; c++) {
                float v = 0;
                for (int i = 0; i < pcm.channels(); i++) { float m = mix[i * outs + c]; if (m != 0) v += m * pcm.get(b, f * pcm.frame() + i * sample); }
                if (asFloat) o.putFloat(v); else o.putShort((short) Math.max(-32768, Math.min(32767, Math.round(v * 32768))));
            }
            o.flip();
            if (SoundMix.wanted()) SoundMix.add(this, index, o, asFloat, outs, pcm.rate(), gain);
        }
        while (o.hasRemaining()) {
            int r = t.write(o, o.remaining(), AudioTrack.WRITE_BLOCKING);
            if (r > 0) continue;
            synchronized (this) { giveBack(false); }   // Android's sound system started again; the next bytes get a new track
            return false;
        }
        synchronized (this) {
            int g = t.getUnderrunCount();
            // The phone was too busy to keep up although there was enough to play, so it gets a larger share of the delay.
            if (g > glitches && !dry && write > read) t.setBufferSizeInFrames(t.getBufferSizeInFrames() + pcm.rate() / 50);
            glitches = g;
        }
        return true;
    }
}
