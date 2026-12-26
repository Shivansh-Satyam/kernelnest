package dev.pocketvm.app;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** The resources the user gave one machine, and what is still to be set up in it. Kept in the app's settings under the machine's folder name. */
record Machine(int cores, int ramMb, int diskGb, String setup) {
    static final String LATER = "later ";

    static int deviceCores() { return Runtime.getRuntime().availableProcessors(); }

    static int deviceRamMb(Context c) {
        ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
        c.getSystemService(ActivityManager.class).getMemoryInfo(m);
        return (int) (m.totalMem >> 20);
    }

    static int freeGb(Context c) { return (int) (c.getFilesDir().getUsableSpace() >> 30); }

    /** Every core, because Android favours the app in front by itself. Memory is different: enough has to be left for Android. */
    static Machine suggested(Context c) {
        return new Machine(deviceCores(), Math.max(512, deviceRamMb(c) * 55 / 100 / 256 * 256), Math.max(3, Math.min(16, freeGb(c) / 2)), "");
    }

    static Machine of(Context c, File root) {
        SharedPreferences p = Ubuntu.prefs(c);
        String n = root.getName();
        // Machines made before limits existed keep the whole phone.
        return new Machine(Math.min(deviceCores(), p.getInt(n + ".cores", deviceCores())), p.getInt(n + ".ram", deviceRamMb(c)), p.getInt(n + ".disk", 0), p.getString(n + ".setup", ""));
    }

    void save(Context c, String folder) {
        Ubuntu.prefs(c).edit().putInt(folder + ".cores", cores).putInt(folder + ".ram", ramMb).putInt(folder + ".disk", diskGb).putString(folder + ".setup", setup).apply();
    }

    Machine withSetup(String todo) { return new Machine(cores, ramMb, diskGb, todo); }

    static void forget(Context c, String folder) {
        Ubuntu.prefs(c).edit().remove(folder + ".cores").remove(folder + ".ram").remove(folder + ".disk").remove(folder + ".setup").remove(folder + ".phone").remove(folder + ".used").apply();
    }

    /** After a failure the rest waits until the user asks for it, instead of running again at every start. */
    static void setupLater(Context c, File root) {
        String todo = of(c, root).setup();
        if (!todo.isEmpty() && !todo.startsWith(LATER)) Ubuntu.prefs(c).edit().putString(root.getName() + ".setup", LATER + todo).apply();
    }

    /** What an interrupted setup still has to do, for people. The updates always come first. */
    String left(File root) {
        StringBuilder s = new StringBuilder("updates");
        for (String p : setup.split(" ")) {
            if (p.equals("desktop") && !Ubuntu.desktopInstalled(root)) s.append(", the desktop");
            if (p.matches("top10|default|large|everything")) s.append(", Kali's tools");
        }
        return s.toString();
    }

    static void setupDone(Context c, File root) { Ubuntu.prefs(c).edit().remove(root.getName() + ".setup").apply(); }

    /** How many bytes the machine's files take, as last counted, or -1. */
    static long used(Context c, File root) { return Ubuntu.prefs(c).getLong(root.getName() + ".used", -1); }

    boolean limitsCores() { return cores < deviceCores(); }

    /** The fastest cores first: phones mix fast and slow ones, and the fast ones usually have the highest numbers. */
    List<Integer> coreList() {
        List<Integer> l = new ArrayList<>();
        for (int i = deviceCores() - 1; i >= 0; i--) l.add(i);
        l.sort((a, b) -> Long.compare(speed(b), speed(a)));
        return l.subList(0, Math.min(cores, l.size()));
    }

    long coreMask() { long m = 0; for (int i : coreList()) m |= 1L << i; return m; }

    private static long speed(int core) {
        try { return Long.parseLong(new String(Files.readAllBytes(new File("/sys/devices/system/cpu/cpu" + core + "/cpufreq/cpuinfo_max_freq").toPath()), StandardCharsets.US_ASCII).trim()); }
        catch (IOException | RuntimeException e) { return 0; }
    }

    String summary() { return cores + (cores == 1 ? " core, " : " cores, ") + gb(ramMb) + " RAM" + (diskGb > 0 ? ", " + diskGb + " GB storage" : ""); }

    static String gb(int mb) { return mb % 1024 == 0 ? mb / 1024 + " GB" : mb < 1024 ? mb + " MB" : String.format(java.util.Locale.US, "%.2g GB", mb / 1024f); }
}
