package dev.pocketvm.app;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Writes messages in the format in which a Linux kernel talks about networks: a header, a fixed part, and values that each have a number. */
final class Netlink {
    final ByteBuffer b = buffer(1 << 19);
    private int start;

    static ByteBuffer buffer(int n) { return ByteBuffer.allocate(n).order(ByteOrder.nativeOrder()); }

    /** The fixed part follows in {@link #b}. native/shim_net.c fills in the rest of the header, which depends on who asks. */
    Netlink begin(int type) { start = b.position(); b.putInt(0).putShort((short) type).putShort((short) 0).putInt(0).putInt(0); return this; }

    Netlink put(int type, byte... v) {
        b.putShort((short) (4 + v.length)).putShort((short) type).put(v);
        while ((b.position() & 3) != 0) b.put((byte) 0);
        return this;
    }

    Netlink small(int type, int v) { return put(type, buffer(2).putShort((short) v).array()); }

    Netlink number(int type, int v) { return put(type, buffer(4).putInt(v).array()); }

    Netlink big(int type, long v) { return put(type, buffer(8).putLong(v).array()); }

    Netlink text(int type, String v) { return put(type, (v + "\0").getBytes(StandardCharsets.UTF_8)); }

    /** Values inside a value. */
    Netlink group(int type, Runnable inside) {
        int at = b.position();
        b.putShort((short) 0).putShort((short) (type | 0x8000));
        inside.run();
        b.putShort(at, (short) (b.position() - at));
        return this;
    }

    void end() { b.putInt(start, b.position() - start); }

    byte[] all() { return Arrays.copyOf(b.array(), b.position()); }

    /** One of the values of a message, which begin at the given place; null if it has none of this type. */
    static byte[] value(ByteBuffer m, int at, int type) {
        for (int size; at + 4 <= m.capacity(); at += size + 3 & ~3) {
            size = m.getShort(at) & 0xFFFF;
            if (size < 4 || at + size > m.capacity()) return null;
            if ((m.getShort(at + 2) & 0x3FFF) == type) return Arrays.copyOfRange(m.array(), at + 4, at + size);
        }
        return null;
    }
}
