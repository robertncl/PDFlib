using System.Collections.Concurrent;
using System.Text;

namespace PdfLib;

/// <summary>
/// What extraction needs from a CMap (ISO 32000-1:2008, 9.7.5 and 9.10.3): how many bytes each code
/// of a composite font has, which CIDs the codes stand for, and their text (ToUnicode). They are in
/// the file, or known by their names.
/// </summary>
/// <remarks>
/// A CMap may map ranges of any length and any number of times over, so ranges are kept as they are
/// and looked up, not written out code by code. Codes are given by their <see cref="Key(int, long)"/>.
/// </remarks>
internal class CMap
{
    /// <summary>
    /// The most operations of a CMap that are read, with one more for every two objects in their
    /// operands: room for 262,144 codes. The rest is left out.
    /// </summary>
    internal const int MaxWork = 1 << 18;
    private const int KeptWork = 1 << 18; // operations of the CMaps a document keeps from page to page
    private const int MaxText = 512; // bytes of text a code may stand for (9.10.3)
    private const int MaxCodeSpaces = 1000;
    private static readonly PdfName WMode = new("WMode");

    internal readonly CodeSpaces Spaces = new();

    /// <summary>Whether text goes from top to bottom (its <c>WMode</c>).</summary>
    internal bool IsVertical { get; private set; }
    // Text: single codes, by the place of what they stand for in a list (byte[] or string), and ranges: the
    // first and last code, how long the list was before (the last entry for a code counts), and what they stand
    // for (an array, or bytes).
    private readonly Dictionary<long, int> _singles = new();
    private readonly List<object> _texts = new();
    private readonly List<(long First, long Last, int Before, object To)> _ranges = new();
    private Ranges? _findRange;
    private readonly Dictionary<long, long> _cids = new();
    private readonly List<(long First, long Last, long Cid)> _cidRanges = new(); // the CID is of the first code
    private Ranges? _findCid;
    private CMap? _base;

    /// <summary>How much work reading it was: its operations, and one more for every two objects in them.</summary>
    internal int Work { get; private set; }

    /// <summary>A code of <paramref name="size"/> bytes as one number, which no code of another size has.</summary>
    internal static long Key(int size, long code) => (long)size << 32 | code;

    private static long Key(byte[] code)
    {
        long value = 0;
        foreach (byte b in code)
        {
            value = value << 8 | b;
        }
        return Key(code.Length, value);
    }

    /// <summary>Finds the range that holds a number. Where several do, the first one counts.</summary>
    internal sealed class Ranges
    {
        private long[] _starts;
        private long[] _ends;
        private int[] _which;

        /// <param name="ranges">The first and last number of each, in order.</param>
        internal Ranges(IReadOnlyList<(long First, long Last)> ranges)
        {
            _starts = new long[ranges.Count];
            _ends = new long[ranges.Count];
            _which = new int[ranges.Count];
            bool apart = true;
            for (int i = 0; i < ranges.Count; i++)
            {
                (_starts[i], _ends[i]) = ranges[i];
                _which[i] = i;
                apart &= i == 0 || _ends[i - 1] < _starts[i];
            }
            if (!apart)
            {
                Divide(ranges);
            }
        }

        /// <summary>Cuts the numbers where a range starts or ends, and gives each piece to the first range that holds it.</summary>
        private void Divide(IReadOnlyList<(long First, long Last)> ranges)
        {
            var all = new long[2 * ranges.Count];
            for (int i = 0; i < ranges.Count; i++)
            {
                all[2 * i] = ranges[i].First;
                all[2 * i + 1] = ranges[i].Last + 1;
            }
            Array.Sort(all);
            long[] cuts = all.Distinct().ToArray();
            var owner = new int[cuts.Length];
            Array.Fill(owner, -1);
            var later = new int[cuts.Length + 1]; // from a piece that has its range towards the next one that has none
            for (int i = 0; i < later.Length; i++)
            {
                later[i] = i;
            }
            int pieces = 0;
            for (int range = 0; range < ranges.Count; range++)
            {
                int i = Array.BinarySearch(cuts, ranges[range].First);
                int end = Array.BinarySearch(cuts, ranges[range].Last + 1);
                while (true)
                {
                    int free = i;
                    while (later[free] != free)
                    {
                        free = later[free];
                    }
                    while (later[i] != free)
                    {
                        (later[i], i) = (free, later[i]);
                    }
                    if (free >= end)
                    {
                        break;
                    }
                    owner[free] = range;
                    later[free] = free + 1;
                    i = free + 1;
                    pieces++;
                }
            }
            _starts = new long[pieces];
            _ends = new long[pieces];
            _which = new int[pieces];
            int k = 0;
            for (int i = 0; i < owner.Length; i++)
            {
                if (owner[i] >= 0)
                {
                    _starts[k] = cuts[i];
                    _ends[k] = cuts[i + 1] - 1;
                    _which[k++] = owner[i];
                }
            }
        }

        /// <summary>The place of the range that holds <paramref name="number"/>, or -1.</summary>
        internal int Find(long number)
        {
            int i = Array.BinarySearch(_starts, number);
            if (i < 0)
            {
                i = ~i - 1;
            }
            return i >= 0 && number <= _ends[i] ? _which[i] : -1;
        }
    }

    /// <summary>How many bytes each code has: as many as the code space range that holds it, byte by byte (9.7.6.2).</summary>
    internal sealed class CodeSpaces
    {
        private readonly List<(byte[] Low, byte[] High)> _ranges = new();
        private Bits? _bits; // set at once, when it is first needed, as threads share the CMaps known by name

        /// <summary>For each place in a code and each byte, the ranges that have the byte there, as bits; and those of each size.</summary>
        private sealed record Bits(ulong[][][] Having, ulong[][] Sized);

        /// <summary>The size of all codes; 0 if they differ.</summary>
        internal int Only { get; private set; } = 2;

        /// <summary>Adds the ranges of another CMap.</summary>
        internal void Include(CodeSpaces spaces)
        {
            foreach ((byte[] low, byte[] high) in spaces._ranges)
            {
                Add(low, high);
            }
        }

        internal void Add(byte[] low, byte[] high)
        {
            if (_ranges.Count < MaxCodeSpaces)
            {
                _ranges.Add((low, high));
                Only = _ranges.Count == 1 || Only == low.Length ? low.Length : 0;
                _bits = null;
            }
        }

        private Bits Prepare()
        {
            int words = (_ranges.Count + 63) / 64;
            ulong[][] sized = Enumerable.Range(0, 5).Select(_ => new ulong[words]).ToArray();
            ulong[][][] having = Enumerable.Range(0, 4)
                .Select(_ => Enumerable.Range(0, 256).Select(_ => new ulong[words]).ToArray()).ToArray();
            for (int i = 0; i < _ranges.Count; i++)
            {
                (byte[] low, byte[] high) = _ranges[i];
                sized[low.Length][i / 64] |= 1UL << i;
                for (int place = 0; place < low.Length; place++)
                {
                    for (int b = low[place]; b <= high[place]; b++)
                    {
                        having[place][b][i / 64] |= 1UL << i;
                    }
                }
            }
            return new Bits(having, sized);
        }

        /// <summary>How many bytes the code at <c>data[pos]</c> has.</summary>
        internal int Size(byte[] data, int pos)
        {
            if (Only != 0)
            {
                return Only;
            }
            (ulong[][][] having, ulong[][] sized) = _bits ??= Prepare();
            var found = new ulong[sized[0].Length]; // the ranges that have the bytes so far
            Array.Fill(found, ulong.MaxValue);
            for (int place = 0; place < 4 && pos + place < data.Length; place++)
            {
                var now = (ulong[])having[place][data[pos + place]].Clone();
                for (int i = 0; i < now.Length; i++)
                {
                    now[i] &= found[i];
                }
                if (Meet(now, sized[place + 1]))
                {
                    return place + 1;
                }
                if (!Meet(now, now))
                {
                    break;
                }
                found = now;
            }
            // Not in any range: the shortest of those that have the most bytes of it (9.7.6.3).
            int size = 1;
            while (!Meet(found, sized[size]))
            {
                size++;
            }
            return size;
        }

        /// <summary>Whether a range is in both sets.</summary>
        private static bool Meet(ulong[] a, ulong[] b)
        {
            for (int i = 0; i < a.Length; i++)
            {
                if ((a[i] & b[i]) != 0)
                {
                    return true;
                }
            }
            return false;
        }
    }

    /// <summary>Takes what this CMap does not give from another one (9.7.5.3), if there is one.</summary>
    private void Use(CMap? other)
    {
        if (other is not null && _base is null)
        {
            _base = other;
            Spaces.Include(other.Spaces);
        }
    }

    /// <summary>The character collection of its CIDs, if it is known by the CMap's name.</summary>
    internal virtual Cjk.Collection? Collection => _base?.Collection;

    /// <summary>Reads a CMap, which may be based on another one. <paramref name="isVertical"/> is what its
    /// dictionary says, which counts if the CMap itself does not say it.</summary>
    internal static CMap Parse(byte[] data, CMap? baseMap = null, bool isVertical = false)
    {
        var cmap = new CMap { IsVertical = isVertical };
        cmap.Use(baseMap);
        var content = new ContentReader(data);
        while (content.Next())
        {
            int work = cmap.Work + 1 + content.Size / 2;
            if (work > MaxWork)
            {
                break;
            }
            cmap.Work = work;
            IReadOnlyList<PdfObject> args = content.Operands;
            switch (content.Operator)
            {
                case "endcodespacerange":
                    for (int i = 0; i + 1 < args.Count; i += 2)
                    {
                        if (Code(args[i]) is { } low && Code(args[i + 1]) is { } high && low.Length == high.Length)
                        {
                            cmap.Spaces.Add(low, high);
                        }
                    }
                    break;
                case "endbfchar":
                    for (int i = 0; i + 1 < args.Count; i += 2)
                    {
                        object? text = args[i + 1] is PdfString to ? to.Value.ToArray() : Text(args[i + 1]);
                        if (Code(args[i]) is { } code && text is not null)
                        {
                            cmap._singles[Key(code)] = cmap._texts.Count;
                            cmap._texts.Add(text);
                        }
                    }
                    break;
                case "endbfrange":
                    for (int i = 0; i + 2 < args.Count; i += 3)
                    {
                        if (Code(args[i]) is { } low && Code(args[i + 1]) is { } high)
                        {
                            cmap.AddRange(low, high, args[i + 2]);
                        }
                    }
                    break;
                case "endcidchar":
                    for (int i = 0; i + 1 < args.Count; i += 2)
                    {
                        if (Code(args[i]) is { } code && Cid(args[i + 1]) is long cid)
                        {
                            cmap._cids[Key(code)] = cid;
                        }
                    }
                    break;
                case "endcidrange":
                    for (int i = 0; i + 2 < args.Count; i += 3)
                    {
                        if (Code(args[i]) is { } low && Code(args[i + 1]) is { } high && low.Length == high.Length
                            && Cid(args[i + 2]) is long cid && Key(low) <= Key(high))
                        {
                            cmap._cidRanges.Add((Key(low), Key(high), cid));
                        }
                    }
                    break;
                case "usecmap":
                    if (args.Count > 0 && args[^1] is PdfName name)
                    {
                        cmap.Use(Predefined(name.Value));
                    }
                    break;
                case "def":
                    if (args.Count > 1 && WMode.Equals(args[^2]) && args[^1] is PdfInteger mode)
                    {
                        cmap.IsVertical = mode.Value != 0;
                    }
                    break;
            }
        }
        return cmap;
    }

    private void AddRange(byte[] low, byte[] high, PdfObject to)
    {
        // Only the last byte may vary within a range (9.10.3), but files have ranges of all kinds.
        long first = Key(low);
        long last = Key(high);
        if (low.Length != high.Length || first > last)
        {
            return;
        }
        if (to is PdfArray array)
        {
            last = Math.Min(last, first + array.Count - 1);
            if (first <= last)
            {
                _ranges.Add((first, last, _texts.Count, array));
            }
        }
        else if (to is PdfString str && str.Value.Length > 0)
        {
            _ranges.Add((first, last, _texts.Count, str.Value.ToArray()));
        }
    }

    /// <summary>
    /// The text of a code, or null if the CMap does not give it. Some CMaps give codes of another
    /// size than those shown, such as one byte for fonts with two.
    /// </summary>
    internal string? TextOf(int size, long code)
    {
        for (int other = 0; other <= 4; other++)
        {
            int tried = other == 0 ? size : other;
            if (code >> (8 * tried) == 0 && Entry(Key(tried, code)) is { } text)
            {
                string shown = text.Replace("\0", ""); // U+0000 stands for a glyph without text
                if (text.Length == 0 || shown.Length > 0)
                {
                    return shown;
                }
            }
        }
        return _base?.TextOf(size, code);
    }

    /// <summary>The text of a code of a font that has this CMap as its encoding, or null: only predefined ones give it.</summary>
    internal virtual string? EncodedText(int size, long code) =>
        _base is not null && OwnCid(Key(size, code)) is null ? _base.EncodedText(size, code) : null;

    private string? Entry(long key)
    {
        int single = _singles.GetValueOrDefault(key, -1);
        if (_ranges.Count > 0)
        {
            // The last one counts.
            _findRange ??= new Ranges(Enumerable.Reverse(_ranges).Select(range => (range.First, range.Last)).ToList());
            int which = _findRange.Find(key);
            if (which >= 0)
            {
                (long first, _, int before, object to) = _ranges[^(which + 1)];
                if (before > single)
                {
                    string? text = to is PdfArray array ? Text(array[(int)(key - first)]) : Advanced((byte[])to, key - first);
                    if (text is not null)
                    {
                        return text;
                    }
                }
            }
        }
        return single >= 0 ? Text(_texts[single]) : null;
    }

    /// <summary>The CID of a code, or null if the CMap does not give it.</summary>
    internal virtual long? CidOf(long key) => OwnCid(key) ?? _base?.CidOf(key);

    private long? OwnCid(long key)
    {
        if (_cids.TryGetValue(key, out long cid))
        {
            return cid;
        }
        if (_cidRanges.Count > 0)
        {
            _findCid ??= new Ranges(_cidRanges.Select(range => (range.First, range.Last)).ToList());
            int which = _findCid.Find(key);
            if (which >= 0)
            {
                return _cidRanges[which].Cid + key - _cidRanges[which].First;
            }
        }
        // Some files have the operators for text in their encodings: these are then CIDs too.
        return Entry(key) is { Length: > 0 } text && text.Length == (char.IsHighSurrogate(text[0]) ? 2 : 1)
            ? char.ConvertToUtf32(text, 0) : null;
    }

    /// <summary>Identity-H and Identity-V: codes of two bytes that are CIDs.</summary>
    internal static readonly CMap Identity = new IdentityMap();
    private static readonly CMap IdentityVertical = new IdentityMap { IsVertical = true };

    private sealed class IdentityMap : CMap
    {
        internal override long? CidOf(long key) => key & 0xFFFFFFFF;
    }

    /// <summary>A CMap for Chinese, Japanese or Korean that is known by its name (9.7.5.2).</summary>
    private sealed class PredefinedMap : CMap
    {
        // UniJIS-UTF8-H, UniJIS-UTF16-H and UniJIS-UTF32-H have one table. Those with UCS2 in their names have
        // others, but files may have codes of four bytes for them too.
        private static readonly string[] Utf8 = { "00-7F", "C080-DFBF", "E08080-EFBFBF", "F0808080-F7BFBFBF" };
        private static readonly string[] Utf16 = { "0000-D7FF", "D800DC00-DBFFDFFF", "E000-FFFF" };

        private readonly Cjk.Table _table;
        private readonly Cjk.Table _plain;
        private readonly int _unit; // the bits of a unit, if the codes are the characters themselves in UTF-8, UTF-16 or UTF-32

        internal PredefinedMap(string name, Cjk.Table table)
        {
            IsVertical = name.EndsWith('V');
            _table = table;
            // What a glyph for vertical writing means is what the horizontal one means: some arrows are drawn turned.
            _plain = IsVertical ? table.Base ?? table : table;
            Collection = Cjk.GetCollection(table.Collection);
            _unit = !name.StartsWith("Uni", StringComparison.Ordinal) ? 0
                : name.Contains("UTF8", StringComparison.Ordinal) ? 8 : name.Contains("UTF32", StringComparison.Ordinal) ? 32 : 16;
            foreach (string range in _unit == 8 ? Utf8 : _unit == 16 ? Utf16 : table.Spaces)
            {
                string[] ends = range.Split('-');
                Spaces.Add(Convert.FromHexString(ends[0]), Convert.FromHexString(ends[1]));
            }
        }

        internal override Cjk.Collection? Collection { get; }

        /// <summary>The code of the character in Unicode, or the code itself; -1 if there is no such character.</summary>
        private long Character(int size, long code)
        {
            if (_unit == 0)
            {
                return code;
            }
            long value = code;
            long least = 0;
            if (_unit == 8 && size > 1)
            {
                value = (code >> (8 * (size - 1))) ^ ((0xFF00 >> size) & 0xFF); // without the ones that say how many bytes there are
                if (value >= 0x80 >> size)
                {
                    return -1;
                }
                for (int shift = 8 * (size - 2); shift >= 0; shift -= 8)
                {
                    if (((code >> shift) & 0xC0) != 0x80)
                    {
                        return -1;
                    }
                    value = value << 6 | ((code >> shift) & 0x3F);
                }
                least = size == 2 ? 0x80 : size == 3 ? 0x800 : 0x10000;
            }
            else if (_unit == 16 && size == 4)
            {
                if (code >> 26 != 0x36 || ((code >> 10) & 0x3F) != 0x37) // not two surrogates, a high and a low one
                {
                    return -1;
                }
                value = 0x10000 + (((code >> 16) & 0x3FF) << 10 | (code & 0x3FF));
            }
            else if (_unit != 8 * size || (_unit == 8 && code >= 0x80))
            {
                return -1;
            }
            return value < least || value > 0x10FFFF || value is >= 0xD800 and <= 0xDFFF ? -1 : value;
        }

        internal override long? CidOf(long key)
        {
            long code = Character((int)(key >> 32), key & 0xFFFFFFFF);
            return code >= 0 ? _table.CidOf(code) : null;
        }

        /// <summary>The text of a code: the character that it is or that its CID stands for, or U+FFFD if there is none.</summary>
        internal override string? EncodedText(int size, long code)
        {
            long character = Character(size, code);
            if (character < 0)
            {
                return "\uFFFD";
            }
            string itself = _unit != 0 ? char.ConvertFromUtf32((int)character) : "\uFFFD";
            bool isPrivate = character is (>= 0xE000 and <= 0xF8FF) or >= 0xF0000;
            if (_unit != 0 && character >= 32 && !isPrivate)
            {
                return itself;
            }
            string text = _plain.CidOf(character) is long cid ? Collection?.Text(cid) ?? "" : "";
            return text.Length > 0 ? text : itself;
        }
    }

    private static readonly ConcurrentDictionary<string, CMap> PredefinedMaps = new(
        new Dictionary<string, CMap> { ["Identity-H"] = Identity, ["Identity-V"] = IdentityVertical });

    /// <summary>The predefined CMap with this name (9.7.5.2, Table 118), or null if there is none.</summary>
    internal static CMap? Predefined(string name)
    {
        if (!PredefinedMaps.TryGetValue(name, out CMap? cmap)
            && Cjk.GetTable(name.Replace("UTF8", "UTF32").Replace("UTF16", "UTF32")) is { } table)
        {
            cmap = PredefinedMaps[name] = new PredefinedMap(name, table);
        }
        return cmap;
    }

    /// <summary>The bytes of a code, or null if this is not one.</summary>
    private static byte[]? Code(PdfObject obj) => obj is PdfString { Value.Length: >= 1 and <= 4 } str ? str.Value.ToArray() : null;

    private static long? Cid(PdfObject obj) => obj is PdfInteger { Value: >= 0 and <= int.MaxValue } cid ? cid.Value : null;

    /// <summary>What a code stands for: UTF-16BE (9.10.3), or a glyph name; null if it is neither.</summary>
    private static string? Text(object to)
    {
        if (to is string text)
        {
            return text;
        }
        if (to is PdfName name)
        {
            return GlyphNames.Text(name.Value, dingbats: false);
        }
        byte[]? value = to is PdfString str ? str.Value.ToArray() : to as byte[];
        if (value is null || value.Length > MaxText)
        {
            return null;
        }
        if (value.Length == 1)
        {
            value = new byte[] { 0, value[0] };
        }
        if (value.Length % 2 != 0)
        {
            Array.Resize(ref value, value.Length + 1);
        }
        return Encoding.BigEndianUnicode.GetString(value);
    }

    /// <summary>
    /// What a code in a range stands for: the text of the first code, with its last character that
    /// much further on. Null if there is no such character.
    /// </summary>
    private static string? Advanced(byte[] to, long offset)
    {
        string? text = Text(to);
        if (string.IsNullOrEmpty(text))
        {
            return text;
        }
        int end = text.Length - (char.IsLowSurrogate(text[^1]) ? 2 : 1);
        int from = char.ConvertToUtf32(text, end);
        long last = from + offset;
        if (last > (from <= 0xFFFF ? 0xFFFF : 0x10FFFF))
        {
            return null;
        }
        return text[..end] + (last is >= 0xD800 and <= 0xDFFF ? "\uFFFD" : char.ConvertFromUtf32((int)last));
    }

    /// <summary>
    /// The CMaps of a document's fonts, kept from page to page, as most pages have the same fonts.
    /// Only streams are kept, whose data cannot change unnoticed.
    /// </summary>
    internal sealed class Kept
    {
        private readonly PdfReader _reader;
        private readonly Dictionary<PdfStream, (byte[] Raw, CMap? CMap, int Size)> _entries = new(ReferenceEqualityComparer.Instance);
        // Those of other CMaps, read without their own.
        private readonly Dictionary<PdfStream, (byte[] Raw, CMap? CMap, int Size)> _bases = new(ReferenceEqualityComparer.Instance);
        private int _work;

        internal Kept(PdfReader reader)
        {
            _reader = reader;
        }

        /// <summary>The CMap in a stream, or null if it cannot be read, and how many bytes were read for it.</summary>
        internal (CMap? CMap, int Size) Get(PdfStream stream, bool isBase = false)
        {
            var kept = isBase ? _bases : _entries;
            if (kept.TryGetValue(stream, out var entry) && entry.Raw == stream.Raw)
            {
                return (entry.CMap, entry.Size);
            }
            (CMap? cmap, int size) = Read(stream, isBase);
            int added = 1 + (cmap?.Work ?? 0);
            if (_work + added > KeptWork)
            {
                _entries.Clear();
                _bases.Clear();
                _work = 0;
            }
            if (added <= KeptWork)
            {
                kept[stream] = (stream.Raw, cmap, size);
                _work += added;
            }
            return (cmap, size);
        }

        private (CMap? CMap, int Size) Read(PdfStream stream, bool isBase)
        {
            try
            {
                byte[] data = _reader.DecodeStream(stream);
                PdfObject use = _reader.Resolve(stream.Dictionary.Get("UseCMap"));
                (CMap? other, int size) = use is PdfStream based && !isBase ? Get(based, isBase: true)
                    : (use is PdfName name ? Predefined(name.Value) : null, 0);
                bool isVertical = _reader.Resolve(stream.Dictionary.Get("WMode")) is PdfInteger mode && mode.Value != 0;
                CMap cmap = Parse(data, other, isVertical);
                cmap.Work += other?.Work ?? 0;
                return (cmap, data.Length + size);
            }
            catch (PdfException)
            {
                return (null, 0);
            }
        }
    }
}
