package dev.pocketvm.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity implements TerminalViewClient, Installer.Listener {
    private static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT, WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;
    /** The terminal's sixteen colours: clear on black, and close to the rest of the app. */
    private static final int[] PALETTE = {0xFF1C2A2F, 0xFFFF5D73, 0xFF2CF6B3, 0xFFFFB454, 0xFF4C8DFF, 0xFFC792EA, 0xFF35C6FF, 0xFFD5E2E4, 0xFF5B6E75, 0xFFFF8A98, 0xFF7DFFD0, 0xFFFFD08A, 0xFF82AEFF, 0xFFDDB6F2, 0xFF7FDBFF, 0xFFFFFFFF};
    /** What is being installed, for the progress screen. */
    private static NewMachine.Choice making;

    private LinearLayout page, tabs, log;
    private TerminalView term;
    private TextView ctrlKey, altKey, percent, stage;
    private ImageView keysKey;
    private Keyboard keyboard;
    private ProgressBar bar;
    private NewMachine newMachine;
    private Home home;
    private ScreenCare care;
    private Runnable goBack;
    private Object backCall;
    private boolean ctrl, alt;
    private int fontPx, tint = Hud.ACCENT;

    @Override protected void attachBaseContext(android.content.Context base) { super.attachBaseContext(base); Hud.prepare(this, base); }

    @Override protected void onCreate(Bundle b) {
        setTheme(Hud.theme.style());
        super.onCreate(b);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);   // the volume keys, also while Linux is silent
        page = Hud.column(this);
        page.setBackgroundColor(Hud.INK);
        page.setOnApplyWindowInsetsListener((v, in) -> {
            Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            if (keyboard != null) keyboard.insets(in);
            return WindowInsets.CONSUMED;
        });
        setContentView(page);
        care = new ScreenCare(this, page);
        fontPx = Ubuntu.prefs(this).getInt("font", dp(14));
        System.arraycopy(PALETTE, 0, TerminalColors.COLOR_SCHEME.mDefaultColors, 0, PALETTE.length);
        TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_FOREGROUND] = Hud.TEXT;
        VmService.ui = this;
        Installer.listener = this;
        if (Installer.running || !Ubuntu.installed(this)) showSetup(null);
        else if (VmService.setup != null || waiting() || getIntent().hasExtra("terminal")) showTerminal();
        else showHome();
        TerminalSession ended = VmService.setup;
        if (ended != null && !ended.isRunning() && ended.getPid() == -1) page.post(() -> { if (VmService.setup == ended) onFinished(ended); });   // it finished while no screen was there
        if (looking) { looking = false; page.post(this::showAppearance); }
        String wish = getIntent().getStringExtra("wish");
        getIntent().removeExtra("wish");
        if (wish != null && b == null) page.post(() -> Firewall.after(() -> {
            if (wish.equals("desktop")) openDesktop();
            else for (File m : Ubuntu.machines(this)) if (m.getName().equals(wish)) switchTo(m);
        }));
    }

    /** Whether a new machine still has to update itself and add what was chosen for it. */
    private boolean waiting() { String todo = Machine.of(this, Ubuntu.root(this)).setup(); return !todo.isEmpty() && !todo.startsWith(Machine.LATER); }

    @Override protected void onDestroy() {
        if (VmService.ui == this) VmService.ui = null;
        if (Installer.listener == this) Installer.listener = null;
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        VmService.front = this;
        Firewall.wake(this);
        if (home != null && NewMachine.used(this) > 0) Firewall.offer(this, () -> { });
        if (asking) { asking = false; showHardware(); }
        if (newMachine != null) newMachine.refresh();
        if (home != null) home.refresh();
        if (care != null) care.resume();
        if (Engine.now != null) Engine.now.clock();
    }

    @Override protected void onPause() {
        if (VmService.front == this) VmService.front = null;
        Firewall.idle();
        if (care != null) care.pause();
        super.onPause();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent e) { return care.touch() || super.dispatchTouchEvent(e); }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        care.touch();
        return super.dispatchKeyEvent(e);
    }

    // ---- Going from screen to screen ----

    /** Empties the page. Every screen starts with this. */
    private void clear(Runnable back) {
        if (keyboard != null && keyboard.on) keyboard.toggle();
        page.removeAllViews();
        term = null;
        keyboard = null;
        bar = null;
        log = null;
        newMachine = null;
        home = null;
        goBack = back;
        // Android 13 and newer ask beforehand whether an app wants the back gesture; without this it closes the app.
        if (Build.VERSION.SDK_INT < 33 || (back != null) == (backCall != null)) return;
        if (back != null) {
            OnBackInvokedCallback c = () -> { if (goBack != null) goBack.run(); };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, c);
            backCall = c;
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCall);
            backCall = null;
        }
    }

    @SuppressWarnings("deprecation") @Override public void onBackPressed() { if (goBack != null) goBack.run(); else super.onBackPressed(); }

    void showHome() {
        clear(null);
        home = new Home(this);
        page.addView(home, new LinearLayout.LayoutParams(MATCH, 0, 1));
    }

    /** Makes a machine the current one. Only one runs at a time, so another running one closes first, after a question. */
    void use(File machine, Runnable then) {
        if (machine.equals(Ubuntu.root(this))) { then.run(); return; }
        if (VmService.SESSIONS.isEmpty()) { Ubuntu.use(this, machine); then.run(); return; }
        String now = Ubuntu.title(Ubuntu.root(this));
        new AlertDialog.Builder(this).setTitle("Turn off " + now + "?").setMessage("One machine runs at a time. " + now + " closes, with every program open in it." + lost() + (Guard.installing() ? "\n\nIt is still installing programs. That stops halfway; the next apt command repairs it." : ""))
                .setNegativeButton("Cancel", null).setPositiveButton("Turn off", (d, w) -> off(() -> { Ubuntu.use(this, machine); then.run(); })).show();
    }

    /** What to add to a question before a machine is turned off. */
    static String lost() { return Engine.testing() ? "\n\n" + "This is a safe test. Everything in it is deleted, also files you saved in it." : ""; }

    /** Closes all that runs, then goes on. A machine with its own kernel takes a few seconds to shut down, and this shows it. */
    private void off(Runnable then) {
        Engine e = Engine.now;
        LinearLayout wait = e == null ? null : showWait("Turning off", Ubuntu.title(e.root), Hud.ACCENT);
        if (e != null) wait.addView(Hud.button(this, R.drawable.ic_power, "Do not wait", Hud.DIM, false, v -> e.cut()), Hud.size(this, -1, 50, 0, 28, 0));
        VmService.closeAll(this, () -> {
            then.run();
            if (wait != null && wait.isAttachedToWindow()) showHome();   // what came next has a screen of its own, such as the desktop, or only asks something
        });
    }

    /** From the desktop's menu, where the question was already asked. */
    void switchTo(File machine) {
        off(() -> {
            Ubuntu.use(this, machine);
            showHome();
            if (Ubuntu.desktopInstalled(this)) openDesktop(); else showTerminal();
        });
    }

    /** Does something that ends running programs, but asks first while one of them is installing. */
    private void unlessInstalling(Runnable then) {
        if (!Guard.installing()) { then.run(); return; }
        new AlertDialog.Builder(this).setTitle("Still installing").setMessage("Programs are being installed in this machine. Closing it now stops that halfway. The next apt command would then repair it first.")
                .setPositiveButton("Keep it running", null).setNegativeButton("Close anyway", (d, w) -> then.run()).show();
    }

    void turnOff() {
        String now = Ubuntu.title(Ubuntu.root(this));
        if (Guard.installing()) { unlessInstalling(() -> off(this::showHome)); return; }
        new AlertDialog.Builder(this).setTitle("Turn off " + now + "?").setMessage(Engine.testing() ? lost().trim() : "Programs open in it close. Save your work first.")
                .setNegativeButton("Cancel", null).setPositiveButton("Turn off", (d, w) -> off(this::showHome)).show();
    }

    void newMachine() {
        if (!NewMachine.room(this)) noRoom("Keep more systems, or erase one you no longer need. Erasing is in the menu of its card.");
        else showSetup(null);
    }

    // ---- Making a machine ----

    /** Shows the progress of a running installation, or else the screen for making a new machine. */
    private void showSetup(String error) {
        if (!Installer.running) {
            clear(Ubuntu.installed(this) ? this::showHome : null);
            newMachine = new NewMachine(this, error);
            page.addView(newMachine, new LinearLayout.LayoutParams(MATCH, 0, 1));
            return;
        }
        int colour = making == null ? Hud.ACCENT : Hud.ACCENT;
        LinearLayout box = showWait("Installing", making == null ? "New machine" : making.name(), colour);
        percent = Hud.text(this, "", 72, Hud.TEXT, 800);
        percent.setLetterSpacing(-0.06f);
        box.addView(percent, Hud.size(this, -2, -2, 0, 20, 0));
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setProgressDrawable(new Hud.Bar(this, colour, 6, true));
        box.addView(bar, Hud.size(this, -1, 14, 0, 6, 0));
        log = Hud.column(this);
        box.addView(log, Hud.size(this, -1, 150, 0, 24, 0));
        stage = null;
        box.addView(Hud.button(this, 0, "Cancel", Hud.DIM, false, v -> Installer.cancelled = true), Hud.size(this, -1, 50, 0, 10, 0));
        onProgress();
    }

    private LinearLayout showWait(String what, String name, int colour) {
        clear(null);
        LinearLayout box = Hud.column(this);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(24), dp(24), dp(24), dp(24));
        page.addView(box, new LinearLayout.LayoutParams(MATCH, 0, 1));
        if (colour != Hud.BAD) box.addView(new Hud.Mark(this, name.equals("Volt")), Hud.size(this, 88, 88, 0, 0, 0));
        box.addView(Hud.text(this, what, 15, colour, 700), Hud.size(this, -1, -2, 0, 12, 0));
        box.addView(Hud.text(this, name, 28, Hud.TEXT, 800));
        return box;
    }

    @Override public void onProgress() {
        if (bar == null) return;
        int p = Installer.percent;
        percent.setText(p < 0 ? "--%" : p + "%");
        bar.setProgress(Math.max(0, p));
        if (stage != null && stage.getTag().equals(Installer.stage)) return;
        if (stage != null) { stage.setTextColor(Hud.DIM); stage.setText("ok  " + stage.getTag()); }
        stage = Hud.text(this, " >  " + Installer.stage, 14, Hud.TEXT, 400);
        stage.setTag(Installer.stage);
        log.addView(stage, Hud.size(this, -1, -2, 0, 4, 0));
        if (log.getChildCount() > 6) log.removeViewAt(0);
    }

    @Override public void onDone(String error) {
        if (error == null) showTerminal();
        else if (Installer.cancelled) { if (Ubuntu.installed(this)) showHome(); else showSetup(null); }
        else showSetup(error);
    }

    /** Starts making a machine with the chosen system and resources. The rest of its setup runs once it can start. */
    void create(NewMachine.Choice what, Machine with, boolean phone) {
        if (Installer.running) return;
        String folder = what.folder();
        for (int n = 2; new File(getFilesDir(), folder).exists(); n++) folder = what.folder() + "_" + n;
        with.save(this, folder);
        Ubuntu.phone(this, folder, phone);
        making = what;
        Installer.start(this, folder, what.source());
        showSetup(null);
    }

    private void noRoom(String what) {
        int now = NewMachine.limit(this);
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle("All " + now + " places are in use").setMessage(what).setNegativeButton("Close", null);
        if (now < NewMachine.MOST) b.setPositiveButton("Keep more", (d, w) -> showLimit());
        b.show();
    }

    /** How many systems may be kept. Only storage is at stake, as one runs at a time. */
    void showLimit() {
        int now = NewMachine.limit(this), used = NewMachine.used(this);
        Sheet s = new Sheet(this, "Systems to keep", used + " in use", Hud.ACCENT);
        for (int i = NewMachine.FEWEST; i <= NewMachine.MOST; i++) {
            int n = i;
            s.item(R.drawable.ic_box, n + " systems", n == now, () -> {
                if (n <= now) { limit(n); return; }
                int free = Machine.freeGb(this), more = Math.max(0, n - used), need = more * 5;
                new AlertDialog.Builder(this).setTitle(need > free ? "This phone may run out of storage" : "Keep up to " + n + " systems?")
                        .setMessage("A system with a desktop takes about 2 to 5 GB, and more with many tools. " + more + " more could need about " + need + " GB. This phone has " + free + " GB free."
                                + (need > free ? "\n\nA full phone gets slow, and apps can lose data. Choose fewer, or install only small systems." : "") + "\n\nOnly one system runs at a time, so this does not use more memory or battery.")
                        .setNegativeButton("Cancel", null).setPositiveButton(need > free ? "Allow it anyway" : "Allow", (d, w) -> limit(n)).show();
            });
        }
        s.show();
    }

    private void limit(int n) {
        Ubuntu.prefs(this).edit().putInt("systems", n).apply();
        int used = NewMachine.used(this);
        Toast.makeText(this, used > n ? "Your " + used + " systems stay. New ones have to wait until fewer than " + n + " are left." : "Up to " + n + " systems can be kept.", Toast.LENGTH_LONG).show();
        if (home != null) home.refresh();
        else if (page.getChildAt(page.getChildCount() - 1) instanceof Explore) explore();
    }

    void showAppearance() {
        int size = Ubuntu.prefs(this).getInt("text_size", 100);
        Sheet s = new Sheet(this, "Appearance", "Text " + size + " %", Hud.ACCENT).heading("Theme");
        for (Hud.Theme t : Hud.THEMES) s.theme(t, t == Hud.theme, () -> look("theme", t.key()));
        s.heading("Text size");
        for (int n : Hud.SIZES) s.item(R.drawable.ic_size, n == 100 ? "Normal" : n + " %", n == size, () -> look("text_size", n));
        s.show();
    }

    private static boolean looking;

    /** Draws everything again in the new look, and opens the panel again, so that the next one can be tried at once. */
    private void look(String key, Object value) {
        SharedPreferences.Editor e = Ubuntu.prefs(this).edit();
        if (value instanceof Integer n) e.putInt(key, n); else e.putString(key, (String) value);
        e.commit();
        looking = true;
        recreate();
    }

    void explore() {
        clear(this::showHome);
        page.addView(new Explore(this), new LinearLayout.LayoutParams(MATCH, 0, 1));
    }

    /** Prepares a system chosen on the Explore page. */
    void install(NewMachine.Choice c) {
        if (c.source() != Engine.VOLT && NewMachine.full(this)) {
            noRoom("To get " + c.name() + ", keep more systems or erase one. Erasing is in the menu of its card.");
            return;
        }
        newMachine();
        if (newMachine != null) newMachine.pick(c);
    }

    void askForStorage() {
        startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", getPackageName(), null)));
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) { Bridge.answered(request); if (newMachine != null) newMachine.refresh(); }

    /** The longer lists of systems. What is chosen goes back to the new machine screen. */
    static List<NewMachine.Choice> ubuntus(android.content.Context c) throws java.io.IOException {
        List<NewMachine.Choice> l = new ArrayList<>();
        for (String v : Installer.versions(c)) {
            boolean lts = v.endsWith(".04") && Integer.parseInt(v.substring(0, 2)) % 2 == 0;
            l.add(new NewMachine.Choice("Ubuntu " + v + (lts ? " LTS" : ""), lts ? "Stable." : "In between the stable versions.", "ubuntu-" + v, Installer.download(v), v.compareTo("20.04") >= 0, false));
        }
        return l;
    }

    static List<NewMachine.Choice> others(android.content.Context c) throws Exception {
        List<NewMachine.Choice> l = new ArrayList<>();
        for (Installer.Image m : Installer.systems(c))
            l.add(new NewMachine.Choice(m.name(), "Downloads " + m.size() / 1_000_000 + " MB.", m.folder(), Installer.download(m), m.desktop(), m.name().startsWith("Kali")));
        return l;
    }

    void chooseVersion(NewMachine to) {
        new AlertDialog.Builder(this).setTitle("Choose a system").setItems(new String[]{"Ubuntu, any version", "Kali, Debian, Fedora and others", "From a file (.iso, .squashfs, .tar.gz, .tar.xz)"}, (d, i) -> {
            if (i == 2) { pickFile(); return; }
            AlertDialog wait = new AlertDialog.Builder(this).setMessage("Getting the list\u2026").setNegativeButton("Cancel", null).show();
            new Thread(() -> {
                List<NewMachine.Choice> l = new ArrayList<>();
                try {
                    l.addAll(i == 0 ? ubuntus(this) : others(this));
                } catch (Exception e) { Log.w("KernelNest", "list", e); }
                runOnUiThread(() -> {
                    if (isFinishing() || !wait.isShowing()) return;
                    wait.dismiss();
                    if (l.isEmpty()) { tell("The list could not be loaded", "Check the internet connection and try again."); return; }
                    String[] names = new String[l.size()];
                    for (int n = 0; n < names.length; n++) names[n] = l.get(n).name() + (l.get(n).desktop() ? "" : " (terminal only)");
                    new AlertDialog.Builder(this).setTitle(i == 0 ? "Ubuntu" : "Other systems").setNegativeButton("Cancel", null)
                            .setItems(names, (x, n) -> { if (newMachine == to) to.pick(l.get(n)); }).show();
                });
            }, "system-list").start();
        }).setNegativeButton("Cancel", null).show();
    }

    void editResources(File machine) {
        Machine now = Machine.of(this, machine);
        boolean on = machine.equals(Ubuntu.root(this)) && !VmService.SESSIONS.isEmpty();
        int[] v = {now.cores(), now.ramMb(), now.diskGb()};
        LinearLayout box = Hud.column(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        NewMachine.sliders(this, box, now, Engine.volt(machine), Hud.ACCENT, n -> v[0] = n, n -> v[1] = n, n -> v[2] = n);
        new AlertDialog.Builder(this).setTitle("Resources of " + Ubuntu.title(machine)).setMessage(on && Engine.testing() ? lost().trim() : null).setView(box).setNegativeButton("Cancel", null).setPositiveButton(on ? "Save and turn off" : "Save", (d, w) -> {
            new Machine(v[0], v[1], v[2], now.setup()).save(this, machine.getName());
            if (on) off(this::showHome); else showHome();
        }).show();
    }

    /** Chooses between the phone interface and the PC-style desktop. */
    /** Opens the current machine's desktop, PC-style or made for a phone. */
    void openDesktop(boolean phone) {
        if (phone == Ubuntu.phone(this)) { openDesktop(); return; }
        Runnable open = () -> { Ubuntu.phone(this, Ubuntu.root(this).getName(), phone); openDesktop(); };
        if (VmService.desktop == null) { open.run(); return; }
        new AlertDialog.Builder(this).setTitle(phone ? "Switch to the phone layout?" : "Switch to the PC-style desktop?").setMessage("The desktop starts again for that. Programs open on it close.")
                .setNegativeButton("Cancel", null).setPositiveButton("Switch", (d, w) -> { VmService.close(this, VmService.desktop); open.run(); }).show();
    }

    private void tell(String title, String text) { new AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("OK", null).show(); }

    void pickFile() {
        try { startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download")), 2); }
        catch (android.content.ActivityNotFoundException e) { Toast.makeText(this, "This phone has no file picker.", Toast.LENGTH_LONG).show(); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        Capture.answered(request);
        if (request != 2 || result != RESULT_OK || data == null || data.getData() == null) return;
        int n = 1;
        while (new File(getFilesDir(), "os-file-" + n).exists()) n++;
        if (newMachine != null) newMachine.pick(new NewMachine.Choice("Image file", fileName(data.getData()), "os-file-" + n, Installer.file(data.getData()), true, false));
    }

    private String fileName(Uri uri) {
        try (android.database.Cursor q = getContentResolver().query(uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (q != null && q.moveToFirst()) return q.getString(0);
        } catch (RuntimeException e) { Log.w("KernelNest", e); }
        return "Chosen file";
    }

    // ---- Terminal screen ----

    void showTerminal() {
        clear(this::showHome);
        tint = Hud.ACCENT;
        TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_CURSOR] = tint;

        LinearLayout top = new LinearLayout(this);
        top.setBaselineAligned(false);
        LinearLayout.LayoutParams square = new LinearLayout.LayoutParams(dp(44), dp(48));
        top.addView(Hud.iconButton(this, R.drawable.ic_home, "All machines", v -> showHome()), square);
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setHorizontalFadingEdgeEnabled(true);
        tabs = new LinearLayout(this);
        scroll.addView(tabs);
        top.addView(scroll, new LinearLayout.LayoutParams(0, dp(48), 1));
        keysKey = Hud.iconButton(this, R.drawable.ic_keyboard, "Keyboard", v -> keyboard.toggle());
        top.addView(keysKey, square);
        if (Ubuntu.canHaveDesktop(Ubuntu.root(this)) && Engine.now == null) top.addView(Hud.iconButton(this, R.drawable.ic_desktop, "Open desktop", v -> openDesktop()), square);
        top.addView(Hud.iconButton(this, R.drawable.ic_plus, "New session", v -> newSession()), square);
        top.addView(Hud.iconButton(this, R.drawable.ic_menu, "Menu", v -> showMenu()), square);
        page.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));
        View rule = new View(this);
        rule.setBackgroundColor(Hud.LINE);
        page.addView(rule, new LinearLayout.LayoutParams(MATCH, dp(1)));

        term = new TerminalView(this, null);
        term.setTerminalViewClient(this);
        term.setTextSize(fontPx);
        term.setTypeface(Hud.mono(this, 400));
        term.setFocusable(true);
        term.setFocusableInTouchMode(true);
        term.setKeepScreenOn(false);
        term.setPadding(dp(6), dp(4), dp(6), 0);
        term.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> sized());
        keyboard = new Keyboard(this, term, () -> keysKey.setImageTintList(ColorStateList.valueOf(keyboard.on ? tint : Hud.TEXT)));
        page.addView(term, new LinearLayout.LayoutParams(MATCH, 0, 1));

        ctrlKey = key("CTRL", "Control", v -> { ctrl = !ctrl; paintModifiers(); });
        altKey = key("ALT", "Alt", v -> { alt = !alt; paintModifiers(); });
        page.addView(row(send("ESC", KeyEvent.KEYCODE_ESCAPE), type("/"), type("|"), type("-"), send("HOME", KeyEvent.KEYCODE_MOVE_HOME),
                send("\u2191", KeyEvent.KEYCODE_DPAD_UP), send("END", KeyEvent.KEYCODE_MOVE_END)));
        page.addView(row(send("TAB", KeyEvent.KEYCODE_TAB), ctrlKey, altKey, type("~"), send("\u2190", KeyEvent.KEYCODE_DPAD_LEFT),
                send("\u2193", KeyEvent.KEYCODE_DPAD_DOWN), send("\u2192", KeyEvent.KEYCODE_DPAD_RIGHT)));

        TerminalSession last = null;
        for (TerminalSession s : VmService.SESSIONS) if (s != VmService.desktop && s != VmService.services && !CodeRun.owns(s) && !LanguageJobs.owns(s)) last = s;
        if (waiting() && VmService.setup == null) runSetup(Machine.of(this, Ubuntu.root(this)).setup());
        else if (last == null) newSession();
        else attach(last);
        if (term != null) term.requestFocus();
    }

    /** A machine with its own kernel has to be told how big its terminal is. */
    private void sized() { if (Engine.now != null) Engine.now.size(); }

    void showTerminalAndSetup(String parts) { showTerminal(); runSetup(parts); }

    /** Updates the machine and adds what was chosen when it was made, or only updates it. */
    private void runSetup(String parts) {
        if (VmService.setup != null) { attach(VmService.setup); return; }
        List<String> command = new ArrayList<>(List.of("/bin/sh", "/usr/local/bin/vm-setup"));
        for (String p : parts.split(" ")) if (!p.equals("update") && !p.equals(Machine.LATER.trim())) command.add(p);
        try {
            VmService.setup = VmService.open(this, "Setup", command.toArray(new String[0]));
            VmService.setup.updateSize(80, 24);   // it starts once it has a size, which the screen only gives when it shows
            attach(VmService.setup);
        } catch (Exception e) {
            Log.e("KernelNest", "setup", e);
            tell("The setup could not start", String.valueOf(e.getMessage()));
        }
    }

    private void newSession() {
        if (Engine.now != null) {
            TerminalSession s = Engine.now.open();
            if (s != null) attach(s);
            else tell("No more terminals", Engine.volt(Ubuntu.root(this)) ? "Volt has this one terminal." : Engine.now.ready ? "A machine with its own kernel has " + Engine.TERMINALS + " terminals at most." : "The machine is still starting. Try again in a moment.");
            return;
        }
        if (Engine.volt(Ubuntu.root(this))) { startEngine(false); return; }
        try { attach(VmService.open(this, null)); } catch (Exception e) {
            Log.e("KernelNest", "cannot start", e);
            Toast.makeText(this, "It could not start: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ---- Machines with their own kernel ----

    /** Whether the next start brings up all of the system's services. Kept while the kernel is being downloaded. */
    private static boolean services;

    /** Explains the other way to run a machine, gets it a kernel if it has none yet, and starts it. */
    void ownKernel(File machine) {
        String name = Ubuntu.title(machine);
        boolean ready = Engine.hasKernel(machine);
        android.widget.Switch all = new android.widget.Switch(this);
        Hud.style(all, Hud.ACCENT);
        all.setText(NewMachine.twoLines("Start all services", "Runs systemd, as on a PC. It then takes about a minute more until everything is up."));
        all.setTextColor(Hud.TEXT);
        LinearLayout box = Hud.column(this);
        box.setPadding(dp(24), dp(14), dp(24), 0);
        box.addView(all);
        new AlertDialog.Builder(this).setTitle("Start with its own kernel").setMessage(name + " then runs in a complete virtual computer with its own Linux kernel. It gets its own network card, raw packets, system services and Linux's drivers, for example for a USB Wi-Fi adapter.\n\nIt is several times slower and has no desktop. The files are the same ones."
                + (ready ? "" : "\n\nThe kernel has to be downloaded first, about 120 MB. Use Wi-Fi.")).setView(box)
                .setNegativeButton("Cancel", null).setPositiveButton(ready ? "Start" : "Download and start", (d, w) -> use(machine, () -> {
                    services = all.isChecked();
                    if (ready) restart(() -> startEngine(services)); else getKernel();
                })).show();
    }

    /** A machine runs in one way at a time, because two kernels must not change the same files. */
    private void restart(Runnable then) {
        if (VmService.SESSIONS.isEmpty()) { then.run(); return; }
        new AlertDialog.Builder(this).setTitle("Turn it off first?").setMessage(Ubuntu.title(Ubuntu.root(this)) + " is running now. To start it the other way it has to be turned off, and programs open in it close." + lost() + (Guard.installing() ? "\n\nIt is still installing programs. That stops halfway; the next apt command repairs it." : ""))
                .setNegativeButton("Cancel", null).setPositiveButton("Turn off and start", (d, w) -> off(then)).show();
    }

    private void getKernel() {
        try { if (VmService.kernel == null) VmService.kernel = VmService.open(this, "Kernel", "/bin/sh", "/usr/local/bin/vm-kernel", "install"); showTerminal(); attach(VmService.kernel); }
        catch (Exception e) { tell("The download could not start", String.valueOf(e.getMessage())); }
    }

    /** Starts the current machine in the real virtual machine. The first time that takes a little longer, because the engine is unpacked. */
    void startEngine(boolean full) { startEngine(full, Engine.Test.NO, null); }

    /** command: what to type for the user once the shell is there, or null. */
    private void startEngine(boolean full, Engine.Test test, String command) {
        if (Engine.now != null) { VmService.hold = false; showTerminal(); return; }
        File machine = Ubuntu.root(this);
        int colour = Hud.ACCENT;
        LinearLayout box = showWait(test == Engine.Test.NO ? "Starting" : "Starting a safe test", Ubuntu.title(machine), colour);
        ProgressBar p = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        p.setProgressDrawable(new Hud.Bar(this, colour, 6, true));
        p.setVisibility(View.INVISIBLE);
        TextView t = Hud.text(this, "", 14, Hud.DIM, 400);
        box.addView(p, Hud.size(this, -1, 14, 0, 20, 0));
        box.addView(t, Hud.size(this, -1, -2, 0, 12, 0));
        new Thread(() -> {
            Engine e = null;
            String error = null;
            try { e = Engine.prepare(this, machine, full, test, n -> runOnUiThread(() -> { p.setVisibility(View.VISIBLE); p.setProgress(n); t.setText("Unpacking the virtual machine. This happens only once."); })); }
            catch (Exception x) { Log.e("KernelNest", "engine", x); error = String.valueOf(x.getMessage()); }
            Engine made = e;
            String why = error;
            runOnUiThread(() -> {
                try {
                    if (isDestroyed() || !box.isAttachedToWindow() || Engine.now != null) return;   // the user has gone elsewhere meanwhile
                    if (made == null) { showHome(); tell("It could not start", why); return; }
                    made.first = command;
                    made.start();
                    showTerminal();
                } catch (IllegalStateException x) {   // Android does not allow it from the background
                    Log.e("KernelNest", "engine", x);
                    Engine.now = null;
                    if (made != null && made.session != null) { made.session.finishIfRunning(); VmService.SESSIONS.remove(made.session); }
                    showHome();
                    tell("It could not start", "Android did not allow it in the background. Start it again.");
                } finally {
                    VmService.hold = false;
                    VmService.idle(getApplicationContext());
                }
            });
        }, "engine-start").start();
    }

    /** It has ended by itself. After a clean end there is nothing left to see; otherwise its last words stay on the screen. */
    void engineOff(Engine e) {
        if (e.over && e.failure == null) { VmService.close(this, e.session); showHome(); return; }
        showSessions();
        if (home != null) home.refresh();
        tell("The machine stopped", e.failure != null ? e.failure : e.session.getExitStatus() == -9 ? "Android ended it, because the phone was short of memory or had too many programs open. Close other apps, or give the machine less memory under Resources." : e.ready ? "Its own kernel ended without shutting down. The terminal shows what it said last." : "It ended before it was ready. The terminal shows what it said last.");
    }

    /** What is plugged into the phone, to be handed to the running machine and taken back. */
    private void showUsb() {
        Engine e = Engine.now;
        if (e == null) return;
        java.util.Collection<UsbDevice> all = getSystemService(UsbManager.class).getDeviceList().values();
        if (all.isEmpty()) { tell("Nothing is plugged in", "Connect a USB device to the phone, for example a Wi-Fi adapter. Most phones need a small OTG adapter for that."); return; }
        Sheet s = new Sheet(this, "USB devices", "Used by " + Ubuntu.title(e.root), tint);
        for (UsbDevice d : all) s.toggle(R.drawable.ic_usb, usbName(d), String.format("%04x:%04x", d.getVendorId(), d.getProductId()) + (d.getManufacturerName() == null ? "" : ", " + d.getManufacturerName()), e.has(d), on -> { giveUsb(e, d, on); return true; });
        s.show();
    }

    private static String usbName(UsbDevice d) { return d.getProductName() == null || d.getProductName().isBlank() ? "USB device" : d.getProductName().trim(); }

    private void giveUsb(Engine e, UsbDevice d, boolean on) {
        new Thread(() -> {
            String error = null;
            try { if (on) e.attach(d); else e.detach(d.getDeviceName()); } catch (Exception x) { Log.w("Engine", "usb", x); error = String.valueOf(x.getMessage()); }
            String why = error;
            runOnUiThread(() -> { if (isDestroyed()) return; if (why != null) tell("The device could not be handed over", why); else if (on) Toast.makeText(this, usbName(d) + " now belongs to " + Ubuntu.title(e.root) + ".", Toast.LENGTH_LONG).show(); });
        }, "engine-usb").start();
    }

    /** Something was plugged in while a machine with its own kernel runs. */
    void offerUsb(UsbDevice d) {
        Engine e = Engine.now;
        if (e == null || VmService.front != this || e.has(d)) return;
        new AlertDialog.Builder(this).setTitle(usbName(d)).setMessage("Hand this USB device to " + Ubuntu.title(e.root) + "? Its own kernel then drives it. The phone cannot use it until you take it back.")
                .setNegativeButton("Not now", null).setPositiveButton("Hand over", (x, w) -> giveUsb(e, d, true)).show();
    }

    /** Which ports of the phone lead into the machine. */
    private void editPorts() {
        Engine e = Engine.now;
        if (e == null) return;
        String key = e.root.getName() + "." + Engine.PORTS;
        android.widget.EditText t = new android.widget.EditText(this);
        t.setSingleLine();
        t.setHint("2222:22 8080:80");
        t.setText(Ubuntu.prefs(this).getString(key, ""));
        getWindow().getDecorView().post(t::requestFocus);
        Runnable hide = () -> getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(t.getWindowToken(), 0);
        new AlertDialog.Builder(this).setCancelable(false).setTitle("Open ports").setMessage("Lets other devices on your network, and apps on this phone, reach servers in the machine. Write phone port:machine port, with spaces between them. 2222:22 is for SSH, 8080:80 for a web server. Leave it empty for none.").setView(t)
                .setNegativeButton("Cancel", (d, w) -> hide.run()).setPositiveButton("Save", (d, w) -> {
                    hide.run();
                    String v = t.getText().toString().trim().replaceAll("[\\s,]+", " ");
                    for (String o : v.split(" ")) if (!v.isEmpty() && !(o.matches("[0-9]{4,5}:[0-9]{1,5}") && Integer.parseInt(o.split(":")[0]) >= 1024 && Integer.parseInt(o.split(":")[0]) < 65536 && Integer.parseInt(o.split(":")[1]) < 65536)) { tell("That does not work", "Write it like 2222:22. The phone port has to be from 1024 to 65535, because Android keeps the lower ones."); return; }
                    Ubuntu.prefs(this).edit().putString(key, v).apply();
                    new Thread(() -> { String wrong = e.ports(); if (wrong != null) runOnUiThread(() -> { if (!isDestroyed()) tell("A port could not be opened", wrong); }); }, "engine-ports").start();
                }).show();
    }

    void openDesktop() {
        if (Engine.now != null) { restart(this::openDesktop); return; }
        String version = Ubuntu.release(Ubuntu.root(this), "VERSION_ID");
        if (!Ubuntu.debian(Ubuntu.root(this))) {
            tell("No desktop for this system", "The app can add a desktop to Ubuntu, Debian and Kali. This system works in the terminal.");
            return;
        }
        if ("ubuntu".equals(Ubuntu.release(Ubuntu.root(this), "ID")) && !version.isEmpty() && version.compareTo("20.04") < 0) {
            Toast.makeText(this, "The desktop needs Ubuntu 20.04 or newer. This one works in the terminal.", Toast.LENGTH_LONG).show();
            return;
        }
        if (Ubuntu.desktopInstalled(this) && (!Ubuntu.phone(this) || Ubuntu.phoneInstalled(this))) {
            Runnable open = () -> startActivity(new Intent(this, DesktopActivity.class));
            if (VmService.desktop != null || VmService.setup == null || !VmService.setup.isRunning() || android.os.Build.VERSION.SDK_INT < 31) { open.run(); return; }
            new AlertDialog.Builder(this).setTitle("The setup is still running").setMessage("Android allows an app 32 programs. The setup and a desktop together can be more, and then Android closes some, often the setup. It is safer to wait until the setup is done.")
                    .setPositiveButton("Wait", null).setNegativeButton("Open anyway", (d, w) -> open.run()).show();
            return;
        }
        if (VmService.desktopInstall != null && VmService.desktopInstall.isRunning()) { attach(VmService.desktopInstall); return; }
        new AlertDialog.Builder(this).setTitle(Ubuntu.desktopInstalled(this) ? "Add the phone layout?" : "Install the desktop?")
                .setMessage(Ubuntu.desktopInstalled(this) ? "It needs a few small packages, about 2 MB." : getString(R.string.desktop_size))
                .setNegativeButton("Not now", null)
                .setPositiveButton("Install", (d, w) -> {
                    try {
                        if (VmService.desktopInstall != null) VmService.close(this, VmService.desktopInstall);
                        VmService.desktopInstall = VmService.open(this, "Desktop setup", "/usr/local/bin/vm-desktop", "install");
                        attach(VmService.desktopInstall);
                    } catch (Exception e) { Toast.makeText(this, "Could not start: " + e.getMessage(), Toast.LENGTH_LONG).show(); }
                }).show();
    }

    void onFinished(TerminalSession s) {
        showSessions();
        if (home != null) home.refresh();
        if (s == VmService.kernel) {
            VmService.kernel = null;
            if (s.getExitStatus() == 0) { VmService.hold = true; if (VmService.SESSIONS.size() == 1) off(() -> startEngine(services)); else { closeSession(s); restart(() -> startEngine(services)); } }
            return;
        }
        if (s == VmService.desktopInstall && s.getExitStatus() == 0) { closeSession(s); openDesktop(); }
        if (s != VmService.setup) return;
        boolean first = !Machine.of(this, Ubuntu.root(this)).setup().isEmpty();
        VmService.setup = null;
        if (s.getExitStatus() != 0) {
            Machine.setupLater(this, Ubuntu.root(this));
            if (term == null) return;
            new AlertDialog.Builder(this).setTitle("The setup did not finish").setMessage("What is already installed works, and what is downloaded is kept. The Setup tab shows what went wrong. You can finish it later from the menu.")
                    .setNegativeButton("Later", null).setPositiveButton("Try again", (d, w) -> { String todo = Machine.of(this, Ubuntu.root(this)).setup(); closeSession(s); runSetup(todo.isEmpty() ? "update" : todo); }).show();
            return;
        }
        Machine.setupDone(this, Ubuntu.root(this));
        if (term == null) return;
        if (first) {
            newSession();
            closeSession(s);
            if (Ubuntu.desktopInstalled(this)) openDesktop();
        } else Toast.makeText(this, "Everything is up to date.", Toast.LENGTH_LONG).show();
    }

    private void attach(TerminalSession s) {
        if (term == null) showTerminal();   // it was started from the home page
        if (term == null) return;
        term.attachSession(s);
        showSessions();
        term.onScreenUpdated();
        sized();
    }

    void showSessions() {
        if (term == null) return;
        tabs.removeAllViews();
        for (int i = 0; i < VmService.SESSIONS.size(); i++) {
            TerminalSession s = VmService.SESSIONS.get(i);
            if (CodeRun.owns(s)) continue;   // shown in the code editor
            boolean now = s == term.getCurrentSession();
            TextView t = key((s.mSessionName != null ? s.mSessionName : "Shell " + (i + 1)) + (s.getPid() == -1 ? " (ended)" : ""), "Session " + (i + 1), v -> attach(s));
            t.setPadding(dp(12), 0, dp(12), 0);
            t.setTextSize(16);
            t.setTextColor(now ? tint : Hud.DIM);
            t.setBackground(now ? underline() : null);
            t.setOnLongClickListener(v -> { unlessInstalling(() -> closeSession(s)); return true; });
            tabs.addView(t, new LinearLayout.LayoutParams(WRAP, dp(48)));
            if (now) tabs.post(() -> tabs.requestChildRectangleOnScreen(t, new Rect(0, 0, t.getWidth(), t.getHeight()), false));
        }
    }

    private Drawable underline() {
        LayerDrawable d = new LayerDrawable(new Drawable[]{new android.graphics.drawable.ColorDrawable(tint)});
        d.setLayerGravity(0, Gravity.BOTTOM);
        d.setLayerHeight(0, dp(2));
        return d;
    }

    /** An installation of the language store is over. Its tab goes, unless the user is reading it. */
    void ended(TerminalSession s) {
        if (term != null && s == term.getCurrentSession() && hasWindowFocus()) return;
        if (term != null && s == term.getCurrentSession()) { closeSession(s); return; }
        VmService.close(this, s);
        showSessions();
        if (home != null) home.refresh();
    }

    void closeSession(TerminalSession s) {
        Engine e = Engine.now;
        if (e != null && s == e.session) { turnOff(); return; }   // this terminal is the machine itself
        if (e != null) e.closed(s);
        boolean current = term != null && s == term.getCurrentSession();
        VmService.close(this, s);
        TerminalSession last = null;
        for (TerminalSession o : VmService.SESSIONS) if (o != VmService.desktop && o != VmService.services && !CodeRun.owns(o) && !LanguageJobs.owns(o)) last = o;
        if (last == null) showHome();
        else if (current) attach(last);
        else showSessions();
    }

    void onText(TerminalSession s) { if (term != null && s == term.getCurrentSession()) term.onScreenUpdated(); }

    /** Called for what the user has marked, but also when a program asks the terminal for it. Out of a safe test, only the user may take something. */
    void copy(String text) {
        if (Engine.testing()) {
            if (term == null || !term.isSelectingText()) return;
            // While the user marks something, a program may still ask. Its wish arrives with the text that it prints, the user's with a touch.
            for (StackTraceElement e : new Throwable().getStackTrace()) if (e.getClassName().endsWith(".TerminalEmulator") && e.getMethodName().equals("append")) return;
        }
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Linux", text));
    }

    void paste() {
        ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0 || term == null || term.mEmulator == null) return;
        CharSequence t = clip.getItemAt(0).coerceToText(this);
        if (t != null && t.length() > 0) term.mEmulator.paste(t.toString());
    }

    private void showMenu() {
        File now = Ubuntu.root(this);
        String todo = Machine.of(this, now).setup();
        if (Engine.now != null) {
            Sheet s = new Sheet(this, Ubuntu.title(now), "Own kernel", tint).item(R.drawable.ic_paste, "Paste", this::paste);
            if (Engine.volt(now)) s.item(R.drawable.ic_light, "What can I do?", () -> ideas(now));
            if (!Engine.testing()) s.item(R.drawable.ic_usb, "USB devices", this::showUsb).item(R.drawable.ic_network, "Open ports", this::editPorts);
            s.item(R.drawable.ic_cpu, "Resources", () -> editResources(now)).item(R.drawable.ic_tune, "Settings", this::showSettings);
            if (term.getCurrentSession() != Engine.now.session) s.item(R.drawable.ic_close, "Close this terminal", () -> closeSession(term.getCurrentSession()));
            s.item(R.drawable.ic_power, "Turn off", this::turnOff).show();
            return;
        }
        new Sheet(this, Ubuntu.title(now), Ubuntu.version(now), tint)
                .item(R.drawable.ic_paste, "Paste", this::paste)
                .item(R.drawable.ic_close, "Close this session", () -> unlessInstalling(() -> closeSession(term.getCurrentSession())))
                .item(R.drawable.ic_cpu, "Resources", () -> editResources(now))
                .item(R.drawable.ic_update, todo.isEmpty() ? "Install all updates" : "Finish the setup", () -> runSetup(todo.isEmpty() ? "update" : todo))
                .item(R.drawable.ic_tune, "Settings", this::showSettings)
                .item(R.drawable.ic_power, "Turn off", this::turnOff)
                .show();
    }

    void showSettings() {
        SharedPreferences p = Ubuntu.prefs(this);
        new Sheet(this, "Settings", "", Hud.ACCENT)
                .heading("Protection")
                .item(R.drawable.ic_shield, "Firewall: " + Firewall.name(Firewall.mode(this)), () -> Firewall.choose(this, () -> { }))
                .item(R.drawable.ic_lock, "Permissions", this::showHardware)
                .item(R.drawable.ic_wifi, "Phone control", () -> Control.open(this))
                .heading("Look")
                .item(R.drawable.ic_size, "Appearance", this::showAppearance)
                .toggle(R.drawable.ic_light, "Protect the screen from burn-in", "Shifts the picture, dims it after a minute and turns it black after three.", p.getBoolean(ScreenCare.PREF, true), v -> save(ScreenCare.PREF, v))
                .heading("Machines")
                .item(R.drawable.ic_box, "Systems to keep: " + NewMachine.limit(this), this::showLimit)
                .item(R.drawable.ic_network, "Internet proxy", this::editProxy)
                .item(R.drawable.ic_bolt, "Run in the background", () -> NewMachine.background(this))
                .heading("Advanced")
                .toggle(R.drawable.ic_speed, "Slower, more compatible mode", "Only for programs that fail to start without it.", p.getBoolean(Ubuntu.COMPAT, false), v -> save(Ubuntu.COMPAT, v))
                .toggle(R.drawable.ic_root, "Root mode", "Rooted phones only. Linux can then change or break any part of Android.", p.getBoolean(Ubuntu.ROOT, false), v -> {
                    if (v && Ubuntu.findSu() == null) { Toast.makeText(this, "This phone is not rooted, so root mode is not available.", Toast.LENGTH_LONG).show(); return false; }
                    return save(Ubuntu.ROOT, v);
                })
                .show();
    }

    /** What Linux programs may use of the phone. Switching something on also asks for Android's permission. */
    /**
     * Linux programs run as part of this app, so a switch that only the app looks at would stop honest programs and no others. Each switch here
     * shows and changes what Android itself allows, which no program in a machine can get around.
     */
    private boolean asking;   // Android's page is open, and the panel shall show the truth after it

    /** Starts Volt so that nothing of what happens in it stays. */
    /** Things to do with Volt, for those who do not know what to type. */
    void ideas(File volt) {
        Sheet s = new Sheet(this, "What can I do?", "", Hud.ACCENT);
        boolean test = Engine.testing(), net = !test || Engine.now.test == Engine.Test.ONLINE;   // in a safe test, what needs the network or should stay makes no sense
        s.heading("Look around");
        idea(s, volt, R.drawable.ic_tune, "Control panel: load, files, programs", "volt");
        idea(s, volt, R.drawable.ic_paste, "Learn: how Linux works", "volt help");
        if (net) idea(s, volt, R.drawable.ic_box, "More programs: find and install", "volt packages");
        if (net) s.heading("Try and make");
        if (!test) s.item(R.drawable.ic_shield, "Safe test: open what you do not trust", () -> safeTest(volt));
        if (net) idea(s, volt, R.drawable.ic_code_brackets, "Python: write and run", "apk add python3; python3");
        if (!test) s.item(R.drawable.ic_network, "Own website: made and served here", () -> new AlertDialog.Builder(this).setTitle("Own website")
                .setMessage("Volt gets a small web server and a first page, www/index.html. It runs whenever Volt runs.\n\nTo see it, choose Open ports in the menu, write 8080:8080 and open http://localhost:8080 in your browser. Devices on your network can then see it too.\n\nTo change the page, type: nano www/index.html")
                .setNegativeButton("Cancel", null).setPositiveButton("Make it", (d, w) -> type(volt, SITE)).show());
        if (net) idea(s, volt, R.drawable.ic_bolt, "Game: NetHack, an old adventure", "apk add nethack; nethack");
        if (!test) s.heading("Keep running");
        if (!test) idea(s, volt, R.drawable.ic_update, "Services: start with Volt", "volt services");
        if (!test) idea(s, volt, R.drawable.ic_lock, "SSH: log in from a PC", "volt users");
        s.show();
    }

    private static final String SITE = "apk add darkhttpd; mkdir -p www; [ -e www/index.html ] || echo 'Hello from Volt' > www/index.html; volt add site darkhttpd /root/www --port 8080";

    private void idea(Sheet s, File volt, int icon, String label, String command) { s.item(icon, label, () -> type(volt, command)); }

    /** Starts Volt if necessary, and types a command there. */
    private void type(File volt, String command) {
        use(volt, () -> {
            Engine e = Engine.now;
            if (e != null && e.ready) {   // something may be open in the only terminal, so nothing runs before the user says so
                showTerminal();
                if (e.session.isRunning()) e.session.write(command);
                Toast.makeText(this, "Press Enter to run it.", Toast.LENGTH_LONG).show();
                return;
            }
            if (e != null) { e.first = command; showTerminal(); }   // still starting
            else startEngine(false, Engine.Test.NO, command);
        });
    }

    void safeTest(File volt) {
        new Sheet(this, "Safe test", "", Hud.ACCENT)
                .option(getDrawable(R.drawable.mark_volt), "Without network", "For files and commands you do not trust. Nothing gets in or out.", true, () -> startTest(volt, Engine.Test.OFFLINE))
                .option(getDrawable(R.drawable.mark_volt), "With internet", Firewall.mode(this) == Firewall.NOTHING ? "The firewall is set to No network, so links and downloads will not work. You can change that on the home page." : Firewall.mode(this) == Firewall.OFF ? "For links and downloads. The firewall is off, so it could also reach your devices at home." : "For links and downloads. The firewall applies: " + Firewall.name(Firewall.mode(this)) + ".", false, () -> startTest(volt, Engine.Test.ONLINE))
                .note("Volt starts as you left it. When it is turned off, every change made in the test is gone. Your files, USB devices and open ports stay out of it.")
                .show();
    }

    private void startTest(File volt, Engine.Test test) {
        use(volt, () -> {
            if (Engine.now == null) { startEngine(false, test, null); return; }
            new AlertDialog.Builder(this).setTitle("Restart Volt?").setMessage("A safe test needs a fresh start. Volt turns off first, with every program open in it." + lost())
                    .setNegativeButton("Cancel", null).setPositiveButton("Restart", (d, w) -> off(() -> startEngine(false, test, null))).show();
        });
    }

    void refreshHome() { if (home != null) home.refresh(); }

    void showHardware() {
        Sheet s = new Sheet(this, "Permissions", "What Linux may use", Hud.ACCENT);
        boolean files = Environment.isExternalStorageManager();
        s.toggle(R.drawable.ic_folder, "All files on the phone", files ? "ON: every Linux program can read, change and delete your photos and downloads." : "Off. Android blocks your photos and downloads.", files, v -> {
            if (v) new AlertDialog.Builder(this).setTitle("Give Linux all your files?").setMessage("Every program in a machine, also a bad one, can then read, change and delete your photos, downloads and documents. You rarely need this: Android's Files app shows each machine's files, and Code can import and save single files.")
                    .setNegativeButton("Keep it off", null).setPositiveButton("Go to Android's switch", (d, w) -> { asking = true; s.close(); askForStorage(); }).show();
            else {
                if (files) new AlertDialog.Builder(this).setTitle("Now turn it off in Android").setMessage("Only Android's own switch is a real wall. The next page has it. Android may close the app and its machines when you do.")
                        .setPositiveButton("Go to Android's switch", (d, w) -> { asking = true; s.close(); askForStorage(); }).show();
            }
            return false;   // it only changes once Android says so
        });
        for (Bridge.Part p : Bridge.PARTS.values())
            s.toggle(p.icon(), p.title(), p.detail(), p.on(this) && Bridge.has(this, p.permissions()), v -> {
                p.on(this, v);
                if (p.key().equals("camera")) new Thread(() -> Cameras.switched(getApplicationContext())).start();
                if (v && !Bridge.has(this, p.permissions())) new Thread(() -> { try { Bridge.allowed(this, "the " + p.name(), p.permissions()); } catch (InterruptedException e) { /* closing */ } }).start();
                if (!v) giveBack(p);
                return true;
            });
        s.show();
    }

    /** Hands a permission back to Android, unless something that is still on needs it too. */
    private void giveBack(Bridge.Part off) {
        List<String> back = new ArrayList<>();
        for (String x : off.permissions()) if (checkSelfPermission(x) == PackageManager.PERMISSION_GRANTED && Bridge.PARTS.values().stream().noneMatch(p -> p.on(this) && List.of(p.permissions()).contains(x))) back.add(x);
        if (back.isEmpty()) return;
        boolean direct = Build.VERSION.SDK_INT >= 33;
        if (direct) revokeSelfPermissionsOnKill(back);
        new AlertDialog.Builder(this).setTitle(off.title() + " is off").setMessage(direct
                        ? "Linux gets no more access through the app. Android takes the permission away completely once the app is closed, which also turns off the machine."
                        : "Linux gets no more access through the app. To take the permission away completely, turn it off on Android's page for this app too.")
                .setNegativeButton("Later", null).setPositiveButton(direct ? "Close the app now" : "Open Android's page", (d, w) -> {
                    if (direct) VmService.closeAll(this, () -> { finishAndRemoveTask(); page.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 600); });
                    else startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
                }).show();
    }

    private boolean save(String key, boolean v) { Ubuntu.prefs(this).edit().putBoolean(key, v).apply(); return true; }

    void editProxy() {
        android.widget.EditText e = new android.widget.EditText(this);
        e.setSingleLine();
        e.setHint("host:port, or empty for none");
        e.setText(Ubuntu.prefs(this).getString(Ubuntu.PROXY, ""));
        getWindow().getDecorView().post(e::requestFocus);
        // The keyboard would stay on screen after this box closes, so both buttons close it first.
        Runnable hide = () -> getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(e.getWindowToken(), 0);
        new AlertDialog.Builder(this).setCancelable(false).setTitle("Internet proxy").setMessage("Only needed on networks that require one, such as some offices and colleges.").setView(e)
                .setNegativeButton("Cancel", (d, w) -> hide.run()).setPositiveButton("Save", (d, w) -> {
                    hide.run();
                    String p = e.getText().toString().trim();
                    if (p.isEmpty() || p.matches("[A-Za-z0-9.-]+:[0-9]{1,5}")) Ubuntu.prefs(this).edit().putString(Ubuntu.PROXY, p).apply();
                    else tell("That is not a proxy address", "Write it as host:port, for example proxy.college.edu:8080.");
                }).show();
    }

    void confirmErase(File machine) {
        String name = Ubuntu.title(machine);
        new AlertDialog.Builder(this).setTitle("Erase " + name + "?")
                .setMessage("Everything stored inside this machine is deleted and cannot be recovered. Files on your phone's own storage are not touched.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Erase", (d, w) -> {
                    if (!machine.equals(Ubuntu.root(this))) erase(machine, name); else off(() -> erase(machine, name));
                }).show();
    }

    private void erase(File machine, String name) {
        TextView t = Hud.text(this, "This can take a minute.", 14, Hud.DIM, 400);
        showWait("Erasing", name, Hud.BAD).addView(t, Hud.size(this, -1, -2, 0, 12, 0));
        new Thread(() -> {
            String err = null;
            try { Ubuntu.delete(machine); } catch (Exception e) { err = String.valueOf(e.getMessage()); }
            String r = err;
            runOnUiThread(() -> {
                if (r != null) { t.setText("Some files could not be erased: " + r); goBack = this::showHome; return; }
                Machine.forget(this, machine.getName());
                List<File> left = Ubuntu.machines(this);
                if (left.isEmpty()) { Ubuntu.prefs(this).edit().remove(Ubuntu.MACHINE).apply(); showSetup(null); return; }
                if (!left.contains(Ubuntu.root(this))) Ubuntu.use(this, left.get(0));
                showHome();
            });
        }).start();
    }

    // ---- Small view helpers ----

    int dp(float v) { return Hud.dp(this, v); }

    private TextView key(String label, String description, View.OnClickListener l) {
        TextView t = Hud.text(this, label, 12, Hud.TEXT, 700);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine();
        t.setContentDescription(description);
        t.setBackground(Hud.press(this, new Hud.Frame(this, Hud.PANEL, Hud.LINE, 8), 8));
        t.setOnClickListener(v -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); l.onClick(v); });
        return t;
    }

    private TextView send(String label, int code) {
        return key(label, KeyEvent.keyCodeToString(code).substring(8).replace('_', ' ').toLowerCase(), v -> {
            if (term.mEmulator == null) return;
            int mod = (readControlKey() ? com.termux.terminal.KeyHandler.KEYMOD_CTRL : 0) | (readAltKey() ? com.termux.terminal.KeyHandler.KEYMOD_ALT : 0);
            term.handleKeyCode(code, mod);
        });
    }

    private TextView type(String s) { return key(s, s, v -> { if (term.mEmulator != null) term.inputCodePoint(s.codePointAt(0), false, false); }); }

    private LinearLayout row(View... keys) {
        LinearLayout r = new LinearLayout(this);
        r.setPadding(dp(3), dp(3), dp(3), dp(1));
        for (View k : keys) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(46), 1);
            p.setMargins(dp(2), 0, dp(2), 0);
            r.addView(k, p);
        }
        return r;
    }

    private void paintModifiers() { paint(ctrlKey, ctrl); paint(altKey, alt); }

    private void paint(TextView key, boolean on) {
        key.setTextColor(on ? Hud.ON : Hud.TEXT);
        key.setBackground(Hud.press(this, new Hud.Frame(this, on ? tint : Hud.PANEL, on ? tint : Hud.LINE, 8), 8));
    }

    // ---- TerminalViewClient ----

    @Override public float onScale(float scale) {
        if (scale > 0.9f && scale < 1.1f) return scale;
        fontPx = Math.max(dp(6), Math.min(dp(40), fontPx + (scale > 1 ? dp(1) : -dp(1))));
        Ubuntu.prefs(this).edit().putInt("font", fontPx).apply();
        term.setTextSize(fontPx);
        sized();
        return 1.0f;
    }

    @Override public void onSingleTapUp(MotionEvent e) { term.requestFocus(); }

    private boolean closeIfEnded(TerminalSession s) {
        if (s == null || s.isRunning()) return false;
        closeSession(s);
        return true;
    }

    @Override public boolean onKeyDown(int code, KeyEvent e, TerminalSession s) { return code == KeyEvent.KEYCODE_ENTER && closeIfEnded(s); }
    @Override public boolean onCodePoint(int cp, boolean ctrlDown, TerminalSession s) { return (cp == '\r' || cp == '\n') && closeIfEnded(s); }
    @Override public boolean readControlKey() { boolean v = ctrl; if (v) { ctrl = false; paintModifiers(); } return v; }
    @Override public boolean readAltKey() { boolean v = alt; if (v) { alt = false; paintModifiers(); } return v; }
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
