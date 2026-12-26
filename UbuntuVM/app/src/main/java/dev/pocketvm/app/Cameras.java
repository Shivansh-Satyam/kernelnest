package dev.pocketvm.app;

import static android.hardware.camera2.CameraCharacteristics.*;
import static android.hardware.camera2.CaptureRequest.*;
import static android.system.OsConstants.*;

import android.Manifest;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.media.MediaScannerConnection;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructTimeval;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Display;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * The phone's cameras for Linux: as /dev/video0 and so on for any program, together with native/shim_camera.c, and behind the command vm-camera.
 * A camera runs only while a program takes pictures. Listing and opening the devices starts nothing and needs no permission.
 */
final class Cameras {
    static { System.loadLibrary("vmcamera"); }

    /** The formats that programs can ask for, as numbered in native/pixels.c. */
    private static final int YUYV = 0, MJPG = 1, NV12 = 2, YU12 = 3, NV21 = 4;

    /** Why something did not work: Linux's error number for programs, and a sentence for people. */
    static final class Refused extends Exception {
        final int error;
        Refused(int error, String why) { super(why); this.error = error; }
    }

    private static final String OFF = "Camera is switched off in the app, under Settings > Permissions.", NONE = "This phone has no camera that apps can use.";

    private Cameras() {}

    private static native int convert(ByteBuffer y, ByteBuffer u, ByteBuffer v, int stride, int colourStride, int step, int sw, int sh, int turn, boolean mirror, ByteBuffer work, long to, byte[] array, int w, int h, int kind);

    private static native void copy(byte[] from, int n, long to);

    // ---- which cameras there are ----

    /**
     * One of the phone's cameras. number: N in /dev/videoN. What programs changed stays until the app ends, as with any camera:
     * set: such as the zoom &nbsp; format: the kind, width, height and pictures per second
     */
    record Cam(int number, String id, String name, CameraCharacteristics info, List<Control> controls, Map<Integer, Integer> set, int[] format) {
        String path() { return "/dev/video" + number; }

        boolean front() { return info.get(LENS_FACING) == LENS_FACING_FRONT; }

        StreamConfigurationMap map() { return info.get(SCALER_STREAM_CONFIGURATION_MAP); }

        int value(int control) {
            Integer v = set.get(control);
            if (v != null) return v;
            for (Control k : controls) if (k.id() == control) return k.otherwise();
            return 0;
        }

        /** Width, height and the most pictures per second of all the sizes that programs can ask for, the largest first. */
        List<int[]> sizes() {
            List<int[]> l = new ArrayList<>();
            boolean vga = false;
            for (Size s : map().getOutputSizes(ImageFormat.YUV_420_888)) {
                if (s.getWidth() > 1920 || s.getHeight() > 1080 || s.getWidth() % 2 + s.getHeight() % 2 > 0 || l.size() >= 24) continue;
                long d = map().getOutputMinFrameDuration(ImageFormat.YUV_420_888, s);
                l.add(new int[]{s.getWidth(), s.getHeight(), d <= 0 ? 30 : (int) Math.max(1, Math.min(30, Math.round(1e9 / d)))});
                vga |= s.getWidth() == 640 && s.getHeight() == 480;
            }
            if (!vga) l.add(new int[]{640, 480, 30});
            l.sort((a, b) -> Integer.compare(b[0] * b[1], a[0] * a[1]));
            return l;
        }
    }

    private static List<Cam> known = List.of();
    private static List<String> knownBy = List.of();

    /** All cameras: the main one on the back, the main one on the front, and then the others. */
    static synchronized List<Cam> all(Context c) {
        CameraManager m = c.getSystemService(CameraManager.class);
        try {
            List<String> ids = List.of(m.getCameraIdList()), by = new ArrayList<>(ids);
            by.add(String.valueOf(Bridge.has(c, Manifest.permission.CAMERA)));   // without it Android keeps some details back, such as the focus
            if (!ids.isEmpty() && by.equals(knownBy)) return known;
            List<String> order = new ArrayList<>();
            Map<String, CameraCharacteristics> infos = new HashMap<>();
            for (String id : ids) {
                CameraCharacteristics i = m.getCameraCharacteristics(id);
                StreamConfigurationMap map = i.get(SCALER_STREAM_CONFIGURATION_MAP);
                if (map == null || map.getOutputSizes(ImageFormat.YUV_420_888) == null) continue;   // measures distances only
                infos.put(id, i);
                order.add(id);
            }
            for (int facing : new int[]{LENS_FACING_FRONT, LENS_FACING_BACK})
                for (String id : List.copyOf(order)) if (infos.get(id).get(LENS_FACING) == facing) { order.remove(id); order.add(0, id); break; }
            List<Cam> l = new ArrayList<>();
            for (String id : order) {
                CameraCharacteristics i = infos.get(id);
                Map<Integer, Integer> set = new ConcurrentHashMap<>();
                int[] format = {YUYV, 640, 480, 30};
                for (Cam old : known) if (old.id().equals(id)) { set = old.set(); format = old.format(); }
                l.add(new Cam(l.size(), id, name(i, l), i, Control.of(i), set, format));
            }
            known = l;
            knownBy = by;
        } catch (CameraAccessException | RuntimeException e) { Log.w("Cameras", "list", e); }
        return known;
    }

    private static String name(CameraCharacteristics i, List<Cam> before) {
        int facing = i.get(LENS_FACING);
        String n = facing == LENS_FACING_FRONT ? "Front camera" : facing == LENS_FACING_BACK ? "Back camera" : "USB camera";
        Cam first = null;
        int same = 1;
        for (Cam o : before) if (o.info().get(LENS_FACING) == facing) { if (first == null) first = o; same++; }
        if (first == null) return n;
        float how = zoom(i) / zoom(first.info());
        return n + " " + same + (how < 0.75f ? ", wide" : how > 1.4f ? ", close-up" : "");
    }

    /** How narrow the lens looks. */
    private static float zoom(CameraCharacteristics i) {
        float[] f = i.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        android.util.SizeF s = i.get(SENSOR_INFO_PHYSICAL_SIZE);
        return f == null || f.length == 0 || s == null || s.getWidth() <= 0 ? 1 : f[0] / s.getWidth();
    }

    static boolean on(Context c) { return Bridge.PARTS.get("camera").on(c); }

    // ---- what Linux finds in /dev and /sys ----

    /** Makes the devices appear in these machines, or vanish when the user switched the camera off. Android takes a while to tell about its cameras, so nobody waits for this. */
    static void place(Context c, List<File> machines) { new Thread(() -> placeNow(c, machines), "cameras").start(); }

    private static synchronized void placeNow(Context c, List<File> machines) {
        List<Cam> l = on(c) ? all(c) : List.of();
        try {
            describe(c, l);
            for (File root : machines) place(root, l);
        } catch (IOException | ErrnoException e) { Log.w("Cameras", "place", e); }
    }

    private static void place(File root, List<Cam> l) throws IOException {
        File dev = new File(root, "dev"), udev = new File(root, "run/udev/data");
        for (File f : stale(dev, "video", l.size())) f.delete();
        for (File f : stale(udev, "c81:", l.size())) f.delete();
        for (Cam cam : l) {
            new File(dev, "video" + cam.number()).createNewFile();
            udev.mkdirs();
            // What udev, the program that manages devices in Linux, would have written about them. It cannot run here.
            Files.write(new File(udev, "c81:" + cam.number()).toPath(), ("E:ID_V4L_VERSION=2\nE:ID_V4L_PRODUCT=" + cam.name() + "\nE:ID_V4L_CAPABILITIES=:capture:\nE:ID_PATH=platform-camera." + cam.number()
                    + "\nG:uaccess\nQ:uaccess\nV:1\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    /** The files with this name and a number from n on. */
    private static File[] stale(File in, String name, int n) {
        File[] l = in.listFiles((d, f) -> f.startsWith(name) && f.substring(name.length()).matches("\\d{1,4}") && Integer.parseInt(f.substring(name.length())) >= n);
        return l == null ? new File[0] : l;
    }

    /** The same in /sys, which all machines share. */
    private static void describe(Context c, List<Cam> l) throws IOException, ErrnoException {
        File sys = Devices.sys(c);
        for (String[] at : new String[][]{{"class/video4linux", "video"}, {"dev/char", "81:"}, {"devices/platform", "camera."}, {"bus/platform/devices", "camera."}})
            for (File f : stale(new File(sys, at[0]), at[1], l.size())) remove(f);
        for (Cam cam : l) {
            int n = cam.number();
            String at = "devices/platform/camera." + n, video = at + "/video4linux/video" + n;
            Devices.write(c, video + "/name", cam.name());
            Devices.write(c, video + "/index", 0);
            Devices.write(c, video + "/dev", "81:" + n);
            Devices.write(c, video + "/uevent", "MAJOR=81\nMINOR=" + n + "\nDEVNAME=video" + n);
            Devices.write(c, at + "/uevent", "DRIVER=vm-camera\nMODALIAS=platform:camera");
            Devices.write(c, at + "/modalias", "platform:camera");
            link(sys, "../../../../../class/video4linux", video + "/subsystem");
            link(sys, "../../../camera." + n, video + "/device");
            link(sys, "../../../bus/platform", at + "/subsystem");
            link(sys, "../../../bus/platform/drivers/vm-camera", at + "/driver");
            new File(sys, "bus/platform/drivers/vm-camera").mkdirs();
            link(sys, "../../../devices/platform/camera." + n, "bus/platform/devices/camera." + n);
            link(sys, "../../" + video, "class/video4linux/video" + n);
            link(sys, "../../" + video, "dev/char/81:" + n);
        }
    }

    private static void link(File sys, String to, String name) throws IOException, ErrnoException {
        File f = new File(sys, name);
        f.getParentFile().mkdirs();
        if (Files.isSymbolicLink(f.toPath())) return;
        Os.symlink(to, f.getPath());
    }

    private static void remove(File f) throws IOException {
        File[] in = Files.isSymbolicLink(f.toPath()) ? null : f.listFiles();
        if (in != null) for (File x : in) remove(x);
        Files.deleteIfExists(f.toPath());
    }

    /** The user switched the camera on or off. */
    static void switched(Context c) {
        if (!on(c)) {
            for (Running r : Running.now()) r.lose(new Refused(ENODEV, OFF));
            if (light >= 0) torch(c, false);
        }
        place(c, Ubuntu.machines(c));
    }

    // ---- what programs can change, under the numbers that V4L2 gives them ----

    private static final int BRIGHTNESS = 0x00980900, GAIN = 0x00980913, HFLIP = 0x00980914, VFLIP = 0x00980915, MAINS = 0x00980918, ROTATE = 0x00980922,
            EXPOSURE_MODE = 0x009a0901, EXPOSURE = 0x009a0902, SLOWER_IN_THE_DARK = 0x009a0903, FOCUS = 0x009a090a, AUTOFOCUS = 0x009a090c, ZOOM = 0x009a090d, WHITE = 0x009a0914,
            LIGHT = 0x009c0901, QUALITY = 0x009d0903;

    /** menu: number and text of each entry. */
    private record Control(int id, int type, int flags, int min, int max, int step, int otherwise, String name, String... menu) {
        private static final int INTEGER = 1, BOOLEAN = 2, MENU = 3, HEADING = 6, SLIDER = 0x20;

        static List<Control> of(CameraCharacteristics i) {
            List<Control> l = new ArrayList<>();
            l.add(heading(0x00980001, "User Controls"));
            Range<Integer> bright = i.get(CONTROL_AE_COMPENSATION_RANGE), gain = i.get(SENSOR_INFO_SENSITIVITY_RANGE);
            Range<Long> time = i.get(SENSOR_INFO_EXPOSURE_TIME_RANGE);
            boolean manual = has(i.get(REQUEST_AVAILABLE_CAPABILITIES), REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) && gain != null && time != null;
            if (bright != null && bright.getUpper() > bright.getLower()) l.add(new Control(BRIGHTNESS, INTEGER, SLIDER, bright.getLower(), bright.getUpper(), 1, 0, "Brightness"));
            if (manual) l.add(new Control(GAIN, INTEGER, SLIDER, gain.getLower(), gain.getUpper(), 1, Math.min(gain.getUpper(), 400), "Gain"));
            l.add(new Control(HFLIP, BOOLEAN, 0, 0, 1, 1, 0, "Horizontal Flip"));
            l.add(new Control(VFLIP, BOOLEAN, 0, 0, 1, 1, 0, "Vertical Flip"));
            menu(l, i.get(CONTROL_AE_AVAILABLE_ANTIBANDING_MODES), MAINS, "Power Line Frequency", CONTROL_AE_ANTIBANDING_MODE_AUTO, "0 Disabled", "1 50 Hz", "2 60 Hz", "3 Auto");
            l.add(new Control(ROTATE, INTEGER, 0, 0, 270, 90, 0, "Rotate"));
            l.add(heading(0x009a0001, "Camera Controls"));
            if (manual) {
                l.add(new Control(EXPOSURE_MODE, MENU, 0, 0, 1, 1, 0, "Auto Exposure", "0 Auto Mode", "1 Manual Mode"));
                l.add(new Control(EXPOSURE, INTEGER, SLIDER, 1, (int) Math.max(1, Math.min(10000, time.getUpper() / 100_000)), 1, 200, "Exposure Time, Absolute"));   // in 0.1 milliseconds
            }
            l.add(new Control(SLOWER_IN_THE_DARK, BOOLEAN, 0, 0, 1, 1, 1, "Exposure, Dynamic Framerate"));
            Float near = i.get(LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            if (near != null && near > 0) {
                l.add(new Control(FOCUS, INTEGER, SLIDER, 0, Math.round(near * 100), 1, 0, "Focus, Absolute"));   // hundreds divided by the distance in metres
                l.add(new Control(AUTOFOCUS, BOOLEAN, 0, 0, 1, 1, 1, "Focus, Automatic Continuous"));
            }
            Range<Float> zoom = i.get(CONTROL_ZOOM_RATIO_RANGE);
            if (zoom != null && zoom.getUpper() > zoom.getLower()) l.add(new Control(ZOOM, INTEGER, SLIDER, (int) Math.ceil(zoom.getLower() * 100), (int) (zoom.getUpper() * 100), 1, 100, "Zoom, Absolute"));
            menu(l, i.get(CONTROL_AWB_AVAILABLE_MODES), WHITE, "White Balance, Auto & Preset", 1, "1 Auto", "2 Incandescent", "3 Fluorescent", "6 Daylight", "8 Cloudy", "9 Shade");
            if (Boolean.TRUE.equals(i.get(FLASH_INFO_AVAILABLE))) {
                l.add(heading(0x009c0001, "Flash Controls"));
                l.add(new Control(LIGHT, MENU, 0, 0, 2, 1, 0, "LED Mode", "0 Off", "2 Torch"));
            }
            l.add(heading(0x009d0001, "JPEG Compression Controls"));
            l.add(new Control(QUALITY, INTEGER, SLIDER, 10, 100, 1, 85, "Compression Quality"));
            return l;
        }

        private static Control heading(int id, String name) { return new Control(id, HEADING, 0x44, 0, 0, 0, 0, name); }

        /** Offers only what the camera can do. */
        private static void menu(List<Control> l, int[] can, int id, String name, int otherwise, String... all) {
            List<String> menu = new ArrayList<>();
            for (String s : all) if (can != null && has(can, id == WHITE ? white(s.charAt(0) - '0') : s.charAt(0) - '0')) menu.add(s);
            if (menu.size() < 2) return;
            boolean usual = menu.stream().anyMatch(s -> s.charAt(0) - '0' == otherwise);
            l.add(new Control(id, MENU, 0, menu.get(0).charAt(0) - '0', menu.get(menu.size() - 1).charAt(0) - '0', 1, usual ? otherwise : menu.get(0).charAt(0) - '0', name, menu.toArray(new String[0])));
        }

        void text(StringBuilder to) {
            to.append("c ").append(id).append(' ').append(type).append(' ').append(flags).append(' ').append(min).append(' ').append(max).append(' ').append(step).append(' ').append(otherwise).append(' ').append(name).append('\n');
            for (String m : menu) to.append("m ").append(m).append('\n');
        }
    }

    private static boolean has(int[] all, int one) { if (all != null) for (int x : all) if (x == one) return true; return false; }

    /** Android's name for one of V4L2's kinds of light. */
    private static int white(int preset) {
        return switch (preset) {
            case 2 -> CONTROL_AWB_MODE_INCANDESCENT; case 3 -> CONTROL_AWB_MODE_FLUORESCENT; case 6 -> CONTROL_AWB_MODE_DAYLIGHT;
            case 8 -> CONTROL_AWB_MODE_CLOUDY_DAYLIGHT; case 9 -> CONTROL_AWB_MODE_SHADE; default -> CONTROL_AWB_MODE_AUTO;
        };
    }

    // ---- /dev/videoN ----

    /** The requests of native/shim_camera.c: the path, and for a camera that is already open its key, what to do, and numbers. */
    static int device(Bridge.Call c) throws IOException, InterruptedException {
        try {
            if (c.args.length < 3) {
                List<Cam> l = on(c.app) ? all(c.app) : List.of();
                int n = Integer.parseInt(c.arg(0, "").substring("/dev/video".length()));
                if (n >= l.size()) return ENOENT;
                Opened o = new Opened(c.app, l.get(n));
                boolean given = false;
                try { o.give(c); given = true; } finally { if (!given) o.hangUp(); }
                return 0;
            }
            Opened o = Opened.ALL.get(Integer.parseInt(c.args[1]));
            if (o == null) return ENODEV;
            int[] v = new int[c.args.length - 3];
            for (int i = 0; i < v.length; i++) v[i] = Integer.parseInt(c.args[3 + i]);
            switch (c.args[2]) {
                case "format" -> { if (v.length == 0) c.give(o.format()); else o.format(v[0], v[1], v[2], v[3]); }
                case "memory" -> o.memory(v[0], v[1], v[2], v[3], v[4]);
                case "more" -> o.more(v[0]);
                case "map" -> c.give("", o.shared());
                case "start" -> { if (!c.may("camera")) return EACCES; o.start(v[0]); }
                case "stop" -> o.stop(v[0]);
                case "get" -> c.give(String.valueOf(o.cam.value(v[0])));
                case "set" -> set(o.cam, v[0], v[1]);
                default -> { return ENOTTY; }
            }
            return 0;
        } catch (Refused e) { tell(c.app, e); return e.error; }
        catch (ErrnoException e) { Log.w("Cameras", "device", e); return e.errno; }
        catch (NumberFormatException | IndexOutOfBoundsException e) { return EINVAL; }
    }

    /** Programs only show Linux's few words for an error number. What the user can do something about needs a better place. */
    private static void tell(Context c, Refused e) {
        Log.i("Cameras", e.getMessage());
        if (e.error == EACCES && VmService.front == null) Bridge.notice(c, "Linux wants to use the camera", "Open the app and try again.");
    }

    private static void set(Cam cam, int control, int value) {
        cam.set().put(control, value);
        for (Running r : Running.now()) if (r.cam.id().equals(cam.id())) r.apply();
    }

    /** A program's use of /dev/videoN, from open() until its descriptor is closed, in whatever way that happens. */
    private static final class Opened {
        static final Map<Integer, Opened> ALL = new ConcurrentHashMap<>();
        private static final AtomicInteger KEYS = new AtomicInteger();
        private final int key = KEYS.incrementAndGet();
        private final Context c;
        final Cam cam;
        private final FileDescriptor line = new FileDescriptor(), theirs = new FileDescriptor();   // both ends of the socket
        /** The memory that both sides share has 32 parts, with a large distance between them. What is never used takes no memory. */
        private static final int PARTS = 32, APART = 1 << 25;
        private static final long SIZE = (long) PARTS * APART;
        private FileDescriptor memory;
        private long at;
        private volatile int count;
        private int kind, w, h, round, sequence;
        private final ArrayDeque<Integer> empty = new ArrayDeque<>();   // the parts of the memory that wait for a picture
        private Feed feed;
        private volatile boolean closed;
        private final CountDownLatch gone = new CountDownLatch(1);

        Opened(Context c, Cam cam) throws ErrnoException {
            this.c = c; this.cam = cam;
            Os.socketpair(AF_UNIX, SOCK_SEQPACKET, 0, line, theirs);
            Os.setsockoptTimeval(theirs, SOL_SOCKET, SO_RCVTIMEO, StructTimeval.fromMillis(500));
            ALL.put(key, this);
            new Thread(this::listen, "camera-line").start();
        }

        void give(Bridge.Call call) throws IOException, ErrnoException {
            StringBuilder about = new StringBuilder("k " + key + "\nn " + cam.name() + "\nb platform:camera-" + cam.number() + "\nf " + format() + "\n");
            // Sizes like 720x1280 show all that a phone sees when it is held upright. They work for programs that ask for them, but are not in the list,
            // because some programs pick the last or largest size of it.
            for (int[] s : cam.sizes()) about.append("s ").append(s[0]).append(' ').append(s[1]).append(' ').append(s[2]).append('\n').append("h ").append(s[1]).append(' ').append(s[0]).append(' ').append(s[2]).append('\n');
            for (Control k : cam.controls()) k.text(about);
            try { call.give(about.toString(), theirs); } finally { Os.close(theirs); }
        }

        /** Reads which parts of the memory the program gives back to be filled, until it closes the device or ends. */
        private void listen() {
            ByteBuffer m = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder());
            try {
                while (Os.read(line, m.array(), 0, 8) == 8) synchronized (this) { if (m.getInt(4) == round && m.getInt(0) >= 0 && m.getInt(0) < count) empty.add(m.getInt(0)); }
            } catch (ErrnoException | IOException e) { /* the same as its end */ }
            Feed f;
            synchronized (this) { closed = true; f = feed; feed = null; }
            if (f != null) f.close();
            synchronized (this) { free(); }
            ALL.remove(key);
            gone.countDown();
            try { Os.close(line); } catch (ErrnoException e) { /* closed is closed */ }
        }

        private void free() {
            count = 0;
            empty.clear();
            if (memory == null) return;
            try { Os.munmap(at, SIZE); Os.close(memory); } catch (ErrnoException e) { Log.w("Cameras", "free", e); }
            memory = null;
        }

        /** Another program is using the camera when it has memory for the pictures. One that has just ended needs a moment to let go of it. */
        void mustBeFree() throws Refused, InterruptedException {
            for (Opened o : ALL.values())
                if (o != this && o.cam.id().equals(cam.id()) && o.count > 0 && !o.gone.await(o.closed ? 5000 : 300, TimeUnit.MILLISECONDS) && o.count > 0) throw new Refused(EBUSY, "Another program uses " + cam.path());
        }

        String format() { synchronized (cam.format()) { int[] f = cam.format(); return f[0] + " " + f[1] + " " + f[2] + " " + f[3]; } }

        void format(int kind, int w, int h, int fps) throws Refused, InterruptedException {
            mustBeFree();
            check(kind, w, h);
            if (fps < 1 || fps > 60) throw new Refused(EINVAL, "Not a rate");
            synchronized (cam.format()) { int[] f = cam.format(); f[0] = kind; f[1] = w; f[2] = h; f[3] = fps; }
        }

        /** The numbers come from a program: nothing it says may make this app write outside of the memory. */
        private static void check(int kind, int w, int h) throws Refused {
            if (kind < YUYV || kind > YU12 || w < 16 || h < 16 || w > 1920 || h > 1920 || w % 2 + h % 2 > 0) throw new Refused(EINVAL, "Not a format");
        }

        synchronized void memory(int n, int kind, int w, int h, int round) throws Refused, ErrnoException, InterruptedException {
            if (feed != null) throw new Refused(EBUSY, "Still running");
            mustBeFree();
            free();
            this.round = round;
            if (n == 0) return;
            if (n < 0 || n > PARTS) throw new Refused(EINVAL, "Too many");
            check(kind, w, h);
            synchronized (ALL) { mustBeFree(); count = n; }
            this.kind = kind; this.w = w; this.h = h;
            try {
                memory = Os.memfd_create("camera", 1);   // 1: programs that the app starts do not inherit it
                Os.ftruncate(memory, SIZE);
                at = Os.mmap(0, SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, memory, 0);
            } catch (ErrnoException e) { if (memory != null) Os.close(memory); memory = null; count = 0; throw e; }
        }

        synchronized void more(int n) throws Refused { if (count == 0 || n < 0 || n > PARTS - count) throw new Refused(EINVAL, "Too many"); count += n; }

        synchronized FileDescriptor shared() throws Refused { if (memory == null) throw new Refused(EINVAL, "No memory yet"); return memory; }

        void start(int fps) throws Refused, InterruptedException {
            int w, h;
            synchronized (this) { if (closed || count == 0) throw new Refused(EINVAL, "Not ready"); if (feed != null) return; w = this.w; h = this.h; }
            Feed f = new Feed(c, cam, w, h, Math.max(1, Math.min(60, fps)), this::picture, this::lost);
            synchronized (this) { if (!closed && count > 0 && feed == null) { feed = f; sequence = 0; return; } }
            f.close();   // it ended while Android asked the user
            throw new Refused(ENODEV, "The program has ended");
        }

        void stop(int round) {
            Feed f;
            synchronized (this) { f = feed; feed = null; this.round = round; empty.clear(); }
            if (f != null) f.close();
        }

        private synchronized void picture(Feed from, Image i, long time) throws IOException {
            if (from != feed) return;
            int n = sequence++;
            Integer b = empty.poll();
            if (b == null) return;   // the program is still busy with all the others, so it misses this one
            int length = from.write(i, kind, at + (long) b * APART, w * h * 2);
            ByteBuffer m = ByteBuffer.allocate(24).order(ByteOrder.nativeOrder()).putInt(b).putInt(round).putInt(length).putInt(n).putLong(time);
            try { Os.write(line, m.array(), 0, 24); } catch (ErrnoException e) { /* the program has just ended, as listen() is about to notice */ }
        }

        private void lost(Refused why) { tell(c, why); hangUp(); }

        /** The program sees the device vanish, as when a USB camera is unplugged. */
        void hangUp() { try { Os.shutdown(line, SHUT_RDWR); } catch (ErrnoException e) { /* already gone */ } }
    }

    // ---- a camera that runs ----

    /** Android gives a camera to one user at a time, so there is at most one of these for each. */
    private static final class Running implements AutoCloseable {
        private static final Map<String, Running> NOW = new ConcurrentHashMap<>();
        private final Context c;
        final Cam cam;
        /** How far the camera's pictures have to be turned clockwise to stand upright on the screen, the way it is held now. */
        final int turn;
        final Handler handler;
        private final HandlerThread thread = new HandlerThread("camera", Process.THREAD_PRIORITY_DISPLAY);
        private final Consumer<Refused> lost;
        private final CountDownLatch shut = new CountDownLatch(1), gone = new CountDownLatch(1);
        private CameraDevice device;
        private CameraCaptureSession session;
        private CaptureRequest.Builder request;
        private CameraCaptureSession.CaptureCallback watch;
        private int fps;
        private volatile boolean closed;

        static List<Running> now() { return new ArrayList<>(NOW.values()); }

        /** lost: is told when Android or the user takes the camera away, and why. */
        Running(Context c, Cam cam, Consumer<Refused> lost) throws Refused, InterruptedException {
            this.c = c; this.cam = cam; this.lost = lost;
            int sensor = cam.info().get(SENSOR_ORIENTATION), facing = cam.info().get(LENS_FACING), held = 90 * c.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRotation();
            turn = facing == LENS_FACING_EXTERNAL ? 0 : (facing == LENS_FACING_FRONT ? sensor + held : sensor - held + 360) % 360;
            for (Running o; (o = NOW.putIfAbsent(cam.id(), this)) != null; )
                if (!o.gone.await(o.closed ? 5000 : 300, TimeUnit.MILLISECONDS)) throw new Refused(EBUSY, "Another Linux program is using this camera.");
            thread.start();
            handler = new Handler(thread.getLooper());
            VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA, true);
            boolean ok = false;
            try {
                CountDownLatch told = new CountDownLatch(1);
                new Handler(Looper.getMainLooper()).post(told::countDown);   // by then the service has told Android what it is about to do
                told.await(2, TimeUnit.SECONDS);
                open();
                ok = true;
            } finally { if (!ok) close(); }
        }

        private void open() throws Refused, InterruptedException {
            CompletableFuture<CameraDevice> f = new CompletableFuture<>();
            try {
                c.getSystemService(CameraManager.class).openCamera(cam.id(), new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice d) { if (!f.complete(d)) d.close(); }
                    @Override public void onClosed(CameraDevice d) { shut.countDown(); }
                    @Override public void onDisconnected(CameraDevice d) { ended(d, new Refused(EBUSY, "Android has given the camera to another app.")); }
                    @Override public void onError(CameraDevice d, int error) { ended(d, why(error)); }
                    private void ended(CameraDevice d, Refused r) { d.close(); if (!f.completeExceptionally(r) && !f.isCancelled()) lose(r); }
                }, handler);
            } catch (CameraAccessException e) {
                throw e.getReason() == CameraAccessException.CAMERA_IN_USE || e.getReason() == CameraAccessException.MAX_CAMERAS_IN_USE ? new Refused(EBUSY, "Another app is using the camera.")
                        : e.getReason() == CameraAccessException.CAMERA_DISABLED ? why(CameraDevice.StateCallback.ERROR_CAMERA_DISABLED) : new Refused(EIO, "The camera does not start: " + e.getMessage());
            } catch (SecurityException e) { throw new Refused(EACCES, "Android does not let the app use the camera. Allow it in the app, under Settings > Permissions."); }
            device = answer(f);
        }

        private static Refused why(int error) {
            return switch (error) {
                case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE, CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> new Refused(EBUSY, "Another app is using the camera.");
                case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> new Refused(EACCES, "Android does not allow the camera while the app is in the background. Open the app and try again.");
                default -> new Refused(EIO, "The camera has a problem. Try again, or restart the phone.");
            };
        }

        private static <T> T answer(CompletableFuture<T> f) throws Refused, InterruptedException {
            try { return f.get(6, TimeUnit.SECONDS); }
            catch (ExecutionException e) { if (e.getCause() instanceof Refused r) throw r; throw new Refused(EIO, "The camera does not start: " + e.getCause()); }
            catch (TimeoutException e) { f.cancel(false); throw new Refused(EIO, "The camera does not answer."); }
        }

        /** Begins to send pictures to one of these places. The others can get single ones. */
        void start(int template, int fps, Surface to, List<Surface> all, CameraCaptureSession.CaptureCallback watch) throws Refused, InterruptedException {
            CompletableFuture<CameraCaptureSession> f = new CompletableFuture<>();
            try {
                List<OutputConfiguration> outputs = new ArrayList<>();
                for (Surface s : all) outputs.add(new OutputConfiguration(s));
                device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, handler::post, new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession s) { f.complete(s); }
                    @Override public void onConfigureFailed(CameraCaptureSession s) { f.completeExceptionally(new Refused(EIO, "The camera refuses this size. Try another one.")); }
                }));
                CameraCaptureSession s = answer(f);
                CaptureRequest.Builder r = device.createCaptureRequest(template);
                r.addTarget(to);
                synchronized (this) { this.fps = fps; this.watch = watch; request = r; session = s; settings(r); s.setRepeatingRequest(r.build(), watch, handler); }
            } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { throw new Refused(EIO, "The camera does not start: " + e.getMessage()); }
        }

        /** Passes on what a program has changed while the camera runs. */
        synchronized void apply() {
            if (session == null || closed) return;
            settings(request);
            try { session.setRepeatingRequest(request.build(), watch, handler); } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { Log.w("Cameras", "apply", e); }
        }

        /** Takes one picture for this place, with the settings of the others. */
        synchronized void capture(int template, Surface to, Consumer<CaptureRequest.Builder> more) throws CameraAccessException {
            CaptureRequest.Builder r = device.createCaptureRequest(template);
            r.addTarget(to);
            settings(r);
            more.accept(r);
            session.capture(r.build(), null, handler);
        }

        private void settings(CaptureRequest.Builder r) {
            CameraCharacteristics i = cam.info();
            for (Control k : cam.controls()) {
                int v = cam.value(k.id());
                switch (k.id()) {
                    case BRIGHTNESS -> r.set(CONTROL_AE_EXPOSURE_COMPENSATION, v);
                    case MAINS -> r.set(CONTROL_AE_ANTIBANDING_MODE, v);
                    case EXPOSURE_MODE -> r.set(CONTROL_AE_MODE, v == 1 ? CONTROL_AE_MODE_OFF : CONTROL_AE_MODE_ON);
                    case EXPOSURE -> r.set(SENSOR_EXPOSURE_TIME, v * 100_000L);
                    case GAIN -> r.set(SENSOR_SENSITIVITY, v);
                    case ZOOM -> r.set(CONTROL_ZOOM_RATIO, v / 100f);
                    case WHITE -> r.set(CONTROL_AWB_MODE, white(v));
                    case LIGHT -> r.set(FLASH_MODE, v == 2 || light == cam.number() ? FLASH_MODE_TORCH : FLASH_MODE_OFF);
                    case FOCUS -> r.set(LENS_FOCUS_DISTANCE, v / 100f);
                    default -> { }
                }
            }
            int[] focus = i.get(CONTROL_AF_AVAILABLE_MODES);
            int wanted = cam.value(AUTOFOCUS) == 0 ? CONTROL_AF_MODE_OFF : r.get(CONTROL_CAPTURE_INTENT) == Integer.valueOf(CONTROL_CAPTURE_INTENT_VIDEO_RECORD) ? CONTROL_AF_MODE_CONTINUOUS_VIDEO : CONTROL_AF_MODE_CONTINUOUS_PICTURE;
            if (has(focus, wanted)) r.set(CONTROL_AF_MODE, wanted);
            if (fps > 0) { Range<Integer> best = rate(i, fps, cam.value(SLOWER_IN_THE_DARK) == 1); if (best != null) r.set(CONTROL_AE_TARGET_FPS_RANGE, best); }
        }

        /** The camera's own range of pictures per second that fits best. In the dark a slower one gives brighter pictures. */
        private static Range<Integer> rate(CameraCharacteristics i, int fps, boolean slower) {
            Range<Integer> best = null;
            int cost = 0;
            Range<Integer>[] all = i.get(CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (all != null) for (Range<Integer> r : all) {
                int over = r.getUpper() - fps, low = r.getLower(), aim = slower ? Math.min(fps, 15) : fps;
                int k = (over < 0 ? -over * 1000 : over * 10) + Math.abs(low - aim);
                if (best == null || k < cost) { best = r; cost = k; }
            }
            return best;
        }

        void lose(Refused why) { lost.accept(why); }

        @Override public void close() {
            synchronized (this) { if (closed) return; closed = true; }
            try {
                if (session != null) session.close();
                if (device != null) { device.close(); shut.await(3, TimeUnit.SECONDS); }
                thread.quitSafely();
                thread.join(3000);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            NOW.remove(cam.id(), this);
            gone.countDown();
            if (light == cam.number()) torch(c, true);   // Android switched it off when the camera started
            VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA, false);
        }
    }

    /** The camera whose light the user switched on with vm-camera, or -1. */
    private static volatile int light = -1;

    /** A running camera that delivers upright pictures of one size. */
    private static final class Feed implements AutoCloseable {
        interface Taker { void picture(Feed from, Image i, long at) throws Exception; }

        final int w, h;
        private final Cam cam;
        private final Running camera;
        private final Taker taker;
        private final ImageReader reader;
        private final ByteBuffer work;
        private final long gap;
        private long due, shift = Long.MIN_VALUE;
        private boolean settled;
        private final long begun = SystemClock.elapsedRealtime();
        private volatile long last = begun;
        private byte[] whole;
        private Bytes jpeg;

        Feed(Context c, Cam cam, int w, int h, int fps, Taker taker, Consumer<Refused> lost) throws Refused, InterruptedException {
            this.cam = cam; this.w = w; this.h = h; this.taker = taker;
            gap = 1_000_000_000L / fps;
            camera = new Running(c, cam, lost);
            boolean ok = false;
            ImageReader r = null;
            try {
                Size s = source(cam, w, h, (camera.turn + cam.value(ROTATE)) % 180 != 0, fps);
                work = ByteBuffer.allocateDirect(s.getWidth() * s.getHeight() * 3 / 2 + 8 * (s.getWidth() + s.getHeight() + w + h) + 64);
                reader = r = ImageReader.newInstance(s.getWidth(), s.getHeight(), ImageFormat.YUV_420_888, 3);
                r.setOnImageAvailableListener(this::take, camera.handler);
                camera.start(CameraDevice.TEMPLATE_RECORD, fps, r.getSurface(), List.of(r.getSurface()), new CameraCaptureSession.CaptureCallback() {
                    @Override public void onCaptureCompleted(CameraCaptureSession x, CaptureRequest q, TotalCaptureResult t) { settled |= bright(q, t); }
                });
                camera.handler.postDelayed(this::watch, 3000);
                ok = true;
            } finally { if (!ok) { camera.close(); if (r != null) r.close(); } }
        }

        /** The smallest pictures of the camera that the asked ones can be cut out of without making them larger. */
        private static Size source(Cam cam, int w, int h, boolean sideways, int fps) {
            Size best = null;
            double most = 0;
            for (Size s : cam.map().getOutputSizes(ImageFormat.YUV_420_888)) {
                long area = (long) s.getWidth() * s.getHeight();
                if (s.getWidth() % 2 + s.getHeight() % 2 > 0 || area > 2_800_000 && best != null) continue;
                double fits = Math.min(1, Math.min((double) (sideways ? s.getHeight() : s.getWidth()) / w, (double) (sideways ? s.getWidth() : s.getHeight()) / h));
                if (cam.map().getOutputMinFrameDuration(ImageFormat.YUV_420_888, s) > 1.2e9 / fps) fits /= 4;   // too slow
                if (best == null || fits > most || fits == most && area < (long) best.getWidth() * best.getHeight()) { best = s; most = fits; }
            }
            return best;
        }

        private void take(ImageReader r) {
            try (Image i = r.acquireLatestImage()) {
                if (i == null) return;
                last = SystemClock.elapsedRealtime();
                // Programs that take a single picture get the first one. It should not be from before the camera knew how bright it is here.
                if (!settled && last - begun < 1000) return;
                long now = System.nanoTime(), at = i.getTimestamp();
                // Linux programs expect the clock that stands still while the phone sleeps. Some cameras use the other one.
                if (shift == Long.MIN_VALUE) shift = Math.abs(now - at) < 1_000_000_000L ? 0 : Math.abs(SystemClock.elapsedRealtimeNanos() - at) < 1_000_000_000L ? now - SystemClock.elapsedRealtimeNanos() : now - at;
                at += shift;
                if (at + 16_000_000 < due) return;   // the program asked for fewer pictures than the camera makes
                due = Math.max(due + gap, at);
                taker.picture(this, i, at);
            } catch (IOException e) { camera.lose(new Refused(EPIPE, "The program has ended.")); }
            catch (Exception e) { Log.w("Cameras", "picture", e); camera.lose(Running.why(0)); }
        }

        /** A camera that stops without a word must not leave the program waiting. */
        private void watch() {
            if (SystemClock.elapsedRealtime() - last > 6000) camera.lose(Running.why(0));
            else camera.handler.postDelayed(this::watch, 2000);
        }

        private int convert(Image i, int kind, long to, byte[] array) {
            boolean over = cam.value(VFLIP) == 1, mirror = cam.value(HFLIP) == 1 ^ over;
            Image.Plane[] p = i.getPlanes();
            return Cameras.convert(p[0].getBuffer(), p[1].getBuffer(), p[2].getBuffer(), p[0].getRowStride(), p[1].getRowStride(), p[1].getPixelStride(), i.getWidth(), i.getHeight(),
                    (camera.turn + cam.value(ROTATE) + (over ? 180 : 0)) % 360, mirror, work, to, array, w, h, kind);
        }

        /** Writes the picture to this address in the asked format. Returns its length, or 0 when it does not fit. */
        int write(Image i, int kind, long to, int room) {
            if (kind != MJPG) return convert(i, kind, to, null);
            Bytes b = jpeg(i);
            if (b.size() > room) return 0;
            copy(b.array(), b.size(), to);
            return b.size();
        }

        Bytes jpeg(Image i) {
            if (jpeg == null) { jpeg = new Bytes(); whole = new byte[w * h * 3 / 2]; }
            jpeg.reset();
            convert(i, NV21, 0, whole);
            new YuvImage(whole, ImageFormat.NV21, w, h, null).compressToJpeg(new Rect(0, 0, w, h), cam.value(QUALITY), jpeg);
            return jpeg;
        }

        @Override public void close() { camera.close(); reader.close(); }
    }

    /** Lets the bytes be used without copying them. */
    private static final class Bytes extends ByteArrayOutputStream { byte[] array() { return buf; } }

    // ---- vm-camera ----

    private static final String HELP = """
            Uses the phone's cameras. Other programs find them as /dev/video0, /dev/video1 and so on.

              vm-camera list                    shows the cameras
              vm-camera photo [FILE]            takes a photo
              vm-camera video [FILE.mp4]        records until you press Ctrl+C
              vm-camera stream                  sends JPEG pictures to another program, as in
                                                vm-camera stream | ffplay -f mjpeg -
              vm-camera torch on|off            switches the light

            Options for photo, video and stream:
              -c 1          which camera, as shown by the list. Also: -c front
              -s 1280x720   the size
              -t 10         stops after so many seconds

            Without FILE, photos and videos go to the DCIM folder of the phone, or to the current folder.
            - as FILE sends a photo to another program.""";

    /** What the user asked for after vm-camera photo and the like. */
    private record Wish(Cam cam, int w, int h, int seconds, String file) {
        static Wish of(Bridge.Call c) throws Refused {
            List<Cam> all = all(c.app);
            if (all.isEmpty()) throw new Refused(ENODEV, NONE);
            Cam cam = all.get(0);
            int w = 0, h = 0, seconds = 0;
            String file = null;
            for (int i = 1; i < c.args.length; i++) {
                String s = c.args[i], v = s.matches("-[cst]") ? c.arg(++i, "") : "";
                switch (s) {
                    case "-c" -> {
                        String n = v.replaceFirst("^/dev/video", "");
                        cam = null;
                        for (Cam o : all) if (n.equals(String.valueOf(o.number())) || cam == null && (n.equals("front") && o.front() || n.equals("back") && !o.front())) cam = o;
                        if (cam == null) throw new Refused(EINVAL, "There is no camera " + v + ". See: vm-camera list");
                    }
                    case "-s" -> {
                        if (!v.matches("\\d{2,5}x\\d{2,5}")) throw new Refused(EINVAL, "Write the size like this: -s 1280x720");
                        w = Integer.parseInt(v.substring(0, v.indexOf('x')));
                        h = Integer.parseInt(v.substring(v.indexOf('x') + 1));
                    }
                    case "-t" -> {
                        if (!v.matches("[1-9]\\d{0,5}")) throw new Refused(EINVAL, "Write the seconds like this: -t 10");
                        seconds = Integer.parseInt(v);
                    }
                    default -> {
                        if (s.startsWith("-") && s.length() > 1 || file != null) throw new Refused(EINVAL, "What does " + s + " mean? See: vm-camera help");
                        file = s;
                    }
                }
            }
            return new Wish(cam, w, h, seconds, file);
        }

        /** The camera's size that is closest to the asked one. Both ways of holding the phone count as the same. */
        Size closest(Size[] all, int otherwiseW, int otherwiseH) {
            long a = w > 0 ? Math.max(w, h) : otherwiseW, b = w > 0 ? Math.min(w, h) : otherwiseH;
            Size best = all[0];
            for (Size s : all) if (Math.abs(s.getWidth() - a) + Math.abs(s.getHeight() - b) < Math.abs(best.getWidth() - a) + Math.abs(best.getHeight() - b)) best = s;
            return best;
        }
    }

    static int command(Bridge.Call c) throws Exception {
        try {
            return switch (c.arg(0, "help")) {
                case "list" -> list(c);
                case "photo" -> photo(c);
                case "video" -> video(c);
                case "stream" -> stream(c);
                case "torch" -> torch(c);
                case "help", "-h", "--help" -> { c.print(HELP); yield 0; }
                default -> c.fail("What does " + c.args[0] + " mean? See: vm-camera help");
            };
        } catch (Refused e) { return c.fail(e.getMessage()); }
    }

    private static int list(Bridge.Call c) throws IOException {
        if (!on(c.app)) return c.fail(OFF);
        List<Cam> l = all(c.app);
        if (l.isEmpty()) return c.fail(NONE);
        for (Cam cam : l) {
            Size photo = largest(cam.map().getOutputSizes(ImageFormat.JPEG));
            c.print(cam.number() + "  " + cam.name() + ", " + cam.path() + (Boolean.TRUE.equals(cam.info().get(FLASH_INFO_AVAILABLE)) ? ", with a light" : ""));
            StringBuilder s = new StringBuilder("   photos up to " + photo.getWidth() + "x" + photo.getHeight() + ", video ");
            for (int[] x : cam.sizes()) s.append(x[0]).append('x').append(x[1]).append(' ');
            c.print(s.toString().trim());
        }
        return 0;
    }

    private static Size largest(Size[] all) {
        Size best = all[0];
        for (Size s : all) if ((long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
        return best;
    }

    /** The file that the user named, or a new one where phones keep their pictures. */
    private static FileDescriptor file(Bridge.Call c, String[] name, String what, String type) throws IOException {
        if (name[0] != null) return c.create(name[0]);
        String mine = what + new SimpleDateFormat("-yyyyMMdd-HHmmss", Locale.US).format(new Date()) + type;
        try { return c.create(name[0] = "/sdcard/DCIM/" + mine); } catch (IllegalArgumentException e) { return c.create(name[0] = mine); }   // the phone's storage is not shared
    }

    /** Tells the phone's gallery about a new file, if it is in the phone's own storage. */
    private static void show(Context c, FileDescriptor f) {
        try (ParcelFileDescriptor p = ParcelFileDescriptor.dup(f)) {
            String path = Os.readlink("/proc/self/fd/" + p.getFd());
            if (path.startsWith("/storage/")) MediaScannerConnection.scanFile(c, new String[]{path}, null, null);
        } catch (IOException | ErrnoException e) { /* it will be found some time later */ }
    }

    private static int photo(Bridge.Call c) throws Exception {
        Wish w = Wish.of(c);
        if (!c.may("camera")) return 1;
        Size[] can = w.cam().map().getOutputSizes(ImageFormat.JPEG);
        Size most = largest(can), s = w.closest(can, most.getWidth(), most.getHeight());
        byte[] jpeg = still(c.app, w.cam(), s);
        if ("-".equals(w.file())) { c.write(jpeg, 0, jpeg.length); return 0; }
        String[] name = {w.file()};
        FileDescriptor to = file(c, name, "photo", ".jpg");
        try (FileOutputStream out = new FileOutputStream(to)) { out.write(jpeg); show(c.app, to); }
        c.print("Saved " + name[0] + " (" + s.getWidth() + "x" + s.getHeight() + ")");
        return 0;
    }

    private static byte[] still(Context c, Cam cam, Size s) throws Refused, InterruptedException, CameraAccessException {
        CompletableFuture<byte[]> got = new CompletableFuture<>();
        CountDownLatch ready = new CountDownLatch(1);
        Running r = new Running(c, cam, got::completeExceptionally);
        ImageReader small = null, full = null;
        try {
            Size p = new Wish(cam, 0, 0, 0, null).closest(cam.map().getOutputSizes(ImageFormat.YUV_420_888), 640, 480);
            small = ImageReader.newInstance(p.getWidth(), p.getHeight(), ImageFormat.YUV_420_888, 2);
            small.setOnImageAvailableListener(x -> { Image i = x.acquireLatestImage(); if (i != null) i.close(); }, r.handler);
            full = ImageReader.newInstance(s.getWidth(), s.getHeight(), ImageFormat.JPEG, 1);
            full.setOnImageAvailableListener(x -> {
                try (Image i = x.acquireNextImage()) { ByteBuffer b = i.getPlanes()[0].getBuffer(); byte[] a = new byte[b.remaining()]; b.get(a); got.complete(a); }
            }, r.handler);
            // Small pictures first, until the brightness, the colours and the focus have settled.
            r.start(CameraDevice.TEMPLATE_PREVIEW, 0, small.getSurface(), List.of(small.getSurface(), full.getSurface()), new CameraCaptureSession.CaptureCallback() {
                private int seen, good;
                @Override public void onCaptureCompleted(CameraCaptureSession x, CaptureRequest q, TotalCaptureResult t) {
                    good = bright(q, t) && settled(t.get(CaptureResult.CONTROL_AWB_STATE), q.get(CONTROL_AWB_MODE), CaptureResult.CONTROL_AWB_STATE_CONVERGED, CaptureResult.CONTROL_AWB_STATE_LOCKED)
                            && settled(t.get(CaptureResult.CONTROL_AF_STATE), q.get(CONTROL_AF_MODE), CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED, CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED, CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) ? good + 1 : 0;
                    if (++seen >= 10 && good >= 3) ready.countDown();
                }
            });
            ready.await(3, TimeUnit.SECONDS);
            r.capture(CameraDevice.TEMPLATE_STILL_CAPTURE, full.getSurface(), b -> { b.set(JPEG_ORIENTATION, (r.turn + cam.value(ROTATE)) % 360); b.set(JPEG_QUALITY, (byte) 95); });
            return Running.answer(got);
        } finally { r.close(); if (small != null) small.close(); if (full != null) full.close(); }
    }

    private static boolean bright(CaptureRequest q, CaptureResult t) {
        return settled(t.get(CaptureResult.CONTROL_AE_STATE), q.get(CONTROL_AE_MODE), CaptureResult.CONTROL_AE_STATE_CONVERGED, CaptureResult.CONTROL_AE_STATE_LOCKED, CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED);
    }

    /** Whether one of the camera's own regulators is done. One that is off, or that the camera does not have, is. */
    private static boolean settled(Integer state, Integer mode, Integer... done) { return state == null || mode == null || mode == 0 || List.of(done).contains(state); }

    private static int video(Bridge.Call c) throws Exception {
        Wish w = Wish.of(c);
        if (!c.may("camera")) return 1;
        Bridge.Part mic = Bridge.PARTS.get("microphone");
        boolean sound = mic.on(c.app) && (Bridge.has(c.app, mic.permissions()) || VmService.front != null && Bridge.allowed(c.app, "the microphone", mic.permissions()));
        Size s = w.closest(w.cam().map().getOutputSizes(MediaRecorder.class), 1920, 1080);
        String[] name = {w.file()};
        FileDescriptor to = file(c, name, "video", ".mp4");
        CountDownLatch end = new CountDownLatch(1);
        String[] problem = {null};
        MediaRecorder m = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(c.app) : new MediaRecorder();
        try (FileOutputStream file = new FileOutputStream(to); Running r = new Running(c.app, w.cam(), why -> { problem[0] = why.getMessage(); end.countDown(); })) {
            if (sound) { VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, true); m.setAudioSource(MediaRecorder.AudioSource.CAMCORDER); }
            try {
                m.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                m.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                m.setOutputFile(to);
                m.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
                m.setVideoSize(s.getWidth(), s.getHeight());
                m.setVideoFrameRate(30);
                m.setVideoEncodingBitRate(Math.max(1_000_000, s.getWidth() * s.getHeight() * 6));
                if (sound) { m.setAudioEncoder(MediaRecorder.AudioEncoder.AAC); m.setAudioChannels(1); m.setAudioSamplingRate(48000); m.setAudioEncodingBitRate(128_000); }
                m.setOrientationHint((r.turn + w.cam().value(ROTATE)) % 360);
                m.setOnErrorListener((x, what, extra) -> { problem[0] = "The recording has stopped by itself."; end.countDown(); });
                m.prepare();
                CountDownLatch ready = new CountDownLatch(1);
                r.start(CameraDevice.TEMPLATE_RECORD, 30, m.getSurface(), List.of(m.getSurface()), new CameraCaptureSession.CaptureCallback() {
                    @Override public void onCaptureCompleted(CameraCaptureSession x, CaptureRequest q, TotalCaptureResult t) { if (bright(q, t)) ready.countDown(); }
                });
                ready.await(2, TimeUnit.SECONDS);   // otherwise it would begin dark, and be shorter than asked for
                m.start();
                c.finishOnInterrupt();
                c.error("Recording" + (sound ? "" : " without sound") + (w.seconds() > 0 ? " for " + w.seconds() + " seconds." : ".") + " Ctrl+C ends it.");
                new Thread(() -> { c.untilFinished(); end.countDown(); }, "camera-end").start();
                if (w.seconds() > 0) end.await(w.seconds(), TimeUnit.SECONDS); else end.await();
                try { m.stop(); } catch (RuntimeException e) { return c.fail("Nothing was recorded."); }   // that is how it says so
            } finally { m.release(); if (sound) VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, false); }
            show(c.app, to);
        }
        if (problem[0] != null) c.error(problem[0]);
        c.print("Saved " + name[0] + " (" + s.getWidth() + "x" + s.getHeight() + ")");
        return problem[0] == null ? 0 : 1;
    }

    private static int stream(Bridge.Call c) throws Exception {
        Wish w = Wish.of(c);
        if (!c.may("camera")) return 1;
        int width = w.w() > 0 ? w.w() : 1280, height = w.w() > 0 ? w.h() : 720;
        if (width > 1920 || height > 1920) return c.fail("The largest size here is 1920x1080.");
        CompletableFuture<Void> end = new CompletableFuture<>();
        try (Feed f = new Feed(c.app, w.cam(), width & ~1, height & ~1, 30, (from, i, at) -> { Bytes b = from.jpeg(i); c.write(b.array(), 0, b.size()); }, end::completeExceptionally)) {
            new Thread(() -> { c.untilFinished(); end.complete(null); }, "camera-end").start();
            end.get(w.seconds() > 0 ? w.seconds() : Long.MAX_VALUE, TimeUnit.SECONDS);
        } catch (TimeoutException e) { /* that was the wish */ }
        catch (ExecutionException e) { return c.fail(e.getCause().getMessage()); }
        return 0;
    }

    private static int torch(Bridge.Call c) throws IOException {
        if (!on(c.app)) return c.fail(OFF);
        boolean on = c.arg(1, "").equals("on");
        if (!on && !c.arg(1, "").equals("off")) return c.fail("Write: vm-camera torch on, or: vm-camera torch off");
        String problem = torch(c.app, on);
        return problem == null ? 0 : c.fail(problem);
    }

    /** Switches the light. Returns what went wrong, or null. */
    private static String torch(Context c, boolean on) {
        for (Cam cam : all(c)) {
            if (!Boolean.TRUE.equals(cam.info().get(FLASH_INFO_AVAILABLE))) continue;
            light = on ? cam.number() : -1;
            for (Running r : Running.now()) if (r.cam.id().equals(cam.id())) { r.apply(); return null; }   // the camera that runs has the light too
            try { c.getSystemService(CameraManager.class).setTorchMode(cam.id(), on); }
            catch (CameraAccessException | IllegalArgumentException e) { light = -1; return "Another app is using the camera and its light."; }
            return null;
        }
        return "This phone has no light.";
    }
}
