using System.Text;

namespace PdfLib;

/// <summary>
/// A color space that is not a device's own (ISO 32000-1:2008, 8.6): a <see cref="SpotColor"/>,
/// <see cref="LabColors"/> or an <see cref="IccProfile"/>. Each makes colors, which go wherever a
/// <see cref="Paint"/> does: text, shapes, lines, gradients and the cells of tiling patterns.
/// </summary>
/// <remarks>
/// Make one object for each ink, white point or profile and use it throughout a document: it is
/// written once, however many pages use it.
/// </remarks>
public abstract class ColorSpace
{
    private protected ColorSpace()
    {
    }

    /// <summary>Whether its colors end up as CMYK of an unknown device, which PDF/A with an sRGB intent forbids.</summary>
    internal virtual bool UsesCmyk => false;

    /// <summary>The components of paper without ink.</summary>
    internal abstract double[] White { get; }

    internal abstract PdfObject ToObject(WrittenSpaces spaces);

    internal static PdfArray Reals(IEnumerable<double> values) => new(values.Select(v => (object?)new PdfReal(v)));

    internal static PdfName Device(int components) => new(components switch
    {
        1 => "DeviceGray",
        3 => "DeviceRGB",
        _ => "DeviceCMYK",
    });

    internal static double[] DeviceWhite(int components) => Enumerable.Repeat(components == 4 ? 0.0 : 1.0, components).ToArray();
}

/// <summary>
/// An ink of its own on the press, such as a PANTONE color, varnish or white (a Separation color
/// space, ISO 32000-1:2008, 8.6.6.4).
/// </summary>
/// <example><code>
/// var red = new SpotColor("PANTONE 185 C", Paint.Cmyk(0, 0.91, 0.76, 0));
/// page.DrawText("Sale", 72, 700, color: red.Tint());
/// page.DrawRect(72, 600, 200, 50, fill: red.Tint(0.3), noStroke: true);
/// </code></example>
public sealed class SpotColor : ColorSpace
{
    /// <summary>An ink called <paramref name="name"/>, as the printer knows it.</summary>
    /// <param name="name">The ink's name. <c>All</c> paints with every ink, for registration marks.</param>
    /// <param name="look">
    /// The color that stands for the full ink on screens and on printers without it: gray, RGB, CMYK, or a
    /// color made by <see cref="LabColors"/> or an <see cref="IccProfile"/>.
    /// </param>
    public SpotColor(string name, Paint look)
    {
        if (string.IsNullOrEmpty(name) || name.Contains('\0'))
        {
            throw new ArgumentException("a spot color needs the name of its ink", nameof(name));
        }
        if (name == "None")
        {
            throw new ArgumentException("the ink None never shows; give the spot color another name", nameof(name));
        }
        if (look.Space is SpotColor)
        {
            throw new ArgumentException("a spot color cannot look like another spot color; give a gray, RGB, CMYK, Lab or ICC color",
                nameof(look));
        }
        Name = name;
        Look = look;
    }

    /// <summary>The ink's name.</summary>
    public string Name { get; }

    /// <summary>The color that stands for the full ink.</summary>
    public Paint Look { get; }

    /// <summary>The ink at <paramref name="amount"/>, from 0 (none) to 1 (full).</summary>
    public Paint Tint(double amount = 1)
    {
        if (!(amount is >= 0 and <= 1))
        {
            throw new ArgumentException($"a tint is a number from 0 to 1, got {amount}", nameof(amount));
        }
        return new Paint(this, amount);
    }

    internal override bool UsesCmyk => Look.UsesCmyk;

    internal override double[] White => new[] { 0.0 };

    internal override PdfObject ToObject(WrittenSpaces spaces)
    {
        PdfObject space = Look.Space is { } own ? spaces.Reference(own) : Device(Look.Components.Count);
        PdfDictionary tint = new PdfDictionary().Set("FunctionType", 2).Set("Domain", PdfArray.Of(0, 1))
            .Set("C0", Reals(Look.Space?.White ?? DeviceWhite(Look.Components.Count))).Set("C1", Reals(Look.Components)).Set("N", 1);
        return PdfArray.Of(new PdfName("Separation"), new PdfName(Name), space, tint);
    }

    /// <inheritdoc/>
    public override string ToString() => $"SpotColor({Name}, {Look})";
}

/// <summary>Colors as the eye sees them, on any device (CIE 1976 L*a*b*, ISO 32000-1:2008, 8.6.5.4).</summary>
public sealed class LabColors : ColorSpace
{
    private readonly double _x;
    private readonly double _z;

    /// <summary>
    /// Colors for the white point whose XYZ is (<paramref name="x"/>, 1, <paramref name="z"/>); the default,
    /// D50, is the one that print and ICC profiles use.
    /// </summary>
    public LabColors(double x = 0.9642, double z = 0.8249)
    {
        if (!(x > 0 && z > 0) || double.IsInfinity(x) || double.IsInfinity(z))
        {
            throw new ArgumentException("a white point's X and Z are numbers above 0");
        }
        _x = x;
        _z = z;
    }

    /// <summary>
    /// The color of <paramref name="lightness"/> from 0 (black) to 100 (white), from green (-128) to red (127)
    /// by <paramref name="a"/>, and from blue (-128) to yellow (127) by <paramref name="b"/>.
    /// </summary>
    public Paint Color(double lightness, double a, double b)
    {
        if (!(lightness is >= 0 and <= 100 && a is >= -128 and <= 127 && b is >= -128 and <= 127))
        {
            throw new ArgumentException(
                $"a Lab color is a lightness from 0 to 100 and a and b from -128 to 127, got {lightness}, {a}, {b}");
        }
        return new Paint(this, lightness, a, b);
    }

    internal override double[] White => new[] { 100.0, 0, 0 };

    internal override PdfObject ToObject(WrittenSpaces spaces) => PdfArray.Of(new PdfName("Lab"),
        new PdfDictionary().Set("WhitePoint", Reals(new[] { _x, 1, _z })).Set("Range", PdfArray.Of(-128, 127, -128, 127)));

    /// <inheritdoc/>
    public override string ToString() => $"LabColors({_x}, 1, {_z})";
}

/// <summary>
/// Colors of the device or the standard space that an ICC profile describes (ISO 32000-1:2008,
/// 8.6.5.5). The profile is embedded in the document. Profiles for gray, RGB and CMYK are supported,
/// up to version 4.
/// </summary>
public sealed class IccProfile : ColorSpace
{
    private readonly byte[] _data;

    /// <summary>The profile in <paramref name="data"/>, as in an <c>.icc</c> or <c>.icm</c> file.</summary>
    public IccProfile(byte[] data)
    {
        // The header (ICC.1:2010, 7.2): the size of the profile, its version, class, color space and signature.
        if (data.Length < 128 || Text(data, 36) != "acsp")
        {
            throw new ArgumentException("not an ICC profile", nameof(data));
        }
        long size = (long)data[0] << 24 | (long)data[1] << 16 | (long)data[2] << 8 | data[3];
        if (size < 128 || size > data.Length)
        {
            throw new ArgumentException($"the ICC profile is cut short: it has {data.Length} of {size} bytes", nameof(data));
        }
        if (data[8] > 4)
        {
            throw new ArgumentException($"PDF supports ICC profiles up to version 4, not {data[8]}", nameof(data));
        }
        if (Text(data, 12) is not ("scnr" or "mntr" or "prtr" or "spac")) // what 8.6.5.5 allows: input, display, output, color space
        {
            throw new ArgumentException("the ICC profile is not for a device or a color space", nameof(data));
        }
        Components = Text(data, 16) switch
        {
            "GRAY" => 1,
            "RGB " => 3,
            "CMYK" => 4,
            _ => throw new ArgumentException("the ICC profile is not for gray, RGB or CMYK", nameof(data)),
        };
        _data = data[..(int)size];
    }

    /// <summary>The profile in a file.</summary>
    public static IccProfile Open(string path) => new(File.ReadAllBytes(path));

    private static string Text(byte[] data, int at) => Encoding.Latin1.GetString(data, at, 4);

    /// <summary>How many numbers a color has: 1 for gray, 3 for RGB and 4 for CMYK.</summary>
    public int Components { get; }

    /// <summary>The color with these components, each from 0 to 1.</summary>
    public Paint Color(params double[] components)
    {
        if (components.Length != Components || !components.All(c => c is >= 0 and <= 1))
        {
            throw new ArgumentException(
                $"a color of this ICC profile is {Components} numbers from 0 to 1, got {string.Join(", ", components)}", nameof(components));
        }
        return new Paint(this, (double[])components.Clone());
    }

    internal override double[] White => DeviceWhite(Components);

    internal override PdfObject ToObject(WrittenSpaces spaces) =>
        PdfArray.Of(new PdfName("ICCBased"), spaces.Add(new PdfStream(_data, new PdfDictionary().Set("N", Components))));

    /// <inheritdoc/>
    public override string ToString() => $"IccProfile({Components} components, {_data.Length} bytes)";
}

/// <summary>The color spaces of one document that is being written, each written once.</summary>
internal sealed class WrittenSpaces
{
    private readonly bool _pdfa;
    private readonly Dictionary<ColorSpace, PdfReference> _references = new(ReferenceEqualityComparer.Instance);
    private readonly Dictionary<string, SpotColor> _inks = new(StringComparer.Ordinal);

    internal WrittenSpaces(Func<PdfObject, PdfReference> add, bool pdfa)
    {
        Add = add;
        _pdfa = pdfa;
    }

    internal Func<PdfObject, PdfReference> Add { get; }

    internal PdfReference Reference(ColorSpace space)
    {
        if (_references.TryGetValue(space, out PdfReference? reference))
        {
            return reference;
        }
        // One ink looks the same everywhere in a PDF/A file (ISO 19005-2, 6.2.4.4).
        if (_pdfa && space is SpotColor ink && !_inks.TryAdd(ink.Name, ink) && _inks[ink.Name].Look != ink.Look)
        {
            throw new ArgumentException($"PDF/A needs one look for the spot color '{ink.Name}'; use one SpotColor for it");
        }
        return _references[space] = Add(space.ToObject(this));
    }

    /// <summary>The ColorSpace resources.</summary>
    internal PdfDictionary Resources(UsedSpaces used)
    {
        var resources = new PdfDictionary();
        foreach (var (name, space) in used.Names)
        {
            resources.Set(name, Reference(space));
        }
        return resources;
    }
}

/// <summary>The color spaces that a page or a pattern's cell uses, with their resource names, in order of first use.</summary>
internal sealed class UsedSpaces
{
    private readonly Dictionary<ColorSpace, string> _bySpace = new(ReferenceEqualityComparer.Instance);

    internal List<(string Name, ColorSpace Space)> Names { get; } = new();

    /// <summary>Sets the fill or stroke color. Returns whether it is, or stands for, a color of DeviceCMYK.</summary>
    internal bool SetPaint(ContentBuilder content, Paint paint, bool stroke)
    {
        if (paint.Space is not { } space)
        {
            content.SetPaint(paint, stroke);
            return paint.IsCmyk;
        }
        if (!_bySpace.TryGetValue(space, out string? name))
        {
            _bySpace[space] = name = "CS" + (Names.Count + 1);
            Names.Add((name, space));
        }
        double[] components = paint.Components.ToArray();
        _ = stroke ? content.SetStrokeColor(name, components) : content.SetFillColor(name, components);
        return space.UsesCmyk;
    }
}
