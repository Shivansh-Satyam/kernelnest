package dev.pocketvm.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.Configuration;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.function.Predicate;

/** A panel of choices that slides up from the bottom, used for every menu. */
final class Sheet {
    private final Activity a;
    private final Dialog d;
    private final LinearLayout box;
    private final int colour, columns;
    private final boolean list;
    private LinearLayout row;
    private int group, place;   // a section is a group with its own colour; without sections, the icons only differ by a shade

    Sheet(Activity a, String title, String detail, int colour) {
        this.a = a;
        this.colour = colour;
        boolean wide = a.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        boolean large = a.getResources().getConfiguration().fontScale > 1.2f;   // two words beside each other would be broken in the middle
        list = !wide && !(a instanceof DesktopActivity);   // over a desktop there is little room, so its menu uses tiles
        columns = list ? 1 : large ? wide ? 2 : 1 : wide ? 4 : 2;
        d = new Dialog(a, R.style.Sheet);
        box = Hud.column(a);
        int p = Hud.dp(a, 14);
        box.setPadding(p, p, p, p);
        box.setBackground(new Hud.Frame(a, Hud.PANEL, Hud.LINE, 20));
        LinearLayout head = new LinearLayout(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Hud.text(a, title, 17, colour, 800), Hud.size(a, 0, -2, 1, 0, 6));
        TextView t = Hud.text(a, detail, 12, Hud.DIM, 400);
        head.addView(t);
        box.addView(head, Hud.size(a, -1, -2, 0, 0, 0));
        ScrollView s = new ScrollView(a);
        s.addView(box);
        d.setContentView(s);
        Window w = d.getWindow();
        w.setGravity(Gravity.BOTTOM);
        w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        w.getDecorView().setPadding(Hud.dp(a, 8), 0, Hud.dp(a, 8), Hud.dp(a, 8));
    }

    Sheet item(int icon, String label, Runnable r) { return item(icon, label, false, r); }

    /** A row or tile; lit ones are switched on or chosen. In a list, what follows a colon stands at the end of its row. */
    Sheet item(int icon, String label, boolean lit, Runnable r) {
        LinearLayout t = new LinearLayout(a);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(Hud.dp(a, 10), Hud.dp(a, 8), Hud.dp(a, 2), Hud.dp(a, 8));
        t.setMinimumHeight(Hud.dp(a, 54));
        t.setBackground(Hud.press(a, new Hud.Frame(a, lit ? Hud.mix(colour, 0.14f) : list ? Hud.PANEL : Hud.RAISED, lit ? colour : list ? Hud.PANEL : Hud.RAISED, 12), 12));
        t.addView(Hud.icon(a, icon, lit ? colour : tint(icon)), Hud.size(a, 24, 24, 0, 0, 0));
        int colon = list ? label.indexOf(": ") : -1;
        t.addView(Hud.text(a, colon < 0 ? label : label.substring(0, colon), 13, Hud.TEXT, 400), Hud.size(a, colon < 0 ? 0 : -2, -2, colon < 0 ? 1 : 0, 0, list ? 16 : 8));
        if (colon >= 0) {
            TextView now = Hud.text(a, label.substring(colon + 2), 12, Hud.DIM, 400);
            now.setGravity(Gravity.END);
            t.addView(now, Hud.size(a, 0, -2, 1, 0, 12));
            t.setPadding(t.getPaddingLeft(), t.getPaddingTop(), Hud.dp(a, 14), t.getPaddingBottom());
        }
        t.setContentDescription(label);
        t.setSelected(lit);
        t.setStateListAnimator(Hud.push(t));
        t.setOnClickListener(v -> { d.dismiss(); r.run(); });
        if (row == null || row.getChildCount() == columns) { fill(); row = new LinearLayout(a); box.addView(row, Hud.size(a, -1, -2, 0, list ? 2 : 8, 0)); }
        row.addView(t, Hud.size(a, 0, -1, 1, 0, row.getChildCount() == 0 ? 0 : 8));
        return this;
    }

    /** Empty places at the end of a row, so that its tiles are as wide as those above. As high as the row, or else they would set its height. */
    private void fill() {
        while (row != null && row.getChildCount() < columns) row.addView(new android.widget.Space(a), Hud.size(a, 0, -1, 1, 0, 8));
        row = null;
    }

    private int tint(int icon) { return icon == R.drawable.ic_trash || icon == R.drawable.ic_power ? Hud.BAD : group > 0 ? Hud.hue(group) : Hud.shade(colour, place++ % 5); }

    Sheet heading(String s) { fill(); group++; box.addView(Hud.label(a, s, Hud.hue(group)), Hud.size(a, -1, -2, 0, 16, 6)); return this; }

    /** A setting with an explanation. The change decides whether the switch may stay as it is. */
    Sheet toggle(int icon, String label, String detail, boolean on, Predicate<Boolean> change) {
        fill();
        LinearLayout t = new LinearLayout(a);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.addView(Hud.icon(a, icon, tint(icon)), Hud.size(a, 24, 24, 0, 0, 10));
        Switch s = new Switch(a);
        Hud.style(s, group > 0 ? Hud.hue(group) : colour);
        s.setText(NewMachine.twoLines(label, detail));
        s.setTextColor(Hud.TEXT);
        s.setChecked(on);
        s.setMinHeight(Hud.dp(a, 56));
        boolean[] back = {false};
        s.setOnCheckedChangeListener((v, x) -> { if (back[0] || change.test(x)) return; back[0] = true; v.setChecked(!x); back[0] = false; });
        t.addView(s, Hud.size(a, 0, -2, 1, 0, 16));
        box.addView(t, Hud.size(a, -1, -2, 0, 8, 0));
        return this;
    }

    /** A theme, with its own colours beside its name. */
    Sheet theme(Hud.Theme t, boolean lit, Runnable r) {
        item(R.drawable.ic_light, t.name(), lit, r);
        LinearLayout i = (LinearLayout) row.getChildAt(row.getChildCount() - 1);
        i.removeViewAt(0);
        View v = new View(a);
        v.setBackground(new Hud.Swatch(a, t));
        i.addView(v, 0, Hud.size(a, 60, 26, 0, 0, 0));
        return this;
    }

    /** One of several, of which exactly one applies. */
    Sheet option(String label, String detail, boolean lit, Runnable r) { return option(null, label, detail, lit, r); }

    Sheet option(android.graphics.drawable.Drawable logo, String label, String detail, boolean lit, Runnable r) {
        fill();
        LinearLayout t = new LinearLayout(a);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(Hud.dp(a, 14), Hud.dp(a, 11), Hud.dp(a, 14), Hud.dp(a, 12));
        t.setBackground(Hud.press(a, new Hud.Frame(a, lit ? Hud.mix(colour, 0.14f) : Hud.RAISED, lit ? colour : Hud.RAISED, 12), 12));
        if (logo != null) { View v = new View(a); v.setBackground(logo); t.addView(v, Hud.size(a, 40, 40, 0, 0, 0)); }
        t.addView(Hud.text(a, NewMachine.twoLines(label, detail), 13, Hud.TEXT, 400), Hud.size(a, 0, -2, 1, 0, logo == null ? 0 : 14));
        if (lit) t.addView(Hud.icon(a, R.drawable.ic_check, colour), Hud.size(a, 24, 24, 0, 0, 12));
        t.setContentDescription(label + ". " + detail);
        t.setSelected(lit);
        t.setStateListAnimator(Hud.push(t));
        t.setOnClickListener(v -> { d.dismiss(); r.run(); });
        box.addView(t, Hud.size(a, -1, -2, 0, 8, 0));
        return this;
    }

    /** An explanation under the choices. */
    Sheet note(String s) { fill(); box.addView(Hud.text(a, s, 12, Hud.DIM, 400), Hud.size(a, -1, -2, 0, 12, 0)); return this; }

    void close() { d.dismiss(); }

    void show() {
        fill();
        Window w = d.getWindow();
        boolean full = a instanceof DesktopActivity;
        // Over the desktop Android's own bars must stay hidden. They would come back if the panel took the focus while opening.
        if (full) w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        for (int i = 1; i < box.getChildCount(); i++) Hud.enter(box.getChildAt(i), i);
        d.show();
        if (!full) return;
        WindowInsetsController c = w.getInsetsController();
        if (c != null) { c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE); c.hide(WindowInsets.Type.systemBars()); }
        w.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
    }
}
