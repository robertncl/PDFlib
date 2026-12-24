namespace PdfLib;

/// <summary>The OpenType layout tables of a font, for text that needs more than one glyph after another. Text
/// with letters written right to left or joined, or with combining marks, is shaped as the Unicode Standard and
/// the OpenType specification describe: the bidirectional algorithm gives the order of the line (see
/// <c>UnicodeText</c>); cursive letters, such as Arabic, get the form their neighbors call for (The Unicode
/// Standard, 9.2: the <c>isol</c>, <c>fina</c>, <c>medi</c> and <c>init</c> features; see <c>Paragraph</c>);
/// scripts written in syllables, such as Devanagari, are put in the order they are drawn (see <c>Syllables</c>);
/// all GSUB lookup types apply, for the features <c>ccmp</c>, <c>locl</c>, <c>rlig</c>, <c>calt</c>,
/// <c>rclt</c>, <c>liga</c> and <c>clig</c>, with lookup flags and the GDEF table; all GPOS lookup types apply,
/// for <c>kern</c>, <c>mark</c>, <c>mkmk</c>, <c>curs</c>, <c>dist</c>, <c>abvm</c> and <c>blwm</c>. A font is
/// not trusted. Reads are bounds-checked, tables are read when a glyph first needs them, and the work for a run
/// of text is limited: a table that is damaged, or asks for more, is left out, and the text drawn without it.</summary>
internal sealed class Shaping
{
    internal const int BaseGlyph = 1;
    internal const int LigatureGlyph = 2;
    internal const int MarkGlyph = 3;
    private const int MaxNesting = 6;

    private static readonly HashSet<string> Forms = new() { "isol", "fina", "medi", "init" };
    private static readonly string[][] CursiveStages =
    {
        new[] { "ccmp", "locl" }, new[] { "isol" }, new[] { "fina" }, new[] { "medi" }, new[] { "init" },
        new[] { "rlig" }, new[] { "calt", "rclt" }, new[] { "liga", "clig" },
    };
    private static readonly string[][] Stages = { new[] { "ccmp", "locl", "rlig", "calt", "rclt", "liga", "clig" } };
    private static readonly string[] Positioning = { "kern", "mark", "mkmk", "curs", "dist", "abvm", "blwm" };
    private static readonly HashSet<string> Known = CursiveStages.SelectMany(stage => stage).Concat(Positioning).ToHashSet();

    /// <summary>Reads the tables <paramref name="table"/> gives readers of. A damaged one is left out.</summary>
    public Shaping(Func<string, Layout.IReader?> table, int numGlyphs)
    {
        Classes = Read(table("GDEF"), r => new GlyphClasses(r));
        GlyphSubstitutions = Read(table("GSUB"), r => new Substitutions(r, Classes, numGlyphs));
        GlyphPositions = Read(table("GPOS"), r => new Positions(r, Classes, numGlyphs));
    }

    public GlyphClasses Classes { get; }

    public Substitutions GlyphSubstitutions { get; }

    public Positions GlyphPositions { get; }

    private static T Read<T>(Layout.IReader? table, Func<Layout.IReader?, T> read)
    {
        try
        {
            return read(table);
        }
        catch (FontFormatException)
        {
            return read(null);
        }
    }

    /// <summary>A glyph of a run of text, in logical order.</summary>
    internal sealed class Glyph
    {
        public int Id { get; set; }

        /// <summary>What it stands for; empty for all but the first glyph of a character.</summary>
        public string Text { get; set; }

        /// <summary>The characters of the run it stands for, a part of them or all.</summary>
        public int Start { get; set; }

        public int End { get; set; }

        /// <summary>Its class in the GDEF table.</summary>
        public int Kind { get; set; }

        /// <summary>The feature for its joining form, or empty.</summary>
        public string Form { get; }

        /// <summary>After a zero width non-joiner: not to be in a ligature with what is before.</summary>
        public bool Split { get; }

        /// <summary>Number of the ligature it is, or is a mark on.</summary>
        public int Ligature { get; set; }

        /// <summary>For a mark on a ligature, the component it is on, from 1; for a ligature, 0.</summary>
        public int Component { get; set; }

        /// <summary>Its place among the glyphs that replaced one glyph; for a ligature, minus its components.</summary>
        public int Part { get; set; }

        /// <summary>Number of that replacement.</summary>
        public int Sequence { get; set; }

        /// <summary>In font units.</summary>
        public long X { get; set; }

        public long Y { get; set; }

        public long Advance { get; set; }

        /// <summary>The glyph a mark is placed on: X and Y are from its origin.</summary>
        public Glyph? On { get; set; }

        /// <summary>The glyph whose height a cursive connection follows, by ChainY.</summary>
        public Glyph? Chain { get; set; }

        public long ChainY { get; set; }

        /// <summary>Whether a chain leads here.</summary>
        public bool Followed { get; set; }
        // Where it is drawn, in thousandths of the font size, and what the glyphs it is one of say.

        public long PlaceX { get; set; }

        public long PlaceY { get; set; }

        public long Height { get; set; }

        public bool HeightKnown { get; set; }

        public string Said { get; set; } = "";

        // For scripts written in syllables, see Syllables: what its character is, that character, its
        // syllable, its place there, the features it is for, whether a ligature or a multiple
        // substitution made it, and whether it is only there to control the shaping.

        public int KindOf { get; set; }

        public int Character { get; set; }

        public int Syllable { get; set; }

        public int Place { get; set; }

        public int Mask { get; set; }

        public bool Ligated { get; set; }

        public bool Multiplied { get; set; }

        public bool Hidden { get; set; }

        public Glyph(int glyph, string text, int kind, string form, bool split, int start, int end)
        {
            Id = glyph;
            Text = text;
            Kind = kind;
            Form = form;
            Split = split;
            Start = start;
            End = end;
        }
    }

    /// <summary>The GDEF table: classes of glyphs, and sets of marks.</summary>
    internal sealed class GlyphClasses
    {
        private readonly Layout.IReader? _r;
        private readonly int _sets;
        private readonly Dictionary<int, Layout.Coverage?> _cache = new();

        public GlyphClasses(Layout.IReader? r)
        {
            _r = r;
            if (r is null || r.U16(0) != 1)
            {
                return;
            }
            if (r.U16(4) != 0)
            {
                Classes = new Layout.ClassDef(r, r.U16(4));
            }
            if (r.U16(10) != 0)
            {
                Attachment = new Layout.ClassDef(r, r.U16(10));
            }
            if (r.U16(2) >= 2)
            {
                _sets = r.U16(12);
            }
        }

        public Layout.ClassDef? Classes { get; }

        public Layout.ClassDef? Attachment { get; }

        public bool InSet(int index, int glyph)
        {
            if (!_cache.TryGetValue(index, out Layout.Coverage? marks))
            {
                if (_sets != 0 && index < _r!.U16(_sets + 2))
                {
                    marks = new Layout.Coverage(_r, _sets + _r.U32(_sets + 4 + 4L * index));
                }
                _cache[index] = marks;
            }
            return marks is not null && marks.Index(glyph) >= 0;
        }
    }

    /// <summary>
    /// A lookup; <c>Candidates</c> are, for a glyph, the offset and coverage index of the subtables that cover it.
    /// </summary>
    internal sealed record Lookup(int Flag, int MarkSet, int Kind, long[] Subtables,
        Dictionary<int, List<(long At, int Index)>> Candidates);

    /// <summary>Whether a number from the font stands for a glyph.</summary>
    internal delegate bool Test(int value, int glyph);

    private static readonly Test Same = (value, glyph) => value == glyph;

    /// <summary>What GSUB and GPOS have in common: features, lookups, and contextual lookups.</summary>
    internal abstract class Table
    {
        private readonly Layout.IReader? _reader;
        private readonly int _extension; // the lookup types that are these
        private readonly int _context;
        private readonly int _chained;
        private readonly Dictionary<long, Layout.Coverage> _coverages = new();
        private readonly Dictionary<long, Layout.ClassDef> _classDefs = new();
        private readonly Dictionary<int, Lookup> _lookups = new();
        private readonly Dictionary<string, Dictionary<string, List<int>>> _features = new();
        // The run being shaped
        private long _work;
        private string _form = "";
        private readonly HashSet<string> _old = new(); // newer script tags the font has only the older one of

        private protected Table(Layout.IReader? r, GlyphClasses gdef, int numGlyphs, int extension, int context, int chained)
        {
            _reader = r is not null && r.U16(0) == 1 ? r : null;
            Gdef = gdef;
            NumGlyphs = numGlyphs;
            _extension = extension;
            _context = context;
            _chained = chained;
        }

        /// <summary>Set when it is found to be damaged, and not to be used any more.</summary>
        public bool Damaged { get; set; }

        private protected Layout.IReader R => _reader!;

        private protected GlyphClasses Gdef { get; }

        private protected int NumGlyphs { get; }

        private protected List<Glyph> Run { get; private set; } = new();

        private protected int Numbers { get; set; }

        /// <summary>Only glyphs with it in their mask.</summary>
        private protected int Bit { get; set; }

        /// <summary>Only within a syllable.</summary>
        private protected bool Inside { get; set; }

        // -- reading ----------------------------------------------------------------

        private protected Layout.Coverage GetCoverage(long at)
        {
            if (!_coverages.TryGetValue(at, out Layout.Coverage? found))
            {
                _coverages[at] = found = new Layout.Coverage(R, at);
            }
            return found;
        }

        private protected Layout.ClassDef GetClassDef(long at)
        {
            if (!_classDefs.TryGetValue(at, out Layout.ClassDef? found))
            {
                _classDefs[at] = found = new Layout.ClassDef(R, at);
            }
            return found;
        }

        /// <summary>The lookups of each feature for a script (its default language).</summary>
        private protected Dictionary<string, List<int>> Features(string script)
        {
            if (!_features.TryGetValue(script, out var found))
            {
                _features[script] = found = ReadFeatures(script);
            }
            return found;
        }

        private Dictionary<string, List<int>> ReadFeatures(string script)
        {
            var output = new Dictionary<string, List<int>>();
            if (_reader is null)
            {
                return output;
            }
            int scriptList = R.U16(4);
            int featureList = R.U16(6);
            Dictionary<string, long> scripts = new();
            int count = R.U16(scriptList);
            for (int i = 0; i < count; i++)
            {
                scripts.TryAdd(R.Tag(scriptList + 2 + 6L * i), (long)scriptList + R.U16(scriptList + 6 + 6L * i));
            }
            long table = 0;
            string newer = Syllables.NewTag(script);
            if (newer != script && !scripts.ContainsKey(newer) && scripts.ContainsKey(script))
            {
                _old.Add(newer);
            }
            foreach (string name in new[] { newer, script, "DFLT", "dflt", "latn" })
            {
                if (scripts.TryGetValue(name, out table))
                {
                    break;
                }
            }
            if (table == 0 || R.U16(table) == 0)
            {
                return output;
            }
            long at = table + R.U16(table);
            List<int> indexes = new();
            int indexCount = R.Take(R.U16(at + 4));
            for (int k = 0; k < indexCount; k++)
            {
                indexes.Add(R.U16(at + 6 + 2L * k));
            }
            int required = R.U16(at + 2);
            if (required != 0xFFFF)
            {
                indexes.Add(required);
            }
            int featureCount = R.U16(featureList);
            HashSet<int> seen = new();
            foreach (int f in indexes)
            {
                if (f >= featureCount || !seen.Add(f))
                {
                    continue;
                }
                long feature = (long)featureList + R.U16(featureList + 6 + 6L * f);
                List<int> found = new();
                int lookupCount = R.Take(R.U16(feature + 2));
                for (int k = 0; k < lookupCount; k++)
                {
                    found.Add(R.U16(feature + 4 + 2L * k));
                }
                string tag = R.Tag(featureList + 2 + 6L * f);
                if (f == required && !Known.Contains(tag))
                {
                    tag = _extension == 7 ? "ccmp" : "dist"; // always applied
                }
                if (!output.TryGetValue(tag, out var all))
                {
                    output[tag] = all = new List<int>();
                }
                all.AddRange(found);
            }
            return output;
        }

        /// <summary>Whether the font follows the older specification of the script with (newer) tag
        /// <paramref name="tag"/>.</summary>
        public bool HasOldTag(string tag) => _old.Contains(tag);

        private protected Lookup? GetLookup(int index)
        {
            if (_lookups.TryGetValue(index, out Lookup? found))
            {
                return found;
            }
            int list = R.U16(8);
            if (index >= R.U16(list))
            {
                return null;
            }
            long at = (long)list + R.U16(list + 2 + 2L * index);
            int kind = R.U16(at);
            int flag = R.U16(at + 2);
            int count = R.Take(R.U16(at + 4));
            long[] subtables = new long[count];
            for (int k = 0; k < count; k++)
            {
                subtables[k] = at + R.U16(at + 6 + 2L * k);
            }
            int markSet = (flag & 0x10) != 0 ? R.U16(at + 6 + 2L * count) : 0;
            if (kind == _extension)
            {
                for (int k = 0; k < count; k++)
                {
                    long sub = subtables[k];
                    int actual = R.U16(sub + 2);
                    if (R.U16(sub) != 1 || actual == _extension || k > 0 && actual != kind)
                    {
                        throw new FontFormatException("a layout table's _extension subtables do not agree");
                    }
                    kind = actual;
                    subtables[k] = sub + R.U32(sub + 4);
                }
            }
            found = new Lookup(flag, markSet, kind, subtables, new());
            _lookups[index] = found;
            return found;
        }

        /// <summary>The subtables of a lookup that cover <c>glyph</c>.</summary>
        private List<(long At, int Index)> Candidates(Lookup lookup, int glyph)
        {
            if (!lookup.Candidates.TryGetValue(glyph, out var found))
            {
                found = new List<(long, int)>();
                Step(lookup.Subtables.Length);
                foreach (long at in lookup.Subtables)
                {
                    long offset = at + 2;
                    if ((lookup.Kind == _context || lookup.Kind == _chained) && R.U16(at) == 3)
                    {
                        offset = lookup.Kind == _context ? at + 6 : at + 4 + 2L * R.U16(at + 2) + 2;
                    }
                    int index = GetCoverage(at + R.U16(offset)).Index(glyph);
                    if (index >= 0)
                    {
                        found.Add((at, index));
                    }
                }
                lookup.Candidates[glyph] = found;
            }
            return found;
        }

        // -- applying lookups ----------------------------------------------------------

        /// <summary>Puts other glyphs in the place of the run, which is returned.</summary>
        private protected List<Glyph> Swap(List<Glyph> glyphs)
        {
            List<Glyph> before = Run;
            Run = glyphs;
            return before;
        }

        private protected void Begin(List<Glyph> glyphs)
        {
            Run = glyphs;
            _work = 65536 + 4096L * glyphs.Count;
            _form = "";
        }

        private protected void Step(int count = 1)
        {
            _work -= count;
            if (_work < 0)
            {
                throw new FontFormatException("the font's layout tables take too much work");
            }
        }

        /// <summary>Applies lookups, in order, over the run; each to the glyphs with its form, if it has one.</summary>
        private protected void ApplyLookups(SortedDictionary<int, string> chosen)
        {
            foreach (var (index, form) in chosen)
            {
                Lookup? lookup = GetLookup(index);
                if (lookup is null)
                {
                    continue;
                }
                _form = form;
                if (lookup.Kind == 8 && _extension == 7) // reverse chaining: from the end
                {
                    for (int k = Run.Count - 1; k >= 0; k--)
                    {
                        Step();
                        if (Takes(k) && !Skips(lookup, k))
                        {
                            Apply(lookup, k, 0);
                        }
                    }
                    continue;
                }
                int i = 0;
                while (i < Run.Count)
                {
                    Step();
                    int after = Takes(i) && !Skips(lookup, i) ? Apply(lookup, i, 0) : -1;
                    i = after >= 0 ? after : i + 1;
                }
            }
        }

        private bool Takes(int i)
        {
            Glyph g = Run[i];
            return (_form.Length == 0 || g.Form == _form) && (Bit == 0 || (g.Mask & Bit) != 0);
        }

        /// <summary>Whether the lookup's flags say to pass over glyph <c>i</c>.</summary>
        private protected bool Skips(Lookup lookup, int i)
        {
            return Skips(lookup.Flag, lookup.MarkSet, i);
        }

        private protected bool Skips(int flag, int markSet, int i)
        {
            if ((flag & 0xFF1E) == 0)
            {
                return false;
            }
            Glyph g = Run[i];
            if (g.Kind == BaseGlyph)
            {
                return (flag & 2) != 0;
            }
            if (g.Kind == LigatureGlyph)
            {
                return (flag & 4) != 0;
            }
            if (g.Kind != MarkGlyph)
            {
                return false;
            }
            if ((flag & 8) != 0)
            {
                return true;
            }
            if ((flag & 0x10) != 0)
            {
                return !Gdef.InSet(markSet, g.Id);
            }
            if ((flag & 0xFF00) != 0)
            {
                return Gdef.Attachment is null || Gdef.Attachment.Of(g.Id) != flag >> 8;
            }
            return false;
        }

        /// <summary>The glyph after <c>i</c>, or before it with <c>by</c> -1, that the lookup does not pass
        /// over; or -1.</summary>
        private protected int Next(Lookup lookup, int i, int by)
        {
            int syllable = Run[i].Syllable;
            for (i += by; i >= 0 && i < Run.Count; i += by)
            {
                Step();
                if (Inside && Run[i].Syllable != syllable)
                {
                    return -1;
                }
                if (!Skips(lookup, i))
                {
                    return i;
                }
            }
            return -1;
        }

        /// <summary>Applies a lookup at glyph <c>i</c>: where to go on, or -1 if it does not apply.</summary>
        private protected int Apply(Lookup lookup, int i, int depth)
        {
            foreach (var (at, index) in Candidates(lookup, Run[i].Id))
            {
                Step();
                int after;
                if (lookup.Kind == _context)
                {
                    after = Context(lookup, at, index, i, depth);
                }
                else if (lookup.Kind == _chained)
                {
                    after = Chained(lookup, at, index, i, depth);
                }
                else
                {
                    after = Subtable(lookup, at, index, i);
                }
                if (after >= 0)
                {
                    return after;
                }
            }
            return -1;
        }

        private protected abstract int Subtable(Lookup lookup, long at, int index, int i);

        /// <summary>The places of an input sequence: glyph <c>i</c> and <c>count</c> - 1 others, described from
        /// <c>at</c>.</summary>
        private protected List<int>? Input(Lookup lookup, int i, long at, int count, Test test)
        {
            List<int> places = new();
            places.Add(i);
            Glyph first = Run[i];
            for (int k = 0; k < count - 1; k++)
            {
                i = Next(lookup, i, 1);
                if (i < 0 || !Takes(i) || !test(R.U16(at + 2L * k), Run[i].Id))
                {
                    return null;
                }
                Glyph g = Run[i];
                if (first.Ligature != 0 && first.Component != 0)
                {
                    // Marks on different parts of a ligature have nothing in common.
                    if (g.Ligature != first.Ligature || g.Component != first.Component)
                    {
                        return null;
                    }
                }
                else if (g.Ligature != 0 && g.Component != 0 && g.Ligature != first.Ligature)
                {
                    return null;
                }
                places.Add(i);
            }
            return places;
        }

        private protected bool Around(Lookup lookup, int i, long at, int count, Test test, int by)
        {
            for (int k = 0; k < count; k++)
            {
                while (true)
                {
                    i = Next(lookup, i, by);
                    if (i < 0)
                    {
                        return false;
                    }
                    if (test(R.U16(at + 2L * k), Run[i].Id))
                    {
                        break;
                    }
                    if (!Run[i].Hidden)
                    {
                        return false;
                    }
                }
            }
            return true;
        }

        /// <summary>The offset of the rules for a glyph or class, or -1.</summary>
        private long Rules(long at, long sets, int index)
        {
            if (index >= R.U16(sets))
            {
                return -1;
            }
            int offset = R.U16(sets + 2 + 2L * index);
            return offset == 0 ? -1 : at + offset;
        }

        private int Context(Lookup lookup, long at, int index, int i, int depth)
        {
            int format = R.U16(at);
            if (format == 3)
            {
                int count = R.U16(at + 2);
                int records = R.U16(at + 4);
                List<int>? places = Input(lookup, i, at + 8, count, (v, g) => GetCoverage(at + v).Index(g) >= 0);
                return places is null || count == 0 ? -1 : Nested(places, at + 6 + 2L * count, records, depth);
            }
            long sets;
            Test test;
            if (format == 1)
            {
                sets = at + 4;
                test = Same;
            }
            else if (format == 2)
            {
                Layout.ClassDef classes = GetClassDef(at + R.U16(at + 4));
                index = classes.Of(Run[i].Id);
                sets = at + 6;
                test = (v, g) => classes.Of(g) == v;
            }
            else
            {
                throw new FontFormatException("unknown _context format " + format);
            }
            long rules = Rules(at, sets, index);
            if (rules < 0)
            {
                return -1;
            }
            int ruleCount = R.U16(rules);
            for (int k = 0; k < ruleCount; k++)
            {
                Step();
                long rule = rules + R.U16(rules + 2 + 2L * k);
                int count = R.U16(rule);
                int records = R.U16(rule + 2);
                if (count == 0)
                {
                    continue;
                }
                List<int>? places = Input(lookup, i, rule + 4, count, test);
                if (places is not null)
                {
                    return Nested(places, rule + 2 + 2L * count, records, depth);
                }
            }
            return -1;
        }

        private int Chained(Lookup lookup, long at, int index, int i, int depth)
        {
            int format = R.U16(at);
            if (format == 3)
            {
                Test test = (v, g) => GetCoverage(at + v).Index(g) >= 0;
                return ChainRule(lookup, at + 2, i, depth, test, test, test, 1);
            }
            long sets;
            Test before = Same;
            Test inside = Same;
            Test behind = Same;
            if (format == 1)
            {
                sets = at + 4;
            }
            else if (format == 2)
            {
                Layout.ClassDef first = GetClassDef(at + R.U16(at + 4));
                Layout.ClassDef second = GetClassDef(at + R.U16(at + 6));
                Layout.ClassDef third = GetClassDef(at + R.U16(at + 8));
                index = second.Of(Run[i].Id);
                sets = at + 10;
                before = (v, g) => first.Of(g) == v;
                inside = (v, g) => second.Of(g) == v;
                behind = (v, g) => third.Of(g) == v;
            }
            else
            {
                throw new FontFormatException("unknown _chained _context format " + format);
            }
            long rules = Rules(at, sets, index);
            if (rules < 0)
            {
                return -1;
            }
            int ruleCount = R.U16(rules);
            for (int k = 0; k < ruleCount; k++)
            {
                Step();
                int after = ChainRule(lookup, rules + R.U16(rules + 2 + 2L * k), i, depth, before, inside, behind, 0);
                if (after >= 0)
                {
                    return after;
                }
            }
            return -1;
        }

        /// <summary>A rule: glyphs before, the input (its first glyph too if <c>first</c> is 1), glyphs after,
        /// and what to do.</summary>
        private int ChainRule(Lookup lookup, long at, int i, int depth, Test beforeTest, Test insideTest,
                Test behindTest, int first)
        {
            int before = R.U16(at);
            long inside = at + 2 + 2L * before;
            int count = R.U16(inside);
            if (count == 0)
            {
                return -1;
            }
            long behind = inside + 2 + 2L * (count - 1 + first);
            int after = R.U16(behind);
            List<int>? places = Input(lookup, i, inside + 2 + 2L * first, count, insideTest);
            if (places is null || !Around(lookup, i, at + 2, before, beforeTest, -1)
                    || !Around(lookup, places[^1], behind + 2, after, behindTest, 1))
            {
                return -1;
            }
            long actions = behind + 2 + 2L * after;
            return Nested(places, actions + 2, R.U16(actions), depth);
        }

        /// <summary>Applies the lookups of a contextual rule at places of its input.</summary>
        private int Nested(List<int> places, long at, int records, int depth)
        {
            int end = places[^1] + 1;
            if (depth >= MaxNesting)
            {
                return end;
            }
            for (int k = 0; k < records; k++)
            {
                Step();
                int which = R.U16(at + 4L * k);
                int index = R.U16(at + 4L * k + 2);
                if (which >= places.Count || places[which] >= Run.Count)
                {
                    continue;
                }
                Lookup? lookup = GetLookup(index);
                if (lookup is null)
                {
                    continue;
                }
                int place = places[which];
                int length = Run.Count;
                Apply(lookup, place, depth + 1);
                int change = Run.Count - length;
                if (change == 0)
                {
                    continue;
                }
                end = Math.Max(end + change, place);
                List<int> moved = places.GetRange(0, which + 1);
                for (int n = 1; n <= change; n++) // new glyphs come after the one they replace part of
                {
                    moved.Add(place + n);
                }
                for (int n = which + 1 + Math.Max(-change, 0); n < places.Count; n++)
                {
                    moved.Add(places[n] + change);
                }
                places = moved;
            }
            return end;
        }
    }

    /// <summary>The GSUB table.</summary>
    internal sealed class Substitutions : Table
    {
        private readonly Dictionary<string, bool> _made = new();
        private Dictionary<string, List<int>> _now = new(); // the features of the script being shaped
        private int _longest;

        public Substitutions(Layout.IReader? r, GlyphClasses gdef, int numGlyphs)
            : base(r, gdef, numGlyphs, 7, 5, 6)
        {
        }

        /// <summary>Replaces glyphs of a run.</summary>
        public void Apply(List<Glyph> glyphs, string script, bool cursive, bool ligatures)
        {
            Dictionary<string, List<int>> features = Features(script);
            Begin(glyphs);
            _longest = 1024 + 32 * glyphs.Count;
            foreach (string[] stage in cursive ? CursiveStages : Stages)
            {
                SortedDictionary<int, string> chosen = new();
                foreach (string tag in stage)
                {
                    if (ligatures || tag != "liga" && tag != "clig")
                    {
                        foreach (int index in features.GetValueOrDefault(tag) ?? new List<int>())
                        {
                            chosen[index] = Forms.Contains(tag) ? tag : "";
                        }
                    }
                }
                ApplyLookups(chosen);
            }
        }

        // For scripts written in syllables

        public void Use(string script) => _now = Features(script);

        public void Start(List<Glyph> glyphs)
        {
            Begin(glyphs);
            _longest = 1024 + 32 * glyphs.Count;
        }

        /// <summary>Applies features, each to the glyphs with a bit in their mask (0: to all), together: in the order
        /// of their lookups. <paramref name="within"/> a syllable, but for those that are <paramref name="free"/>.</summary>
        public void Stage(List<Syllables.Feature> features, bool within, List<Syllables.Feature> free)
        {
            SortedDictionary<int, (int Bit, bool Within)> chosen = new();
            for (int k = 0; k < 2; k++)
            {
                foreach (Syllables.Feature feature in k == 0 ? features : free)
                {
                    foreach (int index in _now.GetValueOrDefault(feature.Tag) ?? new List<int>())
                    {
                        (int Bit, bool Within) scope = (feature.Bit, k == 0 && within);
                        if (chosen.TryGetValue(index, out var old))
                        {
                            scope = (old.Bit != 0 && scope.Bit != 0 ? old.Bit | scope.Bit : 0, old.Within && scope.Within);
                        }
                        chosen[index] = scope;
                    }
                }
            }
            foreach (var (index, scope) in chosen)
            {
                (Bit, Inside) = scope;
                ApplyLookups(new SortedDictionary<int, string> { [index] = "" });
            }
            (Bit, Inside) = (0, false);
        }

        /// <summary>The glyphs, without those that only controlled the shaping.</summary>
        public List<Glyph> End()
        {
            List<Glyph> output = new();
            foreach (Glyph g in Run)
            {
                if (!g.Hidden)
                {
                    output.Add(g);
                }
                else if (output.Count > 0)
                {
                    output[^1].End = Math.Max(output[^1].End, g.End);
                }
            }
            return output;
        }

        /// <summary>Whether a feature replaces these glyphs, with nothing around them.</summary>
        public bool Makes(string tag, params int[] glyphs)
        {
            if (!_now.TryGetValue(tag, out List<int>? lookups))
            {
                return false;
            }
            string key = tag + string.Join(',', glyphs);
            if (!_made.TryGetValue(key, out bool found))
            {
                List<Glyph> kept = Run;
                foreach (int index in lookups)
                {
                    Lookup? lookup = GetLookup(index);
                    Swap(glyphs.Select(id =>
                    {
                        Glyph g = new(id, "", BaseGlyph, "", false, 0, 0);
                        Set(g, id);
                        return g;
                    }).ToList());
                    if (lookup is not null && !Skips(lookup, 0) && Apply(lookup, 0, 0) == Run.Count)
                    {
                        found = true;
                        break;
                    }
                }
                Swap(kept);
                _made[key] = found;
            }
            return found;
        }

        /// <summary>Notes the class of a glyph as the character map gives it.</summary>
        public void Classify(Glyph g, int c)
        {
            g.Kind = Gdef.Classes is not null ? Gdef.Classes.Of(g.Id)
                : UnicodeText.CombiningClass(c) != 0 || UnicodeText.BidiClass(c) == UnicodeText.NSM ? MarkGlyph : BaseGlyph;
        }

        private void Set(Glyph g, int glyph)
        {
            g.Id = glyph;
            if (Gdef.Classes is not null)
            {
                g.Kind = Gdef.Classes.Of(glyph);
            }
        }

        private protected override int Subtable(Lookup lookup, long at, int index, int i)
        {
            Glyph g = Run[i];
            int kind = lookup.Kind;
            int format = R.U16(at);
            if (kind == 1)
            {
                int replacement;
                if (format == 1)
                {
                    replacement = (g.Id + R.U16(at + 4)) & 0xFFFF;
                }
                else if (format == 2 && index < R.U16(at + 4))
                {
                    replacement = R.U16(at + 6 + 2L * index);
                }
                else
                {
                    return -1;
                }
                if (replacement >= NumGlyphs)
                {
                    return -1;
                }
                Set(g, replacement);
                return i + 1;
            }
            if (kind == 2 || kind == 3)
            {
                if (format != 1 || index >= R.U16(at + 4))
                {
                    return -1;
                }
                long sequence = at + R.U16(at + 6 + 2L * index);
                int count = R.U16(sequence);
                if (kind == 3)
                {
                    if (count == 0)
                    {
                        return -1;
                    }
                    count = 1; // the first alternate
                }
                if (Run.Count + count > _longest) // before they are read: subtables can share a long sequence
                {
                    return -1;
                }
                Step(count);
                var glyphs = new int[count];
                for (int k = 0; k < count; k++)
                {
                    glyphs[k] = R.U16(sequence + 2 + 2L * k);
                }
                return Multiple(i, glyphs);
            }
            if (kind == 4)
            {
                return format == 1 ? Ligature(lookup, at, index, i) : -1;
            }
            if (kind == 8)
            {
                return format == 1 ? Reverse(lookup, at, index, i) : -1;
            }
            return -1;
        }

        private int Multiple(int i, int[] glyphs)
        {
            Glyph g = Run[i];
            foreach (int glyph in glyphs)
            {
                if (glyph >= NumGlyphs)
                {
                    return -1;
                }
            }
            if (glyphs.Length == 0)
            {
                if (i + 1 < Run.Count)
                {
                    Glyph after = Run[i + 1];
                    after.Text = g.Text + after.Text;
                    after.Start = Math.Min(g.Start, after.Start);
                }
                else if (i > 0)
                {
                    Glyph before = Run[i - 1];
                    before.Text += g.Text;
                    before.End = Math.Max(g.End, before.End);
                }
                Run.RemoveAt(i);
                return i;
            }
            Set(g, glyphs[0]);
            if (glyphs.Length > 1)
            {
                Numbers++;
                List<Glyph> more = new();
                for (int k = 1; k < glyphs.Length; k++)
                {
                    Glyph part = new Glyph(glyphs[k], "", g.Kind, g.Form, false, g.Start, g.End);
                    Set(part, glyphs[k]);
                    part.Ligature = g.Ligature;
                    part.Component = g.Component;
                    part.Part = k;
                    part.Sequence = Numbers;
                    part.KindOf = g.KindOf;
                    part.Character = g.Character;
                    part.Syllable = g.Syllable;
                    part.Place = g.Place;
                    part.Mask = g.Mask;
                    part.Ligated = g.Ligated;
                    part.Multiplied = true;
                    part.Hidden = g.Hidden;
                    more.Add(part);
                }
                g.Part = 0;
                g.Sequence = Numbers;
                g.Multiplied = true;
                Run.InsertRange(i + 1, more);
            }
            return i + glyphs.Length;
        }

        private int Ligature(Lookup lookup, long at, int index, int i)
        {
            if (index >= R.U16(at + 4))
            {
                return -1;
            }
            long ligatures = at + R.U16(at + 6 + 2L * index);
            int ligatureCount = R.U16(ligatures);
            for (int k = 0; k < ligatureCount; k++)
            {
                Step();
                long ligature = ligatures + R.U16(ligatures + 2 + 2L * k);
                int glyph = R.U16(ligature);
                int count = R.U16(ligature + 2);
                if (glyph >= NumGlyphs || count == 0)
                {
                    continue;
                }
                List<int>? places = Input(lookup, i, ligature + 4, count, Same);
                if (places is null)
                {
                    continue;
                }
                int last = places[^1];
                bool split = false;
                for (int p = i + 1; p <= last; p++)
                {
                    split |= Run[p].Split;
                }
                if (split)
                {
                    continue;
                }
                Join(places, glyph);
                return i + 1 + (last - i) - (count - 1);
            }
            return -1;
        }

        /// <summary>Makes the glyphs at <c>places</c> one; the marks between and after them note the part they
        /// are on.</summary>
        private void Join(List<int> places, int glyph)
        {
            Glyph first = Run[places[0]];
            if (places.Count > 1)
            {
                bool marks = true;
                var text = new System.Text.StringBuilder();
                int start = first.Start;
                int end = first.End;
                foreach (int p in places)
                {
                    Glyph g = Run[p];
                    marks &= g.Kind == MarkGlyph;
                    text.Append(g.Text);
                    start = Math.Min(start, g.Start);
                    end = Math.Max(end, g.End);
                }
                int number = first.Ligature;
                int component = first.Component;
                if (!marks) // marks that make one mark stay on what the first was on
                {
                    number = ++Numbers;
                    component = 0;
                    int parts = 0; // components so far
                    for (int k = 0; k < places.Count; k++)
                    {
                        parts += Note(places, k, number, parts);
                    }
                    first.Part = -parts; // a ligature of this many components
                }
                first.Text = text.ToString();
                first.Start = start;
                first.End = end;
                for (int k = places.Count - 1; k > 0; k--)
                {
                    Run.RemoveAt(places[k]);
                }
                first.Ligature = number;
                first.Component = component;
                first.Ligated = true;
                first.Multiplied = false;
                first.Hidden = false;
                if (Gdef.Classes is null && !marks)
                {
                    first.Kind = LigatureGlyph;
                }
            }
            Set(first, glyph);
        }

        /// <summary>Notes for the marks after glyph <c>k</c> of a new ligature, up to the next, the component
        /// they are on; returns how many components the glyph has itself.</summary>
        private int Note(List<int> places, int k, int number, int parts)
        {
            Glyph g = Run[places[k]];
            int old = g.Ligature;
            int size = g.Part < 0 ? -g.Part : 1;
            bool last = k + 1 == places.Count;
            int end = last ? Run.Count : places[k + 1];
            for (int q = places[k] + 1; q < end; q++)
            {
                Glyph mark = Run[q];
                bool same = old != 0 && mark.Ligature == old;
                if (mark.Kind != MarkGlyph || last && !same)
                {
                    if (last)
                    {
                        break;
                    }
                    continue;
                }
                int on = same && mark.Component != 0 ? mark.Component : size;
                mark.Ligature = number;
                mark.Component = parts + Math.Min(on, size);
            }
            return size;
        }

        private int Reverse(Lookup lookup, long at, int index, int i)
        {
            Test test = (v, g) => GetCoverage(at + v).Index(g) >= 0;
            int before = R.U16(at + 4);
            long behind = at + 6 + 2L * before;
            int after = R.U16(behind);
            long glyphs = behind + 2 + 2L * after;
            if (index >= R.U16(glyphs) || !Around(lookup, i, at + 6, before, test, -1)
                    || !Around(lookup, i, behind + 2, after, test, 1))
            {
                return -1;
            }
            int glyph = R.U16(glyphs + 2 + 2L * index);
            if (glyph >= NumGlyphs)
            {
                return -1;
            }
            Set(Run[i], glyph);
            return i + 1;
        }
    }

    /// <summary>The GPOS table.</summary>
    internal sealed class Positions : Table
    {
        private bool _rtl;

        public Positions(Layout.IReader? r, GlyphClasses gdef, int numGlyphs)
            : base(r, gdef, numGlyphs, 9, 7, 8)
        {
        }

        public void Apply(List<Glyph> glyphs, string script, bool rtl, bool kerning)
        {
            Dictionary<string, List<int>> features = Features(script);
            Begin(glyphs);
            _rtl = rtl;
            SortedDictionary<int, string> chosen = new();
            foreach (string tag in Positioning)
            {
                if (kerning || tag != "kern")
                {
                    foreach (int index in features.GetValueOrDefault(tag) ?? new List<int>())
                    {
                        chosen[index] = "";
                    }
                }
            }
            ApplyLookups(chosen);
        }

        private static int Bits(int value)
        {
            return System.Numerics.BitOperations.PopCount((uint)(value & 0xFF));
        }

        /// <summary>Moves a glyph by a value record.</summary>
        private void Value(Glyph g, long at, int format)
        {
            if ((format & 1) != 0)
            {
                g.X += R.I16(at);
                at += 2;
            }
            if ((format & 2) != 0)
            {
                g.Y += R.I16(at);
                at += 2;
            }
            if ((format & 4) != 0)
            {
                g.Advance += R.I16(at);
            }
        }

        private int[] Anchor(long at)
        {
            int format = R.U16(at);
            if (format < 1 || format > 3)
            {
                throw new FontFormatException("unknown anchor format");
            }
            return new[] { R.I16(at + 2), R.I16(at + 4) };
        }

        private protected override int Subtable(Lookup lookup, long at, int index, int i)
        {
            int kind = lookup.Kind;
            int format = R.U16(at);
            if (kind == 1)
            {
                int values = R.U16(at + 4);
                if (format == 1)
                {
                    Value(Run[i], at + 6, values);
                }
                else if (format == 2 && index < R.U16(at + 6))
                {
                    Value(Run[i], at + 8 + index * 2L * Bits(values), values);
                }
                else
                {
                    return -1;
                }
                return i + 1;
            }
            if (kind == 2)
            {
                return Pair(lookup, at, index, i, format);
            }
            if (format != 1)
            {
                return -1;
            }
            return kind switch
            {
                3 => Cursive(lookup, at, index, i),
                4 => MarkToBase(at, index, i),
                5 => MarkToLigature(at, index, i),
                6 => MarkToMark(lookup, at, index, i),
                _ => -1,
            };
        }

        private int Pair(Lookup lookup, long at, int index, int i, int format)
        {
            int j = Next(lookup, i, 1);
            if (j < 0)
            {
                return -1;
            }
            int first = R.U16(at + 4);
            int second = R.U16(at + 6);
            int size1 = 2 * Bits(first);
            int size2 = 2 * Bits(second);
            int glyph = Run[j].Id;
            long values = -1;
            if (format == 1)
            {
                if (index >= R.U16(at + 8))
                {
                    return -1;
                }
                long pairs = at + R.U16(at + 10 + 2L * index);
                long size = 2 + size1 + size2;
                int low = 0;
                int high = R.U16(pairs) - 1;
                while (low <= high)
                {
                    int middle = (low + high) / 2;
                    long record = pairs + 2 + size * middle;
                    int found = R.U16(record);
                    if (found < glyph)
                    {
                        low = middle + 1;
                    }
                    else if (found > glyph)
                    {
                        high = middle - 1;
                    }
                    else
                    {
                        values = record + 2;
                        break;
                    }
                }
                if (values < 0)
                {
                    return -1;
                }
            }
            else if (format == 2)
            {
                int class1 = GetClassDef(at + R.U16(at + 8)).Of(Run[i].Id);
                int class2 = GetClassDef(at + R.U16(at + 10)).Of(glyph);
                int count1 = R.U16(at + 12);
                int count2 = R.U16(at + 14);
                if (class1 >= count1 || class2 >= count2)
                {
                    return -1;
                }
                values = at + 16 + (size1 + size2) * ((long)class1 * count2 + class2);
            }
            else
            {
                return -1;
            }
            Value(Run[i], values, first);
            Value(Run[j], values + size1, second);
            return second != 0 ? j + 1 : j;
        }

        /// <summary>Connects the exit of the glyph before to the entry of glyph <c>i</c>.</summary>
        private int Cursive(Lookup lookup, long at, int index, int i)
        {
            if (index >= R.U16(at + 4) || R.U16(at + 6 + 4L * index) == 0)
            {
                return -1;
            }
            int j = Next(lookup, i, -1);
            if (j < 0)
            {
                return -1;
            }
            int before = GetCoverage(at + R.U16(at + 2)).Index(Run[j].Id);
            if (before < 0 || before >= R.U16(at + 4) || R.U16(at + 8 + 4L * before) == 0)
            {
                return -1;
            }
            int[] exit = Anchor(at + R.U16(at + 8 + 4L * before));
            int[] entry = Anchor(at + R.U16(at + 6 + 4L * index));
            Glyph first = Run[j];
            Glyph second = Run[i];
            if (_rtl)
            {
                long move = exit[0] + first.X;
                first.Advance -= move;
                first.X -= move;
                second.Advance = entry[0] + second.X;
            }
            else
            {
                first.Advance = exit[0] + first.X;
                long move = entry[0] + second.X;
                second.Advance -= move;
                second.X -= move;
            }
            // Which of the two keeps its height depends on the lookup's flag.
            if ((lookup.Flag & 1) != 0)
            {
                Hang(first, second, entry[1] - exit[1]);
            }
            else
            {
                Hang(second, first, exit[1] - entry[1]);
            }
            return i + 1;
        }

        /// <summary>Makes <c>child</c> follow the height of <c>parent</c>; what it followed before now follows
        /// it.</summary>
        private void Hang(Glyph child, Glyph parent, long rise)
        {
            Glyph? ahead = child.Followed ? parent.Chain : null;
            while (ahead is not null && ahead != child)
            {
                Step();
                ahead = ahead.Chain;
            }
            if (ahead == child && parent.Chain != child)
            {
                return; // it would follow itself
            }
            Glyph node = child;
            Glyph newParent = parent;
            long newRise = rise;
            while (true)
            {
                Step();
                Glyph? oldParent = node.Chain;
                long oldRise = node.ChainY;
                node.Chain = newParent;
                node.ChainY = newRise;
                newParent.Followed = true;
                if (oldParent is null || oldParent == parent)
                {
                    break;
                }
                newParent = node;
                node = oldParent;
                newRise = -oldRise;
            }
            if (parent.Chain == child)
            {
                parent.Chain = null;
                parent.ChainY = 0;
            }
        }

        /// <summary>Puts mark <c>i</c> on glyph <c>j</c>: anchor <c>row</c> of the anchors at
        /// <c>baseAnchors</c>, in the mark's class.</summary>
        private int Attach(int i, int j, long marks, int markIndex, long baseAnchors, int row, int columns)
        {
            if (markIndex >= R.U16(marks) || row >= R.U16(baseAnchors) && columns != 0)
            {
                return -1;
            }
            long record = marks + 2 + 4L * markIndex;
            int markClass = R.U16(record);
            if (markClass >= columns)
            {
                return -1;
            }
            int offset = R.U16(baseAnchors + 2 + 2 * ((long)row * columns + markClass));
            if (offset == 0)
            {
                return -1;
            }
            int[] mark = Anchor(marks + R.U16(record + 2));
            int[] on = Anchor(baseAnchors + offset);
            Glyph g = Run[i];
            g.X = on[0] - mark[0];
            g.Y = on[1] - mark[1];
            g.On = Run[j];
            return i + 1;
        }

        /// <summary>The glyph before <c>i</c> that is not a mark.</summary>
        private int LetterBefore(int i)
        {
            i--;
            while (i >= 0 && Run[i].Kind == MarkGlyph)
            {
                Step();
                i--;
            }
            return i;
        }

        private int MarkToBase(long at, int index, int i)
        {
            int j = LetterBefore(i);
            // Of the glyphs that replaced one glyph, marks go on the first, unless a mark is among them.
            while (j > 0 && Run[j].Part > 0 && Run[j - 1].Sequence == Run[j].Sequence
                    && Run[j - 1].Part == Run[j].Part - 1 && Run[j - 1].Kind != MarkGlyph)
            {
                Step();
                if (GetCoverage(at + R.U16(at + 4)).Index(Run[j].Id) >= 0)
                {
                    break; // but the font may place them on another
                }
                j--;
            }
            if (j < 0)
            {
                return -1;
            }
            int found = GetCoverage(at + R.U16(at + 4)).Index(Run[j].Id);
            if (found < 0)
            {
                return -1;
            }
            return Attach(i, j, at + R.U16(at + 8), index, at + R.U16(at + 10), found, R.U16(at + 6));
        }

        private int MarkToLigature(long at, int index, int i)
        {
            int j = LetterBefore(i);
            if (j < 0)
            {
                return -1;
            }
            int found = GetCoverage(at + R.U16(at + 4)).Index(Run[j].Id);
            long ligatures = at + R.U16(at + 10);
            if (found < 0 || found >= R.U16(ligatures))
            {
                return -1;
            }
            long ligature = ligatures + R.U16(ligatures + 2 + 2L * found);
            int count = R.U16(ligature);
            if (count == 0)
            {
                return -1;
            }
            Glyph mark = Run[i];
            int component = mark.Ligature != 0 && mark.Ligature == Run[j].Ligature && mark.Component != 0
                    ? Math.Min(count, mark.Component) : count;
            return Attach(i, j, at + R.U16(at + 8), index, ligature, component - 1, R.U16(at + 6));
        }

        private int MarkToMark(Lookup lookup, long at, int index, int i)
        {
            int j = i - 1;
            while (j >= 0 && Skips(lookup.Flag & ~0xE, lookup.MarkSet, j))
            {
                Step();
                j--;
            }
            if (j < 0 || Run[j].Kind != MarkGlyph)
            {
                return -1;
            }
            Glyph a = Run[i];
            Glyph b = Run[j];
            bool together = a.Ligature == b.Ligature
                    ? a.Ligature == 0 || a.Component == b.Component
                    : a.Ligature > 0 && a.Component == 0 || b.Ligature > 0 && b.Component == 0; // of marks itself
            if (!together)
            {
                return -1;
            }
            int found = GetCoverage(at + R.U16(at + 4)).Index(b.Id);
            if (found < 0)
            {
                return -1;
            }
            return Attach(i, j, at + R.U16(at + 8), index, at + R.U16(at + 10), found, R.U16(at + 6));
        }
    }
}
