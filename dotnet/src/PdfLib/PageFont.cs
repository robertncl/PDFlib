using System.Text;

namespace PdfLib;

/// <summary>
/// What reading text needs from a font of a page (ISO 32000-1:2008): the codes in a string, their
/// text and their widths. Simple fonts and their encodings (9.6), and composite fonts (9.7).
/// </summary>
/// <remarks>
/// Fonts may share large arrays, and a file can hold very many fonts, so a font looks up only what
/// the text shown with it needs.
/// </remarks>
internal sealed class PageFont
{
    private static readonly Dictionary<string, string> StandardAliases = new()
    {
        ["Arial"] = "Helvetica", ["Arial,Bold"] = "Helvetica-Bold", ["Arial,Italic"] = "Helvetica-Oblique",
        ["Arial,BoldItalic"] = "Helvetica-BoldOblique", ["TimesNewRoman"] = "Times-Roman",
        ["TimesNewRoman,Bold"] = "Times-Bold", ["TimesNewRoman,Italic"] = "Times-Italic",
        ["TimesNewRoman,BoldItalic"] = "Times-BoldItalic", ["CourierNew"] = "Courier",
        ["CourierNew,Bold"] = "Courier-Bold", ["CourierNew,Italic"] = "Courier-Oblique",
        ["CourierNew,BoldItalic"] = "Courier-BoldOblique",
    };
    private const int Nonsymbolic = 1 << 5; // the flag of a font descriptor for fonts with the usual Latin letters
    // How far a glyph reaches below and above its baseline, and Chinese characters in the middle of vertical lines; and
    // a glyph of a Type 3 font when nothing says what it paints.
    internal const double Bottom = -0.2;
    internal const double Top = 0.8;
    private const double Lowest = -0.5;
    private const double Highest = 1.5;
    // How far a glyph reaches to the left and right that is 0 wide: it may be a mark on the one before it, or its width
    // may just be wrong.
    private const double Before = -0.5;
    private const double After = 1;
    private const double Foot = -120;
    private const double Head = 880;
    private static readonly string NoTable = new('\0', 256);
    private static readonly Dictionary<int, string> NoDifferences = new();

    private readonly PdfReader _reader;
    private readonly TextExtractor.Extractor _page;
    private readonly bool _composite;
    private readonly CMap? _toUnicode;
    private readonly bool _utf16; // whether the codes are UTF-16, by a name where the ToUnicode stream should be
    private readonly double _scale = 0.001; // glyph space to text space; Type 3 fonts give a FontMatrix
    private PdfDictionary _described; // the dictionary that has the font descriptor
    private FontProgram? _program; // what the font's own program says, read when a text needs it
    private bool _programWanted = true;
    // simple fonts
    private int _standard = -1;
    private string _table = NoTable; // the text of the 256 codes of the encoding the font starts from; 0 is none
    private string _fallback = EncodingData.WinAnsi; // the text of codes that the encoding has none for
    private Dictionary<int, string> _differences = NoDifferences; // the names of the glyphs that are others
    private bool _dingbats;
    private long _first;
    private PdfArray _widths = new();
    private double _missingWidth;
    private readonly Drawn? _drawn; // how the glyphs of a Type 3 font are drawn, if the page needs their boxes
    // composite fonts
    private CMap? _encoding = CMap.Identity; // null if it is not known
    private Cjk.Collection? _collection; // of the CIDs, if it is one whose text is known
    private double _defaultWidth = 1000;
    private CidMetrics? _cidWidths;
    // In vertical lines: how far the glyphs go up, and how high above their origin the text position is.
    private double _defaultAdvance = -1000;
    private double _defaultHeight = 880;
    private CidMetrics? _cidHeights;
    private bool _showsGlyphs; // whether the CIDs are numbers of glyphs, or are made into them by a map
    private byte[]? _glyphNumbers; // that map

    /// <summary>How large the type is for a font size of 1: that large, but for some Type 3 fonts.</summary>
    internal readonly double Em;

    /// <summary>The width of a space, or what stands for it: a quarter of an em.</summary>
    internal readonly double Space;

    /// <summary>Whether text goes from top to bottom (9.7.4.3).</summary>
    internal bool IsVertical { get; private set; }

    /// <summary>Whether it is known which bytes of a string are a code, so that one glyph can be told from the next.</summary>
    internal bool Splits { get; private set; } = true;

    internal PageFont(PdfReader reader, PdfDictionary font, TextExtractor.Extractor page)
    {
        _reader = reader;
        _page = page;
        _composite = new PdfName("Type0").Equals(font.Get("Subtype"));
        _described = font;
        PdfObject codes = reader.Resolve(font.Get("ToUnicode"));
        _toUnicode = codes is PdfStream stream ? page.GetCMap(stream) : null;
        _utf16 = codes is PdfName name && name.Value.StartsWith("Identity", StringComparison.Ordinal);
        bool type3 = new PdfName("Type3").Equals(font.Get("Subtype"));
        if (type3 && reader.Resolve(font.Get("FontMatrix")) is PdfArray { Count: 6 } matrix
            && TextExtractor.Number(reader.Resolve(matrix[0])) is double value && double.IsFinite(value))
        {
            _scale = value;
        }
        if (_composite)
        {
            InitComposite(font);
        }
        else
        {
            InitSimple(font);
        }
        Em = type3 && !_composite ? Type3Em() : 1;
        if (type3 && !_composite && page.Boxes)
        {
            _drawn = Type3Glyphs(font);
        }
        double width = !_composite && HasSpace() ? Width(1, 32) : 0;
        Space = width > 0 ? width : 0.25 * Em;
    }

    /// <summary>Whether code 32 is a space, and not another glyph.</summary>
    private bool HasSpace() => (_toUnicode?.TextOf(1, 32) ?? Encoded(32)) is " " or "\u00a0";

    // simple fonts (9.6)

    private void InitSimple(PdfDictionary font)
    {
        string name = _reader.Resolve(font.Get("BaseFont")) is PdfName baseFont ? baseFont.Value : "";
        if (name.Length > 7 && name[6] == '+') // a subset prefix, such as ABCDEF+
        {
            name = name[7..];
        }
        string std = StandardAliases.GetValueOrDefault(name, name);
        _standard = Array.IndexOf(Standard14Data.Names, std);

        long flags = 0;
        if (_reader.Resolve(font.Get("FontDescriptor")) is PdfDictionary descriptor)
        {
            if (TextExtractor.Number(_reader.Resolve(descriptor.Get("MissingWidth"))) is double missing)
            {
                _missingWidth = missing;
            }
            flags = _reader.Resolve(descriptor.Get("Flags")) is PdfInteger bits ? bits.Value : 0;
        }

        // The base encoding: the font's own for Symbol and ZapfDingbats, else StandardEncoding. The glyphs of a
        // TrueType font are chosen by its program, which is mostly made for WinAnsiEncoding, unless the font is
        // said to be nonsymbolic (9.6.6.4).
        bool isTrueType = new PdfName("TrueType").Equals(font.Get("Subtype")) && (flags & Nonsymbolic) == 0;
        _dingbats = std == "ZapfDingbats";
        _table = std switch
        {
            "Symbol" => EncodingData.Symbol,
            "ZapfDingbats" => EncodingData.ZapfDingbats,
            _ => isTrueType ? EncodingData.WinAnsi : EncodingData.Standard,
        };
        if (std is "Symbol" or "ZapfDingbats")
        {
            _fallback = NoTable;
        }
        PdfObject start = _reader.Resolve(font.Get("Encoding"));
        if (start is PdfDictionary dict)
        {
            start = _reader.Resolve(dict.Get("BaseEncoding"));
            if (_reader.Resolve(dict.Get("Differences")) is PdfArray array)
            {
                _differences = _page.Differences(array);
            }
        }
        string? named = (start as PdfName)?.Value switch
        {
            "StandardEncoding" => EncodingData.Standard,
            "WinAnsiEncoding" => EncodingData.WinAnsi,
            "MacRomanEncoding" => EncodingData.MacRoman,
            _ => null,
        };
        _table = named ?? _table;
        _programWanted = named is null;
        if (_reader.Resolve(font.Get("FirstChar")) is PdfInteger first && _reader.Resolve(font.Get("Widths")) is PdfArray widths)
        {
            _first = first.Value;
            _widths = widths;
        }
    }

    /// <summary>
    /// How large an em of a Type 3 font is in text space. Its matrix may make its glyphs of any size, and nothing
    /// says how large they are meant to be, but letters are about half an em wide.
    /// </summary>
    private double Type3Em()
    {
        int size = Math.Min(_widths.Count, 256);
        _page.Count(size / 8);
        double[] widths = _widths.Take(size).Select(width => Math.Abs((Number(_reader, width) ?? 0.0) * _scale))
            .Where(width => width is > 0 and < 1e6).Order().ToArray();
        double median = widths.Length > 0 ? widths[widths.Length / 2] : 0.5;
        return median is >= 0.2 and <= 1.5 ? 1 : 2 * median;
    }

    /// <summary>
    /// How a Type 3 font draws its glyphs: their descriptions, a box around all of them if the font gives a likely
    /// one, and its matrix.
    /// </summary>
    private sealed record Drawn(PdfDictionary? Glyphs, double[]? Common, double[] Matrix);

    private Drawn Type3Glyphs(PdfDictionary font)
    {
        var glyphs = _reader.Resolve(font.Get("CharProcs")) as PdfDictionary;
        double[] matrix = Numbers(_reader.Resolve(font.Get("FontMatrix")), 6)
            ?? new[] { _scale, 0, 0, Math.Abs(_scale), 0, 0 };
        double[]? common = Numbers(_reader.Resolve(font.Get("FontBBox")), 4);
        if (common is not null)
        {
            double[] box = Redactor.Box(matrix, common[0], common[1], common[2], common[3]);
            if (!(box[0] < box[2] && box[1] < box[3] && Math.Max(box[2] - box[0], box[3] - box[1]) >= 0.1 * Em))
            {
                common = null; // some have a box like a point
            }
        }
        return new Drawn(glyphs, common, matrix);
    }

    /// <summary>
    /// The box of a glyph of a Type 3 font: from <paramref name="left"/> to <paramref name="right"/> at least, with
    /// what its description says that it paints (9.6.5), or if that says nothing, what the font says that its glyphs
    /// paint.
    /// </summary>
    private (double, double, double, double) Type3Box(Drawn drawn, int code, double left, double right)
    {
        double[]? painted = drawn.Glyphs is not null && _differences.TryGetValue(code, out string? name)
            ? _page.Painted(drawn.Glyphs.Get(name)) : null;
        painted ??= drawn.Common;
        (double bottom, double top) = painted is not null ? (Bottom, Top) : (Lowest, Highest);
        if (drawn.Matrix[3] < 0) // upside down, for a text matrix that turns it over again
        {
            (bottom, top) = (-top, -bottom);
        }
        bottom *= Em;
        top *= Em;
        if (painted is null)
        {
            return (left, bottom, right, top);
        }
        double[] box = Redactor.Box(drawn.Matrix, painted[0], painted[1], painted[2], painted[3]);
        return (Math.Min(left, box[0]), Math.Min(bottom, box[1]), Math.Max(right, box[2]), Math.Max(top, box[3]));
    }

    // composite fonts (9.7)

    private void InitComposite(PdfDictionary font)
    {
        PdfObject enc = _reader.Resolve(font.Get("Encoding"));
        if (enc is PdfStream stream)
        {
            CMap? cmap = _page.GetCMap(stream);
            _encoding = cmap ?? CMap.Identity;
            Splits = cmap is not null;
        }
        else if (enc is PdfName name)
        {
            _encoding = CMap.Predefined(name.Value);
            Splits = _encoding is not null;
            IsVertical = _encoding is null && name.Value.EndsWith("-V", StringComparison.Ordinal);
        }
        IsVertical |= _encoding is { IsVertical: true };
        _collection = _encoding?.Collection;
        if (_reader.Resolve(font.Get("DescendantFonts")) is PdfArray { Count: > 0 } descendants
            && _reader.Resolve(descendants[0]) is PdfDictionary descendant)
        {
            _described = descendant;
            _showsGlyphs = new PdfName("CIDFontType2").Equals(descendant.Get("Subtype"));
            if (TextExtractor.Number(_reader.Resolve(descendant.Get("DW"))) is double width)
            {
                _defaultWidth = width;
            }
            if (_reader.Resolve(descendant.Get("W")) is PdfArray widths)
            {
                _cidWidths = _page.GetCidMetrics(widths, 1);
            }
            if (IsVertical)
            {
                if (_reader.Resolve(descendant.Get("DW2")) is PdfArray { Count: >= 2 } both)
                {
                    double? height = TextExtractor.Number(_reader.Resolve(both[0]));
                    double? advance = TextExtractor.Number(_reader.Resolve(both[1]));
                    if (height is not null && advance is not null)
                    {
                        _defaultAdvance = advance.Value;
                        _defaultHeight = height.Value;
                    }
                }
                if (_reader.Resolve(descendant.Get("W2")) is PdfArray heights)
                {
                    _cidHeights = _page.GetCidMetrics(heights, 3);
                }
            }
            if (_collection is null && _reader.Resolve(descendant.Get("CIDSystemInfo")) is PdfDictionary system
                && _reader.Resolve(system.Get("Ordering")) is PdfString ordering)
            {
                _collection = Cjk.GetCollection(Encoding.Latin1.GetString(ordering.Value.Span));
            }
        }
    }

    /// <summary>The text of a character by the font's own program (9.7.4.2).</summary>
    private string FromProgram(long cid)
    {
        if (Embedded() is not { } program)
        {
            return "";
        }
        if (_glyphNumbers is { } map)
        {
            cid = 2 * cid + 2 <= map.Length ? map[2 * cid] << 8 | map[2 * cid + 1] : 0;
        }
        return program.Text(cid, _showsGlyphs);
    }

    // common

    /// <summary>What the program of the font says; null if it is not embedded, or cannot be read.</summary>
    private FontProgram? Embedded()
    {
        if (_programWanted)
        {
            _programWanted = false;
            try
            {
                _program = ReadProgram();
            }
            catch (PdfException)
            {
                // the text is read without it
            }
        }
        return _program;
    }

    private FontProgram? ReadProgram()
    {
        if (_reader.Resolve(_described.Get("FontDescriptor")) is PdfDictionary descriptor)
        {
            foreach (string key in new[] { "FontFile", "FontFile2", "FontFile3" })
            {
                if (_reader.Resolve(descriptor.Get(key)) is PdfStream stream)
                {
                    if (_composite && _showsGlyphs && _reader.Resolve(_described.Get("CIDToGIDMap")) is PdfStream map)
                    {
                        _glyphNumbers = _page.GlyphNumbers(map);
                        if (_glyphNumbers is null)
                        {
                            return null; // which glyphs are shown is not known
                        }
                    }
                    return _page.GetProgram(stream);
                }
            }
        }
        return null;
    }

    /// <summary>The glyphs of a string, one at a time.</summary>
    internal struct Glyphs
    {
        private readonly PageFont _font;
        private readonly byte[] _data;
        private int _pos;
        private long _code;

        internal Glyphs(PageFont font, byte[] data)
        {
            _font = font;
            _data = data;
            _pos = 0;
            _code = 0;
            Size = 0;
        }

        /// <summary>How many bytes the code of the glyph has.</summary>
        internal int Size { get; private set; }

        internal bool Next()
        {
            _pos += Size;
            if (_pos >= _data.Length)
            {
                return false;
            }
            Size = !_font._composite ? 1 : Math.Min(_font._encoding?.Spaces.Size(_data, _pos) ?? 2, _data.Length - _pos);
            _code = 0;
            for (int i = 0; i < Size; i++)
            {
                _code = _code << 8 | _data[_pos + i];
            }
            return true;
        }

        /// <summary>Its text, in the order it is read; null if nothing says what it is.</summary>
        internal readonly string? Text => _font.Text(Size, _code);

        /// <summary>How far it goes along the line in text space, before the font size: up, in vertical writing.</summary>
        internal readonly double Advance => _font.Advance(Size, _code);

        /// <summary>
        /// Where the glyph is around the text position, before the font size; and how much further on what follows
        /// it may be than its advance says: 0 if that is known.
        /// </summary>
        internal readonly (double Left, double Bottom, double Right, double Top, double Further) Box => _font.Box(Size, _code);

        /// <summary>Whether word spacing applies to it (9.3.3).</summary>
        internal readonly bool IsSpace => Size == 1 && _code == 32;
    }

    internal Glyphs GlyphsOf(byte[] data) => new(this, data);

    private string? Text(int size, long code) => _toUnicode?.TextOf(size, code) // which may be empty
        ?? (TextByEncoding(size, code) is { Length: > 0 } text ? text : null);

    private string TextByEncoding(int size, long code)
    {
        if (!_composite)
        {
            string own = _differences.ContainsKey((int)code) ? "" : Embedded()?.Encoded((int)code, _dingbats) ?? "";
            return own.Length > 0 ? own : Encoded((int)code);
        }
        if (_encoding?.EncodedText(size, code) is { } known)
        {
            return known;
        }
        if (_utf16 && size == 2 && code != 0)
        {
            return code is >= 0xD800 and <= 0xDFFF ? "\uFFFD" : ((char)code).ToString();
        }
        if (_encoding is null)
        {
            return "";
        }
        long cid = _encoding.CidOf(CMap.Key(size, code)) ?? 0;
        string shown = FromProgram(cid);
        return shown.Length > 0 ? shown : _collection?.Text(cid) ?? "";
    }

    /// <summary>
    /// The text of a code of a simple font by the encoding that the PDF gives. Where that says nothing
    /// the code is taken for text, as other readers do: glyphs made for one document often have just
    /// numbers for names.
    /// </summary>
    private string Encoded(int code)
    {
        if (_differences.TryGetValue(code, out string? name))
        {
            if (name == ".notdef")
            {
                return code == 32 ? " " : ""; // a font needs no glyph for a space
            }
            if (GlyphNames.Text(name, _dingbats) is { } text)
            {
                return text;
            }
        }
        char ch = name is null && _table[code] != 0 ? _table[code] : _fallback[code];
        return ch == 0 ? "" : ch.ToString();
    }

    private double Width(int size, long code)
    {
        if (!_composite)
        {
            return SimpleWidth((int)code) * _scale;
        }
        return (Metrics(_cidWidths, size, code)?[0] ?? _defaultWidth) * _scale;
    }

    private double[]? Metrics(CidMetrics? metrics, int size, long code) =>
        _encoding is not null ? metrics?.Get(_encoding.CidOf(CMap.Key(size, code)) ?? 0) : null;

    private double Advance(int size, long code) =>
        IsVertical ? (Metrics(_cidHeights, size, code)?[0] ?? _defaultAdvance) * _scale : Width(size, code);

    private (double, double, double, double, double) Box(int size, long code)
    {
        double width = Width(size, code);
        if (!IsVertical)
        {
            if (!_composite)
            {
                return SimpleBox((int)code, width);
            }
            return width != 0 ? (Math.Min(width, 0.0), Bottom, Math.Abs(width), Top, 0) : (Before, Bottom, After, Top, 0);
        }
        // The glyph's origin is not at the text position but to the left of it and below: the glyph hangs from it.
        double[]? found = Metrics(_cidHeights, size, code);
        double advance = found?[0] ?? _defaultAdvance;
        double height = found?[2] ?? _defaultHeight;
        double left = found is not null ? -found[1] * _scale : -width / 2;
        double right = left + width;
        if (width <= 0)
        {
            (left, right) = (-0.5, 0.5);
        }
        if (advance < 0)
        {
            return (left, advance * _scale, right, 0, 0);
        }
        // Glyphs that lie on each other, or go up.
        return (left, Math.Min(Foot - height, 0.0) * _scale, right, Math.Max(Head - height, advance) * _scale, 0);
    }

    /// <summary>The box of a glyph of a simple font: across its advance, or an em wide if nothing says how wide it is.</summary>
    private (double, double, double, double, double) SimpleBox(int code, double width)
    {
        bool known = IsMeasured(code);
        double end = known ? width : _scale >= 0 ? Em : -Em;
        (double left, double right) = end != 0 ? (Math.Min(end, 0.0), Math.Abs(end)) : (Before * Em, After * Em);
        (double bottom, double top) = (Bottom, Top);
        if (_drawn is not null)
        {
            (left, bottom, right, top) = Type3Box(_drawn, code, left, right);
        }
        return (left, bottom, right, top, known ? 0 : _scale >= 0 ? right : left);
    }

    /// <summary>Whether something says how wide a glyph is: the font, or the metrics of the standard 14 fonts.</summary>
    private bool IsMeasured(int code)
    {
        if (_first <= code && _first > code - _widths.Count && Number(_reader, _widths[(int)(code - _first)]) is not null)
        {
            return true;
        }
        if (_standard < 0)
        {
            return _missingWidth != 0;
        }
        string ch = Encoded(code);
        if (Standard14Data.Symbolic[_standard]) // unless its encoding is changed: the metrics are for its own
        {
            return Standard14Data.Widths[_standard][code] > 0 && ch == (_table[code] == 0 ? "" : _table[code].ToString());
        }
        var runes = ch.EnumerateRunes();
        return runes.MoveNext() && runes.Current.Utf16SequenceLength == ch.Length
            && StandardFont.WinAnsiCode(runes.Current.Value) is not null;
    }

    private double SimpleWidth(int code)
    {
        if (_first <= code && _first > code - _widths.Count && Number(_reader, _widths[(int)(code - _first)]) is double width)
        {
            return width;
        }
        if (_standard < 0)
        {
            return _missingWidth;
        }
        // The metrics of the standard 14 fonts are by WinAnsi code, or by the font's own.
        int[] metrics = Standard14Data.Widths[_standard];
        if (Standard14Data.Symbolic[_standard])
        {
            return metrics[code];
        }
        string ch = Encoded(code);
        var runes = ch.EnumerateRunes();
        return runes.MoveNext() && runes.Current.Utf16SequenceLength == ch.Length && StandardFont.WinAnsiCode(runes.Current.Value) is int win
            ? metrics[win] : 0;
    }

    /// <summary>The numbers of an array that has as many, and nothing else; else null.</summary>
    private double[]? Numbers(PdfObject obj, int count)
    {
        if (obj is not PdfArray array || array.Count != count)
        {
            return null;
        }
        var values = new double[count];
        for (int i = 0; i < count; i++)
        {
            if (Number(_reader, array[i]) is not double value)
            {
                return null;
            }
            values[i] = value;
        }
        return values;
    }

    /// <summary>A number in an array; null if it is something else, or cannot be read.</summary>
    private static double? Number(PdfReader reader, PdfObject obj)
    {
        try
        {
            return TextExtractor.Number(reader.Resolve(obj));
        }
        catch (PdfException)
        {
            return null;
        }
    }

    /// <summary>The glyph names that a <c>Differences</c> array gives to codes (9.6.6.1).</summary>
    internal static Dictionary<int, string> ReadDifferences(PdfReader reader, PdfArray array)
    {
        var names = new Dictionary<int, string>();
        long code = 0;
        foreach (PdfObject raw in array)
        {
            PdfObject item = reader.Resolve(raw);
            if (item is PdfInteger integer)
            {
                code = integer.Value;
            }
            else if (item is PdfName glyph)
            {
                if (code is >= 0 and <= 255)
                {
                    names[(int)code] = glyph.Value;
                }
                code++;
            }
        }
        return names;
    }

    /// <summary>
    /// A <c>W</c> array (9.7.4.3): <c>c [w1 w2 ...]</c> or <c>c_first c_last w</c>, or a <c>W2</c> array,
    /// which has three numbers in place of each width. Lists count before ranges, and earlier entries
    /// before later ones.
    /// </summary>
    internal sealed class CidMetrics
    {
        private const long Far = 1L << 40; // beyond any CID

        private readonly PdfReader _reader;
        private readonly int _count;
        private readonly List<(long First, PdfArray Numbers)> _lists = new();
        private readonly List<double[]> _numbers = new(); // of the ranges
        private readonly CMap.Ranges _inLists;
        private readonly CMap.Ranges _inRanges;

        internal CidMetrics(PdfReader reader, PdfArray array, int count)
        {
            _reader = reader;
            _count = count;
            var ranges = new List<(long, long)>();
            int i = 0;
            while (i + 1 < array.Count)
            {
                if (reader.Resolve(array[i]) is not PdfInteger start)
                {
                    break;
                }
                long first = start.Value;
                PdfObject following = reader.Resolve(array[i + 1]);
                if (following is PdfArray list)
                {
                    if (list.Count >= count && first is > -Far and < Far)
                    {
                        _lists.Add((first, list));
                    }
                    i += 2;
                }
                else if (i + 1 + count < array.Count && following is PdfInteger last)
                {
                    var given = new double[count];
                    bool all = true;
                    for (int k = 0; k < count; k++)
                    {
                        double? value = TextExtractor.Number(reader.Resolve(array[i + 2 + k]));
                        all &= value is not null;
                        given[k] = value ?? 0;
                    }
                    if (all && first <= last.Value)
                    {
                        _numbers.Add(given);
                        ranges.Add((first, Math.Min(last.Value, long.MaxValue - 1)));
                    }
                    i += 2 + count;
                }
                else
                {
                    break;
                }
            }
            _inLists = new CMap.Ranges(_lists.Select(list => (list.First, list.First + list.Numbers.Count / count - 1)).ToList());
            _inRanges = new CMap.Ranges(ranges);
        }

        /// <summary>The numbers for a CID, or null if the array does not give them.</summary>
        internal double[]? Get(long cid)
        {
            int i = _inLists.Find(cid);
            if (i >= 0)
            {
                int start = (int)(cid - _lists[i].First) * _count;
                var given = new double[_count];
                bool all = true;
                for (int k = 0; k < _count && all; k++)
                {
                    double? value = Number(_reader, _lists[i].Numbers[start + k]);
                    all = value is not null;
                    given[k] = value ?? 0;
                }
                if (all)
                {
                    return given;
                }
            }
            i = _inRanges.Find(cid);
            return i >= 0 ? _numbers[i] : null;
        }
    }
}
