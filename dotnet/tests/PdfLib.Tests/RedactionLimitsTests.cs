using System.Buffers.Binary;
using System.Text;
using System.Text.RegularExpressions;
using Pdf = PdfLib.Tests.SharedObjectsTests.Pdf;

namespace PdfLib.Tests;

/// <summary>
/// Files that would make redaction slow, or fill the memory: one big thing used in many places. And content that is
/// too far out for numbers, which counts as under the areas.
/// </summary>
public class RedactionLimitsTests
{
    private const string Form = "/Type/XObject/Subtype/Form/BBox[0 0 200 200]";
    private const string Image = "/Type/XObject/Subtype/Image/BitsPerComponent 8/ColorSpace/DeviceGray";
    private const string Secret = "11 11 2 2 re f"; // it lies in the area
    private const string Font = "/Font<</F<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>>>";
    private static readonly string Far = "1" + new string('0', 200); // twice this is too much for a number

    private static string Text(byte[] data) => Encoding.Latin1.GetString(data);

    private static string Times(string text, int count) => string.Concat(Enumerable.Repeat(text, count));

    private static string Joined(int count, Func<int, string> part) => string.Concat(Enumerable.Range(0, count).Select(part));

    private static string Stream(string entries, string data) => $"<<{entries}/Length {data.Length}>>stream\n{data}\nendstream";

    private static string Deflated(int zeros) => Text(Filters.FlateEncode(new byte[zeros]));

    private static Pdf Page(string entries) => new() { Page = "/Contents 5000 0 R" + entries };

    /// <summary>The file with the square from (10, 10) to (20, 20) redacted on every page, and nothing painted over it.</summary>
    private static PdfReader Redacted(Pdf file)
    {
        var editor = new Editor(file.Open());
        for (int i = 0; i < file.Pages; i++)
        {
            editor.Page(i).Redact(10, 10, 10, 10, noFill: true);
        }
        return new PdfReader(editor.ToBytes());
    }

    private static PdfDictionary Dictionary(PdfReader reader, PdfObject? obj) => (PdfDictionary)reader.Resolve(obj);

    private static string Data(PdfReader reader, PdfObject? stream) => Text(reader.DecodeStream((PdfStream)reader.Resolve(stream)));

    private static string Content(PdfReader reader) => Data(reader, reader.Pages[0].Get("Contents"));

    private static PdfDictionary XObjects(PdfReader reader) =>
        Dictionary(reader, Dictionary(reader, reader.Pages[0].Get("Resources")).Get("XObject"));

    private static void Refused(string message, Pdf file) =>
        Assert.Contains(message, Assert.Throws<PdfSyntaxException>(() => Redacted(file)).Message);

    [Fact]
    public void ContentsThatListAStreamManyTimes()
    {
        string blanks = Stream("/Filter/FlateDecode", Text(Filters.FlateEncode(Encoding.ASCII.GetBytes(new string(' ', 1 << 20)))));
        Assert.Equal("1 w\n", Content(Redacted(new Pdf { Page = "/Contents[" + Times("5000 0 R ", 200) + "5001 0 R]" }
            .Put(5000, blanks).Put(5001, Stream("", Secret + " 1 w")))));
        Refused("page content runs more than", new Pdf { Page = "/Contents[" + Times("5000 0 R ", 300) + "]" }.Put(5000, blanks));
    }

    [Fact]
    public void AnImageDrawnInManyPlaces()
    {
        const int count = 3000;
        string draws = Joined(count, i => $"q 100 0 0 100 0.{i:D4} 0 cm /Im Do Q\n");
        PdfReader reader = Redacted(Page("/Resources<</XObject<</Im 5001 0 R/ImR2 5001 0 R>>>>")
            .Put(5000, Stream("", draws + "q 100 0 0 100 0.0005 0 cm /Im Do Q q 1 0 0 1 90 0 cm /Im Do Q"))
            .Put(5001, Stream(Image + "/Width 2/Height 2", "abcd")));
        List<string> names = Enumerable.Range(3, count - 1).Select(i => $"ImR{i}").Prepend("ImR1").ToList(); // ImR2 was taken
        Assert.Equal(names.Append(names[5]).Append("Im"), Regex.Matches(Content(reader), @"/(\w+) Do").Select(m => m.Groups[1].Value));
        Assert.Equal(names.Append("Im").Append("ImR2").ToHashSet(), XObjects(reader).Select(entry => entry.Key).ToHashSet());
        Assert.Equal(count, names.Select(name => ((PdfReference)XObjects(reader).Get(name)!).Number).Distinct().Count());
    }

    [Theory]
    [InlineData("/FlateDecode/DCTDecode")]
    [InlineData("/FlateDecode/FlateDecode")]
    public void AnImageThatCannotBeBlankedIsLookedAtOnce(string filters)
    {
        PdfReader reader = Redacted(Page("/Resources<</XObject<</Im 5001 0 R>>>>")
            .Put(5000, Stream("", Joined(200, i => $"q 100 0 0 100 0.{i:D3} 0 cm /Im Do Q\n")))
            .Put(5001, Stream($"{Image}/Width 2/Height 2/Filter[{filters}]", Deflated(50_000_000))));
        Assert.DoesNotContain("Do", Content(reader));
        Assert.Empty(XObjects(reader));
    }

    [Fact]
    public void ImagesThatDecodeToTooMuch()
    {
        // An empty JBIG2 page of 8192 by 16384 pixels: 16 MiB, but as much work as 128 MiB.
        byte[] data = new byte[30];
        data[4] = 48;
        data[6] = 1;
        data[10] = 19;
        BinaryPrimitives.WriteInt32BigEndian(data.AsSpan(11), 8192);
        BinaryPrimitives.WriteInt32BigEndian(data.AsSpan(15), 16384);
        string image = Stream("/Type/XObject/Subtype/Image/Width 8192/Height 16384/BitsPerComponent 1/ColorSpace/DeviceGray"
            + "/Filter/JBIG2Decode", Text(data));
        Pdf Draws(int count) => Page("/Resources<</XObject<<" + Joined(9, i => $"/Im{i} {5001 + i} 0 R") + ">>>>")
            .Put(5001, 9, _ => image).Put(5000, Stream("", Joined(count, i => $"q 100 0 0 100 0 0 cm /Im{i} Do Q ")));
        Assert.Equal(9, XObjects(Redacted(Draws(2))).Count);
        Refused("the images of a page decode to more than 1073741824 bytes", Draws(9));
    }

    [Fact]
    public void ASoftMaskThatImagesShare() => Refused("page content runs more than",
        Page("/Resources<</XObject<<" + Joined(6, i => $"/Im{i} {5001 + i} 0 R") + ">>>>")
            .Put(5000, Stream("", Joined(6, i => $"q 100 0 0 100 0 0 cm /Im{i} Do Q ")))
            .Put(5001, 6, _ => Stream(Image + "/Width 1/Height 1/SMask 5009 0 R", "x"))
            .Put(5009, Stream(Image + "/Width 5000/Height 10000/Filter/FlateDecode", Deflated(50_000_000))));

    [Fact]
    public void TextInManyStrings()
    {
        const int count = 200_000;
        PdfReader reader = Redacted(Page($"/Resources<<{Font}>>")
            .Put(5000, Stream("", "BT /F 1 Tf 9 12 Td [1 2" + Times("(a)", count) + "3 4] TJ ET")));
        // The first letter ends before the area; the numbers before and after the strings are added up.
        Assert.Equal($"BT\n/F 1 Tf\n9 12 Td\n[3 <61> -{556 * 19} <{Times("61", count - 20)}> 7] TJ\nET\n", Content(reader));
    }

    [Fact]
    public void LongStringsAreWork()
    {
        // Every four bytes count as an operator, also without a font.
        Assert.Equal($"BT\n99 99 Td\n({Times("a", 1000)}) Tj\nET\n",
            Content(Redacted(Page("").Put(5000, Stream("", $"BT 99 99 Td ({Times("a", 1000)}) Tj ET")))));
        Refused("more than 2000000 operators", Page("").Put(5000, Stream("", $"BT 99 99 Td ({Times("a", 8_000_000)}) Tj ET")));
    }

    [Fact]
    public void PropertyListsThatAreOneDictionary()
    {
        const int count = 4000;
        Pdf Marked(int marks) => Page("/Resources<</Properties<<" + Joined(count, i => $"/P{i} 5001 0 R") + ">>>>")
            .Put(5000, Stream("", Joined(marks, i => $"/Span/P{i} BDC {Secret} EMC\n")))
            .Put(5001, "<</ActualText(secret)" + Joined(count, i => $"/K{i} 0") + ">>");
        Refused("copies more than 10000000 entries", Marked(count));
        PdfReader reader = Redacted(Marked(9));
        PdfDictionary lists = Dictionary(reader, Dictionary(reader, reader.Pages[0].Get("Resources")).Get("Properties"));
        Assert.Equal(count, lists.Count);
        Assert.False(Dictionary(reader, lists.Get("P8R1")).ContainsKey("ActualText"));
        Assert.True(Dictionary(reader, lists.Get("P9")).ContainsKey("ActualText"));
    }

    [Theory]
    [InlineData("[")]
    [InlineData("(")]
    [InlineData("/")]
    public void AFormWithABigDictionary(string start)
    {
        string junk = start switch
        {
            "[" => "[" + Times("0 ", 20_000) + "]",
            "(" => "(" + new string('0', 2_000_000) + ")",
            _ => "/" + new string('N', 2_000_000),
        };
        Refused("copies more than 10000000 entries", Page("/Resources<</XObject<</Fm 5001 0 R>>>>")
            .Put(5000, Stream("", Joined(1000, i => $"q 1 0 0 1 0.{i:D3} 0 cm /Fm Do Q\n")))
            .Put(5001, Stream(Form + "/Resources<<>>/Junk" + junk, Secret)));
    }

    /// <summary>A file whose first page has a secret in marked content 0, and something else in 1.</summary>
    private static Pdf Tagged(string root, int pages = 1) =>
        new Pdf { Catalog = "/StructTreeRoot 4000 0 R/MarkInfo<</Marked true>>", Pages = pages }
            .Put(4000, $"<</Type/StructTreeRoot{root}>>")
            .Put(5000, Stream("", $"/P<</MCID 0>>BDC {Secret} EMC /P<</MCID 1>>BDC 90 90 2 2 re f EMC"))
            .Put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]/Contents 5000 0 R>>");

    private static string Kids(int count) => "/K[" + Joined(count, i => $"{10_000 + i} 0 R ") + "]";

    [Fact]
    public void ItemsThatDoNotSayTheirPage()
    {
        const int count = 20_000;
        PdfReader reader = Redacted(Tagged(Kids(count), 100).Put(10_000, count, i => $"<</S/P/P 4000 0 R/Alt(alt)/K {i % 2}>>"));
        var kids = (PdfArray)reader.Resolve(Dictionary(reader, reader.Catalog.Get("StructTreeRoot")).Get("K"));
        Assert.Equal(count, kids.Count);
        Assert.Equal(Enumerable.Range(0, count).Select(i => i % 2 == 1), kids.Select(kid => Dictionary(reader, kid).ContainsKey("Alt")));
    }

    [Fact]
    public void AttributesThatElementsShare() => Refused("copies more than 10000000 entries",
        Tagged(Kids(3000)).Put(10_000, 3000, _ => "<</S/P/P 4000 0 R/A 4001 0 R/K 0>>").Put(4001, "[" + Times("<</O/X>>", 3000) + "]"));

    [Fact]
    public void KidsThatElementsShare() => Refused("copies more than 10000000 entries",
        Tagged(Kids(3000)).Put(10_000, 3000, _ => "<</S/P/P 4000 0 R/K 4001 0 R>>")
            .Put(4001, "[<</S/Span/K 0/Junk[" + Times("0 ", 5000) + "]>>]"));

    [Fact]
    public void AParentTreeThatNamesAnArrayManyTimes()
    {
        // Only the parent tree leads to the element, and thousands of times to the array it is in.
        PdfReader reader = Redacted(Tagged("/ParentTree 4001 0 R")
            .Put(4001, "<</Nums[" + Joined(3000, i => $"{i} 4002 0 R ") + "]>>").Put(4002, "[" + Times("4003 0 R ", 10_000) + "]")
            .Put(4003, "<</S/P/P 4000 0 R/Pg 10 0 R/Alt(secret)/K 0>>"));
        PdfDictionary tree = Dictionary(reader, Dictionary(reader, reader.Catalog.Get("StructTreeRoot")).Get("ParentTree"));
        PdfDictionary element = Dictionary(reader, ((PdfArray)reader.Resolve(((PdfArray)reader.Resolve(tree.Get("Nums")))[1]))[0]);
        Assert.Equal(new PdfName("P"), element.Get("S"));
        Assert.False(element.ContainsKey("Alt"));
    }

    [Fact]
    public void WhatIsTooFarOutIsRemoved()
    {
        string far = $"{Far} 0 0 {Far} 0 0 cm ";
        const string moved = "far 0 0 far 0 0 cm ";
        string tiny = "0." + new string('0', 300) + "1";
        var cases = new (string Operations, string Left)[]
        {
            (far + "/Im Do", moved), // a scale that the image has no pixels for
            (far + far + "/Im Do", moved + moved),
            (far + far + "1 2 3 4 re f", moved + moved),
            (far + far + "1 2 m 3 4 l S", moved + moved),
            (far + far + "BT /F 1 Tf (abc) Tj ET", moved + moved + "BT /F 1 Tf [-1612] TJ ET"),
            (far + far + "/Fm Do", moved + moved + "/FmR1 Do"),
            // A line so wide, and letters so small that what stands in for one would be too much for a number.
            ($"{Far} w {far}90 90 1 1 re S", "far w " + moved),
            ($"BT /F {tiny} Tf {Far} Tc 12 12 Td (abc) Tj ET", $"BT /F {tiny} Tf far Tc 12 12 Td [0 <6263>] TJ ET"),
        };
        foreach ((string operations, string left) in cases)
        {
            PdfReader reader = Redacted(Page($"/Resources<</XObject<</Im 5001 0 R/Fm 5002 0 R>>{Font}>>")
                .Put(5000, Stream("", operations)).Put(5001, Stream(Image + "/Width 2/Height 2", "abcd"))
                .Put(5002, Stream(Form + "/Resources<<>>", "5 w 1 2 3 4 re f")));
            Assert.Equal(left.Trim(), Content(reader).Replace(Far, "far").Replace('\n', ' ').Trim());
            if (operations.Contains("/Fm"))
            {
                Assert.Equal("5 w\n", Data(reader, XObjects(reader).Get("FmR1")));
            }
        }
    }

    private const string Cell =
        "/PatternType 1/PaintType 1/TilingType 1/BBox[0 0 100 100]/XStep 100/YStep 100/Resources<<>>";

    /// <summary>
    /// A cell, its content, what it paints, what is left of that, and the content of the copy (null if there is none).
    /// </summary>
    public static TheoryData<string, string, string, string, string?> Cells => new()
    {
        { Cell, "13 13 1 1 re f 7 w", "12 12 2 2 re f", "", null },
        { Cell, "13 13 1 1 re f 7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", "7 w\n" },
        { Cell, "50 13 1 1 re f 7 w", "12 12 2 2 re 50 50 5 5 re f", "/P scn 50 50 5 5 re f", null },
        {
            Cell, "13 13 1 1 re f 7 w", "0 0 200 200 re f",
            "/P scn 0 0 200 10 re 0 20 200 180 re 0 10 10 10 re 20 10 180 10 re f", null // it shows whole beside the area
        },
        {
            Cell.Replace(" 100", " 101"), "13 13 1 1 re f 7 w", "0 0 190 190 re f",
            "/PR1 scn 0 0 190 10 re 0 20 190 170 re 0 10 10 10 re 20 10 170 10 re f", "7 w\n"
        },
        {
            Cell.Replace(" 100", " 1"), "0 0 1 1 re f 7 w", "12 12 2 2 re 50 50 1.5 1.5 re f",
            "/PR1 scn 50 50 1.5 1.5 re f", "7 w\n"
        },
        { Cell.Replace(" 100", " .5"), "7 w", "11 11 8 8 re 50 50 .2 .2 re f", "/PR1 scn 50 50 .2 .2 re f", "" },
        { Cell.Replace("/XStep 100", "/XStep 0"), "7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", "" },
        { Cell.Replace("/Resources<<>>", ""), "7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", "" },
        { Cell + "/Filter/FlateDecode", "7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", "" },
        {
            Cell.Replace("<<>>", "<</Pattern<</P 5001 0 R>>>>"), "/Pattern cs /P scn 0 0 90 90 re f 7 w",
            "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f",
            "/Pattern cs\n/PR1 scn\n0 0 90 10 re\n0 20 90 70 re\n0 10 10 10 re\n20 10 70 10 re\nf\n7 w\n"
        },
    };

    [Theory]
    [MemberData(nameof(Cells))]
    public void TilingPatterns(string cell, string data, string painted, string left, string? copy)
    {
        PdfReader reader = Redacted(Page("/Resources<</Pattern<</P 5001 0 R>>>>")
            .Put(5000, Stream("", "/Pattern cs /P scn " + painted)).Put(5001, Stream(cell, data)));
        Assert.Equal(("/Pattern cs " + left).Trim(), Content(reader).Replace('\n', ' ').Trim());
        PdfDictionary patterns = Dictionary(reader, Dictionary(reader, reader.Pages[0].Get("Resources")).Get("Pattern"));
        Assert.Equal(left.Split(' ')[0].Trim('/'), string.Join(' ', patterns.Keys));
        if (copy is not null)
        {
            Assert.Equal(copy, Data(reader, patterns.Get("PR1")));
        }
    }

    [Fact]
    public void APatternSetAgainAfterEachRestore()
    {
        string name = new('N', 8000), again = "q 12 12 2 2 re 50 50 1 1 re f Q "; // the name is written each time
        Pdf file = Page("/Resources<</Pattern<</" + name + " 5001 0 R>>>>").Put(5001, Stream(Cell, "13 13 1 1 re f"));
        string content = Content(Redacted(file.Put(5000, Stream("", $"/{name} scn " + Times(again, 100)))));
        Assert.Equal(100, Regex.Matches(content, "N+R1 scn").Count);
        Refused("more than 2000000 operators", file.Put(5000, Stream("", $"/{name} scn " + Times(again, 3000))));
    }

    [Fact]
    public void AFormHasTheFirstSixNumbersOfItsMatrix()
    {
        PdfReader reader = Redacted(Page("/Resources<</XObject<</Fm 5001 0 R>>>>").Put(5000, Stream("", "/Fm Do"))
            .Put(5001, Stream(Form + "/Resources<<>>/Matrix[1 0 0 1 9 9 1 0 0 1 90 90]", "3 3 1 1 re f 1 w")));
        Assert.Equal("1 w\n", Data(reader, XObjects(reader).Get("FmR1")));
    }

    [Theory]
    [InlineData(10, 10, 10, 10)]
    [InlineData(0, 0, 1, 1)]
    [InlineData(12.3, 7.7, 3.4, 11)]
    [InlineData(0, 0, 200, 200)]
    [InlineData(17, 3, 1, 90)]
    [InlineData(16.001, 0, 7.998, 12)]
    [InlineData(99, 99, 50, 50)]
    public void BlankingImagesOfOneBit(double x, double y, double width, double height)
    {
        // 37 by 11 pixels on 37 by 11 units, all white; the pixels an area touches turn black.
        var editor = new Editor(Page("/Resources<</XObject<</Im 5001 0 R>>>>").Put(5000, Stream("", "37 0 0 11 0 0 cm /Im Do"))
            .Put(5001, Stream("/Type/XObject/Subtype/Image/Width 37/Height 11/BitsPerComponent 1/ColorSpace/DeviceGray",
                new string('\u00FF', 55))).Open());
        editor.Page(0).Redact(x, y, width, height, noFill: true);
        var reader = new PdfReader(editor.ToBytes());
        byte[] data = reader.DecodeStream((PdfStream)reader.Resolve(XObjects(reader).First().Value));
        for (int row = 0; row < 11; row++)
        {
            string expected = Joined(37, column => x < column + 1 && column < x + width && y < 11 - row && 10 - row < y + height ? "0" : "1");
            Assert.Equal(expected + "111", string.Concat(data[(row * 5)..(row * 5 + 5)].Select(b => Convert.ToString(b, 2).PadLeft(8, '0'))));
        }
    }
}
