using System.Buffers.Binary;
using System.Text;

namespace PdfLib;

/// <summary>
/// What the program of an embedded font says about the text of its characters, for codes on which
/// the PDF is silent (ISO 32000-1:2008, 9.6.6 and 9.10.2): the encoding and glyph names of a Type 1
/// font (Adobe Type 1 Font Format, chapter 2) or a CFF one (Adobe Technical Note 5176), and the
/// <c>cmap</c> and <c>post</c> tables of a TrueType or OpenType one (OpenType specification).
/// </summary>
/// <remarks>
/// A program may be damaged, or claim more than it holds, so what cannot be read is just not known,
/// and the numbers of codes and glyphs that are read have limits.
/// </remarks>
internal sealed class FontProgram
{
    private const int MaxCodes = 1 << 17; // of a cmap table, its segments included
    private const int MaxTables = 256; // of a font
    private const int MaxEncoding = 1 << 16; // bytes of a Type 1 font in which its encoding is, once it starts
    private const int MaxName = 127; // bytes; longer names say nothing (ISO 32000-1, Annex C)
    private const int KeptBytes = 1 << 24; // about the bytes of memory for the programs that a document keeps
    internal const int DamagedWork = 1 << 20; // for a program that cannot be decoded: how much of it was is not known
    private const int IsoAdobe = 229; // glyphs in the charset of CFF fonts that write none

    /// <summary>The cmap subtables whose codes are characters of Unicode, by platform and encoding, the largest first.</summary>
    private static readonly (int, int)[] UnicodeTables = { (3, 10), (0, 4), (3, 1), (0, 3), (0, 2), (0, 1), (0, 0) };

    /// <summary>Thrown where the data ends too early, or cannot be right.</summary>
    private sealed class DamagedException : Exception
    {
    }

    private int _work; // how much reading it was, in codes, glyphs and words
    private int _size = 1000; // about how many bytes of memory it takes
    // The encoding of a simple font: whether it is StandardEncoding, or the names of the glyphs by their codes, or the
    // numbers of the strings that are the names, or those of the glyphs.
    private bool _standard;
    private readonly Dictionary<int, string> _codeNames = new();
    private readonly Dictionary<int, int> _codeStrings = new();
    private int[]? _codeGlyphs;
    private int[] _characters = Array.Empty<int>(); // of the glyphs, 0 if there is none
    private CffNames? _cffNames;
    private PostNames? _postNames;
    private ushort[]? _cids; // of the glyphs of a CFF font that has CIDs
    private readonly ushort[]? _byCid; // the numbers of these glyphs

    internal FontProgram(byte[] data)
    {
        try
        {
            ReadOnlySpan<byte> start = data.AsSpan(0, Math.Min(4, data.Length));
            if (start.SequenceEqual("\0\u0001\0\0"u8) || start.SequenceEqual("true"u8) || start.SequenceEqual("OTTO"u8)
                || start.SequenceEqual("ttcf"u8))
            {
                ReadTables(data, start.SequenceEqual("ttcf"u8));
            }
            else if (data.Length > 0 && data[0] == 1)
            {
                ReadCff(data);
            }
            else
            {
                ReadType1(data);
            }
        }
        catch (DamagedException)
        {
            // what was read before counts
        }
        if (_cids is not null && _characters.Length > 0)
        {
            _byCid = new ushort[1 << 16];
            for (int glyph = _cids.Length - 1; glyph > 0; glyph--)
            {
                _byCid[_cids[glyph]] = (ushort)glyph;
            }
            _size += 1 << 17;
        }
    }

    // text

    /// <summary>The text of a code of a simple font by the program's own encoding, or "" if it does not say.</summary>
    internal string Encoded(int code, bool dingbats)
    {
        if (_standard)
        {
            return Character(EncodingData.Standard[code]);
        }
        string? name = _codeNames.GetValueOrDefault(code);
        if (name is null && _codeStrings.TryGetValue(code, out int number))
        {
            name = _cffNames!.StringOf(number);
        }
        return name is not null ? GlyphNames.Text(name, dingbats) ?? "" : _codeGlyphs is not null ? Known(_codeGlyphs[code]) : "";
    }

    /// <summary>
    /// The text of a character of a composite font, or "" if it is not known. <paramref name="isGlyph"/>
    /// is whether the character has the number of its glyph even if the program has CIDs.
    /// </summary>
    internal string Text(long cid, bool isGlyph)
    {
        long glyph = isGlyph || _byCid is null ? cid : cid < _byCid.Length ? _byCid[cid] : 0;
        string text = Known(glyph);
        return text.Length == 0 ? Character(Point(glyph)) : text;
    }

    private int Point(long glyph) => glyph > 0 && glyph < _characters.Length ? _characters[glyph] : 0;

    /// <summary>The text of a glyph, but not a character for private use: that says nothing to others.</summary>
    private string Known(long glyph)
    {
        int point = Point(glyph);
        if (point != 0 && !IsPrivate(point))
        {
            return Character(point);
        }
        string? name = glyph is <= 0 or > 0xFFFF ? null : _cffNames is not null ? _cffNames.Get((int)glyph) : _postNames?.Get((int)glyph);
        return name is not null ? GlyphNames.Text(name, false) ?? "" : "";
    }

    private static string Character(int point) => point != 0 ? char.ConvertFromUtf32(point) : "";

    private static bool IsPrivate(int point) => point is >= 0xE000 and <= 0xF8FF or >= 0xF0000;

    /// <summary>Whether it is a part of Chinese characters, which looks like the character for it.</summary>
    private static bool IsRadical(int point) => point is >= 0x2E80 and <= 0x2FDF;

    private static long Number(byte[] data, long start, int size)
    {
        if (start < 0 || start + size > data.Length)
        {
            throw new DamagedException();
        }
        long value = 0;
        for (int i = 0; i < size; i++)
        {
            value = value << 8 | data[start + i];
        }
        return value;
    }

    // Type 1

    /// <summary>
    /// Reads <c>/Encoding StandardEncoding def</c>, <c>/Encoding 256 array dup 65 /A put ... def</c>,
    /// or an array of names in brackets.
    /// </summary>
    private void ReadType1(byte[] data)
    {
        int pos = EncodingStart(data);
        if (pos < 0)
        {
            return;
        }
        int end = Math.Min(data.Length, pos + MaxEncoding);
        string a = "", b = "", c = ""; // the words before
        bool listed = false;
        int count = 0;
        while (true)
        {
            while (pos < end && data[pos] <= 0x20)
            {
                pos++;
            }
            if (pos == end)
            {
                return;
            }
            int start = pos++;
            _work++;
            if (data[start] == '%')
            {
                while (pos < end && data[pos] is not ((byte)'\r' or (byte)'\n'))
                {
                    pos++;
                }
                continue;
            }
            if (data[start] == '/' || IsRegular(data[start]))
            {
                while (pos < end && IsRegular(data[pos]))
                {
                    pos++;
                }
            }
            string word = Encoding.Latin1.GetString(data, start, pos - start);
            count++;
            if (count == 1)
            {
                if (word == "StandardEncoding")
                {
                    _standard = true;
                    return;
                }
                listed = word == "[";
            }
            else if (listed ? word == "]" : word is "def" or "readonly")
            {
                return;
            }
            else if (listed)
            {
                NameCode(count - 2, word);
            }
            else if (word == "put" && a == "dup")
            {
                NameCode(Integer(b), c);
            }
            (a, b, c) = (b, c, word);
        }
    }

    /// <summary>Where the words after the first <c>/Encoding</c> start; -1 if there is none.</summary>
    private static int EncodingStart(byte[] data)
    {
        ReadOnlySpan<byte> key = "/Encoding"u8;
        for (int from = 0; ;)
        {
            int found = data.AsSpan(from).IndexOf(key);
            if (found < 0)
            {
                return -1;
            }
            from += found + key.Length;
            if (from == data.Length || !IsRegular(data[from]))
            {
                return from;
            }
        }
    }

    private static bool IsRegular(byte b) => b > 0x20 && !"()<>[]{}/%"u8.Contains(b);

    private void NameCode(long code, string name)
    {
        if (code is >= 0 and <= 255 && name.StartsWith('/') && name.Length <= 1 + MaxName)
        {
            _codeNames[(int)code] = PdfName.Decode(Encoding.Latin1.GetBytes(name[1..]));
            _size += 100;
        }
    }

    /// <summary>A number, which may have a base before it as in <c>8#101</c>; -1 if it is not one.</summary>
    private static long Integer(string word)
    {
        int mark = word.IndexOf('#');
        if (mark > 2)
        {
            return -1;
        }
        long numberBase = mark < 0 ? 10 : Digits(word.AsSpan(0, mark), 10);
        return numberBase is >= 2 and <= 36 ? Digits(word.AsSpan(mark + 1), (int)numberBase) : -1;
    }

    private static long Digits(ReadOnlySpan<char> word, int numberBase)
    {
        if (word.Length is 0 or > 8)
        {
            return -1;
        }
        long value = 0;
        foreach (char c in word)
        {
            int digit = c is >= '0' and <= '9' ? c - '0' : c is >= 'A' and <= 'Z' ? c - 'A' + 10 : c is >= 'a' and <= 'z' ? c - 'a' + 10 : 36;
            if (digit >= numberBase)
            {
                return -1;
            }
            value = value * numberBase + digit;
        }
        return value;
    }

    // CFF

    private void ReadCff(byte[] data)
    {
        long fonts = IndexEnd(data, Number(data, 2, 1)); // the Top DICTs, after the names of the fonts
        (long first, long end) = IndexItem(data, fonts, 0);
        Dictionary<int, int> top = TopDict(data, (int)first, (int)end);
        int glyphs = top.GetValueOrDefault(17) > 0 ? (int)Number(data, top[17], 2) : 0;
        int charset = top.GetValueOrDefault(15), encoding = top.GetValueOrDefault(16);
        // The strings that name the glyphs, or their CIDs. If the program has not all the glyphs of the charset it
        // names, then which ones they are is not known.
        ushort[] numbers = charset > 2 ? ReadCharset(data, charset, glyphs)
            : Enumerable.Range(0, charset == 0 && glyphs >= IsoAdobe ? IsoAdobe : 1).Select(i => (ushort)i).ToArray();
        _work += numbers.Length;
        _size += 2 * numbers.Length;
        if (top.ContainsKey(0x0C1E))
        {
            _cids = charset > 2 ? numbers : null;
            return;
        }
        _cffNames = new CffNames(data, IndexEnd(data, fonts), numbers);
        _size += _cffNames.Strings.Length;
        _standard = encoding == 0;
        if (encoding > 1)
        {
            ReadCffEncoding(data, encoding, numbers);
        }
    }

    /// <summary>The numbers of the glyphs, which are given one by one, or in ranges with a count of one or two bytes.</summary>
    private static ushort[] ReadCharset(byte[] data, int start, int glyphs)
    {
        var numbers = new ushort[Math.Max(1, glyphs)];
        int known = 1;
        int size = (int)Number(data, start, 1);
        long position = start + 1L;
        while (size <= 2 && known < glyphs && position + 2 + size <= data.Length)
        {
            int first = (int)Number(data, position, 2);
            int last = Math.Min(first + (int)Number(data, position + 2, size), 0xFFFF);
            for (int number = first; number <= last && known < glyphs; number++)
            {
                numbers[known++] = (ushort)number;
            }
            position += 2 + size;
        }
        return numbers[..known];
    }

    private void ReadCffEncoding(byte[] data, int start, ushort[] numbers)
    {
        int kind = (int)Number(data, start, 1), count = (int)Number(data, start + 1L, 1);
        if ((kind & 0x7F) > 1)
        {
            return;
        }
        bool ranges = (kind & 0x7F) == 1;
        long position = start + 2L;
        int glyph = 1;
        for (int n = 0; n < count; n++)
        {
            int code = (int)Number(data, position, 1);
            int left = ranges ? (int)Number(data, position + 1, 1) : 0;
            position += ranges ? 2 : 1;
            for (int i = 0; i <= left && glyph + i < numbers.Length && code + i <= 255; i++)
            {
                _codeStrings[code + i] = numbers[glyph + i];
            }
            glyph += left + 1;
            _work += left + 1;
        }
        if ((kind & 0x80) != 0) // codes for glyphs that have others already
        {
            count = (int)Number(data, position, 1);
            for (int i = 0; i < count; i++)
            {
                _codeStrings[(int)Number(data, position + 1 + 3L * i, 1)] = (int)Number(data, position + 2 + 3L * i, 2);
            }
        }
    }

    /// <summary>Where the INDEX at <paramref name="start"/> ends.</summary>
    private static long IndexEnd(byte[] data, long start)
    {
        long count = Number(data, start, 2);
        return count > 0 ? IndexItem(data, start, count - 1).End : start + 2;
    }

    /// <summary>Where an item of an INDEX starts and ends.</summary>
    private static (long First, long End) IndexItem(byte[] data, long start, long i)
    {
        return TryIndexItem(data, start, i) ?? throw new DamagedException();
    }

    private static (long First, long End)? TryIndexItem(byte[] data, long start, long i)
    {
        long count = Number(data, start, 2);
        int size = (int)Number(data, start + 2, 1);
        long offsets = start + 3 + i * size, before = start + 2 + (count + 1) * size;
        if (i >= count || size is < 1 or > 4 || offsets + 2 * size > data.Length)
        {
            return null;
        }
        long first = before + Number(data, offsets, size), last = before + Number(data, offsets + size, size);
        return first <= before || first > last || last > data.Length ? null : (first, last);
    }

    /// <summary>The first operand of each operator, those of two bytes as 0x0C00 and the second one. Real numbers are 0.</summary>
    private static Dictionary<int, int> TopDict(byte[] data, int start, int end)
    {
        var entries = new Dictionary<int, int>();
        int? first = null;
        for (int i = start; i < end;)
        {
            int b = data[i++];
            if (b <= 21)
            {
                if (b == 12)
                {
                    b = 0x0C00 | (int)Number(data, i++, 1);
                }
                entries[b] = first ?? 0;
                first = null;
                continue;
            }
            int value = 0;
            if (b == 28)
            {
                value = (short)Number(data, i, 2);
                i += 2;
            }
            else if (b == 29)
            {
                value = (int)Number(data, i, 4);
                i += 4;
            }
            else if (b == 30)
            {
                while (i < end && (data[i] & 0x0F) != 0x0F && data[i] >> 4 != 0x0F)
                {
                    i++;
                }
                i++;
            }
            else if (b is >= 32 and <= 246)
            {
                value = b - 139;
            }
            else if (b is >= 247 and <= 254)
            {
                value = (b - 247 & 3) * 256 + (int)Number(data, i++, 1) + 108;
                value = b <= 250 ? value : -value;
            }
            first ??= value;
        }
        return entries;
    }

    /// <summary>The names of the glyphs of a CFF font.</summary>
    private sealed class CffNames
    {
        private readonly ushort[] _numbers;
        internal readonly byte[] Strings;

        internal CffNames(byte[] data, long strings, ushort[] numbers)
        {
            _numbers = numbers;
            Strings = data[(int)strings..(int)IndexEnd(data, strings)];
        }

        internal string? Get(int glyph) => glyph < _numbers.Length ? StringOf(_numbers[glyph]) : null;

        /// <summary>A string that all fonts have, or one of the font's own.</summary>
        internal string? StringOf(int number)
        {
            if (number < EncodingData.CffNames.Length)
            {
                return EncodingData.CffNames[number];
            }
            return Strings.Length > 2 && TryIndexItem(Strings, 0, number - EncodingData.CffNames.Length) is var (first, end)
                && end - first <= MaxName ? PdfName.Decode(Strings.AsSpan((int)first, (int)(end - first))) : null;
        }
    }

    // TrueType and OpenType

    private void ReadTables(byte[] data, bool isCollection)
    {
        long start = isCollection ? Number(data, 12, 4) : 0;
        var tables = new Dictionary<string, byte[]>();
        long count = Math.Min(Number(data, start + 4, 2), MaxTables);
        for (long entry = start + 12; count > 0 && entry + 16 <= data.Length; entry += 16, count--)
        {
            string tag = Encoding.Latin1.GetString(data, (int)entry, 4);
            if (tag is "CFF " or "post" or "cmap" && !tables.ContainsKey(tag))
            {
                long from = Math.Min(Number(data, entry + 8, 4), data.Length);
                tables[tag] = data[(int)from..(int)Math.Min(from + Number(data, entry + 12, 4), data.Length)];
            }
        }
        foreach (string tag in new[] { "CFF ", "post", "cmap" })
        {
            try
            {
                if (!tables.TryGetValue(tag, out byte[]? table))
                {
                    continue;
                }
                if (tag == "CFF ")
                {
                    ReadCff(table);
                }
                else if (tag == "cmap")
                {
                    ReadCmap(table);
                }
                else if (_cffNames is null)
                {
                    _postNames = new PostNames(table);
                    _work += _postNames.Count;
                    _size += _postNames.Table.Length + 4 * _postNames.Count;
                }
            }
            catch (DamagedException)
            {
                // the other tables count
            }
        }
    }

    private void ReadCmap(byte[] table)
    {
        var subtables = new Dictionary<(int, int), long>();
        long count = Math.Min(Number(table, 2, 2), MaxTables);
        for (long entry = 4; count > 0 && entry + 8 <= table.Length; entry += 8, count--)
        {
            subtables.TryAdd(((int)Number(table, entry, 2), (int)Number(table, entry + 2, 2)), Number(table, entry + 4, 4));
        }
        // The codes of a simple font (9.6.6.4). A symbol font has them from 0xF000 on, or as they are, or from 0xF100 or
        // 0xF200 on.
        _codeGlyphs = new int[256];
        bool isSymbol = false;
        if (subtables.TryGetValue((3, 0), out long start))
        {
            foreach ((int code, int glyph) in Codes(table, start))
            {
                if (code >> 8 == 0xF0 || code >> 8 is 0 or 0xF1 or 0xF2 && _codeGlyphs[code & 0xFF] == 0)
                {
                    _codeGlyphs[code & 0xFF] = glyph;
                    isSymbol = true;
                }
            }
        }
        if (!isSymbol && subtables.TryGetValue((1, 0), out start))
        {
            foreach ((int code, int glyph) in Codes(table, start))
            {
                if (code <= 0xFF)
                {
                    _codeGlyphs[code] = glyph;
                }
            }
        }
        foreach ((int, int) key in UnicodeTables.Append((3, 0)).Append((1, 0)))
        {
            if (_characters.Length == 0 && subtables.TryGetValue(key, out start))
            {
                ReadCharacters(table, start, key == (1, 0));
            }
        }
        _size += 4 * _characters.Length;
    }

    /// <summary>Takes the first character of each glyph, but one that others stand for only if there is no other.</summary>
    private void ReadCharacters(byte[] table, long start, bool isMacintosh)
    {
        int[] points = Array.Empty<int>();
        int length = 0;
        foreach ((int number, int glyph) in Codes(table, start))
        {
            int code = !isMacintosh ? number : number <= 0xFF ? EncodingData.MacRoman[number] : 0;
            if (code is < 0x20 or >= 0x7F and < 0xA0 or >= 0xD800 and <= 0xDFFF || (code & 0xFFFE) == 0xFFFE)
            {
                continue;
            }
            if (glyph >= points.Length)
            {
                Array.Resize(ref points, Math.Max(glyph + 1, 2 * points.Length));
            }
            if (points[glyph] == 0 || IsRadical(points[glyph]) && !IsRadical(code) && !IsPrivate(code))
            {
                points[glyph] = code;
                length = Math.Max(length, glyph + 1);
            }
        }
        _characters = points[..length];
    }

    /// <summary>The codes of a cmap subtable that have a glyph, in order, with its number.</summary>
    private IEnumerable<(int Code, int Glyph)> Codes(byte[] table, long start)
    {
        int count = 0;
        foreach ((int Code, int Glyph) pair in Subtable(table, start))
        {
            if (count == MaxCodes)
            {
                break;
            }
            count++;
            if (pair.Glyph != 0)
            {
                yield return pair;
            }
        }
        _work += count;
    }

    /// <summary>
    /// The codes of a cmap subtable in order, with their glyphs, and one with glyph 0 for each segment.
    /// It ends where the table does. What overlaps the segment before is left out.
    /// </summary>
    private static IEnumerable<(int Code, int Glyph)> Subtable(byte[] table, long start)
    {
        int Short(long at) => BinaryPrimitives.ReadUInt16BigEndian(table.AsSpan((int)at));
        uint Long(long at) => BinaryPrimitives.ReadUInt32BigEndian(table.AsSpan((int)at));
        if (start + 2 > table.Length)
        {
            yield break;
        }
        int kind = Short(start);
        long following = 0;
        if (kind == 0)
        {
            yield return (0, 0);
            for (int code = 0; code < 256 && start + 6 + code < table.Length; code++)
            {
                yield return (code, table[start + 6 + code]);
            }
        }
        else if (kind == 4 && start + 8 <= table.Length)
        {
            int length = Short(start + 6) & ~1; // of each of the four lists
            long starts = start + 16 + length;
            for (int i = 0; i < length; i += 2)
            {
                long place = starts + 2 * length + i;
                if (place + 2 > table.Length)
                {
                    yield break;
                }
                yield return (0, 0);
                int first = Short(starts + i), last = Short(start + 14 + i), delta = Short(starts + length + i), offset = Short(place);
                for (int code = (int)Math.Max(first, following); code <= last; code++)
                {
                    long at = place + offset + 2L * (code - first);
                    int glyph = offset == 0 ? code : at + 2 <= table.Length ? Short(at) : 0;
                    yield return (code, glyph != 0 || offset == 0 ? glyph + delta & 0xFFFF : 0);
                }
                following = Math.Max(following, last + 1);
            }
        }
        else if (kind == 6 && start + 10 <= table.Length)
        {
            int first = Short(start + 6), length = Short(start + 8);
            yield return (0, 0);
            for (int i = 0; i < length && start + 12 + 2L * i <= table.Length; i++)
            {
                yield return (first + i, Short(start + 10 + 2L * i));
            }
        }
        else if (kind == 12 && start + 16 <= table.Length)
        {
            uint groups = Long(start + 12);
            for (long i = 0; i < groups; i++)
            {
                long entry = start + 16 + 12 * i;
                if (entry + 12 > table.Length)
                {
                    yield break;
                }
                yield return (0, 0);
                long first = Long(entry), last = Long(entry + 4), glyph = Long(entry + 8);
                long end = Math.Min(Math.Min(last, 0x10FFFF), first + 0xFFFF - glyph);
                for (long code = Math.Max(first, following); code <= end; code++)
                {
                    yield return ((int)code, (int)(glyph + code - first));
                }
                following = Math.Max(following, last + 1);
            }
        }
    }

    /// <summary>The names of the glyphs in a <c>post</c> table.</summary>
    private sealed class PostNames
    {
        internal readonly byte[] Table;
        internal readonly int Count; // of the names that are not in the Macintosh order
        private readonly int _glyphs;
        private readonly int[] _places; // of these names

        internal PostNames(byte[] data)
        {
            _glyphs = data.Length >= 4 && Number(data, 0, 4) == 0x20000 ? (int)Number(data, 32, 2) : 0;
            _places = new int[_glyphs];
            int place = 34 + 2 * _glyphs;
            while (place < data.Length && Count < _glyphs)
            {
                _places[Count++] = place;
                place += 1 + data[place];
            }
            Array.Resize(ref _places, Count);
            Table = data[..Math.Min(place, data.Length)];
        }

        internal string? Get(int glyph)
        {
            if (glyph >= _glyphs || 36 + 2 * glyph > Table.Length)
            {
                return null;
            }
            int i = (int)Number(Table, 34 + 2L * glyph, 2);
            if (i < EncodingData.MacNames.Length)
            {
                return EncodingData.MacNames[i];
            }
            i -= EncodingData.MacNames.Length;
            if (i >= Count)
            {
                return null;
            }
            int start = _places[i] + 1;
            return PdfName.Decode(Table.AsSpan(start, Math.Min(Table[start - 1], Table.Length - start)));
        }
    }

    /// <summary>
    /// The font programs of a document, kept from page to page, as most pages have the same fonts.
    /// Only streams are kept, whose data cannot change unnoticed.
    /// </summary>
    internal sealed class Kept
    {
        private readonly PdfReader _reader;
        private readonly Dictionary<PdfStream, (byte[] Raw, FontProgram? Program, int Work)> _entries = new(ReferenceEqualityComparer.Instance);
        private int _size;

        internal Kept(PdfReader reader)
        {
            _reader = reader;
        }

        /// <summary>The program in a stream, or null if it cannot be decoded, and how much work it was to read.</summary>
        internal (FontProgram? Program, int Work) Get(PdfStream stream)
        {
            if (_entries.TryGetValue(stream, out var entry) && entry.Raw == stream.Raw)
            {
                return (entry.Program, entry.Work);
            }
            FontProgram? program = null;
            int work = DamagedWork;
            try
            {
                byte[] data = _reader.DecodeStream(stream);
                program = new FontProgram(data);
                work = data.Length / 32 + program._work + program._size / 16;
            }
            catch (PdfException)
            {
                // the text is read without it
            }
            int added = program?._size ?? 100;
            if (_size + added > KeptBytes)
            {
                _entries.Clear();
                _size = 0;
            }
            if (added <= KeptBytes)
            {
                _entries[stream] = (stream.Raw, program, work);
                _size += added;
            }
            return (program, work);
        }
    }
}
