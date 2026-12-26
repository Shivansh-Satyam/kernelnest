package dev.pocketvm.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** The code editor: files on the left, code in the middle, what programs write below or beside it. */
public final class CodeActivity extends Activity implements CodeView.Host, CodeRun.Watcher, LanguageJobs.Listener {
    private static final int IMPORT = 11, EXPORT = 12;
    private static final long PAUSE = 800;

    /** One file that is open. */
    private static final class Open {
        final File file;
        final CodeDoc doc;
        final Map<Integer, String> marks = new TreeMap<>();
        int x, y, saved;
        volatile long stamp;
        boolean asking;
        Open(File file, CodeDoc doc) { this.file = file; this.doc = doc; stamp = file.lastModified(); }
    }

    private FrameLayout root, editor;
    private LinearLayout places;
    private View edit;
    private LinearLayout page, top, tabs, split, bar, signs, find, words;
    private View scrim;
    private HorizontalScrollView wordStrip;
    private TextView place, note;
    private Button run;
    private ImageView undo, redo, play;
    private EditText what, with;
    private TextView count, exact, pattern;
    private CodeView code;
    private ScrollView welcome;
    CodeFiles files;
    private CodePanel panel;
    private ScreenCare care;
    private Object backCall;

    private final List<Open> open = new ArrayList<>();
    private Open now;
    boolean wide, full, resumed;
    private boolean shown, keyboard, drawer, select;
    private float part, letters;
    private int density;
    private List<CodeDoc.At[]> found = List.of();
    private Set<String> known = Set.of();
    private long knownAt;
    private String prefix = "";
    private final List<String> completions = new ArrayList<>();
    private File exporting, importTo, runNext;
    private final Runnable save = this::saveAll, unsay = () -> note.setVisibility(View.GONE), suggest = this::suggest;

    @Override protected void attachBaseContext(android.content.Context base) { super.attachBaseContext(base); Hud.prepare(this, base); }

    @Override protected void onCreate(Bundle b) {
        setTheme(Hud.theme.style());
        super.onCreate(b);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        density = getResources().getConfiguration().densityDpi;
        letters = getResources().getConfiguration().fontScale;
        Languages.all(this);
        part = Code.prefs(this).getFloat("part", 0.42f);
        files = new CodeFiles(this);
        code = new CodeView(this, this, Code.prefs(this).getFloat("size", 14), Code.prefs(this).getBoolean("wrap", false));
        code.accent(Hud.ACCENT);
        panel = new CodePanel(this);
        root = new FrameLayout(this);
        root.setBackgroundColor(Hud.INK);
        root.setFocusableInTouchMode(true);
        root.setDefaultFocusHighlightEnabled(false);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            boolean k = in.isVisible(WindowInsets.Type.ime());
            if (k != keyboard) { keyboard = k; if (!k) select = false; layout(); keys(); }
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        care = new ScreenCare(this, root);
        build();
        CodeRun.watcher = this;
        LanguageJobs.listen(this, true);
        LanguageJobs.refresh(this);
        restore(() -> { if (b == null) take(getIntent()); });
        Code.IO.execute(() -> Code.emptyTrash(this));
        if (!panel.empty() || CodeRun.program != null) { shown = CodeRun.program != null && CodeRun.program.running() || CodeRun.prompt != null && CodeRun.prompt.running() || b != null && b.getBoolean("shown"); panel.restore(); }
        layout();
    }

    @Override protected void onDestroy() {
        if (CodeRun.watcher == this) CodeRun.watcher = null;
        LanguageJobs.listen(this, false);
        panel.closeWeb();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); b.putBoolean("shown", shown); }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); take(i); }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        VmService.front = this;
        Firewall.wake(this);
        care.resume();
        files.refresh();
        reload();
        panel.resumed();
        places();   // the machine may have changed meanwhile
        LanguageJobs.refresh(this);
    }

    @Override protected void onPause() {
        resumed = false;
        if (VmService.front == this) VmService.front = null;
        Firewall.idle();
        care.pause();
        saveAll();
        remember();
        super.onPause();
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        if (c.densityDpi != density || c.fontScale != letters) { recreate(); return; }   // everything has another size now
        build();
        layout();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent e) { return care.touch() || super.dispatchTouchEvent(e); }

    @Override public boolean dispatchKeyEvent(KeyEvent e) { care.touch(); return super.dispatchKeyEvent(e); }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) { Bridge.answered(request); }

    // ---- The parts of the screen ----

    private int dp(float v) { return Hud.dp(this, v); }

    /** Puts the screen together, also again after it was turned. The parts that hold something stay the same. */
    private void build() {
        for (View v : new View[]{code, panel, files}) if (v.getParent() != null) ((android.view.ViewGroup) v.getParent()).removeView(v);
        String search = what == null || find.getVisibility() != View.VISIBLE ? null : what.getText().toString();
        root.removeAllViews();
        page = Hud.column(this);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        wide = getResources().getConfiguration().screenWidthDp >= 600;

        top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(Hud.iconButton(this, R.drawable.ic_folder, "Files", v -> drawer(true)), Hud.size(this, 48, 48, 0, 0, 0));
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setHorizontalFadingEdgeEnabled(true);
        tabs = new LinearLayout(this);
        scroll.addView(tabs);
        top.addView(scroll, new LinearLayout.LayoutParams(0, dp(48), 1));
        top.addView(Hud.iconButton(this, R.drawable.ic_plus, "New file", v -> files.newFile(now == null ? null : now.file.getParentFile(), null)), Hud.size(this, 44, 48, 0, 0, 0));
        top.addView(edit = Hud.iconButton(this, R.drawable.ic_code_more, "Edit", v -> menu()), Hud.size(this, 44, 48, 0, 0, 0));
        page.addView(top);
        View rule = new View(this);
        rule.setBackgroundColor(Hud.LINE);
        page.addView(rule, Hud.size(this, -1, 1, 0, 0, 0));
        page.addView(places = new LinearLayout(this));
        places();
        buildFind();

        split = new LinearLayout(this);
        split.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        editor = new FrameLayout(this);
        editor.addView(code, new FrameLayout.LayoutParams(-1, -1));
        welcome = new ScrollView(this);
        welcome.setFillViewport(true);
        welcome.setBackgroundColor(Hud.INK);
        editor.addView(welcome, new FrameLayout.LayoutParams(-1, -1));
        words = new LinearLayout(this);
        words.setPadding(dp(6), dp(4), dp(6), dp(4));
        wordStrip = new HorizontalScrollView(this);
        wordStrip.setHorizontalScrollBarEnabled(false);
        wordStrip.setBackgroundColor(0xF0080D0F);
        wordStrip.addView(words);
        wordStrip.setVisibility(View.GONE);
        editor.addView(wordStrip, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        split.addView(editor);
        split.addView(panel);
        page.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));

        bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Hud.PANEL);
        page.addView(bar, Hud.size(this, -1, -2, 0, 0, 0));

        note = Hud.text(this, "", 13, Hud.TEXT, 400);
        note.setBackground(new Hud.Frame(this, Hud.RAISED, Hud.fade(Hud.ACCENT, 0x90), 8));
        note.setPadding(dp(16), dp(14), dp(16), dp(14));
        note.setVisibility(View.GONE);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        at.setMargins(dp(12), 0, dp(12), dp(68));

        scrim = new View(this);
        scrim.setBackgroundColor(0xB0000000);
        scrim.setOnClickListener(v -> drawer(false));
        scrim.setContentDescription("Close the files");
        scrim.setVisibility(drawer ? View.VISIBLE : View.GONE);
        root.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        files.setVisibility(drawer ? View.VISIBLE : View.GONE);
        root.addView(files, new FrameLayout.LayoutParams(Math.min(dp(330), getResources().getDisplayMetrics().widthPixels * 86 / 100), -1, Gravity.START));
        root.addView(note, at);
        showTabs();
        keys();
        welcome();
        if (search != null) { find(); what.setText(search); }
    }

    /** Shares the room between the code and the output. */
    private void layout() {
        boolean typing = panel.typing(), output = shown;
        boolean code = !(full && shown);
        boolean low = getResources().getConfiguration().screenHeightDp < 480;
        if (keyboard && (!wide || low)) {   // with the keyboard up there is room for only one of them
            if (typing && shown) code = false; else if (!typing) output = false;
        }
        top.setVisibility(keyboard && low ? View.GONE : View.VISIBLE);
        places.setVisibility(keyboard || shown && (full || low) ? View.GONE : View.VISIBLE);   // while typing, the room belongs to the text
        editor.setVisibility(code ? View.VISIBLE : View.GONE);
        panel.setVisibility(output ? View.VISIBLE : View.GONE);
        editor.setLayoutParams(new LinearLayout.LayoutParams(wide ? 0 : -1, wide ? -1 : 0, output ? 1 - part : 1));
        panel.setLayoutParams(new LinearLayout.LayoutParams(wide ? 0 : -1, wide ? -1 : 0, code ? part : 1));
        panel.setPadding(wide && code ? dp(1) : 0, 0, 0, 0);   // a line between the two
        if (output) panel.header();
        back();
    }

    void panel(boolean on) {
        shown = on;
        if (!on) { full = false; if (panel.typing()) hideKeyboard(); }
        layout();
        keys();
        if (on) panel.resumed();
    }

    void full(boolean on) { full = on; layout(); }

    /** The edge of the output is being dragged to this place on the screen. */
    void resize(float at) {
        int[] p = new int[2];
        split.getLocationOnScreen(p);
        float size = wide ? split.getWidth() : split.getHeight(), v = 1 - (at - dp(24) - p[wide ? 0 : 1]) / size;
        full = v > 0.9f;
        part = Math.max(0.12f, Math.min(0.88f, v));
        layout();
    }

    void resized() {
        if (part < 0.17f) { part = 0.42f; panel(false); }   // dragged all the way down
        Code.prefs(this).edit().putFloat("part", part).apply();
        layout();
    }

    void drawer(boolean on) {
        if (drawer == on) return;
        drawer = on;
        hideKeyboard();
        float w = Math.max(files.getWidth(), dp(280));
        if (on) {
            if (now != null) files.reveal(now.file);
            files.refresh();
            files.setVisibility(View.VISIBLE);
            scrim.setVisibility(View.VISIBLE);
            files.setTranslationX(-w);
            scrim.setAlpha(0);
            scrim.animate().alpha(1).setDuration(160);
            files.animate().translationX(0).setDuration(160).withEndAction(null);
        } else {
            scrim.animate().alpha(0).setDuration(140);
            files.animate().translationX(-w).setDuration(140).withEndAction(() -> { files.setVisibility(View.GONE); scrim.setVisibility(View.GONE); });
        }
        page.setImportantForAccessibility(on ? View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS : View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        back();
    }

    /** What the back gesture closes next, or null if it leaves the editor. */
    private Runnable next() {
        if (drawer) return () -> drawer(false);
        if (find != null && find.getVisibility() == View.VISIBLE) return this::endFind;
        if (shown && full) return () -> full(false);
        if (shown) return () -> panel(false);
        return null;
    }

    private void back() {
        if (Build.VERSION.SDK_INT < 33) return;
        boolean want = next() != null;
        if (want == (backCall != null)) return;
        if (want) {
            OnBackInvokedCallback c = () -> { Runnable r = next(); if (r != null) r.run(); };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, c);
            backCall = c;
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCall);
            backCall = null;
        }
    }

    @SuppressWarnings("deprecation") @Override public void onBackPressed() { Runnable r = next(); if (r != null) r.run(); else super.onBackPressed(); }

    /** Takes the cursor away without giving it to the first button. */
    void rest() { root.setDescendantFocusability(FrameLayout.FOCUS_BEFORE_DESCENDANTS); root.requestFocus(); root.setDescendantFocusability(FrameLayout.FOCUS_AFTER_DESCENDANTS); }

    private void hideKeyboard() { getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(), 0); }

    /** A short message at the bottom, with something to do about it. */
    void say(String text, String action, Runnable r) {
        android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(text);
        if (action != null) { int n = b.length(); b.append("   ").append(action); b.setSpan(new android.text.style.ForegroundColorSpan(Hud.ACCENT), n, b.length(), 0); b.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), n, b.length(), 0); }
        note.setText(b);
        note.setOnClickListener(v -> { unsay.run(); if (r != null) r.run(); });
        note.setVisibility(View.VISIBLE);
        note.removeCallbacks(unsay);
        note.postDelayed(unsay, action != null ? 8000 : 4000);
    }

    static String why(IOException e) { return e instanceof Code.Refused ? e.getMessage() : "That did not work: " + e.getMessage(); }

    // ---- The row over the keyboard, and the Run button ----

    void focused() { layout(); keys(); }

    void keys() {
        bar.removeAllViews();
        run = null;
        undo = redo = null;
        place = null;
        play = null;
        if (now == null && !shown) { bar.setVisibility(View.GONE); return; }
        bar.setVisibility(View.VISIBLE);
        boolean typing = panel.typing() && shown;
        if (!keyboard) {
            bar.setPadding(dp(4), dp(6), dp(10), dp(6));
            undo = Hud.iconButton(this, R.drawable.ic_code_undo, "Undo", v -> code.change(now.doc::undo));
            redo = Hud.iconButton(this, R.drawable.ic_code_redo, "Redo", v -> code.change(now.doc::redo));
            if (now != null) for (View v : new View[]{undo, redo, Hud.iconButton(this, R.drawable.ic_code_find, "Find", v -> find())}) bar.addView(v, Hud.size(this, 44, 48, 0, 0, 0));
            if (!shown && !panel.empty()) bar.addView(Hud.iconButton(this, R.drawable.ic_terminal, "Show the output", v -> panel(true)), Hud.size(this, 44, 48, 0, 0, 0));
            place = Hud.text(this, "", 12, Hud.DIM, 400);
            place.setGravity(Gravity.CENTER);
            place.setSingleLine();
            bar.addView(place, Hud.size(this, 0, 48, 1, 0, 0));
            place.setOnClickListener(v -> goTo());
            boolean on = running(now == null ? null : now.file), web = now != null && preview(now.file);
            run = Hud.button(this, on ? R.drawable.ic_code_stop : web ? R.drawable.ic_code_eye : R.drawable.ic_code_play, on ? "Stop" : web ? "Preview" : "Run", on ? Hud.WARN : Hud.ACCENT, true, v -> { if (on) CodeRun.program.stop(false); else run(null); });
            run.setTextSize(16);
            bar.addView(run, Hud.size(this, web && !on ? 142 : 128, 48, 0, 0, 0));
            moved();
            return;
        }
        if (!typing && !code.isFocused()) { bar.setVisibility(View.GONE); return; }   // the keyboard writes into another field
        bar.setPadding(0, 0, 0, 0);
        signs = new LinearLayout(this);
        HorizontalScrollView s = new HorizontalScrollView(this);
        s.setHorizontalScrollBarEnabled(false);
        s.setHorizontalFadingEdgeEnabled(true);
        s.addView(signs);
        bar.addView(s, Hud.size(this, 0, 46, 1, 0, 0));
        if (typing) {
            TextView ctrl = key("CTRL", "Control", 54, () -> { panel.ctrl = !panel.ctrl; keys(); });
            if (panel.ctrl) { ctrl.setTextColor(Hud.ON); ctrl.setBackground(new Hud.Frame(this, Hud.ACCENT, Hud.ACCENT, 5)); }
            key("TAB", "Tab", 48, () -> panel.key(KeyEvent.KEYCODE_TAB));
            for (int[] k : new int[][]{{'\u2191', KeyEvent.KEYCODE_DPAD_UP}, {'\u2193', KeyEvent.KEYCODE_DPAD_DOWN}, {'\u2190', KeyEvent.KEYCODE_DPAD_LEFT}, {'\u2192', KeyEvent.KEYCODE_DPAD_RIGHT}}) again(key(String.valueOf((char) k[0]), arrow(k[1]), 40, () -> panel.key(k[1])), () -> panel.key(k[1]));
            key("ESC", "Escape", 48, () -> panel.key(KeyEvent.KEYCODE_ESCAPE));
            for (String c : "/ - | ~ . _ : \" ' $ * & ; > < ( ) [ ] { } = + # \\".split(" ")) key(c, c, 40, () -> panel.sign(c));
        } else if (now != null) {
            key("Tab", "Tab", 48, () -> { if (!complete()) code.change(now.doc::tab); });
            for (int[] k : new int[][]{{'\u2190', KeyEvent.KEYCODE_DPAD_LEFT}, {'\u2192', KeyEvent.KEYCODE_DPAD_RIGHT}, {'\u2191', KeyEvent.KEYCODE_DPAD_UP}, {'\u2193', KeyEvent.KEYCODE_DPAD_DOWN}}) again(key(String.valueOf((char) k[0]), arrow(k[1]), 40, () -> code.step(k[1], select, false)), () -> code.step(k[1], select, false));
            for (String c : Code.signs(now.file).split(" ")) key(c, c, 40, () -> code.change(() -> now.doc.type(c)));
            TextView t = key("Select", "Select with the arrows", 64, () -> { });
            t.setOnClickListener(v -> { select = !select; t.setTextColor(select ? Hud.ON : Hud.TEXT); t.setBackground(new Hud.Frame(this, select ? Hud.ACCENT : Hud.RAISED, select ? Hud.ACCENT : Hud.LINE, 5)); });
            key("Home", "Start of the line", 52, () -> code.step(KeyEvent.KEYCODE_MOVE_HOME, select, false));
            key("End", "End of the line", 48, () -> code.step(KeyEvent.KEYCODE_MOVE_END, select, false));
            key("Undo", "Undo", 52, () -> code.change(now.doc::undo));
            key("Redo", "Redo", 52, () -> code.change(now.doc::redo));
        }
        if (now == null) return;
        boolean stop = typing && CodeRun.program != null && CodeRun.program.running();
        play = Hud.iconButton(this, stop ? R.drawable.ic_code_stop : R.drawable.ic_code_play, stop ? "Stop" : preview(now.file) ? "Preview" : "Run", v -> { if (stop) CodeRun.program.stop(false); else run(null); });
        play.setImageTintList(ColorStateList.valueOf(Hud.ON));
        play.setBackground(Hud.press(this, new Hud.Frame(this, stop ? Hud.WARN : Hud.ACCENT, stop ? Hud.WARN : Hud.ACCENT, 8), 8));
        LinearLayout.LayoutParams p = Hud.size(this, 54, 40, 0, 0, 4);
        p.rightMargin = dp(4);
        bar.addView(play, p);
    }

    /** Whether this file is what runs now. A server that goes on while another file is open has its stop button in the panel. */
    private static boolean running(File f) { CodeRun r = CodeRun.program; return r != null && r.running() && (f == null || f.equals(r.file)); }

    private static String arrow(int code) { return switch (code) { case KeyEvent.KEYCODE_DPAD_UP -> "Up"; case KeyEvent.KEYCODE_DPAD_DOWN -> "Down"; case KeyEvent.KEYCODE_DPAD_LEFT -> "Left"; default -> "Right"; }; }

    private TextView key(String label, String description, int width, Runnable r) {
        TextView t = Hud.text(this, label, label.length() > 1 ? 12 : 16, Hud.TEXT, label.length() > 1 ? 700 : 400);
        t.setGravity(Gravity.CENTER);
        t.setContentDescription(description);
        t.setBackground(Hud.press(this, new Hud.Frame(this, Hud.RAISED, Hud.LINE, 8), 8));
        t.setOnClickListener(v -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); r.run(); });
        LinearLayout.LayoutParams p = Hud.size(this, width, 40, 0, 3, signs.getChildCount() == 0 ? 4 : 3);
        signs.addView(t, p);
        return t;
    }

    /** A key that goes on while it is held. */
    private static void again(View v, Runnable r) {
        v.setOnLongClickListener(x -> {
            x.post(new Runnable() { @Override public void run() { if (!x.isPressed() || !x.isAttachedToWindow()) return; r.run(); x.postDelayed(this, 60); } });
            return true;
        });
    }

    // ---- Open files ----

    File current() { return now == null ? null : now.file; }

    /** The project a file belongs to: the outermost folder, or all files that lie loose. */
    File root(File f) {
        File base = Code.folder(this), p = f.getParentFile();
        while (p != null && !p.equals(base) && !base.equals(p.getParentFile())) p = p.getParentFile();
        return p == null ? base : p;
    }

    void open(File f, Runnable then) {
        for (Open o : open) if (o.file.equals(f)) { show(o); if (then != null) then.run(); return; }
        Code.IO.execute(() -> {
            String text = null, why = null;
            try { text = Code.read(f); } catch (IOException e) { why = f.exists() ? why(e) : f.getName() + " is no longer there."; }
            String t = text, w = why;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (t == null) { say(w, null, null); return; }
                for (Open o : open) if (o.file.equals(f)) { show(o); return; }
                Open o = add(f, t);
                show(o);
                if (then != null) then.run();
            });
        });
    }

    private Open add(File f, String text) {
        Open o = new Open(f, new CodeDoc(text));
        Languages.Language l = Languages.of(f);
        o.doc.language(Code.lex(f));
        if (l != null) { if (l.indent() != null && !l.indent().isEmpty()) o.doc.indent = l.indent(); o.doc.colon = l.id().equals("python") || l.id().equals("nim"); }
        // A file that uses tabs or two spaces keeps to that.
        int tabs = 0, two = 0, four = 0;
        for (int i = 0; i < Math.min(300, o.doc.lines.size()); i++) { String s = o.doc.line(i); if (s.startsWith("\t")) tabs++; else if (s.startsWith("    ")) four++; else if (s.startsWith("  ") && !s.startsWith("   ")) two++; }
        if (tabs > four + two) o.doc.indent = "\t"; else if (two > tabs && two > 1) o.doc.indent = "  "; else if (four > 0 && o.doc.indent.equals("\t")) o.doc.indent = "    ";
        open.add(o);
        return o;
    }

    private void show(Open o) {
        if (now != null) { now.x = code.x(); now.y = code.y(); }
        now = o;
        found = List.of();
        code.setContentDescription("Code of " + o.file.getName());
        code.show(o.doc, o.marks, o.x, o.y);
        Code.used(this, o.file);
        panel.header();
        showTabs();
        keys();
        welcome();
        if (find.getVisibility() == View.VISIBLE) look(false);
    }

    void create(File f, String text) {
        Code.IO.execute(() -> {
            String why = null;
            try { Code.write(f, text); } catch (IOException e) { why = why(e); }
            String w = why;
            runOnUiThread(() -> { if (w != null) { say(w, null, null); return; } drawer(false); files.refresh(); open(f, () -> { if (text.isEmpty()) { code.requestFocus(); getSystemService(InputMethodManager.class).showSoftInput(code, 0); } }); });
        });
    }

    private void close(Open o) {
        saveAll();
        int i = open.indexOf(o);
        open.remove(o);
        if (o == now) {
            now = null;
            if (open.isEmpty()) { hideKeyboard(); code.show(new CodeDoc(""), new TreeMap<>(), 0, 0); endFind(); }
            else { show(open.get(Math.min(i, open.size() - 1))); return; }
        }
        showTabs();
        keys();
        welcome();
    }

    private static boolean in(File f, File at) { return f.equals(at) || f.getPath().startsWith(at.getPath() + "/"); }

    /** A file or folder is about to be deleted. */
    void forget(File f) { for (Open o : new ArrayList<>(open)) if (in(o.file, f)) close(o); }

    void renamed(File from, File to) {
        List<File> again = new ArrayList<>();
        File show = null;
        for (Open o : new ArrayList<>(open)) if (in(o.file, from)) {
            File f = new File(to.getPath() + o.file.getPath().substring(from.getPath().length()));
            if (o == now) show = f; else again.add(f);
            open.remove(o);
            if (o == now) now = null;
        }
        if (show != null) again.add(show);
        for (File f : again) open(f, null);
    }

    private void showTabs() {
        edit.setVisibility(now == null ? View.GONE : View.VISIBLE);   // everything in it is about the open file
        tabs.removeAllViews();
        for (Open o : open) {
            boolean on = o == now;
            LinearLayout t = new LinearLayout(this);
            t.setGravity(Gravity.CENTER_VERTICAL);
            t.setPadding(dp(12), 0, on ? 0 : dp(12), 0);
            android.graphics.drawable.LayerDrawable d = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{new android.graphics.drawable.ColorDrawable(on ? Hud.ACCENT : 0)});
            d.setLayerGravity(0, Gravity.BOTTOM);
            d.setLayerHeight(0, dp(2));
            t.setBackground(Hud.press(this, d, 0));
            View dot = new View(this);
            dot.setBackgroundColor(o.marks.isEmpty() ? Code.colour(o.file) : Hud.BAD);
            t.addView(dot, Hud.size(this, 7, 7, 0, 0, 0));
            TextView n = Hud.text(this, o.file.getName(), 13, on ? Hud.TEXT : Hud.DIM, on ? 700 : 400);
            n.setSingleLine();
            n.setMaxWidth(dp(190));
            n.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            t.addView(n, Hud.size(this, -2, -2, 0, 0, 8));
            t.setContentDescription(o.file.getName());
            t.setSelected(on);
            t.setOnClickListener(v -> { if (o != now) show(o); });
            t.setOnLongClickListener(v -> { files.more(o.file, false); return true; });
            if (on) {
                ImageView x = Hud.iconButton(this, R.drawable.ic_close, "Close " + o.file.getName(), v -> close(o));
                x.setImageTintList(ColorStateList.valueOf(Hud.DIM));
                x.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                x.setPadding(dp(11), dp(16), dp(11), dp(16));
                t.addView(x, Hud.size(this, 38, 48, 0, 0, 0));
                tabs.postDelayed(() -> { if (t.isAttachedToWindow()) t.requestRectangleOnScreen(new Rect(0, 0, t.getWidth(), t.getHeight()), false); }, 60);   // once it has its place
            }
            tabs.addView(t, Hud.size(this, -2, 48, 0, 0, 0));
        }
        if (open.isEmpty()) { TextView t = Hud.text(this, "Code", 17, Hud.TEXT, 800); t.setGravity(Gravity.CENTER_VERTICAL); tabs.addView(t, Hud.size(this, -2, 48, 0, 0, 8)); }
    }

    // ---- Saving ----

    void saveAll() {
        root.removeCallbacks(save);
        for (Open o : open) {
            if (o.saved == o.doc.version || o.asking) continue;
            o.saved = o.doc.version;
            String text = o.doc.toString();
            Code.IO.execute(() -> {
                String why = null;
                try {
                    long disk = o.file.lastModified();
                    if (disk != 0 && disk != o.stamp && !Code.read(o.file).equals(text)) { runOnUiThread(() -> changedOutside(o, text)); return; }
                    Code.write(o.file, text);
                } catch (IOException e) { Log.w("KernelNest", "save", e); why = String.valueOf(e.getMessage()); }
                if (why == null) o.stamp = o.file.lastModified();
                String w = why;
                runOnUiThread(() -> { if (w != null) { o.saved = -1; if (!open.contains(o)) { open.add(o); showTabs(); } say(o.file.getName() + " could not be saved. Is the phone's storage full?", "Try again", this::saveAll); } else if (resumed) panel.saved(); });
            });
        }
    }

    /** Files that a program or another editor has changed meanwhile are read again. */
    /** A program or a terminal wrote the file while it was being edited here. Neither version may disappear without a question. */
    private void changedOutside(Open o, String mine) {
        if (o.asking) return;
        if (isDestroyed() || !open.contains(o)) {   // nobody can be asked, so both are kept
            Code.IO.execute(() -> { try { Code.write(new File(o.file.getParentFile(), "mine-" + o.file.getName()), mine); } catch (IOException e) { Log.w("KernelNest", "save", e); } });
            return;
        }
        o.asking = true;
        new android.app.AlertDialog.Builder(this).setTitle(o.file.getName() + " was changed outside the editor").setMessage("A program or terminal wrote to this file while you were editing it. Which version do you want to keep?")
                .setCancelable(false)
                .setPositiveButton("Keep mine", (d, w) -> { o.asking = false; o.stamp = o.file.lastModified(); o.saved = -1; saveAll(); })
                .setNegativeButton("Load the other", (d, w) -> { o.asking = false; o.saved = o.doc.version; o.stamp = 0; reload(); }).show();
    }

    private void reload() {
        for (Open o : new ArrayList<>(open)) {
            if (o.saved != o.doc.version) continue;
            Code.IO.execute(() -> {
                long stamp = o.file.lastModified();
                if (stamp == o.stamp) return;
                String t;
                try { t = stamp == 0 ? null : Code.read(o.file); } catch (IOException e) { return; }
                runOnUiThread(() -> {
                    if (isDestroyed() || !open.contains(o)) return;
                    if (o.saved != o.doc.version) return;   // edited meanwhile: saving asks which one to keep
                    o.stamp = stamp;
                    if (t == null) { o.saved = o.doc.version; close(o); say(o.file.getName() + " was deleted.", null, null); return; }
                    if (o.saved != o.doc.version || t.equals(o.doc.toString())) return;
                    CodeDoc.At c = o.doc.cursor;
                    o.doc.together(() -> o.doc.replace(new CodeDoc.At(0, 0), o.doc.end(), t));
                    o.doc.go(c);
                    o.saved = o.doc.version;
                    if (o == now) { int x = code.x(), y = code.y(); code.show(o.doc, o.marks, x, y); }
                });
            });
        }
    }

    private void remember() {
        try {
            if (now != null) { now.x = code.x(); now.y = code.y(); }
            JSONArray a = new JSONArray();
            for (Open o : open) a.put(new JSONObject().put("file", o.file.getPath()).put("x", o.x).put("y", o.y).put("line", o.doc.cursor.line()).put("col", o.doc.cursor.col()).put("now", o == now));
            Code.prefs(this).edit().putString("open", a.toString()).apply();
        } catch (JSONException e) { Log.w("KernelNest", "remember", e); }
    }

    private void restore(Runnable then) {
        String s = Code.prefs(this).getString("open", "[]");
        Code.IO.execute(() -> {
            List<Object[]> l = new ArrayList<>();
            try {
                JSONArray a = new JSONArray(s);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject j = a.getJSONObject(i);
                    File f = Code.own(this, new File(j.getString("file")));
                    if (f != null && f.isFile()) try { l.add(new Object[]{f, Code.read(f), j}); } catch (IOException e) { /* no longer readable */ }
                }
            } catch (JSONException e) { Log.w("KernelNest", "restore", e); }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                Open show = null;
                for (Object[] x : l) {
                    if (open.stream().anyMatch(q -> q.file.equals(x[0]))) continue;
                    Open o = add((File) x[0], (String) x[1]);
                    JSONObject j = (JSONObject) x[2];
                    o.x = j.optInt("x");
                    o.y = j.optInt("y");
                    o.doc.go(new CodeDoc.At(j.optInt("line"), j.optInt("col")));
                    if (show == null || j.optBoolean("now")) show = o;
                }
                if (show != null) show(show); else welcome();
                panel.mark();
                then.run();
            });
        });
    }

    // ---- From the editor ----

    @Override public void edited() {
        root.removeCallbacks(save);
        root.postDelayed(save, PAUSE);
        root.removeCallbacks(suggest);
        root.postDelayed(suggest, 60);
        if (find.getVisibility() == View.VISIBLE) look(false);

    }

    @Override public void moved() {
        if (now == null) return;
        if (place != null) {
            place.setText((now.doc.cursor.line() + 1) + ":" + (now.doc.cursor.col() + 1));
            place.setContentDescription("Line " + (now.doc.cursor.line() + 1) + ", column " + (now.doc.cursor.col() + 1) + ". Go to a line");
        }
        if (undo != null) { undo.setEnabled(now.doc.canUndo()); undo.setAlpha(now.doc.canUndo() ? 1 : 0.35f); redo.setEnabled(now.doc.canRedo()); redo.setAlpha(now.doc.canRedo() ? 1 : 0.35f); }
        if (!completions.isEmpty()) { root.removeCallbacks(suggest); root.postDelayed(suggest, 60); }
    }

    @Override public void zoomed(float sp) { Code.prefs(this).edit().putFloat("size", sp).apply(); }

    @Override public void marker(String text) { say(text, null, null); }

    @Override public boolean shortcut(int key, KeyEvent e) {
        switch (key) {
            case KeyEvent.KEYCODE_S -> { saveAll(); say("Saved. The editor also saves by itself.", null, null); }
            case KeyEvent.KEYCODE_F -> find();
            case KeyEvent.KEYCODE_G -> goTo();
            case KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_R -> run(null);
            case KeyEvent.KEYCODE_W -> { if (now != null) close(now); }
            case KeyEvent.KEYCODE_N -> files.newFile(now == null ? null : now.file.getParentFile(), null);
            case KeyEvent.KEYCODE_O, KeyEvent.KEYCODE_B -> drawer(!drawer);
            case KeyEvent.KEYCODE_J -> panel(!shown);
            case KeyEvent.KEYCODE_TAB -> { if (open.size() > 1) show(open.get((open.indexOf(now) + (e.isShiftPressed() ? open.size() - 1 : 1)) % open.size())); }
            default -> { return false; }
        }
        return true;
    }

    /** Offers the words that begin like the one being typed: those of the language and of the open files. */
    private void suggest() {
        completions.clear();
        prefix = "";
        if (now != null && code.isFocused() && !now.doc.selected()) {
            CodeDoc.At c = now.doc.cursor;
            String l = now.doc.line(c.line());
            int from = c.col();
            while (from > 0 && Lex.word(l.charAt(from - 1))) from--;
            String p = l.substring(from, c.col());
            int kind = now.doc.kind(c);
            if (p.length() >= 2 && !Character.isDigit(p.charAt(0)) && kind != Lex.COMMENT && kind != Lex.STRING && (c.col() == l.length() || !Lex.word(l.charAt(c.col())))) {
                if (System.currentTimeMillis() - knownAt > 2000) { known = words(); knownAt = System.currentTimeMillis(); }
                String low = p.toLowerCase();
                for (String w : known) if (w.length() > p.length() && w.toLowerCase().startsWith(low)) completions.add(w);
                completions.sort((a, b) -> a.startsWith(p) != b.startsWith(p) ? a.startsWith(p) ? -1 : 1 : a.length() != b.length() ? a.length() - b.length() : a.compareTo(b));
                if (completions.size() > 12) completions.subList(12, completions.size()).clear();
                prefix = p;
            }
        }
        boolean on = !completions.isEmpty() && keyboard;
        words.removeAllViews();
        for (String w : on ? completions : List.<String>of()) {
            TextView t = Hud.text(this, w, 14, words.getChildCount() == 0 ? Hud.ACCENT : Hud.TEXT, 400);
            t.setGravity(Gravity.CENTER);
            t.setSingleLine();
            t.setMaxWidth(dp(240));
            t.setPadding(dp(12), 0, dp(12), 0);
            t.setBackground(Hud.press(this, new Hud.Frame(this, Hud.RAISED, Hud.LINE, 8), 8));
            t.setOnClickListener(v -> insert(w));
            words.addView(t, Hud.size(this, -2, 38, 0, 0, words.getChildCount() == 0 ? 0 : 5));
        }
        wordStrip.setVisibility(on ? View.VISIBLE : View.GONE);
        wordStrip.scrollTo(0, 0);
        int covered = on ? dp(46) : 0;
        if (covered != code.covered) { code.covered = covered; if (on) code.reveal(); }
    }

    private Set<String> words() {
        Set<String> s = new HashSet<>();
        CodeDoc.At c = now.doc.cursor;
        for (Open o : open) {
            int n = Math.min(o.doc.lines.size(), 5000);
            for (int i = 0; i < n; i++) {
                if (o == now && i == c.line()) continue;   // half a word is no suggestion
                String l = o.doc.line(i);
                if (l.length() > 1000) continue;
                for (int a = 0; a < l.length(); a++) {
                    if (!Character.isLetter(l.charAt(a)) && l.charAt(a) != '_') { while (a < l.length() && Lex.word(l.charAt(a))) a++; continue; }
                    int b = a;
                    while (b < l.length() && Lex.word(l.charAt(b))) b++;
                    if (b - a > 2 && b - a < 60) s.add(l.substring(a, b));
                    a = b;
                }
            }
        }
        if (now.doc.lex != null) for (String w : now.doc.lex.all()) if (w.length() > 2) s.add(w);
        return s;
    }

    @Override public boolean complete() {
        if (completions.isEmpty() || prefix.isEmpty()) return false;
        insert(completions.get(0));
        return true;
    }

    private void insert(String word) {
        CodeDoc.At c = now.doc.cursor;
        String p = prefix;
        completions.clear();
        if (c.col() < p.length() || !now.doc.line(c.line()).startsWith(p, c.col() - p.length())) { suggest(); return; }
        code.change(() -> now.doc.together(() -> now.doc.replace(new CodeDoc.At(c.line(), c.col() - p.length()), c, word)));
    }

    // ---- Find and replace ----

    private void buildFind() {
        find = Hud.column(this);
        find.setBackgroundColor(Hud.PANEL);
        find.setPadding(dp(8), dp(4), 0, dp(4));
        find.setVisibility(View.GONE);
        LinearLayout a = new LinearLayout(this), b = new LinearLayout(this);
        a.setGravity(Gravity.CENTER_VERTICAL);
        b.setGravity(Gravity.CENTER_VERTICAL);
        what = field("Find", b);
        with = field("Replace with", b);
        what.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) { look(true); }
        });
        what.setOnEditorActionListener((v, i, e) -> { step(1); return true; });
        a.addView(what, Hud.size(this, 0, 44, 1, 0, 0));
        count = Hud.text(this, "", 12, Hud.DIM, 400);
        count.setGravity(Gravity.CENTER);
        a.addView(count, Hud.size(this, -2, 44, 0, 0, 6));
        a.addView(Hud.iconButton(this, R.drawable.ic_code_up, "The one before", v -> step(-1)), Hud.size(this, 40, 44, 0, 0, 0));
        a.addView(Hud.iconButton(this, R.drawable.ic_code_down, "The next one", v -> step(1)), Hud.size(this, 40, 44, 0, 0, 0));
        a.addView(Hud.iconButton(this, R.drawable.ic_close, "Close the search", v -> endFind()), Hud.size(this, 44, 44, 0, 0, 0));
        exact = option("Aa", "Same capital letters");
        pattern = option(".*", "Search with a pattern");
        b.addView(with, Hud.size(this, 0, 44, 1, 0, 0));
        b.addView(exact, Hud.size(this, 38, 38, 0, 0, 6));
        b.addView(pattern, Hud.size(this, 38, 38, 0, 0, 6));
        b.addView(Hud.button(this, 0, "One", Hud.ACCENT, false, v -> replace(false)), Hud.size(this, 52, 38, 0, 0, 6));
        b.addView(Hud.button(this, 0, "All", Hud.ACCENT, false, v -> replace(true)), Hud.size(this, 48, 38, 0, 0, 6));
        LinearLayout.LayoutParams p = (LinearLayout.LayoutParams) b.getChildAt(b.getChildCount() - 1).getLayoutParams();
        p.rightMargin = dp(8);
        find.addView(a);
        find.addView(b);
        page.addView(find);
    }

    private EditText field(String hint, LinearLayout in) {
        EditText e = new EditText(this);
        e.setSingleLine();
        e.setHint(hint);
        e.setTextSize(14);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        e.setTypeface(Hud.font(400));
        e.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI | android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        e.setOnFocusChangeListener((v, on) -> keys());
        return e;
    }

    private TextView option(String label, String description) {
        TextView t = Hud.text(this, label, 13, Hud.DIM, 700);
        t.setGravity(Gravity.CENTER);
        t.setContentDescription(description);
        t.setBackground(Hud.choice(this, Hud.ACCENT));
        t.setBackground(new Hud.Frame(this, Hud.PANEL, Hud.LINE, 5));
        t.setOnClickListener(v -> { boolean on = !t.isSelected(); t.setSelected(on); t.setTextColor(on ? Hud.ACCENT : Hud.DIM); t.setBackground(new Hud.Frame(this, on ? Hud.mix(Hud.ACCENT, 0.13f) : Hud.PANEL, on ? Hud.ACCENT : Hud.LINE, 5)); look(true); });
        return t;
    }

    private void find() {
        if (now == null) return;
        find.setVisibility(View.VISIBLE);
        if (now.doc.selected() && now.doc.from().line() == now.doc.to().line()) what.setText(now.doc.selection());
        what.requestFocus();
        what.selectAll();
        getSystemService(InputMethodManager.class).showSoftInput(what, 0);
        look(false);
        back();
    }

    private void endFind() {
        if (find.getVisibility() != View.VISIBLE) return;
        find.setVisibility(View.GONE);
        found = List.of();
        code.found(found);
        hideKeyboard();
        rest();
        back();
    }

    private Pattern pattern() throws PatternSyntaxException {
        String s = what.getText().toString();
        return Pattern.compile(pattern.isSelected() ? s : Pattern.quote(s), exact.isSelected() ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    /** Searches again. go: also moves to the first place after the cursor. */
    private void look(boolean go) {
        if (now == null) return;
        try { found = what.length() == 0 ? List.of() : now.doc.find(pattern()); count.setTextColor(Hud.DIM); }
        catch (PatternSyntaxException e) { found = List.of(); count.setText("?"); count.setTextColor(Hud.BAD); code.found(found); return; }
        code.found(found);
        if (go && !found.isEmpty()) {
            CodeDoc.At from = now.doc.from();
            CodeDoc.At[] to = found.get(0);
            for (CodeDoc.At[] f : found) if (f[0].compareTo(from) >= 0) { to = f; break; }
            code.jump(to[0], to[1]);
        }
        counted();
    }

    private void counted() {
        int at = 0;
        for (int i = 0; i < found.size(); i++) if (found.get(i)[0].equals(now.doc.from()) && found.get(i)[1].equals(now.doc.to())) at = i + 1;
        count.setText(what.length() == 0 ? "" : found.isEmpty() ? "none" : (at == 0 ? "" : at + "/") + found.size());
    }

    private void step(int by) {
        if (found.isEmpty()) return;
        CodeDoc.At a = now.doc.from(), b = now.doc.to();
        CodeDoc.At[] to = null;
        if (by > 0) { for (CodeDoc.At[] f : found) if (f[0].compareTo(a) > 0 || f[0].equals(a) && !f[1].equals(b)) { to = f; break; } if (to == null) to = found.get(0); }
        else { for (CodeDoc.At[] f : found) if (f[0].compareTo(a) < 0) to = f; if (to == null) to = found.get(found.size() - 1); }
        code.jump(to[0], to[1]);
        counted();
    }

    private void replace(boolean all) {
        if (now == null || found.isEmpty()) return;
        String s = with.getText().toString();
        if (all) {
            List<CodeDoc.At[]> l = found;
            code.change(() -> now.doc.replaceAll(l, s));
            say(l.size() == 1 ? "Replaced 1 place." : "Replaced " + l.size() + " places.", null, null);
            look(false);
            return;
        }
        boolean here = false;
        for (CodeDoc.At[] f : found) here |= f[0].equals(now.doc.from()) && f[1].equals(now.doc.to());
        if (here) { code.change(() -> now.doc.together(() -> now.doc.insert(s))); look(true); } else step(1);
    }

    private void goTo() {
        if (now == null) return;
        EditText e = files.field("1 to " + now.doc.lines.size(), "");
        e.setInputType(InputType.TYPE_CLASS_PHONE);   // digits, and also the : of 12:5
        files.dialog("Go to line", e, e, "Go", s -> {
            Matcher m = Pattern.compile("(\\d{1,8})(?:[:.,]\\s*(\\d{1,8}))?").matcher(s);
            if (!m.matches()) return "Write a number, for example 12.";
            CodeDoc.At a = now.doc.clamp(new CodeDoc.At(Integer.parseInt(m.group(1)) - 1, m.group(2) == null ? 0 : Integer.parseInt(m.group(2)) - 1));
            code.jump(a, a);
            return null;
        });
    }

    // ---- Running ----

    /** The page that shows this file: itself, or for a style sheet the one next to it or above it. */
    private File page(File f) {
        if (f.getName().toLowerCase().matches(".*\\.x?html?")) return f;
        for (File d = f.getParentFile(), top = root(f); d != null && d.getPath().startsWith(top.getPath()); d = d.getParentFile()) {
            File[] all = d.listFiles((x, n) -> n.toLowerCase().matches(".*\\.html?"));
            if (new File(d, "index.html").isFile()) return new File(d, "index.html");
            if (all != null && all.length > 0) return all[0];
        }
        return null;
    }

    static boolean preview(File f) { Languages.Language l = Languages.of(f); return l != null && l.preview(); }

    private final Runnable marksGone = () -> { for (Open o : open) o.marks.clear(); code.invalidate(); showTabs(); };

    /** Runs a file, or the one in front. */
    void run(File which) {
        File f = which != null ? which : current();
        if (f == null) return;
        hideKeyboard();
        rest();
        saveAll();
        Languages.Language l = Languages.of(f);
        if (l == null) { say("Files like " + f.getName() + " cannot be run. Open a file with code.", null, null); return; }
        if (l.preview()) {
            Code.IO.execute(() -> {   // after what is waiting to be saved
                File p = page(f);
                runOnUiThread(() -> { if (isDestroyed()) return; if (p == null) { say("Make a file called index.html in this folder first. It uses " + f.getName() + ".", null, null); return; } panel.page(root(f), p); panel(true); });
            });
            return;
        }
        if (!Ubuntu.installed(this) || Installer.running) { panel.missing(f); panel(true); return; }
        LanguageJobs.Kind k = LanguageJobs.state(l.id()).kind();
        if (k == LanguageJobs.Kind.GET || k == LanguageJobs.Kind.BUSY || k == LanguageJobs.Kind.NONE || k == LanguageJobs.Kind.FAILED) { panel.missing(f); panel(true); return; }
        marksGone.run();
        String args = Code.prefs(this).getString("args:" + f.getPath(), ""), input = Code.prefs(this).getString("input:" + f.getPath(), "");
        List<String> list = new ArrayList<>();
        for (Matcher m = Pattern.compile("\"([^\"]*)\"|'([^']*)'|(\\S+)").matcher(args); m.find(); ) list.add(m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3));
        // After what is waiting to be saved.
        Code.IO.execute(() -> {
            File in = null;
            if (!input.isEmpty()) try {
                File dir = new File(Code.folder(this), ".input");
                dir.mkdirs();
                in = new File(dir, Integer.toHexString(f.getPath().hashCode()) + ".txt");
                Code.write(in, input.endsWith("\n") ? input : input + "\n");
            } catch (IOException e) { in = null; }
            File read = in;
            runOnUiThread(() -> { if (isDestroyed()) return; CodeRun r = CodeRun.start(this, f, list, read); panel.show(r); panel(true); });
        });
    }

    void prompt(Languages.Language l, File in) {
        if (!Ubuntu.installed(this)) { File f = current(); if (f != null) panel.missing(f); else say("Set up a machine first, on the page with all machines.", null, null); if (f != null) panel(true); return; }
        hideKeyboard();
        saveAll();
        panel.show(CodeRun.prompt(this, l, in));
        panel(true);
    }

    @Override public void changed(CodeRun r) {
        panel.changed(r);
        keys();
        if (r.running() || r != CodeRun.program) return;
        reload();
        files.refresh();
        // 127 can also come from the program itself, so the machine is asked whether the language is really missing.
        if (r.code == 127 && r.language != null) { runNext = r.file; LanguageJobs.refresh(this); }
    }

    @Override public void wrote(CodeRun r) { panel.wrote(r); }

    /** News about a language. */
    @Override public void changed(String id) {
        panel.installing();
        if (runNext == null) return;
        Languages.Language l = Languages.of(runNext);
        LanguageJobs.Kind k = l == null ? null : LanguageJobs.state(l.id()).kind();
        if (k == LanguageJobs.Kind.GET || k == LanguageJobs.Kind.FAILED) { File f = runNext; runNext = null; panel.missing(f); }
        else if (k == LanguageJobs.Kind.READY) runNext = null;
    }

    /** Marks the lines that the messages of a program name. */
    void places(List<CodeRun.Place> l) {
        for (Open o : open) {
            o.marks.clear();
            for (CodeRun.Place p : l) if (p.file().equals(o.file) && p.line() < o.doc.lines.size()) o.marks.putIfAbsent(p.line(), p.text());
        }
        code.invalidate();
        showTabs();
    }

    void go(CodeRun.Place p) {
        if (full || keyboard) { full = false; hideKeyboard(); layout(); }
        open(p.file(), () -> {
            CodeDoc.At a = now.doc.clamp(new CodeDoc.At(p.line(), Math.max(0, p.col())));
            if (p.col() < 0) { String s = now.doc.line(a.line()); int i = 0; while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; a = new CodeDoc.At(a.line(), i); }
            CodeDoc.At to = a;
            code.requestFocus();
            code.post(() -> code.jump(to, to));   // once it has its place on the screen
        });
    }

    void webGone() { root.post(() -> panel.webGone()); }

    /** What a program gets when it starts: words after its name, and text instead of the keyboard. */
    void options(File f) {
        LinearLayout box = Hud.column(this);
        EditText args = files.field("For example: 10 \"two words\"", Code.prefs(this).getString("args:" + f.getPath(), "")), input = files.field("Empty: you type while it runs", "");
        args.setSelection(args.length());
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setSingleLine(false);
        input.setMaxLines(5);
        input.setText(Code.prefs(this).getString("input:" + f.getPath(), ""));
        box.addView(Hud.label(this, "Arguments", Hud.DIM));
        box.addView(args, Hud.size(this, -1, -2, 0, 0, 0));
        box.addView(Hud.label(this, "Input, line by line", Hud.hue(1)), Hud.size(this, -1, -2, 0, 14, 0));
        box.addView(input, Hud.size(this, -1, -2, 0, 0, 0));
        files.dialog("Run options", box, args, "Save", s -> {
            Code.prefs(this).edit().putString("args:" + f.getPath(), s).putString("input:" + f.getPath(), input.getText().toString()).apply();
            return null;
        });
    }

    // ---- Menu ----

    private void menu() {
        Sheet s = new Sheet(this, now == null ? "Code" : now.file.getName(), Ubuntu.installed(this) && !Engine.volt(Ubuntu.root(this)) ? "Runs in " + Ubuntu.title(Ubuntu.root(this)) : "", Hud.ACCENT);
        if (now != null) {
            CodeDoc d = now.doc;
            Languages.Language l = Languages.of(now.file);
            s.item(R.drawable.ic_code_find, "Find and replace", this::find).item(R.drawable.ic_target, "Go to line", this::goTo)
                    .item(R.drawable.ic_code_brackets, "Comment", () -> code.change(d::comment)).item(R.drawable.ic_plus, "Duplicate", () -> code.change(d::duplicate))
                    .item(R.drawable.ic_code_up, "Move line up", () -> code.change(() -> d.move(false))).item(R.drawable.ic_code_down, "Move line down", () -> code.change(() -> d.move(true)))
                    .item(R.drawable.ic_code_wrap, "Wrap long lines", Code.prefs(this).getBoolean("wrap", false), () -> { boolean on = !Code.prefs(this).getBoolean("wrap", false); Code.prefs(this).edit().putBoolean("wrap", on).apply(); code.wrap(on); })
                    .item(R.drawable.ic_tune, "This file", () -> files.more(now.file, false));
            s.heading("Run");
            s.item(R.drawable.ic_bolt, "Run options", () -> options(now.file));
            if (l != null && l.repl() != null && !l.repl().isEmpty()) s.item(R.drawable.ic_code_play, l.name() + " prompt", () -> prompt(l, now.file.getParentFile()));
        }
        s.show();
    }

    /** Three blocks that are always in sight: the languages, the machine that programs run in, and a terminal beside the code. */
    private void places() {
        places.removeAllViews();
        boolean flat = wide || getResources().getConfiguration().screenHeightDp < 480;
        places.setPadding(dp(10), dp(8), dp(10), dp(8));
        File m = Ubuntu.root(this);
        boolean any = Ubuntu.installed(this) && !Engine.volt(m);
        View[] all = {
            Hud.tile(this, null, R.drawable.ic_box, "Languages", "", Hud.hue(5), flat, v -> StoreActivity.open(this, null)),
            Hud.tile(this, any ? Ubuntu.logo(this, m, 24) : null, R.drawable.ic_cpu, any ? Ubuntu.title(m) : "Machine", "", Hud.hue(1), flat, v -> chooseMachine(this, this::runIn)),
            Hud.tile(this, null, R.drawable.ic_terminal, "Terminal", "", Hud.hue(3), flat, v -> prompt(null, now == null ? null : now.file.getParentFile()))};
        all[1].setContentDescription(any ? "Programs run in " + Ubuntu.title(m) + ". Change machine" : "Choose the machine for programs");
        for (View v : all) places.addView(v, Hud.size(this, 0, -1, v == all[0] ? 1.12f : 1, 0, v == all[0] ? 0 : 8));
    }

    private void runIn(File m) {
        File was = Ubuntu.root(this);
        Runnable go = () -> { Ubuntu.use(this, m); LanguageJobs.refresh(this); places(); say("Programs now run in " + Ubuntu.title(m) + ".", null, null); };
        if (VmService.SESSIONS.isEmpty()) { go.run(); return; }
        new AlertDialog.Builder(this).setTitle("Turn off " + Ubuntu.title(was) + "?").setMessage("One machine runs at a time. " + Ubuntu.title(was) + " closes, with every program open in it." + MainActivity.lost() + (Guard.installing() ? "\n\nIt is still installing programs. That stops halfway; the next apt command repairs it." : ""))
                .setNegativeButton("Cancel", null).setPositiveButton("Turn off", (x, w) -> VmService.closeAll(this, go)).show();
    }

    /** Programs run in one machine at a time, and the code is the same in all of them. */
    static void chooseMachine(Activity a, java.util.function.Consumer<File> chosen) {
        File was = Ubuntu.root(a);
        Sheet s = new Sheet(a, "Run programs in", "", Hud.hue(1));
        int n = 0;
        for (File m : Ubuntu.machines(a)) {
            if (Engine.volt(m)) continue;
            n++;
            s.option(Ubuntu.logo(a, m, 40), Ubuntu.title(m), Ubuntu.version(m), m.equals(was), () -> { if (!m.equals(was)) chosen.accept(m); });
        }
        if (n > 0) s.show();
        else android.widget.Toast.makeText(a, "Programs need a machine such as Ubuntu or Kali. Set one up first, on the page with all machines.", android.widget.Toast.LENGTH_LONG).show();
    }

    // ---- Other apps and the phone's files ----

    private void take(Intent i) {
        if (i == null) return;
        String path = i.getStringExtra("file"), action = i.getAction();
        if (path != null) { File f = Code.own(this, new File(path)); if (f != null) open(f, null); return; }
        if (i.getStringExtra("new") != null) { files.newFile(null, null); return; }
        boolean send = Intent.ACTION_SEND.equals(action);
        android.os.Parcelable given = send ? i.getParcelableExtra(Intent.EXTRA_STREAM) : i.getData();
        CharSequence text = send ? i.getCharSequenceExtra(Intent.EXTRA_TEXT) : null;
        if (given instanceof Uri u) take(List.of(u), Code.folder(this));
        else if (text != null) create(Code.free(Code.folder(this), "shared.txt"), text.toString());
        setIntent(new Intent());   // not again after the screen was made again
    }

    private void take(List<Uri> all, File into) {
        Code.IO.execute(() -> {
            File last = null;
            String why = null;
            for (Uri u : all) try { last = Code.take(this, u, into); } catch (IOException | RuntimeException e) { Log.w("KernelNest", "import", e); why = e instanceof Code.Refused ? e.getMessage() : "The file could not be read."; }
            File f = last;
            String w = why;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                files.refresh();
                if (w != null) { say(w, null, null); return; }
                if (f != null && f.isFile() && all.size() == 1) { drawer(false); open(f, () -> say("This is a copy in your code folder.", null, null)); } else drawer(true);
            });
        });
    }

    void importFiles(File into) {
        importTo = into;
        try { startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), IMPORT); }
        catch (android.content.ActivityNotFoundException e) { say("This phone has no file picker.", null, null); }
    }

    void export(File f) {
        saveAll();
        exporting = f;
        String name = f.isDirectory() ? f.getName() + ".zip" : f.getName();
        try { startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(f.isDirectory() ? "application/zip" : "application/octet-stream").putExtra(Intent.EXTRA_TITLE, name), EXPORT); }
        catch (android.content.ActivityNotFoundException e) { say("This phone has no file picker.", null, null); }
    }

    /** Copies a picture that a program made next to the program. */
    void keep(File picture) {
        File in = CodeRun.program == null || CodeRun.program.file == null ? Code.folder(this) : CodeRun.program.file.getParentFile();
        File to = Code.free(in, picture.getName());
        files.work(() -> { Files.copy(picture.toPath(), to.toPath()); runOnUiThread(() -> say("Kept as " + to.getName() + ".", null, null)); });
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        Capture.answered(request);
        if (result != RESULT_OK || data == null) return;
        if (request == IMPORT) {
            List<Uri> l = new ArrayList<>();
            if (data.getClipData() != null) for (int i = 0; i < data.getClipData().getItemCount(); i++) l.add(data.getClipData().getItemAt(i).getUri());
            else if (data.getData() != null) l.add(data.getData());
            take(l, importTo == null || !importTo.isDirectory() ? Code.folder(this) : importTo);
        }
        if (request == EXPORT && data.getData() != null && exporting != null) {
            File f = exporting;
            Code.IO.execute(() -> {
                String said = f.getName() + " is saved.";
                try (java.io.OutputStream o = getContentResolver().openOutputStream(data.getData(), "wt")) { Files.copy(Code.give(this, f).toPath(), o); }
                catch (IOException | RuntimeException e) { Log.w("KernelNest", "export", e); said = "It could not be saved there."; }
                String s = said;
                runOnUiThread(() -> { if (!isDestroyed()) say(s, null, null); });
            });
        }
    }

    // ---- The first time ----

    private void welcome() {
        welcome.setVisibility(now == null ? View.VISIBLE : View.GONE);
        code.setVisibility(now == null ? View.INVISIBLE : View.VISIBLE);
        if (now != null) { welcome.removeAllViews(); return; }
        LinearLayout l = Hud.column(this);
        l.setPadding(dp(16), dp(18), dp(16), dp(24));
        TextView t = Hud.text(this, "Write code and run it right here", 24, Hud.TEXT, 800);
        t.setLetterSpacing(-0.03f);
        t.setAccessibilityHeading(true);
        l.addView(t);
        l.addView(Hud.text(this, "Everything runs on this phone, also without internet.", 14, Hud.DIM, 400), Hud.size(this, -1, -2, 0, 8, 0));
        List<File> last = Code.recent(this);
        if (!last.isEmpty()) {
            l.addView(Hud.label(this, "Continue", Hud.hue(1)), Hud.size(this, -1, -2, 0, 24, 0));
            for (File f : last.subList(0, Math.min(4, last.size()))) l.addView(row(f.getName(), f.getParentFile().equals(Code.folder(this)) ? "" : f.getParentFile().getName(), Languages.of(f), () -> open(f, null)), Hud.size(this, -1, 52, 0, 8, 0));
        }
        l.addView(Hud.label(this, "Begin with an example", Hud.hue(2)), Hud.size(this, -1, -2, 0, 24, 0));
        int columns = (wide && !shown ? 3 : 2) - (getResources().getConfiguration().fontScale > 1.2f ? 1 : 0), n = 0;
        LinearLayout row = null;
        List<Languages.Language> all = Languages.all(this);
        for (Languages.Language x : all.subList(0, Math.min(6, all.size()))) {
            if (n++ % columns == 0) { row = new LinearLayout(this); l.addView(row, Hud.size(this, -1, -2, 0, 8, 0)); }
            row.addView(row(x.name(), "", x, () -> example(x)), Hud.size(this, 0, 58, 1, 0, row.getChildCount() == 0 ? 0 : 8));
        }
        while (row != null && row.getChildCount() < columns) row.addView(new View(this), Hud.size(this, 0, 1, 1, 0, 8));
        l.addView(Hud.button(this, R.drawable.ic_plus, "New file", Hud.ACCENT, true, v -> files.newFile(null, null)), Hud.size(this, -1, 52, 0, 24, 0));
        welcome.removeAllViews();
        welcome.addView(l);
    }

    private View row(String name, String detail, Languages.Language l, Runnable r) {
        LinearLayout t = new LinearLayout(this);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(dp(12), 0, dp(10), 0);
        t.setBackground(Hud.press(this, new Hud.Frame(this, Hud.PANEL, Hud.LINE, 10), 10));
        ImageView i = new ImageView(this);
        if (l != null) i.setImageDrawable(l.badge(this, 32)); else i.setImageResource(R.drawable.ic_code_file);
        t.addView(i, Hud.size(this, 32, 32, 0, 0, 0));
        TextView n = Hud.text(this, name, 14, Hud.TEXT, 700);
        n.setMaxLines(2);
        n.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (name.length() > 9 && detail.isEmpty()) n.setTextSize(14);
        t.addView(n, Hud.size(this, 0, -2, 1, 0, 10));
        if (!detail.isEmpty()) t.addView(Hud.text(this, detail, 12, Hud.DIM, 400), Hud.size(this, -2, -2, 0, 0, 8));
        t.setContentDescription(name);
        t.setOnClickListener(v -> r.run());
        return t;
    }

    private void example(Languages.Language l) {
        File f = Code.free(Code.folder(this), l.sample().file());
        create(f, l.sample().text());
    }
}
