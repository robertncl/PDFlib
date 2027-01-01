using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Push buttons, comb fields, and the scripts and calculations of fields.</summary>
public class FieldScriptsTests
{
    // Built the same way in the Python and Java suites.
    private const string FormSha256 = "534928774f1a037344f6be19c5c6ee325e63d751077032b1dd060bf49276800c";
    private const string FilledSha256 = "5423898ae7b867c30af1dc472824e04a4a8df68f1ed755c6e61662ffb59cb76a";
    private const string DrawnSha256 = "9f7a5787e3e4b52a5e8d4a6d6adb54f59b027e815260afd31546fed05318426c";

    private const string Smile = "\U0001F600";

    private static byte[] Sample()
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font-complex.ttf"));
        var doc = new Document { Compress = false };
        Page first = doc.AddPage(), page = doc.AddPage();
        FieldScripts money = FieldScripts.Number(2, currency: "$");
        page.AddTextField("price", 72, 700, 90, 20, "10", new FieldOptions { Align = Align.Right, Scripts = money });
        page.AddComboBox("postage", 72, 670, 90, 20, new[] { "2.5", "5" }, "2.5",
            new FieldOptions { Editable = true, Scripts = money.Plus(FieldScripts.Range(0, 100)) });
        first.AddTextField("total", 72, 640, 90, 20, "12.5", new FieldOptions
        {
            ReadOnly = true,
            Scripts = money.Plus(FieldScripts.Calculation("sum", new[] { "price", "postage" })),
        });
        page.AddTextField("double", 72, 640, 90, 20,
            options: new FieldOptions { Scripts = new FieldScripts(calculate: "event.value = 2;") });
        page.AddTextField("code", 72, 600, 200, 24, "AB12WiM",
            new FieldOptions { MaxLength = 10, Comb = true, Border = new Color(0, 0, 0.5) });
        page.AddTextField("small", 72, 570, 70, 24, "iM2", new FieldOptions
        {
            MaxLength = 10, Comb = true, Size = 0, Align = Align.Right, Background = new Color(1, 1, 0.75),
        });
        page.AddTextField("middle", 72, 540, 200, 14, "AB1",
            new FieldOptions { MaxLength = 10, Comb = true, Size = 0, Align = Align.Center, Border = null });
        page.AddTextField("marks", 72, 510, 200, 24, "a\u0301e1", new FieldOptions { Font = font, MaxLength = 5, Comb = true });
        page.AddTextField("hebrew", 72, 480, 200, 24, "\u05d0\u05b8(\u05d1)12",
            new FieldOptions { Font = font, MaxLength = 8, Comb = true, Align = Align.Right });
        page.AddTextField("empty", 72, 450, 200, 24, options: new FieldOptions { MaxLength = 1, Comb = true });
        page.AddPushButton("send", 72, 400, 90, 24, "Send", PdfAction.SubmitForm("https://example.com/form", "xfdf"),
            new FieldOptions { Background = new Color(0.875, 0.875, 0.875), Tooltip = "Send the form" });
        page.AddPushButton("clear", 180, 400, 90, 24, "Clear", PdfAction.ResetForm(new[] { "price" }),
            new FieldOptions { Size = 0, Color = new Color(1, 0, 0) });
        page.AddPushButton("first", 290, 400, 60, 24, "(1)", PdfAction.GoTo(first, 500),
            new FieldOptions { Font = font, Border = null });
        page.AddPushButton("bare", 360, 400, 60, 24, "");
        return doc.ToBytes();
    }

    private static byte[] Fill(byte[] data)
    {
        var editor = new Editor(new PdfReader(data));
        editor.SetField("code", "0123456789");
        editor.SetField("small", "");
        editor.SetField("hebrew", "\u05d1\u05d0", TrueTypeFont.Open(TestData("font-complex.ttf")));
        Page page = editor.Page(0);
        page.AddTextField("last", 72, 600, 90, 20, options: new FieldOptions
        {
            Scripts = FieldScripts.Calculation("maximum", new[] { "total", "double" }),
        });
        page.AddPushButton("go", 72, 570, 90, 20, "Go", PdfAction.GoTo(editor.Page(1)));
        return editor.ToBytes();
    }

    /// <summary>What flattening draws for fields without appearances: here, for those in a standard font.</summary>
    private static byte[] Draw(byte[] data)
    {
        var editor = new Editor(new PdfReader(Replace(data, "/AP ", "/XP ")));
        editor.SetField("marks", "1");
        editor.SetField("hebrew", "1");
        editor.FlattenFields();
        return editor.ToBytes();
    }

    private static byte[] Replace(byte[] data, string from, string to)
    {
        string text = Encoding.Latin1.GetString(data);
        Assert.Contains(from, text, StringComparison.Ordinal);
        return B(text.Replace(from, to, StringComparison.Ordinal));
    }

    private static string Sha(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        byte[] data = Sample();
        Assert.Equal(FormSha256, Sha(data));
        Assert.Equal(FilledSha256, Sha(Fill(data)));
        Assert.Equal(DrawnSha256, Sha(Draw(data)));
    }

    [Fact]
    public void ReadBack()
    {
        var reader = new PdfReader(Fill(Sample()));
        Dictionary<string, FormField> fields = reader.GetFields().ToDictionary(f => f.Name);
        Assert.Equal("button", fields["send"].Kind);
        Assert.Null(fields["send"].Value);
        Assert.Equal("0123456789", fields["code"].Value);
        Assert.Equal(1 << 24, fields["code"].Flags);
        // As they were made, whatever page they are on; those of an edit after those of the file.
        var form = (PdfDictionary)reader.Resolve(reader.Catalog.Get("AcroForm"));
        var order = (PdfArray)reader.Resolve(form.Get("CO"));
        Assert.Equal(new PdfObject?[] { PdfString.Text("total"), PdfString.Text("double"), PdfString.Text("last") },
            order.Select(item => ((PdfDictionary)reader.Resolve(item)).Get("T")).ToArray());
        List<string> found = reader.GetActions()
            .Select(a => $"{a.Name} {a.Trigger} {a.Kind} {a.Value ?? a.Target?.ToString()}").ToList();
        Assert.Contains("total calculate JavaScript AFSimple_Calculate(\"SUM\", [\"price\", \"postage\"]);", found);
        Assert.Contains("send click SubmitForm https://example.com/form", found);
        Assert.Contains("go click GoTo 1", found);
    }

    [Fact]
    public void Scripts()
    {
        var made = new[]
        {
            FieldScripts.Number(),
            FieldScripts.Number(0, "1234,56", " \u20ac", true),
            FieldScripts.Percent(1, "1'234.56"),
            FieldScripts.Date("dd \"mmm\" yyyy\\"),
            FieldScripts.Range(-1.5, 100),
            FieldScripts.Range(maximum: 0.000001),
            FieldScripts.Range(1_000_000),
            FieldScripts.Calculation("sum", new[] { "a.b", Smile + "\u007f" }),
            FieldScripts.Calculation("product", new[] { "x" }),
            FieldScripts.Calculation("average", new[] { "x" }),
            FieldScripts.Calculation("minimum", new[] { "x" }),
            FieldScripts.Calculation("maximum", new[] { "x", "y" }),
        };
        Assert.Equal(File.ReadAllLines(TestData("field-scripts.txt")).Where(line => !line.StartsWith('#')),
            made.SelectMany(s => new[] { s.Keystroke, s.Format, s.Validate, s.Calculate }).Where(code => code is not null));
    }

    [Fact]
    public void WrongScripts()
    {
        Page page = new Document().AddPage();
        var scripted = new FieldOptions { Scripts = FieldScripts.Number() };
        string[] x = { "x" };
        var wrong = new Action[]
        {
            () => _ = new FieldScripts(),
            () => _ = new FieldScripts(format: ""),
            () => FieldScripts.Number(-1),
            () => FieldScripts.Number(11),
            () => FieldScripts.Number(2, "1 234"),
            () => FieldScripts.Date(""),
            () => FieldScripts.Range(),
            () => FieldScripts.Range(2, 1),
            () => FieldScripts.Range(0.0000001),
            () => FieldScripts.Range(double.NaN),
            () => FieldScripts.Range(0, double.PositiveInfinity),
            () => FieldScripts.Calculation("median", x),
            () => FieldScripts.Calculation("sum", Array.Empty<string>()),
            () => FieldScripts.Calculation("sum", new[] { "" }),
            () => FieldScripts.Number().Plus(FieldScripts.Percent()),
            () => page.AddCheckbox("a", 0, 0, options: scripted),
            () => page.AddListBox("a", 0, 0, 10, 10, x, fieldOptions: scripted),
            () => page.AddRadioGroup("a", new[] { ("x", 0.0, 0.0) }, options: scripted),
            () => page.AddPushButton("a", 0, 0, 10, 10, "x", options: scripted),
        };
        foreach (Action make in wrong)
        {
            Assert.ThrowsAny<ArgumentException>(make);
        }
    }

    [Fact]
    public void WrongCombsAndButtons()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        foreach (FieldOptions options in new[]
        {
            new FieldOptions { Comb = true }, new FieldOptions { Comb = true, MaxLength = 1001 },
            new FieldOptions { Comb = true, MaxLength = 5, Multiline = true },
            new FieldOptions { Comb = true, MaxLength = 5, Password = true },
        })
        {
            Assert.Contains("comb field", Assert.Throws<ArgumentException>(
                () => page.AddTextField("a", 0, 0, 100, 20, options: options)).Message, StringComparison.Ordinal);
        }
        Assert.Throws<ArgumentException>(
            () => page.AddTextField("a", 0, 0, 100, 20, "123", new FieldOptions { Comb = true, MaxLength = 2 }));
        Assert.ThrowsAny<ArgumentException>(() => page.AddPushButton("a", 0, 0, 100, 20, "\u4e2d"));
        Assert.ThrowsAny<ArgumentException>(
            () => page.AddPushButton("a", 0, 0, 100, 20, "x", PdfAction.GoTo(new Document().AddPage())));
        page.AddPushButton("a", 0, 0, 100, 20, "x", options: new FieldOptions { Required = true });
        var reader = new PdfReader(doc.ToBytes());
        Assert.Equal(1 << 16, reader.GetFields()[0].Flags);
        Assert.Throws<ArgumentException>(() => new Editor(reader).SetField("a", "y"));
    }

    [Fact]
    public void TheLengthOfAValueIsInCharacters()
    {
        Page page = new Document().AddPage();
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        var options = new FieldOptions { Font = font, MaxLength = 2, Comb = true };
        page.AddTextField("a", 0, 0, 100, 20, Smile + Smile, options);
        page.AddTextField("b", 0, 0, 100, 20, Smile + Smile, new FieldOptions { Font = font, MaxLength = 2 });
        Assert.Throws<ArgumentException>(() => page.AddTextField("c", 0, 0, 100, 20, Smile + Smile + Smile, options));
    }

    [Fact]
    public void Cells()
    {
        Assert.Equal(new[] { "a\u0301", "e", "1" }, Forms.Cells("a\u0301e1"));
        // From right to left, with the brackets turned, but for the number.
        Assert.Equal(new[] { "1", "2", "(", "\u05d1", ")", "\u05d0\u05b8" }, Forms.Cells("\u05d0\u05b8(\u05d1)12"));
    }

    /// <summary>Without a length, with too much of it, in several lines or for a password: the text is as in any field.</summary>
    [Theory]
    [InlineData("/MaxLen 10", "/MaxLen 2147483647")]
    [InlineData("/MaxLen 10", "/MaxLen 0")]
    [InlineData("/MaxLen 10", "/MaxLen -5")]
    [InlineData("/MaxLen 10", "/MaxLen [1]")]
    [InlineData("/Ff 16777216", "/Ff 16781312")]
    [InlineData("/Ff 16777216", "/Ff 16785408")]
    public void CombsOfFilesThatAreNone(string from, string to)
    {
        var doc = new Document { Compress = false };
        doc.AddPage().AddTextField("a", 72, 700, 200, 20, "AB", new FieldOptions { MaxLength = 10, Comb = true });
        var editor = new Editor(new PdfReader(Replace(doc.ToBytes(), from, to)));
        editor.SetField("a", "ABC");
        var reader = new PdfReader(editor.ToBytes());
        var looks = (PdfDictionary)reader.Resolve(reader.GetFields()[0].Dictionary.Get("AP"));
        string drawn = Encoding.Latin1.GetString(((PdfStream)reader.Resolve(looks.Get("N"))).Data);
        Assert.True(drawn.Contains("(ABC) Tj", StringComparison.Ordinal) || drawn.Contains("(***) Tj", StringComparison.Ordinal));
        Assert.DoesNotContain(" l\n", drawn, StringComparison.Ordinal);
    }

    [Fact]
    public void ATextLongerThanTheCombIsCut()
    {
        var doc = new Document { Compress = false };
        doc.AddPage().AddTextField("a", 72, 700, 200, 20, "ABCDE", new FieldOptions { MaxLength = 5, Comb = true });
        var editor = new Editor(new PdfReader(Replace(Replace(doc.ToBytes(), "/MaxLen 5", "/MaxLen 3"), "/AP ", "/XP ")));
        editor.FlattenFields();
        Assert.Equal("ABC", string.Concat(new PdfReader(editor.ToBytes()).ExtractText(0).Where(c => !char.IsWhiteSpace(c))));
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public void Pdfa(bool button)
    {
        var doc = new Document { PdfA = "2B" };
        doc.Info.Title = "x";
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        Page page = doc.AddPage();
        if (button)
        {
            page.AddPushButton("a", 0, 0, 100, 20, "H", PdfAction.Uri("https://example.com"), new FieldOptions { Font = font });
        }
        else
        {
            page.AddTextField("a", 0, 0, 100, 20, options: new FieldOptions { Font = font, Scripts = FieldScripts.Number() });
        }
        Assert.Contains("push buttons and scripts",
            Assert.Throws<InvalidOperationException>(() => doc.ToBytes()).Message, StringComparison.Ordinal);
    }

    [Fact]
    public void Merged()
    {
        var assembler = new Assembler();
        assembler.AddPages(new PdfReader(Sample()));
        var reader = new PdfReader(assembler.ToBytes());
        var form = (PdfDictionary)reader.Resolve(reader.Catalog.Get("AcroForm"));
        Assert.Equal(2, ((PdfArray)reader.Resolve(form.Get("CO"))).Count);
        Assert.Equal("event.value = 2;", reader.GetActions().Where(a => a.Trigger == "calculate").ElementAt(1).Value);
    }
}
