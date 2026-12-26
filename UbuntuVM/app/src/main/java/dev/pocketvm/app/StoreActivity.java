package dev.pocketvm.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** The store for programming languages: browse, get one, watch it arrive, open an example. */
public final class StoreActivity extends Activity implements LanguageJobs.Listener {
    private static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    /** The wide cards at the top: the language and why someone would start there. */
    private static final String[][] FEATURED = {{"python", "Start here"}, {"html", "See it at once"}, {"javascript", "For the web"}, {"c", "Close to the machine"}, {"rust", "Fast and safe"}};

    private LinearLayout page;
    private View front;            // the page with the list, kept while another one covers it
    private ListView list;
    private EditText search;
    private LinearLayout head, banner;
    private HorizontalScrollView strip;
    private String query = "", open;
    private boolean installed;
    private final List<Object> items = new ArrayList<>();   // a View, a heading, or the languages of one row
    private final Items adapter = new Items();
    private ScrollView details;
    private LinearLayout status;
    private ProgressBar bar;
    private TextView percent, stage, output;
    private LanguageJobs.Kind shown;
    private Object backCall;

    static Intent intent(Context c, String id) { return new Intent(c, StoreActivity.class).putExtra("id", id); }

    /** id: the language whose page opens, or null for all. */
    static void open(Activity a, String id) { a.startActivity(intent(a, id)); }

    @Override protected void attachBaseContext(android.content.Context base) { super.attachBaseContext(base); Hud.prepare(this, base); }

    @Override protected void onCreate(Bundle b) {
        setTheme(Hud.theme.style());
        super.onCreate(b);
        page = Hud.column(this);
        page.setBackgroundColor(Hud.INK);
        page.setOnApplyWindowInsetsListener((v, in) -> {
            Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(page);
        open = b == null ? getIntent().getStringExtra("id") : b.getString("id");
        build();
        LanguageJobs.listen(this, true);
        LanguageJobs.refresh(this);
    }

    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); b.putString("id", open); }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); String id = i.getStringExtra("id"); if (id != null) show(id); }

    @Override protected void onResume() { super.onResume(); VmService.front = this; }

    @Override protected void onPause() { if (VmService.front == this) VmService.front = null; super.onPause(); }

    @Override protected void onDestroy() { LanguageJobs.listen(this, false); super.onDestroy(); }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) { Bridge.answered(request); }

    @Override public void onConfigurationChanged(Configuration n) { super.onConfigurationChanged(n); build(); }

    // ---- The list ----

    private boolean wide() { return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE; }

    /** Makes the list page, and the page of the open language over it. */
    private void build() {
        LinearLayout all = Hud.column(this);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(0, dp(6), dp(4), dp(6));
        top.addView(Hud.iconButton(this, R.drawable.ic_home, "Back to the app", v -> finish()), Hud.size(this, 48, 48, 0, 0, 0));
        search = field("Search languages");
        search.setText(query);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setOnEditorActionListener((v, a, e) -> { hideKeyboard(); return true; });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int n, int m) { }
            @Override public void onTextChanged(CharSequence s, int a, int n, int m) { }
            @Override public void afterTextChanged(Editable s) { query = s.toString().trim(); fill(); list.setSelection(0); }
        });
        top.addView(search, Hud.size(this, 0, 46, 1, 0, 0));
        top.addView(Hud.iconButton(this, R.drawable.ic_update, "Look again what is installed", v -> LanguageJobs.refresh(this)), Hud.size(this, 48, 48, 0, 0, 2));
        all.addView(top);
        head = Hud.column(this);
        head.setPadding(dp(16), dp(4), dp(16), 0);
        banner = Hud.column(this);
        banner.setPadding(dp(16), dp(12), dp(16), 0);
        strip = strip();
        list = new ListView(this);
        list.setDivider(null);
        list.setSelector(new android.graphics.drawable.ColorDrawable(0));
        list.setVerticalScrollBarEnabled(false);
        list.setClipToPadding(false);
        list.setPadding(0, 0, 0, dp(24));
        list.setItemsCanFocus(true);
        list.setOnTouchListener((v, e) -> { if (search.hasFocus()) { search.clearFocus(); hideKeyboard(); } return false; });
        list.setAdapter(adapter);
        all.addView(list, new LinearLayout.LayoutParams(MATCH, 0, 1));
        front = all;
        fill();
        if (open == null) list(); else show(open);
    }

    private EditText field(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(Hud.DIM);
        e.setTextColor(Hud.TEXT);
        e.setTextSize(17);
        e.setTypeface(Hud.font(this, 400));
        e.setSingleLine();
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e.setPadding(dp(14), 0, dp(14), 0);
        e.setBackground(new Hud.Frame(this, Hud.PANEL, Hud.LINE, 10));
        return e;
    }

    private void hideKeyboard() { getSystemService(InputMethodManager.class).hideSoftInputFromWindow(page.getWindowToken(), 0); }

    private void list() {
        open = null;
        details = null;
        status = null;
        output = null;
        page.removeAllViews();
        page.addView(front, new LinearLayout.LayoutParams(MATCH, 0, 1));
        back(null);
        fill();
    }

    /** A page that covers the list. */
    private LinearLayout cover(String title, Runnable back) {
        hideKeyboard();
        page.removeAllViews();
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(Hud.button(this, 0, "\u2039  " + title, Hud.TEXT, false, v -> back.run()), Hud.size(this, -2, 44, 0, 0, 0));
        top.setPadding(dp(16), dp(6), dp(16), dp(6));
        page.addView(top);
        back(back);
        details = new ScrollView(this);
        LinearLayout box = Hud.column(this);
        box.setPadding(dp(16), dp(10), dp(16), dp(32));
        details.addView(box);
        page.addView(details, new LinearLayout.LayoutParams(MATCH, 0, 1));
        return box;
    }

    private Runnable goBack;

    /** Android 13 and newer ask beforehand whether an app wants the back gesture; without this it closes the screen. */
    private void back(Runnable r) {
        goBack = r;
        if (Build.VERSION.SDK_INT < 33 || (r != null) == (backCall != null)) return;
        if (r != null) {
            OnBackInvokedCallback c = () -> { if (goBack != null) goBack.run(); };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, c);
            backCall = c;
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCall);
            backCall = null;
        }
    }

    @SuppressWarnings("deprecation") @Override public void onBackPressed() { if (goBack != null) goBack.run(); else super.onBackPressed(); }

    /** What fits the search and the filter. */
    private void fill() {
        List<Languages.Language> hits = new ArrayList<>(), ready = new ArrayList<>();
        String q = query.toLowerCase(Locale.ROOT), ext = q.startsWith(".") ? q.substring(1) : q;
        for (Languages.Language l : Languages.all(this)) {
            boolean here = state(l).kind() == LanguageJobs.Kind.READY;
            if (here && !l.preview()) ready.add(l);
            boolean match = q.isEmpty() || !q.startsWith(".") && (l.name() + " " + l.id() + " " + l.group() + " " + l.about()).toLowerCase(Locale.ROOT).contains(q) || l.exts().contains(ext);
            if (match && (!installed || here && !l.preview() || state(l).kind() == LanguageJobs.Kind.BUSY)) hits.add(l);
        }
        head(ready);
        banner();
        items.clear();
        items.add(head);
        if (banner.getChildCount() > 0) items.add(banner);
        if (q.isEmpty() && !installed) items.add(strip);
        String group = null;
        List<Languages.Language> row = null;
        List<String> groups = hits.stream().map(Languages.Language::group).distinct().collect(Collectors.toList());
        if (q.isEmpty() && !installed) hits.sort(Comparator.comparingInt(l -> groups.indexOf(l.group())));   // each kind together, otherwise as listed
        for (Languages.Language l : hits) {
            if (q.isEmpty() && !installed && !l.group().equals(group)) { items.add(group = l.group()); row = null; }
            if (row == null || row.size() == (wide() ? 2 : 1)) items.add(row = new ArrayList<>());
            row.add(l);
        }
        if (hits.isEmpty()) items.add(nothing(q));
        adapter.notifyDataSetChanged();
        for (int i = 0; i < ((ViewGroup) strip.getChildAt(0)).getChildCount(); i++) bind(((ViewGroup) strip.getChildAt(0)).getChildAt(i));
    }

    private View nothing(String q) {
        LinearLayout box = Hud.column(this);
        box.setPadding(dp(16), dp(40), dp(16), 0);
        box.addView(Hud.text(this, q.isEmpty() ? "Nothing installed yet" : "Nothing found for \"" + query + "\"", 18, Hud.TEXT, 800));
        box.addView(Hud.text(this, q.isEmpty() ? "Choose a language under All and tap Get. It then runs on this phone, also without internet." : "Try a name such as Python, a file ending such as .py, or what you want to make, such as games.", 14, Hud.DIM, 400), Hud.size(this, -1, -2, 0, 8, 0));
        return box;
    }

    /** Which machine this is for, and the filter. */
    private void head(List<Languages.Language> ready) {
        head.removeAllViews();
        if (Ubuntu.installed(this)) {
            File m = Ubuntu.root(this);
            int colour = Hud.colour(Ubuntu.release(m, "ID"));
            LinearLayout for_ = new LinearLayout(this);
            for_.setGravity(Gravity.CENTER_VERTICAL);
            for_.setMinimumHeight(dp(44));
            for_.addView(Hud.light(this, colour, !VmService.SESSIONS.isEmpty()), Hud.size(this, 9, 9, 0, 0, 2));
            for_.addView(Hud.text(this, "In " + Ubuntu.title(m), 14, colour, 700), Hud.size(this, -2, -2, 0, 0, 10));
            TextView more = Hud.text(this, LanguageJobs.reading() ? "looking" : "change", 13, Hud.DIM, 400);
            for_.addView(more, Hud.size(this, -2, -2, 0, 0, 12));
            for_.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x40FFFFFF), null, new android.graphics.drawable.ColorDrawable(-1)));
            for_.setContentDescription("In " + Ubuntu.title(m) + ". Choose another machine");
            for_.setOnClickListener(v -> machines());
            head.addView(for_);
        }
        LinearLayout tabs = new LinearLayout(this);
        String[] names = {"All", "Installed " + ready.size()};
        for (int i = 0; i < 2; i++) {
            boolean mine = i == 1;
            Button b = Hud.button(this, 0, names[i], mine == installed ? Hud.ACCENT : Hud.DIM, false, v -> { if (installed != mine) { installed = mine; fill(); } });
            b.setSelected(mine == installed);
            tabs.addView(b, Hud.size(this, 0, 42, 1, 4, i * 8));
        }
        head.addView(tabs);
        if (installed && !ready.isEmpty()) head.addView(Hud.text(this, "Together they use " + LanguageJobs.mb(LanguageJobs.total(ready.stream().map(Languages.Language::id).collect(Collectors.toList()))) + ".", 13, Hud.DIM, 400), Hud.size(this, -1, -2, 0, 12, 0));
    }

    /** What keeps everything from working, with the way out. */
    private void banner() {
        banner.removeAllViews();
        boolean none = !Ubuntu.installed(this);
        String text = Installer.running ? "Setting up Ubuntu. It goes on by itself when this is done." : LanguageJobs.problem != null ? LanguageJobs.problem : none ? "Languages run in a small Linux system on this phone. Ubuntu comes with the app and is ready in about a minute." : null;
        if (text == null) return;
        LinearLayout box = Hud.column(this);
        box.setPadding(dp(14), dp(12), dp(14), dp(14));
        int colour = LanguageJobs.problem != null && !Installer.running ? Hud.WARN : Hud.ACCENT;
        box.setBackground(new Hud.Frame(this, Hud.PANEL, Hud.fade(colour, 0x90), 12));
        box.addView(Hud.text(this, text, 14, Hud.TEXT, 400));
        if (Installer.running) {
            ProgressBar p = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            p.setProgressDrawable(new Hud.Blocks(this, Hud.ACCENT, 24, 10, true));
            p.setProgress(Math.max(0, Installer.percent));
            box.addView(p, Hud.size(this, -1, 10, 0, 12, 0));
        } else if (none) box.addView(Hud.button(this, R.drawable.ic_bolt, "Set up Ubuntu", Hud.ACCENT, true, v -> LanguageJobs.setUp(this, null)), Hud.size(this, -1, 48, 0, 12, 0));
        banner.addView(box);
    }

    private HorizontalScrollView strip() {
        HorizontalScrollView s = new HorizontalScrollView(this);
        s.setHorizontalScrollBarEnabled(false);
        s.setClipToPadding(false);
        s.setPadding(dp(16), dp(16), dp(8), 0);
        LinearLayout row = new LinearLayout(this);
        s.addView(row);
        for (String[] f : FEATURED) for (Languages.Language l : Languages.all(this)) if (l.id().equals(f[0])) {
            FrameLayout card = new FrameLayout(this);
            card.setBackground(Hud.press(this, new Hud.Frame(this, Hud.mix(l.colour(), 0.13f), Hud.fade(l.colour(), 0xA0), 16), 16));
            // A glimpse of the language behind everything else.
            TextView code = Hud.text(this, l.sample().text(), 11, Hud.fade(l.colour(), 0x48), 400);
            code.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            if (getResources().getConfiguration().fontScale > 1.3f) code.setVisibility(View.GONE);   // the texts need the room
            code.setHorizontallyScrolling(true);
            code.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(dp(150), dp(80), Gravity.END | Gravity.TOP);
            at.topMargin = dp(14);
            at.rightMargin = dp(8);
            card.addView(code, at);
            LinearLayout box = Hud.column(this);
            box.setPadding(dp(16), dp(14), dp(16), dp(14));
            box.addView(Hud.label(this, f[1], l.colour()));
            LinearLayout name = new LinearLayout(this);
            name.setGravity(Gravity.CENTER_VERTICAL);
            View badge = new View(this);
            badge.setBackground(l.badge(this, 50));
            name.addView(badge, Hud.size(this, 50, 50, 0, 0, 0));
            name.addView(Hud.text(this, l.name(), 22, Hud.TEXT, 800), Hud.size(this, -2, -2, 0, 0, 14));
            box.addView(name, Hud.size(this, -1, -2, 0, 12, 0));
            LinearLayout low = new LinearLayout(this);
            low.setGravity(Gravity.CENTER_VERTICAL);
            TextView about = Hud.text(this, l.about(), 13, Hud.TEXT, 400);
            about.setMaxLines(3);
            about.setEllipsize(TextUtils.TruncateAt.END);
            low.addView(about, Hud.size(this, 0, -2, 1, 0, 0));
            StateButton b = new StateButton(this);
            low.addView(b, Hud.size(this, -2, 48, 0, 0, 10));
            box.addView(low, Hud.size(this, -1, -2, 0, 10, 0));
            card.addView(box);
            card.setTag(new Cell(null, null, null, null, b));
            ((Cell) card.getTag()).language = l;
            card.setOnClickListener(v -> show(l.id()));
            row.addView(card, Hud.size(this, 300, -1, 0, 0, row.getChildCount() == 0 ? 0 : 10));
        }
        return s;
    }

    private static final class Cell {
        final View badge;
        final TextView name, info, size;
        final StateButton button;
        Languages.Language language;
        Cell(View badge, TextView name, TextView info, TextView size, StateButton button) { this.badge = badge; this.name = name; this.info = info; this.size = size; this.button = button; }
    }

    private View cell() {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(9), dp(12), dp(9));
        r.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x30FFFFFF), null, new android.graphics.drawable.ColorDrawable(-1)));
        View badge = new View(this);
        r.addView(badge, Hud.size(this, 48, 48, 0, 0, 0));
        LinearLayout texts = Hud.column(this);
        TextView name = Hud.text(this, "", 16, Hud.TEXT, 700), info = Hud.text(this, "", 12, Hud.DIM, 400), size = Hud.text(this, "", 12, 0xFFB4C6CB, 400);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.END);
        info.setMaxLines(3);
        info.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name);
        texts.addView(info, Hud.size(this, -1, -2, 0, 2, 0));
        texts.addView(size, Hud.size(this, -1, -2, 0, 2, 0));
        r.addView(texts, Hud.size(this, 0, -2, 1, 0, 14));
        StateButton b = new StateButton(this);
        r.addView(b, Hud.size(this, -2, 48, 0, 0, 8));
        Cell c = new Cell(badge, name, info, size, b);
        r.setTag(c);
        r.setOnClickListener(v -> show(c.language.id()));
        return r;
    }

    private void bind(View v) {
        Cell c = (Cell) v.getTag();
        Languages.Language l = c.language;
        LanguageJobs.State s = state(l);
        c.button.show(l, s, v2 -> act(l, s.kind()));
        if (c.info == null) return;
        String size = s.load() + s.size() > 0 && s.size() < 1_000_000 ? "Under 1 MB" : s.load() + s.size() > 0 ? "Downloads " + LanguageJobs.mb(s.load()) + ", takes " + LanguageJobs.mb(s.size()) : l.size() == 0 ? "" : "About " + l.size() + " MB";
        boolean busy = s.kind() == LanguageJobs.Kind.BUSY, failed = s.kind() == LanguageJobs.Kind.FAILED;
        c.info.setMaxLines(failed ? 6 : 2);
        c.info.setTextColor(failed ? Hud.WARN : Hud.DIM);
        c.info.setText(failed ? s.text() : l.about());
        c.size.setTextColor(busy ? l.colour() : 0xFFB4C6CB);
        c.size.setVisibility(failed ? View.GONE : View.VISIBLE);
        c.size.setText(switch (s.kind()) {
            case BUSY -> s.text();
            case NONE -> "Not for this system";
            case READY -> l.preview() ? "Built into the app" : (s.version().isEmpty() ? "Installed" : "Version " + s.version()) + (s.size() > 0 ? ", " + LanguageJobs.mb(s.size()) : "");
            default -> size;
        });
    }

    /** The rows, which are used again as they leave the screen. */
    private final class Items extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int i) { return items.get(i) instanceof View ? IGNORE_ITEM_VIEW_TYPE : items.get(i) instanceof String ? 0 : 1; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int i) { return false; }

        @SuppressWarnings("unchecked") @Override public View getView(int i, View old, ViewGroup into) {
            Object o = items.get(i);
            if (o instanceof View v) return v;
            if (o instanceof String s) {
                TextView t = old != null ? (TextView) old : Hud.label(StoreActivity.this, "", Hud.DIM);
                t.setPadding(dp(16), dp(22), dp(16), dp(6));
                t.setText(s.toUpperCase(Locale.ROOT));
                return t;
            }
            List<Languages.Language> l = (List<Languages.Language>) o;
            LinearLayout row = (LinearLayout) old;
            if (row == null) {
                row = new LinearLayout(StoreActivity.this);
                for (int n = 0; n < (wide() ? 2 : 1); n++) row.addView(cell(), new LinearLayout.LayoutParams(0, -2, 1));
            }
            for (int n = 0; n < row.getChildCount(); n++) {
                View v = row.getChildAt(n);
                v.setVisibility(n < l.size() ? View.VISIBLE : View.INVISIBLE);
                if (n >= l.size()) continue;
                Cell c = (Cell) v.getTag();
                if (c.language != l.get(n)) {
                    c.language = l.get(n);
                    c.badge.setBackground(c.language.badge(StoreActivity.this, 48));
                    c.name.setText(c.language.name());
                }
                bind(v);
            }
            return row;
        }
    }

    // ---- What happens on its own, and what the buttons do ----

    /** Web pages are shown by the app itself, so they need no machine. */
    private static LanguageJobs.State state(Languages.Language l) {
        return l.preview() ? new LanguageJobs.State(LanguageJobs.Kind.READY, 100, "", "", 0, 0) : LanguageJobs.state(l.id());
    }

    @Override public void changed(String id) {
        if (open != null) {
            if (id == null || id.equals(open)) update(Languages.of(this, open));
        } else if (id == null) fill();
        else {
            for (int i = 0; i < list.getChildCount(); i++) if (list.getChildAt(i) instanceof ViewGroup row && row != strip) for (int n = 0; n < row.getChildCount(); n++) if (row.getChildAt(n).getTag() instanceof Cell c && c.language != null && c.language.id().equals(id)) bind(row.getChildAt(n));
            ViewGroup cards = (ViewGroup) strip.getChildAt(0);
            for (int i = 0; i < cards.getChildCount(); i++) if (((Cell) cards.getChildAt(i).getTag()).language.id().equals(id)) bind(cards.getChildAt(i));
        }
    }

    private void act(Languages.Language l, LanguageJobs.Kind k) {
        switch (k) {
            case READY -> edit(l.sample());
            case BUSY -> LanguageJobs.cancel(l.id());
            case NONE -> tell(l.name() + " is not for this system", state(l).text() + (Ubuntu.machines(this).size() > 1 ? " Another machine may have it: tap the machine's name above the list to change." : ""));
            default -> get(l);
        }
    }

    private void get(Languages.Language l) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);   // it says when it is ready; without, everything works as well
        if (Ubuntu.installed(this)) { if (LanguageJobs.problem == null) LanguageJobs.get(this, l.id()); else tell("Not now", LanguageJobs.problem); return; }
        if (Installer.running) { tell("Almost there", "Ubuntu is still being set up. Tap Get again when that is done."); return; }
        new AlertDialog.Builder(this).setTitle("Set up Linux first?").setMessage(l.name() + " runs in a small Linux system on this phone. Ubuntu comes with the app and is ready in about a minute. " + l.name() + " follows by itself.")
                .setNegativeButton("Cancel", null).setPositiveButton("Set up", (d, w) -> { LanguageJobs.setUp(this, l.id()); }).show();
    }

    private void tell(String title, String text) { new AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("OK", null).show(); }

    /** Puts an example into the user's files and opens it. One that was changed there is not lost. */
    private void edit(Languages.Sample e) {
        File f = new File(Code.folder(this), e.file());
        String there = f.exists() ? Ubuntu.read(f) : null;
        if (there == null || there.equals(e.text())) { copy(e, f); return; }
        new AlertDialog.Builder(this).setTitle("You have changed " + e.file()).setMessage("Open your version, or replace it with the example as it was?")
                .setNeutralButton("Cancel", null).setNegativeButton("Replace", (d, w) -> copy(e, f)).setPositiveButton("Open mine", (d, w) -> Code.open(this, f)).show();
    }

    private void copy(Languages.Sample e, File f) {
        try { Files.write(f.toPath(), e.text().getBytes(StandardCharsets.UTF_8)); Code.open(this, f); }
        catch (IOException x) { Log.w("VirtualMachine", "example", x); tell("The example could not be saved", "Check that the phone has free storage, then try again."); }
    }

    private void machines() {
        Sheet s = new Sheet(this, "Machine", "Languages are added to this one", Hud.ACCENT);
        for (File m : Ubuntu.machines(this)) if (!Engine.volt(m)) s.item(R.drawable.ic_box, Ubuntu.title(m), m.equals(Ubuntu.root(this)), () -> use(m));
        s.show();
    }

    /** Only one machine runs at a time, so another one that runs is turned off first, after a question. */
    private void use(File m) {
        if (m.equals(Ubuntu.root(this))) return;
        Runnable go = () -> { Ubuntu.use(this, m); if (VmService.ui != null) VmService.ui.showHome(); LanguageJobs.refresh(this); };
        if (VmService.SESSIONS.isEmpty()) { go.run(); return; }
        String now = Ubuntu.title(Ubuntu.root(this));
        new AlertDialog.Builder(this).setTitle("Turn off " + now + "?").setMessage("One machine runs at a time. " + now + " closes, with every program open in it." + (Guard.installing() ? "\n\nIt is still installing programs. That stops halfway." : ""))
                .setNegativeButton("Cancel", null).setPositiveButton("Turn off", (d, w) -> VmService.closeAll(this, go)).show();
    }

    // ---- One language ----

    private void show(String id) {
        Languages.Language l = Languages.of(this, id);
        if (l == null) { list(); return; }
        open = id;
        details(l, 0);
    }

    private void details(Languages.Language l, int scroll) {
        LinearLayout box = cover("Languages", this::list);
        LanguageJobs.State s = state(l);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        View badge = new View(this);
        badge.setBackground(l.badge(this, 84));
        top.addView(badge, Hud.size(this, 84, 84, 0, 0, 0));
        LinearLayout name = Hud.column(this);
        name.addView(Hud.text(this, l.name(), 28, Hud.TEXT, 800));
        name.addView(Hud.text(this, l.group(), 13, l.colour(), 700));
        top.addView(name, Hud.size(this, 0, -2, 1, 0, 16));
        box.addView(top);
        box.addView(Hud.text(this, l.about(), 15, Hud.TEXT, 400), Hud.size(this, -1, -2, 0, 14, 0));
        status = Hud.column(this);
        box.addView(status, Hud.size(this, -1, -2, 0, 4, 0));
        shown = null;
        update(l);

        LinearLayout facts = Hud.column(this);
        if (s.load() + l.load() > 0 && s.kind() != LanguageJobs.Kind.READY) fact(facts, "To download", s.load() > 0 ? LanguageJobs.mb(s.load()) : "about " + l.load() + " MB");
        if (s.size() > 0 || l.size() > 0) fact(facts, "On the phone", s.size() > 0 ? LanguageJobs.mb(s.size()) : "about " + l.size() + " MB");
        if (!s.version().isEmpty()) fact(facts, "Version", s.version());
        if (!l.exts().isEmpty()) fact(facts, "File endings", "." + String.join("  .", l.exts()));
        box.addView(facts, Hud.size(this, -1, -2, 0, 20, 0));

        box.addView(Hud.label(this, "How it looks", Hud.DIM), Hud.size(this, -1, -2, 0, 24, 0));
        TextView code = Hud.text(this, colour(l, l.sample().text().trim()), 13, Hud.TEXT, 400);
        code.setTextIsSelectable(true);
        HorizontalScrollView side = new HorizontalScrollView(this);
        side.setPadding(dp(14), dp(12), dp(14), dp(12));
        side.setBackground(new Hud.Frame(this, Hud.PANEL, Hud.LINE, 12));
        side.setHorizontalScrollBarEnabled(false);
        side.addView(code);
        box.addView(side, Hud.size(this, -1, -2, 0, 10, 0));
        box.addView(Hud.button(this, R.drawable.ic_folder, "Open in editor", l.colour(), false, v -> edit(l.sample())), Hud.size(this, -1, 48, 0, 10, 0));
        if (!l.more().isEmpty()) box.addView(Hud.label(this, "More examples", Hud.DIM), Hud.size(this, -1, -2, 0, 24, 2));
        for (Languages.Sample e : l.more()) box.addView(Hud.button(this, 0, e.name(), Hud.TEXT, false, v -> edit(e)), Hud.size(this, -1, 48, 0, 8, 0));
        int at = scroll;
        if (at > 0) details.post(() -> { if (details != null) details.scrollTo(0, at); });
    }

    private void fact(LinearLayout into, String name, String value) {
        LinearLayout r = new LinearLayout(this);
        r.addView(Hud.text(this, name, 14, Hud.DIM, 400), Hud.size(this, 0, -2, 1, 0, 0));
        r.addView(Hud.text(this, value, 14, Hud.TEXT, 700), Hud.size(this, -2, -2, 0, 0, 12));
        into.addView(r, Hud.size(this, -1, -2, 0, 8, 0));
    }

    /** The part of a language's page that follows its state: progress only moves, everything else is made again. */
    private void update(Languages.Language l) {
        if (status == null) return;
        LanguageJobs.State s = state(l);
        if (s.kind() == LanguageJobs.Kind.BUSY && shown == LanguageJobs.Kind.BUSY) {
            percent.setText(s.percent() < 0 ? "" : s.percent() + "%");
            bar.setProgress(Math.max(0, s.percent()));
            stage.setText(s.text());
            return;
        }
        if (shown != null && shown != s.kind()) { shown = s.kind(); details(l, details.getScrollY()); return; }   // the sizes and the version are new as well
        shown = s.kind();
        status.removeAllViews();
        File log = LanguageJobs.log(Ubuntu.root(this), l.id());
        switch (s.kind()) {
            case BUSY -> {
                LinearLayout line = new LinearLayout(this);
                line.setGravity(Gravity.BOTTOM);
                stage = Hud.text(this, s.text(), 14, Hud.TEXT, 400);
                line.addView(stage, Hud.size(this, 0, -2, 1, 0, 0));
                percent = Hud.text(this, s.percent() < 0 ? "" : s.percent() + "%", 26, l.colour(), 800);
                line.addView(percent, Hud.size(this, -2, -2, 0, 0, 10));
                status.addView(line, Hud.size(this, -1, -2, 0, 10, 0));
                bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                bar.setProgressDrawable(new Hud.Blocks(this, l.colour(), 24, 12, true));
                bar.setProgress(Math.max(0, s.percent()));
                status.addView(bar, Hud.size(this, -1, 12, 0, 8, 0));
                LinearLayout row = new LinearLayout(this);
                row.addView(Hud.button(this, R.drawable.ic_close, "Stop", Hud.TEXT, false, v -> LanguageJobs.cancel(l.id())), Hud.size(this, 0, 50, 1, 0, 0));
                row.addView(Hud.button(this, R.drawable.ic_terminal, "Output", Hud.DIM, false, v -> output(l, log)), Hud.size(this, 0, 50, 1, 0, 8));
                status.addView(row, Hud.size(this, -1, -2, 0, 14, 0));
            }
            case READY -> {
                note(l, log);
                status.addView(Hud.button(this, R.drawable.ic_folder, "Open", l.colour(), true, v -> edit(l.sample())), Hud.size(this, -1, 52, 0, 12, 0));
                if (l.preview()) return;
                LinearLayout row = new LinearLayout(this);
                if (l.repl() != null) row.addView(Hud.button(this, R.drawable.ic_terminal, "Prompt", l.colour(), false, v -> prompt(l)), Hud.size(this, 0, 50, 1, 0, 0));
                if (l.libHint() != null) row.addView(Hud.button(this, R.drawable.ic_plus, "Library", l.colour(), false, v -> library(l)), Hud.size(this, 0, 50, 1, 0, row.getChildCount() == 0 ? 0 : 8));
                if (row.getChildCount() > 0) status.addView(row, Hud.size(this, -1, -2, 0, 8, 0));
                status.addView(Hud.button(this, R.drawable.ic_trash, "Remove", Hud.DIM, false, v -> remove(l, s)), Hud.size(this, -1, 48, 0, 8, 0));
            }
            case NONE -> status.addView(Hud.text(this, "Not for this system. " + s.text(), 14, Hud.WARN, 400), Hud.size(this, -1, -2, 0, 12, 0));
            default -> {
                note(l, log);
                boolean failed = s.kind() == LanguageJobs.Kind.FAILED;
                status.addView(Hud.button(this, failed ? R.drawable.ic_update : R.drawable.ic_plus, failed ? "Try again" : "Get", l.colour(), true, v -> get(l)), Hud.size(this, -1, 52, 0, 12, 0));
            }
        }
    }

    /** What went wrong last, with the way to the details. */
    private void note(Languages.Language l, File log) {
        String why = LanguageJobs.failure(l.id());
        if (why == null) return;
        status.addView(Hud.text(this, why, 14, Hud.WARN, 400), Hud.size(this, -1, -2, 0, 12, 0));
        if (log.exists()) status.addView(Hud.button(this, R.drawable.ic_terminal, "Output", Hud.DIM, false, v -> output(l, log)), Hud.size(this, -1, 46, 0, 10, 0));
    }

    /** What the installer writes, as it comes. */
    private void output(Languages.Language l, File log) {
        LinearLayout box = cover(l.name(), () -> show(l.id()));
        status = null;
        TextView t = output = Hud.text(this, "", 11, Hud.TEXT, 400);
        t.setTextIsSelectable(true);
        box.addView(t);
        ScrollView s = details;
        String[] last = {null};
        new Runnable() {
            @Override public void run() {
                if (output != t || isDestroyed()) return;
                new Thread(() -> {
                    String now = LanguageJobs.tail(log, 24_000);
                    runOnUiThread(() -> {
                        if (output != t) return;
                        boolean end = last[0] == null || s.getScrollY() + s.getHeight() > box.getHeight() - dp(60);
                        if (!now.equals(last[0])) { t.setText(last[0] = now); if (end) s.post(() -> s.scrollTo(0, box.getHeight())); }
                        if (now.isEmpty()) t.setText("Nothing yet.");
                        t.postDelayed(this, 700);
                    });
                }, "language-output").start();
            }
        }.run();
    }

    private void prompt(Languages.Language l) {
        try {
            VmService.open(this, l.name(), "/bin/sh", "-c", "exec " + l.repl());
            if (VmService.ui != null) VmService.ui.showTerminal();
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("terminal", true));
        } catch (Exception e) { Log.w("VirtualMachine", "prompt", e); tell("It could not start", String.valueOf(e.getMessage())); }
    }

    private void library(Languages.Language l) {
        EditText e = field(l.libHint());
        LinearLayout box = Hud.column(this);
        box.setPadding(dp(24), dp(14), dp(24), 0);
        box.addView(e, Hud.size(this, -1, 48, 0, 0, 0));
        new AlertDialog.Builder(this).setTitle("Add a library to " + l.name()).setView(box).setNegativeButton("Cancel", null).setPositiveButton("Add", (d, w) -> {
            String name = e.getText().toString().trim();
            // A name that starts with a dash would be taken for an option.
            if (name.isEmpty() || name.startsWith("-")) Toast.makeText(this, "Type the name of a library.", Toast.LENGTH_LONG).show();
            else LanguageJobs.library(this, l.id(), name);
        }).show();
        e.requestFocus();
    }

    private void remove(Languages.Language l, LanguageJobs.State s) {
        new AlertDialog.Builder(this).setTitle("Remove " + l.name() + "?").setMessage((s.size() > 0 ? "This frees about " + LanguageJobs.mb(s.size()) + ". " : "") + "Your own files stay. You can get it again at any time.")
                .setNegativeButton("Cancel", null).setPositiveButton("Remove", (d, w) -> LanguageJobs.remove(this, l.id())).show();
    }

    /** Colours for comments, strings, numbers and the language's own words. */
    private static CharSequence colour(Languages.Language l, String t) {
        SpannableString out = new SpannableString(t);
        Languages.Lex lex = l.lex();
        List<String[]> marks = new ArrayList<>(Arrays.asList(lex.block()));   // where a comment starts and ends
        for (String m : lex.line()) marks.add(new String[]{m, "\n"});
        Set<String> words = new HashSet<>(), fixed = new HashSet<>();
        for (String[] w : new String[][]{lex.keywords(), lex.types()}) for (String x : w) words.add(lex.ignoresCase() ? x.toLowerCase(Locale.ROOT) : x);
        for (String x : lex.constants()) fixed.add(lex.ignoresCase() ? x.toLowerCase(Locale.ROOT) : x);
        for (int i = 0; i < t.length(); ) {
            int end = i, c = 0;
            for (String[] m : marks) if (!m[0].isEmpty() && t.startsWith(m[0], i)) { int e = t.indexOf(m[1], i + m[0].length()); end = e < 0 ? t.length() : e + m[1].length(); c = Hud.DIM; break; }
            for (int n = 0; c == 0 && n < lex.strings().length; n++) {
                String q = lex.strings()[n];
                if (q.isEmpty() || !t.startsWith(q, i)) continue;
                for (end = i + q.length(); end < t.length() && !t.startsWith(q, end); end++) if (t.charAt(end) == '\\') end++;
                end = Math.min(t.length(), end + q.length());
                c = 0xFF7DFFD0;
            }
            if (c == 0 && Character.isLetterOrDigit(t.charAt(i))) {
                while (end < t.length() && (Character.isLetterOrDigit(t.charAt(end)) || t.charAt(end) == '_')) end++;
                String w = lex.ignoresCase() ? t.substring(i, end).toLowerCase(Locale.ROOT) : t.substring(i, end);
                c = Character.isDigit(w.charAt(0)) || fixed.contains(w) ? Hud.WARN : words.contains(w) ? 0xFFC792EA : 0;
            }
            if (c != 0) out.setSpan(new ForegroundColorSpan(c), i, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            i = Math.max(i + 1, end);
        }
        return out;
    }

    private int dp(float v) { return Hud.dp(this, v); }

    /** The one button of a language. While it installs this is a ring that fills up, and a tap stops it. */
    private static final class StateButton extends View {
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private String label = "", said = "";
        private int percent = -2, colour, shownPercent;
        private boolean busy;

        StateButton(Context c) {
            super(c);
            text.setTypeface(Hud.font(c, 700));
            text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15, getResources().getDisplayMetrics()));
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Hud.dp(c, 3.5f));
            setFocusable(true);
        }

        void show(Languages.Language l, LanguageJobs.State s, View.OnClickListener tap) {
            boolean wait = s.kind() == LanguageJobs.Kind.UNKNOWN && LanguageJobs.reading();
            String now = switch (s.kind()) { case READY -> "Open"; case BUSY -> s.percent() < 0 ? "" : s.percent() + "%"; case NONE -> "Why"; case FAILED -> "Try again"; default -> wait ? "\u2026" : "Get"; };
            int c = switch (s.kind()) { case READY, NONE -> s.kind() == LanguageJobs.Kind.READY ? Hud.TEXT : Hud.DIM; case FAILED -> Hud.WARN; case BUSY -> l.colour(); default -> wait ? Hud.DIM : Hud.ACCENT; };
            setOnClickListener(wait ? null : v -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); tap.onClick(v); });
            String say = busy(s) ? "Stop installing " + l.name() : s.kind() == LanguageJobs.Kind.NONE ? "Why not " + l.name() : now + " " + l.name();
            if (!say.equals(said)) setContentDescription(said = say);
            if (now.equals(label) && c == colour && busy(s) == busy && s.percent() == shownPercent) return;
            boolean size = now.length() != label.length() || busy(s) != busy || c != colour;
            label = now;
            colour = c;
            busy = busy(s);
            shownPercent = s.percent();
            if (busy) setBackground(null);
            else if (size) setBackground(new android.graphics.drawable.InsetDrawable(Hud.press(getContext(), new Hud.Frame(getContext(), Hud.PANEL, Hud.fade(colour, 0x80), 7), 7), 0, Hud.dp(getContext(), 6), 0, Hud.dp(getContext(), 6)));
            if (size) requestLayout();
            invalidate();
        }

        private static boolean busy(LanguageJobs.State s) { return s.kind() == LanguageJobs.Kind.BUSY; }

        @Override protected void onMeasure(int w, int h) {
            Context c = getContext();
            setMeasuredDimension(busy ? (int) text.measureText("100%") + Hud.dp(c, 46) : Math.max(Hud.dp(c, 68), (int) text.measureText(label) + Hud.dp(c, 26)), Math.max(MeasureSpec.getSize(h), Hud.dp(c, 48)));
        }

        @Override protected void onDraw(Canvas c) {
            float d = getResources().getDisplayMetrics().density, mid = getHeight() / 2f, base = mid - (text.ascent() + text.descent()) / 2;
            text.setColor(colour);
            if (!busy) { text.setTextAlign(Paint.Align.CENTER); c.drawText(label, getWidth() / 2f, base, text); return; }
            float r = 16 * d, x = getWidth() - r - 3 * d;
            text.setTextAlign(Paint.Align.RIGHT);
            c.drawText(label, x - r - 7 * d, base, text);
            oval.set(x - r, mid - r, x + r, mid + r);
            int lit = shownPercent < 0 ? 0 : Math.max(1, Math.round(shownPercent * 20 / 100f));
            for (int i = 0; i < 20; i++) { ring.setColor(i < lit ? colour : 0xFF2A3B41); c.drawArc(oval, i * 18 - 90 + 2, 14, false, ring); }
            c.drawRect(x - 4 * d, mid - 4 * d, x + 4 * d, mid + 4 * d, text);
        }

        @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
        @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo i) { super.onInitializeAccessibilityNodeInfo(i); i.setClassName(Button.class.getName()); }
    }
}
