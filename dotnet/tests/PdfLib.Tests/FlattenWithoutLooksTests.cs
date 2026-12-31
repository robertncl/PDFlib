using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.SharedObjectsTests;

namespace PdfLib.Tests;

/// <summary>Flattening fields that have no appearance in the file: a viewer draws those from their values (12.7.3.3).</summary>
public class FlattenWithoutLooksTests
{
    private const string MK = "/MK<</BC[0 0 1]/BG[.9 1 .9]>>";

    /// <summary>Each with what a viewer shows.</summary>
    private static readonly (string Entries, string Shown)[] Fields =
    {
        ("/FT/Tx/T(plain)/V(Plain value)/DA(/Helv 10 Tf 1 0 0 rg)", "Plain value"),
        ("/FT/Tx/T(right)/V(Right)/Q 2/DA(/Cour 0 Tf 0 g)" + MK, "Right"),
        ("/FT/Tx/T(lines)/V(one\\r\\ntwo\\rthree\\nfour)/Ff 4096/DA(/Helv 3 Tf 0 g)", "one two three four"),
        ("/FT/Tx/T(line)/V(tab\\tand\\r\\nend)", "tab and end"),
        ("/FT/Tx/T(secret)/V(abc)/Ff 8192", "***"),
        ("/FT/Tx/T(empty)", ""),
        ("/FT/Tx/T(framed)" + MK, ""),
        ("/FT/Tx/T(turned)/V(Turned)/MK<</R 90/BC[0]>>", "Turned"),
        ("/FT/Ch/T(combo)/Ff 131072/Opt[[(a)(First)][(b)(Second)]]/V(b)", "Second"),
        ("/FT/Ch/T(typed)/Ff 393216/Opt[(x)]/V(Typed)", "Typed"),
        ("/FT/Ch/T(same)/Ff 131072/Opt[[(a)(One)][(a)(Two)][(a)(Three)]]/V(a)/I[2]", "Three"),
        ("/FT/Ch/T(wrong)/Ff 131072/Opt[[(a)(Uno)][(b)(Due)]]/V(a)/I[1]", "Uno"),
        ("/FT/Ch/T(list)/Ff 2097152/Opt[(L0)(L1)(L2)(L3)(L4)(L5)]/V[(L1)(L3)]/TI 1/DA(/Helv 6 Tf 0 g)", "L1 L2 L3"),
        ("/FT/Btn/T(check)/AS/Yes", ""),
        ("/FT/Btn/T(unchecked)/AS/Off/V/Yes" + MK, ""),
        ("/FT/Btn/T(radio)/Ff 32768/V/r", ""),
        ("/FT/Btn/T(push)/Ff 65536/MK<</CA(Press)/BG[.8]>>", "Press"),
        ("/FT/Btn/T(icon)/Ff 65536/MK<</CA(Icon)/TP 1>>", ""),
        ("/FT/Sig/T(sig)", ""),
        ("/FT/Tx/T(hidden)/V(Hidden)/F 2", ""),
        ("/FT/Tx/T(state)/V(No state)/AP<</N<</On 90 0 R>>>>", ""), // it has appearances, but none for its state
        ("/Parent 80 0 R/T(kid)", "Inherited"),
    };

    private static PdfReader Form((string Entries, string Shown)[] fields, Dictionary<int, string>? extra = null)
    {
        int count = fields.Length;
        var pdf = new Pdf
        {
            Catalog = $"/AcroForm<</Fields[{Refs(20, 19 + count)} 80 0 R]/DA(/Helv 8 Tf 0 g)/DR<</Font<</Cour 81 0 R>>>>>>",
            Page = $"/Annots[{Refs(20, 20 + count)}]",
        }
            .Put(20, count, i =>
            {
                int x = 10 + 95 * (i % 2), y = 10 + i / 2 * 17;
                return $"<</Type/Annot/Subtype/Widget/Rect[{x} {y} {x + 90} {y + 15}]{fields[i].Entries}>>";
            })
            .Put(80, $"<</T(above)/FT/Tx/V(Inherited)/Kids[{19 + count} 0 R]>>")
            .Put(81, "<</Type/Font/Subtype/Type1/BaseFont/Courier>>")
            .Put(90, Stream("/Subtype/Form/BBox[0 0 1 1]"));
        foreach (var (number, body) in extra ?? new Dictionary<int, string>())
        {
            pdf.Put(number, body);
        }
        return pdf.Open();
    }

    private static byte[] Flattened(PdfReader reader)
    {
        var editor = new Editor(reader);
        editor.FlattenFields();
        return editor.ToBytes();
    }

    private static string[] Words(string text) =>
        text.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries).Order(StringComparer.Ordinal).ToArray();

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    [Fact]
    public void ValuesAreDrawn()
    {
        byte[] data = Flattened(Form(Fields));
        var reader = new PdfReader(data);
        Assert.Empty(reader.GetFields());
        Assert.Empty(reader.GetAnnotations(0));
        Assert.Equal(Words(string.Join(" ", Fields.Select(f => f.Shown))), Words(reader.ExtractText(0)));
        Assert.Contains("/BaseFont /Courier", Encoding.Latin1.GetString(data));
        Assert.Equal("a6cb2d62a826d3c4c8f073a8bcd2f86cebebfe93d1acb8c301f5ba78b1887afd", Sha256(data));
    }

    [Fact]
    public void WidgetsThatAreNotSeen()
    {
        const string looks = "/AP<</N 90 0 R>>";
        byte[] data = Flattened(Form(new[] { 4, 2, 32, 36, 256 }.Select(flags => ($"/FT/Tx/V(v{flags})/F {flags}", ""))
            .Append(("/FT/Tx/F 36" + looks, "")).Append(("/FT/Tx/F 4" + looks, "")).ToArray()));
        Assert.Equal(new[] { "v256", "v4" }, Words(new PdfReader(data).ExtractText(0)));
        Assert.Equal(4, Encoding.Latin1.GetString(data).Split(" Do Q").Length);
    }

    [Fact]
    public void OfInsertedPages()
    {
        var editor = new Editor(new Pdf().Open());
        editor.InsertPages(1, Form(Fields));
        editor.FlattenFields();
        byte[] data = editor.ToBytes();
        Assert.Equal(new PdfReader(Flattened(Form(Fields))).ExtractText(0), new PdfReader(data).ExtractText(1));
        Assert.Equal("1db44c6c371b3d307315de8a7c2e87584be48882c184f74e7d373b3d29623259", Sha256(data));
    }

    /// <summary>A long text can be a stream (7.9.3).</summary>
    [Fact]
    public void ValuesThatAreStreams()
    {
        byte[] data = Flattened(Form(new[]
        {
            ("/FT/Tx/T(x)/V 91 0 R", ""), ("/FT/Ch/Ff 131072/T(c)/Opt[[(a)(One)][(b)(Two)]]/V 92 0 R", ""), ("/FT/Tx/Parent 80 0 R", ""),
        }, new Dictionary<int, string> { [91] = Stream("", "Streamed"), [92] = Stream("", "b") }));
        Assert.Equal("fe61fcc2ef0c1262eaa8459477c85e8b97ffd7878dc7938bf09d837b225cee2e", Sha256(data));
    }

    [Fact]
    public void AFieldFilledInTheSameEdit()
    {
        var editor = new Editor(Form(Fields));
        editor.SetField("plain", "New value");
        editor.FlattenFields();
        string text = new PdfReader(editor.ToBytes()).ExtractText(0);
        Assert.Contains("New value", text);
        Assert.DoesNotContain("Plain", text);
    }

    [Fact]
    public void AValueTheStandardFontsCannotShow()
    {
        PdfReader reader = Form(new[] { ("/FT/Tx/T(x)/V(y)", ""), ("/Parent 80 0 R/T(kid)/V<FEFF0418>", "") });
        string message = Assert.Throws<ArgumentException>(() => Flattened(reader)).Message;
        Assert.StartsWith("field 'above.kid' has no appearance in the file and cannot be drawn: Helvetica", message);
        var editor = new Editor(reader);
        editor.SetField("above.kid", "I");
        editor.FlattenFields();
        Assert.Equal(new[] { "I", "y" }, Words(new PdfReader(editor.ToBytes()).ExtractText(0)));
    }

    [Theory]
    [InlineData("/FT/Tx/V 91 0 R")]
    [InlineData("/FT/Ch/V 92 0 R")]
    [InlineData("/FT/Ch/I 92 0 R")]
    public void WhatManyFieldsShareIsDrawnSoOften(string field)
    {
        PdfReader reader = Form(Enumerable.Repeat((field, ""), 50).ToArray(), new Dictionary<int, string>
        {
            [91] = $"({new string('a', 200_000)})",
            [92] = $"[{string.Concat(Enumerable.Repeat("(abc)", 150_000))}]",
        });
        Assert.Contains("too much text", Assert.Throws<ArgumentException>(() => Flattened(reader)).Message);
    }
}
