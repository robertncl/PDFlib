package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The OpenType layout tables of a font, for text that needs more than one glyph after another.
 *
 * <p>Text with letters written right to left or joined, or with combining marks, is shaped as the
 * Unicode Standard and the OpenType specification describe:
 *
 * <ul>
 *   <li>the bidirectional algorithm gives the order of the line (see {@link UnicodeText});
 *   <li>cursive letters, such as Arabic, get the form their neighbors call for (The Unicode
 *       Standard, 9.2: the {@code isol}, {@code fina}, {@code medi} and {@code init} features; see
 *       {@link Paragraph});
 *   <li>scripts written in syllables, such as Devanagari, are put in the order they are drawn (see
 *       {@link Syllables});
 *   <li>all GSUB lookup types apply, for the features {@code ccmp}, {@code locl}, {@code rlig},
 *       {@code calt}, {@code rclt}, {@code liga} and {@code clig}, with lookup flags and the GDEF
 *       table;
 *   <li>all GPOS lookup types apply, for {@code kern}, {@code mark}, {@code mkmk}, {@code curs},
 *       {@code dist}, {@code abvm} and {@code blwm}.
 * </ul>
 *
 * <p>A font is not trusted. Reads are bounds-checked, tables are read when a glyph first needs
 * them, and the work for a run of text is limited: a table that is damaged, or asks for more, is
 * left out, and the text drawn without it.
 */
final class Shaping {

    static final int BASE = 1;
    static final int LIGATURE = 2;
    static final int MARK = 3;
    private static final int MAX_NESTING = 6;

    private static final Set<String> FORMS = Set.of("isol", "fina", "medi", "init");
    private static final String[][] CURSIVE_STAGES = {{"ccmp", "locl"}, {"isol"}, {"fina"}, {"medi"}, {"init"},
            {"rlig"}, {"calt", "rclt"}, {"liga", "clig"}};
    private static final String[][] STAGES = {{"ccmp", "locl", "rlig", "calt", "rclt", "liga", "clig"}};
    private static final String[] POSITIONING = {"kern", "mark", "mkmk", "curs", "dist", "abvm", "blwm"};
    private static final Set<String> KNOWN = new HashSet<>(List.of(POSITIONING));

    static {
        for (String[] stage : CURSIVE_STAGES) {
            KNOWN.addAll(List.of(stage));
        }
    }

    final GlyphClasses classes;
    final Substitutions substitutions;
    final Positions positions;

    /** Gives a new reader of a table, or null if the font has not got it. */
    interface Source {
        Layout.Reader table(String tag);
    }

    /** A damaged table is left out. */
    Shaping(Source font, int numGlyphs) {
        GlyphClasses gdef;
        try {
            gdef = new GlyphClasses(font.table("GDEF"));
        } catch (FontFormatException e) {
            gdef = new GlyphClasses(null);
        }
        classes = gdef;
        Substitutions gsub;
        try {
            gsub = new Substitutions(font.table("GSUB"), gdef, numGlyphs);
        } catch (FontFormatException e) {
            gsub = new Substitutions(null, gdef, numGlyphs);
        }
        substitutions = gsub;
        Positions gpos;
        try {
            gpos = new Positions(font.table("GPOS"), gdef, numGlyphs);
        } catch (FontFormatException e) {
            gpos = new Positions(null, gdef, numGlyphs);
        }
        positions = gpos;
    }

    /** A glyph of a run of text, in logical order. */
    static final class Glyph {
        int glyph;
        String text; // what it stands for; empty for all but the first glyph of a character
        int start; // the characters of the run it stands for, a part of them or all
        int end;
        int kind; // its class in the GDEF table
        final String form; // the feature for its joining form, or empty
        final boolean split; // after a zero width non-joiner: not to be in a ligature with what is before
        int ligature; // number of the ligature it is, or is a mark on
        int component; // for a mark on a ligature, the component it is on, from 1; for a ligature, 0
        int part; // its place among the glyphs that replaced one glyph; for a ligature, minus its components
        int sequence; // number of that replacement
        long x; // in font units
        long y;
        long advance;
        Glyph on; // the glyph a mark is placed on: x and y are from its origin
        Glyph chain; // the glyph whose height a cursive connection follows, by chainY
        long chainY;
        boolean followed; // whether a chain leads here
        // Where it is drawn, in thousandths of the font size, and what the glyphs it is one of say.
        long placeX;
        long placeY;
        long height;
        boolean heightKnown;
        String said = "";
        // For scripts written in syllables, see Syllables: what its character is, that character, its
        // syllable, its place there, the features it is for, whether a ligature or a multiple
        // substitution made it, and whether it is only there to control the shaping.
        int kindOf;
        int character;
        int syllable;
        int place;
        int mask;
        boolean ligated;
        boolean multiplied;
        boolean hidden;

        Glyph(int glyph, String text, int kind, String form, boolean split, int start, int end) {
            this.glyph = glyph;
            this.text = text;
            this.kind = kind;
            this.form = form;
            this.split = split;
            this.start = start;
            this.end = end;
        }
    }

    /** The GDEF table: classes of glyphs, and sets of marks. */
    static final class GlyphClasses {
        private final Layout.Reader r;
        Layout.ClassDef classes;
        Layout.ClassDef attachment;
        private int sets;
        private final Map<Integer, Layout.Coverage> cache = new HashMap<>();

        GlyphClasses(Layout.Reader r) {
            this.r = r;
            if (r == null || r.u16(0) != 1) {
                return;
            }
            if (r.u16(4) != 0) {
                classes = new Layout.ClassDef(r, r.u16(4));
            }
            if (r.u16(10) != 0) {
                attachment = new Layout.ClassDef(r, r.u16(10));
            }
            if (r.u16(2) >= 2) {
                sets = r.u16(12);
            }
        }

        boolean inSet(int index, int glyph) {
            if (!cache.containsKey(index)) {
                cache.put(index, sets != 0 && index < r.u16(sets + 2)
                        ? new Layout.Coverage(r, sets + r.u32(sets + 4 + 4L * index)) : null);
            }
            Layout.Coverage marks = cache.get(index);
            return marks != null && marks.index(glyph) >= 0;
        }
    }

    /** A lookup; {@code candidates} are, for a glyph, the {offset, coverage index} of the subtables that cover it. */
    private record Lookup(int flag, int markSet, int kind, long[] subtables, Map<Integer, List<long[]>> candidates) {
    }

    /** Whether a number from the font stands for a glyph. */
    private interface Test {
        boolean matches(int value, int glyph);
    }

    private static final Test SAME = (value, glyph) -> value == glyph;

    /** What GSUB and GPOS have in common: features, lookups, and contextual lookups. */
    abstract static class Table {
        final Layout.Reader r;
        final GlyphClasses gdef;
        final int numGlyphs;
        private final int extension; // the lookup types that are these
        private final int context;
        private final int chained;
        private final Map<Long, Layout.Coverage> coverages = new HashMap<>();
        private final Map<Long, Layout.ClassDef> classDefs = new HashMap<>();
        boolean damaged; // it is not used any more
        private final Map<Integer, Lookup> lookups = new HashMap<>();
        private final Map<String, Map<String, List<Integer>>> features = new HashMap<>();
        // The run being shaped
        List<Glyph> run;
        private long work;
        private String form = "";
        int bit; // only glyphs with it in their mask
        boolean inside; // only within a syllable
        private final Set<String> old = new HashSet<>(); // newer script tags the font has only the older one of
        int numbers;

        Table(Layout.Reader r, GlyphClasses gdef, int numGlyphs, int extension, int context, int chained) {
            this.r = r != null && r.u16(0) == 1 ? r : null;
            this.gdef = gdef;
            this.numGlyphs = numGlyphs;
            this.extension = extension;
            this.context = context;
            this.chained = chained;
        }

        // -- reading ----------------------------------------------------------------

        final Layout.Coverage coverage(long at) {
            Layout.Coverage found = coverages.get(at);
            if (found == null) {
                found = new Layout.Coverage(r, at);
                coverages.put(at, found);
            }
            return found;
        }

        final Layout.ClassDef classDef(long at) {
            Layout.ClassDef found = classDefs.get(at);
            if (found == null) {
                found = new Layout.ClassDef(r, at);
                classDefs.put(at, found);
            }
            return found;
        }

        /** The lookups of each feature for a script (its default language). */
        final Map<String, List<Integer>> features(String script) {
            Map<String, List<Integer>> found = features.get(script);
            if (found == null) {
                found = readFeatures(script);
                features.put(script, found);
            }
            return found;
        }

        private Map<String, List<Integer>> readFeatures(String script) {
            Map<String, List<Integer>> out = new HashMap<>();
            if (r == null) {
                return out;
            }
            int scriptList = r.u16(4);
            int featureList = r.u16(6);
            Map<String, Long> scripts = new HashMap<>();
            int count = r.u16(scriptList);
            for (int i = 0; i < count; i++) {
                scripts.putIfAbsent(r.tag(scriptList + 2 + 6L * i), (long) scriptList + r.u16(scriptList + 6 + 6L * i));
            }
            Long table = null;
            String newer = Syllables.newTag(script);
            if (!newer.equals(script) && !scripts.containsKey(newer) && scripts.containsKey(script)) {
                old.add(newer);
            }
            for (String tag : List.of(newer, script, "DFLT", "dflt", "latn")) {
                table = scripts.get(tag);
                if (table != null) {
                    break;
                }
            }
            if (table == null || r.u16(table) == 0) {
                return out;
            }
            long at = table + r.u16(table);
            List<Integer> indexes = new ArrayList<>();
            int indexCount = r.take(r.u16(at + 4));
            for (int k = 0; k < indexCount; k++) {
                indexes.add(r.u16(at + 6 + 2L * k));
            }
            int required = r.u16(at + 2);
            if (required != 0xFFFF) {
                indexes.add(required);
            }
            int featureCount = r.u16(featureList);
            Set<Integer> seen = new HashSet<>();
            for (int f : indexes) {
                if (f >= featureCount || !seen.add(f)) {
                    continue;
                }
                long feature = (long) featureList + r.u16(featureList + 6 + 6L * f);
                List<Integer> found = new ArrayList<>();
                int lookupCount = r.take(r.u16(feature + 2));
                for (int k = 0; k < lookupCount; k++) {
                    found.add(r.u16(feature + 4 + 2L * k));
                }
                String tag = r.tag(featureList + 2 + 6L * f);
                if (f == required && !KNOWN.contains(tag)) {
                    tag = extension == 7 ? "ccmp" : "dist"; // always applied
                }
                out.computeIfAbsent(tag, t -> new ArrayList<>()).addAll(found);
            }
            return out;
        }

        /** Whether the font follows the older specification of the script with (newer) tag {@code tag}. */
        final boolean hasOldTag(String tag) {
            return old.contains(tag);
        }

        final Lookup lookup(int index) {
            Lookup found = lookups.get(index);
            if (found != null) {
                return found;
            }
            int list = r.u16(8);
            if (index >= r.u16(list)) {
                return null;
            }
            long at = (long) list + r.u16(list + 2 + 2L * index);
            int kind = r.u16(at);
            int flag = r.u16(at + 2);
            int count = r.take(r.u16(at + 4));
            long[] subtables = new long[count];
            for (int k = 0; k < count; k++) {
                subtables[k] = at + r.u16(at + 6 + 2L * k);
            }
            int markSet = (flag & 0x10) != 0 ? r.u16(at + 6 + 2L * count) : 0;
            if (kind == extension) {
                for (int k = 0; k < count; k++) {
                    long sub = subtables[k];
                    int actual = r.u16(sub + 2);
                    if (r.u16(sub) != 1 || actual == extension || k > 0 && actual != kind) {
                        throw new FontFormatException("a layout table's extension subtables do not agree");
                    }
                    kind = actual;
                    subtables[k] = sub + r.u32(sub + 4);
                }
            }
            found = new Lookup(flag, markSet, kind, subtables, new HashMap<>());
            lookups.put(index, found);
            return found;
        }

        /** The subtables of a lookup that cover {@code glyph}. */
        private List<long[]> candidates(Lookup lookup, int glyph) {
            List<long[]> found = lookup.candidates().get(glyph);
            if (found == null) {
                found = new ArrayList<>();
                step(lookup.subtables().length);
                for (long at : lookup.subtables()) {
                    long offset = at + 2;
                    if ((lookup.kind() == context || lookup.kind() == chained) && r.u16(at) == 3) {
                        offset = lookup.kind() == context ? at + 6 : at + 4 + 2L * r.u16(at + 2) + 2;
                    }
                    int index = coverage(at + r.u16(offset)).index(glyph);
                    if (index >= 0) {
                        found.add(new long[] {at, index});
                    }
                }
                lookup.candidates().put(glyph, found);
            }
            return found;
        }

        // -- applying lookups ----------------------------------------------------------

        final void begin(List<Glyph> glyphs) {
            run = glyphs;
            work = 65536 + 4096L * glyphs.size();
            form = "";
        }

        final void step() {
            step(1);
        }

        final void step(int count) {
            work -= count;
            if (work < 0) {
                throw new FontFormatException("the font's layout tables take too much work");
            }
        }

        /** Applies lookups, in order, over the run; each to the glyphs with its form, if it has one. */
        final void applyLookups(TreeMap<Integer, String> chosen) {
            for (Map.Entry<Integer, String> entry : chosen.entrySet()) {
                Lookup lookup = lookup(entry.getKey());
                if (lookup == null) {
                    continue;
                }
                form = entry.getValue();
                if (lookup.kind() == 8 && extension == 7) { // reverse chaining: from the end
                    for (int i = run.size() - 1; i >= 0; i--) {
                        step();
                        if (takes(i) && !skips(lookup, i)) {
                            apply(lookup, i, 0);
                        }
                    }
                    continue;
                }
                int i = 0;
                while (i < run.size()) {
                    step();
                    int after = takes(i) && !skips(lookup, i) ? apply(lookup, i, 0) : -1;
                    i = after >= 0 ? after : i + 1;
                }
            }
        }

        private boolean takes(int i) {
            Glyph g = run.get(i);
            return (form.isEmpty() || g.form.equals(form)) && (bit == 0 || (g.mask & bit) != 0);
        }

        /** Whether the lookup's flags say to pass over glyph {@code i}. */
        final boolean skips(Lookup lookup, int i) {
            return skips(lookup.flag(), lookup.markSet(), i);
        }

        final boolean skips(int flag, int markSet, int i) {
            if ((flag & 0xFF1E) == 0) {
                return false;
            }
            Glyph g = run.get(i);
            if (g.kind == BASE) {
                return (flag & 2) != 0;
            }
            if (g.kind == LIGATURE) {
                return (flag & 4) != 0;
            }
            if (g.kind != MARK) {
                return false;
            }
            if ((flag & 8) != 0) {
                return true;
            }
            if ((flag & 0x10) != 0) {
                return !gdef.inSet(markSet, g.glyph);
            }
            if ((flag & 0xFF00) != 0) {
                return gdef.attachment == null || gdef.attachment.of(g.glyph) != flag >> 8;
            }
            return false;
        }

        /** The glyph after {@code i}, or before it with {@code by} -1, that the lookup does not pass over; or -1. */
        final int next(Lookup lookup, int i, int by) {
            int syllable = run.get(i).syllable;
            for (i += by; i >= 0 && i < run.size(); i += by) {
                step();
                if (inside && run.get(i).syllable != syllable) {
                    return -1;
                }
                if (!skips(lookup, i)) {
                    return i;
                }
            }
            return -1;
        }

        /** Applies a lookup at glyph {@code i}: where to go on, or -1 if it does not apply. */
        final int apply(Lookup lookup, int i, int depth) {
            for (long[] candidate : candidates(lookup, run.get(i).glyph)) {
                step();
                int after;
                if (lookup.kind() == context) {
                    after = context(lookup, candidate[0], (int) candidate[1], i, depth);
                } else if (lookup.kind() == chained) {
                    after = chained(lookup, candidate[0], (int) candidate[1], i, depth);
                } else {
                    after = subtable(lookup, candidate[0], (int) candidate[1], i);
                }
                if (after >= 0) {
                    return after;
                }
            }
            return -1;
        }

        abstract int subtable(Lookup lookup, long at, int index, int i);

        /** The places of an input sequence: glyph {@code i} and {@code count} - 1 others, described from {@code at}. */
        final List<Integer> input(Lookup lookup, int i, long at, int count, Test test) {
            List<Integer> places = new ArrayList<>();
            places.add(i);
            Glyph first = run.get(i);
            for (int k = 0; k < count - 1; k++) {
                i = next(lookup, i, 1);
                if (i < 0 || !takes(i) || !test.matches(r.u16(at + 2L * k), run.get(i).glyph)) {
                    return null;
                }
                Glyph g = run.get(i);
                if (first.ligature != 0 && first.component != 0) {
                    // Marks on different parts of a ligature have nothing in common.
                    if (g.ligature != first.ligature || g.component != first.component) {
                        return null;
                    }
                } else if (g.ligature != 0 && g.component != 0 && g.ligature != first.ligature) {
                    return null;
                }
                places.add(i);
            }
            return places;
        }

        final boolean around(Lookup lookup, int i, long at, int count, Test test, int by) {
            for (int k = 0; k < count; k++) {
                do {
                    i = next(lookup, i, by);
                    if (i < 0) {
                        return false;
                    }
                    if (test.matches(r.u16(at + 2L * k), run.get(i).glyph)) {
                        break;
                    }
                    if (!run.get(i).hidden) {
                        return false;
                    }
                } while (true);
            }
            return true;
        }

        /** The offset of the rules for a glyph or class, or -1. */
        private long rules(long at, long sets, int index) {
            if (index >= r.u16(sets)) {
                return -1;
            }
            int offset = r.u16(sets + 2 + 2L * index);
            return offset == 0 ? -1 : at + offset;
        }

        private int context(Lookup lookup, long at, int index, int i, int depth) {
            int format = r.u16(at);
            if (format == 3) {
                int count = r.u16(at + 2);
                int records = r.u16(at + 4);
                List<Integer> places = input(lookup, i, at + 8, count, (v, g) -> coverage(at + v).index(g) >= 0);
                return places == null || count == 0 ? -1 : nested(places, at + 6 + 2L * count, records, depth);
            }
            long sets;
            Test test;
            if (format == 1) {
                sets = at + 4;
                test = SAME;
            } else if (format == 2) {
                Layout.ClassDef classes = classDef(at + r.u16(at + 4));
                index = classes.of(run.get(i).glyph);
                sets = at + 6;
                test = (v, g) -> classes.of(g) == v;
            } else {
                throw new FontFormatException("unknown context format " + format);
            }
            long rules = rules(at, sets, index);
            if (rules < 0) {
                return -1;
            }
            int ruleCount = r.u16(rules);
            for (int k = 0; k < ruleCount; k++) {
                step();
                long rule = rules + r.u16(rules + 2 + 2L * k);
                int count = r.u16(rule);
                int records = r.u16(rule + 2);
                if (count == 0) {
                    continue;
                }
                List<Integer> places = input(lookup, i, rule + 4, count, test);
                if (places != null) {
                    return nested(places, rule + 2 + 2L * count, records, depth);
                }
            }
            return -1;
        }

        private int chained(Lookup lookup, long at, int index, int i, int depth) {
            int format = r.u16(at);
            if (format == 3) {
                Test test = (v, g) -> coverage(at + v).index(g) >= 0;
                return chainRule(lookup, at + 2, i, depth, test, test, test, 1);
            }
            long sets;
            Test before = SAME;
            Test inside = SAME;
            Test behind = SAME;
            if (format == 1) {
                sets = at + 4;
            } else if (format == 2) {
                Layout.ClassDef first = classDef(at + r.u16(at + 4));
                Layout.ClassDef second = classDef(at + r.u16(at + 6));
                Layout.ClassDef third = classDef(at + r.u16(at + 8));
                index = second.of(run.get(i).glyph);
                sets = at + 10;
                before = (v, g) -> first.of(g) == v;
                inside = (v, g) -> second.of(g) == v;
                behind = (v, g) -> third.of(g) == v;
            } else {
                throw new FontFormatException("unknown chained context format " + format);
            }
            long rules = rules(at, sets, index);
            if (rules < 0) {
                return -1;
            }
            int ruleCount = r.u16(rules);
            for (int k = 0; k < ruleCount; k++) {
                step();
                int after = chainRule(lookup, rules + r.u16(rules + 2 + 2L * k), i, depth, before, inside, behind, 0);
                if (after >= 0) {
                    return after;
                }
            }
            return -1;
        }

        /**
         * A rule: glyphs before, the input (its first glyph too if {@code first} is 1), glyphs after,
         * and what to do.
         */
        private int chainRule(Lookup lookup, long at, int i, int depth, Test beforeTest, Test insideTest,
                Test behindTest, int first) {
            int before = r.u16(at);
            long inside = at + 2 + 2L * before;
            int count = r.u16(inside);
            if (count == 0) {
                return -1;
            }
            long behind = inside + 2 + 2L * (count - 1 + first);
            int after = r.u16(behind);
            List<Integer> places = input(lookup, i, inside + 2 + 2L * first, count, insideTest);
            if (places == null || !around(lookup, i, at + 2, before, beforeTest, -1)
                    || !around(lookup, places.get(places.size() - 1), behind + 2, after, behindTest, 1)) {
                return -1;
            }
            long actions = behind + 2 + 2L * after;
            return nested(places, actions + 2, r.u16(actions), depth);
        }

        /** Applies the lookups of a contextual rule at places of its input. */
        private int nested(List<Integer> places, long at, int records, int depth) {
            int end = places.get(places.size() - 1) + 1;
            if (depth >= MAX_NESTING) {
                return end;
            }
            for (int k = 0; k < records; k++) {
                step();
                int which = r.u16(at + 4L * k);
                int index = r.u16(at + 4L * k + 2);
                if (which >= places.size() || places.get(which) >= run.size()) {
                    continue;
                }
                Lookup lookup = lookup(index);
                if (lookup == null) {
                    continue;
                }
                int place = places.get(which);
                int length = run.size();
                apply(lookup, place, depth + 1);
                int change = run.size() - length;
                if (change == 0) {
                    continue;
                }
                end = Math.max(end + change, place);
                List<Integer> moved = new ArrayList<>(places.subList(0, which + 1));
                for (int n = 1; n <= change; n++) { // new glyphs come after the one they replace part of
                    moved.add(place + n);
                }
                for (int n = which + 1 + Math.max(-change, 0); n < places.size(); n++) {
                    moved.add(places.get(n) + change);
                }
                places = moved;
            }
            return end;
        }
    }

    /** The GSUB table. */
    static final class Substitutions extends Table {
        private int longest;
        private Map<String, List<Integer>> now = Map.of(); // the features of the script being shaped
        private final Map<String, Boolean> made = new HashMap<>();

        Substitutions(Layout.Reader r, GlyphClasses gdef, int numGlyphs) {
            super(r, gdef, numGlyphs, 7, 5, 6);
        }

        /** Replaces glyphs of a run. */
        void apply(List<Glyph> glyphs, String script, boolean cursive, boolean ligatures) {
            Map<String, List<Integer>> features = features(script);
            begin(glyphs);
            longest = 1024 + 32 * glyphs.size();
            for (String[] stage : cursive ? CURSIVE_STAGES : STAGES) {
                TreeMap<Integer, String> chosen = new TreeMap<>();
                for (String tag : stage) {
                    if (ligatures || !tag.equals("liga") && !tag.equals("clig")) {
                        for (int index : features.getOrDefault(tag, List.of())) {
                            chosen.put(index, FORMS.contains(tag) ? tag : "");
                        }
                    }
                }
                applyLookups(chosen);
            }
        }

        // For scripts written in syllables

        void use(String script) {
            now = features(script);
        }

        void start(List<Glyph> glyphs) {
            begin(glyphs);
            longest = 1024 + 32 * glyphs.size();
        }

        /** The glyphs a lookup is for: those with a bit in their mask (0: all), and whether it stays in a syllable. */
        private record Scope(int bit, boolean within) {
        }

        /**
         * Applies features, each to the glyphs with a bit in their mask (0: to all), together: in the
         * order of their lookups. {@code within} a syllable, but for those that are {@code free}.
         */
        void stage(List<Syllables.Feature> features, boolean within, List<Syllables.Feature> free) {
            TreeMap<Integer, Scope> chosen = new TreeMap<>();
            for (int k = 0; k < 2; k++) {
                for (Syllables.Feature feature : k == 0 ? features : free) {
                    for (int index : now.getOrDefault(feature.tag(), List.of())) {
                        chosen.merge(index, new Scope(feature.bit(), k == 0 && within),
                                (a, b) -> new Scope(a.bit() != 0 && b.bit() != 0 ? a.bit() | b.bit() : 0,
                                        a.within() && b.within()));
                    }
                }
            }
            for (Map.Entry<Integer, Scope> entry : chosen.entrySet()) {
                bit = entry.getValue().bit();
                inside = entry.getValue().within();
                applyLookups(new TreeMap<>(Map.of(entry.getKey(), "")));
            }
            bit = 0;
            inside = false;
        }

        /** The glyphs, without those that only controlled the shaping. */
        List<Glyph> end() {
            List<Glyph> out = new ArrayList<>();
            for (Glyph g : run) {
                if (!g.hidden) {
                    out.add(g);
                } else if (!out.isEmpty()) {
                    Glyph last = out.get(out.size() - 1);
                    last.end = Math.max(last.end, g.end);
                }
            }
            return out;
        }

        /** Whether a feature replaces these glyphs, with nothing around them. */
        boolean makes(String tag, int... glyphs) {
            List<Integer> lookups = now.get(tag);
            if (lookups == null || lookups.isEmpty()) {
                return false;
            }
            String key = tag + java.util.Arrays.toString(glyphs);
            Boolean found = made.get(key);
            if (found == null) {
                List<Glyph> kept = run;
                found = false;
                for (int index : lookups) {
                    Lookup lookup = lookup(index);
                    run = new ArrayList<>();
                    for (int glyph : glyphs) {
                        Glyph g = new Glyph(glyph, "", BASE, "", false, 0, 0);
                        set(g, glyph);
                        run.add(g);
                    }
                    if (lookup != null && !skips(lookup, 0) && apply(lookup, 0, 0) == run.size()) {
                        found = true;
                        break;
                    }
                }
                run = kept;
                made.put(key, found);
            }
            return found;
        }

        /** Notes the class of a glyph as the character map gives it. */
        void classify(Glyph g, int c) {
            g.kind = gdef.classes != null ? gdef.classes.of(g.glyph)
                    : UnicodeText.combiningClass(c) != 0 || UnicodeText.bidiClass(c) == UnicodeText.NSM ? MARK : BASE;
        }

        private void set(Glyph g, int glyph) {
            g.glyph = glyph;
            if (gdef.classes != null) {
                g.kind = gdef.classes.of(glyph);
            }
        }

        @Override
        int subtable(Lookup lookup, long at, int index, int i) {
            Glyph g = run.get(i);
            int kind = lookup.kind();
            int format = r.u16(at);
            if (kind == 1) {
                int replacement;
                if (format == 1) {
                    replacement = (g.glyph + r.u16(at + 4)) & 0xFFFF;
                } else if (format == 2 && index < r.u16(at + 4)) {
                    replacement = r.u16(at + 6 + 2L * index);
                } else {
                    return -1;
                }
                if (replacement >= numGlyphs) {
                    return -1;
                }
                set(g, replacement);
                return i + 1;
            }
            if (kind == 2 || kind == 3) {
                if (format != 1 || index >= r.u16(at + 4)) {
                    return -1;
                }
                long sequence = at + r.u16(at + 6 + 2L * index);
                int count = r.u16(sequence);
                if (kind == 3) {
                    if (count == 0) {
                        return -1;
                    }
                    count = 1; // the first alternate
                }
                if (run.size() + count > longest) { // before they are read: subtables can share a long sequence
                    return -1;
                }
                step(count);
                int[] glyphs = new int[count];
                for (int k = 0; k < count; k++) {
                    glyphs[k] = r.u16(sequence + 2 + 2L * k);
                }
                return multiple(i, glyphs);
            }
            if (kind == 4) {
                return format == 1 ? ligature(lookup, at, index, i) : -1;
            }
            if (kind == 8) {
                return format == 1 ? reverse(lookup, at, index, i) : -1;
            }
            return -1;
        }

        private int multiple(int i, int[] glyphs) {
            Glyph g = run.get(i);
            for (int glyph : glyphs) {
                if (glyph >= numGlyphs) {
                    return -1;
                }
            }
            if (glyphs.length == 0) {
                if (i + 1 < run.size()) {
                    Glyph after = run.get(i + 1);
                    after.text = g.text + after.text;
                    after.start = Math.min(g.start, after.start);
                } else if (i > 0) {
                    Glyph before = run.get(i - 1);
                    before.text += g.text;
                    before.end = Math.max(g.end, before.end);
                }
                run.remove(i);
                return i;
            }
            set(g, glyphs[0]);
            if (glyphs.length > 1) {
                numbers++;
                List<Glyph> more = new ArrayList<>();
                for (int k = 1; k < glyphs.length; k++) {
                    Glyph part = new Glyph(glyphs[k], "", g.kind, g.form, false, g.start, g.end);
                    set(part, glyphs[k]);
                    part.ligature = g.ligature;
                    part.component = g.component;
                    part.part = k;
                    part.sequence = numbers;
                    part.kindOf = g.kindOf;
                    part.character = g.character;
                    part.syllable = g.syllable;
                    part.place = g.place;
                    part.mask = g.mask;
                    part.ligated = g.ligated;
                    part.multiplied = true;
                    part.hidden = g.hidden;
                    more.add(part);
                }
                g.part = 0;
                g.sequence = numbers;
                g.multiplied = true;
                run.addAll(i + 1, more);
            }
            return i + glyphs.length;
        }

        private int ligature(Lookup lookup, long at, int index, int i) {
            if (index >= r.u16(at + 4)) {
                return -1;
            }
            long ligatures = at + r.u16(at + 6 + 2L * index);
            int ligatureCount = r.u16(ligatures);
            for (int k = 0; k < ligatureCount; k++) {
                step();
                long ligature = ligatures + r.u16(ligatures + 2 + 2L * k);
                int glyph = r.u16(ligature);
                int count = r.u16(ligature + 2);
                if (glyph >= numGlyphs || count == 0) {
                    continue;
                }
                List<Integer> places = input(lookup, i, ligature + 4, count, SAME);
                if (places == null) {
                    continue;
                }
                int last = places.get(places.size() - 1);
                boolean split = false;
                for (int p = i + 1; p <= last; p++) {
                    split |= run.get(p).split;
                }
                if (split) {
                    continue;
                }
                join(places, glyph);
                return i + 1 + (last - i) - (count - 1);
            }
            return -1;
        }

        /** Makes the glyphs at {@code places} one; the marks between and after them note the part they are on. */
        private void join(List<Integer> places, int glyph) {
            Glyph first = run.get(places.get(0));
            if (places.size() > 1) {
                boolean marks = true;
                StringBuilder text = new StringBuilder();
                int start = first.start;
                int end = first.end;
                for (int p : places) {
                    Glyph g = run.get(p);
                    marks &= g.kind == MARK;
                    text.append(g.text);
                    start = Math.min(start, g.start);
                    end = Math.max(end, g.end);
                }
                int number = first.ligature;
                int component = first.component;
                if (!marks) { // marks that make one mark stay on what the first was on
                    number = ++numbers;
                    component = 0;
                    int parts = 0; // components so far
                    for (int k = 0; k < places.size(); k++) {
                        parts += note(places, k, number, parts);
                    }
                    first.part = -parts; // a ligature of this many components
                }
                first.text = text.toString();
                first.start = start;
                first.end = end;
                for (int k = places.size() - 1; k > 0; k--) {
                    run.remove((int) places.get(k));
                }
                first.ligature = number;
                first.component = component;
                first.ligated = true;
                first.multiplied = false;
                first.hidden = false;
                if (gdef.classes == null && !marks) {
                    first.kind = LIGATURE;
                }
            }
            set(first, glyph);
        }

        /**
         * Notes for the marks after glyph {@code k} of a new ligature, up to the next, the component
         * they are on; returns how many components the glyph has itself.
         */
        private int note(List<Integer> places, int k, int number, int parts) {
            Glyph g = run.get(places.get(k));
            int old = g.ligature;
            int size = g.part < 0 ? -g.part : 1;
            boolean last = k + 1 == places.size();
            int end = last ? run.size() : places.get(k + 1);
            for (int q = places.get(k) + 1; q < end; q++) {
                Glyph mark = run.get(q);
                boolean same = old != 0 && mark.ligature == old;
                if (mark.kind != MARK || last && !same) {
                    if (last) {
                        break;
                    }
                    continue;
                }
                int on = same && mark.component != 0 ? mark.component : size;
                mark.ligature = number;
                mark.component = parts + Math.min(on, size);
            }
            return size;
        }

        private int reverse(Lookup lookup, long at, int index, int i) {
            Test test = (v, g) -> coverage(at + v).index(g) >= 0;
            int before = r.u16(at + 4);
            long behind = at + 6 + 2L * before;
            int after = r.u16(behind);
            long glyphs = behind + 2 + 2L * after;
            if (index >= r.u16(glyphs) || !around(lookup, i, at + 6, before, test, -1)
                    || !around(lookup, i, behind + 2, after, test, 1)) {
                return -1;
            }
            int glyph = r.u16(glyphs + 2 + 2L * index);
            if (glyph >= numGlyphs) {
                return -1;
            }
            set(run.get(i), glyph);
            return i + 1;
        }
    }

    /** The GPOS table. */
    static final class Positions extends Table {
        private boolean rtl;

        Positions(Layout.Reader r, GlyphClasses gdef, int numGlyphs) {
            super(r, gdef, numGlyphs, 9, 7, 8);
        }

        void apply(List<Glyph> glyphs, String script, boolean rightToLeft, boolean kerning) {
            Map<String, List<Integer>> features = features(script);
            begin(glyphs);
            rtl = rightToLeft;
            TreeMap<Integer, String> chosen = new TreeMap<>();
            for (String tag : POSITIONING) {
                if (kerning || !tag.equals("kern")) {
                    for (int index : features.getOrDefault(tag, List.of())) {
                        chosen.put(index, "");
                    }
                }
            }
            applyLookups(chosen);
        }

        private static int bits(int value) {
            return Integer.bitCount(value & 0xFF);
        }

        /** Moves a glyph by a value record. */
        private void value(Glyph g, long at, int format) {
            if ((format & 1) != 0) {
                g.x += r.i16(at);
                at += 2;
            }
            if ((format & 2) != 0) {
                g.y += r.i16(at);
                at += 2;
            }
            if ((format & 4) != 0) {
                g.advance += r.i16(at);
            }
        }

        private int[] anchor(long at) {
            int format = r.u16(at);
            if (format < 1 || format > 3) {
                throw new FontFormatException("unknown anchor format");
            }
            return new int[] {r.i16(at + 2), r.i16(at + 4)};
        }

        @Override
        int subtable(Lookup lookup, long at, int index, int i) {
            int kind = lookup.kind();
            int format = r.u16(at);
            if (kind == 1) {
                int values = r.u16(at + 4);
                if (format == 1) {
                    value(run.get(i), at + 6, values);
                } else if (format == 2 && index < r.u16(at + 6)) {
                    value(run.get(i), at + 8 + index * 2L * bits(values), values);
                } else {
                    return -1;
                }
                return i + 1;
            }
            if (kind == 2) {
                return pair(lookup, at, index, i, format);
            }
            if (format != 1) {
                return -1;
            }
            return switch (kind) {
                case 3 -> cursive(lookup, at, index, i);
                case 4 -> markToBase(at, index, i);
                case 5 -> markToLigature(at, index, i);
                case 6 -> markToMark(lookup, at, index, i);
                default -> -1;
            };
        }

        private int pair(Lookup lookup, long at, int index, int i, int format) {
            int j = next(lookup, i, 1);
            if (j < 0) {
                return -1;
            }
            int first = r.u16(at + 4);
            int second = r.u16(at + 6);
            int size1 = 2 * bits(first);
            int size2 = 2 * bits(second);
            int glyph = run.get(j).glyph;
            long values = -1;
            if (format == 1) {
                if (index >= r.u16(at + 8)) {
                    return -1;
                }
                long pairs = at + r.u16(at + 10 + 2L * index);
                long size = 2 + size1 + size2;
                int low = 0;
                int high = r.u16(pairs) - 1;
                while (low <= high) {
                    int middle = (low + high) / 2;
                    long record = pairs + 2 + size * middle;
                    int found = r.u16(record);
                    if (found < glyph) {
                        low = middle + 1;
                    } else if (found > glyph) {
                        high = middle - 1;
                    } else {
                        values = record + 2;
                        break;
                    }
                }
                if (values < 0) {
                    return -1;
                }
            } else if (format == 2) {
                int class1 = classDef(at + r.u16(at + 8)).of(run.get(i).glyph);
                int class2 = classDef(at + r.u16(at + 10)).of(glyph);
                int count1 = r.u16(at + 12);
                int count2 = r.u16(at + 14);
                if (class1 >= count1 || class2 >= count2) {
                    return -1;
                }
                values = at + 16 + (size1 + size2) * ((long) class1 * count2 + class2);
            } else {
                return -1;
            }
            value(run.get(i), values, first);
            value(run.get(j), values + size1, second);
            return second != 0 ? j + 1 : j;
        }

        /** Connects the exit of the glyph before to the entry of glyph {@code i}. */
        private int cursive(Lookup lookup, long at, int index, int i) {
            if (index >= r.u16(at + 4) || r.u16(at + 6 + 4L * index) == 0) {
                return -1;
            }
            int j = next(lookup, i, -1);
            if (j < 0) {
                return -1;
            }
            int before = coverage(at + r.u16(at + 2)).index(run.get(j).glyph);
            if (before < 0 || before >= r.u16(at + 4) || r.u16(at + 8 + 4L * before) == 0) {
                return -1;
            }
            int[] exit = anchor(at + r.u16(at + 8 + 4L * before));
            int[] entry = anchor(at + r.u16(at + 6 + 4L * index));
            Glyph first = run.get(j);
            Glyph second = run.get(i);
            if (rtl) {
                long move = exit[0] + first.x;
                first.advance -= move;
                first.x -= move;
                second.advance = entry[0] + second.x;
            } else {
                first.advance = exit[0] + first.x;
                long move = entry[0] + second.x;
                second.advance -= move;
                second.x -= move;
            }
            // Which of the two keeps its height depends on the lookup's flag.
            if ((lookup.flag() & 1) != 0) {
                hang(first, second, entry[1] - exit[1]);
            } else {
                hang(second, first, exit[1] - entry[1]);
            }
            return i + 1;
        }

        /** Makes {@code child} follow the height of {@code parent}; what it followed before now follows it. */
        private void hang(Glyph child, Glyph parent, long rise) {
            Glyph ahead = child.followed ? parent.chain : null;
            while (ahead != null && ahead != child) {
                step();
                ahead = ahead.chain;
            }
            if (ahead == child && parent.chain != child) {
                return; // it would follow itself
            }
            Glyph node = child;
            Glyph newParent = parent;
            long newRise = rise;
            while (true) {
                step();
                Glyph oldParent = node.chain;
                long oldRise = node.chainY;
                node.chain = newParent;
                node.chainY = newRise;
                newParent.followed = true;
                if (oldParent == null || oldParent == parent) {
                    break;
                }
                newParent = node;
                node = oldParent;
                newRise = -oldRise;
            }
            if (parent.chain == child) {
                parent.chain = null;
                parent.chainY = 0;
            }
        }

        /**
         * Puts mark {@code i} on glyph {@code j}: anchor {@code row} of the anchors at
         * {@code baseAnchors}, in the mark's class.
         */
        private int attach(int i, int j, long marks, int markIndex, long baseAnchors, int row, int columns) {
            if (markIndex >= r.u16(marks) || row >= r.u16(baseAnchors) && columns != 0) {
                return -1;
            }
            long record = marks + 2 + 4L * markIndex;
            int markClass = r.u16(record);
            if (markClass >= columns) {
                return -1;
            }
            int offset = r.u16(baseAnchors + 2 + 2 * ((long) row * columns + markClass));
            if (offset == 0) {
                return -1;
            }
            int[] mark = anchor(marks + r.u16(record + 2));
            int[] base = anchor(baseAnchors + offset);
            Glyph g = run.get(i);
            g.x = base[0] - mark[0];
            g.y = base[1] - mark[1];
            g.on = run.get(j);
            return i + 1;
        }

        /** The glyph before {@code i} that is not a mark. */
        private int letterBefore(int i) {
            i--;
            while (i >= 0 && run.get(i).kind == MARK) {
                step();
                i--;
            }
            return i;
        }

        private int markToBase(long at, int index, int i) {
            int j = letterBefore(i);
            // Of the glyphs that replaced one glyph, marks go on the first, unless a mark is among them.
            while (j > 0 && run.get(j).part > 0 && run.get(j - 1).sequence == run.get(j).sequence
                    && run.get(j - 1).part == run.get(j).part - 1 && run.get(j - 1).kind != MARK) {
                step();
                if (coverage(at + r.u16(at + 4)).index(run.get(j).glyph) >= 0) {
                    break; // but the font may place them on another
                }
                j--;
            }
            if (j < 0) {
                return -1;
            }
            int base = coverage(at + r.u16(at + 4)).index(run.get(j).glyph);
            if (base < 0) {
                return -1;
            }
            return attach(i, j, at + r.u16(at + 8), index, at + r.u16(at + 10), base, r.u16(at + 6));
        }

        private int markToLigature(long at, int index, int i) {
            int j = letterBefore(i);
            if (j < 0) {
                return -1;
            }
            int found = coverage(at + r.u16(at + 4)).index(run.get(j).glyph);
            long ligatures = at + r.u16(at + 10);
            if (found < 0 || found >= r.u16(ligatures)) {
                return -1;
            }
            long ligature = ligatures + r.u16(ligatures + 2 + 2L * found);
            int count = r.u16(ligature);
            if (count == 0) {
                return -1;
            }
            Glyph mark = run.get(i);
            int component = mark.ligature != 0 && mark.ligature == run.get(j).ligature && mark.component != 0
                    ? Math.min(count, mark.component) : count;
            return attach(i, j, at + r.u16(at + 8), index, ligature, component - 1, r.u16(at + 6));
        }

        private int markToMark(Lookup lookup, long at, int index, int i) {
            int j = i - 1;
            while (j >= 0 && skips(lookup.flag() & ~0xE, lookup.markSet(), j)) {
                step();
                j--;
            }
            if (j < 0 || run.get(j).kind != MARK) {
                return -1;
            }
            Glyph a = run.get(i);
            Glyph b = run.get(j);
            boolean together = a.ligature == b.ligature
                    ? a.ligature == 0 || a.component == b.component
                    : a.ligature > 0 && a.component == 0 || b.ligature > 0 && b.component == 0; // of marks itself
            if (!together) {
                return -1;
            }
            int found = coverage(at + r.u16(at + 4)).index(b.glyph);
            if (found < 0) {
                return -1;
            }
            return attach(i, j, at + r.u16(at + 8), index, at + r.u16(at + 10), found, r.u16(at + 6));
        }
    }
}
