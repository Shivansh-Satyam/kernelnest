package dev.pocketvm.app;

import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Installs a Linux system: the bundled Ubuntu, a download or an image file. Outlives the activity that started it. */
final class Installer {
    interface Listener { void onProgress(); void onDone(String error); }
    /** Writes the files of a system into an empty folder. */
    interface Source { void unpack(Context c, File into) throws Exception; }

    private static final String RELEASES = "https://cdimage.ubuntu.com/ubuntu-base/releases/";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    static Listener listener;
    /** Whoever asked for a machine in passing. It hears the end instead of the listener, which would open the new machine. */
    static Listener also;
    static boolean running;
    static volatile boolean cancelled;
    /** Percent done, or -1 while that is unknown. */
    static volatile int percent;
    static volatile String stage = "";

    private Installer() {}

    static void start(Context context, String folder, Source source) {
        if (running) return;
        running = true;
        VmService.keepAwake(context.getApplicationContext(), true);
        cancelled = false;
        percent = 0;
        stage = "Installing";
        Context app = context.getApplicationContext();
        app.startForegroundService(new Intent(app, VmService.class));
        new Thread(() -> {
            String error = null;
            // Unpack beside the final folder and rename last, so a killed install is never mistaken for a finished one.
            File part = new File(app.getFilesDir(), folder + ".partial"), root = new File(app.getFilesDir(), folder);
            try {
                Ubuntu.delete(part);
                if (!part.mkdirs()) throw new IOException("Cannot create " + part);
                source.unpack(app, part);
                File inner = new File(part, "rootfs");   // container images keep the system one level down
                if (!Ubuntu.installed(part) && Ubuntu.installed(inner)) part = inner;
                if (!Engine.volt(part)) { check(app, part); Ubuntu.configure(part); }
                Ubuntu.delete(root);
                if (!part.renameTo(root)) throw new IOException("Cannot finish installing");
            } catch (Exception | StackOverflowError e) {
                Log.e("VirtualMachine", "install failed", e);
                error = cancelled ? "Cancelled." : e.getMessage() == null ? e.toString() : e.getMessage();
            }
            try { Ubuntu.delete(new File(app.getFilesDir(), folder + ".partial")); } catch (IOException e) { Log.w("VirtualMachine", e); }
            String result = error;
            MAIN.post(() -> {
                running = false;
                VmService.keepAwake(app, false);
                if (result != null) Machine.forget(app, folder);
                Runnable then = () -> {
                    if (result == null) Ubuntu.use(app, root);
                    try {
                        if (also != null) also.onDone(result); else if (listener != null) listener.onDone(result);
                    } finally {
                        VmService.hold = false;
                        VmService.idle(app);
                    }
                };
                VmService.hold = true;
                if (result == null) VmService.closeAll(app, then); else then.run();
            });
        }, "ubuntu-install").start();
    }

    private static void progress(int p, String text) {
        if (p == percent && text.equals(stage)) return;
        percent = p;
        stage = text;
        MAIN.post(() -> { if (listener != null) listener.onProgress(); if (also != null) also.onProgress(); });
    }

    private static InputStream counted(InputStream in, long total, String text) {
        progress(total > 0 ? 0 : -1, text);
        return new FilterInputStream(in) {
            long done;
            private int add(int n) throws IOException {
                if (cancelled) throw new IOException("Cancelled");
                if (n > 0) done += n;
                if (total > 0) progress((int) Math.min(100, done * 100 / total), text);
                return n;
            }
            @Override public int read() throws IOException { int b = super.read(); if (b >= 0) add(1); return b; }
            @Override public int read(byte[] b, int o, int l) throws IOException { return add(super.read(b, o, l)); }
        };
    }

    private static InputStream gunzip(InputStream in) throws IOException { return new BufferedInputStream(new GZIPInputStream(in, 1 << 16), 1 << 16); }

    static final Source BUNDLED = (c, into) -> {
        try (AssetFileDescriptor fd = c.getAssets().openFd("rootfs.bin");
             InputStream in = gunzip(counted(fd.createInputStream(), fd.getLength(), "Installing Ubuntu"))) { untar(in, into, false); }
    };

    // ---- Versions published by Ubuntu ----

    private static HttpURLConnection open(Context c, String url) throws IOException {
        String p = Ubuntu.proxy(c);
        int colon = p.lastIndexOf(':');
        Proxy via = colon < 1 ? Proxy.NO_PROXY : new Proxy(Proxy.Type.HTTP, new InetSocketAddress(p.substring(0, colon), Integer.parseInt(p.substring(colon + 1))));
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection(via);
        h.setConnectTimeout(15000);
        h.setReadTimeout(30000);
        if (h.getResponseCode() != 200) throw new IOException("The server answered " + h.getResponseCode() + " for " + url);
        return h;
    }

    private static String fetch(Context c, String url) throws IOException {
        try (InputStream in = open(c, url).getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return out.toString("UTF-8");
        }
    }

    /** Released versions, newest first. Must not run on the main thread. */
    static List<String> versions(Context c) throws IOException {
        String now = new SimpleDateFormat("yy.MM", Locale.US).format(new Date());
        TreeSet<String> all = new TreeSet<>(Collections.reverseOrder());
        for (Matcher m = Pattern.compile("href=\"(\\d\\d\\.\\d\\d)/\"").matcher(fetch(c, RELEASES)); m.find(); )
            if (m.group(1).compareTo("16.04") >= 0 && m.group(1).compareTo(now) <= 0) all.add(m.group(1));
        return new ArrayList<>(all);
    }

    static Source download(String version) {
        return (c, into) -> {
            String dir = RELEASES + version + "/release/", arch = Ubuntu.arm(c) ? "arm64" : "amd64", name = null, sum = null;
            int best = -1;
            for (Matcher m = Pattern.compile("([0-9a-f]{64}) [ *](ubuntu-base-\\d+\\.\\d+(?:\\.(\\d+))?-base-" + arch + "\\.tar\\.gz)").matcher(fetch(c, dir + "SHA256SUMS")); m.find(); ) {
                int point = m.group(3) == null ? 0 : Integer.parseInt(m.group(3));
                if (point > best) { best = point; sum = m.group(1); name = m.group(2); }
            }
            if (name == null) throw new IOException("Ubuntu " + version + " is not published for this phone's processor.");
            fetchImage(c, dir + name, "Ubuntu " + version, sum, into);
        };
    }

    // ---- Other systems, from the Linux Containers project, which rebuilds them every day ----

    private static final String IMAGES = "https://images.linuxcontainers.org/";
    /** Those that can work here, in the order shown: the project's name, then the proper one. */
    private static final String[][] SYSTEMS = {{"Kali", "Kali Linux"}, {"Mint", "Linux Mint"}, {"Debian", "Debian"}, {"Fedora", "Fedora"}, {"Archlinux", "Arch Linux"}, {"Opensuse", "openSUSE"},
            {"Rockylinux", "Rocky Linux"}, {"Almalinux", "AlmaLinux"}, {"Alpine", "Alpine Linux"}, {"Voidlinux", "Void Linux"}, {"Devuan", "Devuan"}};

    record Image(String name, String folder, String path, String sha256, long size, boolean desktop) {}

    /** What is published for this device's processor. Must not run on the main thread. */
    static List<Image> systems(Context c) throws IOException, JSONException {
        JSONObject all = new JSONObject(fetch(c, IMAGES + "streams/v1/images.json")).getJSONObject("products");
        String arch = Ubuntu.arm(c) ? "arm64" : "amd64";
        List<Image> found = new ArrayList<>();
        for (String[] s : SYSTEMS) {
            List<Image> of = new ArrayList<>();
            for (Iterator<String> i = all.keys(); i.hasNext(); ) {
                JSONObject p = all.getJSONObject(i.next()), v = p.getJSONObject("versions");
                if (!s[0].equals(p.optString("os")) || !arch.equals(p.optString("arch")) || !"default".equals(p.optString("variant"))) continue;
                String newest = "", release = p.getString("release");
                for (Iterator<String> k = v.keys(); k.hasNext(); ) { String n = k.next(); if (n.compareTo(newest) > 0) newest = n; }
                if (newest.isEmpty()) continue;
                JSONObject file = v.getJSONObject(newest).getJSONObject("items").optJSONObject("root.tar.xz");
                if (file == null) continue;
                String title = s[1] + (release.equals("current") ? "" : " " + p.optString("release_title", release));
                boolean desktop = s[0].equals("Kali") || s[0].equals("Mint") || s[0].equals("Debian") || s[0].equals("Devuan");
                of.add(new Image(title, "os-" + s[0].toLowerCase(Locale.US) + "-" + release.toLowerCase(Locale.US), file.getString("path"), file.getString("sha256"), file.getLong("size"), desktop));
            }
            of.sort((a, b) -> b.name().compareTo(a.name()));
            found.addAll(of);
        }
        return found;
    }

    /** The newest build of one system, looked up when the installation starts. */
    static Source latest(String os, String release) {
        return (c, into) -> {
            progress(-1, "Looking up the newest version");
            String folder = "os-" + (os + "-" + release).toLowerCase(Locale.US);
            for (Image i : systems(c)) if (i.folder().equals(folder)) { download(i).unpack(c, into); return; }
            throw new IOException(os + " is not published for this phone's processor right now.");
        };
    }

    static Source download(Image i) { return (c, into) -> fetchImage(c, IMAGES + i.path(), i.name(), i.sha256(), into); }

    /** Unpacks while downloading. The files only become a usable system after the checksum of the whole download is right. */
    private static void fetchImage(Context c, String url, String name, String sha256, File into) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        HttpURLConnection h = open(c, url);
        try (InputStream raw = new DigestInputStream(counted(h.getInputStream(), h.getContentLengthLong(), "Downloading " + name), sha)) {
            untar(url.endsWith(".xz") ? new BufferedInputStream(new XZInputStream(raw), 1 << 16) : gunzip(raw), into, false);
            byte[] rest = new byte[8192];
            while (raw.read(rest) >= 0) { }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : sha.digest()) hex.append(String.format("%02x", b));
        if (!hex.toString().equals(sha256)) throw new IOException("The download was damaged. Try again.");
    }

    // ---- Image files ----

    static Source file(Uri uri) {
        return (c, into) -> {
            try (ParcelFileDescriptor fd = c.getContentResolver().openFileDescriptor(uri, "r")) {
                byte[] h = new byte[32774];
                try (InputStream in = c.getContentResolver().openInputStream(uri)) { read(in, h); }
                String iso = new String(h, 32769, 5, StandardCharsets.ISO_8859_1), start = new String(h, 0, 6, StandardCharsets.ISO_8859_1);
                boolean gz = start.startsWith("\u001f\u008b"), xz = start.startsWith("\u00fd7zXZ"), tar = new String(h, 257, 5, StandardCharsets.ISO_8859_1).equals("ustar");
                if (gz || xz || tar) {
                    InputStream in = counted(new FileInputStream(fd.getFileDescriptor()), fd.getStatSize(), "Installing the image");
                    untar(gz ? gunzip(in) : new BufferedInputStream(xz ? new XZInputStream(in) : in, 1 << 16), into, false);
                } else if (iso.equals("CD001") || start.startsWith("hsqs")) convert(c, uri, fd, into);
                else throw new IOException("This file is not a system image the app can read. Use an .iso, .squashfs, .tar.gz or .tar.xz file.");
            }
        };
    }

    /** ISO and squashfs images are read by tools inside a system that is already installed. */
    private static void convert(Context c, Uri uri, ParcelFileDescriptor fd, File into) throws Exception {
        File helper = Ubuntu.root(c);
        for (File m : Ubuntu.machines(c)) if (!Ubuntu.debian(helper)) helper = m;
        if (!Ubuntu.debian(helper)) throw new IOException("Install the included Ubuntu first; it is needed to read this kind of image.");
        progress(-1, "Preparing the image. This can take several minutes");
        File copy = new File(c.getCacheDir(), "image"), log = new File(c.getCacheDir(), "image.log"), in = new File("/proc/self/fd/" + fd.getFd());
        try {
            try (InputStream test = new FileInputStream(in)) { test.read(); } catch (IOException e) {
                // Not a plain file on this phone, for example one that is still in the cloud.
                try (InputStream from = counted(c.getContentResolver().openInputStream(uri), fd.getStatSize(), "Copying the image"); OutputStream out = new FileOutputStream(copy)) {
                    byte[] b = new byte[1 << 16];
                    for (int n; (n = from.read(b)) > 0; ) out.write(b, 0, n);
                }
                in = copy;
            }
            Process p = Ubuntu.process(c, helper, "/usr/local/bin/vm-import").redirectInput(in).redirectError(log).start();
            try { untar(new BufferedInputStream(counted(p.getInputStream(), 0, "Unpacking the image. This can take several minutes"), 1 << 16), into, true); }
            catch (Exception e) {
                // When the tools gave up first, their reason says more than "the image is empty".
                if (!cancelled && p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() != 0) throw new IOException(lastLine(log), e);
                p.destroy();
                throw e;
            }
            if (p.waitFor() != 0) throw new IOException(lastLine(log));
        } finally { copy.delete(); log.delete(); }
    }

    private static String lastLine(File log) throws IOException {
        List<String> l = Files.readAllLines(log.toPath(), StandardCharsets.ISO_8859_1);
        return l.isEmpty() ? "The image could not be read." : l.get(l.size() - 1);
    }

    /** Refuses images made for another kind of processor, which could never start. */
    private static void check(Context c, File root) throws IOException {
        byte[] h = new byte[20];
        for (String program : new String[]{"bin/bash", "bin/busybox"})
            if (h[0] == 0) try (InputStream in = new FileInputStream(new File(root, program))) { read(in, h); } catch (IOException e) { /* try the next one */ }
        if (h[0] == 0) throw new IOException("There is no complete Linux system in this image.");
        int machine = h[18] & 255 | (h[19] & 255) << 8, wanted = Ubuntu.arm(c) ? 183 : 62;
        if (machine != wanted) throw new IOException("This image is for " + (machine == 62 || machine == 3 ? "PC (amd64)" : machine == 183 ? "ARM (arm64)" : "other")
                + " processors. This device needs the " + (wanted == 183 ? "arm64" : "amd64") + " version.");
    }

    /** Several archives can follow each other when joined is set; later files then replace earlier ones. */
    static void untar(InputStream in, File root, boolean joined) throws Exception {
        byte[] h = new byte[512], buf = new byte[1 << 16];
        String longName = null, longLink = null, top = root.getCanonicalPath();
        File checked = null;
        java.util.Set<String> deleted = new java.util.HashSet<>();
        boolean any = false;
        while (read(in, h) == 512) {
            if (h[0] == 0) { if (joined) continue; break; }
            long size = number(h, 124, 12);
            int mode = (int) number(h, 100, 8);
            char type = (char) h[156];
            if (type == 'L' || type == 'K' || type == 'x' || type == 'g') {
                byte[] d = new byte[(int) size];
                if (read(in, d) != d.length) throw new EOFException("The image is cut short");
                skip(in, pad(size));
                if (type == 'L') longName = text(d, 0, d.length);
                else if (type == 'K') longLink = text(d, 0, d.length);
                else if (type == 'x') for (String r : new String(d, StandardCharsets.UTF_8).split("\n")) {
                    int sp = r.indexOf(' '), eq = r.indexOf('=');
                    if (sp < 0 || eq < sp) continue;
                    if (r.substring(sp + 1, eq).equals("path")) longName = r.substring(eq + 1);
                    if (r.substring(sp + 1, eq).equals("linkpath")) longLink = r.substring(eq + 1);
                }
                continue;
            }
            String name = longName != null ? longName : text(h, 0, 100), link = longLink != null ? longLink : text(h, 157, 100);
            if (longName == null && h[262] == 0 && h[345] != 0) name = text(h, 345, 155) + "/" + name;
            longName = longLink = null;
            any = true;

            File f = inside(root, name);
            if (!f.equals(root)) {
                File parent = f.getParentFile();
                if (!parent.equals(checked)) {
                    parent.mkdirs();
                    // A link inside the image must not lead the files after it out of the new system's folder.
                    if (!(parent.getCanonicalPath() + "/").startsWith(top + "/")) throw new IOException("Bad path in the image: " + name);
                    checked = parent;
                }
                if (type != '5' && Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) { Ubuntu.delete(f); checked = null; }
                switch (type) {
                    case '5' -> { if (!f.isDirectory()) { Files.deleteIfExists(f.toPath()); f.mkdirs(); checked = null; } Os.chmod(f.getPath(), mode & 07777 | 0700); owner(f, h); }
                    case '2' -> Os.symlink(link, f.getPath());
                    case '1' -> { if (deleted.contains(inside(root, link).getPath())) deleted.add(f.getPath()); else hardLink(inside(root, link), f); }
                    case '0', 0 -> {
                        try (OutputStream out = new FileOutputStream(f)) {
                            for (long left = size; left > 0; ) {
                                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                                if (n < 0) throw new EOFException("The image is cut short");
                                out.write(buf, 0, n);
                                left -= n;
                            }
                        }
                        Os.chmod(f.getPath(), mode & 07777 | 0600);
                        owner(f, h);
                        skip(in, pad(size));
                        continue;
                    }
                    // Device nodes come from Android's own /dev. In stacked images one marks a file that the upper layer removed, and links to it mark more.
                    default -> deleted.add(f.getPath());
                }
            }
            skip(in, size + pad(size));
        }
        if (!any) throw new EOFException("The image is empty");
    }

    /** Every file belongs to the app. Who should own it is only noted down, for when the machine runs with its own kernel (native/engine.c reads it). */
    private static void owner(File f, byte[] h) {
        long uid = number(h, 108, 8), gid = number(h, 116, 8);
        if ((uid | gid) == 0 || uid > 60000 || gid > 60000) return;
        try { Os.setxattr(f.getPath(), "user.vm", (uid + " " + gid + " 0 0").getBytes(StandardCharsets.US_ASCII), 0); } catch (android.system.ErrnoException e) { /* then it is root's */ }
    }

    /** Android forbids apps from making hard links. Small files become copies; big ones, which can have a hundred names, become symlinks. */
    private static void hardLink(File target, File f) throws Exception {
        if (Files.isSymbolicLink(target.toPath()) || target.length() < 1 << 20)
            Files.copy(target.toPath(), f.toPath(), StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
        else Os.symlink(f.getParentFile().getCanonicalFile().toPath().relativize(target.getCanonicalFile().toPath()).toString(), f.getPath());
    }

    // InputStream.readNBytes and skipNBytes do the same but need Android 13 and 14.
    private static int read(InputStream in, byte[] b) throws IOException {
        int n = 0;
        for (int r; n < b.length && (r = in.read(b, n, b.length - n)) >= 0; ) n += r;
        return n;
    }

    private static void skip(InputStream in, long n) throws IOException {
        while (n > 0) {
            long s = in.skip(n);
            if (s <= 0) { if (in.read() < 0) throw new EOFException("The image is cut short"); s = 1; }
            n -= s;
        }
    }

    private static File inside(File root, String name) throws IOException {
        File f = new File(root, name).toPath().normalize().toFile();
        if (!f.toPath().startsWith(root.toPath())) throw new IOException("Bad path in the image: " + name);
        return f;
    }

    private static long pad(long size) { return (512 - size % 512) % 512; }

    private static String text(byte[] b, int off, int len) {
        int n = 0;
        while (n < len && b[off + n] != 0) n++;
        return new String(b, off, n, StandardCharsets.UTF_8);
    }

    private static long number(byte[] b, int off, int len) {
        if ((b[off] & 0x80) != 0) {   // sizes too big for the usual octal digits
            long v = b[off] & 0x7F;
            for (int i = 1; i < len; i++) v = v << 8 | b[off + i] & 255;
            return v;
        }
        String s = text(b, off, len).trim();
        return s.isEmpty() ? 0 : Long.parseLong(s, 8);
    }
}
