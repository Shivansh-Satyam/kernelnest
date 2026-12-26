package dev.pocketvm.app;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The output panel: what a program writes and asks, a prompt, a web page, or what is missing before a program can run. */
@SuppressLint("ViewConstructor")
final class CodePanel extends LinearLayout implements TerminalViewClient {
    private enum Show { PROGRAM, PROMPT, WEB }

    private final CodeActivity a;
    private final View light;
    private final TextView name, state;
    private final ImageView size, stop;
    private final LinearLayout chips;
    private final HorizontalScrollView strip;
    private final FrameLayout body;
    private final Runnable tick = this::tick, look = this::look;
    TerminalView term;
    private CodeWeb web;
    private Show show = Show.PROGRAM;
    /** The language or machine that a file waits for, instead of its output. */
    private File waiting;
    private boolean asked;
    private LinearLayout notice;
    private File page;
    private String site;
    private final List<CodeWeb.Message> messages = new ArrayList<>();
    private boolean console;
    private int fontPx;
    boolean ctrl;
    private String server;
    private List<CodeRun.Place> places = List.of();
    private final List<File> pictures = new ArrayList<>();
    private boolean looking;

    CodePanel(CodeActivity a) {
        super(a);
        this.a = a;
        setOrientation(VERTICAL);
        setBackgroundColor(Hud.LINE);
        fontPx = Code.prefs(a).getInt("output", Hud.dp(a, 14));

        LinearLayout head = new LinearLayout(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBackgroundColor(Hud.PANEL);
        light = new View(a);
        head.addView(light, Hud.size(a, 8, 8, 0, 0, 14));
        LinearLayout words = Hud.column(a);
        name = Hud.text(a, "", 13, Hud.TEXT, 700);
        name.setSingleLine();
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        state = Hud.text(a, "", 12, Hud.DIM, 400);
        state.setSingleLine();
        state.setEllipsize(android.text.TextUtils.TruncateAt.END);
        state.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        words.addView(name);
        words.addView(state);
        head.addView(words, Hud.size(a, 0, -2, 1, 0, 10));
        stop = Hud.iconButton(a, R.drawable.ic_code_stop, "Stop the program", v -> { if (CodeRun.program != null) CodeRun.program.stop(false); });
        stop.setImageTintList(android.content.res.ColorStateList.valueOf(Hud.WARN));
        head.addView(stop, Hud.size(a, 44, 48, 0, 0, 0));
        head.addView(Hud.iconButton(a, R.drawable.ic_code_more, "Output menu", v -> menu()), Hud.size(a, 44, 48, 0, 0, 0));
        size = Hud.iconButton(a, R.drawable.ic_code_up, "Full height", v -> a.full(!a.full));
        head.addView(size, Hud.size(a, 44, 48, 0, 0, 0));
        head.addView(Hud.iconButton(a, R.drawable.ic_close, "Hide the output", v -> a.panel(false)), Hud.size(a, 44, 48, 0, 0, 0));
        head.setOnTouchListener(new Drag());
        View line = new View(a);
        line.setBackgroundColor(Hud.LINE);
        addView(line, Hud.size(a, -1, 1, 0, 0, 0));
        head.setMinimumHeight(Hud.dp(a, 48));
        addView(head, Hud.size(a, -1, -2, 0, 0, 0));

        chips = new LinearLayout(a);
        chips.setPadding(Hud.dp(a, 8), Hud.dp(a, 6), Hud.dp(a, 8), Hud.dp(a, 6));
        strip = new HorizontalScrollView(a);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setHorizontalFadingEdgeEnabled(true);
        strip.addView(chips);
        strip.setBackgroundColor(Hud.INK);
        strip.setVisibility(GONE);
        addView(strip, Hud.size(a, -1, -2, 0, 0, 0));
        body = new FrameLayout(a);
        body.setBackgroundColor(Hud.INK);
        addView(body, new LayoutParams(-1, 0, 1));
    }

    /** The upper edge is dragged to make the panel taller or lower. */
    private final class Drag implements OnTouchListener {
        private float x, y;
        private boolean moved;
        @SuppressLint("ClickableViewAccessibility") @Override public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> { x = e.getRawX(); y = e.getRawY(); moved = false; }
                case MotionEvent.ACTION_MOVE -> {
                    float d = a.wide ? e.getRawX() - x : e.getRawY() - y;
                    if (!moved && Math.abs(d) < ViewConfiguration.get(a).getScaledTouchSlop()) return true;
                    moved = true;
                    a.resize(a.wide ? e.getRawX() : e.getRawY());
                }
                case MotionEvent.ACTION_UP -> { if (moved) a.resized(); }
                default -> { }
            }
            return true;
        }
    }

    boolean empty() { return CodeRun.program == null && CodeRun.prompt == null && page == null && site == null && waiting == null; }

    private CodeRun run() { return show == Show.WEB || waiting != null ? null : show == Show.PROMPT ? CodeRun.prompt : CodeRun.program; }

    boolean typing() { return term != null && term.isFocused(); }

    // ---- What is in it ----

    /** Shows the program or prompt that was started last. */
    void show(CodeRun r) {
        waiting = null;
        show = r == CodeRun.prompt && r != null ? Show.PROMPT : Show.PROGRAM;
        if (r == CodeRun.program) { places = List.of(); server = null; pictures.clear(); }
        console = false;
        fill();
    }

    /** After the screen was made again. */
    void restore() {
        if (CodeRun.program == null && CodeRun.prompt != null) show = Show.PROMPT;
        fill();
        look();
    }

    void page(File root, File f) {
        waiting = null;
        page = f;
        site = null;
        show = Show.WEB;
        console = false;
        messages.clear();
        fill();
        if (web != null) web.page(root, f);
    }

    private void site(String url) {
        site = url;
        page = null;
        show = Show.WEB;
        console = false;
        messages.clear();
        fill();
        if (web != null) web.site(url);
    }

    /** A file of the project was saved while its page is shown. */
    void saved() { if (show == Show.WEB && page != null && web != null && isShown()) { messages.clear(); web.reload(); } }

    void webGone() {
        if (web != null) { body.removeView(web); web.destroy(); web = null; }
        page = null;
        site = null;
        show = Show.PROGRAM;
        fill();
        a.say("The preview was closed, because it needed too much memory.", null, null);
    }

    void closeWeb() { if (web != null) { body.removeView(web); web.destroy(); web = null; } page = null; site = null; if (show == Show.WEB) show = Show.PROGRAM; }

    /** Says what is missing before this file can run, and gets it. */
    void missing(File f) { waiting = f; asked = false; fill(); }

    boolean waitsFor(File f) { return waiting != null && waiting.equals(f); }

    private void fill() {
        CodeRun r = run();
        TerminalSession s = r == null ? null : r.session;
        boolean terminal = s != null && !console;
        if (terminal) {
            if (term == null) {
                term = new TerminalView(a, null);
                term.setTerminalViewClient(this);
                term.setTextSize(fontPx);
                term.setTypeface(Hud.font(a, 400));
                term.setFocusable(true);
                term.setFocusableInTouchMode(true);
                term.setDefaultFocusHighlightEnabled(false);
                term.setContentDescription("Output");
                term.setOnFocusChangeListener((v, on) -> a.focused());
                FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(-1, -1);
                p.setMargins(Hud.dp(a, 12), Hud.dp(a, 4), Hud.dp(a, 6), 0);
                body.addView(term, 0, p);
            }
            if (term.getCurrentSession() != s) term.attachSession(s);
            term.onScreenUpdated();
        }
        if (term != null) term.setVisibility(terminal ? VISIBLE : INVISIBLE);
        if (show == Show.WEB && web == null && waiting == null) {
            try { web = new CodeWeb(a, m -> { if (messages.size() < 500) messages.add(m); if (console) fill(); else { header(); if (messages.size() == 1) strip(); } }); body.addView(web, new FrameLayout.LayoutParams(-1, -1)); }
            catch (RuntimeException e) { Log.w("VirtualMachine", "webview", e); show = Show.PROGRAM; page = null; site = null; a.say("This phone has no web view, which the preview needs.", null, null); }   // removed or being updated
        }
        if (web != null) web.setVisibility(show == Show.WEB && waiting == null && !console ? VISIBLE : INVISIBLE);
        if (notice != null) { body.removeView(notice.getParent() instanceof ScrollView p ? p : notice); notice = null; }
        if (waiting != null) waiting();
        else if (console) console();
        else if (r != null && r.error != null) message("It could not start", r.error);
        header();
        strip();
        removeCallbacks(tick);
        if (r != null && r.running()) post(tick);
    }

    void header() {
        CodeRun r = run();
        int colour = Hud.DIM;
        if (waiting != null) { name.setText(waiting.getName()); state.setText("Not ready yet"); colour = Hud.WARN; }
        else if (show == Show.WEB) {
            long bad = messages.stream().filter(CodeWeb.Message::bad).count();
            name.setText(page != null ? page.getName() : site == null ? "" : site.replaceFirst("https?://", ""));
            state.setText(messages.isEmpty() ? "Preview" : bad > 0 ? bad + (bad == 1 ? " mistake" : " mistakes") : messages.size() + (messages.size() == 1 ? " line" : " lines") + " in the console");
            colour = bad > 0 ? Hud.BAD : Hud.ACCENT;
        } else if (r == null) { name.setText("Output"); state.setText("Nothing has run yet"); }
        else {
            name.setText(r.title);
            long s = r.time() / 1000;
            state.setText(!r.running() ? r.result() : r.session == null ? "Starting" : r == CodeRun.prompt ? "Open" : s < 1 ? "Running" : "Running, " + (s < 60 ? s + " s" : s / 60 + " min " + s % 60 + " s"));
            colour = r.running() ? Hud.ACCENT : r.good() ? Hud.DIM : Hud.BAD;
        }
        state.setTextColor(colour == Hud.DIM ? Hud.DIM : colour);
        light.setBackgroundColor(colour);
        size.setImageResource(a.full ? R.drawable.ic_code_down : R.drawable.ic_code_up);
        size.setContentDescription(a.full ? "Smaller" : "Full height");
        size.setRotation(a.wide ? -90 : 0);
        CodeRun p = CodeRun.program;
        stop.setVisibility(p != null && p.running() && !p.file.equals(a.current()) ? VISIBLE : GONE);
    }

    private void tick() {
        CodeRun r = run();
        if (r == null || !r.running() || !isShown() || !a.resumed) return;
        // Only the clock: a screen reader must not read out every second.
        state.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_NONE);
        header();
        state.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        postDelayed(tick, 1000);
    }

    void resumed() { header(); removeCallbacks(tick); post(tick); if (term != null) term.onScreenUpdated(); look(); }

    // ---- The strip: places in the code, a server's page, pictures ----

    private void strip() {
        chips.removeAllViews();
        int ways = (CodeRun.program != null ? 1 : 0) + (CodeRun.prompt != null ? 1 : 0) + (page != null || site != null ? 1 : 0);
        if (waiting == null) {
            if (show == Show.WEB && (!messages.isEmpty() || console)) chip("Console", Hud.WARN, console, () -> { console = !console; fill(); });
            if (show == Show.PROGRAM && !console) {
                if (server != null) chip("Open preview", Hud.ACCENT, false, () -> site(server));
                for (File f : pictures) picture(f);
                List<String> seen = new ArrayList<>();
                for (CodeRun.Place p : places) {
                    String s = p.file().getName() + ":" + (p.line() + 1);
                    if (seen.contains(s) || seen.size() > 12) continue;
                    seen.add(s);
                    TextView t = chip(s + "  " + p.text(), Hud.BAD, false, () -> a.go(p));
                    t.setMaxWidth(Hud.dp(a, 260));
                    t.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    t.setContentDescription("Go to line " + (p.line() + 1) + " of " + p.file().getName() + ": " + p.text());
                }
            }
            if (ways > 1) {
                if (CodeRun.program != null) chip(CodeRun.program.title, Hud.ACCENT, show == Show.PROGRAM, () -> { show = Show.PROGRAM; console = false; fill(); });
                if (CodeRun.prompt != null) chip(CodeRun.prompt.title, Hud.ACCENT, show == Show.PROMPT, () -> { show = Show.PROMPT; console = false; fill(); });
                if (page != null || site != null) chip("Preview", Hud.ACCENT, show == Show.WEB && !console, () -> { show = Show.WEB; console = false; fill(); });
            }
        }
        strip.setVisibility(chips.getChildCount() == 0 ? GONE : VISIBLE);
    }

    private TextView chip(String s, int colour, boolean on, Runnable r) {
        TextView t = Hud.text(a, s, 12, on ? 0xFF000000 : colour, on ? 700 : 400);
        t.setSingleLine();
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(Hud.dp(a, 12), 0, Hud.dp(a, 12), 0);
        t.setSelected(on);
        t.setBackground(Hud.press(a, new Hud.Frame(a, on ? colour : Hud.PANEL, on ? colour : Hud.fade(colour, 0x80), 6), 6));
        t.setOnClickListener(v -> r.run());
        chips.addView(t, Hud.size(a, -2, 40, 0, 0, chips.getChildCount() == 0 ? 0 : 6));
        return t;
    }

    private void picture(File f) {
        ImageView i = new ImageView(a);
        i.setScaleType(ImageView.ScaleType.CENTER_CROP);
        i.setBackground(new Hud.Frame(a, 0xFFFFFFFF, Hud.LINE, 0));
        i.setContentDescription("Picture " + f.getName());
        i.setOnClickListener(v -> enlarge(f));
        chips.addView(i, Hud.size(a, 88, 64, 0, 0, chips.getChildCount() == 0 ? 0 : 6));
        load(f, 200, i);
    }

    private void load(File f, int most, ImageView into) {
        Code.IO.execute(() -> {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            o.inJustDecodeBounds = false;
            o.inSampleSize = Math.max(1, Integer.highestOneBit(Math.max(1, Math.max(o.outWidth, o.outHeight) / most)));
            Bitmap b;
            try { b = BitmapFactory.decodeFile(f.getPath(), o); } catch (OutOfMemoryError e) { b = null; }
            Bitmap r = b;
            post(() -> { if (r != null) into.setImageBitmap(r); });
        });
    }

    private void enlarge(File f) {
        Dialog d = new Dialog(a, android.R.style.Theme_Black_NoTitleBar);
        LinearLayout box = Hud.column(a);
        ImageView i = new ImageView(a);
        i.setContentDescription("Picture " + f.getName());
        load(f, 2000, i);
        box.addView(i, new LayoutParams(-1, 0, 1));
        LinearLayout row = new LinearLayout(a);
        row.setPadding(Hud.dp(a, 12), Hud.dp(a, 12), Hud.dp(a, 12), Hud.dp(a, 12));
        row.addView(Hud.button(a, 0, "Close", Hud.DIM, false, v -> d.dismiss()), Hud.size(a, 0, 48, 1, 0, 0));
        row.addView(Hud.button(a, 0, "Keep", Hud.ACCENT, false, v -> { d.dismiss(); a.keep(f); }), Hud.size(a, 0, 48, 1, 0, 8));
        row.addView(Hud.button(a, 0, "Share", Hud.ACCENT, true, v -> a.files.share(f)), Hud.size(a, 0, 48, 1, 0, 8));
        box.addView(row);
        box.setOnApplyWindowInsetsListener((v, in) -> { android.graphics.Insets s = in.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout()); v.setPadding(s.left, s.top, s.right, s.bottom); return android.view.WindowInsets.CONSUMED; });
        d.setContentView(box);
        d.show();
    }

    /** Looks what the program has brought about: a server, pictures, and at its end the places in its messages. Not more than once a second. */
    private void look() {
        looking = false;
        CodeRun r = CodeRun.program;
        if (r == null || r.session == null) return;
        String now = r.server();
        boolean news = now != null && !now.equals(server) && r.running();
        if (news) server = now;
        if (!r.running()) {
            server = null;
            List<CodeRun.Place> l = r.stopped || r.good() && r.code == 0 ? List.of() : r.places(a);
            news |= !l.equals(places) || now != null;
            places = l;
        }
        File[] all = r.pictures == null ? null : r.pictures.listFiles((d, n) -> n.toLowerCase(java.util.Locale.ROOT).matches(".*\\.(png|jpe?g|gif|webp|bmp)") && new File(d, n).length() > 0);
        if (all != null && all.length != pictures.size()) {
            Arrays.sort(all, (x, y) -> Long.compare(x.lastModified(), y.lastModified()));
            pictures.clear();
            for (File f : all) if (pictures.size() < 40) pictures.add(f);
            news = true;
        }
        if (news) { strip(); if (!r.running()) a.places(places); }
    }

    /** The files were opened again after the mistakes were found. */
    void mark() { if (!places.isEmpty()) a.places(places); }

    void wrote(CodeRun r) {
        if (!isShown()) return;
        if (r == run() && term != null) term.onScreenUpdated();
        if (r == CodeRun.program && !looking) { looking = true; postDelayed(look, 1000); }
    }

    /** It started or ended. */
    void changed(CodeRun r) {
        if (r != CodeRun.program && r != CodeRun.prompt) return;
        if (r == run() || run() == null && waiting == null && show != Show.WEB) fill();
        if (r == run() && r == CodeRun.prompt && r.running() && r.session != null && isShown()) type();   // a prompt is there to be typed at
        if (!r.running()) {
            removeCallbacks(look);
            post(look);
            postDelayed(look, 600);   // the last picture may be a moment late
            if (term != null && r == run()) { hideKeyboard(); post(() -> { if (term != null) term.onScreenUpdated(); }); }
        }
    }

    private void hideKeyboard() { if (term.isFocused()) { a.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(term.getWindowToken(), 0); a.rest(); } }

    // ---- Something is missing ----

    private LinearLayout box() {
        LinearLayout l = Hud.column(a);
        l.setPadding(Hud.dp(a, 18), Hud.dp(a, 14), Hud.dp(a, 18), Hud.dp(a, 18));
        ScrollView s = new ScrollView(a);
        s.addView(l);
        body.addView(s, new FrameLayout.LayoutParams(-1, -1));
        return notice = l;
    }

    private void message(String title, String text) {
        LinearLayout l = box();
        l.addView(Hud.text(a, title, 17, Hud.TEXT, 800));
        l.addView(Hud.text(a, text, 14, Hud.DIM, 400), Hud.size(a, -1, -2, 0, 8, 0));
    }

    private void progress(LinearLayout l, int percent, int colour) {
        ProgressBar p = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        p.setProgressDrawable(new Hud.Blocks(a, colour, 24, 12, true));
        p.setProgress(Math.max(0, percent));
        p.setTag("bar");
        l.addView(p, Hud.size(a, -1, 12, 0, 14, 0));
    }

    private void waiting() {
        Languages.Language l = Languages.of(waiting);
        if (Installer.running) {
            message("Setting up Linux", (Installer.stage == null ? "" : Installer.stage + ", ") + Math.max(0, Installer.percent) + "%. This happens only once. Your program runs right after it.");
            progress(notice, Installer.percent, Hud.ACCENT);
            return;
        }
        if (!Ubuntu.installed(a)) {
            message("One step before the first run", "Programs run in a small Linux system on this phone. It comes with the app and is ready in about a minute. Languages are added when you first need them.");
            notice.addView(Hud.button(a, 0, "Set up Ubuntu", Hud.ACCENT, true, v -> { asked = true; LanguageJobs.setUp(a, l == null || l.preview() ? null : l.id()); fill(); }), Hud.size(a, -1, 50, 0, 16, 0));
            return;
        }
        if (l == null) return;
        LanguageJobs.State s = LanguageJobs.state(l.id());
        switch (s.kind()) {
            case READY -> { File f = waiting; waiting = null; if (asked || a.current() != null && a.current().equals(f)) post(() -> a.run(f)); }
            case BUSY -> {
                asked = true;
                message("Getting " + l.name(), (s.percent() < 0 ? "Waiting for another installation" : (s.text() == null || s.text().isEmpty() ? "Installing" : s.text()) + ", " + s.percent() + "%") + ". " + waiting.getName() + " runs right after it. You can go on writing meanwhile.");
                progress(notice, s.percent(), l.colour());
                notice.addView(Hud.button(a, 0, "Cancel", Hud.DIM, false, v -> { asked = false; LanguageJobs.cancel(l.id()); }), Hud.size(a, -1, 44, 0, 16, 0));
            }
            case NONE -> message(l.name() + " is not available here", s.text() == null || s.text().isEmpty() ? "It is not offered for " + Ubuntu.title(Ubuntu.root(a)) + ". Another machine may have it." : s.text());
            default -> {
                boolean failed = s.kind() == LanguageJobs.Kind.FAILED;
                message(failed ? l.name() + " could not be installed" : l.name() + " is not installed yet", failed ? s.text() : l.about());
                long mb = s.load() > 0 ? s.load() / 1_000_000 : l.size();
                android.widget.Button get = Hud.button(a, 0, failed ? "Try again" : "Get it" + (mb > 0 ? " (" + mb + " MB)" : ""), l.colour(), true, v -> { asked = true; LanguageJobs.get(a, l.id()); fill(); });
                if (android.graphics.Color.luminance(l.colour()) < 0.18f) get.setTextColor(0xFFFFFFFF);   // black cannot be read on a dark colour
                notice.addView(get, Hud.size(a, -1, 50, 0, 16, 0));
                notice.addView(Hud.button(a, 0, "More about " + l.name(), Hud.DIM, false, v -> StoreActivity.open(a, l.id())), Hud.size(a, -1, 44, 0, 8, 0));
            }
        }
    }

    /** News from an installation. */
    void installing() {
        if (waiting == null) return;
        ProgressBar p = notice == null ? null : notice.findViewWithTag("bar");
        Languages.Language l = Languages.of(waiting);
        LanguageJobs.State s = l == null ? null : LanguageJobs.state(l.id());
        fill();
        if (p == null && s != null && s.kind() == LanguageJobs.Kind.BUSY) a.panel(true);
    }

    // ---- The console of a web page ----

    private void console() {
        LinearLayout l = box();
        if (messages.isEmpty()) l.addView(Hud.text(a, "The page wrote nothing.", 13, Hud.DIM, 400));
        for (CodeWeb.Message m : messages) {
            File f = m.file() == null || page == null ? null : new File(a.root(page), m.file());
            TextView t = Hud.text(a, m.text() + (f == null ? "" : "\n" + f.getName() + ":" + m.line()), 13, m.bad() ? Hud.BAD : Hud.TEXT, 400);
            t.setPadding(0, Hud.dp(a, 6), 0, Hud.dp(a, 6));
            if (f != null && f.isFile() && Code.inside(a, f)) t.setOnClickListener(v -> a.go(new CodeRun.Place(f, Math.max(0, m.line() - 1), -1, m.text())));
            else t.setTextIsSelectable(true);
            l.addView(t);
        }
    }

    // ---- Its menu ----

    private void menu() {
        CodeRun r = run();
        Sheet s = new Sheet(a, name.getText().toString(), "", Hud.ACCENT);
        if (show == Show.WEB && waiting == null) {
            s.item(R.drawable.ic_update, "Load again", () -> { messages.clear(); if (web != null) web.reload(); header(); });
            s.item(R.drawable.ic_code_brackets, "Console", console, () -> { console = !console; fill(); });
            s.item(R.drawable.ic_close, "Close the preview", () -> { closeWeb(); if (empty()) a.panel(false); else fill(); });
        }
        if (r != null && r.session != null) {
            s.item(R.drawable.ic_paste, "Copy all", () -> { String t = r.text().stripTrailing(); if (t.length() > 300_000) t = t.substring(t.length() - 300_000); a.getSystemService(android.content.ClipboardManager.class).setPrimaryClip(android.content.ClipData.newPlainText("Output", t)); a.say("The output is copied.", null, null); });
            s.item(R.drawable.ic_trash, "Clear", () -> { r.clear(); term.onScreenUpdated(); });
            if (r.running()) s.item(R.drawable.ic_keyboard, "Type an answer", this::type).item(R.drawable.ic_power, "Stop it at once", () -> r.stop(true));
        }
        if (r != null && r.file != null) s.item(R.drawable.ic_tune, "Run options", () -> a.options(r.file));
        s.item(R.drawable.ic_terminal, "Open a terminal", () -> a.prompt(null, a.current() == null ? null : a.current().getParentFile()));
        s.show();
    }

    // ---- The terminal ----

    void type() {
        if (term == null) return;
        term.requestFocus();
        term.post(() -> a.getSystemService(InputMethodManager.class).showSoftInput(term, 0));
    }

    void key(int code) { if (term != null && term.mEmulator != null) { term.setTopRow(0); term.handleKeyCode(code, 0); } }

    void sign(String s) { if (term != null && term.mEmulator != null) term.inputCodePoint(s.codePointAt(0), readControlKey(), false); }

    @Override public void onSingleTapUp(MotionEvent e) {
        CodeRun r = run();
        if (r == null || term == null || term.mEmulator == null) return;
        // A line that names a place in the code leads there.
        int row = term.getColumnAndRow(e, true)[1], from = row, to = row;
        var screen = term.mEmulator.getScreen();
        int top = -screen.getActiveTranscriptRows(), last = term.mEmulator.mRows - 1;
        if (row >= top && row <= last && r.file != null) {
            while (from > top && screen.getLineWrap(from - 1)) from--;
            while (to < last && screen.getLineWrap(to)) to++;
            List<CodeRun.Place> l = r.places(a, screen.getSelectedText(0, from, term.mEmulator.mColumns, to), false);
            if (!l.isEmpty()) { a.go(l.get(0)); return; }
        }
        if (r.running()) type();
    }

    @Override public float onScale(float scale) {
        if (scale > 0.9f && scale < 1.1f) return scale;
        fontPx = Math.max(Hud.dp(a, 7), Math.min(Hud.dp(a, 30), fontPx + (scale > 1 ? Hud.dp(a, 1) : -Hud.dp(a, 1))));
        Code.prefs(a).edit().putInt("output", fontPx).apply();
        term.setTextSize(fontPx);
        return 1;
    }

    @Override public boolean onKeyDown(int code, KeyEvent e, TerminalSession s) {
        if (e.isCtrlPressed() && code == KeyEvent.KEYCODE_ENTER && s != null) return a.shortcut(code, e);
        return s == null || !s.isRunning() && code != KeyEvent.KEYCODE_BACK;   // after the end there is nobody left who reads
    }
    @Override public boolean onCodePoint(int cp, boolean ctrlDown, TerminalSession s) { return s == null || !s.isRunning(); }
    @Override public boolean readControlKey() { boolean v = ctrl; if (v) { ctrl = false; a.keys(); } return v; }
    @Override public boolean readAltKey() { return false; }
    @Override public boolean readShiftKey() { return false; }
    @Override public boolean readFnKey() { return false; }
    @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
    @Override public boolean shouldEnforceCharBasedInput() { return true; }
    @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
    @Override public boolean isTerminalViewSelected() { return true; }
    @Override public void copyModeChanged(boolean on) { }
    @Override public boolean onKeyUp(int code, KeyEvent e) { return false; }
    @Override public boolean onLongPress(MotionEvent e) { return false; }
    @Override public void onEmulatorSet() { }
    @Override public void logError(String t, String m) { Log.e(t, m); }
    @Override public void logWarn(String t, String m) { Log.w(t, m); }
    @Override public void logInfo(String t, String m) { }
    @Override public void logDebug(String t, String m) { }
    @Override public void logVerbose(String t, String m) { }
    @Override public void logStackTraceWithMessage(String t, String m, Exception e) { Log.e(t, m, e); }
    @Override public void logStackTrace(String t, Exception e) { Log.e(t, "error", e); }
}
