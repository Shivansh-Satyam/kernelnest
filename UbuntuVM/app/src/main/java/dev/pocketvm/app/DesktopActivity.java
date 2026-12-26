package dev.pocketvm.app;

import android.content.Intent;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Ubuntu's desktop, full screen, with a slim tool bar at the side and extra keys above the keyboard. */
public final class DesktopActivity extends Activity implements Rfb.Listener {
    /** How many lines of an ordinary monitor the desktop is laid out for; it is always drawn at the screen's full resolution. */
    private static final int BAR = 64;
    private static final int[] HEIGHTS = {540, 720, 1000};
    private static final String[] SIZES = {"Large", "Medium", "Small"};
    private LinearLayout page, keys;
    private FrameLayout stage;
    private DesktopView view;
    private boolean ended;
    private TextView message, ctrl, alt, sup;
    private ImageView mode, keysButton;
    private int tint;
    private boolean ctrlOn, altOn, supOn, asleep, phone;
    private LinearLayout side;
    private Keyboard keyboard;
    private Rfb rfb;
    private SharedPreferences prefs;
    private ScreenCare care;

    @Override protected void attachBaseContext(android.content.Context base) { super.attachBaseContext(base); Hud.prepare(this, base); }

    @Override protected void onCreate(Bundle b) {
        setTheme(Hud.theme.style());
        super.onCreate(b);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        prefs = Ubuntu.prefs(this);
        phone = Ubuntu.phone(this);
        tint = Hud.ACCENT;
        if (phone) setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        VmService.desktopUi = this;
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().getAttributes().layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;

        page = new LinearLayout(this);
        page.setOrientation(phone ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        page.setBackgroundColor(phone ? Hud.INK : 0xFF000000);
        stage = new FrameLayout(this);
        view = new DesktopView(this);
        view.touchpad = !phone && prefs.getBoolean("touchpad", false);
        view.phone = phone;
        view.modifiers = this::pressModifiers;
        if (phone) view.scroller = new DesktopView.Scroller() {
            @Override public boolean ready() { return new File(Ubuntu.root(DesktopActivity.this), "run/user/0/vm-home.front").exists(); }
            @Override public void by(int tenths) { shell("scroll:" + tenths); }
        };
        stage.addView(view);
        message = Hud.text(this, "Starting " + Ubuntu.title(Ubuntu.root(this)) + "\u2026", 16, tint, 700);
        message.setGravity(Gravity.CENTER);
        message.setPadding(dp(24), 0, dp(24), 0);
        stage.addView(message, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        keys = new LinearLayout(this);
        keys.setBackgroundColor(0xFF000000);
        ctrl = button("CTRL", "Control", v -> { ctrlOn = !ctrlOn; paint(); });
        alt = button("ALT", "Alt", v -> { altOn = !altOn; paint(); });
        sup = button("SUPER", "Super", v -> { supOn = !supOn; paint(); });
        for (View k : new View[]{tap("ESC", DesktopView.ESC), tap("TAB", DesktopView.TAB), ctrl, alt, sup,
                tap("\u2190", 0xFF51), tap("\u2191", 0xFF52), tap("\u2193", 0xFF54), tap("\u2192", 0xFF53), tap("DEL", 0xFFFF)})
            keys.addView(k, new LinearLayout.LayoutParams(0, dp(44), 1));
        keys.setVisibility(View.GONE);
        stage.addView(keys, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        page.addView(stage, phone ? new LinearLayout.LayoutParams(-1, 0, 1) : new LinearLayout.LayoutParams(0, -1, 1));

        side = new LinearLayout(this);
        side.setOrientation(phone ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        side.setGravity(Gravity.TOP);
        side.setBackgroundColor(phone ? Hud.INK : 0xFF000000);
        mode = icon(R.drawable.ic_touch, "Touch mode", v -> { view.touchpad = !view.touchpad; if (!phone) prefs.edit().putBoolean("touchpad", view.touchpad).apply(); paint(); });
        keysButton = icon(R.drawable.ic_keyboard, "Keyboard", v -> keyboard.toggle());
        keyboard = new Keyboard(this, view, this::paint);
        List<View> tools = new ArrayList<>();
        if (phone) {
            tools.add(icon(R.drawable.ic_back, "Back", v -> back()));
            tools.add(icon(R.drawable.ic_home, "Home", v -> shell("home")));
            tools.add(icon(R.drawable.ic_windows, "Open windows", v -> shell("windows")));
            tools.add(icon(R.drawable.ic_close, "Close this window", v -> shell("close")));
        }
        tools.add(keysButton);
        if (!phone) tools.add(mode);
        tools.add(icon(R.drawable.ic_menu, "Desktop menu", v -> menu()));
        String[] words = {"Back", "Home", "Apps", "Close", "Keys", "Menu"};
        if (phone) for (int i = 0; i < tools.size(); i++) tools.set(i, labelled(tools.get(i), words[i]));
        for (View t : tools) side.addView(t, phone ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, dp(56)));
        page.addView(side, phone ? new LinearLayout.LayoutParams(-1, dp(BAR)) : new LinearLayout.LayoutParams(dp(48), -1));
        page.setOnApplyWindowInsetsListener((v, in) -> {
            // Android shows its navigation buttons again while the keyboard is open; they must not cover the tool bar.
            Insets cut = in.getInsets(WindowInsets.Type.displayCutout() | WindowInsets.Type.navigationBars()), ime = in.getInsets(WindowInsets.Type.ime());
            page.setPadding(cut.left, cut.top, cut.right, phone ? in.getInsets(WindowInsets.Type.navigationBars()).bottom : 0);
            boolean open = in.isVisible(WindowInsets.Type.ime());
            keyboard.insets(in);
            keys.setVisibility(open ? View.VISIBLE : View.GONE);
            // Below the picture there is already the phone interface's own bar and whatever Android keeps at the bottom.
            int covered = Math.max(0, ime.bottom - (phone ? dp(BAR) + page.getPaddingBottom() : 0));
            ((FrameLayout.LayoutParams) keys.getLayoutParams()).bottomMargin = covered;
            ((FrameLayout.LayoutParams) view.getLayoutParams()).bottomMargin = open ? covered + dp(44) : 0;
            view.requestLayout();
            keys.requestLayout();
            return WindowInsets.CONSUMED;
        });
        setContentView(page);
        paint();
        if (phone && android.os.Build.VERSION.SDK_INT >= 33) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
        care = new ScreenCare(this, page);
        stage.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> { if (r - l != or - ol || bt - t != ob - ot) stage.post(this::sized); });
        // Phone programs move up above the keyboard instead of being covered by it.
        if (phone) view.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> { if (rfb != null && bt - t != ob - ot) { view.removeCallbacks(resize); view.postDelayed(resize, 250); } });
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        WindowInsetsController c = getWindow().getInsetsController();
        if (!focus || c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsets.Type.systemBars());
        view.requestFocus();
    }

    @Override protected void onResume() { super.onResume(); VmService.front = this; Firewall.wake(this); care.resume(); }

    @Override protected void onPause() { if (VmService.front == this) VmService.front = null; Firewall.idle(); care.pause(); super.onPause(); }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) { Bridge.answered(request); }

    @Override protected void onActivityResult(int request, int result, android.content.Intent data) { Capture.answered(request); }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        if (care.touch()) { asleep = true; return true; }
        // The rest of the touch that woke the screen must not click anything either.
        if (asleep && e.getActionMasked() != android.view.MotionEvent.ACTION_DOWN) return true;
        asleep = false;
        return super.dispatchTouchEvent(e);
    }

    @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) { care.touch(); return super.dispatchKeyEvent(e); }

    @Override public boolean dispatchGenericMotionEvent(android.view.MotionEvent e) { care.touch(); return super.dispatchGenericMotionEvent(e); }

    @Override protected void onDestroy() {
        if (rfb != null) rfb.close();
        if (VmService.desktopUi == this) VmService.desktopUi = null;
        super.onDestroy();
    }

    private final Runnable resize = this::sized;
    private long backAt;

    /** In the phone layout Back first closes the open page or leaves the open program, like in any phone app. The interface inside the machine knows whether there is one. */
    private void back() {
        long now = android.os.SystemClock.uptimeMillis();
        if (!phone || rfb == null || now - backAt < 700) { finish(); return; }   // twice in a row always leaves, also when nothing answers
        backAt = now;
        shell("back");
    }

    @SuppressWarnings("deprecation") @Override public void onBackPressed() { back(); }

    /** What the phone interface asks of this screen: leave, keyboard on, keyboard off. */
    static int asked(Bridge.Call c) throws IOException {
        DesktopActivity d = VmService.desktopUi;
        if (d == null || VmService.front != d) return c.fail("The desktop is not showing.");
        switch (c.arg(0, "") + " " + c.arg(1, "")) {
            case "leave " -> d.runOnUiThread(d::finish);
            case "keyboard on" -> d.runOnUiThread(() -> { if (!d.keyboard.on) d.keyboard.toggle(); });
            case "keyboard off" -> d.runOnUiThread(() -> { if (d.keyboard.on) d.keyboard.toggle(); });
            default -> { return c.fail("Use: vm-app leave, or vm-app keyboard on|off"); }
        }
        return 0;
    }

    /** Tells the phone interface inside the machine what its bar was asked for. */
    private void shell(String word) {
        File pipe = new File(Ubuntu.root(this), "run/user/0/vm-home.fifo");
        if (!pipe.exists()) return;   // still starting; opening it would wait for a reader
        try {   // without waiting: after a restart the old pipe is still there and nobody reads it yet
            java.io.FileDescriptor fd = android.system.Os.open(pipe.getPath(), android.system.OsConstants.O_WRONLY | android.system.OsConstants.O_NONBLOCK, 0);
            byte[] b = (word + "\n").getBytes();
            try { android.system.Os.write(fd, b, 0, b.length); } finally { android.system.Os.close(fd); }
        } catch (android.system.ErrnoException | IOException e) { Log.w("KernelNest", "shell", e); }
    }

    /** Starts the desktop at the size of the free screen area, or adjusts a running one to it. */
    private void sized() {
        int w = stage.getWidth(), h = phone ? view.getHeight() : stage.getHeight();
        // Still turning, or only briefly smaller
        if (h == 0 || isFinishing() || (phone ? w > stage.getHeight() : w < h || keyboard.on)) return;
        if (rfb != null) { rfb.setSize(w, h); return; }
        if (Firewall.starting()) { Firewall.after(this::sized); return; }
        boolean running = VmService.desktop != null && VmService.desktop.isRunning();
        try { VmService.openDesktop(this, w, h, dpi(), phone); } catch (Exception e) {
            Log.e("KernelNest", "desktop", e);
            message.setText("The desktop could not start: " + e.getMessage());
            return;
        }
        rfb = new Rfb(Ubuntu.desktopSocket(this), this);
        view.rfb = rfb;
        rfb.setSize(w, h);
        rfb.start();
        if (running) rescale();   // the size may have been changed since
    }

    private int dpi() { return phone ? new int[]{175, 150, 125}[prefs.getInt("desktop_size", 1)] : Math.round(110f * stage.getHeight() / HEIGHTS[prefs.getInt("desktop_size", 1)]); }

    /** Makes everything in the running desktop bigger or smaller. */
    private void rescale() {
        String dpi = String.valueOf(dpi());
        new Thread(() -> {
            try {
                Process p = Ubuntu.process(this, Ubuntu.root(this), "/usr/local/bin/vm-desktop", phone ? "phone-scale" : "scale", dpi).redirectErrorStream(true).start();
                p.getOutputStream().close();
                byte[] b = new byte[4096];
                for (int n; (n = p.getInputStream().read(b)) > 0; ) Log.i("KernelNest", new String(b, 0, n));
            } catch (Exception e) { Log.w("KernelNest", "scale", e); }
        }, "desktop-scale").start();
    }

    void onDesktopEnded(int code) {
        if (isFinishing()) return;
        if (code == 0) finish();
        else over("The desktop stopped unexpectedly. Go back and open it again.");
    }

    /** Says why there is nothing to see any more. The last picture goes, and one that is still on its way does not cover the words. */
    private void over(String why) {
        ended = true;
        view.setVisibility(View.INVISIBLE);
        message.setVisibility(View.VISIBLE);
        message.setText(why);
    }

    // ---- Rfb.Listener, on the reader thread ----

    @Override public void onScreen(Bitmap b) { runOnUiThread(() -> { if (ended) return; message.setVisibility(View.GONE); view.setScreen(b); }); }
    @Override public void onDamage() { view.postInvalidate(); }
    @Override public void onPointer(Bitmap b, int x, int y) { runOnUiThread(() -> view.setPointer(b, x, y)); }
    @Override public void onCopied(String s) { runOnUiThread(() -> { if (hasWindowFocus() && !s.isEmpty()) getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Ubuntu", s)); }); }
    @Override public void onClosed() {
        runOnUiThread(() -> {
            if (isFinishing()) return;
            if (!ended) over("The desktop is not responding. Go back and open it again.");
        });
    }

    // ---- Controls ----

    private Runnable pressModifiers() {
        if (!ctrlOn && !altOn && !supOn) return null;
        boolean c = ctrlOn, a = altOn, s = supOn;
        ctrlOn = altOn = supOn = false;
        paint();
        if (c) rfb.key(DesktopView.CTRL, true);
        if (a) rfb.key(DesktopView.ALT, true);
        if (s) rfb.key(DesktopView.SUPER, true);
        return () -> {
            if (s) rfb.key(DesktopView.SUPER, false);
            if (a) rfb.key(DesktopView.ALT, false);
            if (c) rfb.key(DesktopView.CTRL, false);
        };
    }

    private void menu() {
        File now = Ubuntu.root(this);
        Sheet s = new Sheet(this, Ubuntu.title(now), Ubuntu.version(now), tint);
        s.item(R.drawable.ic_paste, "Paste from Android", this::paste);
        if (phone) s.item(R.drawable.ic_touchpad, "Use as touchpad", view.touchpad, mode::performClick);
        s.item(phone ? R.drawable.ic_desktop : R.drawable.ic_phone, phone ? "PC-style desktop" : "Phone layout", this::swap);
        s.item(R.drawable.ic_terminal, "Terminal screen", () -> { if (VmService.ui != null) VmService.ui.showTerminal(); else startActivity(new Intent(this, MainActivity.class).putExtra("terminal", true)); finish(); });
        s.item(R.drawable.ic_home, "All machines", () -> { if (VmService.ui != null) VmService.ui.showHome(); else startActivity(new Intent(this, MainActivity.class)); finish(); });
        for (File other : Ubuntu.machines(this)) if (!other.equals(now)) s.item(R.drawable.ic_swap, "Switch to " + Ubuntu.title(other), () -> change(other));
        s.item(R.drawable.ic_power, "Shut down desktop", () -> { if (VmService.desktop != null) VmService.close(this, VmService.desktop); finish(); });
        s.heading("Size of everything");
        int size = prefs.getInt("desktop_size", 1);
        for (int k = 0; k < SIZES.length; k++) {
            int n = k;
            s.item(R.drawable.ic_size, SIZES[k], k == size, () -> { prefs.edit().putInt("desktop_size", n).apply(); rescale(); });
        }
        s.show();
    }

    private void change(File other) {
        new android.app.AlertDialog.Builder(this).setTitle("Switch to " + Ubuntu.name(other) + "?").setMessage("This machine closes, with every program open in it. Save your work first.")
                .setNegativeButton("Cancel", null).setPositiveButton("Switch", (d, w) -> {
                    finish();
                    if (VmService.ui != null) VmService.ui.switchTo(other); else startActivity(new Intent(this, MainActivity.class).putExtra("wish", other.getName()));
                }).show();
    }

    /** Changes between the PC-style desktop and the phone interface. Open programs have to close for it. */
    private void swap() {
        new android.app.AlertDialog.Builder(this).setTitle(phone ? "Change to the PC-style desktop?" : "Change to the phone layout?").setMessage("Programs open on the desktop will close. Save your work first.")
                .setNegativeButton("Cancel", null).setPositiveButton("Change", (d, w) -> {
                    Ubuntu.phone(this, Ubuntu.root(this).getName(), !phone);
                    if (VmService.desktop != null) VmService.close(this, VmService.desktop);
                    finish();
                    if (VmService.ui != null) VmService.ui.openDesktop(); else startActivity(new Intent(this, MainActivity.class).putExtra("wish", "desktop"));
                }).show();
    }

    private void paste() {
        ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0 || rfb == null) return;
        CharSequence t = clip.getItemAt(0).coerceToText(this);
        if (t != null) view.type(t);   // typed, so it works in every program, terminals included
    }

    private void paint() {
        key(ctrl, ctrlOn);
        key(alt, altOn);
        key(sup, supOn);
        keysButton.setImageTintList(ColorStateList.valueOf(keyboard.on ? tint : Hud.TEXT));
        mode.setImageResource(view.touchpad ? R.drawable.ic_touchpad : R.drawable.ic_touch);
        mode.setImageTintList(ColorStateList.valueOf(view.touchpad ? tint : Hud.TEXT));
    }

    private void key(TextView t, boolean on) {
        t.setTextColor(on ? Hud.ON : Hud.TEXT);
        t.setBackground(Hud.press(this, new Hud.Frame(this, on ? tint : Hud.PANEL, on ? tint : Hud.LINE, 8), 8));
    }

    private TextView tap(String label, int keysym) { return button(label, label, v -> view.tap(keysym)); }

    private TextView button(String label, String description, View.OnClickListener l) {
        TextView t = Hud.text(this, label, 11, Hud.TEXT, 700);
        t.setGravity(Gravity.CENTER);
        t.setMaxLines(1);
        t.setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        t.setContentDescription(description);
        key(t, false);
        t.setFocusable(false);
        t.setOnClickListener(v -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); l.onClick(v); });
        return t;
    }

    /** The bottom bar says what its buttons do. */
    private View labelled(View icon, String word) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.addView(icon, new LinearLayout.LayoutParams(-1, dp(40)));
        TextView t = Hud.text(this, word, 13, Hud.DIM, 700);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setMaxLines(1);
        t.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        l.addView(t, new LinearLayout.LayoutParams(-1, dp(20)));
        l.setOnClickListener(v -> icon.performClick());
        l.setFocusable(false);
        return l;
    }

    private ImageView icon(int drawable, String description, View.OnClickListener l) {
        ImageView i = Hud.iconButton(this, drawable, description, l);
        i.setFocusable(false);   // the desktop keeps the keyboard
        return i;
    }

    private int dp(float v) { return Hud.dp(this, v); }
}
