package dev.pocketvm.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.widget.Toast;

import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Owns the running sessions and keeps Android from killing them while the app is in the background. */
public final class VmService extends Service {
    private static final String STOP = "stop";
    static final String CHANNEL = "vm";
    static final List<TerminalSession> SESSIONS = new ArrayList<>();
    static MainActivity ui;
    static DesktopActivity desktopUi;
    /** The screen that Android is showing now, or null. Only that one can ask the user for something. */
    static volatile android.app.Activity front;
    /**
     * The session that runs the desktop, the ones that install something, the one that adds a kernel for the real virtual machine,
     * and the one that keeps services such as databases running. They are also in SESSIONS.
     */
    static TerminalSession desktop, desktopInstall, setup, kernel, services;
    private static PowerManager.WakeLock awake;
    private static VmService me;
    private static final Map<Integer, Integer> USES = new HashMap<>();

    static TerminalSession openDesktop(Context c, int width, int height, int dpi, boolean phone) throws Exception {
        if (desktop != null && desktop.isRunning()) return desktop;
        if (desktop != null) SESSIONS.remove(desktop);
        desktop = open(c, "Desktop log", "/usr/local/bin/vm-desktop", "start", width + "x" + height, String.valueOf(dpi), phone ? "phone" : "session");
        desktop.updateSize(80, 24);   // a session only starts once it has a size, and this one has no screen
        return desktop;
    }

    static TerminalSession open(Context c, String name, String... command) throws Exception {
        return run(c, name, Ubuntu.launch(c, command));
    }

    static TerminalSession run(Context c, String name, Ubuntu.Launch l) {
        TerminalSession s = new TerminalSession(l.path(), c.getFilesDir().getPath(), l.args(), l.env(), 5000, CLIENT);
        s.mSessionName = name;
        SESSIONS.add(s);
        begin(c);
        Guard.start(c);
        if (SESSIONS.size() == 1) Tools.started(c);
        return s;
    }

    /**
     * Linux starts or stops using hardware that Android only gives to apps in front, or to a service that says so. Call it after the permission was granted.
     * type: ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA and so on.
     */
    static void use(int type, boolean on) {
        synchronized (USES) { USES.merge(type, on ? 1 : -1, Integer::sum); }
        new Handler(Looper.getMainLooper()).post(() -> { if (me != null) me.show(); });
    }

    /** Whether one of the app's screens is showing. */
    static boolean visible() { return ui != null && ui.hasWindowFocus() || desktopUi != null && desktopUi.hasWindowFocus(); }

    static void toast(String text) {
        new Handler(Looper.getMainLooper()).post(() -> { if (visible()) Toast.makeText(ui != null ? ui : desktopUi, text, Toast.LENGTH_LONG).show(); });
    }

    /** Long downloads would stop when the screen turns off, so installations keep the processor awake, and nothing else does. */
    static synchronized void keepAwake(Context c, boolean on) {
        if (awake == null) awake = c.getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KernelNest:install");
        if (on && !awake.isHeld()) awake.acquire(3 * 60 * 60 * 1000L);
        if (!on && awake.isHeld()) awake.release();
    }

    /** Something is about to start, so the service must stay: in the background Android would not allow a new one. */
    static volatile boolean hold;

    /** Ends the service once nothing needs it any more. */
    static boolean idle(Context c) {
        if (!SESSIONS.isEmpty() || Installer.running || hold || LanguageJobs.pending()) return false;
        c.stopService(new Intent(c, VmService.class));
        return true;
    }

    static void close(Context c, TerminalSession s) {
        s.finishIfRunning();
        SESSIONS.remove(s);
        if (s == desktop) desktop = null;
        if (s == desktopInstall) desktopInstall = null;
        if (s == setup) setup = null;
        if (s == kernel) kernel = null;
        if (s == services) services = null;
        if (SESSIONS.isEmpty()) { Guard.end(); Pulse.silence(); Firewall.idle(); }
        if (!idle(c)) begin(c);
    }

    /** Android refuses this while the app is in the background, where installations follow each other. The service that runs already is enough then. */
    private static void begin(Context c) {
        try { c.startForegroundService(new Intent(c, VmService.class)); }
        catch (IllegalStateException e) { if (me == null) throw e; me.show(); }
    }

    /** Shows the progress of an installation in the permanent message. */
    static void update() { if (me != null) me.show(); }

    static void closeAll(Context c) { for (TerminalSession s : new ArrayList<>(SESSIONS)) close(c, s); }

    /** The same, but a machine with its own kernel is shut down in order first. then runs on the main thread, right away if nothing has to be waited for. */
    static void closeAll(Context c, Runnable then) {
        if (Engine.now == null) { closeAll(c); then.run(); }
        else Engine.now.off(() -> { closeAll(c); then.run(); });
    }

    static void channel(Context c) {
        c.getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(CHANNEL, "Running sessions", NotificationManager.IMPORTANCE_LOW));
    }

    @Override public void onCreate() { me = this; Battery.watch(getApplicationContext()); }

    @Override public void onDestroy() { me = null; Battery.unwatch(getApplicationContext()); }

    private void show() {
        channel(this);
        PendingIntent open = PendingIntent.getActivity(this, 0, 
                // The same intent as the app icon, so it brings back whichever screen was open.
                new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, VmService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        int n = SESSIONS.size();
        keepAwake(this, setup != null && setup.isRunning() || desktopInstall != null && desktopInstall.isRunning() || kernel != null && kernel.isRunning() || Installer.running || LanguageJobs.busy());
        Notification.Builder b = new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(Installer.running ? "Setting up a virtual machine" : Ubuntu.name(Ubuntu.root(this)) + " is running")
                .setContentText(Installer.running ? "Keep the phone online until it finishes" : n == 1 ? "1 session open" : n + " sessions open")
                .setContentIntent(open).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build());
        if (!Installer.running) LanguageJobs.describe(this, b);
        Notification note = b.build();
        int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        synchronized (USES) { for (Map.Entry<Integer, Integer> e : USES.entrySet()) if (e.getValue() > 0) types |= e.getKey(); }
        try { startForeground(1, note, types); }
        catch (SecurityException | IllegalStateException e) { startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE); }   // begun while the app was in the background
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        show();
        if (intent != null && STOP.equals(intent.getAction())) {
            Installer.cancelled = true;
            closeAll(this, () -> idle(this));
            if (desktopUi != null) desktopUi.finish();
            if (ui != null) ui.finishAndRemoveTask();
        }
        idle(this);
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private static final TerminalSessionClient CLIENT = new TerminalSessionClient() {
        @Override public void onTextChanged(TerminalSession s) { if (ui != null) ui.onText(s); }
        @Override public void onTitleChanged(TerminalSession s) { }
        @Override public void onSessionFinished(TerminalSession s) {
            if (s == desktop && desktopUi != null) desktopUi.onDesktopEnded(s.getExitStatus());
            if ((s == setup || s == desktopInstall || s == kernel) && awake != null && awake.isHeld()) awake.release();
            LanguageJobs.finished(s);
            if (s == desktop && s.getExitStatus() == 0 && me != null) {   // logged out: nothing is left to look at
                close(me, s);
                if (ui != null) ui.onFinished(s);
                return;
            }
            if (s == services && me != null) close(me, s);   // it ends when no service is left
            Engine e = Engine.now;
            if (e != null && s == e.session) {
                if (e.ended()) return;   // someone waited for this and goes on
                if (ui != null) ui.engineOff(e); else if (e.over) close(me, s);
            }
            else if (e != null && e.owns(s) && ui != null) ui.closeSession(s);
            else if (ui != null) ui.onFinished(s);
        }
        @Override public void onCopyTextToClipboard(TerminalSession s, String text) { if (ui != null) ui.copy(text); }
        @Override public void onPasteTextFromClipboard(TerminalSession s) { if (ui != null) ui.paste(); }
        @Override public void onBell(TerminalSession s) { }
        @Override public void onColorsChanged(TerminalSession s) { if (ui != null) ui.onText(s); }
        @Override public void onTerminalCursorStateChange(boolean on) { }
        @Override public Integer getTerminalCursorStyle() { return 0; }
        @Override public void logError(String t, String m) { Log.e(t, m); }
        @Override public void logWarn(String t, String m) { Log.w(t, m); }
        @Override public void logInfo(String t, String m) { }
        @Override public void logDebug(String t, String m) { }
        @Override public void logVerbose(String t, String m) { }
        @Override public void logStackTraceWithMessage(String t, String m, Exception e) { Log.e(t, m, e); }
        @Override public void logStackTrace(String t, Exception e) { Log.e(t, "error", e); }
    };
}
