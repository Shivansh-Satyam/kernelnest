package dev.pocketvm.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.AudioRecordingMonitor;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.system.ErrnoException;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** The phone's side of sound: its volume, the permission for its microphone, and the command vm-sound, which works without {@link Pulse}. */
final class Sound {
    private static final int MUSIC = AudioManager.STREAM_MUSIC, FULL = 65536;
    /** The volume as Linux knows it, and the phone's step for it. Phones only have some 15 steps, so the exact wish has to be remembered. */
    private static int asked, step = -1;
    private static boolean silent;
    private static long set;   // when Linux changed something. The phone needs a moment to follow
    private static BroadcastReceiver watcher;
    private static long told;

    private static final String ALSA = "# Made by the KernelNest app. It keeps this file up to date as long as this line stays.\n"
            + "# ALSA programs play and record with the phone.\n"
            + "pcm_type.vm { lib \"/usr/local/lib/vm-alsa.so\" }\n"
            + "ctl_type.vm { lib \"/usr/local/lib/vm-alsa.so\" }\n"
            + "pcm.!default { type plug slave.pcm { type vm } hint { show on description \"Phone\" } }\n"
            + "ctl.!default { type vm }\n";
    /** Programs in a session find the server through PULSE_SERVER. Those of another user, or started with sudo, find it here. */
    private static final String PULSE = "# Made by the KernelNest app.\ndefault-server = unix:/run/vm/pulse\nautospawn = no\nenable-shm = no\n";

    private Sound() {}

    /** Shows the programs of a machine the way to the phone's speaker and microphone. */
    static void attach(Context c, File root) throws IOException, ErrnoException {
        Devices.copy(c, "vm-alsa.so", new File(root, "usr/local/lib/vm-alsa.so"));
        keep(new File(root, "etc/asound.conf"), ALSA);
        keep(new File(root, "etc/pulse/client.conf.d/virtual-machine.conf"), PULSE);
    }

    /** Writes the file unless the user has made it his own. */
    private static void keep(File f, String text) throws IOException {
        String now = f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : null;
        // Machines made before the app was renamed have the old name in the first line.
        if (text.equals(now) || now != null && !now.startsWith("# Made by the KernelNest app.") && !now.startsWith("# Made by the Virtual Machine app.")) return;
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static AudioManager manager(Context c) { return c.getSystemService(AudioManager.class); }

    /** How many steps the phone's volume has, silence included. */
    static int steps(Context c) { return manager(c).getStreamMaxVolume(MUSIC) + 1; }

    /** The phone's media volume as Linux counts it: 65536 is the loudest. */
    static synchronized int volume(Context c) {
        int now = manager(c).getStreamVolume(MUSIC);
        if (step < 0 || now != step && !muted(c) && settled()) { step = now; asked = now * FULL / (steps(c) - 1); }
        return asked;
    }

    private static boolean settled() { return SystemClock.elapsedRealtime() - set > 300; }

    static synchronized void volume(Context c, int v) {
        asked = Math.max(0, Math.min(FULL, v));
        step = asked == 0 ? 0 : Math.max(1, Math.round(asked * (steps(c) - 1f) / FULL));
        silent = muted(c);
        set = SystemClock.elapsedRealtime();
        try { manager(c).setStreamVolume(MUSIC, step, 0); } catch (SecurityException e) { /* the phone is set to be quiet */ }
    }

    static synchronized boolean muted(Context c) { return settled() ? manager(c).isStreamMute(MUSIC) : silent; }

    static synchronized void mute(Context c, boolean on) {
        volume(c);
        silent = on;
        set = SystemClock.elapsedRealtime();
        try { manager(c).adjustStreamVolume(MUSIC, on ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0); } catch (SecurityException e) { /* the same */ }
    }

    /** Tells the programs when the user turns the phone's volume, but only while one of them wants to know. */
    static synchronized void watch(Context c) {
        boolean wanted = Pulse.watched();
        if (wanted == (watcher != null)) return;
        if (!wanted) { c.unregisterReceiver(watcher); watcher = null; return; }
        watcher = new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) { if (i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", MUSIC) == MUSIC) Pulse.volumeChanged(); }
        };
        IntentFilter f = new IntentFilter("android.media.VOLUME_CHANGED_ACTION");
        f.addAction("android.media.STREAM_MUTE_CHANGED_ACTION");
        if (Build.VERSION.SDK_INT < 33) c.registerReceiver(watcher, f); else c.registerReceiver(watcher, f, Context.RECEIVER_NOT_EXPORTED);
    }

    /** Whether Linux may use the microphone. Asks the user if that is not settled yet, and tells why not. */
    static boolean mayListen(Context c) {
        Bridge.Part p = Bridge.PARTS.get("microphone");
        try {
            String why;
            if (!p.on(c)) why = "The microphone is switched off for Linux. Settings > Permissions turns it on.";
            else if (Bridge.allowed(c, "the " + p.name(), p.permissions())) return true;
            else why = "Android does not let the app use the microphone. Allow it in the app, under Settings > Permissions.";
            if (!tell()) return false;
            if (VmService.visible()) VmService.toast(why); else if (!p.on(c)) Bridge.notice(c, "Linux wants to use the microphone", why);
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return false;
    }

    /** Whether it is time to tell the user something about the microphone. Some programs try again and again. */
    private static synchronized boolean tell() {
        long now = SystemClock.elapsedRealtime();
        if (told != 0 && now - told < 10_000) return false;
        told = now;
        return true;
    }

    /** Android can give silence instead of an error, for example when the recording began in the background. The user has to know. */
    private static final AudioManager.AudioRecordingCallback SILENCE = new AudioManager.AudioRecordingCallback() {
        @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> all) {
            if (all.stream().noneMatch(AudioRecordingConfiguration::isClientSilenced) || !tell()) return;
            Bridge.notice(Pulse.app, "Linux hears only silence", "Android blocks the microphone. Open the app, and see if microphone access is on in Android's quick settings.");
        }
    };

    static void silence(AudioRecordingMonitor of, boolean watch) {
        if (watch) of.registerAudioRecordingCallback(MAIN::post, SILENCE); else of.unregisterAudioRecordingCallback(SILENCE);
    }

    // ---- Living with the phone's other sounds. Everything here happens on the main thread, so that nobody has to wait for anybody ----

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AudioFocusRequest FOCUS = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(SoundOut.MEDIA)
            .setAcceptsDelayedFocusGain(true).setOnAudioFocusChangeListener(Sound::focus, MAIN).build();
    private static final Set<SoundOut> LASTING = new HashSet<>();
    /** One of Android's AUDIOFOCUS numbers: whether the sound of the phone is ours, until when we have to wait, or that nobody cares. */
    private static int focus = AudioManager.AUDIOFOCUS_NONE;

    /** A stream plays for longer than a signal, or no longer. Then the music of other apps pauses, and Linux waits while the phone rings or a call goes on. */
    static void lasting(SoundOut o, boolean on) {
        MAIN.post(() -> {
            if (on) LASTING.add(o); else LASTING.remove(o);
            AudioManager m = manager(Pulse.app);
            if (LASTING.isEmpty()) { m.abandonAudioFocusRequest(FOCUS); focus = AudioManager.AUDIOFOCUS_NONE; }
            else if (on && focus != AudioManager.AUDIOFOCUS_GAIN) focus(switch (m.requestAudioFocus(FOCUS)) {
                case AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> AudioManager.AUDIOFOCUS_GAIN;
                case AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> AudioManager.AUDIOFOCUS_LOSS_TRANSIENT;
                default -> AudioManager.AUDIOFOCUS_NONE;   // some phones do not want it now, and it plays all the same
            });
        });
    }

    private static void focus(int now) {
        if (now == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) return;   // Android turns us down by itself
        focus = now;
        LASTING.forEach(o -> o.hold(now == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT));
        if (now == AudioManager.AUDIOFOCUS_LOSS) Pulse.pause();   // the user has started something else
    }

    // ---- vm-sound. The script of that name checks the words, and explains them ----

    static int run(Bridge.Call c) throws Exception {
        return switch (c.arg(0, "")) {
            case "listen" -> c.may("microphone") ? 0 : 1;
            case "play" -> play(c);
            case "record" -> record(c, Integer.parseInt(c.arg(1, "0")), c.arg(2, "wav"));
            case "volume" -> volume(c, c.arg(1, ""));
            case "speak" -> speak(c, c.arg(1, ""), c.arg(2, "-"));
            default -> { c.error("Type vm-sound to see what it can do."); yield 64; }
        };
    }

    private static int volume(Bridge.Call c, String to) throws IOException {
        if (to.equals("mute") || to.equals("unmute")) mute(c.app, to.equals("mute"));
        else if (!to.isEmpty()) {
            int by = Integer.parseInt(to.replaceAll("[^0-9]", "")) * FULL / 100;
            volume(c.app, to.startsWith("+") ? volume(c.app) + by : to.startsWith("-") ? volume(c.app) - by : by);
        }
        c.print(Math.round(volume(c.app) * 100f / FULL) + "%" + (muted(c.app) ? " (muted)" : ""));
        return 0;
    }

    private static int play(Bridge.Call c) throws Exception {
        ParcelFileDescriptor file = c.file(0);
        PushbackInputStream in = new PushbackInputStream(new BufferedInputStream(file != null ? new FileInputStream(file.getFileDescriptor()) : c.input(), 1 << 16), 12);
        try (ParcelFileDescriptor closes = file) {
            byte[] h = new byte[12];
            int n = fill(in, h, 12);
            if (n == 0) return c.fail("There is nothing to play.");
            String start = new String(h, 0, n, StandardCharsets.ISO_8859_1);
            if (n == 12 && start.startsWith("RIFF") && start.endsWith("WAVE")) {
                Wav w = Wav.read(in);
                if (w != null) return play(c, w, in);
                if (file == null) return c.fail("The phone cannot play this kind of WAV file from a pipe.");
            }
            if (file != null) return play(c, file);
            in.unread(h, 0, n);
            File copy = File.createTempFile("sound", null, c.app.getCacheDir());   // Android's player has to jump around in the file
            try {
                Files.copy(in, copy.toPath(), StandardCopyOption.REPLACE_EXISTING);
                if (c.gone(0)) return 1;
                try (ParcelFileDescriptor f = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)) { return play(c, f); }
            } finally { copy.delete(); }
        }
    }

    /** Samples go out as they come, so that a pipe is heard at once. */
    private static int play(Bridge.Call c, Wav w, InputStream in) throws IOException, InterruptedException {
        long[] room = {0};
        CountDownLatch done = new CountDownLatch(1);
        SoundOut out = new SoundOut(w.pcm, false, new SoundOut.Listener() {
            @Override public void wants(int bytes) { synchronized (room) { room[0] += bytes; room.notify(); } }
            @Override public void drained(int tag) { done.countDown(); }
        });
        out.sizes(-1, (int) w.pcm.bytes(500_000), (int) w.pcm.bytes(100_000), -1, false, false);
        room[0] = out.first();
        out.start();
        try {
            byte[] b = new byte[(int) w.pcm.bytes(50_000)];
            for (long left = w.bytes; left > 0; ) {
                int n = fill(in, b, (int) Math.min(left, b.length)) / w.pcm.frame() * w.pcm.frame();
                if (n == 0) break;
                synchronized (room) { while (room[0] < n && !c.gone(0)) room.wait(500); room[0] -= n; }
                if (c.gone(0)) return 1;
                out.data(0, 0, b, 0, n);
                left -= n;
            }
            out.drain(0);
            while (!done.await(200, TimeUnit.MILLISECONDS)) if (c.gone(0)) return 1;
            return 0;
        } finally { out.close(); }
    }

    private static int play(Bridge.Call c, ParcelFileDescriptor f) throws IOException, InterruptedException {
        MediaPlayer p = new MediaPlayer();
        CountDownLatch done = new CountDownLatch(1);
        boolean[] bad = {false};
        VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, true);
        try {
            p.setAudioAttributes(SoundOut.MEDIA);
            p.setOnCompletionListener(x -> done.countDown());
            p.setOnErrorListener((x, what, more) -> { bad[0] = true; done.countDown(); return true; });
            p.setDataSource(f.getFileDescriptor());
            p.prepare();
            p.start();
            while (!done.await(200, TimeUnit.MILLISECONDS)) if (c.gone(0)) return 1;
        } catch (IOException | RuntimeException e) { bad[0] = true; }
        finally { p.release(); VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, false); }
        return bad[0] ? c.fail("The phone cannot play this file. It knows WAV, MP3, M4A, AAC, OGG, Opus, FLAC and MIDI.") : 0;
    }

    private static int record(Bridge.Call c, int seconds, String kind) throws Exception {
        if (!c.may("microphone")) return 1;
        ParcelFileDescriptor file = c.file(1);
        if (kind.equals("wav")) return record(c, seconds, file);
        File copy = null;
        if (file == null) {   // Android's recorder has to go back to the start of the file in the end
            copy = File.createTempFile("sound", null, c.app.getCacheDir());
            file = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_WRITE);
        }
        boolean ogg = kind.equals("ogg"), gone = false;
        MediaRecorder r = Build.VERSION.SDK_INT < 31 ? new MediaRecorder() : new MediaRecorder(c.app);
        VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, true);
        try (ParcelFileDescriptor f = file) {
            CountDownLatch bad = new CountDownLatch(1);
            r.setAudioSource(MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(ogg ? MediaRecorder.OutputFormat.OGG : MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(ogg ? MediaRecorder.AudioEncoder.OPUS : MediaRecorder.AudioEncoder.AAC);
            r.setAudioSamplingRate(48000);
            r.setAudioEncodingBitRate(ogg ? 64_000 : 128_000);
            r.setOutputFile(f.getFileDescriptor());
            r.setOnErrorListener((x, what, more) -> bad.countDown());
            r.prepare();
            silence(r, true);
            r.start();
            for (long end = SystemClock.elapsedRealtime() + seconds * 1000L, left; bad.getCount() > 0 && Bridge.PARTS.get("microphone").on(c.app); ) {
                left = seconds == 0 ? 500 : Math.min(500, end - SystemClock.elapsedRealtime());
                if (left <= 0 || (gone = c.gone((int) left))) break;
            }
            r.stop();
            if (copy != null && !gone) try (InputStream in = new FileInputStream(copy)) { byte[] b = new byte[1 << 16]; for (int n; (n = in.read(b)) > 0; ) c.write(b, 0, n); }
            return 0;
        } catch (RuntimeException e) { return c.fail("The phone recorded nothing. Another app may be using the microphone."); }
        finally {
            r.release();
            VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, false);
            if (copy != null) copy.delete();
        }
    }

    /** Plain samples, which can go straight into a pipe. */
    private static int record(Bridge.Call c, int seconds, ParcelFileDescriptor file) throws Exception {
        Pcm pcm = Pcm.of(Pcm.S16LE, 1, 44100);
        long[] left = {seconds == 0 ? Long.MAX_VALUE : pcm.bytes(seconds * 1_000_000L)}, had = {0};
        CountDownLatch done = new CountDownLatch(1);
        try (FileOutputStream f = file == null ? null : new ParcelFileDescriptor.AutoCloseOutputStream(file)) {
            byte[] h = Wav.header(pcm, -1);
            if (f != null) f.write(h); else c.write(h, 0, h.length);
            SoundIn in = new SoundIn(c.app, pcm, false, false, new SoundIn.Listener() {
                @Override public void heard(byte[] b, int n) {
                    if (done.getCount() == 0) return;
                    n = (int) Math.min(n, left[0]);
                    try { if (f != null) f.write(b, 0, n); else c.write(b, 0, n); } catch (IOException e) { left[0] = n; }   // no more room, or nobody reads
                    had[0] += n;
                    if ((left[0] -= n) <= 0) done.countDown();
                }
                @Override public void ended() { done.countDown(); }
            });
            in.start();
            while (!done.await(200, TimeUnit.MILLISECONDS) && !c.gone(0)) { }
            done.countDown();
            in.close();
            if (f != null) { f.getChannel().position(0); f.write(Wav.header(pcm, had[0])); }
        }
        return had[0] > 0 && (seconds == 0 || left[0] <= 0) ? 0 : c.fail("The recording ended early. The microphone was switched off, or another app is using it.");
    }

    // InputStream has these three itself, but only since Android 13 and 14.
    /** Reads n bytes, fewer only at the end. */
    static int fill(InputStream in, byte[] b, int n) throws IOException {
        int have = 0;
        for (int r; have < n && (r = in.read(b, have, n - have)) > 0; ) have += r;
        return have;
    }

    static void skip(InputStream in, long n) throws IOException {
        byte[] b = new byte[4096];
        for (long left = n; left > 0; ) { int r = in.read(b, 0, (int) Math.min(left, b.length)); if (r < 0) throw new java.io.EOFException(); left -= r; }
    }

    private static String whole(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[4096];
        for (int r; (r = in.read(b)) > 0; ) all.write(b, 0, r);
        return new String(all.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int speak(Bridge.Call c, String language, String text) throws Exception {
        if (text.equals("-")) text = whole(c.input());
        if (text.isBlank()) return 0;
        BlockingQueue<Integer> events = new LinkedBlockingQueue<>();   // 0 when it is ready, and after every part
        TextToSpeech t = new TextToSpeech(c.app, events::add);
        try {
            Integer ready = events.poll(20, TimeUnit.SECONDS);
            if (ready == null || ready != TextToSpeech.SUCCESS) return c.fail("The phone has no voice yet. Android's settings offer one: search there for Text to speech.");
            if (!language.isEmpty() && t.setLanguage(Locale.forLanguageTag(language.replace('_', '-'))) < TextToSpeech.LANG_AVAILABLE)
                return c.fail("The phone has no voice for " + language + ". Android's settings can add it: search there for Text to speech.");
            t.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { }
                @Override public void onDone(String id) { events.add(0); }
                @Override public void onError(String id) { events.add(1); }
            });
            int parts = 0, most = TextToSpeech.getMaxSpeechInputLength() - 1;
            for (int at = 0, end; at < text.length(); at = end) {
                end = Math.min(text.length(), at + most);
                if (end < text.length()) end = Math.max(text.lastIndexOf('.', end), Math.max(text.lastIndexOf('\n', end), text.lastIndexOf(' ', end))) + 1;
                if (end <= at) end = at + most;
                t.speak(text.substring(at, end), TextToSpeech.QUEUE_ADD, null, "" + parts++);
            }
            while (parts > 0) {
                Integer e = events.poll(200, TimeUnit.MILLISECONDS);
                if (e == null) { if (c.gone(0)) return 1; continue; }
                if (e != 0) return c.fail("The phone could not say this.");
                parts--;
            }
            return 0;
        } finally { t.stop(); t.shutdown(); }
    }

    /** The start of a WAV file. bytes: how many of samples follow. */
    record Wav(Pcm pcm, long bytes) {
        /** Reads up to the first sample, from behind the word WAVE. Null when the samples are packed in a way that only Android's player knows. */
        static Wav read(InputStream from) throws IOException {
            DataInputStream in = new DataInputStream(from);
            Pcm pcm = null;
            while (true) {
                int name = in.readInt();
                long n = Integer.reverseBytes(in.readInt()) & 0xffffffffL;
                if (name == 0x64617461) return pcm == null ? null : new Wav(pcm, n == 0 || n > Integer.MAX_VALUE - 256 ? Long.MAX_VALUE : n);   // "data"; a pipe does not know its length
                if (name != 0x666d7420) { skip(in, n + (n & 1)); continue; }   // "fmt "
                ByteBuffer b = ByteBuffer.wrap(new byte[(int) Math.min(n, 64)]).order(ByteOrder.LITTLE_ENDIAN);
                in.readFully(b.array());
                skip(in, n + (n & 1) - b.capacity());
                int kind = b.getShort(0) & 0xffff, channels = b.getShort(2), rate = b.getInt(4), bits = b.getShort(14), mask = 0;
                if (kind == 0xfffe && b.capacity() >= 40) { mask = b.getInt(20); kind = b.getShort(24) & 0xffff; }
                int format = switch (kind << 8 | bits) { case 0x108 -> Pcm.U8; case 0x110 -> Pcm.S16LE; case 0x118 -> Pcm.S24LE; case 0x120 -> Pcm.S32LE; case 0x320 -> Pcm.F32LE; case 0x608 -> Pcm.ALAW; case 0x708 -> Pcm.ULAW; default -> -1; };
                if (format < 0 || channels < 1 || channels > 18 || rate < 4000 || rate > 192_000) return null;
                // Each bit of the mask stands for a speaker, in this order. Files without one use the first ones.
                int[] order = {1, 2, 3, 7, 5, 6, 8, 9, 4, 10, 11, 44, 45, 47, 46, 48, 50, 49}, places = new int[channels];
                for (int i = 0, bit = 0; i < channels; i++, bit++) {
                    while (mask != 0 && bit < 18 && (mask & 1 << bit) == 0) bit++;
                    places[i] = channels == 1 ? 0 : bit < 18 ? order[bit] : 12 + i;
                }
                pcm = new Pcm(format, rate, places);
            }
        }

        /** bytes: -1 when that is not known yet. */
        static byte[] header(Pcm p, long bytes) {
            int n = bytes < 0 || bytes > 0xffffffd0L ? -1 : (int) bytes;
            return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).put("RIFF".getBytes()).putInt(n == -1 ? -1 : n + 36).put("WAVEfmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) p.channels())
                    .putInt(p.rate()).putInt(p.rate() * p.frame()).putShort((short) p.frame()).putShort((short) (8 * p.frame() / p.channels())).put("data".getBytes()).putInt(n).array();
        }
    }
}
