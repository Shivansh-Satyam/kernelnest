package dev.pocketvm.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.termux.terminal.TerminalSession;

/**
 * Runs a script inside the current machine, in a session like any other. Its output goes to SCRIPT.out, and its exit code to SCRIPT.done.
 * engine: starts or stops the machine with its own kernel: start, systemd, say LINE, open, off, cut, usb NAME, nousb NAME, ports LIST.
 */
public final class TestRun extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String script = i.getStringExtra("script");
        if (i.hasExtra("machine")) Ubuntu.use(c, new java.io.File(c.getFilesDir(), i.getStringExtra("machine")));
        if (i.hasExtra("raw")) {   // as the app itself, outside Linux: what a program could do that broke out of the machine
            try { new ProcessBuilder("/system/bin/sh", i.getStringExtra("raw")).redirectErrorStream(true).redirectOutput(new java.io.File(c.getFilesDir(), "raw.out")).start(); }
            catch (java.io.IOException e) { Log.e("TestRun", "raw", e); }
            return;
        }
        if (i.hasExtra("engine")) { engine(c, i.getStringExtra("engine")); return; }
        try {
            TerminalSession s = VmService.open(c, "Test", "/bin/sh", "-c", "sh " + script + " > " + script + ".out 2>&1 < /dev/null; echo $? > " + script + ".done");
            s.updateSize(100, 30);
        } catch (Exception e) { Log.e("TestRun", script, e); }
    }

    private static void engine(Context c, String what) {
        String[] w = what.split(" ", 2);
        android.os.Handler main = new android.os.Handler(c.getMainLooper());
        new Thread(() -> {
            try {
                Engine now = Engine.now;
                switch (w[0]) {
                    case "start", "systemd" -> {
                        long t = System.nanoTime();
                        Engine e = Engine.prepare(c, Ubuntu.root(c), w[0].equals("systemd"), n -> { });
                        Log.i("TestRun", "prepared in " + (System.nanoTime() - t) / 1000000 + " ms");
                        main.post(() -> { e.start(); e.session.updateSize(100, 30); });
                        while (!e.ready && !e.over && e.failure == null && System.nanoTime() - t < 300_000_000_000L) Thread.sleep(50);
                        Log.i("TestRun", (e.ready ? "guest is ready" : "guest did not start: " + e.failure) + " after " + (System.nanoTime() - t) / 1000000 + " ms");
                    }
                    case "say" -> now.say(w[1]);
                    case "open" -> main.post(() -> now.open().updateSize(90, 25));
                    case "off" -> main.post(() -> now.off(null));
                    case "cut" -> main.post(now::cut);
                    case "ports" -> { Ubuntu.prefs(c).edit().putString(now.root.getName() + "." + Engine.PORTS, w[1]).commit(); Log.i("TestRun", "ports: " + now.ports()); }
                    case "usb", "nousb" -> { for (android.hardware.usb.UsbDevice d : c.getSystemService(android.hardware.usb.UsbManager.class).getDeviceList().values()) { if (w[0].equals("usb")) now.attach(d); else now.detach(d.getDeviceName()); Log.i("TestRun", w[0] + " " + d.getDeviceName() + " done"); } }
                    default -> Log.i("TestRun", "engine " + now + (now == null ? "" : " ready " + now.ready + " over " + now.over + " failure " + now.failure));
                }
            } catch (Exception e) { Log.e("TestRun", what, e); }
        }).start();
    }
}
