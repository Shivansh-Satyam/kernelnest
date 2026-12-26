package dev.pocketvm.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.location.LocationManager;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.ParcelUuid;
import android.os.Parcelable;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.SparseArray;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * vm-bluetooth and /dev/rfcommN. Android keeps the Bluetooth chip to itself, so there is no hci0 in a machine. What Android offers to apps is here:
 * finding devices, pairing, serial connections (RFCOMM), and reading, writing and listening to low-energy devices (GATT).
 */
@SuppressLint("MissingPermission")   // Phone.may asks for them
final class Bluetooth {
    static final String USAGE = """
            Finding
              list [--all]            devices paired with this phone
                                      (--all: also those just seen)
              scan [-t SECONDS]       devices nearby (12 seconds;
                [--le|--classic]      0 goes on until Ctrl+C)
              info DEVICE             what a device offers
              pair DEVICE, unpair DEVICE
              visible [SECONDS]       lets others find this phone
              state, on, off
            Serial connections
              connect DEVICE [--uuid U] [--channel N]
                                      what you type goes to the device
                -t SECONDS            ends it that long after the input
                --cr                  sends CR at the end of a line
              listen [--uuid U]       waits until a device connects
              bind DEVICE [N]         makes it /dev/rfcommN for screen,
                                      pyserial and others
              release N
              --insecure              without pairing, for all of these
            Low-energy devices (LE)
              read DEVICE CHARACTERISTIC
              write DEVICE CHARACTERISTIC HEX
                --text                the value is text, not hex
              notify DEVICE CHARACTERISTIC [-n COUNT] [-t SECONDS]
              advertise [--uuid U] [--data COMPANY:HEX] [-t SECONDS]
            DEVICE is an address or a name. Example:
              vm-bluetooth read "Mi Band" 2a19
            list, scan, info, read and notify know --json.""";

    private static final UUID SERIAL = uuid("1101"), SETTINGS = uuid("2902");
    private static final String WAITS = "Android still waits for an answer to its question whether to pair. Look at Android's messages, answer, and try again.";
    /** What was seen in a scan. Android knows from these how to reach a low-energy device, which an address alone does not tell. */
    private static final Map<String, BluetoothDevice> SEEN = new ConcurrentHashMap<>();
    private static int searching;

    private Bluetooth() {}

    static int run(Bridge.Call c) throws Exception {
        Phone.Words w = Phone.Words.of(c.args, "-t= -n= --json --tsv --all --le --classic --uuid= --channel= --insecure --data= --text --cr --raw --no-response");
        String what = w.word(0);
        if (what.isEmpty()) { c.print("vm-bluetooth ...\n" + USAGE); return 1; }
        String[] talk = Build.VERSION.SDK_INT < 31 ? new String[0] : new String[]{Manifest.permission.BLUETOOTH_CONNECT};
        String[] need = switch (what) {
            case "scan" -> Build.VERSION.SDK_INT < 31 ? new String[]{Manifest.permission.ACCESS_FINE_LOCATION} : new String[]{Manifest.permission.BLUETOOTH_SCAN, talk[0], Manifest.permission.ACCESS_FINE_LOCATION};
            case "advertise", "visible" -> Build.VERSION.SDK_INT < 31 ? talk : new String[]{Manifest.permission.BLUETOOTH_ADVERTISE, talk[0]};
            case "list", "info", "pair", "unpair", "connect", "listen", "bind", "release", "read", "write", "notify", "state", "on", "off" -> talk;
            default -> null;
        };
        if (need == null) return c.fail("vm-bluetooth does not know " + what + ". Add --help to see what it can do.");
        if (!Phone.may(c, "bluetooth", new String[][]{need})) return 1;
        BluetoothManager m = c.app.getSystemService(BluetoothManager.class);
        BluetoothAdapter a = m == null ? null : m.getAdapter();
        if (a == null) return c.fail("This phone has no Bluetooth.");
        if (what.equals("on") || what.equals("off")) return power(c, a, what.equals("on"));
        if (what.equals("state")) return state(c, a, w.has("--tsv"));
        if (what.equals("release")) return release(c, w.word(1));
        if (what.equals("bind") && w.rest().size() < 2) return bindings(c);
        if (!a.isEnabled()) return c.fail("Bluetooth is switched off. Switch it on in Android's settings, or with: vm-bluetooth on");
        if (List.of("info", "pair", "unpair", "connect", "bind", "read", "write", "notify").contains(what) && w.word(1).isEmpty()) return c.fail("Which device? Write its address or name after " + what + ". vm-bluetooth scan and vm-bluetooth list show them.");
        int kind = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE | (what.equals("scan") ? ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION : 0);
        // Android tells a waiting connection nothing when somebody switches Bluetooth off.
        BroadcastReceiver off = new BroadcastReceiver() { @Override public void onReceive(Context x, Intent i) { if (!a.isEnabled()) c.stop("Bluetooth was switched off."); } };
        c.app.registerReceiver(off, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), null, Phone.worker());
        VmService.use(kind, true);
        try {
            return switch (what) {
                case "list" -> list(c, a, w.has("--all"), w.has("--json"), w.has("--tsv"));
                case "scan" -> scan(c, a, w);
                case "info" -> info(c, a, device(c, a, w.word(1)), w);
                case "pair" -> pair(c, device(c, a, w.word(1)));
                case "unpair" -> unpair(c, device(c, a, w.word(1)));
                case "connect" -> connect(c, a, w);
                case "listen" -> listen(c, a, w);
                case "bind" -> bind(c, a, w);
                case "visible" -> visible(c, a, w);
                case "advertise" -> advertise(c, a, w);
                default -> value(c, a, what, w);
            };
        } finally { VmService.use(kind, false); c.app.unregisterReceiver(off); }
    }

    // ---- Which device ----

    /** Finds a device by its address, or by the name of one that is paired or was seen. Never null. */
    private static BluetoothDevice device(Bridge.Call c, BluetoothAdapter a, String what) {
        String address = what.toUpperCase(Locale.ROOT).replace('-', ':');
        if (BluetoothAdapter.checkBluetoothAddress(address)) { BluetoothDevice d = SEEN.get(address); return d != null ? d : a.getRemoteDevice(address); }
        List<BluetoothDevice> all = new ArrayList<>(a.getBondedDevices());
        all.addAll(SEEN.values());
        for (boolean whole : new boolean[]{true, false}) for (BluetoothDevice d : all) {
            String n = name(d).toLowerCase(Locale.ROOT);
            if (whole ? n.equals(what.toLowerCase(Locale.ROOT)) : n.contains(what.toLowerCase(Locale.ROOT))) return d;
        }
        throw new IllegalArgumentException("No device named \"" + what + "\" is paired or was seen. Search with vm-bluetooth scan, or write its address.");
    }

    private static String name(BluetoothDevice d) { String n = d.getName(); return n == null ? "" : n.replaceAll("\\p{Cntrl}", " ").trim(); }

    private static String type(BluetoothDevice d) { return switch (d.getType()) { case BluetoothDevice.DEVICE_TYPE_LE -> "LE"; case BluetoothDevice.DEVICE_TYPE_DUAL -> "classic and LE"; case BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"; default -> "unknown"; }; }

    /** Whether something is connected to it now, whoever opened the connection. Android has the answer but no public way to ask for all profiles at once. */
    private static boolean connected(BluetoothDevice d) {
        try { return Boolean.TRUE.equals(BluetoothDevice.class.getMethod("isConnected").invoke(d)); } catch (ReflectiveOperationException | RuntimeException e) { return false; }
    }

    private static int list(Bridge.Call c, BluetoothAdapter a, boolean seen, boolean json, boolean tsv) throws IOException, JSONException {
        Map<String, BluetoothDevice> all = new LinkedHashMap<>();
        for (BluetoothDevice d : a.getBondedDevices()) all.put(d.getAddress(), d);
        if (seen) SEEN.forEach(all::putIfAbsent);
        for (BluetoothDevice d : all.values()) {
            String kind = kind(d.getBluetoothClass());
            boolean paired = d.getBondState() == BluetoothDevice.BOND_BONDED;
            if (json) c.print(new JSONObject().put("address", d.getAddress()).put("name", name(d)).put("kind", kind).put("type", type(d)).put("paired", paired).put("connected", connected(d)).toString());
            else if (tsv) c.print(d.getAddress() + "\t" + type(d) + "\t" + (connected(d) ? "connected" : paired ? "paired" : "") + "\t" + name(d));
            else c.print(d.getAddress() + "  " + (name(d).isEmpty() ? "(no name)" : name(d)) + "\n    " + join(kind, type(d), paired ? "" : "not paired", connected(d) ? "connected" : ""));
        }
        if (all.isEmpty() && !json && !tsv) c.print("This phone is not paired with anything yet. vm-bluetooth scan finds what is nearby.");
        return 0;
    }

    private static int state(Bridge.Call c, BluetoothAdapter a, boolean tsv) throws IOException {
        // Whether others can find the phone is only told to apps that may search.
        boolean visible = a.isEnabled() && (Build.VERSION.SDK_INT < 31 || Bridge.has(c.app, Manifest.permission.BLUETOOTH_SCAN)) && a.getScanMode() == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE;
        if (tsv) c.print((a.isEnabled() ? "on" : "off") + "\t" + a.getName() + "\t" + (visible ? "visible" : ""));
        else c.print("Bluetooth is " + (a.isEnabled() ? "on" : "off") + ". This phone is called \"" + a.getName() + "\"" + (visible ? ", and others can find it now." : "."));
        return 0;
    }

    private static String join(String... parts) {
        StringBuilder s = new StringBuilder();
        for (String p : parts) if (p != null && !p.isEmpty()) s.append(s.length() == 0 ? "" : ", ").append(p);
        return s.toString();
    }

    // ---- Scanning ----

    private static int scan(Bridge.Call c, BluetoothAdapter a, Phone.Words w) throws IOException, InterruptedException {
        if (!Gps.on(c, c.app.getSystemService(LocationManager.class))) return 1;
        boolean json = w.has("--json"), tsv = w.has("--tsv"), le = !w.has("--classic"), classic = !w.has("--le");
        long time = (long) (w.number("-t", 12) * 1000);
        Map<String, String> known = new ConcurrentHashMap<>();   // address and how it was found, to the name
        CountDownLatch done = new CountDownLatch(1);
        String[] trouble = {null};
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) {

                if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(i.getAction())) { if (done.getCount() > 0 && classic) a.startDiscovery(); return; }   // it ends by itself after 12 seconds
                BluetoothDevice d = extra(i, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
                if (d == null || d.getType() == BluetoothDevice.DEVICE_TYPE_LE) return;   // Android's search for classic devices also hears the others, but tells less about them
                String n = i.getStringExtra(BluetoothDevice.EXTRA_NAME);
                BluetoothClass k = extra(i, BluetoothDevice.EXTRA_CLASS, BluetoothClass.class);
                boolean first = BluetoothDevice.ACTION_FOUND.equals(i.getAction());
                if (first || known.containsKey("c" + d.getAddress())) found(d, n == null ? name(d) : n, "classic", first ? i.getShortExtra(BluetoothDevice.EXTRA_RSSI, (short) 0) : 0, k, null, true);
            }

            private <T extends Parcelable> T extra(Intent i, String key, Class<T> type) { return Build.VERSION.SDK_INT >= 33 ? i.getParcelableExtra(key, type) : type.cast(i.getParcelableExtra(key)); }

            /** Tells about each device once, and once more when its name becomes known. */
            void found(BluetoothDevice d, String name, String how, int signal, BluetoothClass k, ScanRecord s, boolean connectable) {
                SEEN.merge(d.getAddress(), d, (old, now) -> how.equals("LE") ? now : old);
                String before = known.put(how.charAt(0) + d.getAddress(), name);
                if (before != null && (!before.isEmpty() || name.isEmpty())) { known.put(how.charAt(0) + d.getAddress(), before); return; }
                try { tell(c, d, name, how, signal, k, s, connectable, json, tsv); } catch (IOException | JSONException e) { done.countDown(); }
            }
        };
        ScanCallback k = new ScanCallback() {
            @Override public void onScanResult(int why, ScanResult s) {
                String n = s.getScanRecord() == null ? null : s.getScanRecord().getDeviceName();
                BluetoothDevice d = s.getDevice();
                SEEN.put(d.getAddress(), d);
                String clean = n == null || n.isEmpty() ? name(d) : n.replaceAll("\\p{Cntrl}", " ").trim(), before = known.get("L" + d.getAddress());
                if (before != null && (!before.isEmpty() || clean.isEmpty())) return;
                known.put("L" + d.getAddress(), clean);
                try { tell(c, d, clean, "LE", s.getRssi(), null, s.getScanRecord(), s.isConnectable(), json, tsv); } catch (IOException | JSONException e) { done.countDown(); }
            }
            @Override public void onScanFailed(int code) {
                trouble[0] = code == SCAN_FAILED_SCANNING_TOO_FREQUENTLY ? "Android allows five searches in half a minute. Wait a little and try again." : "Android could not start the search (error " + code + "). Switch Bluetooth off and on again if this stays.";
                done.countDown();
            }
        };
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_FOUND);
        for (String s : new String[]{BluetoothDevice.ACTION_NAME_CHANGED, BluetoothAdapter.ACTION_DISCOVERY_FINISHED}) f.addAction(s);
        c.app.registerReceiver(r, f, null, Phone.worker());
        BluetoothLeScanner s = le ? a.getBluetoothLeScanner() : null;
        try {
            if (!json && !tsv) c.error(time > 0 ? "Searching for " + time / 1000 + " seconds. Ctrl+C ends it." : "Searching until you press Ctrl+C.");
            if (s != null) s.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setLegacy(false).build(), k);
            if (classic) synchronized (SEEN) { searching++; if (!a.isDiscovering() && !a.startDiscovery() && !le) return c.fail("Android could not start the search. Switch Bluetooth off and on again if this stays."); }
            c.await(done, time);
        } finally {
            done.countDown();
            if (classic) synchronized (SEEN) { if (--searching == 0 && a.isEnabled()) a.cancelDiscovery(); }
            if (s != null && a.isEnabled()) s.stopScan(k);
            c.app.unregisterReceiver(r);
        }
        if (trouble[0] != null) return c.fail(trouble[0]);
        if (!json && !tsv) c.error(known.isEmpty() ? "Nothing was found." + (VmService.front == null ? " Android may hide devices from an app in the background: open the app and try again." : " Devices have to be switched on, and many only answer while they are set to pair.") : count(known));
        return 0;
    }

    /** A device that was found in both ways counts once. */
    private static String count(Map<String, String> known) { long n = known.keySet().stream().map(k -> k.substring(1)).distinct().count(); return n + (n == 1 ? " device" : " devices"); }

    private static void tell(Bridge.Call c, BluetoothDevice d, String name, String how, int signal, BluetoothClass k, ScanRecord s, boolean connectable, boolean json, boolean tsv) throws IOException, JSONException {
        String kind = how.equals("LE") ? s == null ? "" : appearance(s) : kind(k), maker = "";
        List<String> offers = new ArrayList<>();
        JSONArray services = new JSONArray();
        JSONObject data = new JSONObject();
        if (s != null) {
            SparseArray<byte[]> made = s.getManufacturerSpecificData();
            for (int i = 0; made != null && i < made.size(); i++) {
                if (maker.isEmpty()) maker = COMPANIES.getOrDefault(made.keyAt(i), "");
                data.put(String.format("%04x", made.keyAt(i)), Phone.hex(made.valueAt(i), ""));
            }
            Set<ParcelUuid> all = new LinkedHashSet<>();
            if (s.getServiceUuids() != null) all.addAll(s.getServiceUuids());
            if (s.getServiceData() != null) all.addAll(s.getServiceData().keySet());
            for (ParcelUuid u : all) {
                String n = known(u.getUuid());
                services.put(new JSONObject().put("uuid", brief(u.getUuid())).put("name", n));
                offers.add(n.isEmpty() ? brief(u.getUuid()) : n);
            }
        }
        String all = String.join(", ", offers);
        if (json) {
            JSONObject o = new JSONObject().put("address", d.getAddress()).put("name", name).put("type", how).put("rssi", signal).put("kind", kind);
            if (k != null) o.put("class", String.format("0x%06x", number(k)));
            if (s != null) o.put("maker", maker).put("services", services).put("manufacturer_data", data).put("connectable", connectable);
            if (s != null && s.getTxPowerLevel() != Integer.MIN_VALUE) o.put("tx_power", s.getTxPowerLevel());
            c.print(o.toString());
        } else if (tsv) c.print(d.getAddress() + "\t" + how + "\t" + signal + "\t" + name + "\t" + kind + "\t" + maker + "\t" + all + "\t" + (k == null ? "" : String.format("0x%06x", number(k))));
        else c.print(d.getAddress() + (signal == 0 ? "        " : String.format("  %4d dBm", signal)) + "  " + (name.isEmpty() ? "(no name)" : name) + "\n    " + join(how, kind, maker, all));
    }

    // ---- Details of one device ----

    private static int info(Bridge.Call c, BluetoothAdapter a, BluetoothDevice d, Phone.Words w) throws Exception {
        boolean json = w.has("--json"), only = d.getType() == BluetoothDevice.DEVICE_TYPE_LE, le = w.has("--le") || !w.has("--classic") && (only || d.getType() == BluetoothDevice.DEVICE_TYPE_DUAL);
        JSONObject o = new JSONObject().put("address", d.getAddress()).put("name", name(d)).put("kind", kind(d.getBluetoothClass())).put("type", type(d)).put("paired", d.getBondState() == BluetoothDevice.BOND_BONDED);
        if (!json) {
            c.print("Name:      " + (name(d).isEmpty() ? "(unknown)" : name(d)) + "\nAddress:   " + d.getAddress());
            if (!kind(d.getBluetoothClass()).isEmpty()) c.print("Kind:      " + kind(d.getBluetoothClass()));
            c.print("Type:      " + type(d) + "\nPaired:    " + (d.getBondState() == BluetoothDevice.BOND_BONDED ? "yes" : "no") + "\nConnected: " + (connected(d) ? "yes" : "no"));
        }
        boolean any = false;
        if (!only && !w.has("--le")) {
            JSONArray all = new JSONArray();
            for (UUID u : services(c, a, d)) {
                any = true;
                if (json) all.put(new JSONObject().put("uuid", u.toString()).put("name", known(u)));
                else c.print((all.length() == 0 ? "Services:\n" : "") + "  " + String.format("%-6s", brief(u)) + known(u));
                if (!json) all.put(brief(u));
            }
            o.put("services", all);
            if (!any && !w.has("--classic")) le = true;   // an address that was never seen: it may be a low-energy one
        }
        if (le) try (Le g = Le.open(c, a, d)) {
            if (g == null) return any ? 0 : 1;
            JSONArray all = new JSONArray();
            if (!json) c.print("Services (LE):");
            for (BluetoothGattService s : g.gatt.getServices()) {
                JSONArray chars = new JSONArray();
                if (!json) c.print("  " + brief(s.getUuid()) + "  " + known(s.getUuid()));
                for (BluetoothGattCharacteristic x : s.getCharacteristics()) {
                    if (json) chars.put(new JSONObject().put("uuid", brief(x.getUuid())).put("name", known(x.getUuid())).put("can", new JSONArray(can(x))));
                    else c.print("    " + brief(x.getUuid()) + "  " + join(known(x.getUuid())) + (known(x.getUuid()).isEmpty() ? "" : "  ") + "[" + String.join(" ", can(x)) + "]");
                }
                all.put(new JSONObject().put("uuid", brief(s.getUuid())).put("name", known(s.getUuid())).put("characteristics", chars));
            }
            o.put("le_services", all);
            any = true;
        }
        if (json) c.print(o.toString());
        return any ? 0 : c.fail("It did not answer. Is it switched on and near the phone?");
    }

    private static List<String> can(BluetoothGattCharacteristic x) {
        List<String> l = new ArrayList<>();
        int p = x.getProperties();
        if ((p & BluetoothGattCharacteristic.PROPERTY_READ) != 0) l.add("read");
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) l.add("write");
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) l.add("write-no-response");
        if ((p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) l.add("notify");
        return l;
    }

    /** Asks a classic device what it offers. If it does not answer, what it told before still counts. */
    private static Set<UUID> services(Bridge.Call c, BluetoothAdapter a, BluetoothDevice d) throws IOException, InterruptedException {
        Set<UUID> all = new LinkedHashSet<>();
        CountDownLatch done = new CountDownLatch(1);
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) {
                Parcelable[] u = i.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID);
                BluetoothDevice of = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (!d.equals(of)) return;
                if (u != null) for (Parcelable p : u) all.add(((ParcelUuid) p).getUuid());
                done.countDown();
            }
        };
        c.app.registerReceiver(r, new IntentFilter(BluetoothDevice.ACTION_UUID), null, Phone.worker());
        try {
            quiet(c, a);
            if (d.fetchUuidsWithSdp()) c.await(done, 20_000);
        } finally { c.app.unregisterReceiver(r); }
        if (all.isEmpty() && d.getUuids() != null) for (ParcelUuid p : d.getUuids()) all.add(p.getUuid());
        all.remove(new UUID(0, 0));
        return all;
    }

    /** A search would slow down every connection. */
    private static void quiet(Bridge.Call c, BluetoothAdapter a) { if ((Build.VERSION.SDK_INT < 31 || Bridge.has(c.app, Manifest.permission.BLUETOOTH_SCAN)) && a.isDiscovering()) a.cancelDiscovery(); }

    private static int pair(Bridge.Call c, BluetoothDevice d) throws IOException, InterruptedException {
        if (d.getBondState() == BluetoothDevice.BOND_BONDED) { c.print("The phone is already paired with " + title(d) + "."); return 0; }
        if (d.getBondState() == BluetoothDevice.BOND_BONDING) return c.fail(WAITS);
        CountDownLatch done = new CountDownLatch(1);
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) { if (d.equals(i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)) && i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, 0) != BluetoothDevice.BOND_BONDING) done.countDown(); }
        };
        c.app.registerReceiver(r, new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), null, Phone.worker());
        BroadcastReceiver asks = asks(c, d, say(c));
        try {
            c.error("Pairing with " + title(d) + "...");
            if (!d.createBond()) return c.fail("Android could not start pairing. Is the device switched on, near the phone and set to pair?");
            c.await(done, 90_000);
        } finally { c.app.unregisterReceiver(r); c.app.unregisterReceiver(asks); }
        if (d.getBondState() != BluetoothDevice.BOND_BONDED) return c.fail("They were not paired. Set the device to pair, keep it near the phone, and try again.");
        c.print("Paired with " + title(d) + ".");
        return 0;
    }

    private static int unpair(Bridge.Call c, BluetoothDevice d) throws IOException, InterruptedException {
        if (d.getBondState() != BluetoothDevice.BOND_BONDED) return c.fail("The phone is not paired with " + title(d) + ".");
        // Android can do it for apps, but does not document how.
        try { BluetoothDevice.class.getMethod("removeBond").invoke(d); } catch (ReflectiveOperationException | RuntimeException e) { /* told below */ }
        for (int i = 0; i < 25 && d.getBondState() == BluetoothDevice.BOND_BONDED; i++) c.await(new CountDownLatch(1), 200);
        if (d.getBondState() == BluetoothDevice.BOND_BONDED) return c.fail("This phone lets only you do that: Android's settings, Bluetooth, the device, Forget.");
        c.print("The phone has forgotten " + title(d) + ".");
        return 0;
    }

    private static String title(BluetoothDevice d) { return name(d).isEmpty() ? d.getAddress() : name(d); }

    /** Tells the user when Android wants to know whether to pair with this device (null: with any). While another app is in front, that question is only a message. */
    private static BroadcastReceiver asks(Bridge.Call c, BluetoothDevice d, Consumer<String> say) {
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) {
                BluetoothDevice with = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (with != null && (d == null || d.equals(with))) say.accept("Android asks whether to pair with " + title(with) + ". Answer in the window or in Android's messages.");
            }
        };
        c.app.registerReceiver(r, new IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST), null, Phone.worker());
        return r;
    }

    private static Consumer<String> say(Bridge.Call c) { return s -> { try { c.error(s); } catch (IOException e) { /* the caller is gone */ } }; }

    // ---- On, off, visible ----

    private static int power(Bridge.Call c, BluetoothAdapter a, boolean on) throws IOException, InterruptedException {
        String now = on ? "Bluetooth is on." : "Bluetooth is off.";
        if (a.isEnabled() == on) { c.print(now); return 0; }
        Activity f = VmService.front;
        if (f == null) return c.fail("Android asks you before Bluetooth is switched " + (on ? "on" : "off") + ", and can only do that while the app is in front. Open the app and try again, or use the phone's quick settings.");
        CountDownLatch done = new CountDownLatch(1);
        BroadcastReceiver r = new BroadcastReceiver() { @Override public void onReceive(Context x, Intent i) { if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0) == (on ? BluetoothAdapter.STATE_ON : BluetoothAdapter.STATE_OFF)) done.countDown(); } };
        c.app.registerReceiver(r, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), null, Phone.worker());
        try {
            // Android's own question. The one for switching off is not in its documentation, so there is a second way.
            try { f.startActivity(new Intent(on ? BluetoothAdapter.ACTION_REQUEST_ENABLE : "android.bluetooth.adapter.action.REQUEST_DISABLE")); }
            catch (ActivityNotFoundException | SecurityException e) {
                f.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                return c.fail("Android lets only you do that. Use the switch on the screen that has just opened.");
            }
            for (int back = 0; back < 8 && !c.await(done, 500); ) if (VmService.front != null) back++;   // the question is gone again, and nothing has changed
        } finally { c.app.unregisterReceiver(r); }
        if (a.isEnabled() != on) return c.fail("Bluetooth stays " + (on ? "off." : "on."));
        c.print(now);
        return 0;
    }

    private static int visible(Bridge.Call c, BluetoothAdapter a, Phone.Words w) throws IOException {
        Activity f = VmService.front;
        if (f == null) return c.fail("Android asks you first, and can only do that while the app is in front. Open the app and try again.");
        int seconds = w.word(1).isEmpty() ? 120 : (int) Math.max(1, Math.min(3600, Phone.number(w.word(1))));
        f.startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, seconds));
        c.print("When you allow it on the screen, others can find this phone as \"" + a.getName() + "\" for " + seconds + " seconds.");
        return 0;
    }

    // ---- Serial connections ----

    /** Connects to a device's serial port. Android's reasons for a failure say nothing to people, so the usual ones are listed instead. */
    private static BluetoothSocket open(Bridge.Call c, BluetoothAdapter a, BluetoothDevice d, String uuid, String channel, boolean insecure, Consumer<String> say) throws Trouble, IOException, InterruptedException {
        quiet(c, a);
        BluetoothSocket s;
        try {
            if (channel.isEmpty()) s = insecure ? d.createInsecureRfcommSocketToServiceRecord(uuid(uuid)) : d.createRfcommSocketToServiceRecord(uuid(uuid));
            // Android can choose a channel, but does not document how.
            else s = (BluetoothSocket) BluetoothDevice.class.getMethod(insecure ? "createInsecureRfcommSocket" : "createRfcommSocket", int.class).invoke(d, (int) Phone.number(channel));
        } catch (ReflectiveOperationException e) { throw new Trouble("This phone does not let apps choose a channel. Use --uuid instead; vm-bluetooth info " + d.getAddress() + " lists what the device offers."); }
        CountDownLatch done = new CountDownLatch(1);
        boolean[] up = {false};
        BroadcastReceiver asks = asks(c, d, say);
        // On a thread of its own, because only closing the socket ends a try that nobody waits for any more.
        new Thread(() -> { try { s.connect(); up[0] = true; } catch (IOException | RuntimeException e) { /* told below */ } done.countDown(); }, "bluetooth-connect").start();
        try { c.await(done, 0); }
        catch (IOException | InterruptedException e) { close(s); throw e; }
        finally { c.app.unregisterReceiver(asks); }
        if (up[0]) return s;
        close(s);
        throw new Trouble("No connection to " + title(d) + ". " + switch (d.getBondState()) {
            case BluetoothDevice.BOND_BONDING -> WAITS;
            case BluetoothDevice.BOND_BONDED -> "Is it switched on, near the phone and not connected to something else?";
            default -> "Is it switched on, near the phone and not connected to something else? It may have to be paired first: vm-bluetooth pair " + d.getAddress();
        });
    }

    /** Something went wrong with the device, and not with the caller. */
    private static final class Trouble extends Exception { Trouble(String why) { super(why); } }

    private static int connect(Bridge.Call c, BluetoothAdapter a, Phone.Words w) throws IOException, Trouble, InterruptedException {
        BluetoothDevice d = device(c, a, w.word(1));
        String uuid = w.get("--uuid", "1101");
        c.error("Connecting to " + title(d) + "...");
        try (BluetoothSocket s = open(c, a, d, uuid.equalsIgnoreCase("spp") ? "1101" : uuid, w.get("--channel", "").equalsIgnoreCase("spp") ? "" : w.get("--channel", ""), w.has("--insecure"), say(c))) {
            c.error("Connected. Ctrl+C ends it.");
            return talk(c, a, s, w);
        }
    }

    private static int listen(Bridge.Call c, BluetoothAdapter a, Phone.Words w) throws IOException, InterruptedException {
        UUID u = uuid(w.get("--uuid", "1101"));
        BluetoothServerSocket door;
        try { door = w.has("--insecure") ? a.listenUsingInsecureRfcommWithServiceRecord("Linux", u) : a.listenUsingRfcommWithServiceRecord("Linux", u); }
        catch (IOException e) { return c.fail("Android does not open a serial port now. Another program may already wait for the same kind of connection."); }
        BluetoothSocket[] s0 = {null};
        CountDownLatch done = new CountDownLatch(1);
        BroadcastReceiver asks = asks(c, null, say(c));
        try (door) {
            c.error("Waiting. On the other device, choose \"" + a.getName() + "\" and connect to its serial port. Ctrl+C ends it.");
            new Thread(() -> { try { s0[0] = door.accept(); } catch (IOException e) { /* told below */ } done.countDown(); }, "bluetooth-wait").start();
            c.await(done, 0);
        } finally { c.app.unregisterReceiver(asks); }
        BluetoothSocket s = s0[0];
        if (s == null) return c.fail("Android closed the serial port. Try again.");
        try (s) {
            c.error("Connected with " + title(s.getRemoteDevice()) + ". Ctrl+C ends it.");
            return talk(c, a, s, w);
        }
    }

    /** The caller's input goes to the device, and what the device sends is the caller's output, until one of them ends it. */
    private static int talk(Bridge.Call c, BluetoothAdapter a, BluetoothSocket s, Phone.Words w) throws IOException, InterruptedException {
        boolean cr = w.has("--cr");
        long after = (long) (w.number("-t", 0) * 1000);
        boolean[] ours = {false};
        Thread send = new Thread(() -> {
            byte[] b = new byte[4096];
            try {
                InputStream in = c.input();
                OutputStream out = s.getOutputStream();
                for (int n; (n = in.read(b)) > 0; ) {
                    if (cr) for (int i = 0; i < n; i++) if (b[i] == '\n') b[i] = '\r';
                    out.write(b, 0, n);
                }
                if (after > 0) Thread.sleep(after); else c.untilGone();
            } catch (IOException | InterruptedException e) { /* one side has ended */ }
            ours[0] = true;
            close(s);
        }, "bluetooth-send");
        send.start();
        byte[] b = new byte[4096];
        InputStream in = s.getInputStream();
        while (true) {
            int n;
            try { n = in.read(b); } catch (IOException e) { n = -1; }
            if (n <= 0) break;
            c.write(b, 0, n);
        }
        if (!ours[0]) c.error(a.isEnabled() ? "The other side closed the connection." : "Bluetooth was switched off.");
        return 0;
    }

    private static void close(BluetoothSocket s) { if (s != null) try { s.close(); } catch (IOException e) { /* closed */ } }

    // ---- /dev/rfcommN ----

    /**
     * One open /dev/rfcommN: a connection whose bytes appear at the far end of a pseudo terminal, which behaves like the kernel's own serial port.
     * mark: a file named after the terminal's number, by which native/shim_tty.c knows that this terminal is a serial port. It contains "rfcommN".
     */
    private record Line(BluetoothSocket socket, ParcelFileDescriptor near, String far, File mark) {
        void end() { mark.delete(); Bluetooth.close(socket); try { near.close(); } catch (IOException e) { /* closed */ } }
    }

    private static File marks(Context c) { File f = new File(Bridge.folder(c), "rfcomm"); f.mkdirs(); return f; }

    private static final int LINES = 10;
    private static final Line[] OPEN = new Line[LINES];
    private static final Object[] LOCKS = new Object[LINES];
    static { for (int i = 0; i < LINES; i++) LOCKS[i] = new Object(); System.loadLibrary("vmpty"); }

    private static native int unlock(int near);

    private static String binding(Context c, int n) { return Ubuntu.prefs(c).getString("rfcomm" + n, null); }

    /** The placeholders in a machine's /dev, which is where programs look for serial ports. */
    static void nodes(Context c, File root) throws IOException {
        synchronized (OPEN) {   // marks that were left when Android ended the app
            boolean idle = true;
            for (Line l : OPEN) idle &= l == null;
            if (idle) for (File f : marks(c).listFiles()) f.delete();
        }
        for (int n = 0; n < LINES; n++) {
            File f = new File(root, "dev/rfcomm" + n);
            if (binding(c, n) != null) f.createNewFile(); else if (f.isFile() && f.length() == 0) f.delete();
        }
    }

    private static int bindings(Bridge.Call c) throws IOException {
        boolean any = false;
        for (int n = 0; n < LINES; n++) if (binding(c.app, n) != null) { any = true; c.print("/dev/rfcomm" + n + "  " + binding(c.app, n).split(" ")[0]); }
        if (!any) c.print("No device has a serial port yet. Give it one with: vm-bluetooth bind DEVICE");
        return 0;
    }

    private static int bind(Bridge.Call c, BluetoothAdapter a, Phone.Words w) throws IOException {
        BluetoothDevice d = device(c, a, w.word(1));
        int n = -1;
        if (!w.word(2).isEmpty()) n = line(w.word(2));
        for (int i = 0; n < 0 && i < LINES; i++) if (binding(c.app, i) == null || binding(c.app, i).startsWith(d.getAddress())) n = i;
        if (n < 0) return c.fail("All " + LINES + " ports are taken. Free one with: vm-bluetooth release N");
        uuid(w.get("--uuid", "1101"));   // complains about a wrong one now, not when a program opens the port
        Ubuntu.prefs(c.app).edit().putString("rfcomm" + n, d.getAddress() + " " + w.get("--uuid", "1101") + " " + (w.has("--insecure") ? "insecure" : "secure") + " " + w.get("--channel", "")).commit();
        nodes(c.app, Ubuntu.root(c.app));
        c.print("/dev/rfcomm" + n + " is now " + title(d) + ". It connects when a program opens it.");
        return 0;
    }

    private static int line(String s) {
        double n = Phone.number(s.replaceFirst("^(/dev/)?rfcomm", ""));
        if (n < 0 || n >= LINES) throw new IllegalArgumentException("The ports go from 0 to " + (LINES - 1) + ".");
        return (int) n;
    }

    private static int release(Bridge.Call c, String which) throws IOException {
        if (which.isEmpty()) return c.fail("Which one? vm-bluetooth bind shows them; \"release all\" frees every port.");
        SharedPreferences.Editor e = Ubuntu.prefs(c.app).edit();
        for (int n = 0; n < LINES; n++) if (which.equals("all") || line(which) == n) { e.remove("rfcomm" + n); synchronized (OPEN) { if (OPEN[n] != null) OPEN[n].end(); } }
        e.commit();
        nodes(c.app, Ubuntu.root(c.app));
        return 0;
    }

    /** A program opens /dev/rfcommN. Returns Linux's error number; the reason goes to the screen, because a program only shows its number. */
    static int open(Bridge.Call c) throws IOException, InterruptedException {
        String path = c.arg(0, "");
        int n;
        try { n = line(path); } catch (IllegalArgumentException e) { return OsConstants.ENXIO; }
        String b = binding(c.app, n);
        if (b == null) return OsConstants.ENXIO;
        if (!Phone.may(c, "bluetooth", Build.VERSION.SDK_INT < 31 ? new String[0] : new String[]{Manifest.permission.BLUETOOTH_CONNECT})) return OsConstants.EACCES;
        BluetoothManager m = c.app.getSystemService(BluetoothManager.class);
        BluetoothAdapter a = m == null ? null : m.getAdapter();
        if (a == null || !a.isEnabled()) { VmService.toast("Bluetooth is switched off, so " + path + " cannot be used."); return OsConstants.ENETDOWN; }
        synchronized (LOCKS[n]) {
            Line l;
            synchronized (OPEN) { l = OPEN[n]; }
            FileDescriptor far = null;
            try {
                if (l != null) try { far = Os.open(l.far(), OsConstants.O_RDWR | OsConstants.O_NOCTTY, 0); } catch (ErrnoException e) { l = null; }   // it has just ended
                if (l == null) {
                    String[] w = b.split(" ", 4);
                    BluetoothSocket s = open(c, a, a.getRemoteDevice(w[0]), w[1], w[3], w[2].equals("insecure"), VmService::toast);
                    ParcelFileDescriptor near = ParcelFileDescriptor.open(new File("/dev/ptmx"), ParcelFileDescriptor.MODE_READ_WRITE);
                    int number = unlock(near.getFd());
                    l = new Line(s, near, "/dev/pts/" + number, new File(marks(c.app), String.valueOf(number)));
                    try { far = Os.open(l.far(), OsConstants.O_RDWR | OsConstants.O_NOCTTY, 0); } catch (ErrnoException e) { l.end(); return e.errno; }
                    Files.write(l.mark().toPath(), ("rfcomm" + n + "\n").getBytes(StandardCharsets.UTF_8));
                    run(l, n);
                }
                c.give("", far);
                return 0;
            } catch (Trouble e) {
                VmService.toast(e.getMessage());
                return 112;   // EHOSTDOWN: "Host is down"
            } finally { if (far != null) try { Os.close(far); } catch (ErrnoException e) { /* closed */ } }
        }
    }

    /** Carries the bytes both ways until the program closes the port, which reading the near end tells, or the device goes away. */
    private static void run(Line l, int n) {
        synchronized (OPEN) { OPEN[n] = l; }
        VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, true);
        Runnable end = () -> {
            synchronized (OPEN) { if (OPEN[n] != l) return; OPEN[n] = null; }
            l.end();
            VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, false);
        };
        new Thread(() -> { try { copy(new FileInputStream(l.near().getFileDescriptor()), l.socket().getOutputStream()); } catch (IOException e) { /* closed */ } end.run(); }, "rfcomm-send").start();
        new Thread(() -> { try { copy(l.socket().getInputStream(), new FileOutputStream(l.near().getFileDescriptor())); } catch (IOException e) { /* gone */ } end.run(); }, "rfcomm-receive").start();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException { byte[] b = new byte[4096]; for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n); }

    // ---- Low-energy devices ----

    private static int value(Bridge.Call c, BluetoothAdapter a, String what, Phone.Words w) throws Exception {
        if (w.word(2).isEmpty()) return c.fail("Which characteristic? vm-bluetooth info " + w.word(1) + " lists them, for example 2a19.");
        byte[] out = null;
        if (what.equals("write")) {
            String s = String.join(" ", w.rest().subList(3, w.rest().size()));
            if (s.isEmpty()) return c.fail("Write the value after it, in hex: 01 FF. Or as text, with --text.");
            out = w.has("--text") ? s.getBytes(StandardCharsets.UTF_8) : bytes(s);
        }
        try (Le g = Le.open(c, a, device(c, a, w.word(1)))) {
            if (g == null) return 1;
            int wanted = what.equals("read") ? BluetoothGattCharacteristic.PROPERTY_READ : what.equals("write") ? BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE : BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE;
            BluetoothGattCharacteristic x = null;
            String[] at = w.word(2).split("/", 2);   // the same one may be in several services: SERVICE/CHARACTERISTIC
            for (BluetoothGattService s : g.gatt.getServices()) if (at.length == 1 || s.getUuid().equals(uuid(at[0])))
                for (BluetoothGattCharacteristic one : s.getCharacteristics()) if (one.getUuid().equals(uuid(at[at.length - 1])) && (x == null || (x.getProperties() & wanted) == 0)) x = one;
            if (x == null) return c.fail("This device has no characteristic " + w.word(2) + ". vm-bluetooth info " + w.word(1) + " lists what it has.");
            if ((x.getProperties() & wanted) == 0) return c.fail("This one does not allow that. It can: " + String.join(", ", can(x)));
            switch (what) {
                case "read" -> { byte[] v = g.read(x); if (v == null) return 1; show(c, v, w, false); }
                case "write" -> { if (!g.write(x, out, w.has("--no-response"))) return 1; }
                default -> { return g.listen(x, w); }
            }
            return 0;
        }
    }

    private static byte[] bytes(String hex) {
        String s = hex.replaceAll("0[xX]|[\\s:,]", "");
        if (s.length() % 2 != 0 || !s.matches("[0-9A-Fa-f]*")) throw new IllegalArgumentException("\"" + hex + "\" is not hex. Write pairs of digits, such as 01 FF, or use --text.");
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    /** A value as hex, and as text when it is some. */
    private static void show(Bridge.Call c, byte[] v, Phone.Words w, boolean clock) throws IOException, JSONException {
        if (w.has("--raw")) { c.write(v, 0, v.length); return; }
        String text = new String(v, StandardCharsets.UTF_8).replaceFirst("\0+$", "");
        boolean plain = !text.isEmpty() && text.chars().allMatch(k -> k >= 32 && k != 127 && k != 0xFFFD);
        if (w.has("--json")) c.print(new JSONObject().put("time", System.currentTimeMillis()).put("hex", Phone.hex(v, "")).put("text", plain ? text : JSONObject.NULL).toString());
        else c.print((clock ? new SimpleDateFormat("HH:mm:ss.SSS  ", Locale.US).format(new Date()) : "") + Phone.hex(v, " ") + (v.length == 1 ? "  " + (v[0] & 255) : plain ? "  " + text : ""));
    }

    /** A connection to a low-energy device. Android answers every request later and on another thread; here one simply follows the other. */
    private static final class Le extends BluetoothGattCallback implements AutoCloseable {
        private static final int REFUSED = -1, LATE = -2;
        private enum Request { CONNECT, SIZE, SERVICES, READ, WRITE, SETTING }
        private final Bridge.Call c;
        BluetoothGatt gatt;
        private volatile CountDownLatch step = new CountDownLatch(1);
        private volatile Request open = Request.CONNECT;
        private volatile boolean up;
        private volatile int status;
        private volatile byte[] value;
        private volatile Consumer<byte[]> listener;
        private volatile boolean asked;
        private final BroadcastReceiver asks;

        private Le(Bridge.Call c, BluetoothDevice d) { this.c = c; Consumer<String> say = say(c); asks = asks(c, d, s -> { asked = true; say.accept(s); }); }

        /** Connects and learns what the device offers. Returns null, and says why, if that fails. */
        static Le open(Bridge.Call c, BluetoothAdapter a, BluetoothDevice d) throws IOException, InterruptedException {
            quiet(c, a);
            if (d.getType() == BluetoothDevice.DEVICE_TYPE_UNKNOWN) d = look(c, a, d);
            Le g = new Le(c, d);
            boolean ready = false;
            try {
                BluetoothDevice at = d;
                for (int i = 0; i < 3 && !g.up && g.status != LATE; i++) {   // the first try fails often, for no reason that Android tells
                    if (i > 0) { g.end(); Thread.sleep(600); }
                    g.does(Request.CONNECT, () -> (g.gatt = at.connectGatt(c.app, false, g, BluetoothDevice.TRANSPORT_LE)) != null, 15_000);
                }
                if (!g.up) { c.error("No connection to " + title(d) + ". Is it switched on, near the phone and not connected to something else?"); return null; }
                g.does(Request.SIZE, () -> g.gatt.requestMtu(517), 5000);   // longer values in one piece; without it they come in several
                if (!g.does(Request.SERVICES, g.gatt::discoverServices, 30_000)) { c.error("It did not tell what it offers. " + g.why()); return null; }
                ready = true;
                return g;
            } finally { if (!ready) g.close(); }
        }

        /** Low-energy devices have two kinds of addresses, and only the device itself shows which one it uses. */
        private static BluetoothDevice look(Bridge.Call c, BluetoothAdapter a, BluetoothDevice d) throws IOException, InterruptedException {
            BluetoothLeScanner s = a.getBluetoothLeScanner();
            BluetoothDevice[] found = {null};
            LocationManager m = c.app.getSystemService(LocationManager.class);
            if (s != null && m.isLocationEnabled() && Bridge.has(c.app, Manifest.permission.ACCESS_FINE_LOCATION) && (Build.VERSION.SDK_INT < 31 || Bridge.has(c.app, Manifest.permission.BLUETOOTH_SCAN))) {
                CountDownLatch done = new CountDownLatch(1);
                ScanCallback k = new ScanCallback() {
                    @Override public void onScanResult(int why, ScanResult r) { found[0] = r.getDevice(); done.countDown(); }
                    @Override public void onScanFailed(int code) { done.countDown(); }
                };
                VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, true);
                try {
                    s.startScan(List.of(new ScanFilter.Builder().setDeviceAddress(d.getAddress()).build()), new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), k);
                    c.await(done, 10_000);
                } finally { if (a.isEnabled()) s.stopScan(k); VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, false); }
            }
            if (found[0] != null) { SEEN.put(d.getAddress(), found[0]); return found[0]; }
            return Build.VERSION.SDK_INT >= 33 && Integer.parseInt(d.getAddress().substring(0, 1), 16) >= 4 ? a.getRemoteLeDevice(d.getAddress(), BluetoothDevice.ADDRESS_TYPE_RANDOM) : d;
        }

        /** Makes one request and waits for its answer. */
        private boolean does(Request what, BooleanSupplier request, long ms) throws IOException, InterruptedException {
            value = null;
            status = 0;
            open = what;
            step = new CountDownLatch(1);
            if (!request.getAsBoolean()) { status = REFUSED; return false; }
            // A protected value has to wait until somebody has answered Android's question.
            if (!c.await(step, ms) && !(asked && c.await(step, 60_000))) { status = LATE; return false; }
            return up && status == BluetoothGatt.GATT_SUCCESS;
        }

        private String why() {
            if (!up) return "The connection broke.";
            return switch (status) {
                case REFUSED -> "Android refused to ask."; case LATE -> "It did not answer in time.";
                case 2 -> "Reading is not allowed."; case 3 -> "Writing is not allowed."; case 13 -> "The value has the wrong length.";
                case 5, 8, 15, 137 -> "It wants to be paired first: vm-bluetooth pair " + gatt.getDevice().getAddress();
                default -> "Its error number is " + status + ".";
            };
        }

        byte[] read(BluetoothGattCharacteristic x) throws IOException, InterruptedException {
            if (does(Request.READ, () -> gatt.readCharacteristic(x), 30_000)) return value == null ? new byte[0] : value;
            c.error("It could not be read. " + why());
            return null;
        }

        @SuppressWarnings("deprecation")
        boolean write(BluetoothGattCharacteristic x, byte[] v, boolean blind) throws IOException, InterruptedException {
            int how = blind || (x.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0 ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
            if (does(Request.WRITE, () -> {
                if (Build.VERSION.SDK_INT >= 33) return gatt.writeCharacteristic(x, v, how) == 0;
                x.setWriteType(how);
                x.setValue(v);
                return gatt.writeCharacteristic(x);
            }, 30_000)) return true;
            c.error("It could not be written. " + why());
            return false;
        }

        @SuppressWarnings("deprecation")
        int listen(BluetoothGattCharacteristic x, Phone.Words w) throws IOException, InterruptedException {
            CountDownLatch done = new CountDownLatch(1);
            int count = (int) w.number("-n", 0);
            int[] n = {0};
            listener = v -> {
                if (v == null) { done.countDown(); return; }
                if (count > 0 && n[0] >= count) return;
                try { show(c, v, w, true); } catch (IOException | JSONException e) { done.countDown(); }
                if (++n[0] == count) done.countDown();
            };
            gatt.setCharacteristicNotification(x, true);
            BluetoothGattDescriptor d = x.getDescriptor(SETTINGS);
            byte[] on = (x.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
            if (d != null && !does(Request.SETTING, () -> {
                if (Build.VERSION.SDK_INT >= 33) return gatt.writeDescriptor(d, on) == 0;
                d.setValue(on);
                return gatt.writeDescriptor(d);
            }, 30_000)) return c.fail("It does not send its changes. " + why());
            c.error("Listening. Ctrl+C ends it.");
            c.await(done, (long) (w.number("-t", 0) * 1000));
            return up ? 0 : c.fail("The connection broke.");
        }

        private void end() { if (gatt != null) { gatt.disconnect(); gatt.close(); } gatt = null; }

        @Override public void close() { listener = null; end(); c.app.unregisterReceiver(asks); }

        /** Android also reports things that nobody asked for, such as a new packet size: only the answer to the open request counts. */
        private void answer(Request to, int s) { if (to == open) { status = s; step.countDown(); } }

        @Override public void onConnectionStateChange(BluetoothGatt g, int s, int now) {
            up = now == BluetoothProfile.STATE_CONNECTED && s == BluetoothGatt.GATT_SUCCESS;
            Consumer<byte[]> l = listener;
            if (!up && l != null) l.accept(null);
            answer(up ? Request.CONNECT : open, s);   // the end of the connection is an answer to everything
        }
        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int s) { answer(Request.SIZE, s); }
        @Override public void onServicesDiscovered(BluetoothGatt g, int s) { answer(Request.SERVICES, s); }
        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int s) { answer(Request.SETTING, s); }
        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic x, int s) { answer(Request.WRITE, s); }
        // Android 13 and newer call the first of each pair, older ones the second.
        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic x, byte[] v, int s) { value = v; answer(Request.READ, s); }
        @SuppressWarnings("deprecation") @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic x, int s) { value = x.getValue(); answer(Request.READ, s); }
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic x, byte[] v) { Consumer<byte[]> l = listener; if (l != null) l.accept(v); }
        @SuppressWarnings("deprecation") @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic x) { onCharacteristicChanged(g, x, x.getValue()); }
    }

    private static int advertise(Bridge.Call c, BluetoothAdapter a, Phone.Words w) throws IOException, InterruptedException {
        BluetoothLeAdvertiser l = a.getBluetoothLeAdvertiser();
        if (l == null) return c.fail("This phone cannot send its own LE signals.");
        AdvertiseData.Builder d = new AdvertiseData.Builder();
        if (w.has("--uuid")) d.addServiceUuid(new ParcelUuid(uuid(w.get("--uuid", ""))));
        if (w.has("--data")) {
            String[] p = w.get("--data", "").split(":", 2);
            if (p.length < 2 || !p[0].matches("[0-9A-Fa-f]{1,4}")) return c.fail("Write --data as COMPANY:HEX, for example ffff:0102.");
            d.addManufacturerData(Integer.parseInt(p[0], 16), bytes(p[1]));
        }
        CountDownLatch done = new CountDownLatch(1);
        int[] failed = {0};
        AdvertiseCallback k = new AdvertiseCallback() { @Override public void onStartFailure(int code) { failed[0] = code; done.countDown(); } };
        AdvertiseSettings s = new AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).setConnectable(false).build();
        try {
            // The phone's name goes into a second packet, which leaves the first one to the data.
            l.startAdvertising(s, d.build(), new AdvertiseData.Builder().setIncludeDeviceName(true).build(), k);
            c.error("Sending as \"" + a.getName() + "\". Ctrl+C ends it.");
            c.await(done, (long) (w.number("-t", 0) * 1000));
        } finally { if (a.isEnabled()) l.stopAdvertising(k); }
        return switch (failed[0]) {
            case 0 -> 0;
            case AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> c.fail("That is too much. A signal holds 31 bytes, and the phone's name also has to fit.");
            case AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> c.fail("Too many apps are sending already.");
            default -> c.fail("Android could not start sending (error " + failed[0] + ").");
        };
    }

    // ---- Names ----

    /** Takes "2a19", "0x2a19" and the long form. */
    static UUID uuid(String s) {
        String t = s.toLowerCase(Locale.ROOT).replaceFirst("^0x", "");
        if (t.matches("[0-9a-f]{4}|[0-9a-f]{8}")) t = ("0000" + t).substring(t.length() - 4) + "-0000-1000-8000-00805f9b34fb";
        try { return UUID.fromString(t); } catch (IllegalArgumentException e) { throw new IllegalArgumentException("\"" + s + "\" is not a Bluetooth number. Write four digits such as 2a19, or the long form."); }
    }

    /** The four digits that say it all for the official ones. */
    static String brief(UUID u) { String s = u.toString(); return s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805f9b34fb") ? s.substring(4, 8) : s; }

    static String known(UUID u) { return NAMES.getOrDefault(brief(u), ""); }

    private static final Map<String, String> NAMES = new HashMap<>();
    private static final Map<Integer, String> COMPANIES = new HashMap<>();

    static {
        for (String s : ("1101 Serial port|1103 Dial-up network|1104 IrMC sync|1105 Receiving files|1106 File transfer|1108 Headset|110a Audio source|110b Speaker or headphones|110c Remote control target|110d Audio streaming|110e Remote control"
                + "|1112 Headset gateway|1115 Network user|1116 Network access point|1117 Group network|111e Hands-free|111f Hands-free gateway|1124 Keyboard, mouse or controller|112d SIM access|112f Phone book|1130 Phone book access|1132 Messages|1133 Message notification|1134 Message access"
                + "|1200 Device identification|1203 Generic audio|1400 Health device"
                + "|1800 Generic access|1801 Generic attributes|1802 Alert|1803 Link loss|1804 Signal power|1805 Current time|1808 Glucose|1809 Thermometer|180a Device information|180d Heart rate|180e Phone alert status|180f Battery|1810 Blood pressure|1811 Notifications|1812 Keyboard, mouse or controller"
                + "|1813 Scan parameters|1814 Running speed|1815 Automation|1816 Cycling speed|1818 Cycling power|1819 Location and navigation|181a Environment sensors|181b Body composition|181c User data|181d Scale|181e Bond management|181f Glucose monitoring|1820 Internet support|1821 Indoor positioning"
                + "|1822 Pulse oximeter|1826 Fitness machine|1827 Mesh setup|1828 Mesh|1843 Audio input|1844 Volume|1845 Volume offset|1846 Coordinated set|1848 Media control|184b Call control|184d Microphone|184e LE audio|184f LE broadcast|1850 LE audio abilities|1853 LE common audio|1854 Hearing aid"
                + "|2a00 Name|2a01 Appearance|2a04 Connection parameters|2a05 Service changed|2a06 Alert level|2a07 Signal power|2a08 Date and time|2a19 Battery level|2a1c Temperature|2a23 System number|2a24 Model|2a25 Serial number|2a26 Firmware|2a27 Hardware|2a28 Software|2a29 Manufacturer|2a2a Certification"
                + "|2a2b Current time|2a31 Scan refresh|2a35 Blood pressure|2a37 Heart rate|2a38 Sensor position|2a39 Heart rate control|2a4a HID information|2a4b HID report map|2a4c HID control|2a4d HID report|2a4e HID protocol|2a50 Product number|2a53 Running speed|2a5b Cycling speed|2a63 Cycling power|2a6d Air pressure|2a6e Temperature|2a6f Humidity"
                + "|2a9d Weight|2aa6 Address resolution|2ac9 Resolvable address only|2b29 Client features|2b2a Database hash|2b3a Server features"
                + "|fcb2 Lost item tracker|fd5a Samsung SmartTag|fd6f Exposure notification|fe2c Google Fast Pair|fe59 Nordic firmware update|fe95 Xiaomi|fe9f Google|feaa Eddystone beacon|feec Tile|feed Tile|fee0 Amazfit|fee7 Tencent|fff0 Maker's own|ffe0 Serial data (HM-10)|ffe1 Serial data (HM-10)"
                + "|6e400001-b5a3-f393-e0a9-e50e24dcca9e Nordic serial port|6e400002-b5a3-f393-e0a9-e50e24dcca9e To the device|6e400003-b5a3-f393-e0a9-e50e24dcca9e From the device|00000000-deca-fade-deca-deafdecacaff Apple accessory").split("\\|"))
            NAMES.put(s.substring(0, s.indexOf(' ')), s.substring(s.indexOf(' ') + 1));
        for (String s : ("0000 Ericsson|0001 Nokia|0002 Intel|0003 IBM|0004 Toshiba|0006 Microsoft|0008 Motorola|0009 Infineon|000a Qualcomm|000d Texas Instruments|000f Broadcom|001d Qualcomm|0025 NXP|0030 STMicroelectronics|003a Panasonic|0046 MediaTek|0048 Marvell|004c Apple|0055 Plantronics|0057 Harman"
                + "|0059 Nordic Semiconductor|005d Realtek|0065 HP|0067 Jabra|006b Polar|0075 Samsung|0076 Creative|0078 Nike|0087 Garmin|009e Bose|009f Suunto|00c4 LG|00cc Beats|00cd Microchip|00d7 Qualcomm|00e0 Google|0100 TomTom|0103 Bang & Olufsen|012d Sony|0131 Cypress|0157 Amazfit|0171 Amazon|01ab Meta"
                + "|01da Logitech|022b Tesla|027d Huawei|02e1 Victron|02e5 Espressif|02ff Silicon Labs|038f Xiaomi|0499 Ruuvi|0553 Nintendo|05a7 Sonos|067c Tile|072f OnePlus|07d0 Tuya|0822 Adafruit").split("\\|"))
            COMPANIES.put(Integer.parseInt(s.substring(0, 4), 16), s.substring(5));
    }

    /** The class as the number that Bluetooth itself uses. Android documents only pieces of it. */
    private static int number(BluetoothClass k) { return k.hashCode(); }

    private static String kind(BluetoothClass k) {
        if (k == null) return "";
        return switch (k.getDeviceClass()) {
            case BluetoothClass.Device.COMPUTER_LAPTOP -> "laptop"; case BluetoothClass.Device.PHONE_SMART -> "smartphone";
            case BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET -> "headset"; case BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> "hands-free set"; case BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES -> "headphones"; case BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER, BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO -> "speaker";
            case BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> "car"; case BluetoothClass.Device.AUDIO_VIDEO_VIDEO_DISPLAY_AND_LOUDSPEAKER -> "television"; case BluetoothClass.Device.WEARABLE_WRIST_WATCH -> "watch"; case BluetoothClass.Device.WEARABLE_GLASSES -> "glasses";
            case 0x540 -> "keyboard"; case 0x580 -> "mouse"; case 0x5C0 -> "keyboard and mouse"; case 0x504, 0x508 -> "game controller"; case 0x50C -> "remote control";
            default -> switch (k.getMajorDeviceClass()) {
                case BluetoothClass.Device.Major.COMPUTER -> "computer"; case BluetoothClass.Device.Major.PHONE -> "phone"; case BluetoothClass.Device.Major.NETWORKING -> "network access point"; case BluetoothClass.Device.Major.AUDIO_VIDEO -> "audio device";
                case BluetoothClass.Device.Major.PERIPHERAL -> "input device"; case BluetoothClass.Device.Major.IMAGING -> "printer or camera"; case BluetoothClass.Device.Major.WEARABLE -> "wearable"; case BluetoothClass.Device.Major.TOY -> "toy"; case BluetoothClass.Device.Major.HEALTH -> "health device"; default -> "";
            };
        };
    }

    /** What a low-energy device says that it is: part 0x19 of its signal. */
    private static String appearance(ScanRecord s) {
        byte[] b = s.getBytes();
        for (int i = 0; b != null && i + 1 < b.length && b[i] != 0; i += (b[i] & 255) + 1) {
            if (b[i + 1] != 0x19 || i + 3 >= b.length) continue;
            int v = b[i + 2] & 255 | (b[i + 3] & 255) << 8;
            if (v == 961) return "keyboard";
            if (v == 962) return "mouse";
            if (v == 963 || v == 964) return "game controller";
            return switch (v >> 6) {
                case 1 -> "phone"; case 2 -> "computer"; case 3 -> "watch"; case 4 -> "clock"; case 5 -> "display"; case 6 -> "remote control"; case 7 -> "glasses"; case 8 -> "tag"; case 9 -> "keyring"; case 10 -> "media player"; case 11 -> "barcode scanner"; case 12 -> "thermometer"; case 13 -> "heart rate sensor";
                case 14 -> "blood pressure meter"; case 15 -> "input device"; case 16 -> "glucose meter"; case 17 -> "running sensor"; case 18 -> "cycling sensor"; case 21 -> "sensor"; case 22 -> "lamp"; case 33 -> "speaker"; case 37 -> "earbuds or headphones"; case 49 -> "pulse oximeter"; case 50 -> "scale"; default -> "";
            };
        }
        return "";
    }
}
