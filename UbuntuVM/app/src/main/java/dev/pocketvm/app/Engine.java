package dev.pocketvm.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Network;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import org.json.JSONException;
import org.json.JSONObject;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.IntConsumer;
import java.util.zip.GZIPInputStream;

/**
 * The real virtual machine: QEMU emulates a whole computer in which a machine runs with a Linux kernel of its own. Android offers apps no hardware
 * help for that, so it is several times slower than PRoot, but everything a kernel can do works: raw packets, drivers, modules, services.
 *
 * <p>Two kinds of machines use it. Volt always does: its kernel comes with the app and its files are in one disk image. The others can: they bring
 * their own kernel as a package and keep their folder, which the guest sees over 9p (native/engine.c makes its files look like root's) after
 * native/vm-init.c has started from a small memory disk made here.
 */
final class Engine {
    private static final String DISK = "disk.img";
    /** The app's own scripts in /usr/local/bin that only help under PRoot. With its own kernel a machine uses the system's programs of these names. */
    private static final String PROOT_ONLY = "nmap,bwrap";
    /** What the guest needs before it can reach its folder. Its own tools load the rest. */
    private static final Set<String> FIRST_MODULES = new LinkedHashSet<>(List.of("virtio_pci", "virtio_console", "9pnet_virtio", "9p", "virtio_net"));
    /** What QEMU itself needs beside the guest's memory, in MB. The first part is room for translated code. */
    private static final int CODE_MB = 128, OVERHEAD_MB = CODE_MB + 160;
    static final int TERMINALS = 4;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** The one that runs, or null. Only one can, as only one machine is on at a time. */
    static volatile Engine now;

    final File root;
    TerminalSession session;
    /** Set once a shell can be used, and once the guest has said that it is going off. */
    volatile boolean ready, over;
    /** A command to type for the user once the shell is there. */
    String first;
    /** Why the guest could not start, in its own words. */
    volatile String failure;
    private final Context c;
    private final File run;
    private final Ubuntu.Launch launch;
    private final List<Runnable> whenOff = new ArrayList<>();
    private final TerminalSession[] more = new TerminalSession[TERMINALS];
    private final Map<String, Attached> usb = Collections.synchronizedMap(new LinkedHashMap<>());
    private final ConnectivityManager.NetworkCallback network = new ConnectivityManager.NetworkCallback() {
        @Override public void onLinkPropertiesChanged(Network n, LinkProperties p) { servers(); }
    };
    /** Offers the guest what is plugged into the phone, and takes away what is unplugged. */
    private final BroadcastReceiver plugged = new BroadcastReceiver() {
        @Override public void onReceive(Context x, Intent i) {
            UsbDevice d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d == null) return;
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(i.getAction())) { if (test == Test.NO && ready && VmService.ui != null) VmService.ui.offerUsb(d); }
            else new Thread(() -> detach(d.getDeviceName()), "engine-usb").start();
        }
    };
    private volatile OutputStream control;
    private Qmp qmp;
    private boolean stopping;
    private String told = "";

    /** A USB device in the guest, with what has to stay open for it. */
    private record Attached(UsbDeviceConnection connection, int set) {}

    /**
     * A start of Volt for things that nobody trusts. What it writes goes into a temporary file that has no name and is gone afterwards; the phone's files, USB
     * devices and opened ports stay out. OFFLINE also cuts the network off inside the engine, where nothing in the guest can change it.
     */
    enum Test { NO, OFFLINE, ONLINE }
    Test test = Test.NO;

    /** Whether a safe test is running. */
    static boolean testing() { Engine e = now; return e != null && e.test != Test.NO; }

    private Engine(Context c, File root, File run, Ubuntu.Launch launch) { this.c = c; this.root = root; this.run = run; this.launch = launch; }

    // ---- Which machines ----

    /** Whether this machine is Volt, which only runs here. */
    static boolean volt(File root) { return new File(root, DISK).exists(); }

    /** Whether the app carries Volt for this phone's processor. */
    static boolean included(Context c) { try { return List.of(c.getAssets().list("volt")).contains("kernel"); } catch (IOException e) { return false; } }

    static boolean runs(File root) { Engine e = now; return e != null && e.root.equals(root); }

    /** Writes a new Volt machine: a name, and a disk that is as good as empty until something is stored. Its size follows the machine's settings. */
    static final Installer.Source VOLT = (c, into) -> {
        File release = new File(into, "etc/os-release");
        release.getParentFile().mkdirs();
        Files.write(release.toPath(), "ID=volt\nNAME=Volt\nPRETTY_NAME=\"Volt\"\nVERSION=\"Our own Linux\"\n".getBytes(StandardCharsets.UTF_8));
        if (!new File(into, DISK).createNewFile()) throw new IOException("The disk could not be made");
    };

    /** A kernel in a machine's folder, and the folder with its modules. */
    private record Kernel(File file, File modules) {}

    /** Whether the machine has a kernel of its own to start with. */
    static boolean hasKernel(File root) { return kernel(root) != null; }

    /** The kernel that was installed last. Distributions put it next to its modules, or in /boot under the same version or its ending. */
    private static Kernel kernel(File root) {
        Kernel best = null;
        File[] all = new File(root, "usr/lib/modules").listFiles();
        if (all == null) all = new File(root, "lib/modules").listFiles();
        if (all != null) for (File m : all) {
            String v = m.getName();
            if (!new File(m, "modules.dep").exists()) continue;
            for (File f : new File[]{new File(root, "boot/vmlinuz-" + v), new File(m, "vmlinuz"), new File(root, "boot/vmlinuz-" + v.substring(v.lastIndexOf('-') + 1)), new File(root, "boot/vmlinuz-linux")})
                if (f.length() > 0) { if (best == null || m.lastModified() > best.modules().lastModified()) best = new Kernel(f, m); break; }
        }
        return best;
    }

    /** The memory that a machine may use in all, for Guard. */
    static int limitMb(File root, Machine m) { return m.ramMb() + (runs(root) ? OVERHEAD_MB : 0); }

    // ---- Getting ready. Not on the main thread ----

    /** Unpacks the engine once for each version of it. Beside its folder first, so that a killed app never leaves half of it. */
    private static File unpack(Context c, IntConsumer percent) throws Exception {
        File dir = new File(c.getFilesDir(), "engine"), part = new File(c.getFilesDir(), "engine.partial");
        try (AssetFileDescriptor fd = c.getAssets().openFd("engine.bin")) {
            long size = fd.getLength();
            File mark = new File(dir, "v" + size);
            if (!mark.exists()) {
                Ubuntu.delete(part);
                Ubuntu.delete(dir);
                if (c.getFilesDir().getUsableSpace() < 150L << 20) throw new IOException("The phone needs 150 MB of free storage for this. Delete something and try again.");
                InputStream counted = new FilterInputStream(fd.createInputStream()) {
                    long done;
                    @Override public int read() throws IOException { int b = super.read(); if (b >= 0) done++; return b; }
                    @Override public int read(byte[] b, int o, int l) throws IOException { int n = super.read(b, o, l); if (n > 0) percent.accept((int) ((done += n) * 100 / size)); return n; }
                };
                try (InputStream in = new BufferedInputStream(new XZInputStream(counted), 1 << 16)) { part.mkdirs(); Installer.untar(in, part, false); }
                if (!new File(part, mark.getName()).createNewFile() || !part.renameTo(dir)) throw new IOException("The engine could not be unpacked.");
            }
        }
        if (included(c)) {
            File volt = new File(dir, "volt"), mark = new File(volt, "t" + c.getPackageManager().getPackageInfo(c.getPackageName(), 0).lastUpdateTime);
            if (!mark.exists()) {
                Ubuntu.delete(volt);
                volt.mkdirs();
                for (String n : new String[]{"kernel", "initrd"}) try (InputStream in = c.getAssets().open("volt/" + n)) { Files.copy(in, new File(volt, n).toPath()); }
                mark.createNewFile();
            }
        }
        return dir;
    }

    /** systemd: starts all of the system's services instead of only a shell. */
    static Engine prepare(Context context, File root, boolean systemd, Test test, IntConsumer percent) throws Exception {
        Context c = context.getApplicationContext();
        if (test != Test.NO && !volt(root)) throw new IOException("Only Volt has safe tests.");
        boolean arm = Ubuntu.arm(c), volt = volt(root);
        File dir = unpack(c, percent), run = new File(c.getFilesDir(), "engine-run"), lib = new File(c.getApplicationInfo().nativeLibraryDir);
        run.mkdirs();
        File[] old = run.listFiles();
        if (old != null) for (File f : old) f.delete();
        String real = root.getCanonicalPath();   // the name that PRoot writes into its hard links
        // Versions of the app before this one wrote these so that only root could read them.
        for (String n : new String[]{"", "etc/hostname", "etc/hosts", "etc/resolv.conf", "etc/timezone", "etc/profile.d/virtual-machine.sh", "etc/apt/apt.conf.d/99virtual-machine", "usr/local/share/fonts", "usr/local/share/fonts/virtual-machine"}) {
            File f = new File(root, n);
            if (f.exists()) Os.chmod(f.getPath(), f.isDirectory() ? 0755 : 0644);
        }
        Machine m = Machine.of(c, root);
        SharedPreferences p = Ubuntu.prefs(c);

        File kernel, initrd;
        // QEMU hands a PC's processor clock through from the real one, which can differ from core to core. The guest's time would then jump ahead.
        StringBuilder line = new StringBuilder("console=hvc0 quiet cryptomgr.notests=1" + (arm ? "" : " tsc=unstable"));
        List<String> a = new ArrayList<>();
        if (volt) {
            kernel = new File(dir, "volt/kernel");
            initrd = new File(dir, "volt/initrd");
            // Android's file system only stores what the guest has written. A disk can grow, but making it smaller would cut files off.
            try (RandomAccessFile disk = new RandomAccessFile(new File(root, DISK), "rw")) { long wanted = (long) Math.max(1, m.diskGb()) << 30; if (disk.length() < wanted) disk.setLength(wanted); }
            Collections.addAll(a, "-drive", "file=" + real + "/" + DISK + ",format=raw,if=none,id=disk,discard=unmap,detect-zeroes=unmap" + (test == Test.NO ? "" : ",snapshot=on"), "-device", "virtio-blk-pci,drive=disk");
        } else {
            Kernel k = kernel(root);
            if (k == null) throw new IOException("This machine has no kernel of its own yet.");
            kernel = k.file();
            initrd = new File(run, "initrd");
            memoryDisk(c, k.modules(), initrd);
            // Protection between programs of different owners costs speed, and here everything belongs to one user.
            line.append(" loglevel=3 net.ifnames=0 mitigations=off apparmor=0 audit=0 nowatchdog rcupdate.rcu_expedited=1 random.trust_cpu=on vm.real=" + PROOT_ONLY);
            if (systemd) line.append(" vm.mode=systemd systemd.unit=multi-user.target systemd.show_status=false");
            Ubuntu.write(root, "etc/resolv.conf", "nameserver 10.0.2.3\n");
            Collections.addAll(a, "-fsdev", "local,id=root,path=" + real + ",security_model=none", "-device", "virtio-9p-pci,fsdev=root,mount_tag=root");
        }
        String host = Ubuntu.read(new File(root, "etc/hostname")).trim(), proxy = Ubuntu.proxy(c);
        line.append(" vm.size=").append(p.getInt("columns", 48)).append('x').append(p.getInt("rows", 40)).append(" vm.tz=").append(volt ? TimeZone.getDefault().getID() : Ubuntu.zone(root)).append(" vm.host=").append(host.isEmpty() ? "volt" : host);
        if (!proxy.isEmpty()) line.append(" vm.proxy=http://").append(proxy.replaceFirst("^(localhost|127\\.0\\.0\\.1):", "10.0.2.2:"));
        if (Environment.isExternalStorageManager() && test == Test.NO) {
            line.append(" vm.share=1");
            Collections.addAll(a, "-fsdev", "local,id=phone,path=" + Environment.getExternalStorageDirectory() + ",security_model=none,multidevs=remap", "-device", "virtio-9p-pci,fsdev=phone,mount_tag=phone");
        }

        List<String> q = new ArrayList<>();
        if (m.limitsCores() && new File("/system/bin/taskset").exists()) Collections.addAll(q, "/system/bin/taskset", Long.toHexString(m.coreMask()));
        // Android lets an app load its own files as code but not start them, so the system's linker starts it.
        Collections.addAll(q, "/system/bin/linker64", new File(dir, "qemu").getPath(), "-name", "guest=machine,process=vm-engine", "-nodefaults", "-no-user-config", "-display", "none", "-L", dir.getPath(),
                "-M", arm ? "virt" : "q35,sata=off,smbus=off,i8042=off,hpet=off,vmport=off", "-cpu", arm ? "cortex-a72" : "max", "-accel", "tcg,thread=multi,tb-size=" + CODE_MB,
                // More emulated cores wait for each other so much that a phone with a few fast and many slow cores becomes slower: measured on a Helio G95, one or two start in 13 s, four in 30.
                "-smp", String.valueOf(Math.min(volt ? 8 : 2, m.cores())), "-m", Math.max(256, m.ramMb()) + "M", "-kernel", kernel.getPath(), "-initrd", initrd.getPath(), "-append", line.toString(),
                "-device", "virtio-serial-pci,max_ports=8", "-chardev", "stdio,id=con,signal=off", "-device", "virtconsole,chardev=con",
                "-chardev", "socket,id=ctl,path=" + run + "/ctl,server=on,wait=off", "-device", "virtserialport,chardev=ctl,name=vm.control",
                "-qmp", "unix:" + run + "/qmp,server=on,wait=off",
                "-netdev", "user,id=net,ipv4=on,ipv6=" + (sixes(c) && test != Test.OFFLINE ? "on" : "off") + (test == Test.OFFLINE ? ",restrict=on" : ""), "-device", "virtio-net-pci,netdev=net,romfile=",
                "-device", "virtio-rng-pci", "-device", "virtio-balloon-pci,id=balloon,free-page-reporting=on", "-device", "qemu-xhci,id=usb,p2=8,p3=8");
        if (!arm) Collections.addAll(q, "-global", "apic.vapic=off");   // it needs one more firmware file and helps nobody here
        if (!volt) for (int i = 1; i < TERMINALS; i++) Collections.addAll(q, "-chardev", "socket,id=con" + i + ",path=" + run + "/con" + i + ",server=on,wait=off", "-device", "virtconsole,chardev=con" + i);
        q.addAll(a);

        Firewall.gate(c);
        File tmp = new File(c.getFilesDir(), "proot-tmp");
        tmp.mkdirs();
        List<String> env = new ArrayList<>(List.of("PATH=/system/bin", "TERM=xterm-256color", "TMPDIR=" + tmp, "HOME=" + tmp, "LD_LIBRARY_PATH=" + dir + "/lib", "LD_PRELOAD=" + lib + "/libengine.so", "VM_DNS=" + run + "/resolv.conf"));
        if (!volt) env.add("VM_ROOT=" + real);
        if (test != Test.NO) env.add("VM_APART=" + (proxy.matches("(localhost|127\\.0\\.0\\.1):[0-9]+") ? proxy.substring(proxy.indexOf(':') + 1) : "-1"));   // see native/engine.c
        Engine e = new Engine(c, root, run, new Ubuntu.Launch(q.get(0), q.toArray(new String[0]), env.toArray(new String[0])));
        e.test = test;
        e.servers();
        return e;
    }

    /** Whether the phone has a real IPv6 address. Without one, addresses that lead nowhere would only slow the guest's programs down. */
    private static boolean sixes(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        LinkProperties l = cm.getLinkProperties(Capture.network(cm));   // not the firewall's tunnel, which always has one
        if (l != null) for (android.net.LinkAddress x : l.getLinkAddresses()) if (x.getAddress() instanceof java.net.Inet6Address i && !i.isLinkLocalAddress() && (i.getAddress()[0] & 0xE0) == 0x20) return true;
        return false;
    }

    /** The phone's name servers, which change with its network. QEMU looks at this file again when it changes. */
    private void servers() {
        try {
            File f = new File(run, "resolv.conf"), next = new File(run, "resolv.new");
            Files.write(next.toPath(), Ubuntu.dns(c).getBytes(StandardCharsets.UTF_8));
            Os.rename(next.getPath(), f.getPath());
        } catch (IOException | ErrnoException e) { Log.w("Engine", "name servers", e); }
    }

    /** The memory disk that the kernel starts from: our init program and the few modules it needs to reach the machine's folder. */
    private static void memoryDisk(Context c, File modules, File to) throws IOException {
        Set<String> files = new LinkedHashSet<>();
        Map<String, String[]> found = new LinkedHashMap<>();
        for (String l : Files.readAllLines(new File(modules, "modules.dep").toPath())) {
            int colon = l.indexOf(':');
            String name = colon < 0 ? "" : module(l.substring(0, colon));
            if (FIRST_MODULES.contains(name)) found.put(name, (l.substring(0, colon) + l.substring(colon + 1)).split(" "));
        }
        if (!found.containsKey("9p") && !Ubuntu.read(new File(modules, "modules.builtin")).contains("/9p.ko")) throw new IOException("This machine's kernel has no support for shared folders (9p). Install another one.");
        // Each line of modules.dep names the module and then those it needs, the first needed last.
        for (String n : FIRST_MODULES) { String[] f = found.get(n); for (int i = f == null ? -1 : f.length - 1; i >= 0; i--) files.add(f[i]); }
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(to), 1 << 16)) {
            int n = 1;
            try (InputStream in = c.getAssets().open("vm-init")) { entry(out, n++, "init", 0100755, all(in)); }
            entry(out, n++, "m", 040755, new byte[0]);
            StringBuilder list = new StringBuilder();
            for (String f : files) {
                String name = f.substring(f.lastIndexOf('/') + 1);
                byte[] b;
                // The kernel can unpack modules itself, but in the emulated processor that takes longer than here.
                try (InputStream in = new FileInputStream(new File(modules, f))) { b = all(name.endsWith(".xz") ? new XZInputStream(in) : name.endsWith(".gz") ? new GZIPInputStream(in) : in); }
                name = name.replaceFirst("\\.(xz|gz)$", "");
                entry(out, n++, "m/" + name, 0100644, b);
                list.append(name).append('\n');
            }
            entry(out, n++, "m/list", 0100644, list.toString().getBytes(StandardCharsets.UTF_8));
            entry(out, n, "TRAILER!!!", 0, new byte[0]);
        }
    }

    private static String module(String path) { return path.substring(path.lastIndexOf('/') + 1).replaceFirst("\\.ko.*", "").replace('-', '_'); }

    private static byte[] all(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[1 << 16];
        for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
        return out.toByteArray();
    }

    /** One file in the kernel's "newc" cpio format. */
    private static void entry(OutputStream out, int number, String name, int mode, byte[] data) throws IOException {
        byte[] head = String.format("070701%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%s\0", number, mode, 0, 0, 1, 0, data.length, 0, 0, 0, 0, name.length() + 1, 0, name).getBytes(StandardCharsets.US_ASCII);
        out.write(head);
        out.write(new byte[-head.length & 3]);
        out.write(data);
        out.write(new byte[-data.length & 3]);
    }

    // ---- While it runs. Called on the main thread unless said otherwise ----

    void start() {
        now = this;
        session = VmService.run(c, test == Test.NO ? "Console" : "Safe test", launch);
        new Thread(this::listen, "engine-control").start();
        c.getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(network);
        IntentFilter f = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        c.registerReceiver(plugged, f);
    }

    private LocalSocket connect(String name) throws IOException {
        LocalSocket s = new LocalSocket();
        try { s.connect(new LocalSocketAddress(run + "/" + name, LocalSocketAddress.Namespace.FILESYSTEM)); } catch (IOException e) { s.close(); throw e; }
        return s;
    }

    /** The control channel, on a thread of its own: lines of text in both directions. */
    private void listen() {
        LocalSocket s = null;
        while (s == null && session.isRunning()) {
            try { s = connect("ctl"); } catch (IOException e) { try { Thread.sleep(100); } catch (InterruptedException x) { return; } }   // the process has only just begun
        }
        if (s == null) return;
        try (LocalSocket open = s; BufferedReader in = new BufferedReader(new InputStreamReader(open.getInputStream(), StandardCharsets.UTF_8))) {
            control = open.getOutputStream();
            for (String l; (l = line(in)) != null; ) {
                String line = l;
                if (line.equals("ready")) { ready = true; say("time " + (System.currentTimeMillis() + 500) / 1000); MAIN.post(() -> { told = ""; size(); if (VmService.ui != null) VmService.ui.showSessions(); String f = first; first = null; if (f != null) MAIN.postDelayed(() -> { if (session.isRunning()) session.write(f + "\n"); }, 700); }); ports(); }
                else if (line.equals("poweroff")) over = true;
                else if (line.startsWith("failed ")) failure = line.substring(7);
                else if (line.matches("closed [0-9]{1,3} *")) { int n = Integer.parseInt(line.substring(7).trim()); MAIN.post(() -> closed(n)); }
            }
        } catch (IOException | RuntimeException e) { Log.d("Engine", "control channel closed: " + e.getMessage()); }
        control = null;
    }

    /** The next line, or null at the end. What the guest sends is not trusted: of a line that never ends, only the beginning is kept. */
    private static String line(BufferedReader in) throws IOException {
        StringBuilder s = new StringBuilder();
        for (int c; (c = in.read()) >= 0; ) if (c == '\n') return s.toString(); else if (s.length() < 1000 && c != '\r') s.append((char) c);
        return null;
    }

    /** Sends an order to the guest. Any thread. */
    void say(String line) {
        OutputStream o = control;
        if (o == null) return;
        new Thread(() -> { try { synchronized (this) { o.write((line + "\n").getBytes(StandardCharsets.UTF_8)); } } catch (IOException e) { Log.d("Engine", "not sent: " + line); } }, "engine-say").start();
    }

    /** Tells the guest the size of its terminals when it has changed, and remembers it for the next start. */
    void size() {
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < TERMINALS; i++) {
            TerminalSession s = i == 0 ? session : more[i];
            TerminalEmulator e = s == null ? null : s.getEmulator();
            if (e == null) continue;
            if (i == 0) Ubuntu.prefs(c).edit().putInt("columns", e.mColumns).putInt("rows", e.mRows).apply();
            all.append(all.length() == 0 ? "" : "\n").append("size ").append(e.mColumns).append(' ').append(e.mRows).append(i == 0 ? "" : " " + i);
        }
        if (all.length() == 0 || told.contentEquals(all) || control == null) return;
        told = all.toString();
        say(told);
    }

    /** The guest's clock stands still while the phone sleeps. */
    void clock() { if (ready) say("time " + (System.currentTimeMillis() + 500) / 1000); }

    /** Another terminal of the same guest, or null when there is none left. */
    TerminalSession open() {
        if (volt(root) || !ready) return null;
        for (int i = 1; i < TERMINALS; i++) {
            if (more[i] != null) continue;
            String[] a = {new File(c.getApplicationInfo().nativeLibraryDir, "libconsole.so").getPath(), run + "/con" + i};
            int n = i;
            more[i] = VmService.run(c, "Shell " + (i + 1), new Ubuntu.Launch(a[0], a, new String[]{"PATH=/system/bin", "TERM=xterm-256color"}));
            MAIN.postDelayed(() -> { TerminalEmulator e = more[n] == null ? null : more[n].getEmulator(); say("open " + n + " " + (e == null ? "80 24" : e.mColumns + " " + e.mRows)); }, 300);
            return more[i];
        }
        return null;
    }

    /** A terminal went away in the app or in the guest. */
    void closed(TerminalSession s) { for (int i = 1; i < TERMINALS; i++) if (more[i] == s && s != null) { more[i] = null; say("close " + i); } }

    private void closed(int i) {
        TerminalSession s = i > 0 && i < TERMINALS ? more[i] : null;
        if (s == null) return;
        more[i] = null;
        if (VmService.ui != null) VmService.ui.closeSession(s); else VmService.close(c, s);
    }

    boolean owns(TerminalSession s) { if (s == session) return true; for (TerminalSession o : more) if (o != null && o == s) return true; return false; }

    /** Shuts the system in it down in order. If that takes too long, it is ended like a PC whose plug is pulled. */
    void off(Runnable then) {
        if (then != null) whenOff.add(then);
        if (!session.isRunning() || session.getPid() == 0) { cut(); return; }
        if (stopping) return;
        stopping = true;
        if (!ready) { cut(); return; }
        say("poweroff");
        MAIN.postDelayed(this::cut, 40_000);
    }

    /** At once. */
    void cut() {
        if (session.isRunning() && session.getPid() > 0) session.finishIfRunning(); else ended();
    }

    /** The process is gone. Returns whether someone waited for that and goes on from here. */
    boolean ended() {
        if (now != this) return false;
        now = null;
        c.unregisterReceiver(plugged);
        c.getSystemService(ConnectivityManager.class).unregisterNetworkCallback(network);
        synchronized (usb) { for (Attached a : usb.values()) a.connection().close(); usb.clear(); }
        synchronized (this) { if (qmp != null) qmp.close(); qmp = null; }
        for (TerminalSession s : more) if (s != null) VmService.close(c, s);
        for (Runnable r : new ArrayList<>(whenOff)) r.run();
        return !whenOff.isEmpty();
    }

    // ---- QEMU's own control channel ----

    /** QMP: one JSON object a line. Commands can carry a file descriptor. */
    private static final class Qmp {
        private final LocalSocket s;
        private final BufferedReader in;

        Qmp(LocalSocket s) throws IOException, JSONException {
            this.s = s;
            s.setSoTimeout(10_000);
            in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            in.readLine();   // the greeting
            ask("qmp_capabilities", null);
        }

        Object ask(String command, JSONObject arguments, FileDescriptor... with) throws IOException, JSONException {
            JSONObject q = new JSONObject().put("execute", command);
            if (arguments != null) q.put("arguments", arguments);
            if (with.length > 0) s.setFileDescriptorsForSend(with);
            try { s.getOutputStream().write((q + "\n").getBytes(StandardCharsets.UTF_8)); } finally { if (with.length > 0) s.setFileDescriptorsForSend(null); }
            for (String l; (l = in.readLine()) != null; ) {
                JSONObject a = new JSONObject(l);
                if (a.has("error")) throw new IOException(a.getJSONObject("error").optString("desc"));
                if (a.has("return")) return a.get("return");
            }
            throw new IOException("The virtual machine does not answer.");
        }

        void close() { try { s.close(); } catch (IOException e) { /* gone already */ } }
    }

    /** Not on the main thread. */
    private synchronized Object ask(String command, JSONObject arguments, FileDescriptor... with) throws IOException, JSONException {
        if (now != this) throw new IOException("The machine is off.");
        if (qmp == null) qmp = new Qmp(connect("qmp"));
        try { return qmp.ask(command, arguments, with); }
        catch (java.net.SocketTimeoutException e) { qmp.close(); qmp = null; throw e; }
    }

    /** A command for QEMU's console. It answers with nothing, or with what went wrong. */
    private String command(String line) throws IOException, JSONException { return String.valueOf(ask("human-monitor-command", new JSONObject().put("command-line", line))).trim(); }

    // ---- USB ----

    /** Whether the guest has this device now. */
    boolean has(UsbDevice d) { return usb.containsKey(d.getDeviceName()); }

    /** Hands a device over to the guest. Not on the main thread, because Android may ask the user first. */
    void attach(UsbDevice d) throws IOException, JSONException {
        if (has(d)) return;
        if (test != Test.NO) throw new IOException("USB devices stay out of a safe test.");
        UsbDeviceConnection con = Usb.connect(c, d.getDeviceName());
        if (con == null) throw new IOException("Android did not allow it.");
        int set = d.getDeviceId();
        // QEMU opens a set of descriptors as if it were a file, so it never needs to look for the device itself.
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.fromFd(con.getFileDescriptor())) {
            ask("add-fd", new JSONObject().put("fdset-id", set), fd.getFileDescriptor());
            try { ask("device_add", new JSONObject().put("driver", "usb-host").put("bus", "usb.0").put("id", "usb" + set).put("hostdevice", "/dev/fdset/" + set)); }
            catch (IOException e) { ask("remove-fd", new JSONObject().put("fdset-id", set)); throw e; }
        } catch (IOException | JSONException | RuntimeException e) { con.close(); throw e; }
        usb.put(d.getDeviceName(), new Attached(con, set));
    }

    /** Takes it back. Not on the main thread. name: UsbDevice.getDeviceName(). */
    void detach(String name) {
        Attached a = usb.remove(name);
        if (a == null) return;
        try {
            ask("device_del", new JSONObject().put("id", "usb" + a.set()));
            ask("remove-fd", new JSONObject().put("fdset-id", a.set()));
        } catch (IOException | JSONException e) { Log.w("Engine", "detach", e); }
        a.connection().close();
    }

    // ---- Ports ----

    static final String PORTS = "ports";

    /** Opens the phone's ports that the user wants to reach the machine through: "2222:22 8080:80". Not on the main thread. */
    String ports() {
        if (test != Test.NO) return null;
        StringBuilder wrong = new StringBuilder();
        String was = open;
        open = Ubuntu.prefs(c).getString(root.getName() + "." + PORTS, "");
        try {
            for (String o : was.split(" ")) if (!o.isEmpty()) command("hostfwd_remove net tcp::" + o.substring(0, o.indexOf(':')));
            for (String o : open.split(" ")) {
                if (o.isEmpty()) continue;
                String r = command("hostfwd_add net tcp::" + o.replace(":", "-:"));
                if (!r.isEmpty()) wrong.append(wrong.length() == 0 ? "" : ", ").append(o, 0, o.indexOf(':'));
            }
        } catch (IOException | JSONException e) { Log.w("Engine", "ports", e); return e.getMessage(); }
        return wrong.length() == 0 ? null : "The phone already uses port " + wrong + ". Choose another one.";
    }
    private String open = "";
}
