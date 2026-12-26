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
    private final Paint grid = new Paint();
    private final Runnable tick = this::tick;
    private Hud.Gauge cpu, ram, disk;
    private Hud.Trace trace;
    private File running;

    Home(MainActivity a) {
        super(a);
        this.a = a;
        setFillViewport(true);
        setVerticalScrollBarEnabled(false);
        setWillNotDraw(false);
        grid.setStrokeWidth(Hud.dp(a, 1));
        grid.setShader(new LinearGradient(0, 0, 0, Hud.dp(a, 210), Hud.mix(Hud.ACCENT, 0.13f), Hud.INK, Shader.TileMode.CLAMP));
        box = Hud.column(a);
        box.setPadding(Hud.dp(a, 16), Hud.dp(a, 10), Hud.dp(a, 16), Hud.dp(a, 24));
        addView(box);
        refresh();
    }

    /** Faint graph paper behind the top of the page. */
    @Override protected void onDraw(Canvas c) {
        float step = Hud.dp(a, 22), h = Hud.dp(a, 210);
        for (float x = step / 2; x < getWidth(); x += step) c.drawLine(x, 0, x, h, grid);
        for (float y = step / 2; y < h; y += step) c.drawLine(0, y, getWidth(), y, grid);
    }

    void refresh() {
        box.removeAllViews();
        cpu = ram = disk = null;
        trace = null;
        running = VmService.SESSIONS.isEmpty() ? null : Ubuntu.root(a);

        LinearLayout top = new LinearLayout(a);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Hud.text(a, "Virtual Machine", 25, Hud.TEXT, 800);
        title.setLetterSpacing(-0.03f);
        title.setAccessibilityHeading(true);
        top.addView(title, Hud.size(a, 0, -2, 1, 0, 0));
        top.addView(Hud.iconButton(a, R.drawable.ic_tune, "Settings", v -> a.showSettings()), Hud.size(a, 48, 48, 0, 0, 0));
        box.addView(top);
        box.addView(Hud.text(a, Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE, 13, Hud.DIM, 400));
        LinearLayout facts = new LinearLayout(a);
        fact(facts, String.valueOf(Machine.deviceCores()), "cores");
        fact(facts, String.format(Locale.US, "%.1f", Machine.deviceRamMb(a) / 1024f), "GB memory");
        fact(facts, String.valueOf(Machine.freeGb(a)), "GB free");
        box.addView(facts, Hud.size(a, -1, -2, 0, 14, 0));

        List<File> all = Ubuntu.machines(a);
        for (File m : all) card(m);
        box.addView(new CodeCard(a), Hud.size(a, -1, -2, 0, 16, 0));
        Button explore = Hud.button(a, R.drawable.ic_code_find, "Explore systems", Hud.ACCENT, true, v -> a.explore());
        box.addView(explore, Hud.size(a, -1, 54, 0, 16, 0));
        boolean room = NewMachine.room(a);
        Button add = Hud.button(a, R.drawable.ic_plus, "New machine", Hud.ACCENT, false, v -> a.newMachine());
        add.setVisibility(room ? VISIBLE : GONE);
        add.setContentDescription("New machine");
        box.addView(add, Hud.size(a, -1, 54, 0, 16, 0));
        tick();
    }

    private void fact(LinearLayout into, String value, String unit) {
        LinearLayout f = Hud.column(a);
        f.addView(Hud.text(a, value, 24, Hud.ACCENT, 700));
        f.addView(Hud.text(a, unit, 12, Hud.DIM, 400));
        into.addView(f, Hud.size(a, 0, -2, 1, 0, 0));
    }

    private void card(File m) {
        boolean on = m.equals(running), own = Engine.runs(m) || Engine.volt(m), desktop = Ubuntu.canHaveDesktop(m) && !own;
        String name = Ubuntu.title(m);
        int colour = Hud.colour(Ubuntu.release(m, "ID"));
        Machine share = Machine.of(a, m);
        LinearLayout card = Hud.column(a);
        int p = Hud.dp(a, 16);
        card.setPadding(p, p, p, p);
        card.setBackground(new Hud.Frame(a, Hud.PANEL, on ? colour : Hud.LINE, 18));

        LinearLayout head = new LinearLayout(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        View badge = new View(a);
        badge.setBackground(Hud.badge(a, name, colour, 46));
        head.addView(badge, Hud.size(a, 46, 46, 0, 0, 0));
        LinearLayout names = Hud.column(a);
        names.addView(Hud.text(a, name, 19, Hud.TEXT, 800));
        names.addView(Hud.text(a, Ubuntu.version(m) + (own ? ", own kernel" : Ubuntu.desktopInstalled(m) ? ", desktop" : ", terminal"), 13, Hud.DIM, 400));
        head.addView(names, Hud.size(a, 0, -2, 1, 0, 14));
        head.addView(Hud.light(a, colour, on), Hud.size(a, 9, 9, 0, 0, 0));
        head.addView(Hud.text(a, on ? "Running" : "Off", 13, on ? colour : Hud.DIM, 700), Hud.size(a, -2, -2, 0, 0, 7));
        card.addView(head);

        Hud.Gauge space = new Hud.Gauge(a, "Storage", colour);
        if (on) {
            card.addView(trace = new Hud.Trace(a, colour), Hud.size(a, -1, 64, 0, 16, 0));
            card.addView(cpu = new Hud.Gauge(a, "Processor", colour), Hud.size(a, -1, -2, 0, 12, 0));
            card.addView(ram = new Hud.Gauge(a, "Memory", colour), Hud.size(a, -1, -2, 0, 12, 0));
            disk = space;
        } else card.addView(Hud.text(a, share.cores() + (share.cores() == 1 ? " core, " : " cores, ") + Machine.gb(share.ramMb()) + " memory", 13, Hud.TEXT, 400), Hud.size(a, -1, -2, 0, 14, 0));
        card.addView(space, Hud.size(a, -1, -2, 0, 12, 0));
        storage(space, m, share);

        if (share.setup().startsWith(Machine.LATER)) {
            Button b = Hud.button(a, R.drawable.ic_bolt, "Finish the setup", Hud.WARN, false, v -> a.use(m, () -> a.showTerminalAndSetup(share.setup())));
            card.addView(b, Hud.size(a, -1, 48, 0, 16, 0));
        }
        if (desktop) {
            LinearLayout looks = new LinearLayout(a);
            boolean phone = Ubuntu.phone(a, m);   // the one used last is the bright one
            Button pc = Hud.button(a, R.drawable.ic_desktop, "Desktop", colour, !phone, v -> a.use(m, () -> a.openDesktop(false)));
            pc.setContentDescription("Open desktop: " + name);
            looks.addView(pc, Hud.size(a, 0, 50, 1, 0, 0));
            Button hand = Hud.button(a, R.drawable.ic_phone, "Phone UI", colour, phone, v -> a.use(m, () -> a.openDesktop(true)));
            hand.setContentDescription("Open phone layout: " + name);
            looks.addView(hand, Hud.size(a, 0, 50, 1, 0, 8));
            card.addView(looks, Hud.size(a, -1, -2, 0, 16, 0));
        }
        LinearLayout row = new LinearLayout(a);
        Button t = Hud.button(a, R.drawable.ic_terminal, "Terminal", colour, !desktop, v -> a.use(m, a::showTerminal));
        t.setContentDescription("Open terminal: " + name);
        row.addView(t, Hud.size(a, 0, 50, 1, 0, 0));
        if (on) row.addView(Hud.iconButton(a, R.drawable.ic_power, "Turn off: " + name, v -> a.turnOff()), Hud.size(a, 44, 50, 0, 0, 4));
        row.addView(Hud.iconButton(a, R.drawable.ic_menu, "More: " + name, v -> more(m, name, colour, share)), Hud.size(a, 44, 50, 0, 0, on ? 0 : 4));
        card.addView(row, Hud.size(a, -1, -2, 0, desktop ? 8 : 16, 0));
        box.addView(card, Hud.size(a, -1, -2, 0, 16, 0));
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
        cpu.set(Math.round(h[h.length - 1] * 100) + "% of " + share.cores() + (share.cores() == 1 ? " core" : " cores"), h[h.length - 1]);
        int limit = Engine.limitMb(running, share);
        ram.set(Machine.gb(Guard.usedMb) + " of " + Machine.gb(limit), Guard.usedMb / (float) limit);
        if (Guard.measured) { Guard.measured = false; storage(disk, running, share); }
        postDelayed(tick, 1000);
    }
}
