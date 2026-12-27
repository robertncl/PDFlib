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
    private static readonly string NoTable = new('\0', 256);
    private static readonly Dictionary<int, string> NoDifferences = new();

    private readonly PdfReader _reader;
    private readonly TextExtractor.Extractor _page;
    private readonly bool _composite;
    private readonly CMap? _toUnicode;
    private readonly bool _utf16; // whether the codes are UTF-16, by a name where the ToUnicode stream should be
    private readonly double _scale = 0.001; // glyph space to text space; Type 3 fonts give a FontMatrix
    // simple fonts
    private int _standard = -1;
    private string _table = NoTable; // the text of the 256 codes of the encoding the font starts from; 0 is none
    private string _fallback = EncodingData.WinAnsi; // the text of codes that the encoding has none for
    private Dictionary<int, string> _differences = NoDifferences; // the names of the glyphs that are others
    private bool _dingbats;
    private long _first;
    private PdfArray _widths = new();
    private double _missingWidth;
    // composite fonts
    private CMap? _encoding;
    private string? _predefined; // the codes' encoding, for a predefined CJK CMap
    private bool _hasCids = true; // not known for a predefined CMap
    private double _defaultWidth = 1000;
    private CidWidths? _cidWidths;

    /// <summary>The width of a space, or what stands for it: a quarter of the font's size.</summary>
    internal readonly double Space;

    internal PageFont(PdfReader reader, PdfDictionary font, TextExtractor.Extractor page)
    {
        _reader = reader;
        _page = page;
        _composite = new PdfName("Type0").Equals(font.Get("Subtype"));
        PdfObject codes = reader.Resolve(font.Get("ToUnicode"));
        _toUnicode = codes is PdfStream stream ? page.GetCMap(stream) : null;
        _utf16 = codes is PdfName name && name.Value.StartsWith("Identity", StringComparison.Ordinal);
        if (new PdfName("Type3").Equals(font.Get("Subtype"))
            && reader.Resolve(font.Get("FontMatrix")) is PdfArray { Count: 6 } matrix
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
        double width = _composite ? 0 : Width(1, 32);
        Space = width > 0 ? width : 0.25 * (_scale > 0 ? 1000 * _scale : 1);
    }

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

        // The base encoding: the font's own for Symbol and ZapfDingbats, else StandardEncoding.
        _dingbats = std == "ZapfDingbats";
        _table = std switch
        {
            "Symbol" => EncodingData.Symbol,
            "ZapfDingbats" => EncodingData.ZapfDingbats,
            _ => EncodingData.Standard,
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
        if (start is PdfName encodingName)
        {
            _table = encodingName.Value switch
            {
                "StandardEncoding" => EncodingData.Standard,
                "WinAnsiEncoding" => EncodingData.WinAnsi,
                "MacRomanEncoding" => EncodingData.MacRoman,
                _ => _table,
            };
        }
        if (_reader.Resolve(font.Get("FirstChar")) is PdfInteger first && _reader.Resolve(font.Get("Widths")) is PdfArray widths)
        {
            _first = first.Value;
            _widths = widths;
        }
        if (_reader.Resolve(font.Get("FontDescriptor")) is PdfDictionary descriptor
            && TextExtractor.Number(_reader.Resolve(descriptor.Get("MissingWidth"))) is double missing)
        {
            _missingWidth = missing;
        }
    }

    // composite fonts (9.7)

    private void InitComposite(PdfDictionary font)
    {
        PdfObject enc = _reader.Resolve(font.Get("Encoding"));
        if (enc is PdfStream stream)
        {
            _encoding = _page.GetCMap(stream);
        }
        else if (enc is PdfName name)
        {
            _hasCids = name.Value is "Identity-H" or "Identity-V";
            // Other predefined CMaps (9.7.5.2, Table 118): the codes are text in a known encoding.
            _predefined = _hasCids ? null : Cjk.Kind(name.Value);
        }
        if (_reader.Resolve(font.Get("DescendantFonts")) is PdfArray { Count: > 0 } descendants
            && _reader.Resolve(descendants[0]) is PdfDictionary descendant)
        {
            if (TextExtractor.Number(_reader.Resolve(descendant.Get("DW"))) is double width)
            {
                _defaultWidth = width;
            }
            if (_reader.Resolve(descendant.Get("W")) is PdfArray widths)
            {
                _cidWidths = _page.GetCidWidths(widths);
            }
        }
    }

    // common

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
            int size = !_font._composite ? 1
                : _font._predefined is not null ? Cjk.CodeLength(_font._predefined, _data, _pos)
                : _font._encoding?.Spaces.Size(_data, _pos) ?? 2;
            Size = Math.Max(1, Math.Min(size, _data.Length - _pos));
            _code = 0;
            for (int i = 0; i < Size; i++)
            {
                _code = _code << 8 | _data[_pos + i];
            }
            return true;
        }

        /// <summary>Its text, in the order it is read.</summary>
        internal readonly string Text => _font.Text(Size, _code);

        /// <summary>Its width in text space, before the font size.</summary>
        internal readonly double Width => _font.Width(Size, _code);

        /// <summary>Whether word spacing applies to it (9.3.3).</summary>
        internal readonly bool IsSpace => Size == 1 && _code == 32;
    }

    internal Glyphs GlyphsOf(byte[] data) => new(this, data);

    private string Text(int size, long code)
    {
        if (_toUnicode?.TextOf(size, code) is { } text)
        {
            return text;
        }
        if (!_composite)
        {
            return Encoded((int)code);
        }
        if (_predefined is not null)
        {
            var bytes = new byte[size];
            for (int i = 0; i < size; i++)
            {
                bytes[i] = (byte)(code >> (8 * (size - 1 - i)));
            }
            return Cjk.Decode(_predefined, bytes);
        }
        if (_utf16 && size == 2 && code != 0)
        {
            return code is >= 0xD800 and <= 0xDFFF ? "\uFFFD" : ((char)code).ToString();
        }
        return "";
    }

    /// <summary>
    /// The text of a code of a simple font by its encoding. Where that says nothing the code is taken
    /// for text, as other readers do: glyphs made for one document often have just numbers for names.
    /// </summary>
    private string Encoded(int code)
    {
        if (_differences.TryGetValue(code, out string? name))
        {
            if (name == ".notdef")
            {
                return "";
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
        long? cid = _hasCids ? code : null;
        if (_encoding is not null)
        {
            cid = _encoding.CidOf(CMap.Key(size, code)) ?? 0;
        }
        double? width = cid is long known ? _cidWidths?.Get(known) : null;
        return (width ?? _defaultWidth) * _scale;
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
    /// A <c>W</c> array (9.7.4.3): <c>c [w1 w2 ...]</c> or <c>c_first c_last w</c>. Lists count before
    /// ranges, and earlier entries before later ones.
    /// </summary>
    internal sealed class CidWidths
    {
        private const long Far = 1L << 40; // beyond any CID

        private readonly PdfReader _reader;
        private readonly List<(long First, PdfArray Widths)> _lists = new();
        private readonly List<double> _widths = new(); // of the ranges
        private readonly CMap.Ranges _inLists;
        private readonly CMap.Ranges _inRanges;

        internal CidWidths(PdfReader reader, PdfArray array)
        {
            _reader = reader;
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
                    if (list.Count > 0 && first is > -Far and < Far)
                    {
                        _lists.Add((first, list));
                    }
                    i += 2;
                }
                else if (i + 2 < array.Count && following is PdfInteger last)
                {
                    if (TextExtractor.Number(reader.Resolve(array[i + 2])) is double width && first <= last.Value)
                    {
                        _widths.Add(width);
                        ranges.Add((first, Math.Min(last.Value, long.MaxValue - 1)));
                    }
                    i += 3;
                }
                else
                {
                    break;
                }
            }
            _inLists = new CMap.Ranges(_lists.Select(list => (list.First, list.First + list.Widths.Count - 1)).ToList());
            _inRanges = new CMap.Ranges(ranges);
        }

        /// <summary>The width of a CID, or null if the array does not give it.</summary>
        internal double? Get(long cid)
        {
            int i = _inLists.Find(cid);
            if (i >= 0 && Number(_reader, _lists[i].Widths[(int)(cid - _lists[i].First)]) is double width)
            {
                return width;
            }
            i = _inRanges.Find(cid);
            return i >= 0 ? _widths[i] : null;
        }
    }
}
