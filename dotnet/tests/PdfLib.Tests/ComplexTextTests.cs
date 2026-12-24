using System.Buffers.Binary;
using System.Diagnostics;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class ComplexTextTests
{
    /// <summary>Built the same way in the Python and Java suites.</summary>
    private const string ComplexSha256 = "69f93766d90c47277bd0845b05e618cbb445380c9795d213ff023cd10a46e356";

    private const string Text = "لَا ملّم (12) بلا رم";

    private static TrueTypeFont LoadFont() => TrueTypeFont.Open(TestData("font-complex.ttf"));

    private static byte[] Sample()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        TrueTypeFont f = LoadFont();
        page.DrawText(Text, 72, 760, f, 20);
        page.DrawText("ae1 a\u0301 אבּ", 72, 730, f, 20);
        page.DrawTextBox(Text + " " + "بلمهرلاملمهلملململمه" + "\nae\n" + Text, 72, 710, 110, f, 16, align: Align.Right);
        var table = new Table(1, 2) { Font = f, Size = 12, Align = Align.Center };
        table.AddRow("لم", "بلا رم لم مهر لام لا بلم");
        page.DrawTable(table, 300, 700, 120);
        page.AddFreeText(300, 500, 100, 60, "ملم لا بلا رم لا", f, 14, align: Align.Right);
        page.AddStamp(300, 400, 100, 40, "لا", font: f);
        page.AddTextField("box", 72, 300, 90, 80, "رم لا بلا\nملم لا بلم مهر",
            new FieldOptions { Font = f, Size = 14, Multiline = true, Align = Align.Right });
        page.AddTextField("line", 72, 250, 90, 20, "لا رم", new FieldOptions { Font = f, Size = 0 });
        page.AddComboBox("choice", 72, 200, 90, 20, new[] { "لا", "بلا" }, "بلا", new FieldOptions { Font = f });
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(ComplexSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());
    }

    internal static string Described(TextLine line) => $"{line.Width} " + string.Join(" ", line.Parts.Select(part =>
    {
        string said = part.Said.Length == 0 ? "" : "[" + string.Join(" ",
            part.Said[1..].EnumerateRunes().Select(r => r.Value.ToString("X4", CultureInfo.InvariantCulture))) + "]";
        return $"{part.Rise}{said}:" + string.Join(",",
            part.Items.Select(i => i is byte[] b ? Convert.ToHexString(b).ToLowerInvariant() : $"{i}"));
    }));

    private static int[] Hex(string numbers) =>
        numbers.Split(' ', StringSplitOptions.RemoveEmptyEntries).Select(n => Convert.ToInt32(n, 16)).ToArray();

    [Fact]
    public void ShapingVectors()
    {
        TrueTypeFont f = LoadFont();
        string[] rows = File.ReadAllLines(TestData("complex-text.txt"));
        Assert.Equal(260, rows.Length);
        foreach (string row in rows)
        {
            string[] parts = row.Split('\t');
            string text = string.Concat(Hex(parts[0]).Select(c => new Rune(c).ToString()));
            Assert.Equal(parts[0] + ": " + parts[1], parts[0] + ": " + Described(f.Line(text)));
            Assert.Equal(f.Line(text).Codes, f.Encode(text));
        }
    }

    [Fact]
    public void BidiVectors()
    {
        int count = 0;
        foreach (string row in File.ReadLines(TestData("bidi.txt")).Where(r => !r.StartsWith('#')))
        {
            string[] parts = row.Split(';');
            int[] chars = Hex(parts[0]);
            var (levels, baseLevel) = UnicodeText.Levels(chars, parts[1] == "2" ? -1 : int.Parse(parts[1]));
            Assert.Equal(int.Parse(parts[2]), baseLevel);
            levels = UnicodeText.LineLevels(chars, levels, baseLevel);
            string[] expected = parts[3].Split(' ', StringSplitOptions.RemoveEmptyEntries);
            Assert.True(expected.Zip(levels).All(p => p.First == "x" || int.Parse(p.First) == p.Second), row);
            IEnumerable<int> seen = UnicodeText.VisualRuns(levels).SelectMany(run =>
            {
                IEnumerable<int> places = Enumerable.Range(run[0], run[1] - run[0]);
                return (run[2] & 1) != 0 ? places.Reverse() : places;
            });
            Assert.Equal(parts[4].Trim(), string.Join(" ", seen.Where(i => expected[i] != "x")));
            count++;
        }
        Assert.Equal(652, count);
    }

    [Fact]
    public void SimpleTextIsAsBefore()
    {
        Assert.Empty(LoadFont().Line("ae 12.").Glyphs);
        Assert.False(UnicodeText.IsComplex("Ünïcödé — “text” 漢字"));
        var doc = new Document();
        doc.AddPage().DrawText("ae", 72, 700, LoadFont());
        Assert.DoesNotContain("ActualText", Encoding.Latin1.GetString(doc.ToBytes()));
    }

    [Fact]
    public void Wrapping()
    {
        TrueTypeFont f = LoadFont();
        const string text = "لا بلم رم ملم لام مهر";
        Assert.Equal(f.Encode(text), Assert.Single(f.Wrap(text, 20, 1000)));
        // Lines are made in reading order: the first line has the first words.
        Assert.Equal(new[] { f.Encode("لا"), f.Encode("رم") }, f.Wrap("لا رم", 20, f.Width("رم", 20) + 1));
        // A word that is cut keeps its joined forms: the pieces are those of the whole word.
        const string word = "ململململ";
        List<byte[]> pieces = f.Wrap(word, 20, 30);
        Assert.True(pieces.Count > 1);
        Assert.Equal(f.Encode(word), Enumerable.Reverse(pieces).SelectMany(p => p).ToArray());
        Assert.Single(f.Wrap("رَََ", 20, 1)); // marks stay with their letter
    }

    [Fact]
    public void WrappingTakesLinearWork()
    {
        TrueTypeFont f = LoadFont();
        var watch = Stopwatch.StartNew();
        f.Wrap(string.Concat(Enumerable.Repeat("لا بلم رم ملم ", 1500)), 10, 1e9); // one line of 21,000 characters
        f.Wrap(string.Concat(Enumerable.Repeat("لم", 3000)), 10, 40);
        Assert.True(watch.Elapsed.TotalSeconds < 30);
    }

    [Fact]
    public void TextExtractsInReadingOrder()
    {
        byte[] data = Sample();
        string[] text = new PdfReader(data).ExtractText(0).Split('\n');
        Assert.Equal("ae1 a\u0301 אבּ", text[1]);
        Assert.StartsWith("لَا", text[0], StringComparison.Ordinal); // the mark is on the first part of the ligature
        TrueTypeFont f = LoadFont();
        var rng = new Random(4);
        for (int n = 0; n < 40; n++)
        {
            string line = string.Join(" ", Enumerable.Range(0, rng.Next(1, 6)).Select(_ => string.Concat(
                Enumerable.Range(0, rng.Next(1, 6)).Select(_ => "ابلمهر"[rng.Next(6)] + (rng.Next(4) == 0 ? "\u064e" : "")))));
            var doc = new Document();
            doc.AddPage().DrawText(line, 72, 700, f, n % 2 == 0 ? 8 : 20);
            Assert.Equal(line, new PdfReader(doc.ToBytes()).ExtractText(0));
        }
        using var pdf = PdfDocument.Open(data);
        Assert.Contains("12", pdf.GetPage(1).Text);
    }

    [Fact]
    public void ActualTextOfOtherFiles()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        page.DrawText("x", 0, 0);
        page.Content.Raw(Encoding.ASCII.GetBytes(
            "BT /F1 12 Tf 72 700 Td /Span <</ActualText (whole)>> BDC (pa) Tj (rts) Tj EMC ( after) Tj ET "
            + "BT /F1 12 Tf 72 680 Td /P /M0 BDC /Span <</ActualText (inner)>> BDC (x) Tj EMC (y) Tj EMC (z) Tj ET"));
        Assert.Equal(new[] { "whole after", "inneryz" }, new PdfReader(doc.ToBytes()).ExtractText(0).Split('\n')[..2]);
    }

    [Theory]
    [InlineData("السعر 1,250 ريال (خصم 10%) في 2026")]
    [InlineData("שלום לכולם, world!")]
    [InlineData("The word שלום is here")]
    [InlineData("abc 12")]
    [InlineData("10% في")]
    public void RightToLeftLinesOfOtherFiles(string text)
    {
        Assert.Equal(text, UnicodeText.ToLogical(UnicodeText.ToVisual(text)));
    }

    [Fact]
    public void RedactionRemovesTheWords()
    {
        var doc = new Document();
        doc.AddPage().DrawText("بر لا", 72, 700, LoadFont(), 20);
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        editor.Page(0).Redact(60, 690, 200, 40);
        byte[] data = editor.ToBytes();
        Assert.Equal("", new PdfReader(data).ExtractText(0));
        Assert.DoesNotContain("ActualText", Encoding.Latin1.GetString(data));
    }

    [Fact]
    public void CharactersTheFontDoesNotHave()
    {
        TrueTypeFont f = LoadFont();
        Assert.True(f.CanEncode("لا\u200f\u200d"));
        Assert.False(f.CanEncode("لاش"));
        Assert.Contains("U+0634", Assert.Throws<ArgumentException>(() => f.Encode("لاش")).Message);
    }

    [Fact]
    public void Switches()
    {
        TrueTypeFont f = LoadFont();
        byte[] joined = f.Encode("لا");
        f.Ligatures = false;
        Assert.Equal(joined, f.Encode("لا")); // a required ligature
        long wide = f.Line("رم").Width;
        f.Kerning = false;
        Assert.NotEqual(wide, f.Line("رم").Width);
    }

    [Fact]
    public void FieldsFilledIn()
    {
        const string text = "رم لا بلا ملم لا بلم مهر";
        var doc = new Document();
        doc.AddPage().AddTextField("box", 72, 300, 90, 80, "", new FieldOptions { Multiline = true });
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        editor.SetField("box", text, LoadFont());
        Assert.Equal(text, new PdfReader(editor.ToBytes()).GetFields()[0].Value);
    }

    private static int Record(byte[] font, string tag)
    {
        int record = 12;
        while (Encoding.Latin1.GetString(font, record, 4) != tag)
        {
            record += 16;
        }
        return record;
    }

    [Theory]
    [InlineData("GSUB")]
    [InlineData("GPOS")]
    [InlineData("GDEF")]
    public void DamagedTablesDrawAllTheSame(string tag)
    {
        byte[] original = File.ReadAllBytes(TestData("font-complex.ttf"));
        int record = Record(original, tag);
        int offset = BinaryPrimitives.ReadInt32BigEndian(original.AsSpan(record + 8));
        int length = BinaryPrimitives.ReadInt32BigEndian(original.AsSpan(record + 12));
        var rng = new Random(11);
        for (int n = 0; n < 300; n++)
        {
            byte[] data = (byte[])original.Clone();
            for (int k = rng.Next(8); k >= 0; k--)
            {
                data[offset + rng.Next(length)] = (byte)(rng.Next(4) == 0 ? 255 : rng.Next(256));
            }
            var doc = new Document();
            doc.AddPage().DrawTextBox(Text + " a\u0301e1", 72, 700, 60, new TrueTypeFont(data));
            new PdfReader(doc.ToBytes()).ExtractText(0);
        }
    }

    /// <summary>Every script record leads to one script, whose features all have the same many lookups.</summary>
    [Fact]
    public void LayoutTablesThatRepeatThemselves()
    {
        const int count = 8000, scripts = 10 + 2 + 6000 + 4 + 4000;
        var table = new List<byte>();
        void Put(params int[] values) => table.AddRange(values.SelectMany(v => new[] { (byte)(v >> 8), (byte)v }));
        Put(1, 0, scripts, 10, scripts - 4, 1000);
        for (int i = 0; i < 1000; i++)
        {
            table.AddRange("liga"u8.ToArray());
            Put(6002);
        }
        Put(0, 2000);
        table.AddRange(new byte[4000]);
        Put(count);
        for (int i = 0; i < count; i++)
        {
            table.AddRange(Encoding.ASCII.GetBytes(i.ToString("D4", CultureInfo.InvariantCulture)));
            Put(2 + 6 * count);
        }
        Put(4, 0, 0, 0xFFFF, 1000);
        Put(Enumerable.Range(0, 1000).ToArray());
        byte[] original = File.ReadAllBytes(TestData("font-shaping.ttf"));
        byte[] data = original.Concat(table).ToArray();
        int record = Record(data, "GSUB");
        BinaryPrimitives.WriteInt32BigEndian(data.AsSpan(record + 8), original.Length);
        BinaryPrimitives.WriteInt32BigEndian(data.AsSpan(record + 12), table.Count);
        var watch = Stopwatch.StartNew();
        new TrueTypeFont(data).Encode("fi");
        Assert.True(watch.Elapsed.TotalSeconds < 5);
    }

    private static byte[] Words(params int[] values) =>
        values.SelectMany(v => new[] { (byte)(v >> 8), (byte)v }).ToArray();

    private static byte[] Same(int count, int value) => Words(Enumerable.Repeat(value, count).ToArray());

    /// <summary>A GSUB table whose <c>ccmp</c> feature has the same lookup many times.</summary>
    private static byte[] SubstitutionTable(int lookups, params byte[][] lookup) =>
        Words(1, 0, 10, 30, 42 + 2 * lookups, 1).Concat("DFLT"u8.ToArray()).Concat(Words(8, 4, 0, 0, 0xFFFF, 1, 0, 1))
            .Concat("ccmp"u8.ToArray()).Concat(Words(8, 0, lookups)).Concat(Words(Enumerable.Range(0, lookups).ToArray()))
            .Concat(Words(lookups)).Concat(Same(lookups, 2 + 2 * lookups)).Concat(lookup.SelectMany(part => part))
            .ToArray();

    /// <summary>Each table asks for much more work than a run of text may take, from few bytes.</summary>
    [Theory]
    [InlineData("sequences")]
    [InlineData("subtables")]
    [InlineData("reverse")]
    public void WorkIsLimited(string kind)
    {
        byte[] table = kind switch
        {
            // Subtables that all replace a glyph with the same 65535 glyphs.
            "sequences" => SubstitutionTable(1, Words(2, 0, 30000), Same(30000, 60006), Words(1, 1030, 512),
                Same(512, 1040), Words(2, 1, 0, 0xFFFF, 0, 0xFFFF), new byte[131070]),
            // Subtables that cover none of the glyphs.
            "subtables" => SubstitutionTable(15, Words(1, 0, 30000), Same(30000, 60006), Words(1, 6, 0, 1, 1, 0xFFFF)),
            // Reverse chaining that covers none of the glyphs.
            _ => SubstitutionTable(30000, Words(8, 0, 1, 8, 1, 6, 0, 1, 1, 0xFFFF)),
        };
        byte[] original = File.ReadAllBytes(TestData("font-complex.ttf"));
        byte[] data = original.Concat(table).ToArray();
        int record = Record(data, "GSUB");
        BinaryPrimitives.WriteInt32BigEndian(data.AsSpan(record + 8), original.Length);
        BinaryPrimitives.WriteInt32BigEndian(data.AsSpan(record + 12), table.Length);
        var font = new TrueTypeFont(data);
        var watch = Stopwatch.StartNew();
        new Document().AddPage().DrawText("لا بلم مهر", 72, 700, font);
        Assert.True(watch.Elapsed.TotalSeconds < 5);
        Assert.True(font.LayoutTables().GlyphSubstitutions.Damaged);
    }
}
