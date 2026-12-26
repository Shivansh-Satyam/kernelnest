package dev.pocketvm.app;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.usb.UsbConfiguration;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * What is plugged into the phone, where Linux programs look for it: in /dev/bus/usb, in /sys/bus/usb and in the kernel's messages about
 * plugging in and out. All devices are listed from the start. Opening one asks the user, through Android. From then on the program talks
 * to the phone's kernel over the descriptor it got, so libusb and everything built on it works as on a PC.
 */
final class Usb {
    /** What native/shim_usb.c asks for when a program wants the kernel's messages. */
    static final String EVENTS = "/dev/usb-events";
    private static final String CHANGED = "hw_usb";
    private static final int GET_SPEED = 0x551F;   // USBDEVFS_GET_SPEED

    /** One device, from plugging in to unplugging. */
    static final class Item {
        final UsbDevice device;
        final int bus, number, port;
        /** All descriptors. Until the user has allowed the device they are put together from what Android tells anyway. */
        volatile byte[] raw;
        volatile String serial;
        /** As in the kernel: 1 low, 2 full, 3 high, 5 and 6 super speed. */
        volatile int speed;
        volatile int configuration;
        private volatile boolean known;

        Item(UsbDevice d, int bus, int number, int port) {
            device = d; this.bus = bus; this.number = number; this.port = port;
            raw = guess(d);
            configuration = d.getConfigurationCount() > 0 ? d.getConfiguration(0).getId() : 0;
            int most = 0;
            for (int i = 0; i < d.getInterfaceCount(); i++) for (int k = 0; k < d.getInterface(i).getEndpointCount(); k++)
                if (d.getInterface(i).getEndpoint(k).getType() == 2) most = Math.max(most, d.getInterface(i).getEndpoint(k).getMaxPacketSize());
            speed = most >= 1024 ? 5 : most >= 512 ? 3 : 2;
        }

        /** As lsusb writes it. */
        String place() { return String.format("%03d/%03d", bus, number); }
        String id() { return String.format("%04x:%04x", device.getVendorId(), device.getProductId()); }
        String name() {
            String maker = device.getManufacturerName(), product = device.getProductName(), all = ((maker == null ? "" : maker.trim() + " ") + (product == null ? "" : product.trim())).trim();
            return all.isEmpty() ? "USB device " + id() : all;
        }

        /** Only an open device tells everything. Returns whether something was new. */
        private boolean learn(Context app, UsbDeviceConnection c) {
            if (known) return false;
            known = true;
            byte[] all = c.getRawDescriptors(), one = new byte[1];
            if (c.controlTransfer(0x80, 8, 0, 0, one, 1, 1000) == 1 && (one[0] & 255) != configuration) { UsbTree.remove(app, this); configuration = one[0] & 255; }
            if (all != null && all.length > 18) raw = all;
            serial = c.getSerial();
            int s = Serial.ioctl(c.getFileDescriptor(), GET_SPEED, null, 0);
            if (s > 0) speed = Math.min(s, 6);
            return true;
        }
    }

    private static final Map<String, Item> ITEMS = new TreeMap<>();
    private static final Set<File> MACHINES = new HashSet<>();
    private static final List<Listener> LISTENERS = new ArrayList<>();
    /** Which program was refused which device. Some try again every second. */
    private static final Set<String> REFUSED = Collections.synchronizedSet(new HashSet<>());
    private static final Object QUESTION = new Object();
    private static HandlerThread thread;
    private static Handler work;
    private static BroadcastReceiver receiver;
    private static SharedPreferences.OnSharedPreferenceChangeListener setting;
    private static int messages = 1000;

    private Usb() {}

    static File nodes(Context c) { return new File(c.getFilesDir(), "hw/usb"); }

    /** Shows the devices to a machine that is about to start. */
    static void attach(Context c, File root, List<String> args) {
        nodes(c).mkdirs();
        new File(root, "dev/bus/usb").mkdirs();
        Collections.addAll(args, "-b", nodes(c) + ":/dev/bus/usb");
        synchronized (ITEMS) { if (MACHINES.add(new File(root, "dev"))) Serial.nodes(MACHINES); }
    }

    /** Begins to follow what is plugged in and out. Nothing of this runs without a machine. */
    static synchronized void start(Context c) {
        if (thread != null) return;
        Context app = c.getApplicationContext();
        thread = new HandlerThread("usb");
        thread.start();
        Handler h = work = new Handler(thread.getLooper());
        receiver = new BroadcastReceiver() { @Override public void onReceive(Context x, Intent i) { look(app); } };
        IntentFilter f = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, f, null, h, Context.RECEIVER_NOT_EXPORTED); else app.registerReceiver(receiver, f, null, h);
        setting = (p, key) -> { if (CHANGED.equals(key)) h.post(() -> look(app)); };
        Ubuntu.prefs(app).registerOnSharedPreferenceChangeListener(setting);
        h.post(() -> {
            synchronized (ITEMS) { for (Item i : new ArrayList<>(ITEMS.values())) remove(app, i); }
            UsbTree.clear(app);
            UsbTree.hub(app, 1, 3);
            look(app);
        });
    }

    static synchronized void stop(Context c) {
        if (thread == null) return;
        Context app = c.getApplicationContext();
        app.unregisterReceiver(receiver);
        Ubuntu.prefs(app).unregisterOnSharedPreferenceChangeListener(setting);
        work.post(() -> {
            synchronized (ITEMS) {
                for (Item i : new ArrayList<>(ITEMS.values())) remove(app, i);
                MACHINES.clear();
                for (Listener l : LISTENERS) l.close();
                LISTENERS.clear();
            }
            REFUSED.clear();
        });
        thread.quitSafely();
        thread = null; work = null; receiver = null; setting = null;
    }

    /** Compares what Android has with what the machines see. */
    private static void look(Context c) {
        synchronized (ITEMS) {
            Map<String, UsbDevice> now = Bridge.PARTS.get("usb").on(c) ? c.getSystemService(UsbManager.class).getDeviceList() : Map.of();
            for (Item i : new ArrayList<>(ITEMS.values())) {
                UsbDevice d = now.get(i.device.getDeviceName());
                if (d == null || d.getVendorId() != i.device.getVendorId() || d.getProductId() != i.device.getProductId()) remove(c, i);
            }
            for (UsbDevice d : new TreeMap<>(now).values()) if (!ITEMS.containsKey(d.getDeviceName())) add(c, d);
        }
    }

    private static void add(Context c, UsbDevice d) {
        String[] at = d.getDeviceName().split("/");
        int bus, number, port = 1;
        try { bus = Integer.parseInt(at[at.length - 2]); number = Integer.parseInt(at[at.length - 1]); } catch (RuntimeException e) { return; }
        // Android does not tell where on the bus a device sits. The lowest free place keeps the name of a device that is plugged in again.
        for (boolean free = false; !free; ) { free = true; for (Item o : ITEMS.values()) if (o.bus == bus && o.port == port) { port++; free = false; } }
        Item i = new Item(d, bus, number, port);
        UsbManager m = c.getSystemService(UsbManager.class);
        if (m.hasPermission(d)) { UsbDeviceConnection con = m.openDevice(d); if (con != null) { i.learn(c, con); con.close(); } }
        ITEMS.put(d.getDeviceName(), i);
        UsbTree.hub(c, bus, i.speed);
        UsbTree.device(c, i);
        tell("add", UsbTree.events(c, i));
        for (UsbTree.Event e : Serial.plugged(c, i, MACHINES)) tell("add", List.of(e));
    }

    private static void remove(Context c, Item i) {
        ITEMS.remove(i.device.getDeviceName());
        for (UsbTree.Event e : Serial.unplugged(c, i, MACHINES)) tell("remove", List.of(e));
        List<UsbTree.Event> all = new ArrayList<>(UsbTree.events(c, i));
        Collections.reverse(all);
        UsbTree.remove(c, i);
        tell("remove", all);
        REFUSED.removeIf(s -> s.startsWith(i.device.getDeviceName() + " "));
    }

    // ---- opening ----

    static int open(Bridge.Call c) throws Exception {
        String at = c.arg(0, "");
        if (at.equals(EVENTS)) return listen(c);
        if (at.startsWith("/dev/tty")) return Serial.open(c);
        if (!c.may("usb")) return OsConstants.EACCES;
        Item i;
        synchronized (ITEMS) { i = ITEMS.get(at); }
        if (i == null) return at.endsWith("/001") ? OsConstants.EACCES : OsConstants.ENODEV;   // 001 is the phone's own socket
        if (!permitted(c, i)) return OsConstants.EACCES;
        UsbDeviceConnection con = c.app.getSystemService(UsbManager.class).openDevice(i.device);
        if (con == null) return OsConstants.ENODEV;
        // The program's descriptor stays as the only one, so the kernel tidies up as soon as the program closes it or ends.
        try (ParcelFileDescriptor p = ParcelFileDescriptor.fromFd(con.getFileDescriptor())) { c.give("", p.getFileDescriptor()); } finally { con.close(); }
        return 0;
    }

    /** Completes what /sys says about a device, once the user has allowed it. */
    private static void learn(Context c, Item i) {
        if (i == null || i.known) return;
        UsbDeviceConnection con = c.getSystemService(UsbManager.class).openDevice(i.device);
        if (con == null) return;
        synchronized (ITEMS) { if (ITEMS.get(i.device.getDeviceName()) == i && i.learn(c, con)) UsbTree.device(c, i); }
        con.close();
    }

    /** For a program in a machine: one that was refused is not asked for again until it is started again. */
    static boolean permitted(Bridge.Call c, Item i) throws IOException, InterruptedException {
        String who = i.device.getDeviceName() + " " + c.pid();
        if (!c.app.getSystemService(UsbManager.class).hasPermission(i.device)) {
            if (REFUSED.contains(who)) return false;
            if (!ask(c.app, i.device)) {
                if (VmService.front != null) REFUSED.add(who);
                c.error(VmService.front == null ? "Android can only ask you while the app is open. Open it and try again." : "The device was not allowed. Start the program again to be asked again.");
                return false;
            }
        }
        learn(c.app, i);
        return true;
    }

    /** Asks the user through Android and waits for the answer. */
    private static boolean ask(Context c, UsbDevice d) throws InterruptedException {
        UsbManager m = c.getSystemService(UsbManager.class);
        synchronized (QUESTION) {
            for (int i = 0; i < 10 && VmService.front == null && !m.hasPermission(d); i++) Thread.sleep(100);   // Android's last question has just closed
            if (m.hasPermission(d)) return true;
            if (VmService.front == null) {
                String name = d.getProductName() == null ? "a USB device" : d.getProductName();
                Bridge.notice(c, "Linux wants to use " + name, "Open the app and try again to allow it.");
                return false;
            }
            CountDownLatch answer = new CountDownLatch(1);
            String action = c.getPackageName() + ".USB_ANSWER";
            BroadcastReceiver r = new BroadcastReceiver() { @Override public void onReceive(Context x, Intent i) { answer.countDown(); } };
            if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(r, new IntentFilter(action), Context.RECEIVER_NOT_EXPORTED); else c.registerReceiver(r, new IntentFilter(action));
            try {
                m.requestPermission(d, PendingIntent.getBroadcast(c, 0, new Intent(action).setPackage(c.getPackageName()), PendingIntent.FLAG_IMMUTABLE));
                // Android's question is a screen of its own. Someone who left it and came back to the app cannot see it any more.
                boolean asked = false;
                for (int i = 0, back = 0; i < 240 && back < 4 && !answer.await(500, TimeUnit.MILLISECONDS); i++) {
                    if (VmService.front == null) { asked = true; back = 0; } else if (asked) back++;
                }
            } catch (IllegalArgumentException e) { return false; }   // unplugged in this moment
            finally { c.unregisterReceiver(r); }
        }
        return m.hasPermission(d);
    }

    /** Opens a device by Android's name for it, by its place such as 001/002, or by its ID such as 1209:0001. Asks the user if needed. Null if it is gone or refused. */
    static UsbDeviceConnection connect(Context c, String which) {
        UsbManager m = c.getSystemService(UsbManager.class);
        UsbDevice d = find(m.getDeviceList().values(), which);
        try {
            if (d == null || !ask(c, d)) return null;
            Item i;
            synchronized (ITEMS) { i = ITEMS.get(d.getDeviceName()); }
            learn(c, i);
            return m.openDevice(d);
        } catch (InterruptedException | IllegalArgumentException e) { return null; }
    }

    static UsbDevice find(Collection<UsbDevice> all, String which) {
        for (UsbDevice d : all) if (d.getDeviceName().equals(which) || d.getDeviceName().endsWith("/" + which) || String.format("%04x:%04x", d.getVendorId(), d.getProductId()).equalsIgnoreCase(which)) return d;
        return null;
    }

    /** The descriptors as far as Android tells them without permission: complete for finding and using interfaces, without the notes for special drivers. */
    private static byte[] guess(UsbDevice d) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        int release = 0x100;
        try { String[] v = d.getVersion().split("\\."); release = Integer.parseInt(v[0], 16) << 8 | Integer.parseInt(v[1], 16); } catch (RuntimeException e) { /* some devices have none */ }
        bytes(all, 18, 1, 0, 2, d.getDeviceClass(), d.getDeviceSubclass(), d.getDeviceProtocol(), 64, d.getVendorId(), d.getVendorId() >> 8, d.getProductId(), d.getProductId() >> 8,
                release, release >> 8, d.getManufacturerName() == null ? 0 : 1, d.getProductName() == null ? 0 : 2, 0, d.getConfigurationCount());
        for (int i = 0; i < d.getConfigurationCount(); i++) {
            UsbConfiguration f = d.getConfiguration(i);
            ByteArrayOutputStream in = new ByteArrayOutputStream();
            Set<Integer> numbers = new HashSet<>();
            for (int k = 0; k < f.getInterfaceCount(); k++) {
                UsbInterface n = f.getInterface(k);
                numbers.add(n.getId());
                bytes(in, 9, 4, n.getId(), n.getAlternateSetting(), n.getEndpointCount(), n.getInterfaceClass(), n.getInterfaceSubclass(), n.getInterfaceProtocol(), 0);
                for (int e = 0; e < n.getEndpointCount(); e++) {
                    UsbEndpoint p = n.getEndpoint(e);
                    bytes(in, 7, 5, p.getAddress(), p.getAttributes(), p.getMaxPacketSize(), p.getMaxPacketSize() >> 8, p.getInterval());
                }
            }
            int size = in.size() + 9;
            bytes(all, 9, 2, size, size >> 8, numbers.size(), f.getId(), 0, 0x80 | (f.isSelfPowered() ? 0x40 : 0) | (f.isRemoteWakeup() ? 0x20 : 0), f.getMaxPower() / 2);
            all.write(in.toByteArray(), 0, in.size());
        }
        return all.toByteArray();
    }

    private static void bytes(ByteArrayOutputStream to, int... all) { for (int b : all) to.write(b); }

    // ---- the kernel's messages about plugging in and out ----

    /** A program that listens. native/shim_usb.c makes its end look like the netlink socket that Android denies. */
    private static final class Listener {
        final FileDescriptor end;
        /** 1: wants the kernel's words. 2: wants those of udev. 0: has not said yet. */
        int group;

        Listener(FileDescriptor end) { this.end = end; }

        void close() { try { Os.close(end); } catch (ErrnoException e) { /* closed */ } }

        /** Returns false when the program is gone. */
        boolean send(byte[] kernel, byte[] udev) {
            byte[] one = new byte[1];
            try { while (Os.read(end, one, 0, 1) == 1) group = one[0]; }
            catch (ErrnoException e) { if (e.errno != OsConstants.EAGAIN) return false; } catch (IOException e) { return false; }
            byte[] b = group == 1 ? kernel : udev;
            if (group == 0 || b == null) return !gone();
            try { Os.write(end, b, 0, b.length); }
            catch (ErrnoException e) { return e.errno == OsConstants.EAGAIN; } catch (IOException e) { return false; }
            return true;
        }

        boolean gone() {
            StructPollfd p = new StructPollfd();
            p.fd = end;
            try { return Os.poll(new StructPollfd[]{p}, 0) > 0; } catch (ErrnoException e) { return true; }
        }
    }

    private static int listen(Bridge.Call c) throws IOException, ErrnoException {
        FileDescriptor mine = new FileDescriptor(), theirs = new FileDescriptor();
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_SEQPACKET, 0, mine, theirs);
        Os.fcntlInt(mine, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC);
        Os.fcntlInt(mine, OsConstants.F_SETFL, OsConstants.O_NONBLOCK);   // a program that does not read misses messages, as on a PC
        Listener l = new Listener(mine);
        synchronized (ITEMS) {
            for (Iterator<Listener> i = LISTENERS.iterator(); i.hasNext(); ) { Listener o = i.next(); if (o.gone()) { o.close(); i.remove(); } }
            LISTENERS.add(l);
        }
        try { c.give("", theirs); } finally { Os.close(theirs); }
        return 0;
    }

    private static void tell(String action, List<UsbTree.Event> events) {
        if (LISTENERS.isEmpty()) return;
        for (UsbTree.Event e : events) {
            String all = "ACTION=" + action + "\0DEVPATH=/" + e.path() + "\0SUBSYSTEM=" + e.subsystem() + "\0" + e.text().trim().replace('\n', '\0') + "\0SEQNUM=" + messages++ + "\0";
            byte[] kernel = (action + "@/" + e.path() + "\0" + all).getBytes(StandardCharsets.UTF_8);
            // udev writes the device's path in /dev in full.
            byte[] text = all.replace("\0DEVNAME=", "\0DEVNAME=/dev/").getBytes(StandardCharsets.UTF_8);
            String type = "";
            for (String s : e.text().split("\n")) if (s.startsWith("DEVTYPE=")) type = s.substring(8);
            byte[] udev = ByteBuffer.allocate(40 + text.length).put("libudev\0".getBytes(StandardCharsets.UTF_8)).putInt(0xFEEDCAFE)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(40).putInt(40).putInt(text.length)
                    .order(java.nio.ByteOrder.BIG_ENDIAN).putInt(hash(e.subsystem())).putInt(type.isEmpty() ? 0 : hash(type)).putLong(0).put(text).array();
            for (Iterator<Listener> i = LISTENERS.iterator(); i.hasNext(); ) { Listener l = i.next(); if (!l.send(kernel, udev)) { l.close(); i.remove(); } }
        }
    }

    /** MurmurHash2, by which programs tell the kernel what they want to hear about. */
    private static int hash(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        int m = 0x5BD1E995, h = b.length, i = 0;
        for (; i + 4 <= b.length; i += 4) {
            int k = (b[i] & 255 | (b[i + 1] & 255) << 8 | (b[i + 2] & 255) << 16 | b[i + 3] << 24) * m;
            h = h * m ^ (k ^ k >>> 24) * m;
        }
        for (int k = b.length - 1; k >= i; k--) h ^= (b[k] & 255) << 8 * (k - i);
        if (i < b.length) h *= m;
        h = (h ^ h >>> 13) * m;
        return h ^ h >>> 15;
    }

    // ---- vm-usb ----

    private static final String HELP = """
            vm-usb list                      what is plugged into the phone
            vm-usb info DEVICE               all about one device
            vm-usb allow DEVICE              asks Android for it now, instead of when a program opens it
            vm-usb serial [DEVICE] [SPEED]   talks to a serial adapter or board, at 115200 unless you say otherwise
            DEVICE is a place such as 001/002, an ID such as 1209:0001, or for serial also a port such as ttyUSB0.
            Programs find the devices as usual: lsusb, adb, fastboot, screen /dev/ttyUSB0 115200, esptool.""";

    static int run(Bridge.Call c) throws Exception {
        String what = c.arg(0, "list"), which = c.arg(1, "");
        if (what.equals("help") || what.equals("-h") || what.equals("--help")) { c.print(HELP); return 0; }
        if (!List.of("list", "info", "allow", "serial").contains(what)) { c.error("vm-usb does not know \"" + what + "\".\n" + HELP); return 64; }
        if (!c.may("usb")) return 1;
        if (!c.app.getPackageManager().hasSystemFeature("android.hardware.usb.host")) return c.fail("This phone cannot use USB devices.");
        look(c.app);
        if (what.equals("serial")) return Serial.terminal(c);
        Collection<Item> all;
        synchronized (ITEMS) { all = new ArrayList<>(ITEMS.values()); }
        if (all.isEmpty()) { c.print("Nothing is plugged in. Most devices need a USB adapter (OTG) or a hub to fit the phone."); return what.equals("list") ? 0 : 1; }
        UsbManager m = c.app.getSystemService(UsbManager.class);
        if (what.equals("list")) {
            c.print("DEVICE   ID         PORT          NAME");
            for (Item i : all) c.print(String.format("%s  %s  %-12s  %s%s", i.place(), i.id(), Serial.ports(i), i.name(), m.hasPermission(i.device) ? "" : " (not allowed yet)"));
            return 0;
        }
        UsbDevice d = which.isEmpty() && all.size() == 1 ? all.iterator().next().device : find(all.stream().map(i -> i.device).collect(java.util.stream.Collectors.toList()), which);
        if (d == null) return c.fail(which.isEmpty() ? "Say which one, such as: vm-usb " + what + " " + all.iterator().next().place() : "There is no device " + which + ". See vm-usb list.");
        if (what.equals("allow")) {
            if (!ask(c.app, d)) return c.fail(VmService.front == null ? "Android can only ask you while the app is open. Open it and try again." : "It was not allowed.");
            UsbDeviceConnection con = connect(c.app, d.getDeviceName());
            if (con != null) con.close();
            c.print("Programs can use it until you unplug it.");
            return 0;
        }
        for (Item i : all) if (i.device == d) c.print(UsbTree.text(i, m.hasPermission(d), Serial.ports(i)));
        return 0;
    }
}
