package dev.pocketvm.app;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Serial adapters and boards as /dev/ttyUSB0 and /dev/ttyACM0. Android has no drivers for them that an app could use, so the app drives
 * the chip (SerialChip) and programs get a pseudo terminal, which behaves like a serial port in nearly everything. What it lacks, such as
 * the speed on the wire and the DTR and RTS lines, reaches the app through native/shim_serial.c. native/serial.c moves the data.
 */
final class Serial {
    static { System.loadLibrary("vmserial"); }

    private static final int TCGETS = 0x5401, TCSETS = 0x5402, CLOSED = 0, GONE = 2;
    /** Marks a terminal as a serial port, in a place where a terminal keeps nothing. The same in native/shim_serial.c. */
    private static final int MARK = 0xA0;
    /** Where native/serial.c counts. */
    private static final int LINES = 0, QUIT = 12, DROP = 13, HELD = 14;

    private static final Map<String, Port> PORTS = new TreeMap<>();

    private Serial() {}

    static native int ioctl(int fd, int request, byte[] buffer, int value);
    private static native boolean pending(ByteBuffer shared, int tty);
    private static native int pump(ByteBuffer shared, int usb, int tty, int wake, int in, int out, int packet, int notes, int notesSize, int kind);

    // ---- plugging in and out ----

    /** Puts files for the ports into the machines' /dev, and removes those of ports that are gone. */
    static void nodes(Set<File> machines) {
        synchronized (PORTS) {
            for (File dev : machines) {
                String[] old = dev.list();
                if (old != null) for (String s : old) if (s.matches("tty(USB|ACM)\\d+") && !PORTS.containsKey(s)) new File(dev, s).delete();
                for (Port p : PORTS.values()) try { new File(dev, p.name).createNewFile(); } catch (IOException e) { Log.w("Serial", p.name, e); }
            }
        }
    }

    static List<UsbTree.Event> plugged(Context c, Usb.Item i, Set<File> machines) {
        List<UsbTree.Event> all = new ArrayList<>();
        synchronized (PORTS) {
            for (SerialChip.Place at : SerialChip.find(i.device)) {
                int index = 0, id = 1;
                while (PORTS.containsKey((at.standard() ? "ttyACM" : "ttyUSB") + index)) index++;
                for (boolean free = false; !free; ) { free = true; for (Port o : PORTS.values()) if (o.id == id) { id++; free = false; } }
                Port p = new Port(i, at, index, id);
                p.folder = UsbTree.port(c, i, at.control().getId(), p.name, at.standard() ? null : at.driver(), at.number(), index);
                PORTS.put(p.name, p);
                all.add(UsbTree.event(c, p.folder, "tty"));
            }
        }
        if (!all.isEmpty()) nodes(machines);
        return all;
    }

    static List<UsbTree.Event> unplugged(Context c, Usb.Item i, Set<File> machines) {
        List<UsbTree.Event> all = new ArrayList<>();
        synchronized (PORTS) {
            for (Port p : new ArrayList<>(PORTS.values())) if (p.item == i) {
                PORTS.remove(p.name);
                all.add(UsbTree.event(c, p.folder, "tty"));
                UsbTree.unport(c, p.folder, p.name, p.at.standard() ? 166 : 188, p.index);
                p.gone();
            }
        }
        if (!all.isEmpty()) nodes(machines);
        return all;
    }

    /** The ports of a device, such as "/dev/ttyUSB0", or "". */
    static String ports(Usb.Item i) {
        StringBuilder s = new StringBuilder();
        synchronized (PORTS) { for (Port p : PORTS.values()) if (p.item == i) s.append(s.length() > 0 ? ", " : "").append("/dev/").append(p.name); }
        return s.toString();
    }

    // ---- one port ----

    private static final class Port {
        final Usb.Item item;
        final SerialChip.Place at;
        final String name;
        final int index, id;
        String folder;
        /** What native/serial.c and Java tell each other while the port is open. */
        private final ByteBuffer shared = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder());
        /** The app's end of the terminal. It outlives the programs, so that what "stty" has set is still there for the next one. */
        private ParcelFileDescriptor master;
        private String terminal;
        private SerialChip.Settings settings;
        private UsbDeviceConnection link;
        private SerialChip chip;
        private ParcelFileDescriptor wake, waker;
        private volatile boolean gone;
        private boolean hangUp, exclusive, quick;
        /** The process that has locked the port with flock. */
        private int locker;

        Port(Usb.Item item, SerialChip.Place at, int index, int id) { this.item = item; this.at = at; this.index = index; this.id = id; name = (at.standard() ? "ttyACM" : "ttyUSB") + index; }

        /** For one more program. The chip only works while at least one has the port open. */
        synchronized FileDescriptor open(Context c, boolean root) throws ErrnoException, IOException {
            if (gone) throw new ErrnoException(name, OsConstants.ENODEV);
            if (exclusive && link != null && !root) throw new ErrnoException(name, OsConstants.EBUSY);
            if (master == null) terminal();
            FileDescriptor end = Os.open(terminal, OsConstants.O_RDWR | OsConstants.O_NOCTTY | OsConstants.O_CLOEXEC, 0);
            try { if (link == null) begin(c); } catch (ErrnoException | IOException | RuntimeException e) { Os.close(end); throw e; }
            return end;
        }

        private void terminal() throws ErrnoException, IOException {
            FileDescriptor f = Os.open("/dev/ptmx", OsConstants.O_RDWR | OsConstants.O_NOCTTY | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0);
            try (ParcelFileDescriptor p = ParcelFileDescriptor.dup(f)) {
                byte[] t = new byte[36], number = new byte[4];
                ioctl(p.getFd(), 0x40045431, number, 0);   // TIOCSPTLCK: unlocks it
                if (ioctl(p.getFd(), 0x80045430, number, 0) < 0 || ioctl(p.getFd(), TCGETS, t, 0) < 0) throw new IOException("Android gives no terminal");
                terminal = "/dev/pts/" + ByteBuffer.wrap(number).order(ByteOrder.nativeOrder()).getInt();
                // As a serial port begins under Linux, but without an echo: it would send everything back to the device.
                ByteBuffer.wrap(t).order(ByteOrder.nativeOrder()).putInt(8, 0xCBD).putInt(12, 0x8A33);
                t[34] = (byte) (MARK | 3);
                t[35] = (byte) id;
                ioctl(p.getFd(), TCSETS, t, 0);
                master = ParcelFileDescriptor.dup(f);
            } finally { Os.close(f); }
            settings = new SerialChip.Settings(9600, 8, 0, 0, false, true, false, 0x11, 0x13);
            hangUp = true;
        }

        private void begin(Context c) throws ErrnoException, IOException {
            UsbDeviceConnection l = c.getSystemService(UsbManager.class).openDevice(item.device);
            if (l == null) throw new ErrnoException(name, OsConstants.ENODEV);
            try {
                // "true" takes the port away from a driver of the phone's own kernel.
                if (!l.claimInterface(at.control(), true) || at.data() != at.control() && !l.claimInterface(at.data(), true)) throw new ErrnoException(name, OsConstants.EBUSY);
                SerialChip s = SerialChip.of(at, l);
                s.open();
                ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                wake = pipe[0]; waker = pipe[1];
                for (int i = 0; i <= HELD; i++) shared.putInt(4 * i, 0);
                if (at.standard()) shared.putInt(4 * LINES, SerialChip.CTS);   // the standard has no word for this one: always ready
                if (at.kind() == 4) s.patience(quick ? 1 : patience(c));
                if (settings.speed() > 0) { s.set(settings); s.dtr = s.rts = true; }
                s.lines();
                chip = s; link = l;
            } catch (ErrnoException | IOException | RuntimeException e) { l.close(); throw e; }
            new Thread(this::work, name).start();
        }

        /** Programs for robots write a number here to hear from the device sooner. */
        private int patience(Context c) {
            try { return Math.min(255, Math.max(1, Integer.parseInt(new String(Files.readAllBytes(new File(Devices.sys(c), new File(folder).getParentFile().getParent() + "/latency_timer").toPath())).trim()))); }
            catch (IOException | NumberFormatException e) { return 16; }
        }

        private void work() {
            for (;;) {
                int why = pump(shared, link.getFileDescriptor(), master.getFd(), wake.getFd(), at.in().getAddress(), at.out().getAddress(), at.in().getMaxPacketSize(),
                        at.notes() == null ? 0 : at.notes().getAddress(), at.notes() == null ? 0 : at.notes().getMaxPacketSize(), at.kind());
                if (why == CLOSED && !gone) settle();
                synchronized (this) {
                    if (why == CLOSED && !gone && !left()) continue;   // another program has opened it in this moment
                    end(why == GONE);
                    return;
                }
            }
        }

        /** Whether no program has it open any more. */
        private boolean left() {
            StructPollfd p = new StructPollfd();
            p.fd = master.getFileDescriptor();
            try { return Os.poll(new StructPollfd[]{p}, 0) > 0 && (p.revents & OsConstants.POLLHUP) != 0; } catch (ErrnoException e) { return true; }
        }

        /** lost: the device no longer answers. */
        private void end(boolean lost) {
            if (!lost && hangUp) { chip.dtr = chip.rts = false; chip.lines(); }
            if (!lost) chip.close();
            link.releaseInterface(at.data());
            if (at.data() != at.control()) link.releaseInterface(at.control());
            link.close();
            try { wake.close(); waker.close(); } catch (IOException e) { /* closed */ }
            link = null; chip = null; exclusive = false; locker = 0;
            if (lost || gone) forget();
        }

        /** Programs that still have the port open find that it has hung up, as when an adapter is pulled out of a PC. */
        private void forget() { if (master != null) try { master.close(); } catch (IOException e) { /* closed */ } master = null; }

        void gone() {
            gone = true;
            synchronized (this) { if (link == null) forget(); else wake(QUIT, 1); }
        }

        private void wake(int what, int value) {
            shared.putInt(4 * what, value);
            try { Os.write(waker.getFileDescriptor(), new byte[1], 0, 1); } catch (ErrnoException | IOException e) { /* it is awake */ }
        }

        /** Waits until everything that was written has left the chip. */
        private void drain(Bridge.Call c) throws InterruptedException {
            for (int i = 0; ; i++) {
                synchronized (this) { if (link == null || !pending(shared, master.getFd())) break; }
                if (i > 200 && c.gone()) return;   // killed while the other side takes nothing
                Thread.sleep(i < 20 ? 1 : i < 200 ? 4 : 100);
            }
            settle();
        }

        private void settle() {
            SerialChip s = chip;
            if (s == null) return;
            try {
                if (s.memory() > 0) Thread.sleep(Math.min(1000, 10_000L * s.memory() / Math.max(300, settings.speed())));
                for (int i = 0; i < 1000 && s.sending(); i++) Thread.sleep(2);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        /** flock: 1 is shared, 2 exclusive, 4 at once or not at all, 8 no longer. A lock lasts as long as the process that took it has the port open. */
        private String lock(Bridge.Call c, int how) throws Exception {
            for (;;) {
                synchronized (this) {
                    if (link == null) return null;
                    boolean own = locker == c.pid();
                    if ((how & 8) != 0) { if (own) locker = 0; return ""; }
                    if (own || !holds(locker)) { locker = (how & 2) != 0 ? c.pid() : 0; return ""; }
                }
                if ((how & 4) != 0) throw new ErrnoException(name, OsConstants.EAGAIN);
                if (c.gone()) return null;
                Thread.sleep(100);
            }
        }

        private boolean holds(int pid) {
            String[] files = pid == 0 ? null : new File("/proc/" + pid + "/fd").list();
            if (files != null) for (String f : files) try { if (Os.readlink("/proc/" + pid + "/fd/" + f).equals(terminal)) return true; } catch (ErrnoException e) { /* just closed */ }
            return false;
        }

        /** What a program asks of its open port, through native/shim_serial.c. Returns the answer, or null when the port has hung up. */
        private String ask(Bridge.Call c, String what) throws Exception {
            switch (what) {   // these may take a while, and others must be able to go on
                case "drain" -> { drain(c); return link == null ? null : ""; }
                case "pause" -> {
                    drain(c);
                    synchronized (this) { if (link == null) return null; chip.pause(true); }
                    Thread.sleep(Math.min(10_000, Math.max(1, number(c, 2))));
                    synchronized (this) { if (link == null) return null; chip.pause(false); }
                    return "";
                }
                case "wait" -> { return await(c); }
                case "lock" -> { return lock(c, number(c, 2)); }
                case "set", "hold" -> { if (number(c, 2) > 0) drain(c); }
            }
            synchronized (this) {
                if (link == null) return null;
                int n = number(c, 2);
                switch (what) {
                    case "set" -> {
                        if (n == 2) wake(DROP, 1);
                        set(number(c, 3), number(c, 4), number(c, 5), number(c, 6), number(c, 7));
                    }
                    case "speed" -> { return "" + settings.speed(); }
                    case "lines" -> { int l = chip.read(); return "" + ((l < 0 ? shared.getInt(4 * LINES) : l) | (chip.dtr ? SerialChip.DTR : 0) | (chip.rts ? SerialChip.RTS : 0)); }
                    case "raise", "lower" -> {
                        if ((n & SerialChip.DTR) != 0) chip.dtr = what.equals("raise");
                        if ((n & SerialChip.RTS) != 0) chip.rts = what.equals("raise");
                        chip.lines();
                    }
                    case "put" -> { chip.dtr = (n & SerialChip.DTR) != 0; chip.rts = (n & SerialChip.RTS) != 0; chip.lines(); }
                    case "hold" -> chip.pause(n > 0);
                    case "drop" -> { wake(DROP, 1); for (int i = 0; i < 50 && shared.getInt(4 * DROP) != 0; i++) Thread.sleep(1); }
                    case "stop" -> wake(HELD, n);
                    case "mine" -> { if (n < 2) exclusive = n > 0; return exclusive ? "1" : "0"; }
                    case "quick" -> { if (n < 2) { quick = n > 0; if (at.kind() == 4) chip.patience(quick ? 1 : 16); } return (quick ? "1 " : "0 ") + index; }
                    case "counts" -> { StringBuilder s = new StringBuilder(); for (int i = 1; i <= 10; i++) s.append(shared.getInt(4 * i)).append(' '); return s.toString(); }
                    default -> throw new ErrnoException(what, OsConstants.EINVAL);
                }
                return "";
            }
        }

        /** The numbers are those of Linux's termios. */
        private void set(int input, int control, int speed, int start, int stop) {
            boolean odd = (control & 0x200) != 0, stick = (control & 0x40000000) != 0, two = (control & 0x40) != 0;
            int bits = 5 + (control >> 4 & 3), parity = (control & 0x100) == 0 ? 0 : stick ? odd ? 3 : 4 : odd ? 1 : 2;
            boolean hung = settings.speed() == 0;
            SerialChip.Settings old = settings;
            settings = new SerialChip.Settings(speed, bits, parity, !two ? 0 : bits == 5 ? 1 : 2, control < 0, (input & 0x400) != 0, (input & 0x1000) != 0, start, stop);
            hangUp = (control & 0x400) != 0;
            if (speed > 0 && !settings.equals(old)) chip.set(settings);   // some chips lose characters each time
            if (hung == speed > 0) { chip.dtr = chip.rts = speed > 0; chip.lines(); }   // speed 0 means to hang up
        }

        /** Waits until one of these input lines changes. */
        private String await(Bridge.Call c) throws InterruptedException {
            int mask = number(c, 2), first = 0;
            int[] lines = {SerialChip.CTS, SerialChip.DSR, SerialChip.RING, SerialChip.CARRIER};
            for (int i = 0; ; i++) {
                int now;
                synchronized (this) {
                    if (link == null) return null;
                    now = chip.read();
                    if (now >= 0) now &= mask;
                    else { now = 0; for (int k = 0; k < 4; k++) if ((mask & lines[k]) != 0) now += shared.getInt(4 + 4 * k); }   // how often each has changed
                }
                if (i == 0) first = now;
                if (now != first) return "";
                if (i % 20 == 19 && c.gone()) return null;
                Thread.sleep(10);
            }
        }
    }

    // ---- requests from programs ----

    private static int number(Bridge.Call c, int i) { return (int) Long.parseLong(c.arg(i, "0")); }

    static int open(Bridge.Call c) throws Exception {
        String at = c.arg(0, "");
        boolean own = at.startsWith("/dev/tty:");   // a port that is open already, by its number
        Port p = null;
        synchronized (PORTS) { if (own) { for (Port o : PORTS.values()) if (("/dev/tty:" + o.id).equals(at)) p = o; } else p = PORTS.get(at.substring(5)); }
        try {
            if (own) {
                String answer = p == null ? null : p.ask(c, c.arg(1, ""));
                if (answer == null) return OsConstants.EIO;
                c.give(answer);
                return 0;
            }
            if (!c.may("usb")) return OsConstants.EACCES;
            if (p == null) return OsConstants.ENODEV;
            if (!Usb.permitted(c, p.item)) return OsConstants.EACCES;
            FileDescriptor end = p.open(c.app, c.arg(1, "").equals("root"));
            try { c.give("", end); } finally { Os.close(end); }
            return 0;
        } catch (ErrnoException e) { return e.errno; }
    }

    // ---- vm-usb serial ----

    static int terminal(Bridge.Call c) throws Exception {
        String which = c.arg(1, ""), speed = c.arg(2, "115200");
        Port p = null;
        synchronized (PORTS) {
            if (which.matches("\\d+") && c.args.length == 2) { speed = which; which = ""; }
            for (Port o : PORTS.values()) if (p == null && (which.isEmpty() || which.equals(o.name) || which.equals("/dev/" + o.name) || Usb.find(List.of(o.item.device), which) != null)) p = o;
        }
        if (p == null) return c.fail(which.isEmpty() ? "Nothing with a serial port is plugged in. See vm-usb list." : which + " is not plugged in or has no serial port. See vm-usb list.");
        if (!speed.matches("\\d{2,8}")) return c.fail("The speed is a number, such as 9600 or 115200.");
        if (!Usb.permitted(c, p.item)) return 1;
        FileDescriptor f;
        try { f = p.open(c.app, true); } catch (ErrnoException | IOException e) { return c.fail("/dev/" + p.name + " did not open. Unplug it, plug it in again and try once more."); }
        try (ParcelFileDescriptor end = ParcelFileDescriptor.dup(f)) {
            Os.close(f);
            byte[] t = new byte[36];
            ioctl(end.getFd(), TCGETS, t, 0);
            ByteBuffer b = ByteBuffer.wrap(t).order(ByteOrder.nativeOrder());
            b.putInt(0, 0).putInt(4, 0).putInt(12, 0);   // everything as it comes
            t[17 + 5] = 0; t[17 + 6] = 1;
            ioctl(end.getFd(), TCSETS, t, 0);
            synchronized (p) { if (p.link != null) p.set(0, 0xCB0, Integer.parseInt(speed), 0x11, 0x13); }
            c.error("Connected to /dev/" + p.name + " at " + speed + ". Ctrl+] ends it.");
            c.block('r', new byte[0], 0, 0);
            FileInputStream in = new FileInputStream(end.getFileDescriptor());
            FileOutputStream out = new FileOutputStream(end.getFileDescriptor());
            boolean[] done = {false};
            new Thread(() -> {
                byte[] some = new byte[4096];
                try { for (int n; (n = in.read(some)) > 0; ) c.write(some, 0, n); } catch (IOException e) { /* unplugged, or the user is gone */ }
                if (!done[0]) try { c.error("\r\nThe device is no longer there.\r"); c.block('x', new byte[]{1}, 0, 1); } catch (IOException e) { /* gone too */ }
            }, "serial-shows").start();
            InputStream keys = c.input();
            byte[] some = new byte[1024];
            for (int n; (n = keys.read(some)) >= 0; ) {
                int stop = 0;
                while (stop < n && some[stop] != 0x1D) stop++;
                out.write(some, 0, stop);
                if (stop < n) { done[0] = true; return 0; }
            }
            Thread.sleep(1000);   // the input was a file or a pipe: leave time for the answer
            done[0] = true;
            return 0;
        } catch (IOException e) { return 1; }
    }
}
