namespace PdfLib;

/// <summary>
/// A smooth blend of colors (a shading, ISO 32000-1, 8.7.4.5): see <see cref="LinearGradient"/> and
/// <see cref="RadialGradient"/>, and <see cref="Page.FillGradient"/>.
/// </summary>
/// <remarks>
/// The stops are offsets from 0 to 1 in increasing order, with colors all gray, all RGB, all CMYK, or
/// all made by one <see cref="SpotColor"/>, <see cref="LabColors"/> or <see cref="IccProfile"/>.
/// Before the first stop the first color holds, after the last the last color. With
/// <c>extend</c> (the default) the colors at the ends carry on beyond them; otherwise nothing is
/// painted there.
/// </remarks>
public abstract class Gradient : Pattern
{
    /// <summary>A color at an offset along a gradient, from 0 to 1.</summary>
    public readonly record struct Stop(double Offset, Paint Color);

    private readonly List<double> _offsets = new();
    private readonly List<double[]> _colors = new();
    private readonly ColorSpace? _space; // null for a device's
    private readonly bool _extend;

    private protected Gradient(IReadOnlyList<Stop> stops, bool extend)
    {
        if (stops.Count < 2)
        {
            throw new ArgumentException("a gradient needs at least two stops");
        }
        _space = stops[0].Color.Space;
        for (int i = 0; i < stops.Count; i++)
        {
            double offset = stops[i].Offset;
            if (!(offset is >= 0 and <= 1) || (i > 0 && !(offset > _offsets[i - 1])))
            {
                throw new ArgumentException("gradient stops have offsets from 0 to 1, in increasing order");
            }
            _offsets.Add(offset);
            _colors.Add(stops[i].Color.Components.ToArray());
        }
        if (_colors.Select(c => c.Length).Distinct().Count() != 1 || stops.Any(s => !ReferenceEquals(s.Color.Space, _space)))
        {
            throw new ArgumentException("a gradient's colors must all be gray, all RGB, all CMYK or of one color space");
        }
        if (_offsets[0] > 0)
        {
            _offsets.Insert(0, 0);
            _colors.Insert(0, _colors[0]);
        }
        if (_offsets[^1] < 1)
        {
            _offsets.Add(1);
            _colors.Add(_colors[^1]);
        }
        _extend = extend;
    }

    private protected abstract double[] Coords { get; }

    private protected abstract int ShadingType { get; }

    internal bool IsCmyk => _space?.UsesCmyk ?? _colors[0].Length == 4;

    internal bool IsGray => _space is null && _colors[0].Length == 1;

    internal override bool UsesCmyk => IsCmyk;

    /// <summary>The shading pattern dictionary (Table 76).</summary>
    internal override PdfObject ToPattern(double[]? matrix, WrittenSpaces spaces) =>
        WithMatrix(new PdfDictionary().Set("Type", new PdfName("Pattern")).Set("PatternType", 2).Set("Shading", ToDictionary(spaces)), matrix);

    private protected static void Finite(params double[] values)
    {
        if (!values.All(double.IsFinite))
        {
            throw new ArgumentException("coordinates must be finite numbers");
        }
    }

    /// <summary>
    /// The shading dictionary (Tables 78, 80, 81), its colors blended by exponential interpolation
    /// (Type 2 functions), joined by a stitching function (Type 3) when there are more than two
    /// stops (7.10).
    /// </summary>
    internal PdfDictionary ToDictionary(WrittenSpaces spaces)
    {
        var segments = new List<PdfDictionary>();
        for (int i = 0; i + 1 < _colors.Count; i++)
        {
            segments.Add(new PdfDictionary().Set("FunctionType", 2).Set("Domain", PdfArray.Of(0, 1))
                .Set("C0", ColorSpace.Reals(_colors[i])).Set("C1", ColorSpace.Reals(_colors[i + 1])).Set("N", 1));
        }
        PdfDictionary function;
        if (segments.Count == 1)
        {
            function = segments[0];
        }
        else
        {
            var encode = new PdfArray();
            foreach (var _ in segments)
            {
                encode.Add(0);
                encode.Add(1);
            }
            function = new PdfDictionary().Set("FunctionType", 3).Set("Domain", PdfArray.Of(0, 1))
                .Set("Functions", new PdfArray(segments)).Set("Bounds", ColorSpace.Reals(_offsets.Skip(1).Take(_offsets.Count - 2)))
                .Set("Encode", encode);
        }
        PdfObject space = _space is null ? ColorSpace.Device(_colors[0].Length) : spaces.Reference(_space);
        PdfBoolean ends = _extend ? PdfBoolean.True : PdfBoolean.False;
        return new PdfDictionary().Set("ShadingType", ShadingType).Set("ColorSpace", space)
            .Set("Coords", ColorSpace.Reals(Coords)).Set("Function", function).Set("Extend", PdfArray.Of(ends, ends));
    }
}

/// <summary>
/// Colors that change along the line from (x0, y0) to (x1, y1) and stay the same across it (an
/// axial shading, ISO 32000-1, 8.7.4.5.3).
/// </summary>
public sealed class LinearGradient : Gradient
{
    private readonly double[] _points;

    /// <summary>A gradient from (x0, y0) to (x1, y1) through <paramref name="stops"/>.</summary>
    public LinearGradient(double x0, double y0, double x1, double y1, IReadOnlyList<Stop> stops, bool extend = true)
        : base(stops, extend)
    {
        Finite(x0, y0, x1, y1);
        if (x0 == x1 && y0 == y1)
        {
            throw new ArgumentException("a linear gradient needs two different points");
        }
        _points = new[] { x0, y0, x1, y1 };
    }

    private protected override double[] Coords => _points;

    private protected override int ShadingType => 2;
}

/// <summary>
/// Colors that change from the circle at (x0, y0) with radius r0 to the circle at (x1, y1) with
/// radius r1 (a radial shading, ISO 32000-1, 8.7.4.5.4). With the same center and r0 = 0, color
/// spreads out evenly from the center.
/// </summary>
public sealed class RadialGradient : Gradient
{
    private readonly double[] _circles;

    /// <summary>A gradient from one circle to another through <paramref name="stops"/>.</summary>
    public RadialGradient(double x0, double y0, double r0, double x1, double y1, double r1, IReadOnlyList<Stop> stops,
        bool extend = true)
        : base(stops, extend)
    {
        Finite(x0, y0, r0, x1, y1, r1);
        if (r0 < 0 || r1 < 0 || (r0 == 0 && r1 == 0))
        {
            throw new ArgumentException("a radial gradient's radii are at least 0, and not both 0");
        }
        _circles = new[] { x0, y0, r0, x1, y1, r1 };
    }

    private protected override double[] Coords => _circles;

    private protected override int ShadingType => 3;
}
