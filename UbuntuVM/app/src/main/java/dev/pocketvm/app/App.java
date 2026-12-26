package dev.pocketvm.app;

import android.app.Application;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Runs before every other part of the app. */
public final class App extends Application {
    /**
     * When Android ends the app, for an update or for lack of memory, programs of a machine can live on without it on some phones. Nothing can reach them any
     * more, but a second start would then share its files, its screen and, with Volt, even its disk with them. So a new app begins by ending what the last one left.
     */
    @Override public void onCreate() {
        super.onCreate();
        List<Integer> left = new ArrayList<>();
        String[] all = new File("/proc").list((d, n) -> Character.isDigit(n.charAt(0)));   // Android shows an app only its own
        if (all != null) for (String n : all) {
            int pid = Integer.parseInt(n);
            try { if (pid != Process.myPid() && Os.stat("/proc/" + n).st_uid == Process.myUid()) { Process.sendSignal(pid, 9); left.add(pid); } }
            catch (ErrnoException e) { /* it has just ended */ }
        }
        if (left.isEmpty()) return;
        Log.i("KernelNest", "ended " + left.size() + " programs left over from before");
        for (long end = SystemClock.uptimeMillis() + 1000; SystemClock.uptimeMillis() < end; SystemClock.sleep(20)) {
            left.removeIf(p -> !new File("/proc/" + p).exists());
            if (left.isEmpty()) return;
        }
    }
}
