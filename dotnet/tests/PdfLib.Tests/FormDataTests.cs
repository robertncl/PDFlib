using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>FDF and XFDF: files as other programs write them, and the data of forms written, read and filled in again.</summary>
public class FormDataTests
{
    /// <summary>The same bytes in the Python and Java suites: the data as FDF, as XFDF, and the form filled in with it.</summary>
    private const string FdfSha256 = "567246c4c86758ca7f02e8827be01c518aae64eac78466d01a77ad09ff669508";
    private const string XfdfSha256 = "47e13b621a13731ea9733513b1c818cb89459e520b410619e144e583ea0c4453";
    private const string FilledSha256 = "4d5ac9cecffe9cf82d7412b90b656703cf08c37d0d192ee32b6986b53980ea3b";

    private static string Sample(string name) => TestData(Path.Combine("form-data", name));

    private static byte[] Bytes(string text) => Encoding.Latin1.GetBytes(text);

    private static string Sha(byte[] data) =>
        Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(data)).ToLowerInvariant();

    private static string Times(string text, int count) => string.Concat(Enumerable.Repeat(text, count));

    /// <summary>What data holds, on one line for each field.</summary>
    private static string Listing(FormData data) => string.Concat(data.Values.Select(f =>
        (f.Key + (data.States.Contains(f.Key) ? "/" : "") + " =" + string.Concat(f.Value.Select(v => $" [{v}]")))
            .Replace("\r", "\\r").Replace("\n", "\\n") + "\n"));

    private static FormData Data(params (string Name, string[] Values)[] fields)
    {
        var data = new FormData();
        foreach (var (name, values) in fields)
        {
            data.Values[name] = values;
        }
        return data;
    }

    /// <summary>Data with everything that needs care; built the same way in every language.</summary>
    private static FormData Made()
    {
        FormData data = Data(("name", new[] { "Zoë <&> \"q\"\r\n\t]]>" }), ("a.b", new[] { "1" }), ("a", new[] { "2" }),
            ("a.c.d", new[] { "x", "y" }), ("empty", Array.Empty<string>()), ("none", new[] { "" }), ("..odd", new[] { "z" }),
            (string.Join(".", Enumerable.Repeat("deep", 70)), new[] { "\U0001F600" }), ("agree", new[] { "Yes" }));
        data.States.Add("agree");
        data.File = "påske.pdf";
        return data;
    }

    [Fact]
    public void Samples()
    {
        string found = string.Concat(new[] { "tree.fdf", "flat.fdf", "tree.xfdf", "utf16.xfdf" }.Select(name =>
        {
            FormData data = FormData.Open(Sample(name));
            return $"{name}: {data.File}\n{Listing(data)}";
        }));
        Assert.Equal(File.ReadAllText(Sample("values.txt")).Replace("\r\n", "\n"), found);
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        FormData data = Made();
        byte[] fdf = data.ToFdf();
        byte[] xfdf = data.ToXfdf();
        Assert.Equal(FdfSha256, Sha(fdf));
        Assert.Equal(XfdfSha256, Sha(xfdf));
        static string[] Sorted(FormData d) => d.Values.Select(f => f.Key + "=" + string.Join("|", f.Value))
            .OrderBy(s => s, StringComparer.Ordinal).ToArray();
        FormData back = FormData.Read(fdf);
        Assert.Equal(Sorted(data), Sorted(back));
        Assert.Equal(new[] { "agree" }, back.States);
        Assert.Equal("påske.pdf", back.File);
        back = FormData.Read(xfdf);
        Assert.Equal(Sorted(data), Sorted(back));
        Assert.Equal("påske.pdf", back.File);
    }

    [Fact]
    public void FromOneFormIntoAnother()
    {
        byte[] form = FormsTests.Sample().ToBytes();
        FormData data = new PdfReader(form).GetFormData();
        Assert.Equal(new[] { "Ann Example" }, data.Values["name"]);
        Assert.Equal(new[] { "agree", "news", "size" }, data.States.OrderBy(s => s, StringComparer.Ordinal));
        Assert.Null(data.File);
        foreach (var (name, value) in new[] { ("name", "Bob"), ("notes", "one\rtwo\r\nthree"), ("news", "Yes"),
            ("size", "L"), ("country", ""), ("pin", "12345"), ("other", "x") })
        {
            data.Values[name] = new[] { value };
        }
        data.Values["color"] = Array.Empty<string>();
        foreach (byte[] file in new[] { data.ToFdf(), data.ToXfdf() })
        {
            var editor = new Editor(new PdfReader(form));
            Assert.Equal(new[] { "pin", "other" }, editor.SetFields(FormData.Read(file)));
            Assert.Equal(FilledSha256, Sha(editor.ToBytes()));
        }
    }

    private static PdfReader Form(string fields, params string[] more)
    {
        var objects = new[]
        {
            $"<</Type/Catalog/Pages 2 0 R/AcroForm<</Fields[{fields}]>>>>", "<</Type/Pages/Kids[3 0 R]/Count 1>>",
            "<</Type/Page/Parent 2 0 R/MediaBox[0 0 100 100]>>",
        }.Concat(more);
        return new PdfReader(Bytes("%PDF-1.7\n" + string.Concat(objects.Select((o, i) => $"{i + 1} 0 obj {o} endobj\n"))
            + "trailer <</Root 1 0 R>>"));
    }

    [Fact]
    public void WhatIsLeftOut()
    {
        PdfReader reader = Form("<</FT/Tx/T(a)/V 4 0 R>><</FT/Tx/T(b)/V(x)/Ff 4>><</FT/Btn/Ff 65536/T(c)>><</FT/Sig/T(d)>>"
            + "<</FT/Tx/V(nameless)>><</FT/Tx/T(a)/V(again)>><</T(e)/V(x)>>", "<</Length 4>>stream\nlong\nendstream");
        Assert.Equal("a = [long]\n", Listing(reader.GetFormData())); // a value can be a stream
    }

    [Fact]
    public void ACheckBoxWithoutAppearances()
    {
        var editor = new Editor(Form("4 0 R", "<</FT/Btn/T(a)/Subtype/Widget/Rect[0 0 9 9]>>"));
        Assert.Empty(editor.SetFields(Data(("a", new[] { "On" }))));
        FormField field = new PdfReader(editor.ToBytes()).GetFields()[0];
        Assert.Equal("On", field.Value);
        Assert.Equal(new PdfName("On"), field.Dictionary.Get("AS"));
    }

    [Fact]
    public void AFontIsForText()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        page.AddTextField("name", 10, 10, 90, 20);
        page.AddCheckbox("agree", 10, 40);
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        Assert.Empty(editor.SetFields(Data(("name", new[] { "Hello" }), ("agree", new[] { "Yes" })), font));
        Assert.Contains("/FontFile2", Encoding.Latin1.GetString(editor.ToBytes()));
    }

    [Fact]
    public void Refusals()
    {
        foreach (string data in new[]
        {
            "", "text", "%PDF-1.4", "<svg/>", "<xfdf>", "%FDF-1.2\n1 0 obj<<>>endobj trailer<</Root 1 0 R>>",
            "<xfdf><fields>" + Times("<field name='a'>", 200) + Times("</field>", 200) + "</fields></xfdf>",
        })
        {
            Assert.Throws<PdfSyntaxException>(() => FormData.Read(Bytes(data)));
        }
        string flat = Encoding.Latin1.GetString(File.ReadAllBytes(Sample("flat.fdf"))).Replace("/utf_8", "/Shift_JIS");
        Assert.Contains("Shift_JIS", Assert.Throws<PdfUnsupportedException>(() => FormData.Read(Bytes(flat))).Message);
        foreach (string bad in new[] { "\u0001", "\ufffe" })
        {
            FormData data = Data(("a", new[] { bad }));
            Assert.Contains("XML has no way", Assert.ThrowsAny<ArgumentException>(() => data.ToXfdf()).Message);
            Assert.Equal(new[] { bad }, FormData.Read(data.ToFdf()).Values["a"]);
        }
        Assert.ThrowsAny<ArgumentException>(() => Data(("", new[] { "x" })).ToFdf());
    }

    /// <summary>No DTD is read: entities stay as they are written.</summary>
    [Fact]
    public void NothingOutsideIsRead()
    {
        FormData data = FormData.Read(Bytes("<!DOCTYPE xfdf [<!ENTITY a \"aaaa\"><!ENTITY b SYSTEM \"file:///etc/passwd\">]>"
            + "<xfdf><fields><field name=\"x\"><value>&a;&b;</value></field></fields></xfdf>"));
        Assert.Equal("x = [&a;&b;]\n", Listing(data));
    }

    /// <summary>Small files can give very many fields the same long value, or very long names.</summary>
    [Fact]
    public void SharedValuesAreBounded()
    {
        var clock = System.Diagnostics.Stopwatch.StartNew();
        string fields = string.Concat(Enumerable.Range(0, 2000).Select(i => $"<</T(a{i})/V 2 0 R>>"));
        FormData data = FormData.Read(Bytes($"%FDF-1.2\n1 0 obj<</FDF<</Fields[{fields}]>>>>endobj 2 0 obj("
            + new string('x', 100_000) + ")endobj trailer<</Root 1 0 R>>"));
        Assert.Equal(2000, data.Values.Count);
        Assert.ThrowsAny<ArgumentException>(() => data.ToFdf());
        Assert.ThrowsAny<ArgumentException>(() => data.ToXfdf());
        string names = Times("<field name='" + new string('n', 5000) + "'>", 100);
        Assert.Throws<PdfSyntaxException>(() => FormData.Read(Bytes("<xfdf><fields>" + names
            + Times("<field name='a'/>", 1000) + Times("</field>", 100) + "</fields></xfdf>")));
        // Kids that share their kids: each is read once.
        string kids = string.Concat(Enumerable.Range(2, 48).Select(i => $"{i} 0 obj<</T(k)/Kids[{i + 1} 0 R {i + 1} 0 R]>>endobj\n"));
        FormData tree = FormData.Read(Bytes("%FDF-1.2\n1 0 obj<</FDF<</Fields[2 0 R]>>>>endobj\n" + kids
            + "50 0 obj<</T(z)/V(q)>>endobj trailer<</Root 1 0 R>>"));
        Assert.Single(tree.Values);
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(10));
    }
}
