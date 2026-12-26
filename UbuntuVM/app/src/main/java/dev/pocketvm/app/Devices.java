package dev.pocketvm.app;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Collections;
import java.util.List;

/**
 * The machines' own /dev and /sys. A Linux kernel fills these from the hardware it drives; Android keeps nearly all of that from apps.
 * So the app fills them: with the few real devices an app may open, and with stand-ins for what Android offers in another way.
 * The stand-ins are plain files. Opening one goes to {@link #open} through native/shim.c, which also makes them look like devices.
 */
final class Devices {
    static final String SHIM = "/usr/local/lib/vm-shim.so";
    /** Open to apps, or needed by Android's own programs. */
    private static final String[] REAL = {"null", "zero", "full", "urandom", "tty", "ptmx", "pts", "__properties__", "socket", "ashmem", "binder", "hwbinder", "vndbinder",
            "binderfs", "mali0", "kgsl-3d0", "dri", "ion", "dma_heap", "kvm", "fuse", "tun", "uhid"};

    private Devices() {}

    /** The parts of /sys and /dev that are shared by all machines. */
    static File sys(Context c) { return new File(c.getFilesDir(), "hw/sys"); }

    /** Adds them to PRoot's command line. real: the machine runs as real root, which may use the phone's own ones. */
    static void attach(Context c, File root, List<String> args, boolean real) throws IOException {
        if (real) Collections.addAll(args, "-b", "/dev", "-b", "/sys");
        else {
            File dev = new File(root, "dev");
            for (String n : REAL) {
                File at = new File("/dev", n), in = new File(dev, n);
                // Android's rules hide some from apps although they exist. A folder may be searchable without being readable.
                if (at.isDirectory() ? !at.canExecute() : !at.canRead()) { if (in.isFile() && in.length() == 0) in.delete(); continue; }
                if (at.isDirectory()) in.mkdirs(); else { dev.mkdirs(); in.createNewFile(); }
                Collections.addAll(args, "-b", at.getPath());
            }
            new File(dev, "random").createNewFile();
            Bluetooth.nodes(c, root);
            for (String d : new String[]{"block", "bus", "class", "dev/block", "dev/char", "devices/system/cpu", "firmware", "fs", "kernel", "module", "power"}) new File(sys(c), d).mkdirs();
            Collections.addAll(args, "-b", sys(c) + ":/sys", "-b", "/sys/devices/system/cpu");
            Cameras.place(c, List.of(root));
            Usb.attach(c, root, args);
        }
        new File(root, "run/vm").mkdirs();
        Collections.addAll(args, "-b", Bridge.folder(c) + ":/run/vm");
    }

    /** Puts the programs that talk to the app into the machine: the vm-... commands and the shim that every other program loads. */
    static void programs(Context c, File root) throws IOException, ErrnoException {
        File bin = new File(root, "usr/local/bin"), lib = new File(root, "usr/local/lib"), preload = new File(root, "etc/ld.so.preload");
        copy(c, "vm-hw", new File(bin, "vm-hw"));
        copy(c, "vm-shim.so", new File(lib, "vm-shim.so"));
        for (String n : Bridge.commands()) {
            File link = new File(bin, "vm-" + n);
            Files.deleteIfExists(link.toPath());
            Os.symlink("vm-hw", link.getPath());
        }
        Phone.standIns(c, root);
        String all = preload.exists() ? new String(Files.readAllBytes(preload.toPath()), StandardCharsets.UTF_8) : "";
        if (glibc(root) && !all.contains(SHIM)) Files.write(preload.toPath(), (all + (all.isEmpty() || all.endsWith("\n") ? "" : "\n") + SHIM + "\n").getBytes(StandardCharsets.UTF_8));
    }

    /** Other systems, such as Alpine, get the shim through LD_PRELOAD. */
    static boolean glibc(File root) {
        for (String f : new String[]{"lib/ld-linux-aarch64.so.1", "usr/lib/ld-linux-aarch64.so.1", "lib64/ld-linux-x86-64.so.2", "usr/lib64/ld-linux-x86-64.so.2"})
            if (Files.exists(new File(root, f).toPath(), LinkOption.NOFOLLOW_LINKS)) return true;
        return false;
    }

    static void copy(Context c, String asset, File to) throws IOException, ErrnoException {
        to.getParentFile().mkdirs();
        // A new file each time: running programs keep the old one.
        Files.deleteIfExists(to.toPath());
        try (InputStream in = c.getAssets().open(asset)) { Files.copy(in, to.toPath()); }
        Os.chmod(to.getPath(), 0755);
    }

    /** Puts a value where Linux programs look for it, such as class/power_supply/battery/capacity. */
    static void write(Context c, String name, Object value) {
        File f = new File(sys(c), name);
        try {
            f.getParentFile().mkdirs();
            Files.write(f.toPath(), (value + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) { android.util.Log.w("Devices", name, e); }
    }

    /** A program opens one of the stand-ins. */
    static int open(Bridge.Call c) throws Exception {
        String at = c.arg(0, "");
        if (at.startsWith("/dev/video")) return Cameras.device(c);
        if (at.startsWith("/dev/rfcomm")) return Bluetooth.open(c);
        if (at.startsWith("/dev/bus/usb/") || at.startsWith("/dev/tty") || at.equals(Usb.EVENTS)) return Usb.open(c);
        c.error("Nothing answers for " + c.arg(0, "it"));
        return android.system.OsConstants.ENODEV;
    }

    static int battery(Bridge.Call c) throws Exception { return Battery.run(c); }
}
