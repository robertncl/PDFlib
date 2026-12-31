using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Form fields kept with the pages that are merged, split or picked.</summary>
public class AssemblerFormsTests
{
    private static PdfReader Open() => PdfReader.Open(TestData("form-fields.pdf"));

    private static byte[] Built(string name)
    {
        PdfReader first = Open(), second = Open();
        var output = new Assembler();
        switch (name)
        {
            case "merged":
                return Assembler.Merge(new[] { first, second });
            case "picked":
                output.AddPages(first, 2, 0);
                output.AddPages(second, 0, 1);
                break;
            case "shown":
                output.AddPages(first, new[] { 0 }, bookmarks: true, forms: false);
                output.AddPages(first, 1);
                output.AddPages(second, bookmarks: true, forms: false);
                break;
            default:
                return Assembler.Split(first).SelectMany(part => part).ToArray();
        }
        return output.ToBytes();
    }

    // The same documents in the Python and Java suites.
    [Theory]
    [InlineData("merged", "bf2938e52264d109caa2d4e60a38955eb76c171cb97418d37f0c8ddbc8bb3697")]
    [InlineData("picked", "543a7263855c3d30627566de39f14eb3b3700675366731dfd456707a70a34e16")]
    [InlineData("shown", "07dfb4a3195d65253580d249a4aab242cf16fb20dbbc01c9c553b7c47c458857")]
    [InlineData("split", "79728d208663fac25d53d8d84463bedae91fe6705f394ca7872cfdfc2fabafa2")]
    public void SameInEveryLanguage(string name, string expected) =>
        Assert.Equal(expected, Convert.ToHexString(SHA256.HashData(Built(name))).ToLowerInvariant());

    private static string Fields(PdfReader reader) => string.Join(", ",
        reader.GetFields().Select(f => $"{f.Name}={f.Value} {string.Join("+", f.Widgets.Select(w => w.Page))}"));

    [Fact]
    public void Merged()
    {
        byte[] data = Built("merged");
        Assert.Equal("name=Ann 0, choice=1 0+1+2, group.first=1 0, group.inner.second= 1, group.inner.third=3 2, unsigned= 1, "
            + "name_2=Ann 3, choice_2=1 3+4+5, group_2.first=1 3, group_2.inner.second= 4, group_2.inner.third=3 5, unsigned_2= 4",
            Fields(new PdfReader(data)));
        Assert.DoesNotContain("PPKLite", Encoding.Latin1.GetString(data));
        using var document = UglyToad.PdfPig.PdfDocument.Open(data);
        Assert.True(document.TryGetForm(out var form));
        Assert.Equal(8, form!.Fields.Count); // the fields at the top: four of each document
    }

    [Fact]
    public void OnlyTheWidgetsOfThePages()
    {
        Assert.Equal("name=Ann 1, choice=Off 1+0, group.first=1 1, group.inner.third=3 0, name_2=Ann 2, choice_2=1 2+3, "
            + "group_2.first=1 2, group_2.inner.second= 3, unsigned= 3", Fields(new PdfReader(Built("picked"))));
        List<byte[]> parts = Assembler.Split(Open());
        Assert.Equal("choice=0 0, group.inner.second= 0, unsigned= 0", Fields(new PdfReader(parts[1])));
        var last = new PdfReader(parts[2]);
        Assert.Equal("choice=Off 0, group.inner.third=3 0", Fields(last));
        Assert.Equal(PdfArray.Of(PdfString.Text("blue")), last.GetFields()[0].Dictionary.Get("Opt"));
    }

    [Fact]
    public void PagesWithoutTheirFields()
    {
        var reader = new PdfReader(Built("shown"));
        Assert.Equal("choice=0 1, group.inner.second= 1, unsigned= 1", Fields(reader));
        Assert.Equal(new[] { 4, 5, 4, 5, 3 }, reader.Pages.Select(p => ((PdfArray)p.Get("Annots")!).Count(a => a is not PdfNull)));
    }

    [Fact]
    public void FillingTheResult()
    {
        var editor = new Editor(new PdfReader(Built("merged")));
        editor.SetField("name", "Bea");
        editor.SetField("name_2", "Cem");
        editor.SetField("choice_2", "2");
        string found = Fields(new PdfReader(editor.ToBytes()));
        Assert.StartsWith("name=Bea 0, choice=1 0+1+2,", found);
        Assert.Contains("name_2=Cem 3, choice_2=2 3+4+5", found);
    }

    [Fact]
    public void ASignatureIsLeftBehind()
    {
        var editor = new Editor(new PdfReader(SignatureTests.Contract()));
        editor.Sign(Signer.FromPem(SignatureTests.Text("signer-key.pem"), SignatureTests.Text("signer.pem") + SignatureTests.Text("ca.pem")),
            new SignatureOptions { Rect = (72, 560, 220, 60), Time = SignatureTests.Time });
        var signed = new PdfReader(editor.ToBytes());
        var reader = new PdfReader(Assembler.Merge(new[] { signed }));
        Assert.Empty(reader.GetSignatures());
        Assert.Equal(signed.GetFields().Count - 1, reader.GetFields().Count);
        Assert.Equal(signed.GetAnnotations(0).Count, reader.GetAnnotations(0).Count);
    }

    /// <summary>Some viewers do not draw a widget that has no field, so it becomes a stamp if it has an appearance.</summary>
    [Fact]
    public void ThePictureOfASignature()
    {
        const string sig = "/V<</Type/Sig/Filter/Adobe.PPKLite/Contents<00>/ByteRange[0 0 0 0]>>";
        const string widget = "<</Type/Annot/Subtype/Widget/Rect[9 9 99 30]/F 132/DA(/Helv 0 Tf)/MK<</BG[1]>>";
        PdfReader source = new SharedObjectsTests.Pdf
        {
            Catalog = "/AcroForm<</Fields[20 0 R 21 0 R 22 0 R 24 0 R]>>",
            Page = "/Annots[20 0 R 21 0 R 23 0 R 24 0 R]",
        }
            .Put(20, $"{widget}/FT/Sig/T(a){sig}/AP<</N 30 0 R>>>>").Put(21, $"{widget}/FT/Sig/T(b){sig}>>")
            .Put(22, $"<</FT/Sig/T(c){sig}/Kids[23 0 R]>>").Put(23, $"{widget}/Parent 22 0 R/AP<</N 30 0 R>>>>")
            .Put(24, $"{widget}/FT/Sig/T(d)/AP<</N 30 0 R>>>>")
            .Put(30, SharedObjectsTests.Stream("/Subtype/Form/BBox[0 0 9 9]", "0 0 9 9 re f"))
            .Open();
        var editor = new Editor(new SharedObjectsTests.Pdf().Open());
        editor.InsertPages(0, source);
        byte[] merged = Assembler.Merge(new[] { source });
        foreach (byte[] data in new[] { merged, Assembler.Split(source, 1)[0], editor.ToBytes() })
        {
            var reader = new PdfReader(data);
            Assert.Equal(new[] { "Stamp", "Widget", "Stamp", "Widget" }, reader.GetAnnotations(0).Select(a => a.Subtype));
            var annots = (PdfArray)reader.Resolve(reader.Pages[0].Get("Annots"));
            var first = (PdfDictionary)reader.Resolve(annots[0]);
            Assert.Equal(new[] { "AP", "F", "Rect", "Subtype", "Type" }, first.Keys.Order(StringComparer.Ordinal));
            Assert.Equal(new[] { "d" }, reader.GetFields().Select(f => f.Name));
            Assert.Empty(reader.GetSignatures());
        }
        Assert.Equal("da7ee5b198346fcbb0b22e88d5b1ee628142f088dd481b4115e1535dd5db2bc5", Convert.ToHexString(SHA256.HashData(merged)).ToLowerInvariant());
    }

    [Theory]
    [InlineData(100_000, 0)]
    [InlineData(1, 50_000)]
    public void ButtonsThatLoseWidgetsDoNotCopyWhatTheyShare(int option, int look)
    {
        // 200 buttons of two widgets, one on the page, with the same options and looks.
        int[] buttons = Enumerable.Range(0, 200).Select(i => 1000 + 3 * i).ToArray();
        var pdf = new SharedObjectsTests.Pdf
        {
            Catalog = $"/AcroForm<</Fields[{string.Join(" ", buttons.Select(n => $"{n} 0 R"))}]>>",
            Page = $"/Annots[{string.Join(" ", buttons.Select(n => $"{n + 1} 0 R"))}]",
        }.Put(5, $"[({new string('x', option)})(b)]")
            .Put(6, $"<</N<</0 7 0 R/Off 7 0 R>>/D[{string.Concat(Enumerable.Repeat("1 ", look))}]>>")
            .Put(7, "<</Subtype/Form/BBox[0 0 1 1]/Length 0>>\nstream\n\nendstream");
        foreach (int n in buttons)
        {
            pdf.Put(n, $"<</T(b{n})/FT/Btn/Ff 32768/Opt 5 0 R/Kids[{n + 1} 0 R {n + 2} 0 R]>>");
            pdf.Put(n + 1, $"<</Subtype/Widget/Rect[0 0 9 9]/AS/0/AP 6 0 R/Parent {n} 0 R>>");
            pdf.Put(n + 2, $"<</Subtype/Widget/Rect[0 0 9 9]/Parent {n} 0 R>>");
        }
        byte[] output = Assembler.Merge(new[] { pdf.Open() });
        Assert.InRange(output.Length, 0, 400_000);
        Assert.Equal(200, new PdfReader(output).GetFields().Count);
    }

    [Fact]
    public void DamagedForm()
    {
        PdfReader reader = new SharedObjectsTests.Pdf
        {
            Catalog = "/AcroForm<</Fields[5 0 R 7 0 R 10 0 R 99 0 R 3 5 0 R]/DA 7/DR[]/CO[5 0 R 5 0 R]>>", Page = "/Annots[6 0 R 6 0 R]",
        }.Put(5, "<</T(a)/FT/Tx/Kids[6 0 R 5 0 R]>>").Put(6, "<</Subtype/Widget/Rect[0 0 9 9]/Parent 6 0 R/Kids[5 0 R 6 0 R]>>")
            .Put(7, "<</T(b)/FT/Tx/Kids[6 0 R]>>").Open();
        Assert.Equal("a= 0", Fields(new PdfReader(Assembler.Merge(new[] { reader }))));
    }
}
