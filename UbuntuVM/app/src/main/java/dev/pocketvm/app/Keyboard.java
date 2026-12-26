package dev.pocketvm.app;

import android.app.Activity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;

/** Keeps Android's on-screen keyboard closed until the user turns it on. Real keyboards always work. */
final class Keyboard {
    private final Activity activity;
    private final View target;
    private final Runnable changed;
    private boolean seen;
    boolean on;

    Keyboard(Activity activity, View target, Runnable changed) {
        this.activity = activity;
        this.target = target;
        this.changed = changed;
        block();
    }

    private void block() { activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM); }

    void toggle() {
        on = !on;
        seen = false;
        target.requestFocus();
        if (on) {
            activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            show(8);
        } else {
            activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(target.getWindowToken(), 0);
            block();
        }
        changed.run();
    }

    /** Android ignores the request until it has noticed that the window accepts a keyboard again. */
    private void show(int tries) {
        if (!on || seen || tries == 0) return;
        activity.getSystemService(InputMethodManager.class).showSoftInput(target, 0);
        target.postDelayed(() -> show(tries - 1), 120);
    }

    /** Tells whether the keyboard is on screen, so closing it with the back gesture also counts as turning it off. */
    void insets(WindowInsets in) {
        boolean visible = in.isVisible(WindowInsets.Type.ime());
        if (visible) seen = true;
        else if (on && seen) { on = seen = false; block(); changed.run(); }
    }
}
