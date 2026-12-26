package dev.pocketvm.app;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.nfc.NfcAdapter;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

/**
 * The phone's own radios, light and network, in one place. An app without root may read all of these states, but it may only change some of them itself.
 * For the others Android has small panels of its own, which open over the app, so nothing here pretends to have switched something that Android did not.
 */
final class Control {
    private Control() { }

    static boolean wifi(Context c) { WifiManager w = Wifi.manager(c); return w != null && w.isWifiEnabled(); }

    static BluetoothAdapter bluetooth(Context c) { BluetoothManager m = c.getSystemService(BluetoothManager.class); return m == null ? null : m.getAdapter(); }

    static boolean bluetoothOn(Context c) { BluetoothAdapter b = bluetooth(c); return b != null && b.isEnabled(); }

    static void open(MainActivity a) {
        NfcAdapter nfc = NfcAdapter.getDefaultAdapter(a);
        LocationManager place = a.getSystemService(LocationManager.class);
        String light = lamp(a);
        boolean bright = lit;
        Sheet s = new Sheet(a, "Phone control", "", Hud.ACCENT).heading("Radios")
                .item(R.drawable.ic_wifi, "Wi-Fi: " + word(wifi(a)), () -> wifiPanel(a));
        if (bluetooth(a) != null) s.item(R.drawable.ic_bluetooth, "Bluetooth: " + word(bluetoothOn(a)), () -> switchBluetooth(a));
        if (nfc != null) s.item(R.drawable.ic_capture, "NFC: " + word(nfc.isEnabled()), () -> go(a, Settings.Panel.ACTION_NFC));
        s.item(R.drawable.ic_location, "Location: " + word(place != null && place.isLocationEnabled()), () -> go(a, Settings.ACTION_LOCATION_SOURCE_SETTINGS));
        s.heading("Network")
                .item(R.drawable.ic_network, "Internet: " + online(a), () -> go(a, Settings.Panel.ACTION_INTERNET_CONNECTIVITY))
                .item(R.drawable.ic_shield, "Firewall: " + Firewall.name(Firewall.mode(a)), () -> Firewall.choose(a, a::refreshHome))
                .item(R.drawable.ic_lock, "VPN: " + vpn(a), () -> go(a, Settings.ACTION_VPN_SETTINGS));
        s.heading("Device");
        if (light != null) s.item(R.drawable.ic_light, "Flashlight: " + word(bright), () -> { lamp(a, light, !bright); open(a); });
        s.item(R.drawable.ic_sound, "Volume", () -> go(a, Settings.Panel.ACTION_VOLUME))
                .item(R.drawable.ic_camera, "What Linux may use", a::showHardware);
        s.show();
    }

    private static String word(boolean on) { return on ? "On" : "Off"; }

    static void wifiPanel(MainActivity a) { go(a, Settings.Panel.ACTION_WIFI); }

    /** Android asks the user before Bluetooth goes on. An app of today may not switch it off at all, so that is done on Android's page. */
    static void switchBluetooth(MainActivity a) {
        boolean may = Build.VERSION.SDK_INT < 31 || Bridge.has(a, Manifest.permission.BLUETOOTH_CONNECT);
        go(a, may && !bluetoothOn(a) ? BluetoothAdapter.ACTION_REQUEST_ENABLE : Settings.ACTION_BLUETOOTH_SETTINGS);
    }

    private static void go(MainActivity a, String page) {
        try { a.startActivity(new Intent(page)); }
        catch (ActivityNotFoundException | SecurityException e) { Toast.makeText(a, "This phone has no such page.", Toast.LENGTH_SHORT).show(); }
    }

    private static String online(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        NetworkCapabilities k = cm.getNetworkCapabilities(Capture.network(cm));
        return k == null ? "None" : k.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi" : k.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "Mobile data" : k.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "Cable" : "On";
    }

    /** The firewall uses Android's VPN as well, so it is told apart from a real one. */
    private static String vpn(Context c) {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities k = cm.getNetworkCapabilities(n);
            if (k != null && k.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return Firewall.mode(c) != Firewall.OFF && Capture.ours(k) ? "Used by the firewall" : "On";
        }
        return "Off";
    }

    // ---- The flashlight ----

    private static boolean lit, watching;

    /** The camera with a light, or null. */
    static String lamp(Context c) {
        CameraManager m = c.getSystemService(CameraManager.class);
        try {
            for (String id : m.getCameraIdList()) {
                CameraCharacteristics k = m.getCameraCharacteristics(id);
                if (!Boolean.TRUE.equals(k.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)) || !Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(k.get(CameraCharacteristics.LENS_FACING))) continue;
                if (!watching) {   // it can also be switched in Android's own quick settings
                    watching = true;
                    m.registerTorchCallback(new CameraManager.TorchCallback() { @Override public void onTorchModeChanged(String i, boolean on) { if (i.equals(id)) lit = on; } }, new android.os.Handler(android.os.Looper.getMainLooper()));
                }
                return id;
            }
        } catch (CameraAccessException | RuntimeException e) { /* then there is none to offer */ }
        return null;
    }

    private static void lamp(Context c, String id, boolean on) {
        try { c.getSystemService(CameraManager.class).setTorchMode(id, on); lit = on; }
        catch (CameraAccessException | RuntimeException e) { Toast.makeText(c, "The light is in use by a camera app.", Toast.LENGTH_SHORT).show(); }
    }
}
