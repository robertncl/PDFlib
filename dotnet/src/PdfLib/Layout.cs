namespace PdfLib;

/// <summary>
/// Ligatures and kerning from a font's OpenType layout tables, read as the OpenType specification
/// describes them (GSUB, GPOS and the common table formats), and the legacy <c>kern</c> table.
/// Only what simple shaping needs: GSUB <c>liga</c> single (lookup type 1) and ligature (type 4)
/// substitutions, also through extension lookups (type 7); GPOS <c>kern</c> pair adjustment
/// (type 2, both formats), also through extension lookups (type 9), as the first glyph's advance
/// adjustment; and <c>kern</c> table format 0 subtables, horizontal and not cross-stream, used
/// when the GPOS has no <c>kern</c> feature.
/// </summary>
/// <remarks>
/// Lookups come from the default language system of every script, in lookup list order. Lookup
/// flags are not applied. Every read is bounds-checked, coverage and class ranges must be sorted,
/// and an extension cannot lead to another extension, so a hostile table throws
/// <see cref="FontFormatException"/> (the font then draws without shaping) rather than looping
/// or reading out of bounds.
/// </remarks>
internal static class Layout
{
    /// <summary>Bounds-checked reads from one font table.</summary>
    internal interface IReader
    {
        int U16(long offset);

        int I16(long offset);

        long U32(long offset);

        string Tag(long offset);

        /// <summary>Throws if <paramref name="size"/> bytes at <paramref name="offset"/> are not all in the table.</summary>
        void Require(long offset, long size);

        /// <summary>
        /// <paramref name="count"/>, noted as entries that are about to be read and kept. The offsets
        /// of a layout table can lead to the same entries again and again, so a small damaged font
        /// could ask for any number: throws past <see cref="MaxEntries"/> for one reader.
        /// </summary>
        int Take(int count);

        const int MaxEntries = 500_000;
    }

    /// <summary>A glyph and the text it stands for.</summary>
    internal readonly record struct Shaped(int Glyph, string Text);

    /// <summary>A Coverage table: glyph to coverage index, or -1.</summary>
    internal sealed class Coverage
    {
        private readonly int _format;
        private readonly Dictionary<int, int> _index = new();
        private readonly int[][] _ranges = Array.Empty<int[]>();

        public Coverage(IReader r, long at)
        {
            _format = r.U16(at);
            int count = r.Take(r.U16(at + 2));
            if (_format == 1)
            {
                int previous = -1;
                for (int i = 0; i < count; i++)
                {
                    int glyph = r.U16(at + 4 + 2L * i);
                    if (glyph <= previous)
                    {
                        throw new FontFormatException("a coverage table is not sorted");
                    }
                    _index[glyph] = i;
                    previous = glyph;
                }
            }
            else if (_format == 2)
            {
                _ranges = ReadRanges(r, at + 4, count);
            }
            else
            {
                throw new FontFormatException($"unknown coverage format {_format}");
            }
        }

        public int Index(int glyph)
        {
            if (_format == 1)
            {
                return _index.TryGetValue(glyph, out int i) ? i : -1;
            }
            int k = RangeOf(_ranges, glyph);
            return k >= 0 && glyph <= _ranges[k][1] ? _ranges[k][2] + glyph - _ranges[k][0] : -1;
        }
    }

    /// <summary>A ClassDef table: glyph to class, 0 for glyphs it does not list.</summary>
    internal sealed class ClassDef
    {
        private readonly int _format;
        private readonly int _start;
        private readonly int[] _classes = Array.Empty<int>();
        private readonly int[][] _ranges = Array.Empty<int[]>();

        public ClassDef(IReader r, long at)
        {
            _format = r.U16(at);
            if (_format == 1)
            {
                _start = r.U16(at + 2);
                _classes = new int[r.Take(r.U16(at + 4))];
                for (int i = 0; i < _classes.Length; i++)
                {
                    _classes[i] = r.U16(at + 6 + 2L * i);
                }
            }
            else if (_format == 2)
            {
                _ranges = ReadRanges(r, at + 4, r.Take(r.U16(at + 2)));
            }
            else
            {
                throw new FontFormatException($"unknown class definition format {_format}");
            }
        }

        public int Of(int glyph)
        {
            if (_format == 1)
            {
                int i = glyph - _start;
                return i >= 0 && i < _classes.Length ? _classes[i] : 0;
            }
            int k = RangeOf(_ranges, glyph);
            return k >= 0 && glyph <= _ranges[k][1] ? _ranges[k][2] : 0;
        }
    }

    private static int[][] ReadRanges(IReader r, long at, int count)
    {
        var ranges = new int[count][];
        int previousEnd = -1;
        for (int i = 0; i < count; i++)
        {
            long p = at + 6L * i;
            ranges[i] = new[] { r.U16(p), r.U16(p + 2), r.U16(p + 4) };
            if (ranges[i][0] > ranges[i][1] || ranges[i][0] <= previousEnd)
            {
                throw new FontFormatException("a coverage or class table's ranges are not sorted");
            }
            previousEnd = ranges[i][1];
        }
        return ranges;
    }

    /// <summary>The last range starting at or before <paramref name="glyph"/>, or -1.</summary>
    private static int RangeOf(int[][] ranges, int glyph)
    {
        int lo = 0;
        int hi = ranges.Length;
        while (lo < hi)
        {
            int mid = (lo + hi) >>> 1;
            if (ranges[mid][0] <= glyph)
            {
                lo = mid + 1;
            }
            else
            {
                hi = mid;
            }
        }
        return lo - 1;
    }

    /// <summary>
    /// The lookups of <paramref name="features"/> in a GSUB or GPOS table, in lookup list order:
    /// each a list of (lookup type, subtable offset).
    /// </summary>
    private static List<List<(int Kind, long At)>> Lookups(IReader r, ISet<string> features, int extension)
    {
        var output = new List<List<(int, long)>>();
        if (r.U16(0) != 1)
        {
            return output; // an unknown major version, or a stand-in of zeros
        }
        int scriptList = r.U16(4);
        int featureList = r.U16(6);
        int lookupList = r.U16(8);
        int featureCount = r.U16(featureList);
        var chosen = new SortedSet<int>();
        var scripts = new SortedSet<long>();
        int scriptCount = r.U16(scriptList);
        for (int i = 0; i < scriptCount; i++)
        {
            scripts.Add(scriptList + r.U16(scriptList + 2 + 6L * i + 4));
        }
        var seen = new HashSet<int>(); // features: each is read once, as each script table is
        foreach (long script in scripts)
        {
            int defaultLangSys = r.U16(script);
            if (defaultLangSys == 0)
            {
                continue;
            }
            long langSys = script + defaultLangSys;
            var indexes = new List<int>();
            int count = r.Take(r.U16(langSys + 4));
            for (int k = 0; k < count; k++)
            {
                indexes.Add(r.U16(langSys + 6 + 2L * k));
            }
            int required = r.U16(langSys + 2);
            if (required != 0xFFFF)
            {
                indexes.Add(required);
            }
            foreach (int f in indexes)
            {
                if (seen.Add(f) && f < featureCount && features.Contains(r.Tag(featureList + 2 + 6L * f)))
                {
                    long feature = featureList + r.U16(featureList + 2 + 6L * f + 4);
                    int lookups = r.Take(r.U16(feature + 2));
                    for (int k = 0; k < lookups; k++)
                    {
                        chosen.Add(r.U16(feature + 4 + 2L * k));
                    }
                }
            }
        }
        int lookupCount = r.U16(lookupList);
        foreach (int index in chosen)
        {
            if (index >= lookupCount)
            {
                continue;
            }
            long at = lookupList + r.U16(lookupList + 2 + 2L * index);
            int kind = r.U16(at);
            var subtables = new List<(int, long)>();
            int count = r.Take(r.U16(at + 4));
            for (int k = 0; k < count; k++)
            {
                long sub = at + r.U16(at + 6 + 2L * k);
                int subKind = kind;
                if (kind == extension)
                {
                    if (r.U16(sub) != 1)
                    {
                        throw new FontFormatException("unknown extension subtable format");
                    }
                    subKind = r.U16(sub + 2);
                    sub += r.U32(sub + 4);
                    if (subKind == extension)
                    {
                        throw new FontFormatException("an extension subtable leads to another extension");
                    }
                }
                subtables.Add((subKind, sub));
            }
            output.Add(subtables);
        }
        return output;
    }

    /// <summary>The GSUB <c>liga</c> feature: single and ligature substitutions.</summary>
    internal sealed class Substitutions
    {
        private enum Kind { Delta, Array, Ligature }

        private sealed record Subtable(Kind Kind, Coverage Coverage, int Delta, int[]? Substitutes, List<List<int[]>>? Sets);

        private readonly int _numGlyphs;

        private readonly List<List<Subtable>> _lookups = new();

        public bool IsEmpty => _lookups.Count == 0;

        public Substitutions(IReader? r, int numGlyphs)
        {
            _numGlyphs = numGlyphs;
            if (r is null)
            {
                return;
            }
            foreach (var subtables in Layout.Lookups(r, new HashSet<string> { "liga" }, 7))
            {
                var parsed = new List<Subtable>();
                foreach (var (kind, at) in subtables)
                {
                    int format = r.U16(at);
                    if (kind == 1 && format == 1)
                    {
                        parsed.Add(new Subtable(Kind.Delta, new Coverage(r, at + r.U16(at + 2)), r.I16(at + 4), null, null));
                    }
                    else if (kind == 1 && format == 2)
                    {
                        var substitutes = new int[r.Take(r.U16(at + 4))];
                        for (int i = 0; i < substitutes.Length; i++)
                        {
                            substitutes[i] = r.U16(at + 6 + 2L * i);
                        }
                        parsed.Add(new Subtable(Kind.Array, new Coverage(r, at + r.U16(at + 2)), 0, substitutes, null));
                    }
                    else if (kind == 4 && format == 1)
                    {
                        var sets = new List<List<int[]>>();
                        int setCount = r.Take(r.U16(at + 4));
                        for (int i = 0; i < setCount; i++)
                        {
                            long ligSet = at + r.U16(at + 6 + 2L * i);
                            var ligatures = new List<int[]>(); // {ligature glyph, components...}
                            int count = r.Take(r.U16(ligSet));
                            for (int k = 0; k < count; k++)
                            {
                                long lig = ligSet + r.U16(ligSet + 2 + 2L * k);
                                int components = r.Take(r.U16(lig + 2));
                                var ligature = new int[Math.Max(1, components)];
                                ligature[0] = r.U16(lig);
                                for (int c = 0; c < components - 1; c++)
                                {
                                    ligature[c + 1] = r.U16(lig + 4 + 2L * c);
                                }
                                ligatures.Add(ligature);
                            }
                            sets.Add(ligatures);
                        }
                        parsed.Add(new Subtable(Kind.Ligature, new Coverage(r, at + r.U16(at + 2)), 0, null, sets));
                    }
                }
                _lookups.Add(parsed);
            }
        }

        /// <summary>Substitutes in a run; a ligature's text is its components' texts joined.</summary>
        public List<Shaped> Apply(List<Shaped> run)
        {
            foreach (var lookup in _lookups)
            {
                var output = new List<Shaped>();
                int i = 0;
                while (i < run.Count)
                {
                    int glyph = run[i].Glyph;
                    string text = run[i].Text;
                    int step = 1;
                    foreach (var sub in lookup)
                    {
                        int index = sub.Coverage.Index(glyph);
                        if (index < 0)
                        {
                            continue;
                        }
                        int replacement;
                        if (sub.Kind == Kind.Delta)
                        {
                            replacement = (glyph + sub.Delta) & 0xFFFF;
                        }
                        else if (sub.Kind == Kind.Array)
                        {
                            if (index >= sub.Substitutes!.Length)
                            {
                                continue;
                            }
                            replacement = sub.Substitutes[index];
                        }
                        else
                        {
                            replacement = -1;
                            if (index < sub.Sets!.Count)
                            {
                                foreach (int[] ligature in sub.Sets[index])
                                {
                                    if (Matches(run, i + 1, ligature))
                                    {
                                        replacement = ligature[0];
                                        step = ligature.Length;
                                        text = string.Concat(run.GetRange(i, step).Select(s => s.Text));
                                        break;
                                    }
                                }
                            }
                            if (replacement < 0)
                            {
                                continue;
                            }
                        }
                        if (replacement < _numGlyphs)
                        {
                            glyph = replacement;
                            break;
                        }
                        step = 1; // a glyph the font does not have: no substitution
                        text = run[i].Text;
                    }
                    output.Add(new Shaped(glyph, text));
                    i += step;
                }
                run = output;
            }
            return run;
        }

        private static bool Matches(List<Shaped> run, int from, int[] ligature)
        {
            if (from + ligature.Length - 1 > run.Count)
            {
                return false;
            }
            for (int c = 1; c < ligature.Length; c++)
            {
                if (run[from + c - 1].Glyph != ligature[c])
                {
                    return false;
                }
            }
            return true;
        }
    }

    /// <summary>Pair kerning: the GPOS <c>kern</c> feature, else the legacy kern table.</summary>
    internal sealed class Kerning
    {
        private sealed record Subtable(bool Classes, Coverage Coverage, int XAdvance, int Size, long[]? Sets,
            Dictionary<int, Dictionary<int, int>>? Cache, ClassDef? Class1, ClassDef? Class2, int Count1, int Count2,
            long Records);

        private readonly IReader? _r;
        private readonly List<List<Subtable>> _lookups = new();
        private readonly List<(Dictionary<long, int> Pairs, bool Override)> _legacy = new();

        public Kerning(IReader? gpos, IReader? kern)
        {
            _r = gpos;
            if (gpos is not null)
            {
                foreach (var subtables in Lookups(gpos, new HashSet<string> { "kern" }, 9))
                {
                    var parsed = new List<Subtable>();
                    foreach (var (kind, at) in subtables)
                    {
                        if (kind != 2)
                        {
                            continue;
                        }
                        int format = gpos.U16(at);
                        int format1 = gpos.U16(at + 4);
                        int format2 = gpos.U16(at + 6);
                        int size1 = 2 * System.Numerics.BitOperations.PopCount((uint)(format1 & 0xFF));
                        int size2 = 2 * System.Numerics.BitOperations.PopCount((uint)(format2 & 0xFF));
                        int xAdvance = (format1 & 0x4) != 0 ? 2 * System.Numerics.BitOperations.PopCount((uint)(format1 & 0x3)) : -1;
                        var coverage = new Coverage(gpos, at + gpos.U16(at + 2));
                        if (format == 1)
                        {
                            var sets = new long[gpos.Take(gpos.U16(at + 8))];
                            for (int i = 0; i < sets.Length; i++)
                            {
                                sets[i] = at + gpos.U16(at + 10 + 2L * i);
                            }
                            parsed.Add(new Subtable(false, coverage, xAdvance, 2 + size1 + size2, sets, new(), null, null, 0, 0, 0));
                        }
                        else if (format == 2)
                        {
                            var class1 = new ClassDef(gpos, at + gpos.U16(at + 8));
                            var class2 = new ClassDef(gpos, at + gpos.U16(at + 10));
                            int count1 = gpos.U16(at + 12);
                            int count2 = gpos.U16(at + 14);
                            if ((long)count1 * count2 != 0 && size1 + size2 != 0)
                            {
                                gpos.Require(at + 16, (long)count1 * count2 * (size1 + size2)); // the records are all there
                            }
                            parsed.Add(new Subtable(true, coverage, xAdvance, size1 + size2, null, null, class1, class2,
                                count1, count2, at + 16));
                        }
                    }
                    _lookups.Add(parsed);
                }
            }
            if (_lookups.Count == 0 && kern is not null)
            {
                ReadKernTable(kern);
            }
        }

        public bool IsEmpty => _lookups.Count == 0 && _legacy.Count == 0;

        /// <summary>Whether the pairs are from the kern table.</summary>
        public bool IsLegacy => _lookups.Count == 0 && _legacy.Count > 0;

        private void ReadKernTable(IReader k)
        {
            if (k.U16(0) != 0)
            {
                return; // Apple's version 1 table is not read
            }
            long at = 4;
            int tables = k.U16(2);
            for (int t = 0; t < tables; t++)
            {
                int length = k.U16(at + 2);
                int coverage = k.U16(at + 4);
                if (coverage >> 8 == 0 && (coverage & 0x7) == 0x1) // format 0, horizontal, not minimum or cross-stream
                {
                    var pairs = new Dictionary<long, int>();
                    int count = k.Take(k.U16(at + 6));
                    for (int i = 0; i < count; i++)
                    {
                        long p = at + 14 + 6L * i;
                        pairs.TryAdd((long)k.U16(p) << 16 | (long)k.U16(p + 2), k.I16(p + 4));
                    }
                    _legacy.Add((pairs, (coverage & 0x8) != 0));
                    at += 14 + 6L * count;
                }
                else
                {
                    if (length < 6)
                    {
                        throw new FontFormatException("a kern subtable's length is too short");
                    }
                    at += length;
                }
            }
        }

        /// <summary>A PairSet: second glyph to advance adjustment. Read when first needed; a damaged one has no pairs.</summary>
        private Dictionary<int, int> PairSet(long at, int xAdvance, int size)
        {
            var values = new Dictionary<int, int>();
            try
            {
                int count = _r!.Take(_r.U16(at));
                for (int k = 0; k < count; k++)
                {
                    long record = at + 2 + (long)size * k;
                    values.TryAdd(_r.U16(record), xAdvance >= 0 ? _r.I16(record + 2 + xAdvance) : 0);
                }
            }
            catch (FontFormatException)
            {
                return new Dictionary<int, int>();
            }
            return values;
        }

        /// <summary>The adjustment to the advance of <paramref name="left"/> when <paramref name="right"/> follows, in font units.</summary>
        public int Pair(int left, int right)
        {
            int total = 0;
            foreach (var lookup in _lookups)
            {
                foreach (var sub in lookup)
                {
                    int index = sub.Coverage.Index(left);
                    if (index < 0)
                    {
                        continue;
                    }
                    if (!sub.Classes)
                    {
                        if (index >= sub.Sets!.Length)
                        {
                            continue;
                        }
                        if (!sub.Cache!.TryGetValue(index, out var values))
                        {
                            values = sub.Cache[index] = PairSet(sub.Sets[index], sub.XAdvance, sub.Size);
                        }
                        if (!values.TryGetValue(right, out int value))
                        {
                            continue;
                        }
                        total += value;
                    }
                    else
                    {
                        int c1 = sub.Class1!.Of(left);
                        int c2 = sub.Class2!.Of(right);
                        if (c1 >= sub.Count1 || c2 >= sub.Count2)
                        {
                            continue;
                        }
                        if (sub.XAdvance >= 0)
                        {
                            total += _r!.I16(sub.Records + (long)sub.Size * ((long)c1 * sub.Count2 + c2) + sub.XAdvance);
                        }
                    }
                    break; // the first subtable that applies is the lookup's only one
                }
            }
            foreach (var (pairs, overrides) in _legacy)
            {
                if (pairs.TryGetValue((long)left << 16 | (long)right, out int value))
                {
                    total = overrides ? value : total + value;
                }
            }
            return total;
        }
    }
}
