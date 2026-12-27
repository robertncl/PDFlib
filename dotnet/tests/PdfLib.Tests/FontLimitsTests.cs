using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>
/// Fonts, CMaps and content that are small in the file and big in memory, or cheap to write and slow to look up:
/// what is read of them, how the work for a page is counted, and that all of it is quick.
/// </summary>
[Collection("TextExtractor")] // tests there change the operation limit, so they run one at a time
public class FontLimitsTests
{
    private const string CMapText =
        "2 beginbfchar <0001> <0066> <0002> <00660069006C> endbfchar 1 beginbfrange <0003> <0009> <0041> endbfrange";

    private static string Times(string text, int count) => string.Concat(Enumerable.Repeat(text, count));

    private static string Join(int count, string separator, Func<int, string> part) =>
        string.Join(separator, Enumerable.Range(0, count).Select(part));

    private static string Stream(string data) => $"<</Length {data.Length}>>stream\n{data}\nendstream";

    private static string Composite(string entries, string widths = "[]") =>
        $"<</Type/Font/Subtype/Type0{entries}/DescendantFonts[<</W {widths}/DW 500>>]>>";

    /// <summary>A file whose pages have <paramref name="content"/>, and as F0, F1... the objects from 20 on as fonts.</summary>
    private static SharedObjectsTests.Pdf Page(string content, int fonts = 1, int pages = 1) => new SharedObjectsTests.Pdf
    {
        Page = $"/Contents 5 0 R/Resources<</Font<<{Join(fonts, " ", i => $"/F{i} {20 + i} 0 R")}>>>>", Pages = pages,
    }.Put(5, Stream(content));

    private static PdfReader WithFonts(string content) => Page(content, 9)
        .Put(20, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding<</Differences 30 0 R>>>>")
        .Put(21, "<</Type/Font/Subtype/Type1/BaseFont/Times-Roman/Encoding<</Differences 30 0 R>>>>")
        .Put(22, Composite("/Encoding/Identity-H/ToUnicode 31 0 R", "32 0 R/W2 34 0 R"))
        .Put(23, Composite("/Encoding/Identity-V/ToUnicode 31 0 R", "32 0 R/W2 34 0 R"))
        .Put(30, "[" + Times("65/A/B/C/D/E/F/G ", 3) + "]")
        .Put(31, Stream(CMapText))
        .Put(32, "[" + Times("1[500 600] 3 9 700 ", 4) + "]")
        .Put(24, Composite("/Encoding 33 0 R", "32 0 R"))
        .Put(33, Stream("1 begincidchar <0001> 5 endcidchar").Replace("<</", "<</UseCMap 31 0 R/"))
        .Put(34, "[" + Times("1[-500 440 880] 3 9 -700 440 880 ", 4) + "]")
        .Put(25, Composite("/Encoding/Identity-V", "32 0 R/W2 34 0 R"))
        .Put(26, "<</Type/Font/Subtype/Type3/FirstChar 65/Widths 32 0 R>>")
        .Put(27, "<</Type/Font/Subtype/Type3/FirstChar 65/Widths 35 0 R>>")
        .Put(28, "<</Type/Font/Subtype/Type1/FirstChar 65/Widths 35 0 R>>")
        .Put(35, "[" + Times("500 ", 1000) + "]").Open();

    [Fact]
    public void RangesFindTheFirstThatHoldsANumber()
    {
        var random = new Random(7);
        for (int run = 0; run < 180; run++)
        {
            int count = new[] { 0, 1, 2, 3, 10, 60 }[run % 6];
            var ranges = new List<(long First, long Last)>();
            for (int i = 0; i < count; i++)
            {
                int first = random.Next(100);
                ranges.Add((first, first + new[] { 0, 1, 5, 90 }[random.Next(4)]));
            }
            var found = new CMap.Ranges(ranges);
            for (int number = -2; number < 200; number++)
            {
                Assert.Equal(ranges.FindIndex(range => range.First <= number && number <= range.Last), found.Find(number));
            }
        }
    }

    [Fact]
    public void CodesOfDifferentSizes()
    {
        var random = new Random(8);
        byte[] Bytes(int size, int below) => Enumerable.Range(0, size).Select(_ => (byte)random.Next(below)).ToArray();
        for (int run = 0; run < 200; run++)
        {
            var spaces = new CMap.CodeSpaces();
            var ranges = new List<(byte[] Low, byte[] High)>();
            for (int i = random.Next(1, 80); i > 0; i--)
            {
                int size = random.Next(1, 5);
                ranges.Add((Bytes(size, 8), Bytes(size, 8)));
                spaces.Add(ranges[^1].Low, ranges[^1].High);
            }
            for (int i = 0; i < 50; i++)
            {
                byte[] data = Bytes(random.Next(1, 6), 9);
                // The size of each range, and how many of the bytes are in it before one that is not.
                List<(int Size, int Count)> having = ranges.Select(range => (range.Low.Length, Enumerable
                    .Range(0, Math.Min(range.Low.Length, data.Length))
                    .TakeWhile(k => range.Low[k] <= data[k] && data[k] <= range.High[k]).Count())).ToList();
                int most = having.Max(range => range.Count);
                int expected = having.Where(range => range.Count == range.Size).Select(range => range.Size)
                    .DefaultIfEmpty(having.Where(range => range.Count == most).Min(range => range.Size)).Min();
                Assert.Equal(expected, spaces.Size(data, 0));
            }
        }
    }

    [Fact]
    public void TheLastTextAndTheFirstCidOfACodeCount()
    {
        CMap cmap = CMap.Parse(B("3 beginbfchar <01> <0061> <02> <0062> <02> <0063> endbfchar "
            + "2 beginbfrange <02> <05> <0041> <04> <06> [<0078> /y] endbfrange "
            + "1 beginbfchar <05> <007A> endbfchar "
            + "2 begincidrange <01> <04> 10 <03> <06> 20 endcidrange "
            + "2 begincidchar <04> 30 <04> 31 endcidchar"));
        Assert.Equal(new[] { null, "a", "A", "B", "x", "z", null, null },
            Enumerable.Range(0, 8).Select(code => cmap.TextOf(1, code)));
        Assert.Equal(new long?[] { null, 10, 11, 12, 31, 22, 23, null },
            Enumerable.Range(0, 8).Select(code => cmap.CidOf(CMap.Key(1, code))));
        Assert.Null(cmap.CidOf(CMap.Key(2, 1))); // a code of two bytes is another one
    }

    [Fact]
    public void ATextHasAtMost512Bytes()
    {
        CMap cmap = CMap.Parse(B(
            $"3 beginbfchar <01> <{Times("0041", 256)}> <02> <{Times("0041", 257)}> <03> /uni{Times("0041", 257)} endbfchar"));
        Assert.Equal(new string('A', 256), cmap.TextOf(1, 1));
        Assert.Null(cmap.TextOf(1, 2));
        Assert.Null(cmap.TextOf(1, 3));
    }

    [Fact]
    public void ACMapHasAtMost262144Operations()
    {
        string block = "100 beginbfchar " + Join(100, "", i => $"<{i:X2}> <0041> ") + "endbfchar ";
        CMap cmap = CMap.Parse(B("1 beginbfchar <FE> <0061> endbfchar " + Times(block, 2700) + "1 beginbfchar <FF> <0061> endbfchar "));
        Assert.Equal("a", cmap.TextOf(1, 0xFE));
        Assert.Null(cmap.TextOf(1, 0xFF));
        Assert.InRange(cmap.Work, CMap.MaxWork - 101, CMap.MaxWork); // each block is 102
    }

    [Fact]
    public void AnOperatorHasAtMost1048576Operands()
    {
        var content = new ContentReader(B(Times("0 ", ContentReader.MaxOperands) + "n n"));
        Assert.True(content.Next());
        Assert.Equal(ContentReader.MaxOperands, content.Size);
        Assert.True(content.Next());
        Assert.Equal(0, content.Size);
        Assert.False(content.Next());
        Assert.False(new ContentReader(B("[" + Times("0 ", ContentReader.MaxOperands) + "] n")).Next());
        Assert.False(new ContentReader(B("<</A[" + Times("/B ", ContentReader.MaxOperands) + "]>> n")).Next());
    }

    [Fact]
    public void OperandsAreCounted()
    {
        var content = new ContentReader(B("q 1 2 3 [4 5] /A <</B [6 [7]] /C 8>> [[[]]] x BI /W 1 /D [0 1] /H 1 ID x EI"));
        foreach (var expected in new[] { ("q", 0), ("x", 7 + 2 + 5 + 2), ("BI", 3 + 2) })
        {
            Assert.True(content.Next());
            Assert.Equal(expected, (content.Operator, content.Size));
        }
        Assert.False(content.Next());
    }

    [Theory]
    [InlineData(") > ] { } x", 5)]
    [InlineData("(a\\n\\(b\\)(c)\r\r\nd\\\r\ne) x", 1 + 8)]
    [InlineData("/A#20B#C /D x", 2 + 2)]
    [InlineData("[(a\\n)/B#20(b\\))[(\\t)]]) (\\\\) x", 1 + 4 + 1 + 4 + 1 + 1 + 1)]
    [InlineData("<</A#20 (b\\n)/C(())>> x", 1 + 2 + 1 + 1 + 2)]
    [InlineData("[1 y ) 2 --5 >>] <</A[y]>> x", 1 + 7 + 1 + 1 + 1)] // what an array leaves out
    [InlineData("%a\n1 %b\n %c\r\n%)>]\n2 x", 2)] // but comments do not count
    public void WhatIsReadPieceByPieceIsCounted(string text, int size)
    {
        var content = new ContentReader(B(text));
        Assert.True(content.Next());
        Assert.Equal(("x", size), (content.Operator, content.Size));
        Assert.False(content.Next());
    }

    [Fact]
    public void AnOperatorHasAtMost1048576Pieces()
    {
        const int most = ContentReader.MaxOperands;
        foreach (string text in new[]
        {
            Times(")", most + 1), "(" + Times("\\n", most) + ")", "/" + Times("#41", most),
            Times("(", most / 2 + 2) + Times(")", most / 2 + 2),
        })
        {
            Assert.False(new ContentReader(B(text + " n")).Next());
        }
        var content = new ContentReader(B("(" + Times("\\n", most - 1) + ") n n"));
        Assert.True(content.Next());
        Assert.Equal(most, content.Size);
        Assert.True(content.Next());
        Assert.Equal(0, content.Size);
    }

    [Fact]
    public void ManyComments()
    {
        string text = Times("%\n", 3000) + "1 " + Times("%\n", 3000) + "[2 " + Times("% x\r\n", 3000) + "3] n"
            + Times(" %", 3000) + "\nn";
        var content = new ContentReader(B(text));
        Assert.True(content.Next());
        string where = text[content.Start..content.End];
        Assert.True(where.StartsWith("1 ", StringComparison.Ordinal) && where.EndsWith(" n", StringComparison.Ordinal));
        Assert.Equal(4, content.Size);
        Assert.True(content.Next());
        Assert.Equal("n", text[content.Start..content.End]);
        Assert.False(content.Next());
    }

    [Theory]
    [InlineData(" EI")]
    [InlineData("  EI")]
    [InlineData(" xEI EIx EI")]
    [InlineData("\nEIEI EI/\nEI")]
    public void TheEndOfAnInlineImage(string data)
    {
        var content = new ContentReader(B("BI/W 1 ID" + data + " n"));
        Assert.True(content.Next());
        Assert.Equal(("BI", 9 + data.Length), (content.Operator, content.End));
        Assert.True(content.Next());
        Assert.Equal(("n", 11 + data.Length), (content.Operator, content.End));
    }

    [Fact]
    public void AnInlineImageWithoutAnEnd()
    {
        var content = new ContentReader(B("BI ID EIx xEI"));
        Assert.True(content.Next());
        Assert.Equal(13, content.End); // to the end of the content
        Assert.False(content.Next());
    }

    [Theory] // The same in Python, Java and .NET: the content, and what it counts as, with 1 for its operator.
    [InlineData("q", 1)]
    [InlineData("1 2 3 4 5 6 7 cm", 1)]
    [InlineData("1 2 3 4 5 6 7 8 cm", 1 + 1)]
    [InlineData("/P <</A [1 2 3 4 5 6 7 8 9 10 11 12 13 14]>> BDC", 1 + 2)]
    [InlineData("(12345678) Tj", 1)] // no font
    [InlineData("/F0 9 Tf", 1 + 100 + 24 / 8)]
    [InlineData("/F0 9 Tf /F0 9 Tf", 1 + 100 + 24 / 8 + 1)]
    [InlineData("/F0 9 Tf /F1 9 Tf", 1 + 100 + 24 / 8 + 1 + 100)]
    [InlineData("/F2 9 Tf", 1 + 100 + (1 + 1 + 4 / 2 + 1 + 1 + 3 / 2) + 20 / 8)]
    [InlineData("/F2 9 Tf /F3 9 Tf", 1 + 100 + 7 + 20 / 8 + 1 + 100 + 28 / 8)] // only vertical text needs W2
    [InlineData("/F3 9 Tf /F5 9 Tf", 1 + 100 + 7 + 20 / 8 + 28 / 8 + 1 + 100)]
    [InlineData("/F0 9 Tf (1234567) Tj", 104 + 1 + 1)]
    [InlineData("/F0 9 Tf (12345678) Tj", 104 + 1 + 2)]
    [InlineData("/F0 9 Tf [(1234) 5 (12345678) (1)] TJ", 104 + 1 + 5 / 8 + 1 + 1 + 1 + 2 + 1)]
    [InlineData("/F2 9 Tf <0001000200020001> Tj", 110 + 1 + 2 + 6 / 4)] // two texts of three characters
    [InlineData("/F2 9 Tf /F4 9 Tf", 110 + 1 + 100 + (1 + 1 + 2 / 2) + 7)] // a CMap and the one that it is based on
    [InlineData("/F6 9 Tf /F7 9 Tf", 1 + 100 + 20 / 8 + 1 + 100 + 256 / 8)] // the widths of codes say how large type is
    [InlineData("/F8 9 Tf", 1 + 100)]
    [InlineData("/F8 9 Tf (AB\\201\\201CD\\201E) Tj", 101 + 1 + 8 / 4 + 2)] // each piece before glyphs without a text is work
    [InlineData("BI /W 1 /H 1 /D [0 1 2 3 4] ID x EI", 1 + 1)]
    public void TheWorkForAPage(string content, int work)
    {
        PdfReader reader = WithFonts(content);
        Assert.Equal(work, TextExtractor.Extract(reader, reader.Pages[0]).Operations);
    }

    private static void TooMuch(PdfReader reader) =>
        Assert.Contains("more than 2000000 operators", Assert.Throws<PdfSyntaxException>(() => reader.ExtractText(0)).Message);

    [Fact]
    public void TooMuchWorkForAPage()
    {
        TooMuch(WithFonts("/F0 9 Tf (" + new string('x', 8_000_000) + ") Tj"));
        TooMuch(Page(Join(20_000, " ", i => $"/F{i} 9 Tf"), 20_000).Put(20, 20_000, _ => "<</Type/Font/Subtype/Type3>>").Open());
    }

    [Fact]
    public void TextsOfSingleCodesAreWork()
    {
        // A font of a few hundred bytes gives a text of 256 characters to a code of one byte.
        PdfReader Shown(int count) => Page($"BT /F0 9 Tf ({new string('A', count)}) Tj ET")
            .Put(20, "<</Type/Font/Subtype/Type3/ToUnicode 21 0 R>>")
            .Put(21, Stream($"1 begincodespacerange <00> <FF> endcodespacerange 1 beginbfchar <41> <{Times("0042", 256)}> endbfchar")).Open();
        Assert.Equal(new string('B', 256_000), Shown(1_000).ExtractText(0));
        TooMuch(Shown(100_000));
    }

    [Fact]
    public void WidthsOfCids()
    {
        PdfReader reader = Page(Join(16, "", cid => $"BT /F0 1000 Tf <{cid:X4}> Tj ET "))
            .Put(20, Composite("/Encoding/Identity-H/ToUnicode 21 0 R",
                "[1[100 200] 2[300 400] 2 9 500 5 6 600 7 8 (x) 10[/x 700 99 0 R] 10 12 800 20 10 900 -5[1 2]]"))
            .Put(21, Stream("1 beginbfrange <0000> <000F> <0041> endbfrange")).Open();
        Assert.Equal(new double[] { 500, 100, 200, 400, 500, 500, 500, 500, 500, 500, 800, 700, 800, 500, 500, 500 },
            reader.ExtractChunks(0).Select(chunk => Math.Round(chunk.EndX)));
    }

    [Theory]
    [InlineData("Identity-V", "/DW2[880 -990]", -990)]
    [InlineData("Unknown-V", "/DW2[880 -990]", -990)]
    [InlineData("Identity-V", "/DW2[880]", -1000)]
    [InlineData("Identity-V", "/DW2[(x) -990]", -1000)]
    [InlineData("Identity-V", "/DW2 -990", -1000)]
    [InlineData("Identity-V", "", -1000)]
    public void HeightsOfCids(string encoding, string defaults, double other)
    {
        const string heights = "[1[-100 1 2 -200 1 2] 2[-300 1 2 -400 1 2 -450 1] 2 9 -500 1 2 5 6 -600 1 2 7 8 -650 1 (x)"
            + " 10[/x 1 2 -700 1 2 -750 1 99 0 R] 10 12 -800 1 2 20 10 -900 1 2 -5[1 1 2 2 1 2] 13[-950 1] 14 14 -970 1]";
        PdfReader reader = Page(Join(16, "", cid => $"BT /F0 1000 Tf <{cid:X4}> Tj ET "))
            .Put(20, Composite($"/Encoding/{encoding}/ToUnicode/Identity-H", $"[]{defaults}/W2 {heights}")).Open();
        double[] found = { other, -100, -200, -400, -500, -500, -500, -500, -500, -500, -800, -700, -800, other, other, other };
        Assert.Equal(encoding == "Identity-V" ? found : Enumerable.Repeat(other, 16), // else the CIDs are not known
            reader.ExtractChunks(0).Select(chunk => Math.Round(chunk.EndY)));
    }

    [Theory]
    [InlineData(65, new double[] { 100, 50, 50, 400 })]
    [InlineData(64, new double[] { 50, 50, 400, 500 })]
    [InlineData(61, new double[] { 500, 50, 50, 50 })]
    [InlineData(60, new double[] { 50, 50, 50, 50 })]
    [InlineData(68, new double[] { 50, 50, 50, 100 })]
    [InlineData(69, new double[] { 50, 50, 50, 50 })]
    [InlineData(long.MinValue, new double[] { 50, 50, 50, 50 })]
    [InlineData(long.MaxValue, new double[] { 50, 50, 50, 50 })]
    public void WidthsOfSimpleFonts(long first, double[] widths)
    {
        PdfReader reader = Page(Join(4, "", i => $"BT /F0 1000 Tf ({(char)('A' + i)}) Tj ET "))
            .Put(20, $"<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar {first}/Widths[100 (x) 99 0 R 400 500]"
                + "/FontDescriptor<</MissingWidth 50>>>>").Open();
        Assert.Equal(widths, reader.ExtractChunks(0).Select(chunk => Math.Round(chunk.EndX)));
    }

    [Fact]
    public void FontsThatShareBigArraysAndCMaps()
    {
        const int Count = 2_000;
        PdfReader reader = Page(
                "BT 9 TL " + Join(Count, " ", i => $"/F{i} 9 Tf T* {(i % 2 == 0 ? "<8002>" : "(A)")} Tj") + " ET", Count, 3)
            .Put(20, Count, i => i % 2 == 0 ? Composite("/Encoding 5000 0 R/ToUnicode 5000 0 R", "5001 0 R")
                : "<</Type/Font/Subtype/Type3/FirstChar 0/Widths 5001 0 R/Encoding<</Differences 5002 0 R>>>>")
            .Put(5000, Stream("2 begincodespacerange <00> <7F> <8000> <FFFF> endcodespacerange "
                + Times($"100 beginbfrange {Times("<8000> <80FF> <0041>", 100)} endbfrange ", 100)))
            .Put(5001, $"[{Join(20_000, " ", i => $"{i} {i + 50_000} {i % 1000}")}]")
            .Put(5002, $"[{Times("65/A/B ", 20_000)}]").Open();
        Assert.Equal(Join(Count, "\n", i => i % 2 == 0 ? "C" : "A"), reader.ExtractText(2));
    }

    [Fact]
    public void CodeSpacesThatThreadsShare()
    {
        // As those of the CMaps known by their names are: what is worked out at first must not be seen half done.
        byte[] data = Convert.FromHexString("4182A2B18140FB40");
        const int Threads = 4;
        CMap.CodeSpaces[] spaces = Enumerable.Range(0, 2_000).Select(_ =>
        {
            var each = new CMap.CodeSpaces();
            foreach (string range in new[] { "0080", "81409FFC", "A0DF", "E040FCFC" })
            {
                each.Add(Convert.FromHexString(range[..(range.Length / 2)]), Convert.FromHexString(range[(range.Length / 2)..]));
            }
            return each;
        }).ToArray();
        using var start = new Barrier(Threads);
        int right = 0;
        Thread[] threads = Enumerable.Range(0, Threads).Select(_ => new Thread(() =>
        {
            foreach (CMap.CodeSpaces each in spaces)
            {
                start.SignalAndWait(TimeSpan.FromSeconds(10));
                try
                {
                    if (new[] { 0, 1, 3, 4, 6 }.Select(pos => each.Size(data, pos)).SequenceEqual(new[] { 1, 2, 1, 2, 2 }))
                    {
                        Interlocked.Increment(ref right);
                    }
                }
                catch (IndexOutOfRangeException)
                {
                    // it does not count
                }
            }
        })).ToArray();
        Array.ForEach(threads, thread => thread.Start());
        Array.ForEach(threads, thread => thread.Join());
        Assert.Equal(Threads * spaces.Length, right);
    }

    [Fact]
    public void CMapsThatAreBasedOnABigOne()
    {
        // Each counts with what it is based on, whether that is read again or not.
        string big = Stream(Times($"100 begincidrange {Times("<0000> <FFFF> 1 ", 100)}endcidrange ", 400));
        string damaged = Stream(new string('x', 5_000_000)).Replace("<</", "<</Filter/FlateDecode/");
        PdfReader Based(int count, string baseMap) => Page($"BT {Join(count, " ", i => $"/F{i} 9 Tf <0001> Tj")} ET", count)
            .Put(20, 100, i => Composite($"/Encoding {500 + i} 0 R"))
            .Put(500, 100, _ => Stream("1 begincidchar <0001> 5 endcidchar").Replace("<</", "<</UseCMap 499 0 R/"))
            .Put(499, baseMap).Open();
        Assert.Equal("", Based(30, big).ExtractText(0));
        Assert.Equal("", Based(100, damaged).ExtractText(0));
        TooMuch(Based(100, big));
    }

    [Fact]
    public void CodeSpacesAndALongString()
    {
        string cmap = Times($"100 begincodespacerange {Times("<00000000> <FFFFFF00>", 100)} endcodespacerange ", 50)
            + "1 begincodespacerange <000000> <FFFFFF> endcodespacerange";
        PdfReader reader = Page($"BT /F0 9 Tf <{Times("00000001", 100_000)}> Tj ET")
            .Put(20, Composite("/Encoding 21 0 R")).Put(21, Stream(cmap)).Open();
        Assert.Equal("", reader.ExtractText(0));
    }

    [Fact]
    public void TextShownManyTimesNearby()
    {
        // The width of the letter is 556, and what is at most 100 from one that counts is the same made to look bold.
        PdfReader reader = Page("BT /F0 1000 Tf " + Join(50_000, "", x => $"1 0 0 1 {x} 90 Tm (a) Tj ") + "ET")
            .Put(20, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>").Open();
        Assert.Equal(new string('a', 496), reader.ExtractText(0));
        Assert.Equal(50_000, reader.ExtractChunks(0).Count);
    }

    [Fact]
    public void CMapsAreKeptFromPageToPage()
    {
        PdfReader reader = WithFonts("");
        var toUnicode = (PdfStream)reader.Resolve(((PdfDictionary)reader.Get(22)).Get("ToUnicode"));
        (CMap? cmap, int size) = reader.CMaps.Get(toUnicode);
        Assert.Equal("B", cmap?.TextOf(2, 4));
        Assert.Equal(CMapText.Length, size);
        Assert.Same(cmap, reader.CMaps.Get(toUnicode).CMap);
        toUnicode.Data = B(CMapText.Replace("<0041>", "<0051>"));
        Assert.Equal("R", reader.CMaps.Get(toUnicode).CMap?.TextOf(2, 4)); // as its data is new
    }

    [Fact]
    public void FontProgramsAreKeptFromPageToPage()
    {
        PdfReader reader = Page("BT /F0 9 Tf <0102> Tj ET")
            .Put(20, "<</Type/Font/Subtype/Type1/BaseFont/X/FontDescriptor<</FontFile 21 0 R>>>>")
            .Put(21, Stream("/Encoding 256 array dup 1 /A put dup 2 /alpha put def")).Open();
        Assert.Equal("Aα", reader.ExtractText(0));
        var file = (PdfStream)reader.Get(21);
        (FontProgram? program, int work) = reader.Programs.Get(file);
        Assert.Equal("A", program?.Encoded(1, false));
        Assert.Equal("", program?.Encoded(3, false));
        Assert.Equal(53 / 32 + 11 + 1200 / 16, work); // bytes, words, and the memory for two names
        Assert.Equal("Aα", reader.ExtractText(0));
        Assert.Same(program, reader.Programs.Get(file).Program);
        file.Data = B("/Encoding 256 array dup 1 /B put dup 2 /alpha put def");
        Assert.Equal("B", reader.Programs.Get(file).Program?.Encoded(1, false)); // as its data is new
        Assert.Equal("Bα", reader.ExtractText(0));
    }

    [Fact]
    public void FontsThatShareABigProgram()
    {
        // Its cmap table gives glyphs to all characters from U+0020 on, of which the first 65,535 have a number.
        const string Program = "000100000001000000000000 636D6170000000000000001C00000028"
            + "00000001 0003000A0000000C 000C0000 0000001C 00000000 00000001 000000200010FFFF00000000 >";
        SharedObjectsTests.Pdf pdf = Page("BT 9 TL " + Join(500, " ", i => $"/F{i} 9 Tf <{i + 0x3000:X4}> Tj T*") + " ET", 500)
            .Put(1000, Stream(Program).Replace("<</", "<</Filter/ASCIIHexDecode/"));
        for (int i = 0; i < 500; i++)
        {
            pdf.Put(20 + i, "<</Type/Font/Subtype/Type0/Encoding/Identity-H/DescendantFonts[<</Subtype/CIDFontType2"
                + "/FontDescriptor<</FontFile2 1000 0 R>>>>]>>");
        }
        PdfReader reader = pdf.Open();
        Assert.Equal(Join(500, "\n", i => ((char)(i + 0x3020)).ToString()), reader.ExtractText(0));
        // Once 65,537 codes, 2 for its 68 bytes, and 16,446 for 4 bytes of each of 65,536 glyphs and 1,000 more.
        Assert.Equal(65_537 + 2 + 16_446, TextExtractor.Extract(reader, reader.Pages[0]).ProgramWork);
    }

    [Theory] // The same in Python, Java and .NET: U+FFFD for each half of a surrogate pair on its own, and for an odd byte.
    [InlineData("FEFF0041D8000042", "A\ufffdB")]
    [InlineData("FEFFD800D8000042", "\ufffd\ufffdB")]
    [InlineData("FEFFDC00D800DC00", "\ufffd\U00010000")]
    [InlineData("FEFF0041D8", "A\ufffd")]
    [InlineData("FEFF0041D800D8", "A\ufffd\ufffd")]
    [InlineData("FEFFD800", "\ufffd")]
    [InlineData("FEFF", "")]
    [InlineData("EFBBBF41EDA08042", "A\ufffd\ufffd\ufffdB")]
    [InlineData("EFBBBFEDA0", "\ufffd\ufffd")]
    [InlineData("EFBBBFE18041", "\ufffdA")]
    public void DamagedTextStrings(string data, string text) =>
        Assert.Equal(text, new PdfString(Convert.FromHexString(data)).ToText());
}
