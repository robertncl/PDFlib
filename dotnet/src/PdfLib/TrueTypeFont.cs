using System.Collections.Concurrent;
using System.Security.Cryptography;
using System.Text;

namespace PdfLib;

/// <summary>The bytes are not a TrueType font this library can embed.</summary>
public class FontFormatException : ArgumentException
{
    /// <summary>Creates the exception.</summary>
    public FontFormatException(string message) : base(message)
    {
    }
}

/// <summary>
/// A TrueType font to draw text with, embedded in the documents that use it, subset to the glyphs
/// they draw. Pass it where a drawing method takes a font:
/// <code>
/// var font = TrueTypeFont.Open("NotoSans-Regular.ttf");
/// page.DrawText("Привет, 世界", 72, 700, font, 14);
/// </code>
/// <para>
/// The font is read from its tables as the OpenType specification describes them, and embedded
/// as ISO 32000-1:2008 describes: a Type 0 font with Identity-H encoding (9.7.5.2) over a
/// CIDFontType2 font whose CIDs are glyph indexes (9.7.4.2), with the subset font program as
/// FontFile2 (9.9) and a ToUnicode CMap so that text can be copied and searched (9.10.3).
/// Subsetting keeps the glyph indexes: glyphs not used, directly or as parts of composite glyphs,
/// become empty. Fonts whose OS/2 table forbids embedding are refused; fonts that forbid
/// subsetting are embedded whole.
/// </para>
/// <para>
/// Text is shaped with the font's layout tables, also text that is written right to left, joined or in
/// syllables, or has combining marks. Not done: vertical writing.
/// </para>
/// <para>
/// Every read is checked against the table it reads from, and composite glyphs are followed once
/// each, so a damaged or hostile font throws <see cref="FontFormatException"/> instead of reading
/// out of bounds or looping. Instances can be shared between documents and threads.
/// </para>
/// </summary>
public sealed class TrueTypeFont : Font
{
    private const int Restricted = 0x0002;
    private const int NoSubsetting = 0x0100;
    private const int BitmapOnly = 0x0200;

    // Tables kept in the subset; the others (layout, hinting caches, signatures) are dropped.
    private static readonly string[] KeptTables =
        { "OS/2", "cmap", "cvt ", "fpgm", "glyf", "head", "hhea", "hmtx", "loca", "maxp", "name", "post", "prep" };

    private static readonly (int Platform, int Encoding)[] CmapPreference =
        { (3, 10), (0, 6), (0, 4), (3, 1), (0, 3), (0, 2), (0, 1), (0, 0) };

    private readonly byte[] _data;
    private readonly Dictionary<string, (long Offset, long Length)> _tables = new();
    private readonly int[] _bbox;
    private readonly int[] _advances;
    private readonly long[] _loca;
    private readonly bool _subset;
    private readonly Cff? _cff; // null for TrueType outlines
    private readonly bool _identity; // whether CFF outlines are named by glyph number in a PDF
    private readonly int _italicAngle; // 16.16 fixed point
    private readonly bool _fixedPitch;
    private readonly int _cmapFormat;
    private Layout.Substitutions? _substitutions;
    private Layout.Kerning? _kerns;
    private Shaping? _shaping;

    /// <summary>Held while the layout tables are used: they keep what they read, and the run being shaped.</summary>
    internal object LayoutLock { get; } = new();

    private readonly Dictionary<long, int> _pairCache = new();

    /// <summary>Whether to use the font's ligatures (GSUB <c>liga</c>). Set it before drawing with the font.</summary>
    public bool Ligatures { get; set; } = true;

    /// <summary>Whether to kern (GPOS <c>kern</c>, else the <c>kern</c> table). Set it before drawing with the font.</summary>
    public bool Kerning { get; set; } = true;
    private readonly long _cmapOffset;
    private readonly long _cmapLength;
    private readonly ConcurrentDictionary<int, int> _glyphCache = new();
    private readonly ConcurrentDictionary<int, Dictionary<int, string>> _blocks = new(); // the first character of each glyph

    /// <summary>A bounds-checked big-endian reader over one table.</summary>
    private sealed class Table : Layout.IReader
    {
        private readonly byte[] _data;
        private readonly long _start;
        private readonly long _end;
        private readonly string _tag;
        private int _entries;

        public Table(TrueTypeFont font, string tag)
        {
            var (offset, length) = font._tables[tag];
            _data = font._data;
            _start = offset;
            _end = offset + length;
            _tag = tag.Trim();
        }

        public long Length => _end - _start;

        private int Check(long offset, int size)
        {
            if (offset < 0 || _start + offset + size > _end)
            {
                throw new FontFormatException($"the {_tag} table is too short");
            }
            return (int)(_start + offset);
        }

        public string Tag(long offset)
        {
            int p = Check(offset, 4);
            return Encoding.Latin1.GetString(_data, p, 4);
        }

        public void Require(long offset, long size)
        {
            if (offset < 0 || size < 0 || _start + offset + size > _end)
            {
                throw new FontFormatException($"the {_tag} table is too short");
            }
        }

        public int Take(int count)
        {
            _entries += count;
            if (_entries > Layout.IReader.MaxEntries)
            {
                throw new FontFormatException($"the {_tag} table is too large");
            }
            return count;
        }

        public int U16(long offset)
        {
            int p = Check(offset, 2);
            return _data[p] << 8 | _data[p + 1];
        }

        public int I16(long offset) => (short)U16(offset);

        public long U32(long offset)
        {
            int p = Check(offset, 4);
            return (long)_data[p] << 24 | (long)_data[p + 1] << 16 | (long)_data[p + 2] << 8 | _data[p + 3];
        }

        public byte[] Bytes(long offset, int size)
        {
            int p = Check(offset, size);
            return _data[p..(p + size)];
        }
    }

    /// <summary>
    /// Reads a TrueType or OpenType font, or font <paramref name="index"/> of a .ttc or .otc
    /// collection (for a single font, the index is 0).
    /// </summary>
    /// <exception cref="FontFormatException">The font is damaged, of a kind not supported, or may not be embedded.</exception>
    public TrueTypeFont(byte[] font, int index = 0)
    {
        _data = (byte[])font.Clone();
        if (_data.Length < 12)
        {
            throw new FontFormatException("not a TrueType font: too short");
        }
        int start = 0;
        if (Encoding.Latin1.GetString(_data, 0, 4) == "ttcf")
        {
            long fonts = ReadU32(8);
            if (index < 0 || index >= fonts || 12 + 4 * fonts > _data.Length)
            {
                throw new FontFormatException($"the collection has {fonts} fonts; there is no font {index}");
            }
            long at = ReadU32(12 + 4 * index);
            if (at + 12 > _data.Length)
            {
                throw new FontFormatException("the collection's font directory lies past its end");
            }
            start = (int)at;
        }
        else if (index != 0)
        {
            throw new FontFormatException("not a font collection: the only font is font 0");
        }
        string version = Encoding.Latin1.GetString(_data, start, 4);
        if (version != "\0\u0001\0\0" && version != "true" && version != "OTTO")
        {
            throw new FontFormatException("not a TrueType or OpenType font");
        }
        bool otto = version == "OTTO";
        int count = _data[start + 4] << 8 | _data[start + 5];
        if (start + 12 + 16L * count > _data.Length)
        {
            throw new FontFormatException("the font's table directory is cut off");
        }
        for (int i = 0; i < count; i++)
        {
            int record = start + 12 + 16 * i;
            string tag = Encoding.Latin1.GetString(_data, record, 4);
            long offset = ReadU32(record + 8);
            long length = ReadU32(record + 12);
            if (offset + length > _data.Length)
            {
                throw new FontFormatException($"the '{tag}' table runs past the end of the font");
            }
            _tables.TryAdd(tag, (offset, length));
        }
        string[] required = otto ? new[] { "head", "hhea", "maxp", "hmtx", "CFF ", "cmap" }
            : new[] { "head", "hhea", "maxp", "hmtx", "loca", "glyf", "cmap" };
        foreach (string tag in required)
        {
            if (!_tables.ContainsKey(tag))
            {
                throw new FontFormatException($"the font has no '{tag}' table");
            }
        }

        var head = new Table(this, "head");
        UnitsPerEm = head.U16(18);
        if (UnitsPerEm < 16 || UnitsPerEm > 16384)
        {
            throw new FontFormatException("the font's units per em are out of range");
        }
        _bbox = new[] { head.I16(36), head.I16(38), head.I16(40), head.I16(42) };
        bool longLoca = head.I16(50) != 0;

        NumGlyphs = new Table(this, "maxp").U16(4);
        if (NumGlyphs == 0)
        {
            throw new FontFormatException("the font has no glyphs");
        }
        var hhea = new Table(this, "hhea");
        int ascender = hhea.I16(4);
        int descender = hhea.I16(6);
        int metrics = hhea.U16(34);
        if (metrics < 1 || metrics > NumGlyphs)
        {
            throw new FontFormatException("the font's horizontal metrics count is out of range");
        }
        var hmtx = new Table(this, "hmtx");
        _advances = new int[NumGlyphs];
        for (int g = 0; g < NumGlyphs; g++)
        {
            _advances[g] = hmtx.U16(4L * Math.Min(g, metrics - 1));
        }

        _loca = Array.Empty<long>();
        if (!otto)
        {
            var loca = new Table(this, "loca");
            long glyfLength = _tables["glyf"].Length;
            _loca = new long[NumGlyphs + 1];
            for (int i = 0; i <= NumGlyphs; i++)
            {
                _loca[i] = longLoca ? loca.U32(4L * i) : loca.U16(2L * i) * 2L;
            }
            for (int i = 0; i < NumGlyphs; i++)
            {
                if (!(_loca[i] <= _loca[i + 1] && _loca[i + 1] <= glyfLength))
                {
                    throw new FontFormatException($"glyph {i} lies outside the glyf table");
                }
            }
        }

        int fsType = 0;
        int? cap = null;
        if (_tables.ContainsKey("OS/2"))
        {
            var os2 = new Table(this, "OS/2");
            fsType = os2.U16(8);
            if (os2.U16(0) >= 2 && os2.Length >= 90)
            {
                cap = os2.I16(88);
            }
        }
        if ((fsType & 0x000F) == Restricted)
        {
            throw new FontFormatException("the font's license does not allow embedding it (OS/2 fsType)");
        }
        if ((fsType & BitmapOnly) != 0)
        {
            throw new FontFormatException("the font's license allows embedding only its bitmaps (OS/2 fsType)");
        }
        _subset = (fsType & NoSubsetting) == 0;
        if (otto)
        {
            var (offset, length) = _tables["CFF "];
            _cff = new Cff(_data[(int)offset..(int)(offset + length)], NumGlyphs);
        }
        _identity = _cff is null || _cff.Identity();

        if (_tables.ContainsKey("post"))
        {
            var post = new Table(this, "post");
            _italicAngle = (int)post.U32(4);
            _fixedPitch = post.U32(12) != 0;
        }

        Name = PostScriptName();
        Ascent = Scale(ascender);
        Descent = Scale(descender);
        CapHeight = Scale(cap ?? ascender);
        (_cmapFormat, _cmapOffset, _cmapLength) = FindCmap();
    }

    /// <summary>Reads the .ttf or .otf font in a file, or font <paramref name="index"/> of a .ttc or .otc collection.</summary>
    public static TrueTypeFont Open(string path, int index = 0) => new(File.ReadAllBytes(path), index);

    /// <summary>Whether the outlines are CFF (an OpenType .otf font), not TrueType.</summary>
    public bool IsCff => _cff is not null;

    private long ReadU32(int p) => (long)_data[p] << 24 | (long)_data[p + 1] << 16 | (long)_data[p + 2] << 8 | _data[p + 3];

    /// <summary>The font's PostScript name, from its name table.</summary>
    public override string Name { get; }

    /// <inheritdoc/>
    public override int Ascent { get; }

    /// <inheritdoc/>
    public override int Descent { get; }

    /// <inheritdoc/>
    public override int CapHeight { get; }

    /// <summary>The font's design units per em.</summary>
    public int UnitsPerEm { get; }

    /// <summary>The number of glyphs in the font.</summary>
    public int NumGlyphs { get; }

    internal override int CodeSize => 2;

    /// <summary>Font units to thousandths of an em, rounded to the nearest (halves up).</summary>
    private int Scale(int value) => (int)Scale((long)value);

    /// <summary>As above, of a sum that may be large in a damaged font.</summary>
    internal long Scale(long value)
    {
        long a = value * 1000 + UnitsPerEm / 2;
        long q = a / UnitsPerEm;
        return a % UnitsPerEm != 0 && a < 0 ? q - 1 : q; // floor division
    }

    private string PostScriptName()
    {
        if (!_tables.ContainsKey("name"))
        {
            return "Font";
        }
        var table = new Table(this, "name");
        int count = table.U16(2);
        int strings = table.U16(4);
        string? found = null;
        foreach (int platform in new[] { 3, 1 })
        {
            for (int i = 0; i < count; i++)
            {
                int record = 6 + 12 * i;
                if (table.U16(record) != platform || table.U16(record + 6) != 6)
                {
                    continue;
                }
                byte[] raw = table.Bytes(strings + table.U16(record + 10), table.U16(record + 8));
                found = platform == 3 ? Encoding.BigEndianUnicode.GetString(raw) : Encoding.Latin1.GetString(raw);
                break;
            }
            if (found != null)
            {
                break;
            }
        }
        // A PDF name made of printable ASCII without delimiters (9.6.2.1, 7.3.5).
        var clean = new StringBuilder();
        foreach (char c in found ?? "")
        {
            if (c >= '!' && c <= '~' && "[](){}<>/%#".IndexOf(c) < 0 && clean.Length < 63)
            {
                clean.Append(c);
            }
        }
        return clean.Length > 0 ? clean.ToString() : "Font";
    }

    /// <summary>The Unicode subtable: format, offset in the cmap table, length.</summary>
    private (int, long, long) FindCmap()
    {
        var cmap = new Table(this, "cmap");
        int count = cmap.U16(2);
        var subtables = new Dictionary<(int, int), long>();
        for (int i = 0; i < count; i++)
        {
            subtables.TryAdd((cmap.U16(4 + 8 * i), cmap.U16(6 + 8 * i)), cmap.U32(8 + 8 * i));
        }
        foreach (var key in CmapPreference)
        {
            if (!subtables.TryGetValue(key, out long offset))
            {
                continue;
            }
            int format = cmap.U16(offset);
            if (format == 12)
            {
                return (12, offset, cmap.U32(offset + 4));
            }
            if (format == 4)
            {
                return (4, offset, cmap.U16(offset + 2));
            }
        }
        throw new FontFormatException("the font has no Unicode character map (cmap format 4 or 12)");
    }

    /// <summary>The glyph for a Unicode code point, or 0 (the missing glyph) when there is none.</summary>
    public int Glyph(int codePoint) => _glyphCache.GetOrAdd(codePoint, Lookup);

    private int Lookup(int c)
    {
        var cmap = new Table(this, "cmap");
        long offset = _cmapOffset;
        if (_cmapFormat == 12)
        {
            long groups = cmap.U32(offset + 12);
            if (16 + 12 * groups > _cmapLength)
            {
                throw new FontFormatException("the cmap table is too short");
            }
            long lo = 0;
            long hi = groups - 1;
            while (lo <= hi)
            {
                long middle = (lo + hi) / 2;
                long record = offset + 16 + 12 * middle;
                long start = cmap.U32(record);
                long end = cmap.U32(record + 4);
                if (c < start)
                {
                    hi = middle - 1;
                }
                else if (c > end)
                {
                    lo = middle + 1;
                }
                else
                {
                    long glyph = cmap.U32(record + 8) + c - start;
                    return glyph < NumGlyphs ? (int)glyph : 0;
                }
            }
            return 0;
        }
        if (c > 0xFFFF)
        {
            return 0;
        }
        int segments = cmap.U16(offset + 6) / 2;
        long ends = offset + 14;
        long starts = offset + 16 + 2L * segments;
        long deltas = starts + 2L * segments;
        long ranges = starts + 4L * segments;
        int low = 0;
        int high = segments - 1;
        while (low < high) // the first segment whose end is at least c
        {
            int middle = (low + high) / 2;
            if (cmap.U16(ends + 2L * middle) < c)
            {
                low = middle + 1;
            }
            else
            {
                high = middle;
            }
        }
        if (segments == 0 || cmap.U16(ends + 2L * low) < c || cmap.U16(starts + 2L * low) > c)
        {
            return 0;
        }
        int segmentStart = cmap.U16(starts + 2L * low);
        int delta = cmap.U16(deltas + 2L * low);
        int rangeOffset = cmap.U16(ranges + 2L * low);
        int result;
        if (rangeOffset == 0)
        {
            result = (c + delta) & 0xFFFF;
        }
        else
        {
            result = cmap.U16(ranges + 2L * low + rangeOffset + 2L * (c - segmentStart));
            if (result != 0)
            {
                result = (result + delta) & 0xFFFF;
            }
        }
        return result < NumGlyphs ? result : 0;
    }

    /// <summary>The font's ligatures and kerning, read at first use. A damaged layout table is left out.</summary>
    private (Layout.Substitutions, Layout.Kerning) ReadLayout()
    {
        if (_substitutions is null || _kerns is null)
        {
            try
            {
                _substitutions = new Layout.Substitutions(Optional("GSUB"), NumGlyphs);
            }
            catch (FontFormatException)
            {
                _substitutions = new Layout.Substitutions(null, NumGlyphs);
            }
            try
            {
                _kerns = new Layout.Kerning(Optional("GPOS"), Optional("kern"));
            }
            catch (FontFormatException)
            {
                _kerns = new Layout.Kerning(null, null);
            }
        }
        return (_substitutions, _kerns);
    }

    private Layout.IReader? Optional(string tag) => _tables.ContainsKey(tag) ? new Table(this, tag) : null;

    /// <summary>
    /// The glyphs that draw <paramref name="text"/>, each with the text it stands for. With
    /// <paramref name="strict"/>, a character the font has no glyph for throws. Ligatures form
    /// within runs of text between spaces.
    /// </summary>
    private List<Layout.Shaped> Shape(string text, bool strict = true)
    {
        var glyphs = new List<Layout.Shaped>(text.Length);
        foreach (Rune rune in text.EnumerateRunes())
        {
            int glyph = Glyph(rune.Value);
            if (glyph == 0 && strict)
            {
                throw NoGlyph(rune.Value);
            }
            glyphs.Add(new Layout.Shaped(glyph, rune.ToString()));
        }
        if (!Ligatures)
        {
            return glyphs;
        }
        lock (LayoutLock)
        {
            return Ligate(glyphs);
        }
    }

    private List<Layout.Shaped> Ligate(List<Layout.Shaped> glyphs)
    {
        var (substitutions, _) = ReadLayout();
        if (substitutions.IsEmpty)
        {
            return glyphs;
        }
        var output = new List<Layout.Shaped>(glyphs.Count);
        int start = 0;
        for (int i = 0; i <= glyphs.Count; i++)
        {
            if (i == glyphs.Count || glyphs[i].Text == " ")
            {
                output.AddRange(substitutions.Apply(glyphs.GetRange(start, i - start)));
                if (i < glyphs.Count)
                {
                    output.Add(glyphs[i]);
                }
                start = i + 1;
            }
        }
        return output;
    }

    /// <summary>The tables for complex text, read at first use. A damaged one is left out.</summary>
    internal Shaping LayoutTables() => _shaping ??= new Shaping(Optional, NumGlyphs);

    /// <summary>The font's legacy kern table, if that is what it has to kern with.</summary>
    internal Layout.Kerning? LegacyKerning()
    {
        var (_, kerns) = ReadLayout();
        return kerns.IsLegacy ? kerns : null;
    }

    private List<int> Glyphs(string text) => Shape(text).Select(s => s.Glyph).ToList();

    /// <summary>Returns the character codes for <paramref name="text"/>: glyph indexes, two bytes each,
    /// after ligatures are formed; from left to right, so those of right-to-left text start with its end.</summary>
    /// <exception cref="ArgumentException">The font has no glyph for a character.</exception>
    public override byte[] Encode(string text)
    {
        if (UnicodeText.IsComplex(text))
        {
            return new Paragraph(this, text, true).Line().Codes;
        }
        List<int> glyphs = Glyphs(text);
        var output = new byte[glyphs.Count * 2];
        for (int i = 0; i < glyphs.Count; i++)
        {
            output[2 * i] = (byte)(glyphs[i] >> 8);
            output[2 * i + 1] = (byte)glyphs[i];
        }
        return output;
    }

    /// <inheritdoc/>
    internal override TextLine Line(string text) =>
        UnicodeText.IsComplex(text) ? new Paragraph(this, text, true).Line() : base.Line(text);

    /// <summary>Whether complex text can have character <paramref name="c"/>.</summary>
    internal bool Has(int c) => Glyph(c) != 0 || UnicodeText.IsIgnorable(c) || HasParts(c);

    /// <summary>Whether the font has the letter and marks, or the vowel signs, that make up <paramref name="c"/>.</summary>
    private bool HasParts(int c) => Paragraph.Parts(this, c).Count > 0
        || Syllables.Signs(c) is int[] signs && signs.All(s => Glyph(s) != 0 || HasParts(s));

    /// <summary>The first character with <paramref name="glyph"/> in the block of 256 that <paramref name="near"/> is
    /// in; empty if none has it.</summary>
    internal string DrawnFor(int glyph, int near)
    {
        Dictionary<int, string> block = _blocks.GetOrAdd(near >> 8, k =>
        {
            var found = new Dictionary<int, string>();
            for (int c = k << 8; c <= (k << 8 | 0xFF); c++)
            {
                if (c is < 0xD800 or > 0xDFFF)
                {
                    found.TryAdd(Glyph(c), UnicodeText.ToText(c));
                }
            }
            return found;
        });
        return glyph != 0 && block.TryGetValue(glyph, out string? text) ? text : "";
    }

    internal ArgumentException NoGlyph(int c) => new($"{Name} has no glyph for '{new Rune(c)}' (U+{c:X4})");

    /// <inheritdoc/>
    public override bool CanEncode(string text)
    {
        if (UnicodeText.IsComplex(text))
        {
            return UnicodeText.CodePoints(text).All(Has);
        }
        foreach (Rune rune in text.EnumerateRunes())
        {
            if (Glyph(rune.Value) == 0)
            {
                return false;
            }
        }
        return true;
    }

    internal int Advance(int glyph) => _advances[glyph];

    internal int GlyphWidth(int glyph) => Scale(_advances[glyph]);

    /// <summary>Total advance width of character codes, kerning included, in thousandths of the font size.</summary>
    public override int CodeWidth(ReadOnlySpan<byte> codes)
    {
        int total = 0;
        for (int i = 0; i + 1 < codes.Length; i += 2)
        {
            total += GlyphWidth(codes[i] << 8 | codes[i + 1]);
            if (Kerning && i > 0)
            {
                total += Pair(codes[i - 2] << 8 | codes[i - 1], codes[i] << 8 | codes[i + 1]);
            }
        }
        return total;
    }

    /// <summary>The kerning between two glyphs, in thousandths of the font size.</summary>
    private int Pair(int left, int right)
    {
        if (!Kerning)
        {
            return 0;
        }
        long key = (long)left << 16 | (long)right;
        lock (LayoutLock)
        {
            if (!_pairCache.TryGetValue(key, out int value))
            {
                var (_, kerns) = ReadLayout();
                value = _pairCache[key] = kerns.IsEmpty ? 0 : Scale(kerns.Pair(left, right));
            }
            return value;
        }
    }

    /// <inheritdoc/>
    internal override int Kern(ReadOnlySpan<byte> left, ReadOnlySpan<byte> right)
    {
        if (left.Length < 2 || right.Length < 2)
        {
            return 0;
        }
        return Pair(left[^2] << 8 | left[^1], right[0] << 8 | right[1]);
    }

    /// <inheritdoc/>
    internal override List<object> Kerned(byte[] codes)
    {
        var parts = new List<object>();
        int start = 0;
        for (int i = 2; i + 1 < codes.Length; i += 2)
        {
            int kern = Pair(codes[i - 2] << 8 | codes[i - 1], codes[i] << 8 | codes[i + 1]);
            if (kern != 0)
            {
                parts.Add(codes[start..i]);
                parts.Add(-kern);
                start = i;
            }
        }
        parts.Add(codes[start..(codes.Length / 2 * 2)]);
        return parts;
    }

    /// <inheritdoc/>
    public override double Width(string text, double size) => Line(text).Width * size / 1000;

    /// <inheritdoc/>
    public override string ToString() => $"TrueTypeFont({Name})";

    // -- embedding --------------------------------------------------------------------------------

    /// <summary>Notes the glyphs <paramref name="text"/> draws, each with the first text it stood for.
    /// <paramref name="lines"/> are those it was broken into, if it was.</summary>
    internal void Record(Dictionary<int, string> used, string text, IEnumerable<TextLine>? lines)
    {
        foreach (string line in text.Split('\n'))
        {
            if (!UnicodeText.IsComplex(line))
            {
                Note(used, Shape(line, strict: false));
            }
            else if (lines is null)
            {
                Note(used, new Paragraph(this, line, false).Line().Glyphs);
            }
        }
        foreach (TextLine line in lines ?? Array.Empty<TextLine>())
        {
            Note(used, line.Glyphs);
        }
    }

    /// <summary>Notes the first text of each glyph, or the first that it draws alone: see <see cref="Paragraph.PartMark"/>.</summary>
    private static void Note(Dictionary<int, string> used, List<Layout.Shaped> glyphs)
    {
        foreach (var (glyph, text) in glyphs)
        {
            if (!used.TryGetValue(glyph, out string? old) || old.Length == 0 || IsPart(old) && text.Length > 0 && !IsPart(text))
            {
                used[glyph] = text;
            }
        }
    }

    private static bool IsPart(string text) => text.Length > 0 && text[0] == Paragraph.PartMark[0];

    /// <summary>Glyph 0, the glyphs drawn, and every glyph they are built from, sorted.</summary>
    private List<int> KeptGlyphs(Dictionary<int, string> used)
    {
        if (!_subset)
        {
            return Enumerable.Range(0, NumGlyphs).ToList();
        }
        var kept = new SortedSet<int>();
        if (_cff is not null)
        {
            kept.Add(0);
            kept.UnionWith(used.Keys);
            return kept.ToList();
        }
        var work = new Stack<int>();
        work.Push(0);
        foreach (int glyph in used.Keys)
        {
            work.Push(glyph);
        }
        var glyf = new Table(this, "glyf");
        while (work.Count > 0)
        {
            int glyph = work.Pop();
            if (!kept.Add(glyph))
            {
                continue;
            }
            long start = _loca[glyph];
            long end = _loca[glyph + 1];
            if (end - start < 10 || glyf.I16(start) >= 0)
            {
                continue;
            }
            long position = start + 10; // a composite glyph: follow its components
            while (true)
            {
                int flags = glyf.U16(position);
                int component = glyf.U16(position + 2);
                if (component < NumGlyphs && !kept.Contains(component))
                {
                    work.Push(component);
                }
                position += 4 + ((flags & 0x0001) != 0 ? 4 : 2);
                if ((flags & 0x0008) != 0)
                {
                    position += 2;
                }
                else if ((flags & 0x0040) != 0)
                {
                    position += 4;
                }
                else if ((flags & 0x0080) != 0)
                {
                    position += 8;
                }
                if ((flags & 0x0020) == 0 || position >= end)
                {
                    break;
                }
            }
        }
        return kept.ToList();
    }

    /// <summary>
    /// The font program to embed for <paramref name="text"/>: the same font, with the same glyph
    /// numbers, keeping only the outlines that <paramref name="text"/> needs.
    /// For a font with CFF outlines, a CFF font whose CIDs are the glyph numbers.
    /// </summary>
    public byte[] Subset(string text)
    {
        var used = new Dictionary<int, string>();
        Record(used, text, null);
        List<int> kept = KeptGlyphs(used);
        return CffSubset(kept) ?? Program(new HashSet<int>(kept));
    }

    /// <summary>The CFF font of the glyphs <paramref name="kept"/>; null if the font is not CFF or must be embedded whole.</summary>
    private byte[]? CffSubset(List<int> kept) => _subset ? _cff?.Subset(kept) : null;

    internal byte[] Program(ISet<int> kept)
    {
        if (_cff is not null) // the whole font, as a font file of its own (it may come from a collection)
        {
            var whole = new SortedDictionary<string, byte[]>(StringComparer.Ordinal);
            foreach (var (tag, entry) in _tables)
            {
                if (tag != "DSIG")
                {
                    whole[tag] = _data[(int)entry.Offset..(int)(entry.Offset + entry.Length)];
                }
            }
            if (!_identity) // a PDF names the glyphs of a CID-keyed font by CID
            {
                whole["CFF "] = _cff.Whole();
            }
            return Assemble(whole, 0x4F54544F);
        }
        var glyfTable = new Table(this, "glyf");
        var glyf = new MemoryStream();
        var loca = new MemoryStream();
        for (int glyph = 0; glyph < NumGlyphs; glyph++)
        {
            PutU32(loca, glyf.Length);
            if (kept.Contains(glyph))
            {
                glyf.Write(glyfTable.Bytes(_loca[glyph], (int)(_loca[glyph + 1] - _loca[glyph])));
                Pad(glyf);
            }
        }
        PutU32(loca, glyf.Length);
        var tables = new SortedDictionary<string, byte[]>(StringComparer.Ordinal);
        foreach (string tag in KeptTables)
        {
            if (_tables.TryGetValue(tag, out var entry))
            {
                tables[tag] = _data[(int)entry.Offset..(int)(entry.Offset + entry.Length)];
            }
        }
        tables["glyf"] = glyf.ToArray();
        tables["loca"] = loca.ToArray();
        byte[] head = tables["head"];
        head[50] = 0;
        head[51] = 1; // long loca offsets
        return Assemble(tables, 0x00010000);
    }

    /// <summary>
    /// A font file of <paramref name="tables"/>, in tag order, with checksums and the head
    /// table's checkSumAdjustment set.
    /// </summary>
    private static byte[] Assemble(SortedDictionary<string, byte[]> tables, uint version)
    {
        int count = tables.Count;
        int search = 1 << (31 - System.Numerics.BitOperations.LeadingZeroCount((uint)count));
        var font = new MemoryStream();
        PutU32(font, version);
        PutU16(font, count);
        PutU16(font, search * 16);
        PutU16(font, System.Numerics.BitOperations.TrailingZeroCount(search));
        PutU16(font, count * 16 - search * 16);
        long offset = 12 + 16L * count;
        var body = new MemoryStream();
        long headOffset = -1;
        foreach (var (tag, table) in tables)
        {
            byte[] bytes = table;
            if (tag == "head")
            {
                headOffset = offset + body.Length;
                bytes = (byte[])table.Clone();
                bytes[8] = bytes[9] = bytes[10] = bytes[11] = 0; // checkSumAdjustment, set below
            }
            font.Write(Encoding.Latin1.GetBytes(tag));
            PutU32(font, Checksum(bytes));
            PutU32(font, offset + body.Length);
            PutU32(font, bytes.Length);
            body.Write(bytes);
            Pad(body);
        }
        font.Write(body.ToArray());
        byte[] result = font.ToArray();
        if (headOffset < 0)
        {
            return result;
        }
        long adjustment = (0xB1B0AFBAL - Checksum(result)) & 0xFFFFFFFFL;
        int p = (int)headOffset + 8;
        result[p] = (byte)(adjustment >> 24);
        result[p + 1] = (byte)(adjustment >> 16);
        result[p + 2] = (byte)(adjustment >> 8);
        result[p + 3] = (byte)adjustment;
        return result;
    }

    private static void PutU16(Stream output, int value)
    {
        output.WriteByte((byte)(value >> 8));
        output.WriteByte((byte)value);
    }

    private static void PutU32(Stream output, long value)
    {
        PutU16(output, (int)(value >> 16) & 0xFFFF);
        PutU16(output, (int)value & 0xFFFF);
    }

    private static void Pad(Stream output)
    {
        while (output.Length % 4 != 0)
        {
            output.WriteByte(0);
        }
    }

    private static long Checksum(byte[] bytes)
    {
        long sum = 0;
        for (int i = 0; i < bytes.Length; i += 4)
        {
            long word = 0;
            for (int j = 0; j < 4; j++)
            {
                word = word << 8 | (i + j < bytes.Length ? bytes[i + j] : 0u);
            }
            sum += word;
        }
        return sum & 0xFFFFFFFFL;
    }

    /// <summary>Six capital letters that name the subset (9.6.4), from the glyphs it keeps.</summary>
    private static string Tag(List<int> kept)
    {
        var bytes = new byte[kept.Count * 2];
        for (int i = 0; i < kept.Count; i++)
        {
            bytes[2 * i] = (byte)(kept[i] >> 8);
            bytes[2 * i + 1] = (byte)kept[i];
        }
        byte[] digest = SHA256.HashData(bytes);
        var tag = new StringBuilder();
        for (int i = 0; i < 6; i++)
        {
            tag.Append((char)('A' + digest[i] % 26));
        }
        return tag.ToString();
    }

    private static byte[] ToUnicode(Dictionary<int, string> used)
    {
        var entries = used.OrderBy(e => e.Key).ToList();
        var output = new StringBuilder("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n"
            + "/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n"
            + "/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n"
            + "1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n");
        for (int i = 0; i < entries.Count; i += 100) // at most 100 entries a block (9.10.3)
        {
            var block = entries.GetRange(i, Math.Min(100, entries.Count - i));
            output.Append(block.Count).Append(" beginbfchar\n");
            foreach (var (glyph, noted) in block)
            {
                string text = IsPart(noted) ? noted[1..] : noted;
                if (text.Length == 0) // a part of a letter that another glyph stands for
                {
                    text = "\u200B";
                }
                output.Append($"<{glyph:X4}> <")
                    .Append(Convert.ToHexString(Encoding.BigEndianUnicode.GetBytes(text)))
                    .Append(">\n");
            }
            output.Append("endbfchar\n");
        }
        output.Append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n");
        return Encoding.ASCII.GetBytes(output.ToString());
    }

    /// <summary>The W array (9.7.4.3): runs of consecutive glyphs and their widths.</summary>
    private PdfArray Widths(Dictionary<int, string> used)
    {
        var output = new PdfArray();
        var run = new List<int>();
        int previous = -2;
        foreach (int glyph in used.Keys.OrderBy(g => g))
        {
            if (glyph != previous + 1 && run.Count > 0)
            {
                output.Add(run[0]).Add(RunWidths(run));
                run.Clear();
            }
            run.Add(glyph);
            previous = glyph;
        }
        if (run.Count > 0)
        {
            output.Add(run[0]).Add(RunWidths(run));
        }
        return output;
    }

    private PdfArray RunWidths(List<int> run)
    {
        var widths = new PdfArray();
        foreach (int glyph in run)
        {
            widths.Add(GlyphWidth(glyph));
        }
        return widths;
    }

    /// <summary>
    /// Adds the font's objects, embedding the glyphs in <paramref name="used"/>, with
    /// <paramref name="add"/>; returns the Type 0 font's reference. The order is fixed, so every
    /// language writes the same bytes: font program, descriptor, CIDFont, ToUnicode CMap, Type 0 font.
    /// </summary>
    internal PdfReference Write(Func<PdfObject, PdfReference> add, Dictionary<int, string> used)
    {
        List<int> kept = KeptGlyphs(used);
        byte[]? subset = CffSubset(kept);
        bool partial = subset is not null || _subset && _cff is null;
        var baseFont = new PdfName(partial ? Tag(kept) + "+" + Name : Name);
        byte[] program = subset ?? Program(new HashSet<int>(kept));
        PdfReference fontFile = add(_cff is not null // a bare CFF font, or a whole OpenType font (9.9, Table 126)
            ? new PdfStream(program, new PdfDictionary().Set("Subtype", new PdfName(partial ? "CIDFontType0C" : "OpenType")))
            : new PdfStream(program, new PdfDictionary().Set("Length1", program.Length)));
        int flags = 4 | (_fixedPitch ? 1 : 0) | (_italicAngle != 0 ? 64 : 0); // symbolic (9.8.2)
        var box = new PdfArray();
        foreach (int v in _bbox)
        {
            box.Add(Scale(v));
        }
        PdfObject angle = (_italicAngle & 0xFFFF) == 0 ? new PdfInteger(_italicAngle >> 16)
            : new PdfReal(_italicAngle / 65536.0);
        PdfReference descriptor = add(new PdfDictionary()
            .Set("Type", new PdfName("FontDescriptor"))
            .Set("FontName", baseFont)
            .Set("Flags", flags)
            .Set("FontBBox", box)
            .Set("ItalicAngle", angle)
            .Set("Ascent", Ascent)
            .Set("Descent", Descent)
            .Set("CapHeight", CapHeight)
            .Set("StemV", 80)
            .Set(_cff is not null ? "FontFile3" : "FontFile2", fontFile));
        // CFF outlines make a CIDFontType0, whose CIDs are the glyph numbers of the font's CFF.
        var cidDictionary = new PdfDictionary()
            .Set("Type", new PdfName("Font"))
            .Set("Subtype", new PdfName(_cff is not null ? "CIDFontType0" : "CIDFontType2"))
            .Set("BaseFont", baseFont)
            .Set("CIDSystemInfo", new PdfDictionary()
                .Set("Registry", new PdfString(Encoding.ASCII.GetBytes("Adobe")))
                .Set("Ordering", new PdfString(Encoding.ASCII.GetBytes("Identity")))
                .Set("Supplement", 0))
            .Set("FontDescriptor", descriptor)
            .Set("W", Widths(used));
        if (_cff is null)
        {
            cidDictionary.Set("CIDToGIDMap", new PdfName("Identity"));
        }
        PdfReference cidFont = add(cidDictionary);
        PdfReference toUnicode = add(new PdfStream(ToUnicode(used)));
        return add(new PdfDictionary()
            .Set("Type", new PdfName("Font"))
            .Set("Subtype", new PdfName("Type0"))
            .Set("BaseFont", baseFont)
            .Set("Encoding", new PdfName("Identity-H"))
            .Set("DescendantFonts", PdfArray.Of(cidFont))
            .Set("ToUnicode", toUnicode));
    }
}
