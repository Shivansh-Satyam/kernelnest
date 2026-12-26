package dev.pocketvm.app;

import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.os.SystemClock;
import android.system.OsConstants;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;

/**
 * The phone's Wi-Fi in the languages of the usual Linux programs: "wireless extensions" for iwconfig and iwlist, and "nl80211" for iw.
 * They ask the kernel, which Android does not let them; native/shim_net.c passes the questions on to here.
 * The numbers and layouts are those of linux/wireless.h and linux/nl80211.h.
 */
final class Radio {
    /** The number that nl80211 has here. A kernel hands these out at its start, so programs ask for it first. */
    private static final int NL80211 = 28;
    /** Questions about the Wi-Fi. Everything else would change it. */
    private static final Set<Integer> QUESTIONS = Set.of(9, 13, 21, 28, 31, 50, 62);
    private static final String FIXED = "Android does not let apps change the phone's Wi-Fi, and has no monitor mode for them.";

    /** What Linux would answer, and an explanation where that is not clear enough. */
    private static final class Refused extends Exception {
        final int error;
        Refused(int error, String why) { super(why); this.error = error; }
    }

    private Radio() {}

    /** The answer has four parts: Linux's error number, the length of a text for the user, that text, and what the program asked for. */
    static int answer(Bridge.Call c) throws IOException, InterruptedException {
        Netlink out = new Netlink();
        int error = 0;
        String text = "";
        try {
            switch (c.arg(1, "")) {
                case "ask" -> text = ask(c, Integer.parseInt(c.arg(2, "0")), c.arg(3, ""), out.b);
                case "netlink" -> netlink(c, bytes(c.arg(2, "")), out);
                case "wait" -> {   // for the scan that iw has started
                    text = look(c);
                    message(out, 34);
                    for (Net.Card k : Net.known(c.app).cards()) if (k.wifi()) { out.number(3, k.index()); break; }
                    out.end();
                }
                default -> error = OsConstants.EINVAL;
            }
        } catch (Refused e) { error = e.error; text = e.getMessage(); out.b.clear(); }
        byte[] t = text.isEmpty() ? new byte[0] : (text + "\n\0").getBytes(StandardCharsets.UTF_8);
        ByteBuffer all = Netlink.buffer(8 + (t.length + 3 & ~3) + out.b.position()).putInt(error).putInt(t.length).put(t);
        all.position(8 + (t.length + 3 & ~3));
        all.put(out.b.array(), 0, out.b.position());
        c.block('f', all.array(), 0, all.capacity());
        return 0;
    }

    /** Looks for networks. Returns a remark if the results are not new. */
    private static String look(Bridge.Call c) throws InterruptedException { return Wifi.look(c.app) ? "" : Wifi.late(c.app, Wifi.found(c.app)); }

    private static byte[] bytes(String hex) { byte[] b = new byte[hex.length() / 2]; for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16); return b; }

    /** Whether the names of networks may be shown, without asking the user. */
    private static boolean open(Bridge.Call c) { Bridge.Part p = Bridge.PARTS.get("wifi"); return p.on(c.app) && Bridge.has(c.app, p.permissions()); }

    /** The same, but asks the user if needed. */
    private static void need(Bridge.Call c) throws Refused, InterruptedException {
        String why = Bridge.refusal(c.app, "wifi");
        if (!why.isEmpty()) throw new Refused(OsConstants.EPERM, why);
        why = Wifi.blocked(c.app);
        if (!why.isEmpty()) throw new Refused(OsConstants.ENETDOWN, why);
    }

    private static byte[] mac(String s) { return s == null ? new byte[6] : bytes(s.replace(":", "")); }

    // ---- iwconfig and iwlist ----

    /** The answer begins with a number and flags. 0: the 16 bytes that the program's question has room for. 1: a longer text or list. */
    private static String ask(Bridge.Call c, int request, String name, ByteBuffer b) throws Refused, InterruptedException {
        Net.Card card = Net.card(Net.known(c.app).cards(), name);
        if (card == null || !card.wifi()) throw new Refused(OsConstants.EOPNOTSUPP, "");
        if (request == 0x8B18) { need(c); b.position(20); return look(c); }
        if (request % 2 == 0) throw new Refused(OsConstants.EPERM, FIXED);
        WifiInfo i = Wifi.connection(c.app);
        int longer = switch (request) { case 0x8B0B, 0x8B0F, 0x8B19, 0x8B1B -> 1; default -> 0; };
        b.putShort((short) longer).putShort((short) (request == 0x8B0F || request == 0x8B1B && i != null ? 1 : 0));
        switch (request) {
            case 0x8B01 -> b.put("IEEE 802.11".getBytes(StandardCharsets.US_ASCII));
            case 0x8B05 -> { if (i == null) throw new Refused(OsConstants.EINVAL, ""); b.putInt(i.getFrequency()).putShort((short) 6); }
            case 0x8B07 -> b.putInt(2);   // managed
            case 0x8B0B -> range(b);
            case 0x8B0F -> { quality(b.putShort((short) 0), i == null ? 0 : i.getRssi()); b.position(4 + 32); }
            case 0x8B15 -> b.putShort((short) 1).put(i == null || !open(c) ? new byte[6] : mac(i.getBSSID()));
            case 0x8B1B -> { if (i != null) { need(c); b.put(Wifi.name(Wifi.connection(c.app)).getBytes(StandardCharsets.UTF_8)); } }
            case 0x8B21 -> { if (i == null || i.getTxLinkSpeedMbps() <= 0) throw new Refused(OsConstants.EOPNOTSUPP, ""); b.putInt(i.getTxLinkSpeedMbps() * 1_000_000); }
            case 0x8B19 -> { need(c); for (Wifi.Found f : Wifi.found(c.app)) if (b.position() < 60_000) heard(b, f); }   // the program's own limit is 65,535
            default -> throw new Refused(OsConstants.EOPNOTSUPP, "");
        }
        if (longer == 0) b.position(20);
        return "";
    }

    private static void quality(ByteBuffer b, int signal) { b.put((byte) (signal == 0 ? 0 : Net.quality(signal))).put((byte) signal).put((byte) 0).put((byte) (signal == 0 ? 0x70 : 0x4B)); }   // the last: "measured, in dBm, no noise level"

    /** What the card can do: struct iw_range. */
    private static void range(ByteBuffer b) {
        int at = b.position();
        b.put(at + 15, (byte) 1);
        b.put(at + 44, (byte) 70).put(at + 45, (byte) -110).put(at + 47, (byte) 0x4B);   // the best and the usual quality
        b.put(at + 48, (byte) 35).put(at + 49, (byte) -70).put(at + 51, (byte) 0x4B);
        b.put(at + 280, (byte) 22).put(at + 281, (byte) 22);   // versions of the interface
        int n = 0;
        for (int channel : new int[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 36, 40, 44, 48, 149, 153, 157, 161, 165}) {
            int p = at + 308 + 8 * n++;
            b.putInt(p, channel < 14 ? 2407 + 5 * channel : 5000 + 5 * channel).putShort(p + 4, (short) 6).put(p + 6, (byte) channel);
        }
        b.putShort(at + 304, (short) n).put(at + 306, (byte) n);
        b.position(at + 568);
    }

    /** One network in the list that iwlist reads: a row of events, each with its length, its number and a value. */
    private static void heard(ByteBuffer b, Wifi.Found f) {
        event(b, 24, 0x8B15).putShort((short) 1).put(mac(f.address())).position(b.position() + 8);
        point(b, 0x8B1B, 1, f.name().getBytes(StandardCharsets.UTF_8));
        event(b, 12, 0x8B07).putInt(3);
        event(b, 16, 0x8B05).putInt(f.channel()).putShort((short) 0).putShort((short) 0);
        event(b, 16, 0x8B05).putInt(f.frequency()).putShort((short) 6).putShort((short) 0);
        quality(event(b, 12, 0x8C01), f.signal());
        point(b, 0x8B2B, f.safety().equals("Open") ? 0x8000 : 0x0800, new byte[0]);
        for (ScanResult.InformationElement e : f.raw().getInformationElements()) {
            byte[] v = element(e);
            if (v[0] == 48 || v[0] == (byte) 221 && v.length > 5 && ByteBuffer.wrap(v).getInt(2) == 0x0050F201) point(b, 0x8C05, 0, v);
        }
        point(b, 0x8C02, 0, ("Last beacon: " + (SystemClock.elapsedRealtime() - f.since()) + "ms ago").getBytes(StandardCharsets.US_ASCII));
    }

    private static ByteBuffer event(ByteBuffer b, int size, int what) { return b.putShort((short) size).putShort((short) what).putInt(0); }

    private static void point(ByteBuffer b, int what, int flags, byte[] v) { event(b, 16 + v.length, what).putShort((short) v.length).putShort((short) flags).putInt(0).put(v); }

    /** A part of what the router sends, as it was in the air. */
    private static byte[] element(ScanResult.InformationElement e) {
        ByteBuffer v = e.getBytes();
        boolean more = e.getId() == 255;
        ByteBuffer b = ByteBuffer.allocate(2 + v.remaining() + (more ? 1 : 0)).put((byte) e.getId()).put((byte) (v.remaining() + (more ? 1 : 0)));
        if (more) b.put((byte) e.getIdExt());
        return b.put(v).array();
    }

    // ---- iw ----

    private static Netlink message(Netlink out, int command) { out.begin(NL80211).b.put((byte) command).put((byte) 1).putShort((short) 0); return out; }

    private static void netlink(Bridge.Call c, byte[] question, Netlink out) throws Refused, InterruptedException {
        if (question.length < 20) throw new Refused(OsConstants.EINVAL, "");
        ByteBuffer q = ByteBuffer.wrap(question).order(ByteOrder.nativeOrder());
        int type = q.getShort(4), command = q.get(16);
        if (type == 16) {   // "which number does nl80211 have?"
            byte[] name = Netlink.value(q, 20, 2);
            if (command != 3 || name != null && !new String(name, StandardCharsets.US_ASCII).equals("nl80211\0")) throw new Refused(OsConstants.ENOENT, "");
            out.begin(16).b.put((byte) 1).put((byte) 2).putShort((short) 0);
            out.text(2, "nl80211").small(1, NL80211).number(3, 1).number(4, 0).number(5, 330).group(7, () -> {
                out.group(1, () -> out.text(1, "config").number(2, 5));
                out.group(2, () -> out.text(1, "scan").number(2, 6));
            }).end();
            return;
        }
        if (type != NL80211) throw new Refused(OsConstants.ENOENT, "");
        byte[] which = Netlink.value(q, 20, 3);
        int index = which == null ? 0 : ByteBuffer.wrap(which).order(ByteOrder.nativeOrder()).getInt();
        Net.State s = Net.known(c.app);
        Net.Card card = null;
        for (Net.Card k : s.cards()) if (k.wifi() && (index == 0 || k.index() == index) && card == null) card = k;
        if (card == null) throw new Refused(OsConstants.ENODEV, "");
        Net.Card k = card;
        WifiInfo i = Wifi.connection(c.app);
        switch (command) {
            case 1 -> message(out, 3).number(1, 0).text(2, "phy0").number(46, 1).put(43, (byte) 4).group(32, () -> out.put(2)).end();   // the card itself: it can only be "managed"
            case 95 -> message(out, 95).number(173, 0).end();
            case 5 -> {
                message(out, 7).number(3, k.index()).text(4, k.name()).number(1, 0).number(5, 2).big(153, 1).put(6, k.mac()).number(46, 1);
                if (i != null) {
                    if (open(c)) out.put(52, Wifi.name(i).getBytes(StandardCharsets.UTF_8));
                    out.number(38, i.getFrequency());
                    if (open(c)) for (Wifi.Found f : Wifi.found(c.app)) if (f.connected()) out.number(159, width(f.width())).number(160, f.middle() == 0 ? f.frequency() : f.middle());
                }
                out.end();
            }
            case 17 -> {
                byte[] who = Netlink.value(q, 20, 6), router = i == null || !open(c) ? null : mac(i.getBSSID());
                if (i == null || who != null && !Arrays.equals(who, router)) { if (who == null) return; throw new Refused(OsConstants.ENOENT, ""); }
                long[] n = Net.traffic(k.index());
                message(out, 19).number(3, k.index()).put(6, router == null ? new byte[6] : router).number(46, 1).group(21, () -> {
                    out.number(9, (int) n[0]).number(10, (int) n[1]).big(23, n[2]).big(24, n[3]).number(2, (int) n[2]).number(3, (int) n[3]).put(7, (byte) i.getRssi()).put(13, (byte) i.getRssi());
                    if (i.getTxLinkSpeedMbps() > 0) out.group(8, () -> out.small(1, i.getTxLinkSpeedMbps() * 10).number(5, i.getTxLinkSpeedMbps() * 10));
                    if (i.getRxLinkSpeedMbps() > 0) out.group(14, () -> out.small(1, i.getRxLinkSpeedMbps() * 10).number(5, i.getRxLinkSpeedMbps() * 10));
                }).end();
            }
            case 32 -> {
                need(c);
                for (Wifi.Found f : Wifi.found(c.app)) message(out, 34).number(46, 1).number(3, k.index()).big(153, 1).group(47, () -> {
                    ByteBuffer all = ByteBuffer.allocate(3000);
                    boolean named = false;
                    for (ScanResult.InformationElement e : f.raw().getInformationElements()) { byte[] v = element(e); named |= v[0] == 0; if (v.length <= all.remaining()) all.put(v); }
                    byte[] name = f.name().getBytes(StandardCharsets.UTF_8);
                    if (!named) all = ByteBuffer.allocate(3000).put((byte) 0).put((byte) name.length).put(name).put(all.array(), 0, all.position() < 2900 ? all.position() : 0);
                    out.put(1, mac(f.address())).number(2, f.frequency()).small(5, 1 | (f.safety().equals("Open") ? 0 : 16)).put(6, Arrays.copyOf(all.array(), all.position())).number(7, f.signal() * 100)
                            .number(10, (int) (SystemClock.elapsedRealtime() - f.since()));
                    if (f.connected()) out.number(9, 1);
                }).end();
            }
            case 33 -> {
                need(c);
                new Thread(() -> { try { Wifi.look(c.app); } catch (InterruptedException e) { /* it has ended */ } }, "wifi-scan").start();
            }
            default -> throw QUESTIONS.contains(command) ? new Refused(OsConstants.EOPNOTSUPP, null) : new Refused(OsConstants.EPERM, FIXED);
        }
    }

    private static int width(int mhz) { return switch (mhz) { case 40 -> 2; case 80 -> 3; case 160 -> 5; case 320 -> 13; default -> 1; }; }
}
