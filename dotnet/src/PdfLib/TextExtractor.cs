using System.Text;

namespace PdfLib;

/// <summary>A run of text as placed on a page, in default user space (points). In lines from top to bottom,
/// the points are in the middle of the line: where the first glyph starts, and where the last one ends.</summary>
/// <param name="Text">The characters from left to right, so right-to-left text starts with its end.</param>
/// <param name="X">Where the first glyph's baseline starts.</param>
/// <param name="Y">Where the first glyph's baseline starts.</param>
/// <param name="EndX">Where the last glyph's advance ends.</param>
/// <param name="EndY">Where the last glyph's advance ends.</param>
/// <param name="Size">The font size as it appears on the page; that of a Type 3 font may be a guess from its glyphs.</param>
/// <param name="SpaceWidth">The width of a space in the chunk's font, on the page.</param>
public sealed record TextChunk(string Text, double X, double Y, double EndX, double EndY, double Size, double SpaceWidth)
{
    /// <summary>
    /// How much room before the chunk stands for a space: half as much as a space has, but no more than an eighth
    /// of the size, as the font may have wide spaces, or another glyph where the space should be.
    /// </summary>
    internal double Gap => Math.Min(SpaceWidth * 0.5, Size * 0.125);
}

/// <summary>One operation of a content stream: an operator and its operands.</summary>
/// <param name="Operator">The operator, such as <c>Tj</c>.</param>
/// <param name="Operands">The operands before it.</param>
public sealed record ContentOperation(string Operator, IReadOnlyList<PdfObject> Operands);

/// <summary>
/// Text extraction (ISO 32000-1:2008, section 9): text objects and operators (9.4) and text state
/// (9.3). The fonts are read by <c>PageFont</c> and their CMaps by <c>CMap</c>.
/// </summary>
/// <remarks>
/// The extractor runs a page's content stream, works out where each piece of text lands on the
/// page, and then reads the pieces back in lines, top to bottom and left to right, adding a space
/// where a gap is wider than about half a space. Form XObjects are followed. Untrusted files: the
/// work for one page is capped at <see cref="MaxOperations"/> content operators and
/// <see cref="MaxContentBytes"/> bytes of content, counting those in forms each time a form is
/// drawn, so a file of forms that draw each other many times over cannot run for hours, and neither
/// can a small form of nothing but white space drawn again and again. Long operands, long strings and
/// fonts count as more operators, by the work they are. Past either cap,
/// <see cref="PdfSyntaxException"/> is thrown. Each stream (contents, form or CMap) is decoded once
/// per page, however often it is used.
/// </remarks>
public static class TextExtractor
{
    /// <summary>
    /// The most content operators run to extract one page's text. These count as more operators:
    /// every eight objects in the operands of one, every four bytes of text shown, each string of a
    /// TJ operator, and each font (as a hundred).
    /// </summary>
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
    /// <summary>For the font programs of a page: their codes and glyphs, and a part of the bytes that are decoded and kept.</summary>
    private const int MaxProgramWork = 1 << 23;
    private const int FontWork = 100;
    private const double Near = 0.1; // of the font size: text shown again this near is the same, made to look bold
    internal static readonly double[] Identity = { 1, 0, 0, 1, 0, 0 };
    private static readonly PdfName Form = new("Form");
    /// <summary>Shown for a font that the resources do not have, as viewers do.</summary>
    private static readonly PdfDictionary DefaultFont = new()
    {
        ["Type"] = new PdfName("Font"),
        ["Subtype"] = new PdfName("Type1"),
        ["BaseFont"] = new PdfName("Helvetica"),
        ["Encoding"] = new PdfName("WinAnsiEncoding"),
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
        var content = new ContentReader(data);
        while (content.Next())
        {
            ops.Add(new ContentOperation(content.Operator, content.Operands));
        }
        return ops;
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
        internal PageFont? Font;
        internal double Size;
        internal double CharSpacing;
        internal double WordSpacing;
        internal double Scale = 1;
        internal double Leading;
        internal double Rise;

        /// <summary>The text matrix <paramref name="distance"/> further on: along the line, but up in vertical
        /// writing (9.4.4).</summary>
        internal double[] Moved(double distance, double[] tm) =>
            Multiply(Font is { IsVertical: true } ? Translate(0, distance) : Translate(distance * Scale, 0), tm);

        internal TextState Copy() => (TextState)MemberwiseClone();
    }

    internal static double[] Multiply(double[] m, double[] n) => new[]
    {
        m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3],
        m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
        m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5],
    };

    internal static double[] Translate(double tx, double ty) => new[] { 1, 0, 0, 1, tx, ty };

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
        // The line of each chunk, how far it is above that, and the direction of the line.
        private readonly List<(int Line, double RiseX, double RiseY, double Dx, double Dy)> _places = new();
        private int _line;
        // The replacement text in force (14.9.4), and how many marks were open before its own; and the chunk that
        // has it, once something is shown.
        private string? _actual;
        private int _actualDepth;
        private int _actualChunk = -1;
        private readonly List<(int, long)?> _open = new(); // of the marked content open now
        internal long Operations { get; private set; }
        private readonly Stack<int> _formStack = new();
        private long _contentBytes;
        internal long ProgramWork { get; private set; } // for the programs of fonts, on top of the content's
        // What was read for the page, by the object it was read from: fonts, decoded streams, CMaps, and arrays
        // that fonts share. Null for what cannot be read.
        private readonly Dictionary<PdfDictionary, PageFont?> _fonts = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<PdfStream, byte[]?> _decoded = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<PdfStream, CMap?> _cmaps = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<PdfArray, Dictionary<int, string>> _differences = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<PdfArray, PageFont.CidMetrics> _cidWidths = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<PdfArray, PageFont.CidMetrics> _cidHeights = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<PdfStream, FontProgram?> _programs = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<PdfStream, byte[]?> _glyphNumbers = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<PdfStream, double[]?> _painted = new(ReferenceEqualityComparer.Instance);

        /// <summary>Whether the places of glyphs are wanted, and not their text.</summary>
        internal bool Boxes { get; init; }

        internal Extractor(PdfReader reader)
        {
            _reader = reader;
        }

        /// <summary>Counts work as a number of operators.</summary>
        internal void Count(long work)
        {
            Operations += work;
            if (Operations > OperationLimit)
            {
                throw new PdfSyntaxException($"page content runs more than {OperationLimit} operators");
            }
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

        internal CMap? GetCMap(PdfStream stream)
        {
            if (!_cmaps.TryGetValue(stream, out CMap? cmap))
            {
                (cmap, int size) = _reader.CMaps.Get(stream);
                CountBytes(size);
                Count(cmap?.Work ?? 0);
                _cmaps[stream] = cmap;
            }
            return cmap;
        }

        internal Dictionary<int, string> Differences(PdfArray array)
        {
            if (!_differences.TryGetValue(array, out Dictionary<int, string>? names))
            {
                Count(array.Count / 8);
                names = PageFont.ReadDifferences(_reader, array);
                _differences[array] = names;
            }
            return names;
        }

        /// <summary>What an array has for CIDs: their widths, or the three numbers of each for vertical lines.</summary>
        internal PageFont.CidMetrics GetCidMetrics(PdfArray array, int count)
        {
            Dictionary<PdfArray, PageFont.CidMetrics> known = count == 1 ? _cidWidths : _cidHeights;
            if (!known.TryGetValue(array, out PageFont.CidMetrics? metrics))
            {
                Count(array.Count / 8);
                metrics = new PageFont.CidMetrics(_reader, array, count);
                known[array] = metrics;
            }
            return metrics;
        }

        /// <summary>
        /// The box that the description of a glyph of a Type 3 font starts with (9.6.5); null if it has none,
        /// or one without an area, as some files have for all their glyphs.
        /// </summary>
        internal double[]? Painted(PdfObject? description)
        {
            PdfStream? stream;
            try
            {
                stream = _reader.Resolve(description) as PdfStream;
            }
            catch (PdfException)
            {
                return null;
            }
            if (stream is null)
            {
                return null;
            }
            if (!_painted.TryGetValue(stream, out double[]? box))
            {
                byte[] data = Decoded(stream) ?? Array.Empty<byte>();
                CountBytes(data.Length);
                var content = new ContentReader(data);
                if (content.Next())
                {
                    Count(1 + content.Size / 8);
                    if (content.Operator == "d1" && content.Operands.Count >= 6)
                    {
                        box = Numbers(content.Operands, 4);
                    }
                }
                box = box is not null && box[0] != box[2] && box[1] != box[3] ? box : null;
                _painted[stream] = box;
            }
            return box;
        }

        /// <summary>
        /// What the program of a font says; null if it cannot be read. Text can be read without it, so
        /// once the page has done much work for programs, the others count as if they could not be.
        /// </summary>
        internal FontProgram? GetProgram(PdfStream stream)
        {
            if (!_programs.TryGetValue(stream, out FontProgram? program))
            {
                if (ProgramWork < MaxProgramWork)
                {
                    (program, int work) = _reader.Programs.Get(stream);
                    ProgramWork += work;
                }
                _programs[stream] = program;
            }
            return program;
        }

        /// <summary>The glyphs of the CIDs in a <c>CIDToGIDMap</c> (9.7.4.2), of two bytes each; null if it cannot be read.</summary>
        internal byte[]? GlyphNumbers(PdfStream stream)
        {
            if (!_glyphNumbers.TryGetValue(stream, out byte[]? data))
            {
                if (ProgramWork < MaxProgramWork)
                {
                    try
                    {
                        data = _reader.DecodeStream(stream);
                        ProgramWork += data.Length / 32;
                        data = data.Length > 1 << 17 ? data[..(1 << 17)] : data;
                    }
                    catch (PdfException)
                    {
                        ProgramWork += FontProgram.DamagedWork;
                    }
                }
                _glyphNumbers[stream] = data;
            }
            return data;
        }

        internal void Run(byte[] data, PdfDictionary? resources, double[] ctm)
        {
            var stack = new Stack<(double[] Ctm, TextState Text)>();
            var ts = new TextState();
            double[] tm = Identity;
            double[] tlm = Identity;
            CountBytes(data.Length);
            int start = _open.Count;
            var content = new ContentReader(data);
            while (content.Next())
            {
                Count(1 + content.Size / 8);
                string op = content.Operator;
                IReadOnlyList<PdfObject> args = content.Operands;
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
                    case "gs":
                        SetFont(ts, GraphicsState(resources, args));
                        break;
                    case "Tf":
                        if (args.Count >= 2 && args[^2] is PdfName fontName)
                        {
                            ts.Font = GetFont(resources, fontName.Value, DefaultFont);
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
                                    Count(1);
                                    tm = Show(str.Value.ToArray(), ts, tm, ctm);
                                }
                                else if (Number(item) is double adjust && ts.Font is not null)
                                {
                                    tm = ts.Moved(-adjust / 1000 * ts.Size, tm);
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
            PageFont? font = ts.Font;
            if (font is null || data.Length == 0)
            {
                return tm;
            }
            Count(data.Length / 4);
            var parts = new StringBuilder();
            long units = 0; // of long texts that single codes stand for
            double gap = _actual is null ? Math.Min(font.Space * 0.5, font.Em * 0.125) : double.PositiveInfinity;
            double[] start = tm, end = tm;
            bool whole = true;
            PageFont.Glyphs glyphs = font.GlyphsOf(data);
            while (glyphs.Next())
            {
                string? shown = glyphs.Text;
                double advance = glyphs.Advance;
                double[] next = ts.Moved(advance * ts.Size + (ts.CharSpacing + (glyphs.IsSpace ? ts.WordSpacing : 0.0)), end);
                if (shown is null)
                {
                    if (Math.Abs(advance) > gap)
                    {
                        // Nothing says what this glyph stands for, but it leaves a gap: what follows is another piece.
                        if (parts.Length > 0)
                        {
                            Count(1);
                            Add(parts.ToString(), ts, start, end, ctm);
                            parts.Clear();
                            whole = false;
                        }
                        start = next;
                    }
                    end = next;
                    continue;
                }
                if (shown.Length > 1)
                {
                    units += shown.Length;
                    if (units / 4 > OperationLimit)
                    {
                        Count(units / 4); // too much, so nothing more is put together
                    }
                    shown = UnicodeText.ToVisual(shown);
                }
                parts.Append(shown);
                end = next;
            }
            Count(units / 4);
            if (parts.Length > 0 || whole)
            {
                Add(parts.ToString(), ts, parts.Length > 0 ? start : tm, end, ctm);
            }
            return end;
        }

        /// <summary>Keeps text that starts at one text matrix, and ends at the other.</summary>
        private void Add(string text, TextState ts, double[] tm, double[] endTm, double[] ctm)
        {
            PageFont font = ts.Font!;
            double[] sizeMatrix = { ts.Size * ts.Scale, 0, 0, ts.Size, 0, ts.Rise };
            double[] start = Multiply(Multiply(sizeMatrix, tm), ctm), end = Multiply(Multiply(sizeMatrix, endTm), ctm);
            // The size on the page: the length of the text space's vertical unit.
            double size = Length(start[2], start[3]) * font.Em;
            (double dx, double dy) = font.IsVertical ? (-start[2], -start[3]) : (start[0], start[1]); // the line, but for its length
            double spaceWidth = font.Space * Length(dx, dy);
            if (!double.IsFinite(start[4] + start[5] + end[4] + end[5] + size + spaceWidth))
            {
                return; // so far out, or so large, that numbers cannot say where it is
            }
            double riseX = ts.Rise * (tm[2] * ctm[0] + tm[3] * ctm[2]);
            double riseY = ts.Rise * (tm[2] * ctm[1] + tm[3] * ctm[3]);
            if (_actual is not null)
            {
                if (_actualChunk >= 0) // the text is there already
                {
                    Widen(_actualChunk, start[4] - riseX, start[5] - riseY, end[4] - riseX, end[5] - riseY);
                    return;
                }
                text = UnicodeText.ToVisual(_actual);
                _actualChunk = Chunks.Count;
            }
            Chunks.Add(new TextChunk(text, start[4], start[5], end[4], end[5], size, spaceWidth));
            Marks.Add(Innermost);
            double length = Math.Sqrt(dx * dx + dy * dy);
            if (length == 0) // text without a size has the direction in which it goes
            {
                dx = end[4] - start[4];
                dy = end[5] - start[5];
                length = Math.Sqrt(dx * dx + dy * dy);
            }
            _places.Add((_line, riseX, riseY, length == 0 ? 0 : dx / length, length == 0 ? 0 : dy / length));
        }

        /// <summary>
        /// Makes a chunk reach from (x, y) to (endX, endY) too, places on the line itself, if they are
        /// on its line.
        /// </summary>
        private void Widen(int index, double x, double y, double endX, double endY)
        {
            TextChunk chunk = Chunks[index];
            var (_, riseX, riseY, _, _) = _places[index];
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
            HashSet<int> repeated = Repeated();
            var output = new List<(TextChunk Chunk, (int, long)? Mark)>();
            var texts = new List<StringBuilder>(); // of each piece
            var waiting = new List<int>(); // marks shown before the letter they are on
            int last = -1; // a chunk with the line and marked content of the last piece
            double ox = 0, oy = 0; // its direction
            double end = 0; // where it ends, in that direction from where it started
            for (int i = 0; i <= Chunks.Count; i++)
            {
                if (waiting.Count > 0 && !Together(waiting[0], i)) // no letter came
                {
                    output.Add((OnLine(waiting[0]), Marks[waiting[0]]));
                    texts.Add(new StringBuilder(string.Concat(Taken(waiting))));
                    last = -1;
                }
                if (i == Chunks.Count || Chunks[i].Text.Length == 0 || repeated.Contains(i))
                {
                    continue;
                }
                TextChunk chunk = OnLine(i);
                double dx = _places[i].Dx, dy = _places[i].Dy;
                double width = dx * (chunk.EndX - chunk.X) + dy * (chunk.EndY - chunk.Y);
                bool isMark = width <= 1e-9 || UnicodeText.IsMarks(chunk.Text); // or it goes back
                if (last >= 0 && Together(last, i))
                {
                    TextChunk first = output[^1].Chunk;
                    double start = ox * (chunk.X - first.X) + oy * (chunk.Y - first.Y);
                    if (0.0 <= start && start <= end + chunk.Gap)
                    {
                        double stop = ox * (chunk.EndX - first.X) + oy * (chunk.EndY - first.Y);
                        if (stop > end && !isMark)
                        {
                            end = stop;
                            output[^1] = (first with { EndX = chunk.EndX, EndY = chunk.EndY }, Marks[i]);
                        }
                        texts[^1].Append(Marked(Taken(waiting), chunk.Text));
                        continue;
                    }
                }
                if (isMark)
                {
                    waiting.Add(i);
                    continue;
                }
                output.Add((chunk, Marks[i]));
                texts.Add(new StringBuilder(Marked(Taken(waiting), chunk.Text)));
                last = i;
                ox = dx;
                oy = dy;
                end = width;
            }
            return output.Select((piece, i) => (piece.Chunk with { Text = texts[i].ToString() }, piece.Mark)).ToList();
        }

        /// <summary>Whether two chunks have the same line and marked content; <paramref name="b"/> may be past the last.</summary>
        private bool Together(int a, int b) => b < Chunks.Count && _places[a].Line == _places[b].Line && Marks[a] == Marks[b];

        /// <summary>The texts of the chunks waiting, which then wait no more.</summary>
        private List<string> Taken(List<int> waiting)
        {
            List<string> texts = waiting.Select(i => Chunks[i].Text).ToList();
            waiting.Clear();
            return texts;
        }

        /// <summary>The chunks that show the same text as one before them, of the same size and at nearly the same place.</summary>
        private HashSet<int> Repeated()
        {
            var kinds = new Dictionary<(string Text, double Size, double SpaceWidth, (int, long)? Mark), List<int>>();
            for (int i = 0; i < Chunks.Count; i++)
            {
                var kind = (Chunks[i].Text, Chunks[i].Size, Chunks[i].SpaceWidth, Marks[i]);
                if (!kinds.TryGetValue(kind, out List<int>? which))
                {
                    kinds[kind] = which = new List<int>(1);
                }
                which.Add(i);
            }
            var repeated = new HashSet<int>();
            var before = new int[Chunks.Count]; // for a chunk that counts, the one before it in its square of the page
            foreach (var ((_, size, spaceWidth, _), which) in kinds)
            {
                double near = Near * Math.Min(size, 4 * spaceWidth);
                double side = 4 * near;
                if (which.Count == 1 || !(size > 0 && spaceWidth > 0 && side < double.PositiveInfinity))
                {
                    continue;
                }
                var last = new Dictionary<(int Across, int Down), int>(); // in each square
                foreach (int i in which)
                {
                    double x = Chunks[i].X, y = Chunks[i].Y;
                    if (!(Math.Abs(x) < 1e9 * side && Math.Abs(y) < 1e9 * side))
                    {
                        continue;
                    }
                    bool found = false;
                    for (int p = (int)Math.Floor((x - near) / side); p <= (int)Math.Floor((x + near) / side); p++)
                    {
                        for (int q = (int)Math.Floor((y - near) / side); q <= (int)Math.Floor((y + near) / side); q++)
                        {
                            for (int k = last.GetValueOrDefault((p, q), -1); k >= 0 && !found; k = before[k])
                            {
                                double dx = x - Chunks[k].X, dy = y - Chunks[k].Y;
                                found = dx * dx + dy * dy <= near * near;
                            }
                        }
                    }
                    if (found)
                    {
                        repeated.Add(i);
                        continue;
                    }
                    var square = ((int)Math.Floor(x / side), (int)Math.Floor(y / side));
                    before[i] = last.GetValueOrDefault(square, -1);
                    last[square] = i;
                }
            }
            return repeated;
        }

        /// <summary>A chunk as it would be without text rise.</summary>
        private TextChunk OnLine(int index)
        {
            TextChunk c = Chunks[index];
            var (_, x, y, _, _) = _places[index];
            return x == 0 && y == 0 ? c : c with { X = c.X - x, Y = c.Y - y, EndX = c.EndX - x, EndY = c.EndY - y };
        }

        /// <summary>
        /// The font with a name in the resources, or <paramref name="missing"/> if it is not there;
        /// null if it cannot be read.
        /// </summary>
        internal PageFont? GetFont(PdfDictionary? resources, string name, PdfDictionary? missing)
        {
            var fonts = _reader.Resolve(resources?.Get("Font")) as PdfDictionary;
            PdfDictionary? font = _reader.Resolve(fonts?.Get(name)) as PdfDictionary ?? missing;
            return font is null ? null : Load(font);
        }

        /// <summary>The graphics state parameters that a <c>gs</c> operation names, or null.</summary>
        internal PdfDictionary? GraphicsState(PdfDictionary? resources, IReadOnlyList<PdfObject> args) =>
            _reader.Resolve(resources?.Get("ExtGState")) is PdfDictionary states && args.Count > 0 && args[^1] is PdfName name
                ? _reader.Resolve(states.Get(name.Value)) as PdfDictionary : null;

        /// <summary>The font and size that graphics state parameters may set (8.4.5).</summary>
        internal void SetFont(TextState ts, PdfDictionary? state)
        {
            if (_reader.Resolve(state?.Get("Font")) is PdfArray { Count: 2 } entry
                && _reader.Resolve(entry[0]) is PdfDictionary font && Number(_reader.Resolve(entry[1])) is double size)
            {
                ts.Font = Load(font);
                ts.Size = size;
            }
        }

        private PageFont? Load(PdfDictionary font)
        {
            if (!_fonts.TryGetValue(font, out PageFont? found))
            {
                Count(FontWork);
                try
                {
                    found = new PageFont(_reader, font, this);
                }
                catch (PdfException)
                {
                    Count(0); // fails again if the font took more than the page may
                    CountBytes(0);
                }
                _fonts[font] = found;
            }
            return found;
        }

        /// <summary>
        /// The text that a form XObject shows by itself, in reading order. The limits of a page are for all
        /// the forms that are asked for together.
        /// </summary>
        internal string FormText(PdfObject form)
        {
            Chunks.Clear();
            Marks.Clear();
            _places.Clear();
            _open.Clear();
            _actual = null;
            DrawForm(new PdfDictionary().Set("XObject", new PdfDictionary().Set("X", form)), "X", Identity);
            return Layout(Pieces().Select(piece => piece.Chunk).ToList());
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

    /// <summary>
    /// <paramref name="text"/> with the marks that were shown before it, which are on its first letter.
    /// They follow that letter, but in right-to-left text, as seen from left to right, it follows them.
    /// </summary>
    private static string Marked(List<string> before, string text)
    {
        if (before.Count == 0)
        {
            return text;
        }
        if (UnicodeText.IsRtl(text))
        {
            return string.Concat(before) + text;
        }
        int letter = char.IsSurrogatePair(text, 0) ? 2 : 1;
        return string.Concat(before.Where(other => !UnicodeText.IsMarks(other))) + text[..letter]
            + string.Concat(before.Where(UnicodeText.IsMarks)) + text[letter..];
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

    /// <summary>The length of a vector, to the last digit the same in every language, as double.Hypot is not.</summary>
    internal static double Length(double x, double y) => Math.Sqrt(x * x + y * y);

    /// <summary>A place on a line, to a millionth of a point: what starts at the same place in slanted text must not
    /// get another order by what is lost in turning it.</summary>
    private static double Along(double place) => Math.Abs(place) < 1e9 ? Math.Floor(place * 1e6 + 0.5) / 1e6 : place;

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
            double length = Length(dx, dy);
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
            double start = Along(ox * chunk.X + oy * chunk.Y);
            double end = Along(ox * chunk.EndX + oy * chunk.EndY);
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
            // Half of the larger size, as for raised text, but a large initial does not draw in the lines beside it.
            double tolerance = Math.Min(Math.Max(lineSize, item.Chunk.Size) * 0.5, Math.Min(lineSize, item.Chunk.Size));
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
            var marks = new List<string>(); // that the letter after them is under
            double? previousEnd = null;
            for (int i = 0; i < line.Count; i++)
            {
                Placed item = line[i];
                string chunkText = item.Chunk.Text;
                if (previousEnd is double prev && text.Length > 0 && text[^1] != ' ' && !chunkText.StartsWith(' ')
                    && item.Start - prev > item.Chunk.Gap
                    && !UnicodeText.IsSign(char.ConvertToUtf32(chunkText, 0)))
                {
                    text.Append(' ');
                }
                double? next = i + 1 < line.Count ? line[i + 1].Start : null;
                if ((next < item.End || text.Length == 0 && next == item.End) && UnicodeText.IsMarks(chunkText))
                {
                    marks.Add(chunkText);
                }
                else
                {
                    text.Append(Marked(marks, chunkText));
                    marks.Clear();
                }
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
