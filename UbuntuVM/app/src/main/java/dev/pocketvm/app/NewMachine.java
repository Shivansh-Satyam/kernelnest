package dev.pocketvm.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/** The "New virtual machine" screen: reads the device, suggests a system and resources, asks for permissions, and starts everything with one tap. */
@SuppressLint("ViewConstructor")
final class NewMachine extends ScrollView {
    static final int FEWEST = 2, MOST = 6;

    /** How many systems the user wants to keep at most. Volt comes on top: it is tiny. */
    static int limit(android.content.Context c) { return Math.max(FEWEST, Math.min(MOST, Ubuntu.prefs(c).getInt("systems", FEWEST))); }

    static int used(MainActivity a) { return (int) Ubuntu.machines(a).stream().filter(m -> !Engine.volt(m)).count(); }

    static boolean full(MainActivity a) { return used(a) >= limit(a); }

    private static boolean volt(MainActivity a) { return Engine.included(a) && Ubuntu.machines(a).stream().noneMatch(Engine::volt); }

    static boolean room(MainActivity a) { return !full(a) || volt(a); }

    /** A system that can be installed. The desktop and Kali's tools are only offered where they exist. */
    record Choice(String name, String detail, String folder, Installer.Source source, boolean desktop, boolean kali) {
        int colour() { return Hud.colour(name.split(" ")[0].toLowerCase(Locale.ROOT)); }
    }

    private final MainActivity a;
    private final LinearLayout box, systems;
    private final List<RadioButton> buttons = new ArrayList<>();
    private final Switch desktop, phone;
    private final LinearLayout tools;
    private Tools.Set set;
    private final TextView needs, include;
    private final Button create;
    private final LinearLayout permissions;
    private final LinearLayout resources;
    private Choice choice, picked;
    private int cores, ramMb, diskGb;

    NewMachine(MainActivity a, String error) {
        super(a);
        this.a = a;
        setFillViewport(true);
        setVerticalScrollBarEnabled(false);
        box = Hud.column(a);
        box.setPadding(a.dp(16), a.dp(14), a.dp(16), a.dp(24));
        addView(box);

        TextView title = Hud.text(a, "New machine", 25, Hud.TEXT, 800);
        title.setLetterSpacing(-0.03f);
        LinearLayout head = new LinearLayout(a);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        if (!Ubuntu.machines(a).isEmpty()) head.addView(Hud.iconButton(a, R.drawable.ic_back, "Back", v -> a.showHome()), Hud.size(a, 48, 48, 0, 0, 0));
        head.addView(title);
        box.addView(head);
        if (error != null) {
            TextView e = Hud.text(a, "That did not work: " + error, 14, Hud.BAD, 400);
            e.setBackground(new Hud.Frame(a, Hud.mix(Hud.BAD, 0.12f), Hud.BAD, 8));
            e.setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10));
            box.addView(e, Hud.size(a, -1, -2, 0, 12, 0));
        }
        LinearLayout facts = Hud.column(a);
        facts.setBackground(new Hud.Frame(a, Hud.PANEL, Hud.LINE, 12));
        facts.setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(12));
        fact(facts, "phone", Build.MANUFACTURER + " " + Build.MODEL);
        fact(facts, "android", Build.VERSION.RELEASE);
        fact(facts, "processor", (Ubuntu.arm(a) ? "ARM 64-bit" : "PC 64-bit") + ", " + Machine.deviceCores() + " cores");
        fact(facts, "memory", String.format(Locale.US, "%.1f GB", Machine.deviceRamMb(a) / 1024f));
        fact(facts, "storage", Machine.freeGb(a) + " GB free");
        box.addView(facts, Hud.size(a, -1, -2, 0, 14, 0));

        heading("System");
        systems = Hud.column(a);
        box.addView(systems);

        heading("Resources");
        resources = Hud.column(a);
        box.addView(resources);
        share(false);

        include = heading("Include");
        desktop = toggle("Desktop", "Windows, menus and a file manager, in the system's own style. Without it you get a terminal.", Machine.deviceRamMb(a) > 2500);
        phone = toggle("Phone layout", "Upright, with big buttons and guided tools. You can change to the PC-style desktop at any time.", true);
        tools = Hud.column(a);
        box.addView(tools);
        listSets();

        heading("Permissions");
        permissions = Hud.column(a);
        box.addView(permissions);

        needs = Hud.text(a, "", 13, Hud.DIM, 400);
        box.addView(needs, Hud.size(a, -1, -2, 0, 22, 0));
        create = Hud.button(a, 0, "Create machine", Hud.ACCENT, true, v -> a.create(choice, new Machine(cores, ramMb, diskGb, setup()), choice.desktop() && desktop.isChecked() && phone.isChecked()));
        create.setTextSize(18);
        box.addView(create, Hud.size(a, -1, 58, 0, 12, 0));
        if (!Ubuntu.machines(a).isEmpty()) box.addView(Hud.button(a, 0, "Cancel", Hud.DIM, false, v -> a.showHome()), Hud.size(a, -1, 50, 0, 10, 0));
        listSystems();
        refresh();
    }

    private void fact(LinearLayout into, String name, String value) {
        LinearLayout r = new LinearLayout(a);
        r.addView(Hud.text(a, name, 13, Hud.DIM, 400), Hud.size(a, 96, -2, 0, 0, 0));
        r.addView(Hud.text(a, value, 13, Hud.ACCENT, 400), Hud.size(a, 0, -2, 1, 0, 0));
        into.addView(r, Hud.size(a, -1, -2, 0, 2, 0));
    }

    /** Suggests a share of the phone. Volt is happy with little, and its memory is set aside as a whole. */
    private void share(boolean volt) {
        Machine s = Machine.suggested(a);
        if (volt) s = new Machine(Math.min(2, s.cores()), 512, Math.min(8, s.diskGb()), "");
        cores = s.cores();
        ramMb = s.ramMb();
        diskGb = s.diskGb();
        resources.removeAllViews();
        sliders(a, resources, s, volt, Hud.ACCENT, n -> cores = n, n -> ramMb = n, n -> { diskGb = n; total(); });
    }

    private void listSystems() {
        systems.removeAllViews();
        buttons.clear();
        Choice volt = new Choice("Volt", "Our own small Linux, in a real virtual machine with its own kernel. Included in the app, starts in about 15 seconds.", "os-volt", Engine.VOLT, false, false);
        if (full(a)) {   // every place is taken, so only Volt is left to add
            option(volt);
            ((RadioButton) systems.getChildAt(0)).performClick();
            return;
        }
        if (picked != null) option(picked);
        option(new Choice("Kali Linux", "Recommended for security tools. Always the newest version. Downloads about 80 MB.", "os-kali-current", Installer.latest("Kali", "current"), true, true));
        option(new Choice("Ubuntu 24.04 LTS", "Stable. Included in the app, so it starts without internet.", "ubuntu", Installer.BUNDLED, true, false));
        option(new Choice("Ubuntu 26.04 LTS", "The newest stable Ubuntu. Downloads about 35 MB.", "ubuntu-26.04", Installer.download("26.04"), true, false));
        option(new Choice("Debian 13", "Stable and light. Downloads about 90 MB.", "os-debian-trixie", Installer.latest("Debian", "trixie"), true, false));
        if (volt(a)) option(volt);
        RadioButton more = radio("+", "Another system or an image file\u2026", "Other Ubuntu versions, Fedora, Arch, Alpine, or your own ISO.", Hud.ACCENT);
        more.setOnClickListener(v -> { more.setChecked(false); a.chooseVersion(this); });
        systems.addView(more, Hud.size(a, -1, -2, 0, 8, 0));
        ((RadioButton) systems.getChildAt(0)).performClick();
    }

    /** Adds a system chosen from the longer lists, and selects it. */
    void pick(Choice c) { picked = c; listSystems(); }

    private void option(Choice c) {
        if (picked != null && c != picked && c.folder().equals(picked.folder())) return;   // it is at the top already
        RadioButton r = radio(c.name(), c.name(), c.detail(), c.colour());
        buttons.add(r);
        r.setOnClickListener(v -> {
            boolean volt = c.source() == Engine.VOLT;
            if (volt != (choice != null && choice.source() == Engine.VOLT)) share(volt);
            choice = c;
            for (RadioButton o : buttons) o.setChecked(o == r);
            desktop.setVisibility(c.desktop() ? VISIBLE : GONE);
            include.setVisibility(desktop.getVisibility());
            tools.setVisibility(c.kali() ? VISIBLE : GONE);
            phone.setChecked(c.kali());
            Hud.paint(create, c.colour(), true);
            total();
        });
        systems.addView(r, Hud.size(a, -1, -2, 0, 8, 0));
    }

    /** How many of Kali's tools to start with. Every other one can be added later. */
    private void listSets() {
        tools.addView(Hud.label(a, "Kali's tools", Hud.ACCENT), Hud.size(a, -1, -2, 0, 26, 0));
        List<RadioButton> all = new ArrayList<>();
        for (int i = -1; i < Tools.SETS.size(); i++) {
            Tools.Set s = i < 0 ? null : Tools.SETS.get(i);
            RadioButton r = radio(s == null ? "0" : s.name().replace("Kali's ", "").replace("Top 1", "1"), s == null ? "None yet" : s.name(), s == null ? "You can get each tool, or a whole group, whenever you need it." : s.detail() + " " + s.size(), Hud.ACCENT);
            all.add(r);
            r.setOnClickListener(v -> { set = s; for (RadioButton o : all) o.setChecked(o == r); total(); });
            tools.addView(r, Hud.size(a, -1, -2, 0, 8, 0));
        }
        set = Tools.SETS.get(0);
        all.get(1).setChecked(true);
    }

    private RadioButton radio(String letter, String name, String detail, int colour) {
        RadioButton r = new RadioButton(a);
        r.setButtonDrawable(null);
        r.setText(twoLines(name, detail));
        r.setTextColor(Hud.TEXT);
        r.setBackground(Hud.choice(a, colour));
        r.setCompoundDrawablesWithIntrinsicBounds(Hud.badge(a, letter, colour, 40), null, null, null);
        r.setCompoundDrawablePadding(a.dp(14));
        r.setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12));
        return r;
    }

    private Switch toggle(String name, String detail, boolean on) {
        Switch s = new Switch(a);
        Hud.style(s, Hud.ACCENT);
        s.setText(twoLines(name, detail));
        s.setTextColor(Hud.TEXT);
        s.setChecked(on);
        s.setPadding(0, a.dp(8), 0, a.dp(8));
        s.setOnCheckedChangeListener((v, x) -> total());
        box.addView(s);
        return s;
    }

    static CharSequence twoLines(String name, String detail) {
        android.text.SpannableString t = new android.text.SpannableString(name + "\n" + detail);
        t.setSpan(new android.text.style.AbsoluteSizeSpan(Math.round(18 * Hud.scale), true), 0, name.length(), 0);
        t.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, name.length(), 0);
        t.setSpan(new android.text.style.AbsoluteSizeSpan(Math.round(15 * Hud.scale), true), name.length(), t.length(), 0);
        t.setSpan(new android.text.style.ForegroundColorSpan(Hud.DIM), name.length(), t.length(), 0);
        return t;
    }

    private String setup() {
        if (choice.source() == Engine.VOLT) return "";
        StringBuilder s = new StringBuilder("update");
        if (choice.desktop() && desktop.isChecked()) s.append(" desktop");
        if (choice.kali() && set != null) s.append(' ').append(set.key());
        return s.toString();
    }

    private void total() {
        if (choice == null || needs == null) return;
        phone.setVisibility(choice.desktop() && desktop.isChecked() ? VISIBLE : GONE);
        String s = setup();
        int mb = choice.source() == Installer.BUNDLED ? 40 : 100, gb = 1;
        if (s.contains("desktop")) { mb += 170; gb += 1; }
        if (choice.kali() && set != null) { mb += Math.round(set.load() * 1000); gb += set.room(); }
        needs.setText("Downloads up to " + (mb < 1000 ? mb + " MB" : String.format(java.util.Locale.US, "%.1f GB", mb / 1000f)) + " and uses about " + gb + " GB. All updates are installed too, so use Wi-Fi.");
        if (choice.source() == Engine.VOLT) needs.setText("Nothing to download. Its disk only takes the room that you fill.");
        boolean fits = gb < Machine.freeGb(a), enough = gb < diskGb;
        create.setEnabled(fits && enough);
        create.setAlpha(fits && enough ? 1 : 0.45f);
        create.setText(!fits ? "Not enough free storage" : enough ? "Create machine" : "Give it at least " + (gb + 1) + " GB of storage");
    }

    // ---- Permissions ----

    void refresh() {
        permissions.removeAllViews();
        
        // Not the phone's files: that stays off unless someone looks for it under Settings > Permissions.
        if (Build.VERSION.SDK_INT >= 33) permission("Notifications", "Shows that a machine is running, and resource warnings.",
                a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED, () -> a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1));
        permission("Run in the background", "Stops Android from pausing the machine while the screen is off.", a.getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(a.getPackageName()), () -> background(a));
        total();
    }

    @SuppressLint("BatteryLife")   // the user starts long-running systems on purpose
    static void background(MainActivity a) {
        try { a.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", a.getPackageName(), null))); }
        catch (android.content.ActivityNotFoundException e) { a.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
    }

    private void permission(String name, String why, boolean ok, Runnable ask) {
        LinearLayout row = new LinearLayout(a);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = Hud.text(a, twoLines(name, why), 15, Hud.TEXT, 400);
        row.addView(t, Hud.size(a, 0, -2, 1, 0, 0));
        Button b = Hud.button(a, ok ? R.drawable.ic_check : 0, ok ? "On" : "Allow", ok ? Hud.ACCENT : Hud.WARN, !ok, v -> ask.run());
        if (ok) b.setBackground(null);
        b.setContentDescription((ok ? "Allowed: " : "Allow: ") + name);
        b.setEnabled(!ok);
        row.addView(b, Hud.size(a, -2, 44, 0, 0, 12));
        permissions.addView(row, Hud.size(a, -1, -2, 0, 12, 0));
    }

    // ---- Pieces ----

    /** Also used to change a machine's resources later. */
    static void sliders(MainActivity a, LinearLayout into, Machine now, boolean volt, int colour, IntConsumer cores, IntConsumer ram, IntConsumer disk) {
        int all = Machine.deviceCores(), ramSteps = Machine.deviceRamMb(a) / 256, free = Math.max(4, Machine.freeGb(a) - 1);
        slider(a, into, "Processor", 1, all, now.cores(), all, colour, n -> n + " of " + all + " cores", cores);
        slider(a, into, "Memory", 2, ramSteps, Math.round(now.ramMb() / 256f), Math.min(24, ramSteps), colour, n -> Machine.gb(n * 256) + (n * 256 > Machine.deviceRamMb(a) * 0.75 ? ", Android may run short" : ""), n -> ram.accept(n * 256));
        slider(a, into, "Storage", 2, Math.max(free, now.diskGb()), now.diskGb() == 0 ? free : now.diskGb(), 24, colour, n -> (volt ? "up to " : "warns above ") + n + " GB", disk);
    }

    private static void slider(MainActivity a, LinearLayout into, String name, int min, int max, int now, int count, int colour, IntFunction<String> label, IntConsumer set) {
        LinearLayout top = new LinearLayout(a);
        top.addView(Hud.text(a, name, 14, Hud.DIM, 400), Hud.size(a, 0, -2, 1, 0, 0));
        TextView value = Hud.text(a, "", 14, Hud.TEXT, 700);
        top.addView(value);
        into.addView(top, Hud.size(a, -1, -2, 0, 12, 0));
        SeekBar s = new SeekBar(a);
        Hud.Blocks blocks = new Hud.Blocks(a, colour, Math.max(1, count), 22, false);
        s.setProgressDrawable(blocks);
        s.setThumb(null);   // the last lit block shows where it is
        s.setSplitTrack(false);
        s.setMin(min);
        s.setMax(Math.max(min, max));
        s.setContentDescription(name);
        s.setPadding(0, a.dp(9), 0, a.dp(9));
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int n, boolean user) { show(n); if (user) set.accept(n); }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { }
            void show(int n) { value.setText(label.apply(n)); blocks.set(n / (float) Math.max(min, max)); }
        });
        s.setProgress(now);
        value.setText(label.apply(s.getProgress()));
        blocks.set(s.getProgress() / (float) Math.max(min, max));
        into.addView(s, Hud.size(a, -1, 42, 0, 0, 0));
    }

    private TextView heading(String s) {
        TextView t = Hud.label(a, s, Hud.ACCENT);
        box.addView(t, Hud.size(a, -1, -2, 0, 26, 0));
        return t;
    }
}
