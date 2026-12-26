package dev.pocketvm.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.InetAddresses;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.wifi.WifiInfo;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The phone's connection in words, and the devices on the same network, for the command vm-net.
 * Finding devices needs no rights that Android refuses: one ping to each address, then a few connections to the ones that stay silent, and for
 * those that are there the questions that devices ask each other for their names.
 */
final class Nearby {
    private static final String HELP = """
            vm-net info                   the phone's connection
            vm-net neighbours [NETWORK]   the devices on the same network
            Add --json for output that programs can read.

            Look for devices only in networks that are yours or that you may test.

            Android keeps ports below 1024 to itself. A server that opens port 80
            here gets port 2080 instead, always 2000 higher. Other devices reach it
            there. Programs in this machine can still use 80.""";
    private static final Map<Integer, String> PORTS = new TreeMap<>(Map.ofEntries(Map.entry(22, "ssh"), Map.entry(23, "telnet"), Map.entry(53, "DNS"), Map.entry(80, "web"), Map.entry(139, "Windows files"), Map.entry(443, "secure web"),
            Map.entry(445, "Windows files"), Map.entry(548, "Apple files"), Map.entry(554, "camera"), Map.entry(631, "printer"), Map.entry(1883, "smart home"), Map.entry(3389, "remote desktop"), Map.entry(5900, "VNC"),
            Map.entry(7000, "AirPlay"), Map.entry(8009, "Chromecast"), Map.entry(8080, "web"), Map.entry(9100, "printer"), Map.entry(62078, "iPhone or iPad")));
    /** Where devices that do not answer a ping are most likely to answer. */
    private static final int[] LIKELY = {80, 443, 22, 445, 62078};

    private static final class Device {
        final InetAddress ip;
        final Set<String> names = new LinkedHashSet<>(), offers = new TreeSet<>();
        final Set<Integer> open = new TreeSet<>();
        double ms = -1;
        boolean there;
        String mac = "", maker = "", page = "";
        Device(InetAddress ip) { this.ip = ip; }
        void name(String s) { s = Wifi.clean(s).trim(); if (s.endsWith(".")) s = s.substring(0, s.length() - 1); if (!s.isEmpty() && !s.equals(Net.plain(ip))) names.add(s); }
    }

    private final Network net;   // null for the phone's own hotspot
    private final Map<InetAddress, Device> devices = new LinkedHashMap<>();
    private volatile boolean gone;

    private Nearby(Network net) { this.net = net; }

    static int command(Bridge.Call c) throws IOException, JSONException, InterruptedException {
        boolean json = List.of(c.args).contains("--json");
        List<String> words = new ArrayList<>(List.of(c.args));
        words.removeIf("--json"::equals);
        String what = words.isEmpty() ? "info" : words.get(0);
        switch (what) {
            case "info": return info(c, json);
            case "neighbours", "neighbors": return neighbours(c, words.size() > 1 ? words.get(1) : "", json);
            case "nmcli": return Nmcli.answer(c, words.subList(1, words.size()));
            case "help", "-h", "--help": c.print(HELP); return 0;
            default: c.error("vm-net does not know \"" + what + "\".\n\n" + HELP); return 64;
        }
    }

    // ---- The connection ----

    /** Every network that the phone is connected to, the one in use first. */
    static List<Network> networks(ConnectivityManager cm) {
        List<Network> all = new ArrayList<>(List.of(cm.getAllNetworks()));
        Network active = cm.getActiveNetwork();
        all.removeIf(n -> cm.getLinkProperties(n) == null || cm.getNetworkCapabilities(n) == null || cm.getLinkProperties(n).getInterfaceName() == null);
        all.sort((a, b) -> Boolean.compare(b.equals(active), a.equals(active)));
        return all;
    }

    static String kind(NetworkCapabilities k) {
        return k.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? "VPN" : k.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi" : k.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "Mobile data"
                : k.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "Cable" : k.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) ? "Bluetooth" : "Network";
    }

    private static int info(Bridge.Call c, boolean json) throws IOException, JSONException {
        ConnectivityManager cm = c.app.getSystemService(ConnectivityManager.class);
        Network active = cm.getActiveNetwork();
        JSONArray all = new JSONArray();
        boolean vpn = false;
        for (Network n : networks(cm)) {
            LinkProperties p = cm.getLinkProperties(n);
            NetworkCapabilities k = cm.getNetworkCapabilities(n);
            if (p == null || k == null) continue;
            vpn |= k.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
            Map<String, Object> about = new LinkedHashMap<>();
            Set<String> ways = new LinkedHashSet<>(), dns = new LinkedHashSet<>(), own = new LinkedHashSet<>();
            for (int size : new int[]{4, 16}) for (LinkAddress a : p.getLinkAddresses()) if (a.getAddress().getAddress().length == size) own.add(Net.plain(a.getAddress()) + "/" + a.getPrefixLength());
            for (RouteInfo r : p.getRoutes()) if (r.isDefaultRoute() && r.hasGateway()) ways.add(Net.plain(r.getGateway()));
            p.getDnsServers().forEach(a -> dns.add(Net.plain(a)));
            about.put("Address", own);
            about.put("Gateway", ways);
            about.put("DNS", dns);
            if (p.isPrivateDnsActive()) about.put("Private DNS", p.getPrivateDnsServerName() == null ? "on" : p.getPrivateDnsServerName());
            if (p.getHttpProxy() != null) about.put("Proxy", p.getHttpProxy().getHost() + ":" + p.getHttpProxy().getPort());
            WifiInfo w = kind(k).equals("Wi-Fi") ? Wifi.connection(c.app) : null;
            if (w != null) about.put("Speed", "sends " + w.getTxLinkSpeedMbps() + ", receives " + w.getRxLinkSpeedMbps() + " Mbit/s");
            else if (k.getLinkDownstreamBandwidthKbps() > 0) about.put("Speed", "about " + Math.max(1, k.getLinkDownstreamBandwidthKbps() / 1000) + " Mbit/s");
            about.put("Internet", k.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) ? "a sign-in page is waiting in Android's Wi-Fi settings" : k.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? "yes" : "no");
            about.put("Metered", k.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ? "no" : "yes");
            String name = w == null ? "" : Wifi.name(w);
            if (json) {
                JSONObject o = new JSONObject().put("kind", kind(k)).put("name", name).put("card", p.getInterfaceName()).put("in_use", n.equals(active));
                about.forEach((key, v) -> { try { o.put(key.toLowerCase(Locale.US).replace(' ', '_'), v instanceof Set<?> s ? new JSONArray(s) : v); } catch (JSONException e) { throw new IllegalStateException(e); } });
                all.put(o);
                continue;
            }
            c.print(kind(k) + (name.isEmpty() ? "" : " " + name) + " (" + p.getInterfaceName() + ")" + (n.equals(active) ? ", in use" : ""));
            for (Map.Entry<String, Object> e : about.entrySet()) {
                String v = e.getValue() instanceof Set<?> s ? String.join("\n              ", s.toArray(new String[0])) : e.getValue().toString();
                if (!v.isEmpty()) c.print(String.format("  %-12s%s", e.getKey(), v));
            }
        }
        if (json) c.print(Wifi.text(all));
        else if (networks(cm).isEmpty()) return c.fail("The phone is not connected to a network.");
        else if (!vpn) c.print("No VPN");
        return 0;
    }

    // ---- The devices around ----

    private static final Object ONE = new Object();

    private static int neighbours(Bridge.Call c, String where, boolean json) throws IOException, JSONException, InterruptedException {
        ConnectivityManager cm = c.app.getSystemService(ConnectivityManager.class);
        List<Net.Card> cards = Net.read(c.app).cards();
        InetAddress start = null;
        int prefix = 32;
        if (!where.isEmpty()) {
            String[] part = where.split("/", -1);
            if (part.length > 2 || part[0].contains(":") || !InetAddresses.isNumericAddress(part[0]) || part.length == 2 && !part[1].matches("\\d{1,2}")) return c.fail("Write the network like 192.168.1.0/24, or one address.");
            start = InetAddresses.parseNumericAddress(part[0]);
            if (part.length == 2) prefix = Integer.parseInt(part[1]);
            if (prefix < 24 || prefix > 32) return c.fail("vm-net looks at 256 addresses at most. Name a part of the network, such as " + Net.plain(Net.start(start, 24)) + "/24.");
        }
        Set<InetAddress> mine = new HashSet<>();
        for (Net.Card k : cards) for (Net.Address a : k.addresses()) mine.add(a.ip());
        // The network of the card in use, or else any Wi-Fi, hotspot or cable. With a VPN, it is the one below it.
        Net.Card card = null;
        Net.Address own = null;
        Set<String> known = new LinkedHashSet<>();
        for (int round = 0; round < 2 && own == null; round++) for (Net.Card k : cards) for (Net.Address a : k.addresses()) {
            if (own != null || !k.up() || !a.v4()) continue;
            boolean local = k.mac().length == 6 && a.prefix() < 31;
            if (round == 0 && local && a.scope() == 0) known.add(Net.plain(Net.start(a.ip(), a.prefix())) + "/" + a.prefix());
            if (start == null ? local && a.scope() == 0 && (round == 1 || k.wifi()) : local && a.prefix() <= prefix && Net.within(start, a.ip(), a.prefix())) { card = k; own = a; }
        }
        if (own == null) return c.fail(known.isEmpty() ? "The phone is not connected to Wi-Fi or a cable, so there are no devices to find." : "vm-net looks only at networks that the phone is part of: " + String.join(", ", known));
        if (start == null) { prefix = Math.max(24, own.prefix()); start = own.ip(); }
        start = Net.start(start, prefix);
        Network net = null;
        LinkProperties link = null;
        for (Network n : cm.getAllNetworks()) { LinkProperties p = cm.getLinkProperties(n); if (p != null && card.name().equals(p.getInterfaceName())) { net = n; link = p; } }

        c.error("Looking for devices in " + Net.plain(start) + (prefix == 32 ? "" : "/" + prefix) + (own.prefix() < prefix && where.isEmpty() ? ", the part of the network around the phone" : "") + ". Do this only in networks that you may test.");
        Nearby look = new Nearby(net);
        int first = ByteBuffer.wrap(start.getAddress()).getInt(), count = 1 << (32 - prefix);
        for (int i = count > 2 ? 1 : 0; i < (count > 2 ? count - 1 : count); i++) { InetAddress ip = InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(first + i).array()); look.devices.put(ip, new Device(ip)); }
        Thread watch = new Thread(() -> { c.untilGone(); look.gone = true; }, "neighbours-caller");
        watch.start();
        Set<InetAddress> dns = new LinkedHashSet<>(), ways = new HashSet<>();
        if (link != null) { for (InetAddress a : link.getDnsServers()) if (a.getAddress().length == 4) dns.add(a); for (RouteInfo r : link.getRoutes()) if (r.hasGateway()) ways.add(r.getGateway()); }
        try { synchronized (ONE) { look.search(own.ip(), dns); } } catch (ErrnoException e) { return c.fail("The network does not let the phone look for devices. " + e.getMessage()); }
        List<Device> there = new ArrayList<>();
        for (Device d : look.devices.values()) if (d.there) there.add(d);
        Set<String> prefixes = new HashSet<>();
        for (Net.Neighbour n : Net.read(c.app).neighbours()) { Device d = look.devices.get(n.ip()); if (d != null && n.mac() != null) { d.mac = Net.mac(n.mac()); prefixes.add(Wifi.prefix(d.mac)); } }   // up to Android 12
        Map<String, String> makers = prefixes.isEmpty() ? Map.of() : Wifi.makers(c.app, prefixes);

        JSONArray all = new JSONArray();
        for (Device d : there) {
            d.maker = makers.getOrDefault(Wifi.prefix(d.mac), "");
            boolean me = mine.contains(d.ip);
            if (json) {
                all.put(new JSONObject().put("address", Net.plain(d.ip)).put("names", new JSONArray(d.names)).put("open", new JSONArray(d.open)).put("offers", new JSONArray(d.offers)).put("ms", d.ms < 0 ? JSONObject.NULL : Math.round(d.ms * 10) / 10.0)
                        .put("gateway", ways.contains(d.ip)).put("phone", me).put("mac", d.mac).put("maker", d.maker));
                continue;
            }
            List<String> about = new ArrayList<>(d.names);
            if (me) about.add(0, "this phone");
            if (ways.contains(d.ip)) about.add("the way to the internet");
            if (!d.maker.isEmpty()) about.add(d.maker);
            c.print(String.format("%-16s%s", Net.plain(d.ip), String.join(", ", about)).trim());
            Set<String> more = new LinkedHashSet<>();
            for (int port : d.open) more.add(PORTS.get(port) + " " + port);
            more.addAll(d.offers);
            if (!more.isEmpty()) c.print("                " + String.join(", ", more));
        }
        if (json) c.print(Wifi.text(all)); else c.print(there.isEmpty() ? "No devices answered." : there.size() == 1 ? "1 device" : there.size() + " devices");
        return 0;
    }

    private void search(InetAddress own, Set<InetAddress> dns) throws ErrnoException, IOException, InterruptedException {
        if (devices.containsKey(own)) devices.get(own).there = true;
        ping();
        List<Device> silent = new ArrayList<>(), there = new ArrayList<>();
        for (Device d : devices.values()) if (!d.there) silent.add(d);
        knock(silent, LIKELY);
        for (Device d : devices.values()) if (d.there) there.add(d);
        knock(there, PORTS.keySet().stream().mapToInt(Integer::intValue).toArray());
        questions(there, dns);
        pages();
    }

    private FileDescriptor socket(int type, int protocol) throws ErrnoException {
        FileDescriptor s = Os.socket(OsConstants.AF_INET, type | OsConstants.SOCK_NONBLOCK | OsConstants.SOCK_CLOEXEC, protocol);
        if (net != null) try { net.bindSocket(s); } catch (IOException e) { /* a VPN that lets nothing past it: then through the VPN */ }
        return s;
    }

    private static void close(FileDescriptor s) { try { Os.close(s); } catch (ErrnoException e) { /* closed */ } }

    private static StructPollfd waiting(FileDescriptor s, int events) { StructPollfd p = new StructPollfd(); p.fd = s; p.events = (short) events; return p; }

    /** One ping to each address. */
    private void ping() throws ErrnoException, IOException, InterruptedException {
        FileDescriptor s = socket(OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_ICMP);
        try {
            Map<InetAddress, Long> sent = new LinkedHashMap<>();
            for (Device d : devices.values()) {
                if (gone) return;
                sent.put(d.ip, System.nanoTime());
                try { Os.sendto(s, new byte[]{8, 0, 0, 0, 0, 0, 0, 1, 'v', 'm', '-', 'n', 'e', 't', 0, 0}, 0, 16, 0, d.ip, 0); } catch (ErrnoException e) { /* nobody there */ }
                answers(s, 3, (b, n, from) -> pong(from, sent));   // which also keeps the pings apart
            }
            answers(s, 1000, (b, n, from) -> pong(from, sent));
        } finally { close(s); }
    }

    private void pong(InetAddress from, Map<InetAddress, Long> sent) {
        Device d = devices.get(from);
        if (d == null || !sent.containsKey(from) || d.ms >= 0) return;
        d.there = true;
        d.ms = (System.nanoTime() - sent.get(from)) / 1e6;
    }

    private interface Reader { void read(byte[] b, int n, InetAddress from) throws IOException; }

    /** Hands over everything that arrives in the next moments. */
    private void answers(FileDescriptor s, int ms, Reader r) throws ErrnoException, IOException {
        long end = SystemClock.elapsedRealtime() + ms;
        byte[] b = new byte[9000];
        for (long left; !gone && (left = end - SystemClock.elapsedRealtime()) > 0; ) {
            if (Os.poll(new StructPollfd[]{waiting(s, OsConstants.POLLIN)}, (int) Math.min(left, 250)) == 0) continue;
            InetSocketAddress from = new InetSocketAddress(0);
            try {
                int n = Os.recvfrom(s, b, 0, b.length, 0, from);
                if (n > 0) r.read(b, n, from.getAddress());
            } catch (ErrnoException | RuntimeException e) { /* "nobody there" about one of the addresses, or an answer that makes no sense */ }
        }
    }

    /** Tries to connect to these ports. Whoever takes the call or refuses it is there. */
    private void knock(List<Device> whom, int... ports) throws ErrnoException {
        int group = Math.max(1, 320 / ports.length);
        for (int at = 0; at < whom.size() && !gone; at += group) {
            Map<FileDescriptor, Map.Entry<Device, Integer>> calls = new LinkedHashMap<>();
            List<StructPollfd> open = new ArrayList<>();
            try {
                for (Device d : whom.subList(at, Math.min(whom.size(), at + group))) for (int port : ports) {
                    FileDescriptor s = socket(OsConstants.SOCK_STREAM, 0);
                    open.add(waiting(s, OsConstants.POLLOUT));
                    calls.put(s, Map.entry(d, port));
                    try { Os.connect(s, d.ip, port); } catch (ErrnoException | IOException e) { /* on its way, or refused at once: the socket tells below */ }
                }
                long end = SystemClock.elapsedRealtime() + 800;
                for (long left; !gone && !open.isEmpty() && (left = end - SystemClock.elapsedRealtime()) > 0; ) {
                    Os.poll(open.toArray(new StructPollfd[0]), (int) Math.min(left, 250));
                    for (Iterator<StructPollfd> i = open.iterator(); i.hasNext(); ) {
                        StructPollfd p = i.next();
                        if (p.revents == 0) continue;
                        Map.Entry<Device, Integer> call = calls.get(p.fd);
                        int error = 0;
                        try { Os.read(p.fd, new byte[1], 0, 1); } catch (ErrnoException e) { error = e.errno; } catch (IOException e) { error = OsConstants.EIO; }
                        boolean connected = error == 0 || error == OsConstants.EAGAIN;
                        if (connected) call.getKey().open.add(call.getValue());
                        if (connected || error == OsConstants.ECONNREFUSED) call.getKey().there = true;
                        close(p.fd);
                        i.remove();
                    }
                }
            } finally { for (StructPollfd p : open) close(p.fd); }
        }
    }

    // ---- Names ----

    /** Asks the router, the devices themselves and everybody for names, in the three ways that are in use. */
    private void questions(List<Device> there, Set<InetAddress> dns) throws ErrnoException, IOException {
        FileDescriptor s = socket(OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_UDP);
        try {
            InetAddress all = InetAddress.getByAddress(new byte[]{(byte) 224, 0, 0, (byte) 251}), upnp = InetAddress.getByAddress(new byte[]{(byte) 239, (byte) 255, (byte) 255, (byte) 250});
            send(s, question(0, "_services._dns-sd._udp.local", 0x8001), all, 5353);
            send(s, "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: upnp:rootdevice\r\n\r\n".getBytes(StandardCharsets.US_ASCII), upnp, 1900);
            byte[] windows = ByteBuffer.allocate(50).putShort((short) 1).putShort((short) 0).putShort((short) 1).putShort((short) 0).putInt(0).put((byte) 32).put(("CK" + "A".repeat(30)).getBytes(StandardCharsets.US_ASCII)).put((byte) 0).putShort((short) 0x21).putShort((short) 1).array();
            for (Device d : there) {
                byte[] b = d.ip.getAddress();
                String back = (b[3] & 255) + "." + (b[2] & 255) + "." + (b[1] & 255) + "." + (b[0] & 255) + ".in-addr.arpa";
                for (InetAddress server : dns) send(s, question(b[3] & 255, back, 1), server, 53);
                send(s, question(0, back, 0x8001), all, 5353);
                send(s, question(0, back, 0x8001), d.ip, 5353);
                send(s, windows, d.ip, 137);
                answers(s, 5, (x, n, from) -> named(x, n, from, dns));
            }
            answers(s, 1500, (x, n, from) -> named(x, n, from, dns));
        } finally { close(s); }
    }

    private static void send(FileDescriptor s, byte[] b, InetAddress to, int port) { try { Os.sendto(s, b, 0, b.length, 0, to, port); } catch (ErrnoException | IOException e) { /* then without this one */ } }

    /** "Which name belongs to this?", for DNS and for mDNS. */
    private static byte[] question(int id, String name, int kind) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(new byte[]{0, (byte) id, (byte) (kind == 1 ? 1 : 0), 0, 0, 1, 0, 0, 0, 0, 0, 0}, 0, 12);
        for (String part : name.split("\\.")) { byte[] p = part.getBytes(StandardCharsets.US_ASCII); b.write(p.length); b.write(p, 0, p.length); }
        b.write(new byte[]{0, 0, 12, (byte) (kind >> 8), 1}, 0, 5);
        return b.toByteArray();
    }

    private void named(byte[] x, int n, InetAddress from, Set<InetAddress> dns) {
        String text = new String(x, 0, n, StandardCharsets.ISO_8859_1);
        Device d = devices.get(from);
        if (text.startsWith("HTTP/1.1 200")) {
            if (d == null) return;
            d.there = true;
            Matcher m = Pattern.compile("(?im)^LOCATION: *(http://\\S+)").matcher(text);
            if (m.find()) d.page = m.group(1);
            return;
        }
        ByteBuffer b = ByteBuffer.wrap(x, 0, n);
        if (n > 57 && b.getShort(2) < 0 && b.getShort(46) == 0x21) {   // a Windows PC with the list of its names
            for (int i = 0, at = 57; d != null && i < (x[56] & 255) && at + 18 <= n; i++, at += 18) if (x[at + 15] == 0 && x[at + 16] >= 0) { d.name(new String(x, at, 15, StandardCharsets.US_ASCII)); return; }
            return;
        }
        int questions = b.getShort(4), answers = b.getShort(6);
        b.position(12);
        for (int i = 0; i < questions; i++) { label(b); b.getInt(); }
        for (int i = 0; i < answers; i++) {
            String about = label(b);
            int type = b.getShort();
            b.getShort();
            b.getInt();
            int size = b.getShort() & 0xFFFF, next = b.position() + size;
            if (type == 12) {
                String name = label(b);
                if (about.endsWith(".in-addr.arpa")) {
                    String[] p = about.split("\\.");
                    for (Device k : devices.values()) if (Net.plain(k.ip).equals(p[3] + "." + p[2] + "." + p[1] + "." + p[0]) && (dns.contains(from) || k.ip.equals(from))) k.name(name);
                } else if (d != null && about.startsWith("_services.") && name.startsWith("_")) { d.there = true; d.offers.add(Wifi.clean(name.substring(1).split("\\.")[0])); }
            }
            b.position(next);
        }
    }

    /** A name in a DNS packet: parts with their lengths, or a jump to where the same name stood before. */
    private static String label(ByteBuffer b) {
        StringBuilder s = new StringBuilder();
        int back = -1;
        for (int jumps = 0, n; (n = b.get() & 255) != 0; ) {
            if (n >= 192) {
                int to = (n & 63) << 8 | b.get() & 255;
                if (back < 0) back = b.position();
                if (++jumps > 20) throw new IllegalArgumentException("goes round in circles");
                b.position(to);
                continue;
            }
            byte[] part = new byte[n];
            b.get(part);
            s.append(s.length() > 0 ? "." : "").append(new String(part, StandardCharsets.UTF_8));
        }
        if (back >= 0) b.position(back);
        return s.toString();
    }

    /** Media players, TVs and routers tell their full name in a small file. Only one that is on the device itself is read. */
    private void pages() throws InterruptedException {
        List<Callable<Void>> all = new ArrayList<>();
        for (Device d : devices.values()) if (!d.page.isEmpty()) all.add(() -> {
            java.net.URL u = new java.net.URL(d.page);
            if (!u.getHost().equals(Net.plain(d.ip))) return null;
            try (Socket s = net == null ? new Socket() : net.getSocketFactory().createSocket()) {
                s.setSoTimeout(1500);
                s.connect(new InetSocketAddress(d.ip, u.getPort() < 0 ? 80 : u.getPort()), 1000);
                s.getOutputStream().write(("GET " + u.getFile() + " HTTP/1.0\r\nHost: " + u.getHost() + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                byte[] b = new byte[1 << 16];
                int n = 0;
                for (int r; n < b.length && (r = s.getInputStream().read(b, n, b.length - n)) > 0; ) n += r;
                Matcher m = Pattern.compile("<friendlyName>([^<]{1,80})</friendlyName>").matcher(new String(b, 0, n, StandardCharsets.UTF_8));
                if (m.find()) d.name(m.group(1).replace("&quot;", "\"").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&"));
            }
            return null;
        });
        if (all.isEmpty() || gone) return;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(8, all.size()));
        try { pool.invokeAll(all, 4, TimeUnit.SECONDS); } finally { pool.shutdownNow(); }
    }
}
