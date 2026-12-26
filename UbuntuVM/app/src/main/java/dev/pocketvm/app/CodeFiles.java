package dev.pocketvm.app;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.Intent;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** The drawer with the user's folders and files. */
@SuppressLint("ViewConstructor")
final class CodeFiles extends LinearLayout {
    private record Node(File file, int depth, boolean folder) {}

    private static final Set<String> HIDDEN = Set.of(".git", "__pycache__", ".input");

    private final CodeActivity a;
    private final File root;
    private final Set<String> open = new HashSet<>();
    private final BaseAdapter list = new Rows();
    private final TextView empty;
    private List<Node> nodes = List.of();
    /** New files go here: the folder that was tapped last. */
    private File target;

    CodeFiles(CodeActivity a) {
        super(a);
        this.a = a;
        root = target = Code.folder(a);
        setOrientation(VERTICAL);
        setBackgroundColor(Hud.PANEL);
        setClickable(true);
        open.addAll(Code.prefs(a).getStringSet("folders", Set.of()));
        LinearLayout top = new LinearLayout(a);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Hud.text(a, "Files", 17, Hud.TEXT, 800);
        title.setAccessibilityHeading(true);
        top.addView(title, Hud.size(a, 0, -2, 1, 0, 16));
        top.addView(Hud.iconButton(a, R.drawable.ic_close, "Close the files", v -> a.drawer(false)), Hud.size(a, 48, 48, 0, 0, 0));
        addView(top);
        View rule = new View(a);
        rule.setBackgroundColor(Hud.LINE);
        addView(rule, Hud.size(a, -1, 1, 0, 0, 0));
        LinearLayout make = new LinearLayout(a);
        make.setPadding(Hud.dp(a, 8), Hud.dp(a, 8), Hud.dp(a, 8), 0);
        make.addView(Hud.button(a, 0, "+ File", Hud.ACCENT, true, v -> newFile(target, null)), Hud.size(a, 0, 48, 1, 0, 0));
        make.addView(Hud.button(a, 0, "+ Folder", Hud.ACCENT, false, v -> newFolder(target)), Hud.size(a, 0, 48, 1, 0, 8));
        addView(make);
        where = Hud.text(a, "", 13, Hud.DIM, 400);
        where.setPadding(Hud.dp(a, 16), Hud.dp(a, 10), Hud.dp(a, 12), Hud.dp(a, 10));
        where.setOnClickListener(v -> { target = root; refresh(); });
        addView(where);
        empty = Hud.text(a, "Nothing here yet. Make a file or a folder.", 13, Hud.DIM, 400);
        empty.setPadding(Hud.dp(a, 16), Hud.dp(a, 20), Hud.dp(a, 16), 0);
        empty.setVisibility(GONE);
        addView(empty);
        ListView l = new ListView(a);
        l.setAdapter(list);
        l.setDivider(null);
        l.setSelector(new android.graphics.drawable.ColorDrawable(0));
        l.setOnItemClickListener((p, v, i, id) -> tap(nodes.get(i)));
        l.setOnItemLongClickListener((p, v, i, id) -> { more(nodes.get(i)); return true; });
        addView(l, new LayoutParams(-1, 0, 1));
        LinearLayout below = new LinearLayout(a);
        below.setPadding(Hud.dp(a, 8), Hud.dp(a, 8), Hud.dp(a, 8), Hud.dp(a, 8));
        below.addView(Hud.button(a, 0, "Import", Hud.ACCENT, false, v -> a.importFiles(target)), Hud.size(a, 0, 44, 1, 0, 0));
        below.addView(Hud.button(a, 0, "Terminal", Hud.ACCENT, false, v -> { a.drawer(false); a.prompt(null, target); }), Hud.size(a, 0, 44, 1, 0, 8));
        addView(below);
    }

    private final TextView where;

    /** Reads the folders again. */
    void refresh() {
        if (!target.isDirectory()) target = root;
        where.setText(target.equals(root) ? "New files go into: Your code" : "New files go into: " + place(target) + "  (tap for Your code)");
        Set<String> now = new HashSet<>(open);
        Code.IO.execute(() -> {
            List<Node> l = new ArrayList<>();
            read(root, 0, now, l);
            post(() -> { nodes = l; empty.setVisibility(l.isEmpty() ? VISIBLE : GONE); list.notifyDataSetChanged(); });
        });
    }

    private static void read(File dir, int depth, Set<String> open, List<Node> into) {
        File[] all = dir.listFiles((d, n) -> !HIDDEN.contains(n) && !n.endsWith(".saving"));
        if (all == null || into.size() > 5000) return;
        Arrays.sort(all, (x, y) -> x.isDirectory() != y.isDirectory() ? x.isDirectory() ? -1 : 1 : x.getName().compareToIgnoreCase(y.getName()));
        for (File f : all) {
            boolean folder = f.isDirectory();
            into.add(new Node(f, depth, folder));
            if (folder && open.contains(f.getPath()) && depth < 20) read(f, depth + 1, open, into);
        }
    }

    private String place(File f) { return f.equals(root) ? "Your code" : f.getPath().substring(root.getPath().length() + 1).replace("/", " / "); }

    private void newFolder(File in) {
        File to = in.isDirectory() ? in : root;
        ask(to.equals(root) ? "New folder" : "New folder in " + to.getName(), "Name", "", "Create", s -> {
            String wrong = Code.wrong(to, s);
            if (wrong != null) return wrong;
            File f = new File(to, s);
            if (!f.mkdir()) return "The folder could not be made.";
            open.add(to.getPath());
            open.add(f.getPath());
            target = f;
            refresh();
            return null;
        });
    }

    /** Asks for the folder a file or folder shall go to. */
    private void move(File f) {
        List<File> to = new ArrayList<>();
        folders(root, f, to);
        to.remove(f.getParentFile());
        if (to.isEmpty()) { a.say("There is no other folder yet. Make one with + Folder.", null, null); return; }
        new android.app.AlertDialog.Builder(a).setTitle("Move " + f.getName() + " to").setItems(to.stream().map(this::place).toArray(String[]::new), (d, i) -> {
            File goal = new File(to.get(i), f.getName());
            if (goal.exists()) { a.say(place(to.get(i)) + " already has a " + f.getName() + ".", null, null); return; }
            a.saveAll();
            Code.IO.execute(() -> { boolean ok = f.renameTo(goal); a.runOnUiThread(() -> { if (ok) { a.renamed(f, goal); reveal(goal); } else a.say("It could not be moved.", null, null); refresh(); }); });
        }).setNegativeButton("Cancel", null).show();
    }

    private static void folders(File dir, File not, List<File> into) {
        into.add(dir);
        File[] all = dir.listFiles((d, n) -> !HIDDEN.contains(n));
        if (all == null || into.size() > 300) return;
        Arrays.sort(all);
        for (File d : all) if (d.isDirectory() && !d.equals(not) && !java.nio.file.Files.isSymbolicLink(d.toPath())) folders(d, not, into);
    }

    private void tap(Node n) {
        if (!n.folder) { target = n.file.getParentFile(); a.drawer(false); a.open(n.file, null); return; }
        target = n.file;
        if (!open.remove(n.file.getPath())) open.add(n.file.getPath());
        Code.prefs(a).edit().putStringSet("folders", new HashSet<>(open)).apply();
        refresh();
    }

    /** Shows where a file is. */
    void reveal(File f) {
        target = f.getParentFile();
        for (File d = f.getParentFile(); d != null && !d.equals(root) && d.getPath().startsWith(root.getPath()); d = d.getParentFile()) open.add(d.getPath());
    }

    private final class Rows extends BaseAdapter {
        @Override public int getCount() { return nodes.size(); }
        @Override public Object getItem(int i) { return nodes.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View old, ViewGroup parent) {
            Node n = nodes.get(i);
            LinearLayout r = (LinearLayout) old;
            if (r == null) {
                r = new LinearLayout(a);
                r.setGravity(Gravity.CENTER_VERTICAL);
                r.setBackground(Hud.press(a, new android.graphics.drawable.ColorDrawable(0), 0));
                r.addView(new ImageView(a), Hud.size(a, 24, 24, 0, 0, 0));
                TextView t = Hud.text(a, "", 14, Hud.TEXT, 400);
                t.setSingleLine();
                t.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                r.setMinimumHeight(Hud.dp(a, 54));
                r.addView(t, Hud.size(a, 0, -2, 1, 0, 12));
                ImageView more = Hud.iconButton(a, R.drawable.ic_code_more, "More", v -> more((Node) v.getTag()));
                more.setFocusable(false);
                more.setImageTintList(android.content.res.ColorStateList.valueOf(Hud.DIM));
                r.addView(more, Hud.size(a, 44, 48, 0, 0, 0));
            }
            r.setPadding(Hud.dp(a, 14 + Math.min(n.depth, 8) * 16), 0, 0, 0);
            ImageView icon = (ImageView) r.getChildAt(0);
            Languages.Language l = n.folder ? null : Languages.of(n.file);
            if (l != null) { icon.setImageTintList(null); icon.setImageDrawable(l.badge(a, 24)); icon.setScaleType(ImageView.ScaleType.FIT_CENTER); }
            else { icon.setImageResource(n.folder ? R.drawable.ic_folder : R.drawable.ic_code_file); icon.setImageTintList(android.content.res.ColorStateList.valueOf(n.folder ? open.contains(n.file.getPath()) ? Hud.ACCENT : Hud.TEXT : Hud.DIM)); }
            TextView t = (TextView) r.getChildAt(1);
            t.setText(n.file.getName());
            t.setTextColor(n.file.equals(a.current()) ? Hud.ACCENT : Hud.TEXT);
            r.setContentDescription((n.folder ? open.contains(n.file.getPath()) ? "Open folder " : "Folder " : "") + n.file.getName());
            View more = r.getChildAt(2);
            more.setTag(n);
            more.setContentDescription("More: " + n.file.getName());
            return r;
        }
    }

    // ---- What can be done with them ----

    void add(File in) {
        File to = in.isDirectory() ? in : root;
        String where = to.equals(root) ? "Your code" : to.getName();
        new Sheet(a, "New", where, Hud.ACCENT)
                .item(R.drawable.ic_code_file, "File", () -> newFile(to, null))
                .item(R.drawable.ic_folder, "Folder", () -> newFolder(to)).item(R.drawable.ic_code_down, "Import from the phone", () -> a.importFiles(to)).show();
    }

    /** Asks for a name, and which language it is for. */
    void newFile(File in, Languages.Language first) {
        File to = in == null || !in.isDirectory() ? root : in;
        List<Languages.Language> all = Languages.all(a);
        String last = Code.prefs(a).getString("language", "python");
        Languages.Language[] now = {first};
        for (Languages.Language l : all) if (now[0] == null && l.id().equals(last)) now[0] = l;
        if (now[0] == null && !all.isEmpty()) now[0] = all.get(0);
        EditText name = field("Name", now[0] == null ? "" : Code.free(to, now[0].sample().file()).getName());
        LinearLayout box = Hud.column(a), chips = new LinearLayout(a);
        HorizontalScrollView scroll = new HorizontalScrollView(a);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setHorizontalFadingEdgeEnabled(true);
        scroll.addView(chips);
        Runnable[] paint = {null};
        for (Languages.Language l : all) {
            TextView t = Hud.text(a, l.name(), 13, Hud.TEXT, 400);
            t.setGravity(Gravity.CENTER);
            t.setPadding(Hud.dp(a, 12), 0, Hud.dp(a, 12), 0);
            t.setTag(l);
            t.setOnClickListener(v -> {
                now[0] = l;
                String n = name.getText().toString();
                int dot = n.lastIndexOf('.');
                boolean own = dot > 0 && all.stream().noneMatch(x -> n.startsWith(x.sample().file().replaceFirst("\\..*", "")));   // a name the user chose stays, only its ending changes
                name.setText(own && !l.exts().isEmpty() ? n.substring(0, dot + 1) + l.exts().get(0) : Code.free(to, l.sample().file()).getName());
                name.setSelection(0, Math.max(0, name.getText().toString().lastIndexOf('.')));
                paint[0].run();
            });
            chips.addView(t, Hud.size(a, -2, 40, 0, 0, chips.getChildCount() == 0 ? 0 : 6));
        }
        paint[0] = () -> { for (int i = 0; i < chips.getChildCount(); i++) { TextView t = (TextView) chips.getChildAt(i); Languages.Language l = (Languages.Language) t.getTag(); boolean on = l == now[0]; t.setSelected(on); t.setTextColor(on ? l.colour() : Hud.TEXT); t.setBackground(Hud.press(a, new Hud.Frame(a, on ? Hud.mix(l.colour(), 0.16f) : Hud.PANEL, on ? l.colour() : Hud.LINE, 8), 8)); } };
        paint[0].run();
        Switch sample = new Switch(a);
        Hud.style(sample, Hud.ACCENT);
        sample.setText("Begin with an example");
        sample.setTextSize(14);
        sample.setTextColor(Hud.TEXT);
        sample.setChecked(Code.prefs(a).getBoolean("sample", true));
        box.addView(scroll, Hud.size(a, -1, -2, 0, 0, 0));
        box.addView(name, Hud.size(a, -1, -2, 0, 10, 0));
        box.addView(sample, Hud.size(a, -1, 48, 0, 6, 0));
        for (int i = 0; i < chips.getChildCount(); i++) if (chips.getChildAt(i).getTag() == now[0]) { View c = chips.getChildAt(i); scroll.post(() -> scroll.scrollTo(Math.max(0, c.getLeft() - Hud.dp(a, 24)), 0)); }
        dialog(to.equals(root) ? "New file" : "New file in " + to.getName(), box, name, "Create", s -> {
            String wrong = Code.wrong(to, s);
            if (wrong != null) return wrong;
            File f = new File(to, s);
            Languages.Language l = Languages.of(f);
            Code.prefs(a).edit().putBoolean("sample", sample.isChecked()).putString("language", l == null ? last : l.id()).apply();
            String text = sample.isChecked() && l != null ? l.sample().text() : "";
            a.create(f, text);
            return null;
        });
    }

    void more(Node n) { more(n.file, n.folder); }

    void more(File f, boolean folder) {
        Sheet s = new Sheet(a, f.getName(), folder ? "Folder" : size(f.length()), folder ? Hud.ACCENT : Code.colour(f) == Hud.DIM ? Hud.ACCENT : Code.colour(f));
        if (folder) s.item(R.drawable.ic_plus, "New file inside", () -> newFile(f, null)).item(R.drawable.ic_folder, "New folder inside", () -> newFolder(f)).item(R.drawable.ic_terminal, "Open in terminal", () -> { a.drawer(false); a.prompt(null, f); });
        s.item(R.drawable.ic_tune, "Rename", () -> ask("Rename", "Name", f.getName(), "Rename", name -> {
            if (name.equals(f.getName())) return null;
            String wrong = Code.wrong(f.getParentFile(), name);
            if (wrong != null) return wrong;
            File to = new File(f.getParentFile(), name);
            a.saveAll();
            Code.IO.execute(() -> { boolean ok = f.renameTo(to); a.runOnUiThread(() -> { if (ok) a.renamed(f, to); else a.say("It could not be renamed.", null, null); refresh(); }); });
            return null;
        })).item(R.drawable.ic_folder, "Move to folder", () -> move(f)).item(R.drawable.ic_swap, "Duplicate", () -> work(() -> Code.copy(f, Code.free(f.getParentFile(), f.getName()))))
                .item(R.drawable.ic_code_share, folder ? "Share as an archive" : "Share", () -> share(f))
                .item(R.drawable.ic_code_down, "Save to the phone", () -> a.export(f))
                .item(R.drawable.ic_trash, "Delete", () -> delete(f)).show();
    }

    static String size(long n) { return n < 1000 ? n + " bytes" : n < 1_000_000 ? n / 1000 + " KB" : n / 1_000_000 + " MB"; }

    interface Work { void run() throws IOException; }

    /** Does something with files, and shows the list again. */
    void work(Work w) {
        a.saveAll();
        Code.IO.execute(() -> {
            String why = null;
            try { w.run(); } catch (IOException e) { why = CodeActivity.why(e); }
            String r = why;
            post(() -> { if (r != null) a.say(r, null, null); refresh(); });
        });
    }

    private void delete(File f) {
        a.saveAll();
        a.forget(f);
        Code.IO.execute(() -> {
            try {
                File kept = Code.trash(a, f);
                post(() -> {
                    refresh();
                    a.say(f.getName() + " is deleted.", "Undo", () -> work(() -> { File to = f.exists() ? Code.free(f.getParentFile(), f.getName()) : f; Files.move(kept.toPath(), to.toPath()); }));
                });
            } catch (IOException e) { post(() -> { a.say("It could not be deleted.", null, null); refresh(); }); }
        });
    }

    void share(File f) {
        a.saveAll();
        Code.IO.execute(() -> {
            try {
                File g = Code.give(a, f);
                android.net.Uri u = Code.uri(a, g);
                Intent i = new Intent(Intent.ACTION_SEND).setType(Code.type(g)).putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                i.setClipData(android.content.ClipData.newRawUri(g.getName(), u));
                post(() -> a.startActivity(Intent.createChooser(i, f.getName())));
            } catch (IOException e) { post(() -> a.say("It could not be shared.", null, null)); }
        });
    }

    // ---- Questions ----

    EditText field(String hint, String value) {
        EditText e = new EditText(a);
        e.setSingleLine();
        e.setHint(hint);
        e.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e.setText(value);
        int dot = value.lastIndexOf('.');
        e.setSelection(0, dot > 0 ? dot : value.length());
        return e;
    }

    void ask(String title, String hint, String value, String ok, Function<String, String> then) { EditText e = field(hint, value); dialog(title, e, e, ok, then); }

    /** A question with a text field. `then` gives back what is wrong with the answer, or null, and only then the question closes. */
    void dialog(String title, View content, EditText field, String ok, Function<String, String> then) {
        LinearLayout box = Hud.column(a);
        box.setPadding(Hud.dp(a, 22), Hud.dp(a, 12), Hud.dp(a, 22), 0);
        TextView wrong = Hud.text(a, "", 13, Hud.BAD, 400);
        wrong.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        wrong.setVisibility(GONE);
        box.addView(content, Hud.size(a, -1, -2, 0, 0, 0));
        box.addView(wrong, Hud.size(a, -1, -2, 0, 4, 0));
        AlertDialog d = new AlertDialog.Builder(a).setTitle(title).setView(box).setNegativeButton("Cancel", null).setPositiveButton(ok, null).create();
        d.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        d.show();
        View yes = d.getButton(AlertDialog.BUTTON_POSITIVE);
        yes.setOnClickListener(v -> {
            String s = then.apply(field.getText().toString().trim());
            if (s == null) { d.dismiss(); return; }
            wrong.setText(s);
            wrong.setVisibility(VISIBLE);
        });
        field.setOnEditorActionListener((v, i, e) -> { yes.performClick(); return true; });
        field.requestFocus();
    }
}
