package dev.pocketvm.app;

import android.Manifest;
import android.content.pm.ServiceInfo;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.OnNmeaMessageListener;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;

/** vm-location: where the phone is, and the lines of its satellite receiver for programs that expect a GPS mouse. */
final class Gps {
    static final String USAGE = """
            vm-location [-n COUNT] [-t SECONDS] [--json]
              Where the phone is.
              -n       how many positions, one a second (1); 0 goes on until Ctrl+C
              -t       how long to wait for the first one (60)
              --last   only what the phone already knows, without GPS
            vm-location satellites [-t SECONDS] [--json]
              The satellites in view and how well they are heard.
            vm-location --nmea
              The receiver's own lines until Ctrl+C, for gpsd, kismet and maps:
                mkfifo /tmp/gps
                vm-location --nmea > /tmp/gps &
                gpsd -n /tmp/gps""";
    private static final String FINE = Manifest.permission.ACCESS_FINE_LOCATION, COARSE = Manifest.permission.ACCESS_COARSE_LOCATION;
    private static final String BEHIND = "Android gave no position. It often tells none to an app in the background: open the app and try again.";

    private Gps() {}

    static int run(Bridge.Call c) throws Exception {
        Phone.Words w = Phone.Words.of(c.args, "-n= -t= --json --nmea --last");
        boolean nmea = w.has("--nmea"), sky = w.word(0).equals("satellites"), json = w.has("--json");
        if (!w.rest().isEmpty() && !sky) return c.fail("vm-location does not know " + w.word(0) + ". Add --help to see what it can do.");
        if (nmea || sky ? !Phone.may(c, "location", new String[]{FINE}) : !Phone.may(c, "location", new String[]{FINE}, new String[]{COARSE})) return 1;
        LocationManager m = c.app.getSystemService(LocationManager.class);
        if (m == null) return c.fail("This phone cannot tell where it is.");
        if (!on(c, m)) return 1;
        boolean fine = Bridge.has(c.app, FINE);
        if (!fine) c.error("Android only gives the approximate position. To get the exact one, allow \"precise location\" for this app in Android's settings.");
        List<String> from = new ArrayList<>();
        // The satellites are the most exact; the others answer sooner and also indoors.
        for (String p : new String[]{LocationManager.GPS_PROVIDER, "fused", LocationManager.NETWORK_PROVIDER}) if ((fine || !p.equals(LocationManager.GPS_PROVIDER)) && m.getAllProviders().contains(p) && m.isProviderEnabled(p)) from.add(p);
        if (w.has("--last")) return last(c, m, from, json, null) ? 0 : c.fail(VmService.front == null ? BEHIND : "The phone does not know a position yet.");
        if ((nmea || sky) && !from.contains(LocationManager.GPS_PROVIDER)) return c.fail("This phone has no satellite receiver.");
        VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, true);
        HandlerThread t = new HandlerThread("location");
        t.start();
        try {
            Handler h = new Handler(t.getLooper());
            if (sky) return satellites(c, m, h, (long) (w.number("-t", 10) * 1000), json);
            if (nmea) return lines(c, m, h);
            return positions(c, m, h, from, (int) w.number("-n", 1), (long) (w.number("-t", 60) * 1000), json);
        } finally {
            t.quitSafely();
            VmService.use(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, false);
        }
    }

    /** Whether the phone's own switch for location is on. Searching for Bluetooth and Wi-Fi devices needs it, too. */
    static boolean on(Bridge.Call c, LocationManager m) throws IOException {
        if (m != null && m.isLocationEnabled()) return true;
        c.error("Location is switched off on this phone. Swipe down from the top of the screen, switch on Location, and try again.");
        return false;
    }

    private static int positions(Bridge.Call c, LocationManager m, Handler h, List<String> from, int count, long wait, boolean json) throws Exception {
        if (from.isEmpty()) return c.fail("Android has switched off everything that could tell the position. Look under Location in Android's settings.");
        CountDownLatch first = new CountDownLatch(1), done = new CountDownLatch(1);
        Location[] best = {null};
        long[] satellites = {0};
        int[] n = {0};
        LocationListener l = p -> {
            boolean sky = LocationManager.GPS_PROVIDER.equals(p.getProvider());
            if (sky) satellites[0] = SystemClock.elapsedRealtime();
            if (count == 1) {
                if (best[0] == null || p.getAccuracy() <= best[0].getAccuracy()) best[0] = p;
                first.countDown();
                if (p.hasAccuracy() && p.getAccuracy() <= 50) done.countDown();   // good enough to stop looking
                return;
            }
            // While the satellites answer, the others would only make the position jump.
            if (!sky && SystemClock.elapsedRealtime() - satellites[0] < 10_000 || count > 0 && n[0] >= count) return;
            n[0]++;
            try { c.print(json ? json(p) : line(p)); } catch (IOException | JSONException e) { done.countDown(); }
            first.countDown();
            if (n[0] == count) done.countDown();
        };
        try {
            for (String p : from) m.requestLocationUpdates(p, 1000, 0, h::post, l);
            if (!c.await(first, wait)) {
                c.error(VmService.front == null ? BEHIND : "No position yet. GPS needs a view of the sky, and the first time it can take some minutes.");
                return count == 1 && last(c, m, from, json, "This is the last position the phone knew.") ? 0 : 1;
            }
            c.await(done, count == 1 ? 10_000 : 0);   // a rough position is a start, but a better one may be seconds away
        } finally { m.removeUpdates(l); }
        if (count == 1) if (json) c.print(json(best[0])); else page(c, best[0]);
        return 0;
    }

    /** first: what to say before the position, if there is one. */
    private static boolean last(Bridge.Call c, LocationManager m, List<String> from, boolean json, String first) throws IOException, JSONException {
        Location best = null;
        for (String p : from) {
            Location l = m.getLastKnownLocation(p);
            if (l != null && (best == null || l.getElapsedRealtimeNanos() > best.getElapsedRealtimeNanos())) best = l;
        }
        if (best == null) return false;
        if (first != null) c.error(first);
        if (json) { c.print(json(best)); return true; }
        page(c, best);
        c.print("Age:        " + Battery.time((SystemClock.elapsedRealtimeNanos() - best.getElapsedRealtimeNanos()) / 1_000_000));
        return true;
    }

    private static void page(Bridge.Call c, Location l) throws IOException {
        String at = String.format(Locale.US, "%.6f,%.6f", l.getLatitude(), l.getLongitude());
        c.print(String.format(Locale.US, "Latitude:   %.6f\nLongitude:  %.6f", l.getLatitude(), l.getLongitude()));
        if (l.hasAccuracy()) c.print(String.format(Locale.US, "Accuracy:   %.0f m", l.getAccuracy()));
        if (l.hasAltitude()) c.print(String.format(Locale.US, "Altitude:   %.0f m", l.getAltitude()));
        if (l.hasSpeed() && l.getSpeed() > 0.3) c.print(String.format(Locale.US, "Speed:      %.1f km/h", l.getSpeed() * 3.6) + (l.hasBearing() ? String.format(Locale.US, ", heading %.0f degrees", l.getBearing()) : ""));
        c.print("Time:       " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(l.getTime())) + ", from " + (LocationManager.GPS_PROVIDER.equals(l.getProvider()) ? "satellites" : LocationManager.NETWORK_PROVIDER.equals(l.getProvider()) ? "networks nearby" : "all sources"));
        c.print("Map:        vm-open geo:" + at);
    }

    private static String line(Location l) {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(l.getTime())) + String.format(Locale.US, "  %.6f  %.6f", l.getLatitude(), l.getLongitude()) + (l.hasAccuracy() ? String.format(Locale.US, "  +-%.0f m", l.getAccuracy()) : "") + (l.hasSpeed() ? String.format(Locale.US, "  %.1f km/h", l.getSpeed() * 3.6) : "");
    }

    private static String json(Location l) throws JSONException {
        JSONObject o = new JSONObject().put("latitude", l.getLatitude()).put("longitude", l.getLongitude());
        if (l.hasAccuracy()) o.put("accuracy_m", round(l.getAccuracy()));
        if (l.hasAltitude()) o.put("altitude_m", round(l.getAltitude()));
        if (l.hasSpeed()) o.put("speed_ms", round(l.getSpeed()));
        if (l.hasBearing()) o.put("bearing", round(l.getBearing()));
        return o.put("time", l.getTime()).put("age_s", (SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1_000_000_000).put("source", l.getProvider()).toString();
    }

    private static double round(double v) { return Math.round(v * 100) / 100.0; }

    // ---- For programs that expect a GPS receiver ----

    private static int lines(Bridge.Call c, LocationManager m, Handler h) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        long[] own = {0};
        OnNmeaMessageListener raw = (text, time) -> { own[0] = SystemClock.elapsedRealtime(); send(c, done, text); };
        // Some phones keep the receiver's own lines to themselves. Then the position is put into the same words.
        LocationListener l = p -> { if (SystemClock.elapsedRealtime() - own[0] > 3000) send(c, done, sentences(p)); };
        c.error("Listening to the satellites. Ctrl+C ends it.");
        try {
            m.addNmeaListener(h::post, raw);
            m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, h::post, l);
            c.await(done, 0);
        } finally { m.removeNmeaListener(raw); m.removeUpdates(l); }
        return 0;
    }

    private static void send(Bridge.Call c, CountDownLatch done, String text) {
        byte[] b = text.getBytes(StandardCharsets.US_ASCII);
        try { c.write(b, 0, b.length); } catch (IOException e) { done.countDown(); }
    }

    /** The two sentences that every program understands: GGA and RMC. */
    static String sentences(Location l) {
        SimpleDateFormat time = new SimpleDateFormat("HHmmss.SS", Locale.US), day = new SimpleDateFormat("ddMMyy", Locale.US);
        time.setTimeZone(TimeZone.getTimeZone("UTC"));
        day.setTimeZone(TimeZone.getTimeZone("UTC"));
        Date d = new Date(l.getTime());
        String clock = time.format(d).substring(0, 9), at = angle(l.getLatitude(), 2) + "," + (l.getLatitude() < 0 ? "S" : "N") + "," + angle(l.getLongitude(), 3) + "," + (l.getLongitude() < 0 ? "W" : "E");
        return sum(String.format(Locale.US, "GPGGA,%s,%s,1,%02d,%.1f,%.1f,M,0.0,M,,", clock, at, l.getExtras() == null ? 0 : l.getExtras().getInt("satellites"), Math.max(0.5, l.getAccuracy() / 5), l.getAltitude()))
                + sum(String.format(Locale.US, "GPRMC,%s,A,%s,%.1f,%.1f,%s,,,A", clock, at, l.getSpeed() * 1.943844, l.getBearing(), day.format(d)));
    }

    /** Degrees and minutes without a space between: 28.6 is 2836.0000. */
    private static String angle(double v, int digits) {
        double a = Math.abs(v), minutes = Math.round((a - Math.floor(a)) * 600_000) / 10_000.0;
        int whole = (int) a;
        if (minutes >= 60) { minutes = 0; whole++; }
        return String.format(Locale.US, "%0" + digits + "d%07.4f", whole, minutes);
    }

    private static String sum(String s) { int x = 0; for (char ch : s.toCharArray()) x ^= ch; return String.format("$%s*%02X\r\n", s, x); }

    private static int satellites(Bridge.Call c, LocationManager m, Handler h, long wait, boolean json) throws Exception {
        GnssStatus[] last = {null};
        GnssStatus.Callback k = new GnssStatus.Callback() { @Override public void onSatelliteStatusChanged(GnssStatus s) { last[0] = s; } };
        LocationListener l = p -> { };
        try {
            m.registerGnssStatusCallback(h::post, k);
            m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, h::post, l);
            c.await(new CountDownLatch(1), wait);
        } finally { m.unregisterGnssStatusCallback(k); m.removeUpdates(l); }
        GnssStatus s = last[0];
        if (s == null || s.getSatelliteCount() == 0) return c.fail("No satellites are in view. GPS needs a view of the sky.");
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < s.getSatelliteCount(); i++) order.add(i);
        order.sort((a, b) -> Float.compare(s.getCn0DbHz(b), s.getCn0DbHz(a)));
        int used = 0;
        for (int i : order) {
            if (s.usedInFix(i)) used++;
            String system = switch (s.getConstellationType(i)) { case GnssStatus.CONSTELLATION_GPS -> "GPS"; case GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"; case GnssStatus.CONSTELLATION_BEIDOU -> "BeiDou"; case GnssStatus.CONSTELLATION_GALILEO -> "Galileo"; case GnssStatus.CONSTELLATION_QZSS -> "QZSS"; case GnssStatus.CONSTELLATION_IRNSS -> "NavIC"; case GnssStatus.CONSTELLATION_SBAS -> "SBAS"; default -> "other"; };
            if (json) c.print(new JSONObject().put("system", system).put("number", s.getSvid(i)).put("signal_dbhz", round(s.getCn0DbHz(i))).put("elevation", round(s.getElevationDegrees(i))).put("azimuth", round(s.getAzimuthDegrees(i))).put("used", s.usedInFix(i)).toString());
            else c.print(String.format(Locale.US, "%-8s%4d  %4.1f dB  %-10s%s", system, s.getSvid(i), s.getCn0DbHz(i), "#".repeat(Math.max(0, Math.min(10, Math.round(s.getCn0DbHz(i) / 5)))), s.usedInFix(i) ? "used" : ""));
        }
        if (!json) c.print(order.size() + " in view, " + used + " used for the position");
        return 0;
    }
}
