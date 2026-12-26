package dev.pocketvm.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.InetAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Limits what Linux programs can reach over the network. It uses the tunnel that also records traffic (see Capture): Android hands it every packet of this app,
 * and native/capture.c passes on only what the rules allow. While it is switched on but does not work, no machine starts.
 * It covers this app's programs and no other app. Programs on the phone itself, at 127.0.0.1, do not go through a tunnel.
 */
final class Firewall {
    /** The rules, as in capture.c. */
    static final int OFF = 0, HOME = 1, WEB = 3, NOTHING = 4;
    static final String PREF = "firewall";
    private static final String STARTING = "The firewall is still starting. Try again in a moment.";
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable REST = Firewall::rest;
    private static volatile boolean up, starting;
    /** Why it does not work, for the user. */
    private static volatile String why = "";
    private static Context app;
    private static WeakReference<AlertDialog> offered = new WeakReference<>(null);

    static int mode(Context c) { return Ubuntu.prefs(c).getInt(PREF, OFF); }
    static boolean starting() { return starting; }

    static String name(int mode) { return switch (mode) { case HOME -> "Protect my network"; case WEB -> "Websites only"; case NOTHING -> "No network"; default -> "Off"; }; }

    /** One of the app's screens has come to the front. */
    static void wake(Activity a) {
        app = a.getApplicationContext();
        MAIN.removeCallbacks(REST);
        if (mode(a) != OFF && !up && !starting) start(null, null);
    }

    /** A screen or a session has gone. The tunnel ends with the last of them. */
    static void idle() { MAIN.removeCallbacks(REST); MAIN.postDelayed(REST, 5000); }

    private static void rest() {
        if (!up || VmService.front != null || !VmService.SESSIONS.isEmpty() || Installer.running) return;
        stop();
    }

    private static void stop() {
        up = false;
        WORK.execute(() -> {
            Capture.release();
            unwatch();
        });
    }

    private static void unwatch() {
        if (network != null) app.getSystemService(android.net.ConnectivityManager.class).unregisterNetworkCallback(network);
        network = null;
    }

    /** Another network has other name servers. */
    private static final class Network extends android.net.ConnectivityManager.NetworkCallback {
        @Override public void onLinkPropertiesChanged(android.net.Network n, android.net.LinkProperties p) { WORK.execute(() -> Capture.servers(app)); }
        @Override public void onCapabilitiesChanged(android.net.Network n, android.net.NetworkCapabilities k) { WORK.execute(() -> Capture.servers(app)); }   // only now it is known to have internet
        @Override public void onLost(android.net.Network n) { WORK.execute(() -> Capture.servers(app)); }
    }
    private static Network network;   // only touched by WORK

    /** Throws unless Linux programs may start now. Every way to start one passes here. */
    static void gate(Context c) throws IOException {
        if (mode(c) == OFF || up) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            if (!starting && VmService.front == null) { app = c.getApplicationContext(); MAIN.post(() -> { if (!up && !starting) start(null, null); }); }
            for (int i = 0; i < 100 && !up && (starting || i < 5); i++) try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            if (up) return;
        }
        throw new IOException(starting ? STARTING : "The firewall is on but not working. " + why);
    }

    /** Runs something on the main thread once the firewall has started, or has failed to. */
    static void after(Runnable r) { if (starting) MAIN.postDelayed(() -> after(r), 100); else r.run(); }

    /** ask: the screen that may show Android's question, or null when it must not appear. done: runs on the main thread. */
    private static void start(Activity ask, Runnable done) {
        starting = true;
        Context c = app;
        int mode = mode(c);
        WORK.execute(() -> {
            String no;
            try { no = Capture.hold(c, ask, () -> rules(c, mode)); }
            catch (InterruptedException | RuntimeException e) { Log.w("Firewall", "start", e); no = "Android did not start it. Try again."; }
            String result = no;
            if (no != null) unwatch();
            MAIN.post(() -> {
                up = result == null; starting = false; why = up ? "" : result;
                if (done != null) done.run();
                else if (!up && VmService.front != null) Toast.makeText(c, "The firewall is not working, so machines cannot start. " + why, Toast.LENGTH_LONG).show();
                if (up) idle();   // everything may have been closed in the meantime
            });
        });
    }

    /** Hands the rules to the engine. A proxy stays reachable, or nothing would work in networks that need one. */
    private static void rules(Context c, int mode) {
        byte[] address = null;
        int port = 0;
        String proxy = mode == OFF || mode == NOTHING ? "" : Ubuntu.proxy(c);
        int at = proxy.lastIndexOf(':');
        if (at > 0) try { port = Integer.parseInt(proxy.substring(at + 1)); address = InetAddress.getByName(proxy.substring(0, at)).getAddress(); }
        catch (IOException | NumberFormatException e) { Log.w("Firewall", "proxy", e); }
        Capture.servers(c);
        if (network == null) c.getSystemService(android.net.ConnectivityManager.class).registerNetworkCallback(new android.net.NetworkRequest.Builder().build(), network = new Network());
        Capture.rules(mode, address, port);
    }

    /** Android has ended the tunnel: the user switched it off there, or another VPN took its place. */
    static void lost() {
        MAIN.post(() -> {
            if (!up) return;
            why = "It was switched off in Android, or another VPN was switched on. Choose it again in Settings, Firewall.";
            stop();
            if (!VmService.SESSIONS.isEmpty()) Bridge.notice(app, "The firewall has stopped", "Running Linux programs are not limited any more. Close the machine, or switch the firewall on again.");
        });
    }

    // ---- For the user ----

    static void choose(Activity a, Runnable changed) {
        int now = mode(a), stopped = up ? Capture.rules(-1, null, 0) : 0;
        String state = now == OFF ? "Off" : up ? stopped == 0 ? "On" : "On, " + stopped + " packets stopped" : starting ? "Starting" : "Not working";
        Sheet s = new Sheet(a, "Firewall", state, Hud.ACCENT);
        option(a, s, changed, now, HOME, "Linux gets the internet, but not your router, computers, cameras and other devices at home.");
        option(a, s, changed, now, WEB, "As above, and only websites and downloads. Other services such as SSH and mail are blocked.");
        option(a, s, changed, now, NOTHING, "For programs you do not trust. Updates and downloads in machines stop as well.");
        option(a, s, changed, now, OFF, "Linux programs can reach everything this phone can reach.");
        s.show();
    }

    private static void option(Activity a, Sheet s, Runnable changed, int now, int mode, String detail) {
        s.option(name(mode), detail, now == mode, () -> { if (mode != now || mode != OFF && !up) set(a, mode, changed); });
    }

    private static void set(Activity a, int mode, Runnable changed) {
        app = a.getApplicationContext();
        Ubuntu.prefs(a).edit().putInt(PREF, mode).apply();
        if (starting) { after(() -> set(a, mode, changed)); return; }
        if (mode == OFF) { if (up) stop(); changed.run(); return; }
        if (up) { WORK.execute(() -> rules(app, mode)); changed.run(); return; }
        start(a, () -> {
            changed.run();
            if (a.isFinishing() || a.isDestroyed()) return;
            if (up) Toast.makeText(a, "The firewall is on.", Toast.LENGTH_SHORT).show();
            else new AlertDialog.Builder(a).setTitle("The firewall is not working").setMessage(why + "\n\nMachines do not start while it is switched on but not working.")
                    .setNegativeButton("Turn it off", (d, w) -> set(a, OFF, changed)).setPositiveButton("Try again", (d, w) -> set(a, mode, changed)).show();
        });
    }

    /** Asks once, as soon as there is a machine to protect the network from. */
    static void offer(Activity a, Runnable changed) {
        if (Ubuntu.prefs(a).contains(PREF) || offered.get() != null && offered.get().isShowing()) return;
        offered = new WeakReference<>(new AlertDialog.Builder(a).setTitle("Turn on the firewall?").setCancelable(false)
                .setMessage("Programs in a machine can then use the internet, but not reach your router, computers and other devices at home.\n\n"
                        + "Android will ask about a VPN connection and show a key at the top. Nothing goes to a server: everything is checked on this phone. Another VPN cannot run at the same time.")
                .setNegativeButton("Leave it off", (d, w) -> set(a, OFF, changed)).setPositiveButton("Turn on", (d, w) -> set(a, HOME, changed)).show());
    }

    /** Shows Android's question. Returns why it was not allowed, or null. */
    static String consent(Context c, Activity a) throws InterruptedException {
        if (Capture.other(c)) return "Another VPN is on, and Android allows only one at a time. Switch it off in Android's settings first.";
        Intent ask = VpnService.prepare(c);
        if (ask == null) return null;
        if (a == null) return "Android has to ask you about it again. Choose it in Settings, Firewall.";
        try { return Capture.question(a, ask) ? null : "It needs your OK to Android's question about a VPN connection. It stays on this phone: nothing goes to a server."; }
        catch (ActivityNotFoundException e) { return "This phone has no support for VPNs, and the firewall needs one."; }
    }
}
