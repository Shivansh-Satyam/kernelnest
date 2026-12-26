package dev.pocketvm.app;

import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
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

    private static final int RAW = 0, COPY = 1, SIZE = -223, POINTER = -239, SIZES = -308;
    private final File path;
    private final Listener listener;
    private final ExecutorService out = Executors.newSingleThreadExecutor();
    private volatile LocalSocket socket;
    private volatile boolean closed, canResize;
    private OutputStream os;
    private DataInputStream in;
    private Bitmap screen;
    private byte[] bytes = new byte[0];
    private int[] pixels = new int[0];
    private int wantW, wantH, screenId, screenFlags;

    /** Hold this while drawing the screen bitmap. */
    final Object lock = new Object();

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
            if (!closed) android.util.Log.w("VirtualMachine", "desktop screen: " + e);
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
                in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 17));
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
        in.readFully(new byte[12]);
        os.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
        int n = in.readUnsignedByte();
        if (n == 0) throw new IOException(text());
        in.readFully(new byte[n]);
        os.write(1);                               // no password: the socket file itself is private
        if (in.readInt() != 0) throw new IOException(text());
        os.write(1);
        int w = in.readUnsignedShort(), h = in.readUnsignedShort();
        in.readFully(new byte[16]);
        text();
        resize(w, h);
        ByteBuffer b = ByteBuffer.allocate(20 + 4 + 5 * 4);
        b.put(new byte[]{0, 0, 0, 0, 32, 24, 0, 1, 0, (byte) 255, 0, (byte) 255, 0, (byte) 255, 16, 8, 0, 0, 0, 0});
        b.put((byte) 2).put((byte) 0).putShort((short) 5).putInt(RAW).putInt(COPY).putInt(POINTER).putInt(SIZES).putInt(SIZE);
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
        synchronized (lock) {
            if (screen != null && screen.getWidth() == w && screen.getHeight() == h) return false;
            screen = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888);
            screen.eraseColor(0xFF14171A);
        }
        listener.onScreen(screen);
        return true;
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
                boolean resized = false;
                for (int i = 0; i < n; i++) resized |= rect();
                listener.onDamage();
                request(!resized);
            }
            case 1 -> { in.readFully(new byte[3]); in.readFully(new byte[in.readUnsignedShort() * 6]); }
            case 2 -> { }
            case 3 -> { in.readFully(new byte[3]); listener.onCopied(text()); }
            default -> throw new IOException("unknown message");
        }
    }

    private boolean rect() throws IOException {
        int x = in.readUnsignedShort(), y = in.readUnsignedShort(), w = in.readUnsignedShort(), h = in.readUnsignedShort(), type = in.readInt();
        switch (type) {
            case RAW -> {
                if (w == 0 || h == 0) return false;
                // In strips, so a full redraw does not need a second copy of the whole screen.
                int rows = Math.max(1, 65536 / w);
                for (int r = 0; r < h; r += rows) {
                    int k = Math.min(rows, h - r);
                    read(w * k, true);
                    synchronized (lock) { screen.setPixels(pixels, 0, w, x, y + r, w, k); }
                }
            }
            case COPY -> {
                int sx = in.readUnsignedShort(), sy = in.readUnsignedShort();
                synchronized (lock) {
                    if (pixels.length < w * h) pixels = new int[w * h];
                    screen.getPixels(pixels, 0, w, sx, sy, w, h);
                    screen.setPixels(pixels, 0, w, x, y, w, h);
                }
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
                in.readFully(new byte[3]);
                for (int i = 0; i < n; i++) {
                    int id = in.readInt();
                    in.readFully(new byte[8]);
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
        if (bytes.length < count * 4) bytes = new byte[count * 4];
        if (pixels.length < count) pixels = new int[count];
        in.readFully(bytes, 0, count * 4);
        ByteBuffer.wrap(bytes, 0, count * 4).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels, 0, count);
        if (opaque) for (int i = 0; i < count; i++) pixels[i] |= 0xFF000000;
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
