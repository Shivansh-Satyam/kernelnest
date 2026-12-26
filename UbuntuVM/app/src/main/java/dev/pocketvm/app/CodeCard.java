package dev.pocketvm.app;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.view.Gravity;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.List;

/** The code editor on the first screen, with the files that were open last. */
@SuppressLint("ViewConstructor")
final class CodeCard extends LinearLayout {
    CodeCard(MainActivity a) {
        super(a);
        setOrientation(VERTICAL);
        int p = Hud.dp(a, 16);
        setPadding(p, p, p, p);
        setBackground(Hud.press(a, new Hud.Frame(a, Hud.PANEL, Hud.LINE, 18, Hud.hue(2)), 18));
        setOnClickListener(v -> Code.open(a, null));
        setContentDescription("Code");
        LinearLayout head = new LinearLayout(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        android.widget.ImageView badge = Hud.icon(a, R.drawable.ic_code_brackets, Hud.hue(2));
        badge.setBackground(new Hud.Frame(a, Hud.mix(Hud.hue(2), 0.22f), Hud.hue(2), 8));
        head.addView(badge, Hud.size(a, 44, 44, 0, 0, 0));
        LinearLayout names = Hud.column(a);
        names.addView(Hud.text(a, "Code", 17, Hud.TEXT, 700));
        names.addView(Hud.text(a, "Write and run programs", 13, Hud.DIM, 400));
        head.addView(names, Hud.size(a, 0, -2, 1, 0, 14));
        addView(head);
        List<File> last = Code.recent(a);
        if (!last.isEmpty()) {
            LinearLayout chips = new LinearLayout(a);
            HorizontalScrollView s = new HorizontalScrollView(a);
            s.setHorizontalScrollBarEnabled(false);
            s.setHorizontalFadingEdgeEnabled(true);
            s.addView(chips);
            Languages.all(a);
            for (File f : last.subList(0, Math.min(6, last.size()))) {
                TextView t = Hud.text(a, f.getName(), 13, Hud.TEXT, 400);
                t.setSingleLine();
                t.setMaxWidth(Hud.dp(a, 180));
                t.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                t.setGravity(Gravity.CENTER);
                t.setPadding(Hud.dp(a, 12), 0, Hud.dp(a, 12), 0);
                t.setBackground(Hud.press(a, new Hud.Frame(a, Hud.RAISED, Hud.LINE, 8), 8));
                t.setContentDescription("Open " + f.getName());
                Languages.Language l = Languages.of(a, f);
                if (l != null) {
                    t.setCompoundDrawablesRelativeWithIntrinsicBounds(l.badge(a, 24), null, null, null);
                    t.setCompoundDrawablePadding(Hud.dp(a, 8));
                    t.setPadding(Hud.dp(a, 8), 0, Hud.dp(a, 12), 0);
                }
                t.setOnClickListener(v -> Code.open(a, f));
                chips.addView(t, Hud.size(a, -2, 42, 0, 0, chips.getChildCount() == 0 ? 0 : 8));
            }
            addView(s, Hud.size(a, -1, -2, 0, 14, 0));
        }
        LinearLayout row = new LinearLayout(a);
        row.addView(Hud.button(a, 0, last.isEmpty() ? "Begin" : "Open", Hud.hue(2), false, v -> Code.open(a, null)), Hud.size(a, 0, 50, 1, 0, 0));
        row.addView(Hud.button(a, 0, "New file", Hud.shade(Hud.hue(2), 1), false, v -> a.startActivity(new Intent(a, CodeActivity.class).putExtra("new", "file"))), Hud.size(a, 0, 50, 1, 0, 8));
        addView(row, Hud.size(a, -1, -2, 0, 14, 0));
        addView(Hud.button(a, R.drawable.ic_box, "Languages", Hud.shade(Hud.hue(2), 2), false, v -> StoreActivity.open(a, null)), Hud.size(a, -1, 50, 0, 8, 0));
    }
}
