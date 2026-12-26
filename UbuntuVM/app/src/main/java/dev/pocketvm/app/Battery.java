package dev.pocketvm.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The phone's battery: the command vm-battery, and the files under /sys where Linux programs look for one (acpi, sensors, battery indicators).
 * Android's own broadcast keeps those files right while a machine runs, so nothing has to look again and again.
 */
final class Battery {
    /** The names that a PC's battery and charger have: many programs know no others. */
    private static final String BAT = "class/power_supply/BAT0/", AC = "class/power_supply/AC/", ZONE = "class/thermal/thermal_zone0/", CHIP = "class/hwmon/hwmon0/";
    private static final Map<String, String> WRITTEN = new HashMap<>();
    private static BroadcastReceiver watcher;
    private static long design = -1;

    private Battery() {}

    /** Everything Android tells. Unknown numbers are 0; amps are positive while charging. measured: whether the phone counts the charge itself, or it is worked out from the level. */
    private record State(int level, String status, String plug, String health, float temperature, int millivolts, long microamps, long charge, long full, boolean measured, int cycles, long toFull, long toEmpty, String technology) {
        static State of(Context c, Intent b) {
            BatteryManager m = c.getSystemService(BatteryManager.class);
            int s = b.getIntExtra(BatteryManager.EXTRA_STATUS, 0), plug = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0), level = 100 * b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) / Math.max(1, b.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
            String status = switch (s) { case BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"; case BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"; case BatteryManager.BATTERY_STATUS_FULL -> "Full"; case BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"; default -> "Unknown"; };
            String health = switch (b.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)) { case BatteryManager.BATTERY_HEALTH_GOOD -> "Good"; case BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"; case BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"; case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over voltage"; case BatteryManager.BATTERY_HEALTH_COLD -> "Cold"; case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "Unspecified failure"; default -> "Unknown"; };
            int volts = b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
            if (volts > 0 && volts < 100) volts *= 1000;   // a few phones tell volts
            // Phones disagree about the sign, and some tell milliamps although Android wants microamps. A number that no battery reaches in milliamps gives away which it is.
            long amps = Math.abs((long) property(m, BatteryManager.BATTERY_PROPERTY_CURRENT_NOW));
            boolean micro = Ubuntu.prefs(c).getBoolean("microamps", false);
            if (!micro && amps > 20_000) { micro = true; Ubuntu.prefs(c).edit().putBoolean("microamps", true).apply(); }
            if (!micro) amps *= 1000;
            if (s == BatteryManager.BATTERY_STATUS_DISCHARGING) amps = -amps;
            long charge = property(m, BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER), full = level < 20 ? 0 : charge * 100 / level;
            boolean measured = full >= 500_000;
            if (!measured) { full = design(c); charge = full * level / 100; }
            long toFull = s == BatteryManager.BATTERY_STATUS_CHARGING ? Math.max(0, m.computeChargeTimeRemaining()) : 0;
            return new State(level, status, plug == 0 ? "" : plug == BatteryManager.BATTERY_PLUGGED_AC ? "charger" : plug == BatteryManager.BATTERY_PLUGGED_USB ? "USB" : plug == BatteryManager.BATTERY_PLUGGED_WIRELESS ? "wireless" : "dock",
                    health, b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f, volts, amps, Math.max(0, charge), full, measured, Build.VERSION.SDK_INT < 34 ? 0 : Math.max(0, b.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, 0)),
                    toFull, amps < 0 && full > 0 ? charge * 3_600_000 / -amps : 0, b.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY));
        }

        private static int property(BatteryManager m, int id) { int v = m.getIntProperty(id); return v == Integer.MIN_VALUE ? 0 : v; }
    }

    /** What the battery held when it was new, in microamp hours. Android knows it for its statistics, but does not document how to ask. */
    private static synchronized long design(Context c) {
        if (design < 0) try {
            Class<?> p = Class.forName("com.android.internal.os.PowerProfile");
            design = Math.round(1000 * (double) p.getMethod("getBatteryCapacity").invoke(p.getConstructor(Context.class).newInstance(c)));
        } catch (ReflectiveOperationException | RuntimeException e) { design = 0; }
        return design;
    }

    static synchronized void watch(Context c) {
        if (watcher != null) return;
        watcher = new BroadcastReceiver() { @Override public void onReceive(Context x, Intent b) { publish(c, State.of(c, b)); } };
        c.registerReceiver(watcher, new IntentFilter(Intent.ACTION_BATTERY_CHANGED), null, Phone.worker());
    }

    static synchronized void unwatch(Context c) {
        if (watcher != null) c.unregisterReceiver(watcher);
        watcher = null;
    }

    private static void publish(Context c, State s) {
        Map<String, Object> bat = new LinkedHashMap<>(), ac = new LinkedHashMap<>();
        bat.put("type", "Battery");
        bat.put("status", s.status());
        bat.put("present", 1);
        bat.put("technology", s.technology() == null || s.technology().isEmpty() ? "Unknown" : s.technology());
        bat.put("capacity", s.level());
        bat.put("capacity_level", s.status().equals("Full") ? "Full" : s.level() <= 5 ? "Critical" : s.level() <= 15 ? "Low" : "Normal");
        bat.put("health", s.health());
        bat.put("temp", Math.round(s.temperature() * 10));
        bat.put("voltage_now", s.millivolts() * 1000L);
        bat.put("current_now", s.microamps());
        // Together or not at all: programs such as acpi work out the level from these two.
        bat.put("charge_now", s.full() > 0 ? s.charge() : null);
        bat.put("charge_full", s.full() > 0 ? s.full() : null);
        bat.put("charge_full_design", design(c) > 0 ? design(c) : null);
        bat.put("cycle_count", s.cycles() > 0 ? s.cycles() : null);
        bat.put("model_name", Build.MODEL);
        bat.put("manufacturer", Build.MANUFACTURER);
        ac.put("type", "Mains");   // whatever it is: programs only look for this one
        ac.put("online", s.plug().isEmpty() ? 0 : 1);
        supply(c, BAT, "BAT0", bat);
        supply(c, AC, "AC", ac);
        int milli = Math.round(s.temperature() * 1000);
        write(c, ZONE + "type", "acpitz");   // the name by which programs know the sensor for the machine as a whole
        write(c, ZONE + "temp", milli);
        write(c, CHIP + "name", "battery");
        write(c, CHIP + "temp1_label", "Battery");
        write(c, CHIP + "temp1_input", milli);
        write(c, CHIP + "in0_label", "Voltage");
        write(c, CHIP + "in0_input", s.millivolts());
        write(c, CHIP + "curr1_label", "Current");
        write(c, CHIP + "curr1_input", s.microamps() / 1000);
    }

    private static void supply(Context c, String folder, String name, Map<String, Object> values) {
        StringBuilder all = new StringBuilder("POWER_SUPPLY_NAME=" + name);
        values.forEach((k, v) -> {
            write(c, folder + k, v);
            if (v != null) all.append("\nPOWER_SUPPLY_").append(k.toUpperCase(Locale.ROOT)).append('=').append(v);
        });
        write(c, folder + "uevent", all);
    }

    /** Only what has changed goes to the phone's storage. null: the phone does not tell. */
    private static void write(Context c, String name, Object value) {
        if (value == null) { WRITTEN.remove(name); new java.io.File(Devices.sys(c), name).delete(); return; }
        String v = value.toString();
        if (!v.equals(WRITTEN.put(name, v))) Devices.write(c, name, v);
    }

    static int run(Bridge.Call c) throws IOException, JSONException {
        Intent b = c.app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null || !b.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) return c.fail("This phone does not tell about its battery.");
        State s = State.of(c.app, b);
        if (Phone.Words.of(c.args, "--json").has("--json")) {
            JSONObject o = new JSONObject().put("level", s.level()).put("status", s.status().toLowerCase(Locale.ROOT)).put("plugged", s.plug().isEmpty() ? JSONObject.NULL : s.plug()).put("health", s.health().toLowerCase(Locale.ROOT))
                    .put("temperature_c", Math.round(s.temperature() * 10) / 10.0).put("voltage_mv", s.millivolts()).put("current_ma", s.microamps() / 1000);
            if (s.measured()) o.put("charge_mah", s.charge() / 1000).put("full_mah", s.full() / 1000);
            if (design(c.app) > 0) o.put("design_mah", design(c.app) / 1000);
            if (s.cycles() > 0) o.put("cycles", s.cycles());
            if (s.toFull() > 0) o.put("seconds_to_full", s.toFull() / 1000);
            if (s.toEmpty() > 0) o.put("seconds_left", s.toEmpty() / 1000);
            c.print(o.put("technology", s.technology()).toString());
            return 0;
        }
        row(c, "level", s.level() + "%");
        row(c, "status", s.status().toLowerCase(Locale.ROOT) + (s.plug().isEmpty() ? "" : ", plugged in (" + s.plug() + ")"));
        if (s.toFull() > 0) row(c, "full in", time(s.toFull()));
        if (s.toEmpty() > 0) row(c, "lasts about", time(s.toEmpty()) + " at the present use");
        row(c, "temperature", s.temperature() + " C");
        row(c, "health", s.health().toLowerCase(Locale.ROOT));
        row(c, "voltage", String.format(Locale.US, "%.2f V", s.millivolts() / 1000f));
        if (s.microamps() != 0) row(c, "current", String.format(Locale.US, "%d mA, %.1f W", s.microamps() / 1000, Math.abs(s.microamps() / 1e6 * s.millivolts() / 1000)));
        if (s.measured()) row(c, "charge", s.charge() / 1000 + " of about " + s.full() / 1000 + " mAh");
        if (design(c.app) > 0) row(c, "when new", design(c.app) / 1000 + " mAh");
        if (s.cycles() > 0) row(c, "cycles", String.valueOf(s.cycles()));
        return 0;
    }

    private static void row(Bridge.Call c, String name, String value) throws IOException { c.print(String.format("%-13s %s", name + ":", value)); }

    static String time(long ms) { long m = Math.max(1, ms / 60_000); return m < 60 ? m + " min" : m / 60 + " h " + m % 60 + " min"; }
}
