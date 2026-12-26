package dev.pocketvm.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import java.io.File;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One program that was started from the editor, or a prompt. It belongs to no screen, so it goes on while the editor is closed or turned. */
final class CodeRun {
    interface Watcher { /** It started or ended. */ void changed(CodeRun r); /** It wrote something. */ void wrote(CodeRun r); }

    /** A place in the code that a message names. */
    record Place(File file, int line, int col, String text) {}

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Pattern SERVER = Pattern.compile("https?://(?:localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0|\\[::1?\\])(?::(\\d{2,5}))?(/[\\w./-]*)?");
    private static final Pattern WRONG = Pattern.compile("^\\s*[\\w.:]*(Error|Exception|error|panicked)\\b");
    /** The last program, and the last prompt or terminal. */
    static CodeRun program, prompt;
    static Watcher watcher;
    private static int count;

    final File file;
    final Languages.Language language;
    final String title;
    /** Where the program can leave pictures. */
    final File pictures;
    TerminalSession session;
    private long began, took;
    boolean stopped, over;
    int code;
    String error;

    private CodeRun(File file, Languages.Language l, String title, File pictures) { this.file = file; language = l; this.title = title; this.pictures = pictures; }

    /** Runs a file. input: a file it reads instead of the keyboard, or null. */
    static CodeRun start(Context c, File file, List<String> args, File input) {
        CodeRun r = new CodeRun(file, Languages.of(file), file.getName(), new File(Ubuntu.root(c), "tmp/vm-pictures/" + System.currentTimeMillis() % 100_000_000));
        List<String> a = new ArrayList<>(List.of("/usr/bin/env", "VM_PICTURES=/tmp/vm-pictures/" + r.pictures.getName(), "/usr/local/bin/vm-run"));
        if (input != null) { a.add("--input"); a.add(Code.guest(c, input)); }
        a.add(Code.guest(c, file));
        a.addAll(args);
        if (program != null) program.stop(true);
        program = r;
        r.begin(c, a);
        return r;
    }

    /** A prompt of a language (null for a shell) that begins in this folder. */
    static CodeRun prompt(Context c, Languages.Language l, File in) {
        CodeRun r = new CodeRun(null, l, l == null ? "Terminal" : l.name() + " prompt", null);
        String shell = Tools.shell(Ubuntu.root(c));
        if (prompt != null) prompt.stop(true);
        prompt = r;
        r.begin(c, List.of("/bin/sh", "-c", "cd \"$1\"; " + (l == null ? "exec \"$2\" -l" : "exec " + l.repl()), "sh", in == null ? Code.GUEST : Code.guest(c, in), shell));
        return r;
    }

    private void begin(Context context, List<String> command) {
        Context c = context.getApplicationContext();
        began = SystemClock.elapsedRealtime();
        // Preparing the machine means writing files, which the screen must not wait for.
        new Thread(() -> {
            Ubuntu.Launch l = null;
            String why = null;
            try {
                if (pictures != null) {
                    Ubuntu.delete(pictures.getParentFile());
                    if (!pictures.mkdirs()) Log.w("VirtualMachine", "no folder for pictures");
                }
                l = Ubuntu.launch(c, command.toArray(new String[0]));
            } catch (Exception e) { Log.w("VirtualMachine", "run", e); why = e.getMessage() == null ? e.toString() : e.getMessage(); }
            Ubuntu.Launch ready = l;
            String problem = why;
            MAIN.post(() -> {
                if (over) return;   // stopped before it began
                if (ready == null) { error = problem; over = true; tell(); return; }
                session = VmService.run(c, title, ready);
                session.updateTerminalSessionClient(new Client(c));
                began = SystemClock.elapsedRealtime();
                tell();
            });
        }, "code-run").start();
    }

    private void tell() { if (watcher != null) watcher.changed(this); }

    static boolean owns(TerminalSession s) { return s != null && (program != null && program.session == s || prompt != null && prompt.session == s); }

    boolean running() { return !over; }

    long time() { return (over ? took : SystemClock.elapsedRealtime() - began); }

    /** Asks it to end, as Ctrl+C does, and ends it if it does not. */
    void stop(boolean now) {
        if (over) return;
        stopped = true;
        if (session == null) { over = true; tell(); return; }
        if (now) { session.finishIfRunning(); return; }
        session.write("\003");
        MAIN.postDelayed(() -> { if (!over) session.finishIfRunning(); }, 1500);
    }

    private void ended(Context c, TerminalSession s) {
        over = true;
        took = SystemClock.elapsedRealtime() - began;
        code = s.getExitStatus();
        if (s.getEmulator() != null) quiet(s);
        // Android wants to see the service it was asked to start before that may stop again.
        MAIN.postDelayed(() -> { VmService.close(c, s); if (VmService.ui != null) VmService.ui.showSessions(); }, 3000);
        tell();
    }

    /** The terminal has added its own words about the end. The panel says it better, so they go again. */
    private void quiet(TerminalSession s) {
        var e = s.getEmulator();
        StringBuilder b = new StringBuilder("\033[?25l");
        for (int row = e.getCursorRow(), n = 0; row >= 0 && n < 4; row--, n++) {
            b.append("\r\033[2K\033[A");
            if (e.getScreen().getSelectedText(0, row, e.mColumns, row).startsWith("[Process completed")) { append(b.toString()); return; }
        }
    }

    private void append(String s) { byte[] b = s.getBytes(StandardCharsets.UTF_8); session.getEmulator().append(b, b.length); }

    /** Its end in words. */
    String result() {
        String t = took < 60_000 ? String.format(java.util.Locale.US, "%.1f s", took / 1000f) : took / 60_000 + " min " + took / 1000 % 60 + " s";
        if (error != null) return "It could not start";
        if (stopped) return "Stopped after " + t;
        int n = code < 0 ? 128 - code : code;
        return switch (n) {
            case 0 -> "Finished in " + t;
            case 125 -> language == null || program != this ? "Ended with code 125" : "Could not be built";
            case 130 -> "Stopped after " + t;
            case 137 -> "Ended, out of memory";
            case 134 -> "Crashed, it gave up by itself";
            case 136 -> "Crashed, a calculation is not possible";
            case 139, 135 -> "Crashed, wrong use of memory";
            default -> "Ended with code " + n;
        };
    }

    boolean good() { return error == null && (code == 0 || stopped); }

    /** Everything it wrote. Lines that were too long for the screen are whole again. */
    String text() { return session == null || session.getEmulator() == null ? "" : session.getEmulator().getScreen().getTranscriptText(); }

    void clear() {
        if (session == null || session.getEmulator() == null) return;
        session.getEmulator().getScreen().clearTranscript();
        append("\033[H\033[2J");
        if (!over && program != this) session.write("\f");   // the prompt appears again
    }

    /** The address of a web server that the program says it has started, or null. */
    String server() {
        String all = text(), found = null;
        for (Matcher m = SERVER.matcher(all); m.find(); ) {
            int port = m.group(1) == null ? 80 : Integer.parseInt(m.group(1));
            // Android keeps the ports below 1024 to itself, so machines open them 2000 higher.
            if (port < 65536) found = "http://127.0.0.1:" + (port < 1024 ? port + 2000 : port) + (m.group(2) == null ? "/" : m.group(2));
        }
        return found;
    }

    /** The places in the user's own files that its messages name, in the order they were written. */
    List<Place> places(Context c) { return file == null ? List.of() : places(c, text(), true); }

    /** last: a message without words of its own gets the last line, which is where most languages say what is wrong. */
    List<Place> places(Context c, String all, boolean last) {
        List<Place> l = new ArrayList<>();
        if (language == null || language.error() == null || language.error().isEmpty()) return l;
        String end = "";
        if (last) for (String s : all.split("\n")) {
            if (s.isBlank()) continue;
            if (WRONG.matcher(end).find() && !WRONG.matcher(s).find()) continue;
            end = s.trim();
        }
        List<Integer> bare = new ArrayList<>();
        try {
            for (Matcher m = Pattern.compile(language.error(), Pattern.MULTILINE).matcher(all); m.find() && l.size() < 50; ) {
                File f = file(c, m.group(1));
                if (f == null) continue;
                int stop = all.indexOf('\n', m.end()), line = Integer.parseInt(m.group(2)) - 1, col = m.groupCount() > 2 && m.group(3) != null ? Integer.parseInt(m.group(3)) - 1 : -1;
                String rest = all.substring(m.end(), stop < 0 ? all.length() : stop).replaceFirst("^[\\s:,)\\]]*(\\d+:)?\\s*", "").trim();
                if (rest.startsWith("in ") || rest.matches("\\W*")) { rest = ""; bare.add(l.size()); }
                l.add(new Place(f, Math.max(0, line), col, rest));
            }
            // A trail of calls: the message belongs to its inner end, which Python writes last and the others first.
            boolean inner = language.id().equals("python");
            if (!bare.isEmpty()) { int i = bare.get(inner ? bare.size() - 1 : 0); Place p = l.get(i); l.set(i, new Place(p.file, p.line, p.col, end)); }
            if (inner) java.util.Collections.reverse(l);
        } catch (RuntimeException e) { Log.w("VirtualMachine", "places", e); }
        return l;
    }

    private File file(Context c, String path) {
        if (path == null) return null;
        path = path.replaceFirst("^file://", "");
        File f = path.startsWith(Code.GUEST + "/") ? new File(Code.folder(c), path.substring(Code.GUEST.length() + 1)) : path.startsWith("/") ? null : new File(file.getParentFile(), path);
        return f == null || !f.isFile() ? null : Code.own(c, f);
    }

    private final class Client implements TerminalSessionClient {
        private final Context c;
        Client(Context c) { this.c = c; }
        @Override public void onTextChanged(TerminalSession s) { if (watcher != null) watcher.wrote(CodeRun.this); if (VmService.ui != null) VmService.ui.onText(s); }
        @Override public void onTitleChanged(TerminalSession s) { }
        @Override public void onSessionFinished(TerminalSession s) { ended(c, s); }
        @Override public void onCopyTextToClipboard(TerminalSession s, String t) { c.getSystemService(android.content.ClipboardManager.class).setPrimaryClip(android.content.ClipData.newPlainText("Linux", t)); }
        @Override public void onPasteTextFromClipboard(TerminalSession s) {
            android.content.ClipData d = c.getSystemService(android.content.ClipboardManager.class).getPrimaryClip();
            CharSequence t = d == null || d.getItemCount() == 0 ? null : d.getItemAt(0).coerceToText(c);
            if (t != null && s.getEmulator() != null) s.getEmulator().paste(t.toString());
        }
        @Override public void onBell(TerminalSession s) { }
        @Override public void onColorsChanged(TerminalSession s) { }
        @Override public void onTerminalCursorStateChange(boolean on) { }
        @Override public Integer getTerminalCursorStyle() { return 0; }
        @Override public void logError(String t, String m) { Log.e(t, m); }
        @Override public void logWarn(String t, String m) { Log.w(t, m); }
        @Override public void logInfo(String t, String m) { }
        @Override public void logDebug(String t, String m) { }
        @Override public void logVerbose(String t, String m) { }
        @Override public void logStackTraceWithMessage(String t, String m, Exception e) { Log.e(t, m, e); }
        @Override public void logStackTrace(String t, Exception e) { Log.e(t, "error", e); }
    }
}
