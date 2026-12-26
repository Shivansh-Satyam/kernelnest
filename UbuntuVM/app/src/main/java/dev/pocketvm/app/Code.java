package dev.pocketvm.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.MimeTypeMap;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** The user's own code: where it is, and everything that happens to its files. Every machine sees the same folder as /root/code. */
final class Code {
    static final String GUEST = "/root/code";
    private static final int LARGEST = 2_000_000, RECENT = 12;
    /** File work, one thing after the other, so that a file is never read while it is being written. */
    static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> new Thread(r, "code-files"));
    private static final Map<String, Lex> LEX = new HashMap<>();

    /** A reason that can be shown to the user as it is. */
    static final class Refused extends IOException { Refused(String why) { super(why); } }

    private Code() {}

    static File folder(Context c) {
        File f = new File(c.getFilesDir(), "code");
        f.mkdirs();
        return f;
    }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("code", Context.MODE_PRIVATE); }

    /** Opens the editor, with this file or with what was open last. */
    static void open(Activity a, File file) { a.startActivity(new Intent(a, CodeActivity.class).putExtra("file", file == null ? null : file.getPath())); }

    /** Whether a file is one of the user's own: the editor can be started by other apps, which must not reach anything else. */
    static boolean inside(Context c, File f) { return own(c, f) != null; }

    /** The same file under the name that the editor uses for it, because Android has two for each folder; null if it is not the user's own. */
    static File own(Context c, File f) {
        try {
            String real = f.getCanonicalPath(), root = folder(c).getCanonicalPath() + "/";
            return real.startsWith(root) ? new File(folder(c), real.substring(root.length())) : null;
        } catch (IOException e) { return null; }
    }

    /** The place of a file as programs in the machine see it. */
    static String guest(Context c, File f) { return GUEST + f.getPath().substring(folder(c).getPath().length()); }

    // ---- What was open ----

    static List<File> recent(Context c) {
        List<File> l = new ArrayList<>();
        for (String s : prefs(c).getString("recent", "").split("\n")) if (!s.isEmpty() && new File(s).isFile()) l.add(new File(s));
        return l;
    }

    static void used(Context c, File f) {
        List<String> l = new ArrayList<>(Arrays.asList(prefs(c).getString("recent", "").split("\n")));
        l.remove(f.getPath());
        l.add(0, f.getPath());
        prefs(c).edit().putString("recent", String.join("\n", l.subList(0, Math.min(l.size(), RECENT)))).apply();
    }

    // ---- Reading and writing ----

    static String read(File f) throws IOException {
        if (f.length() > LARGEST) throw new Refused(f.getName() + " is larger than 2 MB. The editor is made for code.");
        return text(Files.readAllBytes(f.toPath()), f.getName());
    }

    private static String text(byte[] b, String name) throws IOException {
        for (int i = 0; i < Math.min(b.length, 8000); i++) if (b[i] == 0) throw new Refused(name + " is not a text file, so the editor cannot show it.");
        try { return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString(); }
        catch (CharacterCodingException e) { throw new Refused(name + " uses an old kind of text encoding. Opening it here would damage it."); }
    }

    /** Writes a new file and then puts it in the place of the old one, so that there is always a whole one. */
    static void write(File f, String text) throws IOException {
        File to = f.getCanonicalFile(), part = new File(to.getParentFile(), "." + to.getName() + ".saving");
        boolean runs = to.canExecute();
        try (FileOutputStream o = new FileOutputStream(part)) { o.write(text.getBytes(StandardCharsets.UTF_8)); o.getFD().sync(); }
        if (runs) part.setExecutable(true, false);
        Files.move(part.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** What is wrong with a name for a file, or null. */
    static String wrong(File in, String name) {
        if (name.isBlank()) return "Give it a name.";
        if (name.contains("/") || name.contains("\0") || name.equals(".") || name.equals("..") || name.length() > 120) return "A name cannot contain / or be longer than 120 characters.";
        return new File(in, name).exists() ? "There is already something called " + name + "." : null;
    }

    /** A name that is still free: hello.py, hello2.py... */
    static File free(File in, String name) {
        int dot = name.lastIndexOf('.');
        String a = dot > 0 ? name.substring(0, dot) : name, b = dot > 0 ? name.substring(dot) : "";
        File f = new File(in, name);
        for (int i = 2; f.exists(); i++) f = new File(in, a + i + b);
        return f;
    }

    static void copy(File from, File to) throws IOException {
        if (!from.isDirectory()) { Files.copy(from.toPath(), to.toPath(), StandardCopyOption.COPY_ATTRIBUTES); return; }
        if (!to.mkdirs()) throw new IOException("Cannot make " + to.getName());
        File[] all = from.listFiles();
        if (all != null) for (File f : all) copy(f, new File(to, f.getName()));
    }

    /** Puts something aside, so that it can come back. */
    static File trash(Context c, File f) throws IOException {
        File bin = new File(c.getFilesDir(), "code-trash/" + System.currentTimeMillis());
        bin.mkdirs();
        File to = new File(bin, f.getName());
        Files.move(f.toPath(), to.toPath());
        return to;
    }

    /** What was deleted some time ago really goes. */
    static void emptyTrash(Context c) {
        File[] all = new File(c.getFilesDir(), "code-trash").listFiles();
        if (all != null) for (File f : all) try { if (System.currentTimeMillis() - Long.parseLong(f.getName()) > 600_000) Ubuntu.delete(f); } catch (IOException | NumberFormatException e) { /* the next time */ }
    }

    // ---- From and to other apps ----

    /** Copies what another app or the file picker offers into a folder. An archive becomes a folder. */
    static File take(Context c, Uri from, File into) throws IOException {
        if (!ContentResolver.SCHEME_CONTENT.equals(from.getScheme())) throw new Refused("This kind of link cannot be opened.");
        String name = "file.txt";
        try (Cursor q = c.getContentResolver().query(from, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) { if (q != null && q.moveToFirst() && q.getString(0) != null) name = q.getString(0); }
        catch (RuntimeException e) { /* then without its name */ }
        name = name.replaceAll("[/\\x00-\\x1f]", "_");
        if (name.isBlank() || name.startsWith("..")) name = "file.txt";
        try (InputStream in = c.getContentResolver().openInputStream(from)) {
            if (in == null) throw new Refused("The file could not be read.");
            if (name.toLowerCase(Locale.ROOT).endsWith(".zip")) return unpack(in, free(into, name.substring(0, name.length() - 4)));
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[65536];
            for (int n; (n = in.read(b)) > 0; ) { o.write(b, 0, n); if (o.size() > LARGEST * 10) throw new Refused(name + " is too large for a code folder."); }
            File to = free(into, name);
            Files.write(to.toPath(), o.toByteArray());
            return to;
        } catch (SecurityException e) { throw new Refused("The other app did not allow reading this file."); }
    }

    private static File unpack(InputStream from, File into) throws IOException {
        long total = 0;
        if (!into.mkdirs()) throw new IOException("Cannot make " + into.getName());
        String root = into.getCanonicalPath() + "/";
        try (ZipInputStream in = new ZipInputStream(from)) {
            byte[] b = new byte[65536];
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                File f = new File(into, e.getName());
                if (!(f.getCanonicalPath() + "/").startsWith(root)) continue;   // a name that leads out of the folder
                if (e.isDirectory()) { f.mkdirs(); continue; }
                f.getParentFile().mkdirs();
                try (FileOutputStream o = new FileOutputStream(f)) { for (int n; (n = in.read(b)) > 0; ) { o.write(b, 0, n); if ((total += n) > 200_000_000) throw new Refused("The archive is larger than 200 MB."); } }
            }
        } catch (IOException | IllegalArgumentException e) { Ubuntu.delete(into); throw e instanceof Refused r ? r : new Refused("The archive is damaged or of a kind that cannot be unpacked."); }
        // Many archives hold just one folder.
        File[] all = into.listFiles();
        if (all == null || all.length == 0) { Ubuntu.delete(into); throw new Refused("There is nothing in this archive."); }
        return into;
    }

    /** One file for others: the file itself, or a folder as an archive. */
    static File give(Context c, File f) throws IOException {
        if (!f.isDirectory()) return f;
        File dir = new File(c.getCacheDir(), "share");
        dir.mkdirs();
        File zip = new File(dir, f.getName() + ".zip");
        try (ZipOutputStream o = new ZipOutputStream(new FileOutputStream(zip))) { pack(o, f, f.getName() + "/"); }
        return zip;
    }

    private static void pack(ZipOutputStream o, File dir, String at) throws IOException {
        File[] all = dir.listFiles();
        o.putNextEntry(new ZipEntry(at));
        if (all != null) for (File f : all) {
            if (Files.isSymbolicLink(f.toPath())) continue;
            if (f.isDirectory()) pack(o, f, at + f.getName() + "/");
            else if (f.isFile()) { o.putNextEntry(new ZipEntry(at + f.getName())); Files.copy(f.toPath(), o); }
        }
    }

    static String type(File f) {
        String n = f.getName(), t = MimeTypeMap.getSingleton().getMimeTypeFromExtension(n.substring(n.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
        return t == null ? "text/plain" : t;
    }

    /** An address that lets another app read this one file, see SharedFile. */
    static Uri uri(Context c, File f) {
        String way = Base64.encodeToString((type(f) + "\n" + f.getPath()).getBytes(StandardCharsets.UTF_8), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        return new Uri.Builder().scheme("content").authority(c.getPackageName() + ".shared").appendPath(way).appendPath(f.getName()).build();
    }

    // ---- Languages ----

    static final String C = "{ } ( ) ; = \" [ ] < > , . & | ! + - * / % ' # : ? \\ _ ^ ~ @ $ `";

    /** The signs over the keyboard, those that the language needs most first. */
    static String signs(File f) {
        Languages.Language l = Languages.of(f);
        return switch (l == null ? "" : l.id()) {
            case "python", "nim" -> "( ) : = \" ' [ ] _ , . { } # + - * / % < > ! & | \\ @ ^ ~ ; $ ` ?";
            case "bash", "perl", "php" -> "$ \" ' ( ) { } | = [ ] - / ; # > < & * \\ ` ! : . , @ % + ~ ^ ? _";
            case "html" -> "< > / = \" { } : ; # . ( ) ' - ! & , $ ` + * [ ] | _ ? @ % \\ ^ ~";
            case "clojure", "lisp", "commonlisp", "scheme", "racket" -> "( ) ' \" - [ ] # ` , : * + / < > = ? ! { } . & | @ _ % \\ ; ^ ~ $";
            default -> C;
        };
    }

    /** How a file is coloured, or null for plain text. */
    static synchronized Lex lex(File f) {
        Languages.Language l = Languages.of(f);
        String n = f.getName().toLowerCase(Locale.ROOT), ext = n.substring(n.lastIndexOf('.') + 1), id = l == null || ext.equals("css") ? ext : l.id();
        if (LEX.containsKey(id)) return LEX.get(id);
        List<String> quotes = List.of("\"", "'");
        List<List<String>> c = List.of(List.of("/*", "*/"));
        Lex css = new Lex(List.of(), c, quotes, "@media @import @keyframes @font-face important", "color background border margin padding font display position width height top left right bottom flex grid transition transform animation opacity content", "auto none block inline absolute relative fixed center bold solid hidden", true);
        Lex x = switch (id) {
            case "html", "htm", "xml", "svg", "vue" -> {
                Lex page = new Lex(List.of(), List.of(), List.of(), "", "", "", false), js = null;
                for (Map.Entry<String, Lex> e : LEX.entrySet()) if (e.getKey().equals("javascript")) js = e.getValue();
                page.script = js != null ? js : new Lex(List.of("//"), c, List.of("\"", "'", "`"), "async await break case catch class const continue default delete do else export extends finally for from function if import in instanceof let new of return static super switch this throw try typeof var void while yield", "Array Object String Number Map Set Promise Math JSON Date document window console", "true false null undefined NaN", true);
                page.style = css;
                yield page;
            }
            case "css" -> css;
            case "json" -> new Lex(List.of("//"), c, List.of("\""), "", "", "true false null", true);
            case "md", "markdown" -> new Lex(List.of("#"), List.of(List.of("```", "```")), List.of("`"), "", "", "", true);
            case "yml", "yaml", "toml", "ini", "conf", "cfg", "properties", "gitignore", "env", "makefile", "dockerfile", "cmake" -> new Lex(List.of("#"), List.of(), quotes, "", "", "true false yes no on off null", false);
            default -> l == null ? null : of(l.lexJson());
        };
        LEX.put(id, x);
        return x;
    }

    private static Lex of(JSONObject j) {
        if (j == null) return null;
        List<List<String>> block = new ArrayList<>();
        JSONArray b = j.optJSONArray("block");
        for (int i = 0; b != null && i < b.length(); i++) if (b.optJSONArray(i) != null && b.optJSONArray(i).length() == 2) block.add(List.of(b.optJSONArray(i).optString(0), b.optJSONArray(i).optString(1)));
        return new Lex(list(j.optJSONArray("line")), block, list(j.optJSONArray("strings")), j.optString("keywords"), j.optString("types"), j.optString("constants"), j.optBoolean("case", true));
    }

    private static List<String> list(JSONArray a) {
        List<String> l = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) if (!a.optString(i).isEmpty()) l.add(a.optString(i));
        return l;
    }

    static int colour(File f) { Languages.Language l = Languages.of(f); return l == null ? Hud.DIM : l.colour(); }
}
