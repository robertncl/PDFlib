package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Ligatures and kerning from a font's OpenType layout tables, read as the OpenType specification
 * describes them (GSUB, GPOS and the common table formats), and the legacy {@code kern} table.
 * Only what simple shaping needs:
 *
 * <ul>
 *   <li>GSUB {@code liga}: single substitution (lookup type 1) and ligature substitution (type 4),
 *       also through extension lookups (type 7);
 *   <li>GPOS {@code kern}: pair adjustment (type 2, both formats), also through extension lookups
 *       (type 9): the first glyph's advance adjustment;
 *   <li>{@code kern} table format 0 subtables, horizontal and not cross-stream, used when the GPOS
 *       has no {@code kern} feature.
 * </ul>
 *
 * <p>Lookups come from the default language system of every script, in lookup list order. Lookup
 * flags are not applied. Every read is bounds-checked, coverage and class ranges must be sorted,
 * and an extension cannot lead to another extension, so a hostile table throws
 * {@link FontFormatException} (the font then draws without shaping) rather than looping or reading
 * out of bounds.
 */
final class Layout {

    private Layout() {
    }

    /** Bounds-checked reads from one font table. */
    interface Reader {
        int u16(long offset);

        int i16(long offset);

        long u32(long offset);

        String tag(long offset);

        /** Throws if {@code size} bytes at {@code offset} are not all in the table. */
        void require(long offset, long size);

        /**
         * {@code count}, noted as entries that are about to be read and kept. The offsets of a layout
         * table can lead to the same entries again and again, so a small damaged font could ask for
         * any number: throws past {@link #MAX_ENTRIES} for one reader.
         */
        int take(int count);

        int MAX_ENTRIES = 500_000;
    }

    /** A glyph and the text it stands for. */
    record Shaped(int glyph, String text) {
    }

    /** A Coverage table: glyph to coverage index, or -1. */
    static final class Coverage {
        private final int format;
        private final Map<Integer, Integer> index = new HashMap<>();
        private int[][] ranges;

        Coverage(Reader r, long at) {
            format = r.u16(at);
            int count = r.take(r.u16(at + 2));
            if (format == 1) {
                int previous = -1;
                for (int i = 0; i < count; i++) {
                    int glyph = r.u16(at + 4 + 2L * i);
                    if (glyph <= previous) {
                        throw new FontFormatException("a coverage table is not sorted");
                    }
                    index.put(glyph, i);
                    previous = glyph;
                }
            } else if (format == 2) {
                ranges = readRanges(r, at + 4, count);
            } else {
                throw new FontFormatException("unknown coverage format " + format);
            }
        }

        int index(int glyph) {
            if (format == 1) {
                return index.getOrDefault(glyph, -1);
            }
            int k = rangeOf(ranges, glyph);
            return k >= 0 && glyph <= ranges[k][1] ? ranges[k][2] + glyph - ranges[k][0] : -1;
        }
    }

    /** A ClassDef table: glyph to class, 0 for glyphs it does not list. */
    static final class ClassDef {
        private final int format;
        private int start;
        private int[] classes;
        private int[][] ranges;

        ClassDef(Reader r, long at) {
            format = r.u16(at);
            if (format == 1) {
                start = r.u16(at + 2);
                classes = new int[r.take(r.u16(at + 4))];
                for (int i = 0; i < classes.length; i++) {
                    classes[i] = r.u16(at + 6 + 2L * i);
                }
            } else if (format == 2) {
                ranges = readRanges(r, at + 4, r.take(r.u16(at + 2)));
            } else {
                throw new FontFormatException("unknown class definition format " + format);
            }
        }

        int of(int glyph) {
            if (format == 1) {
                int i = glyph - start;
                return i >= 0 && i < classes.length ? classes[i] : 0;
            }
            int k = rangeOf(ranges, glyph);
            return k >= 0 && glyph <= ranges[k][1] ? ranges[k][2] : 0;
        }
    }

    private static int[][] readRanges(Reader r, long at, int count) {
        int[][] ranges = new int[count][];
        int previousEnd = -1;
        for (int i = 0; i < count; i++) {
            long p = at + 6L * i;
            ranges[i] = new int[] {r.u16(p), r.u16(p + 2), r.u16(p + 4)};
            if (ranges[i][0] > ranges[i][1] || ranges[i][0] <= previousEnd) {
                throw new FontFormatException("a coverage or class table's ranges are not sorted");
            }
            previousEnd = ranges[i][1];
        }
        return ranges;
    }

    /** The last range starting at or before {@code glyph}, or -1. */
    private static int rangeOf(int[][] ranges, int glyph) {
        int lo = 0;
        int hi = ranges.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (ranges[mid][0] <= glyph) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo - 1;
    }

    /**
     * The lookups of {@code features} in a GSUB or GPOS table, in lookup list order: each a list
     * of {lookup type, subtable offset}.
     */
    private static List<List<long[]>> lookups(Reader r, Set<String> features, int extension) {
        List<List<long[]>> out = new ArrayList<>();
        if (r.u16(0) != 1) {
            return out; // an unknown major version, or a stand-in of zeros
        }
        int scriptList = r.u16(4);
        int featureList = r.u16(6);
        int lookupList = r.u16(8);
        int featureCount = r.u16(featureList);
        TreeSet<Integer> chosen = new TreeSet<>();
        TreeSet<Long> scripts = new TreeSet<>();
        int scriptCount = r.u16(scriptList);
        for (int i = 0; i < scriptCount; i++) {
            scripts.add((long) scriptList + r.u16(scriptList + 2 + 6L * i + 4));
        }
        Set<Integer> seen = new HashSet<>(); // features: each is read once, as each script table is
        for (long script : scripts) {
            int defaultLangSys = r.u16(script);
            if (defaultLangSys == 0) {
                continue;
            }
            long langSys = script + defaultLangSys;
            List<Integer> indexes = new ArrayList<>();
            int count = r.take(r.u16(langSys + 4));
            for (int k = 0; k < count; k++) {
                indexes.add(r.u16(langSys + 6 + 2L * k));
            }
            int required = r.u16(langSys + 2);
            if (required != 0xFFFF) {
                indexes.add(required);
            }
            for (int f : indexes) {
                if (seen.add(f) && f < featureCount && features.contains(r.tag(featureList + 2 + 6L * f))) {
                    long feature = featureList + r.u16(featureList + 2 + 6L * f + 4);
                    int lookups = r.take(r.u16(feature + 2));
                    for (int k = 0; k < lookups; k++) {
                        chosen.add(r.u16(feature + 4 + 2L * k));
                    }
                }
            }
        }
        int lookupCount = r.u16(lookupList);
        for (int index : chosen) {
            if (index >= lookupCount) {
                continue;
            }
            long at = lookupList + r.u16(lookupList + 2 + 2L * index);
            int kind = r.u16(at);
            List<long[]> subtables = new ArrayList<>();
            int count = r.take(r.u16(at + 4));
            for (int k = 0; k < count; k++) {
                long sub = at + r.u16(at + 6 + 2L * k);
                int subKind = kind;
                if (kind == extension) {
                    if (r.u16(sub) != 1) {
                        throw new FontFormatException("unknown extension subtable format");
                    }
                    subKind = r.u16(sub + 2);
                    sub += r.u32(sub + 4);
                    if (subKind == extension) {
                        throw new FontFormatException("an extension subtable leads to another extension");
                    }
                }
                subtables.add(new long[] {subKind, sub});
            }
            out.add(subtables);
        }
        return out;
    }

    /** The GSUB {@code liga} feature: single and ligature substitutions. */
    static final class Substitutions {
        private record Subtable(int kind, Coverage coverage, int delta, int[] substitutes, List<List<int[]>> sets) {
        }

        private static final int DELTA = 0;
        private static final int ARRAY = 1;
        private static final int LIGATURE = 2;

        private final int numGlyphs;
        final List<List<Subtable>> lookups = new ArrayList<>();

        Substitutions(Reader r, int numGlyphs) {
            this.numGlyphs = numGlyphs;
            if (r == null) {
                return;
            }
            for (List<long[]> subtables : Layout.lookups(r, Set.of("liga"), 7)) {
                List<Subtable> parsed = new ArrayList<>();
                for (long[] subtable : subtables) {
                    int kind = (int) subtable[0];
                    long at = subtable[1];
                    int format = r.u16(at);
                    if (kind == 1 && format == 1) {
                        parsed.add(new Subtable(DELTA, new Coverage(r, at + r.u16(at + 2)), r.i16(at + 4), null, null));
                    } else if (kind == 1 && format == 2) {
                        int[] substitutes = new int[r.take(r.u16(at + 4))];
                        for (int i = 0; i < substitutes.length; i++) {
                            substitutes[i] = r.u16(at + 6 + 2L * i);
                        }
                        parsed.add(new Subtable(ARRAY, new Coverage(r, at + r.u16(at + 2)), 0, substitutes, null));
                    } else if (kind == 4 && format == 1) {
                        List<List<int[]>> sets = new ArrayList<>();
                        int setCount = r.take(r.u16(at + 4));
                        for (int i = 0; i < setCount; i++) {
                            long ligSet = at + r.u16(at + 6 + 2L * i);
                            List<int[]> ligatures = new ArrayList<>(); // {ligature glyph, components...}
                            int count = r.take(r.u16(ligSet));
                            for (int k = 0; k < count; k++) {
                                long lig = ligSet + r.u16(ligSet + 2 + 2L * k);
                                int components = r.take(r.u16(lig + 2));
                                int[] ligature = new int[Math.max(1, components)];
                                ligature[0] = r.u16(lig);
                                for (int c = 0; c < components - 1; c++) {
                                    ligature[c + 1] = r.u16(lig + 4 + 2L * c);
                                }
                                ligatures.add(ligature);
                            }
                            sets.add(ligatures);
                        }
                        parsed.add(new Subtable(LIGATURE, new Coverage(r, at + r.u16(at + 2)), 0, null, sets));
                    }
                }
                lookups.add(parsed);
            }
        }

        /** Substitutes in a run; a ligature's text is its components' texts joined. */
        List<Shaped> apply(List<Shaped> run) {
            for (List<Subtable> lookup : lookups) {
                List<Shaped> out = new ArrayList<>();
                int i = 0;
                while (i < run.size()) {
                    int glyph = run.get(i).glyph();
                    String text = run.get(i).text();
                    int step = 1;
                    for (Subtable sub : lookup) {
                        int index = sub.coverage().index(glyph);
                        if (index < 0) {
                            continue;
                        }
                        int replacement;
                        if (sub.kind() == DELTA) {
                            replacement = (glyph + sub.delta()) & 0xFFFF;
                        } else if (sub.kind() == ARRAY) {
                            if (index >= sub.substitutes().length) {
                                continue;
                            }
                            replacement = sub.substitutes()[index];
                        } else {
                            replacement = -1;
                            if (index < sub.sets().size()) {
                                for (int[] ligature : sub.sets().get(index)) {
                                    int n = ligature.length - 1;
                                    if (matches(run, i + 1, ligature)) {
                                        replacement = ligature[0];
                                        step = n + 1;
                                        StringBuilder joined = new StringBuilder();
                                        for (int k = i; k < i + step; k++) {
                                            joined.append(run.get(k).text());
                                        }
                                        text = joined.toString();
                                        break;
                                    }
                                }
                            }
                            if (replacement < 0) {
                                continue;
                            }
                        }
                        if (replacement < numGlyphs) {
                            glyph = replacement;
                            break;
                        }
                        step = 1; // a glyph the font does not have: no substitution
                        text = run.get(i).text();
                    }
                    out.add(new Shaped(glyph, text));
                    i += step;
                }
                run = out;
            }
            return run;
        }

        private static boolean matches(List<Shaped> run, int from, int[] ligature) {
            if (from + ligature.length - 1 > run.size()) {
                return false;
            }
            for (int c = 1; c < ligature.length; c++) {
                if (run.get(from + c - 1).glyph() != ligature[c]) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Pair kerning: the GPOS {@code kern} feature, else the legacy kern table. */
    static final class Kerning {
        private record Subtable(boolean classes, Coverage coverage, int xAdvance, int size, long[] sets,
                Map<Integer, Map<Integer, Integer>> cache, ClassDef class1, ClassDef class2, int count1, int count2,
                long records) {
        }

        private record Legacy(Map<Long, Integer> pairs, boolean override) {
        }

        private final Reader r;
        private final List<List<Subtable>> lookups = new ArrayList<>();
        private final List<Legacy> legacy = new ArrayList<>();

        Kerning(Reader gpos, Reader kern) {
            r = gpos;
            if (gpos != null) {
                for (List<long[]> subtables : Layout.lookups(gpos, Set.of("kern"), 9)) {
                    List<Subtable> parsed = new ArrayList<>();
                    for (long[] subtable : subtables) {
                        if (subtable[0] != 2) {
                            continue;
                        }
                        long at = subtable[1];
                        int format = gpos.u16(at);
                        int format1 = gpos.u16(at + 4);
                        int format2 = gpos.u16(at + 6);
                        int size1 = 2 * Integer.bitCount(format1 & 0xFF);
                        int size2 = 2 * Integer.bitCount(format2 & 0xFF);
                        int xAdvance = (format1 & 0x4) != 0 ? 2 * Integer.bitCount(format1 & 0x3) : -1;
                        Coverage coverage = new Coverage(gpos, at + gpos.u16(at + 2));
                        if (format == 1) {
                            long[] sets = new long[gpos.take(gpos.u16(at + 8))];
                            for (int i = 0; i < sets.length; i++) {
                                sets[i] = at + gpos.u16(at + 10 + 2L * i);
                            }
                            parsed.add(new Subtable(false, coverage, xAdvance, 2 + size1 + size2, sets, new HashMap<>(),
                                    null, null, 0, 0, 0));
                        } else if (format == 2) {
                            ClassDef class1 = new ClassDef(gpos, at + gpos.u16(at + 8));
                            ClassDef class2 = new ClassDef(gpos, at + gpos.u16(at + 10));
                            int count1 = gpos.u16(at + 12);
                            int count2 = gpos.u16(at + 14);
                            if ((long) count1 * count2 != 0 && size1 + size2 != 0) {
                                gpos.require(at + 16, (long) count1 * count2 * (size1 + size2)); // the records are all there
                            }
                            parsed.add(new Subtable(true, coverage, xAdvance, size1 + size2, null, null, class1, class2,
                                    count1, count2, at + 16));
                        }
                    }
                    lookups.add(parsed);
                }
            }
            if (lookups.isEmpty() && kern != null) {
                readKernTable(kern);
            }
        }

        boolean isEmpty() {
            return lookups.isEmpty() && legacy.isEmpty();
        }

        /** Whether the pairs are from the kern table. */
        boolean isLegacy() {
            return lookups.isEmpty() && !legacy.isEmpty();
        }

        private void readKernTable(Reader k) {
            if (k.u16(0) != 0) {
                return; // Apple's version 1 table is not read
            }
            long at = 4;
            int tables = k.u16(2);
            for (int t = 0; t < tables; t++) {
                int length = k.u16(at + 2);
                int coverage = k.u16(at + 4);
                if (coverage >> 8 == 0 && (coverage & 0x7) == 0x1) { // format 0, horizontal, not minimum or cross-stream
                    Map<Long, Integer> pairs = new HashMap<>();
                    int count = k.take(k.u16(at + 6));
                    for (int i = 0; i < count; i++) {
                        long p = at + 14 + 6L * i;
                        pairs.putIfAbsent((long) k.u16(p) << 16 | k.u16(p + 2), k.i16(p + 4));
                    }
                    legacy.add(new Legacy(pairs, (coverage & 0x8) != 0));
                    at += 14 + 6L * count;
                } else {
                    if (length < 6) {
                        throw new FontFormatException("a kern subtable's length is too short");
                    }
                    at += length;
                }
            }
        }

        /** A PairSet: second glyph to advance adjustment. Read when first needed; a damaged one has no pairs. */
        private Map<Integer, Integer> pairSet(long at, int xAdvance, int size) {
            Map<Integer, Integer> values = new HashMap<>();
            try {
                int count = r.take(r.u16(at));
                for (int k = 0; k < count; k++) {
                    long record = at + 2 + (long) size * k;
                    values.putIfAbsent(r.u16(record), xAdvance >= 0 ? r.i16(record + 2 + xAdvance) : 0);
                }
            } catch (FontFormatException e) {
                return Map.of();
            }
            return values;
        }

        /** The adjustment to the advance of {@code left} when {@code right} follows, in font units. */
        int pair(int left, int right) {
            int total = 0;
            for (List<Subtable> lookup : lookups) {
                for (Subtable sub : lookup) {
                    int index = sub.coverage().index(left);
                    if (index < 0) {
                        continue;
                    }
                    if (!sub.classes()) {
                        if (index >= sub.sets().length) {
                            continue;
                        }
                        Map<Integer, Integer> values = sub.cache().computeIfAbsent(index,
                                i -> pairSet(sub.sets()[i], sub.xAdvance(), sub.size()));
                        Integer value = values.get(right);
                        if (value == null) {
                            continue;
                        }
                        total += value;
                    } else {
                        int c1 = sub.class1().of(left);
                        int c2 = sub.class2().of(right);
                        if (c1 >= sub.count1() || c2 >= sub.count2()) {
                            continue;
                        }
                        if (sub.xAdvance() >= 0) {
                            total += r.i16(sub.records() + (long) sub.size() * ((long) c1 * sub.count2() + c2)
                                    + sub.xAdvance());
                        }
                    }
                    break; // the first subtable that applies is the lookup's only one
                }
            }
            for (Legacy table : legacy) {
                Integer value = table.pairs().get((long) left << 16 | right);
                if (value != null) {
                    total = table.override() ? value : total + value;
                }
            }
            return total;
        }
    }
}
