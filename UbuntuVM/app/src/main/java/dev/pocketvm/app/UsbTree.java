package dev.pocketvm.app;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Describes what is plugged in as the Linux kernel does in /sys. libusb, lsusb, udev's library and pyserial look there before they open
 * anything. Folders under bus and class are links; they are made last and removed first, so that nobody finds half a device.
 */
final class UsbTree {
    /** One folder that has a "uevent" file, and what it says. */
    record Event(String path, String subsystem, String text) {}

    private static final String HOST = "devices/platform/xhci-hcd.", USB = "bus/usb/devices/";
    private static final String[] SPEEDS = {"unknown", "1.5", "12", "480", "480", "5000", "10000"};
    private static final String[] CLASSES = {"set by the interfaces", "audio", "communication", "keyboard, mouse or other input", null, "physical", "picture", "printer", "storage", "hub", "data", "smart card",
            null, "content security", "video", "health", "audio and video"};

    private UsbTree() {}

    private static String host(int bus) { return HOST + (bus - 1) + "/usb" + bus; }

    private static String name(Usb.Item i) { return i.bus + "-" + i.port; }

    static String path(Usb.Item i) { return host(i.bus) + "/" + name(i); }

    static String path(Usb.Item i, int face) { return path(i) + "/" + name(i) + ":" + i.configuration + "." + face; }

    /** Removes what an app that was killed has left. */
    static void clear(Context c) {
        File sys = Devices.sys(c);
        for (String s : new String[]{"bus/usb", "bus/usb-serial", "class/tty", "devices/platform"}) wipe(new File(sys, s));
        wipe(Usb.nodes(c));
        Usb.nodes(c).mkdirs();
        String[] all = new File(sys, "dev/char").list();
        if (all != null) for (String s : all) if (s.startsWith("189:") || s.startsWith("188:") || s.startsWith("166:")) new File(sys, "dev/char/" + s).delete();
    }

    private static void wipe(File f) { try { Ubuntu.delete(f); } catch (IOException e) { Log.w("UsbTree", f.getPath(), e); } }

    /** The phone's own sockets. Linux lists each as a hub, which is where "lsusb -t" begins. */
    static void hub(Context c, int bus, int speed) {
        String at = host(bus), face = at + "/" + bus + "-0:1.0", links = "bus/usb/drivers/";
        File sys = Devices.sys(c);
        if (new File(sys, at).exists()) return;
        boolean fast = speed >= 5;
        byte[] raw = {18, 1, 0, (byte) (fast ? 3 : 2), 9, 0, (byte) (fast ? 3 : 1), (byte) (fast ? 9 : 64), 0x6B, 0x1D, (byte) (fast ? 3 : 2), 0, 0, 6, 3, 2, 1, 1,
                9, 2, 25, 0, 1, 1, 0, (byte) 0xE0, 0, 9, 4, 0, 0, 1, 9, 0, 0, 0, 7, 5, (byte) 0x81, 3, 4, 0, 12};
        String[] names = {"Linux", "xHCI Host Controller", "xhci-hcd." + (bus - 1), null};
        for (String s : new String[]{links + "usb", links + "hub", "bus/platform/drivers/xhci-hcd"}) new File(sys, s).mkdirs();
        describe(c, at, bus, 1, raw, 1, fast ? 5 : 3, names, "0", 1);
        face(c, at, bus + "-0:1.0", raw, 1, 0, fast ? 5 : 3, null, "hub");
        link(sys, HOST + (bus - 1) + "/driver", "bus/platform/drivers/xhci-hcd");
        node(c, bus, 1, raw, at);
        link(sys, USB + "usb" + bus, at);
        link(sys, USB + bus + "-0:1.0", face);
    }

    /** Writes a device, or completes it once more is known. */
    static void device(Context c, Usb.Item i) {
        File sys = Devices.sys(c);
        String at = path(i);
        String[] names = {i.device.getManufacturerName(), i.device.getProductName(), i.serial, i.device.getConfigurationCount() > 0 ? i.device.getConfiguration(0).getName() : null};
        describe(c, at, i.bus, i.number, i.raw, i.configuration, i.speed, names, String.valueOf(i.port), 0);
        List<Integer> faces = faces(i);
        for (int f : faces) {
            String label = null;
            for (int k = 0; k < i.device.getInterfaceCount(); k++) if (i.device.getInterface(k).getId() == f && i.device.getInterface(k).getAlternateSetting() == 0) label = i.device.getInterface(k).getName();
            face(c, at, name(i) + ":" + i.configuration + "." + f, i.raw, i.configuration, f, i.speed, label, null);
        }
        node(c, i.bus, i.number, i.raw, at);
        link(sys, USB + name(i), at);
        for (int f : faces) link(sys, USB + name(i) + ":" + i.configuration + "." + f, path(i, f));
    }

    static void remove(Context c, Usb.Item i) {
        File sys = Devices.sys(c);
        for (int f : faces(i)) new File(sys, USB + name(i) + ":" + i.configuration + "." + f).delete();
        new File(sys, USB + name(i)).delete();
        new File(sys, "dev/char/189:" + minor(i.bus, i.number)).delete();
        new File(Usb.nodes(c), i.place()).delete();
        wipe(new File(sys, path(i)));
    }

    /** What the kernel says about a device and its interfaces when it is plugged in, in that order. */
    static List<Event> events(Context c, Usb.Item i) {
        List<Event> all = new ArrayList<>(List.of(event(c, path(i), "usb")));
        for (int f : faces(i)) all.add(event(c, path(i, f), "usb"));
        return all;
    }

    static Event event(Context c, String path, String subsystem) {
        try { return new Event(path, subsystem, new String(Files.readAllBytes(new File(Devices.sys(c), path + "/uevent").toPath()), StandardCharsets.UTF_8)); }
        catch (IOException e) { return new Event(path, subsystem, ""); }
    }

    // ---- serial ports ----

    /** The folders of a port. chip: null for boards that speak the standard protocol, whose port belongs to the interface itself. Returns the tty's folder. */
    static String port(Context c, Usb.Item i, int face, String tty, String chip, int number, int index) {
        File sys = Devices.sys(c);
        String in = path(i, face), device = chip == null ? in : in + "/" + tty, at = device + "/tty/" + tty;
        int major = chip == null ? 166 : 188;
        if (chip != null) {
            String driver = "bus/usb-serial/drivers/" + chip;
            new File(sys, driver).mkdirs();
            put(sys, device + "/uevent", "DRIVER=" + chip);
            put(sys, device + "/port_number", number);
            if (chip.equals("ftdi_sio")) put(sys, device + "/latency_timer", 16);
            link(sys, device + "/driver", driver);
            link(sys, device + "/subsystem", "bus/usb-serial");
            link(sys, "bus/usb-serial/devices/" + tty, device);
        }
        put(sys, at + "/uevent", "MAJOR=" + major + "\nMINOR=" + index + "\nDEVNAME=" + tty);
        put(sys, at + "/dev", major + ":" + index);
        new File(sys, "class/tty").mkdirs();
        link(sys, at + "/subsystem", "class/tty");
        link(sys, at + "/device", device);
        driver(sys, in, chip == null ? "cdc_acm" : chip);
        link(sys, "dev/char/" + major + ":" + index, at);
        link(sys, "class/tty/" + tty, at);
        return at;
    }

    static void unport(Context c, String at, String tty, int major, int index) {
        File sys = Devices.sys(c);
        new File(sys, "class/tty/" + tty).delete();
        new File(sys, "dev/char/" + major + ":" + index).delete();
        new File(sys, "bus/usb-serial/devices/" + tty).delete();
        wipe(new File(sys, at));
    }

    // ---- the files ----

    private static int minor(int bus, int number) { return (bus - 1) * 128 + number - 1; }

    /** The file in /dev/bus/usb. Reading it gives the descriptors, as with the real one. */
    private static void node(Context c, int bus, int number, byte[] raw, String at) {
        put(Usb.nodes(c), String.format("%03d/%03d", bus, number), raw);
        link(Devices.sys(c), "dev/char/189:" + minor(bus, number), at);
    }

    private static void describe(Context c, String at, int bus, int number, byte[] r, int configuration, int speed, String[] names, String place, int children) {
        File sys = Devices.sys(c);
        int from = 18;
        while (from + 9 <= r.length && !(r[from + 1] == 2 && (r[from + 5] & 255) == configuration)) from += Math.max(2, r[from] & 255);
        boolean configured = from + 9 <= r.length;
        String id = hex(two(r, 8), 4), product = hex(two(r, 10), 4), release = hex(two(r, 12), 4), dev = "189:" + minor(bus, number);
        String[] files = {"busnum", "" + bus, "devnum", "" + number, "devpath", place, "dev", dev, "speed", SPEEDS[speed], "version", String.format("%2x.%02x", r[3], r[2]), "maxchild", "" + children,
                "idVendor", id, "idProduct", product, "bcdDevice", release, "bDeviceClass", hex(r[4], 2), "bDeviceSubClass", hex(r[5], 2), "bDeviceProtocol", hex(r[6], 2),
                "bMaxPacketSize0", "" + (r[7] & 255), "bNumConfigurations", "" + r[17], "bConfigurationValue", configured ? "" + configuration : "",
                "bNumInterfaces", configured ? String.format("%2d", r[from + 4]) : "", "bmAttributes", configured ? hex(r[from + 7], 2) : "", "bMaxPower", configured ? (r[from + 8] & 255) * (speed >= 5 ? 8 : 2) + "mA" : "",
                "authorized", "1", "removable", number == 1 ? "fixed" : "removable", "avoid_reset_quirk", "0", "ltm_capable", "no", "quirks", "0x0", "rx_lanes", "1", "tx_lanes", "1", "urbnum", "0",
                "power/control", "on", "power/runtime_status", "active", "power/level", "on",
                "uevent", "MAJOR=189\nMINOR=" + minor(bus, number) + "\nDEVNAME=" + String.format("bus/usb/%03d/%03d", bus, number) + "\nDEVTYPE=usb_device\nDRIVER=usb\nPRODUCT=" + Integer.toHexString(two(r, 8)) + "/"
                        + Integer.toHexString(two(r, 10)) + "/" + Integer.toHexString(two(r, 12)) + "\nTYPE=" + (r[4] & 255) + "/" + (r[5] & 255) + "/" + (r[6] & 255) + "\n" + String.format("BUSNUM=%03d\nDEVNUM=%03d", bus, number)};
        for (int i = 0; i < files.length; i += 2) put(sys, at + "/" + files[i], files[i + 1]);
        String[] kinds = {"manufacturer", "product", "serial", "configuration"};
        for (int i = 0; i < 4; i++) if (names[i] != null && !names[i].isEmpty()) put(sys, at + "/" + kinds[i], names[i]);
        put(sys, at + "/descriptors", r);
        endpoint(sys, at, new byte[]{7, 5, 0, 0, r[7], 0, 0}, 0, speed);
        link(sys, at + "/subsystem", "bus/usb");
        link(sys, at + "/driver", "bus/usb/drivers/usb");
    }

    private static void face(Context c, String at, String folder, byte[] r, int configuration, int number, int speed, String label, String driver) {
        File sys = Devices.sys(c);
        String in = at + "/" + folder + "/";
        int current = 0;
        boolean mine = false;
        for (int i = 18; i + 1 < r.length; i += Math.max(2, r[i] & 255)) {
            if (r[i + 1] == 2 && i + 9 <= r.length) { current = r[i + 5] & 255; mine = false; }
            else if (r[i + 1] == 4 && i + 9 <= r.length) {
                mine = current == configuration && (r[i + 2] & 255) == number && r[i + 3] == 0;
                if (!mine) continue;
                String kind = hex(r[i + 5], 2), sub = hex(r[i + 6], 2), how = hex(r[i + 7], 2);
                String alias = "usb:v" + big(two(r, 8), 4) + "p" + big(two(r, 10), 4) + "d" + big(two(r, 12), 4) + "dc" + big(r[4], 2) + "dsc" + big(r[5], 2) + "dp" + big(r[6], 2) + "ic" + big(r[i + 5], 2) + "isc" + big(r[i + 6], 2) + "ip" + big(r[i + 7], 2) + "in" + big(number, 2);
                String[] files = {"bInterfaceNumber", hex(number, 2), "bAlternateSetting", " 0", "bNumEndpoints", hex(r[i + 4], 2), "bInterfaceClass", kind, "bInterfaceSubClass", sub, "bInterfaceProtocol", how,
                        "authorized", "1", "supports_autosuspend", "1", "modalias", alias,
                        "uevent", "DEVTYPE=usb_interface\n" + (driver == null ? "" : "DRIVER=" + driver + "\n") + "PRODUCT=" + Integer.toHexString(two(r, 8)) + "/" + Integer.toHexString(two(r, 10)) + "/" + Integer.toHexString(two(r, 12))
                                + "\nTYPE=" + (r[4] & 255) + "/" + (r[5] & 255) + "/" + (r[6] & 255) + "\nINTERFACE=" + (r[i + 5] & 255) + "/" + (r[i + 6] & 255) + "/" + (r[i + 7] & 255) + "\nMODALIAS=" + alias};
                for (int k = 0; k < files.length; k += 2) put(sys, in + files[k], files[k + 1]);
                if (label != null) put(sys, in + "interface", label);
            } else if (r[i + 1] == 5 && mine && i + 7 <= r.length) endpoint(sys, at + "/" + folder, r, i, speed);
        }
        link(sys, in + "subsystem", "bus/usb");
        if (driver != null) driver(sys, at + "/" + folder, driver);
    }

    private static void driver(File sys, String face, String name) {
        new File(sys, "bus/usb/drivers/" + name).mkdirs();
        link(sys, face + "/driver", "bus/usb/drivers/" + name);
    }

    private static void endpoint(File sys, String in, byte[] r, int i, int speed) {
        int address = r[i + 2] & 255, type = r[i + 3] & 3, interval = Math.max(1, r[i + 6] & 255);
        String at = in + "/ep_" + hex(address, 2) + "/", every = type == 3 || type == 1 ? speed >= 3 ? (interval > 3 ? (1 << interval - 4) + "ms" : (125 << interval - 1) + "us") : interval + "ms" : "0ms";
        String[] files = {"bEndpointAddress", hex(address, 2), "bmAttributes", hex(r[i + 3], 2), "bInterval", hex(r[i + 6], 2), "bLength", "07", "wMaxPacketSize", hex(two(r, i + 4), 4),
                "type", new String[]{"Control", "Isoc", "Bulk", "Interrupt"}[type], "direction", type == 0 ? "both" : address > 127 ? "in" : "out", "interval", every};
        for (int k = 0; k < files.length; k += 2) put(sys, at + files[k], files[k + 1]);
    }

    private static List<Integer> faces(Usb.Item i) {
        List<Integer> all = new ArrayList<>();
        byte[] r = i.raw;
        int current = 0;
        for (int k = 18; k + 8 < r.length; k += Math.max(2, r[k] & 255)) {
            if (r[k + 1] == 2) current = r[k + 5] & 255;
            else if (r[k + 1] == 4 && current == i.configuration && !all.contains(r[k + 2] & 255)) all.add(r[k + 2] & 255);
        }
        return all;
    }

    private static int two(byte[] r, int i) { return r[i] & 255 | (r[i + 1] & 255) << 8; }

    private static String hex(int v, int digits) { return String.format("%0" + digits + "x", digits == 2 ? v & 255 : v & 0xFFFF); }

    private static String big(int v, int digits) { return hex(v, digits).toUpperCase(java.util.Locale.ROOT); }

    private static void put(File in, String name, Object value) { put(in, name, (value + "\n").getBytes(StandardCharsets.UTF_8)); }

    /** Replaces a file in one step, and only when it says something new. */
    private static void put(File in, String name, byte[] b) {
        File f = new File(in, name), t = new File(f.getPath() + "~");
        try {
            if (f.length() == b.length && f.isFile() && Arrays.equals(Files.readAllBytes(f.toPath()), b)) return;
            f.getParentFile().mkdirs();
            Files.write(t.toPath(), b);
            Files.move(t.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) { Log.w("UsbTree", name, e); }
    }

    /** Both names begin at /sys. The link itself has to work under any name for that folder. */
    private static void link(File sys, String at, String to) {
        File f = new File(sys, at);
        f.getParentFile().mkdirs();
        f.delete();
        try { Os.symlink("../".repeat((int) at.chars().filter(x -> x == '/').count()) + to, f.getPath()); } catch (ErrnoException e) { Log.w("UsbTree", at, e); }
    }

    // ---- vm-usb info ----

    static String text(Usb.Item i, boolean allowed, String ports) {
        StringBuilder s = new StringBuilder();
        byte[] r = i.raw;
        String[] rows = {"Name", i.name(), "ID", i.id(), "Place", "/dev/bus/usb/" + i.place(), "Serial number", i.serial == null ? allowed ? "none" : "known once you allow it" : i.serial, "Speed", SPEEDS[i.speed] + " Mbit/s",
                "Power", i.device.getConfigurationCount() > 0 ? "up to " + i.device.getConfiguration(0).getMaxPower() + " mA" : "", "Serial port", ports.isEmpty() ? "none" : ports, "Allowed", allowed ? "yes" : "not yet. Android asks when a program opens it"};
        for (int k = 0; k < rows.length; k += 2) s.append(String.format("%-15s%s\n", rows[k], rows[k + 1]));
        for (int k = 18; k + 8 < r.length; k += Math.max(2, r[k] & 255)) if (r[k + 1] == 4) {
            int kind = r[k + 5] & 255;
            String what = kind < CLASSES.length && CLASSES[kind] != null ? CLASSES[kind] : kind == 255 ? "the maker's own" : kind == 224 ? "wireless" : kind == 254 ? "special, such as for new firmware" : "other";
            s.append(String.format("Interface %-5s%s (class %02x, subclass %02x, protocol %02x), %d endpoint%s%s\n", r[k + 2] & 255, what, kind, r[k + 6], r[k + 7], r[k + 4], r[k + 4] == 1 ? "" : "s", r[k + 3] == 0 ? "" : ", alternate " + r[k + 3]));
        }
        return s.toString().trim();
    }
}
