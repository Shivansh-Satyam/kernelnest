package dev.pocketvm.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.InputType;
import android.util.SparseIntArray;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

/** Draws Ubuntu's screen and turns touches, a mouse and keyboards into desktop input. */
final class DesktopView extends View {
    static final int LEFT = 1, MIDDLE = 2, RIGHT = 4;
    static final int CTRL = 0xFFE3, ALT = 0xFFE9, SUPER = 0xFFEB, SHIFT = 0xFFE1, BACKSPACE = 0xFF08, ENTER = 0xFF0D, TAB = 0xFF09, ESC = 0xFF1B;

    /** Runs before a typed key so on-screen CTRL, ALT and SUPER can apply to it; the returned task runs after. */
    interface Modifiers { Runnable press(); }

    Rfb rfb;
    Modifiers modifiers;
    /** Laptop-style touchpad instead of touching things directly. */
    boolean touchpad;
    /** For the phone interface: one finger scrolls, and holding it first drags. */
    boolean phone;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
    private Bitmap screen, shape;
    private int hotX, hotY;
    private float px, py, scale = 1, zoom = 1, offX, offY;

    // The gesture in progress
    private float downX, downY, lastX, lastY, spread, scroll, scrollX;
    private int held, fingers;
    private boolean moved, used, pinching, scrolling, pressing;
    private float speed;
    private long lastTap;
    private final Runnable longPress = () -> {
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        if (phone && !touchpad) { pressing = true; return; }
        used = true;
        click(RIGHT);
    };

    DesktopView(Context c) {
        super(c);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setDefaultFocusHighlightEnabled(false);
        setPointerIcon(android.view.PointerIcon.getSystemIcon(c, android.view.PointerIcon.TYPE_NULL));
    }

    void setScreen(Bitmap b) {
        boolean first = screen == null;
        screen = b;
        if (first) { px = b.getWidth() / 2f; py = b.getHeight() / 2f; }
        if (first && phone) moveTo(px, py);   // until the first movement the server draws its own arrow into the picture
        fit();
    }

    void setPointer(Bitmap b, int x, int y) { shape = b; hotX = x; hotY = y; invalidate(); }

    // ---- Where the screen is drawn ----

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) { fit(); }

    private void fit() {
        if (screen == null || getWidth() == 0) return;
        View whole = (View) getParent();
        // The full height even while the keyboard covers part of it, so opening the keyboard does not shrink everything.
        scale = Math.min((float) getWidth() / screen.getWidth(), (float) whole.getHeight() / screen.getHeight()) * zoom;
        // Centre on the pointer, so what was tapped last stays in sight when the keyboard opens.
        offX = getWidth() / 2f - px * scale;
        offY = getHeight() / 2f - py * scale;
        follow();
    }

    /** Keeps the view inside the desktop, and the pointer inside the view. */
    private void follow() {
        float w = screen.getWidth() * scale, h = screen.getHeight() * scale, m = 24;
        float x = px * scale + offX, y = py * scale + offY;
        if (x < m) offX += m - x; else if (x > getWidth() - m) offX -= x - getWidth() + m;
        if (y < m) offY += m - y; else if (y > getHeight() - m) offY -= y - getHeight() + m;
        clamp(w, h);
    }

    private void clamp(float w, float h) {
        offX = w <= getWidth() ? (getWidth() - w) / 2 : Math.max(getWidth() - w, Math.min(0, offX));
        offY = h <= getHeight() ? (getHeight() - h) / 2 : Math.max(getHeight() - h, Math.min(0, offY));
        invalidate();
    }

    @Override protected void onDraw(Canvas c) {
        if (screen == null || rfb == null) return;
        c.save();
        c.translate(offX, offY);
        c.scale(scale, scale);
        synchronized (rfb.lock) { c.drawBitmap(screen, 0, 0, paint); }
        if (shape != null && (touchpad || !phone)) c.drawBitmap(shape, px - hotX, py - hotY, paint);
        c.restore();
    }

    // ---- Pointer ----

    private void moveTo(float x, float y) {
        if (screen == null) return;
        px = Math.max(0, Math.min(screen.getWidth() - 1, x));
        py = Math.max(0, Math.min(screen.getHeight() - 1, y));
        rfb.pointer(held, (int) px, (int) py);
        invalidate();
    }

    private void aim(float vx, float vy) { moveTo((vx - offX) / scale, (vy - offY) / scale); }

    private void hold(int buttons) { held = buttons; moveTo(px, py); }

    private void click(int button) { hold(button); hold(0); }

    private void wheel(int button, int times) { for (int i = 0; i < times; i++) click(button); }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (rfb == null || screen == null) return true;
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) return mouse(e);
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                requestFocus();
                downX = lastX = x; downY = lastY = y;
                moved = used = pinching = scrolling = pressing = false;
                removeCallbacks(fling);
                speed = scroll = 0;
                fingers = 1;
                if (!touchpad) aim(x, y);
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
            }
            case MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(longPress);
                if (held == 0 && !used) { fingers = e.getPointerCount(); spread = spread(e); lastX = midX(e); lastY = midY(e); moved = false; scroll = scrollX = 0; }
            }
            case MotionEvent.ACTION_MOVE -> {
                if (fingers >= 2) { if (e.getPointerCount() >= 2) twoFingers(e); return true; }
                if (used) return true;
                if (!moved && Math.hypot(x - downX, y - downY) > slop) {
                    moved = true;
                    removeCallbacks(longPress);
                    boolean tapThenDrag = e.getDownTime() - lastTap < 300;
                    if (phone && !touchpad && !pressing) scrolling = true;
                    else if (!touchpad) { aim(downX, downY); hold(LEFT); } else if (tapThenDrag) hold(LEFT);
                    lastX = x; lastY = y;
                }
                if (!moved) return true;
                if (scrolling) {
                    speed = speed * 0.6f + (y - lastY) * 0.4f;
                    glide(y - lastY);
                    lastX = x; lastY = y;
                    return true;
                }
                if (touchpad) {
                    float speed = Math.min(2.5f, 1 + (float) Math.hypot(x - lastX, y - lastY) / 30) / scale;
                    moveTo(px + (x - lastX) * speed, py + (y - lastY) * speed);
                    follow();
                } else aim(x, y);
                lastX = x; lastY = y;
            }
            case MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress);
                if (held != 0) hold(0);
                else if (fingers == 1 && scrolling) post(fling);
                else if (pressing && !moved) click(RIGHT);
                else if (fingers == 2 && !moved && !used) click(RIGHT);
                else if (fingers == 3 && !moved && !used) click(MIDDLE);
                else if (fingers == 1 && !moved && !used) { click(LEFT); lastTap = e.getEventTime(); }
            }
            case MotionEvent.ACTION_CANCEL -> { removeCallbacks(longPress); if (held != 0) hold(0); }
        }
        return true;
    }

    /** Turns finger movement into wheel steps. */
    private void glide(float dy) {
        float step = getResources().getDisplayMetrics().density * 30;
        scroll += dy;
        int n = (int) (scroll / step);
        wheel(n > 0 ? 8 : 16, Math.abs(n));
        scroll -= n * step;
    }

    private final Runnable fling = new Runnable() {
        @Override public void run() {
            speed *= 0.94f;
            if (Math.abs(speed) < 2) return;
            glide(speed);
            postDelayed(this, 16);
        }
    };

    private static float midX(MotionEvent e) { return (e.getX(0) + e.getX(1)) / 2; }
    private static float midY(MotionEvent e) { return (e.getY(0) + e.getY(1)) / 2; }
    private static float spread(MotionEvent e) { return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)); }

    private void twoFingers(MotionEvent e) {
        float x = midX(e), y = midY(e), s = spread(e);
        if (!pinching && !scrolling) {
            if (Math.abs(s - spread) > slop * 2) { pinching = moved = true; spread = s; lastX = x; lastY = y; }
            else if (Math.hypot(x - lastX, y - lastY) > slop) { scrolling = moved = true; lastX = x; lastY = y; }
            return;
        }
        if (pinching) {
            float before = scale, z = Math.max(1, Math.min(5, zoom * s / spread));
            scale *= z / zoom;
            zoom = z;
            offX = x - (lastX - offX) * scale / before;
            offY = y - (lastY - offY) * scale / before;
            clamp(screen.getWidth() * scale, screen.getHeight() * scale);
            spread = s;
        } else {
            float step = getResources().getDisplayMetrics().density * 16;
            scroll += y - lastY;
            scrollX += x - lastX;
            int n = (int) (scroll / step), m = (int) (scrollX / step);
            wheel(n > 0 ? 8 : 16, Math.abs(n));
            wheel(m > 0 ? 32 : 64, Math.abs(m));
            scroll -= n * step;
            scrollX -= m * step;
        }
        lastX = x; lastY = y;
    }

    private boolean mouse(MotionEvent e) {
        int b = e.getButtonState();
        held = (b & MotionEvent.BUTTON_PRIMARY) != 0 ? LEFT : 0;
        if ((b & MotionEvent.BUTTON_SECONDARY) != 0) held |= RIGHT;
        if ((b & MotionEvent.BUTTON_TERTIARY) != 0) held |= MIDDLE;
        if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) held = 0;
        aim(e.getX(), e.getY());
        return true;
    }

    @Override public boolean onGenericMotionEvent(MotionEvent e) {
        if (rfb == null || !e.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) return super.onGenericMotionEvent(e);
        if (e.getActionMasked() == MotionEvent.ACTION_SCROLL) {
            float v = e.getAxisValue(MotionEvent.AXIS_VSCROLL), h = e.getAxisValue(MotionEvent.AXIS_HSCROLL);
            wheel(v > 0 ? 8 : 16, (int) Math.ceil(Math.abs(v)));
            wheel(h < 0 ? 32 : 64, (int) Math.ceil(Math.abs(h)));
        } else mouse(e);
        return true;
    }

    // ---- Keyboard ----

    private static final SparseIntArray KEYS = new SparseIntArray();
    static {
        int[] k = {KeyEvent.KEYCODE_ENTER, ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, ENTER, KeyEvent.KEYCODE_DEL, BACKSPACE, KeyEvent.KEYCODE_FORWARD_DEL, 0xFFFF,
                KeyEvent.KEYCODE_TAB, TAB, KeyEvent.KEYCODE_ESCAPE, ESC, KeyEvent.KEYCODE_DPAD_LEFT, 0xFF51, KeyEvent.KEYCODE_DPAD_UP, 0xFF52,
                KeyEvent.KEYCODE_DPAD_RIGHT, 0xFF53, KeyEvent.KEYCODE_DPAD_DOWN, 0xFF54, KeyEvent.KEYCODE_MOVE_HOME, 0xFF50, KeyEvent.KEYCODE_MOVE_END, 0xFF57,
                KeyEvent.KEYCODE_PAGE_UP, 0xFF55, KeyEvent.KEYCODE_PAGE_DOWN, 0xFF56, KeyEvent.KEYCODE_INSERT, 0xFF63, KeyEvent.KEYCODE_SHIFT_LEFT, SHIFT,
                KeyEvent.KEYCODE_SHIFT_RIGHT, 0xFFE2, KeyEvent.KEYCODE_CTRL_LEFT, CTRL, KeyEvent.KEYCODE_CTRL_RIGHT, 0xFFE4, KeyEvent.KEYCODE_ALT_LEFT, ALT,
                KeyEvent.KEYCODE_ALT_RIGHT, 0xFFEA, KeyEvent.KEYCODE_META_LEFT, SUPER, KeyEvent.KEYCODE_META_RIGHT, 0xFFEC, KeyEvent.KEYCODE_CAPS_LOCK, 0xFFE5};
        for (int i = 0; i < k.length; i += 2) KEYS.put(k[i], k[i + 1]);
        for (int i = 0; i < 12; i++) KEYS.put(KeyEvent.KEYCODE_F1 + i, 0xFFBE + i);
    }
    private final SparseIntArray pressed = new SparseIntArray();

    private static int keysym(int cp) { return cp == '\n' ? ENTER : cp == '\t' ? TAB : cp < 0x100 ? cp : 0x01000000 | cp; }

    void tap(int keysym) {
        if (rfb == null) return;
        Runnable release = modifiers != null ? modifiers.press() : null;
        rfb.key(keysym, true);
        rfb.key(keysym, false);
        if (release != null) release.run();
    }

    void type(CharSequence s) { s.codePoints().forEach(cp -> tap(keysym(cp))); }

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        int sym = KEYS.get(code);
        if (sym == 0) {
            int u = e.getUnicodeChar(e.getMetaState() & ~(KeyEvent.META_CTRL_MASK | KeyEvent.META_ALT_MASK | KeyEvent.META_META_MASK));
            if (u <= 0) return super.onKeyDown(code, e);
            sym = keysym(u);
        }
        if (rfb == null) return true;
        boolean modifier = sym >= 0xFFE1 && sym <= 0xFFEC;
        Runnable release = !modifier && modifiers != null ? modifiers.press() : null;
        rfb.key(sym, true);
        if (release != null) { rfb.key(sym, false); release.run(); } else pressed.put(code, sym);
        return true;
    }

    @Override public boolean onKeyUp(int code, KeyEvent e) {
        int sym = pressed.get(code);
        if (sym == 0) return KEYS.get(code) != 0 || super.onKeyUp(code, e);
        pressed.delete(code);
        if (rfb != null) rfb.key(sym, false);
        return true;
    }

    @Override public boolean onCheckIsTextEditor() { return true; }

    @Override public InputConnection onCreateInputConnection(EditorInfo info) {
        info.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_ACTION_NONE;
        return new BaseInputConnection(this, false) {
            private String composing = "";
            private void replace(CharSequence s) {
                for (int i = composing.codePointCount(0, composing.length()); i > 0; i--) tap(BACKSPACE);
                type(s);
            }
            @Override public boolean commitText(CharSequence s, int cursor) {
                if (!s.toString().equals(composing)) replace(s);
                composing = "";
                return true;
            }
            @Override public boolean setComposingText(CharSequence s, int cursor) {
                String t = s.toString();
                if (t.startsWith(composing)) type(t.substring(composing.length())); else replace(t);
                composing = t;
                return true;
            }
            @Override public boolean finishComposingText() { composing = ""; return true; }
            @Override public boolean deleteSurroundingText(int before, int after) {
                for (int i = 0; i < before; i++) tap(BACKSPACE);
                for (int i = 0; i < after; i++) tap(0xFFFF);
                return true;
            }
        };
    }
}
