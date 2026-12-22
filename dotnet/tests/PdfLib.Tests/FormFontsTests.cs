using System.Security.Cryptography;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class FormFontsTests
{
    // Built the same way in the Python and Java suites.
    private const string FormSha256 = "529fa576912c8adf77d9ba5f4242487be4f5eb23113fb23867740fe6909314c4";
    private const string FilledSha256 = "1633ea501a41d7844b8dd25e46b12d876f5d06da49bd76f637db2057c30d6401";

    private static byte[] Sample()
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf")), kerned = TrueTypeFont.Open(TestData("font-kern.ttf"));
        var doc = new Document { PdfUa = true, PdfA = "2A", Language = "en" };
        doc.Info.Title = "Form";
        Page page = doc.AddPage();
        page.AddTextField("name", 72, 700, 200, 20, "Привет 中文", new FieldOptions { Font = font, Tooltip = "Your name" });
        page.AddTextField("notes", 72, 640, 60, 50, "Hello world\nHello",
            new FieldOptions { Font = font, Size = 10, Multiline = true, Align = Align.Right, Tooltip = "Notes" });
        page.AddTextField("fixed", 72, 600, 200, 20, "AVAV",
            new FieldOptions { Font = kerned, Size = 0, ReadOnly = true, Tooltip = "Fixed" });
        page.AddTextField("secret", 72, 570, 200, 20, "", new FieldOptions { Font = font, Password = true, Tooltip = "Secret" });
        page.AddComboBox("greeting", 72, 540, 100, 18, new[] { "Hello", "Привет" }, "Привет",
            new FieldOptions { Font = font, Editable = true, Tooltip = "Greeting" });
        page.AddListBox("word", 72, 480, 100, 40, new[] { "Hello", "world" }, "world",
            new FieldOptions { Font = font, Tooltip = "Word" });
        page.AddCheckbox("agree", 72, 450, isChecked: true, options: new FieldOptions { Tooltip = "I agree" });
        page.AddRadioGroup("size", new[] { ("S", 72.0, 420.0), ("L", 100.0, 420.0) }, "L",
            options: new FieldOptions { Tooltip = "Size" });
        page.AddFreeText(300, 700, 100, 40, "Hello world\n中文", font, 12, align: Align.Center);
        page.AddStamp(300, 640, 100, 30, "Hello", font: font);
        return doc.ToBytes();
    }

    private static byte[] Fill(byte[] data)
    {
        var editor = new Editor(new PdfReader(data));
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        editor.SetField("name", "Hello 中", font);
        editor.SetField("notes", "中文 中文\n!", font);
        editor.SetField("word", "Hello", font);
        editor.SetField("agree", false);
        return editor.ToBytes();
    }

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(FormSha256, Sha256(Sample()));
        Assert.Equal(FilledSha256, Sha256(Fill(Sample())));
    }

    [Fact]
    public void WhatIsRefused()
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        Page page = new Document().AddPage();
        Assert.Throws<ArgumentException>(() => page.AddTextField("a", 1, 1, 99, 20, "Q", new FieldOptions { Font = font }));
        var editor = new Editor(new PdfReader(Sample()));
        Assert.Throws<ArgumentException>(() => editor.SetField("agree", "Yes", font));
        var doc = new Document { PdfUa = true, Language = "en" };
        doc.Info.Title = "Form";
        doc.AddPage().AddTextField("a", 1, 1, 99, 20, "", new FieldOptions { Font = font });
        Assert.Contains("tooltip", Assert.Throws<InvalidOperationException>(() => doc.ToBytes()).Message);
    }
}
