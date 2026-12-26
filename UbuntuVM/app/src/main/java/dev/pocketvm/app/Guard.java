package dev.pocketvm.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Set;

/**
 * Holds the running machine to its resources. Android gives apps no quotas, so this checks every two seconds: too much memory closes the
 * biggest program, as Linux itself does when a PC runs out, and too much storage raises a warning.
 */
final class Guard extends Thread {
    /** Never closed to free memory: without them the whole machine or its desktop would go. */
    private static final Set<String> KEEP = Set.of("libproot.so", "proot", "taskset", "vm-engine", "linker64", "Xtigervnc", "xfce4-session", "xfwm4", "xfce4-panel", "xfdesktop", "xfsettingsd", "xfconfd", "dbus-daemon", "dbus-run-sessio", "vm-desktop", "vm-home", "vm-setup");
    private static final Set<String> INSTALLERS = Set.of("apt", "apt-get", "dpkg", "dnf", "dnf5", "rpm", "pacman", "apk", "zypper", "xbps-install");
    static volatile int usedMb;
    /** Whether someone is looking at the live readings, which then come every second. */
    static volatile boolean watched, measured;
    private static final float[] CPU = new float[60];
    private static Guard running;

    private final Context c;
    private final File root;
    private final Machine m;
    private volatile boolean stop;
    private int over, programs;
    private boolean told;
    private volatile boolean measuring;
    private final PowerManager.WakeLock awake;
    private double busy, rest = 1;   // seconds per core
    private long lastFree, lastDisk, lastTime;
    private java.util.Map<Integer, Long> lastTicks = new java.util.HashMap<>();

    private Guard(Context c) {
        super("guard");
        this.c = c;
        root = Ubuntu.root(c);
        m = Machine.of(c, root);
        awake = c.getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KernelNest:tools");
        awake.setReferenceCounted(false);
    }

    static synchronized void start(Context c) {
        if (running != null && running.isAlive() && running.root.equals(Ubuntu.root(c))) return;
        end();
        running = new Guard(c.getApplicationContext());
        running.start();
        Net.watch(c);
        Usb.start(c);
    }

    static synchronized void end() {
        if (running != null) { Usb.stop(running.c); running.stop = true; running.interrupt(); running = null; }
        Net.unwatch();
        usedMb = 0;
        synchronized (CPU) { java.util.Arrays.fill(CPU, 0); }
    }

    /** The share of the machine's processor cores in use over the last minute or two, from 0 to 1, newest last. */
    static float[] history() { synchronized (CPU) { return CPU.clone(); } }

    /** Processor time a process has used so far. */
    private static long ticks(String pid) throws IOException {
        String s = new String(Files.readAllBytes(new File("/proc/" + pid + "/stat").toPath()), StandardCharsets.ISO_8859_1);
        String[] f = s.substring(s.lastIndexOf(')') + 2).split(" ");
        return Long.parseLong(f[11]) + Long.parseLong(f[12]);
    }

    /** Android hides the real figures from apps, so top and htop would show nothing. These are the machine's own, in the same fixed width each time. */
    private void writeLoad() throws IOException {
        File dir = new File(c.getFilesDir(), "proc");
        long up = android.os.SystemClock.elapsedRealtime() / 1000;
        StringBuilder sb = new StringBuilder();
        int n = m.cores();
        for (int i = -1; i < n; i++) sb.append(String.format(java.util.Locale.US, "cpu%-2s %12d 0 0 %12d 0 0 0 0 0 0\n", i < 0 ? "" : String.valueOf(i), Math.round(busy * 100 * (i < 0 ? n : 1)), Math.round(rest * 100 * (i < 0 ? n : 1))));
        overwrite(new File(dir, "stat"), sb.append("intr 0\nctxt 0\nbtime ").append(System.currentTimeMillis() / 1000 - up).append("\nprocesses 1\nprocs_running 1\nprocs_blocked 0\n").toString());
        float now = 0;
        float[] h = history();
        for (int i = h.length - 30; i < h.length; i++) now += h[i] * n / 30;
        overwrite(new File(dir, "loadavg"), String.format(java.util.Locale.US, "%5.2f %5.2f %5.2f 1/%d 1\n", now, now, now, lastTicks.size() % 900 + 100));
        overwrite(new File(dir, "uptime"), String.format(java.util.Locale.US, "%12d.00 %12d.00\n", up, Math.round(rest * n)));
    }

    /** In place, so that a machine that already has the file sees the change. Only for files that exist: they stand in for ones Android hides. */
    private static void overwrite(File f, String text) throws IOException {
        if (!f.exists()) return;
        try (RandomAccessFile out = new RandomAccessFile(f, "rw")) { byte[] b = text.getBytes(StandardCharsets.US_ASCII); out.write(b); if (out.length() != b.length) out.setLength(b.length); }
    }

    private void load(java.util.Map<Integer, Long> now) {
        long time = android.os.SystemClock.elapsedRealtime(), sum = 0;
        for (java.util.Map.Entry<Integer, Long> e : now.entrySet()) sum += Math.max(0, e.getValue() - lastTicks.getOrDefault(e.getKey(), lastTime == 0 ? e.getValue() : 0L));
        double seconds = lastTime == 0 ? 0 : (time - lastTime) / 1000.0;
        float part = lastTime == 0 ? 0 : sum * 1000f / android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK) / Math.max(1, time - lastTime) / m.cores();
        lastTicks = now;
        lastTime = time;
        busy += Math.min(1, part) * seconds;
        rest += (1 - Math.min(1, part)) * seconds;
        synchronized (CPU) { System.arraycopy(CPU, 1, CPU, 0, CPU.length - 1); CPU[CPU.length - 1] = Math.min(1, part); }
    }

    @Override public void run() {
        while (!stop) {
            try { check(); } catch (IOException | RuntimeException e) { Log.w("KernelNest", "guard", e); }
            try { sleep(watched ? 1000 : 2000); } catch (InterruptedException e) { return; }
        }
    }

    private void check() throws IOException {
        long total = 0, shared = 0, most = 0;
        int biggest = 0;
        String name = "";
        String[] pids = new File("/proc").list((d, n) -> Character.isDigit(n.charAt(0)));
        if (pids == null) return;
        long mask = m.coreMask();
        java.util.Map<Integer, Long> used = new java.util.HashMap<>();
        for (String p : pids) {
            int pid = Integer.parseInt(p);
            if (pid == Process.myPid()) continue;
            long own = 0, shm = 0, allowed = 0;
            String n = "";
            try {
                for (String line : Files.readAllLines(new File("/proc/" + p + "/status").toPath(), StandardCharsets.ISO_8859_1)) {
                    if (line.startsWith("Name:")) n = line.substring(5).trim();
                    else if (line.startsWith("RssAnon:") || line.startsWith("VmSwap:")) own += kb(line);
                    else if (line.startsWith("RssShmem:")) shm = kb(line);
                    else if (line.startsWith("Cpus_allowed:")) allowed = Long.parseUnsignedLong(line.substring(13).trim().replace(",", ""), 16);
                }
                long t = ticks(p);
                if (n.startsWith("glycin") && idle(pid, t)) continue;
                used.put(pid, t);
            } catch (IOException e) { continue; }   // it has ended, or belongs to someone else
            // Tools are installed from inside the machine too, and a long download would stop when the screen turns off. This ends by itself.
            if (INSTALLERS.contains(n)) awake.acquire(30_000);
            total += own;
            shared = Math.max(shared, shm);
            if (own > most && !KEEP.contains(n)) { most = own; biggest = pid; name = n; }
            // Android resets this when the app moves between foreground and background.
            if (m.limitsCores() && (allowed & ~mask) != 0 && VmService.visible()) new ProcessBuilder("/system/bin/taskset", "-ap", Long.toHexString(mask), p).start();
        }
        idle.keySet().retainAll(used.keySet());
        load(used);
        writeLoad();
        count(used.size());
        Net.tick(c);
        usedMb = (int) ((total + shared) >> 10);
        writeMeminfo(c, m.ramMb(), usedMb);
        int limit = Engine.limitMb(root, m);
        over = usedMb > limit ? over + 1 : 0;
        if (biggest != 0 && (over > 1 || usedMb > limit * 1.15)) {
            over = 0;
            Process.sendSignal(biggest, 9);
            say(2, "The machine ran out of memory", name + " was closed because it used " + Machine.gb((int) (most >> 10)) + " and the machine reached its " + Machine.gb(m.ramMb()) + ". You can give it more under Resources.");
        }
        checkDisk();
    }

    private final java.util.Map<Integer, long[]> idle = new java.util.HashMap<>();   // what a helper had worked when it was last seen to, and when that was

    /** Newer systems read pictures in helper programs that stay for nothing, and they count for Android's limit below. One that rests goes; a new one starts when it is needed. */
    private boolean idle(int pid, long ticks) {
        long now = android.os.SystemClock.elapsedRealtime();
        long[] was = idle.get(pid);
        if (was == null || was[0] != ticks) { idle.put(pid, new long[]{ticks, now}); return false; }
        if (now - was[1] < 6000) return false;
        Process.sendSignal(pid, 9);
        return true;
    }

    /**
     * From version 12 on, Android ends programs of an app once they are more than 32 and the app is not in front, the oldest helpers of the
     * desktop included. Nothing an app may do prevents that, so say it before it happens, and afterwards.
     */
    private void count(int now) {
        int before = programs;
        programs = now;
        if (android.os.Build.VERSION.SDK_INT < 31 || "false".equals(android.provider.Settings.Global.getString(c.getContentResolver(), "settings_enable_monitor_phantom_procs"))) return;
        String cure = android.os.Build.VERSION.SDK_INT >= 34
                ? " To lift the limit, turn on \u201cDisable child process restrictions\u201d in the phone's developer options."
                : " To lift the limit, run this on a PC with the phone connected: adb shell settings put global settings_enable_monitor_phantom_procs false";
        if (before > 32 && now <= 32 && before - now > 3 && !VmService.visible()) say(4, "Android closed programs of the machine", "More than 32 were running in the background." + cure);
        else if (now > 32 && !told) {
            told = true;
            say(4, "Keep the app in front for now", now + " programs are running. When you leave the app, Android closes them if they are more than 32." + cure);
        } else if (now < 28) told = false;
    }

    private void checkDisk() {
        long now = System.currentTimeMillis(), free = root.getUsableSpace();
        // Counting every file takes seconds, so only when free space has really changed.
        if (measuring || lastDisk != 0 && (now - lastDisk < 60_000 || Math.abs(free - lastFree) < 100L << 20)) return;
        lastFree = free;
        measuring = true;
        new Thread(() -> { try { warn(measure(c, root)); } finally { lastDisk = System.currentTimeMillis(); measuring = false; } }, "measure").start();
    }

    /** Counts the machine's files and remembers the result. */
    static long measure(Context c, File root) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        long n = size(root);
        Ubuntu.prefs(c).edit().putLong(root.getName() + ".used", n).apply();
        measured = true;
        return n;
    }

    private void warn(long diskBytes) {
        if (m.diskGb() == 0 || stop) return;
        long limit = (long) m.diskGb() << 30;
        if (diskBytes > limit) say(3, "The machine is over its storage", "It uses " + (diskBytes >> 20) / 1024 + " GB of the " + m.diskGb() + " GB you gave it. Delete something in it, or give it more under Resources.");
        else if (diskBytes > limit / 10 * 9) say(3, "The machine is almost full", "More than 90% of its " + m.diskGb() + " GB is in use.");
    }

    /** Whether a package manager is working inside the machine. Stopping it halfway leaves half-installed programs behind. */
    static boolean installing() {
        String[] pids = new File("/proc").list((d, n) -> Character.isDigit(n.charAt(0)));
        if (pids != null) for (String p : pids) {
            try { if (INSTALLERS.contains(new String(Files.readAllBytes(new File("/proc/" + p + "/comm").toPath()), StandardCharsets.UTF_8).trim())) return true; }
            catch (IOException e) { /* it has ended, or belongs to someone else */ }
        }
        return false;
    }

    static long size(File tree) {
        long[] sum = {0};
        try {
            Files.walkFileTree(tree.toPath(), new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    long n = (a.size() + 4095) / 4096 * 4096;
                    // The disk image of a virtual machine is mostly holes, which take no room.
                    if (n > 1L << 28) try { n = Math.min(n, android.system.Os.lstat(f.toString()).st_blocks * 512); } catch (android.system.ErrnoException e) { /* the full size, then */ }
                    sum[0] += n;
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
            });
        } catch (IOException e) { Log.w("KernelNest", "size", e); }
        return sum[0];
    }

    private static long kb(String line) { return Long.parseLong(line.replaceAll("\\D", "")); }

    /** What free and top show inside. The length never changes, so it can be rewritten while someone reads it. */
    static void writeMeminfo(Context c, int totalMb, int usedMb) throws IOException {
        long total = totalMb * 1024L, free = Math.max(0, total - usedMb * 1024L);
        StringBuilder sb = new StringBuilder();
        String[] names = {"MemTotal", "MemFree", "MemAvailable", "Buffers", "Cached", "SwapCached", "Active", "Inactive", "SwapTotal", "SwapFree", "Shmem", "Slab", "SReclaimable"};
        for (String n : names) {
            long v = n.equals("MemTotal") ? total : n.startsWith("Mem") ? free : n.equals("Active") ? total - free : 0;
            sb.append(String.format("%-16s%8d kB\n", n + ":", v));
        }
        File f = new File(c.getFilesDir(), "proc/meminfo");
        f.getParentFile().mkdirs();
        try (RandomAccessFile out = new RandomAccessFile(f, "rw")) { out.write(sb.toString().getBytes(StandardCharsets.US_ASCII)); }
    }

    private void say(int id, String title, String text) {
        NotificationManager n = c.getSystemService(NotificationManager.class);
        n.createNotificationChannel(new NotificationChannel("alerts", "Resource warnings", NotificationManager.IMPORTANCE_DEFAULT));
        n.notify(id, new Notification.Builder(c, "alerts").setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).build());
        VmService.toast(title + ": " + text);
    }
}
