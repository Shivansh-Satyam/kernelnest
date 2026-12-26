package dev.pocketvm.app;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

/** Burn-in protection for OLED screens: shifts the picture a little every minute, dims it when idle, then turns every pixel black. */
final class ScreenCare {
    static final String PREF = "screen_care";
    private static final int[][] SHIFTS = {{0, 0}, {3, 0}, {3, 3}, {0, 3}, {-3, 3}, {-3, 0}, {-3, -3}, {0, -3}, {3, -3}};
    private static final long DIM = 60_000, BLACK = 180_000;

    private final Activity activity;
    private final View content;
    private final View black;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::tick;
    private long touched = System.currentTimeMillis();
    private int step;
    private boolean dim;

    /** Call after setContentView. */
    ScreenCare(Activity activity, View content) {
        this.activity = activity;
        this.content = content;
        black = new View(activity);
        black.setBackgroundColor(0xFF000000);
        black.setVisibility(View.GONE);
        ((ViewGroup) activity.getWindow().getDecorView()).addView(black, new FrameLayout.LayoutParams(-1, -1));
    }

    void resume() { touch(); handler.removeCallbacks(tick); handler.postDelayed(tick, 15_000); }

    void pause() { handler.removeCallbacks(tick); touch(); }

    /** Call for every input. Returns true when it only woke the screen and must do nothing else. */
    boolean touch() {
        touched = System.currentTimeMillis();
        boolean wasBlack = black.getVisibility() == View.VISIBLE;
        if (dim) { dim = false; brightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE); }
        if (wasBlack) black.setVisibility(View.GONE);
        return wasBlack;
    }

    private void tick() {
        handler.postDelayed(tick, 15_000);
        if (!Ubuntu.prefs(activity).getBoolean(PREF, true)) { content.setTranslationX(0); content.setTranslationY(0); return; }
        int[] s = SHIFTS[++step / 4 % SHIFTS.length];
        content.setTranslationX(s[0]);
        content.setTranslationY(s[1]);
        long idle = System.currentTimeMillis() - touched;
        if (idle > DIM && !dim) { dim = true; brightness(0.02f); }
        if (idle > BLACK) { black.bringToFront(); black.setVisibility(View.VISIBLE); }
    }

    private void brightness(float v) {
        WindowManager.LayoutParams p = activity.getWindow().getAttributes();
        p.screenBrightness = v;
        activity.getWindow().setAttributes(p);
    }
}
