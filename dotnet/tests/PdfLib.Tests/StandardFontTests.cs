using System.Text;

namespace PdfLib.Tests;

public class StandardFontTests
{
    private static byte[] Bytes(params int[] values) => values.Select(v => (byte)v).ToArray();

    private static List<string> Wrap(StandardFont f, string text, double size, double width) =>
        f.Wrap(text, size, width).Select(b => Encoding.Latin1.GetString(b)).ToList();

    [Fact]
    public void AllFourteen()
    {
        Assert.Equal(14, StandardFont.Names.Count);
        foreach (string name in StandardFont.Names)
        {
            Assert.Equal(name, StandardFont.Of(name).Name);
        }
        Assert.Throws<ArgumentException>(() => StandardFont.Of("Arial"));
    }

    [Fact]
    public void MetricsFromAfm()
    {
        var helvetica = StandardFont.Of("Helvetica");
        Assert.Equal((718, -207, 718), (helvetica.Ascent, helvetica.Descent, helvetica.CapHeight));
        Assert.Equal(new[] { -166, -225, 1000, 931 }, helvetica.BBox);
        Assert.Equal(667, helvetica.CodeWidth(Bytes('A')));
        Assert.Equal(278, helvetica.CodeWidth(Bytes(' ')));
        Assert.Equal(944, StandardFont.Of("Times-Roman").CodeWidth(Bytes('W')));
        for (int c = 0x21; c < 0x7F; c++)
        {
            Assert.Equal(600, StandardFont.Of("Courier").CodeWidth(Bytes(c)));
        }
    }

    [Fact]
    public void Width()
    {
        Assert.Equal((722 + 556 + 222 + 222 + 556) * 12 / 1000.0, StandardFont.Of("Helvetica").Width("Hello", 12), 9);
        Assert.Equal(0, StandardFont.Of("Helvetica").Width("", 12));
    }

    [Fact]
    public void WinAnsiEncoding()
    {
        var f = StandardFont.Of("Helvetica");
        Assert.Equal(Encoding.ASCII.GetBytes("AZaz09 ~"), f.Encode("AZaz09 ~"));
        Assert.Equal(Bytes(0xE9, 0x80, 0x93, 0x94, 0x91, 0x92, 0x96, 0x97, 0x95, 0x85),
            f.Encode("é€“”‘’–—•…"));
        Assert.Equal(Bytes(0xA0, 0xAD), f.Encode(" ­"));
        var e = Assert.Throws<ArgumentException>(() => f.Encode("α"));
        Assert.Contains("U+03B1", e.Message);
        Assert.Throws<ArgumentException>(() => f.Encode("\n"));
        Assert.False(f.CanEncode("日本"));
    }

    [Fact]
    public void SymbolicFontsTakeRawCodes()
    {
        var symbol = StandardFont.Of("Symbol");
        Assert.Equal(Bytes('a', 'b', 'c'), symbol.Encode("abc"));
        Assert.Equal(631, symbol.CodeWidth(Bytes('a')));
        Assert.Throws<ArgumentException>(() => symbol.Encode("Ā"));
        Assert.False(symbol.ToDictionary().ContainsKey("Encoding"));
        Assert.Equal(new PdfName("WinAnsiEncoding"), StandardFont.Of("Times-Roman").ToDictionary()["Encoding"]);
    }

    [Fact]
    public void WrapText()
    {
        var f = StandardFont.Of("Courier"); // 600 units per character: 6 points at size 10
        Assert.Equal(new[] { "aaa bbb", "ccc" }, Wrap(f, "aaa bbb ccc", 10, 42));
        Assert.Equal(new[] { "aaa", "bbb", "ccc" }, Wrap(f, "aaa bbb ccc", 10, 41.9));
        Assert.Equal(new[] { "one", "", "two" }, Wrap(f, "one\n\ntwo", 10, 100));
        Assert.Equal(new[] { "abcd", "efgh", "ij" }, Wrap(f, "abcdefghij", 10, 24));
        Assert.Equal(new[] { "a", "b" }, Wrap(f, "ab", 10, 1));
        Assert.Equal(new[] { "" }, Wrap(f, "", 10, 100));
    }

    [Fact]
    public void WrapBreaksALongWordInLinearTime()
    {
        StandardFont f = StandardFont.Of("Courier"); // every character is 600 units wide
        var watch = System.Diagnostics.Stopwatch.StartNew();
        List<byte[]> lines = f.Wrap(new string('x', 300000), 10, 60); // ten characters a line
        Assert.True(watch.Elapsed < TimeSpan.FromSeconds(10));
        Assert.Equal(30000, lines.Count);
        Assert.All(lines, line => Assert.Equal("xxxxxxxxxx", Encoding.Latin1.GetString(line)));
    }
}
