package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Complex text without line breaks: its characters, their order and their forms. */
final class Paragraph {

    /** Before the text of a glyph that is only a part of what draws it. */
    static final String PART = "\0";

    private static final int ZWNJ = 0x200C;

    /** Marks that are drawn nearest to the letter (UTR #53): hamzas and small letters. */
    private static final Set<Integer> NEAREST = Set.of(0x0654, 0x0655, 0x0658, 0x06DC, 0x06E3, 0x06E7, 0x06E8, 0x08CA,
            0x08CB, 0x08CD, 0x08CE, 0x08CF, 0x08D3, 0x08F3);

    /**
     * Places of Hebrew points, by combining class: shin and sin dots, dagesh, rafe and holam before
     * the vowels below, of which patah and qamats come first.
     */
    private static final Map<Integer, Integer> HEBREW_ORDER = Map.of(24, 1, 25, 2, 21, 3, 23, 4, 19, 5, 17, 6, 18, 7);

    private final Font given;
    private final TrueTypeFont font; // the same, or null for a standard font: its text is only put in order
    final int[] chars;
    final int[] levels;
    private final int base;
    private final String[] forms;
    private final String[] scripts;
    private int split;
    private Set<Integer> syllablesAt; // where syllables start, once needed

    /** A glyph, its place, and what the glyphs it is one of say. */
    private record Placed(int glyph, long x, long y, String said) {
    }

    /** A character with the text it stands for and its form. */
    private record Formed(int c, String text, String form) {
    }

    Paragraph(TrueTypeFont font, String text, boolean strict) {
        this(font, text, strict, -1);
    }

    /** {@code base} is the level of the text: 0 from left to right, 1 from right to left, -1 as its first letter. */
    Paragraph(Font font, String text, boolean strict, int base) {
        this.given = font;
        this.font = font instanceof TrueTypeFont tt ? tt : null;
        this.chars = text.codePoints().toArray();
        if (strict) {
            for (int c : chars) {
                if (!has(font, c)) {
                    throw this.font != null ? this.font.noGlyph(c)
                            : new IllegalArgumentException("the font has no character " + Character.toString(c));
                }
            }
        }
        UnicodeText.Levels found = UnicodeText.levels(chars, base);
        this.levels = found.levels();
        this.base = found.base();
        this.forms = joiningForms(chars);
        this.scripts = scripts(chars);
    }

    private Paragraph(Paragraph other, Font font) {
        this.given = font;
        this.font = font instanceof TrueTypeFont tt ? tt : null;
        this.chars = other.chars;
        this.levels = other.levels;
        this.base = other.base;
        this.forms = other.forms;
        this.scripts = other.scripts;
    }

    /** The same text in another font. */
    Paragraph inFont(Font other) {
        return new Paragraph(this, other);
    }

    /** Whether a paragraph in {@code font} can have character {@code c}. */
    static boolean has(Font font, int c) {
        return font instanceof TrueTypeFont tt ? tt.has(c)
                : UnicodeText.isIgnorable(c) || font.canEncode(Character.toString(c));
    }

    /**
     * Whether a word may be cut before character {@code i}: not between a letter and its marks, or
     * inside a syllable of a script written in them.
     */
    boolean canBreak(int i) {
        int c = chars[i];
        if (syllablesAt == null) {
            syllablesAt = syllableStarts();
        }
        return UnicodeText.combiningClass(c) == 0 && !UnicodeText.isIgnorable(c)
                && UnicodeText.bidiClass(c) != UnicodeText.NSM
                && (syllablesAt.contains(i) || UnicodeText.syllabic(c) == 0 || !Syllables.isSyllabic(scripts[i]))
                && !(Syllables.isThai(scripts[i]) && i > 0 && Syllables.isJoined(chars[i - 1], c));
    }

    private Set<Integer> syllableStarts() {
        Set<Integer> out = new java.util.HashSet<>();
        int start = 0;
        for (int i = 1; i <= chars.length; i++) {
            if (i == chars.length || !scripts[i].equals(scripts[start])) {
                for (Syllables.Syllable s : Syllables.of(Arrays.copyOfRange(chars, start, i), scripts[start])) {
                    out.add(start + s.start());
                }
                for (int k = start; k < i && Syllables.isThai(scripts[start]); k++) {
                    out.add(k);
                }
                start = i;
            }
        }
        return out;
    }

    /** The glyphs of characters as the font's character map has them; each character's text with the first of them. */
    private List<Shaping.Glyph> glyphs(List<Syllables.Made> made, List<String> saidBy, Shaping.Substitutions gsub) {
        List<Shaping.Glyph> out = new ArrayList<>();
        int told = 0; // characters whose text a glyph has
        for (Syllables.Made m : made) {
            String text = m.start() >= told ? String.join("", saidBy.subList(m.start(), m.end())) : "";
            told = Math.max(told, m.end());
            Shaping.Glyph g = new Shaping.Glyph(font.glyph(m.c()), text, Shaping.BASE, "", false, m.start(), m.end());
            gsub.classify(g, m.c());
            g.hidden = UnicodeText.isIgnorable(m.c());
            out.add(g);
        }
        return out;
    }

    private static List<Syllables.Feature> features(String... tags) {
        return Arrays.stream(tags).map(t -> new Syllables.Feature(t, 0)).toList();
    }

    /** The glyphs of a run in a script written in syllables, in the order they are drawn. */
    private List<Shaping.Glyph> syllables(int start, int end, String script, Shaping.Substitutions gsub,
            List<String> saidBy) {
        int[] part = Arrays.copyOfRange(chars, start, end);
        for (int c : part) {
            saidBy.add(Character.toString(c));
        }
        List<Syllables.Made> made = Syllables.characters(part, script, font);
        List<Shaping.Glyph> run = glyphs(made, saidBy, gsub);
        try {
            if (gsub.damaged) {
                run.removeIf(g -> g.hidden);
                return run;
            }
            gsub.use(script);
            if (Syllables.isThai(script)) {
                gsub.start(run);
                gsub.stage(features("locl", "ccmp"), false, List.of());
                gsub.stage(font.isLigatures() ? features("rlig", "calt", "rclt", "liga", "clig")
                        : features("rlig", "calt", "rclt"), false, List.of());
                return gsub.end();
            }
            run = Syllables.shape(run, made.stream().mapToInt(Syllables.Made::c).toArray(), script, gsub,
                    font.isLigatures(), at -> {
                        int glyph = font.glyph(Syllables.CIRCLE);
                        if (glyph == 0) {
                            return null;
                        }
                        Shaping.Glyph g = new Shaping.Glyph(glyph, "", Shaping.BASE, "", false, at, at);
                        gsub.classify(g, Syllables.CIRCLE);
                        return g;
                    });
        } catch (FontFormatException e) {
            gsub.damaged = true;
            run = glyphs(made, saidBy, gsub);
            run.removeIf(g -> g.hidden);
            return run;
        }
        // A syllable whose glyphs are not in the order of its characters stands for them as a whole.
        int first = 0;
        for (int i = 1; i <= run.size(); i++) {
            if (i == run.size() || run.get(i).syllable != run.get(first).syllable) {
                List<Shaping.Glyph> group = run.subList(first, i);
                boolean inOrder = true;
                int low = group.get(0).start;
                int high = group.get(0).end;
                for (int k = 1; k < group.size(); k++) {
                    inOrder &= group.get(k - 1).start <= group.get(k).start;
                    low = Math.min(low, group.get(k).start);
                    high = Math.max(high, group.get(k).end);
                }
                if (!inOrder) {
                    for (Shaping.Glyph g : group) {
                        g.start = low;
                        g.end = high;
                    }
                }
                first = i;
            }
        }
        return run;
    }

    TextLine line() {
        return line(0, chars.length);
    }

    /** The characters from {@code start} to {@code end} as a line. */
    TextLine line(int start, int end) {
        return runs(start, lineLevels(start, end));
    }

    /** The characters from {@code start} to {@code end}, which have one level, as part of a line. */
    TextLine run(int start, int end, int level) {
        int[] found = new int[end - start];
        Arrays.fill(found, level);
        return runs(start, found);
    }

    /** The levels of the characters from {@code start} to {@code end} as a line. */
    int[] lineLevels(int start, int end) {
        return UnicodeText.lineLevels(Arrays.copyOfRange(chars, start, end), Arrays.copyOfRange(levels, start, end),
                base);
    }

    /** What {@link #longest} found: an index among the cuts, and the line up to there. */
    record Reach(int index, TextLine line) {
    }

    /**
     * The last of {@code cuts}, from {@code low} on, that a line from {@code start} can reach within
     * {@code limit}, and that line; {@code low} itself, if none does.
     */
    Reach longest(int start, List<Integer> cuts, int low, double limit) {
        TextLine line = line(start, cuts.get(low));
        int reach = 1;
        while (low + reach < cuts.size()) { // look twice as far each time, then between
            TextLine longer = line(start, cuts.get(low + reach));
            if (longer.width > limit) {
                break;
            }
            low += reach;
            line = longer;
            reach *= 2;
        }
        int high = Math.min(low + reach, cuts.size()) - 1;
        while (low < high) {
            int middle = (low + high + 1) / 2;
            TextLine longer = line(start, cuts.get(middle));
            if (longer.width <= limit) {
                low = middle;
                line = longer;
            } else {
                high = middle - 1;
            }
        }
        return new Reach(low, line);
    }

    private TextLine runs(int start, int[] found) {
        List<int[]> runs = new ArrayList<>();
        int first = 0;
        for (int i = 1; i <= found.length; i++) {
            if (i == found.length || found[i] != found[first] || !scripts[start + i].equals(scripts[start + first])) {
                runs.add(new int[] {start + first, start + i, found[first]});
                first = i;
            }
        }
        UnicodeText.reorder(runs);
        if (font == null) {
            StringBuilder text = new StringBuilder();
            for (int[] run : runs) {
                boolean rtl = (run[2] & 1) != 0;
                for (int i = 0; i < run[1] - run[0]; i++) {
                    int c = chars[rtl ? run[1] - 1 - i : run[0] + i];
                    if (!UnicodeText.isIgnorable(c)) {
                        text.appendCodePoint(rtl ? UnicodeText.mirror(c) : c);
                    }
                }
            }
            return TextLine.simple(given, given.encode(text.toString()));
        }
        List<Placed> placed = new ArrayList<>();
        List<Layout.Shaped> glyphs = new ArrayList<>();
        long pen = 0;
        synchronized (font) { // its layout tables hold the run being shaped
            for (int[] run : runs) {
                pen = shape(run[0], run[1], (run[2] & 1) != 0, pen, placed, glyphs);
            }
        }
        return line(placed, glyphs, pen);
    }

    /** Shapes a run of one direction and script; returns the pen's position after it. */
    private long shape(int start, int end, boolean rtl, long pen, List<Placed> placed, List<Layout.Shaped> glyphs) {
        Shaping tables = font.shaping();
        Shaping.GlyphClasses gdef = tables.classes;
        List<Shaping.Glyph> run = new ArrayList<>();
        List<String> saidBy = new ArrayList<>(); // the text of each character
        boolean apart = false;
        boolean cursive = false;
        String script = scripts[start];
        boolean syllabic = Syllables.isSyllabic(script);
        if (syllabic) {
            run = syllables(start, end, script, tables.substitutions, saidBy);
        }
        for (Formed formed : syllabic ? List.<Formed>of() : ordered(start, end)) {
            int c = formed.c();
            String text = formed.text();
            if (UnicodeText.isIgnorable(c)) {
                apart |= c == ZWNJ;
                continue;
            }
            int glyph = 0;
            int mirror = UnicodeText.mirror(c);
            if (rtl && mirror != c) {
                glyph = font.glyph(mirror);
                if (glyph != 0) {
                    text = Character.toString(mirror);
                }
            }
            if (glyph == 0) {
                glyph = font.glyph(c);
            }
            int kind = gdef.classes != null ? gdef.classes.of(glyph)
                    : UnicodeText.combiningClass(c) != 0 ? Shaping.MARK : Shaping.BASE;
            int at = text.isEmpty() ? Math.max(saidBy.size() - 1, 0) : saidBy.size();
            if (!text.isEmpty()) {
                saidBy.add(text);
            }
            run.add(new Shaping.Glyph(glyph, text, kind, formed.form(), apart, at, at + 1));
            apart = false;
            cursive |= !formed.form().isEmpty();
        }
        List<Shaping.Glyph> original = new ArrayList<>();
        for (Shaping.Glyph g : run) {
            original.add(new Shaping.Glyph(g.glyph, g.text, g.kind, "", false, g.start, g.start + 1));
        }
        try {
            if (!tables.substitutions.damaged && !syllabic) {
                tables.substitutions.apply(run, script, cursive, font.isLigatures());
            }
        } catch (FontFormatException e) { // the glyphs as they were
            tables.substitutions.damaged = true;
            run = original;
        }
        for (Shaping.Glyph g : run) {
            g.advance = font.advance(g.glyph);
        }
        try {
            if (!tables.positions.damaged) {
                tables.positions.apply(run, script, rtl, font.isKerning());
            }
        } catch (FontFormatException e) {
            tables.positions.damaged = true;
            for (Shaping.Glyph g : run) {
                g.x = 0;
                g.y = 0;
                g.chainY = 0;
                g.advance = font.advance(g.glyph);
                g.on = null;
                g.chain = null;
            }
        }
        if (font.isKerning() && !rtl) {
            kern(run);
        }
        boolean narrow = !syllabic || script.equals("sinh") || script.equals("mymr") || Syllables.isThai(script);
        // Marks take no room. One that no anchor places stays where its glyph draws it, over what is before.
        for (Shaping.Glyph g : run) {
            if (g.kind == Shaping.MARK && narrow) {
                if (g.on == null && !rtl) {
                    g.x -= g.advance;
                }
                g.advance = 0;
            }
        }
        for (int i = 0; i < run.size(); i++) {
            Shaping.Glyph g = run.get(rtl ? run.size() - 1 - i : i);
            g.placeX = pen;
            pen += font.width(g.glyph) + font.scale(g.advance - font.advance(g.glyph));
        }
        for (Shaping.Glyph g : run) { // what a mark is on comes before it
            long y = font.scale(g.y) + height(g);
            g.placeX = (g.on == null ? g.placeX : g.on.placeX) + font.scale(g.x);
            g.placeY = (g.on == null ? 0 : g.on.placeY) + y;
        }
        // Characters drawn as glyphs that do not each stand for some of them, in order, are marked with their text:
        // a letter in parts, which may be parts of other letters too, or a ligature with a mark inside.
        // Its base is drawn first, so that readers find it on the line and not where its dots are.
        List<Shaping.Glyph> order = new ArrayList<>();
        int from = 0;
        int reach = 0;
        for (int i = 0; i <= run.size(); i++) {
            if (i == run.size() || run.get(i).start >= reach) {
                List<Shaping.Glyph> cluster = new ArrayList<>(run.subList(from, i));
                if (i - from > 1) {
                    split = 1 - split; // tells it from the same letter next to it
                    int last = Math.min(reach, saidBy.size());
                    String said = split + String.join("",
                            saidBy.subList(Math.min(cluster.get(0).start, last), last));
                    for (Shaping.Glyph g : cluster) {
                        g.said = said;
                    }
                    if (rtl) {
                        Collections.reverse(cluster);
                    }
                } else if (syllabic && i > from && !cluster.get(0).text.isEmpty()) {
                    Shaping.Glyph g = cluster.get(0);
                    StringBuilder text = new StringBuilder();
                    for (String t : saidBy.subList(g.start, g.end)) {
                        text.append(UnicodeText.isIgnorable(t.codePointAt(0)) ? "" : t);
                    }
                    g.text = text.toString();
                    if (!g.text.isEmpty() && !font.drawnFor(g.glyph, g.text.codePointAt(0)).equals(g.text)) {
                        split = 1 - split; // it may stand for something else in another place
                        g.said = split + g.text;
                    }
                }
                order.addAll(cluster);
                from = i;
            }
            if (i < run.size()) {
                reach = Math.max(reach, run.get(i).end);
            }
        }
        if (rtl) {
            Collections.reverse(order);
        }
        for (Shaping.Glyph g : order) {
            placed.add(new Placed(g.glyph, g.placeX, g.placeY, g.said));
            glyphs.add(new Layout.Shaped(g.glyph, !g.text.isEmpty() && !g.said.isEmpty() ? PART + g.text : g.text));
        }
        return pen;
    }

    /** How far cursive connections raise a glyph. */
    private long height(Shaping.Glyph g) {
        List<Shaping.Glyph> path = new ArrayList<>();
        Shaping.Glyph node = g;
        while (node != null && !node.heightKnown) {
            path.add(node);
            node = node.chain;
        }
        long total = node != null ? node.height : 0;
        for (int i = path.size() - 1; i >= 0; i--) {
            node = path.get(i);
            total += font.scale(node.chainY);
            node.height = total;
            node.heightKnown = true;
        }
        return total;
    }

    /** Kerns a run from the font's legacy kern table, if that is what the font has. */
    private void kern(List<Shaping.Glyph> run) {
        Layout.Kerning kerns = font.legacyKerning();
        if (kerns == null) {
            return;
        }
        Shaping.Glyph previous = null;
        for (Shaping.Glyph g : run) {
            if (g.kind != Shaping.MARK) {
                if (previous != null) {
                    previous.advance += kerns.pair(previous.glyph, g.glyph);
                }
                previous = g;
            }
        }
    }

    private TextLine line(List<Placed> placed, List<Layout.Shaped> glyphs, long width) {
        List<TextLine.Part> parts = new ArrayList<>();
        Parser.ByteBuilder codes = new Parser.ByteBuilder();
        Parser.ByteBuilder run = new Parser.ByteBuilder();
        List<Object> items = new ArrayList<>();
        long pen = 0;
        long rise = 0;
        String said = "";
        for (Placed p : placed) {
            boolean other = p.y() != rise || !p.said().equals(said);
            if (other || p.x() != pen) {
                if (run.size() > 0) {
                    items.add(run.toArray());
                    run = new Parser.ByteBuilder();
                }
                if (other) {
                    if (!items.isEmpty()) {
                        parts.add(new TextLine.Part(rise, said, items));
                        items = new ArrayList<>();
                    }
                    rise = p.y();
                    said = p.said();
                }
                if (p.x() != pen) {
                    items.add(pen - p.x());
                }
            }
            byte[] code = {(byte) (p.glyph() >> 8), (byte) p.glyph()};
            run.add(code, 0, 2);
            codes.add(code, 0, 2);
            pen = p.x() + font.width(p.glyph());
        }
        if (run.size() > 0) {
            items.add(run.toArray());
            parts.add(new TextLine.Part(rise, said, items));
        }
        return new TextLine(codes.toArray(), width, parts, glyphs);
    }

    /** The feature for each letter's form: how it joins the letters around it. */
    private static String[] joiningForms(int[] chars) {
        int n = chars.length;
        int[] joined = new int[n]; // 1 to the letter before, 2 to the letter after
        String[] out = new String[n];
        int previous = -1;
        int before = 0;
        for (int i = 0; i < n; i++) {
            int t = UnicodeText.joiningType(chars[i]);
            out[i] = "";
            if (t == UnicodeText.TRANSPARENT) {
                continue;
            }
            if (previous >= 0
                    && (before == UnicodeText.LEFT || before == UnicodeText.DUAL || before == UnicodeText.CAUSING)
                    && (t == UnicodeText.RIGHT || t == UnicodeText.DUAL || t == UnicodeText.CAUSING)) {
                joined[previous] |= 2;
                joined[i] |= 1;
            }
            previous = i;
            before = t;
        }
        String[] names = {"isol", "fina", "init", "medi"};
        for (int i = 0; i < n; i++) {
            int t = UnicodeText.joiningType(chars[i]);
            if (UnicodeText.RIGHT <= t && t <= UnicodeText.CAUSING) {
                out[i] = names[joined[i]];
            }
        }
        return out;
    }

    /** The script of each character; common ones take that of the one before, or else the one after. */
    private static String[] scripts(int[] chars) {
        String[] out = new String[chars.length];
        String current = "";
        for (int i = 0; i < chars.length; i++) {
            String tag = UnicodeText.scriptTag(chars[i]);
            if (!tag.equals("zyyy") && !tag.equals("zinh")) {
                if (current.isEmpty()) {
                    Arrays.fill(out, 0, i, tag);
                }
                current = tag;
            }
            out[i] = current;
        }
        if (current.isEmpty()) {
            Arrays.fill(out, "DFLT");
        }
        return out;
    }

    /** A letter and the marks the font has in place of {@code c}; empty if it has not. */
    static List<Integer> parts(TrueTypeFont font, int c) {
        List<Integer> out = new ArrayList<>();
        while (font.glyph(c) == 0) {
            int[] parts = UnicodeText.decompose(c);
            if (parts == null || font.glyph(parts[1]) == 0) {
                return List.of();
            }
            c = parts[0];
            out.add(0, parts[1]);
        }
        out.add(0, c);
        return out;
    }

    private static int place(int mark) {
        int c = UnicodeText.combiningClass(mark);
        if (10 <= c && c <= 25) {
            return HEBREW_ORDER.getOrDefault(c, c);
        }
        return c == 33 ? 27 : 27 <= c && c <= 32 ? c + 1 : c; // the shadda is under the vowel
    }

    /**
     * Marks on one letter in the order they are drawn, from the letter outward: canonical order, but
     * Arabic as UTR #53 has it, and Hebrew with the points that change the letter first.
     */
    private static List<Integer> inOrder(List<Integer> marks) {
        List<Integer> sorted = new ArrayList<>(marks);
        sorted.sort((a, b) -> Integer.compare(place(a), place(b)));
        // A hamza or small letter goes nearest, unless another mark of its class comes before it.
        List<Integer> near = new ArrayList<>();
        List<Integer> rest = new ArrayList<>();
        Set<Integer> blocked = new java.util.HashSet<>();
        for (int m : sorted) {
            if (NEAREST.contains(m) && !blocked.contains(UnicodeText.combiningClass(m))) {
                near.add(m);
            } else {
                rest.add(m);
                blocked.add(UnicodeText.combiningClass(m));
            }
        }
        near.addAll(rest);
        return near;
    }

    /**
     * Characters with the text they stand for and their forms: the marks of each letter in order,
     * and a letter and mark as the one character the font has for them, or the reverse.
     */
    private List<Formed> ordered(int start, int limit) {
        List<Formed> out = new ArrayList<>();
        int i = start;
        while (i < limit) {
            int end = i + 1;
            while (end < limit && UnicodeText.combiningClass(chars[end]) != 0) {
                end++;
            }
            int c = chars[i];
            String form = forms[i];
            List<Integer> marks = new ArrayList<>();
            for (int k = i + 1; k < end; k++) {
                marks.add(chars[k]);
            }
            StringBuilder text = new StringBuilder().appendCodePoint(c);
            if (UnicodeText.combiningClass(c) != 0) { // marks without a letter
                marks.add(0, c);
                text.setLength(0);
            } else if (font.glyph(c) == 0) {
                List<Integer> parts = parts(font, c);
                if (!parts.isEmpty()) { // the marks it is made of stand for nothing themselves
                    out.add(new Formed(parts.get(0), text.toString(), form));
                    for (int m : parts.subList(1, parts.size())) {
                        out.add(new Formed(m, "", ""));
                    }
                    text.setLength(0);
                }
            }
            marks = inOrder(marks);
            if (text.length() > 0) {
                int last = 0;
                List<Integer> rest = new ArrayList<>();
                for (int m : marks) {
                    int whole = last != UnicodeText.combiningClass(m) ? UnicodeText.compose(c, m) : 0;
                    if (whole != 0 && font.glyph(whole) != 0) {
                        c = whole;
                        text.appendCodePoint(m);
                    } else {
                        last = UnicodeText.combiningClass(m);
                        rest.add(m);
                    }
                }
                out.add(new Formed(c, text.toString(), form));
                marks = rest;
            }
            for (int m : marks) {
                out.add(new Formed(m, Character.toString(m), ""));
            }
            i = end;
        }
        return out;
    }
}
