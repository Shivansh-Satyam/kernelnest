package dev.pocketvm.app;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Process;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The sound server of all machines. It speaks the protocol of PulseAudio, which nearly every Linux program can use, on the socket file /run/vm/pulse.
 * So a machine needs no sound server of its own, and nothing runs while nothing sounds: a program's sound becomes a {@link SoundOut}, a recording a {@link SoundIn}.
 *
 * <p>A packet is five 4-byte numbers (the length, a channel, two that make up a distance, and flags) and that many bytes. On channel -1 it is a command:
 * values that each start with a letter for their kind, first the number of the command and a tag, which the answer repeats. On other channels it is sound.
 */
final class Pulse {
    // The commands, and what the server says on its own.
    private static final int ERROR = 0, REPLY = 2, CREATE_PLAYBACK = 3, DELETE_PLAYBACK = 4, CREATE_RECORD = 5, DELETE_RECORD = 6, AUTH = 8, SET_CLIENT_NAME = 9, LOOKUP_SINK = 10, LOOKUP_SOURCE = 11,
            DRAIN = 12, STAT = 13, PLAYBACK_LATENCY = 14, CREATE_UPLOAD = 15, DELETE_UPLOAD = 16, FINISH_UPLOAD = 17, PLAY_SAMPLE = 18, REMOVE_SAMPLE = 19, SERVER_INFO = 20, SINK_INFO = 21, SINKS = 22,
            SOURCE_INFO = 23, SOURCES = 24, MODULES = 26, CLIENT_INFO = 27, CLIENTS_ = 28, INPUT_INFO = 29, INPUTS = 30, OUTPUT_INFO = 31, OUTPUTS = 32, SAMPLE_INFO = 33, SAMPLES_ = 34, SUBSCRIBE = 35,
            SINK_VOLUME = 36, INPUT_VOLUME = 37, SOURCE_VOLUME = 38, SINK_MUTE = 39, SOURCE_MUTE = 40, CORK_PLAYBACK = 41, FLUSH_PLAYBACK = 42, TRIGGER = 43, DEFAULT_SINK = 44, DEFAULT_SOURCE = 45,
            NAME_PLAYBACK = 46, NAME_RECORD = 47, KILL_CLIENT = 48, KILL_INPUT = 49, KILL_OUTPUT = 50, RECORD_LATENCY = 57, CORK_RECORD = 58, FLUSH_RECORD = 59, PREBUF = 60, REQUEST = 61, OVERFLOW = 62,
            UNDERFLOW = 63, PLAYBACK_KILLED = 64, RECORD_KILLED = 65, EVENT = 66, MOVE_INPUT = 67, MOVE_OUTPUT = 68, INPUT_MUTE = 69, SUSPEND_SINK = 70, SUSPEND_SOURCE = 71, PLAYBACK_SIZES = 72,
            RECORD_SIZES = 73, PLAYBACK_RATE = 74, RECORD_RATE = 75, RECORD_PROPS = 80, PLAYBACK_PROPS = 81, CLIENT_PROPS = 82, REMOVE_RECORD_PROPS = 83, REMOVE_PLAYBACK_PROPS = 84, REMOVE_CLIENT_PROPS = 85,
            STARTED = 86, EXTENSION = 87, CARDS = 89, STREAM_EVENT = 92, OUTPUT_VOLUME = 98, OUTPUT_MUTE = 99;
    /** Why something was refused. */
    private static final int ACCESS = 1, UNKNOWN_COMMAND = 2, INVALID = 3, MISSING = 5, PROTOCOL = 7, TOO_LARGE = 18, OLD = 17, UNSUPPORTED = 19, NO_EXTENSION = 21;
    /** What programs can be told about, and what happened to it. */
    private static final int OF_SINK = 0, OF_SOURCE = 1, OF_INPUT = 2, OF_OUTPUT = 3, OF_CLIENT = 5, OF_SAMPLE = 6, OF_SERVER = 7, NEW = 0, CHANGED = 0x10, GONE = 0x20;

    /** The dialect: the one of PulseAudio 13. Newer programs then speak it too. The oldest that is understood is the one of PulseAudio 1.0 from 2011. */
    private static final int DIALECT = 33, OLDEST = 23, NONE = -1, FULL = 65536;
    private static final String SINK = "phone", MICROPHONE = "microphone", MONITOR = "phone.monitor";
    private static final String[] SOURCE_NAMES = {MONITOR, MICROPHONE};
    private static final Pcm DEVICE = Pcm.of(Pcm.S16LE, 2, 48000);
    private static final int BIG = 16 << 20;   // bytes: the longest sound that is kept for later, and the most that may wait for a program that does not read

    private static final Map<Integer, Client> CLIENTS = new ConcurrentSkipListMap<>();
    private static final Map<Integer, Playing> PLAYING = new ConcurrentSkipListMap<>();
    private static final Map<Integer, Listening> LISTENING = new ConcurrentSkipListMap<>();
    private static final Map<String, Sample> SAMPLES = new LinkedHashMap<>();
    /** The volume that the user gave a program in a mixer. It applies to the program's next sounds too. */
    private static final Map<String, int[]> CHOSEN = new ConcurrentHashMap<>();
    private static final AtomicInteger NUMBER = new AtomicInteger();
    private static String source = MICROPHONE;
    private static LocalServerSocket server;
    private static LocalSocket bound;   // Android closes the socket under the server when this object is thrown away
    static Context app;

    private Pulse() {}

    static synchronized void start(Context c) throws IOException {
        if (server != null) return;
        app = c.getApplicationContext();
        File at = new File(Bridge.folder(c), "pulse");
        at.delete();
        LocalSocket s = bound = new LocalSocket();
        s.bind(new LocalSocketAddress(at.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
        LocalServerSocket mine = server = new LocalServerSocket(s.getFileDescriptor());
        new Thread(() -> {
            while (true) {
                try { new Client(mine.accept()).start(); }
                catch (IOException e) { Log.e("Pulse", "no longer listening", e); synchronized (Pulse.class) { if (server == mine) server = null; } return; }
            }
        }, "sound-door").start();
    }

    /** Tells every program that asked for it. what: one of OF_... */
    static void tell(int what, int happened, int index) {
        for (Client c : CLIENTS.values()) if ((c.events & 1 << what) != 0) c.send(new Out(EVENT, NONE).u32(what | happened).u32(index));
    }

    static void volumeChanged() { tell(OF_SINK, CHANGED, 0); }

    /** The machine is off. Its programs are gone, but a sound from the store could still play. */
    static void silence() { for (Playing p : PLAYING.values()) if (p.of == null) p.end(); }

    /** Whether a program wants to know when the phone's volume changes. */
    static boolean watched() { for (Client c : CLIENTS.values()) if ((c.events & 1 << OF_SINK) != 0) return true; return false; }

    private static final class Refused extends Exception {
        final int why;
        Refused(int why) { super(null, null, false, false); this.why = why; }
    }

    private record Sample(int index, String name, Pcm pcm, byte[] data, Map<String, byte[]> props) {}

    // ---- One program ----

    private static final class Client {
        private final int index = NUMBER.incrementAndGet();
        private final LocalSocket s;
        private final BlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        private final AtomicInteger waiting = new AtomicInteger();
        /** By channel, which is also the number that other programs see. */
        private final Map<Integer, Playing> playing = new ConcurrentHashMap<>();
        private final Map<Integer, Listening> listening = new ConcurrentHashMap<>();
        private final Map<Integer, Upload> uploads = new ConcurrentHashMap<>();
        private Map<String, byte[]> props = new LinkedHashMap<>();
        private boolean known;
        private volatile int events;

        Client(LocalSocket s) { this.s = s; }

        void start() { new Thread(this::read, "sound-client").start(); }

        /** Never waits: a program that does not read must not stop the others. */
        void send(byte[] packet) {
            if (waiting.addAndGet(packet.length) > BIG) close(); else queue.add(packet);
        }

        void send(Out o) { send(o.packet()); }

        void close() { try { s.shutdownInput(); s.shutdownOutput(); } catch (IOException e) { /* already gone */ } }

        private void write() {
            try {
                OutputStream out = s.getOutputStream();
                for (byte[] b; (b = queue.take()).length > 0; waiting.addAndGet(-b.length)) out.write(b);
            } catch (IOException | InterruptedException e) { close(); }
        }

        private void read() {
            Thread writer = new Thread(this::write, "sound-answer");
            try (s) {
                int uid = s.getPeerCredentials().getUid();
                if (uid != Process.myUid() && uid != 0) return;   // 0: a machine in root mode
                writer.start();
                CLIENTS.put(index, this);
                DataInputStream in = new DataInputStream(s.getInputStream());
                byte[] b = new byte[1 << 16];
                while (true) {
                    int n = in.readInt(), channel = in.readInt();
                    long distance = in.readLong();
                    int flags = in.readInt();
                    if (n < 0 || n > BIG || (flags & 0xffffff00) != 0) return;   // memory shared with the program was not agreed on
                    if (channel == NONE) {
                        byte[] all = n > b.length ? new byte[n] : b;
                        in.readFully(all, 0, n);
                        answer(new In(ByteBuffer.wrap(all, 0, n)));
                    } else for (int from = flags & 255, k; n > 0; n -= k, distance = from = 0) {
                        in.readFully(b, 0, k = Math.min(n, b.length));
                        Playing p = playing.get(channel);
                        Upload u = uploads.get(channel);
                        if (p != null) p.out.data(distance, from, b, 0, k);
                        else if (u != null) u.add(b, k);
                    }
                }
            } catch (IOException e) { /* the program ended */ }
            finally {
                CLIENTS.remove(index);
                for (Playing p : playing.values()) p.end();
                for (Listening l : listening.values()) l.end();
                queue.add(new byte[0]);
                Sound.watch(app);
                tell(OF_CLIENT, GONE, index);
            }
        }

        private void answer(In in) {
            int tag = NONE;
            try {
                int what = in.u32();
                tag = in.u32();
                if (!known && what != AUTH) throw new Refused(ACCESS);
                Out a = answer(what, tag, in);
                if (a != null) send(a);
            } catch (Refused e) { send(new Out(ERROR, tag).u32(e.why)); }
            catch (RuntimeException e) { Log.w("Pulse", "a command that makes no sense", e); send(new Out(ERROR, tag).u32(PROTOCOL)); }
        }

        /** Null: the answer comes later. */
        private Out answer(int what, int tag, In in) throws Refused {
            Out a = new Out(REPLY, tag);
            switch (what) {
                case AUTH -> {
                    if ((in.u32() & 0xffff) < OLDEST) throw new Refused(OLD);
                    known = true;
                    a.u32(DIALECT);
                }
                case SET_CLIENT_NAME -> { props = in.props(); a.u32(index); tell(OF_CLIENT, NEW, index); }
                case CREATE_PLAYBACK -> { return play(a, in); }
                case CREATE_RECORD -> { return record(a, tag, in); }
                case DELETE_PLAYBACK -> mine(playing, in).end();
                case DELETE_RECORD -> mine(listening, in).end();
                case DRAIN -> { mine(playing, in).out.drain(tag); return null; }
                case CORK_PLAYBACK -> { Playing p = mine(playing, in); p.out.cork(in.bool()); tell(OF_INPUT, CHANGED, p.index); }
                case CORK_RECORD -> { Listening l = mine(listening, in); l.cork(in.bool()); tell(OF_OUTPUT, CHANGED, l.index); }
                case FLUSH_PLAYBACK -> mine(playing, in).out.flush();
                case TRIGGER -> mine(playing, in).out.trigger();
                case PREBUF -> mine(playing, in).out.refill();
                case FLUSH_RECORD -> mine(listening, in);
                case PLAYBACK_LATENCY -> {
                    Playing p = mine(playing, in);
                    long[] t = p.out.timing();
                    in.time(a.usec(t[0]).usec(0).bool(t[5] != 0)).now().s64(t[1]).s64(t[2]).u64(t[3]).u64(t[4]);
                }
                case RECORD_LATENCY -> { Listening l = mine(listening, in); in.time(a.usec(0).usec(20_000).bool(!l.corked)).now().s64(l.sent).s64(l.sent); }
                case PLAYBACK_SIZES -> {
                    Playing p = mine(playing, in);
                    p.out.sizes(in.u32(), in.u32(), in.u32(), in.u32(), in.bool(), in.bool());
                    a.u32(p.out.most).u32(p.out.wanted).u32(p.out.begin).u32(p.out.least).usec(p.out.delay);
                }
                case RECORD_SIZES -> { Listening l = mine(listening, in); l.sizes(in.u32(), in.u32()); a.u32(l.most).u32(l.part).usec(20_000); }
                case PLAYBACK_RATE, RECORD_RATE -> throw new Refused(UNSUPPORTED);
                case PLAYBACK_PROPS -> { Playing p = mine(playing, in); change(p.props, in); tell(OF_INPUT, CHANGED, p.index); }
                case RECORD_PROPS -> { Listening l = mine(listening, in); change(l.props, in); tell(OF_OUTPUT, CHANGED, l.index); }
                case CLIENT_PROPS -> { change(props, in); tell(OF_CLIENT, CHANGED, index); }
                case REMOVE_PLAYBACK_PROPS -> forget(mine(playing, in).props, in);
                case REMOVE_RECORD_PROPS -> forget(mine(listening, in).props, in);
                case REMOVE_CLIENT_PROPS -> forget(props, in);
                case NAME_PLAYBACK -> { Playing p = mine(playing, in); p.props.put("media.name", bytes(in.text())); tell(OF_INPUT, CHANGED, p.index); }
                case NAME_RECORD -> { Listening l = mine(listening, in); l.props.put("media.name", bytes(in.text())); tell(OF_OUTPUT, CHANGED, l.index); }

                case CREATE_UPLOAD -> {
                    String name = in.text();
                    Pcm pcm = in.pcm();
                    int n = in.u32();
                    Map<String, byte[]> p = in.props();
                    if (name == null) name = text(p, "event.id", null);
                    if (name == null || !pcm.valid() || n <= 0 || n % pcm.frame() != 0) throw new Refused(INVALID);
                    if (n > BIG) throw new Refused(TOO_LARGE);
                    int channel = NUMBER.incrementAndGet();
                    uploads.put(channel, new Upload(name, pcm, new byte[n], p));
                    a.u32(channel).u32(n);
                }
                case DELETE_UPLOAD -> uploads.remove(in.u32());
                case FINISH_UPLOAD -> {
                    Upload u = uploads.remove(in.u32());
                    if (u == null) throw new Refused(MISSING);
                    keep(u);
                }
                case PLAY_SAMPLE -> {
                    sink(in);
                    int volume = in.u32();
                    Sample of = sample(in.text());
                    Map<String, byte[]> p = new LinkedHashMap<>(of.props);
                    p.putAll(in.props());
                    p.putIfAbsent("media.name", bytes(of.name));
                    Playing one = new Playing(null, of.pcm, p, false);   // it may outlive this program
                    one.volume(spread(new int[]{volume == NONE ? FULL : volume}, of.pcm), false);
                    one.out.sizes(BIG, of.data.length, 0, NONE, false, false);
                    one.out.data(0, 0, of.data, 0, of.data.length);
                    one.out.drain(0);
                    one.begin();
                    a.u32(one.index);
                }
                case REMOVE_SAMPLE -> { Sample of = sample(in.text()); synchronized (SAMPLES) { SAMPLES.remove(of.name); } tell(OF_SAMPLE, GONE, of.index); }

                case SERVER_INFO -> a.text("pulseaudio").text("13.0").text("root").text("phone").spec(DEVICE).text(SINK).text(source).u32(1).map(DEVICE);
                case STAT -> a.u32(0).u32(0).u32(0).u32(0).u32(0);
                case LOOKUP_SINK -> { if (!isSink(NONE, in.text())) throw new Refused(MISSING); a.u32(0); }
                case LOOKUP_SOURCE -> a.u32(sourceOf(NONE, in.text()));
                case SINK_INFO -> { sink(in); a.sink(); }
                case SINKS -> a.sink();
                case SOURCE_INFO -> a.source(source(in));
                case SOURCES -> { for (int i = 0; i < SOURCE_NAMES.length; i++) a.source(i); }
                case CLIENT_INFO -> { Client c = CLIENTS.get(in.u32()); if (c == null) throw new Refused(MISSING); a.client(c); }
                case CLIENTS_ -> CLIENTS.values().forEach(a::client);
                case INPUT_INFO -> a.input(input(in.u32()));
                case INPUTS -> PLAYING.values().forEach(a::input);
                case OUTPUT_INFO -> a.output(output(in.u32()));
                case OUTPUTS -> LISTENING.values().forEach(a::output);
                case SAMPLE_INFO -> { int i = in.u32(); String n = in.text(); a.sample(n != null ? sample(n) : sample(i)); }
                case SAMPLES_ -> { synchronized (SAMPLES) { SAMPLES.values().forEach(a::sample); } }
                case MODULES, CARDS -> { }
                case SUBSCRIBE -> { events = in.u32(); Sound.watch(app); }

                case SINK_VOLUME -> { sink(in); Sound.volume(app, most(in.volume())); tell(OF_SINK, CHANGED, 0); }
                case SINK_MUTE -> { sink(in); Sound.mute(app, in.bool()); tell(OF_SINK, CHANGED, 0); }
                case SOURCE_VOLUME -> { if (source(in) == 1) SoundIn.strength = most(in.volume()); tell(OF_SOURCE, CHANGED, 1); }
                case SOURCE_MUTE -> { if (source(in) == 1) SoundIn.mute = in.bool(); tell(OF_SOURCE, CHANGED, 1); }
                case INPUT_VOLUME -> { Playing p = input(in.u32()); p.volume(spread(in.volume(), p.pcm), p.muted); p.remember(); tell(OF_INPUT, CHANGED, p.index); }
                case INPUT_MUTE -> { Playing p = input(in.u32()); p.volume(p.volume, in.bool()); p.remember(); tell(OF_INPUT, CHANGED, p.index); }
                case OUTPUT_VOLUME -> { Listening l = output(in.u32()); l.volume(spread(in.volume(), l.pcm), l.muted); tell(OF_OUTPUT, CHANGED, l.index); }
                case OUTPUT_MUTE -> { Listening l = output(in.u32()); l.volume(l.volume, in.bool()); tell(OF_OUTPUT, CHANGED, l.index); }
                case DEFAULT_SINK -> { if (!isSink(NONE, in.text())) throw new Refused(MISSING); }
                case DEFAULT_SOURCE -> { source = SOURCE_NAMES[sourceOf(NONE, in.text())]; tell(OF_SERVER, CHANGED, NONE); }
                case MOVE_INPUT -> { input(in.u32()); sink(in); }
                case MOVE_OUTPUT -> { Listening l = output(in.u32()); if (source(in) != l.source) throw new Refused(UNSUPPORTED); }
                case SUSPEND_SINK, SUSPEND_SOURCE -> { }
                case KILL_CLIENT -> { Client c = CLIENTS.get(in.u32()); if (c == null) throw new Refused(MISSING); c.close(); }
                case KILL_INPUT -> input(in.u32()).kill();
                case KILL_OUTPUT -> output(in.u32()).kill();
                case EXTENSION -> throw new Refused(NO_EXTENSION);
                default -> throw new Refused(what < 105 ? UNSUPPORTED : UNKNOWN_COMMAND);
            }
            return a;
        }

        /** What the program says about a stream, and about itself: volume controls look only at the stream. */
        private Map<String, byte[]> described(In in) throws Refused {
            Map<String, byte[]> p = in.props();
            synchronized (props) { props.forEach(p::putIfAbsent); }
            return p;
        }

        private Out play(Out a, In in) throws Refused {
            Pcm pcm = in.pcm();
            sink(in);
            int most = in.u32();
            boolean corked = in.bool();
            int wanted = in.u32(), begin = in.u32(), least = in.u32();
            in.u32();   // programs may tie several streams together
            int[] volume = in.volume();
            in.bool(); in.bool();
            boolean anyFormat = in.bool(), anyRate = in.bool(), anyChannels = in.bool();
            in.bool(); in.bool();
            boolean muted = in.bool(), adjust = in.bool();
            Map<String, byte[]> p = described(in);
            boolean loud = in.bool(), early = in.bool(), silent = in.bool();
            in.bool(); in.bool(); in.bool();
            if (in.bool()) throw new Refused(UNSUPPORTED);   // compressed sound for a receiver
            pcm = in.choose(pcm, anyFormat, anyRate, anyChannels, 4000);
            Playing one = new Playing(this, pcm, p, corked);
            int[] before = CHOSEN.get(one.owner());
            one.volume(loud ? spread(volume, pcm) : before == null ? spread(new int[]{FULL}, pcm) : spread(new int[]{before[0]}, pcm), silent ? muted : before != null && before[1] != 0);
            SoundOut o = one.out;
            o.sizes(most, wanted, begin, least, adjust, early);
            playing.put(one.index, one);
            send(a.u32(one.index).u32(one.index).u32(o.first()).u32(o.most).u32(o.wanted).u32(o.begin).u32(o.least).spec(pcm).map(pcm).u32(0).text(SINK).bool(false).usec(o.delay).format(pcm));
            one.begin();
            return null;
        }

        private Out record(Out a, int tag, In in) throws Refused {
            Pcm pcm = in.pcm();
            int from = source(in), most = in.u32();
            boolean corked = in.bool();
            int part = in.u32();
            in.bool(); in.bool();
            boolean anyFormat = in.bool(), anyRate = in.bool(), anyChannels = in.bool();
            in.bool(); in.bool();
            boolean levels = in.bool();
            in.bool();
            Map<String, byte[]> p = described(in);
            int only = in.u32();
            in.bool(); in.bool(); in.bool();
            pcm = in.choose(pcm, anyFormat, anyRate, anyChannels, levels ? 1 : 4000);   // a meter wants a few numbers per second
            int[] volume = in.volume();
            boolean muted = in.bool(), loud = in.bool(), silent = in.bool();
            Listening one = new Listening(this, from, pcm, p, corked, levels, only);
            one.sizes(most, part);
            one.volume(loud ? spread(volume, pcm) : spread(new int[]{FULL}, pcm), silent && muted);
            a.u32(one.index).u32(one.index).u32(one.most).u32(one.part).spec(pcm).map(pcm).u32(from).text(SOURCE_NAMES[from]).bool(false).usec(20_000).format(pcm);
            Runnable go = () -> { listening.put(one.index, one); LISTENING.put(one.index, one); send(a); tell(OF_OUTPUT, NEW, one.index); };
            if (one.in == null) { go.run(); one.start(); return null; }
            // The user may have to be asked, and the program waits only 30 seconds for its answer.
            new Thread(() -> {
                boolean[] may = {false};
                Thread ask = new Thread(() -> may[0] = Sound.mayListen(app), "sound-ask");
                ask.start();
                try {
                    ask.join(20_000);
                    boolean late = ask.isAlive();
                    if (late) { go.run(); ask.join(); }
                    if (!may[0]) { if (late) one.kill(); else send(new Out(ERROR, tag).u32(ACCESS)); return; }
                    if (!late) go.run();
                    one.start();
                } catch (InterruptedException e) { /* never */ }
            }, "sound-ask").start();
            return null;
        }

        private <T> T mine(Map<Integer, T> of, In in) throws Refused {
            T t = of.get(in.u32());
            if (t == null) throw new Refused(MISSING);
            return t;
        }
    }

    /** Asks the programs that play to pause, as if the user had done it. Those that do not know this question go on. */
    static void pause() { PLAYING.values().forEach(p -> { if (p.of != null) p.of.send(new Out(STREAM_EVENT, NONE).u32(p.index).text("request-cork").props()); }); }

    // ---- Streams ----

    private static final class Playing implements SoundOut.Listener {
        /** The program that listens to how it goes, or null for a sound from the store. */
        final Client of;
        final Pcm pcm;
        final int index = NUMBER.incrementAndGet();
        final Map<String, byte[]> props;
        final SoundOut out;
        int[] volume;
        boolean muted;

        Playing(Client of, Pcm pcm, Map<String, byte[]> props, boolean corked) { this.of = of; this.pcm = pcm; this.props = props; out = new SoundOut(pcm, corked, this); out.index = index; }

        void volume(int[] v, boolean muted) { volume = v; this.muted = muted; out.volume(v, muted); }

        /** Under which name the volume is kept. */
        String owner() { return text(props, "media.role", "") + "/" + (of == null ? "" : text(of.props, "application.name", "")); }

        void remember() { CHOSEN.put(owner(), new int[]{most(volume), muted ? 1 : 0}); }

        void begin() { PLAYING.put(index, this); out.start(); tell(OF_INPUT, NEW, index); }

        void end() {
            out.close();
            if (of != null) of.playing.remove(index);
            if (PLAYING.remove(index) != null) tell(OF_INPUT, GONE, index);
        }

        void kill() { end(); say(PLAYBACK_KILLED); }

        private void say(int what) { if (of != null) of.send(new Out(what, NONE).u32(index)); }

        @Override public void wants(int bytes) { if (of != null) of.send(new Out(REQUEST, NONE).u32(index).u32(bytes)); }
        @Override public void dry(long at) { if (of != null) of.send(new Out(UNDERFLOW, NONE).u32(index).s64(at)); }
        @Override public void started() { say(STARTED); }
        @Override public void lost() { say(OVERFLOW); }
        @Override public void drained(int tag) { if (of != null) of.send(new Out(REPLY, tag)); else end(); }
    }

    private static final class Listening implements SoundIn.Listener {
        final Client of;
        final Pcm pcm;
        final int index = NUMBER.incrementAndGet(), source;
        final Map<String, byte[]> props;
        /** Null for what never opens the microphone: what Linux itself plays, and the meters that volume controls show. */
        final SoundIn in;
        /** Null for the microphone. */
        final SoundMix mix;
        volatile boolean corked;
        int[] volume;
        boolean muted;
        int most, part;
        volatile long sent;

        /** only: hear just the stream with this number. */
        Listening(Client of, int source, Pcm pcm, Map<String, byte[]> props, boolean corked, boolean levels, int only) {
            this.of = of; this.source = source; this.pcm = pcm; this.props = props; this.corked = corked;
            in = source == 1 && !levels ? new SoundIn(app, pcm, corked, text(props, "media.role", "").equals("phone"), this) : null;
            mix = source == 0 ? new SoundMix(pcm, levels, only, corked, this) : null;
        }

        void start() {
            if (!of.listening.containsKey(index)) return;
            if (in != null) in.start();
            if (mix != null) mix.start();
        }

        void sizes(int most, int part) {
            int f = pcm.frame();
            this.most = most < 0 || most > 4 << 20 ? 4 << 20 : Math.max(most, f);
            this.part = Math.min(this.most, Math.max(f, (part < 0 ? (int) pcm.bytes(2_000_000) : part) / f * f));
        }

        void volume(int[] v, boolean muted) {
            volume = v; this.muted = muted;
            if (in != null) in.volume(most(v), muted);
            if (mix != null) mix.gain = SoundIn.gain(most(v), muted);
        }

        void cork(boolean on) {
            corked = on;
            if (in != null) in.cork(on);
            if (mix != null) mix.cork(on);
        }

        void end() {
            if (in != null) in.close();
            if (mix != null) mix.close();
            of.listening.remove(index);
            if (LISTENING.remove(index) != null) tell(OF_OUTPUT, GONE, index);
        }

        void kill() { end(); of.send(new Out(RECORD_KILLED, NONE).u32(index)); }

        @Override public void heard(byte[] b, int n) {
            sent += n;
            if (of.waiting.get() > most) return;   // the program does not keep up
            of.send(ByteBuffer.allocate(20 + n).putInt(n).putInt(index).putLong(0).putInt(0).put(b, 0, n).array());
        }
        @Override public void ended() { kill(); }
    }

    /** A sound that is sent once and played by its name later. */
    private static final class Upload {
        final String name; final Pcm pcm; final byte[] data; final Map<String, byte[]> props;
        private int have;
        Upload(String name, Pcm pcm, byte[] data, Map<String, byte[]> props) { this.name = name; this.pcm = pcm; this.data = data; this.props = props; }
        void add(byte[] b, int n) { n = Math.min(n, data.length - have); System.arraycopy(b, 0, data, have, n); have += n; }
    }

    private static void keep(Upload u) {
        Sample s = new Sample(NUMBER.incrementAndGet(), u.name, u.pcm, Arrays.copyOf(u.data, u.have), u.props);
        synchronized (SAMPLES) {
            SAMPLES.remove(u.name);
            SAMPLES.put(u.name, s);
            long all = 0;
            for (Sample x : SAMPLES.values()) all += x.data.length;
            for (var i = SAMPLES.values().iterator(); all > 2 * BIG && i.hasNext(); i.remove()) all -= i.next().data.length;
        }
        tell(OF_SAMPLE, NEW, s.index);
    }

    private static Sample sample(String name) throws Refused { synchronized (SAMPLES) { Sample s = SAMPLES.get(name); if (s == null) throw new Refused(MISSING); return s; } }

    private static Sample sample(int index) throws Refused {
        synchronized (SAMPLES) { for (Sample s : SAMPLES.values()) if (s.index == index) return s; }
        throw new Refused(MISSING);
    }

    private static Playing input(int index) throws Refused { Playing p = PLAYING.get(index); if (p == null) throw new Refused(MISSING); return p; }
    private static Listening output(int index) throws Refused { Listening l = LISTENING.get(index); if (l == null) throw new Refused(MISSING); return l; }

    // ---- Devices: the phone's speaker, its microphone, and what goes to the speaker ----

    private static boolean isSink(int index, String name) { return index == 0 || name == null && index == NONE || SINK.equals(name) || "@DEFAULT_SINK@".equals(name) || "0".equals(name); }

    /** Reads which sink is meant. There is only one. */
    private static void sink(In in) throws Refused { if (!isSink(in.u32(), in.text())) throw new Refused(MISSING); }

    private static int source(In in) throws Refused { return sourceOf(in.u32(), in.text()); }

    private static int sourceOf(int index, String name) throws Refused {
        if (name == null && index == NONE || "@DEFAULT_SOURCE@".equals(name)) name = source;
        if ("@DEFAULT_MONITOR@".equals(name)) name = MONITOR;
        for (int i = 0; i < SOURCE_NAMES.length; i++) if (i == index || SOURCE_NAMES[i].equals(name) || ("" + i).equals(name)) return i;
        throw new Refused(MISSING);
    }

    private static int most(int[] volume) { int m = 0; for (int v : volume) m = Math.max(m, v); return m; }

    /** One number for all channels, or one for each. */
    private static int[] spread(int[] v, Pcm pcm) throws Refused {
        if (v.length == pcm.channels()) return v;
        if (v.length != 1) throw new Refused(INVALID);
        int[] all = new int[pcm.channels()];
        Arrays.fill(all, v[0]);
        return all;
    }

    // ---- Properties: names with values that end with a zero byte ----

    private static byte[] bytes(String s) { return ((s == null ? "" : s) + "\0").getBytes(StandardCharsets.UTF_8); }

    private static String text(Map<String, byte[]> props, String key, String otherwise) {
        byte[] b = props.get(key);
        return b == null || b.length == 0 ? otherwise : new String(b, 0, b.length - 1, StandardCharsets.UTF_8);
    }

    /** 0: these instead of all others, 1: only those that are missing, 2: these in addition. */
    private static void change(Map<String, byte[]> props, In in) throws Refused {
        int how = in.u32();
        Map<String, byte[]> more = in.props();
        synchronized (props) {
            if (how == 0) props.clear();
            more.forEach((k, v) -> { if (how == 1) props.putIfAbsent(k, v); else props.put(k, v); });
        }
    }

    private static void forget(Map<String, byte[]> props, In in) throws Refused { synchronized (props) { for (String k; (k = in.text()) != null; ) props.remove(k); } }

    // ---- What a packet is made of ----

    private static final class In {
        private final ByteBuffer b;

        In(ByteBuffer b) { this.b = b; }

        private void kind(char c) throws Refused { if (b.get() != c) throw new Refused(PROTOCOL); }

        int u32() throws Refused { kind('L'); return b.getInt(); }
        int u8() throws Refused { kind('B'); return b.get() & 255; }
        boolean bool() throws Refused { byte c = b.get(); if (c != '0' && c != '1') throw new Refused(PROTOCOL); return c == '1'; }

        String text() throws Refused {
            byte c = b.get();
            if (c == 'N') return null;
            if (c != 't') throw new Refused(PROTOCOL);
            int from = b.position();
            while (b.get() != 0) { }
            return new String(b.array(), from, b.position() - from - 1, StandardCharsets.UTF_8);
        }

        /** Copies the program's own time to the answer. */
        Out time(Out to) throws Refused { kind('T'); return to.time(b.getInt(), b.getInt()); }

        Pcm pcm() throws Refused {
            kind('a');
            int format = b.get(), channels = b.get(), rate = b.getInt();
            kind('m');
            int[] places = new int[b.get() & 255];
            for (int i = 0; i < places.length; i++) places[i] = b.get();
            return new Pcm(format, rate, places.length == channels ? places : new int[0]);
        }

        int[] volume() throws Refused { kind('v'); int[] v = new int[b.get() & 255]; for (int i = 0; i < v.length; i++) v[i] = b.getInt(); return v; }

        Map<String, byte[]> props() throws Refused {
            kind('P');
            Map<String, byte[]> p = new LinkedHashMap<>();
            for (String k; (k = text()) != null; ) {
                int n = u32();
                kind('x');
                if (b.getInt() != n || n < 0 || n > b.remaining()) throw new Refused(PROTOCOL);
                byte[] v = new byte[n];
                b.get(v);
                p.put(k, v);
            }
            return p;
        }

        /** Settles how the samples look. A program either says so itself, or it lists what it could do, or it leaves some of it to the phone. */
        Pcm choose(Pcm wish, boolean anyFormat, boolean anyRate, boolean anyChannels, int slowest) throws Refused {
            int n = u8();
            Pcm found = null;
            for (int i = 0; i < n; i++) {
                kind('f');
                int coding = u8();
                Map<String, byte[]> p = props();
                if (found != null || coding > 1) continue;   // 1 is plain samples, higher ones are compressed
                Object format = one(p, "format.sample_format"), rate = one(p, "format.rate"), channels = one(p, "format.channels"), map = one(p, "format.channel_map");
                int f = format == null ? DEVICE.format() : Arrays.asList(Pcm.FORMATS).indexOf(format.toString());
                int c = channels instanceof Number x ? x.intValue() : 2;
                int[] places = c < 1 || c > 32 ? new int[0] : Pcm.usual(c);
                if (map != null) places = Arrays.stream(map.toString().split(",")).mapToInt(Arrays.asList(Pcm.PLACES)::indexOf).toArray();
                Pcm it = new Pcm(f, rate instanceof Number x ? x.intValue() : DEVICE.rate(), places);
                if (it.valid()) found = it;
            }
            if (n == 0) found = new Pcm(anyFormat ? DEVICE.format() : wish.format(), anyRate ? DEVICE.rate() : wish.rate(), anyChannels ? DEVICE.places() : wish.places());
            if (found == null) throw new Refused(UNSUPPORTED);
            if (!found.valid() || found.rate() < slowest || found.rate() > 192_000) throw new Refused(INVALID);   // more than Android can do
            return found;
        }

        /** Such a property is written in JSON: a value, a list of possible values, or a range. The first one will do. */
        private static Object one(Map<String, byte[]> p, String key) {
            String s = Pulse.text(p, key, null);
            if (s == null) return null;
            try {
                Object o = new JSONTokener(s).nextValue();
                return o instanceof JSONArray l ? l.opt(0) : o instanceof org.json.JSONObject ? null : o;
            } catch (JSONException e) { return null; }
        }
    }

    private static final class Out {
        private final ByteArrayOutputStream b = new ByteArrayOutputStream(64);

        Out(int what, int tag) { raw(0, 20).u32(what).u32(tag); }

        private Out raw(long v, int bytes) { while (bytes-- > 0) b.write((int) (v >> 8 * bytes)); return this; }
        private Out raw(byte[] x) { b.write(x, 0, x.length); return this; }

        Out u32(int v) { b.write('L'); return raw(v, 4); }
        Out u8(int v) { b.write('B'); return raw(v, 1); }
        Out usec(long v) { b.write('U'); return raw(v, 8); }
        Out u64(long v) { b.write('R'); return raw(v, 8); }
        Out s64(long v) { b.write('r'); return raw(v, 8); }
        Out bool(boolean v) { b.write(v ? '1' : '0'); return this; }
        Out text(String s) { if (s == null) { b.write('N'); return this; } b.write('t'); return raw(bytes(s)); }
        Out time(int seconds, int us) { b.write('T'); return raw(seconds, 4).raw(us, 4); }
        Out now() { long t = System.currentTimeMillis(); return time((int) (t / 1000), (int) (t % 1000 * 1000)); }
        Out spec(Pcm p) { b.write('a'); return raw(p.format(), 1).raw(p.channels(), 1).raw(p.rate(), 4); }
        Out map(Pcm p) { b.write('m'); raw(p.channels(), 1); for (int x : p.places()) b.write(x); return this; }
        Out volume(int... v) { b.write('v'); raw(v.length, 1); for (int x : v) raw(x, 4); return this; }
        Out level(int v) { b.write('V'); return raw(v, 4); }
        Out props(Map<String, byte[]> p) { b.write('P'); synchronized (p) { p.forEach((k, v) -> { text(k).u32(v.length).b.write('x'); raw(v.length, 4).raw(v); }); } return text(null); }
        Out props(String... p) { Map<String, byte[]> m = new LinkedHashMap<>(); for (int i = 0; i < p.length; i += 2) m.put(p[i], bytes(p[i + 1])); return props(m); }

        Out format(Pcm p) {
            StringBuilder places = new StringBuilder();
            for (int x : p.places()) places.append(places.length() == 0 ? "" : ",").append(Pcm.PLACES[x]);
            b.write('f');
            return u8(1).props("format.sample_format", '"' + Pcm.FORMATS[p.format()] + '"', "format.rate", "" + p.rate(), "format.channels", "" + p.channels(), "format.channel_map", "\"" + places + '"');
        }

        Out sink() {
            int v = Sound.volume(app);
            boolean busy = false;
            for (Playing p : PLAYING.values()) busy |= !p.out.corked();
            // flags: the volume is the phone's own, so is the switch for silence, and the delay is known
            return u32(0).text(SINK).text("Phone").spec(DEVICE).map(DEVICE).u32(NONE).volume(v, v).bool(Sound.muted(app)).u32(0).text(MONITOR).usec(0).text("android").u32(1 | 2 | 4 | 0x10)
                    .props("device.description", "Phone", "device.class", "sound", "device.icon_name", "audio-card", "device.api", "android").usec(0).level(FULL).u32(busy ? 0 : 1).u32(Sound.steps(app)).u32(NONE)
                    .u32(0).text(null).u8(1).format(DEVICE);
        }

        Out source(int which) {
            boolean mic = which == 1, busy = false;
            for (Listening l : LISTENING.values()) busy |= l.source == which && !l.corked;
            int v = mic ? SoundIn.strength : FULL;
            return u32(which).text(SOURCE_NAMES[which]).text(mic ? "Phone's microphone" : "What the phone plays").spec(DEVICE).map(DEVICE).u32(NONE).volume(v, v).bool(mic && SoundIn.mute)
                    .u32(mic ? NONE : 0).text(mic ? null : SINK).usec(0).text("android").u32(2 | (mic ? 4 : 0))
                    .props("device.description", mic ? "Phone's microphone" : "What the phone plays", "device.class", mic ? "sound" : "monitor", "device.icon_name", "audio-input-microphone", "device.api", "android")
                    .usec(0).level(FULL).u32(busy ? 0 : 1).u32(FULL + 1).u32(NONE).u32(0).text(null).u8(1).format(DEVICE);
        }

        Out client(Client c) { return u32(c.index).text(Pulse.text(c.props, "application.name", "")).u32(NONE).text("protocol-native").props(c.props); }

        Out input(Playing p) {
            return u32(p.index).text(Pulse.text(p.props, "media.name", "")).u32(NONE).u32(p.of == null ? NONE : p.of.index).u32(0).spec(p.pcm).map(p.pcm).volume(p.volume).usec(p.pcm.micros(p.out.wanted)).usec(p.out.delay)
                    .text(null).text("protocol-native").bool(p.muted).props(p.props).bool(p.out.corked()).bool(true).bool(true).format(p.pcm);
        }

        Out output(Listening l) {
            return u32(l.index).text(Pulse.text(l.props, "media.name", "")).u32(NONE).u32(l.of.index).u32(l.source).spec(l.pcm).map(l.pcm).usec(0).usec(20_000)
                    .text(null).text("protocol-native").props(l.props).bool(l.corked).volume(l.volume).bool(l.muted).bool(true).bool(true).format(l.pcm);
        }

        Out sample(Sample s) {
            int[] v = new int[s.pcm.channels()];
            Arrays.fill(v, FULL);
            return u32(s.index).text(s.name).volume(v).usec(s.pcm.micros(s.data.length)).spec(s.pcm).map(s.pcm).u32(s.data.length).bool(false).text(null).props(s.props);
        }

        byte[] packet() {
            byte[] all = b.toByteArray();
            ByteBuffer.wrap(all).putInt(all.length - 20).putInt(NONE);
            return all;
        }
    }
}
