namespace PdfLib;

/// <summary>Character properties for shaping text, and the bidirectional algorithm. The properties come from
/// tables made from one version of the Unicode Character Database, so they do not depend on the version of
/// .NET. <see cref="Levels"/> is the Unicode Bidirectional Algorithm (UAX #9): rules P2 to P3, X1 to X10, W1 to W7, N0
/// to N2, I1 and I2. <see cref="LineLevels"/> is rule L1 and <see cref="VisualRuns"/> rule L2. Each takes time proportional
/// to the text's length.</summary>
internal static class UnicodeText
{
    internal const int Ltr = 0;
    internal const int Rtl = 1;
    internal const int AL = 2;
    internal const int EN = 3;
    internal const int ES = 4;
    internal const int ET = 5;
    internal const int AN = 6;
    internal const int CS = 7;
    internal const int NSM = 8;
    internal const int BN = 9;
    internal const int B = 10;
    internal const int S = 11;
    internal const int WS = 12;
    internal const int ON = 13;
    internal const int LRE = 14;
    internal const int LRO = 15;
    internal const int RLE = 16;
    internal const int RLO = 17;
    internal const int PDF = 18;
    internal const int LRI = 19;
    internal const int RLI = 20;
    internal const int FSI = 21;
    internal const int PDI = 22;

    // Joining types.
    internal const int JoinsRight = 1;
    internal const int JoinsLeft = 2;
    internal const int JoinsBoth = 3;
    internal const int JoinsAlways = 4;
    internal const int Transparent = 5;

    private const int MaxDepth = 125;
    private const int MaxBrackets = 63;

    private static readonly Runs BidiRuns = new Runs(UnicodeTables.Bidi);
    private static readonly Runs JoiningRuns = new Runs(UnicodeTables.Joining);
    private static readonly Runs CombiningRuns = new Runs(UnicodeTables.Combining);
    private static readonly Runs ScriptRuns = new Runs(UnicodeTables.Scripts);
    private static readonly string[] Tags = UnicodeTables.ScriptTags.Split(',');
    private static readonly Dictionary<int, int> Mirrors = new();
    private static readonly HashSet<int> Opening = new();
    private static readonly HashSet<int> Closing = new();
    private static readonly Dictionary<(int, int), int> Composed = new();
    private static readonly Dictionary<int, int[]> Decomposed = new();
    private static readonly Dictionary<int, int[]> Splits = new();
    private static readonly Runs SyllabicRuns = new Runs(UnicodeTables.Syllabic);
    private static readonly Runs PlaceRuns = new Runs(UnicodeTables.Places);

    static UnicodeText()
    {
        int[] pairs = Numbers(UnicodeTables.Mirrors);
        for (int i = 0; i < pairs.Length; i += 2)
        {
            Mirrors[pairs[i]] = pairs[i + 1];
            Mirrors[pairs[i + 1]] = pairs[i];
        }
        foreach (int c in Numbers(UnicodeTables.Opening))
        {
            Opening.Add(c);
            Closing.Add(Mirrors[c]);
        }
        int[] parts = Numbers(UnicodeTables.Compositions);
        for (int i = 0; i < parts.Length; i += 3)
        {
            Composed[(parts[i], parts[i + 1])] = parts[i + 2];
            Decomposed[parts[i + 2]] = new[] { parts[i], parts[i + 1] };
        }
        parts = Numbers(UnicodeTables.Splits);
        for (int i = 0; i < parts.Length; i += 3)
        {
            Splits[parts[i]] = new[] { parts[i + 1], parts[i + 2] };
        }
    }

    private static int[] Numbers(string table) => table.Split(' ').Select(n => Convert.ToInt32(n, 16)).ToArray();

    /// <summary>The characters of <paramref name="text"/>, not in halves.</summary>
    internal static int[] CodePoints(string text) => text.EnumerateRunes().Select(r => r.Value).ToArray();

    /// <summary>A character as a string.</summary>
    internal static string ToText(int c) => new System.Text.Rune(c).ToString();

    /// <summary>A property given as runs of characters with the same value.</summary>
    private sealed class Runs
    {
        private readonly int[] _starts;
        private readonly int[] _ends;
        private readonly int[] _values;

        public Runs(string table)
        {
            int[] numbers = Numbers(table);
            int count = numbers.Length / 3;
            _starts = new int[count];
            _ends = new int[count];
            _values = new int[count];
            int at = 0;
            for (int i = 0; i < count; i++)
            {
                at += numbers[3 * i];
                _starts[i] = at;
                at += numbers[3 * i + 1] + 1;
                _ends[i] = at;
                _values[i] = numbers[3 * i + 2];
            }
        }

        public int Of(int c)
        {
            int k = Array.BinarySearch(_starts, c);
            if (k < 0)
            {
                k = -k - 2;
            }
            return k >= 0 && c < _ends[k] ? _values[k] : 0;
        }
    }

    internal static int BidiClass(int c)
    {
        return BidiRuns.Of(c);
    }

    internal static int JoiningType(int c)
    {
        return JoiningRuns.Of(c);
    }

    internal static int CombiningClass(int c)
    {
        return CombiningRuns.Of(c);
    }

    /// <summary>What a character is in a syllable, for scripts written in them: see <see cref="Syllables"/>.</summary>
    internal static int Syllabic(int c) => SyllabicRuns.Of(c);

    /// <summary>The side of its letter a sign goes on, for scripts written in syllables: see
    /// <see cref="Syllables"/>.</summary>
    internal static int Side(int c) => PlaceRuns.Of(c);

    /// <summary>The two signs that make up a vowel sign, or the letter and nukta of a letter that is always written
    /// so; or null.</summary>
    internal static int[]? Split(int c) => Splits.GetValueOrDefault(c);

    /// <summary>The OpenType tag of a character's script; <c>zyyy</c> for common characters and <c>zinh</c> for
    /// those that take the script of the one before.</summary>
    internal static string ScriptTag(int c)
    {
        return Tags[ScriptRuns.Of(c)];
    }

    /// <summary>The character that mirrors <c>c</c>, or <c>c</c>.</summary>
    internal static int Mirror(int c)
    {
        return Mirrors.GetValueOrDefault(c, c);
    }

    /// <summary>The character that is <c>letter</c> with <c>mark</c>, or 0.</summary>
    internal static int Compose(int letter, int mark)
    {
        return Composed.GetValueOrDefault((letter, mark));
    }

    /// <summary>The letter and the mark that make up <c>c</c>, or null if it is not made so.</summary>
    internal static int[]? Decompose(int c)
    {
        return Decomposed.GetValueOrDefault(c);
    }

    /// <summary>Whether <c>c</c> only controls the layout, and is never seen itself.</summary>
    internal static bool IsIgnorable(int c)
    {
        return 0x200B <= c && c <= 0x200F || 0x202A <= c && c <= 0x202E || 0x2060 <= c && c <= 0x206F || c == 0x034F
                || c == 0x061C || 0x180B <= c && c <= 0x180F || 0xFE00 <= c && c <= 0xFE0F || c == 0xFEFF
                || 0xE0100 <= c && c <= 0xE01EF;
    }

    /// <summary>Whether drawing <c>text</c> takes more than one glyph after another, left to right: it has
    /// letters written right to left, joined or in syllables, or combining marks.</summary>
    internal static bool IsComplex(string text)
    {
        return CodePoints(text).Any(c =>
        {
            if (c < 0x300)
            {
                return false;
            }
            int t = BidiClass(c);
            int j = JoiningType(c);
            return t == Rtl || t == AL || t == AN || t == RLE || t == RLO || t == RLI || JoinsRight <= j && j <= JoinsBoth
                    || CombiningClass(c) != 0 || 0x900 <= c && c < 0x2000 && Syllabic(c) != 0;
        });
    }

    private static bool IsIsolate(int t)
    {
        return t == LRI || t == RLI || t == FSI;
    }

    private static bool IsStrong(int t)
    {
        return t == Ltr || t == Rtl || t == AL;
    }

    private static bool HasDirection(int t)
    {
        return t == Ltr || t == Rtl || t == EN || t == AN;
    }

    /// <summary>Rules P2 and P3: 1 if the first strong character is right to left; 0 without one.</summary>
    private static int ParagraphLevel(int[] types)
    {
        int depth = 0;
        foreach (int t in types)
        {
            if (IsIsolate(t))
            {
                depth++;
            }
            else if (t == PDI)
            {
                depth = Math.Max(depth - 1, 0);
            }
            else if (depth == 0 && IsStrong(t))
            {
                return t == Ltr ? 0 : 1;
            }
        }
        return 0;
    }

    private sealed record State(int Level, int Override, bool Isolate);

    /// <summary>The embedding level of each character of a paragraph, and the paragraph's level: <c>base</c>,
    /// or from its first strong character when that is -1.</summary>
    internal static (int[] Levels, int Base) Levels(int[] chars, int baseLevel)
    {
        int n = chars.Length;
        int[] original = new int[n];
        for (int i = 0; i < n; i++)
        {
            original[i] = BidiClass(chars[i]);
        }
        if (baseLevel < 0)
        {
            baseLevel = ParagraphLevel(original);
        }
        int[] types = (int[])original.Clone();
        int[] result = new int[n];
        Array.Fill(result, baseLevel);
        bool[] removed = new bool[n];

        // First strong direction inside each FSI, up to its PDI, from the end in one pass.
        int[] firstStrong = new int[n];
        if (original.Contains(FSI))
        {
            int[] stack = new int[n + 1]; // the first strong direction from here on, at each depth of isolates
            int top = 0;
            stack[0] = -1;
            for (int i = n - 1; i >= 0; i--)
            {
                int t = original[i];
                if (t == PDI)
                {
                    stack[++top] = -1;
                }
                else if (IsIsolate(t))
                {
                    if (top > 0)
                    {
                        firstStrong[i] = stack[top--];
                    }
                    else // an isolate that is not closed goes to the end
                    {
                        firstStrong[i] = stack[0];
                        stack[0] = -1;
                    }
                }
                else if (IsStrong(t))
                {
                    stack[top] = t == Ltr ? 0 : 1;
                }
            }
        }

        // X1 to X8
        var states = new Stack<State>();
        states.Push(new State(baseLevel, -1, false));
        int overflowIsolates = 0;
        int overflowEmbeddings = 0;
        int validIsolates = 0;
        int[] partner = new int[n]; // isolate initiator -> its PDI, or -1
        Array.Fill(partner, -1);
        bool[] follows = new bool[n]; // the PDIs among those
        var initiators = new Stack<int>();
        for (int i = 0; i < n; i++)
        {
            int t = original[i];
            State state = states.Peek();
            int level = state.Level;
            if (t == RLE || t == LRE || t == RLO || t == LRO)
            {
                result[i] = level;
                removed[i] = true;
                int next = t == RLE || t == RLO ? (level + 1) | 1 : (level + 2) & ~1;
                if (next <= MaxDepth && overflowIsolates == 0 && overflowEmbeddings == 0)
                {
                    states.Push(new State(next, t == RLO ? Rtl : t == LRO ? Ltr : -1, false));
                }
                else if (overflowIsolates == 0)
                {
                    overflowEmbeddings++;
                }
            }
            else if (IsIsolate(t))
            {
                result[i] = level;
                if (state.Override >= 0)
                {
                    types[i] = state.Override;
                }
                bool right = t == RLI || t == FSI && firstStrong[i] == 1;
                int next = right ? (level + 1) | 1 : (level + 2) & ~1;
                if (next <= MaxDepth && overflowIsolates == 0 && overflowEmbeddings == 0)
                {
                    validIsolates++;
                    states.Push(new State(next, -1, true));
                    initiators.Push(i);
                }
                else
                {
                    overflowIsolates++;
                }
            }
            else if (t == PDI)
            {
                if (overflowIsolates > 0)
                {
                    overflowIsolates--;
                }
                else if (validIsolates > 0)
                {
                    overflowEmbeddings = 0;
                    while (!states.Peek().Isolate)
                    {
                        states.Pop();
                    }
                    states.Pop();
                    validIsolates--;
                    partner[initiators.Pop()] = i;
                    follows[i] = true;
                }
                state = states.Peek();
                result[i] = state.Level;
                if (state.Override >= 0)
                {
                    types[i] = state.Override;
                }
            }
            else if (t == PDF)
            {
                result[i] = level;
                removed[i] = true;
                if (overflowIsolates == 0)
                {
                    if (overflowEmbeddings > 0)
                    {
                        overflowEmbeddings--;
                    }
                    else if (!state.Isolate && states.Count > 1)
                    {
                        states.Pop();
                    }
                }
            }
            else if (t == B)
            {
                result[i] = baseLevel;
            }
            else if (t == BN)
            {
                result[i] = level;
                removed[i] = true;
            }
            else
            {
                result[i] = level;
                if (state.Override >= 0)
                {
                    types[i] = state.Override;
                }
            }
        }

        // X10: level runs, joined into isolating run sequences.
        int[] kept = new int[n];
        int count = 0;
        int[] starts = new int[n + 1]; // of each run, in kept
        int runs = 0;
        int[] runAt = new int[n]; // the run that starts with a character, or -1
        Array.Fill(runAt, -1);
        for (int i = 0; i < n; i++)
        {
            if (removed[i])
            {
                continue;
            }
            if (count == 0 || result[kept[count - 1]] != result[i])
            {
                runAt[i] = runs;
                starts[runs++] = count;
            }
            kept[count++] = i;
        }
        starts[runs] = count;
        int[] given = (int[])result.Clone();
        int[] sequence = new int[count];
        for (int k = 0; k < runs; k++)
        {
            int first = kept[starts[k]];
            if (follows[first])
            {
                continue; // it continues a sequence that started before
            }
            int length = starts[k + 1] - starts[k];
            Array.Copy(kept, starts[k], sequence, 0, length);
            int last = k;
            while (partner[sequence[length - 1]] >= 0 && runAt[partner[sequence[length - 1]]] >= 0)
            {
                last = runAt[partner[sequence[length - 1]]];
                Array.Copy(kept, starts[last], sequence, length, starts[last + 1] - starts[last]);
                length += starts[last + 1] - starts[last];
            }
            int level = given[first];
            int before = k > 0 ? given[kept[starts[k] - 1]] : baseLevel;
            int after = IsIsolate(original[sequence[length - 1]]) || last + 1 == runs ? baseLevel
                    : given[kept[starts[last + 1]]];
            Resolve(chars, original, types, result, sequence[..length], level,
                    (Math.Max(level, before) & 1) != 0 ? Rtl : Ltr, (Math.Max(level, after) & 1) != 0 ? Rtl : Ltr);
        }

        // Characters X9 removes take the level of the one before.
        for (int i = 0; i < n; i++)
        {
            if (removed[i])
            {
                result[i] = i > 0 ? result[i - 1] : baseLevel;
            }
        }
        return (result, baseLevel);
    }

    /// <summary>Rules W1 to I2 for one isolating run sequence, the characters <c>at</c>.</summary>
    private static void Resolve(int[] chars, int[] original, int[] types, int[] result, int[] at, int level, int sos,
            int eos)
    {
        int n = at.Length;
        int[] seq = new int[n];
        // W1 to W3
        int previous = sos;
        int strong = sos;
        for (int i = 0; i < n; i++)
        {
            int t = types[at[i]];
            if (t == NSM)
            {
                t = IsIsolate(previous) || previous == PDI ? ON : previous;
            }
            previous = t;
            if (IsStrong(t))
            {
                strong = t;
            }
            else if (t == EN && strong == AL)
            {
                t = AN;
            }
            seq[i] = t;
        }
        for (int i = 0; i < n; i++)
        {
            if (seq[i] == AL)
            {
                seq[i] = Rtl;
            }
        }
        // W4
        for (int i = 1; i < n - 1; i++)
        {
            if ((seq[i] == ES || seq[i] == CS) && seq[i - 1] == seq[i + 1]
                    && (seq[i - 1] == EN || seq[i] == CS && seq[i - 1] == AN))
            {
                seq[i] = seq[i - 1];
            }
        }
        // W5 to W7
        for (int i = 0; i < n;)
        {
            if (seq[i] != ET)
            {
                i++;
                continue;
            }
            int end = i;
            while (end < n && seq[end] == ET)
            {
                end++;
            }
            bool number = i > 0 && seq[i - 1] == EN || end < n && seq[end] == EN;
            Array.Fill(seq, number ? EN : ON, i, end - i);
            i = end;
        }
        strong = sos;
        for (int i = 0; i < n; i++)
        {
            int t = seq[i];
            if (t == ES || t == CS)
            {
                seq[i] = ON;
            }
            else if (t == Ltr || t == Rtl)
            {
                strong = t;
            }
            else if (t == EN && strong == Ltr)
            {
                seq[i] = Ltr;
            }
        }
        int direction = (level & 1) != 0 ? Rtl : Ltr;
        Brackets(chars, original, seq, at, direction, sos);
        // N1 and N2
        int before = sos;
        for (int i = 0; i < n;)
        {
            if (HasDirection(seq[i]))
            {
                before = seq[i] == Ltr ? Ltr : Rtl;
                i++;
                continue;
            }
            int end = i;
            while (end < n && !HasDirection(seq[end]))
            {
                end++;
            }
            int after = end == n ? eos : seq[end] == Ltr ? Ltr : Rtl;
            Array.Fill(seq, before == after ? before : direction, i, end - i);
            i = end;
        }
        // I1 and I2
        for (int i = 0; i < n; i++)
        {
            int t = seq[i];
            result[at[i]] = level + ((level & 1) != 0 ? t != Rtl ? 1 : 0 : t == Ltr ? 0 : t == Rtl ? 1 : 2);
        }
    }

    /// <summary>Rule N0: paired brackets take the direction of what is in or before them.</summary>
    private static void Brackets(int[] chars, int[] original, int[] seq, int[] at, int direction, int sos)
    {
        int[][] stack = new int[MaxBrackets][];
        int top = 0;
        List<int[]> pairs = new();
        for (int i = 0; i < at.Length; i++)
        {
            if (seq[i] != ON)
            {
                continue;
            }
            int c = chars[at[i]];
            if (Opening.Contains(c))
            {
                if (top == MaxBrackets)
                {
                    return; // too deep: no brackets are paired
                }
                stack[top++] = new[] { Same(Mirror(c)), i };
            }
            else if (Closing.Contains(c))
            {
                c = Same(c);
                for (int depth = top - 1; depth >= 0; depth--)
                {
                    if (stack[depth][0] == c)
                    {
                        pairs.Add(new[] { stack[depth][1], i });
                        top = depth;
                        break;
                    }
                }
            }
        }
        pairs.Sort((a, b) => a[0].CompareTo(b[0]));
        int before = sos;
        int seen = 0;
        foreach (int[] pair in pairs)
        {
            for (; seen < pair[0]; seen++) // the last strong type before it; what is there does not change any more
            {
                if (HasDirection(seq[seen]))
                {
                    before = seq[seen] == Ltr ? Ltr : Rtl;
                }
            }
            int found = -1;
            for (int i = pair[0] + 1; i < pair[1]; i++)
            {
                if (HasDirection(seq[i]))
                {
                    found = seq[i] == Ltr ? Ltr : Rtl;
                    if (found == direction)
                    {
                        break;
                    }
                }
            }
            if (found < 0)
            {
                continue;
            }
            if (found != direction)
            {
                found = before != direction ? before : direction;
            }
            foreach (int bracket in pair)
            {
                seq[bracket] = found;
                for (int i = bracket + 1; i < at.Length && original[at[i]] == NSM; i++) // marks go with it
                {
                    seq[i] = found;
                }
            }
        }
    }

    /// <summary>The angle brackets that are canonically equivalent, as one.</summary>
    private static int Same(int c)
    {
        return c == 0x232A ? 0x3009 : c;
    }

    /// <summary>Rule L1: separators, and spaces before them or at the end of the line, have the paragraph's
    /// level.</summary>
    internal static int[] LineLevels(int[] chars, int[] levels, int baseLevel)
    {
        int[] output = (int[])levels.Clone();
        bool reset = true;
        for (int i = chars.Length - 1; i >= 0; i--)
        {
            int t = BidiClass(chars[i]);
            if (t == B || t == S)
            {
                reset = true;
            }
            else if (!(t == WS || t == BN || LRE <= t && t <= PDI))
            {
                reset = false;
            }
            if (reset)
            {
                output[i] = baseLevel;
            }
        }
        return output;
    }

    /// <summary>Rule L2: runs of one level as {start, end, level}, from left to right.</summary>
    internal static List<int[]> VisualRuns(int[] levels)
    {
        List<int[]> runs = new();
        int start = 0;
        for (int i = 1; i <= levels.Length; i++)
        {
            if (i == levels.Length || levels[i] != levels[start])
            {
                runs.Add(new[] { start, i, levels[start] });
                start = i;
            }
        }
        Reorder(runs);
        return runs;
    }

    /// <summary>Whether <c>text</c> has letters written right to left.</summary>
    internal static bool IsRtl(string text)
    {
        return CodePoints(text).Any(c => c >= 0x590 && (BidiClass(c) == Rtl || BidiClass(c) == AL));
    }

    /// <summary>Whether <c>text</c> has only marks, which are drawn over a letter; those of scripts written in
    /// syllables may take room of their own.</summary>
    internal static bool IsMarks(string text)
    {
        return CodePoints(text).All(c => c >= 0x300 && BidiClass(c) == NSM && Syllabic(c) == 0);
    }

    /// <summary>Whether <c>c</c> follows a letter in a script written in syllables, so that no word starts with
    /// it.</summary>
    internal static bool IsSign(int c)
    {
        int kind = Syllabic(c);
        return 3 <= kind && kind <= 8 && Side(c) != 1 || 13 <= kind && kind <= 15 || kind == 17 || kind == 19;
    }

    /// <summary><c>text</c>, in the order it is read, as it is seen from left to right.</summary>
    internal static string ToVisual(string text)
    {
        if (!IsRtl(text))
        {
            return text;
        }
        int[] chars = CodePoints(text);
        var found = Levels(chars, -1);
        return Turned(chars, LineLevels(chars, found.Levels, found.Base));
    }

    /// <summary>A line of <c>text</c> as seen from left to right, in the order it is read: undoes
    /// <c>toVisual</c>, but for rare mixtures of directions. The line has the direction that most of its
    /// letters have.</summary>
    internal static string ToLogical(string text)
    {
        if (!IsRtl(text))
        {
            return text;
        }
        int[] chars = CodePoints(text);
        int n = chars.Length;
        int balance = 0;
        foreach (int c in chars)
        {
            int t = BidiClass(c);
            balance += t == Rtl || t == AL ? 1 : t == Ltr ? -1 : 0;
        }
        if (balance <= 0)
        {
            // Marks are seen before the letter they are on, so they go by that letter here.
            int[] letters = (int[])chars.Clone();
            for (int i = n - 2; i >= 0; i--)
            {
                int after = BidiClass(letters[i + 1]);
                if (BidiClass(letters[i]) == NSM && (after == Rtl || after == AL))
                {
                    letters[i] = letters[i + 1];
                }
            }
            var mixed = Levels(letters, 0);
            return Turned(chars, LineLevels(letters, mixed.Levels, mixed.Base));
        }
        // From right to left everything is in order except numbers and left-to-right words.
        int[] reversed = new int[n];
        for (int i = 0; i < n; i++)
        {
            reversed[i] = Mirror(chars[n - 1 - i]);
        }
        var found = Levels(reversed, 1);
        int[] line = LineLevels(reversed, found.Levels, found.Base);
        for (int i = 0; i < n; i++)
        {
            line[i]--;
        }
        return Turned(reversed, line);
    }

    private static string Turned(int[] chars, int[] levels)
    {
        var output = new System.Text.StringBuilder();
        foreach (int[] run in VisualRuns(levels))
        {
            if ((run[2] & 1) != 0)
            {
                for (int i = run[1] - 1; i >= run[0]; i--)
                {
                    output.Append(ToText(Mirror(chars[i])));
                }
            }
            else
            {
                for (int i = run[0]; i < run[1]; i++)
                {
                    output.Append(ToText(chars[i]));
                }
            }
        }
        return output.ToString();
    }

    /// <summary>1 if the first letter of <paramref name="text"/> is written right to left, 0 if left to right, -1
    /// without letters.</summary>
    internal static int Direction(string text)
    {
        foreach (System.Text.Rune rune in text.EnumerateRunes())
        {
            int t = BidiClass(rune.Value);
            if (t is Ltr or Rtl or AL)
            {
                return t == Ltr ? 0 : 1;
            }
        }
        return -1;
    }

    /// <summary>Reorders runs, {start, end, level}, from logical to visual order (rule L2).</summary>
    internal static void Reorder(List<int[]> runs)
    {
        int top = -1;
        int odd = int.MaxValue;
        foreach (int[] run in runs)
        {
            top = Math.Max(top, run[2]);
            if ((run[2] & 1) != 0)
            {
                odd = Math.Min(odd, run[2]);
            }
        }
        for (int level = top; level >= odd; level--)
        {
            for (int i = 0; i < runs.Count;)
            {
                if (runs[i][2] < level)
                {
                    i++;
                    continue;
                }
                int end = i;
                while (end < runs.Count && runs[end][2] >= level)
                {
                    end++;
                }
                runs.Reverse(i, end - i);
                i = end;
            }
        }
    }
}
