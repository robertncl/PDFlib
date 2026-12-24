package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * Shaping the scripts of South and Southeast Asia that are written in syllables.
 *
 * <p>In these scripts a syllable is drawn as one group: consonants join or hang below each other,
 * and some vowel signs go before the consonants they are said after. The glyphs of a syllable are
 * put in the order they are drawn, and the font's features are applied to those they are for, as
 * the OpenType script development specifications describe:
 *
 * <ul>
 *   <li>Devanagari, Bengali, Gurmukhi, Gujarati, Oriya, Tamil, Telugu, Kannada, Malayalam and
 *       Sinhala, with the newer and the older script tags;
 *   <li>Khmer; and Myanmar.
 * </ul>
 *
 * <p>In Thai and Lao, only the sign for "am" is taken apart.
 */
final class Syllables {

    // What a character is in a syllable: the values of the table.
    private static final int OTHER = 0;
    private static final int CONSONANT = 1;
    private static final int VOWEL = 2;
    private static final int SIGN = 3;
    private static final int NUKTA = 4;
    private static final int VIRAMA = 5;
    private static final int MODIFIER = 6;
    private static final int CANTILLATION = 7;
    private static final int MEDIAL = 8;
    private static final int REPHA = 9;
    private static final int PLACEHOLDER = 10;
    private static final int JOINER = 11;
    private static final int NON_JOINER = 12;
    private static final int STACKER = 13;
    private static final int ASAT = 14;
    private static final int SHIFTER = 15;
    private static final int TONE = 17;
    private static final int AVAGRAHA = 18;
    private static final int KILLER = 19;

    private static final int LEFT = 1;
    private static final int TOP = 2;
    private static final int RIGHT = 3;
    private static final int BOTTOM = 4;

    // Places in an Indic syllable, in the order they are drawn.
    private static final int REPH = 1;
    private static final int BEFORE_HALF = 2;
    private static final int HALF = 3;
    private static final int BASE = 4;
    private static final int AFTER_MAIN = 5;
    private static final int BEFORE_BELOW = 6;
    private static final int BELOW = 7;
    private static final int AFTER_BELOW = 8;
    private static final int BEFORE_POST = 9;
    private static final int POST = 10;
    private static final int AFTER_POST = 11;
    private static final int LAST = 12;

    // The glyphs a feature is applied to.
    private static final int REPH_BIT = 1;
    private static final int PREF_BIT = 2;
    private static final int BELOW_BIT = 4;
    private static final int HALF_BIT = 8;
    private static final int POST_BIT = 16;
    private static final int ABOVE_BIT = 32;
    private static final int INIT_BIT = 64;

    static final int CIRCLE = 0x25CC;
    private static final int KHMER_RO = 0x179A;

    /** Bengali letters that are drawn as they are, though they decompose, by the letter without the nukta. */
    private static final Map<Integer, Integer> NUKTAS = Map.of(0x09A1, 0x09DC, 0x09A2, 0x09DD, 0x09AF, 0x09DF);

    /** A feature and the glyphs it is for: a bit of their mask, or 0 for all. */
    record Feature(String tag, int bit) {
    }

    /** A syllable, and whether it has a consonant or something in its place, and not only signs. */
    record Syllable(int start, int end, boolean whole) {
    }

    /** A character to shape, and the range of characters it stands for. */
    record Made(int c, int start, int end) {
    }

    /**
     * How an Indic script is written: its newer tag; its letter ra (Assamese has its own), where ra
     * goes when it is above the syllable (reph) and whether that is asked for with a joiner; the
     * places of vowel signs above, right and below; whether below-base forms are only made after the
     * base; and whether it has half forms.
     */
    private record Indic(String tag, int ra, int secondRa, int reph, boolean explicit, int top, int right, int below,
            boolean afterOnly, boolean halfForms) {

        boolean isRa(int c) {
            return c == ra || c == secondRa;
        }

        /** The place of a vowel sign. */
        int place(int c, int side) {
            if (side == LEFT) {
                return BEFORE_HALF;
            }
            if (side == RIGHT && (0x0C43 <= c && c <= 0x0C7F || 0x0CC3 <= c && c <= 0x0CD6)) {
                return AFTER_BELOW;
            }
            return side == TOP ? top : side == RIGHT ? right : below;
        }
    }

    private static final Map<String, Indic> INDIC = Map.of(
            "deva", new Indic("dev2", 0x0930, 0x0930, BEFORE_POST, false, AFTER_BELOW, AFTER_BELOW, AFTER_BELOW, false,
                    true),
            "beng", new Indic("bng2", 0x09B0, 0x09F0, AFTER_BELOW, false, AFTER_BELOW, AFTER_POST, AFTER_BELOW, false,
                    true),
            "guru", new Indic("gur2", 0x0A30, 0x0A30, BEFORE_BELOW, false, AFTER_POST, AFTER_POST, AFTER_POST, false,
                    true),
            "gujr", new Indic("gjr2", 0x0AB0, 0x0AB0, BEFORE_POST, false, AFTER_BELOW, AFTER_POST, AFTER_POST, false,
                    true),
            "orya", new Indic("ory2", 0x0B30, 0x0B30, AFTER_MAIN, false, AFTER_MAIN, AFTER_POST, AFTER_BELOW, false,
                    true),
            "taml", new Indic("tml2", 0x0BB0, 0x0BB0, AFTER_POST, false, AFTER_BELOW, AFTER_POST, AFTER_POST, false,
                    false),
            "telu", new Indic("tel2", 0x0C30, 0x0C30, AFTER_POST, true, BEFORE_BELOW, BEFORE_BELOW, BEFORE_BELOW, true,
                    true),
            "knda", new Indic("knd2", 0x0CB0, 0x0CB0, AFTER_POST, false, BEFORE_BELOW, BEFORE_BELOW, BEFORE_BELOW,
                    true, true),
            "mlym", new Indic("mlm2", 0x0D30, 0x0D30, AFTER_MAIN, false, AFTER_POST, AFTER_POST, AFTER_POST, false,
                    false),
            "sinh", new Indic("sinh", 0x0DBB, 0x0DBB, AFTER_POST, true, AFTER_BELOW, AFTER_BELOW, AFTER_BELOW, false,
                    true));

    private Syllables() {
    }

    /** The newer script tag, for a script that has one. */
    static String newTag(String script) {
        Indic indic = INDIC.get(script);
        return indic != null ? indic.tag() : script.equals("mymr") ? "mym2" : script;
    }

    static boolean isThai(String script) {
        return script.equals("thai") || script.equals("lao ");
    }

    static boolean isSyllabic(String script) {
        return INDIC.containsKey(script) || script.equals("khmr") || script.equals("mymr") || isThai(script);
    }

    // -- where syllables are

    /** After the modifiers and accents at {@code i}. */
    private static int tail(int[] k, int i) {
        int j = isJoiner(k[i]) ? i + 1 : i;
        if (k[j] == MODIFIER) {
            i = j + 1;
            while (k[i] == MODIFIER) {
                i++;
            }
            if (k[i] == NON_JOINER && k[i + 1] == CANTILLATION) {
                i++;
            }
        }
        while (k[i] == CANTILLATION) {
            i++;
        }
        return i;
    }

    private static boolean isJoiner(int kind) {
        return kind == JOINER || kind == NON_JOINER;
    }

    private static boolean isSignKind(int kind) {
        return kind == SIGN || kind == KILLER;
    }

    private static boolean isIndicMark(int kind) {
        return SIGN <= kind && kind <= MEDIAL || kind == KILLER;
    }

    private static Syllable indicEnd(int[] chars, int[] k, int i, Indic script) {
        int start = i;
        if (k[i] == REPHA) {
            i++;
        } else if (script.isRa(chars[i]) && k[i + 1] == VIRAMA && (k[i + 2] == VOWEL || k[i + 2] == PLACEHOLDER)) {
            i += 2;
        }
        boolean whole = true;
        if (k[i] == CONSONANT || k[i] == VOWEL || k[i] == PLACEHOLDER || k[i] == AVAGRAHA) {
            i++;
            while (k[i] == NUKTA) {
                i++;
            }
            if (k[i - 1] == VOWEL && k[i] == JOINER && k[i + 1] != VIRAMA) {
                i++;
            }
        } else if (isIndicMark(k[i]) || i > start) {
            whole = false;
            while (k[i] == NUKTA) {
                i++;
            }
        } else {
            return new Syllable(start, i + 1, true);
        }
        while (true) {
            int j = isJoiner(k[i]) ? i + 1 : i;
            if (k[j] != VIRAMA) {
                break;
            }
            j++;
            if (k[j] == NON_JOINER) { // the virama shows, and what follows is a syllable of its own
                return new Syllable(start, tail(k, j + 1), whole);
            }
            int after = k[j] == JOINER ? j + 1 : j;
            if (k[after] != CONSONANT) {
                return new Syllable(start, tail(k, after), whole);
            }
            i = after + 1;
            while (k[i] == NUKTA) {
                i++;
            }
        }
        if (k[i] == MEDIAL) {
            i++;
        }
        while (true) {
            int j = i;
            while (isJoiner(k[j])) {
                j++;
            }
            if (!isSignKind(k[j])) {
                break;
            }
            i = j + 1;
            while (k[i] == NUKTA) {
                i++;
            }
            if (k[i] == VIRAMA) {
                i++;
            }
        }
        return new Syllable(start, tail(k, i), whole);
    }

    private static boolean isLetter(int kind) {
        return kind == CONSONANT || kind == VOWEL || kind == PLACEHOLDER;
    }

    private static boolean isKhmerMark(int kind) {
        return SIGN <= kind && kind <= REPHA || kind == STACKER || kind == SHIFTER || kind == KILLER;
    }

    private static Syllable khmerEnd(int[] k, int i) {
        int start = i;
        boolean whole = isLetter(k[i]);
        if (whole) {
            i++;
        } else if (!isKhmerMark(k[i])) {
            return new Syllable(start, i + 1, true);
        }
        while (true) {
            int j = isJoiner(k[i]) ? i + 1 : i;
            if (k[j] == STACKER && (k[j + 1] == CONSONANT || k[j + 1] == VOWEL)) {
                i = j + 2;
            } else if (isKhmerMark(k[j])) {
                i = j + 1;
            } else {
                return new Syllable(start, i, whole);
            }
        }
    }

    private static boolean isKinzi(int first, int second, int third) {
        return (first == 0x1004 || first == 0x101B || first == 0x105A) && second == 0x103A && third == 0x1039;
    }

    private static boolean isKinzi(List<Shaping.Glyph> s) {
        return s.size() >= 3 && isKinzi(s.get(0).character, s.get(1).character, s.get(2).character);
    }

    private static boolean isMyanmarMark(int kind) {
        return SIGN <= kind && kind <= MEDIAL || kind == STACKER || kind == ASAT || kind == TONE || kind == KILLER;
    }

    private static Syllable myanmarEnd(int[] chars, int[] k, int i) {
        int start = i;
        if (i + 2 < chars.length && isKinzi(chars[i], chars[i + 1], chars[i + 2])) {
            i += 3;
        }
        boolean whole = isLetter(k[i]);
        if (whole) {
            i++;
        } else if (!isMyanmarMark(k[i])) {
            return new Syllable(start, i + 1, true);
        }
        while (true) {
            if (k[i] == STACKER && (k[i + 1] == CONSONANT || k[i + 1] == VOWEL)) {
                i += 2;
            } else if (isMyanmarMark(k[i]) || isJoiner(k[i])) {
                i++;
            } else {
                return new Syllable(start, i, whole);
            }
        }
    }

    /** The syllables of text in one script; none for Thai and Lao. */
    static List<Syllable> of(int[] chars, String script) {
        List<Syllable> out = new ArrayList<>();
        Indic indic = INDIC.get(script);
        if (indic == null && !script.equals("khmr") && !script.equals("mymr")) {
            return out;
        }
        int[] k = new int[chars.length + 4]; // with something to stop at
        for (int i = 0; i < chars.length; i++) {
            k[i] = UnicodeText.syllabic(chars[i]);
        }
        int i = 0;
        while (i < chars.length) {
            Syllable found = indic != null ? indicEnd(chars, k, i, indic)
                    : script.equals("khmr") ? khmerEnd(k, i) : myanmarEnd(chars, k, i);
            int end = Math.min(found.end(), chars.length);
            out.add(new Syllable(i, end, found.whole()));
            i = end;
        }
        return out;
    }

    /** Whether Thai or Lao letters stay on one line: a vowel sign, and the letter it is written before or after. */
    static boolean isJoined(int before, int c) {
        return UnicodeText.side(before) == LEFT || UnicodeText.syllabic(c) == SIGN && UnicodeText.side(c) == RIGHT;
    }

    /** The signs that make up {@code c}, or null. */
    static int[] signs(int c) {
        return isAm(c) ? new int[] {c + 0x1A, c - 1} : UnicodeText.split(c);
    }

    private static boolean isAm(int c) {
        return c == 0x0E33 || c == 0x0EB3;
    }

    // -- characters

    /**
     * The characters to shape: signs with several parts taken apart, and letters with a nukta too,
     * unless they are letters of their own.
     */
    static List<Made> characters(int[] chars, String script, TrueTypeFont font) {
        List<Made> out = new ArrayList<>();
        for (int i = 0; i < chars.length; i++) {
            int c = chars[i];
            if (isThai(script)) {
                if (isAm(c)) { // its ring goes under the tone marks before it
                    int at = out.size();
                    while (at > 0 && isTone(out.get(at - 1).c())) {
                        at--;
                    }
                    int start = at < out.size() ? out.get(at).start() : i;
                    for (int j = at; j < out.size(); j++) {
                        out.set(j, new Made(out.get(j).c(), start, i + 1));
                    }
                    out.add(at, new Made(c + 0x1A, start, i + 1));
                    out.add(new Made(c - 1, start, i + 1));
                } else {
                    out.add(new Made(c, i, i + 1));
                }
                continue;
            }
            if (c == 0x17BE || c == 0x17BF || c == 0x17C0 || c == 0x17C4 || c == 0x17C5) {
                // Khmer vowel signs with a part before the consonant, which is the sign for "e".
                out.add(new Made(0x17C1, i, i + 1));
                out.add(new Made(c, i, i + 1));
                continue;
            }
            Made last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (c == 0x1037 && last != null && last.c() == 0x103A) { // the canonical order: a dot below, then an asat
                out.add(out.size() - 1, new Made(c, i, i + 1));
                continue;
            }
            List<Integer> parts = new ArrayList<>(List.of(c));
            while (!(NUKTAS.containsValue(c) && font.glyph(c) != 0)) {
                int first = parts.get(0);
                int[] two = UnicodeText.split(first);
                if (two == null && font.glyph(first) == 0) {
                    two = UnicodeText.decompose(first);
                }
                if (two == null) {
                    break;
                }
                parts.set(0, two[1]);
                parts.add(0, two[0]);
            }
            if (last != null && UnicodeText.syllabic(c) == NUKTA) {
                if (UnicodeText.syllabic(last.c()) == VIRAMA) { // the nukta belongs to the letter
                    out.set(out.size() - 1, new Made(c, i, i + 1));
                    out.add(new Made(last.c(), last.start(), last.start() + 1));
                    continue;
                }
                int whole = NUKTAS.containsKey(last.c()) ? NUKTAS.get(last.c()) : UnicodeText.compose(last.c(), c);
                if (whole != 0 && font.glyph(whole) != 0) {
                    out.set(out.size() - 1, new Made(whole, last.start(), i + 1));
                    continue;
                }
            }
            for (int part : parts) {
                out.add(new Made(part, i, i + 1));
            }
        }
        return out;
    }

    private static boolean isTone(int c) {
        return 0x0E47 <= c && c <= 0x0E4E || 0x0E34 <= c && c <= 0x0E37 || c == 0x0E31 || 0x0EC8 <= c && c <= 0x0ECE
                || 0x0EB4 <= c && c <= 0x0EB7 || c == 0x0EB1 || c == 0x0EBB;
    }

    // -- shaping

    /**
     * Puts the glyphs of a run in the order they are drawn, and replaces them as the font says.
     * {@code chars} are the characters the glyphs are of; {@code circle} makes the glyph that stands
     * in for a missing consonant, which gets the place it is given.
     */
    static List<Shaping.Glyph> shape(List<Shaping.Glyph> run, int[] chars, String script, Shaping.Substitutions gsub,
            boolean ligatures, IntFunction<Shaping.Glyph> circle) {
        Script kind = script.equals("khmr") ? new Khmer() : script.equals("mymr") ? new Myanmar()
                : new IndicScript(gsub, INDIC.get(script));
        List<Shaping.Glyph> out = new ArrayList<>();
        int number = 0;
        for (Syllable syllable : of(chars, script)) {
            List<Shaping.Glyph> part = new ArrayList<>(run.subList(syllable.start(), syllable.end()));
            for (int i = 0; i < part.size(); i++) {
                note(part.get(i), chars[syllable.start() + i], number);
            }
            Shaping.Glyph made = syllable.whole() ? null : circle.apply(part.get(0).start);
            if (made != null) {
                note(made, CIRCLE, number);
                part.add(kind.circleAt(part), made);
            }
            out.addAll(part);
            number++;
        }
        gsub.start(out);
        gsub.stage(List.of(new Feature("locl", 0), new Feature("ccmp", 0)), false, List.of());
        each(out, kind::prepare);
        for (Feature feature : kind.features()) {
            gsub.stage(List.of(feature), true, List.of());
        }
        each(out, kind::finish);
        List<Feature> general = new ArrayList<>(List.of(new Feature("rlig", 0), new Feature("calt", 0),
                new Feature("rclt", 0)));
        if (ligatures) {
            general.add(new Feature("clig", 0));
        }
        gsub.stage(List.of(new Feature("init", INIT_BIT), new Feature("pres", 0), new Feature("abvs", 0),
                new Feature("blws", 0), new Feature("psts", 0), new Feature("haln", 0)), !script.equals("mymr"),
                general);
        return gsub.end();
    }

    private static void note(Shaping.Glyph g, int c, int syllable) {
        g.kindOf = c == CIRCLE ? PLACEHOLDER : UnicodeText.syllabic(c);
        g.character = c;
        g.syllable = syllable;
    }

    /** Changes a syllable, given it and the glyph before it; the number of glyphs stays. */
    private interface Change {
        List<Shaping.Glyph> apply(List<Shaping.Glyph> s, Shaping.Glyph before);
    }

    private static void each(List<Shaping.Glyph> run, Change change) {
        int start = 0;
        for (int i = 1; i <= run.size(); i++) {
            if (i == run.size() || run.get(i).syllable != run.get(start).syllable) {
                List<Shaping.Glyph> s = change.apply(new ArrayList<>(run.subList(start, i)),
                        start > 0 ? run.get(start - 1) : null);
                for (int j = 0; j < s.size(); j++) {
                    run.set(start + j, s.get(j));
                }
                start = i;
            }
        }
    }

    /** What the scripts do in their own ways. */
    private interface Script {
        List<Feature> features();

        /** Where a missing consonant goes in a syllable. */
        int circleAt(List<Shaping.Glyph> s);

        List<Shaping.Glyph> prepare(List<Shaping.Glyph> s, Shaping.Glyph before);

        default List<Shaping.Glyph> finish(List<Shaping.Glyph> s, Shaping.Glyph before) {
            return s;
        }
    }

    private static boolean isSign(Shaping.Glyph g, int side) {
        return g.kindOf == SIGN && UnicodeText.side(g.character) == side;
    }

    private static final class Khmer implements Script {
        @Override
        public List<Feature> features() {
            return List.of(new Feature("pref", PREF_BIT), new Feature("blwf", BELOW_BIT),
                    new Feature("abvf", ABOVE_BIT), new Feature("pstf", POST_BIT));
        }

        @Override
        public int circleAt(List<Shaping.Glyph> s) {
            return 0;
        }

        /** Signs on the left, and ro under the consonant, whose form is on the left, go first. */
        @Override
        public List<Shaping.Glyph> prepare(List<Shaping.Glyph> s, Shaping.Glyph before) {
            List<Shaping.Glyph> left = new ArrayList<>();
            List<Shaping.Glyph> ro = new ArrayList<>();
            List<Shaping.Glyph> rest = new ArrayList<>();
            int i = 0;
            while (i < s.size()) {
                Shaping.Glyph g = s.get(i);
                g.mask = i > 0 ? BELOW_BIT | ABOVE_BIT | POST_BIT : 0;
                if (g.kindOf == STACKER && i + 1 < s.size() && s.get(i + 1).character == KHMER_RO) {
                    g.mask = PREF_BIT;
                    s.get(i + 1).mask = PREF_BIT;
                    ro.add(0, s.get(i + 1));
                    ro.add(0, g);
                    i += 2;
                    continue;
                }
                (isSign(g, LEFT) ? left : rest).add(g);
                i++;
            }
            left.addAll(ro);
            left.addAll(rest);
            return left;
        }
    }

    private static final class Myanmar implements Script {
        @Override
        public List<Feature> features() {
            return List.of(new Feature("rphf", 0), new Feature("pref", 0), new Feature("blwf", 0),
                    new Feature("pstf", 0));
        }

        @Override
        public int circleAt(List<Shaping.Glyph> s) {
            return isKinzi(s) ? 3 : 0;
        }

        /** Signs on the left go first, then the medial ra, the base and the kinzi over it. */
        @Override
        public List<Shaping.Glyph> prepare(List<Shaping.Glyph> s, Shaping.Glyph before) {
            int kinzi = isKinzi(s) ? 3 : 0;
            List<Shaping.Glyph> out = new ArrayList<>();
            List<Shaping.Glyph> ra = new ArrayList<>();
            List<Shaping.Glyph> base = new ArrayList<>();
            List<Shaping.Glyph> ordered = new ArrayList<>();
            for (int i = 0; i < s.size(); i++) {
                Shaping.Glyph g = s.get(i);
                if (isSign(g, LEFT)) {
                    out.add(0, g);
                } else if (g.character == 0x103C) {
                    ra.add(g);
                } else if (i == kinzi) {
                    base.add(g);
                } else if (i > kinzi) { // an anusvara goes before the signs below that it follows
                    int at = ordered.size();
                    if (g.character == 0x1032 || g.character == 0x1036) {
                        while (at > 0 && isSign(ordered.get(at - 1), BOTTOM)) {
                            at--;
                        }
                    }
                    ordered.add(at, g);
                }
            }
            out.addAll(ra);
            out.addAll(base);
            out.addAll(s.subList(0, kinzi));
            out.addAll(ordered);
            return out;
        }
    }

    private static boolean isVirama(Shaping.Glyph g) {
        return g.kindOf == VIRAMA && !g.ligated;
    }

    private static boolean isJoiner(Shaping.Glyph g) {
        return isJoiner(g.kindOf);
    }

    /** Whether a glyph is a sign, or a virama that shows. */
    private static boolean stops(Shaping.Glyph g) {
        return isSignKind(g.kindOf) || isVirama(g);
    }

    private static final class IndicScript implements Script {
        private final Shaping.Substitutions gsub;
        private final Indic script;
        private final boolean old;
        private int virama = -1; // its glyph

        IndicScript(Shaping.Substitutions gsub, Indic script) {
            this.gsub = gsub;
            this.script = script;
            this.old = gsub.hasOldTag(script.tag());
        }

        @Override
        public List<Feature> features() {
            return List.of(new Feature("nukt", 0), new Feature("akhn", 0), new Feature("rphf", REPH_BIT),
                    new Feature("rkrf", 0), new Feature("pref", PREF_BIT), new Feature("blwf", BELOW_BIT),
                    new Feature("abvf", ABOVE_BIT), new Feature("half", HALF_BIT), new Feature("pstf", POST_BIT),
                    new Feature("vatu", 0), new Feature("cjct", 0));
        }

        @Override
        public int circleAt(List<Shaping.Glyph> s) {
            return s.get(0).kindOf == REPHA ? 1 : 0;
        }

        private boolean hasForm(String tag, Shaping.Glyph mark, Shaping.Glyph letter) {
            return gsub.makes(tag, mark.glyph, letter.glyph) || gsub.makes(tag, letter.glyph, mark.glyph);
        }

        private int consonantPlace(Shaping.Glyph mark, Shaping.Glyph letter) {
            if (hasForm("blwf", mark, letter) || hasForm("vatu", mark, letter)) {
                return BELOW;
            }
            return hasForm("pstf", mark, letter) || hasForm("pref", mark, letter) ? POST : BASE;
        }

        private static boolean canBeBase(Shaping.Glyph g) {
            return isLetter(g.kindOf) || g.kindOf == AVAGRAHA;
        }

        /** How many glyphs at the start become the reph. */
        private int rephLength(List<Shaping.Glyph> s) {
            if (s.get(0).kindOf == REPHA) {
                return 1;
            }
            if (s.size() < 3 || !script.isRa(s.get(0).character) || s.get(1).kindOf != VIRAMA) {
                return 0;
            }
            int a = s.get(0).glyph;
            int b = s.get(1).glyph;
            if (script.explicit()) {
                return s.get(2).kindOf == JOINER && s.size() > 3
                        && (gsub.makes("rphf", a, b) || gsub.makes("rphf", a, b, s.get(2).glyph)) ? 3 : 0;
            }
            return !isJoiner(s.get(2)) && gsub.makes("rphf", a, b) ? 2 : 0;
        }

        @Override
        public List<Shaping.Glyph> prepare(List<Shaping.Glyph> s, Shaping.Glyph before) {
            int n = s.size();
            if (s.stream().noneMatch(g -> isLetter(g.kindOf))) {
                return s;
            }
            if (script.tag().equals("knd2") && n >= 3 && script.isRa(s.get(0).character) && s.get(1).kindOf == VIRAMA
                    && s.get(2).kindOf == JOINER) { // the older way to ask for a ra that is not above
                s.add(1, s.remove(2));
            }
            Shaping.Glyph mark = s.stream().filter(g -> g.kindOf == VIRAMA).findFirst().orElse(null);
            if (mark != null) {
                virama = mark.glyph;
            }
            for (Shaping.Glyph g : s) {
                g.place = switch (g.kindOf) {
                    case CONSONANT -> mark != null ? consonantPlace(mark, g) : BASE;
                    case VOWEL, PLACEHOLDER, AVAGRAHA -> BASE;
                    case SIGN, KILLER -> script.place(g.character, UnicodeText.side(g.character));
                    case MODIFIER, CANTILLATION -> g.character == 0x0B01 ? BEFORE_BELOW : LAST;
                    default -> 0;
                };
            }
            // The base: the last consonant that has no form below or after another.
            int reph = rephLength(s);
            int base = n;
            boolean below = false;
            for (int i = n - 1; i >= reph; i--) {
                Shaping.Glyph g = s.get(i);
                if (canBeBase(g)) {
                    base = i;
                    if (g.place != BELOW && (g.place != POST || below)) {
                        break;
                    }
                    below |= g.place == BELOW;
                } else if (g.kindOf == JOINER && i > reph && s.get(i - 1).kindOf == VIRAMA) {
                    break; // it asks for the half form of what is before
                }
            }
            if (base == n) { // nothing but the ra
                base = 0;
                reph = 0;
            }
            for (Shaping.Glyph g : s.subList(0, base)) {
                if (isLetter(g.kindOf)) {
                    g.place = HALF;
                }
            }
            Shaping.Glyph main = s.get(base);
            main.place = BASE;
            for (Shaping.Glyph g : s.subList(0, reph)) {
                g.place = REPH;
            }
            if (old) { // in older fonts a virama comes after the letter that is below or after the base
                moveVirama(s, base);
            }
            attach(s, base);
            s.sort(Comparator.comparingInt(g -> g.place));
            orderLeftSigns(s);
            base = s.indexOf(main);
            // What each feature is for.
            for (int i = 0; i < n; i++) {
                Shaping.Glyph g = s.get(i);
                if (g.place == REPH) {
                    g.mask = REPH_BIT;
                } else if (i < base) {
                    g.mask = HALF_BIT | (script.afterOnly() || old ? 0 : BELOW_BIT);
                } else {
                    g.mask = i > base ? BELOW_BIT | ABOVE_BIT | POST_BIT : 0;
                }
            }
            if (old && script.tag().equals("dev2")) { // ra and a joiner make an eyelash, not a form below
                for (int i = 0; i < base - 1; i++) {
                    if (script.isRa(s.get(i).character) && s.get(i + 1).kindOf == VIRAMA
                            && (i + 2 == base || s.get(i + 2).kindOf != JOINER)) {
                        s.get(i).mask |= BELOW_BIT;
                        s.get(i + 1).mask |= BELOW_BIT;
                    }
                }
            }
            for (int i = base + 1; i < n - 1; i++) { // a ra that goes before the base
                if (gsub.makes("pref", s.get(i).glyph, s.get(i + 1).glyph)) {
                    s.get(i).mask |= PREF_BIT;
                    s.get(i + 1).mask |= PREF_BIT;
                    break;
                }
            }
            for (int i = 0; i < n; i++) {
                if (s.get(i).kindOf == NON_JOINER) { // no half form before it
                    for (int j = i - 1; j >= 0; j--) {
                        s.get(j).mask &= ~HALF_BIT;
                        if (s.get(j).kindOf == CONSONANT) {
                            break;
                        }
                    }
                }
            }
            return s;
        }

        /** Of signs on the left, each goes before those it follows, with the marks that are its own. */
        private static void orderLeftSigns(List<Shaping.Glyph> s) {
            int first = -1;
            int signs = 0;
            for (int i = 0; i < s.size(); i++) {
                if (s.get(i).place == BEFORE_HALF && s.get(i).kindOf == SIGN) {
                    first = first < 0 ? i : first;
                    signs++;
                }
            }
            if (signs < 2) {
                return;
            }
            int end = first;
            while (end < s.size() && s.get(end).place == BEFORE_HALF) {
                end++;
            }
            List<Shaping.Glyph> block = new ArrayList<>();
            int at = 0;
            for (Shaping.Glyph g : s.subList(first, end)) {
                at = g.kindOf == SIGN ? 0 : at + 1;
                block.add(at, g);
            }
            for (int i = first; i < end; i++) {
                s.set(i, block.get(i - first));
            }
        }

        private void moveVirama(List<Shaping.Glyph> s, int base) {
            for (int i = base + 1; i < s.size(); i++) {
                if (s.get(i).kindOf != VIRAMA) {
                    continue;
                }
                int last = s.size() - 1;
                while (last > i && s.get(last).kindOf != CONSONANT
                        && !(s.get(last).kindOf == VIRAMA && script.tag().equals("knd2"))) {
                    last--;
                }
                if (last > i && s.get(last).kindOf != VIRAMA) {
                    s.add(last, s.remove(i));
                }
                break;
            }
        }

        /** Marks have the place of what they are on, and a virama that of the letter it goes with. */
        private static void attach(List<Shaping.Glyph> s, int base) {
            int last = REPH;
            for (int i = 0; i < s.size(); i++) {
                Shaping.Glyph g = s.get(i);
                if (isJoiner(g) || g.kindOf == NUKTA || g.kindOf == VIRAMA || g.kindOf == MEDIAL) {
                    g.place = last;
                    if (g.kindOf == VIRAMA && last == BEFORE_HALF) { // it is not the sign's
                        for (int j = i - 1; j >= 0; j--) {
                            if (s.get(j).place != BEFORE_HALF) {
                                g.place = s.get(j).place;
                                break;
                            }
                        }
                    }
                } else if (g.place != LAST) {
                    last = g.place;
                }
            }
            int at = base;
            for (int i = base + 1; i < s.size(); i++) {
                if (s.get(i).kindOf == CONSONANT) {
                    for (int j = at + 1; j < i; j++) {
                        if (s.get(j).place < LAST) {
                            s.get(j).place = s.get(i).place;
                        }
                    }
                    at = i;
                } else if (isSignKind(s.get(i).kindOf)) {
                    at = i;
                }
            }
        }

        private static int findPref(List<Shaping.Glyph> s, int base) {
            for (int i = base + 1; i < s.size(); i++) {
                if ((s.get(i).mask & PREF_BIT) != 0) {
                    return i;
                }
            }
            return 0;
        }

        private static boolean isMade(Shaping.Glyph g) {
            return g.ligated && !g.multiplied;
        }

        private int findBase(List<Shaping.Glyph> s) {
            int n = s.size();
            int base = 0;
            while (base < n && s.get(base).place < BASE) {
                base++;
            }
            int pref = findPref(s, base);
            if (pref != 0 && !isMade(s.get(pref))) { // it was not made: that letter is the base
                base = pref;
                while (base < n && isVirama(s.get(base))) {
                    base++;
                }
                if (base < n) {
                    s.get(base).place = BASE;
                }
            }
            if (script.tag().equals("mlm2")) { // letters that did not take their form below
                int i = base + 1;
                while (i < n) {
                    while (i < n && isJoiner(s.get(i))) {
                        i++;
                    }
                    if (i == n || !isVirama(s.get(i))) {
                        break;
                    }
                    i++;
                    while (i < n && isJoiner(s.get(i))) {
                        i++;
                    }
                    if (i < n && s.get(i).kindOf == CONSONANT && !s.get(i).ligated && s.get(i).place == BELOW) {
                        base = i;
                        s.get(i).place = BASE;
                    }
                    i++;
                }
            }
            if (0 < base && base < n && s.get(base).place > BASE) {
                base--;
            }
            if (base == n && base > 0 && s.get(base - 1).kindOf == JOINER) {
                base--;
            }
            while (0 < base && base < n && (s.get(base).kindOf == NUKTA || isVirama(s.get(base)))) {
                base--;
            }
            return base;
        }

        @Override
        public List<Shaping.Glyph> finish(List<Shaping.Glyph> s, Shaping.Glyph before) {
            int n = s.size();
            for (Shaping.Glyph g : s) {
                if (g.ligated && g.multiplied && g.glyph == virama) { // a ligature the font took apart again
                    g.kindOf = VIRAMA;
                    g.ligated = false;
                    g.multiplied = false;
                }
            }
            int base = findBase(s);

            // Signs on the left go right after the last virama that shows, or before the base.
            if (n > 1 && base > 0) {
                int to = base == n ? Math.max(base - 2, 0) : base - 1;
                if (script.halfForms()) {
                    to = afterShown(s, to);
                }
                if (to > 0 && s.get(to).place != BEFORE_HALF) {
                    for (int i = to; i > 0; i--) {
                        if (s.get(i - 1).place == BEFORE_HALF) {
                            s.add(to, s.remove(i - 1));
                            if (i - 1 < base && base <= to) {
                                base--;
                            }
                            to--;
                        }
                    }
                }
            }

            if (n > 1 && s.get(0).place == REPH && (s.get(0).kindOf == REPHA) != isMade(s.get(0))) {
                int to = rephTarget(s, base);
                s.add(to, s.remove(0));
                if (0 < base && base <= to) {
                    base--;
                }
            }

            int pref = findPref(s, base);
            if (pref != 0 && isMade(s.get(pref))) {
                int to = base;
                if (script.halfForms()) {
                    while (to > 0 && !stops(s.get(to - 1))) {
                        to--;
                    }
                }
                if (to > 0 && isVirama(s.get(to - 1)) && isJoiner(s.get(to))) {
                    to++;
                }
                s.add(to, s.remove(pref));
            }

            if (s.get(0).place == BEFORE_HALF && (before == null || !isWordLetter(before))) {
                s.get(0).mask |= INIT_BIT; // a sign at the start of a word
            }
            return s;
        }

        /** The last virama that shows from {@code to} back, or the joiner after it; 0 without one. */
        private int afterShown(List<Shaping.Glyph> s, int to) {
            while (true) {
                while (to > 0 && !stops(s.get(to))) {
                    to--;
                }
                if (!isVirama(s.get(to)) || s.get(to).place == BEFORE_HALF) {
                    return 0;
                }
                int next = to + 1 < s.size() ? s.get(to + 1).kindOf : OTHER;
                if (next == JOINER && to > 0 && !script.tag().equals("sinh")) { // a half form that was asked for
                    to--;
                    continue;
                }
                return next == NON_JOINER ? to + 1 : to;
            }
        }

        private int rephTarget(List<Shaping.Glyph> s, int base) {
            int n = s.size();
            // After the first virama that shows, before the base.
            for (int i = 1; i < base; i++) {
                if (isVirama(s.get(i))) {
                    return i + 1 < base && isJoiner(s.get(i + 1)) ? i + 1 : i;
                }
            }
            if (script.reph() == AFTER_MAIN && base < n) {
                int to = base;
                while (to + 1 < n && s.get(to + 1).place <= AFTER_MAIN) {
                    to++;
                }
                return to;
            }
            if (script.reph() == AFTER_BELOW && base < n) {
                int to = base;
                while (to + 1 < n && s.get(to + 1).place != POST && s.get(to + 1).place != AFTER_POST
                        && s.get(to + 1).place != LAST) {
                    to++;
                }
                return to;
            }
            int to = n - 1;
            while (to > 0 && s.get(to).place == LAST) {
                to--;
            }
            if (isVirama(s.get(to))) { // not after the virama of a sign
                for (int i = base + 1; i < to; i++) {
                    if (isSignKind(s.get(i).kindOf)) {
                        return to - 1;
                    }
                }
            }
            return to;
        }
    }

    private static boolean isWordLetter(Shaping.Glyph g) {
        return g.kindOf != OTHER && g.kindOf != PLACEHOLDER || UnicodeText.bidiClass(g.character) == UnicodeText.L
                || UnicodeText.combiningClass(g.character) != 0;
    }
}
