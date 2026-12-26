package dev.pocketvm.app;

import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A small client for the remote-screen protocol (RFB 3.8) spoken by Ubuntu's virtual screen, over a private local socket. */
final class Rfb {
    /** Called on the reader thread. */
    interface Listener { void onScreen(Bitmap screen); void onDamage(); void onPointer(Bitmap shape, int hotX, int hotY); void onCopied(String text); void onClosed(); }

    private static final int RAW = 0, COPY = 1, HEXTILE = 5, SIZE = -223, POINTER = -239, SIZES = -308;
    private final File path;
    private final Listener listener;
    private final ExecutorService out = Executors.newSingleThreadExecutor();
    private volatile LocalSocket socket;
    private volatile boolean closed, canResize;
    private OutputStream os;
    private In in;
    private Bitmap screen;
    private int[] pixels = new int[0];
    private int wantW, wantH, screenId, screenFlags;

    /** A finished picture. While the next one is unpacked this one stays as it is, so the screen never shows half of each. */
    static final class Shown {
        final Bitmap picture;
        /** From the phone interface, see mark in vm-home.sh. page: the height of what scrolls, or 0 when nothing does. */
        final int followed, above, below, page;
        /** The colour beside the marks, to cover them with. */
        final int back;
        Shown(Bitmap b, int[] m) {
            picture = b;
            boolean marked = m != null && (m[0] & 0xFFFFFF) == 0x4B4E31;
            followed = marked ? m[1] & 0xFFFFFF : 0;
            above = marked ? m[2] >> 12 & 4095 : 0;
            below = marked ? m[2] & 4095 : 0;
            page = marked ? m[3] & 0xFFFFFF : 0;
            back = marked ? m[4] | 0xFF000000 : 0xFF000000;
        }
    }
    /** The size of the marks in the lower left corner: 16 by 4 at the double size of the phone interface. */
    static final int MARK_W = 32, MARK_H = 8;
    volatile Shown shown;
    private Bitmap spare;
    private final android.graphics.Rect fresh = new android.graphics.Rect(), before = new android.graphics.Rect();
    private final android.graphics.Paint plain = new android.graphics.Paint();

    Rfb(File path, Listener listener) { this.path = path; this.listener = listener; }

    void start() { new Thread(this::run, "desktop-screen").start(); }

    void close() {
        closed = true;
        out.shutdown();
        LocalSocket s = socket;
        if (s != null) try { s.shutdownInput(); s.close(); } catch (IOException ignored) { }
    }

    private void run() {
        try {
            connect();
            hello();
            while (!closed) message();
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (!closed) android.util.Log.w("KernelNest", "desktop screen: " + e);
        }
        boolean tell = !closed;
        close();
        if (tell) listener.onClosed();
    }

    private void connect() throws IOException, InterruptedException {
        for (int i = 0; !closed; i++) {
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
                socket = s;
                in = new In(s.getInputStream());
                os = s.getOutputStream();
                return;
            } catch (IOException e) {
                s.close();
                if (i > 300) throw e;   // the desktop did not come up within a minute
                Thread.sleep(200);
            }
        }
        throw new IOException("closed");
    }

    private void hello() throws IOException {
        in.skip(12);
        os.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
        int n = in.readUnsignedByte();
        if (n == 0) throw new IOException(text());
        in.skip(n);
        os.write(1);                               // no password: the socket file itself is private
        if (in.readInt() != 0) throw new IOException(text());
        os.write(1);
        int w = in.readUnsignedShort(), h = in.readUnsignedShort();
        in.skip(16);
        text();
        resize(w, h);
        ByteBuffer b = ByteBuffer.allocate(20 + 4 + 6 * 4);
        b.put(new byte[]{0, 0, 0, 0, 32, 24, 0, 1, 0, (byte) 255, 0, (byte) 255, 0, (byte) 255, 16, 8, 0, 0, 0, 0});
        b.put((byte) 2).put((byte) 0).putShort((short) 6).putInt(HEXTILE).putInt(COPY).putInt(RAW).putInt(POINTER).putInt(SIZES).putInt(SIZE);
        os.write(b.array());
        request(false);
    }

    private String text() throws IOException {
        int n = in.readInt();
        if (n < 0 || n > 1 << 24) throw new IOException("bad length " + n);
        byte[] b = new byte[n];
        in.readFully(b);
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    /** Returns whether the size really changed. */
    private boolean resize(int w, int h) {
        if (screen != null && screen.getWidth() == w && screen.getHeight() == h) return false;
        screen = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888);
        screen.eraseColor(0xFF14171A);
        Bitmap first = screen.copy(Bitmap.Config.ARGB_8888, true);
        spare = screen.copy(Bitmap.Config.ARGB_8888, true);
        fresh.setEmpty();
        before.setEmpty();
        shown = new Shown(first, null);
        listener.onScreen(first);
        return true;
    }

    /** Hands what has arrived over to the view: into the picture it is not showing, together with what that one missed the last time. */
    private void show() {
        if (fresh.isEmpty()) return;
        android.graphics.Rect all = new android.graphics.Rect(fresh);
        all.union(before);
        plain.setBlendMode(android.graphics.BlendMode.SRC);
        new android.graphics.Canvas(spare).drawBitmap(screen, all, all, plain);
        int[] mark = null;
        if (screen.getWidth() > MARK_W + 4 && screen.getHeight() >= MARK_H) {
            mark = new int[5];
            for (int i = 0; i < 5; i++) mark[i] = screen.getPixel(MARK_W / 8 + i * MARK_W / 4, screen.getHeight() - MARK_H / 2);
        }
        Bitmap old = shown.picture;
        shown = new Shown(spare, mark);
        spare = old;
        before.set(fresh);
        fresh.setEmpty();
    }

    private void request(boolean changesOnly) {
        send(ByteBuffer.allocate(10).put((byte) 3).put((byte) (changesOnly ? 1 : 0)).putInt(0)
                .putShort((short) screen.getWidth()).putShort((short) screen.getHeight()));
    }

    private void message() throws IOException {
        switch (in.readUnsignedByte()) {
            case 0 -> {
                in.readUnsignedByte();
                int n = in.readUnsignedShort();
                // Asked for before this one is unpacked, so the machine draws the next picture meanwhile.
                request(true);
                boolean resized = false;
                for (int i = 0; i < n; i++) resized |= rect();
                show();
                listener.onDamage();
                if (resized) request(false);
            }
            case 1 -> { in.skip(3); in.skip(in.readUnsignedShort() * 6); }
            case 2 -> { }
            case 3 -> { in.skip(3); listener.onCopied(text()); }
            default -> throw new IOException("unknown message");
        }
    }

    private boolean rect() throws IOException {
        int x = in.readUnsignedShort(), y = in.readUnsignedShort(), w = in.readUnsignedShort(), h = in.readUnsignedShort(), type = in.readInt();
        if (type >= 0) fresh.union(x, y, x + w, y + h);
        switch (type) {
            case RAW -> {
                if (w == 0 || h == 0) return false;
                // In strips, so a full redraw does not need a second copy of the whole screen.
                int rows = Math.max(1, 65536 / w);
                for (int r = 0; r < h; r += rows) {
                    int k = Math.min(rows, h - r);
                    read(w * k, true);
                    screen.setPixels(pixels, 0, w, x, y + r, w, k);
                }
            }
            case HEXTILE -> hextile(x, y, w, h);
            case COPY -> {
                int sx = in.readUnsignedShort(), sy = in.readUnsignedShort();
                if (pixels.length < w * h) pixels = new int[w * h];
                screen.getPixels(pixels, 0, w, sx, sy, w, h);
                screen.setPixels(pixels, 0, w, x, y, w, h);
            }
            case POINTER -> {
                if (w == 0 || h == 0) { listener.onPointer(null, 0, 0); return false; }
                read(w * h, true);
                byte[] mask = new byte[(w + 7) / 8 * h];
                in.readFully(mask);
                for (int i = 0; i < w * h; i++) if ((mask[i / w * ((w + 7) / 8) + i % w / 8] >> (7 - i % w % 8) & 1) == 0) pixels[i] = 0;
                listener.onPointer(Bitmap.createBitmap(pixels, 0, w, w, h, Bitmap.Config.ARGB_8888), x, y);
            }
            case SIZE -> { return resize(w, h); }
            case SIZES -> {
                int n = in.readUnsignedByte();
                in.skip(3);
                for (int i = 0; i < n; i++) {
                    int id = in.readInt();
                    in.skip(8);
                    int flags = in.readInt();
                    if (i == 0) { screenId = id; screenFlags = flags; }
                }
                boolean first = !canResize;
                canResize = true;
                boolean changed = y == 0 && resize(w, h);   // y is an error code when a resize was refused
                if (first && wantW > 0) setSize(wantW, wantH);
                // The server repeats the size after every full request, so only a real change may cause another one.
                return changed;
            }
            default -> throw new IOException("unknown rectangle " + type);
        }
        return false;
    }

    private void read(int count, boolean opaque) throws IOException {
        if (pixels.length < count) pixels = new int[count];
        for (int done = 0; done < count; ) {
            int n = Math.min(count - done, In.ROOM / 4);
            in.need(n * 4);
            in.little.position(in.at);
            in.little.asIntBuffer().get(pixels, done, n);
            in.at += n * 4;
            done += n;
        }
        if (opaque) for (int i = 0; i < count; i++) pixels[i] |= 0xFF000000;
    }

    /** Squares of 16 by 16 pixels, most of them only a background and a few small rectangles: far less to transfer than every pixel. */
    private void hextile(int x, int y, int w, int h) throws IOException {
        if (w == 0 || h == 0) return;
        if (pixels.length < w * 16) pixels = new int[w * 16];
        int back = 0xFF000000, front = 0xFF000000;
        for (int top = 0; top < h; top += 16) {
            int th = Math.min(16, h - top);
            int[] p = pixels;
            for (int left = 0; left < w; left += 16) {
                int tw = Math.min(16, w - left), kind = in.readUnsignedByte();
                if ((kind & 1) != 0) {
                    in.need(tw * th * 4);
                    for (int r = 0; r < th; r++) for (int i = r * w + left, end = i + tw; i < end; i++) p[i] = in.colour();
                    continue;
                }
                if ((kind & 2) != 0) { in.need(4); back = in.colour(); }
                if ((kind & 4) != 0) { in.need(4); front = in.colour(); }
                for (int r = 0; r < th; r++) java.util.Arrays.fill(p, r * w + left, r * w + left + tw, back);
                if ((kind & 8) == 0) continue;
                int n = in.readUnsignedByte();
                boolean coloured = (kind & 16) != 0;
                in.need(n * (coloured ? 6 : 2));
                for (; n > 0; n--) {
                    int c = coloured ? in.colour() : front, at = in.next(), size = in.next();
                    int sx = at >> 4, sy = at & 15, sw = (size >> 4) + 1, sh = (size & 15) + 1;
                    if (sx + sw > tw || sy + sh > th) throw new IOException("bad square");
                    for (int r = sy; r < sy + sh; r++) for (int i = r * w + left + sx, end = i + sw; i < end; i++) p[i] = c;
                }
            }
            screen.setPixels(p, 0, w, x, y + top, w, th);
        }
    }

    /** What arrives, in one large buffer: small values are taken from it without a call for each byte. */
    private static final class In {
        static final int ROOM = 1 << 17;
        final byte[] b = new byte[ROOM * 2];
        final ByteBuffer little = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        final InputStream from;
        int at, end;

        In(InputStream from) { this.from = from; }

        /** Waits until n bytes are there, at most ROOM. */
        void need(int n) throws IOException {
            if (end - at >= n) return;
            if (b.length - at < ROOM) { System.arraycopy(b, at, b, 0, end - at); end -= at; at = 0; }
            while (end - at < n) {
                int k = from.read(b, end, b.length - end);
                if (k < 0) throw new EOFException();
                end += k;
                // A picture comes in hundreds of small pieces. Being woken for each would cost more time than reading them.
                if (k < 8192 && end - at < n) java.util.concurrent.locks.LockSupport.parkNanos(200_000);
            }
        }

        int next() { return b[at++] & 255; }
        int colour() { int i = at; at = i + 4; return 0xFF000000 | (b[i + 2] & 255) << 16 | (b[i + 1] & 255) << 8 | b[i] & 255; }
        int readUnsignedByte() throws IOException { need(1); return next(); }
        int readUnsignedShort() throws IOException { need(2); return next() << 8 | next(); }
        int readInt() throws IOException { need(4); return next() << 24 | next() << 16 | next() << 8 | next(); }
        void readFully(byte[] to) throws IOException {
            for (int done = 0; done < to.length; ) { int n = Math.min(ROOM, to.length - done); need(n); System.arraycopy(b, at, to, done, n); at += n; done += n; }
        }
        void skip(int n) throws IOException { while (n > 0) { int k = Math.min(ROOM, n); need(k); at += k; n -= k; } }
    }

    private void send(ByteBuffer b) {
        if (closed) return;
        try { out.execute(() -> { try { os.write(b.array()); } catch (IOException e) { close(); } }); }
        catch (java.util.concurrent.RejectedExecutionException ignored) { }   // closed meanwhile
    }

    void pointer(int buttons, int x, int y) { if (os != null) send(ByteBuffer.allocate(6).put((byte) 5).put((byte) buttons).putShort((short) x).putShort((short) y)); }

    void key(int keysym, boolean down) { if (os != null) send(ByteBuffer.allocate(8).put((byte) 4).put((byte) (down ? 1 : 0)).putShort((short) 0).putInt(keysym)); }

    void setSize(int w, int h) {
        wantW = w;
        wantH = h;
        if (!canResize || screen.getWidth() == w && screen.getHeight() == h) return;
        send(ByteBuffer.allocate(24).put((byte) 251).put((byte) 0).putShort((short) w).putShort((short) h).put((byte) 1).put((byte) 0)
                .putInt(screenId).putInt(0).putShort((short) w).putShort((short) h).putInt(screenFlags));
    }

    void clipboard(String s) {
        if (os == null) return;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try {
            byte[] t = s.getBytes(StandardCharsets.ISO_8859_1);
            DataOutputStream d = new DataOutputStream(b);
            d.writeInt(6 << 24);
            d.writeInt(t.length);
            d.write(t);
        } catch (IOException e) { return; }
        send(ByteBuffer.wrap(b.toByteArray()));
    }
}
