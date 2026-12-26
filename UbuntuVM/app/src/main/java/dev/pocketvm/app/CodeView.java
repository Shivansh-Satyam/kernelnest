package dev.pocketvm.app;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.text.InputType;
import android.view.ActionMode;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.SurroundingText;
import android.widget.Magnifier;
import android.widget.OverScroller;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Shows and edits code. It draws only the lines on the screen and never lays out the whole text, so thousands of lines scroll as smoothly as ten.
 * What the text is and how it changes is in CodeDoc.
 */
@SuppressLint("ViewConstructor")
final class CodeView extends View {
    /** What the screen around the editor wants to know. */
    interface Host {
        /** The text changed. */
        void edited();
        /** The cursor or the choice moved. */
        void moved();
        /** The size of the letters was changed with two fingers. */
        void zoomed(float sp);
        /** A shortcut of a real keyboard that the editor has no use for. */
        boolean shortcut(int code, KeyEvent e);
        /** The user tapped the mark of a mistake. */
        void marker(String text);
        /** The word being typed can be completed: true if that was done. */
        boolean complete();
    }

    /** Colours by kind of word, see Lex. */
    static final int[] COLOURS = {Hud.TEXT, 0xFF6FA8FF, 0xFF35C6FF, 0xFFC792EA, 0xFF8BE9A8, 0xFF6F858C, 0xFFFFB454, 0xFFFFE08A, 0xFFA9BDC2};
    private static final float[] PLAIN = {};
    private static final int[] ONE = {0};

    private final Host host;
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(), shape = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final OverScroller scroller;
    private final GestureDetector gestures;
    private final ScaleGestureDetector pinch;
    private final InputMethodManager keyboard;
    private final Path drop = new Path();
    private CodeDoc doc = new CodeDoc("");
    /** Messages of the last run by line. */
    private Map<Integer, String> marks = new TreeMap<>();
    private List<CodeDoc.At[]> found = List.of();
    private CodeDoc.At[] pair;
    private float sp, letter, row, base, gutter;
    private int scrollX, scrollY, widest;
    private boolean wrap;
    // With wrapped lines: how many rows come before each line, valid up to `counted`.
    private int[] above = {0};
    private int counted;
    private float wanted = -1;            // the column that moving up and down tries to keep
    private int drag;                     // 1 and 2: a handle of the choice, 3: the handle of the cursor, 4: choosing after a long press or with a mouse
    private float dragX, dragY, offX, offY;
    private CodeDoc.At[] held;            // the word where choosing began
    private boolean handle, blink = true, moving;
    private long active;
    private ActionMode menu;
    private Magnifier glass;
    private CodeDoc.At[] composing;
    private int batch, accent;
    /** Room at the bottom that something else covers. */
    int covered;

    private final Runnable blinking = new Runnable() {
        @Override public void run() {
            // Stands still after a while, so that nothing keeps the phone busy.
            blink = !isFocused() || System.currentTimeMillis() - active > 20_000 || !blink;
            invalidate();
            if (isFocused() && hasWindowFocus() && System.currentTimeMillis() - active <= 20_000) postDelayed(this, 550);
        }
    };
    private final Runnable hide = () -> { handle = false; invalidate(); };
    private final Runnable edge = this::edge;

    CodeView(Context c, Host host, float sp, boolean wrap) {
        super(c);
        this.host = host;
        this.wrap = wrap;
        keyboard = c.getSystemService(InputMethodManager.class);
        scroller = new OverScroller(c);
        text.setTypeface(Hud.mono(c, 400));
        text.setFontFeatureSettings("'liga' 0, 'calt' 0");   // every sign as it was typed, and each one as wide as the others
        setFocusable(true);
        setFocusableInTouchMode(true);
        setDefaultFocusHighlightEnabled(false);
        size(sp);
        gestures = new GestureDetector(c, new Touch());
        pinch = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private float at;
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { at = CodeView.this.sp; return true; }
            @Override public boolean onScale(ScaleGestureDetector d) {
                at = Math.max(8, Math.min(32, at * d.getScaleFactor()));
                if (Math.abs(at - CodeView.this.sp) >= 0.5f) {
                    float line = (scrollY + d.getFocusY()) / row;
                    size(Math.round(at * 2) / 2f);
                    scrollY = (int) (line * row - d.getFocusY());
                    limit();
                }
                return true;
            }
            @Override public void onScaleEnd(ScaleGestureDetector d) { CodeView.this.host.zoomed(CodeView.this.sp); }
        });
        pinch.setQuickScaleEnabled(false);
    }

    void accent(int colour) { accent = colour; invalidate(); }

    // ---- What is shown ----

    void show(CodeDoc d, Map<Integer, String> marks, int x, int y) {
        doc = d;
        doc.watcher = this::changed;
        this.marks = marks;
        found = List.of();
        composing = null;
        endMenu();
        handle = false;
        scroller.forceFinished(true);
        fresh();
        scrollX = x;
        scrollY = y;
        limit();
        moved(false);
        keyboard.restartInput(this);
    }

    int x() { return scrollX; }
    int y() { return scrollY; }

    void size(float sp) {
        this.sp = sp;
        text.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, sp, getResources().getDisplayMetrics()));
        letter = text.measureText("0");
        Paint.FontMetrics m = text.getFontMetrics();
        row = (float) Math.ceil((m.descent - m.ascent) * 1.12f);
        base = (row - m.descent - m.ascent) / 2;
        fresh();
        limit();
        invalidate();
    }

    void wrap(boolean on) { wrap = on; scrollX = 0; fresh(); limit(); reveal(); }

    /** After a change that all lines' measures depend on. */
    private void fresh() {
        for (CodeDoc.Line l : doc.lines) { l.x = null; l.rows = null; }
        counted = 0;
        widest = 0;
        gutter();
    }

    private void gutter() {
        int digits = Math.max(2, String.valueOf(doc.lines.size()).length());
        gutter = Math.round((digits + 1.6f) * letter);
    }

    void found(List<CodeDoc.At[]> places) { found = places; invalidate(); }

    void marks(Map<Integer, String> m) { marks = m; invalidate(); }

    private void changed(int first, int last, int now) {
        counted = Math.min(counted, first);
        gutter();
        if (!marks.isEmpty()) {   // marks move with their lines, and go when the line is mended
            Map<Integer, String> m = new TreeMap<>();
            marks.forEach((l, t) -> { if (l < first) m.put(l, t); else if (l > last) m.put(l + now - last, t); });
            marks.clear();
            marks.putAll(m);
        }
        if (!found.isEmpty()) found = List.of();
    }

    // ---- Where things are ----

    private float[] xs(CodeDoc.Line l) {
        if (l.x != null) return l.x;
        String s = l.s;
        boolean plain = true;
        for (int i = 0; i < s.length() && plain; i++) plain = s.charAt(i) >= ' ' && s.charAt(i) < 127;
        if (plain) return l.x = PLAIN;
        float[] w = new float[s.length()], x = new float[s.length() + 1];
        text.getTextWidths(s, w);
        float tab = letter * 4, at = 0;
        for (int i = 0; i < w.length; i++) { x[i] = at; at = s.charAt(i) == '\t' ? (float) (Math.floor(at / tab + 0.01) + 1) * tab : at + w[i]; }
        x[w.length] = at;
        return l.x = x;
    }

    private float x(CodeDoc.Line l, int col) { float[] x = xs(l); return x == PLAIN ? col * letter : x[Math.min(col, x.length - 1)]; }

    private int col(CodeDoc.Line l, float at, boolean nearest) {
        float[] x = xs(l);
        if (x == PLAIN) return Math.max(0, Math.min(l.s.length(), (int) (at / letter + (nearest ? 0.5f : 0))));
        int i = 0;
        while (i < l.s.length()) { int n = CodeDoc.after(l.s, i); if (at < (nearest ? (x[i] + x[n]) / 2 : x[n])) return i; i = n; }
        return i;
    }

    private float room() { return getWidth() - gutter - letter; }

    /** Where the rows of this line begin. */
    private int[] rows(CodeDoc.Line l) {
        if (!wrap) return ONE;
        if (l.rows != null) return l.rows;
        float room = Math.max(room(), letter * 10);
        int n = l.s.length();
        if (x(l, n) <= room) return l.rows = ONE;
        int[] r = new int[16];
        int count = 1, from = 0;
        while (x(l, n) - x(l, from) > room) {
            int to = Math.max(from + 1, col(l, x(l, from) + room, false)), space = to;
            while (space > from + 1 && l.s.charAt(space - 1) != ' ') space--;
            if (space > from + (to - from) / 3) to = space;
            if (count == r.length) r = java.util.Arrays.copyOf(r, count * 2);
            r[count++] = from = to;
        }
        return l.rows = java.util.Arrays.copyOf(r, count);
    }

    /** How many rows are above this line. */
    private int above(int line) {
        if (!wrap) return line;
        int n = doc.lines.size();
        if (above.length < n + 1) above = java.util.Arrays.copyOf(above, n + n / 2 + 2);
        for (; counted < line; counted++) above[counted + 1] = above[counted] + rows(doc.lines.get(counted)).length;
        return above[line];
    }

    private int lineAt(int r) {
        int n = doc.lines.size();
        if (r <= 0) return 0;
        if (!wrap) return Math.min(r, n - 1);
        if (r >= above(n)) return n - 1;
        int i = java.util.Arrays.binarySearch(above, 0, n + 1, r);
        return i >= 0 ? i : -i - 2;
    }

    private static int rowOf(int[] rows, int col) { int i = rows.length - 1; while (i > 0 && rows[i] > col) i--; return i; }

    private CodeDoc.At at(float x, float y) {
        int r = (int) Math.floor((y + scrollY) / row);
        int line = lineAt(r);
        CodeDoc.Line l = doc.lines.get(line);
        if (r < 0) return new CodeDoc.At(0, 0);
        int[] rows = rows(l);
        int part = Math.min(rows.length - 1, r - above(line));
        int c = col(l, x - gutter + scrollX + x(l, rows[part]), true);
        if (part + 1 < rows.length) c = Math.min(c, CodeDoc.before(l.s, rows[part + 1]));
        return new CodeDoc.At(line, Math.max(rows[part], c));
    }

    /** The place of the cursor on the screen: its top left corner. */
    private float[] place(CodeDoc.At a) {
        CodeDoc.Line l = doc.lines.get(a.line());
        int[] rows = rows(l);
        int part = rowOf(rows, a.col());
        return new float[]{gutter + x(l, a.col()) - x(l, rows[part]) - scrollX, (above(a.line()) + part) * row - scrollY};
    }

    private void limit() {
        int most = (int) Math.max(0, above(doc.lines.size()) * row + (getHeight() - covered) * 0.4f - getHeight() + covered);
        scrollY = Math.max(0, Math.min(scrollY, most));
        scrollX = wrap ? 0 : Math.max(0, Math.min(scrollX, (int) Math.max(0, widest + gutter + letter * 6 - getWidth())));
    }

    /** Brings the cursor into view. */
    void reveal() {
        if (getHeight() == 0) return;
        float[] p = place(doc.cursor);
        float low = getHeight() - covered - row * 1.6f;
        if (p[1] < row * 0.3f) scrollY += (int) (p[1] - row);
        else if (p[1] > low) scrollY += (int) (p[1] - low + row * 0.4f);
        if (!wrap) {
            widest = Math.max(widest, (int) x(doc.lines.get(doc.cursor.line()), doc.line(doc.cursor.line()).length()));
            if (p[0] < gutter + letter * 2) scrollX += (int) (p[0] - gutter - letter * 4);
            else if (p[0] > getWidth() - letter * 3) scrollX += (int) (p[0] - getWidth() + letter * 6);
        }
        limit();
        invalidate();
    }

    /** Puts a line in the upper part of the view, with the cursor in it. */
    void jump(CodeDoc.At from, CodeDoc.At to) {
        doc.select(from, to);
        scroller.forceFinished(true);
        float[] p = place(doc.cursor);
        if (p[1] < row || p[1] > (getHeight() - covered) * 0.7f) scrollY += (int) (p[1] - (getHeight() - covered) * 0.3f);
        moved(true);
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (w != ow) { for (CodeDoc.Line l : doc.lines) l.rows = null; counted = 0; }
        limit();
        if (isFocused() && h < oh || w != ow && isFocused()) reveal();
    }

    @Override public void computeScroll() {
        if (!scroller.computeScrollOffset()) return;
        scrollX = scroller.getCurrX();
        scrollY = scroller.getCurrY();
        limit();
        postInvalidateOnAnimation();
    }

    // ---- Drawing ----

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight(), n = doc.lines.size();
        int firstRow = (int) (scrollY / row), first = lineAt(firstRow), last = lineAt((int) ((scrollY + h) / row));
        doc.colour(last);
        CodeDoc.At a = doc.from(), b = doc.to(), cur = doc.cursor;
        boolean chosen = doc.selected();
        for (int i = first; i <= last && i < n; i++) {
            CodeDoc.Line l = doc.lines.get(i);
            int[] rows = rows(l);
            float top = above(i) * row - scrollY;
            String mark = marks.get(i);
            if (mark != null) { fill.setColor(0xFF1C0A0E); c.drawRect(0, top, w, top + rows.length * row, fill); }
            else if (i == cur.line() && !chosen) { fill.setColor(Hud.PANEL); c.drawRect(0, top, w, top + rows.length * row, fill); }
            for (int p = 0; p < rows.length; p++) {
                float y = top + p * row;
                if (y > h || y + row < 0) continue;
                int from = rows[p], to = p + 1 < rows.length ? rows[p + 1] : l.s.length();
                float left = gutter - scrollX - x(l, from);
                if (p == 0) guides(c, l, y, left);
                if (!found.isEmpty()) found(c, i, from, to, l, left, y);
                if (chosen && i >= a.line() && i <= b.line()) {
                    int s = i == a.line() ? Math.max(from, a.col()) : from, e = i == b.line() ? Math.min(to, b.col()) : to;
                    if (s < e || i < b.line() && p == rows.length - 1) {
                        fill.setColor(Hud.mix(accent, 0.32f));
                        c.drawRect(left + x(l, s), y, left + x(l, Math.max(s, e)) + (i < b.line() && p == rows.length - 1 ? letter / 2 : 0), y + row, fill);
                    }
                }
                if (pair != null) for (CodeDoc.At q : pair) if (q.line() == i && q.col() >= from && q.col() < to) {
                    fill.setColor(Hud.mix(accent, 0.3f));
                    c.drawRect(left + x(l, q.col()), y, left + x(l, q.col() + 1), y + row, fill);
                }
                row(c, l, from, to, left, y + base, w);
                if (mark != null && p == rows.length - 1 && !wrap) {
                    text.setColor(Hud.fade(Hud.BAD, 0xC0));
                    c.drawText(mark, 0, Math.min(mark.length(), 120), left + x(l, to) + letter * 3, y + base, text);
                }
            }
            if (!wrap) widest = Math.max(widest, (int) x(l, l.s.length()) + (mark == null ? 0 : (int) ((mark.length() + 3) * letter)));
        }
        // The numbers are drawn last, over text that is moved sideways.
        fill.setColor(Hud.INK);
        c.drawRect(0, 0, gutter - letter * 0.5f, h, fill);
        text.setTextAlign(Paint.Align.RIGHT);
        for (int i = first; i <= last && i < n; i++) {
            float y = above(i) * row - scrollY;
            boolean bad = marks.containsKey(i);
            if (bad) { fill.setColor(Hud.BAD); c.drawRect(0, y, Hud.dp(getContext(), 3), y + row, fill); }
            text.setColor(bad ? Hud.BAD : i == cur.line() ? accent : Hud.fade(Hud.DIM, 0x90));
            c.drawText(String.valueOf(i + 1), gutter - letter * 1.1f, y + base, text);
        }
        text.setTextAlign(Paint.Align.LEFT);
        if (scrollX > 0) { fill.setColor(Hud.LINE); c.drawRect(gutter - letter * 0.5f, 0, gutter - letter * 0.5f + 1, h, fill); }

        if (composing != null && composing[0].line() == composing[1].line()) {
            float[] p = place(composing[0]);
            fill.setColor(accent);
            c.drawRect(p[0], p[1] + row - 3, p[0] + x(doc.lines.get(composing[0].line()), composing[1].col()) - x(doc.lines.get(composing[0].line()), composing[0].col()), p[1] + row - 1, fill);
        }
        if (isFocused() && !chosen && blink) {
            float[] p = place(cur);
            if (p[0] >= gutter - letter * 0.5f) { fill.setColor(accent); c.drawRect(p[0] - 1, p[1] + row * 0.08f, p[0] + Hud.dp(getContext(), 2) - 1, p[1] + row * 0.94f, fill); }
        }
        shape.setColor(accent);
        if (chosen) { handle(c, place(a), 1); handle(c, place(b), 2); }
        else if (handle && isFocused()) handle(c, place(cur), 3);
        bar(c, w, h);
    }

    /** Thin lines that show how deep the code is. */
    private void guides(Canvas c, CodeDoc.Line l, float y, float left) {
        int step = doc.indent.contains("\t") ? 1 : Math.max(2, doc.indent.length()), i = 0;
        char k = doc.indent.contains("\t") ? '\t' : ' ';
        while (i < l.s.length() && l.s.charAt(i) == k) i++;
        fill.setColor(Hud.RAISED);
        for (int g = step; g < i; g += step) { float x = left + x(l, g); if (x > gutter) c.drawRect(x, y, x + 1, y + row, fill); }
    }

    private void found(Canvas c, int line, int from, int to, CodeDoc.Line l, float left, float y) {
        int lo = 0, hi = found.size();
        while (lo < hi) { int m = (lo + hi) / 2; if (found.get(m)[0].line() < line) lo = m + 1; else hi = m; }
        fill.setColor(0xFF4A3A12);
        for (; lo < found.size() && found.get(lo)[0].line() == line; lo++) {
            int s = Math.max(from, found.get(lo)[0].col()), e = Math.min(to, found.get(lo)[1].col());
            if (s < e) c.drawRect(left + x(l, s), y, left + x(l, e), y + row, fill);
        }
    }

    private void row(Canvas c, CodeDoc.Line l, int from, int to, float left, float y, int w) {
        if (from >= to) return;
        // Only what can be seen: one line can be as long as a book.
        if (xs(l) == PLAIN) {
            from = Math.max(from, (int) ((gutter - letter - left) / letter));
            to = Math.min(to, (int) ((w - left) / letter) + 1);
        }
        int[] t = l.tokens;
        if (t == null || t.length == 0) { run(c, l, from, to, left, y, COLOURS[0]); return; }
        for (int k = 0; k < t.length; k++) {
            int s = Math.max(from, t[k] >> 4), e = Math.min(to, k + 1 < t.length ? t[k + 1] >> 4 : l.s.length());
            if (k == 0) s = from;
            if (s >= to) break;
            if (s < e) run(c, l, s, e, left, y, COLOURS[t[k] & 15]);
        }
    }

    private void run(Canvas c, CodeDoc.Line l, int from, int to, float left, float y, int colour) {
        text.setColor(colour);
        if (xs(l) == PLAIN) { if (from < to) c.drawText(l.s, from, to, left + from * letter, y, text); return; }
        for (int i = from; i < to; ) {
            if (l.s.charAt(i) == '\t') { i++; continue; }
            int e = i;
            while (e < to && l.s.charAt(e) != '\t') e++;
            float x = left + x(l, i);
            if (x < getWidth() && left + x(l, e) > 0) c.drawText(l.s, i, e, x, y, text);
            i = e;
        }
    }

    /** The scroll bar, only while it moves. */
    private void bar(Canvas c, int w, int h) {
        float all = above(doc.lines.size()) * row;
        if (!moving && scroller.isFinished() || all <= h) return;
        float len = Math.max(Hud.dp(getContext(), 24), h * h / (all + h * 0.4f)), y = (h - len) * Math.min(1, scrollY / (all - h * 0.6f));
        fill.setColor(0x805B6E75);
        c.drawRect(w - Hud.dp(getContext(), 3), y, w, y + len, fill);
        if (scroller.isFinished()) postInvalidateDelayed(700);
    }

    private void handle(Canvas c, float[] p, int which) {
        float r = Hud.dp(getContext(), 9), x = p[0], y = p[1] + row;
        if (y < 0 || y > getHeight() + r || x < gutter - letter) return;
        float cx = which == 1 ? x - r : which == 2 ? x + r : x, cy = y + (which == 3 ? r * 1.4f : r);
        drop.reset();
        drop.addCircle(cx, cy, r, Path.Direction.CW);
        if (which == 1) drop.addRect(cx, cy - r, cx + r, cy, Path.Direction.CW);
        else if (which == 2) drop.addRect(cx - r, cy - r, cx, cy, Path.Direction.CW);
        else { drop.moveTo(x, y); drop.lineTo(cx + r * 0.8f, cy - r * 0.6f); drop.lineTo(cx - r * 0.8f, cy - r * 0.6f); drop.close(); }
        c.drawPath(drop, shape);
    }

    // ---- Fingers ----

    private int handleAt(float x, float y) {
        if (doc.selected()) {
            for (int i = 2; i >= 1; i--) { float[] p = place(i == 1 ? doc.from() : doc.to()); if (near(p, i == 1 ? -9 : 9, x, y)) return i; }
        } else if (handle && near(place(doc.cursor), 0, x, y)) return 3;
        return 0;
    }

    private boolean near(float[] p, int side, float x, float y) {
        float r = Hud.dp(getContext(), 22), dx = x - p[0] - Hud.dp(getContext(), side), dy = y - p[1] - row - Hud.dp(getContext(), 9);
        return dy > -Hud.dp(getContext(), 12) && dx * dx + dy * dy < r * r;
    }

    @SuppressLint("ClickableViewAccessibility") @Override public boolean onTouchEvent(MotionEvent e) {
        boolean mouse = e.isFromSource(InputDevice.SOURCE_MOUSE);
        int what = e.getActionMasked();
        if (what == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true);
            drag = mouse ? 0 : handleAt(e.getX(), e.getY());
            if (drag != 0) {
                float[] p = place(drag == 1 ? doc.from() : drag == 2 ? doc.to() : doc.cursor);
                offX = p[0] - e.getX();
                offY = p[1] + row / 2 - e.getY();
                if (drag == 1) { CodeDoc.At a = doc.from(), b = doc.to(); doc.select(b, a); } else if (drag == 2) { CodeDoc.At a = doc.from(), b = doc.to(); doc.select(a, b); }
                removeCallbacks(hide);
                if (menu != null) menu.hide(60_000);
                return true;
            }
        }
        if (drag != 0) {
            if (what == MotionEvent.ACTION_MOVE) { dragX = e.getX() + offX; dragY = e.getY() + offY; dragged(); edge(); }
            else if (what == MotionEvent.ACTION_UP || what == MotionEvent.ACTION_CANCEL) {
                int was = drag;
                drag = 0;
                held = null;
                removeCallbacks(edge);
                if (glass != null) { glass.dismiss(); glass = null; }
                if (doc.selected()) menu(); else if (was == 3) { postDelayed(hide, 4000); }
            }
            return true;
        }
        if (mouse && what == MotionEvent.ACTION_MOVE && e.isButtonPressed(MotionEvent.BUTTON_PRIMARY)) {
            drag = 4;
            offX = offY = 0;
            CodeDoc.At a = at(e.getX(), e.getY());
            held = new CodeDoc.At[]{a, a};
            requestFocus();
            return true;
        }
        pinch.onTouchEvent(e);
        if (!pinch.isInProgress()) gestures.onTouchEvent(e);
        if (what == MotionEvent.ACTION_UP || what == MotionEvent.ACTION_CANCEL) { moving = false; invalidate(); if (menu != null) menu.hide(0); }
        return true;
    }

    private void dragged() {
        CodeDoc.At a = at(dragX, dragY), was = doc.cursor;
        if (drag == 4) {
            CodeDoc.At[] w = held[0].equals(held[1]) ? null : doc.word(a);
            CodeDoc.At lo = w == null || a.compareTo(w[0]) < 0 ? a : w[0], hi = w == null ? a : w[1];
            if (a.compareTo(held[0]) < 0) doc.select(held[1], lo); else doc.select(held[0], hi.compareTo(held[1]) < 0 ? held[1] : hi);
        } else if (drag == 3) doc.go(a);
        else if (!a.equals(doc.anchor)) doc.select(doc.anchor, a);
        if (was.equals(doc.cursor)) return;
        performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE);
        moved(false);
        if (drag < 4 || held != null && !held[0].equals(held[1])) {
            if (glass == null) glass = new Magnifier.Builder(this).build();
            float[] p = place(doc.cursor);
            glass.show(p[0], p[1] + row / 2);
        }
    }

    /** Choosing near the upper or lower end moves the text. */
    private void edge() {
        removeCallbacks(edge);
        if (drag == 0) return;
        float high = row, low = getHeight() - covered - row;
        int step = dragY < high ? (int) ((dragY - high) / 3) : dragY > low ? (int) ((dragY - low) / 3) : 0;
        int side = wrap ? 0 : dragX > getWidth() - letter * 2 ? (int) letter : dragX < gutter + letter && scrollX > 0 ? (int) -letter : 0;
        if (step == 0 && side == 0) return;
        scrollY += step;
        scrollX += side;
        limit();
        dragged();
        invalidate();
        postOnAnimation(edge);
    }

    private final class Touch extends GestureDetector.SimpleOnGestureListener {
        private boolean sideways;

        @Override public boolean onDown(MotionEvent e) { sideways = false; return true; }

        @Override public boolean onScroll(MotionEvent from, MotionEvent e, float dx, float dy) {
            if (!moving) { sideways = Math.abs(dx) > Math.abs(dy) * 1.5f; moving = true; if (menu != null) menu.hide(60_000); }
            // A thumb moves in a curve: scrolling down must not also shift the text sideways.
            if (sideways) scrollX += (int) dx; else scrollY += Math.round(dy);
            limit();
            invalidate();
            return true;
        }

        @Override public boolean onFling(MotionEvent from, MotionEvent e, float vx, float vy) {
            scroller.fling(scrollX, scrollY, sideways ? (int) -vx : 0, sideways ? 0 : (int) -vy, 0, Integer.MAX_VALUE, 0, (int) Math.max(0, above(doc.lines.size()) * row - (getHeight() - covered) * 0.6f));
            postInvalidateOnAnimation();
            return true;
        }

        @Override public boolean onSingleTapUp(MotionEvent e) {
            boolean had = isFocused();
            CodeDoc.At a = at(e.getX(), e.getY());
            if (e.getX() < gutter - letter * 0.5f) {
                String m = marks.get(a.line());
                if (m != null) { host.marker(m); return true; }
            }
            CodeDoc.At was = doc.cursor;
            boolean chosen = doc.selected();
            endMenu();
            composing = null;
            doc.go(a);
            handle = !e.isFromSource(InputDevice.SOURCE_MOUSE);
            removeCallbacks(hide);
            postDelayed(hide, 4000);
            requestFocus();
            keyboard.showSoftInput(CodeView.this, 0);
            moved(true);
            if (had && !chosen && a.equals(was)) menu();   // a tap on the cursor offers to paste
            return true;
        }

        @Override public boolean onDoubleTap(MotionEvent e) { word(e); if (doc.selected()) menu(); return true; }

        @Override public void onLongPress(MotionEvent e) {
            if (e.isFromSource(InputDevice.SOURCE_MOUSE)) return;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            word(e);
            if (!doc.selected()) { menu(); return; }
            held = new CodeDoc.At[]{doc.from(), doc.to()};
            drag = 4;
            offX = offY = 0;
        }

        private void word(MotionEvent e) {
            endMenu();
            requestFocus();
            CodeDoc.At[] w = doc.word(at(e.getX(), e.getY()));
            if (w == null) doc.go(at(e.getX(), e.getY())); else doc.select(w[0], w[1]);
            composing = null;
            moved(false);
        }
    }

    @Override public boolean onGenericMotionEvent(MotionEvent e) {
        if (e.getActionMasked() != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(e);
        float step = ViewConfiguration.get(getContext()).getScaledVerticalScrollFactor(), v = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
        if ((e.getMetaState() & KeyEvent.META_CTRL_ON) != 0) { size(Math.max(8, Math.min(32, sp + Math.signum(v)))); host.zoomed(sp); return true; }
        if ((e.getMetaState() & KeyEvent.META_SHIFT_ON) != 0) scrollX -= (int) (v * step); else { scrollY -= (int) (v * step); scrollX += (int) (e.getAxisValue(MotionEvent.AXIS_HSCROLL) * step); }
        limit();
        invalidate();
        return true;
    }

    // ---- The menu for cut, copy and paste ----

    private void menu() {
        if (menu != null) { menu.hide(0); menu.invalidate(); menu.invalidateContentRect(); return; }
        menu = startActionMode(new ActionMode.Callback2() {
            @Override public boolean onCreateActionMode(ActionMode m, Menu to) { return true; }
            @Override public boolean onPrepareActionMode(ActionMode m, Menu to) {
                to.clear();
                if (doc.selected()) { to.add(0, android.R.id.cut, 0, "Cut"); to.add(0, android.R.id.copy, 1, "Copy"); }
                if (getContext().getSystemService(ClipboardManager.class).hasPrimaryClip()) to.add(0, android.R.id.paste, 2, "Paste");
                to.add(0, android.R.id.selectAll, 3, "Select all");
                if (doc.selected()) to.add(0, 1, 4, "Comment");
                return true;
            }
            @Override public boolean onActionItemClicked(ActionMode m, MenuItem i) {
                if (i.getItemId() == 1) change(doc::comment); else command(i.getItemId());
                if (i.getItemId() != android.R.id.selectAll) endMenu(); else menu();
                return true;
            }
            @Override public void onDestroyActionMode(ActionMode m) { menu = null; }
            @Override public void onGetContentRect(ActionMode m, View v, Rect r) {
                float[] a = place(doc.from()), b = place(doc.to());
                boolean one = a[1] == b[1];
                r.set((int) (one ? a[0] : gutter), (int) Math.max(0, a[1]), (int) (one ? Math.max(a[0] + 1, b[0]) : getWidth()), (int) Math.max(1, Math.min(getHeight(), b[1] + row + Hud.dp(getContext(), 20))));
            }
        }, ActionMode.TYPE_FLOATING);
    }

    private void endMenu() { if (menu != null) menu.finish(); menu = null; }

    boolean command(int id) {
        ClipboardManager board = getContext().getSystemService(ClipboardManager.class);
        if (id == android.R.id.selectAll) { doc.select(new CodeDoc.At(0, 0), doc.end()); moved(false); return true; }
        if (id == android.R.id.cut || id == android.R.id.copy) {
            boolean line = !doc.selected();   // nothing chosen means this line, as in other code editors
            String s = line ? doc.line(doc.cursor.line()) + "\n" : doc.selection();
            if (s.length() > 300_000) { android.widget.Toast.makeText(getContext(), "That is too much for the clipboard.", android.widget.Toast.LENGTH_LONG).show(); return true; }
            board.setPrimaryClip(ClipData.newPlainText("Code", s));
            if (id == android.R.id.cut) change(line ? doc::deleteLine : () -> doc.insert(""));
            return true;
        }
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
            ClipData clip = board.getPrimaryClip();
            CharSequence t = clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).coerceToText(getContext());
            if (t != null && t.length() > 0) change(() -> doc.together(() -> doc.insert(t.toString())));
            return true;
        }
        return false;
    }

    // ---- Changes that do not come from the keyboard on the screen ----

    /** Runs a change of the text and shows it. */
    void change(Runnable r) {
        composing = null;
        int was = doc.version;
        r.run();
        if (was != doc.version) { keyboard.restartInput(this); host.edited(); }
        handle = false;
        moved(true);
    }

    /** After every movement of the cursor. */
    private void moved(boolean show) {
        active = System.currentTimeMillis();
        blink = true;
        removeCallbacks(blinking);
        if (isFocused()) postDelayed(blinking, 550);
        pair = doc.brackets();
        if (batch == 0) tellKeyboard();
        host.moved();
        if (show) reveal(); else invalidate();
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED);
    }

    private void tellKeyboard() {
        keyboard.updateSelection(this, doc.offset(doc.from()), doc.offset(doc.to()), composing == null ? -1 : doc.offset(composing[0]), composing == null ? -1 : doc.offset(composing[1]));
    }

    @Override protected void onFocusChanged(boolean on, int direction, Rect from) {
        super.onFocusChanged(on, direction, from);
        active = System.currentTimeMillis();
        removeCallbacks(blinking);
        if (on) post(blinking); else { handle = false; composing = null; }
        invalidate();
    }

    @Override public void onWindowFocusChanged(boolean on) { super.onWindowFocusChanged(on); if (on && isFocused()) { active = System.currentTimeMillis(); removeCallbacks(blinking); post(blinking); } }

    @Override protected void onDetachedFromWindow() { removeCallbacks(blinking); removeCallbacks(hide); endMenu(); if (glass != null) glass.dismiss(); super.onDetachedFromWindow(); }

    /** Moves the cursor: -1 and 1 for left and right, with a unit from KeyEvent. */
    void step(int code, boolean select, boolean far) {
        CodeDoc.At c = doc.cursor, to = c;
        String s = doc.line(c.line());
        boolean keep = false;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (doc.selected() && !select) to = doc.from();
                else if (c.col() == 0) to = c.line() > 0 ? new CodeDoc.At(c.line() - 1, doc.line(c.line() - 1).length()) : c;
                else {
                    int i = CodeDoc.before(s, c.col());
                    if (far) { while (i > 0 && !Lex.word(s.charAt(i))) i--; while (i > 0 && Lex.word(s.charAt(i - 1))) i--; }
                    to = new CodeDoc.At(c.line(), i);
                }
            }
            case KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (doc.selected() && !select) to = doc.to();
                else if (c.col() == s.length()) to = c.line() + 1 < doc.lines.size() ? new CodeDoc.At(c.line() + 1, 0) : c;
                else {
                    int i = CodeDoc.after(s, c.col());
                    if (far) { while (i < s.length() && !Lex.word(s.charAt(i))) i++; while (i < s.length() && Lex.word(s.charAt(i))) i++; }
                    to = new CodeDoc.At(c.line(), i);
                }
            }
            case KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN -> {
                keep = true;
                float[] p = place(c);
                if (wanted < 0) wanted = p[0] + scrollX;
                boolean up = code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_PAGE_UP;
                float by = code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN ? row : Math.max(row, getHeight() - covered - row * 2);
                float y = p[1] + row / 2 + (up ? -by : by);
                if (y + scrollY < 0) to = new CodeDoc.At(0, 0);
                else if (y + scrollY > above(doc.lines.size()) * row) to = doc.end();
                else to = at(wanted - scrollX, y);
            }
            case KeyEvent.KEYCODE_MOVE_HOME -> {
                int in = 0;
                while (in < s.length() && Character.isWhitespace(s.charAt(in))) in++;
                to = far ? new CodeDoc.At(0, 0) : new CodeDoc.At(c.line(), c.col() == in ? 0 : in);   // first to where the code begins
            }
            case KeyEvent.KEYCODE_MOVE_END -> to = far ? doc.end() : new CodeDoc.At(c.line(), s.length());
            default -> { return; }
        }
        composing = null;
        if (select) doc.select(doc.anchor, to); else doc.go(to);
        handle = false;
        float w = wanted;
        moved(true);
        wanted = keep ? w : -1;
    }

    private int accentKey;

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        boolean ctrl = e.isCtrlPressed(), shift = e.isShiftPressed(), alt = e.isAltPressed();
        if (code != KeyEvent.KEYCODE_DPAD_UP && code != KeyEvent.KEYCODE_DPAD_DOWN) wanted = -1;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { if (alt) change(() -> doc.move(code == KeyEvent.KEYCODE_DPAD_DOWN)); else step(code, shift, ctrl); return true; }
            case KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END -> { step(code, shift, ctrl); return true; }
            case KeyEvent.KEYCODE_DEL -> { if (ctrl && !doc.selected()) step(KeyEvent.KEYCODE_DPAD_LEFT, true, true); change(doc::backspace); return true; }
            case KeyEvent.KEYCODE_FORWARD_DEL -> { change(doc::delete); return true; }
            case KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (ctrl) return host.shortcut(code, e); change(() -> doc.type("\n")); return true; }
            case KeyEvent.KEYCODE_TAB -> { if (ctrl) return host.shortcut(code, e); if (shift) change(() -> doc.shift(false)); else if (doc.selected() || !host.complete()) change(doc::tab); return true; }
            case KeyEvent.KEYCODE_CUT -> { return command(android.R.id.cut); }
            case KeyEvent.KEYCODE_COPY -> { return command(android.R.id.copy); }
            case KeyEvent.KEYCODE_PASTE -> { return command(android.R.id.paste); }
            default -> { }
        }
        if (ctrl && !alt) {
            switch (code) {
                case KeyEvent.KEYCODE_Z -> { if (shift) change(doc::redo); else change(doc::undo); }
                case KeyEvent.KEYCODE_Y -> change(doc::redo);
                case KeyEvent.KEYCODE_A -> command(android.R.id.selectAll);
                case KeyEvent.KEYCODE_X -> command(android.R.id.cut);
                case KeyEvent.KEYCODE_C -> command(android.R.id.copy);
                case KeyEvent.KEYCODE_V -> command(android.R.id.paste);
                case KeyEvent.KEYCODE_D -> change(doc::duplicate);
                case KeyEvent.KEYCODE_SLASH -> change(doc::comment);
                case KeyEvent.KEYCODE_K -> { if (shift) change(doc::deleteLine); }
                default -> { return host.shortcut(code, e) || super.onKeyDown(code, e); }
            }
            return true;
        }
        int c = e.getUnicodeChar();
        if (c == 0 || Character.isISOControl(c)) return super.onKeyDown(code, e);
        if ((c & KeyCharacterMap.COMBINING_ACCENT) != 0) { accentKey = c & KeyCharacterMap.COMBINING_ACCENT_MASK; return true; }
        if (accentKey != 0) { int both = KeyCharacterMap.getDeadChar(accentKey, c); String s = both != 0 ? "" : new String(Character.toChars(accentKey)); accentKey = 0; if (both != 0) c = both; else if (c == ' ') { change(() -> doc.type(s)); return true; } else change(() -> doc.type(s)); }
        String s = new String(Character.toChars(c));
        change(() -> doc.type(s));
        return true;
    }

    // ---- The keyboard on the screen ----

    @Override public boolean onCheckIsTextEditor() { return true; }

    @Override public InputConnection onCreateInputConnection(EditorInfo i) {
        // Keyboards correct and complete ordinary words; in code that does harm. This kind of field makes all of them send exactly what is typed.
        i.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        i.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_ENTER_ACTION | EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
        i.initialSelStart = doc.offset(doc.from());
        i.initialSelEnd = doc.offset(doc.to());
        String before = before(2000);
        i.setInitialSurroundingSubText(before + (doc.selection().length() < 2000 ? doc.selection() : "") + after(2000), i.initialSelStart - before.length());
        return new Typing();
    }

    private String before(int n) {
        CodeDoc.At a = doc.from();
        StringBuilder b = new StringBuilder(doc.line(a.line()).substring(0, a.col()));
        for (int i = a.line() - 1; i >= 0 && b.length() < n; i--) b.insert(0, doc.line(i) + "\n");
        return b.length() > n ? b.substring(b.length() - n) : b.toString();
    }

    private String after(int n) {
        CodeDoc.At a = doc.to();
        StringBuilder b = new StringBuilder(doc.line(a.line()).substring(a.col()));
        for (int i = a.line() + 1; i < doc.lines.size() && b.length() < n; i++) b.append('\n').append(doc.line(i));
        return b.length() > n ? b.substring(0, n) : b.toString();
    }

    private final class Typing extends BaseInputConnection {
        Typing() { super(CodeView.this, true); }

        private void did(int version) {
            handle = false;
            if (version != doc.version) host.edited();
            moved(true);
        }

        @Override public CharSequence getTextBeforeCursor(int n, int flags) { return before(Math.min(n, 100_000)); }
        @Override public CharSequence getTextAfterCursor(int n, int flags) { return after(Math.min(n, 100_000)); }
        @Override public CharSequence getSelectedText(int flags) { return doc.selected() ? doc.selection() : null; }
        @Override public int getCursorCapsMode(int modes) { return 0; }

        @TargetApi(31) @Override public SurroundingText getSurroundingText(int before, int after, int flags) {
            String b = before(Math.min(before, 100_000)), s = doc.selected() ? doc.selection() : "", a = after(Math.min(after, 100_000));
            return new SurroundingText(b + s + a, b.length(), b.length() + s.length(), doc.offset(doc.from()) - b.length());
        }

        @Override public ExtractedText getExtractedText(ExtractedTextRequest r, int flags) {
            ExtractedText t = new ExtractedText();
            String b = before(4000), s = doc.selected() ? doc.selection() : "";
            t.text = b + s + after(4000);
            t.startOffset = doc.offset(doc.from()) - b.length();
            t.selectionStart = b.length();
            t.selectionEnd = b.length() + s.length();
            t.partialStartOffset = t.partialEndOffset = -1;
            return t;
        }

        /** Replaces what is being composed, or the choice, and changes only the part that is different. */
        private void put(String s) {
            CodeDoc.At a = composing != null ? composing[0] : doc.from(), b = composing != null ? composing[1] : doc.to();
            String was = doc.text(a, b);
            int same = 0;
            while (same < Math.min(was.length(), s.length()) && was.charAt(same) == s.charAt(same)) same++;
            if (was.indexOf('\n') >= 0) same = 0;
            doc.replace(new CodeDoc.At(a.line(), a.col() + same), b, s.substring(same));
            composing = new CodeDoc.At[]{a, doc.cursor};
        }

        @Override public boolean commitText(CharSequence t, int where) {
            int v = doc.version;
            String s = t.toString();
            if (composing == null || composing[0].equals(composing[1])) { composing = null; if (s.length() == 1) doc.type(s); else doc.insert(s); }
            else { put(s); composing = null; }
            did(v);
            return true;
        }

        @Override public boolean setComposingText(CharSequence t, int where) {
            int v = doc.version;
            if (composing == null && t.length() == 1 && !Lex.word(t.charAt(0))) { doc.type(t.toString()); did(v); return true; }
            put(t.toString());
            if (t.length() == 0) composing = null;
            did(v);
            return true;
        }

        @Override public boolean setComposingRegion(int start, int end) {
            composing = start == end ? null : new CodeDoc.At[]{doc.at(Math.min(start, end)), doc.at(Math.max(start, end))};
            invalidate();
            return true;
        }

        @Override public boolean finishComposingText() { if (composing != null) { composing = null; if (batch == 0) tellKeyboard(); invalidate(); } return true; }

        @Override public boolean deleteSurroundingText(int before, int after) {
            int v = doc.version;
            composing = null;
            if (before == 1 && after == 0) doc.backspace();
            else {
                int at = doc.offset(doc.from()), to = doc.offset(doc.to());
                CodeDoc.At a = doc.at(at - before), b = doc.at(to + after);
                if (!doc.selected()) doc.replace(a, b, "");
                else { CodeDoc.At f = doc.from(), t = doc.to(); doc.together(() -> { doc.replace(t, b, ""); doc.replace(a, f, ""); }); }
            }
            did(v);
            return true;
        }

        @Override public boolean deleteSurroundingTextInCodePoints(int before, int after) {
            String b = before(before * 2), a = after(after * 2);
            return deleteSurroundingText(b.length() - b.offsetByCodePoints(b.length(), -Math.min(before, b.codePointCount(0, b.length()))), a.offsetByCodePoints(0, Math.min(after, a.codePointCount(0, a.length()))));
        }

        @Override public boolean setSelection(int start, int end) { doc.select(doc.at(start), doc.at(end)); moved(true); return true; }
        @Override public boolean performContextMenuAction(int id) {
            if (id == android.R.id.undo) { change(doc::undo); return true; }
            if (id == android.R.id.redo) { change(doc::redo); return true; }
            return command(id);
        }
        @Override public boolean performEditorAction(int action) { change(() -> doc.type("\n")); return true; }
        @Override public boolean beginBatchEdit() { batch++; return true; }
        @Override public boolean endBatchEdit() { if (batch > 0 && --batch == 0) tellKeyboard(); return batch > 0; }
        @Override public void closeConnection() { batch = 0; composing = null; super.closeConnection(); }
    }

    // ---- Screen readers ----

    @Override public CharSequence getAccessibilityClassName() { return "android.widget.EditText"; }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo i) {
        super.onInitializeAccessibilityNodeInfo(i);
        i.setEditable(true);
        i.setMultiLine(true);
        if (doc.lines.size() < 2000) {
            i.setText(doc.toString());
            i.setTextSelection(doc.offset(doc.anchor), doc.offset(doc.cursor));
            i.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION);
        } else i.setText(doc.line(doc.cursor.line()));   // the whole of a long file would not fit
        for (var a : List.of(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT, AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY, AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE, AccessibilityNodeInfo.AccessibilityAction.ACTION_CUT,
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)) i.addAction(a);
    }

    @Override public boolean performAccessibilityAction(int action, Bundle b) {
        switch (action) {
            case AccessibilityNodeInfo.ACTION_SET_SELECTION -> { doc.select(doc.at(b == null ? 0 : b.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT)), doc.at(b == null ? 0 : b.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT))); moved(true); }
            case AccessibilityNodeInfo.ACTION_SET_TEXT -> {
                CharSequence t = b == null ? "" : b.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "");
                if (doc.lines.size() < 2000) change(() -> doc.replace(new CodeDoc.At(0, 0), doc.end(), t.toString()));
                else change(() -> doc.replace(new CodeDoc.At(doc.cursor.line(), 0), new CodeDoc.At(doc.cursor.line(), doc.line(doc.cursor.line()).length()), t.toString()));
            }
            case AccessibilityNodeInfo.ACTION_COPY -> command(android.R.id.copy);
            case AccessibilityNodeInfo.ACTION_CUT -> command(android.R.id.cut);
            case AccessibilityNodeInfo.ACTION_PASTE -> command(android.R.id.paste);
            case AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { scrollY += getHeight() * 3 / 4; limit(); invalidate(); }
            case AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { scrollY -= getHeight() * 3 / 4; limit(); invalidate(); }
            default -> { return super.performAccessibilityAction(action, b); }
        }
        return true;
    }
}
