package dev.pocketvm.app;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Kali's tools, and what tools expect of a full system but do not find in a machine without a kernel and a systemd of its own. */
final class Tools {
    /** One of Kali's own sets: the word for vm-setup, what is in it, and how many GB it downloads and takes with everything it needs. */
    record Set(String key, String name, String detail, float load, int room) {
        String size() { return String.format(Locale.US, "Downloads %.1f GB, takes %d GB.", load, room); }
    }

    static final List<Set> SETS = List.of(
            new Set("top10", "Top 10", "Nmap, Metasploit, Wireshark, Burp Suite, Hydra, John, sqlmap, Aircrack-ng, NetExec and Responder.", 1.3f, 4),
            new Set("default", "Kali's standard tools", "What a new Kali PC comes with.", 3.1f, 12),
            new Set("large", "Kali's large set", "Many more, for every kind of work.", 6.2f, 22),
            new Set("everything", "Everything", "All tools that Kali has. This takes hours.", 14.1f, 43));

    private Tools() {}

    /** Puts the helpers into a machine, at every start like all of the app's scripts. */
    static void install(Context c, File root) throws IOException, ErrnoException {
        Ubuntu.script(c, root, "vm-tools", "vm-tools");
        for (String name : new String[]{"tools.tsv", "menu.tsv", "icons.zip"}) data(c, root, name);
        Languages.install(c, root);
        if (!Ubuntu.debian(root)) return;
        for (String name : new String[]{"vm-service", "systemctl", "service"}) Ubuntu.script(c, root, "vm-service", name);
        for (String name : new String[]{"vm-wrap", "vm-java"}) Ubuntu.script(c, root, name, name);
        Ubuntu.script(c, root, "vm-pkexec", "pkexec");
        Ubuntu.write(root, "etc/apt/apt.conf.d/98virtual-machine", "DPkg::Post-Invoke { \"[ ! -x /usr/local/bin/vm-wrap ] || /usr/local/bin/vm-wrap\"; };\n");
        // sudo starts programs with an empty environment, which would switch their sandbox on again.
        Ubuntu.write(root, "etc/sudoers.d/virtual-machine", "Defaults env_keep += \"ELECTRON_DISABLE_SANDBOX QTWEBENGINE_DISABLE_SANDBOX MOZ_FAKE_NO_SANDBOX JAVA_ARGS LD_PRELOAD\"\n");
        Os.chmod(new File(root, "etc/sudoers.d/virtual-machine").getPath(), 0440);
    }

    /** Only when it differs: a newer file makes vm-tools read the machine's package index again. */
    private static void data(Context c, File root, String name) throws IOException {
        File to = new File(root, "usr/local/share/virtual-machine/" + name), now = new File(to + ".new");
        to.getParentFile().mkdirs();
        try (InputStream in = c.getAssets().open(name)) { Files.copy(in, now.toPath(), StandardCopyOption.REPLACE_EXISTING); }
        if (to.exists() && Arrays.equals(Files.readAllBytes(to.toPath()), Files.readAllBytes(now.toPath()))) Files.delete(now.toPath());
        else Files.move(now.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Browsers lock their parts into sandboxes made of kernel functions that Android keeps from apps, and do not start at all when that fails.
     * Android's own sandbox still surrounds the whole machine. Java would otherwise plan with the memory of the whole phone.
     */
    static List<String> environment(Machine m) {
        return List.of("ELECTRON_DISABLE_SANDBOX=1", "QTWEBENGINE_DISABLE_SANDBOX=1", "MOZ_FAKE_NO_SANDBOX=1",
                "MOZ_CRASHREPORTER_DISABLE=1", "GVFS_REMOTE_VOLUME_MONITOR_IGNORE=1",   // two programs less, see vm-wrap.sh: Android counts them
                "JAVA_ARGS=-XX:MaxRAM=" + m.ramMb() + "m");
    }

    /** The shell that root uses in this machine: the one chosen there, such as Kali's zsh, or else bash if it has that. */
    static String shell(File root) {
        try {
            for (String line : Files.readAllLines(new File(root, "etc/passwd").toPath(), StandardCharsets.ISO_8859_1)) {
                String s = line.substring(line.lastIndexOf(':') + 1);
                if (line.startsWith("root:") && s.matches("/.*/\\w+sh") && !s.matches(".*/(a|da)sh") && has(root, s)) return s;
            }
        } catch (IOException e) { /* then the usual one */ }
        return has(root, "/bin/bash") ? "/bin/bash" : "/bin/sh";
    }

    private static boolean has(File root, String path) { return Files.exists(new File(root, path).toPath(), LinkOption.NOFOLLOW_LINKS); }

    /** The command vm-services: a program in the machine needs the session that keeps services running. */
    static int services(Bridge.Call c) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> { serve(c.app); done.countDown(); });   // sessions can only be made there
        return done.await(20, TimeUnit.SECONDS) && VmService.services != null ? 0 : 1;
    }

    /** Services that the user enabled start together with the machine. */
    static void started(Context c) {
        String[] enabled = new File(Ubuntu.root(c), "etc/vm-services").list();
        if (enabled != null && enabled.length > 0) serve(c);
    }

    /** Whatever a terminal starts ends with that terminal, so databases and servers get a session of their own. */
    private static void serve(Context c) {
        if (VmService.services != null && VmService.services.isRunning()) return;
        try {
            if (VmService.services != null) VmService.close(c, VmService.services);
            VmService.services = VmService.open(c, "Services", "/usr/local/bin/vm-service", "serve");
            VmService.services.updateSize(80, 24);   // a session only starts once it has a size, and this one has no screen yet
            if (VmService.ui != null) VmService.ui.showSessions();
        } catch (Exception e) { Log.w("KernelNest", "services", e); }
    }

    /** Adds one of Kali's sets to a machine that exists. It continues at the next start if it is interrupted. */
    static void choose(MainActivity a, File machine) {
        int free = Machine.freeGb(a), limit = Machine.of(a, machine).diskGb();
        CharSequence[] names = SETS.stream().map(s -> NewMachine.twoLines(s.name(), s.detail() + " " + s.size() + (s.room() < free ? "" : " The phone has only " + free + " GB free."))).toArray(CharSequence[]::new);
        new AlertDialog.Builder(a).setTitle("Add Kali's tools").setNegativeButton("Cancel", null).setItems(names, (d, i) -> {
            Set s = SETS.get(i);
            Machine now = Machine.of(a, machine);
            Runnable go = () -> a.use(machine, () -> {
                now.withSetup("update " + s.key()).save(a, machine.getName());
                a.showTerminalAndSetup("update " + s.key());
            });
            if (s.room() >= free) new AlertDialog.Builder(a).setTitle("Not enough free storage").setMessage(s.name() + " takes " + s.room() + " GB, and the phone has " + free + " GB free. Single tools and groups are on the Tools page of the desktop's phone layout.").setPositiveButton("OK", null).show();
            else if (limit > 0 && s.room() >= limit) new AlertDialog.Builder(a).setTitle("More than you gave this machine").setMessage(s.name() + " takes " + s.room() + " GB, and this machine has " + limit + " GB of storage. You can give it more under Resources.")
                    .setNegativeButton("Cancel", null).setNeutralButton("Resources", (x, w) -> a.editResources(machine)).setPositiveButton("Install anyway", (x, w) -> go.run()).show();
            else go.run();
        }).show();
    }
}
