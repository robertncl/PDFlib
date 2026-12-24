namespace PdfLib;

/// <summary>Complex text without line breaks: its characters, their order and their forms.</summary>
internal sealed class Paragraph
{
    /// <summary>Before the text of a glyph that is only a part of what draws it.</summary>
    internal const string PartMark = "\0";

    private const int Zwnj = 0x200C;

    /// <summary>Marks that are drawn nearest to the letter (UTR #53): hamzas and small letters.</summary>
    private static readonly HashSet<int> Nearest = new()
    {
        0x0654, 0x0655, 0x0658, 0x06DC, 0x06E3, 0x06E7, 0x06E8, 0x08CA,
        0x08CB, 0x08CD, 0x08CE, 0x08CF, 0x08D3, 0x08F3,
    };

    /// <summary>Places of Hebrew points, by combining class: shin and sin dots, dagesh, rafe and holam before
    /// the vowels below, of which patah and qamats come first.</summary>
    private static readonly Dictionary<int, int> HebrewOrder = new()
    {
        [24] = 1, [25] = 2, [21] = 3, [23] = 4, [19] = 5, [17] = 6, [18] = 7,
    };

    private readonly Font _given;
    private readonly TrueTypeFont _font; // the same, or null for a standard font: its text is only put in order
    private readonly int[] _chars;
    private readonly int[] _levels;
    private readonly int _baseLevel;
    private readonly string[] _forms;
    private readonly string[] _scripts;
    private int _split;
    private HashSet<int>? _syllablesAt; // where syllables start, once needed

    /// <summary>A glyph, its place, and what the glyphs it is one of say.</summary>
    private readonly record struct Placed(int Glyph, long X, long Y, string Said);

    /// <summary>A character with the text it stands for and its form.</summary>
    private readonly record struct Formed(int Character, string Text, string Form);

    /// <summary><paramref name="baseLevel"/> is the level of the text: 0 from left to right, 1 from right to left,
    /// -1 as its first letter.</summary>
    public Paragraph(Font font, string text, bool strict, int baseLevel = -1)
    {
        _given = font;
        _font = (font as TrueTypeFont)!;
        _chars = UnicodeText.CodePoints(text);
        if (strict)
        {
            foreach (int c in _chars)
            {
                if (!Has(font, c))
                {
                    throw _font is not null ? _font.NoGlyph(c)
                        : new ArgumentException($"the font has no character '{UnicodeText.ToText(c)}'");
                }
            }
        }
        (_levels, _baseLevel) = UnicodeText.Levels(_chars, baseLevel);
        _forms = JoiningForms(_chars);
        _scripts = Scripts(_chars);
    }

    private Paragraph(Paragraph other, Font font)
    {
        _given = font;
        _font = (font as TrueTypeFont)!;
        _chars = other._chars;
        _levels = other._levels;
        _baseLevel = other._baseLevel;
        _forms = other._forms;
        _scripts = other._scripts;
    }

    /// <summary>The same text in another font.</summary>
    public Paragraph InFont(Font other) => new(this, other);

    /// <summary>Whether a paragraph in <paramref name="font"/> can have character <paramref name="c"/>.</summary>
    public static bool Has(Font font, int c) => font is TrueTypeFont tt ? tt.Has(c)
        : UnicodeText.IsIgnorable(c) || font.CanEncode(UnicodeText.ToText(c));

    /// <summary>The characters.</summary>
    public int[] Chars => _chars;

    /// <summary>Whether a word may be cut before character <c>i</c>: not between a letter and its marks, or inside a
    /// syllable of a script written in them.</summary>
    public bool CanBreak(int i)
    {
        int c = _chars[i];
        _syllablesAt ??= SyllableStarts();
        return UnicodeText.CombiningClass(c) == 0 && !UnicodeText.IsIgnorable(c)
            && UnicodeText.BidiClass(c) != UnicodeText.NSM
            && (_syllablesAt.Contains(i) || UnicodeText.Syllabic(c) == 0 || !Syllables.IsSyllabic(_scripts[i]))
            && !(Syllables.IsThai(_scripts[i]) && i > 0 && Syllables.IsJoined(_chars[i - 1], c));
    }

    private HashSet<int> SyllableStarts()
    {
        HashSet<int> output = new();
        int start = 0;
        for (int i = 1; i <= _chars.Length; i++)
        {
            if (i == _chars.Length || _scripts[i] != _scripts[start])
            {
                foreach (Syllables.Syllable s in Syllables.Of(_chars[start..i], _scripts[start]))
                {
                    output.Add(start + s.Start);
                }
                for (int k = start; k < i && Syllables.IsThai(_scripts[start]); k++)
                {
                    output.Add(k);
                }
                start = i;
            }
        }
        return output;
    }

    /// <summary>The glyphs of characters as the font's character map has them; each character's text with the first of
    /// them.</summary>
    private List<Shaping.Glyph> Glyphs(List<Syllables.Made> made, List<string> saidBy, Shaping.Substitutions gsub)
    {
        List<Shaping.Glyph> output = new();
        int told = 0; // characters whose text a glyph has
        foreach (Syllables.Made m in made)
        {
            string text = m.Start >= told ? string.Concat(saidBy.GetRange(m.Start, m.End - m.Start)) : "";
            told = Math.Max(told, m.End);
            Shaping.Glyph g = new(_font.Glyph(m.C), text, Shaping.BaseGlyph, "", false, m.Start, m.End);
            gsub.Classify(g, m.C);
            g.Hidden = UnicodeText.IsIgnorable(m.C);
            output.Add(g);
        }
        return output;
    }

    private static List<Syllables.Feature> Features(params string[] tags) =>
        tags.Select(t => new Syllables.Feature(t, 0)).ToList();

    /// <summary>The glyphs of a run in a script written in syllables, in the order they are drawn.</summary>
    private List<Shaping.Glyph> InSyllables(int start, int end, string script, Shaping.Substitutions gsub,
        List<string> saidBy)
    {
        int[] part = _chars[start..end];
        saidBy.AddRange(part.Select(UnicodeText.ToText));
        List<Syllables.Made> made = Syllables.Characters(part, script, _font);
        List<Shaping.Glyph> run = Glyphs(made, saidBy, gsub);
        try
        {
            if (gsub.Damaged)
            {
                run.RemoveAll(g => g.Hidden);
                return run;
            }
            gsub.Use(script);
            if (Syllables.IsThai(script))
            {
                gsub.Start(run);
                gsub.Stage(Features("locl", "ccmp"), false, new());
                gsub.Stage(_font.Ligatures ? Features("rlig", "calt", "rclt", "liga", "clig")
                    : Features("rlig", "calt", "rclt"), false, new());
                return gsub.End();
            }
            run = Syllables.Shape(run, made.Select(m => m.C).ToArray(), script, gsub, _font.Ligatures, at =>
            {
                int glyph = _font.Glyph(Syllables.Circle);
                if (glyph == 0)
                {
                    return null;
                }
                Shaping.Glyph g = new(glyph, "", Shaping.BaseGlyph, "", false, at, at);
                gsub.Classify(g, Syllables.Circle);
                return g;
            });
        }
        catch (FontFormatException)
        {
            gsub.Damaged = true;
            run = Glyphs(made, saidBy, gsub);
            run.RemoveAll(g => g.Hidden);
            return run;
        }
        // A syllable whose glyphs are not in the order of its characters stands for them as a whole.
        int first = 0;
        for (int i = 1; i <= run.Count; i++)
        {
            if (i == run.Count || run[i].Syllable != run[first].Syllable)
            {
                List<Shaping.Glyph> group = run.GetRange(first, i - first);
                if (group.Zip(group.Skip(1)).Any(p => p.First.Start > p.Second.Start))
                {
                    int low = group.Min(g => g.Start);
                    int high = group.Max(g => g.End);
                    foreach (Shaping.Glyph g in group)
                    {
                        g.Start = low;
                        g.End = high;
                    }
                }
                first = i;
            }
        }
        return run;
    }

    public TextLine Line() => Line(0, _chars.Length);

    /// <summary>The characters from <c>start</c> to <c>end</c> as a line.</summary>
    public TextLine Line(int start, int end)
    {
        return Runs(start, LineLevels(start, end));
    }

    /// <summary>The characters from <paramref name="start"/> to <paramref name="end"/>, which have one level, as part
    /// of a line.</summary>
    public TextLine Run(int start, int end, int level)
    {
        var found = new int[end - start];
        Array.Fill(found, level);
        return Runs(start, found);
    }

    /// <summary>The levels of the characters from <paramref name="start"/> to <paramref name="end"/> as a line.</summary>
    public int[] LineLevels(int start, int end) =>
        UnicodeText.LineLevels(_chars[start..end], _levels[start..end], _baseLevel);

    /// <summary>
    /// The last of <paramref name="cuts"/>, from <paramref name="low"/> on, that a line from <paramref name="start"/>
    /// can reach within <paramref name="limit"/>, and that line; <paramref name="low"/> itself, if none does.
    /// </summary>
    public (int Index, TextLine Line) Longest(int start, List<int> cuts, int low, double limit)
    {
        TextLine line = Line(start, cuts[low]);
        int reach = 1;
        while (low + reach < cuts.Count) // look twice as far each time, then between
        {
            TextLine longer = Line(start, cuts[low + reach]);
            if (longer.Width > limit)
            {
                break;
            }
            low += reach;
            line = longer;
            reach *= 2;
        }
        int high = Math.Min(low + reach, cuts.Count) - 1;
        while (low < high)
        {
            int middle = (low + high + 1) / 2;
            TextLine longer = Line(start, cuts[middle]);
            if (longer.Width <= limit)
            {
                low = middle;
                line = longer;
            }
            else
            {
                high = middle - 1;
            }
        }
        return (low, line);
    }

    private TextLine Runs(int start, int[] found)
    {
        List<int[]> runs = new();
        int first = 0;
        for (int i = 1; i <= found.Length; i++)
        {
            if (i == found.Length || found[i] != found[first] || _scripts[start + i] != _scripts[start + first])
            {
                runs.Add(new[] { start + first, start + i, found[first] });
                first = i;
            }
        }
        UnicodeText.Reorder(runs);
        if (_font is null)
        {
            var text = new System.Text.StringBuilder();
            foreach (int[] run in runs)
            {
                bool rtl = (run[2] & 1) != 0;
                for (int i = 0; i < run[1] - run[0]; i++)
                {
                    int c = _chars[rtl ? run[1] - 1 - i : run[0] + i];
                    if (!UnicodeText.IsIgnorable(c))
                    {
                        text.Append(UnicodeText.ToText(rtl ? UnicodeText.Mirror(c) : c));
                    }
                }
            }
            return TextLine.Simple(_given, _given.Encode(text.ToString()));
        }
        List<Placed> placed = new();
        List<Layout.Shaped> glyphs = new();
        long pen = 0;
        lock (_font.LayoutLock)
        {
            foreach (int[] run in runs)
            {
                pen = Shape(run[0], run[1], (run[2] & 1) != 0, pen, placed, glyphs);
            }
        }
        return Line(placed, glyphs, pen);
    }

    /// <summary>Shapes a run of one direction and script; returns the pen's position after it.</summary>
    private long Shape(int start, int end, bool rtl, long pen, List<Placed> placed, List<Layout.Shaped> glyphs)
    {
        Shaping tables = _font.LayoutTables();
        Shaping.GlyphClasses gdef = tables.Classes;
        List<Shaping.Glyph> run = new();
        List<string> saidBy = new(); // the text of each character
        bool apart = false;
        bool cursive = false;
        string script = _scripts[start];
        bool syllabic = Syllables.IsSyllabic(script);
        if (syllabic)
        {
            run = InSyllables(start, end, script, tables.GlyphSubstitutions, saidBy);
        }
        foreach (Formed formed in syllabic ? new() : Ordered(start, end))
        {
            int c = formed.Character;
            string text = formed.Text;
            if (UnicodeText.IsIgnorable(c))
            {
                apart |= c == Zwnj;
                continue;
            }
            int glyph = 0;
            int mirror = UnicodeText.Mirror(c);
            if (rtl && mirror != c)
            {
                glyph = _font.Glyph(mirror);
                if (glyph != 0)
                {
                    text = UnicodeText.ToText(mirror);
                }
            }
            if (glyph == 0)
            {
                glyph = _font.Glyph(c);
            }
            int kind = gdef.Classes is not null ? gdef.Classes.Of(glyph)
                    : UnicodeText.CombiningClass(c) != 0 ? Shaping.MarkGlyph : Shaping.BaseGlyph;
            int at = text.Length == 0 ? Math.Max(saidBy.Count - 1, 0) : saidBy.Count;
            if (text.Length > 0)
            {
                saidBy.Add(text);
            }
            run.Add(new Shaping.Glyph(glyph, text, kind, formed.Form, apart, at, at + 1));
            apart = false;
            cursive |= formed.Form.Length > 0;
        }
        List<Shaping.Glyph> original = new();
        foreach (Shaping.Glyph g in run)
        {
            original.Add(new Shaping.Glyph(g.Id, g.Text, g.Kind, "", false, g.Start, g.Start + 1));
        }
        try
        {
            if (!tables.GlyphSubstitutions.Damaged && !syllabic)
            {
                tables.GlyphSubstitutions.Apply(run, script, cursive, _font.Ligatures);
            }
        }
        catch (FontFormatException) // the glyphs as they were
        {
            tables.GlyphSubstitutions.Damaged = true;
            run = original;
        }
        foreach (Shaping.Glyph g in run)
        {
            g.Advance = _font.Advance(g.Id);
        }
        try
        {
            if (!tables.GlyphPositions.Damaged)
            {
                tables.GlyphPositions.Apply(run, script, rtl, _font.Kerning);
            }
        }
        catch (FontFormatException)
        {
            tables.GlyphPositions.Damaged = true;
            foreach (Shaping.Glyph g in run)
            {
                g.X = 0;
                g.Y = 0;
                g.ChainY = 0;
                g.Advance = _font.Advance(g.Id);
                g.On = null;
                g.Chain = null;
            }
        }
        if (_font.Kerning && !rtl)
        {
            Kern(run);
        }
        bool narrow = !syllabic || script is "sinh" or "mymr" || Syllables.IsThai(script);
        // Marks take no room. One that no anchor places stays where its glyph draws it, over what is before.
        foreach (Shaping.Glyph g in run)
        {
            if (g.Kind == Shaping.MarkGlyph && narrow)
            {
                if (g.On is null && !rtl)
                {
                    g.X -= g.Advance;
                }
                g.Advance = 0;
            }
        }
        for (int i = 0; i < run.Count; i++)
        {
            Shaping.Glyph g = run[rtl ? run.Count - 1 - i : i];
            g.PlaceX = pen;
            pen += _font.GlyphWidth(g.Id) + _font.Scale(g.Advance - _font.Advance(g.Id));
        }
        foreach (Shaping.Glyph g in run) // what a mark is on comes before it
        {
            long y = _font.Scale(g.Y) + Height(g);
            g.PlaceX = (g.On is null ? g.PlaceX : g.On.PlaceX) + _font.Scale(g.X);
            g.PlaceY = (g.On is null ? 0 : g.On.PlaceY) + y;
        }
        // Characters drawn as glyphs that do not each stand for some of them, in order, are marked with their text:
        // a letter in parts, which may be parts of other letters too, or a ligature with a mark inside.
        // Its base is drawn first, so that readers find it on the line and not where its dots are.
        List<Shaping.Glyph> order = new();
        int from = 0;
        int reach = 0;
        for (int i = 0; i <= run.Count; i++)
        {
            if (i == run.Count || run[i].Start >= reach)
            {
                List<Shaping.Glyph> cluster = run.GetRange(from, i - from);
                if (i - from > 1)
                {
                    _split = 1 - _split; // tells it from the same letter next to it
                    int last = Math.Min(reach, saidBy.Count);
                    int begin = Math.Min(cluster[0].Start, last);
                    string said = _split + string.Concat(saidBy.GetRange(begin, last - begin));
                    foreach (Shaping.Glyph g in cluster)
                    {
                        g.Said = said;
                    }
                    if (rtl)
                    {
                        cluster.Reverse();
                    }
                }
                else if (syllabic && i > from && cluster[0].Text.Length > 0)
                {
                    Shaping.Glyph g = cluster[0];
                    g.Text = string.Concat(saidBy.GetRange(g.Start, g.End - g.Start)
                        .Where(t => !UnicodeText.IsIgnorable(char.ConvertToUtf32(t, 0))));
                    if (g.Text.Length > 0 && _font.DrawnFor(g.Id, char.ConvertToUtf32(g.Text, 0)) != g.Text)
                    {
                        _split = 1 - _split; // it may stand for something else in another place
                        g.Said = _split + g.Text;
                    }
                }
                order.AddRange(cluster);
                from = i;
            }
            if (i < run.Count)
            {
                reach = Math.Max(reach, run[i].End);
            }
        }
        if (rtl)
        {
            order.Reverse();
        }
        foreach (Shaping.Glyph g in order)
        {
            placed.Add(new Placed(g.Id, g.PlaceX, g.PlaceY, g.Said));
            glyphs.Add(new Layout.Shaped(g.Id, g.Text.Length > 0 && g.Said.Length > 0 ? PartMark + g.Text : g.Text));
        }
        return pen;
    }

    /// <summary>How far cursive connections raise a glyph.</summary>
    private long Height(Shaping.Glyph g)
    {
        List<Shaping.Glyph> path = new();
        Shaping.Glyph? node = g;
        while (node is not null && !node.HeightKnown)
        {
            path.Add(node);
            node = node.Chain;
        }
        long total = node is not null ? node.Height : 0;
        for (int i = path.Count - 1; i >= 0; i--)
        {
            Shaping.Glyph raised = path[i];
            total += _font.Scale(raised.ChainY);
            raised.Height = total;
            raised.HeightKnown = true;
        }
        return total;
    }

    /// <summary>Kerns a run from the font's legacy kern table, if that is what the font has.</summary>
    private void Kern(List<Shaping.Glyph> run)
    {
        Layout.Kerning? kerns = _font.LegacyKerning();
        if (kerns is null)
        {
            return;
        }
        Shaping.Glyph? previous = null;
        foreach (Shaping.Glyph g in run)
        {
            if (g.Kind != Shaping.MarkGlyph)
            {
                if (previous is not null)
                {
                    previous.Advance += kerns.Pair(previous.Id, g.Id);
                }
                previous = g;
            }
        }
    }

    private TextLine Line(List<Placed> placed, List<Layout.Shaped> glyphs, long width)
    {
        List<TextLine.Part> parts = new();
        var codes = new List<byte>();
        var run = new List<byte>();
        List<object> items = new();
        long pen = 0;
        long rise = 0;
        string said = "";
        foreach (Placed p in placed)
        {
            bool other = p.Y != rise || p.Said != said;
            if (other || p.X != pen)
            {
                if (run.Count > 0)
                {
                    items.Add(run.ToArray());
                    run.Clear();
                }
                if (other)
                {
                    if (items.Count > 0)
                    {
                        parts.Add(new TextLine.Part(rise, said, items));
                        items = new();
                    }
                    rise = p.Y;
                    said = p.Said;
                }
                if (p.X != pen)
                {
                    items.Add(pen - p.X);
                }
            }
            byte[] code = { (byte)(p.Glyph >> 8), (byte)p.Glyph };
            run.AddRange(code);
            codes.AddRange(code);
            pen = p.X + _font.GlyphWidth(p.Glyph);
        }
        if (run.Count > 0)
        {
            items.Add(run.ToArray());
            parts.Add(new TextLine.Part(rise, said, items));
        }
        return new TextLine(codes.ToArray(), width, parts, glyphs);
    }

    /// <summary>The feature for each letter's form: how it joins the letters around it.</summary>
    private static string[] JoiningForms(int[] chars)
    {
        int n = chars.Length;
        int[] joined = new int[n]; // 1 to the letter before, 2 to the letter after
        string[] output = new string[n];
        int previous = -1;
        int before = 0;
        for (int i = 0; i < n; i++)
        {
            int t = UnicodeText.JoiningType(chars[i]);
            output[i] = "";
            if (t == UnicodeText.Transparent)
            {
                continue;
            }
            if (previous >= 0
                    && (before == UnicodeText.JoinsLeft || before == UnicodeText.JoinsBoth || before == UnicodeText.JoinsAlways)
                    && (t == UnicodeText.JoinsRight || t == UnicodeText.JoinsBoth || t == UnicodeText.JoinsAlways))
            {
                joined[previous] |= 2;
                joined[i] |= 1;
            }
            previous = i;
            before = t;
        }
        string[] names = { "isol", "fina", "init", "medi" };
        for (int i = 0; i < n; i++)
        {
            int t = UnicodeText.JoiningType(chars[i]);
            if (UnicodeText.JoinsRight <= t && t <= UnicodeText.JoinsAlways)
            {
                output[i] = names[joined[i]];
            }
        }
        return output;
    }

    /// <summary>The script of each character; common ones take that of the one before, or else the one after.</summary>
    private static string[] Scripts(int[] chars)
    {
        string[] output = new string[chars.Length];
        string current = "";
        for (int i = 0; i < chars.Length; i++)
        {
            string tag = UnicodeText.ScriptTag(chars[i]);
            if (tag != "zyyy" && tag != "zinh")
            {
                if (current.Length == 0)
                {
                    Array.Fill(output, tag, 0, i);
                }
                current = tag;
            }
            output[i] = current;
        }
        if (current.Length == 0)
        {
            Array.Fill(output, "DFLT");
        }
        return output;
    }

    /// <summary>A letter and the marks the font has in place of <c>c</c>; empty if it has not.</summary>
    internal static List<int> Parts(TrueTypeFont font, int c)
    {
        List<int> output = new();
        while (font.Glyph(c) == 0)
        {
            int[]? parts = UnicodeText.Decompose(c);
            if (parts is null || font.Glyph(parts[1]) == 0)
            {
                return new List<int>();
            }
            c = parts[0];
            output.Insert(0, parts[1]);
        }
        output.Insert(0, c);
        return output;
    }

    private static int Place(int mark)
    {
        int c = UnicodeText.CombiningClass(mark);
        if (10 <= c && c <= 25)
        {
            return HebrewOrder.GetValueOrDefault(c, c);
        }
        return c == 33 ? 27 : 27 <= c && c <= 32 ? c + 1 : c; // the shadda is under the vowel
    }

    /// <summary>Marks on one letter in the order they are drawn, from the letter outward: canonical order, but
    /// Arabic as UTR #53 has it, and Hebrew with the points that change the letter first.</summary>
    private static List<int> InOrder(List<int> marks)
    {
        // A hamza or small letter goes nearest, unless another mark of its class comes before it.
        List<int> near = new();
        List<int> rest = new();
        HashSet<int> blocked = new();
        foreach (int m in marks.OrderBy(Place)) // a stable sort
        {
            if (Nearest.Contains(m) && !blocked.Contains(UnicodeText.CombiningClass(m)))
            {
                near.Add(m);
            }
            else
            {
                rest.Add(m);
                blocked.Add(UnicodeText.CombiningClass(m));
            }
        }
        near.AddRange(rest);
        return near;
    }

    /// <summary>Characters with the text they stand for and their forms: the marks of each letter in order, and
    /// a letter and mark as the one character the font has for them, or the reverse.</summary>
    private List<Formed> Ordered(int start, int limit)
    {
        List<Formed> output = new();
        int i = start;
        while (i < limit)
        {
            int end = i + 1;
            while (end < limit && UnicodeText.CombiningClass(_chars[end]) != 0)
            {
                end++;
            }
            int c = _chars[i];
            string form = _forms[i];
            List<int> marks = new();
            for (int k = i + 1; k < end; k++)
            {
                marks.Add(_chars[k]);
            }
            string text = UnicodeText.ToText(c);
            if (UnicodeText.CombiningClass(c) != 0) // marks without a letter
            {
                marks.Insert(0, c);
                text = "";
            }
            else if (_font.Glyph(c) == 0)
            {
                List<int> parts = Parts(_font, c);
                if (parts.Count > 0) // the marks it is made of stand for nothing themselves
                {
                    output.Add(new Formed(parts[0], text, form));
                    foreach (int m in parts.Skip(1))
                    {
                        output.Add(new Formed(m, "", ""));
                    }
                    text = "";
                }
            }
            marks = InOrder(marks);
            if (text.Length > 0)
            {
                int last = 0;
                List<int> rest = new();
                foreach (int m in marks)
                {
                    int whole = last != UnicodeText.CombiningClass(m) ? UnicodeText.Compose(c, m) : 0;
                    if (whole != 0 && _font.Glyph(whole) != 0)
                    {
                        c = whole;
                        text += UnicodeText.ToText(m);
                    }
                    else
                    {
                        last = UnicodeText.CombiningClass(m);
                        rest.Add(m);
                    }
                }
                output.Add(new Formed(c, text, form));
                marks = rest;
            }
            foreach (int m in marks)
            {
                output.Add(new Formed(m, UnicodeText.ToText(m), ""));
            }
            i = end;
        }
        return output;
    }
}
