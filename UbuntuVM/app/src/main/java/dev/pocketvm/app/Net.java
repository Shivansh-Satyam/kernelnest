package dev.pocketvm.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructTimeval;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The phone's network, shown to Linux programs the way a Linux kernel does it. Android keeps the network card from apps: programs may not
 * list the cards, read their hardware addresses or open /proc/net and /sys/class/net. Java knows nearly all of it, so this writes it down in the
 * forms that programs read: the files in /proc/net and /sys/class/net, and /run/vm/net, which holds the answers of the kernel's "netlink"
 * interface. native/shim_net.c hands those to programs such as ip. All of it is kept up to date while a machine runs.
 */
final class Net {
    static final int UP = 1, BROADCAST = 2, LOOPBACK = 8, POINT_TO_POINT = 16, RUNNING = 64, NO_ARP = 128, MULTICAST = 0x1000, LOWER_UP = 0x10000;
    private static final int ETHER = 1, LOOP = 772, NO_HARDWARE = 0xFFFE;   // the kinds of card, by Linux's numbers
    private static final int MAIN = 254, LOCAL = 255;   // routing tables
    /** The kernel's counters of a card, in its own order. */
    private static final String[] COUNTERS = {"rx_packets", "tx_packets", "rx_bytes", "tx_bytes", "rx_errors", "tx_errors", "rx_dropped", "tx_dropped", "multicast", "collisions", "rx_length_errors", "rx_over_errors",
            "rx_crc_errors", "rx_frame_errors", "rx_fifo_errors", "rx_missed_errors", "tx_aborted_errors", "tx_carrier_errors", "tx_fifo_errors", "tx_heartbeat_errors", "tx_window_errors", "rx_compressed", "tx_compressed", "rx_nohandler"};

    record Address(InetAddress ip, int prefix, InetAddress broadcast, int scope, int flags) {
        boolean v4() { return ip instanceof Inet4Address; }
        String text() { return plain(ip) + "/" + prefix; }
    }

    record Card(int index, String name, int type, int flags, int mtu, byte[] mac, boolean wifi, int signal, List<Address> addresses) {
        boolean up() { return (flags & UP) != 0; }
        /** Its address in the network that holds the other one, or else its first proper one. */
        Address near(InetAddress other) {
            Address best = null;
            for (Address a : addresses) {
                if (a.v4() != other instanceof Inet4Address) continue;
                if (within(other, a.ip, a.prefix)) return a;
                if (best == null) best = a;
            }
            return best;
        }
    }

    record Route(InetAddress to, int prefix, InetAddress via, Card dev, InetAddress from, int metric, int table, int type, int scope, int protocol) {}

    record Neighbour(InetAddress ip, Card dev, byte[] mac, int state) {}

    record State(List<Card> cards, List<Route> routes, List<Neighbour> neighbours) {}

    private static final Map<String, byte[]> WRITTEN = new HashMap<>();
    private static State shown;
    private static Map<Integer, long[]> counted = Map.of();
    private static int addresses;
    private static Watcher watcher;
    private static boolean real;   // root mode: programs see the phone's own network, so nothing is written down for them

    private Net() {}

    // ---- While a machine runs ----

    /** Lets a machine see the network. In root mode it has the real one. */
    static synchronized void attach(Context c, List<String> args, boolean real) throws IOException {
        Net.real = real;
        File all = new File(Bridge.folder(c), "net");
        if (real) { all.delete(); WRITTEN.remove(all.getPath()); return; }
        if (!all.exists()) refresh(c);   // later on, watch() does that in the background
        settings(c);
        // The exclamation mark: /proc/net is a link into the folder of each process, and it is the link that has to be replaced.
        Collections.addAll(args, "-b", proc(c) + ":/proc/net!", "-b", new File(c.getFilesDir(), "hw/sysctl") + ":/proc/sys/net");
    }

    /** Follows the changes of the network, from the first session until the last one ends. */
    static synchronized void watch(Context c) {
        if (watcher != null) return;
        new File(Bridge.folder(c), "listening").delete();   // notes of programs that are gone, see shim_net.c
        watcher = new Watcher(c.getApplicationContext());
    }

    static synchronized void unwatch() { if (watcher != null) { watcher.end(); watcher = null; } }

    /** Brings the counters up to date. Costs two questions to the kernel, and writes only what has changed. */
    static synchronized void tick(Context c) {
        if (shown == null || watcher == null || real) return;
        if (addresses() != addresses) { refresh(c); return; }
        Map<Integer, long[]> now = counters();
        boolean same = true;
        for (Card k : shown.cards) same &= Arrays.equals(now.get(k.index), counted.get(k.index));
        if (!same) publish(c, shown, now);
    }

    /** What the files show now. */
    static synchronized State known(Context c) { if (shown == null || watcher == null) refresh(c); return shown == null ? new State(List.of(), List.of(), List.of()) : shown; }

    static synchronized long[] traffic(int card) { return counted.getOrDefault(card, new long[COUNTERS.length]); }

    static synchronized void refresh(Context c) {
        try {
            addresses = addresses();
            State s = read(c);
            if (real) shown = s; else publish(c, s, counters());
        } catch (SocketException | RuntimeException e) { Log.w("Net", "refresh", e); }
    }

    private static final class Watcher extends ConnectivityManager.NetworkCallback {
        private final Context c;
        private final HandlerThread thread = new HandlerThread("net");
        private final Handler later;
        private final Runnable look;

        Watcher(Context c) {
            this.c = c;
            thread.start();
            later = new Handler(thread.getLooper());
            look = () -> refresh(c);
            // Without this one condition it also tells about VPNs.
            c.getSystemService(ConnectivityManager.class).registerNetworkCallback(new NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), this, later);
            later.post(look);
        }

        private void soon() {
            later.removeCallbacks(look);
            later.postDelayed(look, 200);   // changes come in groups
            later.postDelayed(look, 2500);   // and the card itself can be slower than the news
        }

        @Override public void onAvailable(Network n) { soon(); }
        @Override public void onLost(Network n) { soon(); }
        @Override public void onLinkPropertiesChanged(Network n, LinkProperties p) { soon(); }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities can) { soon(); }

        void end() { c.getSystemService(ConnectivityManager.class).unregisterNetworkCallback(this); thread.quit(); }
    }

    // ---- What Android knows ----

    static State read(Context c) throws SocketException {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        Network active = cm.getActiveNetwork();
        Map<String, LinkProperties> links = new LinkedHashMap<>();
        Map<String, NetworkCapabilities> can = new HashMap<>();
        LinkProperties main = active == null ? null : cm.getLinkProperties(active);
        for (Network n : cm.getAllNetworks()) {
            LinkProperties p = cm.getLinkProperties(n);
            if (p == null || p.getInterfaceName() == null) continue;
            links.put(p.getInterfaceName(), p);
            NetworkCapabilities k = cm.getNetworkCapabilities(n);
            if (k != null) can.put(p.getInterfaceName(), k);
        }

        List<Card> cards = new ArrayList<>();
        java.util.Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
        while (all != null && all.hasMoreElements()) {
            NetworkInterface n = all.nextElement();
            String name = n.getName();
            if (name.startsWith("dummy")) continue;   // Android's own stand-in, which leads nowhere
            boolean loop = n.isLoopback(), ether = name.matches("(wlan|swlan|wifi|wigig|eth|ap|softap|p2p|usb|rndis|ncm|bt-pan|br).*");
            List<Address> addresses = new ArrayList<>();
            for (InterfaceAddress a : n.getInterfaceAddresses()) {
                InetAddress ip = a.getAddress();
                int flags = 0x80;   // permanent
                if (links.get(name) != null) for (LinkAddress l : links.get(name).getLinkAddresses()) if (l.getAddress().equals(ip) && l.getFlags() != 0) flags = l.getFlags();
                addresses.add(new Address(ip, a.getNetworkPrefixLength(), a.getBroadcast(), ip.isLoopbackAddress() ? 254 : ip.isLinkLocalAddress() ? 253 : ip instanceof Inet6Address && ip.isSiteLocalAddress() ? 200 : 0, flags));
            }
            // In the order of Linux: the usual address first, the one that only works on the same cable last.
            addresses.sort((a, b) -> Boolean.compare(b.v4(), a.v4()) != 0 ? Boolean.compare(b.v4(), a.v4()) : Integer.compare(a.scope, b.scope));
            NetworkCapabilities k = can.get(name);
            boolean wifi = name.startsWith("wlan") || k != null && k.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && ether;
            int flags = (n.isUp() ? UP | RUNNING | LOWER_UP : 0) | (loop ? LOOPBACK : ether ? BROADCAST : 0) | (n.isPointToPoint() ? POINT_TO_POINT | NO_ARP : 0) | (n.supportsMulticast() ? MULTICAST : 0);
            cards.add(new Card(n.getIndex(), name, loop ? LOOP : ether ? ETHER : NO_HARDWARE, flags, n.getMTU(), loop ? new byte[6] : ether ? mac(c, name, addresses) : new byte[0],
                    wifi, wifi && k != null ? signal(k) : 0, List.copyOf(addresses)));
        }
        // Without a connection Android no longer lists the card. Linux programs expect to see it switched off.
        if (cards.stream().noneMatch(k -> k.name.equals("wlan0")) && Os.if_nametoindex("wlan0") > 0)
            cards.add(new Card(Os.if_nametoindex("wlan0"), "wlan0", ETHER, BROADCAST | MULTICAST, 1500, mac(c, "wlan0", List.of()), true, 0, List.of()));
        cards.sort((a, b) -> Integer.compare(a.index, b.index));

        List<Route> routes = new ArrayList<>();
        if (main != null) {
            boolean v4 = false;
            for (RouteInfo r : main.getRoutes()) {
                Card dev = card(cards, r.getInterface() == null ? main.getInterfaceName() : r.getInterface());
                InetAddress to = r.getDestination().getAddress();
                if (dev == null || to.isMulticastAddress() || Build.VERSION.SDK_INT >= 33 && r.getType() != RouteInfo.RTN_UNICAST) continue;
                int prefix = r.getDestination().getPrefixLength();
                v4 |= prefix == 0 && to instanceof Inet4Address;
                if (!r.hasGateway() && prefix > 0 && dev.near(to) != null && within(to, dev.near(to).ip, dev.near(to).prefix)) continue;   // added below, for all cards
                Address from = dev.near(r.hasGateway() ? r.getGateway() : to);
                routes.add(new Route(to, prefix, r.hasGateway() ? r.getGateway() : null, dev, from != null && from.v4() ? from.ip : null, 0, MAIN, 1, r.hasGateway() ? 0 : 253, to instanceof Inet4Address ? 16 : 9));
            }
            // Mobile networks with IPv6 only: Android itself makes IPv4 work, on a card of its own.
            Card stacked = card(cards, "v4-" + main.getInterfaceName());
            if (!v4 && stacked != null && !stacked.addresses.isEmpty()) routes.add(0, new Route(ANY, 0, null, stacked, stacked.addresses.get(0).ip, 0, MAIN, 1, 253, 3));
        }
        routes.sort((a, b) -> Integer.compare(a.prefix, b.prefix));
        List<Card> order = new ArrayList<>(cards);
        if (main != null) order.sort((a, b) -> Boolean.compare(b.name.equals(main.getInterfaceName()), a.name.equals(main.getInterfaceName())));
        for (Card k : order) for (Address a : k.addresses) {
            boolean v4 = a.v4(), loop = (k.flags & LOOPBACK) != 0;
            InetAddress net = start(a.ip, a.prefix);
            if (!loop && a.prefix < (v4 ? 32 : 128) && routes.stream().noneMatch(r -> r.dev == k && r.prefix == a.prefix && r.to.equals(net))) routes.add(new Route(net, a.prefix, null, k, v4 ? a.ip : null, v4 ? 0 : 256, MAIN, 1, v4 ? 253 : 0, 2));
            if (loop && v4) routes.add(new Route(net, a.prefix, null, k, a.ip, 0, LOCAL, 2, 254, 2));
            routes.add(new Route(a.ip, v4 ? 32 : 128, null, k, v4 ? a.ip : null, 0, LOCAL, 2, v4 ? 254 : 0, 2));
            if (!loop && a.broadcast != null) routes.add(new Route(a.broadcast, 32, null, k, a.ip, 0, LOCAL, 3, 253, 2));
        }

        List<Neighbour> near = new ArrayList<>();
        for (ByteBuffer m : ask(30, new byte[12])) {   // up to Android 12; newer ones refuse
            Card dev = null;
            for (Card k : cards) if (k.index == m.getInt(20)) dev = k;
            byte[] ip = Netlink.value(m, 28, 1), mac = Netlink.value(m, 28, 2);
            if (dev != null && ip != null && (dev.flags & LOOPBACK) == 0) near.add(new Neighbour(address(ip), dev, mac, m.getShort(24)));
        }
        // Otherwise the ones that must be there, without their hardware addresses.
        if (near.isEmpty() && main != null) {
            List<InetAddress> known = new ArrayList<>();
            for (RouteInfo r : main.getRoutes()) if (r.hasGateway()) known.add(r.getGateway());
            known.addAll(main.getDnsServers());
            Card dev = card(cards, main.getInterfaceName());
            if (dev != null) for (InetAddress ip : known)
                if (dev.near(ip) != null && within(ip, dev.near(ip).ip, dev.near(ip).prefix) && near.stream().noneMatch(n -> n.ip.equals(ip))) near.add(new Neighbour(ip, dev, null, 2));
        }
        return new State(cards, routes, near);
    }

    private static final InetAddress ANY = address(new byte[4]);

    private static InetAddress address(byte[] b) { try { return InetAddress.getByAddress(b); } catch (UnknownHostException e) { throw new IllegalArgumentException(e); } }

    static Card card(List<Card> all, String name) { for (Card k : all) if (k.name.equals(name)) return k; return null; }

    static int signal(NetworkCapabilities k) { int s = k.getSignalStrength(); return s == NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED || s >= 0 || s < -126 ? 0 : s; }

    /** Android never tells a card's hardware address. Older kinds of IPv6 addresses contain it; otherwise it gets one that stays the same and that no real card has. */
    private static byte[] mac(Context c, String name, List<Address> addresses) {
        for (Address a : addresses) {
            byte[] b = a.ip.getAddress();
            if (a.ip.isLinkLocalAddress() && b.length == 16 && b[11] == (byte) 0xFF && b[12] == (byte) 0xFE) return new byte[]{(byte) (b[8] ^ 2), b[9], b[10], b[13], b[14], b[15]};
        }
        android.content.SharedPreferences p = Ubuntu.prefs(c);
        String seed = p.getString("mac_seed", "");
        if (seed.isEmpty()) p.edit().putString("mac_seed", seed = java.util.UUID.randomUUID().toString()).apply();
        try {
            byte[] b = Arrays.copyOf(MessageDigest.getInstance("SHA-256").digest((seed + name).getBytes(StandardCharsets.UTF_8)), 6);
            b[0] = (byte) (b[0] & 0xFC | 2);   // "made up", and for one card
            return b;
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    static boolean within(InetAddress a, InetAddress net, int prefix) { return a.getClass() == net.getClass() && Arrays.equals(start(a, prefix).getAddress(), start(net, prefix).getAddress()); }

    /** The first address of a network. */
    static InetAddress start(InetAddress a, int prefix) {
        byte[] b = a.getAddress();
        for (int i = 0; i < b.length; i++) b[i] &= (byte) (prefix >= i * 8 + 8 ? 0xFF : prefix <= i * 8 ? 0 : 0xFF00 >> (prefix - i * 8));
        return address(b);
    }

    /** Without the name of the card, which Java adds to some. */
    static String plain(InetAddress a) { String s = a.getHostAddress(); int at = s.indexOf('%'); return at < 0 ? s : s.substring(0, at); }

    static String mac(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(sb.length() > 0 ? ":" : "").append(String.format("%02x", x));
        return sb.toString();
    }

    // ---- What the kernel tells apps itself ----

    /** Asks the kernel for one of its tables. The list is empty when it refuses. */
    private static List<ByteBuffer> ask(int what, byte[] about) {
        List<ByteBuffer> l = new ArrayList<>();
        FileDescriptor s = null;
        try {
            s = Os.socket(OsConstants.AF_NETLINK, OsConstants.SOCK_DGRAM | OsConstants.SOCK_CLOEXEC, OsConstants.NETLINK_ROUTE);
            Os.setsockoptTimeval(s, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, StructTimeval.fromMillis(500));
            ByteBuffer q = ByteBuffer.allocate(16 + about.length).order(ByteOrder.nativeOrder()).putInt(16 + about.length).putShort((short) what).putShort((short) 0x301).putInt(1).putInt(0).put(about);
            Os.write(s, q.array(), 0, q.capacity());
            while (true) {
                byte[] b = new byte[1 << 15];
                int n = Os.read(s, b, 0, b.length);
                ByteBuffer r = ByteBuffer.wrap(b).order(ByteOrder.nativeOrder());
                for (int at = 0, size; at + 16 <= n; at += size + 3 & ~3) {
                    size = r.getInt(at);
                    if (size < 16 || at + size > n || r.getShort(at + 4) < 16) return l;   // an error, or the end
                    l.add(ByteBuffer.wrap(Arrays.copyOfRange(b, at, at + size)).order(ByteOrder.nativeOrder()));
                }
                if (n <= 0) return l;
            }
        } catch (ErrnoException | IOException e) { return l; }
        finally { if (s != null) try { Os.close(s); } catch (ErrnoException e) { /* closed */ } }
    }

    /** A number that changes with any address of any card. Android sends no news about its own hotspot, for example. */
    private static int addresses() {
        int sum = 0;
        for (ByteBuffer m : ask(22, new byte[8])) sum += Arrays.hashCode(new int[]{m.getInt(16), m.getInt(20), Arrays.hashCode(Netlink.value(m, 24, 1))});
        return sum;
    }

    /** Traffic by the card's number. */
    private static Map<Integer, long[]> counters() {
        Map<Integer, long[]> all = new HashMap<>();
        ByteBuffer about = ByteBuffer.allocate(12).order(ByteOrder.nativeOrder()).putInt(0).putInt(0).putInt(1);
        for (ByteBuffer m : ask(94, about.array())) {
            byte[] v = Netlink.value(m, 28, 1);
            if (v == null) continue;
            long[] n = new long[COUNTERS.length];
            ByteBuffer b = ByteBuffer.wrap(v).order(ByteOrder.nativeOrder());
            for (int i = 0; i < n.length && b.remaining() >= 8; i++) n[i] = b.getLong();
            all.put(m.getInt(20), n);
        }
        return all;
    }

    // ---- The same, in the forms that programs read ----

    private static File proc(Context c) { return new File(c.getFilesDir(), "hw/net"); }

    /** Writes a file if its content is new. By renaming, so that nobody ever reads half of one. */
    private static void put(File f, byte[] b) {
        if (Arrays.equals(WRITTEN.get(f.getPath()), b)) return;
        File part = new File(f.getParentFile(), "." + f.getName());
        try {
            f.getParentFile().mkdirs();
            Files.write(part.toPath(), b);
            Files.move(part.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
            WRITTEN.put(f.getPath(), b);
        } catch (IOException e) { Log.w("Net", f.getName(), e); }
    }

    private static void put(File dir, String name, Object text) { put(new File(dir, name), text.toString().getBytes(StandardCharsets.UTF_8)); }

    private static void publish(Context c, State s, Map<Integer, long[]> counts) {
        shown = s;
        counted = counts;
        put(new File(Bridge.folder(c), "net"), messages(s, counts));
        File proc = proc(c);
        StringBuilder dev = new StringBuilder("Inter-|   Receive                                                |  Transmit\n face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed\n");
        StringBuilder v6 = new StringBuilder(), route = new StringBuilder(line("Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT")), route6 = new StringBuilder();
        StringBuilder arp = new StringBuilder("IP address       HW type     Flags       HW address            Mask     Device\n");
        StringBuilder radio = new StringBuilder("Inter-| sta-|   Quality        |   Discarded packets               | Missed | WE\n face | tus | link level noise |  nwid  crypt   frag  retry   misc | beacon | 22\n");
        for (Card k : s.cards) {
            long[] n = counts.getOrDefault(k.index, new long[COUNTERS.length]);
            dev.append(String.format(Locale.US, "%6s: %7d %7d %4d %4d %4d %5d %10d %9d %8d %7d %4d %4d %4d %5d %7d %10d\n", k.name,
                    n[2], n[0], n[4], n[6] + n[15], n[14], n[10] + n[11] + n[12] + n[13], n[21], n[8], n[3], n[1], n[5], n[7], n[18], n[9], n[17] + n[16] + n[20] + n[19], n[22]));
            for (Address a : k.addresses) if (!a.v4())
                v6.append(String.format("%s %02x %02x %02x %02x %8s\n", hex(a.ip), k.index, a.prefix, a.scope == 253 ? 0x20 : a.scope == 254 ? 0x10 : a.scope == 200 ? 0x40 : 0, a.flags & 0xFF, k.name));
            if (k.wifi && k.signal != 0) radio.append(String.format(Locale.US, "%6s: 0000  %3d.  %3d.  -256        0      0      0      0      0        0\n", k.name, quality(k.signal), k.signal));
            sys(c, k, n);
        }
        for (Route r : s.routes) {
            if (r.to instanceof Inet6Address) {
                long flags = 1 | (r.via != null ? 2 : 0) | (r.table == LOCAL ? 0x80200000L : r.prefix == 0 ? 0x450000 : 0);
                route6.append(String.format("%s %02x %032x 00 %s %08x %08x %08x %08x %8s\n", hex(r.to), r.prefix, 0, r.via == null ? "0".repeat(32) : hex(r.via), r.metric, 1, 0, flags, r.dev.name));
            } else if (r.table == MAIN)
                route.append(line(String.format(Locale.US, "%s\t%08X\t%08X\t%04X\t%d\t%d\t%d\t%08X\t%d\t%d\t%d", r.dev.name, number(r.to), r.via == null ? 0 : number(r.via), 1 | (r.via != null ? 2 : 0) | (r.prefix == 32 ? 4 : 0), 0, 0, r.metric,
                        number(r.prefix), 0, 0, 0)));
        }
        for (Neighbour n : s.neighbours) if (n.ip instanceof Inet4Address)
            arp.append(String.format("%-16s 0x%-10x0x%-10x%-17s     *        %s\n", plain(n.ip), 1, n.mac == null ? 0 : 2, mac(n.mac == null ? new byte[6] : n.mac), n.dev.name));
        put(proc, "dev", dev);
        put(proc, "if_inet6", v6);
        put(proc, "route", route);
        put(proc, "ipv6_route", route6);
        put(proc, "arp", arp);
        put(proc, "wireless", radio);
        // Lists of open connections. Android tells apps nothing about them, so shim_net.c fills in the machine's own ones when a program opens these.
        String v4 = " local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode", long6 = " local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode";
        put(proc, "tcp", "  sl " + v4 + " ".repeat(53) + "\n");
        put(proc, "tcp6", "  sl " + long6 + "\n");
        for (String n : new String[]{"udp", "udplite", "raw", "icmp"}) { put(proc, n, "   sl " + v4 + " ref pointer drops             \n"); put(proc, n + "6", "  sl " + long6 + " ref pointer drops\n"); }
        put(proc, "unix", "Num       RefCount Protocol Flags    Type St Inode Path\n");
        put(proc, "packet", "sk               RefCnt Type Proto  Iface R Rmem   User   Inode\n");
        put(proc, "netlink", "sk               Eth Pid        Groups   Rmem     Wmem     Dump  Locks    Drops    Inode\n");
        put(proc, "igmp", "Idx\tDevice    : Count Querier\tGroup    Users Timer\tReporter\n");
        for (String n : new String[]{"igmp6", "dev_mcast"}) put(proc, n, "");
        put(proc, "psched", "000003e8 00000040 000f4240 3b9aca00\n");
        // Cards that are gone, such as a VPN's.
        File[] old = new File(Devices.sys(c), "class/net").listFiles();
        if (old != null) for (File f : old) if (card(s.cards, f.getName()) == null) {
            WRITTEN.keySet().removeIf(p -> p.startsWith(f.getPath() + "/"));
            try { Ubuntu.delete(f); } catch (IOException e) { Log.w("Net", "delete", e); }
        }
    }

    private static void sys(Context c, Card k, long[] n) {
        File dir = new File(Devices.sys(c), "class/net/" + k.name);
        boolean up = k.up();
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("address", mac(k.mac));
        v.put("addr_len", k.mac.length);
        v.put("addr_assign_type", 0);
        v.put("broadcast", k.type == ETHER ? "ff:ff:ff:ff:ff:ff" : mac(new byte[k.mac.length]));
        v.put("carrier", up ? 1 : 0);
        v.put("dev_id", "0x0");
        v.put("dormant", 0);
        v.put("flags", "0x" + Integer.toHexString(k.flags & ~(RUNNING | LOWER_UP)));
        v.put("ifalias", "");
        v.put("ifindex", k.index);
        v.put("iflink", k.index);
        v.put("link_mode", 0);
        v.put("mtu", k.mtu);
        v.put("operstate", !up ? "down" : k.type == ETHER ? "up" : "unknown");
        v.put("tx_queue_len", 1000);
        v.put("type", k.type);
        v.put("uevent", (k.wifi ? "DEVTYPE=wlan\n" : "") + "INTERFACE=" + k.name + "\nIFINDEX=" + k.index);
        if (k.wifi) { v.put("wireless/status", "0x0"); v.put("wireless/level", k.signal + 256 & 255); v.put("wireless/link", k.signal == 0 ? 0 : quality(k.signal)); }
        for (int i = 0; i < n.length; i++) v.put("statistics/" + COUNTERS[i], n[i]);
        v.forEach((name, value) -> put(dir, name, value + "\n"));
    }

    /** Linux's measure for Wi-Fi: 0 to 70. */
    static int quality(int signal) { return Math.max(0, Math.min(70, signal + 110)); }

    /** Every line of /proc/net/route has the same length. */
    private static String line(String s) { return s + " ".repeat(Math.max(0, 127 - s.length())) + "\n"; }

    private static String hex(InetAddress a) { StringBuilder sb = new StringBuilder(); for (byte b : a.getAddress()) sb.append(String.format("%02x", b)); return sb.toString(); }

    /** An IPv4 address as the number that the kernel prints on phones and PCs alike: the first part is the lowest byte. */
    private static int number(InetAddress a) { return ByteBuffer.wrap(a.getAddress()).order(ByteOrder.LITTLE_ENDIAN).getInt(); }

    private static int number(int prefix) { return prefix == 0 ? 0 : Integer.reverseBytes(-1 << (32 - prefix)); }

    /** Settings that programs like to look up. Android neither shows nor changes the real ones. */
    private static void settings(Context c) {
        File dir = new File(c.getFilesDir(), "hw/sysctl");
        String[] all = {"core/somaxconn", "4096", "core/rmem_max", "8388608", "core/wmem_max", "8388608", "core/rmem_default", "229376", "core/wmem_default", "229376", "core/netdev_max_backlog", "1000",
                "ipv4/ip_forward", "0", "ipv4/ip_local_port_range", "32768\t60999", "ipv4/ip_unprivileged_port_start", "1024", "ipv4/ip_nonlocal_bind", "0", "ipv4/ip_default_ttl", "64", "ipv4/ping_group_range", "0\t2147483647",
                "ipv4/tcp_syncookies", "1", "ipv4/tcp_max_syn_backlog", "1024", "ipv4/tcp_fin_timeout", "60", "ipv4/tcp_keepalive_time", "7200", "ipv4/tcp_timestamps", "1", "ipv4/tcp_congestion_control", "cubic",
                "ipv4/conf/all/forwarding", "0", "ipv4/conf/default/forwarding", "0", "ipv4/conf/all/rp_filter", "0", "ipv6/conf/all/disable_ipv6", "0", "ipv6/conf/default/disable_ipv6", "0", "ipv6/conf/all/forwarding", "0", "ipv6/bindv6only", "0"};
        for (int i = 0; i < all.length; i += 2) {
            File f = new File(dir, all[i]);
            byte[] b = (all[i + 1] + "\n").getBytes(StandardCharsets.UTF_8);
            try { if (!f.exists() || !Arrays.equals(Files.readAllBytes(f.toPath()), b)) { WRITTEN.remove(f.getPath()); put(f, b); } } catch (IOException e) { Log.w("Net", f.getName(), e); }   // a program that shim_net.c does not reach has changed it
        }
    }

    /** Everything as the kernel would answer it, one netlink message after the other. shim_net.c picks out what a program asks for. */
    private static byte[] messages(State s, Map<Integer, long[]> counts) {
        Netlink m = new Netlink();
        for (Card k : s.cards) {
            long[] n = counts.getOrDefault(k.index, new long[COUNTERS.length]);
            ByteBuffer small = Netlink.buffer(n.length * 4), big = Netlink.buffer(n.length * 8);
            for (long x : n) { small.putInt((int) x); big.putLong(x); }
            boolean ether = k.type == ETHER;
            m.begin(16).b.put((byte) 0).put((byte) 0).putShort((short) k.type).putInt(k.index).putInt(k.flags).putInt(0);
            m.text(3, k.name).number(13, 1000).put(16, (byte) (!k.up() ? 2 : ether ? 6 : 0)).put(17, (byte) 0).number(4, k.mtu).number(27, 0).number(30, 0).number(31, 1).put(33, (byte) (k.up() ? 1 : 0))
                    .text(6, k.up() ? "noqueue" : "noop");
            if (k.mac.length > 0) { byte[] everyone = new byte[6]; if (ether) Arrays.fill(everyone, (byte) 0xFF); m.put(1, k.mac).put(2, everyone); }
            m.put(23, big.array()).put(7, small.array()).end();
        }
        for (Card k : s.cards) for (Address a : k.addresses) {
            m.begin(20).b.put((byte) (a.v4() ? 2 : 10)).put((byte) a.prefix).put((byte) a.flags).put((byte) a.scope).putInt(k.index);
            m.put(1, a.ip.getAddress());
            if (a.v4()) { m.put(2, a.ip.getAddress()); if (a.broadcast != null) m.put(4, a.broadcast.getAddress()); m.text(3, k.name); }
            m.number(8, a.flags).put(6, Netlink.buffer(16).putInt(-1).putInt(-1).putInt(0).putInt(0).array()).end();
        }
        for (Route r : s.routes) {
            m.begin(24).b.put((byte) (r.to instanceof Inet4Address ? 2 : 10)).put((byte) r.prefix).put((byte) 0).put((byte) 0).put((byte) r.table).put((byte) r.protocol).put((byte) r.scope).put((byte) r.type).putInt(0);
            m.number(15, r.table);
            if (r.prefix > 0) m.put(1, r.to.getAddress());
            if (r.metric > 0) m.number(6, r.metric);
            if (r.from != null) m.put(7, r.from.getAddress());
            if (r.via != null) m.put(5, r.via.getAddress());
            m.number(4, r.dev.index).end();
        }
        for (Neighbour n : s.neighbours) {
            m.begin(28).b.put((byte) (n.ip instanceof Inet4Address ? 2 : 10)).put((byte) 0).putShort((short) 0).putInt(n.dev.index).putShort((short) n.state).put((byte) 0).put((byte) 1);
            m.put(1, n.ip.getAddress());
            if (n.mac != null) m.put(2, n.mac);
            m.end();
        }
        for (int[] r : new int[][]{{2, 0, 255}, {2, 32766, 254}, {2, 32767, 253}, {10, 0, 255}, {10, 32766, 254}}) {   // "ip rule": the ones every Linux starts with
            m.begin(32).b.put((byte) r[0]).put((byte) 0).put((byte) 0).put((byte) 0).put((byte) r[2]).put((byte) 0).put((byte) 0).put((byte) 1).putInt(0);
            m.number(15, r[2]).number(14, -1).number(6, r[1]).end();
        }
        return m.all();
    }
}
