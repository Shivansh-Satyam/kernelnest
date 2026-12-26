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
    }

    void refresh() {
        box.removeAllViews();
        cpu = ram = disk = null;
        trace = null;
        light = null;
        Hud.Grid grid = new Hud.Grid(a);
        box.setBackground(grid);
        running = VmService.SESSIONS.isEmpty() ? null : Ubuntu.root(a);

        LinearLayout top = new LinearLayout(a);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Hud.text(a, "KernelNest", 25, Hud.TEXT, 800);
        title.setAccessibilityHeading(true);
        top.addView(title, Hud.size(a, 0, -2, 1, 0, 0));
        top.addView(Hud.iconButton(a, R.drawable.ic_tune, "Settings", v -> a.showSettings()), Hud.size(a, 48, 48, 0, 0, 0));
        box.addView(top);
        LinearLayout facts = new LinearLayout(a);
        fact(facts, String.valueOf(Machine.deviceCores()), "cores", 0);
        fact(facts, String.format(Locale.US, "%.1f", Machine.deviceRamMb(a) / 1024f), "GB memory", 1);
        fact(facts, String.valueOf(Machine.freeGb(a)), "GB free", 2);
        fact(facts, Build.VERSION.RELEASE, "Android", 3);
        box.addView(facts, Hud.size(a, -1, -2, 0, 12, 0));

        heading("Machines", 0);
        List<File> all = Ubuntu.machines(a);
        for (File m : all) card(m);
        LinearLayout row = new LinearLayout(a);
        row.addView(Hud.button(a, R.drawable.ic_code_find, "Explore", Hud.hue(3), all.isEmpty(), v -> a.explore()), Hud.size(a, 0, 52, 1, 0, 0));
        if (NewMachine.room(a)) row.addView(Hud.button(a, R.drawable.ic_plus, "New machine", Hud.shade(Hud.hue(3), -1), false, v -> a.newMachine()), Hud.size(a, 0, 52, 1.25f, 0, 8));
        box.addView(row, Hud.size(a, -1, -2, 0, 12, 0));
        heading("Programming", 2);
        box.addView(new CodeCard(a), Hud.size(a, -1, -2, 0, 10, 0));
        if (!shown) {   // only when the page opens, not each time something on it changes
            shown = true;
            for (int i = 1; i < box.getChildCount(); i++) Hud.enter(box.getChildAt(i), i - 1);
            grid.scan();
            if (!decoded) { decoded = true; Hud.decode(title); }
        }
        tick();
    }

    private void fact(LinearLayout to, String value, String name, int hue) {
        LinearLayout l = Hud.column(a);
        l.addView(Hud.text(a, value, 22, Hud.shade(Hud.hue(1), hue), 800));
        l.addView(Hud.text(a, name, 11, Hud.DIM, 400));
        to.addView(l, Hud.size(a, 0, -2, name.length() > 8 ? 1.35f : 1, 0, 0));
    }

    private void heading(String s, int hue) { box.addView(Hud.label(a, s, Hud.hue(hue)), Hud.size(a, -1, -2, 0, 24, 0)); }

    private void card(File m) {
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
        badge.setBackground(Hud.badge(a, Engine.volt(m) ? "volt" : Ubuntu.release(m, "ID"), name, brand, 44));
        head.addView(badge, Hud.size(a, 44, 44, 0, 0, 0));
        LinearLayout names = Hud.column(a);
        names.addView(Hud.text(a, name, 17, Hud.TEXT, 700));
        String kind = own ? "own kernel" : Ubuntu.desktopInstalled(m) ? "desktop" : "terminal";
        android.text.SpannableString state = new android.text.SpannableString(on ? "Running \u00B7 " + Ubuntu.version(m) : Ubuntu.version(m) + " \u00B7 " + kind);
        if (on) state.setSpan(new android.text.style.ForegroundColorSpan(colour), 0, 7, 0);
        names.addView(Hud.text(a, state, 12, Hud.DIM, 400), Hud.size(a, -1, -2, 0, 1, 0));
        head.addView(names, Hud.size(a, 0, -2, 1, 0, 14));
        if (on) head.addView(light = Hud.light(a, colour), Hud.size(a, 10, 10, 0, 0, 0));
        if (on) head.addView(Hud.iconButton(a, R.drawable.ic_power, "Turn off: " + name, v -> a.turnOff()), Hud.size(a, 44, 44, 0, 0, 0));
        head.addView(Hud.iconButton(a, R.drawable.ic_more, "More: " + name, v -> more(m, name, colour, share)), Hud.size(a, 40, 44, 0, 0, 0));
        card.addView(head);

        Hud.Gauge space = new Hud.Gauge(a, "Storage", on ? Hud.shade(colour, 2) : colour);
        if (on) {
            card.addView(trace = new Hud.Trace(a, colour), Hud.size(a, -1, 64, 0, 16, 0));
            card.addView(cpu = new Hud.Gauge(a, "Processor", colour), Hud.size(a, -1, -2, 0, 12, 0));
            card.addView(ram = new Hud.Gauge(a, "Memory", Hud.shade(colour, 1)), Hud.size(a, -1, -2, 0, 12, 0));
            disk = space;
        } else {
            LinearLayout r = new LinearLayout(a);
            r.addView(Hud.text(a, "Resources", 13, Hud.DIM, 400), Hud.size(a, 0, -2, 1, 0, 0));
            r.addView(Hud.text(a, share.cores() + (share.cores() == 1 ? " core \u00B7 " : " cores \u00B7 ") + Machine.gb(share.ramMb()), 13, Hud.TEXT, 700));
            card.addView(r, Hud.size(a, -1, -2, 0, 16, 0));
        }
        card.addView(space, Hud.size(a, -1, -2, 0, 12, 0));
        storage(space, m, share);

        if (share.setup().startsWith(Machine.LATER)) {
            Button b = Hud.button(a, R.drawable.ic_bolt, "Finish the setup", Hud.WARN, false, v -> a.use(m, () -> a.showTerminalAndSetup(share.setup())));
            card.addView(b, Hud.size(a, -1, 48, 0, 16, 0));
        }
        boolean phone = desktop && Ubuntu.phone(a, m);   // what was used last is the main button
        boolean main = m.equals(Ubuntu.root(a));   // only the machine used last has a bright button
        Button pc = desktop ? Hud.button(a, R.drawable.ic_desktop, phone ? "Desktop" : "Open desktop", colour, main && !phone, v -> a.use(m, () -> a.openDesktop(false))) : null;
        Button hand = desktop ? Hud.button(a, R.drawable.ic_phone, phone ? "Open phone layout" : "Phone", colour, main && phone, v -> a.use(m, () -> a.openDesktop(true))) : null;
        Button t = Hud.button(a, R.drawable.ic_terminal, desktop ? "Terminal" : "Open terminal", colour, main && !desktop, v -> a.use(m, a::showTerminal));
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
        box.addView(card, Hud.size(a, -1, -2, 0, 10, 0));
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

    @Override protected void onDetachedFromWindow() { Guard.watched = false; removeCallbacks(tick); super.onDetachedFromWindow(); }

    private void tick() {
        removeCallbacks(tick);
        if (!isAttachedToWindow()) return;
        if ((running != null) == VmService.SESSIONS.isEmpty()) { refresh(); return; }   // it was started or stopped meanwhile
        if (running == null) return;
        Machine share = Machine.of(a, running);
        float[] h = Guard.history();
        trace.set(h);
        Hud.beat(light);
        cpu.set(Math.round(h[h.length - 1] * 100) + "% of " + share.cores() + (share.cores() == 1 ? " core" : " cores"), h[h.length - 1]);
        int limit = Engine.limitMb(running, share);
        ram.set(Machine.gb(Guard.usedMb) + " of " + Machine.gb(limit), Guard.usedMb / (float) limit);
        if (Guard.measured) { Guard.measured = false; storage(disk, running, share); }
        postDelayed(tick, 1000);
    }
}
