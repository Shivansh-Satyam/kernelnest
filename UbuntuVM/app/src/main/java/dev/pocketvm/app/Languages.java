package dev.pocketvm.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.system.ErrnoException;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** The programming languages that the app knows: assets/languages.json, read once. Installing them is done by assets/vm-lang.sh in a machine, running by assets/vm-run.sh. */
final class Languages {
    /** A program to start from. */
    record Sample(String name, String file, String text) {}
    /** What colours the words of a program. {@code markup} is for HTML. */
    record Lex(String[] line, String[][] block, String[] strings, String[] keywords, String[] types, String[] constants, boolean ignoresCase, boolean markup) {}

    /**
     * One language. {@code load} and {@code size} are MB, and rough: vm-lang knows better. {@code repl}, {@code libs} and {@code error} are null where there is none.
     * {@code error} is a pattern that finds places in messages: group 1 is the file, 2 the line, 3 the column if there is one. {@code addon} is the language that this one only adds to.
     */
    record Language(String id, String name, String badge, int colour, List<String> exts, List<String> names, String group, String about, int load, int size,
                    boolean preview, String addon, Sample sample, List<Sample> more, String repl, String libHint, String error, String indent, Lex lex, JSONObject lexJson) {
        Drawable badge(Context c, int sizeDp) { return new Badge(badge, colour, Math.round(sizeDp * c.getResources().getDisplayMetrics().density)); }
        /** A name for a new file in this language. */
        String ending() { return exts.isEmpty() ? "" : "." + exts.get(0); }
    }

    private static final String SHARE = "usr/local/share/virtual-machine/";
    private static volatile List<Language> all;

    private Languages() {}

    /** All of them, best first. The first call reads the file, which takes a few hundredths of a second. */
    static List<Language> all(Context c) {
        List<Language> l = all;
        if (l != null) return l;
        synchronized (Languages.class) {
            if (all == null) try { all = read(c); } catch (IOException | JSONException e) { throw new IllegalStateException(e); }   // it comes with the app
            return all;
        }
    }

    static Language of(Context c, String id) {
        for (Language l : all(c)) if (l.id.equals(id)) return l;
        return null;
    }

    /** The same for screens that have called {@link #all} before. */
    static Language of(File f) { return all == null ? null : of(null, f); }

    /** The language of a file, by its name, by its first line, or by a look inside where two languages share an ending. Null for everything else. */
    static Language of(Context c, File f) {
        String name = f.getName(), ext = name.substring(name.lastIndexOf('.') + 1);
        for (Language l : all(c)) if (l.names.contains(name)) return l;
        if (name.indexOf('.') < 0) return byFirstLine(c, head(f));
        if (ext.equals("m") && Pattern.compile("(?m)^\\s*(#import|#include|@interface|@implementation|int main)").matcher(head(f)).find()) return of(c, "objectivec");
        if (ext.equals("pl")) {
            String s = head(f);
            if (Pattern.compile("(?m)^([a-z]\\w*(\\(.*\\))?\\s*(:-|\\.\\s*$)|:-)").matcher(s).find() && !Pattern.compile("(?m)^(use|my|#!.*perl)").matcher(s).find()) return of(c, "prolog");
        }
        for (Language l : all(c)) if (l.exts.contains(ext)) return l;   // .R and .r, .S and .s are listed both
        ext = ext.toLowerCase(Locale.ROOT);
        for (Language l : all(c)) if (l.exts.contains(ext)) return l;
        return null;
    }

    private static Language byFirstLine(Context c, String text) {
        if (!text.startsWith("#!")) return null;
        String line = text.substring(2).split("\n", 2)[0].trim();
        String[] words = line.split("\\s+");
        String program = words[0].endsWith("/env") && words.length > 1 ? words[1] : words[0];
        program = program.substring(program.lastIndexOf('/') + 1).replaceAll("[\\d.]+$", "");
        return of(c, switch (program) {
            case "sh", "bash", "dash", "ash" -> "bash";
            case "node", "nodejs" -> "javascript";
            case "Rscript" -> "r";
            case "gawk", "awk" -> "awk";
            case "escript" -> "erlang";
            case "tclsh", "wish" -> "tcl";
            case "swipl" -> "prolog";
            case "guile" -> "scheme";
            case "sbcl" -> "lisp";
            default -> program;
        });
    }

    private static String head(File f) {
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            byte[] b = new byte[(int) Math.min(4096, in.length())];
            in.readFully(b);
            return new String(b, StandardCharsets.UTF_8);
        } catch (IOException e) { return ""; }
    }

    private static String asset(Context c, String name) throws IOException {
        try (InputStream in = c.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return out.toString("UTF-8");
        }
    }

    private static List<Language> read(Context c) throws IOException, JSONException {
        JSONArray a = new JSONArray(asset(c, "languages.json"));
        List<Language> l = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i), x = o.has("lex") ? o.getJSONObject("lex") : lex(a, o.getString("addon")), libs = o.optJSONObject("libs"), s = o.getJSONObject("sample");
            List<Sample> more = new ArrayList<>();
            JSONArray m = o.optJSONArray("more"), b = x.getJSONArray("block");
            for (int k = 0; m != null && k < m.length(); k++) more.add(new Sample(m.getJSONObject(k).getString("name"), m.getJSONObject(k).getString("file"), m.getJSONObject(k).getString("text")));
            String[][] block = new String[b.length()][];
            for (int k = 0; k < block.length; k++) block[k] = strings(b.getJSONArray(k)).toArray(new String[0]);
            l.add(new Language(o.getString("id"), o.getString("name"), o.getString("badge"), Color.parseColor(o.getString("colour")), strings(o.getJSONArray("exts")), strings(o.getJSONArray("names")),
                    o.getString("group"), o.getString("about"), o.optInt("load"), o.optInt("size"), o.optBoolean("preview"), empty(o.optString("addon")),
                    new Sample("First steps", s.getString("name"), s.getString("text")), more, empty(o.optString("repl")), libs == null ? null : libs.getString("hint"),
                    empty(o.optString("error")), o.getString("indent"),
                    new Lex(strings(x.getJSONArray("line")).toArray(new String[0]), block, strings(x.getJSONArray("strings")).toArray(new String[0]), words(x, "keywords"), words(x, "types"), words(x, "constants"),
                            !x.getBoolean("case"), x.optBoolean("markup")), x));
        }
        return List.copyOf(l);
    }

    /** An add-on, such as Python's packages for data, is coloured like the language it belongs to. */
    private static JSONObject lex(JSONArray all, String id) throws JSONException {
        for (int i = 0; i < all.length(); i++) if (all.getJSONObject(i).getString("id").equals(id)) return all.getJSONObject(i).getJSONObject("lex");
        throw new JSONException("no colours for " + id);
    }

    private static String empty(String s) { return s.isEmpty() ? null : s; }
    private static String[] words(JSONObject o, String key) throws JSONException { String s = o.getString(key).trim(); return s.isEmpty() ? new String[0] : s.split(" +"); }
    private static List<String> strings(JSONArray a) throws JSONException {
        List<String> l = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) l.add(a.getString(i));
        return l;
    }

    /** Puts what vm-lang and vm-run need into a machine, at every start like all of the app's scripts. The samples also serve as a test after an installation. */
    static void install(Context c, File root) throws IOException, ErrnoException {
        Ubuntu.script(c, root, "vm-lang", "vm-lang");
        Ubuntu.script(c, root, "vm-run", "vm-run");
        File share = new File(root, SHARE), stamp = new File(share, "samples/.version");
        String version = String.valueOf(new File(c.getApplicationInfo().sourceDir).lastModified());
        if (stamp.exists() && new String(Files.readAllBytes(stamp.toPath()), StandardCharsets.UTF_8).equals(version)) return;
        copy(c, "lang/vm_pictures.py", new File(share, "python/vm_pictures.py"));
        copy(c, "lang/vm_run.m", new File(share, "octave/vm_run.m"));
        copy(c, "lang/vm-run.lisp", new File(share, "lisp/vm-run.lisp"));
        try { Ubuntu.write(root, SHARE + "languages.tsv", table(c, root)); } catch (JSONException e) { throw new IOException(e); }
        Ubuntu.write(root, SHARE + "samples/.version", version);
    }

    private static void copy(Context c, String asset, File to) throws IOException {
        to.getParentFile().mkdirs();
        try (InputStream in = c.getAssets().open(asset)) { Files.copy(in, to.toPath(), StandardCopyOption.REPLACE_EXISTING); }
    }

    /** The part of languages.json that vm-lang needs, one line per language with tabs between, because a new machine has nothing that reads JSON. An empty field is a dash. */
    private static String table(Context c, File root) throws IOException, JSONException {
        JSONArray all = new JSONArray(asset(c, "languages.json"));
        StringBuilder t = new StringBuilder();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.getJSONObject(i), libs = o.optJSONObject("libs"), sample = o.getJSONObject("sample"), archive = o.optJSONObject("archive");
            String id = o.getString("id"), arch = Ubuntu.arm(c) ? "arm64" : "amd64";
            Ubuntu.write(root, SHARE + "samples/" + id + "/" + sample.getString("name"), sample.getString("text"));
            JSONObject from = archive == null ? null : archive.optJSONObject(archive.has("all") ? "all" : arch);
            boolean native_ = archive != null && !archive.has("all") && !archive.optBoolean("static");
            String[] fields = {id, o.getString("name"), o.getString("check"), o.optInt("load") + "", o.optInt("size") + "", packages(o.getJSONObject("packages")),
                    libs == null ? "" : libs.getString("get"), libs == null || !libs.has("needs") ? "" : packages(libs.getJSONObject("needs")),
                    archive == null ? "" : archive.getString("version"), archive == null ? "" : archive.getString("dir"),
                    archive == null ? "" : String.join(" ", strings(archive.getJSONArray("links"))), native_ ? "glibc" : "",
                    from == null ? "" : from.getString("url"), from == null ? "" : from.getString("sha256"), from == null ? "" : from.optString("bytes"),
                    sample.getString("name"), o.optString("input", "Sam\n7\n").replace("\n", "\\n"), o.optBoolean("preview") ? "preview" : ""};
            for (int k = 0; k < fields.length; k++) t.append(k == 0 ? "" : "\t").append(fields[k].isEmpty() ? "-" : fields[k]);
            t.append('\n');
        }
        return t.toString();
    }

    /** For example "apt=gcc libc6-dev;apk=gcc musl-dev;". */
    private static String packages(JSONObject o) throws JSONException {
        StringBuilder s = new StringBuilder();
        for (Iterator<String> i = o.keys(); i.hasNext(); ) { String k = i.next(); s.append(k).append('=').append(String.join(" ", strings(o.getJSONArray(k)))).append(';'); }
        return s.toString();
    }

    /** A rounded square in the language's colour with a few letters in it. */
    private static final class Badge extends Drawable {
        private final String text;
        private final int size;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), letters = new Paint(Paint.ANTI_ALIAS_FLAG);

        Badge(String text, int colour, int size) {
            this.text = text;
            this.size = size;
            paint.setColor(colour);
            // White letters, or dark ones where the colour is too bright for them.
            letters.setColor(Color.luminance(colour) > 0.45f ? 0xFF1B1D22 : 0xFFFFFFFF);
            letters.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            letters.setTextAlign(Paint.Align.CENTER);
        }

        @Override public void draw(Canvas c) {
            RectF r = new RectF(getBounds());
            c.drawRoundRect(r, r.width() * 0.26f, r.width() * 0.26f, paint);
            letters.setTextSize(r.height() * 0.46f);
            float wide = letters.measureText(text), room = r.width() * 0.76f;
            if (wide > room) letters.setTextSize(letters.getTextSize() * room / wide);
            c.drawText(text, r.centerX(), r.centerY() - (letters.ascent() + letters.descent()) / 2, letters);
        }

        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
        @Override public void setAlpha(int a) { paint.setAlpha(a); letters.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter f) { paint.setColorFilter(f); letters.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
