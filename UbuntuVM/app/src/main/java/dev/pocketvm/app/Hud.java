package dev.pocketvm.app;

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

/** The app's look: quiet dark surfaces, the phone's own typeface, and a single accent colour that only marks what matters. */
final class Hud {
    // The chosen theme. Set again whenever a screen opens.
    static int INK, PANEL, RAISED, LINE, TEXT, DIM, ACCENT;
    /** On the accent. */
    static final int ON = 0xFF0B0D0F;
    static final int WARN = 0xFFE5B567, BAD = 0xFFEF7683;

    /** All of them are dark: bright pages wear out an AMOLED screen, and the colours in code are made for dark ones. */
    record Theme(String key, String name, int style, int ink, int panel, int raised, int line, int text, int dim, int accent) {}

    static final Theme[] THEMES = {
            new Theme("neon", "Graphite", R.style.Neon, 0xFF0B0D0F, 0xFF15181B, 0xFF1F2327, 0xFF2B3036, 0xFFECEFF1, 0xFF9DA7B0, 0xFF4FD1A5),
            new Theme("ocean", "Midnight", R.style.Ocean, 0xFF0A0D13, 0xFF131822, 0xFF1C2330, 0xFF293243, 0xFFEBEFF5, 0xFF9AA6B8, 0xFF6EA8FE),
            new Theme("violet", "Dusk", R.style.Violet, 0xFF0D0C12, 0xFF181620, 0xFF22202D, 0xFF322E40, 0xFFEFEDF4, 0xFFA8A3B8, 0xFFB39DF5),
            new Theme("amber", "Sand", R.style.Amber, 0xFF0E0D0B, 0xFF1A1815, 0xFF25221E, 0xFF36322B, 0xFFF1EEE8, 0xFFADA698, 0xFFE0B060),
            new Theme("rose", "Rosewood", R.style.Rose, 0xFF100C0D, 0xFF1C1718, 0xFF282122, 0xFF3A3032, 0xFFF3EDEE, 0xFFB3A4A7, 0xFFEC8FA6),
            new Theme("slate", "Slate", R.style.Slate, 0xFF171A1E, 0xFF21252A, 0xFF2C3138, 0xFF3D444D, 0xFFEEF1F4, 0xFFA9B3BD, 0xFF7CC7D9),
            new Theme("contrast", "High contrast", R.style.Contrast, 0xFF000000, 0xFF000000, 0xFF141414, 0xFFA8A8A8, 0xFFFFFFFF, 0xFFE6E6E6, 0xFFFFEB3B),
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

    /** The colour of a system, by the ID in its /etc/os-release. Only for its badge: everything else keeps to the accent. */
    static int brand(String id) {
        return switch (id) {
            case "kali" -> 0xFF6F9BEF;
            case "ubuntu" -> 0xFFE58A63;
            case "debian" -> 0xFFDD6F92;
            case "fedora", "arch", "archarm" -> 0xFF62AEDB;
            default -> ACCENT;
        };
    }

    static int dp(Context c, float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics())); }

    static int fade(int colour, int alpha) { return colour & 0xFFFFFF | alpha << 24; }

    /** weight: 400, 700 or 800. */
    static Typeface font(int weight) { return weight < 700 ? Typeface.SANS_SERIF : Typeface.create(Typeface.SANS_SERIF, weight >= 800 ? 700 : 600, false); }

    /** For code and terminals. */
    static Typeface mono(Context c, int weight) { return c.getResources().getFont(weight >= 800 ? R.font.mono_extrabold : weight >= 700 ? R.font.mono_bold : R.font.mono_regular); }

    /** Small text is what made the app hard to read, so nothing meant for reading comes out below 14, and running text at 16 to 17. */
    static float readable(float sp) { return sp >= 22 ? sp : sp > 14 ? sp + 2 : sp + 3; }

    static TextView text(Context c, CharSequence s, float sp, int colour, int weight) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(readable(sp));
        t.setTextColor(colour);
        t.setTypeface(font(weight));
        return t;
    }

    /** A small label over a group. */
    static TextView label(Context c, String s, int colour) {
        TextView t = text(c, s, 13, colour, 700);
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
        i.setBackground(new RippleDrawable(ColorStateList.valueOf(0x26FFFFFF), null, null));
        i.setOnClickListener(v -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); l.onClick(v); });
        return i;
    }

    /** Filled buttons are for the one main action of a screen or card. */
    static Button button(Context c, int icon, String label, int colour, boolean filled, View.OnClickListener l) {
        Button b = new Button(c, null, 0, 0);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(readable(14));
        b.setTypeface(font(700));
        b.setGravity(Gravity.CENTER);
        b.setSingleLine();
        b.setClickable(true);
        b.setFocusable(true);
        b.setPadding(dp(c, 8), 0, dp(c, 8), 0);
        paint(b, colour, filled);
        if (icon != 0) {
            Drawable d = c.getDrawable(icon).mutate();
            d.setTint(filled ? ON : quiet(colour));
            // Inside the text, because a button's own icon would stick to its left edge. The inset is the gap between the two.
            Drawable spaced = new android.graphics.drawable.InsetDrawable(d, 0, dp(c, 2), dp(c, 8), 0);   // and a little lower, level with the letters
            spaced.setBounds(0, 0, dp(c, 28), dp(c, 22));
            android.text.SpannableString t = new android.text.SpannableString("i" + label);
            t.setSpan(new android.text.style.ImageSpan(spaced, android.text.style.ImageSpan.ALIGN_CENTER), 0, 1, 0);
            b.setText(t);
            b.setContentDescription(label);
        }
        b.setOnClickListener(l);
        return b;
    }

    /** Other buttons are plain. Only warnings keep their colour, so that they stand out. */
    private static int quiet(int colour) { return colour == WARN || colour == BAD || colour == DIM ? colour : TEXT; }

    static void paint(Button b, int colour, boolean filled) {
        Context c = b.getContext();
        b.setTextColor(filled ? ON : quiet(colour));
        b.setBackground(press(c, new Frame(c, filled ? colour : RAISED, filled ? colour : theme.key.equals("contrast") ? LINE : RAISED, 12), 12));
    }

    static Drawable press(Context c, Drawable d, float cut) { return new RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), d, new Frame(c, 0xFFFFFFFF, 0xFFFFFFFF, cut)); }

    /** The background of something that can be chosen. */
    static Drawable choice(Context c, int colour) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_checked}, new Frame(c, mix(colour, 0.10f), colour, 12));
        s.addState(new int[0], new Frame(c, PANEL, LINE, 12));
        return press(c, s, 12);
    }

    /** A part of the colour over the surface of a panel. */
    static int mix(int colour, float part) {
        int c = 0xFF;
        for (int i = 16; i >= 0; i -= 8) c = c << 8 | Math.round((colour >> i & 255) * part + (PANEL >> i & 255) * (1 - part));
        return c;
    }

    static void style(Switch s, int colour) {
        Context c = s.getContext();
        int[][] states = {{android.R.attr.state_checked}, {}};
        GradientDrawable thumb = new GradientDrawable(), track = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(new ColorStateList(states, new int[]{ON, DIM}));
        thumb.setSize(dp(c, 28), dp(c, 28));
        thumb.setStroke(dp(c, 5), 0);   // room between the knob and its track
        track.setCornerRadius(dp(c, 14));
        track.setColor(new ColorStateList(states, new int[]{colour, RAISED}));
        track.setStroke(dp(c, 1), new ColorStateList(states, new int[]{colour, LINE}));
        track.setSize(dp(c, 48), dp(c, 28));
        s.setThumbDrawable(new android.graphics.drawable.InsetDrawable(thumb, 0));
        s.setTrackDrawable(track);
        s.setThumbTintList(null);
        s.setTrackTintList(null);
        s.setSwitchMinWidth(dp(c, 48));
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

    /** A panel with round corners. */
    static final class Frame extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float radius, half;

        Frame(Context c, int fill, int line, float radius) {
            this.fill.setColor(fill);
            this.line.setColor(line);
            this.line.setStyle(Paint.Style.STROKE);
            this.line.setStrokeWidth(dp(c, 1));
            half = this.line.getStrokeWidth() / 2;
            this.radius = dp(c, radius);
        }

        @Override public void draw(Canvas c) {
            Rect r = getBounds();
            c.drawRoundRect(r.left + half, r.top + half, r.right - half, r.bottom - half, radius, radius, fill);
            c.drawRoundRect(r.left + half, r.top + half, r.right - half, r.bottom - half, radius, radius, line);
        }
        @Override public void getOutline(android.graphics.Outline o) { o.setRoundRect(getBounds(), radius); }
        @Override public void setAlpha(int a) { fill.setAlpha(a); line.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter f) { fill.setColorFilter(f); line.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** A thin bar, filled up to a part. Progress bars and sliders use it as well. */
    static final class Bar extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int colour, height;
        private final boolean levels;
        private float part;

        /** levels: follows the progress of the bar it belongs to, instead of set(). */
        Bar(Context c, int colour, float height, boolean levels) { this.colour = colour; this.height = dp(c, height); this.levels = levels; }

        void set(float part) { this.part = part; invalidateSelf(); }

        @Override protected boolean onLevelChange(int level) { if (levels) set(level / 10000f); return levels; }
        @Override public int getIntrinsicHeight() { return height; }

        @Override public void draw(Canvas c) {
            Rect r = getBounds();
            float top = r.exactCenterY() - height / 2f, round = height / 2f;
            paint.setColor(LINE);
            c.drawRoundRect(r.left, top, r.right, top + height, round, round, paint);
            if (part <= 0) return;
            paint.setColor(colour);
            c.drawRoundRect(r.left, top, r.left + Math.max(height, r.width() * part), top + height, round, round, paint);
        }

        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(ColorFilter f) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** One reading, such as CPU, with a bar under it. */
    static final class Gauge extends LinearLayout {
        private final TextView value;
        private final Bar bar;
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
            View v = new View(c);
            bar = new Bar(c, colour, 4, false);
            v.setBackground(bar);
            addView(v, size(c, -1, 4, 0, 8, 0));
        }

        void set(String text, float part) {
            value.setText(text);
            setContentDescription(name + " " + text);
            if (move != null) move.cancel();
            move = ValueAnimator.ofFloat(shown, Math.max(0, Math.min(1, part)));
            move.setDuration(400);
            move.addUpdateListener(a -> bar.set(shown = (float) a.getAnimatedValue()));
            move.start();
        }
    }

    /** The last minute of processor use. */
    static final class Trace extends View {
        private final Paint grid = new Paint(), line = new Paint(Paint.ANTI_ALIAS_FLAG), under = new Paint();
        private final Path path = new Path(), area = new Path();
        private final int colour;
        private float[] v = new float[0];

        Trace(Context c, int colour) {
            super(c);
            this.colour = colour;
            grid.setColor(LINE);
            grid.setStrokeWidth(dp(c, 1));
            line.setColor(colour);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(dp(c, 1.6f));
            line.setStrokeJoin(Paint.Join.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void set(float[] values) { v = values; invalidate(); }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) { under.setShader(new LinearGradient(0, 0, 0, h, fade(colour, 0x30), fade(colour, 0), Shader.TileMode.CLAMP)); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), pad = line.getStrokeWidth() * 2;
            c.drawLine(0, h - 1, w, h - 1, grid);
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

    /** The first letter of a system on a tint of its colour. */
    static Drawable badge(Context c, String name, int colour, float size) {
        Frame frame = new Frame(c, mix(colour, 0.18f), mix(colour, 0.18f), 12);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(font(700));
        p.setTextSize(dp(c, size * 0.46f));
        p.setColor(colour);
        p.setTextAlign(Paint.Align.CENTER);
        String s = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT);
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
}
