package dev.pocketvm.app;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.usage.StorageStatsManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageManager;
import android.hardware.ConsumerIrManager;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraManager;
import android.hardware.display.DisplayManager;
import android.media.AudioAttributes;
import android.net.Uri;
import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.Os;
import android.util.DisplayMetrics;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** The phone's small helpers for Linux programs: messages, clipboard, opening and sharing files, vibration and the like, and the list of all vm-... commands. */
final class Phone {
    /** What vm-help says about each command, in its order. Only those that exist are shown, whether the app answers them or a script in the machine. */
    static final Map<String, String> ABOUT = new LinkedHashMap<>();
    /** The messages whose buttons somebody waits for. It also guards TURNS, the newest number of each name. */
    private static final Map<String, CountDownLatch> WAITING = new HashMap<>();
    private static final Map<String, Long> TURNS = new LinkedHashMap<>() { @Override protected boolean removeEldestEntry(Map.Entry<String, Long> e) { return size() > 500; } };
    private static final AtomicInteger NUMBER = new AtomicInteger((int) (System.currentTimeMillis() / 1000 & 0xFFFFFF));
    private static HandlerThread worker;

    private Phone() {}

    static void register(Map<String, Bridge.Command> commands) {
        add(commands, "info", "This phone on one page", "vm-info [--json]\n  What this phone is made of: processor, graphics, screen, memory and more.", Phone::info);
        ABOUT.put("battery", "Charge, temperature, health, time left");
        ABOUT.put("camera", "Photos, video and the light");
        ABOUT.put("sound", "Play, record, speak, volume");
        ABOUT.put("wifi", "Wi-Fi networks nearby");
        ABOUT.put("net", "Addresses and devices around you");
        ABOUT.put("capture", "Record network traffic");
        add(commands, "bluetooth", "Find, pair and talk to devices", Bluetooth.USAGE, Bluetooth::run);
        ABOUT.put("usb", "What is plugged into the phone");
        add(commands, "location", "Where the phone is, GPS data", Gps.USAGE, Gps::run);
        add(commands, "sensors", "Movement, compass, light, pressure", Sensors.USAGE, Sensors::run);
        add(commands, "nfc", "Read an NFC tag", """
                vm-nfc read [-t SECONDS] [--json]
                  Waits for a tag at the back of the phone and shows its number, its kind and what is written on it.""", Phone::nfc);
        add(commands, "infrared", "Send remote control signals", """
                vm-infrared                       tells what the phone's transmitter can do
                vm-infrared FREQUENCY ON OFF...   sends pulses, times in microseconds
                vm-infrared 0000 006D 0022 ...    sends a Pronto code
                Example: vm-infrared 38000 9000 4500 560 560 560 1690 560 40000""", Phone::infrared);
        add(commands, "notify", "Show a message on the phone", """
                vm-notify [-t TITLE] [--id NAME] [--silent] TEXT
                  --id NAME      a later message with the same name replaces this one
                  -b BUTTON      adds a button and waits: prints the button that was pressed.
                                 Up to three times. Write KEY=TEXT to get KEY printed instead
                  --wait         waits, also without buttons: prints "default" when it was tapped
                  --close        takes the message named with --id away
                  Without TEXT it reads the text from standard input.""", Phone::notify);
        add(commands, "vibrate", "Let the phone vibrate", """
                vm-vibrate [MILLISECONDS]
                vm-vibrate ON OFF ON...   a rhythm, for example: vm-vibrate 200 100 200""", Phone::vibrate);
        add(commands, "clipboard", "The phone's clipboard", """
                vm-clipboard get          prints the text you copied on the phone
                vm-clipboard set [TEXT]   copies a text, or what it gets from standard input""", Phone::clipboard);
        ABOUT.put("open", "Open a link or file in a phone app");
        add(commands, "share", "Send files or text to a phone app", """
                vm-share FILE...       opens Android's share menu with these files
                vm-share --text TEXT   shares a text, or what it gets from standard input""", Phone::share);
        ABOUT.put("tools", "Find and get Kali's tools");
        commands.put("help", Phone::help);
    }

    /** A command that explains itself when it is asked for help. */
    private static void add(Map<String, Bridge.Command> commands, String name, String about, String usage, Bridge.Command what) {
        ABOUT.put(name, about);
        commands.put(name, c -> {
            if (!List.of("help", "-h", "--help").contains(c.arg(0, ""))) return what.run(c);
            c.print(usage);
            return 0;
        });
    }

    /**
     * Programs that look for hardware or a desktop which a machine does not have, while the app can do their work: assets/vm-standin.sh under each of their names.
     * They come first in PATH, and run the real program wherever that works. What somebody else has put there stays.
     */
    static void standIns(Context c, File root) throws IOException, ErrnoException {
        Ubuntu.script(c, root, "vm-standin", "vm-standin");
        for (String n : new String[]{"hcitool", "hciconfig", "bluetoothctl", "rfcomm", "notify-send", "xdg-open"}) {
            File f = new File(root, "usr/local/bin/" + n);
            if (!Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) Os.symlink("vm-standin", f.getPath());
        }
        // The programs of a desktop send their messages over D-Bus, which starts this one when it is needed.
        Ubuntu.script(c, root, "vm-notifyd", "vm-notifyd");
        File service = new File(root, "usr/local/share/dbus-1/services/org.freedesktop.Notifications.service");
        service.getParentFile().mkdirs();
        if (!service.exists()) Files.write(service.toPath(), "[D-BUS Service]\nName=org.freedesktop.Notifications\nExec=/usr/local/bin/vm-notifyd\n".getBytes(StandardCharsets.UTF_8));
    }

    private static int help(Bridge.Call c) throws IOException {
        List<String> all = new ArrayList<>();
        Bridge.commands().forEach(all::add);
        all.removeAll(List.of("open", "help", "packets", "services"));   // told below, this one, and two that only the app's own scripts use
        File bin = new File(Ubuntu.root(c.app), "usr/local/bin");
        c.print("The phone in your terminal:\n");
        ABOUT.forEach((name, about) -> { try { if (all.remove(name) || new File(bin, "vm-" + name).exists()) c.print(String.format("  vm-%-11s%s", name, about)); } catch (IOException e) { /* noticed below */ } });
        for (String name : all) c.print("  vm-" + name);
        c.print("\nWith --help each of them tells what it can do.\nYou decide what Linux may use in the app, under\nSettings > Permissions.");
        return 0;
    }

    /** A command's words, taken apart: options with their values ("-t 5"), switches ("--json"), and the rest in order. */
    record Words(Map<String, List<String>> options, List<String> rest) {
        /** known: the options that exist. Those with a value end in "=", as in "-t= --json". */
        static Words of(String[] args, String known) {
            List<String> all = List.of(known.split(" ")), rest = new ArrayList<>();
            Map<String, List<String>> o = new LinkedHashMap<>();
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                if (a.equals("--")) { rest.addAll(Arrays.asList(args).subList(i + 1, args.length)); break; }
                if (!a.startsWith("-") || a.length() == 1 || a.matches("-[0-9.]+")) { rest.add(a); continue; }
                int cut = a.startsWith("--") ? a.indexOf('=') : -1;
                String name = cut < 0 ? a : a.substring(0, cut);
                boolean value = all.contains(name + "=");
                if (!value && !all.contains(name)) throw new IllegalArgumentException("There is no option " + name + ". Add --help to see what there is.");
                if (value && cut < 0 && i + 1 == args.length) throw new IllegalArgumentException("Something is missing after " + name + ".");
                o.computeIfAbsent(name, k -> new ArrayList<>()).add(!value ? "" : cut < 0 ? args[++i] : a.substring(cut + 1));
            }
            return new Words(o, rest);
        }

        boolean has(String name) { return options.containsKey(name); }

        String get(String name, String otherwise) { return has(name) ? options.get(name).get(options.get(name).size() - 1) : otherwise; }

        double number(String name, double otherwise) { return has(name) ? Phone.number(get(name, "")) : otherwise; }

        String word(int i) { return i < rest.size() ? rest.get(i) : ""; }
    }

    static double number(String s) {
        try { return Double.parseDouble(s); } catch (NumberFormatException e) { throw new IllegalArgumentException("\"" + s + "\" is not a number."); }
    }

    /** One thread for all callbacks that would otherwise come on the main thread. */
    static synchronized Handler worker() {
        if (worker == null) (worker = new HandlerThread("phone")).start();
        return new Handler(worker.getLooper());
    }

    /** As Call.may, but also content when Android allows just what this one thing needs. enough: any of these sets of permissions will do. */
    static boolean may(Bridge.Call c, String part, String[]... enough) throws IOException, InterruptedException {
        Bridge.Part p = Bridge.PARTS.get(part);
        if (!p.on(c.app)) return c.may(part);   // which says so
        for (String[] e : enough) if (Bridge.has(c.app, e)) return true;
        Bridge.allowed(c.app, "the " + p.name(), p.permissions());
        for (String[] e : enough) if (Bridge.has(c.app, e)) return true;
        c.error("Android does not let the app use the " + p.name() + ". Allow it in the app, under Settings > Permissions.");
        return false;
    }

    /** All of standard input as text, without the line end that echo adds. */
    private static String text(Bridge.Call c) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        InputStream in = c.input();
        for (int n; (n = in.read(b)) > 0; ) all.write(b, 0, n);
        return new String(all.toByteArray(), StandardCharsets.UTF_8).replaceFirst("\r?\n$", "");
    }

    // ---- Messages, vibration, clipboard ----

    /**
     * Makes way for a new message with this name: whoever waits for the buttons of the old one need not wait any longer.
     * Each message comes in a process of its own, so two of them can overtake each other. The desktop's service numbers them (--turn), and a late one is told so by false.
     */
    private static boolean next(String name, long turn) {
        if (turn > 0 && turn < TURNS.getOrDefault(name, 0L)) return false;
        if (turn > 0) TURNS.put(name, turn);
        CountDownLatch l = WAITING.remove(name);
        if (l != null) l.countDown();
        return true;
    }

    private static int notify(Bridge.Call c) throws IOException, InterruptedException {
        Words w = Words.of(c.args, "-t= --title= --id= -b= --button= --wait --silent --close --turn=");
        long turn = (long) w.number("--turn", 0);
        NotificationManager m = c.app.getSystemService(NotificationManager.class);
        String name = w.get("--id", null);
        if (w.has("--close")) {
            if (name == null) return c.fail("Say which message to take away, for example: vm-notify --close --id download");
            synchronized (WAITING) { if (next(name, turn)) m.cancel(name, 9); }
            return 0;
        }
        if (Build.VERSION.SDK_INT >= 33) Bridge.allowed(c.app, "notifications", Manifest.permission.POST_NOTIFICATIONS);
        if (!m.areNotificationsEnabled()) return c.fail("Android does not let the app show messages. Switch on Notifications for Virtual Machine in Android's settings.");
        String text = w.rest().isEmpty() ? text(c) : String.join(" ", w.rest());
        String channel = w.has("--silent") ? "quiet" : "messages";
        m.createNotificationChannel(new NotificationChannel("messages", "Messages from Linux programs", NotificationManager.IMPORTANCE_DEFAULT));
        m.createNotificationChannel(new NotificationChannel("quiet", "Silent messages from Linux programs", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(c.app, 0, new Intent(c.app, MainActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(c.app, channel).setSmallIcon(R.drawable.ic_stat).setContentTitle(w.get("--title", w.get("-t", Ubuntu.title(Ubuntu.root(c.app)))))
                .setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true);
        String tag = name != null ? name : "n" + NUMBER.incrementAndGet();
        List<String> buttons = new ArrayList<>(w.options().getOrDefault("-b", List.of()));
        buttons.addAll(w.options().getOrDefault("--button", List.of()));
        if (buttons.isEmpty() && !w.has("--wait")) { synchronized (WAITING) { if (next(tag, turn)) m.notify(tag, 9, b.build()); } return 0; }

        String action = c.app.getPackageName() + "." + tag + "." + new java.security.SecureRandom().nextLong();   // no other app can guess it
        String[] pressed = {null};
        CountDownLatch done = new CountDownLatch(1);
        BroadcastReceiver r = new BroadcastReceiver() { @Override public void onReceive(Context x, Intent i) { pressed[0] = i.getStringExtra("key"); done.countDown(); } };
        c.app.registerReceiver(r, new IntentFilter(action), null, worker(), Build.VERSION.SDK_INT >= 33 ? Context.RECEIVER_NOT_EXPORTED : 0);
        try {
            for (String one : buttons) {
                int cut = one.indexOf('=');
                b.addAction(new Notification.Action.Builder(null, one.substring(cut + 1), answer(c, action, cut < 0 ? one : one.substring(0, cut))).build());
            }
            b.setContentIntent(answer(c, action, "default")).setDeleteIntent(answer(c, action, null));
            synchronized (WAITING) {
                if (!next(tag, turn)) return 1;
                WAITING.put(tag, done);
                m.notify(tag, 9, b.build());
            }
            c.await(done, 0);
        } finally { c.app.unregisterReceiver(r); synchronized (WAITING) { if (WAITING.remove(tag, done)) m.cancel(tag, 9); } }
        if (pressed[0] == null) return 1;
        c.print(pressed[0]);
        return 0;
    }

    private static PendingIntent answer(Bridge.Call c, String action, String key) {
        return PendingIntent.getBroadcast(c.app, NUMBER.incrementAndGet(), new Intent(action).setPackage(c.app.getPackageName()).putExtra("key", key), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
    }

    private static int vibrate(Bridge.Call c) throws IOException, InterruptedException {
        List<String> w = Words.of(c.args, "").rest();
        Vibrator v = Build.VERSION.SDK_INT >= 31 ? c.app.getSystemService(VibratorManager.class).getDefaultVibrator() : c.app.getSystemService(Vibrator.class);
        if (v == null || !v.hasVibrator()) return c.fail("This phone cannot vibrate.");
        long[] times = new long[Math.max(1, w.size()) + 1];   // it begins with a pause, of no length
        times[1] = 300;
        long sum = 300;
        if (!w.isEmpty()) sum = 0;
        for (int i = 0; i < w.size(); i++) sum += times[i + 1] = Math.max(0, (long) number(w.get(i)));
        if (sum > 60_000) return c.fail("That is longer than a minute. The times are in milliseconds: 1000 is one second.");
        if (sum == 0) return 0;
        VibrationEffect e = VibrationEffect.createWaveform(times, -1);
        // As an alarm, because Android ignores other kinds while the app is in the background.
        if (Build.VERSION.SDK_INT >= 33) v.vibrate(e, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM));
        else v.vibrate(e, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build());
        try { c.await(new CountDownLatch(1), sum); } catch (IOException x) { v.cancel(); throw x; }
        return 0;
    }

    private static int clipboard(Bridge.Call c) throws IOException {
        ClipboardManager m = c.app.getSystemService(ClipboardManager.class);
        switch (c.arg(0, "")) {
            case "set" -> {
                String text = c.args.length > 1 ? String.join(" ", Arrays.asList(c.args).subList(1, c.args.length)) : text(c);
                if (text.length() > 250_000) return c.fail("That is too long for Android's clipboard. Share it as a file instead, with vm-share.");
                m.setPrimaryClip(ClipData.newPlainText("Linux", text));
                return 0;
            }
            case "get" -> {
                if (VmService.front == null) return c.fail("Android only shows the clipboard to the app in front. Open the app and try again.");
                ClipData d = m.getPrimaryClip();
                CharSequence t = d == null || d.getItemCount() == 0 ? null : d.getItemAt(0).coerceToText(c.app);
                if (t == null || t.length() == 0) return c.fail("The clipboard is empty.");
                byte[] b = t.toString().getBytes(StandardCharsets.UTF_8);
                c.write(b, 0, b.length);
                return 0;
            }
            default -> { return c.fail("Say get or set: vm-clipboard get, or vm-clipboard set \"some text\""); }
        }
    }

    // ---- Handing links and files to other apps ----

    /** vm-open */
    static int view(Bridge.Call c) throws IOException {
        String what = String.join(" ", c.args);
        if (what.isEmpty() || List.of("help", "-h", "--help").contains(what)) {
            c.print("vm-open LINK|FILE\n  Opens a web address in the phone's browser, or a file in the phone's app for it.");
            return what.isEmpty() ? 1 : 0;
        }
        Intent i = new Intent(Intent.ACTION_VIEW);
        String name = what;
        boolean text = false;
        if (what.matches("(?i)[a-z][a-z0-9+.-]*:.*") && !what.startsWith("file:")) i.setData(Uri.parse(what).normalizeScheme());
        else {
            if (what.startsWith("file:")) what = Uri.parse(what).getPath();
            boolean site = !what.contains(" ") && what.matches("(?i)(www\\.)?[a-z0-9-]+(\\.[a-z0-9-]+)*\\.(com|org|net|io|dev|in|de|uk|edu|gov|info)(/.*)?") && !new File(Ubuntu.root(c.app), what).exists();
            if (site) i.setData(Uri.parse("https://" + what));
            else {
                SharedFile.Ready f = SharedFile.of(c, what);
                if (f == null) return 1;
                i.setDataAndType(f.uri(), f.type()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION).setClipData(ClipData.newRawUri(f.name(), f.uri()));
                name = f.name();
                text = f.text();
            }
        }
        if (start(c, i, "Open " + name)) return 0;
        // A script or a settings file has a type that hardly any app knows, but every text viewer can show it.
        if (text && !"text/plain".equals(i.getType()) && start(c, i.setDataAndType(i.getData(), "text/plain"), "Open " + name)) return 0;
        return c.fail(i.getType() == null ? "No app on this phone can open that link." : "No app on this phone can open that kind of file (" + i.getType() + ").");
    }

    private static int share(Bridge.Call c) throws IOException {
        Words w = Words.of(c.args, "--text");
        Intent i = new Intent(Intent.ACTION_SEND);
        if (w.has("--text") || w.rest().isEmpty()) {
            String text = w.rest().isEmpty() ? text(c) : String.join(" ", w.rest());
            if (text.isEmpty()) return c.fail("There is nothing to share. Name a file, or write: vm-share --text \"some text\"");
            i.setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
        } else {
            ArrayList<Uri> all = new ArrayList<>();
            String type = null;
            for (String n : w.rest()) {
                SharedFile.Ready f = SharedFile.of(c, n);
                if (f == null) return 1;
                all.add(f.uri());
                type = type == null || type.equals(f.type()) ? f.type() : type.split("/")[0].equals(f.type().split("/")[0]) ? type.split("/")[0] + "/*" : "*/*";
            }
            ClipData d = ClipData.newRawUri("", all.get(0));
            for (Uri u : all.subList(1, all.size())) d.addItem(new ClipData.Item(u));
            i.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).setClipData(d);
            if (all.size() == 1) i.putExtra(Intent.EXTRA_STREAM, all.get(0));
            else i.setAction(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, all);
        }
        return start(c, Intent.createChooser(i, null), "Share from Linux") ? 0 : 1;
    }

    /** Opens another app. Android only lets the app in front do that; otherwise a message waits for a tap. */
    private static boolean start(Bridge.Call c, Intent i, String title) throws IOException {
        Activity a = VmService.front;
        if (a != null) try { a.startActivity(i); return true; } catch (ActivityNotFoundException e) { return false; }
        VmService.channel(c.app);
        NotificationManager m = c.app.getSystemService(NotificationManager.class);
        m.createNotificationChannel(new NotificationChannel("messages", "Messages from Linux programs", NotificationManager.IMPORTANCE_DEFAULT));
        m.notify("open", 9, new Notification.Builder(c.app, "messages").setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText("Tap to continue")
                .setContentIntent(PendingIntent.getActivity(c.app, NUMBER.incrementAndGet(), i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)).setAutoCancel(true).build());
        c.error("The app is not in front, so Android waits for you: tap the message \"" + title + "\".");
        return true;
    }

    // ---- NFC and infrared ----

    private static int nfc(Bridge.Call c) throws IOException, InterruptedException, JSONException {
        Words w = Words.of(c.args, "-t= --json");
        NfcAdapter n = NfcAdapter.getDefaultAdapter(c.app);
        if (n == null) return c.fail("This phone has no NFC.");
        if (!w.word(0).equals("read")) return c.fail("Say read: vm-nfc read");
        if (!n.isEnabled()) return c.fail("NFC is switched off. Switch it on in Android's settings, then try again.");
        Activity a = VmService.front;
        if (a == null) return c.fail("Android only reads tags while the app is in front. Open the app and try again.");
        Tag[] found = {null};
        CountDownLatch done = new CountDownLatch(1);
        c.error("Hold the tag against the back of the phone.");
        int kinds = NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B | NfcAdapter.FLAG_READER_NFC_F | NfcAdapter.FLAG_READER_NFC_V | NfcAdapter.FLAG_READER_NFC_BARCODE;
        a.runOnUiThread(() -> { if (!a.isDestroyed()) n.enableReaderMode(a, t -> { found[0] = t; done.countDown(); }, kinds, null); });
        try {
            if (!c.await(done, (long) (w.number("-t", 60) * 1000))) return c.fail("No tag was found.");
            return tag(c, found[0], w.has("--json"));
        } finally { a.runOnUiThread(() -> { if (!a.isDestroyed()) n.disableReaderMode(a); }); }
    }

    private static int tag(Bridge.Call c, Tag t, boolean json) throws IOException, JSONException {
        String id = hex(t.getId(), ":");
        List<String> kinds = new ArrayList<>(), texts = new ArrayList<>();
        for (String k : t.getTechList()) kinds.add(k.substring(k.lastIndexOf('.') + 1));
        Ndef d = Ndef.get(t);
        String size = null;
        if (d != null) {
            size = d.getMaxSize() + " bytes" + (d.isWritable() ? "" : ", read only");
            NdefMessage m = d.getCachedNdefMessage();
            if (m != null) for (NdefRecord r : m.getRecords()) texts.add(written(r));
        }
        if (json) { c.print(new JSONObject().put("id", id).put("technologies", new JSONArray(kinds)).put("size", size).put("records", new JSONArray(texts)).toString()); return 0; }
        c.print("Number:   " + id);
        c.print("Kind:     " + String.join(", ", kinds));
        if (size != null) c.print("Space:    " + size);
        if (d == null) c.print("It holds no readable text or link.");
        else if (texts.isEmpty()) c.print("Nothing is written on it.");
        for (String s : texts) c.print("Content:  " + s);
        return 0;
    }

    /** What a person would read on the tag: its link or its text. */
    private static String written(NdefRecord r) {
        Uri u = r.toUri();
        if (u != null) return u.toString();
        byte[] p = r.getPayload();
        if (r.getTnf() == NdefRecord.TNF_WELL_KNOWN && Arrays.equals(r.getType(), NdefRecord.RTD_TEXT) && p.length > 0) {
            int skip = 1 + (p[0] & 0x3F);   // the language comes first
            if (skip <= p.length) return new String(p, skip, p.length - skip, (p[0] & 0x80) == 0 ? StandardCharsets.UTF_8 : StandardCharsets.UTF_16);
        }
        String mime = r.toMimeType();
        return (mime == null ? "" : mime + ": ") + (mime != null && mime.startsWith("text/") ? new String(p, StandardCharsets.UTF_8) : hex(p, " "));
    }

    static String hex(byte[] b, String between) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(s.length() == 0 ? "" : between).append(String.format("%02X", x));
        return s.toString();
    }

    private static int infrared(Bridge.Call c) throws IOException {
        ConsumerIrManager m = c.app.getSystemService(ConsumerIrManager.class);
        if (m == null || !m.hasIrEmitter()) return c.fail("This phone has no infrared transmitter.");
        List<String> w = Words.of(c.args, "").rest();
        if (w.isEmpty()) {
            for (ConsumerIrManager.CarrierFrequencyRange r : m.getCarrierFrequencies()) c.print("Ready to send at " + r.getMinFrequency() + " to " + r.getMaxFrequency() + " Hz. Remote controls mostly use 38000.");
            return 0;
        }
        int[] times;
        int frequency;
        if (w.get(0).equals("0000")) {
            // Pronto: the length of one wave, then how many pairs of pulses there are, then the pairs, counted in waves.
            int[] v = w.stream().mapToInt(s -> Integer.parseInt(s, 16)).toArray();
            if (v.length < 6 || v[1] == 0) return c.fail("That is not a complete Pronto code.");
            double wave = v[1] * 0.241246;
            frequency = (int) Math.round(1_000_000 / wave);
            times = Arrays.stream(v, 4, v.length).map(n -> (int) Math.round(n * wave)).toArray();
        } else {
            int[] v = w.stream().mapToInt(s -> (int) number(s)).toArray();
            frequency = v[0];
            times = Arrays.copyOfRange(v, 1, v.length);
        }
        if (times.length == 0) return c.fail("The pulses are missing. Write the frequency and then the times, on and off, in microseconds.");
        if (Arrays.stream(times).asLongStream().sum() > 2_000_000) return c.fail("Android sends at most two seconds at once.");
        m.transmit(frequency, times);
        return 0;
    }

    // ---- The phone on one page ----

    private static int info(Bridge.Call c) throws IOException, JSONException {
        Map<String, String> all = facts(c.app);
        if (Words.of(c.args, "--json").has("--json")) {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : all.entrySet()) o.put(e.getKey().toLowerCase(Locale.ROOT).replace(' ', '_'), e.getValue().replaceAll(",?\n", ", "));
            c.print(o.toString());
        } else for (Map.Entry<String, String> e : all.entrySet()) c.print(String.format("%-12s%s", e.getKey(), e.getValue().replace("\n", "\n            ")));
        return 0;
    }

    private static Map<String, String> facts(Context c) throws IOException {
        Map<String, String> m = new LinkedHashMap<>();
        PackageManager p = c.getPackageManager();
        String maker = Build.MANUFACTURER, model = Build.MODEL;
        m.put("Phone", model.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT)) ? model : Character.toUpperCase(maker.charAt(0)) + maker.substring(1) + " " + model);
        m.put("Android", Build.VERSION.RELEASE + ", security update of " + Build.VERSION.SECURITY_PATCH);
        m.put("Kernel", "Linux " + System.getProperty("os.version"));
        m.put("Processor", processor());
        String[] gl = graphics();
        FeatureInfo vulkan = Arrays.stream(p.getSystemAvailableFeatures()).filter(f -> PackageManager.FEATURE_VULKAN_HARDWARE_VERSION.equals(f.name)).findFirst().orElse(null);
        m.put("Graphics", gl[0] + "\n" + gl[1] + (vulkan == null ? "" : ", Vulkan " + (vulkan.version >> 22) + "." + (vulkan.version >> 12 & 0x3FF)));
        Display d = c.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        DisplayMetrics x = c.getResources().getDisplayMetrics();
        Display.Mode now = d.getMode();
        int w = Math.min(now.getPhysicalWidth(), now.getPhysicalHeight()), h = Math.max(now.getPhysicalWidth(), now.getPhysicalHeight());
        float fastest = 0;
        for (Display.Mode o : d.getSupportedModes()) fastest = Math.max(fastest, o.getRefreshRate());
        m.put("Screen", String.format(Locale.US, "%d x %d, %.1f inch, %d Hz%s", w, h, Math.hypot(w / x.xdpi, h / x.ydpi), Math.round(fastest), d.isHdr() ? ", HDR" : ""));
        ActivityManager.MemoryInfo r = new ActivityManager.MemoryInfo();
        c.getSystemService(ActivityManager.class).getMemoryInfo(r);
        m.put("Memory", String.format(Locale.US, "%.1f GB, %.1f GB free", r.totalMem / 1e9, r.availMem / 1e9));
        StorageStatsManager s = c.getSystemService(StorageStatsManager.class);
        m.put("Storage", s.getTotalBytes(StorageManager.UUID_DEFAULT) / 1_000_000_000 + " GB, " + s.getFreeBytes(StorageManager.UUID_DEFAULT) / 1_000_000_000 + " GB free");
        List<String> parts = new ArrayList<>();
        try { int n = c.getSystemService(CameraManager.class).getCameraIdList().length; if (n > 0) parts.add(n + (n == 1 ? " camera" : " cameras")); } catch (CameraAccessException e) { /* the camera service is starting */ }
        parts.add(c.getSystemService(SensorManager.class).getSensorList(android.hardware.Sensor.TYPE_ALL).size() + " sensors");
        String[][] known = {{PackageManager.FEATURE_BLUETOOTH, "Bluetooth"}, {PackageManager.FEATURE_NFC, "NFC"}, {PackageManager.FEATURE_CONSUMER_IR, "infrared"}, {PackageManager.FEATURE_LOCATION_GPS, "GPS"},
                {PackageManager.FEATURE_USB_HOST, "USB devices"}, {PackageManager.FEATURE_FINGERPRINT, "fingerprint reader"}, {PackageManager.FEATURE_TELEPHONY, "mobile network"}};
        for (String[] f : known) if (p.hasSystemFeature(f[0])) parts.add(f[1]);
        StringBuilder has = new StringBuilder();
        int line = 0;
        for (String one : parts) {   // lines that fit a phone held upright
            if (line > 0 && line + one.length() > 34) { has.append(",\n"); line = 0; } else if (line > 0) { has.append(", "); line += 2; }
            has.append(one);
            line += one.length();
        }
        m.put("Has", has.toString());
        Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) m.put("Battery", 100 * b.getIntExtra("level", 0) / Math.max(1, b.getIntExtra("scale", 100)) + "%, " + b.getIntExtra("temperature", 0) / 10f + " C");
        Machine v = Machine.of(c, Ubuntu.root(c));
        m.put("Machine", Ubuntu.name(Ubuntu.root(c)) + "\n" + v.summary());
        m.put("Rooted", Ubuntu.findSu() == null ? "no" : "yes");
        return m;
    }

    /** The chip's name, and its groups of cores from fast to slow. */
    private static String processor() throws IOException {
        String info = new String(Files.readAllBytes(new File("/proc/cpuinfo").toPath()), StandardCharsets.UTF_8), name = "";
        if (Build.VERSION.SDK_INT >= 31 && !Build.UNKNOWN.equals(Build.SOC_MODEL)) name = Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL;
        Map<Integer, String> kinds = new TreeMap<>();
        int core = 0;
        for (String line : info.split("\n")) {
            String v = line.substring(line.indexOf(':') + 1).trim();
            if (line.startsWith("processor") && v.matches("\\d+")) core = Integer.parseInt(v);
            else if (line.startsWith("model name")) kinds.put(core, v.replaceAll("\\(.*?\\)|CPU|@.*", "").replaceAll("\\s+", " ").trim());
            else if (line.startsWith("CPU part")) kinds.put(core, arm(v));
            else if (line.startsWith("Hardware") && name.isEmpty()) name = v;
        }
        Map<String, Integer> groups = new TreeMap<>(Collections.reverseOrder());
        for (int i = 0; i < Machine.deviceCores(); i++) {
            long khz = 0;
            try { khz = Long.parseLong(new String(Files.readAllBytes(new File("/sys/devices/system/cpu/cpu" + i + "/cpufreq/cpuinfo_max_freq").toPath()), StandardCharsets.US_ASCII).trim()); } catch (IOException | NumberFormatException e) { /* not told */ }
            groups.merge((khz < 100_000 ? "" : String.format(Locale.US, "%.1f GHz ", khz / 1e6)) + kinds.getOrDefault(i, ""), 1, Integer::sum);
        }
        StringBuilder s = new StringBuilder(name);
        groups.forEach((k, n) -> s.append(s.length() == 0 ? "" : "\n").append(n).append(" x ").append(k.isEmpty() ? "core" : k.trim()));
        return s.toString();
    }

    private static String arm(String part) {
        return switch (part) {
            case "0xd03" -> "Cortex-A53"; case "0xd04" -> "Cortex-A35"; case "0xd05" -> "Cortex-A55"; case "0xd07" -> "Cortex-A57"; case "0xd08" -> "Cortex-A72"; case "0xd09" -> "Cortex-A73"; case "0xd0a" -> "Cortex-A75";
            case "0xd0b" -> "Cortex-A76"; case "0xd0d" -> "Cortex-A77"; case "0xd41" -> "Cortex-A78"; case "0xd44" -> "Cortex-X1"; case "0xd46" -> "Cortex-A510"; case "0xd47" -> "Cortex-A710"; case "0xd48" -> "Cortex-X2";
            case "0xd4d" -> "Cortex-A715"; case "0xd4e" -> "Cortex-X3"; case "0xd80" -> "Cortex-A520"; case "0xd81" -> "Cortex-A720"; case "0xd82" -> "Cortex-X4"; default -> "";
        };
    }

    /** The graphics chip and its OpenGL version, which only a drawing surface can tell. */
    private static String[] graphics() {
        EGLDisplay d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        if (!EGL14.eglInitialize(d, v, 0, v, 1)) return new String[]{"unknown", ""};
        EGLContext x = EGL14.EGL_NO_CONTEXT;
        EGLSurface s = EGL14.EGL_NO_SURFACE;
        try {
            EGLConfig[] k = new EGLConfig[1];
            EGL14.eglChooseConfig(d, new int[]{EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE}, 0, k, 0, 1, v, 0);
            x = EGL14.eglCreateContext(d, k[0], EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            s = EGL14.eglCreatePbufferSurface(d, k[0], new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
            if (!EGL14.eglMakeCurrent(d, s, s, x)) return new String[]{"unknown", ""};
            String version = GLES20.glGetString(GLES20.GL_VERSION);
            return new String[]{GLES20.glGetString(GLES20.GL_RENDERER), version == null ? "" : version.replaceFirst("^(OpenGL ES [0-9.]+).*", "$1")};
        } finally {
            EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (s != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(d, s);
            if (x != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(d, x);
            EGL14.eglReleaseThread();
        }
    }
}
