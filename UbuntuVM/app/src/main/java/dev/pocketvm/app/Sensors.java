package dev.pocketvm.app;

import android.Manifest;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/** vm-sensors: what the phone feels. Sensors only run while a command is reading them. */
final class Sensors {
    static final String USAGE = """
            vm-sensors list     every sensor this phone has
            vm-sensors all      one value from each of them
            vm-sensors read NAME [-n COUNT] [-r RATE]
              -n   how many values (1); 0 goes on until Ctrl+C
              -r   how many per second (5)
              Names may be shortened: vm-sensors read acc
              "compass" tells the direction in degrees.
            --json works with all of them.""";
    private static final String COMPASS = "compass";
    private static final Map<String, String> SHORT = Map.of("magnetometer", "magnetic-field", "temperature", "ambient-temperature", "humidity", "relative-humidity", "steps", "step-counter", "barometer", "pressure");

    private Sensors() {}

    static int run(Bridge.Call c) throws Exception {
        Phone.Words w = Phone.Words.of(c.args, "-n= -r= --json");
        if (w.rest().isEmpty()) { c.print(USAGE); return 1; }
        if (!c.may("sensors")) return 1;
        Map<String, Sensor> all = all(c.app);
        return switch (w.word(0)) {
            case "list" -> list(c, all, w.has("--json"));
            case "all" -> read(c, all, 1, 5, w.has("--json"), true);
            case "read" -> {
                if (w.word(1).isEmpty()) yield c.fail("Which one? vm-sensors list shows their names.");
                String name = find(all, SHORT.getOrDefault(w.word(1), w.word(1)).toLowerCase(Locale.ROOT).replace('_', '-'));
                if (name == null) yield c.fail("This phone has no sensor named " + w.word(1) + ". vm-sensors list shows what it has.");
                if (name.startsWith("step-") && !Bridge.allowed(c.app, "the step counter", Manifest.permission.ACTIVITY_RECOGNITION)) yield c.fail("Android does not let the app count steps. Open the app and try again to allow it.");
                double rate = w.number("-r", 5);
                if (rate <= 0) yield c.fail("The rate has to be more than 0.");
                yield read(c, Map.of(name, all.get(name)), (int) w.number("-n", 1), rate, w.has("--json"), false);
            }
            default -> c.fail("vm-sensors knows list, all and read, and not " + w.word(0) + ".");
        };
    }

    /** One sensor of each kind, by the end of Android's name for the kind: "accelerometer", "magnetic-field". */
    private static Map<String, Sensor> all(Context c) {
        SensorManager m = c.getSystemService(SensorManager.class);
        Map<String, Sensor> all = new LinkedHashMap<>();
        for (Sensor s : m.getSensorList(Sensor.TYPE_ALL)) {
            if (s.getReportingMode() == Sensor.REPORTING_MODE_ONE_SHOT || s.getType() >= Sensor.TYPE_DEVICE_PRIVATE_BASE) continue;
            Sensor usual = m.getDefaultSensor(s.getType());
            all.putIfAbsent(s.getStringType().replaceFirst(".*\\.", "").replace('_', '-'), usual == null ? s : usual);
        }
        Sensor r = m.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (r != null) all.put(COMPASS, r);
        return all;
    }

    private static String find(Map<String, Sensor> all, String name) {
        if (all.containsKey(name)) return name;
        for (String n : all.keySet()) if (n.startsWith(name)) return n;
        for (String n : all.keySet()) if (n.contains(name)) return n;
        return null;
    }

    private static int list(Bridge.Call c, Map<String, Sensor> all, boolean json) throws IOException, JSONException {
        for (Map.Entry<String, Sensor> e : all.entrySet()) {
            Sensor s = e.getValue();
            if (json) c.print(new JSONObject().put("name", e.getKey()).put("chip", s.getName()).put("maker", s.getVendor()).put("unit", unit(e.getKey())).put("maximum", s.getMaximumRange()).put("resolution", s.getResolution())
                    .put("max_rate_hz", s.getMinDelay() > 0 ? 1_000_000 / s.getMinDelay() : 0).put("milliamps", s.getPower()).toString());
            else c.print(String.format("%-28s%s", e.getKey(), e.getKey().equals(COMPASS) ? "made from the others" : s.getName().trim()));
        }
        return 0;
    }

    private static String unit(String name) {
        return switch (name) {
            case "accelerometer", "accelerometer-uncalibrated", "gravity", "linear-acceleration" -> "m/s2";
            case "gyroscope", "gyroscope-uncalibrated" -> "rad/s";
            case "magnetic-field", "magnetic-field-uncalibrated" -> "uT";
            case "light" -> "lux";
            case "pressure" -> "hPa";
            case "proximity" -> "cm";
            case "ambient-temperature" -> "C";
            case "relative-humidity" -> "%";
            case "orientation", COMPASS, "hinge-angle" -> "degrees";
            case "step-counter" -> "steps since the phone started";
            default -> "";
        };
    }

    private static String[] parts(String name, int n) {
        if (name.equals(COMPASS) || name.equals("orientation")) return new String[]{"heading", "pitch", "roll"};
        return n == 1 ? new String[]{"value"} : new String[]{"x", "y", "z", "w"};
    }

    /** count: how many values of each. together: a table with one line for each sensor, for as long as it takes to hear from most of them. */
    private static int read(Bridge.Call c, Map<String, Sensor> which, int count, double rate, boolean json, boolean together) throws IOException, InterruptedException {
        SensorManager m = c.app.getSystemService(SensorManager.class);
        CountDownLatch done = new CountDownLatch(1), first = new CountDownLatch(1);
        Map<String, Integer> seen = new LinkedHashMap<>();
        HandlerThread t = new HandlerThread("sensors");   // its own: a slow reader must hold up nobody else
        t.start();
        List<SensorEventListener> listeners = new java.util.ArrayList<>();
        try {
            for (Map.Entry<String, Sensor> e : which.entrySet()) {
                String name = e.getKey();
                long[] next = {0};
                SensorEventListener l = new SensorEventListener() {
                    @Override public void onSensorChanged(SensorEvent v) {
                        if (!(Math.abs(v.values[0]) < 1e9)) return;   // some report nonsense until they have measured something
                        int n = seen.getOrDefault(name, 0);
                        if (count > 0 && n >= count || v.timestamp < next[0]) return;   // many sensors are faster than they were asked to be
                        next[0] = v.timestamp + (long) (0.9e9 / rate);
                        seen.put(name, n + 1);
                        first.countDown();
                        try { c.print(line(name, v, json, together)); } catch (IOException | JSONException x) { done.countDown(); }
                        if (seen.size() == which.size() && count > 0 && n + 1 >= count) done.countDown();
                    }
                    @Override public void onAccuracyChanged(Sensor s, int a) { }
                };
                listeners.add(l);
                m.registerListener(l, e.getValue(), (int) Math.max(1, Math.min(1_000_000, 1_000_000 / rate)), new Handler(t.getLooper()));
            }
            if (together) { c.await(done, 2500); return 0; }
            if (!c.await(first, 5000)) return c.fail("This sensor says nothing at the moment." + (VmService.front == null ? " Android stops some sensors while the app is in the background: open the app and try again." : " Some only speak when something changes: move the phone, or cover it."));
            c.await(done, 0);
            return 0;
        } finally {
            for (SensorEventListener l : listeners) m.unregisterListener(l);
            t.quitSafely();
        }
    }

    private static String line(String name, SensorEvent e, boolean json, boolean named) throws JSONException {
        float[] v = e.values;
        if (name.equals(COMPASS)) {
            float[] r = new float[9], o = new float[3];
            SensorManager.getRotationMatrixFromVector(r, v.length > 4 ? java.util.Arrays.copyOf(v, 4) : v);
            SensorManager.getOrientation(r, o);
            v = new float[]{(float) (Math.toDegrees(o[0]) + 360) % 360, (float) Math.toDegrees(o[1]), (float) Math.toDegrees(o[2])};
        }
        int n = switch (name) { case "light", "pressure", "proximity", "ambient-temperature", "relative-humidity", "step-counter", "hinge-angle", "heart-rate" -> 1; case "rotation-vector", "game-rotation-vector", "geomagnetic-rotation-vector" -> Math.min(4, v.length); default -> Math.min(3, v.length); };
        String[] p = parts(name, n);
        if (json) {
            JSONObject o = new JSONObject().put("sensor", name).put("time", System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() - e.timestamp) / 1_000_000);
            for (int i = 0; i < n; i++) o.put(p[i], Math.round(v[i] * 1e4) / 1e4);
            return o.toString();
        }
        StringBuilder s = new StringBuilder(named ? String.format("%-28s", name) : "");
        for (int i = 0; i < n; i++) s.append(n == 1 ? "" : p[i] + " ").append(String.format(Locale.US, n == 1 ? "%.2f" : "%-8.2f", v[i])).append(' ');
        if (name.equals(COMPASS)) s.append(new String[]{"N", "NE", "E", "SE", "S", "SW", "W", "NW"}[Math.round(v[0] / 45) % 8]);
        else s.append(unit(name));
        return s.toString().stripTrailing();
    }
}
