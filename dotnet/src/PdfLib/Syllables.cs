namespace PdfLib;

/// <summary>
/// Shaping the scripts of South and Southeast Asia that are written in syllables.
/// <para>
/// In these scripts a syllable is drawn as one group: consonants join or hang below each other, and some vowel
/// signs go before the consonants they are said after. The glyphs of a syllable are put in the order they are
/// drawn, and the font's features are applied to those they are for, as the OpenType script development
/// specifications describe: for Devanagari, Bengali, Gurmukhi, Gujarati, Oriya, Tamil, Telugu, Kannada, Malayalam
/// and Sinhala, with the newer and the older script tags; for Khmer; and for Myanmar. In Thai and Lao, only the
/// sign for "am" is taken apart.
/// </para>
/// </summary>
internal static class Syllables
{
    // What a character is in a syllable: the values of the table.
    private const int KindOther = 0;
    private const int KindConsonant = 1;
    private const int KindVowel = 2;
    private const int KindSign = 3;
    private const int KindNukta = 4;
    private const int KindVirama = 5;
    private const int KindModifier = 6;
    private const int KindCantillation = 7;
    private const int KindMedial = 8;
    private const int KindRepha = 9;
    private const int KindPlaceholder = 10;
    private const int KindJoiner = 11;
    private const int KindNonJoiner = 12;
    private const int KindStacker = 13;
    private const int KindAsat = 14;
    private const int KindShifter = 15;
    private const int KindTone = 17;
    private const int KindAvagraha = 18;
    private const int KindKiller = 19;

    private const int SideLeft = 1;
    private const int SideTop = 2;
    private const int SideRight = 3;
    private const int SideBottom = 4;

    // Places in an Indic syllable, in the order they are drawn.
    private const int AtReph = 1;
    private const int AtBeforeHalf = 2;
    private const int AtHalf = 3;
    private const int AtBase = 4;
    private const int AtAfterMain = 5;
    private const int AtBeforeBelow = 6;
    private const int AtBelow = 7;
    private const int AtAfterBelow = 8;
    private const int AtBeforePost = 9;
    private const int AtPost = 10;
    private const int AtAfterPost = 11;
    private const int AtLast = 12;

    // The glyphs a feature is applied to.
    private const int RephBit = 1;
    private const int PrefBit = 2;
    private const int BelowBit = 4;
    private const int HalfBit = 8;
    private const int PostBit = 16;
    private const int AboveBit = 32;
    private const int InitBit = 64;

    internal const int Circle = 0x25CC;
    private const int KhmerRo = 0x179A;

    /// <summary>Bengali letters that are drawn as they are, though they decompose, by the letter without the
    /// nukta.</summary>
    private static readonly Dictionary<int, int> Nuktas = new() { [0x09A1] = 0x09DC, [0x09A2] = 0x09DD, [0x09AF] = 0x09DF };

    /// <summary>A feature and the glyphs it is for: a bit of their mask, or 0 for all.</summary>
    internal sealed record Feature(string Tag, int Bit);

    /// <summary>A syllable, and whether it has a consonant or something in its place, and not only signs.</summary>
    internal sealed record Syllable(int Start, int End, bool Whole);

    /// <summary>A character to shape, and the range of characters it stands for.</summary>
    internal sealed record Made(int C, int Start, int End);

    /// <summary>How an Indic script is written: its newer tag; its letter ra (Assamese has its own), where ra goes
    /// when it is above the syllable (reph) and whether that is asked for with a joiner; the places of vowel signs
    /// above, right and below; whether below-base forms are only made after the base; and whether it has half
    /// forms.</summary>
    private sealed record Indic(string Tag, int Ra, int SecondRa, int Reph, bool Explicit, int Top, int Right, int Below,
        bool AfterOnly, bool HalfForms)
    {
        public bool IsRa(int c) => c == Ra || c == SecondRa;

        /// <summary>The place of a vowel sign.</summary>
        public int Place(int c, int side)
        {
            if (side == SideLeft)
            {
                return AtBeforeHalf;
            }
            if (side == SideRight && (0x0C43 <= c && c <= 0x0C7F || 0x0CC3 <= c && c <= 0x0CD6))
            {
                return AtAfterBelow;
            }
            return side == SideTop ? Top : side == SideRight ? Right : Below;
        }
    }

    private static readonly Dictionary<string, Indic> Scripts = new()
    {
        ["deva"] = new("dev2", 0x0930, 0x0930, AtBeforePost, false,
            AtAfterBelow, AtAfterBelow, AtAfterBelow, false, true),
        ["beng"] = new("bng2", 0x09B0, 0x09F0, AtAfterBelow, false,
            AtAfterBelow, AtAfterPost, AtAfterBelow, false, true),
        ["guru"] = new("gur2", 0x0A30, 0x0A30, AtBeforeBelow, false,
            AtAfterPost, AtAfterPost, AtAfterPost, false, true),
        ["gujr"] = new("gjr2", 0x0AB0, 0x0AB0, AtBeforePost, false,
            AtAfterBelow, AtAfterPost, AtAfterPost, false, true),
        ["orya"] = new("ory2", 0x0B30, 0x0B30, AtAfterMain, false,
            AtAfterMain, AtAfterPost, AtAfterBelow, false, true),
        ["taml"] = new("tml2", 0x0BB0, 0x0BB0, AtAfterPost, false,
            AtAfterBelow, AtAfterPost, AtAfterPost, false, false),
        ["telu"] = new("tel2", 0x0C30, 0x0C30, AtAfterPost, true,
            AtBeforeBelow, AtBeforeBelow, AtBeforeBelow, true, true),
        ["knda"] = new("knd2", 0x0CB0, 0x0CB0, AtAfterPost, false,
            AtBeforeBelow, AtBeforeBelow, AtBeforeBelow, true, true),
        ["mlym"] = new("mlm2", 0x0D30, 0x0D30, AtAfterMain, false,
            AtAfterPost, AtAfterPost, AtAfterPost, false, false),
        ["sinh"] = new("sinh", 0x0DBB, 0x0DBB, AtAfterPost, true,
            AtAfterBelow, AtAfterBelow, AtAfterBelow, false, true),
    };

    /// <summary>The newer script tag, for a script that has one.</summary>
    internal static string NewTag(string script)
    {
        Scripts.TryGetValue(script, out Indic? indic);
        return indic is not null ? indic.Tag : script == "mymr" ? "mym2" : script;
    }

    internal static bool IsThai(string script)
    {
        return script == "thai" || script == "lao ";
    }

    internal static bool IsSyllabic(string script)
    {
        return Scripts.ContainsKey(script) || script == "khmr" || script == "mymr" || IsThai(script);
    }

    // -- where syllables are

    /// <summary>After the modifiers and accents at <c>i</c>.</summary>
    private static int Tail(int[] k, int i)
    {
        int j = IsJoiner(k[i]) ? i + 1 : i;
        if (k[j] == KindModifier)
        {
            i = j + 1;
            while (k[i] == KindModifier)
            {
                i++;
            }
            if (k[i] == KindNonJoiner && k[i + 1] == KindCantillation)
            {
                i++;
            }
        }
        while (k[i] == KindCantillation)
        {
            i++;
        }
        return i;
    }

    private static bool IsJoiner(int kind)
    {
        return kind == KindJoiner || kind == KindNonJoiner;
    }

    private static bool IsSignKind(int kind)
    {
        return kind == KindSign || kind == KindKiller;
    }

    private static bool IsIndicMark(int kind)
    {
        return KindSign <= kind && kind <= KindMedial || kind == KindKiller;
    }

    private static Syllable IndicEnd(int[] chars, int[] k, int i, Indic script)
    {
        int start = i;
        if (k[i] == KindRepha)
        {
            i++;
        }
        else if (script.IsRa(chars[i]) && k[i + 1] == KindVirama && (k[i + 2] == KindVowel || k[i + 2] == KindPlaceholder))
        {
            i += 2;
        }
        bool whole = true;
        if (k[i] == KindConsonant || k[i] == KindVowel || k[i] == KindPlaceholder || k[i] == KindAvagraha)
        {
            i++;
            while (k[i] == KindNukta)
            {
                i++;
            }
            if (k[i - 1] == KindVowel && k[i] == KindJoiner && k[i + 1] != KindVirama)
            {
                i++;
            }
        }
        else if (IsIndicMark(k[i]) || i > start)
        {
            whole = false;
            while (k[i] == KindNukta)
            {
                i++;
            }
        }
        else
        {
            return new Syllable(start, i + 1, true);
        }
        while (true)
        {
            int j = IsJoiner(k[i]) ? i + 1 : i;
            if (k[j] != KindVirama)
            {
                break;
            }
            j++;
            if (k[j] == KindNonJoiner) // the virama shows, and what follows is a syllable of its own
            {
                return new Syllable(start, Tail(k, j + 1), whole);
            }
            int after = k[j] == KindJoiner ? j + 1 : j;
            if (k[after] != KindConsonant)
            {
                return new Syllable(start, Tail(k, after), whole);
            }
            i = after + 1;
            while (k[i] == KindNukta)
            {
                i++;
            }
        }
        if (k[i] == KindMedial)
        {
            i++;
        }
        while (true)
        {
            int j = i;
            while (IsJoiner(k[j]))
            {
                j++;
            }
            if (!IsSignKind(k[j]))
            {
                break;
            }
            i = j + 1;
            while (k[i] == KindNukta)
            {
                i++;
            }
            if (k[i] == KindVirama)
            {
                i++;
            }
        }
        return new Syllable(start, Tail(k, i), whole);
    }

    private static bool IsLetter(int kind)
    {
        return kind == KindConsonant || kind == KindVowel || kind == KindPlaceholder;
    }

    private static bool IsKhmerMark(int kind)
    {
        return KindSign <= kind && kind <= KindRepha || kind == KindStacker || kind == KindShifter || kind == KindKiller;
    }

    private static Syllable KhmerEnd(int[] k, int i)
    {
        int start = i;
        bool whole = IsLetter(k[i]);
        if (whole)
        {
            i++;
        }
        else if (!IsKhmerMark(k[i]))
        {
            return new Syllable(start, i + 1, true);
        }
        while (true)
        {
            int j = IsJoiner(k[i]) ? i + 1 : i;
            if (k[j] == KindStacker && (k[j + 1] == KindConsonant || k[j + 1] == KindVowel))
            {
                i = j + 2;
            }
            else if (IsKhmerMark(k[j]))
            {
                i = j + 1;
            }
            else
            {
                return new Syllable(start, i, whole);
            }
        }
    }

    private static bool IsKinzi(int first, int second, int third)
    {
        return (first == 0x1004 || first == 0x101B || first == 0x105A) && second == 0x103A && third == 0x1039;
    }

    private static bool IsKinzi(List<Shaping.Glyph> s)
    {
        return s.Count >= 3 && IsKinzi(s[0].Character, s[1].Character, s[2].Character);
    }

    private static bool IsMyanmarMark(int kind)
    {
        return KindSign <= kind && kind <= KindMedial || kind == KindStacker || kind == KindAsat || kind == KindTone
            || kind == KindKiller;
    }

    private static Syllable MyanmarEnd(int[] chars, int[] k, int i)
    {
        int start = i;
        if (i + 2 < chars.Length && IsKinzi(chars[i], chars[i + 1], chars[i + 2]))
        {
            i += 3;
        }
        bool whole = IsLetter(k[i]);
        if (whole)
        {
            i++;
        }
        else if (!IsMyanmarMark(k[i]))
        {
            return new Syllable(start, i + 1, true);
        }
        while (true)
        {
            if (k[i] == KindStacker && (k[i + 1] == KindConsonant || k[i + 1] == KindVowel))
            {
                i += 2;
            }
            else if (IsMyanmarMark(k[i]) || IsJoiner(k[i]))
            {
                i++;
            }
            else
            {
                return new Syllable(start, i, whole);
            }
        }
    }

    /// <summary>The syllables of text in one script; none for Thai and Lao.</summary>
    internal static List<Syllable> Of(int[] chars, string script)
    {
        List<Syllable> output = new();
        Scripts.TryGetValue(script, out Indic? indic);
        if (indic is null && script != "khmr" && script != "mymr")
        {
            return output;
        }
        int[] k = new int[chars.Length + 4]; // with something to stop at
        for (int i = 0; i < chars.Length; i++)
        {
            k[i] = UnicodeText.Syllabic(chars[i]);
        }
        int at = 0;
        while (at < chars.Length)
        {
            Syllable found = indic is not null ? IndicEnd(chars, k, at, indic)
                    : script == "khmr" ? KhmerEnd(k, at) : MyanmarEnd(chars, k, at);
            int end = Math.Min(found.End, chars.Length);
            output.Add(new Syllable(at, end, found.Whole));
            at = end;
        }
        return output;
    }

    /// <summary>Whether Thai or Lao letters stay on one line: a vowel sign, and the letter it is written before or
    /// after.</summary>
    internal static bool IsJoined(int before, int c)
    {
        return UnicodeText.Side(before) == SideLeft
            || UnicodeText.Syllabic(c) == KindSign && UnicodeText.Side(c) == SideRight;
    }

    /// <summary>The signs that make up <c>c</c>, or null.</summary>
    internal static int[]? Signs(int c)
    {
        return IsAm(c) ? new[] { c + 0x1A, c - 1 } : UnicodeText.Split(c);
    }

    private static bool IsAm(int c)
    {
        return c == 0x0E33 || c == 0x0EB3;
    }

    // -- characters

    /// <summary>The characters to shape: signs with several parts taken apart, and letters with a nukta too, unless
    /// they are letters of their own.</summary>
    internal static List<Made> Characters(int[] chars, string script, TrueTypeFont font)
    {
        List<Made> output = new();
        for (int i = 0; i < chars.Length; i++)
        {
            int c = chars[i];
            if (IsThai(script))
            {
                if (IsAm(c)) // its ring goes under the tone marks before it
                {
                    int at = output.Count;
                    while (at > 0 && IsTone(output[at - 1].C))
                    {
                        at--;
                    }
                    int start = at < output.Count ? output[at].Start : i;
                    for (int j = at; j < output.Count; j++)
                    {
                        output[j] = new Made(output[j].C, start, i + 1);
                    }
                    output.Insert(at, new Made(c + 0x1A, start, i + 1));
                    output.Add(new Made(c - 1, start, i + 1));
                }
                else
                {
                    output.Add(new Made(c, i, i + 1));
                }
                continue;
            }
            if (c == 0x17BE || c == 0x17BF || c == 0x17C0 || c == 0x17C4 || c == 0x17C5)
            {
                // Khmer vowel signs with a part before the consonant, which is the sign for "e".
                output.Add(new Made(0x17C1, i, i + 1));
                output.Add(new Made(c, i, i + 1));
                continue;
            }
            Made? last = output.Count == 0 ? null : output[^1];
            if (c == 0x1037 && last is not null && last.C == 0x103A) // the canonical order: a dot below, then an asat
            {
                output.Insert(output.Count - 1, new Made(c, i, i + 1));
                continue;
            }
            List<int> parts = new() { c };
            while (!(Nuktas.ContainsValue(c) && font.Glyph(c) != 0))
            {
                int first = parts[0];
                int[]? two = UnicodeText.Split(first);
                if (two is null && font.Glyph(first) == 0)
                {
                    two = UnicodeText.Decompose(first);
                }
                if (two is null)
                {
                    break;
                }
                parts[0] = two[1];
                parts.Insert(0, two[0]);
            }
            if (last is not null && UnicodeText.Syllabic(c) == KindNukta)
            {
                if (UnicodeText.Syllabic(last.C) == KindVirama) // the nukta belongs to the letter
                {
                    output[^1] = new Made(c, i, i + 1);
                    output.Add(new Made(last.C, last.Start, last.Start + 1));
                    continue;
                }
                int whole = Nuktas.ContainsKey(last.C) ? Nuktas[last.C] : UnicodeText.Compose(last.C, c);
                if (whole != 0 && font.Glyph(whole) != 0)
                {
                    output[^1] = new Made(whole, last.Start, i + 1);
                    continue;
                }
            }
            foreach (int part in parts)
            {
                output.Add(new Made(part, i, i + 1));
            }
        }
        return output;
    }

    private static bool IsTone(int c)
    {
        return 0x0E47 <= c && c <= 0x0E4E || 0x0E34 <= c && c <= 0x0E37 || c == 0x0E31 || 0x0EC8 <= c && c <= 0x0ECE
                || 0x0EB4 <= c && c <= 0x0EB7 || c == 0x0EB1 || c == 0x0EBB;
    }

    // -- shaping

    /// <summary>Puts the glyphs of a run in the order they are drawn, and replaces them as the font says.
    /// <c>chars</c> are the characters the glyphs are of; <c>circle</c> makes the glyph that stands in for a
    /// missing consonant, which gets the place it is given.</summary>
    internal static List<Shaping.Glyph> Shape(List<Shaping.Glyph> run, int[] chars, string script,
        Shaping.Substitutions gsub, bool ligatures, Func<int, Shaping.Glyph?> circle)
    {
        Script kind = script == "khmr" ? new Khmer() : script == "mymr" ? new Myanmar()
                : new IndicScript(gsub, Scripts[script]);
        List<Shaping.Glyph> output = new();
        int number = 0;
        foreach (Syllable syllable in Of(chars, script))
        {
            List<Shaping.Glyph> part = run.GetRange(syllable.Start, syllable.End - syllable.Start);
            for (int i = 0; i < part.Count; i++)
            {
                Note(part[i], chars[syllable.Start + i], number);
            }
            Shaping.Glyph? made = syllable.Whole ? null : circle(part[0].Start);
            if (made is not null)
            {
                Note(made, Circle, number);
                part.Insert(kind.CircleAt(part), made);
            }
            output.AddRange(part);
            number++;
        }
        gsub.Start(output);
        gsub.Stage(new List<Feature> { new Feature("locl", 0), new Feature("ccmp", 0) }, false, new List<Feature>());
        Each(output, kind.Prepare);
        foreach (Feature feature in kind.Features())
        {
            gsub.Stage(new List<Feature> { feature }, true, new List<Feature>());
        }
        Each(output, kind.Finish);
        List<Feature> general = new() { new Feature("rlig", 0), new Feature("calt", 0), new Feature("rclt", 0) };
        if (ligatures)
        {
            general.Add(new Feature("clig", 0));
        }
        gsub.Stage(new List<Feature> { new Feature("init", InitBit), new Feature("pres", 0), new Feature("abvs", 0),
                new Feature("blws", 0), new Feature("psts", 0), new Feature("haln", 0) }, script != "mymr",
                general);
        return gsub.End();
    }

    private static void Note(Shaping.Glyph g, int c, int syllable)
    {
        g.KindOf = c == Circle ? KindPlaceholder : UnicodeText.Syllabic(c);
        g.Character = c;
        g.Syllable = syllable;
    }

    /// <summary>Changes every syllable, given it and the glyph before it; the number of glyphs stays.</summary>
    private static void Each(List<Shaping.Glyph> run,
        Func<List<Shaping.Glyph>, Shaping.Glyph?, List<Shaping.Glyph>> change)
    {
        int start = 0;
        for (int i = 1; i <= run.Count; i++)
        {
            if (i == run.Count || run[i].Syllable != run[start].Syllable)
            {
                List<Shaping.Glyph> s = change(run.GetRange(start, i - start), start > 0 ? run[start - 1] : null);
                for (int j = 0; j < s.Count; j++)
                {
                    run[start + j] = s[j];
                }
                start = i;
            }
        }
    }

    /// <summary>What the scripts do in their own ways.</summary>
    private abstract class Script
    {
        public abstract List<Feature> Features();

        /// <summary>Where a missing consonant goes in a syllable.</summary>
        public abstract int CircleAt(List<Shaping.Glyph> s);

        public abstract List<Shaping.Glyph> Prepare(List<Shaping.Glyph> s, Shaping.Glyph? before);

        public virtual List<Shaping.Glyph> Finish(List<Shaping.Glyph> s, Shaping.Glyph? before) => s;
    }

    private static bool IsSign(Shaping.Glyph g, int side)
    {
        return g.KindOf == KindSign && UnicodeText.Side(g.Character) == side;
    }

    private sealed class Khmer : Script
    {
        public override List<Feature> Features()
        {
            return new List<Feature> { new Feature("pref", PrefBit), new Feature("blwf", BelowBit),
                    new Feature("abvf", AboveBit), new Feature("pstf", PostBit) };
        }

        public override int CircleAt(List<Shaping.Glyph> s)
        {
            return 0;
        }

        /// <summary>Signs on the left, and ro under the consonant, whose form is on the left, go first.</summary>
        public override List<Shaping.Glyph> Prepare(List<Shaping.Glyph> s, Shaping.Glyph? before)
        {
            List<Shaping.Glyph> left = new();
            List<Shaping.Glyph> ro = new();
            List<Shaping.Glyph> rest = new();
            int i = 0;
            while (i < s.Count)
            {
                Shaping.Glyph g = s[i];
                g.Mask = i > 0 ? BelowBit | AboveBit | PostBit : 0;
                if (g.KindOf == KindStacker && i + 1 < s.Count && s[i + 1].Character == KhmerRo)
                {
                    g.Mask = PrefBit;
                    s[i + 1].Mask = PrefBit;
                    ro.Insert(0, s[i + 1]);
                    ro.Insert(0, g);
                    i += 2;
                    continue;
                }
                (IsSign(g, SideLeft) ? left : rest).Add(g);
                i++;
            }
            left.AddRange(ro);
            left.AddRange(rest);
            return left;
        }
    }

    private sealed class Myanmar : Script
    {
        public override List<Feature> Features()
        {
            return new List<Feature> { new Feature("rphf", 0), new Feature("pref", 0), new Feature("blwf", 0),
                    new Feature("pstf", 0) };
        }

        public override int CircleAt(List<Shaping.Glyph> s)
        {
            return IsKinzi(s) ? 3 : 0;
        }

        /// <summary>Signs on the left go first, then the medial ra, the base and the kinzi over it.</summary>
        public override List<Shaping.Glyph> Prepare(List<Shaping.Glyph> s, Shaping.Glyph? before)
        {
            int kinzi = IsKinzi(s) ? 3 : 0;
            List<Shaping.Glyph> output = new();
            List<Shaping.Glyph> ra = new();
            List<Shaping.Glyph> baseAt = new();
            List<Shaping.Glyph> ordered = new();
            for (int i = 0; i < s.Count; i++)
            {
                Shaping.Glyph g = s[i];
                if (IsSign(g, SideLeft))
                {
                    output.Insert(0, g);
                }
                else if (g.Character == 0x103C)
                {
                    ra.Add(g);
                }
                else if (i == kinzi)
                {
                    baseAt.Add(g);
                }
                else if (i > kinzi) // an anusvara goes before the signs below that it follows
                {
                    int at = ordered.Count;
                    if (g.Character == 0x1032 || g.Character == 0x1036)
                    {
                        while (at > 0 && IsSign(ordered[at - 1], SideBottom))
                        {
                            at--;
                        }
                    }
                    ordered.Insert(at, g);
                }
            }
            output.AddRange(ra);
            output.AddRange(baseAt);
            output.AddRange(s.GetRange(0, kinzi));
            output.AddRange(ordered);
            return output;
        }
    }

    private static bool IsVirama(Shaping.Glyph g)
    {
        return g.KindOf == KindVirama && !g.Ligated;
    }

    private static bool IsJoiner(Shaping.Glyph g)
    {
        return IsJoiner(g.KindOf);
    }

    /// <summary>Whether a glyph is a sign, or a virama that shows.</summary>
    private static bool Stops(Shaping.Glyph g)
    {
        return IsSignKind(g.KindOf) || IsVirama(g);
    }

    private sealed class IndicScript : Script
    {
        private readonly Shaping.Substitutions _gsub;
        private readonly Indic _script;
        private readonly bool _old;
        private int _virama = -1; // its glyph

        public IndicScript(Shaping.Substitutions gsub, Indic script)
        {
            _gsub = gsub;
            _script = script;
            _old = _gsub.HasOldTag(_script.Tag);
        }

        public override List<Feature> Features()
        {
            return new List<Feature> { new Feature("nukt", 0), new Feature("akhn", 0), new Feature("rphf", RephBit),
                    new Feature("rkrf", 0), new Feature("pref", PrefBit), new Feature("blwf", BelowBit),
                    new Feature("abvf", AboveBit), new Feature("half", HalfBit), new Feature("pstf", PostBit),
                    new Feature("vatu", 0), new Feature("cjct", 0) };
        }

        public override int CircleAt(List<Shaping.Glyph> s)
        {
            return s[0].KindOf == KindRepha ? 1 : 0;
        }

        private bool HasForm(string tag, Shaping.Glyph mark, Shaping.Glyph letter)
        {
            return _gsub.Makes(tag, mark.Id, letter.Id) || _gsub.Makes(tag, letter.Id, mark.Id);
        }

        private int ConsonantPlace(Shaping.Glyph mark, Shaping.Glyph letter)
        {
            if (HasForm("blwf", mark, letter) || HasForm("vatu", mark, letter))
            {
                return AtBelow;
            }
            return HasForm("pstf", mark, letter) || HasForm("pref", mark, letter) ? AtPost : AtBase;
        }

        private static bool CanBeBase(Shaping.Glyph g)
        {
            return IsLetter(g.KindOf) || g.KindOf == KindAvagraha;
        }

        /// <summary>How many glyphs at the start become the reph.</summary>
        private int RephLength(List<Shaping.Glyph> s)
        {
            if (s[0].KindOf == KindRepha)
            {
                return 1;
            }
            if (s.Count < 3 || !_script.IsRa(s[0].Character) || s[1].KindOf != KindVirama)
            {
                return 0;
            }
            int a = s[0].Id;
            int b = s[1].Id;
            if (_script.Explicit)
            {
                return s[2].KindOf == KindJoiner && s.Count > 3
                        && (_gsub.Makes("rphf", a, b) || _gsub.Makes("rphf", a, b, s[2].Id)) ? 3 : 0;
            }
            return !IsJoiner(s[2]) && _gsub.Makes("rphf", a, b) ? 2 : 0;
        }

        public override List<Shaping.Glyph> Prepare(List<Shaping.Glyph> s, Shaping.Glyph? before)
        {
            int n = s.Count;
            if (!s.Any(g => IsLetter(g.KindOf)))
            {
                return s;
            }
            if (_script.Tag == "knd2" && n >= 3 && _script.IsRa(s[0].Character) && s[1].KindOf == KindVirama
                    && s[2].KindOf == KindJoiner) // the older way to ask for a ra that is not above
            {
                Move(s, 2, 1);
            }
            Shaping.Glyph? mark = s.Find(g => g.KindOf == KindVirama);
            if (mark is not null)
            {
                _virama = mark.Id;
            }
            foreach (Shaping.Glyph g in s)
            {
                g.Place = g.KindOf switch
                {
                    KindConsonant => mark is not null ? ConsonantPlace(mark, g) : AtBase,
                    KindVowel or KindPlaceholder or KindAvagraha => AtBase,
                    KindSign or KindKiller => _script.Place(g.Character, UnicodeText.Side(g.Character)),
                    KindModifier or KindCantillation => g.Character == 0x0B01 ? AtBeforeBelow : AtLast,
                    _ => 0,
                };
            }
            // The base: the last consonant that has no form below or after another.
            int reph = RephLength(s);
            int baseAt = n;
            bool below = false;
            for (int i = n - 1; i >= reph; i--)
            {
                Shaping.Glyph g = s[i];
                if (CanBeBase(g))
                {
                    baseAt = i;
                    if (g.Place != AtBelow && (g.Place != AtPost || below))
                    {
                        break;
                    }
                    below |= g.Place == AtBelow;
                }
                else if (g.KindOf == KindJoiner && i > reph && s[i - 1].KindOf == KindVirama)
                {
                    break; // it asks for the half form of what is before
                }
            }
            if (baseAt == n) // nothing but the ra
            {
                baseAt = 0;
                reph = 0;
            }
            foreach (Shaping.Glyph g in s.GetRange(0, baseAt))
            {
                if (IsLetter(g.KindOf))
                {
                    g.Place = AtHalf;
                }
            }
            Shaping.Glyph main = s[baseAt];
            main.Place = AtBase;
            foreach (Shaping.Glyph g in s.GetRange(0, reph))
            {
                g.Place = AtReph;
            }
            if (_old) // in older fonts a virama comes after the letter that is below or after the base
            {
                MoveVirama(s, baseAt);
            }
            Attach(s, baseAt);
            s = s.OrderBy(g => g.Place).ToList(); // a stable sort
            OrderLeftSigns(s);
            baseAt = s.IndexOf(main);
            // What each feature is for.
            for (int i = 0; i < n; i++)
            {
                Shaping.Glyph g = s[i];
                if (g.Place == AtReph)
                {
                    g.Mask = RephBit;
                }
                else if (i < baseAt)
                {
                    g.Mask = HalfBit | (_script.AfterOnly || _old ? 0 : BelowBit);
                }
                else
                {
                    g.Mask = i > baseAt ? BelowBit | AboveBit | PostBit : 0;
                }
            }
            if (_old && _script.Tag == "dev2") // ra and a joiner make an eyelash, not a form below
            {
                for (int i = 0; i < baseAt - 1; i++)
                {
                    if (_script.IsRa(s[i].Character) && s[i + 1].KindOf == KindVirama
                            && (i + 2 == baseAt || s[i + 2].KindOf != KindJoiner))
                    {
                        s[i].Mask |= BelowBit;
                        s[i + 1].Mask |= BelowBit;
                    }
                }
            }
            for (int i = baseAt + 1; i < n - 1; i++) // a ra that goes before the base
            {
                if (_gsub.Makes("pref", s[i].Id, s[i + 1].Id))
                {
                    s[i].Mask |= PrefBit;
                    s[i + 1].Mask |= PrefBit;
                    break;
                }
            }
            for (int i = 0; i < n; i++)
            {
                if (s[i].KindOf == KindNonJoiner) // no half form before it
                {
                    for (int j = i - 1; j >= 0; j--)
                    {
                        s[j].Mask &= ~HalfBit;
                        if (s[j].KindOf == KindConsonant)
                        {
                            break;
                        }
                    }
                }
            }
            return s;
        }

        /// <summary>Of signs on the left, each goes before those it follows, with the marks that are its
        /// own.</summary>
        private static void OrderLeftSigns(List<Shaping.Glyph> s)
        {
            int first = -1;
            int signs = 0;
            for (int i = 0; i < s.Count; i++)
            {
                if (s[i].Place == AtBeforeHalf && s[i].KindOf == KindSign)
                {
                    first = first < 0 ? i : first;
                    signs++;
                }
            }
            if (signs < 2)
            {
                return;
            }
            int end = first;
            while (end < s.Count && s[end].Place == AtBeforeHalf)
            {
                end++;
            }
            List<Shaping.Glyph> block = new();
            int at = 0;
            foreach (Shaping.Glyph g in s.GetRange(first, end - first))
            {
                at = g.KindOf == KindSign ? 0 : at + 1;
                block.Insert(at, g);
            }
            for (int i = first; i < end; i++)
            {
                s[i] = block[i - first];
            }
        }

        private void MoveVirama(List<Shaping.Glyph> s, int baseAt)
        {
            for (int i = baseAt + 1; i < s.Count; i++)
            {
                if (s[i].KindOf != KindVirama)
                {
                    continue;
                }
                int last = s.Count - 1;
                while (last > i && s[last].KindOf != KindConsonant
                        && !(s[last].KindOf == KindVirama && _script.Tag == "knd2"))
                {
                    last--;
                }
                if (last > i && s[last].KindOf != KindVirama)
                {
                    Move(s, i, last);
                }
                break;
            }
        }

        /// <summary>Marks have the place of what they are on, and a virama that of the letter it goes
        /// with.</summary>
        private static void Attach(List<Shaping.Glyph> s, int baseAt)
        {
            int last = AtReph;
            for (int i = 0; i < s.Count; i++)
            {
                Shaping.Glyph g = s[i];
                if (IsJoiner(g) || g.KindOf == KindNukta || g.KindOf == KindVirama || g.KindOf == KindMedial)
                {
                    g.Place = last;
                    if (g.KindOf == KindVirama && last == AtBeforeHalf) // it is not the sign's
                    {
                        for (int j = i - 1; j >= 0; j--)
                        {
                            if (s[j].Place != AtBeforeHalf)
                            {
                                g.Place = s[j].Place;
                                break;
                            }
                        }
                    }
                }
                else if (g.Place != AtLast)
                {
                    last = g.Place;
                }
            }
            int at = baseAt;
            for (int i = baseAt + 1; i < s.Count; i++)
            {
                if (s[i].KindOf == KindConsonant)
                {
                    for (int j = at + 1; j < i; j++)
                    {
                        if (s[j].Place < AtLast)
                        {
                            s[j].Place = s[i].Place;
                        }
                    }
                    at = i;
                }
                else if (IsSignKind(s[i].KindOf))
                {
                    at = i;
                }
            }
        }

        private static int FindPref(List<Shaping.Glyph> s, int baseAt)
        {
            for (int i = baseAt + 1; i < s.Count; i++)
            {
                if ((s[i].Mask & PrefBit) != 0)
                {
                    return i;
                }
            }
            return 0;
        }

        private static bool IsMade(Shaping.Glyph g)
        {
            return g.Ligated && !g.Multiplied;
        }

        private int FindBase(List<Shaping.Glyph> s)
        {
            int n = s.Count;
            int baseAt = 0;
            while (baseAt < n && s[baseAt].Place < AtBase)
            {
                baseAt++;
            }
            int pref = FindPref(s, baseAt);
            if (pref != 0 && !IsMade(s[pref])) // it was not made: that letter is the base
            {
                baseAt = pref;
                while (baseAt < n && IsVirama(s[baseAt]))
                {
                    baseAt++;
                }
                if (baseAt < n)
                {
                    s[baseAt].Place = AtBase;
                }
            }
            if (_script.Tag == "mlm2") // letters that did not take their form below
            {
                int i = baseAt + 1;
                while (i < n)
                {
                    while (i < n && IsJoiner(s[i]))
                    {
                        i++;
                    }
                    if (i == n || !IsVirama(s[i]))
                    {
                        break;
                    }
                    i++;
                    while (i < n && IsJoiner(s[i]))
                    {
                        i++;
                    }
                    if (i < n && s[i].KindOf == KindConsonant && !s[i].Ligated && s[i].Place == AtBelow)
                    {
                        baseAt = i;
                        s[i].Place = AtBase;
                    }
                    i++;
                }
            }
            if (0 < baseAt && baseAt < n && s[baseAt].Place > AtBase)
            {
                baseAt--;
            }
            if (baseAt == n && baseAt > 0 && s[baseAt - 1].KindOf == KindJoiner)
            {
                baseAt--;
            }
            while (0 < baseAt && baseAt < n && (s[baseAt].KindOf == KindNukta || IsVirama(s[baseAt])))
            {
                baseAt--;
            }
            return baseAt;
        }

        public override List<Shaping.Glyph> Finish(List<Shaping.Glyph> s, Shaping.Glyph? before)
        {
            int n = s.Count;
            foreach (Shaping.Glyph g in s)
            {
                if (g.Ligated && g.Multiplied && g.Id == _virama) // a ligature the font took apart again
                {
                    g.KindOf = KindVirama;
                    g.Ligated = false;
                    g.Multiplied = false;
                }
            }
            int baseAt = FindBase(s);

            // Signs on the left go right after the last virama that shows, or before the base.
            if (n > 1 && baseAt > 0)
            {
                int to = baseAt == n ? Math.Max(baseAt - 2, 0) : baseAt - 1;
                if (_script.HalfForms)
                {
                    to = AfterShown(s, to);
                }
                if (to > 0 && s[to].Place != AtBeforeHalf)
                {
                    for (int i = to; i > 0; i--)
                    {
                        if (s[i - 1].Place == AtBeforeHalf)
                        {
                            Move(s, i - 1, to);
                            if (i - 1 < baseAt && baseAt <= to)
                            {
                                baseAt--;
                            }
                            to--;
                        }
                    }
                }
            }

            if (n > 1 && s[0].Place == AtReph && (s[0].KindOf == KindRepha) != IsMade(s[0]))
            {
                int to = RephTarget(s, baseAt);
                Move(s, 0, to);
                if (0 < baseAt && baseAt <= to)
                {
                    baseAt--;
                }
            }

            int pref = FindPref(s, baseAt);
            if (pref != 0 && IsMade(s[pref]))
            {
                int to = baseAt;
                if (_script.HalfForms)
                {
                    while (to > 0 && !Stops(s[to - 1]))
                    {
                        to--;
                    }
                }
                if (to > 0 && IsVirama(s[to - 1]) && IsJoiner(s[to]))
                {
                    to++;
                }
                Move(s, pref, to);
            }

            if (s[0].Place == AtBeforeHalf && (before is null || !IsWordLetter(before)))
            {
                s[0].Mask |= InitBit; // a sign at the start of a word
            }
            return s;
        }

        /// <summary>The last virama that shows from <c>to</c> back, or the joiner after it; 0 without
        /// one.</summary>
        private int AfterShown(List<Shaping.Glyph> s, int to)
        {
            while (true)
            {
                while (to > 0 && !Stops(s[to]))
                {
                    to--;
                }
                if (!IsVirama(s[to]) || s[to].Place == AtBeforeHalf)
                {
                    return 0;
                }
                int next = to + 1 < s.Count ? s[to + 1].KindOf : KindOther;
                if (next == KindJoiner && to > 0 && _script.Tag != "sinh") // a half form that was asked for
                {
                    to--;
                    continue;
                }
                return next == KindNonJoiner ? to + 1 : to;
            }
        }

        private int RephTarget(List<Shaping.Glyph> s, int baseAt)
        {
            int n = s.Count;
            // After the first virama that shows, before the base.
            for (int i = 1; i < baseAt; i++)
            {
                if (IsVirama(s[i]))
                {
                    return i + 1 < baseAt && IsJoiner(s[i + 1]) ? i + 1 : i;
                }
            }
            if (_script.Reph == AtAfterMain && baseAt < n)
            {
                int to = baseAt;
                while (to + 1 < n && s[to + 1].Place <= AtAfterMain)
                {
                    to++;
                }
                return to;
            }
            if (_script.Reph == AtAfterBelow && baseAt < n)
            {
                int to = baseAt;
                while (to + 1 < n && s[to + 1].Place != AtPost && s[to + 1].Place != AtAfterPost
                        && s[to + 1].Place != AtLast)
                {
                    to++;
                }
                return to;
            }
            int last = n - 1;
            while (last > 0 && s[last].Place == AtLast)
            {
                last--;
            }
            if (IsVirama(s[last])) // not after the virama of a sign
            {
                for (int i = baseAt + 1; i < last; i++)
                {
                    if (IsSignKind(s[i].KindOf))
                    {
                        return last - 1;
                    }
                }
            }
            return last;
        }
    }

    /// <summary>Moves a glyph so that it is at <paramref name="to"/>.</summary>
    private static void Move(List<Shaping.Glyph> s, int from, int to)
    {
        Shaping.Glyph g = s[from];
        s.RemoveAt(from);
        s.Insert(to, g);
    }

    private static bool IsWordLetter(Shaping.Glyph g)
    {
        return g.KindOf != KindOther && g.KindOf != KindPlaceholder || UnicodeText.BidiClass(g.Character) == UnicodeText.Ltr
                || UnicodeText.CombiningClass(g.Character) != 0;
    }
}
