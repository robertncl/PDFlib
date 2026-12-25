using System.Text;

namespace PdfLib;

/// <summary>A run of text as placed on a page, in default user space (points).</summary>
/// <param name="Text">The characters from left to right, so right-to-left text starts with its end.</param>
/// <param name="X">Where the first glyph's baseline starts.</param>
/// <param name="Y">Where the first glyph's baseline starts.</param>
/// <param name="EndX">Where the last glyph's advance ends.</param>
/// <param name="EndY">Where the last glyph's advance ends.</param>
/// <param name="Size">The font size as it appears on the page.</param>
/// <param name="SpaceWidth">The width of a space in the chunk's font, on the page.</param>
public sealed record TextChunk(string Text, double X, double Y, double EndX, double EndY, double Size, double SpaceWidth);

/// <summary>One operation of a content stream: an operator and its operands.</summary>
/// <param name="Operator">The operator, such as <c>Tj</c>.</param>
/// <param name="Operands">The operands before it.</param>
public sealed record ContentOperation(string Operator, IReadOnlyList<PdfObject> Operands);

/// <summary>
/// Text extraction (ISO 32000-1:2008, section 9): text objects and operators (9.4), text state
/// (9.3), simple fonts and their encodings (9.6.6, Annex D), composite fonts and CMaps (9.7), and
/// ToUnicode CMaps (9.10).
/// </summary>
/// <remarks>
/// The extractor runs a page's content stream, works out where each piece of text lands on the
/// page, and then reads the pieces back in lines, top to bottom and left to right, adding a space
/// where a gap is wider than about half a space. Form XObjects are followed. Untrusted files: the
/// work for one page is capped at <see cref="MaxOperations"/> content operators and
/// <see cref="MaxContentBytes"/> bytes of content, counting those in forms each time a form is
/// drawn, so a file of forms that draw each other many times over cannot run for hours, and neither
/// can a small form of nothing but white space drawn again and again; past either cap,
/// <see cref="PdfSyntaxException"/> is thrown. Each stream (contents, form or CMap) is decoded once
/// per page, however often it is used.
/// </remarks>
public static class TextExtractor
{
    /// <summary>The most content operators run to extract one page's text.</summary>
    public const int MaxOperations = 2_000_000;
    internal static int OperationLimit = MaxOperations; // tests lower it
    /// <summary>
    /// The most bytes of content read to extract one page's text: the page's content streams, and
    /// each form's content every time the form is drawn.
    /// </summary>
    public const long MaxContentBytes = 256L * 1024 * 1024;
    internal static long ContentByteLimit = MaxContentBytes; // tests lower it
    internal const int MaxFormDepth = 16;
    internal const int MaxStateDepth = 256;
    internal static readonly double[] Identity = { 1, 0, 0, 1, 0, 0 };
    private static readonly PdfName Form = new("Form");
    private static readonly Dictionary<string, string> StandardAliases = new()
    {
        ["Arial"] = "Helvetica", ["Arial,Bold"] = "Helvetica-Bold", ["Arial,Italic"] = "Helvetica-Oblique",
        ["Arial,BoldItalic"] = "Helvetica-BoldOblique", ["TimesNewRoman"] = "Times-Roman",
        ["TimesNewRoman,Bold"] = "Times-Bold", ["TimesNewRoman,Italic"] = "Times-Italic",
        ["TimesNewRoman,BoldItalic"] = "Times-BoldItalic", ["CourierNew"] = "Courier",
        ["CourierNew,Bold"] = "Courier-Bold", ["CourierNew,Italic"] = "Courier-Oblique",
        ["CourierNew,BoldItalic"] = "Courier-BoldOblique",
    };

    // -- content streams ---------------------------------------------------

    /// <summary>
    /// The operations of a content stream (7.8.2). Inline images (<c>BI ... ID ... EI</c>) are one
    /// <c>BI</c> operation whose operand is the image dictionary; the image data is skipped.
    /// Parsing stops quietly at malformed data, as viewers do, keeping what came before.
    /// </summary>
    public static List<ContentOperation> ParseContent(byte[] data)
    {
        var ops = new List<ContentOperation>();
        foreach (Span span in ContentOperations(data))
        {
            ops.Add(span.Operation);
        }
        return ops;
    }

    /// <summary>
    /// An operation and where it is in its content stream: from its first operand (or its
    /// operator) to the end of its operator, or of the image data for <c>BI</c>.
    /// </summary>
    internal readonly record struct Span(ContentOperation Operation, int Start, int End);

    /// <summary>As <see cref="ParseContent"/>, with where each operation starts and ends.</summary>
    internal static List<Span> ContentOperations(byte[] data)
    {
        var ops = new List<Span>();
        int start = -1;
        var parser = new Parser(data);
        var operands = new List<PdfObject>();
        int n = data.Length;
        try
        {
            while (true)
            {
                parser.SkipWhitespace();
                int pos = parser.Position;
                if (pos >= n)
                {
                    return ops;
                }
                if (start < 0)
                {
                    start = pos;
                }
                int c = data[pos];
                if (c is '/' or '(' or '<' or '[')
                {
                    operands.Add(parser.ParseObject());
                    continue;
                }
                if (c is ')' or '>' or ']' or '{' or '}')
                {
                    parser.Position = pos + 1; // a stray delimiter
                    continue;
                }
                string token = parser.ReadToken();
                PdfObject? number = Parser.ParseNumber(token);
                if (ReferenceEquals(number, Parser.OutOfRange))
                {
                    operands.Add(new PdfReal(0));
                    continue;
                }
                if (number is not null)
                {
                    operands.Add(number);
                    continue;
                }
                switch (token)
                {
                    case "true":
                        operands.Add(PdfBoolean.True);
                        break;
                    case "false":
                        operands.Add(PdfBoolean.False);
                        break;
                    case "null":
                        operands.Add(PdfNull.Instance);
                        break;
                    case "BI":
                        PdfDictionary image = InlineImage(parser, data);
                        ops.Add(new Span(new ContentOperation("BI", new PdfObject[] { image }), start, parser.Position));
                        operands = new List<PdfObject>();
                        start = -1;
                        break;
                    default:
                        ops.Add(new Span(new ContentOperation(token, operands), start, parser.Position));
                        operands = new List<PdfObject>();
                        start = -1;
                        break;
                }
            }
        }
        catch (PdfException)
        {
            return ops;
        }
    }

    /// <summary>Reads an inline image's dictionary and skips its data, up to and including EI (8.9.7).</summary>
    private static PdfDictionary InlineImage(Parser parser, byte[] data)
    {
        var image = new PdfDictionary();
        while (true)
        {
            parser.SkipWhitespace();
            if (parser.Position >= data.Length)
            {
                throw new PdfSyntaxException("inline image without ID");
            }
            if (data[parser.Position] == '/')
            {
                var key = (PdfName)parser.ParseObject();
                image.Set(key.Value, parser.ParseObject());
                continue;
            }
            if (parser.ReadToken() != "ID")
            {
                throw new PdfSyntaxException("inline image without ID");
            }
            break;
        }
        int pos = parser.Position + 1; // one white-space byte follows ID
        byte[] ei = { (byte)'E', (byte)'I' };
        while (true)
        {
            int found = Parser.IndexOf(data, ei, pos);
            if (found < 0)
            {
                parser.Position = data.Length;
                return image;
            }
            int before = found > 0 ? data[found - 1] : ' ';
            int after = found + 2 < data.Length ? data[found + 2] : ' ';
            if (Parser.IsWhitespace(before) && Parser.IsWhitespace(after))
            {
                parser.Position = found + 2;
                return image;
            }
            pos = found + 1;
        }
    }

    // -- CMaps ---------------------------------------------------------------

    /// <summary>
    /// The parts of a CMap (9.7.5, 9.10.3) text extraction needs: how many bytes each code has,
    /// the text for codes (ToUnicode), and the CIDs for codes (an embedded encoding CMap).
    /// </summary>
    internal sealed class CMap
    {
        internal readonly List<(int Size, long Low, long High)> Codespace = new();
        internal readonly Dictionary<(int Size, long Code), string> Unicode = new();
        internal readonly Dictionary<(int Size, long Code), long> CidSingle = new();
        internal readonly List<(int Size, long Low, long High, long First)> CidRanges = new();

        internal static CMap Parse(byte[] data)
        {
            var cmap = new CMap();
            foreach (ContentOperation op in ParseContent(data))
            {
                IReadOnlyList<PdfObject> args = op.Operands;
                switch (op.Operator)
                {
                    case "endcodespacerange":
                        for (int i = 0; i + 1 < args.Count; i += 2)
                        {
                            if (args[i] is PdfString low && args[i + 1] is PdfString high
                                && low.Value.Length >= 1 && low.Value.Length == high.Value.Length && low.Value.Length <= 4)
                            {
                                cmap.Codespace.Add((low.Value.Length, ToInt(low.Value.Span), ToInt(high.Value.Span)));
                            }
                        }
                        break;
                    case "endbfchar":
                        for (int i = 0; i + 1 < args.Count; i += 2)
                        {
                            if (args[i] is PdfString src && src.Value.Length is >= 1 and <= 4 && Utf16(args[i + 1]) is { } text)
                            {
                                cmap.Unicode[(src.Value.Length, ToInt(src.Value.Span))] = text;
                            }
                        }
                        break;
                    case "endbfrange":
                        for (int i = 0; i + 2 < args.Count; i += 3)
                        {
                            cmap.BfRange(args[i], args[i + 1], args[i + 2]);
                        }
                        break;
                    case "endcidchar":
                        for (int i = 0; i + 1 < args.Count; i += 2)
                        {
                            if (args[i] is PdfString src && src.Value.Length is >= 1 and <= 4 && args[i + 1] is PdfInteger cid)
                            {
                                cmap.CidSingle[(src.Value.Length, ToInt(src.Value.Span))] = cid.Value;
                            }
                        }
                        break;
                    case "endcidrange":
                        for (int i = 0; i + 2 < args.Count; i += 3)
                        {
                            if (args[i] is PdfString low && args[i + 1] is PdfString high
                                && low.Value.Length >= 1 && low.Value.Length == high.Value.Length && low.Value.Length <= 4
                                && args[i + 2] is PdfInteger cid)
                            {
                                cmap.CidRanges.Add((low.Value.Length, ToInt(low.Value.Span), ToInt(high.Value.Span), cid.Value));
                            }
                        }
                        break;
                }
            }
            return cmap;
        }

        private void BfRange(PdfObject lowObj, PdfObject highObj, PdfObject dst)
        {
            if (lowObj is not PdfString lowString || highObj is not PdfString highString)
            {
                return;
            }
            ReadOnlySpan<byte> low = lowString.Value.Span;
            ReadOnlySpan<byte> high = highString.Value.Span;
            int size = low.Length;
            if (size < 1 || size != high.Length || size > 4)
            {
                return;
            }
            // Only the last byte varies within a range (9.10.3), so a range holds at most 256 codes.
            if (!low[..^1].SequenceEqual(high[..^1]) || low[^1] > high[^1])
            {
                return;
            }
            long first = ToInt(low);
            int count = high[^1] - low[^1] + 1;
            if (dst is PdfArray array)
            {
                for (int i = 0; i < Math.Min(count, array.Count); i++)
                {
                    if (Utf16(array[i]) is { } text)
                    {
                        Unicode[(size, first + i)] = text;
                    }
                }
            }
            else if (dst is PdfString str && str.Value.Length > 0)
            {
                byte[] baseBytes = str.Value.ToArray();
                for (int i = 0; i < count; i++)
                {
                    // The last byte of the destination is incremented for each code.
                    byte[] value = (byte[])baseBytes.Clone();
                    value[^1] = (byte)(baseBytes[^1] + i);
                    if (Utf16(new PdfString(value)) is { } text)
                    {
                        Unicode[(size, first + i)] = text;
                    }
                }
            }
        }

        /// <summary>How many bytes the code starting at <c>data[pos]</c> has (9.7.6.2).</summary>
        internal int CodeLength(ReadOnlySpan<byte> data, int pos)
        {
            if (Codespace.Count == 0)
            {
                return 2;
            }
            for (int length = 1; length <= 4; length++)
            {
                if (pos + length > data.Length)
                {
                    break;
                }
                long value = ToInt(data.Slice(pos, length));
                foreach (var (size, low, high) in Codespace)
                {
                    if (size == length && InRange(value, low, high, length))
                    {
                        return length;
                    }
                }
            }
            // Not in any range: use the shortest length a range has (9.7.6.3).
            return Codespace.Min(r => r.Size);
        }

        internal long? Cid(int size, long code)
        {
            if (CidSingle.TryGetValue((size, code), out long cid))
            {
                return cid;
            }
            foreach (var (rangeSize, low, high, first) in CidRanges)
            {
                if (rangeSize == size && low <= code && code <= high)
                {
                    return first + code - low;
                }
            }
            return null;
        }
    }

    /// <summary>A code space range is checked byte by byte (9.7.6.2).</summary>
    private static bool InRange(long value, long low, long high, int length)
    {
        for (int shift = 8 * (length - 1); shift >= 0; shift -= 8)
        {
            long b = (value >> shift) & 0xFF;
            if (b < ((low >> shift) & 0xFF) || b > ((high >> shift) & 0xFF))
            {
                return false;
            }
        }
        return true;
    }

    private static long ToInt(ReadOnlySpan<byte> data)
    {
        long value = 0;
        foreach (byte b in data)
        {
            value = (value << 8) | b;
        }
        return value;
    }

    /// <summary>A ToUnicode destination: UTF-16BE bytes (9.10.3); a name gives a glyph name.</summary>
    private static string? Utf16(PdfObject obj)
    {
        if (obj is PdfString str)
        {
            byte[] value = str.Value.ToArray();
            if (value.Length % 2 != 0)
            {
                Array.Resize(ref value, value.Length + 1);
            }
            return Encoding.BigEndianUnicode.GetString(value);
        }
        if (obj is PdfName name)
        {
            return GlyphText(name.Value);
        }
        return null;
    }

    /// <summary>The text for a glyph name: from the table, or uniXXXX / uXXXX[XX] (Annex D, AGL rules).</summary>
    internal static string? GlyphText(string name)
    {
        int index = Array.BinarySearch(EncodingData.Names, name, StringComparer.Ordinal);
        if (index >= 0)
        {
            return char.ConvertFromUtf32(EncodingData.NameCodes[index]);
        }
        int dot = name.IndexOf('.');
        string baseName = dot < 0 ? name : name[..dot]; // 'a.sc' is a variant of 'a'
        if (baseName != name)
        {
            index = Array.BinarySearch(EncodingData.Names, baseName, StringComparer.Ordinal);
            if (index >= 0)
            {
                return char.ConvertFromUtf32(EncodingData.NameCodes[index]);
            }
        }
        if (baseName.StartsWith("uni", StringComparison.Ordinal) && baseName.Length >= 7 && (baseName.Length - 3) % 4 == 0)
        {
            var chars = new StringBuilder();
            for (int i = 3; i < baseName.Length; i += 4)
            {
                string part = baseName.Substring(i, 4);
                if (!IsHex(part))
                {
                    return null;
                }
                int value = Convert.ToInt32(part, 16);
                if (value is >= 0xD800 and <= 0xDFFF)
                {
                    return null;
                }
                chars.Append((char)value);
            }
            return chars.ToString();
        }
        if (baseName.StartsWith('u') && baseName.Length is >= 5 and <= 7 && IsHex(baseName[1..]))
        {
            int value = Convert.ToInt32(baseName[1..], 16);
            if (value <= 0x10FFFF && value is not (>= 0xD800 and <= 0xDFFF))
            {
                return char.ConvertFromUtf32(value);
            }
        }
        return null;
    }

    private static bool IsHex(string text) => text.Length > 0 && text.All(c => c is >= '0' and <= '9' or >= 'A' and <= 'F');

    // -- fonts -----------------------------------------------------------------

    /// <summary>What extraction needs from a font: code lengths, text and widths.</summary>
    internal sealed class FontInfo
    {
        internal readonly bool Composite;
        internal readonly CMap? ToUnicode;
        internal readonly double Scale = 0.001; // glyph space to text space; Type 3 fonts give a FontMatrix
        // simple fonts
        private int _standard = -1;
        private string[] _codes = Array.Empty<string>();
        private readonly Dictionary<int, double> _widths = new();
        private double _missingWidth;
        // composite fonts
        private CMap? _encoding;
        private bool _identity = true;
        private string? _predefined; // the codes' encoding, for a predefined CJK CMap
        private double _defaultWidth = 1000;
        private readonly Dictionary<long, double> _cidWidths = new();
        private readonly List<(long Low, long High, double Width)> _cidWidthRanges = new();

        internal FontInfo(PdfReader reader, PdfDictionary font, Func<PdfStream, CMap?> cmaps)
        {
            Composite = new PdfName("Type0").Equals(font.Get("Subtype"));
            if (reader.Resolve(font.Get("ToUnicode")) is PdfStream stream)
            {
                ToUnicode = cmaps(stream);
            }
            if (new PdfName("Type3").Equals(font.Get("Subtype"))
                && reader.Resolve(font.Get("FontMatrix")) is PdfArray matrix && matrix.Count == 6
                && Number(reader.Resolve(matrix[0])) is double value && double.IsFinite(value))
            {
                Scale = value;
            }
            if (Composite)
            {
                InitComposite(reader, font, cmaps);
            }
            else
            {
                InitSimple(reader, font);
            }
        }

        private void InitSimple(PdfReader reader, PdfDictionary font)
        {
            string name = reader.Resolve(font.Get("BaseFont")) is PdfName baseFont ? baseFont.Value : "";
            if (name.Length > 7 && name[6] == '+') // a subset prefix, such as ABCDEF+
            {
                name = name[7..];
            }
            string std = StandardAliases.GetValueOrDefault(name, name);
            _standard = Array.IndexOf(Standard14Data.Names, std);

            // The base encoding: the font's own for Symbol and ZapfDingbats, else StandardEncoding.
            string table = std switch
            {
                "Symbol" => EncodingData.Symbol,
                "ZapfDingbats" => new string('\0', 256),
                _ => EncodingData.Standard,
            };
            PdfObject encoding = reader.Resolve(font.Get("Encoding"));
            PdfObject? differences = null;
            if (encoding is PdfDictionary dict)
            {
                if (reader.Resolve(dict.Get("BaseEncoding")) is PdfName baseEncoding)
                {
                    table = Base(baseEncoding.Value, table);
                }
                differences = reader.Resolve(dict.Get("Differences"));
            }
            else if (encoding is PdfName baseName)
            {
                table = Base(baseName.Value, table);
            }
            _codes = new string[256];
            for (int i = 0; i < 256; i++)
            {
                _codes[i] = table[i] == 0 ? "" : table[i].ToString();
            }
            if (differences is PdfArray array)
            {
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
                            _codes[code] = GlyphText(glyph.Value) ?? "";
                        }
                        code++;
                    }
                }
            }
            if (reader.Resolve(font.Get("FirstChar")) is PdfInteger first && reader.Resolve(font.Get("Widths")) is PdfArray widths)
            {
                for (int i = 0; i < widths.Count; i++)
                {
                    long code = first.Value + i;
                    if (Number(reader.Resolve(widths[i])) is double value && code is >= 0 and <= 255)
                    {
                        _widths[(int)code] = value;
                    }
                }
            }
            if (reader.Resolve(font.Get("FontDescriptor")) is PdfDictionary descriptor
                && Number(reader.Resolve(descriptor.Get("MissingWidth"))) is double missing)
            {
                _missingWidth = missing;
            }
        }

        private static string Base(string name, string fallback) => name switch
        {
            "StandardEncoding" => EncodingData.Standard,
            "WinAnsiEncoding" => EncodingData.WinAnsi,
            "MacRomanEncoding" => EncodingData.MacRoman,
            _ => fallback,
        };

        private void InitComposite(PdfReader reader, PdfDictionary font, Func<PdfStream, CMap?> cmaps)
        {
            PdfObject enc = reader.Resolve(font.Get("Encoding"));
            if (enc is PdfStream stream)
            {
                _encoding = cmaps(stream);
                _identity = _encoding is null;
            }
            else if (enc is PdfName name)
            {
                _identity = name.Value is "Identity-H" or "Identity-V";
                // Other predefined CMaps (9.7.5.2, Table 118): the codes are text in a known encoding.
                _predefined = _identity ? null : Cjk.Kind(name.Value);
            }
            if (reader.Resolve(font.Get("DescendantFonts")) is PdfArray descendants && descendants.Count > 0
                && reader.Resolve(descendants[0]) is PdfDictionary descendant)
            {
                if (Number(reader.Resolve(descendant.Get("DW"))) is double dw)
                {
                    _defaultWidth = dw;
                }
                if (reader.Resolve(descendant.Get("W")) is PdfArray w)
                {
                    ParseW(reader, w);
                }
            }
        }

        /// <summary>The W array (9.7.4.3): <c>c [w1 w2 ...]</c> or <c>c_first c_last w</c>.</summary>
        private void ParseW(PdfReader reader, PdfArray w)
        {
            var items = w.Select(reader.Resolve).ToList();
            int i = 0;
            while (i + 1 < items.Count)
            {
                if (items[i] is not PdfInteger first)
                {
                    break;
                }
                PdfObject following = items[i + 1];
                if (following is PdfArray array)
                {
                    for (int j = 0; j < array.Count; j++)
                    {
                        if (Number(reader.Resolve(array[j])) is double value)
                        {
                            _cidWidths.TryAdd(first.Value + j, value);
                        }
                    }
                    i += 2;
                }
                else if (i + 2 < items.Count && following is PdfInteger last)
                {
                    if (Number(items[i + 2]) is double value)
                    {
                        _cidWidthRanges.Add((first.Value, last.Value, value));
                    }
                    i += 3;
                }
                else
                {
                    break;
                }
            }
        }

        /// <summary>The codes in a string, as (byte count, code).</summary>
        internal List<(int Size, long Code)> Split(byte[] data)
        {
            var result = new List<(int, long)>();
            if (!Composite)
            {
                foreach (byte b in data)
                {
                    result.Add((1, b));
                }
                return result;
            }
            int pos = 0;
            while (pos < data.Length)
            {
                int length = _encoding?.CodeLength(data, pos)
                    ?? (_predefined is not null ? Cjk.CodeLength(_predefined, data, pos) : 2);
                length = Math.Max(1, Math.Min(length, data.Length - pos));
                result.Add((length, ToInt(data.AsSpan(pos, length))));
                pos += length;
            }
            return result;
        }

        internal string Text(int size, long code)
        {
            if (ToUnicode is not null && ToUnicode.Unicode.TryGetValue((size, code), out string? text))
            {
                return text;
            }
            if (!Composite)
            {
                return _codes[code];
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
            return "";
        }

        /// <summary>The glyph's advance in text space units (before the font size).</summary>
        internal double Width(int size, long code)
        {
            double w;
            if (!Composite)
            {
                if (!_widths.TryGetValue((int)code, out w))
                {
                    w = _standard >= 0 ? StandardWidth((int)code) : _missingWidth;
                }
                return w * Scale;
            }
            long cid = code;
            if (!_identity && _encoding is not null)
            {
                cid = _encoding.Cid(size, code) ?? 0;
            }
            else if (!_identity)
            {
                return _defaultWidth * Scale; // a predefined CMap: the CID is not known
            }
            if (!_cidWidths.TryGetValue(cid, out w))
            {
                w = _defaultWidth;
                foreach (var (low, high, value) in _cidWidthRanges)
                {
                    if (low <= cid && cid <= high)
                    {
                        w = value;
                        break;
                    }
                }
            }
            return w * Scale;
        }

        /// <summary>Width from the standard 14 metrics, indexed by WinAnsi code (or built-in code).</summary>
        private int StandardWidth(int code)
        {
            int[] metrics = Standard14Data.Widths[_standard];
            if (Standard14Data.Symbolic[_standard])
            {
                return metrics[code];
            }
            string ch = _codes[code];
            var runes = ch.EnumerateRunes().ToList();
            if (runes.Count == 1 && StandardFont.WinAnsiCode(runes[0].Value) is int win)
            {
                return metrics[win];
            }
            return 0;
        }

        /// <summary>Word spacing applies to the single-byte code 32 (9.3.3).</summary>
        internal static bool IsSpace(int size, long code) => size == 1 && code == 32;
    }

    internal static double? Number(PdfObject? obj) => obj switch
    {
        PdfInteger integer => integer.Value,
        PdfReal real => real.Value,
        _ => null,
    };

    // -- running content --------------------------------------------------------

    internal sealed class TextState
    {
        internal FontInfo? Font;
        internal double Size;
        internal double CharSpacing;
        internal double WordSpacing;
        internal double Scale = 1;
        internal double Leading;
        internal double Rise;

        internal TextState Copy() => (TextState)MemberwiseClone();
    }

    internal static double[] Multiply(double[] m, double[] n) => new[]
    {
        m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3],
        m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
        m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5],
    };

    internal static double[] Translate(double tx, double ty) => new[] { 1, 0, 0, 1, tx, ty };

    /// <summary>An embedded CMap; null if it cannot be read.</summary>
    private static CMap? ParseCMap(PdfReader reader, PdfStream stream)
    {
        try
        {
            return CMap.Parse(reader.DecodeStream(stream));
        }
        catch (PdfException)
        {
            return null;
        }
    }

    /// <summary>Operators that go to another line.</summary>
    private static readonly HashSet<string> Moves = new() { "BT", "Td", "TD", "Tm", "T*", "'", "\"", "cm", "Q" };

    internal sealed class Extractor
    {
        private readonly PdfReader _reader;
        internal readonly List<TextChunk> Chunks = new();
        // For each chunk, the marked content it is in: the form's object number (0 for the page), and the MCID.
        internal readonly List<(int Form, long Mcid)?> Marks = new();
        // And the line it is shown on, a number for each time the content moves to one; and how far text rise
        // moves it from that line.
        private readonly List<(int Line, double RiseX, double RiseY)> _places = new();
        private int _line;
        // The replacement text in force (14.9.4), and how many marks were open before its own; and the chunk that
        // has it, once something is shown.
        private string? _actual;
        private int _actualDepth;
        private int _actualChunk = -1;
        private readonly List<(int, long)?> _open = new(); // of the marked content open now
        internal long Operations;
        private readonly Dictionary<PdfDictionary, FontInfo?> _fonts = new(ReferenceEqualityComparer.Instance);
        private readonly Stack<int> _formStack = new();
        private long _contentBytes;
        // Decoded forms and parsed CMaps, by their stream; null for those that cannot be read.
        private readonly Dictionary<PdfStream, byte[]?> _decoded = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<PdfStream, CMap?> _cmaps = new(ReferenceEqualityComparer.Instance);

        internal Extractor(PdfReader reader)
        {
            _reader = reader;
        }

        internal void CountBytes(long size)
        {
            _contentBytes += size;
            if (_contentBytes > ContentByteLimit)
            {
                throw new PdfSyntaxException($"page content runs more than {ContentByteLimit} bytes");
            }
        }

        internal byte[]? Decoded(PdfStream stream)
        {
            if (!_decoded.TryGetValue(stream, out byte[]? data))
            {
                try
                {
                    data = _reader.DecodeStream(stream);
                }
                catch (PdfException)
                {
                    data = null;
                }
                _decoded[stream] = data;
            }
            return data;
        }

        private CMap? GetCMap(PdfStream stream)
        {
            if (!_cmaps.TryGetValue(stream, out CMap? cmap))
            {
                cmap = ParseCMap(_reader, stream);
                _cmaps[stream] = cmap;
            }
            return cmap;
        }

        internal void Run(byte[] data, PdfDictionary? resources, double[] ctm)
        {
            var stack = new Stack<(double[] Ctm, TextState Text)>();
            var ts = new TextState();
            double[] tm = Identity;
            double[] tlm = Identity;
            CountBytes(data.Length);
            int start = _open.Count;
            foreach (ContentOperation operation in ParseContent(data))
            {
                if (++Operations > OperationLimit)
                {
                    throw new PdfSyntaxException($"page content runs more than {OperationLimit} operators");
                }
                string op = operation.Operator;
                IReadOnlyList<PdfObject> args = operation.Operands;
                if (Moves.Contains(op))
                {
                    _line++;
                }
                switch (op)
                {
                    case "q":
                        if (stack.Count < MaxStateDepth)
                        {
                            stack.Push((ctm, ts.Copy()));
                        }
                        break;
                    case "Q":
                        if (stack.Count > 0)
                        {
                            (ctm, ts) = stack.Pop();
                        }
                        break;
                    case "cm":
                        if (Numbers(args, 6) is { } m)
                        {
                            ctm = Multiply(m, ctm);
                        }
                        break;
                    case "BT":
                        tm = tlm = Identity;
                        break;
                    case "Tf":
                        if (args.Count >= 2 && args[^2] is PdfName fontName)
                        {
                            ts.Font = GetFont(resources, fontName.Value);
                            ts.Size = Number(args[^1]) ?? 0.0;
                        }
                        break;
                    case "Tc" or "Tw" or "Tz" or "TL" or "Ts":
                        if (args.Count > 0 && Number(args[^1]) is double value)
                        {
                            switch (op)
                            {
                                case "Tc": ts.CharSpacing = value; break;
                                case "Tw": ts.WordSpacing = value; break;
                                case "Tz": ts.Scale = value / 100; break;
                                case "TL": ts.Leading = value; break;
                                default: ts.Rise = value; break;
                            }
                        }
                        break;
                    case "Td" or "TD":
                        if (Numbers(args, 2) is { } nums)
                        {
                            if (op == "TD")
                            {
                                ts.Leading = -nums[1];
                            }
                            tlm = tm = Multiply(Translate(nums[0], nums[1]), tlm);
                        }
                        break;
                    case "Tm":
                        if (Numbers(args, 6) is { } tmValues)
                        {
                            tlm = tm = tmValues;
                        }
                        break;
                    case "T*":
                        tlm = tm = Multiply(Translate(0, -ts.Leading), tlm);
                        break;
                    case "Tj" or "'" or "\"" or "TJ":
                        if (op == "'")
                        {
                            tlm = tm = Multiply(Translate(0, -ts.Leading), tlm);
                        }
                        else if (op == "\"")
                        {
                            if (args.Count >= 3 && Numbers(args.Take(2).ToList(), 2) is { } spacing)
                            {
                                ts.WordSpacing = spacing[0];
                                ts.CharSpacing = spacing[1];
                            }
                            tlm = tm = Multiply(Translate(0, -ts.Leading), tlm);
                        }
                        if (args.Count == 0)
                        {
                            break;
                        }
                        PdfObject last = args[^1];
                        if (op == "TJ")
                        {
                            if (last is not PdfArray items)
                            {
                                break;
                            }
                            foreach (PdfObject item in items)
                            {
                                if (item is PdfString str)
                                {
                                    tm = Show(str.Value.ToArray(), ts, tm, ctm);
                                }
                                else if (Number(item) is double adjust && ts.Font is not null)
                                {
                                    double tx = -adjust / 1000 * ts.Size * ts.Scale;
                                    tm = Multiply(Translate(tx, 0), tm);
                                }
                            }
                        }
                        else if (last is PdfString str)
                        {
                            tm = Show(str.Value.ToArray(), ts, tm, ctm);
                        }
                        break;
                    case "Do":
                        if (args.Count > 0 && args[^1] is PdfName xobject)
                        {
                            DrawForm(resources, xobject.Value, ctm);
                        }
                        break;
                    case "BMC":
                    case "BDC":
                        if (_actual is null && op == "BDC" && args.Count > 0)
                        {
                            _actual = ActualText(resources, args[^1]);
                            _actualDepth = _open.Count;
                            _actualChunk = -1;
                        }
                        _open.Add((op == "BDC" && args.Count > 0 ? Mark(resources, args[^1]) : null) ?? Innermost);
                        break;
                    case "EMC":
                        if (_open.Count > start)
                        {
                            _open.RemoveAt(_open.Count - 1);
                            CloseActual();
                        }
                        break;
                }
            }
            _open.RemoveRange(start, _open.Count - start);
            CloseActual();
        }

        private (int, long)? Innermost => _open.Count > 0 ? _open[^1] : null;

        private void CloseActual()
        {
            if (_open.Count <= _actualDepth)
            {
                _actual = null;
            }
        }

        /// <summary>A property list, given itself or by its name in the resources.</summary>
        private PdfDictionary? Properties(PdfDictionary? resources, PdfObject properties)
        {
            PdfObject? list = properties;
            if (properties is PdfName name)
            {
                list = resources is not null && _reader.Resolve(resources.Get("Properties")) is PdfDictionary lists
                    ? _reader.Resolve(lists.Get(name.Value)) : null;
            }
            return list as PdfDictionary;
        }

        /// <summary>The text that marked content stands for, if its property list says so.</summary>
        private string? ActualText(PdfDictionary? resources, PdfObject properties)
        {
            if (Properties(resources, properties) is not { } d || _reader.Resolve(d.Get("ActualText")) is not PdfString text)
            {
                return null;
            }
            CountBytes(text.Value.Length); // a short name may stand for a long text, any number of times
            return text.ToText();
        }

        /// <summary>The marked content a property list, or the name of one, identifies (14.7.4.2).</summary>
        private (int, long)? Mark(PdfDictionary? resources, PdfObject properties) =>
            Properties(resources, properties) is { } d && _reader.Resolve(d.Get("MCID")) is PdfInteger mcid
                ? (_formStack.Count > 0 ? _formStack.Peek() : 0, mcid.Value) : null;

        private double[] Show(byte[] data, TextState ts, double[] tm, double[] ctm)
        {
            FontInfo? font = ts.Font;
            if (font is null)
            {
                return tm;
            }
            var parts = new StringBuilder();
            double[]? start = null;
            double[] sizeMatrix = { ts.Size * ts.Scale, 0, 0, ts.Size, 0, ts.Rise };
            foreach (var (length, code) in font.Split(data))
            {
                double[] trm = Multiply(Multiply(sizeMatrix, tm), ctm);
                start ??= trm;
                string shown = font.Text(length, code);
                parts.Append(shown.Length < 2 ? shown : UnicodeText.ToVisual(shown));
                double spacing = ts.CharSpacing + (FontInfo.IsSpace(length, code) ? ts.WordSpacing : 0.0);
                double tx = (font.Width(length, code) * ts.Size + spacing) * ts.Scale;
                tm = Multiply(Translate(tx, 0), tm);
            }
            if (start is null)
            {
                return tm;
            }
            double[] end = Multiply(Multiply(sizeMatrix, tm), ctm);
            // The size on the page: the length of the text space's vertical unit.
            double size = double.Hypot(start[2], start[3]);
            double space = !font.Composite ? font.Width(1, 32) : 0.0;
            if (space <= 0)
            {
                space = 0.25 * (font.Scale > 0 ? 1000 * font.Scale : 1);
            }
            double spaceWidth = space * double.Hypot(start[0], start[1]);
            string text = parts.ToString();
            double riseX = ts.Rise * (tm[2] * ctm[0] + tm[3] * ctm[2]);
            double riseY = ts.Rise * (tm[2] * ctm[1] + tm[3] * ctm[3]);
            if (_actual is not null)
            {
                if (_actualChunk >= 0) // the text is there already
                {
                    Widen(_actualChunk, start[4] - riseX, start[5] - riseY, end[4] - riseX, end[5] - riseY);
                    return tm;
                }
                text = UnicodeText.ToVisual(_actual);
                _actualChunk = Chunks.Count;
            }
            Chunks.Add(new TextChunk(text, start[4], start[5], end[4], end[5], size, spaceWidth));
            Marks.Add(Innermost);
            _places.Add((_line, riseX, riseY));
            return tm;
        }

        /// <summary>
        /// Makes a chunk reach from (x, y) to (endX, endY) too, places on the line itself, if they are
        /// on its line.
        /// </summary>
        private void Widen(int index, double x, double y, double endX, double endY)
        {
            TextChunk chunk = Chunks[index];
            var (_, riseX, riseY) = _places[index];
            x += riseX;
            y += riseY;
            endX += riseX;
            endY += riseY;
            double dx = endX - x, dy = endY - y;
            double length = Math.Sqrt(dx * dx + dy * dy);
            if (length <= 1e-9)
            {
                return; // a mark
            }
            double ox = dx / length, oy = dy / length;
            if (Math.Abs(ox * (y - chunk.Y) - oy * (x - chunk.X)) > 0.5 * chunk.Size)
            {
                return;
            }
            if (ox * (x - chunk.X) + oy * (y - chunk.Y) < 0)
            {
                chunk = chunk with { X = x, Y = y };
            }
            if (ox * (endX - chunk.EndX) + oy * (endY - chunk.EndY) > 0)
            {
                chunk = chunk with { EndX = endX, EndY = endY };
            }
            Chunks[index] = chunk;
        }

        /// <summary>
        /// The chunks, each with its marked content, where those that one line of the content shows
        /// without a space between them are one, on the line itself: marks go back over their letter,
        /// and connected letters may be above the line.
        /// </summary>
        internal List<(TextChunk Chunk, (int Form, long Mcid)? Mark)> Pieces()
        {
            var output = new List<(TextChunk Chunk, (int, long)? Mark)>();
            var texts = new List<StringBuilder>(); // of each piece
            var waiting = new List<int>(); // marks shown before the letter they are on
            int last = -1; // a chunk with the line and marked content of the last piece
            double end = 0; // where that ends, along the line from where it started
            for (int i = 0; i <= Chunks.Count; i++)
            {
                if (waiting.Count > 0 && !Together(waiting[0], i)) // no letter came
                {
                    output.Add((OnLine(waiting[0]), Marks[waiting[0]]));
                    texts.Add(Taken(waiting));
                    last = -1;
                }
                if (i == Chunks.Count || Chunks[i].Text.Length == 0)
                {
                    continue;
                }
                TextChunk chunk = OnLine(i);
                double dx = chunk.EndX - chunk.X, dy = chunk.EndY - chunk.Y;
                double width = Math.Sqrt(dx * dx + dy * dy);
                bool isMark = width <= 1e-9 || UnicodeText.IsMarks(chunk.Text);
                if (last >= 0 && Together(last, i))
                {
                    TextChunk first = output[^1].Chunk;
                    dx = first.EndX - first.X;
                    dy = first.EndY - first.Y;
                    double length = Math.Sqrt(dx * dx + dy * dy);
                    double ox = dx / length, oy = dy / length;
                    double start = ox * (chunk.X - first.X) + oy * (chunk.Y - first.Y);
                    if (0.0 <= start && start <= end + chunk.SpaceWidth * 0.5)
                    {
                        if (start + width > end && !isMark)
                        {
                            end = start + width;
                            output[^1] = (first with { EndX = chunk.EndX, EndY = chunk.EndY }, Marks[i]);
                        }
                        texts[^1].Append(Taken(waiting)).Append(chunk.Text);
                        continue;
                    }
                }
                if (isMark)
                {
                    waiting.Add(i);
                    continue;
                }
                output.Add((chunk, Marks[i]));
                texts.Add(Taken(waiting).Append(chunk.Text));
                last = i;
                end = width;
            }
            return output.Select((piece, i) => (piece.Chunk with { Text = texts[i].ToString() }, piece.Mark)).ToList();
        }

        /// <summary>Whether two chunks have the same line and marked content; <paramref name="b"/> may be past the last.</summary>
        private bool Together(int a, int b) => b < Chunks.Count && _places[a].Line == _places[b].Line && Marks[a] == Marks[b];

        /// <summary>The texts of the chunks waiting, which then wait no more.</summary>
        private StringBuilder Taken(List<int> waiting)
        {
            var text = new StringBuilder();
            foreach (int i in waiting)
            {
                text.Append(Chunks[i].Text);
            }
            waiting.Clear();
            return text;
        }

        /// <summary>A chunk as it would be without text rise.</summary>
        private TextChunk OnLine(int index)
        {
            TextChunk c = Chunks[index];
            var (_, x, y) = _places[index];
            return x == 0 && y == 0 ? c : c with { X = c.X - x, Y = c.Y - y, EndX = c.EndX - x, EndY = c.EndY - y };
        }

        internal FontInfo? GetFont(PdfDictionary? resources, string name)
        {
            if (resources is null || _reader.Resolve(resources.Get("Font")) is not PdfDictionary fonts
                || _reader.Resolve(fonts.Get(name)) is not PdfDictionary font)
            {
                return null;
            }
            if (!_fonts.TryGetValue(font, out FontInfo? info))
            {
                try
                {
                    info = new FontInfo(_reader, font, GetCMap);
                }
                catch (PdfException)
                {
                    info = null;
                }
                _fonts[font] = info;
            }
            return info;
        }

        private void DrawForm(PdfDictionary? resources, string name, double[] ctm)
        {
            if (resources is null || _reader.Resolve(resources.Get("XObject")) is not PdfDictionary xobjects)
            {
                return;
            }
            PdfObject? reference = xobjects.Get(name);
            if (_reader.Resolve(reference) is not PdfStream form || !Form.Equals(form.Dictionary.Get("Subtype")))
            {
                return;
            }
            int key = reference is PdfReference r ? r.Number : -1;
            if (_formStack.Contains(key) || _formStack.Count >= MaxFormDepth)
            {
                return; // a form that draws itself, or nesting too deep
            }
            double[] matrix = FormMatrix(_reader, form);
            PdfObject own = _reader.Resolve(form.Dictionary.Get("Resources"));
            byte[]? data = Decoded(form);
            if (data is null)
            {
                return;
            }
            _formStack.Push(key);
            try
            {
                Run(data, own as PdfDictionary ?? resources, Multiply(matrix, ctm));
            }
            finally
            {
                _formStack.Pop();
            }
        }
    }

    internal static double[]? Numbers(IReadOnlyList<PdfObject> args, int count)
    {
        if (args.Count < count)
        {
            return null;
        }
        var values = new double[count];
        for (int i = 0; i < count; i++)
        {
            if (Number(args[args.Count - count + i]) is not double value)
            {
                return null;
            }
            values[i] = value;
        }
        return values;
    }

    // -- reading order -------------------------------------------------------------

    private readonly record struct Placed(int Direction, double Position, double Start, int Index, double End, TextChunk Chunk);

    private static int CompareDoubles(double a, double b) => a.CompareTo(b);

    /// <summary>Puts chunks in reading order: by direction, then lines top to bottom, then left to right.</summary>
    internal static string Layout(IReadOnlyList<TextChunk> chunks)
    {
        var placed = new List<Placed>();
        for (int index = 0; index < chunks.Count; index++)
        {
            TextChunk chunk = chunks[index];
            if (chunk.Text.Length == 0)
            {
                continue;
            }
            double dx = chunk.EndX - chunk.X;
            double dy = chunk.EndY - chunk.Y;
            double length = double.Hypot(dx, dy);
            double ox = 1.0;
            double oy = 0.0;
            if (length > 1e-9)
            {
                ox = dx / length;
                oy = dy / length;
            }
            // Text direction in whole degrees, so slightly rotated text shares a direction.
            int direction = (int)Math.Floor(Math.Atan2(oy, ox) * 180.0 / Math.PI + 0.5);
            direction = ((direction % 360) + 360) % 360;
            // Distance from the line through the origin, perpendicular to the text: lines.
            double perpendicular = ox * chunk.Y - oy * chunk.X;
            double start = ox * chunk.X + oy * chunk.Y + 0.0;
            double end = ox * chunk.EndX + oy * chunk.EndY + 0.0;
            placed.Add(new Placed(direction, 0.0 - perpendicular + 0.0, start, index, end, chunk));
        }
        // The index makes the order total, so the unstable sort gives the same order as Python's.
        placed.Sort((a, b) =>
        {
            int c = a.Direction.CompareTo(b.Direction);
            if (c == 0)
            {
                c = CompareDoubles(a.Position, b.Position);
            }
            if (c == 0)
            {
                c = CompareDoubles(a.Start, b.Start);
            }
            return c != 0 ? c : a.Index.CompareTo(b.Index);
        });

        var lines = new List<List<Placed>>();
        int lineDirection = 0;
        double linePosition = 0;
        double lineSize = 0;
        foreach (Placed item in placed)
        {
            double tolerance = Math.Max(lineSize, item.Chunk.Size) * 0.5;
            if (lines.Count > 0 && item.Direction == lineDirection && item.Position - linePosition <= tolerance)
            {
                lines[^1].Add(item);
                lineSize = Math.Max(lineSize, item.Chunk.Size);
            }
            else
            {
                lines.Add(new List<Placed> { item });
                lineDirection = item.Direction;
                linePosition = item.Position;
                lineSize = item.Chunk.Size;
            }
        }

        var output = new StringBuilder();
        for (int lineIndex = 0; lineIndex < lines.Count; lineIndex++)
        {
            List<Placed> line = lines[lineIndex];
            line.Sort((a, b) =>
            {
                int c = CompareDoubles(a.Start, b.Start);
                return c != 0 ? c : a.Index.CompareTo(b.Index);
            });
            var text = new StringBuilder();
            double? previousEnd = null;
            foreach (Placed item in line)
            {
                string chunkText = item.Chunk.Text;
                if (previousEnd is double prev && text.Length > 0 && text[^1] != ' ' && !chunkText.StartsWith(' ')
                    && item.Start - prev > item.Chunk.SpaceWidth * 0.5
                    && !UnicodeText.IsSign(char.ConvertToUtf32(chunkText, 0)))
                {
                    text.Append(' ');
                }
                text.Append(chunkText);
                previousEnd = previousEnd is double p ? Math.Max(p, item.End) : item.End;
            }
            if (lineIndex > 0)
            {
                output.Append('\n');
            }
            output.Append(UnicodeText.ToLogical(text.ToString()));
        }
        return output.ToString();
    }

    /// <summary>The text on a page, as chunks in the order the content draws them.</summary>
    public static List<TextChunk> ExtractChunks(PdfReader reader, PdfDictionary page) => Extract(reader, page).Chunks;

    internal static Extractor Extract(PdfReader reader, PdfDictionary page)
    {
        PdfObject? resources = Inherited(reader, page, "Resources");
        var extractor = new Extractor(reader);
        extractor.Run(PageContent(reader, page), resources as PdfDictionary, Identity);
        return extractor;
    }

    /// <summary>A page's content streams as one (7.8.2).</summary>
    internal static byte[] PageContent(PdfReader reader, PdfDictionary page)
    {
        PdfObject contents = reader.Resolve(page.Get("Contents"));
        IEnumerable<PdfObject> streams = contents is PdfArray array ? array : new[] { contents };
        using var data = new MemoryStream();
        var decoded = new Dictionary<PdfStream, byte[]>(ReferenceEqualityComparer.Instance); // a page may list one stream many times
        foreach (PdfObject item in streams)
        {
            if (reader.Resolve(item) is PdfStream stream)
            {
                if (!decoded.TryGetValue(stream, out byte[]? part))
                {
                    part = reader.DecodeStream(stream);
                    decoded[stream] = part;
                }
                if (data.Length + part.Length + 1 > ContentByteLimit)
                {
                    throw new PdfSyntaxException($"page content runs more than {ContentByteLimit} bytes");
                }
                data.Write(part);
                data.WriteByte((byte)'\n'); // streams split at token boundaries
            }
        }
        return data.ToArray();
    }

    /// <summary>A form's matrix: the first six numbers of its <c>Matrix</c> array (8.10.2).</summary>
    internal static double[] FormMatrix(PdfReader reader, PdfStream form) =>
        reader.Resolve(form.Dictionary.Get("Matrix")) is PdfArray { Count: >= 6 } array
            ? Numbers(array.Take(6).Select(reader.Resolve).ToList(), 6) ?? Identity : Identity;

    /// <summary>The text on a page, in reading order, one line per line of text.</summary>
    public static string ExtractText(PdfReader reader, PdfDictionary page) =>
        Layout(Extract(reader, page).Pieces().Select(piece => piece.Chunk).ToList());

    internal static PdfObject? Inherited(PdfReader reader, PdfDictionary page, string key)
    {
        PdfObject? node = page;
        var seen = new HashSet<int>();
        for (int i = 0; i < 64; i++)
        {
            if (node is not PdfDictionary dict)
            {
                return null;
            }
            if (dict.ContainsKey(key))
            {
                return reader.Resolve(dict.Get(key));
            }
            if (dict.Get("Parent") is not PdfReference parent || !seen.Add(parent.Number))
            {
                return null;
            }
            node = reader.Resolve(parent);
        }
        return null;
    }
}
