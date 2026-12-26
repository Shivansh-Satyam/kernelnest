package dev.pocketvm.app;

import android.app.AppOpsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.location.LocationManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Process;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** The Wi-Fi networks nearby and the current connection, for the command vm-wifi. {@link Radio} tells the same to iwconfig and iw. */
@SuppressWarnings("deprecation")   // the newer calls do not exist on Android 11
final class Wifi {
    private static final String HELP = """
            vm-wifi scan       the networks nearby, the strongest first
            vm-wifi channels   which channels are crowded
            vm-wifi info       the current connection
            vm-wifi watch      its signal, live, until Ctrl+C
            Add --json for output that programs can read.""";

    /** A network nearby. since: when Android heard it, on the clock of SystemClock.elapsedRealtime. */
    record Found(String name, String address, int frequency, int width, int middle, int signal, String safety, boolean wps, int standard, String maker, long since, boolean connected, ScanResult raw) {
        int channel() { return Wifi.channel(frequency); }
        String title() { return name.isEmpty() ? "(hidden)" : name; }
        JSONObject json() throws JSONException {
            return new JSONObject().put("name", name).put("hidden", name.isEmpty()).put("address", address).put("channel", channel()).put("frequency", frequency).put("width", width).put("signal", signal).put("security", safety)
                    .put("wps", wps).put("standard", Wifi.standard(standard, frequency)).put("maker", maker).put("connected", connected).put("age", (SystemClock.elapsedRealtime() - since) / 1000);
        }
    }

    private static final Object LOOKING = new Object();
    /** When this app looked for networks lately. */
    private static final ArrayDeque<Long> LOOKS = new ArrayDeque<>();
    private static long finished = -1_000_000;

    private Wifi() {}

    static int command(Bridge.Call c) throws IOException, InterruptedException, JSONException {
        boolean json = List.of(c.args).contains("--json");
        String what = "";
        for (String a : c.args) if (!a.equals("--json")) what = what.isEmpty() ? a : what;
        switch (what) {
            case "radio": return Radio.answer(c);
            case "", "scan", "channels", "info", "watch": break;
            case "help", "-h", "--help": c.print(HELP); return 0;
            default: c.error("vm-wifi does not know \"" + what + "\".\n\n" + HELP); return 64;
        }
        if (!c.may("wifi")) return 1;
        VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, true);   // so that it also works while the app is in the background
        try {
            String why = blocked(c.app);
            if (!why.isEmpty()) return c.fail(why);
            return switch (what) { case "info" -> info(c, json); case "watch" -> watch(c, json); default -> scan(c, json, what.equals("channels")); };
        } finally { VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, false); }
    }

    static WifiManager manager(Context c) { return c.getSystemService(WifiManager.class); }

    /** What stands in the way of seeing networks, once the user has allowed it; empty for nothing. */
    static String blocked(Context c) {
        WifiManager w = manager(c);
        if (w == null) return "This phone has no Wi-Fi.";
        if (!w.isWifiEnabled() && !w.isScanAlwaysAvailable()) return "Wi-Fi is off. Switch it on in Android's quick settings and try again.";
        if (!c.getSystemService(LocationManager.class).isLocationEnabled()) return "Android shows Wi-Fi networks only while Location is on. Switch on Location in Android's quick settings and try again.";
        // The permission counts only while the app is on the screen, or while a use that began there goes on.
        if (c.getSystemService(AppOpsManager.class).unsafeCheckOpNoThrow(AppOpsManager.OPSTR_FINE_LOCATION, Process.myUid(), c.getPackageName()) != AppOpsManager.MODE_ALLOWED)
            return "Android shows Wi-Fi networks only to an app that is on the screen. Open the app and try again.";
        return "";
    }

    // ---- Looking for networks ----

    /** Looks for networks and waits for the result. Returns false when Android does not look now; it then still has what it found before. */
    static boolean look(Context c) throws InterruptedException {
        synchronized (LOOKING) {   // whoever comes while another one looks gets the same result
            if (SystemClock.elapsedRealtime() - finished < 3000) return true;
            CountDownLatch done = new CountDownLatch(1);
            boolean[] fresh = {false};
            BroadcastReceiver heard = new BroadcastReceiver() {
                @Override public void onReceive(Context x, Intent i) { fresh[0] = i.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false); done.countDown(); }
            };
            c.registerReceiver(heard, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION));
            try {
                if (!manager(c).startScan()) return false;
                LOOKS.add(SystemClock.elapsedRealtime());
                if (LOOKS.size() > 4) LOOKS.remove();
                if (!done.await(12, TimeUnit.SECONDS) || !fresh[0]) return false;
            } finally { c.unregisterReceiver(heard); }
            finished = SystemClock.elapsedRealtime();
            return true;
        }
    }

    /** Everything Android has heard lately, the strongest first. */
    static List<Found> found(Context c) {
        WifiInfo now = connection(c);
        List<ScanResult> raw = manager(c).getScanResults();
        Set<String> cards = new HashSet<>();
        for (ScanResult r : raw) cards.add(prefix(r.BSSID));
        Map<String, String> makers = makers(c, cards);
        List<Found> all = new ArrayList<>();
        for (ScanResult r : raw) {
            String maker = makers.getOrDefault(prefix(r.BSSID), "");
            all.add(new Found(clean(r.SSID == null ? "" : r.SSID), r.BSSID, r.frequency, width(r.channelWidth), r.centerFreq0, r.level, safety(r.capabilities), r.capabilities.contains("[WPS"), r.getWifiStandard(),
                    maker.isEmpty() ? wpsMaker(r) : maker, r.timestamp / 1000, now != null && r.BSSID.equalsIgnoreCase(now.getBSSID()), r));
        }
        all.sort((a, b) -> Integer.compare(b.signal, a.signal));
        return all;
    }

    private static int scan(Bridge.Call c, boolean json, boolean channels) throws IOException, InterruptedException, JSONException {
        boolean fresh = look(c.app);
        List<Found> all = found(c.app);
        if (!fresh) c.error(late(c.app, all));
        if (channels) return channels(c, all, json);
        if (json) {
            JSONArray l = new JSONArray();
            for (Found f : all) l.put(f.json());
            c.print(text(l));
            return 0;
        }
        if (all.isEmpty()) { c.print("No networks found."); return 0; }
        c.print(" dBm   CH  NAME                   SECURITY");
        for (Found f : all) {
            c.print(String.format(Locale.US, "%4d %4d  %-22s %s", f.signal, f.channel(), f.title() + (f.connected ? " *" : ""), f.safety + (f.wps ? ", WPS" : "")));
            c.print("           " + f.address + "  " + f.width + " MHz  " + standard(f.standard, f.frequency) + (f.maker.isEmpty() ? "" : "  " + f.maker));
        }
        long hidden = all.stream().filter(f -> f.name.isEmpty()).count();
        c.print(all.size() + (all.size() == 1 ? " network" : " networks") + (hidden > 0 ? ", " + hidden + " of them hidden" : "") + (all.stream().anyMatch(f -> f.connected) ? ".  * is the one in use." : "."));
        return 0;
    }

    /** Explains old results. */
    static String late(Context c, List<Found> all) {
        long now = SystemClock.elapsedRealtime(), age = all.isEmpty() ? 0 : (now - all.stream().mapToLong(Found::since).max().getAsLong()) / 1000;
        String old = all.isEmpty() ? "" : " These results are " + age + " seconds old.";
        if (!manager(c).isScanThrottleEnabled()) return "Android could not scan now." + old;
        long wait;
        synchronized (LOOKING) { wait = LOOKS.size() < 4 ? 0 : 120 - (now - LOOKS.peek()) / 1000; }
        return "Android lets an app scan 4 times in 2 minutes." + old + (wait > 0 ? " The next scan is possible in " + wait + " seconds." : " Try again in a minute.");
    }

    // ---- Channels ----

    private static int channels(Bridge.Call c, List<Found> all, boolean json) throws IOException, JSONException {
        JSONObject out = new JSONObject();
        for (String band : new String[]{"2.4", "5", "6"}) {
            TreeMap<Integer, List<Found>> on = new TreeMap<>();
            if (band.equals("2.4")) for (int n : new int[]{1, 6, 11}) on.put(n, new ArrayList<>());   // the three that do not disturb each other
            for (Found f : all) if (band(f.frequency).equals(band)) on.computeIfAbsent(f.channel(), n -> new ArrayList<>()).add(f);
            if (on.values().stream().allMatch(List::isEmpty)) continue;
            JSONArray l = new JSONArray();
            if (!json) c.print(band + " GHz");
            for (Map.Entry<Integer, List<Found>> e : on.entrySet()) {
                int n = e.getValue().size(), best = n == 0 ? 0 : e.getValue().get(0).signal;
                l.put(new JSONObject().put("channel", e.getKey()).put("networks", n).put("strongest", n == 0 ? JSONObject.NULL : best));
                if (!json) c.print(String.format(Locale.US, "%5d  %-12s %s", e.getKey(), "\u2588".repeat(Math.min(12, n)), n == 0 ? "free" : n + (n == 1 ? " network, " : " networks, strongest ") + best + " dBm"));
            }
            JSONObject b = new JSONObject().put("channels", l);
            if (band.equals("2.4")) {
                int quiet = 1;
                double least = Double.MAX_VALUE;
                for (int n : new int[]{1, 6, 11}) {
                    double noise = 0;   // the power of every network that reaches into this channel
                    for (Found f : all) if (band(f.frequency).equals(band) && Math.abs(f.channel() - n) < 5) noise += Math.pow(10, f.signal / 10.0) * (5 - Math.abs(f.channel() - n)) / 5;
                    if (noise < least) { least = noise; quiet = n; }
                }
                b.put("quietest", quiet);
                if (!json) c.print("       The quietest is channel " + quiet + ".");
            }
            out.put(band, b);
        }
        if (json) c.print(text(out)); else if (out.length() == 0) c.print("No networks found.");
        return 0;
    }

    // ---- The current connection ----

    /** The connection in use, or null. */
    static WifiInfo connection(Context c) {
        WifiInfo i = manager(c) == null ? null : manager(c).getConnectionInfo();
        return i == null || i.getSupplicantState() != android.net.wifi.SupplicantState.COMPLETED ? null : i;
    }

    static String name(WifiInfo i) { String s = i.getSSID(); return s == null || s.equals(WifiManager.UNKNOWN_SSID) ? "" : clean(s.startsWith("\"") && s.length() > 1 ? s.substring(1, s.length() - 1) : s); }

    private static int info(Bridge.Call c, boolean json) throws IOException, JSONException {
        WifiInfo i = connection(c.app);
        if (i == null) { if (json) c.print("{}"); return c.fail("The phone is not connected to a Wi-Fi network."); }
        Found f = null;
        for (Found x : found(c.app)) if (x.connected) f = x;
        Net.Card card = null;
        try { for (Net.Card k : Net.read(c.app).cards()) if (k.wifi() && k.up()) card = k; } catch (java.net.SocketException e) { /* then without its address */ }
        String address = card == null || card.addresses().isEmpty() ? "" : card.addresses().get(0).text();
        if (json) {
            JSONObject o = f == null ? new JSONObject() : f.json();
            c.print(text(o.put("name", name(i)).put("address", i.getBSSID()).put("signal", i.getRssi()).put("frequency", i.getFrequency()).put("channel", channel(i.getFrequency())).put("standard", standard(i.getWifiStandard(), i.getFrequency()))
                    .put("connected", true).put("send_mbps", i.getTxLinkSpeedMbps()).put("receive_mbps", i.getRxLinkSpeedMbps()).put("ip", address)));
            return 0;
        }
        c.print("Name       " + name(i));
        c.print("Signal     " + i.getRssi() + " dBm  " + bars(i.getRssi()));
        c.print("Channel    " + channel(i.getFrequency()) + "  (" + i.getFrequency() + " MHz" + (f == null ? "" : ", " + f.width + " MHz wide") + ")");
        c.print("Standard   " + standard(i.getWifiStandard(), i.getFrequency()));
        c.print("Speed      sends " + i.getTxLinkSpeedMbps() + ", receives " + i.getRxLinkSpeedMbps() + " Mbit/s");
        if (f != null) c.print("Security   " + f.safety + (f.wps ? ", WPS" : ""));
        c.print("Router     " + i.getBSSID() + (f == null || f.maker.isEmpty() ? "" : "  " + f.maker));
        if (!address.isEmpty()) c.print("Address    " + address);
        return 0;
    }

    private static int watch(Bridge.Call c, boolean json) throws IOException, InterruptedException, JSONException {
        for (int n = 0; ; n++) {   // ends when the caller is gone, because writing to it fails
            WifiInfo i = connection(c.app);
            if (json) c.print((i == null ? new JSONObject().put("connected", false) : new JSONObject().put("connected", true).put("name", name(i)).put("signal", i.getRssi()).put("send_mbps", i.getTxLinkSpeedMbps())).toString());
            else {
                int part = i == null ? 0 : Math.max(0, Math.min(20, (i.getRssi() + 90) * 20 / 60));   // -90 is nearly nothing, -30 is next to the router
                byte[] b = ((n == 0 ? "" : "\r") + (i == null ? "No Wi-Fi connection" : String.format(Locale.US, "%4d dBm ", i.getRssi()) + "\u2588".repeat(part) + "\u2591".repeat(20 - part) + " " + i.getTxLinkSpeedMbps() + " Mbit/s " + name(i)) + "\u001b[K").getBytes(StandardCharsets.UTF_8);
                c.write(b, 0, b.length);
            }
            Thread.sleep(1000);
        }
    }

    // ---- Words and numbers ----

    /** The name of a network can hold anything, also codes that control a terminal. */
    static String clean(String s) { return s.replaceAll("\\p{Cntrl}", "?"); }

    /** Android's JSON writes "a\/b" for "a/b", which is right but hard to read. */
    static String text(Object json) throws JSONException { return (json instanceof JSONArray a ? a.toString(2) : ((JSONObject) json).toString(2)).replace("\\/", "/"); }

    static String bars(int signal) {
        int n = signal >= -55 ? 4 : signal >= -66 ? 3 : signal >= -77 ? 2 : signal >= -88 ? 1 : 0;
        return "\u2582\u2584\u2586\u2588".substring(0, n) + "_".repeat(4 - n);
    }

    static int channel(int mhz) {
        if (mhz == 2484) return 14;
        if (mhz == 5935) return 2;
        return mhz < 3000 ? (mhz - 2407) / 5 : mhz < 5950 ? (mhz - 5000) / 5 : mhz < 7200 ? (mhz - 5950) / 5 : (mhz - 56160) / 2160;
    }

    static String band(int mhz) { return mhz < 3000 ? "2.4" : mhz < 5925 ? "5" : mhz < 7200 ? "6" : "60"; }

    private static int width(int kind) { return switch (kind) { case ScanResult.CHANNEL_WIDTH_40MHZ -> 40; case ScanResult.CHANNEL_WIDTH_80MHZ -> 80; case ScanResult.CHANNEL_WIDTH_160MHZ, ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> 160; case 5 -> 320; default -> 20; }; }

    static String standard(int s, int mhz) {
        return switch (s) {
            case ScanResult.WIFI_STANDARD_11N -> "Wi-Fi 4";
            case ScanResult.WIFI_STANDARD_11AC -> "Wi-Fi 5";
            case ScanResult.WIFI_STANDARD_11AX -> band(mhz).equals("6") ? "Wi-Fi 6E" : "Wi-Fi 6";
            case 7 -> "WiGig";
            case 8 -> "Wi-Fi 7";
            default -> mhz < 3000 ? "802.11g" : "802.11a";
        };
    }

    /** From Android's words, such as [WPA2-PSK-CCMP][RSN-PSK+SAE-CCMP][WPS][ESS]. */
    static String safety(String can) {
        List<String> l = new ArrayList<>();
        boolean three = can.contains("EAP/SHA256") && can.contains("[MFPR]") && !can.contains("EAP/SHA1");   // the newer kind for companies looks much like the older one
        if (can.contains("[WEP")) l.add("WEP");
        if (can.contains("[WPA-")) l.add("WPA");
        if (!three && (can.contains("[WPA2-") || can.matches(".*\\[RSN-[^]]*(PSK|EAP[/-]).*"))) l.add("WPA2");
        if (three || can.contains("SAE") || can.contains("SUITE_B")) l.add("WPA3");
        if (can.contains("OWE")) l.add("Enhanced Open");
        return l.isEmpty() ? "Open" : String.join("/", l) + (can.contains("EAP") ? " Enterprise" : "");
    }

    static String prefix(String address) { return address == null || address.length() < 8 ? "" : address.substring(0, 8).replace(":", "").toUpperCase(Locale.US); }

    /** The makers of cards by the first half of their address, from the lists that programs such as nmap bring into the machine. */
    static Map<String, String> makers(Context c, Set<String> wanted) {
        Map<String, String> found = new HashMap<>();
        for (String name : new String[]{"usr/share/nmap/nmap-mac-prefixes", "usr/share/ieee-data/oui.txt", "usr/share/arp-scan/ieee-oui.txt", "usr/share/hwdata/oui.txt"}) {
            File f = new File(Ubuntu.root(c), name);
            if (!f.isFile()) continue;
            try (BufferedReader in = Files.newBufferedReader(f.toPath(), StandardCharsets.UTF_8)) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (line.length() < 8) continue;
                    String key = line.charAt(2) == '-' ? line.substring(0, 8).replace("-", "") : line.substring(0, 6);
                    if (wanted.contains(key.toUpperCase(Locale.US))) found.putIfAbsent(key.toUpperCase(Locale.US), clean(line.substring(line.charAt(2) == '-' ? 8 : 6).replace("(hex)", "").trim()));
                }
            } catch (IOException e) { /* not a list then */ }
            if (!found.isEmpty()) break;
        }
        return found;
    }

    /** Routers with WPS often tell who made them. */
    private static String wpsMaker(ScanResult r) {
        for (ScanResult.InformationElement e : r.getInformationElements()) {
            ByteBuffer b = e.getBytes();
            if (e.getId() != 221 || b.remaining() < 4 || b.getInt() != 0x0050F204) continue;
            while (b.remaining() >= 4) {
                int type = b.getShort(), size = b.getShort() & 0xFFFF;
                if (size > b.remaining()) break;
                byte[] v = new byte[size];
                b.get(v);
                String s = clean(new String(v, StandardCharsets.UTF_8)).trim();
                if (type == 0x1021 && !s.isEmpty()) return s;
            }
        }
        return "";
    }
}
