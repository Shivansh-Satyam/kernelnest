package dev.pocketvm.app;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Colours code, for every language with the same few rules: comments, strings, numbers and lists of words. It works line by line; what is
 * still open at the end of a line, such as a comment, is a number that the next line starts with.
 */
final class Lex {
    static final int TEXT = 0, KEYWORD = 1, TYPE = 2, CONSTANT = 3, STRING = 4, COMMENT = 5, NUMBER = 6, FUNCTION = 7, PUNCTUATION = 8;
    /** Lines longer than this are data and not code. */
    private static final int LONGEST = 4000;
    private static final int STRINGS = 1000, TAG = 2000, SCRIPT = 10_000, STYLE = 20_000;

    final List<String> line, strings;
    final List<List<String>> block;
    private final Set<String> keywords, types, constants;
    private final boolean exact;
    private final String inside, before;
    /** For pages: the rules for what is between script and style tags. Not null means that this is markup. */
    Lex script, style;

    private int[] out = new int[64];
    private int n;

    Lex(List<String> line, List<List<String>> block, List<String> strings, String keywords, String types, String constants, boolean exact) {
        this.line = line;
        this.block = block;
        this.strings = strings;
        this.exact = exact;
        this.keywords = words(keywords);
        this.types = words(types);
        this.constants = words(constants);
        // Some languages have words such as #include, @override or set-car!
        StringBuilder in = new StringBuilder(), first = new StringBuilder();
        for (Set<String> s : List.of(this.keywords, this.types, this.constants)) for (String w : s) {
            if (!word(w.charAt(0)) && w.length() > 1 && first.indexOf(w.substring(0, 1)) < 0) first.append(w.charAt(0));
            for (int i = 1; i < w.length(); i++) if (!word(w.charAt(i)) && word(w.charAt(0)) && in.indexOf(w.substring(i, i + 1)) < 0) in.append(w.charAt(i));
        }
        inside = in.toString();
        before = first.toString();
    }

    private Set<String> words(String s) { return new HashSet<>(Arrays.asList((exact ? s : s.toLowerCase()).trim().split("\\s+"))) {{ remove(""); }}; }

    Set<String> all() { Set<String> s = new HashSet<>(keywords); s.addAll(types); s.addAll(constants); return s; }

    static boolean word(char c) { return Character.isLetterOrDigit(c) || c == '_' || c == '$' || Character.isSurrogate(c); }

    /** Fills in the line's colours. Each entry is where a colour starts, times 16, plus the colour. */
    void run(CodeDoc.Line l, int state) {
        n = 0;
        l.start = state;
        int to = Math.min(l.s.length(), LONGEST);
        l.end = script != null ? page(l.s, to, state) : code(l.s, 0, to, state);
        if (to < l.s.length()) add(to, TEXT);
        l.tokens = Arrays.copyOf(out, n);
    }

    private void add(int at, int type) {
        if (n > 0 && (out[n - 1] & 15) == type) return;
        if (n > 0 && out[n - 1] >> 4 == at) n--;
        if (n == out.length) out = Arrays.copyOf(out, n * 2);
        out[n++] = at << 4 | type;
    }

    private int code(String s, int i, int to, int state) {
        if (state > 0 && state < STRINGS) {
            List<String> b = block.get(Math.min(state, block.size()) - 1);
            add(i, quote(b.get(0)) ? STRING : COMMENT);
            int end = s.indexOf(b.get(1), i);
            if (end < 0 || end >= to) return state;
            i = end + b.get(1).length();
        } else if (state >= STRINGS) {
            add(i, STRING);
            i = string(s, i, to, "`");
            if (i < 0) return state;
        }
        next:
        while (i < to) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t') { i++; continue; }
            for (int b = 0; b < block.size(); b++) if (at(s, i, block.get(b).get(0))) {
                String open = block.get(b).get(0), close = block.get(b).get(1);
                add(i, quote(open) ? STRING : COMMENT);
                int end = s.indexOf(close, i + open.length());
                if (end < 0 || end >= to) return b + 1;
                i = end + close.length();
                continue next;
            }
            for (String p : line) if (at(s, i, p) && !(p.equals("#") && i > 0 && (word(s.charAt(i - 1)) || s.charAt(i - 1) == '{'))) { add(i, COMMENT); return 0; }
            for (String q : strings) if (at(s, i, q)) {
                boolean lines = q.equals("`");
                int end = q.equals("'") && i > 0 && word(s.charAt(i - 1)) ? -1 : string(s, i + q.length(), to, q);
                // A single ' that never closes is not text, but for example a lifetime in Rust.
                if (end < 0 && (q.equals("'") || q.equals("/"))) break;
                add(i, STRING);
                if (end < 0) return lines ? STRINGS : 0;
                i = end;
                continue next;
            }
            if (Character.isDigit(c) || c == '.' && i + 1 < to && Character.isDigit(s.charAt(i + 1))) {
                add(i, NUMBER);
                for (i++; i < to; i++) {
                    char d = s.charAt(i);
                    if (d == '.' ? i + 1 >= to || !Character.isDigit(s.charAt(i + 1)) : (d == '+' || d == '-') ? "eEpP".indexOf(s.charAt(i - 1)) < 0 || s.startsWith("0x", i - 2) : !word(d)) break;
                }
                continue;
            }
            if (word(c) || before.indexOf(c) >= 0) {
                int from = i++;
                while (i < to && (word(s.charAt(i)) || inside.indexOf(s.charAt(i)) >= 0 && i + 1 < to && word(s.charAt(i + 1)))) i++;
                String w = s.substring(from, i), key = exact ? w : w.toLowerCase();
                int type = TEXT;
                if (keywords.contains(key)) type = KEYWORD;
                else if (types.contains(key)) type = TYPE;
                else if (constants.contains(key)) type = CONSTANT;
                else if (!word(c)) { add(from, PUNCTUATION); i = from + 1; continue; }
                else if (i < to && w.length() <= 2 && strings.contains(s.substring(i, i + 1)) && s.charAt(i) != '`' && Character.isLetter(c)) {   // f"..." and the like
                    boolean three = false;
                    for (List<String> b : block) three |= at(s, i, b.get(0));
                    add(from, STRING);
                    if (three) continue;
                    String q = s.substring(i, i + 1);
                    int end = string(s, i + 1, to, q);
                    if (end < 0) return 0;
                    i = end;
                    continue;
                }
                else if (i < to && s.charAt(i) == '(') type = FUNCTION;
                else if (exact && Character.isUpperCase(c) && w.length() > 1 && !w.equals(w.toUpperCase())) type = TYPE;
                add(from, type);
                continue;
            }
            add(i++, PUNCTUATION);
        }
        return 0;
    }

    /** Where the text ends, or -1. */
    private static int string(String s, int i, int to, String close) {
        for (; i < to; i++) {
            if (s.charAt(i) == '\\') i++;
            else if (s.startsWith(close, i)) return i + close.length();
        }
        return -1;
    }

    private boolean at(String s, int i, String p) {
        if (!s.regionMatches(!exact, i, p, 0, p.length())) return false;
        return !Character.isLetter(p.charAt(0)) || (i == 0 || !word(s.charAt(i - 1))) && (!Character.isLetter(p.charAt(p.length() - 1)) || i + p.length() >= s.length() || !word(s.charAt(i + p.length())));   // a word such as REM
    }

    private static boolean quote(String s) { return s.startsWith("\"") || s.startsWith("'"); }

    private int page(String s, int to, int state) {
        int i = 0;
        while (true) {
            if (state >= SCRIPT) {
                boolean css = state >= STYLE;
                Lex in = css ? style : script;
                int end = s.toLowerCase().indexOf(css ? "</style" : "</script", i), stop = end < 0 || end > to ? to : end;
                in.out = out; in.n = n;
                int left = in.code(s, i, stop, state - (css ? STYLE : SCRIPT));
                out = in.out; n = in.n;
                if (end < 0 || end > to) return (css ? STYLE : SCRIPT) + left;
                i = end;
                state = 0;
            }
            if (state == 1) {
                add(i, COMMENT);
                int end = s.indexOf("-->", i);
                if (end < 0) return 1;
                i = end + 3;
                state = 0;
            }
            if (state == 0) {
                if (i >= to) return 0;
                int open = s.indexOf('<', i);
                if (open != i) add(i, TEXT);
                if (open < 0 || open >= to) return 0;
                i = open;
                if (s.startsWith("<!--", i)) { state = 1; continue; }
                add(i, PUNCTUATION);
                int from = ++i;
                if (i < to && s.charAt(i) == '/') from = ++i;
                while (i < to && (word(s.charAt(i)) || "-!:?".indexOf(s.charAt(i)) >= 0)) i++;
                if (i > from) add(from, KEYWORD);
                String name = s.substring(from, i).toLowerCase();
                boolean closing = from > 1 && s.charAt(from - 1) == '/';
                state = TAG + (closing ? 0 : name.equals("script") ? 1 : name.equals("style") ? 2 : 0);
            }
            // In a tag, up to its >.
            while (i < to) {
                char c = s.charAt(i);
                if (c == '>') { add(i++, PUNCTUATION); state = state == TAG + 1 ? SCRIPT : state == TAG + 2 ? STYLE : 0; break; }
                if (c == '"' || c == '\'') { add(i, STRING); int end = s.indexOf(c, i + 1); if (end < 0 || end >= to) return state; i = end + 1; }
                else if (word(c)) { add(i, TYPE); while (i < to && (word(s.charAt(i)) || s.charAt(i) == '-' || s.charAt(i) == ':')) i++; }
                else { if (c != ' ') add(i, PUNCTUATION); i++; }
            }
            if (state >= TAG && state < SCRIPT) return state;
            if (i >= to && state == 0) return 0;
            if (i >= to) return state;
        }
    }
}
