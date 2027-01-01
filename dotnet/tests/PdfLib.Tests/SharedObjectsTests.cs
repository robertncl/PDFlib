using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>
/// Files where many objects name one big array, dictionary or name. Reading it again for each of them would take
/// seconds and gigabytes for a file of a few hundred kilobytes, so all of these must be quick.
/// </summary>
public class SharedObjectsTests
{
    private const string Widget = "<</Type/Annot/Subtype/Widget/Rect[0 0 9 9]>>";
    private const string Image = "/Subtype/Image/Width 1/Height 1/BitsPerComponent 8/ColorSpace/DeviceGray";

    /// <summary>The objects of a file, by number: a catalog (1), a page tree node (2) with its pages (from 10), and more.</summary>
    internal sealed class Pdf
    {
        private readonly SortedDictionary<int, string> _parts = new();
        private readonly Dictionary<int, (int Stream, int Index)> _compressed = new();

        public string Catalog { get; init; } = "";

        public string Page { get; init; } = "";

        public string Tree { get; init; } = "";

        public int Pages { get; init; } = 1;

        public Pdf Put(int number, string body)
        {
            _parts[number] = body;
            return this;
        }

        public Pdf Put(int first, int count, Func<int, string> body)
        {
            for (int i = 0; i < count; i++)
            {
                _parts[first + i] = body(i);
            }
            return this;
        }

        /// <summary>An object that is in an object stream.</summary>
        public Pdf In(int number, int stream, int index)
        {
            _compressed[number] = (stream, index);
            return this;
        }

        public PdfReader Open() => new(Bytes());

        public byte[] Bytes()
        {
            _parts.TryAdd(1, $"<</Type/Catalog/Pages 2 0 R{Catalog}>>");
            _parts.TryAdd(2, $"<</Type/Pages/Kids[{Refs(10, 10 + Pages)}]/Count {Pages}{Tree}>>");
            for (int i = 0; i < Pages; i++)
            {
                _parts.TryAdd(10 + i, $"<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]{Page}>>");
            }
            var output = new MemoryStream();
            output.Write(B("%PDF-1.7\n"));
            var offsets = new Dictionary<int, long>();
            foreach (var (number, body) in _parts)
            {
                offsets[number] = output.Length;
                output.Write(B($"{number} 0 obj\n{body}\nendobj\n"));
            }
            long start = output.Length;
            if (_compressed.Count > 0)
            {
                int count = Math.Max(_parts.Keys.Max(), _compressed.Keys.Max()) + 2;
                offsets[count - 1] = start;
                var entries = new StringBuilder();
                for (int number = 0; number < count; number++)
                {
                    bool direct = offsets.TryGetValue(number, out long at);
                    int index = 0;
                    if (_compressed.TryGetValue(number, out var inside))
                    {
                        (at, index) = inside;
                    }
                    entries.Append((char)(inside.Stream > 0 ? 2 : direct ? 1 : 0));
                    for (int shift = 24; shift >= 0; shift -= 8)
                    {
                        entries.Append((char)(at >> shift & 255));
                    }
                    entries.Append((char)(index >> 8)).Append((char)(index & 255));
                }
                string crossReferences = Stream($"/Type/XRef/W[1 4 2]/Size {count}/Root 1 0 R", entries.ToString());
                output.Write(B($"{count - 1} 0 obj\n{crossReferences}\nendobj\nstartxref\n{start}\n%%EOF\n"));
                return output.ToArray();
            }
            int size = _parts.Keys.Max() + 1;
            var table = new StringBuilder($"xref\n0 {size}\n0000000000 65535 f\r\n");
            for (int number = 1; number < size; number++)
            {
                table.Append(offsets.TryGetValue(number, out long offset) ? $"{offset:D10} 00000 n\r\n" : "0000000000 65535 f\r\n");
            }
            output.Write(B($"{table}trailer\n<</Size {size}/Root 1 0 R>>\nstartxref\n{start}\n%%EOF\n"));
            return output.ToArray();
        }
    }

    internal static string Refs(int first, int end) =>
        string.Join(" ", Enumerable.Range(first, end - first).Select(i => $"{i} 0 R"));

    private static string Times(string text, int count) => string.Concat(Enumerable.Repeat(text, count));

    internal static string Stream(string entries, string data = "") =>
        $"<<{entries}/Length {data.Length}>>stream\n{data}\nendstream";

    private static Pdf Form(string fields, int pages = 1, string page = "") =>
        new() { Catalog = $"/AcroForm<</Fields[{fields}]>>", Pages = pages, Page = page };

    [Fact]
    public void FieldsWithTheSameKids()
    {
        List<FormField> fields = Form(Refs(6000, 7000)).Put(5000, "[" + Times("5001 0 R ", 50_000) + "]").Put(5001, Widget)
            .Put(6000, 1000, i => $"<</FT/Tx/T(k{i})/Kids 5000 0 R>>").Open().GetFields();
        Assert.Equal(10, fields.Count); // half a million kids
        Assert.All(fields, f => Assert.Equal(50_000, f.Widgets.Count));
    }

    [Fact]
    public void FieldsWithTheSameOptionsValuesAndStates()
    {
        string states = string.Concat(Enumerable.Range(0, 20_000).Select(i => $"/s{i} 0"));
        List<FormField> fields = Form(Refs(6000, 8001)).Put(5000, "[" + Times("(a)", 20_000) + "]")
            .Put(5001, $"<<{states}/Off 0>>").Put(5002, "[" + Times("1 ", 100_000) + "]")
            .Put(6000, 1000, i => $"<</FT/Ch/T(c{i})/Opt 5000 0 R/V 5000 0 R/Rect 5002 0 R>>")
            .Put(7000, 1000, i => $"<</FT/Btn/T(b{i})/AP<</N 5001 0 R>>>>")
            .Put(8000, "<</FT/Btn/Ff 32768/T(r)/Kids[" + Times("<</AP<</N 5001 0 R>>>>", 1000) + "]>>").Open().GetFields();
        Assert.Equal(2001, fields.Count);
        Assert.Equal(Enumerable.Repeat("a", 20_000), fields[999].Options);
        Assert.Equal(fields[999].Options, fields[999].Values);
        Assert.Null(fields[999].Widgets[0].Rect);
        Assert.Equal(Enumerable.Range(0, 20_000).Select(i => $"s{i}"), fields[1999].Options);
        Assert.Equal(fields[1999].Options, fields[2000].Options);
        Assert.Equal(1000, fields[2000].Widgets.Count);
    }

    [Fact]
    public void KidsOfAFieldWithALongName()
    {
        List<FormField> fields = Form("5000 0 R")
            .Put(5000, $"<</FT/Tx/T({new string('a', 1_000_000)})/Kids[{Refs(6000, 6100)}]>>")
            .Put(6000, 100, i => "<</T(b)/Rect[0 0 9 9]>>").Open().GetFields();
        Assert.Equal(66, fields.Count); // 64 MiB of names
        Assert.Equal(new string('a', 1_000_000) + ".b", fields[65].Name);
    }

    [Fact]
    public void AFieldNameOfDots()
    {
        var editor = new Editor(Form("5000 0 R").Put(5000, $"<</FT/Tx/T({Times("a.", 50_000)}b)/Rect[0 0 9 9]>>").Open());
        for (int i = 0; i < 2; i++)
        {
            var e = Assert.Throws<ArgumentException>(() => editor.Page(0).AddTextField("a", 9, 9, 50, 12));
            Assert.Contains("already has a field named 'a'", e.Message);
        }
        editor.Page(0).AddTextField("ab", 9, 9, 50, 12);
        Assert.Throws<ArgumentException>(() => editor.Page(0).AddTextField("ab", 9, 9, 50, 12));
        Assert.Equal("ab", new PdfReader(editor.ToBytes()).GetFields()[1].Name);
    }

    [Fact]
    public void PagesWithTheSameAnnotations()
    {
        PdfReader reader = Form("5002 0 R", 2000, "/Annots 5000 0 R").Put(5000, "[" + Times("5001 0 R ", 10_000) + "5002 0 R]")
            .Put(5001, "<</Type/Annot/Subtype/Link/Rect[0 0 9 9]>>")
            .Put(5002, Widget.Replace("/Rect", "/FT/Tx/T(a)/Rect")).Open();
        Assert.Equal(0, reader.GetFields()[0].Widgets[0].Page);
        var editor = new Editor(reader);
        editor.Page(1999).DrawText("a", 9, 9);
        editor.Page(1998).Rotate(90);
        Assert.Equal(10_001, new PdfReader(editor.ToBytes()).GetAnnotations(1999).Count);
        editor.FlattenFields();
        var e = Assert.Throws<PdfSyntaxException>(() => editor.ToBytes()); // each page would get a copy of its own
        Assert.Contains("copies more than 10000000 entries", e.Message);
        editor = new Editor(reader);
        for (int index = 0; index < 1000; index++)
        {
            editor.Page(index).DrawText("a", 9, 9);
        }
        Assert.Throws<PdfSyntaxException>(() => editor.ToBytes());
    }

    [Fact]
    public void TreeNodesWithTheSameKids()
    {
        PdfReader reader = new Pdf
        {
            Catalog = "/Pages 3 0 R/Outlines 5005 0 R/Names<</Dests 5004 0 R/EmbeddedFiles 5004 0 R>>/PageLabels 5004 0 R",
        }.Put(3, $"<</Type/Pages/Kids[{Refs(6000, 8000)}]>>").Put(6000, 2000, i => "<</Type/Pages/Kids 5000 0 R>>")
            .Put(5000, "[" + Times("10 0 R ", 20_000) + "]").Put(5001, "[" + Times("5002 0 R ", 20_000) + "]")
            .Put(5002, "<</Names 5003 0 R>>").Put(5003, "[(d)[10 0 R/Fit]]").Put(5004, $"<</Kids[{Refs(8000, 10_000)}]>>")
            .Put(8000, 2000, i => "<</Kids 5001 0 R/Names 5003 0 R>>").Put(5005, "<</First 5006 0 R>>")
            .Put(5006, "<</Title(t)/Dest(d)>>").Open();
        Assert.Equal(20_000, reader.Pages.Count); // not 2,000 times as many
        Assert.Equal(new int?[] { 0 }, reader.GetOutline().Select(item => item.Page));
        Assert.Empty(reader.GetAttachments());
        Assert.Equal(new[] { "1", "2" }, reader.GetPageLabels().Take(2));
    }

    [Fact]
    public void ImagesWithTheSameDecodeArrayAndFilters()
    {
        string names = string.Concat(Enumerable.Range(0, 1000).Select(i => $"/I{i} {6000 + i} 0 R"));
        IReadOnlyList<PageImage> images = new Pdf { Page = $"/Resources<</XObject<<{names}>>>>" }
            .Put(5000, "[1 0 " + Times("0 1 ", 50_000) + "]").Put(5001, "[" + Times("/AHx", 50_000) + "]")
            .Put(6000, 500, i => Stream(Image + "/Decode 5000 0 R", "\u0002"))
            .Put(6500, 500, i => Stream(Image + "/Filter 5001 0 R", "02>")).Open().GetImages(0);
        Assert.Equal(1000, images.Count);
        for (int i = 0; i < 1000; i++)
        {
            Assert.Equal(i < 500 ? "png" : "raw", images[i].Format);
            Assert.Equal(images[i < 500 ? 0 : 999].Data, images[i].Data);
        }
        Assert.Equal(B("02>"), images[999].Data);
        Assert.Null(images[999].Filter);
    }

    [Fact]
    public void ImagesInAFormWithALongName()
    {
        string names = string.Concat(Enumerable.Range(0, 100).Select(i => $"/I{i} {6000 + i} 0 R"));
        IReadOnlyList<PageImage> images = new Pdf { Page = $"/Resources<</XObject<</{new string('a', 1_000_000)} 5000 0 R>>>>" }
            .Put(5000, Stream($"/Subtype/Form/Resources<</XObject<<{names}>>>>")).Put(6000, 100, i => Stream(Image, "a"))
            .Open().GetImages(0);
        Assert.Equal(66, images.Count); // 64 MiB of names
        Assert.Equal(new string('a', 1_000_000) + "/I65", images[65].Name);
    }

    [Fact]
    public void ImagesOfFormsThatShareTheResourcesOfThePage()
    {
        string forms = string.Concat(Enumerable.Range(0, 3000).Select(i => $"/F{i} {6000 + i} 0 R"));
        IReadOnlyList<PageImage> images = new Pdf { Page = "/Resources 5000 0 R" }
            .Put(5000, $"<</XObject<<{forms}/I 5001 0 R>>>>").Put(5001, Stream(Image, "a"))
            .Put(6000, 3000, i => Stream("/Subtype/Form/Resources 5000 0 R")).Open().GetImages(0);
        Assert.Equal(new[] { "I" }, images.Select(i => i.Name));
    }

    [Fact]
    public void ADictionaryOfManyEntries()
    {
        const int count = 100_000;
        string entries = string.Concat(Enumerable.Range(0, count).Select(i => $"/k{i} {i}"));
        var found = (PdfDictionary)new Pdf().Put(5000, $"<<{entries}/k5 50/k6 null>>").Open().Get(5000);
        Assert.Equal(count - 1, found.Count);
        Assert.Equal(new PdfInteger(50), found.Get("k5"));
        Assert.Equal(new[] { "k0", "k1", "k2", "k3", "k4", "k5", "k7" }, found.Keys.Take(7));
        Assert.Equal($"k{count - 1}", found.Keys.Last());
        var expected = new PdfDictionary().Set("k4", 4);
        for (int i = 0; i < count; i++)
        {
            if (i % 2 == 0)
            {
                Assert.Equal(i != 6, found.Remove($"k{i}"));
            }
            else
            {
                expected.Set($"k{i}", i == 5 ? 50 : i);
            }
        }
        found.Set("k4", 4);
        Assert.Equal(count / 2 + 1, found.Count);
        Assert.Equal(new[] { "k1", "k3", "k5" }, found.Keys.Take(3));
        Assert.Equal(new[] { $"k{count - 1}", "k4" }, found.Keys.TakeLast(2));
        Assert.Equal(count / 2 + 1, found.Count());
        Assert.Equal(expected, found);
        Assert.Equal(expected.GetHashCode(), found.GetHashCode());
        Assert.Equal("<< /b 2 >>", new PdfDictionary().Set("a", 1).Set("b", 2).Set("a", null).ToString());
    }

    [Fact]
    public void AStreamHasAtMost32Filters()
    {
        var names = new PdfArray(Enumerable.Repeat((object?)new PdfName("ASCIIHexDecode"), 32));
        Assert.Empty(Filters.Decode(B(">"), names));
        names.Add(new PdfName("ASCIIHexDecode"));
        var e = Assert.Throws<PdfSyntaxException>(() => Filters.Decode(B(">"), names));
        Assert.Contains("more than 32 filters", e.Message);
    }

    [Fact]
    public void MergedPagesShareTheResourcesTheyInherit()
    {
        PdfReader reader = new Pdf
        {
            Pages = 3, Tree = "/Parent 3 0 R/Rotate 90/Resources<</XObject<</Fm1 5000 0 R/Fm2 5000 0 R>>>>",
        }.Put(5000, Stream("/Subtype/Form/BBox[0 0 9 9]")).Put(3, "<</Type/Pages/MediaBox[0 0 50 50]>>").Open();
        byte[] merged = Assembler.Merge(new[] { reader });
        IReadOnlyList<PdfDictionary> pages = new PdfReader(merged).Pages;
        Assert.IsType<PdfReference>(pages[0].Get("Resources"));
        Assert.All(pages, page => Assert.Equal(pages[0].Get("Resources"), page.Get("Resources")));
        Assert.All(pages, page => Assert.Equal(new PdfInteger(90), page.Get("Rotate")));
        Assert.Equal("d8546d6972c0041a2e5869ad06b174466e5e9337acc98fb7c2a2ab793e959cb5",
            Convert.ToHexString(SHA256.HashData(merged)).ToLowerInvariant());
    }

    [Fact]
    public void APageUnderManyParents()
    {
        PdfReader reader = new Pdf { Pages = 200, Tree = "/Parent 6000 0 R" }
            .Put(6000, 20_000, i => $"<</Type/Pages/Parent {6001 + i} 0 R>>")
            .Put(6060, "<</Type/Pages/Rotate 90/Parent 6061 0 R>>")
            .Put(6070, "<</Type/Pages/CropBox[1 1 9 9]/Parent 6071 0 R>>").Open(); // the 72nd: too far
        IReadOnlyList<PdfDictionary> pages = new PdfReader(Assembler.Merge(new[] { reader })).Pages;
        Assert.Equal(200, pages.Count);
        Assert.All(pages, page => Assert.Equal(new[] { "MediaBox", "Parent", "Rotate", "Type" },
            page.Keys.OrderBy(k => k, StringComparer.Ordinal)));
    }

    [Fact]
    public void ObjectsWithTheWrongIndexInTheirStream()
    {
        const int count = 20_000;
        string numbers = string.Join(" ", Enumerable.Range(0, count).Select(i => $"{100 + i} {3 * i}"));
        string values = string.Concat(Enumerable.Range(0, count).Select(i => $"{i % 100:D2} "));
        string[] objects =
        {
            "<</Type/Catalog/Pages 2 0 R>>", "<</Type/Pages/Kids[3 0 R]/Count 1>>",
            "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]>>",
            Stream($"/Type/ObjStm/N {count}/First {numbers.Length + 1}", numbers + "\n" + values),
        };
        var output = new MemoryStream();
        output.Write(B("%PDF-1.7\n"));
        var table = new byte[5 * (100 + count)];
        for (int number = 1; number <= 5; number++)
        {
            table[5 * number] = 1;
            for (int k = 0; k < 3; k++)
            {
                table[5 * number + 1 + k] = (byte)(output.Length >> 16 - 8 * k);
            }
            if (number < 5)
            {
                output.Write(B($"{number} 0 obj\n{objects[number - 1]}\nendobj\n"));
            }
        }
        for (int i = 0; i < count; i++) // all of them say they are the first
        {
            table[5 * (100 + i)] = 2;
            table[5 * (100 + i) + 3] = 4;
        }
        long start = output.Length;
        string xref = Stream($"/Type/XRef/W[1 3 1]/Size {100 + count}/Root 1 0 R", Encoding.Latin1.GetString(table));
        output.Write(B($"5 0 obj\n{xref}\nendobj\nstartxref\n{start}\n%%EOF\n"));
        foreach (bool damaged in new[] { false, true }) // then without its table, so that it is repaired
        {
            var reader = new PdfReader(damaged ? output.ToArray()[..(int)start] : output.ToArray());
            Assert.Equal(damaged, reader.IsRepaired);
            for (int i = 0; i < count; i++)
            {
                Assert.Equal(new PdfInteger(i % 100), reader.Get(100 + i));
            }
        }
    }
}
