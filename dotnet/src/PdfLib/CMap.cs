using System.Text;

namespace PdfLib;

/// <summary>
/// What extraction needs from a CMap (ISO 32000-1:2008, 9.7.5 and 9.10.3): how many bytes each code
/// of a composite font has, which CIDs the codes stand for, and their text (ToUnicode).
/// </summary>
/// <remarks>
/// A CMap may map ranges of any length and any number of times over, so ranges are kept as they are
/// and looked up, not written out code by code. Codes are given by their <see cref="Key(int, long)"/>.
/// </remarks>
internal sealed class CMap
{
    /// <summary>
    /// The most operations of a CMap that are read, with one more for every two objects in their
    /// operands: room for 262,144 codes. The rest is left out.
    /// </summary>
    internal const int MaxWork = 1 << 18;
    private const int KeptWork = 1 << 18; // operations of the CMaps a document keeps from page to page
    private const int MaxText = 512; // bytes of text a code may stand for (9.10.3)
    private const int MaxCodeSpaces = 1000;

    internal readonly CodeSpaces Spaces = new();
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
        private int _shortest;
        private ulong[][][]? _having; // for each place in a code and each byte, the ranges that have the byte there, as bits
        private ulong[][] _sized = Array.Empty<ulong[]>(); // and those of each size

        /// <summary>The size of all codes; 0 if they differ.</summary>
        internal int Only { get; private set; } = 2;

        internal void Add(byte[] low, byte[] high)
        {
            if (_ranges.Count < MaxCodeSpaces)
            {
                _ranges.Add((low, high));
                Only = _ranges.Count == 1 || Only == low.Length ? low.Length : 0;
                _having = null;
            }
        }

        private ulong[][][] Prepare()
        {
            int words = (_ranges.Count + 63) / 64;
            _sized = Enumerable.Range(0, 5).Select(_ => new ulong[words]).ToArray();
            ulong[][][] having = Enumerable.Range(0, 4)
                .Select(_ => Enumerable.Range(0, 256).Select(_ => new ulong[words]).ToArray()).ToArray();
            _shortest = 4;
            for (int i = 0; i < _ranges.Count; i++)
            {
                (byte[] low, byte[] high) = _ranges[i];
                _shortest = Math.Min(_shortest, low.Length);
                _sized[low.Length][i / 64] |= 1UL << i;
                for (int place = 0; place < low.Length; place++)
                {
                    for (int b = low[place]; b <= high[place]; b++)
                    {
                        having[place][b][i / 64] |= 1UL << i;
                    }
                }
            }
            return having;
        }

        /// <summary>How many bytes the code at <c>data[pos]</c> has.</summary>
        internal int Size(byte[] data, int pos)
        {
            if (Only != 0)
            {
                return Only;
            }
            ulong[][][] having = _having ??= Prepare();
            var found = new ulong[_sized[0].Length];
            Array.Fill(found, ulong.MaxValue);
            for (int place = 0; place < 4 && pos + place < data.Length; place++)
            {
                ulong[] here = having[place][data[pos + place]];
                ulong any = 0;
                ulong whole = 0;
                for (int i = 0; i < found.Length; i++)
                {
                    found[i] &= here[i];
                    any |= found[i];
                    whole |= found[i] & _sized[place + 1][i];
                }
                if (whole != 0)
                {
                    return place + 1;
                }
                if (any == 0)
                {
                    break;
                }
            }
            return _shortest; // not in any range (9.7.6.3)
        }
    }

    internal static CMap Parse(byte[] data)
    {
        var cmap = new CMap();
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
            }
        }
        return cmap;
    }

    private void AddRange(byte[] low, byte[] high, PdfObject to)
    {
        // Only the last byte varies within a range (9.10.3).
        if (low.Length != high.Length || !low.AsSpan(..^1).SequenceEqual(high.AsSpan(..^1)) || low[^1] > high[^1])
        {
            return;
        }
        long first = Key(low);
        long last = Key(high);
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

    /// <summary>The text of a code, or null if the CMap does not give it.</summary>
    internal string? TextOf(long key)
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
                    int offset = (int)(key - first);
                    string? text;
                    if (to is PdfArray array)
                    {
                        text = Text(array[offset]);
                    }
                    else // the last byte goes up by one for each code
                    {
                        var value = (byte[])((byte[])to).Clone();
                        value[^1] += (byte)offset;
                        text = Text(value);
                    }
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
    internal long? CidOf(long key)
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
        return null;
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
            return GlyphNames.Text(name.Value);
        }
        byte[]? value = to is PdfString str ? str.Value.ToArray() : to as byte[];
        if (value is null || value.Length > MaxText)
        {
            return null;
        }
        if (value.Length % 2 != 0)
        {
            Array.Resize(ref value, value.Length + 1);
        }
        return Encoding.BigEndianUnicode.GetString(value);
    }

    /// <summary>
    /// The CMaps of a document's fonts, kept from page to page, as most pages have the same fonts.
    /// Only streams are kept, whose data cannot change unnoticed.
    /// </summary>
    internal sealed class Kept
    {
        private readonly PdfReader _reader;
        private readonly Dictionary<PdfStream, (byte[] Raw, CMap? CMap, int Size)> _entries = new(ReferenceEqualityComparer.Instance);
        private int _work;

        internal Kept(PdfReader reader)
        {
            _reader = reader;
        }

        /// <summary>The CMap in a stream, or null if it cannot be read, and how many bytes were read for it.</summary>
        internal (CMap? CMap, int Size) Get(PdfStream stream)
        {
            if (_entries.TryGetValue(stream, out var entry) && entry.Raw == stream.Raw)
            {
                return (entry.CMap, entry.Size);
            }
            CMap? cmap = null;
            int size = 0;
            try
            {
                byte[] data = _reader.DecodeStream(stream);
                cmap = Parse(data);
                size = data.Length;
            }
            catch (PdfException)
            {
                // it stays null
            }
            int added = 1 + (cmap?.Work ?? 0);
            if (_work + added > KeptWork)
            {
                _entries.Clear();
                _work = 0;
            }
            if (added <= KeptWork)
            {
                _entries[stream] = (stream.Raw, cmap, size);
                _work += added;
            }
            return (cmap, size);
        }
    }
}
