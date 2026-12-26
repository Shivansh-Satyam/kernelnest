package dev.pocketvm.app;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The text of an open file, with everything that changes it: typing, undo, and the commands of a code editor. Knows nothing of the screen. */
final class CodeDoc {
    /** One line, and what was worked out about it. A changed line is a new one. */
    static final class Line {
        final String s;
        int start = -1, end;
        int[] tokens;
        /** Where each character begins, only for lines with more than plain letters. */
        float[] x;
        /** Where its rows begin when long lines are wrapped. */
        int[] rows;
        Line(String s) { this.s = s; }
    }

    record At(int line, int col) implements Comparable<At> {
        @Override public int compareTo(At o) { return line != o.line ? Integer.compare(line, o.line) : Integer.compare(col, o.col); }
    }

    private record Edit(At from, String removed, String added, int group, At cursor, At anchor) {}

    interface Watcher { /** Lines first to last (before the change) became first to now. */ void changed(int first, int last, int now); }

    private static final String OPEN = "([{", CLOSE = ")]}";
    private static final int MOST_UNDO = 3_000_000;
    private static final Pattern OPENS_BLOCK = Pattern.compile(".*(\\b(then|do|else|repeat|begin|try)|\\bdo\\s*\\|[^|]*\\|)\\s*$");

    final ArrayList<Line> lines = new ArrayList<>();
    At cursor = new At(0, 0), anchor = cursor;
    Watcher watcher = (a, b, c) -> { };
    /** Grows with every change, so that others can tell whether they have seen the newest text. */
    int version;
    private boolean windows;   // the file ends its lines with \r\n
    // What the language wants.
    String indent = "    ";
    boolean colon;             // a : at the end of a line begins a block
    Lex lex;
    private int fresh;         // the lines before this one have their colours

    private final ArrayDeque<Edit> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();
    private int group, depth, undoSize;
    private long lastTyped;

    CodeDoc(String text) { set(text); }

    private void set(String text) {
        windows = text.contains("\r\n");
        lines.clear();
        for (String s : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) lines.add(new Line(s));
    }

    @Override public String toString() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) { if (i > 0) b.append(windows ? "\r\n" : "\n"); b.append(lines.get(i).s); }
        return b.toString();
    }

    String line(int i) { return lines.get(i).s; }

    At clamp(At a) { int l = Math.max(0, Math.min(a.line, lines.size() - 1)); return new At(l, Math.max(0, Math.min(a.col, line(l).length()))); }

    boolean selected() { return !cursor.equals(anchor); }

    At from() { return cursor.compareTo(anchor) < 0 ? cursor : anchor; }

    At to() { return cursor.compareTo(anchor) < 0 ? anchor : cursor; }

    void select(At a, At c) { anchor = clamp(a); cursor = clamp(c); lastTyped = 0; }

    void go(At a) { select(a, a); }

    At end() { return new At(lines.size() - 1, line(lines.size() - 1).length()); }

    // Keyboards count characters from the start of the text.
    int offset(At a) { int n = a.col; for (int i = 0; i < a.line; i++) n += line(i).length() + 1; return n; }

    At at(int offset) {
        int n = Math.max(0, offset);
        for (int i = 0; i < lines.size(); i++) { int l = line(i).length(); if (n <= l) return new At(i, n); n -= l + 1; }
        return end();
    }

    String text(At a, At b) {
        if (a.line == b.line) return line(a.line).substring(a.col, b.col);
        StringBuilder s = new StringBuilder(line(a.line).substring(a.col));
        for (int i = a.line + 1; i < b.line; i++) s.append('\n').append(line(i));
        return s.append('\n').append(line(b.line), 0, b.col).toString();
    }

    String selection() { return text(from(), to()); }

    // ---- Changing it ----

    /** Every change goes through here. Returns where the new text ends, and puts the cursor there. */
    At replace(At a, At b, String with) {
        with = with.replace("\r\n", "\n").replace('\r', '\n');
        String was = text(a, b);
        if (was.equals(with)) { cursor = anchor = b; return b; }
        long now = System.currentTimeMillis();
        redo.clear();
        Edit last = undo.peek();
        // Letters typed one after the other come back together, word by word.
        boolean more = last != null && depth == 0 && now - lastTyped < 1500 && with.length() <= 1 && !with.equals("\n");
        if (more && was.isEmpty() && a.equals(end(last.from, last.added)) && last.group == group && !(with.isBlank() && !last.added.isBlank())) {
            undo.pop();
            undo.push(new Edit(last.from, last.removed, last.added + with, group, last.cursor, last.anchor));
        } else if (more && with.isEmpty() && last.added.isEmpty() && b.equals(last.from) && last.group == group) {
            undo.pop();
            undo.push(new Edit(a, was + last.removed, "", group, last.cursor, last.anchor));
        } else {
            if (depth == 0) group++;
            undo.push(new Edit(a, was, with, group, cursor, anchor));
        }
        undoSize += with.length() + was.length();
        while (undoSize > MOST_UNDO && undo.size() > 1) { Edit e = undo.removeLast(); undoSize -= e.added.length() + e.removed.length(); }
        lastTyped = now;
        return cursor = anchor = put(a, b, with);
    }

    private static At end(At from, String added) {
        int last = added.lastIndexOf('\n');
        if (last < 0) return new At(from.line, from.col + added.length());
        int n = 0;
        for (int i = 0; i < added.length(); i++) if (added.charAt(i) == '\n') n++;
        return new At(from.line + n, added.length() - last - 1);
    }

    private At put(At a, At b, String with) {
        String[] part = with.split("\n", -1);
        String head = line(a.line).substring(0, a.col), tail = line(b.line).substring(b.col);
        List<Line> in = new ArrayList<>(part.length);
        for (int i = 0; i < part.length; i++) in.add(new Line((i == 0 ? head : "") + part[i] + (i == part.length - 1 ? tail : "")));
        lines.subList(a.line, b.line + 1).clear();
        lines.addAll(a.line, in);
        fresh = Math.min(fresh, a.line);
        version++;
        watcher.changed(a.line, b.line, a.line + part.length - 1);
        return end(a, with);
    }

    /** Several changes that are undone in one step. */
    void together(Runnable r) {
        if (depth++ == 0) group++;
        try { r.run(); } finally { if (--depth == 0) { group++; lastTyped = 0; } }
    }

    boolean canUndo() { return !undo.isEmpty(); }

    boolean canRedo() { return !redo.isEmpty(); }

    void undo() {
        if (undo.isEmpty()) return;
        int g = undo.peek().group;
        Edit e = null;
        while (!undo.isEmpty() && undo.peek().group == g) {
            e = undo.pop();
            put(e.from, end(e.from, e.added), e.removed);
            redo.push(e);
        }
        cursor = clamp(e.cursor);
        anchor = clamp(e.anchor);
        lastTyped = 0;
        group++;
    }

    void redo() {
        if (redo.isEmpty()) return;
        int g = redo.peek().group;
        while (!redo.isEmpty() && redo.peek().group == g) {
            Edit e = redo.pop();
            cursor = anchor = put(e.from, end(e.from, e.removed), e.added);
            undo.push(e);
        }
        lastTyped = 0;
        group++;
    }

    /** Text from the clipboard or another program: goes in as it is. */
    void insert(String s) { replace(from(), to(), s); }

    /** What the user types: brackets and quotes come in pairs, and a new line starts where the code does. */
    void type(String s) {
        if (s.equals("\n")) { newline(); return; }
        if (s.length() != 1) { insert(s); return; }
        char c = s.charAt(0);
        int open = OPEN.indexOf(c), close = CLOSE.indexOf(c);
        boolean quote = c == '"' || c == '\'' || c == '`';
        if (selected()) {
            if (open < 0 && !quote) { insert(s); return; }
            At a = from(), b = to();
            String in = text(a, b);
            together(() -> replace(a, b, c + in + (quote ? c : CLOSE.charAt(open))));
            anchor = new At(a.line, a.col + 1);
            cursor = end(anchor, in);
            return;
        }
        String l = line(cursor.line);
        char next = cursor.col < l.length() ? l.charAt(cursor.col) : 0, prev = cursor.col > 0 ? l.charAt(cursor.col - 1) : 0;
        int in = kind(cursor);
        if ((close >= 0 || quote) && next == c && prev != '\\') { go(new At(cursor.line, cursor.col + 1)); return; }
        if (close >= 0 && !l.isEmpty() && l.substring(0, cursor.col).isBlank() && cursor.col > 0) {   // a } alone on its line goes back to where its block began
            At begin = open(cursor, OPEN.charAt(close));
            if (begin != null) { String space = space(line(begin.line)); together(() -> replace(new At(cursor.line, 0), cursor, space + c)); return; }
        }
        boolean free = (next == 0 || Character.isWhitespace(next) || CLOSE.indexOf(next) >= 0 || ",;:".indexOf(next) >= 0) && in != Lex.COMMENT;
        boolean pair = open >= 0 ? free && in != Lex.STRING
                : quote && free && in != Lex.STRING && prev != c && prev != '\\' && (!Lex.word(prev) || cursor.col < 2 || !Lex.word(l.charAt(cursor.col - 2))) && (lex == null || lex.strings.contains(s));
        if (!pair) { insert(s); return; }
        At a = cursor;
        together(() -> replace(a, a, s + (quote ? c : CLOSE.charAt(open))));
        cursor = anchor = new At(a.line, a.col + 1);
    }

    private static String space(String l) { int i = 0; while (i < l.length() && (l.charAt(i) == ' ' || l.charAt(i) == '\t')) i++; return l.substring(0, i); }

    private void newline() {
        At a = from(), b = to();
        String l = line(a.line), head = l.substring(0, a.col), tail = line(b.line).substring(b.col), space = space(head), h = head.stripTrailing();
        char last = h.isEmpty() ? 0 : h.charAt(h.length() - 1);
        boolean code = kind(new At(a.line, h.length())) != Lex.COMMENT;
        boolean deeper = code && (OPEN.indexOf(last) >= 0 || last == ':' && colon || OPENS_BLOCK.matcher(h).matches());
        boolean split = deeper && OPEN.indexOf(last) >= 0 && !tail.isBlank() && tail.stripLeading().charAt(0) == CLOSE.charAt(OPEN.indexOf(last));
        String add = "\n" + space + (deeper ? indent : "");
        together(() -> {
            At end = replace(a, new At(b.line, b.col + space(tail).length()), add + (split ? "\n" + space : ""));
            if (split) cursor = anchor = new At(a.line + 1, add.length() - 1);
            else cursor = anchor = end;
        });
    }

    void backspace() {
        if (selected()) { replace(from(), to(), ""); return; }
        At c = cursor;
        if (c.col == 0) { if (c.line > 0) replace(new At(c.line - 1, line(c.line - 1).length()), c, ""); return; }
        String l = line(c.line);
        char prev = l.charAt(c.col - 1), next = c.col < l.length() ? l.charAt(c.col) : 0;
        if (next != 0 && (OPEN.indexOf(prev) >= 0 && CLOSE.indexOf(prev) < 0 && CLOSE.charAt(OPEN.indexOf(prev)) == next || (prev == '"' || prev == '\'' || prev == '`') && next == prev)) {
            together(() -> replace(new At(c.line, c.col - 1), new At(c.line, c.col + 1), ""));
            return;
        }
        int n = 1;
        if (prev == ' ' && l.substring(0, c.col).isBlank() && !indent.contains("\t")) { n = c.col % indent.length(); if (n == 0) n = indent.length(); while (n > 1 && !l.substring(c.col - n, c.col).equals(" ".repeat(n))) n--; }
        else n = c.col - before(l, c.col);
        replace(new At(c.line, c.col - n), c, "");
    }

    void delete() {
        if (selected()) { replace(from(), to(), ""); return; }
        At c = cursor;
        String l = line(c.line);
        if (c.col < l.length()) replace(c, new At(c.line, after(l, c.col)), "");
        else if (c.line + 1 < lines.size()) replace(c, new At(c.line + 1, 0), "");
    }

    /** The place one visible character further: letters may be made of several parts. */
    static int after(String s, int i) {
        if (i >= s.length()) return s.length();
        i += Character.charCount(s.codePointAt(i));
        while (i < s.length() && joined(s, i)) i += Character.charCount(s.codePointAt(i));
        return i;
    }

    static int before(String s, int i) {
        if (i <= 0) return 0;
        do i -= Character.charCount(s.codePointBefore(i)); while (i > 0 && joined(s, i));
        return i;
    }

    private static boolean joined(String s, int i) {
        int c = s.codePointAt(i), t = Character.getType(c);
        return t == Character.NON_SPACING_MARK || t == Character.COMBINING_SPACING_MARK || t == Character.ENCLOSING_MARK || c == 0x200D || c >= 0xFE00 && c <= 0xFE0F || c >= 0x1F3FB && c <= 0x1F3FF || i > 0 && s.charAt(i - 1) == 0x200D;
    }

    void tab() {
        if (selected() && from().line != to().line) { shift(true); return; }
        At c = from();
        String l = line(c.line).substring(0, c.col);
        insert(indent.contains("\t") ? "\t" : " ".repeat(indent.length() - (l.isBlank() ? c.col % indent.length() : 0)));
    }

    /** Moves the chosen lines right or left by one step. */
    void shift(boolean right) {
        each(l -> {
            if (right) return l.isBlank() ? l : indent + l;
            if (l.startsWith("\t")) return l.substring(1);
            int n = 0;
            while (n < l.length() && n < Math.max(1, indent.replace("\t", "    ").length()) && l.charAt(n) == ' ') n++;
            return l.substring(n);
        });
    }

    private interface Change { String of(String line); }

    /** Changes every chosen line by itself and keeps the choice. */
    private void each(Change f) {
        At a = anchor, c = cursor;
        int first = from().line, last = to().line;
        if (last > first && to().col == 0) last--;
        StringBuilder b = new StringBuilder();
        for (int i = first; i <= last; i++) b.append(i > first ? "\n" : "").append(f.of(line(i)));
        int before = line(a.line).length(), beforeC = line(c.line).length(), end = last;
        together(() -> replace(new At(first, 0), new At(end, line(end).length()), b.toString()));
        anchor = clamp(new At(a.line, Math.max(0, a.col + line(a.line).length() - before)));
        cursor = clamp(new At(c.line, Math.max(0, c.col + line(c.line).length() - beforeC)));
    }

    void comment() {
        String mark = lex == null || lex.line.isEmpty() ? null : lex.line.get(0), open = "", close = "";
        if (mark == null) {
            if (lex == null) return;
            if (lex.script != null) { open = "<!-- "; close = " -->"; }
            else if (!lex.block.isEmpty()) { open = lex.block.get(0).get(0) + " "; close = " " + lex.block.get(0).get(1); }
            else return;
        } else open = mark + " ";
        String o = open, c = close;
        int first = from().line, last = to().line, least = 999;
        boolean all = true;
        for (int i = first; i <= last; i++) {
            String l = line(i);
            if (l.isBlank()) continue;
            all &= l.stripLeading().startsWith(o.trim());
            least = Math.min(least, space(l).length());
        }
        boolean off = all && least < 999;
        int at = least == 999 ? 0 : least;
        each(l -> {
            if (l.isBlank() && first != last) return l;
            if (!off) return (l.length() < at ? l + " ".repeat(at - l.length()) : l.substring(0, at)) + o + (l.length() > at ? l.substring(at) : "") + c;
            String space = space(l), r = l.substring(space.length() + o.trim().length());
            if (r.startsWith(" ")) r = r.substring(1);
            if (!c.isEmpty() && r.stripTrailing().endsWith(c.trim())) r = r.stripTrailing().substring(0, r.stripTrailing().length() - c.trim().length()).stripTrailing();
            return space + r;
        });
    }

    void duplicate() {
        if (selected()) { At b = to(); String s = selection(); together(() -> replace(b, b, s)); anchor = b; return; }
        At c = cursor;
        together(() -> replace(new At(c.line, line(c.line).length()), new At(c.line, line(c.line).length()), "\n" + line(c.line)));
        go(new At(c.line + 1, c.col));
    }

    void move(boolean down) {
        At a = anchor, c = cursor;
        int first = from().line, last = to().line;
        if (last > first && to().col == 0) last--;
        if (down ? last + 1 >= lines.size() : first == 0) return;
        int end = last, step = down ? 1 : -1;
        String in = text(new At(first, 0), new At(end, line(end).length()));
        together(() -> {
            if (down) replace(new At(first, 0), new At(end + 1, line(end + 1).length()), line(end + 1) + "\n" + in);
            else replace(new At(first - 1, 0), new At(end, line(end).length()), in + "\n" + line(first - 1));
        });
        select(new At(a.line + step, a.col), new At(c.line + step, c.col));
    }

    void deleteLine() {
        int first = from().line, last = to().line, col = cursor.col;
        together(() -> {
            if (last + 1 < lines.size()) replace(new At(first, 0), new At(last + 1, 0), "");
            else replace(first == 0 ? new At(0, 0) : new At(first - 1, line(first - 1).length()), end(), "");
        });
        go(new At(Math.min(first, lines.size() - 1), col));
    }

    // ---- Looking into it ----

    /** Works out the colours up to this line. */
    void colour(int last) {
        if (lex == null) return;
        last = Math.min(last, lines.size() - 1);
        for (int state = fresh == 0 ? 0 : lines.get(fresh - 1).end; fresh <= last; fresh++) {
            Line l = lines.get(fresh);
            if (l.tokens == null || l.start != state) lex.run(l, state);
            state = l.end;
        }
    }

    void language(Lex l) { lex = l; fresh = 0; for (Line x : lines) { x.tokens = null; x.start = -1; } }

    /** Whether the character before this place is in a comment, a text or in code. */
    int kind(At a) {
        if (lex == null) return Lex.TEXT;
        colour(a.line);
        Line l = lines.get(a.line);
        if (a.col == 0) return l.start > 0 && l.start < 1000 ? Lex.COMMENT : Lex.TEXT;
        int kind = Lex.TEXT, from = 0;
        for (int t : l.tokens) { if (t >> 4 >= a.col) break; kind = t & 15; from = t >> 4; }
        // Just after a text's last quote is outside of it.
        if (kind == Lex.STRING && a.col - from > 1 && l.s.charAt(a.col - 1) == l.s.charAt(from)) { boolean ends = true; for (int t : l.tokens) if (t >> 4 == a.col) ends = true; else if (t >> 4 < a.col && t >> 4 > from) ends = false; if (ends && a.col == l.s.length() || ends && next(l, a.col)) return Lex.TEXT; }
        return kind;
    }

    private static boolean next(Line l, int col) { for (int t : l.tokens) if (t >> 4 == col) return true; return false; }

    /** The bracket that belongs to the one next to the cursor: both places, or null. */
    At[] brackets() {
        if (selected()) return null;
        String l = line(cursor.line);
        for (int col : new int[]{cursor.col - 1, cursor.col}) {
            if (col < 0 || col >= l.length()) continue;
            char c = l.charAt(col);
            int open = OPEN.indexOf(c), close = CLOSE.indexOf(c);
            if (open < 0 && close < 0 || quiet(cursor.line, col)) continue;
            At here = new At(cursor.line, col), there = open >= 0 ? close(here, c, CLOSE.charAt(open)) : open(here, OPEN.charAt(close));
            if (there != null) return new At[]{here, there};
        }
        return null;
    }

    private boolean quiet(int line, int col) { int k = kind(new At(line, col + 1)); return k == Lex.STRING || k == Lex.COMMENT; }

    private At close(At a, char o, char c) {
        int deep = 0;
        for (int i = a.line; i < Math.min(lines.size(), a.line + 1000); i++) {
            String s = line(i);
            for (int j = i == a.line ? a.col : 0; j < Math.min(s.length(), 4000); j++) {
                char x = s.charAt(j);
                if (x != o && x != c || quiet(i, j)) continue;
                deep += x == o ? 1 : -1;
                if (deep == 0) return new At(i, j);
            }
        }
        return null;
    }

    /** The bracket that is open before this place. */
    private At open(At a, char o) {
        char c = CLOSE.charAt(OPEN.indexOf(o));
        int deep = 1;
        for (int i = a.line; i >= Math.max(0, a.line - 1000); i--) {
            String s = line(i);
            for (int j = Math.min(i == a.line ? a.col : s.length(), 4000) - 1; j >= 0; j--) {
                char x = s.charAt(j);
                if (x != o && x != c || quiet(i, j)) continue;
                deep += x == o ? -1 : 1;
                if (deep == 0) return new At(i, j);
            }
        }
        return null;
    }

    /** The word around this place, or null. */
    At[] word(At a) {
        String s = line(a.line);
        int i = a.col, j = a.col;
        while (i > 0 && Lex.word(s.charAt(i - 1))) i--;
        while (j < s.length() && Lex.word(s.charAt(j))) j++;
        if (i == j && j < s.length()) j = after(s, j);
        if (i == j && i > 0) i = before(s, i);
        return i == j ? null : new At[]{new At(a.line, i), new At(a.line, j)};
    }

    /** All places with this text, at most 9999. */
    List<At[]> find(Pattern p) {
        List<At[]> l = new ArrayList<>();
        for (int i = 0; i < lines.size() && l.size() < 9999; i++) {
            Matcher m = p.matcher(line(i));
            while (m.find() && l.size() < 9999) if (m.end() > m.start()) l.add(new At[]{new At(i, m.start()), new At(i, m.end())});
        }
        return l;
    }

    int replaceAll(List<At[]> all, String with) {
        At c = cursor;
        together(() -> { for (int i = all.size() - 1; i >= 0; i--) replace(all.get(i)[0], all.get(i)[1], with); });
        go(c);
        return all.size();
    }
}
