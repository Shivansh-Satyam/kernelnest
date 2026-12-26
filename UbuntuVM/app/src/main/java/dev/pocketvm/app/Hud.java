package dev.pocketvm.app;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;

/** The app's look: thin frames with cut corners on pure black, one typeface, and one colour for each kind of system. */
final class Hud {
    // The chosen theme. Set again whenever a screen opens.
    static int INK, PANEL, RAISED, LINE, TEXT, DIM, ACCENT;
    static final int WARN = 0xFFFFB454, BAD = 0xFFFF5D73;

    /** All of them are dark: bright pages wear out an AMOLED screen, and the colours in code are made for dark ones. */
    record Theme(String key, String name, int style, int ink, int panel, int raised, int line, int text, int dim, int accent) {}

    static final Theme[] THEMES = {
            new Theme("neon", "Neon green", R.style.Neon, 0xFF000000, 0xFF080D0F, 0xFF0D1417, 0xFF2E4249, 0xFFF2F8F9, 0xFFB3C3C8, 0xFF2CF6B3),
            new Theme("ocean", "Ocean blue", R.style.Ocean, 0xFF020812, 0xFF081424, 0xFF0E1D33, 0xFF2B4568, 0xFFF0F6FF, 0xFFB2C4DC, 0xFF5CB4FF),
            new Theme("violet", "Violet", R.style.Violet, 0xFF07040F, 0xFF120C20, 0xFF1A122D, 0xFF43335F, 0xFFF7F2FF, 0xFFC6B9DC, 0xFFC79BFF),
            new Theme("amber", "Amber terminal", R.style.Amber, 0xFF080500, 0xFF140E04, 0xFF1D1507, 0xFF4F3D1C, 0xFFFFF4DF, 0xFFD6C29C, 0xFFFFB938),
            new Theme("rose", "Rose", R.style.Rose, 0xFF0B0306, 0xFF190A10, 0xFF240F18, 0xFF5B2C3E, 0xFFFFF1F5, 0xFFDDB7C4, 0xFFFF7FA6),
            new Theme("slate", "Slate grey", R.style.Slate, 0xFF15181C, 0xFF1E2227, 0xFF272C33, 0xFF47505B, 0xFFF4F6F8, 0xFFBDC6CF, 0xFF7FE3D4),
            new Theme("contrast", "High contrast", R.style.Contrast, 0xFF000000, 0xFF000000, 0xFF101010, 0xFFA8A8A8, 0xFFFFFFFF, 0xFFE6E6E6, 0xFFFFEB3B),
    };
    static final int[] SIZES = {85, 100, 115, 130, 150};
    static Theme theme;
    /** How much larger the user wants all text, on top of Android's own setting. */
    static float scale = 1;

    static { wear(THEMES[0]); }

    private static void wear(Theme t) {
        theme = t;
        INK = t.ink; PANEL = t.panel; RAISED = t.raised; LINE = t.line; TEXT = t.text; DIM = t.dim; ACCENT = t.accent;
    }

    static void load(Context c) {
        android.content.SharedPreferences p = Ubuntu.prefs(c);
        String key = p.getString("theme", "neon");
        for (Theme t : THEMES) if (t.key.equals(key)) wear(t);
        scale = p.getInt("text_size", 100) / 100f;
    }

    /** To be called from attachBaseContext, before anything of the screen exists. */
    static void prepare(android.app.Activity a, Context base) {
        load(base);
        android.content.res.Configuration c = new android.content.res.Configuration();
        c.fontScale = base.getResources().getConfiguration().fontScale * scale;
        a.applyOverrideConfiguration(c);
    }

    private Hud() {}

    /** The colour of a system, by the ID in its /etc/os-release, so it is always clear which machine is open. */
    static int colour(String id) {
        return switch (id) {
            case "kali" -> 0xFF4C8DFF;
            case "ubuntu" -> 0xFFFF7A45;
            case "debian" -> 0xFFFF4F8B;
            case "fedora", "arch", "archarm" -> 0xFF35C6FF;
            default -> ACCENT;
        };
    }

    static int dp(Context c, float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics())); }

    static int fade(int colour, int alpha) { return colour & 0xFFFFFF | alpha << 24; }

    /** weight: 400, 700 or 800. */
    static Typeface font(Context c, int weight) { return c.getResources().getFont(weight >= 800 ? R.font.mono_extrabold : weight >= 700 ? R.font.mono_bold : R.font.mono_regular); }

    /** Small text is what made the app hard to read, so nothing meant for reading comes out below 14, and running text at 16 to 17. */
    static float readable(float sp) { return sp >= 22 ? sp : sp > 14 ? sp + 2 : sp + 3; }

    static TextView text(Context c, CharSequence s, float sp, int colour, int weight) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(readable(sp));
        t.setTextColor(colour);
        t.setTypeface(font(c, weight));
        return t;
    }

    /** A small label over a group. */
    static TextView label(Context c, String s, int colour) {
        TextView t = text(c, s.toUpperCase(Locale.ROOT), 12, colour, 700);
        t.setLetterSpacing(0.08f);
        t.setAccessibilityHeading(true);
        return t;
    }

    static ImageView icon(Context c, int drawable, int colour) {
        ImageView i = new ImageView(c);
        i.setImageResource(drawable);
        i.setImageTintList(ColorStateList.valueOf(colour));
        i.setScaleType(ImageView.ScaleType.CENTER);
        return i;
    }

    /** An icon that is a button. The description is what screen readers say. */
    static ImageView iconButton(Context c, int drawable, String description, View.OnClickListener l) {
        ImageView i = icon(c, drawable, TEXT);
        i.setContentDescription(description);
        i.setBackground(new RippleDrawable(ColorStateList.valueOf(0x4DFFFFFF), null, null));
        i.setOnClickListener(v -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); l.onClick(v); });
        return i;
    }

    /** Filled buttons are for the one main action of a screen or card. */
    static Button button(Context c, int icon, String label, int colour, boolean filled, View.OnClickListener l) {
        Button b = new Button(c, null, 0, 0);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(readable(14));
        b.setTypeface(font(c, 700));
        b.setGravity(Gravity.CENTER);
        b.setSingleLine();
        b.setClickable(true);
        b.setFocusable(true);
        b.setPadding(dp(c, 8), 0, dp(c, 8), 0);
        paint(b, colour, filled);
        if (icon != 0) {
            Drawable d = c.getDrawable(icon).mutate();
            d.setTint(filled ? 0xFF000000 : colour);
            // Inside the text, because a button's own icon would stick to its left edge. The inset is the gap between the two.
            Drawable spaced = new android.graphics.drawable.InsetDrawable(d, 0, 0, dp(c, 8), 0);
            spaced.setBounds(0, 0, dp(c, 28), dp(c, 20));
            android.text.SpannableString t = new android.text.SpannableString("i" + label);
            t.setSpan(new android.text.style.ImageSpan(spaced, android.text.style.ImageSpan.ALIGN_CENTER), 0, 1, 0);
            b.setText(t);
            b.setContentDescription(label);
        }
        b.setOnClickListener(l);
        return b;
    }

    static void paint(Button b, int colour, boolean filled) {
        Context c = b.getContext();
        b.setTextColor(filled ? 0xFF000000 : colour);
        b.setBackground(press(c, new Frame(c, filled ? colour : PANEL, filled ? colour : fade(colour, 0x80), 8), 8));
    }

    static Drawable press(Context c, Drawable d, float cut) { return new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), d, new Frame(c, 0xFFFFFFFF, 0xFFFFFFFF, cut)); }

    /** The background of something that can be chosen. */
    static Drawable choice(Context c, int colour) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_checked}, new Frame(c, mix(colour, 0.13f), colour, 10));
        s.addState(new int[0], new Frame(c, PANEL, LINE, 10));
        return press(c, s, 10);
    }

    /** The colour, darkened towards black. */
    static int mix(int colour, float part) {
        return 0xFF000000 | Math.round((colour >> 16 & 255) * part) << 16 | Math.round((colour >> 8 & 255) * part) << 8 | Math.round((colour & 255) * part);
    }

    static void style(Switch s, int colour) {
        Context c = s.getContext();
        int[][] states = {{android.R.attr.state_checked}, {}};
        GradientDrawable thumb = new GradientDrawable(), track = new GradientDrawable();
        thumb.setColor(new ColorStateList(states, new int[]{colour, 0xFF5B6E75}));
        thumb.setSize(dp(c, 24), dp(c, 24));
        thumb.setStroke(dp(c, 5), 0);   // room between the block and its frame
        track.setColor(new ColorStateList(states, new int[]{mix(colour, 0.2f), PANEL}));
        track.setStroke(dp(c, 1), new ColorStateList(states, new int[]{colour, 0xFF3A4A50}));
        track.setSize(dp(c, 46), dp(c, 24));
        s.setThumbDrawable(new android.graphics.drawable.InsetDrawable(thumb, 0));
        s.setTrackDrawable(track);
        s.setThumbTintList(null);
        s.setTrackTintList(null);
        s.setSwitchMinWidth(dp(c, 46));
        s.setSwitchPadding(dp(c, 14));
        s.setShowText(false);
    }

    static LinearLayout column(Context c) { LinearLayout l = new LinearLayout(c); l.setOrientation(LinearLayout.VERTICAL); return l; }

    static LinearLayout.LayoutParams size(Context c, float w, float h, float weight, float top, float left) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w < 0 ? (int) w : dp(c, w), h < 0 ? (int) h : dp(c, h), weight);
        p.topMargin = dp(c, top);
        p.leftMargin = dp(c, left);
        return p;
    }

    /** A panel whose top left and bottom right corners are cut off. */
    static final class Frame extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final float cut;

        Frame(Context c, int fill, int line, float cut) {
            this.fill.setColor(fill);
            this.line.setColor(line);
            this.line.setStyle(Paint.Style.STROKE);
            this.line.setStrokeWidth(dp(c, 1));
            this.cut = dp(c, cut);
        }

        @Override protected void onBoundsChange(Rect r) {
            float h = line.getStrokeWidth() / 2, a = r.left + h, b = r.top + h, x = r.right - h, y = r.bottom - h;
            path.reset();
            path.moveTo(a + cut, b); path.lineTo(x, b); path.lineTo(x, y - cut); path.lineTo(x - cut, y); path.lineTo(a, y); path.lineTo(a, b + cut);
            path.close();
        }

        @Override public void draw(Canvas c) { c.drawPath(path, fill); c.drawPath(path, line); }
        @Override public void setAlpha(int a) { fill.setAlpha(a); line.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter f) { fill.setColorFilter(f); line.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** A bar of blocks, some of them lit. Progress bars and sliders use it as well. */
    static final class Blocks extends Drawable {
        private final Paint paint = new Paint();
        private final int colour, height, gap;
        private final boolean levels;
        int count;
        private float lit;

        /** levels: follows the progress of the bar it belongs to, instead of set(). */
        Blocks(Context c, int colour, int count, float height, boolean levels) { this.colour = colour; this.count = count; this.height = dp(c, height); gap = dp(c, 3); this.levels = levels; }

        void set(float part) { lit = part; invalidateSelf(); }

        @Override protected boolean onLevelChange(int level) { if (levels) set(level / 10000f); return levels; }
        @Override public int getIntrinsicHeight() { return height; }

        @Override public void draw(Canvas c) {
            Rect r = getBounds();
            float w = (r.width() + gap) / (float) count, top = r.exactCenterY() - height / 2f;
            int on = Math.round(lit * count);
            if (lit > 0 && on == 0) on = 1;
            for (int i = 0; i < count; i++) {
                paint.setColor(i < on ? colour : LINE);
                c.drawRect(r.left + i * w, top, r.left + (i + 1) * w - gap, top + height, paint);
            }
        }

        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(ColorFilter f) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** One reading, such as CPU, with a bar of blocks under it. */
    static final class Gauge extends LinearLayout {
        private final TextView value;
        private final Blocks blocks;
        private final String name;
        private ValueAnimator move;
        private float shown;

        Gauge(Context c, String name, int colour) {
            super(c);
            this.name = name;
            setOrientation(VERTICAL);
            LinearLayout top = new LinearLayout(c);
            top.addView(text(c, name, 13, DIM, 400), size(c, 0, -2, 1, 0, 0));
            value = text(c, "", 13, TEXT, 700);
            top.addView(value);
            addView(top);
            View bar = new View(c);
            blocks = new Blocks(c, colour, 28, 7, false);
            bar.setBackground(blocks);
            addView(bar, size(c, -1, 7, 0, 6, 0));
        }

        void set(String text, float part) {
            value.setText(text);
            setContentDescription(name + " " + text);
            if (move != null) move.cancel();
            move = ValueAnimator.ofFloat(shown, Math.max(0, Math.min(1, part)));
            move.setDuration(400);
            move.addUpdateListener(a -> blocks.set(shown = (float) a.getAnimatedValue()));
            move.start();
        }
    }

    /** The last minute of processor use, like the trace of an oscilloscope. */
    static final class Trace extends View {
        private final Paint grid = new Paint(), line = new Paint(Paint.ANTI_ALIAS_FLAG), under = new Paint();
        private final Path path = new Path(), area = new Path();
        private final int colour;
        private float[] v = new float[0];

        Trace(Context c, int colour) {
            super(c);
            this.colour = colour;
            grid.setColor(0xFF111B1F);
            grid.setStrokeWidth(dp(c, 1));
            line.setColor(colour);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(dp(c, 1.6f));
            line.setStrokeJoin(Paint.Join.ROUND);
            line.setShadowLayer(dp(c, 5), 0, 0, fade(colour, 0xB0));
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void set(float[] values) { v = values; invalidate(); }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) { under.setShader(new LinearGradient(0, 0, 0, h, fade(colour, 0x48), fade(colour, 0), Shader.TileMode.CLAMP)); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), pad = line.getStrokeWidth() * 2;
            for (int i = 0; i <= 12; i++) { float x = Math.min(w - 1, i * w / 12); c.drawLine(x, 0, x, h, grid); }
            for (int i = 0; i <= 3; i++) { float y = Math.min(h - 1, i * h / 3); c.drawLine(0, y, w, y, grid); }
            path.reset();
            if (v.length < 2) { path.moveTo(0, h - pad); path.lineTo(w, h - pad); }
            else for (int i = 0; i < v.length; i++) {
                float x = i * w / (v.length - 1), y = h - pad - v[i] * (h - 2 * pad);
                if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
            }
            area.set(path);
            area.lineTo(w, h); area.lineTo(0, h); area.close();
            c.drawPath(area, under);
            c.drawPath(path, line);
        }
    }

    /** The first letter of a system in its colour, followed by a cursor. */
    static Drawable badge(Context c, String name, int colour, float size) {
        Frame frame = new Frame(c, mix(colour, 0.16f), colour, 6);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(font(c, 800));
        p.setTextSize(dp(c, size * 0.46f));
        p.setColor(colour);
        p.setTextAlign(Paint.Align.CENTER);
        String s = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT) + "_";
        return new Drawable() {
            @Override protected void onBoundsChange(Rect r) { frame.setBounds(r); }
            @Override public void draw(Canvas v) { frame.draw(v); Rect r = getBounds(); v.drawText(s, r.exactCenterX(), r.exactCenterY() - (p.ascent() + p.descent()) / 2, p); }
            @Override public int getIntrinsicWidth() { return dp(c, size); }
            @Override public int getIntrinsicHeight() { return dp(c, size); }
            @Override public void setAlpha(int a) { }
            @Override public void setColorFilter(ColorFilter f) { }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    /** A small square light. It breathes while the machine runs, unless the user turned animations off. */
    static View light(Context c, int colour, boolean on) {
        View v = new View(c);
        GradientDrawable d = new GradientDrawable();
        d.setColor(on ? colour : 0);
        d.setStroke(dp(c, 1), on ? colour : DIM);
        v.setBackground(d);
        if (on && ValueAnimator.areAnimatorsEnabled()) {
            ObjectAnimator a = ObjectAnimator.ofFloat(v, View.ALPHA, 1, 0.35f);
            a.setDuration(900);
            a.setRepeatMode(ValueAnimator.REVERSE);
            a.setRepeatCount(ValueAnimator.INFINITE);
            v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View x) { a.start(); }
                @Override public void onViewDetachedFromWindow(View x) { a.cancel(); }
            });
        }
        return v;
    }
}
