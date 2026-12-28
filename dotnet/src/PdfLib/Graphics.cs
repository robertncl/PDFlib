namespace PdfLib;

/// <summary>
/// A color to draw with: gray, RGB or CMYK of a device (ISO 32000-1:2008, 8.6.4), with components
/// from 0 to 1, or a color made by a <see cref="SpotColor"/>, <see cref="LabColors"/> or an
/// <see cref="IccProfile"/>. A <see cref="Color"/> converts to an RGB paint.
/// </summary>
public readonly struct Paint : IEquatable<Paint>
{
    private readonly double[]? _components;

    private Paint(params double[] components)
    {
        foreach (double v in components)
        {
            if (!(v is >= 0 and <= 1))
            {
                throw new ArgumentException($"color components are numbers from 0 to 1, got {v}");
            }
        }
        _components = components;
        Space = null;
    }

    internal Paint(ColorSpace space, params double[] components)
    {
        _components = components;
        Space = space;
    }

    /// <summary>The color space that made this color, or null for gray, RGB or CMYK of a device.</summary>
    public ColorSpace? Space { get; }

    /// <summary>The components: one for gray, three for RGB, four for CMYK; for a color of a <see cref="Space"/>, those it has there.</summary>
    public IReadOnlyList<double> Components => _components ?? new[] { 0.0 };

    /// <summary>A shade of gray, from 0 (black) to 1 (white).</summary>
    public static Paint Gray(double gray) => new(gray);

    /// <summary>An RGB color.</summary>
    public static Paint Rgb(double red, double green, double blue) => new(red, green, blue);

    /// <summary>A CMYK color: cyan, magenta, yellow and black.</summary>
    public static Paint Cmyk(double cyan, double magenta, double yellow, double black) =>
        new(cyan, magenta, yellow, black);

    /// <summary>The RGB paint of <paramref name="color"/>.</summary>
    public static implicit operator Paint(Color color) => new(color.Red, color.Green, color.Blue);

    /// <summary>Whether this is a CMYK color.</summary>
    public bool IsCmyk => Space is null && Components.Count == 4;

    /// <summary>Whether this is, or stands for, a CMYK color of a device.</summary>
    internal bool UsesCmyk => Space?.UsesCmyk ?? IsCmyk;

    /// <inheritdoc/>
    public bool Equals(Paint other) => ReferenceEquals(Space, other.Space) && Components.SequenceEqual(other.Components);

    /// <inheritdoc/>
    public override bool Equals(object? obj) => obj is Paint p && Equals(p);

    /// <inheritdoc/>
    public override int GetHashCode()
    {
        var hash = new HashCode();
        foreach (double v in Components)
        {
            hash.Add(v);
        }
        return hash.ToHashCode();
    }

    /// <inheritdoc/>
    public override string ToString() => $"{Space?.ToString() ?? "Paint"} ({string.Join(", ", Components)})";

    /// <summary>Equality of components and space.</summary>
    public static bool operator ==(Paint a, Paint b) => a.Equals(b);

    /// <summary>Inequality of components or space.</summary>
    public static bool operator !=(Paint a, Paint b) => !a.Equals(b);
}

/// <summary>How the open ends of lines look (Table 54).</summary>
public enum LineCap
{
    /// <summary>Squared off at the end.</summary>
    Butt,

    /// <summary>A semicircle past the end.</summary>
    Round,

    /// <summary>Squared off half the line width past the end.</summary>
    Square,
}

/// <summary>How corners look (Table 55).</summary>
public enum LineJoin
{
    /// <summary>Sharp corners.</summary>
    Miter,

    /// <summary>Rounded corners.</summary>
    Round,

    /// <summary>Cut-off corners.</summary>
    Bevel,
}

/// <summary>
/// How <see cref="Page.DrawShape"/> and the other shape methods paint: the outline's color, width,
/// dash pattern, caps and joins, and the fill (8.4.3 and 8.5.3). By default the outline is black, 1
/// point wide and solid, and there is no fill.
/// </summary>
public sealed class ShapeStyle
{
    private readonly double _lineWidth = 1;
    private readonly double[]? _dash;
    private readonly double _dashPhase;

    /// <summary>The outline's color, or null for no outline.</summary>
    public Paint? Stroke { get; init; } = Color.Black;

    /// <summary>The fill color, or null for no fill.</summary>
    public Paint? Fill { get; init; }

    /// <summary>
    /// A pattern (a <see cref="TilingPattern"/> or a gradient, 8.7.3) to stroke the outline with;
    /// if set, it is used in place of <see cref="Stroke"/>.
    /// </summary>
    public Pattern? StrokePattern { get; init; }

    /// <summary>A pattern to fill with; if set, it is used in place of <see cref="Fill"/>.</summary>
    public Pattern? FillPattern { get; init; }

    /// <summary>The outline's pattern or color, or null.</summary>
    internal object? StrokeValue => StrokePattern ?? (object?)Stroke;

    /// <summary>The fill's pattern or color, or null.</summary>
    internal object? FillValue => FillPattern ?? (object?)Fill;

    /// <summary>The outline's width in points.</summary>
    public double LineWidth
    {
        get => _lineWidth;
        init => _lineWidth = double.IsFinite(value) && value >= 0
            ? value
            : throw new ArgumentException("line width must be a finite number, at least 0");
    }

    /// <summary>A dash pattern: lengths of dashes and gaps, in turn, such as <c>new[] { 3.0, 2 }</c>.</summary>
    public IReadOnlyList<double>? Dash
    {
        get => _dash;
        init
        {
            if (value is not null && (value.Any(v => !(double.IsFinite(v) && v >= 0)) || value.Count > 0 && value.Sum() == 0))
            {
                throw new ArgumentException("a dash pattern is lengths of at least 0, not all 0");
            }
            _dash = value?.ToArray();
        }
    }

    /// <summary>How far into the dash pattern the line starts.</summary>
    public double DashPhase
    {
        get => _dashPhase;
        init => _dashPhase = double.IsFinite(value) ? value : throw new ArgumentException("the dash phase must be a finite number");
    }

    /// <summary>The line cap, or null to leave it as it is (butt).</summary>
    public LineCap? Cap { get; init; }

    /// <summary>The line join, or null to leave it as it is (miter).</summary>
    public LineJoin? Join { get; init; }

    /// <summary>
    /// Whether areas where subpaths overlap an even number of times are left unfilled (8.5.3.3.3);
    /// otherwise the nonzero winding rule decides.
    /// </summary>
    public bool EvenOdd { get; init; }

    internal bool HasStrokeOptions => _dash is not null || Cap is not null || Join is not null;

    /// <summary>Sets the line width, dash pattern, cap and join (those given).</summary>
    internal void ApplyStroke(ContentBuilder c)
    {
        c.SetLineWidth(_lineWidth);
        if (_dash is not null)
        {
            c.SetDash(_dash, _dashPhase);
        }
        if (Cap is { } cap)
        {
            c.SetLineCap((int)cap);
        }
        if (Join is { } join)
        {
            c.SetLineJoin((int)join);
        }
    }
}

/// <summary>
/// A path to draw or to clip with (8.5): subpaths of lines and Bézier curves.
/// <see cref="Page.DrawShape"/> strokes or fills it; <see cref="Page.Clip"/> limits later drawing to
/// it. Each method returns the shape, so calls can be chained. Ellipses are four Bézier curves,
/// with control points at 4(√2 − 1)/3 of each radius from the ends.
/// </summary>
public sealed class Shape
{
    private static readonly double Kappa = 4 * (Math.Sqrt(2) - 1) / 3;

    private readonly List<(string Op, double[] Operands)> _ops = new();
    private bool _open; // whether a subpath has a current point

    /// <summary>Whether the shape has no subpaths yet.</summary>
    public bool IsEmpty => _ops.Count == 0;

    private Shape Add(string op, params double[] operands)
    {
        Finite(operands);
        _ops.Add((op, operands));
        return this;
    }

    private static void Finite(params double[] values)
    {
        if (values.Any(v => !double.IsFinite(v)))
        {
            throw new ArgumentException("coordinates must be finite numbers");
        }
    }

    private void NeedPoint()
    {
        if (!_open)
        {
            throw new InvalidOperationException("start the subpath with MoveTo first");
        }
    }

    /// <summary>Starts a new subpath at (x, y).</summary>
    public Shape MoveTo(double x, double y)
    {
        _open = true;
        return Add("m", x, y);
    }

    /// <summary>A straight line from the current point to (x, y).</summary>
    public Shape LineTo(double x, double y)
    {
        NeedPoint();
        return Add("l", x, y);
    }

    /// <summary>A cubic Bézier curve to (x3, y3), with control points (x1, y1) and (x2, y2).</summary>
    public Shape CurveTo(double x1, double y1, double x2, double y2, double x3, double y3)
    {
        NeedPoint();
        return Add("c", x1, y1, x2, y2, x3, y3);
    }

    /// <summary>Closes the current subpath with a line back to its start.</summary>
    public Shape Close()
    {
        NeedPoint();
        _open = false;
        return Add("h");
    }

    /// <summary>
    /// A rectangle with its lower-left corner at (x, y), as a closed subpath, its corners rounded
    /// with <paramref name="radius"/> (at most half the shorter side).
    /// </summary>
    public Shape Rect(double x, double y, double width, double height, double radius = 0)
    {
        Finite(x, y, width, height, radius);
        if (radius < 0)
        {
            throw new ArgumentException("a corner radius cannot be negative");
        }
        double r = Math.Min(radius, Math.Min(Math.Abs(width) / 2, Math.Abs(height) / 2));
        if (r == 0)
        {
            _open = false;
            return Add("re", x, y, width, height);
        }
        double x1 = Math.Min(x, x + width), y1 = Math.Min(y, y + height);
        double x2 = Math.Max(x, x + width), y2 = Math.Max(y, y + height);
        double k = r * Kappa;
        MoveTo(x1 + r, y1);
        LineTo(x2 - r, y1).CurveTo(x2 - r + k, y1, x2, y1 + r - k, x2, y1 + r);
        LineTo(x2, y2 - r).CurveTo(x2, y2 - r + k, x2 - r + k, y2, x2 - r, y2);
        LineTo(x1 + r, y2).CurveTo(x1 + r - k, y2, x1, y2 - r + k, x1, y2 - r);
        LineTo(x1, y1 + r).CurveTo(x1, y1 + r - k, x1 + r - k, y1, x1 + r, y1);
        return Close();
    }

    /// <summary>The ellipse that fits the rectangle with its lower-left corner at (x, y), as a closed subpath.</summary>
    public Shape Ellipse(double x, double y, double width, double height)
    {
        Finite(x, y, width, height);
        double rx = width / 2, ry = height / 2;
        double cx = x + rx, cy = y + ry;
        double kx = rx * Kappa, ky = ry * Kappa;
        MoveTo(cx + rx, cy);
        CurveTo(cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry);
        CurveTo(cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy);
        CurveTo(cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry);
        CurveTo(cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy);
        return Close();
    }

    /// <summary>A circle centered at (x, y), as a closed subpath.</summary>
    public Shape Circle(double x, double y, double radius)
    {
        if (radius < 0)
        {
            throw new ArgumentException("a radius cannot be negative");
        }
        return Ellipse(x - radius, y - radius, 2 * radius, 2 * radius);
    }

    /// <summary>The closed polygon through the points <c>x0, y0, x1, y1, ...</c>.</summary>
    public Shape Polygon(params double[] xy) => Points(xy).Close();

    /// <summary>Straight lines through the points <c>x0, y0, x1, y1, ...</c>, not closed.</summary>
    public Shape Polyline(params double[] xy) => Points(xy);

    private Shape Points(double[] xy)
    {
        if (xy.Length < 4 || xy.Length % 2 != 0)
        {
            throw new ArgumentException("a polygon or polyline needs at least two points, as x, y pairs");
        }
        MoveTo(xy[0], xy[1]);
        for (int i = 2; i < xy.Length; i += 2)
        {
            LineTo(xy[i], xy[i + 1]);
        }
        return this;
    }

    /// <summary>Appends the path construction operators to <paramref name="c"/>.</summary>
    internal void WriteTo(ContentBuilder c)
    {
        foreach (var (op, operands) in _ops)
        {
            c.Op(op, operands);
        }
    }
}

/// <summary>
/// Drawing on a page with a changed graphics state (opacity, transformation or clipping), or in a
/// layer, until <see cref="Dispose"/>, which restores the state before it or ends the layer. Use it
/// in a <c>using</c> statement. Scopes on one page close in the reverse order they were opened.
/// </summary>
public sealed class GraphicsScope : IDisposable
{
    private readonly Page _page;
    private readonly bool _marking; // whether marked content was open when the layer began
    private bool _open = true;

    /// <summary>The transformation it applies, or null.</summary>
    internal double[]? Matrix { get; }

    /// <summary>The layer drawn in, or null if this scope is not a layer: then it restores the state (Q) rather than ending optional content (EMC).</summary>
    internal Layer? Layer { get; }

    internal GraphicsScope(Page page, Layer? layer = null, double[]? matrix = null)
    {
        _page = page;
        Layer = layer;
        Matrix = matrix;
        _marking = page.Marking;
        page.Scopes.Add(this);
    }

    /// <summary>Restores the graphics state from before the scope, or ends the layer.</summary>
    public void Dispose()
    {
        if (!_open)
        {
            return;
        }
        if (_page.Scopes[^1] != this)
        {
            throw new InvalidOperationException("close the graphics scopes opened after this one first");
        }
        if (Layer is not null && _page.Marking && !_marking)
        {
            throw new InvalidOperationException("close the marked content opened in the layer first");
        }
        _open = false;
        _page.Scopes.RemoveAt(_page.Scopes.Count - 1);
        if (Layer is not null)
        {
            _page.Content.EndMarkedContent();
        }
        else
        {
            _page.Content.RestoreState();
        }
    }
}

/// <summary>
/// How what is drawn mixes with what is under it (ISO 32000-1, 11.3.5, Tables 136 and 137): see
/// <see cref="Page.Blend"/>. Each name is the mode's name in PDF.
/// </summary>
public enum BlendMode
{
    /// <summary>The color drawn replaces the color under it.</summary>
    Normal,

    /// <summary>Multiplies the colors: never lighter, black stays black, white changes nothing.</summary>
    Multiply,

    /// <summary>Multiplies the complements: never darker, white stays white, black changes nothing.</summary>
    Screen,

    /// <summary>Multiply or screen, by the color under it.</summary>
    Overlay,

    /// <summary>The darker of the two, component by component.</summary>
    Darken,

    /// <summary>The lighter of the two, component by component.</summary>
    Lighten,

    /// <summary>Brightens the color under it to reflect the color drawn.</summary>
    ColorDodge,

    /// <summary>Darkens the color under it to reflect the color drawn.</summary>
    ColorBurn,

    /// <summary>Multiply or screen, by the color drawn.</summary>
    HardLight,

    /// <summary>A softer hard light: darkens or lightens, by the color drawn.</summary>
    SoftLight,

    /// <summary>The difference of the two, darker subtracted from lighter.</summary>
    Difference,

    /// <summary>Like difference, with lower contrast.</summary>
    Exclusion,

    /// <summary>The hue of the color drawn, with the saturation and luminosity under it.</summary>
    Hue,

    /// <summary>The saturation of the color drawn, with the hue and luminosity under it.</summary>
    Saturation,

    /// <summary>The hue and saturation of the color drawn, with the luminosity under it.</summary>
    Color,

    /// <summary>The luminosity of the color drawn, with the hue and saturation under it.</summary>
    Luminosity,
}
