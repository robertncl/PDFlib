using System.Text;

namespace PdfLib.Tests;

public class PdfObjectTests
{
    private static string S(PdfObject obj) => Encoding.Latin1.GetString(obj.ToBytes());

    private static byte[] Ascii(string text) => Encoding.ASCII.GetBytes(text);

    [Fact]
    public void NullAndBooleans()
    {
        Assert.Equal("null", S(PdfNull.Instance));
        Assert.Equal("true", S(PdfBoolean.True));
        Assert.Equal("false", S(PdfBoolean.False));
    }

    [Fact]
    public void Integers()
    {
        Assert.Equal("0", S(new PdfInteger(0)));
        Assert.Equal("-17", S(new PdfInteger(-17)));
        Assert.Equal("1099511627776", S(new PdfInteger(1L << 40)));
    }

    // These vectors are shared with the Python and Java test suites.
    [Theory]
    [InlineData(0.0, "0")]
    [InlineData(1.0, "1")]
    [InlineData(0.1, "0.1")]
    [InlineData(-2.5, "-2.5")]
    [InlineData(3.14159265, "3.141593")]
    [InlineData(123456.5, "123456.5")]
    [InlineData(1e10, "10000000000")]
    [InlineData(1e-7, "0")]
    [InlineData(-1e-7, "0")]
    [InlineData(0.0000016, "0.000002")]
    [InlineData(0.123456789, "0.123457")]
    [InlineData(0.0078125, "0.007812")]
    [InlineData(0.0234375, "0.023438")]
    public void RealFormatting(double value, string expected)
    {
        Assert.Equal(expected, PdfReal.Format(value));
        Assert.Equal(expected, S(new PdfReal(value)));
    }

    [Fact]
    public void NegativeZeroIsWrittenAsZero()
    {
        // Kept out of the theory above: xunit treats 0.0 and -0.0 as the same case.
        Assert.Equal("0", PdfReal.Format(-0.0));
        Assert.Equal("0", S(new PdfReal(-0.0)));
    }

    [Theory]
    [InlineData(double.PositiveInfinity)]
    [InlineData(double.NegativeInfinity)]
    [InlineData(double.NaN)]
    public void RealRejectsNonFinite(double value)
    {
        Assert.Throws<ArgumentException>(() => new PdfReal(value));
    }

    [Fact]
    public void LiteralStringEscapes()
    {
        Assert.Equal("(Hello)", S(new PdfString(Ascii("Hello"))));
        Assert.Equal("(a\\(b\\)c\\\\d)", S(new PdfString(Ascii("a(b)c\\d"))));
        Assert.Equal("(line1\\nline2\\r\\t\\b\\f)", S(new PdfString(Ascii("line1\nline2\r\t\b\f"))));
        Assert.Equal(new byte[] { (byte)'(', 0, 0xFF, (byte)')' }, new PdfString(new byte[] { 0, 0xFF }).ToBytes());
    }

    [Fact]
    public void HexString()
    {
        Assert.Equal("<00ABFF>", S(new PdfString(new byte[] { 0, 0xAB, 0xFF }, hex: true)));
        Assert.Equal("<>", S(new PdfString(Array.Empty<byte>(), hex: true)));
        Assert.Equal(new PdfString(Ascii("x"), hex: true), new PdfString(Ascii("x")));
    }

    [Fact]
    public void TextString()
    {
        Assert.Equal(Ascii("Plain"), PdfString.Text("Plain").Value.ToArray());
        Assert.Equal(new byte[] { 0xFE, 0xFF, 0, (byte)'C', 0, (byte)'a', 0, (byte)'f', 0, 0xE9 },
            PdfString.Text("Café").Value.ToArray());
    }

    [Fact]
    public void Names()
    {
        Assert.Equal("/Type", S(new PdfName("Type")));
        Assert.Equal("/", S(new PdfName("")));
        // Examples from ISO 32000-1 Table 4.
        Assert.Equal("/A;Name_With-Various***Characters?", S(new PdfName("A;Name_With-Various***Characters?")));
        Assert.Equal("/lime#20Green", S(new PdfName("lime Green")));
        Assert.Equal("/paired#28#29parentheses", S(new PdfName("paired()parentheses")));
        Assert.Equal("/The_Key_of_F#23_Minor", S(new PdfName("The_Key_of_F#_Minor")));
        Assert.Equal("/Caf#C3#A9", S(new PdfName("Café")));
        Assert.Throws<ArgumentException>(() => new PdfName("a\0b"));
    }

    [Fact]
    public void Reference()
    {
        Assert.Equal("12 0 R", S(new PdfReference(12)));
        Assert.Equal("3 2 R", S(new PdfReference(3, 2)));
        Assert.Throws<ArgumentOutOfRangeException>(() => new PdfReference(0));
    }

    [Fact]
    public void Array_()
    {
        var array = PdfArray.Of(1, 2.5, new PdfName("X"), Ascii("s"), null, true, new List<int> { 3 });
        Assert.Equal("[1 2.5 /X (s) null true [3]]", S(array));
        Assert.Equal("[]", S(new PdfArray()));
        array.Add(new PdfReference(4));
        Assert.Equal(new PdfReference(4), array[7]);
        Assert.Equal(8, array.Count);
    }

    [Fact]
    public void Dictionary()
    {
        var map = new System.Collections.Specialized.OrderedDictionary
        {
            { "Type", new PdfName("Page") },
            { new PdfName("Count"), 3 },
        };
        var dict = new PdfDictionary(map);
        Assert.Equal("<< /Type /Page /Count 3 >>", S(dict));
        Assert.Equal("<< >>", S(new PdfDictionary()));
        Assert.Equal(new PdfInteger(3), dict["Count"]);
        Assert.True(dict.ContainsKey("Type"));
        Assert.False(dict.ContainsKey("Missing"));
        Assert.Null(dict["Missing"]);
    }

    [Fact]
    public void DictionaryNullRemovesEntry()
    {
        var dict = new PdfDictionary().Set("A", 1).Set("B", 2);
        dict.Set("A", null).Set("B", PdfNull.Instance);
        Assert.Equal(0, dict.Count);
    }

    [Fact]
    public void DictionaryReplacesInPlace()
    {
        var dict = new PdfDictionary().Set("A", 1).Set("B", 2).Set("A", 3);
        Assert.Equal("<< /A 3 /B 2 >>", S(dict));
    }

    [Fact]
    public void NestedStructures()
    {
        var dict = new PdfDictionary()
            .Set("Kids", PdfArray.Of(new PdfReference(3), new PdfReference(4)))
            .Set("Inner", new PdfDictionary().Set("Key", new PdfName("V")));
        Assert.Equal("<< /Kids [3 0 R 4 0 R] /Inner << /Key /V >> >>", S(dict));
    }

    [Fact]
    public void FromRefusesAmbiguousString()
    {
        Assert.Throws<ArgumentException>(() => PdfObject.From("Catalog"));
        Assert.Throws<ArgumentException>(() => PdfObject.From(new object()));
    }

    [Fact]
    public void StreamMustBeIndirect()
    {
        var stream = new PdfStream(Ascii("abc"));
        Assert.Throws<InvalidOperationException>(() => stream.ToBytes());
        Assert.Throws<InvalidOperationException>(() => PdfArray.Of(stream).ToBytes());
    }

    [Fact]
    public void StreamBodySetsLength()
    {
        var stream = new PdfStream(Ascii("BT ET"), new PdfDictionary().Set("Filter", new PdfName("None")));
        using var output = new MemoryStream();
        stream.WriteIndirect(output);
        Assert.Equal("<< /Filter /None /Length 5 >>\nstream\nBT ET\nendstream", Encoding.Latin1.GetString(output.ToArray()));
    }
}
