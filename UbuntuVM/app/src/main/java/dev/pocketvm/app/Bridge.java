package dev.pocketvm.app;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * What programs inside a machine can ask of the phone. They connect to a socket file that only this app's own processes can reach:
 * the vm-... commands do (native/vm-hw.c), and any program that opens one of the devices in {@link Devices} (native/shim.c).
 *
 * <p>A request is a 4-byte length and that many bytes: the words of the command, each ended by a zero byte.
 * What follows is the command's input. The answer is made of blocks: a letter, a 4-byte length and that many bytes.
 * <br>o: output &nbsp; e: error text &nbsp; i: "now send me your input" &nbsp; f: a device, with its file descriptors attached
 * &nbsp; w: "open this file for me to write", answered by a byte with the error number and the descriptor &nbsp; c: "Ctrl+C only ends your input"
 * &nbsp; p: "open this path for me", answered by a byte with the error number and the descriptor
 * &nbsp; r: "your terminal passes on every key as it is from now on"
 * &nbsp; x: the end, with the exit code (for a device: Linux's error number).
 */
final class Bridge {
    /** Does the work of one command on a thread of its own and returns its exit code. An IOException means that the caller went away. */
    interface Command { int run(Call c) throws Exception; }

    /** One kind of hardware, which the user can switch off as a whole under Settings > Permissions. name completes "Linux wants to use the ...". */
    record Part(String key, int icon, String name, String detail, String... permissions) {
        boolean on(Context c) { return Ubuntu.prefs(c).getBoolean("hw_" + key, false); }
        void on(Context c, boolean on) { Ubuntu.prefs(c).edit().putBoolean("hw_" + key, on).apply(); }
        String title() { return Character.toUpperCase(name.charAt(0)) + name.substring(1); }
    }

    static final Map<String, Part> PARTS = new LinkedHashMap<>();

    private static final int REQUEST = 77;
    private static final Map<String, Command> COMMANDS = new LinkedHashMap<>();
    private static LocalServerSocket server;
    private static LocalSocket bound;   // Android closes the socket under the server when this object is thrown away
    private static CountDownLatch answer;

    static {
        Phone.register(COMMANDS);
        String[] place = {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION};
        for (Part p : new Part[]{
                new Part("camera", R.drawable.ic_camera, "camera", "Photos and video in Linux programs, as /dev/video0", Manifest.permission.CAMERA),
                new Part("microphone", R.drawable.ic_microphone, "microphone", "Recording and calls in Linux programs", Manifest.permission.RECORD_AUDIO),
                new Part("bluetooth", R.drawable.ic_bluetooth, "Bluetooth", "Finding devices nearby and talking to them", Build.VERSION.SDK_INT < 31 ? place
                        : new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE, place[0], place[1]}),
                new Part("wifi", R.drawable.ic_wifi, "Wi-Fi", "The networks nearby, with channel, signal and security", place),
                new Part("capture", R.drawable.ic_capture, "network traffic", "Recording the packets of Linux programs for Wireshark and tcpdump"),
                new Part("usb", R.drawable.ic_usb, "USB devices", "What you plug into the phone. Android asks again for each device"),
                new Part("location", R.drawable.ic_location, "location", "Where the phone is, for maps and GPS programs", place),
                new Part("sensors", R.drawable.ic_sensors, "motion sensors", "Movement, compass, light and air pressure"),
        }) PARTS.put(p.key(), p);
        COMMANDS.put("open", c -> c.arg(0, "").startsWith("/dev/") ? Devices.open(c) : Phone.view(c));   // a program opens a device, or someone types vm-open
        COMMANDS.put("battery", Devices::battery);
        COMMANDS.put("app", DesktopActivity::asked);
        COMMANDS.put("camera", Cameras::command);
        COMMANDS.put("wifi", Wifi::command);
        COMMANDS.put("net", Nearby::command);
        COMMANDS.put("usb", Usb::run);
        COMMANDS.put("packets", Capture::packets);
        COMMANDS.put("sound", Sound::run);
        COMMANDS.put("services", Tools::services);
    }

    private Bridge() {}

    /** The folder that every machine sees as /run/vm. */
    static File folder(Context c) { File f = new File(c.getFilesDir(), "hw/run"); f.mkdirs(); return f; }

    static Iterable<String> commands() { return COMMANDS.keySet(); }

    static synchronized void start(Context c) throws IOException {
        if (server != null) return;
        Context app = c.getApplicationContext();
        File at = new File(folder(c), "sock");
        at.delete();
        LocalSocket s = bound = new LocalSocket();
        s.bind(new LocalSocketAddress(at.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
        LocalServerSocket mine = server = new LocalServerSocket(s.getFileDescriptor());
        new Thread(() -> {
            while (true) {
                try {
                    LocalSocket one = mine.accept();
                    new Thread(() -> serve(app, one), "bridge").start();
                } catch (IOException e) { Log.e("Bridge", "no longer listening", e); synchronized (Bridge.class) { if (server == mine) server = null; } return; }
            }
        }, "bridge-door").start();
    }

    private static void serve(Context app, LocalSocket s) {
        try (s) {
            if (s.getPeerCredentials().getUid() != Process.myUid() && s.getPeerCredentials().getUid() != 0) return;   // 0: a machine in root mode
            DataInputStream in = new DataInputStream(s.getInputStream());
            int n = in.readInt();
            if (n < 1 || n > 1 << 20) return;
            byte[] b = new byte[n];
            in.readFully(b);
            String[] words = new String(b, StandardCharsets.UTF_8).split("\0", -1);
            Call c = new Call(app, s, in, Arrays.copyOfRange(words, 1, words.length - 1));
            Command what = COMMANDS.get(words[0]);
            int code;
            try {
                if (what == null) { c.error("There is no command named " + words[0] + ". These exist: " + String.join(", ", COMMANDS.keySet())); code = 64; }
                else code = what.run(c);
            } catch (IOException e) { throw e; }
            catch (Exception | LinkageError | OutOfMemoryError | StackOverflowError e) {   // one failing command must not end the app and every session with it
                Log.w("Bridge", words[0], e); c.error(e.getMessage() == null ? e.toString() : e.getMessage()); code = 1; }
            c.block('x', new byte[]{(byte) code}, 0, 1);
        } catch (EOFException e) { /* it asked nothing */ }
        catch (IOException e) { Log.d("Bridge", "caller went away: " + e.getMessage()); }
    }

    static final class Call {
        final Context app;
        /** The words after the command's name. */
        final String[] args;
        private final LocalSocket s;
        private final InputStream in;
        private final OutputStream out;
        private boolean listening, watched;
        private volatile boolean gone;
        private volatile CountDownLatch waiting;
        private volatile String stopped;

        private Call(Context app, LocalSocket s, InputStream in, String[] args) throws IOException { this.app = app; this.s = s; this.in = in; this.args = args; out = s.getOutputStream(); }

        String arg(int i, String otherwise) { return i < args.length ? args[i] : otherwise; }

        /** The process that asks. */
        int pid() throws IOException { return s.getPeerCredentials().getPid(); }

        /** Whether it has ended, for work that takes long. */
        boolean gone() {
            android.system.StructPollfd p = new android.system.StructPollfd();
            p.fd = s.getFileDescriptor();
            try { return android.system.Os.poll(new android.system.StructPollfd[]{p}, 0) > 0; } catch (android.system.ErrnoException e) { return true; }
        }

        synchronized void block(char kind, byte[] b, int from, int n, FileDescriptor... fds) throws IOException {
            byte[] all = ByteBuffer.allocate(5 + n).put((byte) kind).putInt(n).put(b, from, n).array();
            if (fds.length > 0) s.setFileDescriptorsForSend(fds);
            try { out.write(all); } finally { if (fds.length > 0) s.setFileDescriptorsForSend(null); }
        }

        void print(String line) throws IOException { byte[] b = (line + "\n").getBytes(StandardCharsets.UTF_8); block('o', b, 0, b.length); }

        void write(byte[] b, int from, int n) throws IOException { block('o', b, from, n); }

        void error(String line) throws IOException { byte[] b = (line + "\n").getBytes(StandardCharsets.UTF_8); block('e', b, 0, b.length); }

        int fail(String why) throws IOException { error(why); return 1; }

        /** Hands over a device. text: what the shim needs to know about it. */
        void give(String text, FileDescriptor... fds) throws IOException { byte[] b = text.getBytes(StandardCharsets.UTF_8); block('f', b, 0, b.length, fds); }

        /** Checks that the user lets Linux use this hardware, and asks for Android's permission if that is still missing. Otherwise says why not. */
        boolean may(String part) throws IOException, InterruptedException { String why = refusal(app, part); if (!why.isEmpty()) error(why); return why.isEmpty(); }

        /** What the user types or pipes into the command. */
        InputStream input() throws IOException {
            if (!listening) block('i', new byte[0], 0, 0);
            listening = true;
            return in;
        }

        /** Creates a file under a name that the caller gave, which means what it means in the machine. */
        FileDescriptor create(String path) throws IOException {
            byte[] b = path.getBytes(StandardCharsets.UTF_8);
            block('w', b, 0, b.length);
            int error = in.read();
            if (error < 0) throw new EOFException();
            FileDescriptor[] f = s.getAncillaryFileDescriptors();
            if (error > 0 || f == null) throw new IllegalArgumentException(path + ": " + Os.strerror(error));
            return f[0];
        }

        /** Makes Ctrl+C end only the caller's input, as {@link #untilFinished} notices, so that the command can finish its work. */
        void finishOnInterrupt() throws IOException { block('c', new byte[0], 0, 0); }
        /** The connection itself, for native code that writes blocks to it. Nothing else may be written meanwhile. */
        int fd() throws IOException { return android.os.ParcelFileDescriptor.dup(s.getFileDescriptor()).detachFd(); }

        /** Whether the caller has gone away or ended its input, for commands that wait for something else. */
        boolean over() {
            android.system.StructPollfd p = new android.system.StructPollfd();
            p.fd = s.getFileDescriptor();
            p.events = 0x2000;   // POLLRDHUP
            try { return android.system.Os.poll(new android.system.StructPollfd[]{p}, 0) > 0; } catch (android.system.ErrnoException e) { return true; }
        }
        /** One of the caller's own files: 0 is what it reads, 1 where it writes to. Null when that is a terminal, a pipe or out of reach. */
        ParcelFileDescriptor file(int which) {
            try {
                String at = "/proc/" + s.getPeerCredentials().getPid() + "/fd/" + which;
                if (OsConstants.S_ISREG(Os.stat(at).st_mode)) return ParcelFileDescriptor.open(new File(at), which == 0 ? ParcelFileDescriptor.MODE_READ_ONLY : ParcelFileDescriptor.MODE_READ_WRITE);
            } catch (IOException | ErrnoException e) { /* it goes through the socket then */ }
            return null;
        }

        /** Waits so many ms at most. True: the caller has ended, which is more than the end of its input. */
        boolean gone(int ms) {
            StructPollfd p = new StructPollfd();
            p.fd = s.getFileDescriptor();
            try { return Os.poll(new StructPollfd[]{p}, ms) > 0; } catch (ErrnoException e) { return true; }
        }

        /** Waits until the caller ends or presses Ctrl+C after {@link #finishOnInterrupt}. */
        void untilFinished() { try { while (in.read() >= 0) { } } catch (IOException e) { /* gone */ } }
        /** Waits until the caller ends, for commands that only have to stay around. Leaves its input alone, so it can run beside the thread that reads it. */
        void untilGone() {
            StructPollfd p = new StructPollfd();
            p.fd = s.getFileDescriptor();   // asks for no events: only the end of the connection wakes it
            try { while (p.fd != null && p.fd.valid() && Os.poll(new StructPollfd[]{p}, 60_000) == 0) { } } catch (ErrnoException e) { /* closed */ }
        }

        /** Waits for one of Android's callbacks, at most ms milliseconds (0: as long as it takes). Returns false when the time is over; the caller's end is an IOException. */
        boolean await(CountDownLatch done, long ms) throws IOException, InterruptedException {
            waiting = done;
            if (stopped != null) throw new IllegalStateException(stopped);
            if (!watched) {
                watched = true;
                new Thread(() -> { untilGone(); gone = true; waiting.countDown(); }, "bridge-wait").start();
            }
            if (gone) throw new EOFException("ended while waiting");
            if (ms <= 0) done.await(); else if (!done.await(ms, TimeUnit.MILLISECONDS)) return false;
            if (gone) throw new EOFException("ended while waiting");
            if (stopped != null) throw new IllegalStateException(stopped);
            return true;
        }

        /** Ends the command from another thread, because what it waits for cannot happen any more: await() fails, and the caller reads why. */
        void stop(String why) { stopped = why; CountDownLatch l = waiting; if (l != null) l.countDown(); }

        /**
         * A file as the caller sees it. The app knows its files under other paths than the machine does, so the command opens it and passes it on.
         * Returns null, and says why, if that fails. To be used before input().
         */
        ParcelFileDescriptor file(String path) throws IOException {
            byte[] b = path.getBytes(StandardCharsets.UTF_8);
            block('p', b, 0, b.length);
            int e = in.read();
            if (e < 0) throw new EOFException("ended while opening a file");
            FileDescriptor[] got = s.getAncillaryFileDescriptors();
            if (e != 0 || got == null) { error(path + ": " + Os.strerror(e == 0 ? android.system.OsConstants.EIO : e)); return null; }
            try { return ParcelFileDescriptor.dup(got[0]); } finally { try { Os.close(got[0]); } catch (ErrnoException x) { /* closed */ } }
        }
    }

    /** Why Linux may not use this hardware, or nothing. Asks for Android's permission if that is still missing. */
    static String refusal(Context app, String part) throws InterruptedException {
        Part p = PARTS.get(part);
        if (!p.on(app)) return p.title() + " is switched off in the app, under Settings > Permissions.";
        if (allowed(app, "the " + p.name(), p.permissions())) return "";
        String rough = has(app, Manifest.permission.ACCESS_COARSE_LOCATION) && !has(app, Manifest.permission.ACCESS_FINE_LOCATION) ? " Android then asks about the location. Choose Precise." : "";
        return "Android does not let the app use the " + p.name() + ". Allow it in the app, under Settings > Permissions." + rough;
    }

    // ---- Android's permissions ----

    static boolean has(Context c, String... permissions) {
        for (String p : permissions) if (c.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    /** Makes sure the app has these permissions. Asks the user if needed, and waits for the answer. what: as in "the camera". */
    static boolean allowed(Context c, String what, String... permissions) throws InterruptedException {
        if (has(c, permissions)) return true;
        synchronized (REQUEST_LOCK) {
            if (has(c, permissions)) return true;
            Activity a = VmService.front;
            for (int i = 0; a == null && i < 10; i++) { Thread.sleep(100); a = VmService.front; }   // Android's own question for another program has just closed
            if (a == null) { notice(c, "Linux wants to use " + what, "Open the app and try again to allow it."); return false; }
            Activity asking = a;
            CountDownLatch mine = answer = new CountDownLatch(1);
            asking.runOnUiThread(() -> asking.requestPermissions(permissions, REQUEST));
            mine.await(2, TimeUnit.MINUTES);
        }
        return has(c, permissions);
    }

    private static final Object REQUEST_LOCK = new Object();

    /** Both screens pass Android's answers on to this. */
    static void answered(int request) { CountDownLatch l = answer; if (request == REQUEST && l != null) l.countDown(); }

    static void notice(Context c, String title, String text) {
        PendingIntent open = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PendingIntent.FLAG_IMMUTABLE);
        VmService.channel(c);
        c.getSystemService(NotificationManager.class).notify(3, new Notification.Builder(c, VmService.CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text).setContentIntent(open).setAutoCancel(true).build());
    }
}
