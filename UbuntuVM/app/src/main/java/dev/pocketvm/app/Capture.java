package dev.pocketvm.app;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.ProxyInfo;
import android.net.VpnService;
import android.os.Binder;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Records network traffic without root. Android shows the network card to no app, but it gives a VPN app the packets of other programs to pass on.
 * This is such a VPN, only without a server behind it: native/capture.c passes everything on from the phone itself, and copies the packets to whoever records.
 * It exists only while someone does.
 */
public final class Capture extends VpnService {
    private static final int REQUEST = 78;
    /** The tunnel's own addresses. They are reserved for tests and for books, so no real network uses them. Recordings show the phone's real ones instead. */
    private static final byte[] MINE4 = {(byte) 198, 18, 0, 1}, MINE6 = {0x20, 1, 0x0d, (byte) 0xb8, 0x76, 0x6d, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};
    private static final Object LOCK = new Object();
    /** Bound for as long as there are users. phone: whether the VPN covers the whole phone. */
    private static volatile Capture me;
    private static int users;
    private static boolean phone, guarded;   // guarded: the firewall is one of the users
    private static volatile boolean revoked;
    private static CountDownLatch bound, answer;

    private static final ServiceConnection LINK = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) { me = ((Door) b).service; bound.countDown(); }
        @Override public void onServiceDisconnected(ComponentName n) { }
    };

    private static native void start(int tun, boolean phone, byte[] mine4, byte[] mine6);
    private native void run();
    private static native void stop();
    private static native int listen(int fd, boolean phone, int seconds, int snap, String[] filter, long[] counts, String[] unclear);
    private native int keep();
    private static native boolean six();
    /** Sets the firewall's rules, unless they are -1, and one address that stays reachable. Returns how many packets they have stopped. */
    private static native int limit(int rules, byte[] open, int port);
    static int rules(int rules, byte[] open, int port) { System.loadLibrary("capture"); return limit(rules, open, port); }

    /**
     * packets [--phone] [--seconds N] [--snap N] [--stdin] [--verbose] [filter]: writes a recording in pcap format until the caller goes away, or with --stdin until its
     * input ends. With --check it only says whether the filter makes sense. The commands for people are vm-capture and the usual tools.
     */
    static int packets(Bridge.Call c) throws Exception {
        boolean whole = false, stdin = false, verbose = false, check = false;
        int seconds = 0, snap = 0, i = 0;
        for (; i < c.args.length && c.args[i].startsWith("--"); i++) switch (c.args[i]) {
            case "--phone" -> whole = true;
            case "--stdin" -> stdin = true;
            case "--verbose" -> verbose = true;
            case "--check" -> check = true;
            case "--seconds" -> seconds = number(c.arg(++i, ""));
            case "--snap" -> snap = number(c.arg(++i, ""));
            default -> { return c.fail("Unknown option " + c.args[i]); }
        }
        String[] filter = java.util.Arrays.copyOfRange(c.args, i, c.args.length);
        System.loadLibrary("capture");
        long[] counts = new long[2];
        String[] unclear = new String[1];
        if (listen(-1, whole, 0, 0, filter, counts, unclear) < 0) return c.fail("This filter is not clear at \"" + unclear[0] + "\".");
        if (check) return 0;
        if (!c.may("capture")) return 1;
        if (stdin) c.input();
        String no = join(c, whole);
        if (no != null) return no.isEmpty() ? 1 : c.fail(no);
        int why;
        try {
            if (verbose) c.error("Recording " + (whole ? "all apps of the phone" : "Linux programs") + (seconds > 0 ? " for " + seconds + (seconds == 1 ? " second." : " seconds.") : ". Press Ctrl+C to end."));
            why = listen(c.fd(), whole, seconds, snap, filter, counts, unclear);
        } finally { leave(); }
        if (verbose && why != 1) c.error(counts[0] == 1 ? "1 packet recorded." : counts[0] + " packets recorded.");
        if (counts[1] > 0) c.error(counts[1] + " packets are missing, because the program that reads them was too slow.");
        if (why == 2) return c.fail(revoked ? "The recording has ended: the VPN was switched off in Android, or another one was switched on." : "The recording has ended: Android closed it.");
        return 0;
    }

    private static int number(String s) { try { return Math.max(0, Integer.parseInt(s)); } catch (NumberFormatException e) { throw new IllegalArgumentException("\"" + s + "\" is not a number."); } }

    // ---- Starting and ending with the first and the last user ----

    /** Returns null when packets are coming, or else why they do not. */
    private static String join(Bridge.Call c, boolean whole) throws InterruptedException {
        synchronized (LOCK) {
            if (me != null && revoked) end(c.app);
            if (me == null) {
                String no = consent(c);
                if (no == null) no = begin(c.app, whole);
                if (no != null) return no;
            } else if (whole && !phone) return guarded ? "The firewall is on, and it covers only Linux programs. Turn it off in the app's settings to record the whole phone."
                    : "Only Linux programs are being recorded right now. End that recording first, then start the one of the whole phone.";   // a wider VPN would cut their connections
            users++;
            return null;
        }
    }

    /** Keeps the tunnel up for the firewall. rules: hands them over before the first packet. Returns null, or why it does not work. */
    static String hold(Context c, Activity ask, Runnable rules) throws InterruptedException {
        System.loadLibrary("capture");
        synchronized (LOCK) {
            if (guarded) { rules.run(); return null; }
            if (me != null && revoked) end(c);
            if (me != null && phone) return "The whole phone is being recorded right now. End that recording first.";
            String no = me == null ? Firewall.consent(c, ask) : null;
            if (no != null) return no;
            guarded = true;
            rules.run();
            no = me == null ? begin(c, false) : null;
            if (no != null) { guarded = false; limit(0, null, 0); return no; }
            users++;
            return null;
        }
    }

    static void release() {
        synchronized (LOCK) { if (!guarded) return; guarded = false; limit(0, null, 0); }
        leave();
    }

    private static void leave() { synchronized (LOCK) { if (--users == 0 && me != null) end(me.getApplicationContext()); } }

    private static String begin(Context c, boolean whole) throws InterruptedException {
        bound = new CountDownLatch(1);
        revoked = false;
        String no = "Android did not start the VPN that recording needs. Try again.";
        if (!c.bindService(new Intent(c, Capture.class), LINK, Context.BIND_AUTO_CREATE) || !bound.await(10, TimeUnit.SECONDS)) { c.unbindService(LINK); return no; }
        Capture s = me;
        ParcelFileDescriptor tun = null;
        try {
            int kept = guarded ? -1 : s.keep();   // the firewall lets nothing go around it, so open connections end
            tun = s.open(whole);
            if (tun != null && kept >= 0) s.keep();   // what began in between
        } catch (RuntimeException e) { Log.w("Capture", "start", e); }
        if (tun == null) { c.unbindService(LINK); me = null; return no; }
        start(tun.detachFd(), whole, MINE4, MINE6);
        new Thread(() -> { Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND); s.run(); }, "capture").start();
        return null;
    }

    private static void end(Context c) {
        stop();
        me = null;
        c.unbindService(LINK);
    }

    /** Creates the interface. null: Android refuses. */
    private ParcelFileDescriptor open(boolean whole) {
        Builder b = new Builder().setSession(guarded ? "Firewall for Linux programs" : whole ? "Recording the whole phone" : "Recording Linux programs").setMtu(1500)
                .setConfigureIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PendingIntent.FLAG_IMMUTABLE))
                .setMetered(false)    // as the network below it
                .setUnderlyingNetworks(null);
        if (!guarded) b.allowBypass();   // what is connected already stays on the real network
        try {
            b.addAddress(InetAddress.getByAddress(MINE4), 32).addRoute(InetAddress.getByAddress(new byte[4]), 0);
            if (six()) b.addAddress(InetAddress.getByAddress(MINE6), 128).addRoute(InetAddress.getByAddress(new byte[16]), 0);
            else b.allowFamily(android.system.OsConstants.AF_INET6);
            if (whole) for (InetAddress d : names(this)) b.addDnsServer(d);   // Android looks up names for all apps; this way it asks through the tunnel
            else b.addAllowedApplication(getPackageName());                   // Linux programs ask by themselves
        } catch (UnknownHostException | PackageManager.NameNotFoundException e) { throw new IllegalStateException(e); }
        ProxyInfo proxy = getSystemService(ConnectivityManager.class).getDefaultProxy();
        if (proxy != null) b.setHttpProxy(proxy);
        ParcelFileDescriptor f = b.establish();
        if (f != null) phone = whole;
        return f;
    }

    /** The network this app uses. While it records, Android calls the tunnel that; this is the one below it. */
    static Network network(ConnectivityManager cm) {
        Network now = cm.getActiveNetwork(), best = null;
        if (!ours(cm.getNetworkCapabilities(now))) return now;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities k = cm.getNetworkCapabilities(n);
            if (k == null || k.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || !k.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
            if (best == null || k.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && !k.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) best = n;   // Android prefers these as well
        }
        return best;
    }

    static boolean ours(NetworkCapabilities k) { return k != null && k.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && k.getOwnerUid() == Process.myUid(); }

    private static native void servers(byte[] all);

    /** Tells the firewall which name servers the network has. */
    static void servers(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        LinkProperties p = cm.getLinkProperties(network(cm));
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(8 * 17);
        if (p != null) for (InetAddress d : p.getDnsServers()) {
            if (!b.hasRemaining()) break;
            byte[] a = d.getAddress();
            b.put((byte) (a.length == 4 ? 4 : 6)).put(java.util.Arrays.copyOf(a, 16));
        }
        System.loadLibrary("capture");
        byte[] now = java.util.Arrays.copyOf(b.array(), b.position());
        if (java.util.Arrays.equals(now, told)) return;   // while they are written, none of them can be reached
        servers(told = now);
    }
    private static byte[] told;

    /** The name servers of the real network. */
    private static List<InetAddress> names(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        List<InetAddress> l = new ArrayList<>();
        LinkProperties p = cm.getLinkProperties(network(cm));
        if (p != null) for (InetAddress d : p.getDnsServers()) if (!d.isLinkLocalAddress() && !d.isLoopbackAddress() && (d.getAddress().length == 4 || six())) l.add(d);
        return l;
    }

    // ---- Android's question ----

    /** Makes sure that this app may be the phone's VPN. Returns why not, or null. */
    private static String consent(Bridge.Call call) throws InterruptedException {
        Context c = call.app;
        if (other(c)) return "Another VPN is on, and Android allows only one at a time. Switch it off in Android's settings, then start the recording again.";
        try {
            Intent ask = prepare(c);
            if (ask == null) return null;
            Activity a = VmService.front;
            for (int i = 0; a == null && i < 10; i++) { Thread.sleep(100); a = VmService.front; }
            if (a == null) {
                Bridge.notice(c, "Linux wants to record network traffic", "Open the app and try again to allow it.");
                return "Android first has to ask you about this. Open the app and try again.";
            }
            Activity front = a;
            CountDownLatch mine = answer = new CountDownLatch(1);
            boolean[] missing = {false};
            front.runOnUiThread(() -> { try { front.startActivityForResult(ask, REQUEST); } catch (ActivityNotFoundException e) { missing[0] = true; mine.countDown(); } });
            for (int i = 0; i < 600 && !mine.await(200, TimeUnit.MILLISECONDS); i++) if (call.over()) return "";
            if (missing[0]) return "This phone has no support for VPNs, and recording needs one.";
            return prepare(c) == null ? null : "Recording needs your OK to Android's question about a VPN connection. It stays on this phone: nothing goes to a server. Try again and choose OK.";
        } catch (RuntimeException e) { Log.w("Capture", "consent", e); return "Android does not allow a VPN here, and recording needs one."; }
    }

    /** Shows Android's question on a screen and waits for the answer. */
    static boolean question(Activity a, Intent ask) throws InterruptedException {
        CountDownLatch mine = answer = new CountDownLatch(1);
        ActivityNotFoundException[] missing = {null};
        a.runOnUiThread(() -> { try { a.startActivityForResult(ask, REQUEST); } catch (ActivityNotFoundException e) { missing[0] = e; mine.countDown(); } });
        mine.await(2, TimeUnit.MINUTES);
        if (missing[0] != null) throw missing[0];
        return prepare(a.getApplicationContext()) == null;
    }

    /** Whether another app's VPN is on. Asking Android for ours would end it without a word. */
    static boolean other(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities k = cm.getNetworkCapabilities(n);
            if (k != null && k.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && !ours(k)) return true;   // ours may still be ending
        }
        return false;
    }

    /** Both screens pass Android's answer on to this. */
    static void answered(int request) { CountDownLatch l = answer; if (request == REQUEST && l != null) l.countDown(); }

    // ---- Service ----

    /** Whether a connection belongs to a Linux program and not to another app. Android tells only the VPN that is on. */
    @SuppressWarnings("unused")   // called by the engine
    private boolean linux(int protocol, byte[] from, int fromPort, byte[] to, int toPort) throws UnknownHostException {
        return getSystemService(ConnectivityManager.class).getConnectionOwnerUid(protocol, new InetSocketAddress(InetAddress.getByAddress(from), fromPort),
                new InetSocketAddress(InetAddress.getByAddress(to), toPort)) == Process.myUid();
    }

    private static final class Door extends Binder { final Capture service; Door(Capture service) { this.service = service; } }

    /** Android itself binds to it as well, with an action. */
    @Override public IBinder onBind(Intent i) { return SERVICE_INTERFACE.equals(i.getAction()) ? super.onBind(i) : new Door(this); }

    /** The user switched it off, or started another VPN. */
    @Override public void onRevoke() {
        revoked = true;
        new Thread(Capture::stop, "capture-end").start();
        Firewall.lost();
    }
}
