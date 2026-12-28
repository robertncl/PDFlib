using System.Security.Cryptography;
using System.Text;

namespace PdfLib.Tests;

/// <summary>Spot, Lab and ICC colors (ISO 32000-1, 8.6).</summary>
public class ColorSpacesTests
{
    /// <summary>An ICC profile that is a header (ICC.1:2010, 7.2) and an empty table of tags.</summary>
    private static byte[] Profile(string space = "RGB ", byte version = 2, string kind = "mntr")
    {
        var data = new byte[132];
        data[3] = 132;
        data[8] = version;
        Encoding.Latin1.GetBytes(kind + space + "XYZ ").CopyTo(data, 12);
        Encoding.Latin1.GetBytes("acsp").CopyTo(data, 36);
        return data;
    }

    private static Gradient.Stop[] Stops(Paint from, Paint to) => new Gradient.Stop[] { new(0, from), new(1, to) };

    private static byte[] Sample()
    {
        var doc = new Document();
        var red = new SpotColor("PANTONE 185 C", Paint.Cmyk(0, 0.91, 0.76, 0));
        var lab = new LabColors();
        var icc = new IccProfile(Profile());
        var green = new SpotColor("Lab ink", lab.Color(60, -60, 40));
        var blue = new SpotColor("Icc ink", icc.Color(0.2, 0.4, 1));
        Page page = doc.AddPage();
        page.DrawText("Sale", 72, 700, size: 20, color: red.Tint());
        page.DrawRect(72, 600, 200, 50, stroke: lab.Color(20, 60, -60), fill: green.Tint(0.5), lineWidth: 2);
        page.DrawLine(72, 590, 272, 590, 1, blue.Tint(0.25));
        page.DrawRect(72, 500, 200, 50, 0,
            new ShapeStyle { Stroke = null, FillPattern = new LinearGradient(72, 0, 272, 0, Stops(red.Tint(0), red.Tint(1))) });
        page.FillGradient(new Shape().Rect(72, 440, 200, 50),
            new LinearGradient(72, 0, 272, 0, Stops(lab.Color(60, 80, 60), lab.Color(60, -80, 60))));
        TilingPattern tiles = new TilingPattern(20, 20).Fill(new Shape().Rect(0, 0, 10, 10), red.Tint())
            .Stroke(new Shape().Rect(12, 12, 6, 6), icc.Color(0, 0, 1), 2);
        page.DrawRect(72, 380, 200, 50, 0, new ShapeStyle { Stroke = null, FillPattern = tiles });
        page = doc.AddPage();
        page.DrawRect(72, 600, 200, 50, stroke: red.Tint(0.3), fill: icc.Color(1, 0.5, 0));
        page.DrawRect(72, 500, 200, 50, fill: new SpotColor("Varnish", Paint.Gray(0.9)).Tint(), noStroke: true);
        return doc.ToBytes();
    }

    private static byte[] Edited()
    {
        var editor = new Editor(new PdfReader(Sample()));
        var red = new SpotColor("PANTONE 185 C", Paint.Cmyk(0, 0.91, 0.76, 0));
        for (int index = 0; index < 2; index++)
        {
            editor.Page(index).DrawText("Sold", 300, 700, size: 20, color: red.Tint(0.5));
        }
        editor.Page(0).Under.DrawRect(290, 690, 80, 30, fill: new LabColors().Color(90, 0, 20), noStroke: true);
        return editor.ToBytes();
    }

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    // The same documents in the Python and Java suites.
    [Fact]
    public void SameInEveryLanguage()
    {
        Assert.Equal("cfa57d30b8f737f8ebb2625c8a641bcd243302385ec1736d043a76c304a82ea2", Sha256(Sample()));
        Assert.Equal("1f807b129aa66561d1effdb65710a53db7b796775087b560298a6caf7e98295a", Sha256(Edited()));
    }

    [Fact]
    public void OtherReadersFindTheColors()
    {
        using var document = UglyToad.PdfPig.PdfDocument.Open(Sample());
        var (r, g, b) = document.GetPage(1).Letters[0].Color.ToRGBValues();
        Assert.True(r > 0.85 && g < 0.4 && b < 0.4, $"{r} {g} {b}");
    }

    private static void PdfA(params Paint[] fills)
    {
        var doc = new Document { PdfA = "2B" };
        Page page = doc.AddPage();
        foreach (Paint fill in fills)
        {
            page.DrawRect(72, 600, 50, 50, fill: fill, noStroke: true);
        }
        doc.ToBytes();
    }

    [Fact]
    public void PdfARules()
    {
        // Lab and ICC colors, CMYK ones too, need no output intent of their own.
        PdfA(new LabColors().Color(50, 10, 10), new IccProfile(Profile("CMYK", 4, "prtr")).Color(0, 1, 1, 0), Paint.Gray(0.5));
        Paint red = new SpotColor("Red", Paint.Rgb(1, 0, 0)).Tint();
        PdfA(red, new SpotColor("Red", Paint.Rgb(1, 0, 0)).Tint(0.5));
        Assert.ThrowsAny<Exception>(() => PdfA(new SpotColor("Red", Paint.Cmyk(0, 1, 1, 0)).Tint()));
        Assert.Contains("one look for the spot color 'Red'",
            Assert.Throws<ArgumentException>(() => PdfA(red, new SpotColor("Red", Paint.Rgb(0.9, 0, 0)).Tint())).Message);
    }

    [Fact]
    public void WhatIsRefused()
    {
        var ink = new SpotColor("Red", Paint.Gray(0));
        var cases = new (string Message, Func<object> Make)[]
        {
            ("name of its ink", () => new SpotColor("a\0b", Paint.Gray(0))),
            ("never shows", () => new SpotColor("None", Paint.Gray(0))),
            ("another spot color", () => new SpotColor("Blue", ink.Tint())),
            ("a tint is a number from 0 to 1", () => ink.Tint(double.NaN)),
            ("white point", () => new LabColors(0, 1)),
            ("a lightness from 0 to 100", () => new LabColors().Color(50, 0, -129)),
            ("not an ICC profile", () => new IccProfile(new byte[200])),
            ("cut short", () => new IccProfile(Profile()[..131])),
            ("up to version 4", () => new IccProfile(Profile(version: 5))),
            ("not for a device", () => new IccProfile(Profile(kind: "link"))),
            ("not for gray, RGB or CMYK", () => new IccProfile(Profile("Lab "))),
            ("3 numbers", () => new IccProfile(Profile()).Color(1, 1)),
            ("one color space", () => new LinearGradient(0, 0, 9, 9, Stops(ink.Tint(), Paint.Gray(1)))),
            ("gray", () => new Document().AddPage().SoftMask(new LinearGradient(0, 0, 9, 9, Stops(ink.Tint(), ink.Tint(0))))),
            ("SetFillColor", () => new ContentBuilder().SetPaint(ink.Tint(), false)),
        };
        foreach (var (message, make) in cases)
        {
            Assert.Contains(message, Assert.Throws<ArgumentException>(make).Message);
        }
        Assert.Equal(new[] { 0.5 }, new IccProfile(Profile("GRAY")).Color(0.5).Components);
        Assert.NotEqual(ink.Tint(0.5), Paint.Gray(0.5));
        Assert.Equal(ink.Tint(0.5), ink.Tint(0.5));
    }
}
