using System.Security.Cryptography;
using UglyToad.PdfPig;
using UglyToad.PdfPig.AcroForms;
using UglyToad.PdfPig.AcroForms.Fields;

namespace PdfLib.Tests;

public class FormsTests
{
    private const string FormSha256 = "3c7354d7426db9781c2e422019dd95fe3c884bb55e00f0903fa2a850fca38bca";
    private const string FilledSha256 = "670680a83967bd3215a380a5938a8535fbbc9cd734acb17b2ec03dacbc7d6cb3";
    private const string FlatSha256 = "fb7d938d1cb9f32025f96413b640acbfa3abb5d906825c6e6c2f22d28a689362";

    /// <summary>Built the same way in the Python and Java suites; see FormSha256.</summary>
    private static Document Sample()
    {
        var doc = new Document();
        Page p = doc.AddPage();
        p.DrawText("Name:", 72, 705);
        p.AddTextField("name", 140, 700, 200, 20, "Ann Example");
        p.AddTextField("notes", 140, 600, 200, 80, "Several lines of notes that wrap inside the box.",
            new FieldOptions { Multiline = true, Size = 10, Background = new Color(0.95, 0.95, 1) });
        p.AddTextField("pin", 140, 560, 80, 20, "1234",
            new FieldOptions { Password = true, MaxLength = 4, Align = Align.Center });
        p.AddCheckbox("agree", 140, 530, isChecked: true);
        p.AddCheckbox("news", 160, 530, options: new FieldOptions { Required = true });
        p.AddRadioGroup("size", new[] { ("S", 140.0, 500.0), ("M", 160.0, 500.0), ("L", 180.0, 500.0) }, "M");
        p.AddComboBox("country", 140, 460, 120, 20, new[] { "France", "Germany", "Japan" }, "Japan",
            new FieldOptions { Editable = true });
        p.AddListBox("color", 140, 380, 120, 60, new[] { "Red", "Green", "Blue" }, "Green",
            new FieldOptions { Size = 0, ReadOnly = true });
        Page q = doc.AddPage();
        q.AddTextField("auto", 72, 700, 100, 30, "Fits the box",
            new FieldOptions { Size = 0, Font = "Times-Bold", Color = new Color(0, 0, 0.5), Border = null });
        return doc;
    }

    private static byte[] Fill(byte[] data)
    {
        var editor = new Editor(new PdfReader(data));
        editor.SetField("name", "Bob Filled");
        editor.SetField("agree", false);
        editor.SetField("news", true);
        editor.SetField("size", "L");
        editor.SetField("country", "Elsewhere");
        editor.SetField("color", "Blue");
        editor.SetField("auto", "A longer value, so smaller");
        return editor.ToBytes(incremental: true);
    }

    private static byte[] Flatten(byte[] data)
    {
        var editor = new Editor(new PdfReader(data));
        editor.SetField("name", "Carol Flat");
        editor.FlattenFields();
        return editor.ToBytes();
    }

    private static string Sha(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        byte[] data = Sample().ToBytes();
        Assert.Equal(FormSha256, Sha(data));
        byte[] filled = Fill(data);
        Assert.Equal(FilledSha256, Sha(filled));
        Assert.Equal(FlatSha256, Sha(Flatten(filled)));
    }

    [Fact]
    public void ReadBack()
    {
        List<FormField> fields = new PdfReader(Sample().ToBytes()).GetFields();
        Assert.Equal(new[]
        {
            "name|text|Ann Example||False|False",
            "notes|text|Several lines of notes that wrap inside the box.||False|False",
            "pin|text|1234||False|False", "agree|checkbox|Yes|Yes|False|False", "news|checkbox|Off|Yes|False|True",
            "size|radio|M|S,M,L|False|False", "country|combo|Japan|France,Germany,Japan|False|False",
            "color|list|Green|Red,Green,Blue|True|False", "auto|text|Fits the box||False|False",
        }, fields.Select(f => $"{f.Name}|{f.Kind}|{f.Value}|{string.Join(",", f.Options)}|{f.ReadOnly}|{f.Required}"));
        Assert.Equal(0, fields[0].Widgets[0].Page);
        Assert.Equal(new double[] { 140, 700, 340, 720 }, fields[0].Widgets[0].Rect);
        Assert.Equal(3, fields[5].Widgets.Count);
        Assert.Equal(1, fields[8].Widgets[0].Page);
    }

    [Fact]
    public void PdfPigReadsTheFilledForm()
    {
        using var pdf = PdfDocument.Open(Fill(Sample().ToBytes()));
        Assert.True(pdf.TryGetForm(out AcroForm? form));
        var byName = form!.Fields.ToDictionary(f => f.Information.PartialName);
        Assert.Equal("Bob Filled", ((AcroTextField)byName["name"]).Value);
        Assert.False(((AcroCheckboxField)byName["agree"]).IsChecked);
        Assert.True(((AcroCheckboxField)byName["news"]).IsChecked);
        Assert.Equal(AcroFieldType.RadioButtons, byName["size"].FieldType);
        Assert.Equal(AcroFieldType.ComboBox, byName["country"].FieldType);
        Assert.Equal(AcroFieldType.ListBox, byName["color"].FieldType);
    }

    [Fact]
    public void Flattened()
    {
        byte[] flat = Flatten(Fill(Sample().ToBytes()));
        var reader = new PdfReader(flat);
        Assert.Empty(reader.GetFields());
        Assert.Empty(reader.GetAnnotations(0));
        string text = reader.ExtractText(0);
        Assert.Contains("Carol Flat", text);
        Assert.Contains("Elsewhere", text);
        using var pdf = PdfDocument.Open(flat);
        Assert.False(pdf.TryGetForm(out _));
        Assert.Contains("CarolFlat", pdf.GetPage(1).Text.Replace(" ", ""));
    }

    [Fact]
    public void AddFieldsToExistingDocument()
    {
        var source = new Document();
        source.AddPage().DrawText("Plain", 72, 700);
        var editor = new Editor(new PdfReader(source.ToBytes()));
        editor.Page(0).AddComboBox("pick", 72, 600, 100, 20, new[] { "a", "b" }, "b");
        editor.Page(0).Under.AddCheckbox("ok", 200, 600, 12, true);
        var output = new PdfReader(editor.ToBytes(incremental: true));
        Assert.Equal(new[] { "pick=b", "ok=Yes" }, output.GetFields().Select(f => $"{f.Name}={f.Value}"));
        var again = new Editor(output);
        Assert.Throws<ArgumentException>(() => again.Page(0).AddTextField("pick", 0, 0, 10, 10));
        again.Page(0).AddTextField("late", 0, 0, 10, 10);
        again.FlattenFields();
        Assert.Throws<InvalidOperationException>(() => again.ToBytes());
    }

    [Fact]
    public void FillChecks()
    {
        var editor = new Editor(new PdfReader(Sample().ToBytes()));
        Assert.Throws<ArgumentException>(() => editor.SetField("missing", "x"));
        Assert.Throws<ArgumentException>(() => editor.SetField("size", true));
        Assert.Throws<ArgumentException>(() => editor.SetField("size", "XL"));
        Assert.Throws<ArgumentException>(() => editor.SetField("color", "Purple"));
        Assert.Throws<ArgumentException>(() => editor.SetField("pin", "12345"));
        Assert.ThrowsAny<ArgumentException>(() => editor.SetField("name", "中文"));
        Assert.Throws<ArgumentException>(() => editor.SetField("name", true));
        editor.SetField("size", "Off");
    }

    [Fact]
    public void CreateChecks()
    {
        Page page = new Document().AddPage();
        page.AddTextField("a", 0, 0, 10, 10);
        Assert.Throws<ArgumentException>(() => page.AddCheckbox("a", 0, 0));
        Assert.Throws<ArgumentException>(() => page.AddTextField("a.b", 0, 0, 10, 10));
        Assert.Throws<ArgumentException>(() => page.AddTextField("", 0, 0, 10, 10));
        Assert.Throws<ArgumentException>(() => page.AddTextField("w", 0, 0, 0, 10));
        Assert.Throws<ArgumentException>(() => page.AddTextField("m", 0, 0, 10, 10, "toolong", new FieldOptions { MaxLength = 3 }));
        Assert.ThrowsAny<ArgumentException>(() => page.AddTextField("f", 0, 0, 10, 10, "", new FieldOptions { Font = "Arial" }));
        Assert.ThrowsAny<ArgumentException>(() => page.AddTextField("u", 0, 0, 10, 10, "中文"));
        Assert.ThrowsAny<ArgumentException>(() => page.AddTextField("n", 0, 0, 10, 10, "a\nb"));
        Assert.Throws<ArgumentException>(() => page.AddRadioGroup("r", new[] { ("Off", 0.0, 0.0) }));
        Assert.Throws<ArgumentException>(() => page.AddRadioGroup("r", new[] { ("x", 0.0, 0.0), ("x", 20.0, 0.0) }));
        Assert.Throws<ArgumentException>(() => page.AddRadioGroup("r", new[] { ("x", 0.0, 0.0) }, "y"));
        Assert.Throws<ArgumentException>(() => page.AddListBox("l", 0, 0, 10, 10, Array.Empty<string>()));
        Assert.Throws<ArgumentException>(() => page.AddComboBox("c", 0, 0, 10, 10, new[] { "a" }, "b"));
        page.AddComboBox("c", 0, 0, 10, 10, new[] { "a" }, "b", new FieldOptions { Editable = true });
        Assert.Equal(2, page.Fields.Count);
    }

    [Fact]
    public void DamagedFieldTreesAreBounded()
    {
        var w = new PdfWriter();
        PdfReference pages = w.Reserve();
        PdfReference page = w.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 100, 100)));
        w.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        PdfReference loop = w.Reserve();
        PdfReference leaf = w.Add(new PdfDictionary().Set("T", PdfString.Text("leaf")).Set("FT", new PdfName("Tx")));
        w.Set(loop, new PdfDictionary().Set("T", PdfString.Text("loop")).Set("Kids", PdfArray.Of(loop, leaf)));
        PdfReference deep = w.Add(new PdfDictionary().Set("T", PdfString.Text("end")).Set("FT", new PdfName("Tx")));
        for (int i = 0; i < 200; i++)
        {
            deep = w.Add(new PdfDictionary().Set("T", PdfString.Text("d")).Set("Kids", PdfArray.Of(deep)));
        }
        var acro = new PdfDictionary().Set("Fields", PdfArray.Of(loop, deep, 7, new PdfName("x")));
        byte[] data = w.ToBytes(w.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages)
            .Set("AcroForm", acro)));
        Assert.Equal(new[] { "loop.leaf" }, new PdfReader(data).GetFields().Select(f => f.Name));
    }

    [Fact]
    public void AnEmptyFontName()
    {
        string data = string.Join("\n",
            "%PDF-1.7",
            "1 0 obj <</Type/Catalog/Pages 2 0 R/AcroForm<</Fields[4 0 R]>>>> endobj",
            "2 0 obj <</Type/Pages/Kids[3 0 R]/Count 1>> endobj",
            "3 0 obj <</Type/Page/Parent 2 0 R/MediaBox[0 0 99 99]/Annots[4 0 R]>> endobj",
            "4 0 obj <</Subtype/Widget/FT/Tx/T(a)/Rect[9 9 90 30]/DA(/ 12 Tf 0 g)>> endobj",
            "trailer <</Root 1 0 R>>");
        var editor = new Editor(new PdfReader(System.Text.Encoding.Latin1.GetBytes(data)));
        editor.SetField("a", "text");
        string filled = System.Text.Encoding.Latin1.GetString(editor.ToBytes());
        Assert.Contains("/Font << /Helv ", filled);
        Assert.Contains("/Helv 12 Tf", filled);
    }

    [Fact]
    public void ManyFieldsAreQuick()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        var clock = System.Diagnostics.Stopwatch.StartNew();
        for (int i = 0; i < 2000; i++)
        {
            page.AddTextField("f" + i, 10 + i % 50, 10 + i % 700, 50, 12, "x");
        }
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        for (int i = 0; i < 2000; i += 2)
        {
            editor.SetField("f" + i, "y");
        }
        editor.FlattenFields();
        Assert.Empty(new PdfReader(editor.ToBytes()).GetFields());
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(20));
    }
}
