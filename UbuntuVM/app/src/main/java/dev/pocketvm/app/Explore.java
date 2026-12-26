package dev.pocketvm.app;

import android.annotation.SuppressLint;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Every system that can be installed, to look around in. Also while all places are in use. */
@SuppressLint("ViewConstructor")
final class Explore extends ScrollView {
    private final MainActivity a;
    private final LinearLayout box, more;
    private final List<String> here = new ArrayList<>();

    Explore(MainActivity a) {
        super(a);
        this.a = a;
        for (File m : Ubuntu.machines(a)) here.add(m.getName());
        box = Hud.column(a);
        box.setPadding(Hud.dp(a, 16), Hud.dp(a, 10), Hud.dp(a, 16), Hud.dp(a, 24));
        addView(box);
        LinearLayout top = new LinearLayout(a);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(Hud.iconButton(a, R.drawable.ic_back, "Back", v -> a.showHome()), Hud.size(a, 48, 48, 0, 0, 0));
        TextView title = Hud.text(a, "Explore", 25, Hud.TEXT, 800);
        title.setAccessibilityHeading(true);
        top.addView(title, Hud.size(a, 0, -2, 1, 0, 6));
        box.addView(top);
        int used = NewMachine.used(a);
        box.addView(Hud.text(a, "Every system you can install. " + used + " of " + NewMachine.limit(a) + " places in use, " + Machine.freeGb(a) + " GB free.", 13, Hud.DIM, 400), Hud.size(a, -1, -2, 0, 6, 0));
        heading(box, "Start here");
        row(box, new NewMachine.Choice("Kali Linux", "Security tools, desktop and phone screen. About 80 MB.", "os-kali-current", Installer.latest("Kali", "current"), true, true));
        row(box, new NewMachine.Choice("Ubuntu 24.04 LTS", "Stable, desktop and phone screen. Works without internet.", "ubuntu", Installer.BUNDLED, true, false));
        if (Engine.included(a)) row(box, new NewMachine.Choice("Volt", "Our own small Linux with its own kernel. It does not take one of the places.", "os-volt", Engine.VOLT, false, false));
        more = Hud.column(a);
        box.addView(more);
        load();
        heading(box, "Your own");
        box.addView(Hud.button(a, R.drawable.ic_folder, "From an ISO or image file", Hud.ACCENT, false, v -> {
            if (NewMachine.full(a)) a.install(new NewMachine.Choice("a system from a file", "", "", null, true, false)); else { a.newMachine(); a.pickFile(); }
        }), Hud.size(a, -1, 54, 0, 4, 0));
    }

    private void load() {
        more.removeAllViews();
        more.addView(Hud.text(a, "Getting the full list\u2026", 13, Hud.DIM, 400), Hud.size(a, -1, -2, 0, 24, 0));
        new Thread(() -> {
            List<NewMachine.Choice> ubuntu = new ArrayList<>(), other = new ArrayList<>();
            try { ubuntu.addAll(MainActivity.ubuntus(a)); } catch (Exception e) { Log.w("KernelNest", "list", e); }
            try { other.addAll(MainActivity.others(a)); } catch (Exception e) { Log.w("KernelNest", "list", e); }
            a.runOnUiThread(() -> {
                if (!isAttachedToWindow()) return;
                more.removeAllViews();
                if (!other.isEmpty()) heading(more, "Other systems");
                for (NewMachine.Choice c : other) row(more, c);
                if (!ubuntu.isEmpty()) heading(more, "Every Ubuntu version");
                for (NewMachine.Choice c : ubuntu) row(more, c);
                if (!ubuntu.isEmpty() && !other.isEmpty()) return;
                more.addView(Hud.text(a, "The list could not be loaded completely. Check the internet connection.", 13, Hud.WARN, 400), Hud.size(a, -1, -2, 0, 24, 0));
                more.addView(Hud.button(a, R.drawable.ic_update, "Try again", Hud.ACCENT, false, v -> load()), Hud.size(a, -1, 50, 0, 10, 0));
            });
        }, "explore").start();
    }

    private int sections;
    private void heading(LinearLayout to, String s) { to.addView(Hud.label(a, s, Hud.hue(++sections - 1)), Hud.size(a, -1, -2, 0, 26, 0)); }

    private void row(LinearLayout to, NewMachine.Choice c) {
        LinearLayout r = new LinearLayout(a);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Hud.dp(a, 12), Hud.dp(a, 12), Hud.dp(a, 12), Hud.dp(a, 12));
        r.setBackground(new Hud.Frame(a, Hud.PANEL, Hud.LINE, 10, Hud.hue(Math.max(0, sections - 1))));
        View badge = new View(a);
        badge.setBackground(Hud.badge(a, c.name(), c.name(), c.brand(), 40));
        r.addView(badge, Hud.size(a, 40, 40, 0, 0, 0));
        LinearLayout words = Hud.column(a);
        words.addView(Hud.text(a, c.name(), 15, Hud.TEXT, 700));
        words.addView(Hud.text(a, c.detail() + (c.desktop() || c.source() == Engine.VOLT ? "" : " Terminal only."), 11, Hud.DIM, 400));
        r.addView(words, Hud.size(a, 0, -2, 1, 0, 12));
        boolean have = here.contains(c.folder());
        Button b = Hud.button(a, 0, have ? "Installed" : "Get", have ? Hud.DIM : Hud.ACCENT, false, v -> a.install(c));
        b.setEnabled(!have);
        if (have) b.setBackground(null);
        b.setContentDescription((have ? "Installed: " : "Get ") + c.name());
        r.addView(b, Hud.size(a, -2, 48, 0, 0, 10));
        to.addView(r, Hud.size(a, -1, -2, 0, 8, 0));
    }
}
