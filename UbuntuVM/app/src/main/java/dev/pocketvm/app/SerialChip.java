package dev.pocketvm.app;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * The chips that make a serial port out of USB. They all do the same, but each maker invented his own requests for it. The numbers here
 * are the ones that Linux's own drivers send. An object lives as long as its port is open.
 */
abstract class SerialChip {
    /** The lines as Linux numbers them. */
    static final int DTR = 2, RTS = 4, CTS = 0x20, CARRIER = 0x40, RING = 0x80, DSR = 0x100;

    /** What a program has set. parity: 0 none, 1 odd, 2 even, 3 mark, 4 space. stops: 0 one, 1 one and a half, 2 two. The chips count alike. */
    record Settings(int speed, int bits, int parity, int stops, boolean hardware, boolean xon, boolean xoff, int start, int stop) {}

    /** One port of a device. driver: the name of Linux's driver. kind: how native/serial.c hears about the input lines. number: which port of the chip it is. */
    record Place(String driver, int kind, UsbInterface control, UsbInterface data, UsbEndpoint in, UsbEndpoint out, UsbEndpoint notes, int number, int of) {
        /** Boards that speak the standard protocol are called ttyACM, chips ttyUSB. */
        boolean standard() { return kind == 1; }
    }

    private static final Set<Integer> WCH = Set.of(0x1A865523, 0x1A867522, 0x1A867523, 0x21840057, 0x43485523, 0x99867523);
    private static final Set<Integer> PROLIFIC = Set.of(0x067B2303, 0x067B2304, 0x067B04BB, 0x067B23A3, 0x067B23B3, 0x067B23C3, 0x067B23D3, 0x067B23E3, 0x067B23F3, 0x05572008, 0x05572118, 0x050D0257);

    /** The serial ports of a device, in order. Empty for everything else. */
    static List<Place> find(UsbDevice d) {
        List<Place> all = new ArrayList<>();
        if (d.getConfigurationCount() == 0) return all;
        int id = d.getVendorId() << 16 | d.getProductId();
        // Makers of devices give these chips product numbers of their own, but keep the vendor's. 87A0 is a chip for SPI.
        String driver = WCH.contains(id) ? "ch341-uart" : PROLIFIC.contains(id) ? "pl2303" : d.getVendorId() == 0x0403 ? "ftdi_sio" : d.getVendorId() == 0x10C4 && d.getProductId() != 0x87A0 ? "cp210x" : null;
        List<UsbInterface> faces = new ArrayList<>();
        for (int i = 0; i < d.getConfiguration(0).getInterfaceCount(); i++) if (d.getConfiguration(0).getInterface(i).getAlternateSetting() == 0) faces.add(d.getConfiguration(0).getInterface(i));
        UsbEndpoint anyNotes = null;
        for (UsbInterface n : faces) if (anyNotes == null) anyNotes = end(n, UsbConstants.USB_ENDPOINT_XFER_INT, true);
        int ports = 0;
        for (UsbInterface n : faces) if (two(n)) ports++;
        for (UsbInterface n : faces) {
            if (n.getInterfaceClass() == 2 && n.getInterfaceSubclass() == 2 && n.getInterfaceProtocol() != 255) {   // 255: Microsoft's network adapters
                UsbInterface data = two(n) ? n : null;
                for (UsbInterface o : faces) if (data == null && o.getId() > n.getId() && o.getInterfaceClass() == 10 && two(o)) data = o;
                if (data != null) all.add(place("cdc_acm", 1, n, data, end(n, UsbConstants.USB_ENDPOINT_XFER_INT, true), all.size(), 0));
            } else if (driver != null && n.getInterfaceClass() == 255 && two(n)) {
                int kind = switch (driver) { case "pl2303" -> 2; case "ch341-uart" -> 3; case "ftdi_sio" -> 4; default -> 0; };
                all.add(place(driver, kind, n, n, kind == 2 ? anyNotes : kind == 3 ? end(n, UsbConstants.USB_ENDPOINT_XFER_INT, true) : null, all.size(), ports));
            }
        }
        return all;
    }

    private static Place place(String driver, int kind, UsbInterface control, UsbInterface data, UsbEndpoint notes, int number, int of) {
        return new Place(driver, kind, control, data, end(data, UsbConstants.USB_ENDPOINT_XFER_BULK, true), end(data, UsbConstants.USB_ENDPOINT_XFER_BULK, false), notes, number, of);
    }

    private static boolean two(UsbInterface n) { return end(n, UsbConstants.USB_ENDPOINT_XFER_BULK, true) != null && end(n, UsbConstants.USB_ENDPOINT_XFER_BULK, false) != null; }

    private static UsbEndpoint end(UsbInterface n, int type, boolean in) {
        for (int i = 0; i < n.getEndpointCount(); i++) if (n.getEndpoint(i).getType() == type && (n.getEndpoint(i).getAddress() > 127) == in) return n.getEndpoint(i);
        return null;
    }

    static SerialChip of(Place at, UsbDeviceConnection link) {
        return switch (at.kind) { case 1 -> new Standard(at, link); case 2 -> new Prolific(at, link); case 3 -> new Wch(at, link); case 4 -> new Ftdi(at, link); default -> new SiliconLabs(at, link); };
    }

    final Place at;
    final UsbDeviceConnection link;
    boolean dtr, rts;

    private SerialChip(Place at, UsbDeviceConnection link) { this.at = at; this.link = link; }

    /** Gets the chip ready. The lines and the settings follow. */
    void open() throws IOException {}
    abstract void set(Settings s);
    /** Sends the state of dtr and rts. */
    abstract void lines();
    abstract void pause(boolean on);
    /** The input lines, or -1 when native/serial.c hears about them. */
    int read() { return -1; }
    /** Whether the chip still has something to send. */
    boolean sending() { return false; }
    /** How many characters a chip may hold that does not tell. */
    int memory() { return 0; }
    /** How long the chip collects characters before it passes them on, in milliseconds. */
    void patience(int ms) {}
    void close() {}

    final boolean out(int type, int request, int value, int index, byte... b) { return link.controlTransfer(type, request, value, index, b.length == 0 ? null : b, b.length, 1000) == b.length; }

    final byte[] in(int type, int request, int value, int index, int n) {
        byte[] b = new byte[n];
        return link.controlTransfer(type, request, value, index, b, n, 1000) == n ? b : null;
    }

    static byte[] numbers(int... all) { ByteBuffer b = ByteBuffer.allocate(4 * all.length).order(ByteOrder.LITTLE_ENDIAN); for (int i : all) b.putInt(i); return b.array(); }

    private static byte[] coding(byte[] speed, Settings s) { return new byte[]{speed[0], speed[1], speed[2], speed[3], (byte) s.stops, (byte) s.parity, (byte) s.bits}; }

    private static int bits(boolean a, int one, boolean b, int other) { return (a ? one : 0) | (b ? other : 0); }

    /** Arduino, ESP32-S3, modems, CH9102 and CH343: the protocol that the USB standard describes (CDC ACM). */
    private static final class Standard extends SerialChip {
        private byte[] last;

        Standard(Place at, UsbDeviceConnection link) { super(at, link); }

        @Override void set(Settings s) {
            byte[] b = coding(numbers(s.speed), s);
            if (!Arrays.equals(b, last) && out(0x21, 0x20, 0, at.control.getId(), b)) last = b;   // Linux does not repeat it either; boards may act on it
        }

        @Override void lines() { out(0x21, 0x22, bits(dtr, 1, rts, 2), at.control.getId()); }

        @Override void pause(boolean on) { out(0x21, 0x23, on ? 0xFFFF : 0, at.control.getId()); }
    }

    /** CP2102, CP2104, CP2102N, CP2105, CP2108 */
    private static final class SiliconLabs extends SerialChip {
        private Settings now;

        SiliconLabs(Place at, UsbDeviceConnection link) { super(at, link); }

        private boolean out(int request, int value, byte... b) { return out(0x41, request, value, at.control.getId(), b); }

        private byte[] in(int request, int n) { return in(0xC1, request, 0, at.control.getId(), n); }

        @Override void open() throws IOException { if (!out(0x00, 1)) throw new IOException("The adapter does not answer"); }

        @Override void set(Settings s) {
            boolean flow = now == null || s.hardware != now.hardware || s.xon != now.xon || s.xoff != now.xoff || s.start != now.start || s.stop != now.stop;
            now = s;
            out(0x1E, 0, numbers(s.speed));
            out(0x03, s.bits << 8 | s.parity << 4 | s.stops);
            if (!flow) return;
            if (s.xon || s.xoff) out(0x19, 0, (byte) 0, (byte) 0, (byte) 0, (byte) 0, (byte) s.start, (byte) s.stop);
            flow();
        }

        private void flow() {
            byte[] b = in(0x14, 16);
            if (b == null) return;
            ByteBuffer f = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
            f.putInt(0, f.getInt(0) & ~0x7B | bits(dtr, 1, now.hardware, 8));
            f.putInt(4, f.getInt(4) & ~0xC3 | (rts ? now.hardware ? 0x80 : 0x40 : 0) | bits(now.xon, 1, now.xoff, 2));
            if (now.xoff) f.putInt(8, 128).putInt(12, 128);
            out(0x13, 0, b);
        }

        // While the chip itself watches CTS, RTS belongs to it and is set in the same place.
        @Override void lines() { if (now != null && now.hardware) flow(); else out(0x07, 0x300 | bits(dtr, 1, rts, 2)); }

        @Override void pause(boolean on) { out(0x05, on ? 1 : 0); }

        @Override int read() {
            byte[] b = in(0x08, 1);
            return b == null ? 0 : bits((b[0] & 0x10) != 0, CTS, (b[0] & 0x20) != 0, DSR) | bits((b[0] & 0x40) != 0, RING, (b[0] & 0x80) != 0, CARRIER);
        }

        @Override boolean sending() { byte[] b = in(0x10, 19); return b != null && ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getInt(12) > 0; }

        @Override void close() { out(0x12, 0x0F); out(0x00, 0); }
    }

    /** FT232R, FT232H, FT2232, FT4232, FT230X */
    private static final class Ftdi extends SerialChip {
        private static final int[] EIGHTHS = {0, 3, 2, 4, 1, 5, 6, 7};
        private final int release, channel;
        private final boolean fast;
        private Settings now;
        private boolean paused;

        Ftdi(Place at, UsbDeviceConnection link) {
            super(at, link);
            byte[] r = link.getRawDescriptors();
            int told = r == null ? 0x600 : r[12] & 255 | (r[13] & 255) << 8;
            release = told == 0x200 && r[16] == 0 ? 0x400 : told;   // the second generation, before it was given a serial number
            fast = release == 0x700 || release == 0x800 || release == 0x900 || release >= 0x2800;
            channel = at.of > 1 ? at.control.getId() + 1 : 0;
        }

        private boolean out(int request, int value, int index) { return out(0x40, request, value, index | channel); }

        @Override void open() throws IOException { if (!out(0, 0, 0)) throw new IOException("The adapter does not answer"); }

        @Override void set(Settings s) {
            boolean flow = now == null || s.hardware != now.hardware || s.xon != now.xon || s.start != now.start || s.stop != now.stop;
            now = s;
            data();
            int d = divisor(Math.max(s.speed, 1)), high = d >>> 16;
            out(3, d & 0xFFFF, fast || channel > 0 ? high << 8 : high);
            if (flow) out(2, s.xon && !s.hardware ? s.stop << 8 | s.start : 0, s.hardware ? 0x100 : s.xon ? 0x400 : 0);
        }

        private void data() { out(4, (now.bits == 7 ? 7 : 8) | now.parity << 8 | now.stops << 11 | (paused ? 0x4000 : 0), 0); }

        private int divisor(int speed) {
            if (release == 0x200) {   // the first chip knows fewer fractions
                int d = near(24_000_000L, speed);
                if ((d & 7) == 7) d++;
                int part = d & 7, all = d >> 3 | (part == 1 ? 0xC000 : part >= 4 ? 0x4000 : part != 0 ? 0x8000 : 0);
                return all == 1 ? 0 : all;
            }
            boolean quick = fast && speed >= 1200;
            int d = near(quick ? 96_000_000L : 24_000_000L, speed), all = d >> 3 | EIGHTHS[d & 7] << 14;
            return (all == 1 ? 0 : all == 0x4001 ? 1 : all) | (quick ? 0x20000 : 0);
        }

        private static int near(long clock, int speed) { return (int) ((clock + speed / 2) / speed); }

        @Override void lines() { out(1, 0x300 | bits(dtr, 1, rts, 2), 0); }

        @Override void pause(boolean on) { paused = on; if (now != null) data(); }

        @Override int read() {
            byte[] b = in(0xC0, 5, 0, channel, 2);
            return b == null ? 0 : bits((b[0] & 0x10) != 0, CTS, (b[0] & 0x20) != 0, DSR) | bits((b[0] & 0x40) != 0, RING, (b[0] & 0x80) != 0, CARRIER);
        }

        @Override boolean sending() { byte[] b = in(0xC0, 5, 0, channel, 2); return b != null && (b[1] & 0x40) == 0; }

        @Override void patience(int ms) { out(9, ms, 0); }
    }

    /** CH340, CH341 */
    private static final class Wch extends SerialChip {
        private int version;
        private boolean simple;   // copies of the chip that lack some of its clocks

        Wch(Place at, UsbDeviceConnection link) { super(at, link); }

        private boolean out(int request, int value, int index) { return out(0x40, request, value, index); }

        @Override void open() throws IOException {
            byte[] b = in(0xC0, 0x5F, 0, 0, 2);
            if (b == null || !out(0xA1, 0, 0)) throw new IOException("The adapter does not answer");
            version = b[0] & 255;
            simple = in(0xC0, 0x95, 0x05, 0, 2) == null;
        }

        @Override void set(Settings s) {
            out(0x9A, 0x1312, divisor(Math.min(3_000_000, Math.max(46, s.speed))) | (version > 0x27 ? 0x80 : 0));   // 0x80: do not wait for a full packet
            if (version >= 0x30) out(0x9A, 0x2518, 0xC0 | s.bits - 5 | (s.parity == 0 ? 0 : 8) | (s.parity == 2 || s.parity == 4 ? 0x10 : 0) | (s.parity > 2 ? 0x20 : 0) | (s.stops > 0 ? 4 : 0));
            out(0x9A, 0x2727, s.hardware ? 0x0101 : 0);
        }

        /** 48 MHz divided twice: by a power of two, and by a number up to 256. */
        private int divisor(int speed) {
            int scale = 3, half = 1;
            while (scale > 0 && speed <= 48_000_000 / ((1 << 11 - 3 * scale) * 512)) scale--;
            int clock = 1 << 11 - 3 * scale, d = 48_000_000 / (clock * speed);
            if (d < 9 || d > 255 || scale < 3 && simple) { d /= 2; clock *= 2; half = 0; }
            long sixteen = 16L * 48_000_000;
            if (sixteen / ((long) clock * d) - 16L * speed >= 16L * speed - sixteen / ((long) clock * (d + 1))) d++;
            if (half == 1 && d % 2 == 0) { d /= 2; half = 0; }
            return 0x100 - d << 8 | half << 2 | scale;
        }

        @Override void lines() { out(0xA4, ~bits(dtr, 0x20, rts, 0x40) & 0xFFFF, 0); }

        @Override void pause(boolean on) {
            byte[] b = in(0xC0, 0x95, 0x1805, 0, 2);
            if (b == null) return;
            int now = b[0] & 255 | (b[1] & 255) << 8;
            out(0x9A, 0x1805, on ? now & ~0x4001 : now | 0x4001);
        }

        @Override int read() {
            byte[] b = in(0xC0, 0x95, 0x0706, 0, 2);
            return b == null ? 0 : bits((b[0] & 1) == 0, CTS, (b[0] & 2) == 0, DSR) | bits((b[0] & 4) == 0, RING, (b[0] & 8) == 0, CARRIER);
        }

        @Override int memory() { return 32; }
    }

    /** PL2303 in its many versions */
    private static final class Prolific extends SerialChip {
        private static final int OLD = 0, HX = 1, TA = 2, NEW = 3;
        private static final Set<Integer> SPEEDS = Set.of(75, 150, 300, 600, 1200, 1800, 2400, 3600, 4800, 7200, 9600, 14400, 19200, 28800, 38400, 57600, 115200, 230400, 460800, 614400, 921600, 1228800, 2457600, 3000000, 6000000);
        private int version;
        private byte[] last;

        Prolific(Place at, UsbDeviceConnection link) { super(at, link); }

        private void write(int register, int value) { out(0x40, version == NEW ? 0x80 : 1, register, value); }

        private byte[] ask(int register) { return in(0xC0, version == NEW ? 0x81 : 1, register, 0, 1); }

        @Override void open() {
            byte[] r = link.getRawDescriptors();
            int usb = r == null ? 0x110 : r[2] & 255 | (r[3] & 255) << 8, release = r == null ? 0x300 : r[12] & 255 | (r[13] & 255) << 8;
            version = HX;
            if (r != null && (r[4] == 2 || r[7] != 64)) version = OLD;
            else if (usb == 0x200) version = (release == 0x300 || release == 0x500) && ask(0x8080) != null ? TA : NEW;
            if (version == NEW) { write(7, 3); return; }
            ask(0x8484); write(0x0404, 0); ask(0x8484); ask(0x8383); ask(0x8484); write(0x0404, 1); ask(0x8484); ask(0x8383);
            write(0, 1); write(1, 0); write(2, version == OLD ? 0x24 : 0x44);
            if (version == OLD) for (UsbEndpoint e : new UsbEndpoint[]{at.in, at.out}) Serial.ioctl(link.getFileDescriptor(), 0x80045515, numbers(e.getAddress()), 0);   // USBDEVFS_CLEAR_HALT
            else { write(8, 0); write(9, 0); }
        }

        @Override void set(Settings s) {
            byte[] b = coding(speed(s.speed), s);
            if (!Arrays.equals(b, last) && out(0x21, 0x20, 0, 0, b)) last = b;   // the chip loses characters each time, even if nothing changes
            int register = version == NEW ? 0x0A : 0, mask = version == NEW ? 0x1C : 0xF0;
            boolean soft = s.xon && s.start == 0x11 && s.stop == 0x13;   // the only two characters it knows for this
            int flow = version == NEW ? s.hardware ? 0x18 : soft ? 0x0C : 0x1C : s.hardware ? version == OLD ? 0x40 : 0x60 : soft && version != OLD ? 0xC0 : 0;
            byte[] now = ask(version == NEW ? register : register | 0x80);
            if (now != null && (now[0] & mask) != flow) write(register, now[0] & 255 & ~mask | flow);
        }

        private byte[] speed(int speed) {
            speed = Math.max(speed, 1);
            if (version == NEW || SPEEDS.contains(speed)) return numbers(speed);
            int part = Math.max(1, 384_000_000 / speed), power = 0;
            if (version == TA) {
                while (part >= 2048 && power < 15) { part >>= 1; power++; }
                part = Math.min(part, 2047);
                return new byte[]{(byte) part, (byte) ((power & ~1) << 4 | part >> 8), (byte) (power & 1), (byte) 0x80};
            }
            while (part >= 512 && power < 7) { part >>= 2; power++; }
            part = Math.min(part, 511);
            return new byte[]{(byte) part, (byte) (power << 1 | part >> 8), 0, (byte) 0x80};
        }

        @Override void lines() { out(0x21, 0x22, bits(dtr, 1, rts, 2), 0); }

        @Override void pause(boolean on) { out(0x21, 0x23, on ? 0xFFFF : 0, 0); }

        @Override int memory() { return 256; }
    }
}
