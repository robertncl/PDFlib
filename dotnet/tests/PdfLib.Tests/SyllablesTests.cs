using System.Buffers.Binary;
using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class SyllablesTests
{
    /// <summary>Built the same way in the Python and Java suites.</summary>
    private const string SyllablesSha256 = "1c42bb9f02e06a808f3a68db45e32f0c37237714ec22bdea2ebb633f2f5e982d";

    /// <summary>Devanagari, Bengali, Kannada, Malayalam, Telugu, Sinhala, Khmer, Myanmar and Thai.</summary>
    private static readonly string[] Lines =
    {
        "क्षि र्कं त्न क़ त्र",
        "র্ক ক্ব ক্য কে কো",
        "ರ್ಕ ಕ್ತ ಕಿ",
        "ക്ര ക്യ കൊ ല്ക",
        "క్త కై ర్\u200dక",
        "ක්\u200dර ර්\u200dක කො",
        "ស្ត្រ ម្ម កើ កោ",
        "င်္က ကြ ကေ က္တ",
        "น้ำ เก่ำ",
    };

    private const string Word = "क्षिर्कंत्नक़त्रक्षिर्कंत्न";

    private static TrueTypeFont LoadFont() => TrueTypeFont.Open(TestData("font-syllables.ttf"));

    private static byte[] Sample()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        TrueTypeFont f = LoadFont();
        for (int i = 0; i < Lines.Length; i++)
        {
            page.DrawText(Lines[i], 72, 760 - 30 * i, f, 20);
        }
        page.DrawTextBox(string.Join(" ", Lines), 72, 460, 130, f, 16);
        page.DrawTextBox(Word, 300, 460, 60, f, 16);
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(SyllablesSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());
    }

    [Fact]
    public void Vectors()
    {
        TrueTypeFont f = LoadFont();
        string[] rows = File.ReadAllLines(TestData("syllables.txt"));
        Assert.Equal(405, rows.Length);
        foreach (string row in rows)
        {
            string[] parts = row.Split('\t');
            string text = string.Concat(parts[0].Split(' ').Select(c => new Rune(Convert.ToInt32(c, 16)).ToString()));
            Assert.Equal(parts[0] + ": " + parts[1], parts[0] + ": " + ComplexTextTests.Described(f.Line(text)));
        }
    }

    [Fact]
    public void TextIsExtractedInItsOwnOrder()
    {
        TrueTypeFont f = LoadFont();
        var doc = new Document();
        foreach (string text in Lines)
        {
            doc.AddPage().DrawText(text, 72, 700, f, 20);
        }
        var reader = new PdfReader(doc.ToBytes());
        static string Plain(string s) => s.Replace("\u200c", "").Replace("\u200d", "");
        for (int i = 0; i < Lines.Length; i++)
        {
            Assert.Equal(Plain(Lines[i]), Plain(reader.ExtractText(i)));
        }
    }

    [Fact]
    public void LinesBreakBetweenSyllables()
    {
        TrueTypeFont f = LoadFont();
        var paragraph = new Paragraph(f, Word, true);
        IEnumerable<int> starts = Syllables.Of(UnicodeText.CodePoints(Word), "deva").Select(s => s.Start);
        Assert.Equal(starts, Enumerable.Range(0, Word.Length).Where(paragraph.CanBreak));
        // Thai vowel signs stay with the letters they are written before and after.
        var thai = new Paragraph(f, "\u0e01\u0e32\u0e01\u0e48\u0e33\u0e01", true);
        Assert.Equal(new[] { 2, 5 }, Enumerable.Range(1, 5).Where(thai.CanBreak));
    }

    [Fact]
    public void OnlyTheseScriptsAreComplex()
    {
        Assert.True(UnicodeText.IsComplex("\u0915") && UnicodeText.IsComplex("\u0e01") && UnicodeText.IsComplex("\u1780"));
        Assert.False(UnicodeText.IsComplex("ae \u00a0\u00d7\u25cc\u200d"));
    }

    [Fact]
    public void DamagedTables()
    {
        byte[] data = File.ReadAllBytes(TestData("font-syllables.ttf"));
        string text = string.Join(" ", Lines);
        var random = new Random(7);
        for (int n = 0; n < 150; n++)
        {
            byte[] broken = (byte[])data.Clone();
            int table = 12 + 16 * random.Next(3); // GDEF, GPOS and GSUB come first
            int offset = BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(table + 8));
            int length = BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(table + 12));
            for (int k = random.Next(30); k >= 0; k--)
            {
                broken[offset + random.Next(length)] = (byte)random.Next(256);
            }
            var doc = new Document();
            doc.AddPage().DrawText(text, 72, 700, new TrueTypeFont(broken), 12);
            Assert.NotEmpty(doc.ToBytes());
        }
    }

    [Fact]
    public void LongTextIsQuick()
    {
        static string Times(string s, int n) => string.Concat(Enumerable.Repeat(s, n));
        TrueTypeFont f = LoadFont();
        var watch = Stopwatch.StartNew();
        f.Line(Times("\u0915\u094d", 4000)); // one syllable
        f.Line(Times("\u0930\u094d\u0915\u093f", 3000));
        f.Line(Times("\u093f", 6000));
        f.Line("\u1000" + Times("\u1031\u102f\u1032", 3000));
        f.Line(Times("\u0e48", 5000) + Times("\u0e33", 3000));
        Assert.True(watch.Elapsed.TotalSeconds < 20, watch.Elapsed.ToString());
    }

    [Fact]
    public void ThreadsCanShareAFont()
    {
        TrueTypeFont f = LoadFont();
        string text = string.Join(" ", Lines);
        string expected = ComplexTextTests.Described(LoadFont().Line(text));
        Assert.True(Enumerable.Range(0, 400).AsParallel()
            .All(i => ComplexTextTests.Described(f.Line(text)) == expected));
    }
}
