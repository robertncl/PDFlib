namespace PdfLib;

/// <summary>
/// Builds page content streams (ISO 32000-1:2008, section 8 "Graphics" and 9.4 "Text Objects"),
/// one operator per method. Coordinates are in points with the origin at the bottom left of the
/// page. Numbers are written with <see cref="PdfReal.Format"/>, so the same calls give the same
/// bytes in every language.
/// </summary>
public sealed class ContentBuilder
{
    private readonly MemoryStream _output = new();

    /// <summary>The content stream so far.</summary>
    public byte[] Data => _output.ToArray();

    internal int Size => (int)_output.Length;

    /// <summary>Put whole operators before those from byte <paramref name="at"/> on.</summary>
    internal void Insert(int at, byte[] bytes)
    {
        int end = Size;
        _output.SetLength(end + bytes.Length);
        byte[] buffer = _output.GetBuffer();
        Buffer.BlockCopy(buffer, at, buffer, at + bytes.Length, end - at);
        Buffer.BlockCopy(bytes, 0, buffer, at, bytes.Length);
        _output.Position = _output.Length;
    }

    internal ContentBuilder Op(string op, params double[] operands)
    {
        foreach (double operand in operands)
        {
            PdfObject.WriteAscii(_output, PdfReal.Format(operand));
            _output.WriteByte((byte)' ');
        }
        PdfObject.WriteAscii(_output, op);
        _output.WriteByte((byte)'\n');
        return this;
    }

    /// <summary>Appends bytes as they are. The caller is responsible for their syntax.</summary>
    public ContentBuilder Raw(byte[] bytes)
    {
        _output.Write(bytes);
        if (bytes.Length == 0 || bytes[^1] != '\n')
        {
            _output.WriteByte((byte)'\n');
        }
        return this;
    }

    /// <summary>q</summary>
    public ContentBuilder SaveState() => Op("q");

    /// <summary>Q</summary>
    public ContentBuilder RestoreState() => Op("Q");

    /// <summary>cm</summary>
    public ContentBuilder Transform(double a, double b, double c, double d, double e, double f) => Op("cm", a, b, c, d, e, f);

    /// <summary>w</summary>
    public ContentBuilder SetLineWidth(double width) => Op("w", width);

    /// <summary>rg</summary>
    public ContentBuilder SetFillRgb(double r, double g, double b) => Op("rg", r, g, b);

    /// <summary>RG</summary>
    public ContentBuilder SetStrokeRgb(double r, double g, double b) => Op("RG", r, g, b);

    /// <summary>g</summary>
    public ContentBuilder SetFillGray(double gray) => Op("g", gray);

    /// <summary>G</summary>
    public ContentBuilder SetStrokeGray(double gray) => Op("G", gray);

    /// <summary>J: 0 butt, 1 round, 2 projecting square (Table 54).</summary>
    public ContentBuilder SetLineCap(int cap) => Op("J", cap);

    /// <summary>j: 0 miter, 1 round, 2 bevel (Table 55).</summary>
    public ContentBuilder SetLineJoin(int join) => Op("j", join);

    /// <summary>d: dashes and gaps, in turn, starting <paramref name="phase"/> into the pattern (8.4.3.6).</summary>
    public ContentBuilder SetDash(IReadOnlyList<double> lengths, double phase)
    {
        _output.WriteByte((byte)'[');
        for (int i = 0; i < lengths.Count; i++)
        {
            if (i > 0)
            {
                _output.WriteByte((byte)' ');
            }
            PdfObject.WriteAscii(_output, PdfReal.Format(lengths[i]));
        }
        PdfObject.WriteAscii(_output, "] ");
        return Op("d", phase);
    }

    /// <summary>gs: applies an ExtGState resource (8.4.5).</summary>
    public ContentBuilder SetGraphicsState(string resourceName)
    {
        new PdfName(resourceName).WriteTo(_output);
        _output.WriteByte((byte)' ');
        return Op("gs");
    }

    /// <summary>k</summary>
    public ContentBuilder SetFillCmyk(double c, double m, double y, double k) => Op("k", c, m, y, k);

    /// <summary>K</summary>
    public ContentBuilder SetStrokeCmyk(double c, double m, double y, double k) => Op("K", c, m, y, k);

    /// <summary>Sets the fill or stroke color in its device color space (8.6.8): g/G, rg/RG or k/K.</summary>
    public ContentBuilder SetPaint(Paint paint, bool stroke)
    {
        if (paint.Space is not null)
        {
            throw new ArgumentException("a color of a ColorSpace needs the name of its resource: see SetFillColor", nameof(paint));
        }
        IReadOnlyList<double> v = paint.Components;
        return v.Count switch
        {
            1 => stroke ? SetStrokeGray(v[0]) : SetFillGray(v[0]),
            3 => stroke ? SetStrokeRgb(v[0], v[1], v[2]) : SetFillRgb(v[0], v[1], v[2]),
            _ => stroke ? SetStrokeCmyk(v[0], v[1], v[2], v[3]) : SetFillCmyk(v[0], v[1], v[2], v[3]),
        };
    }

    /// <summary>Fills with a color of a ColorSpace resource (8.6.8): <c>/name cs c1 … cn scn</c>.</summary>
    public ContentBuilder SetFillColor(string resourceName, params double[] components) =>
        SetColor(resourceName, "cs", "scn", components);

    /// <summary>Strokes with a color of a ColorSpace resource (8.6.8): <c>/name CS c1 … cn SCN</c>.</summary>
    public ContentBuilder SetStrokeColor(string resourceName, params double[] components) =>
        SetColor(resourceName, "CS", "SCN", components);

    private ContentBuilder SetColor(string resourceName, string space, string color, double[] components)
    {
        new PdfName(resourceName).WriteTo(_output);
        _output.WriteByte((byte)' ');
        return Op(space).Op(color, components);
    }

    /// <summary>f*</summary>
    public ContentBuilder FillEvenOdd() => Op("f*");

    /// <summary>B*</summary>
    public ContentBuilder FillAndStrokeEvenOdd() => Op("B*");

    /// <summary>n: ends the path without painting it (after a clip).</summary>
    public ContentBuilder EndPath() => Op("n");

    /// <summary>W or W*: intersects the clipping path with the current path (8.5.4).</summary>
    public ContentBuilder Clip(bool evenOdd = false) => Op(evenOdd ? "W*" : "W");

    /// <summary>m</summary>
    public ContentBuilder MoveTo(double x, double y) => Op("m", x, y);

    /// <summary>l</summary>
    public ContentBuilder LineTo(double x, double y) => Op("l", x, y);

    /// <summary>c</summary>
    public ContentBuilder CurveTo(double x1, double y1, double x2, double y2, double x3, double y3) =>
        Op("c", x1, y1, x2, y2, x3, y3);

    /// <summary>h</summary>
    public ContentBuilder ClosePath() => Op("h");

    /// <summary>re</summary>
    public ContentBuilder Rectangle(double x, double y, double width, double height) => Op("re", x, y, width, height);

    /// <summary>S</summary>
    public ContentBuilder Stroke() => Op("S");

    /// <summary>f</summary>
    public ContentBuilder Fill() => Op("f");

    /// <summary>B</summary>
    public ContentBuilder FillAndStroke() => Op("B");

    /// <summary>BT</summary>
    public ContentBuilder BeginText() => Op("BT");

    /// <summary>ET</summary>
    public ContentBuilder EndText() => Op("ET");

    /// <summary>Tf</summary>
    public ContentBuilder SetFont(string resourceName, double size)
    {
        new PdfName(resourceName).WriteTo(_output);
        _output.WriteByte((byte)' ');
        return Op("Tf", size);
    }

    /// <summary>TL</summary>
    public ContentBuilder SetLeading(double leading) => Op("TL", leading);

    /// <summary>Tm</summary>
    public ContentBuilder SetTextMatrix(double a, double b, double c, double d, double e, double f) => Op("Tm", a, b, c, d, e, f);

    /// <summary>Td</summary>
    public ContentBuilder MoveText(double tx, double ty) => Op("Td", tx, ty);

    /// <summary>T*</summary>
    public ContentBuilder NextLine() => Op("T*");

    /// <summary>Tj: shows already-encoded character codes (see <see cref="StandardFont.Encode"/>).</summary>
    public ContentBuilder ShowText(byte[] codes)
    {
        new PdfString(codes).WriteTo(_output);
        _output.WriteByte((byte)' ');
        return Op("Tj");
    }

    /// <summary>
    /// Shows runs of codes (<c>byte[]</c>) with position adjustments (<c>int</c> or <c>long</c>, in thousandths
    /// of the font size) between them (TJ, 9.4.3); one run alone is shown with Tj.
    /// </summary>
    public ContentBuilder ShowKerned(IReadOnlyList<object> parts)
    {
        if (parts.Count == 1)
        {
            return ShowText((byte[])parts[0]);
        }
        _output.WriteByte((byte)'[');
        for (int i = 0; i < parts.Count; i++)
        {
            if (i > 0)
            {
                _output.WriteByte((byte)' ');
            }
            if (parts[i] is byte[] codes)
            {
                new PdfString(codes).WriteTo(_output);
            }
            else
            {
                PdfObject.WriteAscii(_output, PdfReal.Format(parts[i] is long wide ? wide : (int)parts[i]));
            }
        }
        _output.WriteByte((byte)']');
        _output.WriteByte((byte)' ');
        return Op("TJ");
    }

    /// <summary>Raises the text that follows above the baseline (9.3.7).</summary>
    public ContentBuilder SetTextRise(double rise)
    {
        PdfObject.WriteAscii(_output, PdfReal.Format(rise) + " ");
        return Op("Ts");
    }

    /// <summary>
    /// Begins a marked-content sequence that stands for <paramref name="text"/>, whatever its glyphs
    /// map to (ActualText, 14.9.4): <c>/Span &lt;&lt;/ActualText (...)&gt;&gt; BDC</c>.
    /// </summary>
    public ContentBuilder BeginActualText(string text)
    {
        PdfObject.WriteAscii(_output, "/Span <</ActualText ");
        PdfString.Text(text).WriteTo(_output);
        PdfObject.WriteAscii(_output, ">> ");
        return Op("BDC");
    }

    /// <summary>Begins a marked-content sequence (14.6): <c>/tag BMC</c>.</summary>
    public ContentBuilder BeginMarkedContent(string tag)
    {
        new PdfName(tag).WriteTo(_output);
        _output.WriteByte((byte)' ');
        return Op("BMC");
    }

    /// <summary>
    /// Begins a marked-content sequence with a marked-content identifier, for the structure tree:
    /// <c>/tag &lt;&lt;/MCID n&gt;&gt; BDC</c>.
    /// </summary>
    public ContentBuilder BeginMarkedContent(string tag, int mcid)
    {
        if (mcid < 0)
        {
            throw new ArgumentException("an MCID is a non-negative whole number", nameof(mcid));
        }
        new PdfName(tag).WriteTo(_output);
        PdfObject.WriteAscii(_output, $" <</MCID {mcid}>> ");
        return Op("BDC");
    }

    /// <summary>
    /// Begins a marked-content sequence with a property list from the Properties resources, such
    /// as a layer's (8.11.3.2): <c>/tag /properties BDC</c>.
    /// </summary>
    public ContentBuilder BeginMarkedContent(string tag, string properties)
    {
        new PdfName(tag).WriteTo(_output);
        _output.WriteByte((byte)' ');
        new PdfName(properties).WriteTo(_output);
        _output.WriteByte((byte)' ');
        return Op("BDC");
    }

    /// <summary>Ends a marked-content sequence: <c>EMC</c>.</summary>
    public ContentBuilder EndMarkedContent() => Op("EMC");

    /// <summary>Fills with a Pattern resource (8.7.3.2): <c>/Pattern cs /name scn</c>.</summary>
    public ContentBuilder SetFillPattern(string resourceName) => SetPattern(resourceName, "cs", "scn");

    /// <summary>Strokes with a Pattern resource (8.7.3.2): <c>/Pattern CS /name SCN</c>.</summary>
    public ContentBuilder SetStrokePattern(string resourceName) => SetPattern(resourceName, "CS", "SCN");

    private ContentBuilder SetPattern(string resourceName, string space, string color)
    {
        PdfObject.WriteAscii(_output, "/Pattern ");
        Op(space);
        new PdfName(resourceName).WriteTo(_output);
        _output.WriteByte((byte)' ');
        return Op(color);
    }

    /// <summary>Paints a Shading resource across the clipping region (8.7.4.2): <c>sh</c>.</summary>
    public ContentBuilder PaintShading(string resourceName)
    {
        new PdfName(resourceName).WriteTo(_output);
        _output.WriteByte((byte)' ');
        return Op("sh");
    }

    /// <summary>Do</summary>
    public ContentBuilder DrawXObject(string resourceName)
    {
        new PdfName(resourceName).WriteTo(_output);
        _output.WriteByte((byte)' ');
        return Op("Do");
    }
}
