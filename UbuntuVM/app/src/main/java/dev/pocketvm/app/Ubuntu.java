package dev.pocketvm.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.ProxyInfo;
import android.os.Environment;
import android.os.Process;
import android.os.SystemClock;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.system.ErrnoException;
import android.system.Os;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/** Where the Linux systems live, how they are configured, and the command line that starts them. Ubuntu is the built-in one. */
final class Ubuntu {
    static final String ROOT = "root_mode", COMPAT = "compat_mode", MACHINE = "machine", PROXY = "proxy";
    private static final String[] SU_PATHS = {"/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su", "/sbin/su", "/product/bin/su"};

    record Launch(String path, String[] args, String[] env) {}

    // Android lets an app's files be read by nobody else. In a machine with its own kernel that would lock out every program that does not run as root.
    static { Os.umask(0022); }

    private Ubuntu() {}

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("vm", Context.MODE_PRIVATE); }

    /** The folder of the system in use. Each installed system has its own folder, named "ubuntu", "ubuntu-..." or "os-...". */
    static File root(Context c) { return new File(c.getFilesDir(), prefs(c).getString(MACHINE, "ubuntu")); }

    static boolean installed(Context c) { return installed(root(c)); }

    /** Checks the link itself: some systems link /bin/sh to an absolute path that only makes sense inside them. */
    static boolean installed(File root) { return Files.exists(new File(root, "bin/sh").toPath(), LinkOption.NOFOLLOW_LINKS) || Engine.volt(root); }

    /** Whether it uses Debian's package tools, as Ubuntu, Debian and Kali do. The desktop and the image tools need them. */
    static boolean debian(File root) { return new File(root, "usr/bin/apt-get").exists(); }

    static List<File> machines(Context c) {
        List<File> l = new ArrayList<>();
        File[] all = c.getFilesDir().listFiles((d, n) -> (n.startsWith("ubuntu") || n.startsWith("os-")) && !n.endsWith(".partial"));
        if (all != null) for (File f : all) if (installed(f)) l.add(f);
        Collections.sort(l);
        return l;
    }

    static void use(Context c, File machine) { prefs(c).edit().putString(MACHINE, machine.getName()).apply(); }

    /** The system's own name for itself, such as "Ubuntu 24.04.5 LTS". */
    static String name(File root) {
        String n = release(root, "PRETTY_NAME");
        if (n.isEmpty()) n = root.getName();
        int at = root.getName().lastIndexOf('_');   // a second machine with the same system
        return at < 0 ? n : n + " (" + root.getName().substring(at + 1) + ")";
    }

    /** The logo of a machine's system. */
    static android.graphics.drawable.Drawable logo(Context c, File m, float size) {
        String id = Engine.volt(m) ? "volt" : release(m, "ID");
        return Hud.badge(c, id, title(m), Hud.brand(id), size);
    }

    /** A short name, such as "Kali Linux" or "Ubuntu". */
    static String title(File root) {
        String n = switch (release(root, "ID")) { case "kali" -> "Kali Linux"; case "ubuntu" -> "Ubuntu"; case "debian" -> "Debian"; default -> release(root, "NAME"); };
        if (n.isEmpty()) n = root.getName();
        int at = root.getName().lastIndexOf('_');
        return at < 0 ? n : n + " " + root.getName().substring(at + 1);
    }

    static String version(File root) {
        String v = release(root, "VERSION").replaceAll("\\s*\\(.*", "");
        if (v.isEmpty()) v = release(root, "VERSION_ID");
        return v.isEmpty() ? "Rolling" : v;
    }

    /** The app can add its desktop to Debian's family, except to Ubuntu versions that are too old for it. */
    static boolean canHaveDesktop(File root) { return debian(root) && !("ubuntu".equals(release(root, "ID")) && release(root, "VERSION_ID").compareTo("20.04") < 0); }

    static String release(File root, String key) {
        try {
            for (String line : Files.readAllLines(new File(root, "etc/os-release").toPath()))
                if (line.startsWith(key + "=")) return line.substring(key.length() + 1).replace("\"", "").trim();
        } catch (IOException | RuntimeException e) { /* an image without one still works */ }
        return "";
    }

    static boolean arm(Context c) { return c.getApplicationInfo().nativeLibraryDir.endsWith("arm64"); }

    /** "host:port" of the internet proxy set in the app, or else the one Android uses; empty for none. */
    static String proxy(Context c) {
        String p = prefs(c).getString(PROXY, "");
        if (!p.isEmpty()) return p;
        ProxyInfo i = c.getSystemService(ConnectivityManager.class).getDefaultProxy();
        return i == null || i.getHost() == null || i.getHost().isEmpty() || i.getPort() <= 0 ? "" : i.getHost() + ":" + i.getPort();
    }

    /** The phone's time zone, under a name the machine knows: newer systems no longer carry old names such as Asia/Calcutta. */
    static String zone(File root) {
        TimeZone now = TimeZone.getDefault();
        File known = new File(root, "usr/share/zoneinfo");
        if (!known.isDirectory() || new File(known, now.getID()).exists()) return now.getID();
        String country = region(now.getID());
        for (String id : TimeZone.getAvailableIDs(now.getRawOffset()))
            if (id.contains("/") && region(id).equals(country) && TimeZone.getTimeZone(id).hasSameRules(now) && new File(known, id).exists()) return id;
        return now.getID();
    }

    private static String region(String id) {
        try { return android.icu.util.TimeZone.getRegion(id); } catch (IllegalArgumentException e) { return "?" + id; }
    }

    static String findSu() {
        for (String p : SU_PATHS) if (new File(p).exists()) return p;
        return null;
    }

    /** One-time changes that make a stock Ubuntu image work without its own kernel or init. */
    static void configure(File root) throws IOException, ErrnoException {
        String host = release(root, "ID").replaceAll("[^a-z0-9]", "") + "-vm";
        write(root, "etc/hostname", host + "\n");
        write(root, "etc/hosts", "127.0.0.1 localhost " + host + "\n::1 localhost ip6-localhost\n");
        String first = "apk add NAME";
        if (debian(root)) {
            first = "apt install NAME";
            // apt normally drops to the _apt user, which is impossible when root is emulated.
            write(root, "etc/apt/apt.conf.d/99virtual-machine", "APT::Sandbox::User \"root\";\n");
            // There is no systemd here, so packages must not try to start services while installing.
            write(root, "usr/sbin/policy-rc.d", "#!/bin/sh\nexit 101\n");
            Os.chmod(new File(root, "usr/sbin/policy-rc.d").getPath(), 0755);
        } else if (new File(root, "etc/pacman.conf").exists()) {
            first = "pacman -S NAME";
            // The same for pacman, which also cannot measure free space through Android.
            Path conf = new File(root, "etc/pacman.conf").toPath();
            String text = new String(Files.readAllBytes(conf), StandardCharsets.UTF_8).replaceAll("(?m)^(DownloadUser|CheckSpace)", "#$1").replaceFirst("(?m)^#?DisableSandbox.*$", "");
            Files.write(conf, text.replaceFirst("(?m)^\\[options\\]$", "[options]\nDisableSandbox").getBytes(StandardCharsets.UTF_8));
        } else if (Files.exists(new File(root, "usr/bin/dnf").toPath(), LinkOption.NOFOLLOW_LINKS)) first = "dnf install NAME";
        else if (new File(root, "usr/bin/zypper").exists()) first = "zypper install NAME";
        else if (Files.exists(new File(root, "usr/bin/xbps-install").toPath(), LinkOption.NOFOLLOW_LINKS)) first = "xbps-install NAME";
        write(root, "etc/profile.d/virtual-machine.sh",
                "if [ ! -e \"$HOME/.vm-welcome\" ]; then\n  touch \"$HOME/.vm-welcome\"\n"
                + "  (. /etc/os-release; echo \"$PRETTY_NAME is ready. You are root inside it.\")\n"
                + "  echo 'Android system: /android'\n"
                + "  if [ -d /sdcard ]; then echo 'Phone storage:  /sdcard'; else echo 'Phone storage:  off (Settings > Permissions)'; fi\n"
                + "  echo 'Add programs:   " + first + "'\nfi\n");
    }

    /** Android gives each app numeric groups Ubuntu has no names for, which makes login shells complain. */
    private static void nameAndroidGroups(File root) throws IOException {
        Path group = new File(root, "etc/group").toPath();
        StringBuilder sb = new StringBuilder(new String(Files.readAllBytes(group), StandardCharsets.UTF_8));
        Set<String> ids = new LinkedHashSet<>();
        ids.add(String.valueOf(Process.myUid()));
        for (String line : Files.readAllLines(new File("/proc/self/status").toPath()))
            if (line.startsWith("Groups:")) Collections.addAll(ids, line.substring(7).trim().split("\\s+"));
        for (String id : ids)
            if (!id.isEmpty() && !sb.toString().contains(":" + id + ":")) sb.append("android_").append(id).append(":x:").append(id).append(":\n");
        Files.write(group, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    static boolean desktopInstalled(Context c) { return desktopInstalled(root(c)); }

    static boolean desktopInstalled(File root) { return new File(root, "var/lib/vm-desktop-ready").exists(); }

    /** Whether this machine opens with the phone interface instead of the PC-style desktop. */
    static boolean phone(Context c) { return phone(c, root(c)); }

    static boolean phone(Context c, File root) { return prefs(c).getBoolean(root.getName() + ".phone", false); }

    static void phone(Context c, String folder, boolean on) { prefs(c).edit().putBoolean(folder + ".phone", on).apply(); }

    /** Machines from before the phone interface lack a few small packages it needs. */
    static boolean phoneInstalled(Context c) { return new File(root(c), "usr/share/doc/gir1.2-wnck-3.0").exists() && new File(root(c), "usr/lib/python3/dist-packages/gi").exists(); }

    static File desktopSocket(Context c) { return new File(root(c), "tmp/.vm-desktop.sock"); }

    /** Builds the command for a new session. Also refreshes what can change between runs, such as DNS. */
    static Launch launch(Context c, String... command) throws IOException, ErrnoException { return launch(c, root(c), command); }

    /** One at a time: two threads that put the same scripts in place would trip over each other. */
    private static synchronized Launch launch(Context c, File root, String... command) throws IOException, ErrnoException {
        // Two kernels that change the same files without knowing of each other would damage them.
        if (Engine.runs(root)) throw new IOException("This machine is running with its own kernel. Turn it off first.");
        if (Engine.volt(root)) throw new IOException("Volt only runs in the real virtual machine.");
        Firewall.gate(c);
        SharedPreferences prefs = prefs(c);
        File lib = new File(c.getApplicationInfo().nativeLibraryDir);
        String su = prefs.getBoolean(ROOT, false) ? findSu() : null;

        write(root, "etc/resolv.conf", dns(c));
        nameAndroidGroups(root);   // Android adds a group when storage access is allowed
        Hud.load(c);
        StringBuilder look = new StringBuilder();
        for (int x : new int[]{Hud.ACCENT, Hud.PANEL, Hud.LINE, Hud.TEXT, Hud.DIM}) look.append(String.format(java.util.Locale.US, "#%06x ", x & 0xFFFFFF));
        write(root, "usr/local/share/virtual-machine/look", look.toString() + Math.round(Hud.scale * 100) + " " + Hud.theme.key() + String.format(java.util.Locale.US, " #%06x #%06x #%06x\n", Hud.INK & 0xFFFFFF, Hud.RAISED & 0xFFFFFF, Hud.SECOND & 0xFFFFFF));
        for (String name : new String[]{"vm-desktop", "vm-import", "vm-setup", "vm-home", "vm-kernel"}) script(c, root, name, name);
        script(c, root, "vm-bwrap", "bwrap");
        script(c, root, "vm-nmap", "nmap");
        script(c, root, "vm-nmcli", "nmcli");
        script(c, root, "vm-capture", "vm-capture");
        for (String name : new String[]{"tcpdump", "tshark", "dumpcap"}) script(c, root, "vm-tcpdump", name);
        for (String at : new String[]{"libexec", libraries(root)}) script(c, root, "vm-extcap", "../../" + at + "/wireshark/extcap/vm-traffic");   // the first since Wireshark 4.6
        if (debian(root)) { script(c, root, "vm-apt", "apt"); script(c, root, "vm-apt", "apt-get"); script(c, root, "vm-sysusers", "systemd-sysusers"); script(c, root, "vm-tmpfiles", "systemd-tmpfiles");
            // apt gives the scripts of packages a path of its own, and without this they would pass by the two programs above.
            write(root, "etc/apt/apt.conf.d/90virtual-machine-path", "DPkg::Path \"/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\";\n"); }
        if ("kali".equals(release(root, "ID"))) new File(root, "root/.hushlogin").createNewFile();   // hides its hint about missing tools at every login: the app offers them itself
        Tools.install(c, root);
        Devices.programs(c, root);
        Sound.attach(c, root);
        script(c, root, "vm-sound", "vm-sound");
        // The typefaces of the phone layout: the phone's own, and the app's for commands.
        File roboto = new File("/system/fonts/Roboto-Regular.ttf"), mine = new File(root, "usr/local/share/fonts/virtual-machine/Roboto.ttf");
        if (roboto.canRead() && !mine.exists()) { mine.getParentFile().mkdirs(); Files.copy(roboto.toPath(), mine.toPath()); }
        for (int[] f : new int[][]{{R.font.mono_regular, 400}, {R.font.mono_bold, 700}, {R.font.mono_extrabold, 800}}) {
            File to = new File(root, "usr/local/share/fonts/virtual-machine/JetBrainsMono-" + f[1] + ".ttf");
            if (to.exists()) continue;
            to.getParentFile().mkdirs();
            try (InputStream in = c.getResources().openRawResource(f[0])) { Files.copy(in, to.toPath()); }
        }
        // One character that no usual font has: the K in a ring of Kali's prompt.
        File symbols = new File(root, "usr/local/share/fonts/virtual-machine/VirtualMachineSymbols.ttf");
        if (!symbols.exists()) try (InputStream in = c.getAssets().open("symbols.ttf")) { Files.copy(in, symbols.toPath()); }
        // PRoot asks for its libraries by names an APK cannot carry, and the APK path changes on every update.
        File links = new File(c.getFilesDir(), "lib");
        links.mkdirs();
        link(new File(lib, "libtalloc.so"), new File(links, "libtalloc.so.2"));
        link(new File(lib, "libandroid-shmem.so"), new File(links, "libandroid-shmem.so"));
        File tmp = new File(c.getFilesDir(), "proot-tmp");   // not the cache folder: Android empties that when storage runs low
        tmp.mkdirs();

        List<String> a = new ArrayList<>(List.of(new File(lib, "libproot.so").getPath(),
                "--kill-on-exit", "--link2symlink", "--sysvipc", "-0", "-r", root.getPath(), "-w", "/root",
                "-b", "/dev/urandom:/dev/random", "-b", "/proc",
                "-b", "/proc/self/fd:/dev/fd", "-b", "/proc/self/fd/0:/dev/stdin",
                "-b", "/proc/self/fd/1:/dev/stdout", "-b", "/proc/self/fd/2:/dev/stderr",
                "-b", new File(root, "tmp") + ":/dev/shm"));
        Devices.attach(c, root, a, su != null);
        Net.attach(c, a, su != null);
        // Android keeps ports below 1024 to itself. PRoot opens the port 2000 higher instead, also for programs that native/shim_net.c does not reach.
        if (su == null) a.add(1, "-p");
        Machine machine = Machine.of(c, root);
        fakeProc(c, a, machine);
        Bridge.start(c);
        Pulse.start(c);

        boolean storage = Environment.isExternalStorageManager();
        if (su != null) {
            bind(root, a, "/", "/android");
        } else {
            // Not /data: the app keeps its own switches there, and Linux must not reach them. Apps may not list "/", so each top-level folder is attached by itself.
            for (String d : new String[]{"system", "system_ext", "product", "vendor", "odm", "apex", "sys"})
                if (new File("/" + d).exists()) bind(root, a, "/" + d, "/android/" + d);
        }
        if (storage || su != null) {
            for (StorageVolume v : c.getSystemService(StorageManager.class).getStorageVolumes()) {
                File dir = v.getDirectory();   // null while a card is not mounted
                if (dir != null) bind(root, a, dir.getPath(), v.isPrimary() ? "/sdcard" : "/media/" + dir.getName());
            }
        }
        bind(root, a, Code.folder(c).getPath(), Code.GUEST);   // the user's own code, the same in every machine
        // Lets Android's own programs, such as /system/bin/getprop, run from inside Ubuntu.
        for (String d : new String[]{"/system", "/apex", "/linkerconfig/ld.config.txt"})
            if (new File(d).exists()) Collections.addAll(a, "-b", d);

        String shell = Tools.shell(root);
        Collections.addAll(a, "/usr/bin/env", "-i", "HOME=/root", "USER=root", "LOGNAME=root", "SHELL=" + shell,
                "LANG=C.UTF-8", "TERM=xterm-256color", "COLORTERM=truecolor", "TMPDIR=/tmp", "TZ=" + zone(root),
                "SYSTEMD_DEVICE_VERIFY_SYSFS=0",   // programs look for cameras and the like in /sys, and would not trust ours
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games", "PULSE_SERVER=unix:/run/vm/pulse");
        a.addAll(Tools.environment(machine));
        if (!Devices.glibc(root)) a.add("LD_PRELOAD=" + Devices.SHIM);
        String proxy = proxy(c);
        if (!proxy.isEmpty()) for (String v : new String[]{"http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY"}) a.add(v + "=http://" + proxy);
        Collections.addAll(a, command.length > 0 ? command : new String[]{shell, "-l"});

        if (machine.limitsCores() && new File("/system/bin/taskset").exists()) a.addAll(0, List.of("/system/bin/taskset", Long.toHexString(machine.coreMask())));

        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/system/bin");
        env.put("LD_LIBRARY_PATH", links.getPath());
        env.put("PROOT_LOADER", new File(lib, "libproot_loader.so").getPath());
        env.put("PROOT_TMP_DIR", tmp.getPath());
        // Shared memory that databases need: PRoot would leave it to a library that only works inside the Termux app and waits forever elsewhere.
        env.put("PROOT_DONT_SHARE_LIBANDROID_SHMEM", "1");
        if (prefs.getBoolean(COMPAT, false)) env.put("PROOT_NO_SECCOMP", "1");

        if (su == null) {
            List<String> e = new ArrayList<>();
            env.forEach((k, v) -> e.add(k + "=" + v));
            return new Launch(a.get(0), a.toArray(new String[0]), e.toArray(new String[0]));
        }
        StringBuilder sh = new StringBuilder();
        env.forEach((k, v) -> sh.append(k).append('=').append(quote(v)).append(' '));
        for (String s : a) sh.append(quote(s)).append(' ');
        // Files made as real root must be handed back (owner and SELinux label), or Ubuntu could not read them with root mode off.
        int uid = Process.myUid();
        sh.append("; r=$?; /system/bin/chown -hR ").append(uid).append(':').append(uid).append(' ').append(quote(root.getPath()))
                .append("; /system/bin/chcon -hR \"$(/system/bin/stat -c %C ").append(quote(root.getPath())).append(")\" ").append(quote(root.getPath())).append("; exit $r");
        return new Launch(su, new String[]{"su", "-c", sh.toString()}, new String[]{"PATH=/system/bin:/system/xbin", "TERM=xterm-256color"});
    }

    /** Puts one of the app's own scripts in the machine's /usr/local/bin, which comes before the system's own programs. */
    /** The folder below /usr with this system's libraries: Debian and its relatives have one for each processor type, Fedora has lib64. */
    private static String libraries(File root) {
        for (String s : new String[]{"lib/aarch64-linux-gnu", "lib/x86_64-linux-gnu", "lib64"}) if (new File(root, "usr/" + s + "/libc.so.6").exists()) return s;
        return "lib";
    }

    /** Creates a folder that every user of the machine may open. */
    private static void folder(File f) throws ErrnoException {
        if (f.isDirectory()) return;
        folder(f.getParentFile());
        if (f.mkdir()) Os.chmod(f.getPath(), 0755);
    }

    static void script(Context c, File root, String asset, String name) throws IOException, ErrnoException {
        File to = new File(root, "usr/local/bin/" + name);
        folder(to.getParentFile());
        // A new file each time: rewriting one that a shell is still reading would confuse it. Renamed last, so that a program that starts right now finds one.
        File now = new File(to + ".new");
        try (InputStream in = c.getAssets().open(asset + ".sh")) { Files.copy(in, now.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        Os.chmod(now.getPath(), 0755);
        Os.rename(now.getPath(), to.getPath());
    }

    /** The same, for a helper that runs without a terminal. */
    static ProcessBuilder process(Context c, File root, String... command) throws IOException, ErrnoException {
        Launch l = launch(c, root, command);
        List<String> a = new ArrayList<>(List.of(l.args()));
        a.set(0, l.path());
        ProcessBuilder b = new ProcessBuilder(a);
        b.environment().clear();
        for (String e : l.env()) b.environment().put(e.substring(0, e.indexOf('=')), e.substring(e.indexOf('=') + 1));
        return b;
    }

    private static String quote(String s) { return "'" + s.replace("'", "'\\''") + "'"; }

    private static void bind(File root, List<String> args, String host, String guest) {
        new File(root, guest).mkdirs();
        Collections.addAll(args, "-b", host + ":" + guest);
    }

    /** Android hides some /proc files from apps; tools such as ps and top fail without them. */
    private static void fakeProc(Context c, List<String> args, Machine machine) throws IOException {
        File dir = new File(c.getFilesDir(), "proc");
        dir.mkdirs();
        long up = SystemClock.elapsedRealtime() / 1000, boot = System.currentTimeMillis() / 1000 - up;
        int cpus = machine.cores();
        StringBuilder stat = new StringBuilder("cpu  " + up * 10 + " 0 " + up * 5 + " " + up * 85 + " 0 0 0 0 0 0\n");
        for (int i = 0; i < cpus; i++) stat.append("cpu").append(i).append(' ').append(up).append(" 0 ").append(up).append(' ').append(up * 98).append(" 0 0 0 0 0 0\n");
        stat.append("intr 0\nctxt 0\nbtime ").append(boot).append("\nprocesses 1\nprocs_running 1\nprocs_blocked 0\n");
        // Android's SELinux is not Ubuntu's: older versions of dpkg see it, try to use it and fail. So it is hidden.
        File none = new File(c.getFilesDir(), "empty"), list = new File(dir, "filesystems");
        none.mkdirs();
        if (new File("/sys/fs/selinux").exists()) Collections.addAll(args, "-b", none.getPath() + ":/sys/fs/selinux");
        Files.write(list.toPath(), "nodev\tsysfs\nnodev\ttmpfs\nnodev\tproc\nnodev\tdevtmpfs\nnodev\tdevpts\n\text4\n\tvfat\n".getBytes(StandardCharsets.UTF_8));
        Collections.addAll(args, "-b", list.getPath() + ":/proc/filesystems");
        Map<String, String> files = new LinkedHashMap<>();
        files.put("stat", stat.toString());
        files.put("loadavg", "0.00 0.00 0.00 1/1 1\n");
        files.put("uptime", up + ".00 " + up * cpus + ".00\n");
        files.put("version", "Linux version " + System.getProperty("os.version") + " (android)\n");
        files.put("vmstat", "nr_free_pages 100000\npgpgin 0\npgpgout 0\npswpin 0\npswpout 0\n");
        files.put("sys/kernel/cap_last_cap", "40\n");
        for (Map.Entry<String, String> f : files.entrySet()) {
            String real = "/proc/" + f.getKey();
            if (readable(real)) continue;
            File fake = new File(dir, f.getKey().replace('/', '_'));
            Files.write(fake.toPath(), f.getValue().getBytes(StandardCharsets.UTF_8));
            Collections.addAll(args, "-b", fake.getPath() + ":" + real);
        }
        // Programs size themselves by these, so they show the machine's share and not the whole phone.
        Guard.writeMeminfo(c, machine.ramMb(), Guard.usedMb);
        Collections.addAll(args, "-b", dir + "/meminfo:/proc/meminfo");
        if (machine.limitsCores()) {
            List<Integer> cores = machine.coreList();
            StringBuilder info = new StringBuilder();
            for (String block : new String(Files.readAllBytes(new File("/proc/cpuinfo").toPath()), StandardCharsets.UTF_8).split("\n\n"))
                if (!block.startsWith("processor") || cores.contains(Integer.parseInt(block.substring(block.indexOf(':') + 1, block.indexOf('\n')).trim()))) info.append(block).append("\n\n");
            Files.write(new File(dir, "cpuinfo").toPath(), info.toString().getBytes(StandardCharsets.UTF_8));
            Collections.addAll(args, "-b", dir + "/cpuinfo:/proc/cpuinfo");
        }
    }

    private static boolean readable(String path) {
        try (InputStream in = new FileInputStream(path)) { return in.read() >= 0; } catch (IOException e) { return false; }
    }

    static String dns(Context c) {
        StringBuilder sb = new StringBuilder();
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        LinkProperties lp = cm.getLinkProperties(Capture.network(cm));
        int n = 0;
        if (lp != null) for (InetAddress d : lp.getDnsServers())
            if (n < 2 && !d.isLinkLocalAddress()) { sb.append("nameserver ").append(d.getHostAddress()).append('\n'); n++; }
        return sb.append("nameserver 1.1.1.1\n").toString();
    }

    /** A whole text file, or nothing if there is none. */
    static String read(File f) { try { return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8); } catch (IOException e) { return ""; } }

    static void write(File root, String name, String text) throws IOException {
        File f = new File(root, name);
        f.getParentFile().mkdirs();
        // The target may be a symlink meant for Ubuntu's own root, so replace it and never follow it.
        Files.deleteIfExists(f.toPath());
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static void link(File target, File link) throws IOException, ErrnoException {
        Files.deleteIfExists(link.toPath());
        Os.symlink(target.getPath(), link.getPath());
    }

    /** Deletes a tree without ever following symlinks out of it. */
    static void delete(File tree) throws IOException {
        if (!Files.exists(tree.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(tree.toPath(), new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes b) { return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult visitFile(Path f, BasicFileAttributes b) throws IOException { Files.delete(f); return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult visitFileFailed(Path f, IOException e) throws IOException {
                try { Os.chmod(f.toString(), 0700); } catch (ErrnoException x) { throw e; }   // a folder Ubuntu made unreadable
                delete(f.toFile());
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException { Files.delete(d); return FileVisitResult.CONTINUE; }
        });
    }
}
