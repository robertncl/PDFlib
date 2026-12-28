namespace PdfLib;

/// <summary>
/// What a shape can be stroked or filled with in place of a color (ISO 32000-1, 8.7): a
/// <see cref="TilingPattern"/> or a gradient. Its coordinates are those in force where it is used,
/// like the shape's. Use it with <see cref="ShapeStyle.StrokePattern"/> and
/// <see cref="ShapeStyle.FillPattern"/>.
/// </summary>
public abstract class Pattern
{
    private protected Pattern()
    {
    }

    internal abstract bool UsesCmyk { get; }

    /// <summary>The pattern object, mapped to the page by <paramref name="matrix"/> (null for none).</summary>
    internal abstract PdfObject ToPattern(double[]? matrix, WrittenSpaces spaces);

    private protected static PdfDictionary WithMatrix(PdfDictionary d, double[]? matrix)
    {
        if (matrix is not null)
        {
            d.Set("Matrix", PdfArray.Of(matrix[0], matrix[1], matrix[2], matrix[3], matrix[4], matrix[5]));
        }
        return d;
    }
}

/// <summary>
/// A cell <c>width</c> by <c>height</c> points, repeated every <c>xStep</c> points across and
/// <c>yStep</c> up (the cell's size by default), in rows and columns from the origin (a colored
/// tiling pattern, ISO 32000-1 8.7.3.3). Draw the cell with <see cref="Fill"/> and
/// <see cref="Stroke(Shape, Paint, double)"/>, in its own coordinates from (0, 0).
/// </summary>
/// <example><code>
/// var checks = new TilingPattern(20, 20).Fill(new Shape().Rect(0, 0, 10, 10).Rect(10, 10, 10, 10), Paint.Gray(0.8));
/// page.DrawRect(72, 600, 200, 100, new ShapeStyle { Stroke = null, FillPattern = checks });
/// </code></example>
public sealed class TilingPattern : Pattern
{
    private readonly double _width;
    private readonly double _height;
    private readonly double _xStep;
    private readonly double _yStep;
    private readonly ContentBuilder _content = new();
    private readonly UsedSpaces _spaces = new();
    private bool _cmyk;

    /// <summary>Makes an empty cell; <paramref name="xStep"/> and <paramref name="yStep"/> default to its size.</summary>
    public TilingPattern(double width, double height, double? xStep = null, double? yStep = null)
    {
        _width = width;
        _height = height;
        _xStep = xStep ?? width;
        _yStep = yStep ?? height;
        if (new[] { _width, _height, _xStep, _yStep }.Any(v => !(double.IsFinite(v) && v > 0)))
        {
            throw new ArgumentException("a tiling pattern's size and steps are finite numbers above 0");
        }
    }

    internal override bool UsesCmyk => _cmyk;

    private void SetPaint(Paint color, bool stroke) => _cmyk |= _spaces.SetPaint(_content, color, stroke);

    /// <summary>Fills <paramref name="shape"/> in the cell with <paramref name="color"/>.</summary>
    public TilingPattern Fill(Shape shape, Paint color, bool evenOdd = false)
    {
        if (shape is null || shape.IsEmpty)
        {
            throw new ArgumentException("Fill needs a Shape with at least one subpath", nameof(shape));
        }
        _content.SaveState();
        SetPaint(color, false);
        shape.WriteTo(_content);
        if (evenOdd)
        {
            _content.FillEvenOdd();
        }
        else
        {
            _content.Fill();
        }
        _content.RestoreState();
        return this;
    }

    /// <summary>Strokes <paramref name="shape"/> in the cell with <paramref name="color"/>, <paramref name="lineWidth"/> points wide.</summary>
    public TilingPattern Stroke(Shape shape, Paint color, double lineWidth = 1) =>
        Stroke(shape, new ShapeStyle { Stroke = color, LineWidth = lineWidth });

    /// <summary>Strokes <paramref name="shape"/> in the cell with the style's outline color, width, dash, cap and join.</summary>
    public TilingPattern Stroke(Shape shape, ShapeStyle style)
    {
        if (shape is null || shape.IsEmpty)
        {
            throw new ArgumentException("Stroke needs a Shape with at least one subpath", nameof(shape));
        }
        if (style.Stroke is not { } color)
        {
            throw new ArgumentException("the style needs an outline color", nameof(style));
        }
        _content.SaveState();
        style.ApplyStroke(_content);
        SetPaint(color, true);
        shape.WriteTo(_content);
        _content.Stroke();
        _content.RestoreState();
        return this;
    }

    /// <summary>The pattern stream (Table 75), added to the document.</summary>
    internal override PdfObject ToPattern(double[]? matrix, WrittenSpaces spaces)
    {
        byte[] data = _content.Data;
        if (data.Length == 0)
        {
            throw new InvalidOperationException("a tiling pattern needs something drawn in its cell");
        }
        var d = new PdfDictionary().Set("Type", new PdfName("Pattern")).Set("PatternType", 1).Set("PaintType", 1)
            .Set("TilingType", 1).Set("BBox", PdfArray.Of(0, 0, _width, _height)).Set("XStep", _xStep).Set("YStep", _yStep)
            .Set("Resources", new PdfDictionary());
        if (_spaces.Names.Count > 0)
        {
            d.Set("Resources", new PdfDictionary().Set("ColorSpace", spaces.Resources(_spaces)));
        }
        return spaces.Add(new PdfStream(data, WithMatrix(d, matrix)));
    }
}
