package dev.pocketvm.app;

import android.annotation.SuppressLint;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.List;
import java.util.Locale;

/** The first screen: every virtual machine, and what the running one is using right now. */
@SuppressLint("ViewConstructor")
final class Home extends ScrollView {
    private final MainActivity a;
    private final LinearLayout box;
    private final Runnable tick = this::tick;
    private Hud.Gauge cpu, ram, disk;
    private Hud.Trace trace;
    private File running;
    private View light;
    private boolean shown;
    private int beats;
    private static boolean decoded;

    Home(MainActivity a) {
        super(a);
        this.a = a;
        setFillViewport(true);
        setVerticalScrollBarEnabled(false);
        box = Hud.column(a);
        box.setPadding(Hud.dp(a, 16), Hud.dp(a, 10), Hud.dp(a, 16), Hud.dp(a, 24));
        addView(box);
        refresh();
        Control.lamp(a);   // from now on it is known whether the light is on
    }

    void refresh() {
        Object again = pop == null ? null : open;
        shut();
        blocks.clear();
        box.removeAllViews();
        cpu = ram = disk = null;
        trace = null;
        light = null;
        Hud.Grid grid = new Hud.Grid(a);
        box.setBackground(grid);
        running = VmService.SESSIONS.isEmpty() ? null : Ubuntu.root(a);

        LinearLayout top = new LinearLayout(a);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(new Hud.Mark(a, false), Hud.size(a, 56, 56, 0, 0, 0));
        LinearLayout names = Hud.column(a);
        TextView title = Hud.text(a, "KernelNest", 23, Hud.TEXT, 800);
        title.setAccessibilityHeading(true);
        title.setMaxLines(1);
        names.addView(title);
        android.text.SpannableString state = new android.text.SpannableString((running == null ? "Ready" : "Running") + " \u00B7 Android " + Build.VERSION.RELEASE);
        state.setSpan(new android.text.style.ForegroundColorSpan(Hud.ACCENT), 0, running == null ? 5 : 7, 0);
        names.addView(Hud.text(a, state, 11, Hud.DIM, 400));
        top.addView(names, Hud.size(a, 0, -2, 1, 0, 12));
        top.addView(Hud.iconButton(a, R.drawable.ic_tune, "Settings", v -> a.showSettings()), Hud.size(a, 48, 48, 0, 0, 0));
        box.addView(top);
        LinearLayout facts = new LinearLayout(a);
        boolean large = a.getResources().getConfiguration().fontScale > 1.3f && a.getResources().getConfiguration().screenWidthDp < 600;
        facts.setOrientation(large ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);   // three do not fit beside each other then
        readings = new Reading[]{new Reading(facts, "RAM free", 1, large), new Reading(facts, "Disk free", 2, large), new Reading(facts, "Battery", 5, large)};
        read();
        box.addView(facts, Hud.size(a, -1, -2, 0, 8, 0));

        List<File> all = Ubuntu.machines(a);
        heading("Machines", 0).end(NewMachine.used(a) + "/" + NewMachine.limit(a) + " slots");
        android.content.res.Configuration screen = a.getResources().getConfiguration();
        wide = screen.screenWidthDp;
        int columns = screen.fontScale > 1.3f && screen.screenWidthDp < 600 ? 1 : screen.screenWidthDp >= 840 ? 4 : screen.screenWidthDp >= 600 ? 3 : 2;
        LinearLayout row = null;
        for (File m : all) {
            if (row == null || row.getChildCount() == columns) box.addView(row = new LinearLayout(a), Hud.size(a, -1, -2, 0, row == null ? 10 : 8, 0));
            row.addView(small(m), Hud.size(a, 0, -1, 1, 0, row.getChildCount() == 0 ? 0 : 8));
        }
        boolean room = NewMachine.room(a);
        if (row != null && row.getChildCount() < columns && room) row.addView(block(null, R.drawable.ic_plus, "New machine", "", Hud.shade(Hud.hue(3), -1), v -> a.newMachine()), Hud.size(a, 0, -1, 1, 0, 8));
        else if (room) box.addView(Hud.button(a, R.drawable.ic_plus, "New machine", Hud.shade(Hud.hue(3), -1), all.isEmpty(), v -> a.newMachine()), Hud.size(a, -1, 46, 0, 8, 0));
        while (row != null && row.getChildCount() < columns) {
            row.addView(row.getChildCount() == columns - 1 && !room ? block(null, R.drawable.ic_code_find, "Explore", "All systems", Hud.hue(3), v -> a.explore()) : new android.widget.Space(a), Hud.size(a, 0, -1, 1, 0, 8));
        }
        File last = Ubuntu.root(a);
        boolean open = all.contains(last), filled = row != null && !room && all.size() % columns != 0;
        LinearLayout quick = new LinearLayout(a);
        if (open) quick.addView(Hud.button(a, R.drawable.ic_code_play, "Open " + Ubuntu.title(last), Hud.ACCENT, true, v -> a.use(last, () -> go(last))), Hud.size(a, 0, 50, 1.5f, 0, 0));
        if (open) quick.getChildAt(0).setContentDescription("Continue with " + Ubuntu.title(last));
        if (!filled) quick.addView(Hud.button(a, R.drawable.ic_code_find, "Explore", Hud.hue(3), !open && !room, v -> a.explore()), Hud.size(a, 0, 50, 1, 0, open ? 8 : 0));
        box.addView(quick, Hud.size(a, -1, -2, 0, 8, 0));

        heading("Programming", 2);
        List<File> recent = Code.recent(a);
        View code = block(null, R.drawable.ic_code_brackets, "Code", recent.isEmpty() ? "Write and run programs" : "Last: " + recent.get(0).getName(), Hud.hue(2), null);
        blocks.put(CODE, code);
        code.setOnClickListener(v -> pop(CODE, true));
        box.addView(code, Hud.size(a, -1, -2, 0, 10, 0));
        LinearLayout places = new LinearLayout(a);
        File in = Ubuntu.root(a);
        boolean any = Ubuntu.installed(a), runs = any && !Engine.volt(in);
        List<View> tiles = new java.util.ArrayList<>(List.of(
            Hud.tile(a, null, R.drawable.ic_box, "Languages", "", Hud.hue(5), false, v -> StoreActivity.open(a, null)),
            Hud.tile(a, runs ? Ubuntu.logo(a, in, 24) : null, R.drawable.ic_cpu, runs ? Ubuntu.title(in) : "Machine", "", Hud.hue(1), false,
                v -> CodeActivity.chooseMachine(a, m -> a.use(m, () -> { LanguageJobs.refresh(a); a.showHome(); })))));
        tiles.get(1).setContentDescription(runs ? "Programs run in " + Ubuntu.title(in) + ". Change machine" : "Choose the machine for programs");
        if (any) {
            tiles.add(Hud.tile(a, null, R.drawable.ic_terminal, "Terminal", "", Hud.hue(3), false, v -> a.use(in, a::showTerminal)));
            tiles.get(2).setContentDescription("Open terminal: " + Ubuntu.title(in));
        }
        for (View v : tiles) places.addView(v, Hud.size(a, 0, -1, v == tiles.get(0) ? 1.12f : 1, 0, v == tiles.get(0) ? 0 : 8));
        box.addView(places, Hud.size(a, -1, -2, 0, 8, 0));
        heading("Phone", 1);
        phone = new LinearLayout(a);
        box.addView(phone, Hud.size(a, -1, -2, 0, 8, 0));
        phone();
        if (!shown) {   // only when the page opens, not each time something on it changes
            shown = true;
            for (int i = 1; i < box.getChildCount(); i++) Hud.enter(box.getChildAt(i), i - 1);
            grid.scan();
            if (!decoded) { decoded = true; Hud.decode(title); }
        }
        if (again != null) post(() -> { if (isAttachedToWindow()) pop(again, false); });
        tick();
    }

    private LinearLayout phone;
    private String told;

    /** The phone's own switches. A lit block is on. */
    private void phone() {
        boolean wifi = Control.wifi(a), blue = Control.bluetoothOn(a), wall = Firewall.mode(a) != Firewall.OFF;
        String now = wifi + " " + blue + " " + wall;
        if (phone.getChildCount() > 0 && now.equals(told)) return;
        told = now;
        phone.removeAllViews();
        add("Wi-Fi", R.drawable.ic_wifi, wifi, v -> Control.wifiPanel(a));
        if (Control.bluetooth(a) != null) add("Bluetooth", R.drawable.ic_bluetooth, blue, v -> Control.switchBluetooth(a));
        add("Firewall", R.drawable.ic_shield, wall, v -> Firewall.choose(a, this::phone));
        add("More", R.drawable.ic_tune, true, v -> Control.open(a));
        phone.getChildAt(phone.getChildCount() - 1).setContentDescription("More phone controls");
    }

    private void add(String name, int icon, boolean on, OnClickListener l) {
        View v = Hud.tile(a, null, icon, name, "", on ? Hud.hue(1) : Hud.DIM, false, l);
        v.setContentDescription(name + (on ? ", on" : ", off"));
        phone.addView(v, Hud.size(a, 0, -1, name.length() > 7 ? 1.25f : 1, 0, phone.getChildCount() == 0 ? 0 : 6));
    }

    /** Android's panels lie over the app, and what they changed shows once they are gone. */
    @Override public void onWindowFocusChanged(boolean on) { super.onWindowFocusChanged(on); if (on && phone != null) { phone(); postDelayed(() -> { if (isAttachedToWindow()) phone(); }, 1500); } }

    private Hud.Pop pop;

    private static final String CODE = "code";
    private final java.util.Map<Object, View> blocks = new java.util.HashMap<>();
    private Object open;   // which block is open: a machine's folder, or CODE

    private void pop(Object what, boolean move) {
        View from = blocks.get(what);
        if (from == null || a.isFinishing()) return;
        shut();
        open = what;
        pop = new Hud.Pop(a, from, what instanceof File m ? card(m) : new CodeCard(a, this::leave), move);
        Hud.Pop mine = pop;
        mine.d.setOnDismissListener(x -> { if (pop == mine) { pop = null; cpu = ram = disk = null; trace = null; inside = null; } });
        tick();
    }

    private void shut() { if (pop != null) { pop.close(() -> { }); pop = null; } }

    /** The page is made for one width. */
    @Override protected void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        if (c.screenWidthDp != wide) post(() -> { if (isAttachedToWindow()) refresh(); });
    }
    private int wide;

    /** Out of the open block, and on to something else. */
    private void leave(Runnable then) { if (pop != null) pop.close(then); else then.run(); }

    /** Opens a machine the way it was used last. */
    private void go(File m) {
        if (Ubuntu.desktopInstalled(m) && !Engine.runs(m)) a.openDesktop(Ubuntu.phone(a, m)); else a.showTerminal();
    }

    /** A small block with a picture, a name and one line. */
    private LinearLayout block(android.graphics.drawable.Drawable picture, int icon, String name, String detail, int colour, OnClickListener l) {
        LinearLayout t = new LinearLayout(a);
        t.setGravity(Gravity.CENTER_VERTICAL);
        int p = Hud.dp(a, 10);
        t.setPadding(p, p, p, p);
        t.setMinimumHeight(Hud.dp(a, 66));
        t.setBackground(Hud.press(a, new Hud.Frame(a, Hud.PANEL, Hud.LINE, 11, colour), 11));
        View v;
        if (picture == null) {
            android.widget.ImageView i = Hud.icon(a, icon, colour);
            i.setBackground(new Hud.Frame(a, Hud.mix(colour, 0.22f), colour, 8));
            v = i;
        } else { v = new View(a); v.setBackground(picture); }
        t.addView(v, Hud.size(a, 40, 40, 0, 0, 0));
        LinearLayout words = Hud.column(a);
        float scale = Math.max(1, a.getResources().getConfiguration().fontScale);
        words.addView(Hud.fit(Hud.text(a, name, 14, Hud.TEXT, 700), 16), Hud.size(a, -1, 23 * scale, 0, 0, 0));
        if (!detail.isEmpty()) words.addView(Hud.fit(Hud.text(a, detail, 11, Hud.DIM, 400), 13), Hud.size(a, -1, 19 * scale, 0, 0, 0));
        t.addView(words, Hud.size(a, 0, -2, 1, 0, 10));
        t.setContentDescription(detail.isEmpty() ? name : name + ", " + detail);
        t.setFocusable(true);
        t.setStateListAnimator(Hud.push(t));
        if (l != null) t.setOnClickListener(l);
        return t;
    }

    private View small(File m) {
        boolean on = m.equals(running), later = Machine.of(a, m).setup().startsWith(Machine.LATER);
        String kind = Engine.runs(m) || Engine.volt(m) ? "own kernel" : Ubuntu.desktopInstalled(m) ? "desktop" : "terminal";
        LinearLayout t = block(Ubuntu.logo(a, m, 40), 0, Ubuntu.title(m), on ? testing(m) ? "Safe test" : "Running" : later ? "Finish setup" : kind, Hud.brand(Ubuntu.release(m, "ID")), null);
        TextView state = (TextView) ((LinearLayout) t.getChildAt(1)).getChildAt(1);
        if (on) state.setTextColor(Hud.ACCENT); else if (later) state.setTextColor(Hud.WARN);
        if (on) t.addView(light = Hud.light(a, Hud.ACCENT), Hud.size(a, 8, 8, 0, 0, 4));
        blocks.put(m, t);
        t.setOnClickListener(v -> pop(m, true));
        return t;
    }

    private static boolean testing(File m) { Engine e = Engine.now; return e != null && e.root.equals(m) && e.test != Engine.Test.NO; }

    private View inside;   // the light of the open block

    private Reading[] readings;

    private void read() {
        android.app.ActivityManager.MemoryInfo ram = new android.app.ActivityManager.MemoryInfo();
        a.getSystemService(android.app.ActivityManager.class).getMemoryInfo(ram);
        readings[0].set(String.format(Locale.US, "%.1f", ram.availMem / 1073741824f), " GB", ram.availMem / (float) ram.totalMem);
        android.os.StatFs disk = new android.os.StatFs(a.getFilesDir().getPath());
        readings[1].set(String.valueOf(Machine.freeGb(a)), " GB", disk.getAvailableBytes() / (float) disk.getTotalBytes());
        int power = a.getSystemService(android.os.BatteryManager.class).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
        if (power > 0) readings[2].set(String.valueOf(power), " %", power / 100f); else readings[2].box.setVisibility(GONE);
    }

    /** One reading of the phone, with a row of blocks that shows how much of it there is. */
    private final class Reading {
        final LinearLayout box = Hud.column(a);
        private final TextView value;
        private final Hud.Bar bar;
        private final String name;
        private String now;

        Reading(LinearLayout to, String name, int hue, boolean below) {
            this.name = name;
            int colour = Hud.hue(hue), p = Hud.dp(a, 10);
            float scale = Math.max(1, a.getResources().getConfiguration().fontScale);
            box.setPadding(p, Hud.dp(a, 7), p, p);
            box.setBackground(new Hud.Frame(a, Hud.PANEL, Hud.LINE, 9, colour));
            box.addView(value = Hud.text(a, "", 22, colour, 800), Hud.size(a, -1, 30 * scale, 0, 0, 0));
            Hud.fit(value, 22);
            TextView n = Hud.text(a, name, 9, Hud.DIM, 400);
            Hud.fit(n, 12);
            box.addView(n, Hud.size(a, -1, 17 * scale, 0, 0, 0));
            View v = new View(a);
            v.setBackground(bar = new Hud.Bar(a, colour, 4, false));
            box.addView(v, Hud.size(a, -1, 6, 0, 6, 0));
            box.setFocusable(true);
            boolean first = to.getChildCount() == 0;
            to.addView(box, below ? Hud.size(a, -1, -2, 0, first ? 0 : 8, 0) : Hud.size(a, 0, -2, 1, 0, first ? 0 : 8));
        }

        void set(String number, String unit, float part) {
            if (number.equals(now)) return;
            now = number;
            android.text.SpannableString s = new android.text.SpannableString(number + unit);
            s.setSpan(new android.text.style.RelativeSizeSpan(0.62f), number.length(), s.length(), 0);
            value.setText(s);
            bar.set(part);
            box.setContentDescription(name + " " + number + unit);
        }
    }

    private Hud.Rule heading(String s, int hue) {
        TextView t = Hud.label(a, s, Hud.hue(hue));
        box.addView(t, Hud.size(a, -1, -2, 0, 16, 0));
        return (Hud.Rule) t.getBackground();
    }

    private View card(File m) {
        boolean on = m.equals(running), own = Engine.runs(m) || Engine.volt(m), desktop = Ubuntu.canHaveDesktop(m) && !own;
        String name = Ubuntu.title(m);
        int colour = Hud.ACCENT, brand = Hud.brand(Ubuntu.release(m, "ID"));
        Machine share = Machine.of(a, m);
        LinearLayout card = Hud.column(a);
        int p = Hud.dp(a, 16);
        card.setPadding(p, p, p, p);
        card.setBackground(new Hud.Frame(a, Hud.PANEL, Hud.LINE, 16, brand));

        LinearLayout head = new LinearLayout(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        View badge = new View(a);
        badge.setBackground(Ubuntu.logo(a, m, 44));
        head.addView(badge, Hud.size(a, 44, 44, 0, 0, 0));
        LinearLayout names = Hud.column(a);
        names.addView(Hud.text(a, name, 17, Hud.TEXT, 700));
        String kind = own ? "own kernel" : Ubuntu.desktopInstalled(m) ? "desktop" : "terminal";
        android.text.SpannableString state = new android.text.SpannableString(on ? "Running \u00B7 " + Ubuntu.version(m) : Ubuntu.version(m) + " \u00B7 " + kind);
        if (on) state.setSpan(new android.text.style.ForegroundColorSpan(colour), 0, 7, 0);
        names.addView(Hud.text(a, state, 12, Hud.DIM, 400), Hud.size(a, -1, -2, 0, 1, 0));
        head.addView(names, Hud.size(a, 0, -2, 1, 0, 14));
        if (on) head.addView(inside = Hud.light(a, colour), Hud.size(a, 10, 10, 0, 0, 0));
        if (on) head.addView(Hud.iconButton(a, R.drawable.ic_power, "Turn off: " + name, v -> leave(a::turnOff)), Hud.size(a, 44, 44, 0, 0, 0));
        head.addView(Hud.iconButton(a, R.drawable.ic_more, "More: " + name, v -> leave(() -> more(m, name, colour, share))), Hud.size(a, 40, 44, 0, 0, 0));
        card.addView(head);

        Hud.Gauge space = new Hud.Gauge(a, "Storage", on ? Hud.shade(colour, 2) : colour);
        if (on) {
            card.addView(trace = new Hud.Trace(a, colour), Hud.size(a, -1, 64, 0, 16, 0));
            card.addView(cpu = new Hud.Gauge(a, "Processor", colour), Hud.size(a, -1, -2, 0, 12, 0));
            card.addView(ram = new Hud.Gauge(a, "Memory", Hud.shade(colour, 1)), Hud.size(a, -1, -2, 0, 12, 0));
            disk = space;
        } else {
            LinearLayout r = new LinearLayout(a);
            boolean roomy = a.getResources().getConfiguration().fontScale < 1.3f || a.getResources().getConfiguration().screenWidthDp >= 600;
            r.addView(Hud.text(a, roomy ? "Resources" : "", 13, Hud.DIM, 400), Hud.size(a, 0, -2, 1, 0, 0));
            r.addView(Hud.text(a, share.cores() + (share.cores() == 1 ? " core \u00B7 " : " cores \u00B7 ") + Machine.gb(share.ramMb()), 13, Hud.TEXT, 700));
            card.addView(r, Hud.size(a, -1, -2, 0, 16, 0));
        }
        card.addView(space, Hud.size(a, -1, -2, 0, 12, 0));
        storage(space, m, share);

        if (share.setup().startsWith(Machine.LATER)) {
            Button b = Hud.button(a, R.drawable.ic_bolt, "Finish the setup", Hud.WARN, false, v -> leave(() -> a.use(m, () -> a.showTerminalAndSetup(share.setup()))));
            card.addView(b, Hud.size(a, -1, 48, 0, 16, 0));
            card.addView(Hud.text(a, "The setup was interrupted. Still to do: " + share.left(m) + ".", 11, Hud.DIM, 400), Hud.size(a, -1, -2, 0, 8, 0));
        }
        boolean phone = desktop && Ubuntu.phone(a, m);   // what was used last is the main button
        boolean main = m.equals(Ubuntu.root(a));   // only the machine used last has a bright button
        Button pc = desktop ? Hud.button(a, R.drawable.ic_desktop, phone ? "Desktop" : "Open desktop", colour, main && !phone, v -> leave(() -> a.use(m, () -> a.openDesktop(false)))) : null;
        Button hand = desktop ? Hud.button(a, R.drawable.ic_phone, phone ? "Open phone layout" : "Phone", colour, main && phone, v -> leave(() -> a.use(m, () -> a.openDesktop(true)))) : null;
        Button t = Hud.button(a, R.drawable.ic_terminal, desktop ? "Terminal" : "Open terminal", colour, main && !desktop, v -> leave(() -> a.use(m, a::showTerminal)));
        t.setContentDescription("Open terminal: " + name);
        if (desktop) {
            pc.setContentDescription("Open desktop: " + name);
            hand.setContentDescription("Open phone layout: " + name);
            LinearLayout row = new LinearLayout(a);
            row.addView(phone ? pc : hand, Hud.size(a, 0, 48, 1, 0, 0));
            row.addView(t, Hud.size(a, 0, 48, 1, 0, 8));
            card.addView(phone ? hand : pc, Hud.size(a, -1, 50, 0, 16, 0));
            card.addView(row, Hud.size(a, -1, -2, 0, 8, 0));
        } else card.addView(t, Hud.size(a, -1, 50, 0, 16, 0));
        if (Engine.volt(m)) {
            card.addView(Hud.button(a, R.drawable.ic_light, "What can I do?", Hud.hue(1), false, v -> leave(() -> a.ideas(m))), Hud.size(a, -1, 48, 0, 8, 0));
            card.addView(Hud.button(a, R.drawable.ic_shield, "Safe test", Hud.hue(3), false, v -> leave(() -> a.safeTest(m))), Hud.size(a, -1, 48, 0, 8, 0));
            card.addView(Hud.text(a, testing(m) ? "This is a safe test. Everything in it is gone once it is off." : "Try what you do not trust. Afterwards everything is as before.", 11, Hud.DIM, 400), Hud.size(a, -1, -2, 0, 8, 0));
        }
        return card;
    }

    private void more(File m, String name, int colour, Machine share) {
        Sheet s = new Sheet(a, name, Ubuntu.version(m), colour);
        s.item(R.drawable.ic_cpu, "Resources", () -> a.editResources(m));
        boolean later = share.setup().startsWith(Machine.LATER), volt = Engine.volt(m), own = Engine.runs(m);
        if (!volt && !own && (Ubuntu.debian(m) || Engine.hasKernel(m))) s.item(R.drawable.ic_bolt, "Start with its own kernel", () -> a.ownKernel(m));
        if (!own && "kali".equals(Ubuntu.release(m, "ID"))) s.item(R.drawable.ic_target, "Add Kali's tools", () -> Tools.choose(a, m));
        if (!volt && !own) s.item(R.drawable.ic_update, later ? "Finish the setup" : "Install all updates", () -> a.use(m, () -> a.showTerminalAndSetup(later ? share.setup() : "update")));
        s.item(R.drawable.ic_trash, "Erase this machine", () -> a.confirmErase(m));
        s.show();
    }

    /** Counting a machine's files takes seconds, so the last result is shown until the new one is there. */
    private void storage(Hud.Gauge g, File m, Machine share) {
        long used = Machine.used(a, m);
        if (used < 0) {
            g.set("measuring", 0);
            new Thread(() -> { Guard.measure(a, m); post(() -> { if (g.isAttachedToWindow()) storage(g, m, share); }); }, "measure").start();
            return;
        }
        float gb = used / 1073741824f, of = share.diskGb() > 0 ? share.diskGb() : gb + Machine.freeGb(a);
        g.set(String.format(Locale.US, "%.1f of %.0f GB", gb, of), gb / of);
    }

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); Guard.watched = true; tick(); }

    @Override protected void onDetachedFromWindow() { Guard.watched = false; removeCallbacks(tick); shut(); super.onDetachedFromWindow(); }

    private void tick() {
        removeCallbacks(tick);
        if (!isAttachedToWindow()) return;
        if ((running != null) == VmService.SESSIONS.isEmpty()) { refresh(); return; }   // it was started or stopped meanwhile
        if (++beats % 10 == 0 || running == null) { read(); phone(); }
        if (running == null) { postDelayed(tick, 10000); return; }
        Machine share = Machine.of(a, running);
        Hud.beat(light);
        if (trace == null) { postDelayed(tick, 1000); return; }   // its block is not open
        float[] h = Guard.history();
        trace.set(h);
        Hud.beat(inside);
        cpu.set(Math.round(h[h.length - 1] * 100) + "% of " + share.cores() + (share.cores() == 1 ? " core" : " cores"), h[h.length - 1]);
        int limit = Engine.limitMb(running, share);
        ram.set(Machine.gb(Guard.usedMb) + " of " + Machine.gb(limit), Guard.usedMb / (float) limit);
        if (Guard.measured) { Guard.measured = false; storage(disk, running, share); }
        postDelayed(tick, 1000);
    }
}
