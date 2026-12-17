using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class ParserTests
{
    [Fact]
    public void Keywords()
    {
        Assert.Same(PdfBoolean.True, Parse("true"));
        Assert.Same(PdfBoolean.False, Parse("false"));
        Assert.Same(PdfNull.Instance, Parse("null"));
    }

    [Fact]
    public void Numbers()
    {
        // Examples from ISO 32000-1 7.3.3, plus 64-bit limits shared with Python and Java.
        Assert.Equal(new PdfInteger(0), Parse("0"));
        Assert.Equal(new PdfInteger(17), Parse("+17"));
        Assert.Equal(new PdfInteger(-98), Parse("-98"));
        Assert.Equal(new PdfReal(34.5), Parse("34.5"));
        Assert.Equal(new PdfReal(-3.62), Parse("-3.62"));
        Assert.Equal(new PdfReal(123.6), Parse("+123.6"));
        Assert.Equal(new PdfReal(4.0), Parse("4."));
        Assert.Equal(new PdfReal(-0.002), Parse("-.002"));
        Assert.Equal(new PdfReal(0.0), Parse("0.0"));
        Assert.Equal(new PdfInteger(long.MaxValue), Parse("9223372036854775807"));
        Assert.Equal(new PdfReal(9223372036854775808.0), Parse("9223372036854775808"));
    }

    [Theory]
    [InlineData("1.2.3")]
    [InlineData("--5")]
    [InlineData(".")]
    [InlineData("-")]
    [InlineData("12abc")]
    [InlineData("obj")]
    public void BadTokens(string text)
    {
        Assert.Throws<PdfSyntaxException>(() => Parse(text));
    }

    [Fact]
    public void LiteralStrings()
    {
        // Examples from ISO 32000-1 7.3.4.2.
        Assert.Equal(Str("This is a string"), Parse("(This is a string)"));
        Assert.Equal(Str("Strings may contain balanced parentheses ( ) and\nspecial characters (*!&}^% and so on)."),
            Parse("(Strings may contain balanced parentheses ( ) and\nspecial characters (*!&}^% and so on).)"));
        Assert.Equal(Str(""), Parse("()"));
        Assert.Equal(Str("These two strings are the same."), Parse("(These \\\ntwo strings \\\r\nare the same.)"));
        Assert.Equal(Str("This string has an end-of-line at the end of it.\n"),
            Parse("(This string has an end-of-line at the end of it.\n)"));
    }

    [Fact]
    public void LiteralStringEscapes()
    {
        Assert.Equal(Str("\n\r\t\b\f()\\"), Parse("(\\n\\r\\t\\b\\f\\(\\)\\\\)"));
        Assert.Equal(Str("A0x\u00053ÿÿ"), Parse("(\\101\\60x\\0053\\377\\777)"));
        Assert.Equal(Str("q"), Parse("(\\q)"));
    }

    [Fact]
    public void LiteralStringEndOfLineNormalized()
    {
        Assert.Equal(Str("a\nb\nc\nd"), Parse("(a\r\nb\rc\nd)"));
    }

    [Fact]
    public void HexStrings()
    {
        Assert.Equal(Str("Nov shmoz ka pop."), Parse("<4E6F762073686D6F7A206B6120706F702E>"));
        Assert.Equal(Str("\u0090\u001f£"), Parse("<90 1f a3>"));
        Assert.Equal(Str("\u0090\u001f "), Parse("<901FA>"));
        Assert.Equal(Str(""), Parse("<>"));
        Assert.True(((PdfString)Parse("<AB>")).IsHex);
        Assert.Throws<PdfSyntaxException>(() => Parse("<4G>"));
    }

    [Fact]
    public void Names()
    {
        // Examples from ISO 32000-1 Table 4.
        Assert.Equal(new PdfName("Name1"), Parse("/Name1"));
        Assert.Equal(new PdfName("A;Name_With-Various***Characters?"), Parse("/A;Name_With-Various***Characters?"));
        Assert.Equal(new PdfName("1.2"), Parse("/1.2"));
        Assert.Equal(new PdfName("$$"), Parse("/$$"));
        Assert.Equal(new PdfName("@pattern"), Parse("/@pattern"));
        Assert.Equal(new PdfName(".notdef"), Parse("/.notdef"));
        Assert.Equal(new PdfName("lime Green"), Parse("/lime#20Green"));
        Assert.Equal(new PdfName("paired()parentheses"), Parse("/paired#28#29parentheses"));
        Assert.Equal(new PdfName("The_Key_of_F#_Minor"), Parse("/The_Key_of_F#23_Minor"));
        Assert.Equal(new PdfName("AB"), Parse("/A#42"));
        Assert.Equal(new PdfName(""), Parse("/"));
        Assert.Equal(new PdfName("Café"), Parse("/Caf#C3#A9"));
        Assert.Equal(new PdfName("Café"), Parse("/Caf#E9")); // not UTF-8: bytes kept as Latin-1
        Assert.Equal(new PdfName("A#4"), Parse("/A#4"));
    }

    [Fact]
    public void Arrays()
    {
        Assert.Equal(PdfArray.Of(549, 3.14, false, Str("Ralph"), new PdfName("SomeName")),
            Parse("[549 3.14 false (Ralph) /SomeName]"));
        Assert.Equal(new PdfArray(), Parse("[]"));
        Assert.Equal(PdfArray.Of(PdfArray.Of(1), PdfArray.Of(2)), Parse("[[1][2]]"));
        Assert.Equal(PdfArray.Of(1, 2, 3), Parse("[1 2 3]"));
    }

    [Fact]
    public void References()
    {
        Assert.Equal(new PdfReference(12, 0), Parse("12 0 R"));
        Assert.Equal(PdfArray.Of(new PdfReference(1), new PdfReference(2, 3), 4, 5), Parse("[1 0 R 2 3 R 4 5]"));
        // Object number 0 is never a reference target, so "0 0 R" is not a reference.
        Assert.Throws<PdfSyntaxException>(() => Parse("[0 0 R]"));
    }

    [Fact]
    public void Dictionaries()
    {
        var d = (PdfDictionary)Parse("<< /Type /Example /Subtype /DictionaryExample /Version 0.01 /IntegerItem 12 "
            + "/StringItem (a string) /Subdictionary << /Item1 0.4 /Item2 true /LastItem (not!) /VeryLastItem (OK) >> >>");
        Assert.Equal(new PdfName("Example"), d["Type"]);
        Assert.Equal(new PdfReal(0.01), d["Version"]);
        Assert.Equal(Str("OK"), ((PdfDictionary)d["Subdictionary"]!)["VeryLastItem"]);
        Assert.Equal(new PdfDictionary(), Parse("<<>>"));
        Assert.Equal(new PdfDictionary().Set("A", new PdfName("B")).Set("C", PdfArray.Of(1)), Parse("<</A/B/C[1]>>"));
        Assert.False(((PdfDictionary)Parse("<< /Gone null >>")).ContainsKey("Gone"));
    }

    [Fact]
    public void DictionaryKeyMustBeName()
    {
        Assert.Throws<PdfSyntaxException>(() => Parse("<< (key) 1 >>"));
    }

    [Fact]
    public void CommentsAreWhitespace()
    {
        Assert.Equal(PdfArray.Of(1, 2), Parse("% comment\n[1 % inside\n 2]"));
        Assert.Equal(Str("100% literal"), Parse("(100% literal)"));
    }

    [Theory]
    [InlineData("(unterminated")]
    [InlineData("<414")]
    [InlineData("[1 2")]
    [InlineData("<< /A 1")]
    [InlineData("")]
    public void Unterminated(string text)
    {
        Assert.Throws<PdfSyntaxException>(() => Parse(text));
    }

    [Fact]
    public void IndirectObject_()
    {
        Assert.Equal(new IndirectObject(12, 0, Str("Brillig")), new Parser(B("12 0 obj\n(Brillig)\nendobj")).ParseIndirect());
    }

    [Fact]
    public void StreamWithCorrectLength()
    {
        var obj = new Parser(B("1 0 obj\n<< /Length 5 >>\nstream\r\nhello\r\nendstream\nendobj")).ParseIndirect().Object;
        Assert.Equal(B("hello"), Assert.IsType<PdfStream>(obj).Data);
    }

    [Fact]
    public void StreamWithWrongLengthUsesEndstream()
    {
        var obj = new Parser(B("1 0 obj\n<< /Length 99 >>\nstream\nhello world\nendstream\nendobj")).ParseIndirect().Object;
        Assert.Equal(B("hello world"), ((PdfStream)obj).Data);
    }

    [Fact]
    public void StreamWithIndirectLength()
    {
        byte[] data = B("1 0 obj\n<< /Length 2 0 R >>\nstream\nab\nendstream\nendobj");
        Assert.Equal(B("ab"), ((PdfStream)new Parser(data, 0, _ => new PdfInteger(2)).ParseIndirect().Object).Data);
        Assert.Equal(B("ab"), ((PdfStream)new Parser(data).ParseIndirect().Object).Data);
    }

    [Fact]
    public void MissingEndobjIsTolerated()
    {
        var parser = new Parser(B("1 0 obj 42 2 0 obj 43 endobj"));
        Assert.Equal(new IndirectObject(1, 0, new PdfInteger(42)), parser.ParseIndirect());
        Assert.Equal(new IndirectObject(2, 0, new PdfInteger(43)), parser.ParseIndirect());
    }

    [Fact]
    public void NestingLimit()
    {
        Assert.NotNull(Parse(new string('[', 256) + new string(']', 256)));
        Assert.Throws<PdfSyntaxException>(() => Parse(new string('[', 257) + new string(']', 257)));
        Assert.Throws<PdfSyntaxException>(() => Parse(string.Concat(Enumerable.Repeat("<</A ", 300))));
    }

    [Fact]
    public void ReadInt()
    {
        Assert.Equal(5, new Parser(B(" +5 ")).ReadInt());
        foreach (string text in new[] { "+-5", "5.0", "x", "99999999999999999999" })
        {
            Assert.Throws<PdfSyntaxException>(() => new Parser(B(text)).ReadInt());
        }
    }

    [Fact]
    public void NullByteInNameIsASyntaxError()
    {
        Assert.Throws<PdfSyntaxException>(() => Parse("/A#00B"));
    }

    [Theory]
    [InlineData(0)]
    [InlineData(1)]
    [InlineData(2)]
    [InlineData(3)]
    public void NumbersTooLargeForADouble(int which)
    {
        string nines = new('9', 400);
        string text = new[] { nines, "-" + nines, nines + ".5", new string('9', 5000) }[which];
        Assert.Throws<PdfSyntaxException>(() => Parse(text));
    }

    [Fact]
    public void LongIntegerIsReadAsAReal()
    {
        Assert.Equal(new PdfReal(1e30), Parse("1" + new string('0', 30)));
        Assert.Equal(new PdfInteger(7), Parse(new string('0', 40) + "7")); // leading zeros do not count
        Assert.Equal(new PdfInteger(7), Parse(new string('0', 5000) + "7"));
        Assert.Equal(new PdfInteger(-7), Parse("-" + new string('0', 5000) + "7"));
    }

    [Fact]
    public void LimitEndsTheData()
    {
        byte[] data = B("(abc) (def)");
        Assert.Equal(new PdfString(B("abc")), new Parser(data, 0, null, 5).ParseObject());
        Assert.Throws<PdfSyntaxException>(() => new Parser(data, 6, null, 9).ParseObject());
        Assert.Throws<PdfSyntaxException>(() => new Parser(B("<< /A 1 >>"), 0, null, 9).ParseObject());
    }

    [Fact]
    public void StreamEndstreamSearchStopsAtLimit()
    {
        string text = "1 0 obj << >> stream\nab\n2 0 obj 5 endobj endstream";
        byte[] data = B(text);
        Assert.Throws<PdfSyntaxException>(() => new Parser(data, 0, null, text.IndexOf("2 0 obj", StringComparison.Ordinal)).ParseIndirect());
        var stream = (PdfStream)new Parser(data).ParseIndirect().Object;
        Assert.StartsWith("ab", System.Text.Encoding.Latin1.GetString(stream.Data));
    }

    [Fact]
    public void ParseIndirectChecksTheNumberFirst()
    {
        var e = Assert.Throws<PdfSyntaxException>(() => new Parser(B("1 0 obj (never read")).ParseIndirect(2));
        Assert.Contains("expected object 2", e.Message);
    }
}
