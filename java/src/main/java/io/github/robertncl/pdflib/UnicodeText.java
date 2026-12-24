package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Character properties for shaping text, and the bidirectional algorithm.
 *
 * <p>The properties come from tables made from one version of the Unicode Character Database, so
 * they do not depend on the version of Java.
 *
 * <p>{@link #levels} is the Unicode Bidirectional Algorithm (UAX #9): rules P2 to P3, X1 to X10, W1
 * to W7, N0 to N2, I1 and I2. {@link #lineLevels} is rule L1 and {@link #visualRuns} rule L2. Each
 * takes time proportional to the text's length.
 */
final class UnicodeText {

    static final int L = 0;
    static final int R = 1;
    static final int AL = 2;
    static final int EN = 3;
    static final int ES = 4;
    static final int ET = 5;
    static final int AN = 6;
    static final int CS = 7;
    static final int NSM = 8;
    static final int BN = 9;
    static final int B = 10;
    static final int S = 11;
    static final int WS = 12;
    static final int ON = 13;
    static final int LRE = 14;
    static final int LRO = 15;
    static final int RLE = 16;
    static final int RLO = 17;
    static final int PDF = 18;
    static final int LRI = 19;
    static final int RLI = 20;
    static final int FSI = 21;
    static final int PDI = 22;

    // Joining types.
    static final int RIGHT = 1;
    static final int LEFT = 2;
    static final int DUAL = 3;
    static final int CAUSING = 4;
    static final int TRANSPARENT = 5;

    private static final int MAX_DEPTH = 125;
    private static final int MAX_BRACKETS = 63;

    private static final Runs BIDI = new Runs(UnicodeTables.BIDI);
    private static final Runs JOINING = new Runs(UnicodeTables.JOINING);
    private static final Runs COMBINING = new Runs(UnicodeTables.COMBINING);
    private static final Runs SCRIPTS = new Runs(UnicodeTables.SCRIPTS);
    private static final Runs SYLLABIC = new Runs(UnicodeTables.SYLLABIC);
    private static final Runs PLACES = new Runs(UnicodeTables.PLACES);
    private static final String[] TAGS = UnicodeTables.SCRIPT_TAGS.split(",");
    private static final Map<Integer, Integer> MIRRORS = new HashMap<>();
    private static final Set<Integer> OPENING = new HashSet<>();
    private static final Set<Integer> CLOSING = new HashSet<>();
    private static final Map<Long, Integer> COMPOSED = new HashMap<>();
    private static final Map<Integer, int[]> DECOMPOSED = new HashMap<>();
    private static final Map<Integer, int[]> SPLITS = new HashMap<>();

    static {
        int[] pairs = numbers(UnicodeTables.MIRRORS);
        for (int i = 0; i < pairs.length; i += 2) {
            MIRRORS.put(pairs[i], pairs[i + 1]);
            MIRRORS.put(pairs[i + 1], pairs[i]);
        }
        for (int c : numbers(UnicodeTables.OPENING)) {
            OPENING.add(c);
            CLOSING.add(MIRRORS.get(c));
        }
        int[] parts = numbers(UnicodeTables.COMPOSITIONS);
        for (int i = 0; i < parts.length; i += 3) {
            COMPOSED.put((long) parts[i] << 32 | parts[i + 1], parts[i + 2]);
            DECOMPOSED.put(parts[i + 2], new int[] {parts[i], parts[i + 1]});
        }
        parts = numbers(UnicodeTables.SPLITS);
        for (int i = 0; i < parts.length; i += 3) {
            SPLITS.put(parts[i], new int[] {parts[i + 1], parts[i + 2]});
        }
    }

    private UnicodeText() {
    }

    private static int[] numbers(String table) {
        return Arrays.stream(table.split(" ")).mapToInt(n -> Integer.parseInt(n, 16)).toArray();
    }

    /** A property given as runs of characters with the same value. */
    private static final class Runs {
        private final int[] starts;
        private final int[] ends;
        private final int[] values;

        Runs(String table) {
            int[] numbers = numbers(table);
            int count = numbers.length / 3;
            starts = new int[count];
            ends = new int[count];
            values = new int[count];
            int at = 0;
            for (int i = 0; i < count; i++) {
                at += numbers[3 * i];
                starts[i] = at;
                at += numbers[3 * i + 1] + 1;
                ends[i] = at;
                values[i] = numbers[3 * i + 2];
            }
        }

        int of(int c) {
            int k = Arrays.binarySearch(starts, c);
            if (k < 0) {
                k = -k - 2;
            }
            return k >= 0 && c < ends[k] ? values[k] : 0;
        }
    }

    static int bidiClass(int c) {
        return BIDI.of(c);
    }

    static int joiningType(int c) {
        return JOINING.of(c);
    }

    static int combiningClass(int c) {
        return COMBINING.of(c);
    }

    /** What a character is in a syllable, for scripts written in them: see {@link Syllables}. */
    static int syllabic(int c) {
        return SYLLABIC.of(c);
    }

    /** The side of its letter a sign goes on, for scripts written in syllables: see {@link Syllables}. */
    static int side(int c) {
        return PLACES.of(c);
    }

    /**
     * The OpenType tag of a character's script; {@code zyyy} for common characters and {@code zinh}
     * for those that take the script of the one before.
     */
    static String scriptTag(int c) {
        return TAGS[SCRIPTS.of(c)];
    }

    /** The character that mirrors {@code c}, or {@code c}. */
    static int mirror(int c) {
        return MIRRORS.getOrDefault(c, c);
    }

    /** The character that is {@code letter} with {@code mark}, or 0. */
    static int compose(int letter, int mark) {
        return COMPOSED.getOrDefault((long) letter << 32 | mark, 0);
    }

    /** The letter and the mark that make up {@code c}, or null if it is not made so. */
    static int[] decompose(int c) {
        return DECOMPOSED.get(c);
    }

    /**
     * The two signs that make up a vowel sign, or the letter and nukta of a letter that is always
     * written so; or null.
     */
    static int[] split(int c) {
        return SPLITS.get(c);
    }

    /** Whether {@code c} only controls the layout, and is never seen itself. */
    static boolean isIgnorable(int c) {
        return 0x200B <= c && c <= 0x200F || 0x202A <= c && c <= 0x202E || 0x2060 <= c && c <= 0x206F || c == 0x034F
                || c == 0x061C || 0x180B <= c && c <= 0x180F || 0xFE00 <= c && c <= 0xFE0F || c == 0xFEFF
                || 0xE0100 <= c && c <= 0xE01EF;
    }

    /**
     * Whether drawing {@code text} takes more than one glyph after another, left to right: it has
     * letters written right to left, joined or in syllables, or combining marks.
     */
    static boolean isComplex(String text) {
        return text.codePoints().anyMatch(c -> {
            if (c < 0x300) {
                return false;
            }
            int t = bidiClass(c);
            int j = joiningType(c);
            return t == R || t == AL || t == AN || t == RLE || t == RLO || t == RLI || RIGHT <= j && j <= DUAL
                    || combiningClass(c) != 0 || 0x900 <= c && c < 0x2000 && syllabic(c) != 0;
        });
    }

    /** The level of each character of a paragraph, and the paragraph's own. */
    record Levels(int[] levels, int base) {
    }

    private static boolean isIsolate(int t) {
        return t == LRI || t == RLI || t == FSI;
    }

    private static boolean isStrong(int t) {
        return t == L || t == R || t == AL;
    }

    private static boolean hasDirection(int t) {
        return t == L || t == R || t == EN || t == AN;
    }

    /** Rules P2 and P3: 1 if the first strong character is right to left; 0 without one. */
    private static int paragraphLevel(int[] types) {
        int depth = 0;
        for (int t : types) {
            if (isIsolate(t)) {
                depth++;
            } else if (t == PDI) {
                depth = Math.max(depth - 1, 0);
            } else if (depth == 0 && isStrong(t)) {
                return t == L ? 0 : 1;
            }
        }
        return 0;
    }

    private record State(int level, int override, boolean isolate) {
    }

    /**
     * The embedding level of each character of a paragraph, and the paragraph's level:
     * {@code base}, or from its first strong character when that is -1.
     */
    static Levels levels(int[] chars, int base) {
        int n = chars.length;
        int[] original = new int[n];
        for (int i = 0; i < n; i++) {
            original[i] = bidiClass(chars[i]);
        }
        if (base < 0) {
            base = paragraphLevel(original);
        }
        int[] types = original.clone();
        int[] result = new int[n];
        Arrays.fill(result, base);
        boolean[] removed = new boolean[n];

        // First strong direction inside each FSI, up to its PDI, from the end in one pass.
        int[] firstStrong = new int[n];
        if (Arrays.stream(original).anyMatch(t -> t == FSI)) {
            int[] stack = new int[n + 1]; // the first strong direction from here on, at each depth of isolates
            int top = 0;
            stack[0] = -1;
            for (int i = n - 1; i >= 0; i--) {
                int t = original[i];
                if (t == PDI) {
                    stack[++top] = -1;
                } else if (isIsolate(t)) {
                    if (top > 0) {
                        firstStrong[i] = stack[top--];
                    } else { // an isolate that is not closed goes to the end
                        firstStrong[i] = stack[0];
                        stack[0] = -1;
                    }
                } else if (isStrong(t)) {
                    stack[top] = t == L ? 0 : 1;
                }
            }
        }

        // X1 to X8
        ArrayDeque<State> states = new ArrayDeque<>();
        states.push(new State(base, -1, false));
        int overflowIsolates = 0;
        int overflowEmbeddings = 0;
        int validIsolates = 0;
        int[] partner = new int[n]; // isolate initiator -> its PDI, or -1
        Arrays.fill(partner, -1);
        boolean[] follows = new boolean[n]; // the PDIs among those
        ArrayDeque<Integer> initiators = new ArrayDeque<>();
        for (int i = 0; i < n; i++) {
            int t = original[i];
            State state = states.peek();
            int level = state.level();
            if (t == RLE || t == LRE || t == RLO || t == LRO) {
                result[i] = level;
                removed[i] = true;
                int next = t == RLE || t == RLO ? (level + 1) | 1 : (level + 2) & ~1;
                if (next <= MAX_DEPTH && overflowIsolates == 0 && overflowEmbeddings == 0) {
                    states.push(new State(next, t == RLO ? R : t == LRO ? L : -1, false));
                } else if (overflowIsolates == 0) {
                    overflowEmbeddings++;
                }
            } else if (isIsolate(t)) {
                result[i] = level;
                if (state.override() >= 0) {
                    types[i] = state.override();
                }
                boolean right = t == RLI || t == FSI && firstStrong[i] == 1;
                int next = right ? (level + 1) | 1 : (level + 2) & ~1;
                if (next <= MAX_DEPTH && overflowIsolates == 0 && overflowEmbeddings == 0) {
                    validIsolates++;
                    states.push(new State(next, -1, true));
                    initiators.push(i);
                } else {
                    overflowIsolates++;
                }
            } else if (t == PDI) {
                if (overflowIsolates > 0) {
                    overflowIsolates--;
                } else if (validIsolates > 0) {
                    overflowEmbeddings = 0;
                    while (!states.peek().isolate()) {
                        states.pop();
                    }
                    states.pop();
                    validIsolates--;
                    partner[initiators.pop()] = i;
                    follows[i] = true;
                }
                state = states.peek();
                result[i] = state.level();
                if (state.override() >= 0) {
                    types[i] = state.override();
                }
            } else if (t == PDF) {
                result[i] = level;
                removed[i] = true;
                if (overflowIsolates == 0) {
                    if (overflowEmbeddings > 0) {
                        overflowEmbeddings--;
                    } else if (!state.isolate() && states.size() > 1) {
                        states.pop();
                    }
                }
            } else if (t == B) {
                result[i] = base;
            } else if (t == BN) {
                result[i] = level;
                removed[i] = true;
            } else {
                result[i] = level;
                if (state.override() >= 0) {
                    types[i] = state.override();
                }
            }
        }

        // X10: level runs, joined into isolating run sequences.
        int[] kept = new int[n];
        int count = 0;
        int[] starts = new int[n + 1]; // of each run, in kept
        int runs = 0;
        int[] runAt = new int[n]; // the run that starts with a character, or -1
        Arrays.fill(runAt, -1);
        for (int i = 0; i < n; i++) {
            if (removed[i]) {
                continue;
            }
            if (count == 0 || result[kept[count - 1]] != result[i]) {
                runAt[i] = runs;
                starts[runs++] = count;
            }
            kept[count++] = i;
        }
        starts[runs] = count;
        int[] explicit = result.clone();
        int[] sequence = new int[count];
        for (int k = 0; k < runs; k++) {
            int first = kept[starts[k]];
            if (follows[first]) {
                continue; // it continues a sequence that started before
            }
            int length = starts[k + 1] - starts[k];
            System.arraycopy(kept, starts[k], sequence, 0, length);
            int last = k;
            while (partner[sequence[length - 1]] >= 0 && runAt[partner[sequence[length - 1]]] >= 0) {
                last = runAt[partner[sequence[length - 1]]];
                System.arraycopy(kept, starts[last], sequence, length, starts[last + 1] - starts[last]);
                length += starts[last + 1] - starts[last];
            }
            int level = explicit[first];
            int before = k > 0 ? explicit[kept[starts[k] - 1]] : base;
            int after = isIsolate(original[sequence[length - 1]]) || last + 1 == runs ? base
                    : explicit[kept[starts[last + 1]]];
            resolve(chars, original, types, result, Arrays.copyOf(sequence, length), level,
                    (Math.max(level, before) & 1) != 0 ? R : L, (Math.max(level, after) & 1) != 0 ? R : L);
        }

        // Characters X9 removes take the level of the one before.
        for (int i = 0; i < n; i++) {
            if (removed[i]) {
                result[i] = i > 0 ? result[i - 1] : base;
            }
        }
        return new Levels(result, base);
    }

    /** Rules W1 to I2 for one isolating run sequence, the characters {@code at}. */
    private static void resolve(int[] chars, int[] original, int[] types, int[] result, int[] at, int level, int sos,
            int eos) {
        int n = at.length;
        int[] seq = new int[n];
        // W1 to W3
        int previous = sos;
        int strong = sos;
        for (int i = 0; i < n; i++) {
            int t = types[at[i]];
            if (t == NSM) {
                t = isIsolate(previous) || previous == PDI ? ON : previous;
            }
            previous = t;
            if (isStrong(t)) {
                strong = t;
            } else if (t == EN && strong == AL) {
                t = AN;
            }
            seq[i] = t;
        }
        for (int i = 0; i < n; i++) {
            if (seq[i] == AL) {
                seq[i] = R;
            }
        }
        // W4
        for (int i = 1; i < n - 1; i++) {
            if ((seq[i] == ES || seq[i] == CS) && seq[i - 1] == seq[i + 1]
                    && (seq[i - 1] == EN || seq[i] == CS && seq[i - 1] == AN)) {
                seq[i] = seq[i - 1];
            }
        }
        // W5 to W7
        for (int i = 0; i < n; ) {
            if (seq[i] != ET) {
                i++;
                continue;
            }
            int end = i;
            while (end < n && seq[end] == ET) {
                end++;
            }
            boolean number = i > 0 && seq[i - 1] == EN || end < n && seq[end] == EN;
            Arrays.fill(seq, i, end, number ? EN : ON);
            i = end;
        }
        strong = sos;
        for (int i = 0; i < n; i++) {
            int t = seq[i];
            if (t == ES || t == CS) {
                seq[i] = ON;
            } else if (t == L || t == R) {
                strong = t;
            } else if (t == EN && strong == L) {
                seq[i] = L;
            }
        }
        int direction = (level & 1) != 0 ? R : L;
        brackets(chars, original, seq, at, direction, sos);
        // N1 and N2
        int before = sos;
        for (int i = 0; i < n; ) {
            if (hasDirection(seq[i])) {
                before = seq[i] == L ? L : R;
                i++;
                continue;
            }
            int end = i;
            while (end < n && !hasDirection(seq[end])) {
                end++;
            }
            int after = end == n ? eos : seq[end] == L ? L : R;
            Arrays.fill(seq, i, end, before == after ? before : direction);
            i = end;
        }
        // I1 and I2
        for (int i = 0; i < n; i++) {
            int t = seq[i];
            result[at[i]] = level + ((level & 1) != 0 ? t != R ? 1 : 0 : t == L ? 0 : t == R ? 1 : 2);
        }
    }

    /** Rule N0: paired brackets take the direction of what is in or before them. */
    private static void brackets(int[] chars, int[] original, int[] seq, int[] at, int direction, int sos) {
        int[][] stack = new int[MAX_BRACKETS][];
        int top = 0;
        List<int[]> pairs = new ArrayList<>();
        for (int i = 0; i < at.length; i++) {
            if (seq[i] != ON) {
                continue;
            }
            int c = chars[at[i]];
            if (OPENING.contains(c)) {
                if (top == MAX_BRACKETS) {
                    return; // too deep: no brackets are paired
                }
                stack[top++] = new int[] {same(mirror(c)), i};
            } else if (CLOSING.contains(c)) {
                c = same(c);
                for (int depth = top - 1; depth >= 0; depth--) {
                    if (stack[depth][0] == c) {
                        pairs.add(new int[] {stack[depth][1], i});
                        top = depth;
                        break;
                    }
                }
            }
        }
        pairs.sort((a, b) -> Integer.compare(a[0], b[0]));
        int before = sos;
        int seen = 0;
        for (int[] pair : pairs) {
            for (; seen < pair[0]; seen++) { // the last strong type before it; what is there does not change any more
                if (hasDirection(seq[seen])) {
                    before = seq[seen] == L ? L : R;
                }
            }
            int found = -1;
            for (int i = pair[0] + 1; i < pair[1]; i++) {
                if (hasDirection(seq[i])) {
                    found = seq[i] == L ? L : R;
                    if (found == direction) {
                        break;
                    }
                }
            }
            if (found < 0) {
                continue;
            }
            if (found != direction) {
                found = before != direction ? before : direction;
            }
            for (int bracket : pair) {
                seq[bracket] = found;
                for (int i = bracket + 1; i < at.length && original[at[i]] == NSM; i++) { // marks go with it
                    seq[i] = found;
                }
            }
        }
    }

    /** The angle brackets that are canonically equivalent, as one. */
    private static int same(int c) {
        return c == 0x232A ? 0x3009 : c;
    }

    /** Rule L1: separators, and spaces before them or at the end of the line, have the paragraph's level. */
    static int[] lineLevels(int[] chars, int[] levels, int base) {
        int[] out = levels.clone();
        boolean reset = true;
        for (int i = chars.length - 1; i >= 0; i--) {
            int t = bidiClass(chars[i]);
            if (t == B || t == S) {
                reset = true;
            } else if (!(t == WS || t == BN || LRE <= t && t <= PDI)) {
                reset = false;
            }
            if (reset) {
                out[i] = base;
            }
        }
        return out;
    }

    /** Rule L2: runs of one level as {start, end, level}, from left to right. */
    static List<int[]> visualRuns(int[] levels) {
        List<int[]> runs = new ArrayList<>();
        int start = 0;
        for (int i = 1; i <= levels.length; i++) {
            if (i == levels.length || levels[i] != levels[start]) {
                runs.add(new int[] {start, i, levels[start]});
                start = i;
            }
        }
        reorder(runs);
        return runs;
    }

    /** Whether {@code text} has letters written right to left. */
    static boolean isRtl(String text) {
        return text.codePoints().anyMatch(c -> c >= 0x590 && (bidiClass(c) == R || bidiClass(c) == AL));
    }

    /**
     * Whether {@code text} has only marks, which are drawn over a letter; those of scripts written in
     * syllables may take room of their own.
     */
    static boolean isMarks(String text) {
        return text.codePoints().allMatch(c -> c >= 0x300 && bidiClass(c) == NSM && syllabic(c) == 0);
    }

    /** Whether {@code c} follows a letter in a script written in syllables, so that no word starts with it. */
    static boolean isSign(int c) {
        int kind = syllabic(c);
        return 3 <= kind && kind <= 8 && side(c) != 1 || 13 <= kind && kind <= 15 || kind == 17 || kind == 19;
    }

    /** {@code text}, in the order it is read, as it is seen from left to right. */
    static String toVisual(String text) {
        if (!isRtl(text)) {
            return text;
        }
        int[] chars = text.codePoints().toArray();
        Levels found = levels(chars, -1);
        return turned(chars, lineLevels(chars, found.levels(), found.base()));
    }

    /**
     * A line of {@code text} as seen from left to right, in the order it is read: undoes
     * {@link #toVisual}, but for rare mixtures of directions. The line has the direction that most
     * of its letters have.
     */
    static String toLogical(String text) {
        if (!isRtl(text)) {
            return text;
        }
        int[] chars = text.codePoints().toArray();
        int n = chars.length;
        int balance = 0;
        for (int c : chars) {
            int t = bidiClass(c);
            balance += t == R || t == AL ? 1 : t == L ? -1 : 0;
        }
        if (balance <= 0) {
            // Marks are seen before the letter they are on, so they go by that letter here.
            int[] letters = chars.clone();
            for (int i = n - 2; i >= 0; i--) {
                int after = bidiClass(letters[i + 1]);
                if (bidiClass(letters[i]) == NSM && (after == R || after == AL)) {
                    letters[i] = letters[i + 1];
                }
            }
            Levels found = levels(letters, 0);
            return turned(chars, lineLevels(letters, found.levels(), found.base()));
        }
        // From right to left everything is in order except numbers and left-to-right words.
        int[] reversed = new int[n];
        for (int i = 0; i < n; i++) {
            reversed[i] = mirror(chars[n - 1 - i]);
        }
        Levels found = levels(reversed, 1);
        int[] line = lineLevels(reversed, found.levels(), found.base());
        for (int i = 0; i < n; i++) {
            line[i]--;
        }
        return turned(reversed, line);
    }

    private static String turned(int[] chars, int[] levels) {
        StringBuilder out = new StringBuilder();
        for (int[] run : visualRuns(levels)) {
            if ((run[2] & 1) != 0) {
                for (int i = run[1] - 1; i >= run[0]; i--) {
                    out.appendCodePoint(mirror(chars[i]));
                }
            } else {
                out.append(new String(chars, run[0], run[1] - run[0]));
            }
        }
        return out.toString();
    }

    /** 1 if the first letter of {@code text} is written right to left, 0 if left to right, -1 without letters. */
    static int direction(String text) {
        for (int i = 0; i < text.length(); i += Character.charCount(text.codePointAt(i))) {
            int t = bidiClass(text.codePointAt(i));
            if (t == L || t == R || t == AL) {
                return t == L ? 0 : 1;
            }
        }
        return -1;
    }

    /** Reorders runs, {start, end, level}, from logical to visual order (rule L2). */
    static void reorder(List<int[]> runs) {
        int top = -1;
        int odd = Integer.MAX_VALUE;
        for (int[] run : runs) {
            top = Math.max(top, run[2]);
            if ((run[2] & 1) != 0) {
                odd = Math.min(odd, run[2]);
            }
        }
        for (int level = top; level >= odd; level--) {
            for (int i = 0; i < runs.size(); ) {
                if (runs.get(i)[2] < level) {
                    i++;
                    continue;
                }
                int end = i;
                while (end < runs.size() && runs.get(end)[2] >= level) {
                    end++;
                }
                Collections.reverse(runs.subList(i, end));
                i = end;
            }
        }
    }
}
