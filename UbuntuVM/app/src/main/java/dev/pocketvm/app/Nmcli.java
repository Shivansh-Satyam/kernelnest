package dev.pocketvm.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * What the usual questions to nmcli would tell. NetworkManager itself cannot run in a machine, because Android looks after the connections;
 * vm-nmcli.sh stands in for nmcli and asks here.
 */
final class Nmcli {
    private Nmcli() {}

    static int answer(Bridge.Call c, List<String> words) throws IOException, InterruptedException {
        boolean terse = false, values = false;
        String fields = "";
        List<String> what = new ArrayList<>();
        for (int i = 0; i < words.size(); i++) {
            String w = words.get(i);
            if (w.equals("--")) { what.addAll(words.subList(i + 1, words.size())); break; }
            if (!w.startsWith("-") || !what.isEmpty() && !w.startsWith("--")) { what.add(w); continue; }
            String o = w.replaceFirst("^--?", ""), v = o.contains("=") ? o.substring(o.indexOf('=') + 1) : "";
            o = o.replaceFirst("=.*", "");
            boolean more = v.isEmpty() && i + 1 < words.size();
            if (o.equals("t") || o.equals("terse")) terse = true;
            else if (o.equals("f") || o.equals("fields")) fields = more ? words.get(++i) : v;
            else if (o.equals("g") || o.equals("get-values")) { terse = values = true; fields = more ? words.get(++i) : v; }
            else if ((o.equals("m") || o.equals("mode") || o.equals("c") || o.equals("colors") || o.equals("e") || o.equals("escape") || o.equals("w") || o.equals("wait")) && more) i++;
            else if (o.equals("v") || o.equals("version")) { c.print("nmcli tool, answered by the Virtual Machine app"); return 0; }
        }
        String part = word(what, 0, "general"), then = word(what, 1, "");
        if (starts("device", part)) {
            if (then.isEmpty() || starts("status", then) || starts("show", then)) return table(c, terse, values, fields, devices(c.app));
            if (starts("wifi", then) && (what.size() < 3 || starts("list", what.get(2)) || starts("rescan", what.get(2)))) return wifi(c, terse, values, fields);
        } else if (starts("connection", part) && (then.isEmpty() || starts("show", then))) return table(c, terse, values, fields, connections(c.app));
        else if (starts("general", part) && (then.isEmpty() || starts("status", then))) return table(c, terse, values, fields, general(c.app));
        else if (starts("radio", part) && what.size() < 3) return table(c, terse, values, fields, List.of(new String[]{"WIFI-HW", "WIFI", "WWAN-HW", "WWAN"}, new String[]{"enabled", Wifi.manager(c.app) != null && Wifi.manager(c.app).isWifiEnabled() ? "enabled" : "disabled", "enabled", "enabled"}));
        else if (starts("networking", part) && (then.isEmpty() || starts("connectivity", then))) { c.print(then.isEmpty() ? "enabled" : online(c.app)); return 0; }
        else if (part.equals("help")) { c.print("nmcli device | device wifi | connection | general | radio"); return 0; }
        return c.fail("Android looks after the phone's connections. Change them in Android's own Settings.");
    }

    private static String word(List<String> l, int i, String otherwise) { return i < l.size() ? l.get(i) : otherwise; }

    /** nmcli takes any beginning of a word. */
    private static boolean starts(String word, String typed) { return !typed.isEmpty() && word.startsWith(typed); }

    private static String type(NetworkCapabilities k) {
        return switch (Nearby.kind(k)) { case "Wi-Fi" -> "wifi"; case "Mobile data" -> "gsm"; case "Cable" -> "ethernet"; case "VPN" -> "tun"; case "Bluetooth" -> "bt"; default -> "generic"; };
    }

    private static String title(Context c, NetworkCapabilities k) { WifiInfo i = Nearby.kind(k).equals("Wi-Fi") ? Wifi.connection(c) : null; return i == null || Wifi.name(i).isEmpty() ? Nearby.kind(k) : Wifi.name(i); }

    private static List<String[]> devices(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        List<String[]> l = new ArrayList<>();
        l.add(new String[]{"DEVICE", "TYPE", "STATE", "CONNECTION"});
        List<String> named = new ArrayList<>();
        for (Network n : Nearby.networks(cm)) {
            LinkProperties p = cm.getLinkProperties(n);
            NetworkCapabilities k = cm.getNetworkCapabilities(n);
            if (p == null || k == null) continue;
            named.add(p.getInterfaceName());
            l.add(new String[]{p.getInterfaceName(), type(k), "connected", title(c, k)});
        }
        for (Net.Card k : Net.known(c).cards()) if (!named.contains(k.name())) l.add(new String[]{k.name(), k.wifi() ? "wifi" : k.name().equals("lo") ? "loopback" : "generic", k.wifi() ? "disconnected" : "unmanaged", "--"});
        return l;
    }

    private static List<String[]> connections(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        List<String[]> l = new ArrayList<>();
        l.add(new String[]{"NAME", "UUID", "TYPE", "DEVICE"});
        for (Network n : Nearby.networks(cm)) {
            LinkProperties p = cm.getLinkProperties(n);
            NetworkCapabilities k = cm.getNetworkCapabilities(n);
            if (p != null && k != null) l.add(new String[]{title(c, k), java.util.UUID.nameUUIDFromBytes((title(c, k) + p.getInterfaceName()).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(), type(k), p.getInterfaceName()});
        }
        return l;
    }

    private static String online(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        NetworkCapabilities k = cm.getNetworkCapabilities(cm.getActiveNetwork());
        return k == null ? "none" : k.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? "full" : k.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) ? "portal" : "limited";
    }

    private static List<String[]> general(Context c) {
        String online = online(c);
        return List.of(new String[]{"STATE", "CONNECTIVITY", "WIFI-HW", "WIFI", "WWAN-HW", "WWAN"},
                new String[]{online.equals("none") ? "disconnected" : "connected", online, "enabled", Wifi.manager(c) != null && Wifi.manager(c).isWifiEnabled() ? "enabled" : "disabled", "enabled", "enabled"});
    }

    private static int wifi(Bridge.Call c, boolean terse, boolean values, String fields) throws IOException, InterruptedException {
        if (!c.may("wifi")) return 1;
        String why = Wifi.blocked(c.app);
        if (!why.isEmpty()) return c.fail(why);
        boolean fresh = Wifi.look(c.app);
        List<Wifi.Found> all = Wifi.found(c.app);
        if (!fresh) c.error(Wifi.late(c.app, all));
        List<String[]> l = new ArrayList<>();
        l.add(new String[]{"IN-USE", "BSSID", "SSID", "MODE", "CHAN", "FREQ", "RATE", "SIGNAL", "BARS", "SECURITY"});
        for (Wifi.Found f : all) {
            String safety = f.safety().equals("Open") ? "--" : f.safety().replace("WPA/", "WPA1 ").replace('/', ' ').replace("Enterprise", "802.1X");
            l.add(new String[]{f.connected() ? "*" : " ", f.address().toUpperCase(Locale.US), f.name().isEmpty() ? "--" : f.name(), "Infra", String.valueOf(f.channel()), f.frequency() + " MHz", rate(f) + " Mbit/s", String.valueOf(Math.max(0, Math.min(100, 2 * (f.signal() + 100)))), Wifi.bars(f.signal()), safety});
        }
        return table(c, terse, values, fields.isEmpty() ? "IN-USE,BSSID,SSID,MODE,CHAN,RATE,SIGNAL,BARS,SECURITY" : fields, l);
    }

    /** The highest speed with two antennas, as most routers have. */
    private static int rate(Wifi.Found f) {
        int step = switch (f.width()) { case 40 -> 1; case 80 -> 2; case 160 -> 3; case 320 -> 4; default -> 0; };
        return switch (f.standard()) { case 4 -> new int[]{130, 270, 270, 270, 270}[step]; case 5 -> new int[]{173, 400, 866, 1733, 1733}[step]; case 6 -> new int[]{287, 574, 1201, 2402, 2402}[step]; case 8 -> new int[]{344, 688, 1441, 2882, 5764}[step]; default -> 54; };
    }

    /** The first row has the names of the columns. */
    private static int table(Bridge.Call c, boolean terse, boolean values, String fields, List<String[]> rows) throws IOException {
        List<String> names = List.of(rows.get(0));
        List<Integer> show = new ArrayList<>();
        if (fields.isEmpty() || fields.equalsIgnoreCase("all") || fields.equalsIgnoreCase("common")) for (int i = 0; i < names.size(); i++) show.add(i);
        else for (String f : fields.split(",")) {
            int i = names.indexOf(f.trim().toUpperCase(Locale.US));
            if (i < 0) { c.error("Error: invalid field '" + f + "'; allowed fields: " + String.join(",", names) + "."); return 2; }
            show.add(i);
        }
        int[] wide = new int[names.size()];
        for (String[] r : rows) for (int i = 0; i < r.length; i++) wide[i] = Math.max(wide[i], r[i].length());
        for (String[] r : terse ? rows.subList(1, rows.size()) : rows) {
            StringBuilder b = new StringBuilder();
            for (int i : show) {
                String v = terse && r[i].equals("--") ? "" : r[i];
                if (terse) b.append(b.length() > 0 || i != show.get(0) ? ":" : "").append(values && show.size() == 1 ? v : v.replace("\\", "\\\\").replace(":", "\\:"));
                else b.append(v).append(" ".repeat(wide[i] - v.length() + 2));
            }
            c.print(b.toString().stripTrailing());
        }
        return 0;
    }
}
