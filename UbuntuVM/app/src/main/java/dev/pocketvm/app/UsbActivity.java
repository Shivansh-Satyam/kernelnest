package dev.pocketvm.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Android opens this, unseen, when something is plugged in and the user has chosen the app for it. That choice also allows the device:
 * with "always" ticked, boards that restart as a new device while they are programmed do not bring up the question again.
 */
public final class UsbActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        // The same intent as the app icon, so it brings back whichever screen was open.
        startActivity(new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        finish();
    }
}
