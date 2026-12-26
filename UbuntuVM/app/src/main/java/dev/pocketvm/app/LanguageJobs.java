package dev.pocketvm.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import com.termux.terminal.TerminalSession;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Which languages the current machine can run, and the installations that change that, one after the other.
 * They outlive the screen that started them. Everything here belongs to the main thread, and listeners are called there.
 */
final class LanguageJobs {
    enum Kind { UNKNOWN, READY, GET, BUSY, NONE, FAILED }

    /** percent: -1 while it waits for its turn. text: what it is doing, or why it is not possible or failed. load and size: bytes to download and on the phone, 0 while unknown. */
    record State(Kind kind, int percent, String text, String version, long load, long size) {}

    interface Listener { /** id: null when everything may be different. */ void changed(String id); }

    private static final class Job {
        final String verb, id, library;
        final Context app;
        final File root, log;
        int percent;
        String text = "Getting ready", reason;
        boolean started, cancelled, closed;
        TerminalSession session;
        volatile Integer exit;

        Job(Context app, File root, String verb, String id, String library) {
            this.app = app; this.root = root; this.verb = verb; this.id = id; this.library = library;
            log = log(root, id);
        }
    }

    private static final String CHANNEL = "done", SAVED = ".languages";
    private static final int NOTE = 40;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<String, State> FOUND = new HashMap<>();
    private static final Map<String, String> FAILED = new HashMap<>();
    private static final List<Job> QUEUE = new ArrayList<>();
    private static final List<Listener> LISTENERS = new ArrayList<>();
    private static String machine;
    /** The language that follows once the first machine is made. */
    private static String after;
    private static boolean reading, again;
    /** Why the machine could not tell what it has, or null. */
    static String problem;

    private LanguageJobs() {}

    static void listen(Listener l, boolean on) { LISTENERS.remove(l); if (on) LISTENERS.add(l); }

    private static void tell(String id) { for (Listener l : new ArrayList<>(LISTENERS)) l.changed(id); }

    // ---- What is there ----

    static State state(String id) {
        State s = FOUND.getOrDefault(id, new State(Kind.UNKNOWN, 0, "", "", 0, 0));
        Job j = job(id);
        if (j != null) return new State(Kind.BUSY, j.started ? j.percent : -1, j.cancelled ? "Stopping" : j.started ? j.text : "Waiting", s.version, s.load, s.size);
        if (id.equals(after)) return new State(Kind.BUSY, -1, "Setting up Ubuntu first, " + Math.max(0, Installer.percent) + "%", "", 0, 0);
        String why = FAILED.get(id);
        return why == null || s.kind == Kind.READY || s.kind == Kind.NONE ? s : new State(Kind.FAILED, 0, why, s.version, s.load, s.size);
    }

    /** What went wrong last with this language, also when it still works, or null. */
    static String failure(String id) { return FAILED.get(id); }

    static boolean reading() { return reading; }

    private static Job job(String id) { for (Job j : QUEUE) if (j.id.equals(id)) return j; return null; }

    /** Asks the machine again. If it is off, this starts it just for the question. */
    static void refresh(Context context) {
        Context c = context.getApplicationContext();
        File root = Ubuntu.root(c);
        look(c, root);
        problem = !Ubuntu.installed(root) ? null : Engine.volt(root) ? "Volt is too small for programming languages. Choose another machine above."
                : Engine.runs(root) ? "This machine runs with its own kernel now. Turn it off on the first page, then come back." : null;
        if (!Ubuntu.installed(root) || problem != null) { tell(null); return; }
        if (reading) { again = true; return; }
        reading = true;
        tell(null);
        new Thread(() -> read(c, root), "languages").start();
    }

    /** Forgets what was known about another machine. */
    private static void look(Context c, File root) {
        if (root.getName().equals(machine)) return;
        machine = root.getName();
        FOUND.clear();
        FAILED.clear();
        // Still written down although nothing runs: Android ended the app in the middle.
        String left = Ubuntu.prefs(c).getString(machine + SAVED, "");
        if (QUEUE.isEmpty() && !left.isEmpty()) for (String id : left.split(" ")) FAILED.put(id, "The app was closed during this. Tap Try again and it goes on.");
    }

    private static void read(Context c, File root) {
        File known = new File(root, "var/cache/vm-languages.tsv");
        Map<String, State> l = new HashMap<>();
        for (String line : Ubuntu.read(known).split("\n")) parse(line, l);
        if (!l.isEmpty()) publish(c, root, l);
        StringBuilder keep = new StringBuilder();
        String error = null;
        boolean sizes = false;
        try {
            // First what is there, which is quick, and then the sizes.
            Process p = Ubuntu.process(c, root, "/bin/sh", "-c", "vm-lang list --fast; echo; exec vm-lang list").redirectErrorStream(true).start();
            Runnable stuck = p::destroyForcibly;
            MAIN.postDelayed(stuck, 60_000);
            Map<String, State> now = new HashMap<>();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (line.isEmpty() && !now.isEmpty() && !sizes) {
                        now.replaceAll((id, s) -> { State o = l.get(id); return o == null || s.load + s.size > 0 ? s : new State(s.kind, 0, s.text, s.version, o.load, o.size); });
                        publish(c, root, new HashMap<>(now));
                        sizes = true;
                    } else if (parse(line, now) && sizes) keep.append(line).append('\n');
                }
            }
            p.waitFor();
            MAIN.removeCallbacks(stuck);
            if (now.isEmpty()) error = "This machine did not answer. Tap the arrows at the top to ask again.";
            else publish(c, root, now);
            if (keep.length() > 0) Files.write(known.toPath(), keep.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w("VirtualMachine", "languages", e);
            error = "This machine could not start. Open it on the first page to see why.";
        }
        String result = error;
        MAIN.post(() -> {
            reading = false;
            if (root.equals(Ubuntu.root(c))) problem = result;
            if (again || !root.equals(Ubuntu.root(c))) { again = false; refresh(c); } else tell(null);
        });
    }

    private static boolean parse(String line, Map<String, State> into) {
        String[] w = line.split("\t", -1);
        if (w.length < 2) return false;
        Kind k = switch (w[1]) { case "ready" -> Kind.READY; case "get" -> Kind.GET; case "none" -> Kind.NONE; default -> null; };
        if (k == null) return false;
        String third = w.length > 2 ? w[2] : "";
        into.put(w[0], new State(k, 0, k == Kind.NONE ? third.isEmpty() ? "This system does not offer it." : third : "", k == Kind.NONE ? "" : third, number(w, 3), number(w, 4)));
        return true;
    }

    private static long number(String[] w, int i) { try { return i < w.length ? Long.parseLong(w[i].trim()) : 0; } catch (NumberFormatException e) { return 0; } }

    private static void publish(Context c, File root, Map<String, State> l) {
        MAIN.post(() -> {
            if (!root.equals(Ubuntu.root(c))) return;
            FOUND.clear();
            FOUND.putAll(l);
            FAILED.keySet().removeIf(id -> state(id).kind == Kind.READY && (" " + Ubuntu.prefs(c).getString(machine + SAVED, "") + " ").contains(" " + id + " ") && job(id) == null);   // it had finished after all
            tell(null);
        });
    }

    // ---- Installing ----

    static void get(Context c, String id) { add(c, "get", id, null); }

    static void remove(Context c, String id) { add(c, "remove", id, null); }

    /** Adds a library with the language's own package manager. */
    static void library(Context c, String id, String name) { add(c, "lib", id, name); }

    private static void add(Context context, String verb, String id, String library) {
        Context c = context.getApplicationContext();
        look(c, Ubuntu.root(c));
        if (job(id) != null) return;
        FAILED.remove(id);
        Job j = new Job(c, Ubuntu.root(c), verb, id, library);
        j.log.delete();   // the output of an earlier try would only mislead
        QUEUE.add(j);
        save(c);
        tell(id);
        next(c);
    }

    static void cancel(String id) {
        if (id.equals(after)) { after = null; Installer.cancelled = true; tell(null); return; }
        Job j = job(id);
        if (j == null || j.cancelled) return;
        if (!j.started) { QUEUE.remove(j); tell(id); return; }
        j.cancelled = true;
        // First as Ctrl+C, so that the package manager can put its things in order.
        if (j.session != null) stop(j);
        tell(id);
    }

    private static void stop(Job j) {
        j.session.write("\003");
        MAIN.postDelayed(() -> { if (j.exit == null) j.session.finishIfRunning(); }, 8000);
    }

    private static void next(Context c) {
        if (QUEUE.isEmpty()) return;
        Job j = QUEUE.get(0);
        if (!j.root.equals(Ubuntu.root(c))) { QUEUE.clear(); tell(null); VmService.idle(c); return; }   // the user went on to another machine
        // The setup uses the same package manager, and only one can work at a time. finished() comes back here.
        if (j.started || running(VmService.setup) || running(VmService.desktopInstall) || running(VmService.kernel)) return;
        j.started = true;
        tell(j.id);
        String no = j.verb.equals("remove") ? null : obstacle(c, j);
        if (no != null) { j.reason = no; j.exit = 1; over(c, j); return; }
        new Thread(() -> {
            try {
                j.log.getParentFile().mkdirs();
                // The output also goes to a file: it is easier to follow than a screen, and still there after a failure. Ctrl+C is for the installer, not for tee.
                List<String> a = new ArrayList<>(List.of("/bin/sh", "-c", "r=/tmp/.vm-lang.exit; rm -f $r; trap : INT; { vm-lang \"$@\" </dev/null; echo $? >$r; } 2>&1 | tee -i \"/tmp/.vm-lang/" + j.id + ".log\"; exit $(cat $r || echo 1)", "vm-lang", j.verb, j.id));
                if (j.library != null) a.add(j.library);
                Ubuntu.Launch l = Ubuntu.launch(c, a.toArray(new String[0]));
                MAIN.post(() -> {
                    if (j.cancelled || !j.root.equals(Ubuntu.root(c))) { j.exit = 1; over(c, j); return; }
                    j.session = VmService.run(c, "Languages", l);
                    j.session.updateSize(100, 30);   // a session only starts once it has a size, and this one has no screen
                    if (VmService.ui != null) VmService.ui.showSessions();
                    new Thread(() -> follow(c, j), "language-log").start();
                });
            } catch (Exception e) {
                Log.w("VirtualMachine", "language", e);
                MAIN.post(() -> { j.reason = "The machine could not start. " + e.getMessage(); j.exit = 1; over(c, j); });
            }
        }, "language-start").start();
    }

    private static boolean running(TerminalSession s) { return s != null && s.isRunning(); }

    /** What would make it fail for sure, so that nobody waits for that. */
    private static String obstacle(Context c, Job j) {
        String name = name(c, j.id);
        if (c.getSystemService(ConnectivityManager.class).getActiveNetwork() == null) return "The phone has no internet connection. Connect it, then tap Try again.";
        if (!j.verb.equals("get")) return null;
        State s = FOUND.get(j.id);
        long need = s == null || s.size == 0 ? 0 : s.size + s.load, free = j.root.getUsableSpace(), used = Machine.used(c, j.root), limit = (long) Machine.of(c, j.root).diskGb() << 30;
        if (need == 0) { Languages.Language l = Languages.of(c, j.id); if (l != null) need = (l.load() + l.size()) * 1_000_000L; }
        need += 100_000_000;   // room to unpack, and for the phone itself
        if (need > free) return name + " needs " + mb(need) + ", and the phone has " + mb(free) + " free. Delete something to make room for " + mb(need - free) + " more, then tap Try again.";
        if (limit > 0 && used > 0 && used + need > limit) return name + " does not fit into the " + (limit >> 30) + " GB you gave this machine. " + mb(used + need - limit) + " are missing. Give it more under Resources on the first page.";
        return null;
    }

    /** Reads what the installer writes until it has ended. */
    private static void follow(Context c, Job j) {
        long at = 0;
        ByteArrayOutputStream rest = new ByteArrayOutputStream();
        for (boolean last = false; !last; ) {
            last = j.exit != null;
            try { if (!last) Thread.sleep(300); } catch (InterruptedException e) { return; }
            int percent = -1;
            String text = null;
            try (RandomAccessFile f = new RandomAccessFile(j.log, "r")) {
                f.seek(at);
                byte[] b = new byte[16384];
                for (int n; (n = f.read(b)) > 0; at += n) for (int i = 0; i < n; i++) {
                    if (b[i] != '\n' && b[i] != '\r') { rest.write(b[i]); continue; }
                    String[] w = rest.toString("UTF-8").split(" ", 4);
                    rest.reset();
                    if (w.length < 3 || !w[0].equals("@@") || !w[1].equals(j.id)) continue;
                    String more = w.length > 3 ? w[3].trim() : "";
                    if (w[2].equals("failed")) j.reason = more.isEmpty() ? null : more;
                    else if (w[2].matches("\\d{1,3}")) { percent = Math.min(100, Integer.parseInt(w[2])); text = more; }
                }
            } catch (IOException e) { /* it has not written anything yet */ }
            if (percent < 0) continue;
            int p = percent;
            String t = text;
            MAIN.post(() -> {
                if (p <= j.percent && t.equals(j.text)) return;
                j.percent = Math.max(p, j.percent);
                if (!t.isEmpty()) j.text = t;
                tell(j.id);
                VmService.update();
            });
        }
        if (j.exit != 0 && j.reason == null) j.reason = explain(tail(j.log, 6000));
        MAIN.post(() -> over(c, j));
    }

    /** For failures that the installer itself had no words for. */
    private static String explain(String out) {
        String s = out.toLowerCase(Locale.ROOT);
        if (s.contains("no space left") || s.contains("enough free space")) return "The phone's storage is full. Delete something, then tap Try again.";
        if (s.contains("403 ") || s.contains("forbidden") || s.contains("certificate")) return "This network blocks the download. Try another Wi-Fi or mobile data.";
        if (s.contains("resolv") || s.contains("could not connect") || s.contains("failed to fetch") || s.contains("unreachable") || s.contains("timed out")) return "The download did not get through. Check the internet connection, then tap Try again.";
        return "It stopped before it was finished. Tap Try again, or look at the output to see why.";
    }

    /** Called by VmService for every session that ends. */
    static void finished(TerminalSession s) {
        for (Job j : QUEUE) if (s == j.session) {
            j.closed = !VmService.SESSIONS.contains(s);
            j.exit = s.getExitStatus();
            return;   // the rest once all of its output is read
        }
        if (!QUEUE.isEmpty()) next(QUEUE.get(0).app);
    }

    /** Whether something is being installed, for which the processor has to stay awake. */
    static boolean pending() { return !QUEUE.isEmpty(); }

    static boolean busy() { return !QUEUE.isEmpty() && QUEUE.get(0).session != null; }

    static boolean owns(TerminalSession s) { for (Job j : QUEUE) if (s == j.session) return true; return false; }

    private static void over(Context c, Job j) {
        QUEUE.remove(j);
        boolean ok = j.exit == 0 && j.reason == null;
        if (j.closed && !j.cancelled) {   // the machine was turned off, or this session closed
            j.reason = "The machine was turned off during this. Tap Try again and it goes on.";
            if (!VmService.SESSIONS.isEmpty()) j.reason = "It was stopped halfway. Tap Try again and it goes on.";
            else QUEUE.clear();
        }
        if (!ok && !j.cancelled) FAILED.put(j.id, j.reason);
        State s = FOUND.get(j.id);
        // Until the machine has answered for itself, which takes a moment.
        if (ok && s != null && !j.verb.equals("lib")) FOUND.put(j.id, new State(j.verb.equals("get") ? Kind.READY : Kind.GET, 0, "", s.version, s.load, s.size));
        save(c);
        next(c);
        if (j.session != null) {
            if (VmService.ui == null) VmService.close(c, j.session); else VmService.ui.ended(j.session);
            if (QUEUE.isEmpty() && !Installer.running && VmService.SESSIONS.isEmpty()) VmService.keepAwake(c, false);
        }
        if (!j.cancelled && !j.closed) say(c, j, ok);
        tell(j.id);
        VmService.idle(c);
        if (j.session != null && !j.closed) refresh(c);   // but a machine that was just turned off stays off
    }

    /** Written down, so that the next start of the app knows what did not get to its end. */
    private static void save(Context c) {
        Ubuntu.prefs(c).edit().putString(Ubuntu.root(c).getName() + SAVED, QUEUE.stream().filter(j -> j.verb.equals("get")).map(j -> j.id).collect(Collectors.joining(" "))).apply();
    }

    private static String name(Context c, String id) { Languages.Language l = Languages.of(c, id); return l == null ? id : l.name(); }

    private static void say(Context c, Job j, boolean ok) {
        if (VmService.front instanceof StoreActivity && (j.library == null || !ok)) return;   // it is there to see
        String what = j.library != null ? j.library : name(c, j.id), text = what + (ok ? j.verb.equals("remove") ? " is removed" : " is ready" : j.verb.equals("remove") ? " could not be removed" : " could not be installed");
        if (VmService.front != null) { Toast.makeText(c, text, Toast.LENGTH_LONG).show(); return; }
        NotificationManager m = c.getSystemService(NotificationManager.class);
        m.createNotificationChannel(new NotificationChannel(CHANNEL, "Finished installations", NotificationManager.IMPORTANCE_DEFAULT));
        m.notify(j.id, NOTE, new Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle(text)
                .setContentText(ok ? "Tap to open it" : j.reason).setStyle(ok ? null : new Notification.BigTextStyle().bigText(j.reason))
                .setContentIntent(open(c, j.id)).setAutoCancel(true).build());
    }

    private static PendingIntent open(Context c, String id) {
        return PendingIntent.getActivity(c, id.hashCode(), StoreActivity.intent(c, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** What the permanent message of the app says while something is being installed, or false if nothing is. */
    static boolean describe(Context c, Notification.Builder b) {
        Job j = QUEUE.isEmpty() ? null : QUEUE.get(0);
        if (j == null || !j.started) return false;
        b.setContentTitle((j.verb.equals("remove") ? "Removing " : "Installing ") + (j.library != null ? j.library : name(c, j.id)))
                .setContentText(j.text + (QUEUE.size() > 1 ? ", " + (QUEUE.size() - 1) + " more waiting" : "")).setProgress(100, j.percent, j.percent == 0).setOnlyAlertOnce(true).setContentIntent(open(c, j.id));
        return true;
    }

    // ---- For the screen ----

    /** Makes the Ubuntu that comes with the app, and then goes on with this language (null for none). */
    static void setUp(Context context, String then) {
        Context c = context.getApplicationContext();
        if (Installer.running || Ubuntu.installed(c)) return;
        Machine.suggested(c).save(c, "ubuntu");
        after = then;
        Installer.also = new Installer.Listener() {
            @Override public void onProgress() { tell(null); }
            @Override public void onDone(String error) {
                Installer.also = null;
                String next = after;
                after = null;
                if (VmService.ui != null) VmService.ui.showHome();
                problem = error == null || Installer.cancelled ? null : error;
                if (error != null) { tell(null); return; }
                refresh(c);
                if (next != null) get(c, next);
            }
        };
        Installer.start(c, "ubuntu", Installer.BUNDLED);
        tell(null);
    }

    static File log(File root, String id) { return new File(root, "tmp/.vm-lang/" + id + ".log"); }

    /** The end of what an installation wrote, without the signs that only a terminal understands. */
    static String tail(File log, int bytes) {
        try (RandomAccessFile f = new RandomAccessFile(log, "r")) {
            byte[] b = new byte[(int) Math.min(bytes, f.length())];
            f.seek(f.length() - b.length);
            f.readFully(b);
            return new String(b, StandardCharsets.UTF_8).replaceAll("\u001B\\[[0-9;?]*[A-Za-z]", "").replaceAll("(?m)^@@ .*\n?", "").replaceAll("[^\n]*\r(?!\n)", "").replace("\r", "");
        } catch (IOException e) { return ""; }
    }

    static String mb(long bytes) { return bytes < 1_000_000 ? "under 1 MB" : bytes < 1_000_000_000 ? bytes / 1_000_000 + " MB" : String.format(Locale.US, "%.1f GB", bytes / 1e9); }

    /** How much all of these take together. */
    static long total(Collection<String> ids) { long n = 0; for (String id : ids) n += state(id).size; return n; }
}
