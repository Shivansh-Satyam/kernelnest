package dev.pocketvm.app;

import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.Set;
import java.io.InputStream;
import java.io.IOException;
import android.annotation.SuppressLint;
import android.graphics.RectF;
import android.graphics.BitmapFactory;
import android.graphics.Bitmap;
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
import android.graphics.drawable.BitmapDrawable;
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

/** The app's look: boxes with cut corners, a typeface made for code, and two neighbouring colours that run into each other on what matters. Everything moves once and then stands still. */
final class Hud {
    // The chosen theme. Set again whenever a screen opens.
    static int INK, PANEL, RAISED, LINE, TEXT, DIM, ACCENT, SECOND;
    /** On the accent. */
    static final int ON = 0xFF03080B;
    static final int WARN = 0xFFFFBE4D, BAD = 0xFFFF6178;

    /** All of them are dark: bright pages wear out an AMOLED screen, and the colours in code are made for dark ones. */
    record Theme(String key, String name, int style, int ink, int panel, int raised, int line, int text, int dim, int accent, int second) {}

    static final Theme[] THEMES = {
            new Theme("deck", "Cyberdeck", R.style.Deck, 0xFF06080B, 0xFF10151C, 0xFF1C242E, 0xFF3A4858, 0xFFF6FBFF, 0xFFB4C2CE, 0xFF16F2C0, 0xFF2BB8FF),
            new Theme("neon", "Neon", R.style.Neon, 0xFF04070A, 0xFF0A1219, 0xFF12202B, 0xFF2B4657, 0xFFF4FBFF, 0xFFAEC4D0, 0xFF1DF56A, 0xFFD6F23C),
            new Theme("ocean", "Sky blue", R.style.Ocean, 0xFF030813, 0xFF0A1426, 0xFF11223D, 0xFF2B4A7C, 0xFFF2F7FF, 0xFFAEC2E2, 0xFF35B8FF, 0xFF16F2C0),
            new Theme("violet", "Royal purple", R.style.Violet, 0xFF08050F, 0xFF130D20, 0xFF1F1633, 0xFF47367A, 0xFFF8F4FF, 0xFFC4B8E0, 0xFFB48BFF, 0xFFFF5FA8),
            new Theme("amber", "Yellow", R.style.Amber, 0xFF0A0803, 0xFF17130A, 0xFF272010, 0xFF5C4C22, 0xFFFFFBEE, 0xFFD8CBA2, 0xFFFFD42E, 0xFFFF8A3D),
            new Theme("rose", "Vine red", R.style.Rose, 0xFF0C0407, 0xFF1B0A11, 0xFF2E121C, 0xFF6B2A3D, 0xFFFFF3F5, 0xFFDDB4BF, 0xFFFF4768, 0xFFFFA03D),
            new Theme("copper", "Copper brown", R.style.Copper, 0xFF0D0906, 0xFF1B130D, 0xFF2C2016, 0xFF5F4632, 0xFFFFF8F0, 0xFFD6C2AE, 0xFF2EE6C0, 0xFFFFB347),
            new Theme("graphite", "Graphite", R.style.Graphite, 0xFF0B0B0C, 0xFF161719, 0xFF25272A, 0xFF4A4E54, 0xFFFAFAFA, 0xFFC4C7CC, 0xFFD9F23A, 0xFF35D6FF),
            new Theme("slate", "Steel", R.style.Slate, 0xFF10161D, 0xFF19222C, 0xFF24303D, 0xFF44596E, 0xFFF4F9FF, 0xFFB9C8D6, 0xFF5FE3F2, 0xFF86ACFF),
            new Theme("contrast", "High contrast", R.style.Contrast, 0xFF000000, 0xFF000000, 0xFF141414, 0xFFA8A8A8, 0xFFFFFFFF, 0xFFE6E6E6, 0xFFFFEB3B, 0xFFFFEB3B),
    };
    static final int[] SIZES = {85, 100, 115, 130, 150};
    static Theme theme;
    /** How much larger the user wants all text, on top of Android's own setting. */
    static float scale = 1;

    static { wear(THEMES[0]); }

    private static void wear(Theme t) {
        theme = t;
        INK = t.ink; PANEL = t.panel; RAISED = t.raised; LINE = t.line; TEXT = t.text; DIM = t.dim; ACCENT = t.accent; SECOND = t.second;
    }

    static void load(Context c) {
        android.content.SharedPreferences p = Ubuntu.prefs(c);
        String key = p.getString("theme", "deck");
        for (Theme t : THEMES) if (t.key.equals(key)) wear(t);
        scale = p.getInt("text_size", 100) / 100f;
        if (faces == null) faces = new Typeface[]{mono(c, 400), mono(c, 700), mono(c, 800)};
    }

    /** To be called from attachBaseContext, before anything of the screen exists. */
    static void prepare(android.app.Activity a, Context base) {
        load(base);
        android.content.res.Configuration c = new android.content.res.Configuration();
        c.fontScale = base.getResources().getConfiguration().fontScale * scale;
        a.applyOverrideConfiguration(c);
    }

    private Hud() {}

    // Every group of boxes has one of these colours, and its boxes are built alike. Subgroups differ by a shade only.
    /** Bright colours far enough apart to tell groups from each other: aqua green, sky blue, purple, yellow, vine red, lime, copper. */
    private static final int[] HUES = {0xFF16F2C0, 0xFF2BC4FF, 0xFFB57BFF, 0xFFFFD23D, 0xFFFF4768, 0xFFD6F23C, 0xFFFF9A52};

    /** The first is the colour of the theme. The high contrast theme keeps to one. */
    static int hue(int n) { return n % HUES.length == 0 || theme.key.equals("contrast") ? ACCENT : HUES[n % HUES.length]; }

    /** The colour of a subgroup: a neighbour of the group's own. */
    static int shade(int colour, int n) { return n == 0 || theme.key.equals("contrast") ? colour : turn(colour, n * 13); }

    /** What a bright colour runs into. */
    private static int partner(int colour) { return colour == ACCENT ? SECOND : turn(colour, 32); }

    private static int turn(int colour, int degrees) {
        float[] v = new float[3];
        android.graphics.Color.colorToHSV(colour, v);
        v[0] = (v[0] + degrees + 360) % 360;
        int c = android.graphics.Color.HSVToColor(v);
        // Blue and red are much darker than green at the same strength, so they get some white until they read as well as the others.
        for (int i = 0; i < 12 && android.graphics.Color.luminance(c) < 0.38f; i++) {
            int lighter = 0xFF;
            for (int k = 16; k >= 0; k -= 8) lighter = lighter << 8 | Math.round((c >> k & 255) * 0.93f + 255 * 0.07f);
            c = lighter;
        }
        return c;
    }

    private static boolean bright(int colour) {
        float[] v = new float[3];
        android.graphics.Color.colorToHSV(colour, v);
        return v[1] > 0.35f && v[2] > 0.7f;
    }

    /** The colour of a system, by the ID in its /etc/os-release. Only its badge and the corners of its card wear it, so that all cards still look alike. */
    static int brand(String id) {
        return theme.key.equals("contrast") ? ACCENT : switch (id) {
            case "kali" -> 0xFF5C9DFF;
            case "ubuntu" -> 0xFFFF8450;
            case "debian" -> 0xFFFF6A9C;
            case "fedora", "arch", "archarm" -> 0xFF3FC4FF;
            default -> ACCENT;
        };
    }

    static int dp(Context c, float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics())); }

    static int fade(int colour, int alpha) { return colour & 0xFFFFFF | alpha << 24; }

    /** weight: 400, 700 or 800. */
    static Typeface font(int weight) { return faces == null ? Typeface.MONOSPACE : faces[weight >= 800 ? 2 : weight >= 700 ? 1 : 0]; }
    private static Typeface[] faces;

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
        TextView t = text(c, s.toUpperCase(Locale.ROOT), 12, colour == DIM ? ACCENT : colour, 700);
        t.setLetterSpacing(0.08f);
        t.setContentDescription(s);
        t.setAccessibilityHeading(true);
        t.setPadding(dp(c, 14), 0, 0, 0);
        t.setBackground(new Rule(t, t.getCurrentTextColor()));
        return t;
    }

    /** A block before a heading, and a line behind it to the edge of the page, with something written at its end. */
    static final class Rule extends Drawable {
        private final TextView of;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), words = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path block = new Path();
        private final int colour;
        private String end = "";

        Rule(TextView of, int colour) { this.of = of; this.colour = colour; words.setTypeface(font(700)); words.setTextAlign(Paint.Align.RIGHT); }

        /** Also read out by screen readers. */
        void end(String s) { end = s; of.setContentDescription(of.getContentDescription() + ", " + s); invalidateSelf(); }

        @Override public void draw(Canvas c) {
            android.text.Layout l = of.getLayout();
            if (l == null) return;
            Context x = of.getContext();
            Rect r = getBounds();
            float unit = dp(x, 1), from = of.getPaddingLeft() - 14 * unit, mid = r.top + of.getPaddingTop() + (l.getLineTop(0) + l.getLineBottom(0)) / 2f;
            paint.setColor(colour);
            paint.setStyle(Paint.Style.FILL);
            block.rewind();
            block.moveTo(from + 3 * unit, mid - 6 * unit); block.lineTo(from + 9 * unit, mid - 6 * unit); block.lineTo(from + 6 * unit, mid + 6 * unit); block.lineTo(from, mid + 6 * unit); block.close();
            c.drawPath(block, paint);
            float a = of.getPaddingLeft() + l.getLineWidth(0) + 10 * unit, b = r.right - of.getPaddingRight();
            words.setTextSize(of.getTextSize());
            if (!end.isEmpty() && words.measureText(end) < b - a) {
                words.setColor(DIM);
                c.drawText(end, b, mid - (words.ascent() + words.descent()) / 2, words);
                b -= words.measureText(end) + 10 * unit;
            }
            if (b - a < 24 * unit) return;
            paint.setColor(fade(colour, 0x70));
            c.drawRect(a, mid - unit / 2, b, mid + unit / 2, paint);
            paint.setColor(colour);
            c.drawRect(b - 12 * unit, mid - unit * 1.5f, b, mid + unit * 1.5f, paint);
        }

        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(ColorFilter f) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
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
        i.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), null, null));
        i.setStateListAnimator(push(i));
        i.setOnClickListener(v -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); l.onClick(v); });
        return i;
    }

    /** For words with a fixed place: they get smaller instead of being cut off when the user has chosen large letters. */
    static <T extends TextView> T fit(T t, float sp) {
        float scale = t.getResources().getConfiguration().fontScale;
        t.setSingleLine(false);   // such text has no width that it has to fit into
        t.setMaxLines(1);
        t.setAutoSizeTextTypeUniformWithConfiguration(11, Math.max(12, Math.round(sp * scale)), 1, android.util.TypedValue.COMPLEX_UNIT_DIP);
        return t;
    }

    /** A button whose letters get smaller when its words would not fit, which happens with large letters. */
    @SuppressLint({"ViewConstructor", "AppCompatCustomView"})
    private static final class Fitting extends Button {
        private final int icon;
        private float wanted;
        private boolean own;

        Fitting(Context c, int icon) { super(c, null, 0, 0); this.icon = icon; }

        @Override public void setTextSize(int unit, float size) { super.setTextSize(unit, size); if (!own) wanted = getTextSize(); }
        @Override public int getBaseline() { return -1; }   // buttons beside each other stay level, whatever their letters

        @Override protected void onMeasure(int w, int h) {
            if (MeasureSpec.getMode(w) == MeasureSpec.EXACTLY && wanted > 0) {
                android.text.TextPaint p = new android.text.TextPaint(getPaint());
                p.setTextSize(wanted);
                float room = MeasureSpec.getSize(w) - getPaddingLeft() - getPaddingRight() - icon, need = android.text.Layout.getDesiredWidth(getText(), p) - icon;
                float size = need <= room ? wanted : Math.max(dp(getContext(), 12), (float) Math.floor(wanted * room / need));
                if (size != getTextSize()) { own = true; super.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size); own = false; }
            }
            super.onMeasure(w, h);
        }
    }

    /** Filled buttons are for the one main action of a screen or card. */
    static Button button(Context c, int icon, String label, int colour, boolean filled, View.OnClickListener l) {
        Button b = new Fitting(c, icon == 0 ? 0 : dp(c, 28));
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
            d.setTint(filled ? ON : colour);
            // Inside the text, because a button's own icon would stick to its left edge. The inset is the gap between the two.
            Drawable spaced = new android.graphics.drawable.InsetDrawable(d, 0, dp(c, 2), dp(c, 8), 0);   // and a little lower, level with the letters
            spaced.setBounds(0, 0, dp(c, 28), dp(c, 22));
            android.text.SpannableString t = new android.text.SpannableString("i" + label);
            t.setSpan(new android.text.style.ImageSpan(spaced, android.text.style.ImageSpan.ALIGN_CENTER), 0, 1, 0);
            b.setText(t);
            b.setContentDescription(label);
        }
        b.setStateListAnimator(push(b));
        b.setOnClickListener(l);
        return b;
    }

    /** Other buttons are plain. Only warnings keep their colour, so that they stand out. */
    private static int quiet(int colour) { return colour == WARN || colour == BAD || colour == DIM ? colour : TEXT; }

    static void paint(Button b, int colour, boolean filled) {
        Context c = b.getContext();
        b.setTextColor(filled ? ON : quiet(colour));
        b.setBackground(press(c, new Frame(c, filled ? colour : colour == DIM ? RAISED : mix(colour, 0.12f), filled ? colour : mix(colour == DIM ? LINE : colour, 0.6f), 10), 10));
    }

    static Drawable press(Context c, Drawable d, float cut) { return new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), d, new Frame(c, 0xFFFFFFFF, 0xFFFFFFFF, cut)); }

    /** The background of something that can be chosen. */
    static Drawable choice(Context c, int colour) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_checked}, new Frame(c, mix(colour, 0.16f), colour, 12));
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
        thumb.setColor(new ColorStateList(states, new int[]{colour, DIM}));
        thumb.setSize(dp(c, 26), dp(c, 26));
        thumb.setStroke(dp(c, 5), 0);   // room between the block and its frame
        track.setColor(new ColorStateList(states, new int[]{mix(colour, 0.25f), RAISED}));
        track.setStroke(dp(c, 1), new ColorStateList(states, new int[]{colour, mix(DIM, 0.6f)}));
        track.setSize(dp(c, 50), dp(c, 26));
        s.setThumbDrawable(new android.graphics.drawable.InsetDrawable(thumb, 0));
        s.setTrackDrawable(track);
        s.setThumbTintList(null);
        s.setTrackTintList(null);
        s.setSwitchMinWidth(dp(c, 50));
        s.setSwitchPadding(dp(c, 14));
        s.setShowText(false);
    }

    /** A block of its own for one place in the app: its picture, its name, and what it holds. picture: a logo, or null for the icon. */
    static View tile(Context c, Drawable picture, int icon, String name, String detail, int colour, boolean flat, View.OnClickListener l) {
        LinearLayout t = new LinearLayout(c);
        t.setOrientation(flat ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        t.setGravity(Gravity.CENTER);
        int p = dp(c, 4);
        t.setPadding(p, p, p, p);
        t.setMinimumHeight(dp(c, flat ? 40 : 50));
        t.setBackground(press(c, new Frame(c, mix(colour, 0.13f), mix(colour, 0.75f), 10), 10));
        ImageView i = picture == null ? icon(c, icon, colour) : new ImageView(c);
        if (picture != null) i.setImageDrawable(picture);
        if (picture == null) i.setScaleType(ImageView.ScaleType.FIT_CENTER);
        t.addView(i, size(c, 20, 20, 0, 0, 0));
        LinearLayout words = column(c);
        words.setGravity(Gravity.CENTER);
        for (String s : detail.isEmpty() ? new String[]{name} : new String[]{name, detail}) {
            TextView w = text(c, s, 11, s == name ? TEXT : DIM, s == name ? 700 : 400);
            w.setGravity(Gravity.CENTER);
            w.setSingleLine();
            w.setEllipsize(android.text.TextUtils.TruncateAt.END);
            if (flat) { words.addView(w); continue; }
            float scale = c.getResources().getConfiguration().fontScale;   // three beside each other: letters get smaller before a name is cut off
            fit(w, 13);
            words.addView(w, size(c, -1, 20 * Math.max(1, scale), 0, 0, 0));
        }
        t.addView(words, flat ? size(c, -2, -2, 0, 0, 8) : size(c, -1, -2, 0, 1, 0));
        t.setContentDescription(detail.isEmpty() ? name : name + ", " + detail);
        t.setFocusable(true);
        t.setStateListAnimator(push(t));
        t.setOnClickListener(v -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); l.onClick(v); });
        return t;
    }

    static LinearLayout column(Context c) { LinearLayout l = new LinearLayout(c); l.setOrientation(LinearLayout.VERTICAL); return l; }

    static LinearLayout.LayoutParams size(Context c, float w, float h, float weight, float top, float left) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w < 0 ? (int) w : dp(c, w), h < 0 ? (int) h : dp(c, h), weight);
        p.topMargin = dp(c, top);
        p.leftMargin = dp(c, left);
        return p;
    }

    /** A box whose top left and bottom right corners are cut off. Panels have those corners lit; filled boxes run from their colour into its neighbour. */
    static final class Frame extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path(), lit = new Path(), marks = new Path();
        private final Paint edge, mark;
        private final boolean blend, arrows;
        private final int first;
        private final float cut, arm, unit;
        private float open;

        Frame(Context c, int fill, int line, float cut) { this(c, fill, line, cut, ACCENT); }

        /** lit: the colour of the two corners. */
        Frame(Context c, int fill, int line, float cut, int lit) {
            boolean tint = line == LINE && fill == PANEL && lit != ACCENT && !theme.key.equals("contrast");   // a group's boxes are a dark shade of its colour: brown, plum, wine, navy
            this.fill.setColor(tint ? mix(lit, 0.055f) : fill);
            this.line.setColor(tint ? mix(lit, 0.32f) : line);
            this.line.setStyle(Paint.Style.STROKE);
            this.line.setStrokeWidth(dp(c, 1));
            this.cut = dp(c, Math.min(cut, 12));
            first = fill;
            blend = fill == line && bright(fill);
            arm = dp(c, 14);
            unit = dp(c, 1);
            arrows = blend && c.getResources().getConfiguration().fontScale < 1.2f;   // larger letters need the room
            if (line == LINE && line != fill) {
                edge = new Paint(Paint.ANTI_ALIAS_FLAG);
                edge.setStyle(Paint.Style.STROKE);
                edge.setStrokeWidth(dp(c, 2));
                edge.setColor(lit);
            } else edge = null;
            mark = new Paint(Paint.ANTI_ALIAS_FLAG);
            mark.setColor(blend ? fade(ON, 0x66) : lit);
            mark.setStyle(Paint.Style.STROKE);
            mark.setStrokeWidth(dp(c, blend ? 2.5f : 2));
        }

        /** The lit corners close in on a box that has just come, as if they were locking on to it. */
        void lock() {
            if (edge == null || lit.isEmpty()) return;
            ValueAnimator a = ValueAnimator.ofFloat(1, 0);
            a.setDuration(420);
            a.setInterpolator(new android.view.animation.DecelerateInterpolator(2.5f));
            a.addUpdateListener(x -> { open = (float) x.getAnimatedValue(); corners(getBounds()); invalidateSelf(); });
            a.start();
        }

        private void corners(Rect r) {
            float h = line.getStrokeWidth() / 2, a = r.left + h, b = r.top + h, x = r.right - h, y = r.bottom - h;
            float across = arm + Math.max(0, r.width() / 2f - cut - arm) * open, down = arm + Math.max(0, r.height() / 2f - cut - arm) * open;
            lit.rewind();
            lit.moveTo(a, b + cut + down); lit.lineTo(a, b + cut); lit.lineTo(a + cut, b); lit.lineTo(a + cut + across, b);
            lit.moveTo(x, y - cut - down); lit.lineTo(x, y - cut); lit.lineTo(x - cut, y); lit.lineTo(x - cut - across, y);
        }

        @Override protected void onBoundsChange(Rect r) {
            float h = line.getStrokeWidth() / 2, a = r.left + h, b = r.top + h, x = r.right - h, y = r.bottom - h;
            path.reset();
            path.moveTo(a + cut, b); path.lineTo(x, b); path.lineTo(x, y - cut); path.lineTo(x - cut, y); path.lineTo(a, y); path.lineTo(a, b + cut);
            path.close();
            lit.reset();
            marks.reset();
            if (edge != null && r.height() >= 60 * unit) {
                corners(r);
                if (r.height() >= 110 * unit) for (int i = 0; i < 3; i++) {   // three slanted strokes, as on the plate of a machine
                    float at = x - (14 + i * 6) * unit;
                    marks.moveTo(at, b + 3 * unit); marks.lineTo(at - 4 * unit, b + 9 * unit);
                }
            }
            if (arrows && r.width() >= 250 * unit && r.height() >= 40 * unit) for (int i = 0; i < 3; i++) {   // arrows on the main button
                float at = x - (26 - i * 7) * unit, mid = r.exactCenterY();
                marks.moveTo(at - 2.5f * unit, mid - 5 * unit); marks.lineTo(at + 2.5f * unit, mid); marks.lineTo(at - 2.5f * unit, mid + 5 * unit);
            }
            if (blend) {
                Shader s = new LinearGradient(r.left, 0, r.right, 0, first, partner(first), Shader.TileMode.CLAMP);
                fill.setShader(s);
                line.setShader(s);
            }
        }

        @Override public void draw(Canvas c) {
            c.drawPath(path, fill);
            c.drawPath(path, line);
            if (!lit.isEmpty()) c.drawPath(lit, edge);
            if (!marks.isEmpty()) c.drawPath(marks, mark);
        }
        @Override public void setAlpha(int a) { fill.setAlpha(a); line.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter f) { fill.setColorFilter(f); line.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** The colours of a theme as slanted strips. */
    static final class Swatch extends Drawable {
        private final int[] colours;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        Swatch(Context c, Theme t) { colours = new int[]{t.accent, t.second, t.line, t.raised}; p.setStrokeWidth(dp(c, 1)); }

        @Override public void draw(Canvas c) {
            Rect r = getBounds();
            float lean = r.height() * 0.4f, w = (r.width() - lean) / colours.length;
            for (int i = 0; i < colours.length; i++) {
                float x = r.left + i * w, b = x + w * 0.8f;
                path.rewind();
                path.moveTo(x + lean, r.top); path.lineTo(b + lean, r.top); path.lineTo(b, r.bottom); path.lineTo(x, r.bottom); path.close();
                p.setColor(colours[i]);
                c.drawPath(path, p);
            }
        }

        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(ColorFilter f) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** A row of blocks, lit up to a part. Progress bars and sliders use it as well. */
    static final class Bar extends Drawable {
        private final Paint on = new Paint(), off = new Paint();
        private final int height, block, gap;
        private final boolean levels, blend;
        private float part;

        /** levels: follows the progress of the bar it belongs to, instead of set(). */
        Bar(Context c, int colour, float height, boolean levels) {
            on.setColor(colour);
            off.setColor(theme.key.equals("contrast") ? 0xFF444444 : LINE);   // not as bright as the lines there, or it would look lit
            blend = bright(colour);
            this.height = dp(c, height + 2);
            block = dp(c, 7);
            gap = dp(c, 3);
            this.levels = levels;
        }

        void set(float part) { this.part = part; invalidateSelf(); }

        @Override protected void onBoundsChange(Rect r) { if (blend) on.setShader(new LinearGradient(r.left, 0, r.right, 0, on.getColor(), partner(on.getColor()), Shader.TileMode.CLAMP)); }
        @Override protected boolean onLevelChange(int level) { if (levels) set(level / 10000f); return levels; }
        @Override public int getIntrinsicHeight() { return height; }

        @Override public void draw(Canvas c) {
            Rect r = getBounds();
            int count = Math.max(1, (r.width() + gap) / (block + gap)), lit = part <= 0 ? 0 : Math.max(1, Math.round(part * count));
            float w = (r.width() + gap) / (float) count, top = r.exactCenterY() - height / 2f;
            for (int i = 0; i < count; i++) c.drawRect(r.left + i * w, top, r.left + (i + 1) * w - gap, top + height, i < lit ? on : off);
        }

        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(ColorFilter f) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** The app's logo, or Volt's. It draws itself once when it comes, and again when it is touched. */
    @SuppressLint("ViewConstructor")
    static final class Mark extends ImageView {
        private final android.graphics.drawable.AnimatedVectorDrawable d;

        Mark(Context c, boolean volt) {
            super(c);
            d = (android.graphics.drawable.AnimatedVectorDrawable) c.getDrawable(volt ? R.drawable.mark_volt_draw : R.drawable.mark_draw);
            setImageDrawable(d);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setOnClickListener(v -> draw());
            setFocusable(false);
        }

        private void draw() { if (ValueAnimator.areAnimatorsEnabled()) { d.stop(); d.start(); } }

        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); post(this::draw); }
    }

    /** A block that jumps out of the small one that was touched, and back into it. */
    static final class Pop {
        final android.app.Dialog d;
        private final View from, content;
        private boolean going;

        /** move: false when it was open already. */
        Pop(android.app.Activity a, View from, View content, boolean move) {
            this.from = from;
            this.content = content;
            d = new android.app.Dialog(a, R.style.Sheet) { @Override public void cancel() { close(null); } };
            android.widget.ScrollView s = new android.widget.ScrollView(a);
            s.setVerticalScrollBarEnabled(false);
            s.setClipChildren(false);
            s.addView(content);
            d.setContentView(s);
            d.setCanceledOnTouchOutside(true);
            android.view.Window w = d.getWindow();
            w.setWindowAnimations(0);
            w.setGravity(Gravity.CENTER);
            w.setLayout(Math.min(a.getResources().getDisplayMetrics().widthPixels - dp(a, 24), dp(a, 460)), -2);
            d.show();
            if (!move || !ValueAnimator.areAnimatorsEnabled()) return;
            content.setAlpha(0);
            content.post(() -> {
                aim();
                content.setScaleX(0.35f);
                content.setScaleY(0.35f);
                content.animate().alpha(1).scaleX(1).scaleY(1).setDuration(260).setInterpolator(new android.view.animation.OvershootInterpolator(1.1f)).withLayer().withEndAction(() -> { if (content.getBackground() instanceof Frame f) f.lock(); });
            });
        }

        /** It grows out of the middle of the small block. */
        private void aim() {
            int[] p = new int[2], q = new int[2];
            from.getLocationOnScreen(p);
            content.setPivotX(0);
            content.setPivotY(0);
            content.getLocationOnScreen(q);
            content.setPivotX(p[0] + from.getWidth() / 2f - q[0]);
            content.setPivotY(p[1] + from.getHeight() / 2f - q[1]);
        }

        void close(Runnable then) {
            if (going && then == null) return;
            going = true;
            Runnable end = () -> { try { d.dismiss(); } catch (IllegalArgumentException e) { /* its screen has gone already */ } if (then != null) then.run(); };
            if (then != null || !ValueAnimator.areAnimatorsEnabled()) { end.run(); return; }   // what comes next should not have to wait
            content.animate().alpha(0).scaleX(0.35f).scaleY(0.35f).setDuration(140).setInterpolator(new android.view.animation.AccelerateInterpolator()).withLayer().withEndAction(end);
        }
    }

    // ---- Movement. Each of these runs once, on properties that the graphics chip changes by itself, and not at all when the user turned animations off. ----

    /** Boxes come in from below, one after the other. */
    static void enter(View v, int place) {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        v.setAlpha(0);
        v.setTranslationY(dp(v.getContext(), 22));
        v.animate().alpha(1).translationY(0).setStartDelay(Math.min(place, 8) * 45L).setDuration(300).setInterpolator(new android.view.animation.DecelerateInterpolator(2)).withLayer().withEndAction(() -> {
            Drawable d = v.getBackground();
            if (d instanceof RippleDrawable r && r.getNumberOfLayers() > 0) d = r.getDrawable(0);
            if (d instanceof Frame f) f.lock();
        });
    }

    /** What is touched gives way a little. */
    static android.animation.StateListAnimator push(View v) {
        android.animation.StateListAnimator s = new android.animation.StateListAnimator();
        s.addState(new int[]{android.R.attr.state_pressed}, scale(v, 0.95f, 70));
        s.addState(new int[0], scale(v, 1, 180));
        return s;
    }

    private static android.animation.Animator scale(View v, float to, int time) {
        ObjectAnimator a = ObjectAnimator.ofPropertyValuesHolder(v, android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, to), android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, to));
        a.setDuration(time);
        return a;
    }

    /** Letters settle from left to right, as if they were being decoded. All of them have the same width, so nothing around them moves. */
    static void decode(TextView t) {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        String s = t.getText().toString(), from = "01<>/#[]{}=+*";
        t.setContentDescription(s);
        ValueAnimator a = ValueAnimator.ofInt(0, s.length() + 5);
        a.setDuration(650);
        a.setInterpolator(null);
        int[] last = {-1};
        a.addUpdateListener(x -> {
            int n = (int) x.getAnimatedValue();
            if (n == last[0]) return;
            last[0] = n;
            StringBuilder b = new StringBuilder(s);
            for (int i = Math.max(0, n - 4); i < s.length(); i++) b.setCharAt(i, from.charAt((i * 7 + n * 5) % from.length()));
            t.setText(b);
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() { @Override public void onAnimationEnd(android.animation.Animator x) { t.setText(s); } });
        a.start();
    }

    /** A square light beside a running machine. beat() lets it flash once. */
    static View light(Context c, int colour) {
        View v = new View(c);
        v.setBackgroundColor(colour);
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return v;
    }

    static void beat(View light) {
        light.setAlpha(1);
        if (ValueAnimator.areAnimatorsEnabled()) light.animate().alpha(0.35f).setStartDelay(120).setDuration(480);
    }

    /** Fine lines behind the top of a page, fading downwards. scan() sends one bright line across them. */
    static final class Grid extends Drawable {
        private final Paint lines = new Paint(), ray = new Paint();
        private final int step, high;
        private float at = -1;

        Grid(Context c) {
            step = dp(c, 24);
            high = step * 8;
            lines.setStrokeWidth(1);
            lines.setShader(new LinearGradient(0, 0, 0, high, fade(ACCENT, 0x38), fade(ACCENT, 0), Shader.TileMode.CLAMP));
        }

        void scan() {
            if (!ValueAnimator.areAnimatorsEnabled()) return;
            ValueAnimator a = ValueAnimator.ofFloat(0, 1);
            a.setDuration(900);
            a.addUpdateListener(x -> { at = (float) x.getAnimatedValue(); if (at >= 1) at = -1; invalidateSelf(); });
            a.start();
        }

        @Override public void draw(Canvas c) {
            Rect r = getBounds();
            for (int x = r.left + step / 2; x < r.right; x += step) c.drawLine(x, r.top, x, r.top + high, lines);
            for (int y = r.top + step / 2; y < r.top + high; y += step) c.drawLine(r.left, y, r.right, y, lines);
            if (at < 0) return;
            float y = r.top + at * high, tail = step * 1.5f;
            ray.setShader(new LinearGradient(0, y - tail, 0, y, fade(ACCENT, 0), fade(ACCENT, Math.round(0x50 * (1 - at))), Shader.TileMode.CLAMP));
            c.drawRect(r.left, Math.max(r.top, y - tail), r.right, y, ray);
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
            bar = new Bar(c, colour, 6, false);
            v.setBackground(bar);
            addView(v, size(c, -1, 8, 0, 7, 0));
        }

        void set(String text, float part) {
            value.setText(text);
            setContentDescription(name + " " + text);
            if (move != null) move.cancel();
            move = ValueAnimator.ofFloat(shown, Math.max(0, Math.min(1, part)));
            move.setDuration(500);
            move.setInterpolator(new android.view.animation.DecelerateInterpolator());
            move.addUpdateListener(a -> bar.set(shown = (float) a.getAnimatedValue()));
            move.start();
        }
    }

    /** The last minute of processor use, like the trace of an oscilloscope. */
    static final class Trace extends View {
        private final Paint grid = new Paint(), line = new Paint(Paint.ANTI_ALIAS_FLAG), glow = new Paint(Paint.ANTI_ALIAS_FLAG), under = new Paint();
        private final Path path = new Path(), area = new Path();
        private final int colour;
        private float[] v = new float[0];

        Trace(Context c, int colour) {
            super(c);
            this.colour = colour;
            grid.setColor(fade(LINE, 0x80));
            grid.setStrokeWidth(1);
            glow.setColor(fade(colour, 0x38));
            glow.setStyle(Paint.Style.STROKE);
            glow.setStrokeWidth(dp(c, 6));
            glow.setStrokeJoin(Paint.Join.ROUND);
            line.setColor(colour);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(dp(c, 2));
            line.setStrokeJoin(Paint.Join.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        private float shift;
        private ValueAnimator move;

        /** The newest second slides in from the right. */
        void set(float[] values) {
            v = values;
            if (move != null) move.cancel();
            if (!ValueAnimator.areAnimatorsEnabled()) { invalidate(); return; }
            move = ValueAnimator.ofFloat(1, 0);
            move.setDuration(350);
            move.addUpdateListener(a -> { shift = (float) a.getAnimatedValue(); invalidate(); });
            move.start();
        }

        @Override protected void onDetachedFromWindow() { if (move != null) move.cancel(); super.onDetachedFromWindow(); }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) { under.setShader(new LinearGradient(0, 0, 0, h, fade(colour, 0x58), fade(colour, 0), Shader.TileMode.CLAMP)); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), pad = line.getStrokeWidth() * 2;
            for (int i = 0; i <= 12; i++) { float x = Math.min(w - 1, i * w / 12); c.drawLine(x, 0, x, h, grid); }
            for (int i = 0; i <= 3; i++) { float y = Math.min(h - 1, i * h / 3); c.drawLine(0, y, w, y, grid); }
            path.reset();
            if (v.length < 2) { path.moveTo(0, h - pad); path.lineTo(w, h - pad); }
            else for (int i = 0; i < v.length; i++) {
                float x = (i + shift) * w / (v.length - 1), y = h - pad - v[i] * (h - 2 * pad);
                if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
            }
            area.set(path);
            float slid = v.length < 2 ? 0 : shift * w / (v.length - 1);
            area.lineTo(w + slid, h); area.lineTo(slid, h); area.close();
            c.clipRect(0, 0, w, h);
            c.drawPath(area, under);
            c.drawPath(path, glow);
            c.drawPath(path, line);
        }
    }

    /** The logo of a system in a box of its colour, or its first letter where the app has no logo. {@code id} is a name or an ID from os-release. */
    static Drawable badge(Context c, String id, String name, int colour, float size) {
        String s = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT);
        return box(c, "os_" + system(id), s, colour, size);
    }

    /** os-release and the names on screen call the same system differently. */
    private static String system(String id) {
        String s = id.toLowerCase(Locale.ROOT);
        for (String known : new String[]{"kali", "ubuntu", "debian", "fedora", "arch", "alpine", "rocky", "opensuse", "void", "mint", "alma", "centos", "gentoo", "nixos"}) if (s.contains(known)) return known;
        return s.contains("volt") ? "volt" : "linux";
    }

    private static final Map<String, Bitmap> LOGOS = new ConcurrentHashMap<>();
    private static final Bitmap NONE = Bitmap.createBitmap(1, 1, Bitmap.Config.ALPHA_8);

    /** From assets/logos, or null. Read once: they are small, and lists show them again and again. */
    static Bitmap logo(Context c, String name) {
        Bitmap b = LOGOS.computeIfAbsent(name, n -> {
            try (InputStream in = c.getAssets().open("logos/" + n + ".webp")) {
                Bitmap read = BitmapFactory.decodeStream(in);
                return read == null ? NONE : read;
            } catch (IOException e) { return NONE; }
        });
        return b == NONE ? null : b;
    }

    /** Logos keep their own colours. These are black or dark, so they get a light box instead of a dark one. */
    private static final Set<String> DARK = Set.of("lang_rust", "lang_d", "lang_ada", "lang_cobol", "lang_lisp", "lang_awk", "lang_bash", "lang_lua", "lang_perl", "lang_haskell", "lang_erlang", "lang_objectivec", "lang_groovy", "os_debian", "os_alpine");

    private static final Map<String, Bitmap> BOXES = new ConcurrentHashMap<>();

    /**
     * A logo from assets/logos, or letters where there is none, in a box with cut corners.
     * Each is drawn once and then kept as a picture, because lists would otherwise stutter while they are first scrolled. May be called on any thread, to have it ready.
     */
    static Drawable box(Context c, String name, String text, int colour, float size) {
        int px = dp(c, size);
        Bitmap b = BOXES.computeIfAbsent(name + ' ' + text + ' ' + colour + ' ' + INK + ' ' + PANEL + ' ' + px, k -> {
            Bitmap drawn = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
            draw(c, new Canvas(drawn), name, text, colour, size, px);
            Bitmap quick = drawn.copy(Bitmap.Config.HARDWARE, false);
            return quick == null ? drawn : quick;
        });
        return new BitmapDrawable(c.getResources(), b);
    }

    private static void draw(Context c, Canvas v, String name, String text, int colour, float size, int px) {
        Bitmap logo = logo(c, name);
        Frame frame = new Frame(c, name.equals("os_volt") ? INK : logo == null ? mix(colour, 0.22f) : name.equals("os_kali") ? 0xFF2777FF : DARK.contains(name) ? 0xFFF2F6F8 : INK, colour, size >= 36 ? 8 : 5);
        frame.setBounds(0, 0, px, px);
        frame.draw(v);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        float mid = px / 2f, half = px * 0.36f;
        if (name.equals("os_volt")) {
            Drawable d = c.getDrawable(R.drawable.mark_volt).mutate();
            int edge = Math.round(px * 0.13f);
            d.setBounds(edge, edge, px - edge, px - edge);
            d.draw(v);
            return;
        }
        if (logo != null) { v.drawBitmap(logo, null, new RectF(mid - half, mid - half, mid + half, mid + half), p); return; }
        p.setTypeface(font(800));
        p.setColor(colour);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(px * (text.length() == 1 ? 0.52f : 0.42f));
        float wide = p.measureText(text), room = px * 0.76f;
        if (wide > room) p.setTextSize(p.getTextSize() * room / wide);
        v.drawText(text, mid, mid - (p.ascent() + p.descent()) / 2, p);
    }
}
