using System.Security.Cryptography;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Pages of other documents, and copies of its own, put into an existing document.</summary>
public class InsertPagesTests
{
    private static PdfReader Read(string name) => PdfReader.Open(TestData(name));

    private static byte[] Edited(string name, bool incremental = false)
    {
        var editor = new Editor(Read(name switch
        {
            "fields" or "flat" => "form-fields.pdf",
            "tagged" => "tags/report.pdf",
            _ => "page-tree.pdf",
        }));
        switch (name)
        {
            case "fields":
                editor.InsertPages(1, Read("form-fields.pdf"), new[] { 2, 0 });
                EditPage page = editor.Page(1);
                page.DrawText("on top", 20, 20);
                page.Under.DrawRect(0, 0, 50, 50, Paint.Rgb(0, 0, 0), Paint.Rgb(1, 1, 0));
                page.AddTextField("name_2", 20, 40, 100, 20, "new");
                editor.Page(0).AddPageLink(10, 10, 20, 20, page);
                editor.Page(2).Rotate(90);
                break;
            case "flat":
                editor.InsertPages(3, Read("form-fields.pdf"), new[] { 0 });
                editor.FlattenFields();
                break;
            case "tagged":
                editor.Tagged = true;
                editor.InsertPages(1, Read("tags/letter.pdf"));
                using (editor.Page(1).Mark("Note"))
                {
                    editor.Page(1).DrawText("seen", 20, 20);
                }
                editor.Page(0).DrawText("first", 20, 20);
                break;
            case "own":
                editor.InsertPages(6, editor.Reader, new[] { 4, 0 });
                editor.DeletePage(0);
                break;
            default:
                editor.InsertPages(6, Read("form-fields.pdf"), new[] { 1, 1 });
                editor.InsertPages(0, Read("tags/report.pdf"));
                editor.InsertPages(5, Read("page-tree.pdf"), new[] { 0, 3 });
                editor.MovePage(0, 8);
                editor.DeletePage(1);
                break;
        }
        return editor.ToBytes(incremental);
    }

    // Built the same way in the Python and Java suites: the edits of Edited, whole and incremental.
    [Theory]
    [InlineData("fields", "b9e059c4ef99d94d6777359e12e77a0c65410b3ff3a77b11afb5d40f2a635500",
        "0f80a09d404bce38dc7960869bc3fffd9bd7ac340b9c64c2c246c569dd407abb")]
    [InlineData("flat", "577bf5023b4001c7b84d1f101278f8b7448f76514d2fc4c5533ab86929e01912",
        "850689cd054c40094a33213566538c56d46c6ebe1f38acb43134ce98c889b193")]
    [InlineData("tagged", "cc5f3c9d9296250577f5a443fc8f856e069afeb28ed5fd86dad1f410172d798a",
        "f80c87b92d95ba224d276e4fcfa257e9fd5b5c24f232598ffa0236dbe078cb9c")]
    [InlineData("own", "9062d0af5db8a462ba5b0544b077c3fd5200723bffda139114e2dd584510c8aa",
        "1637be30a81f74a6a506c8fa86764f4509c3d7d8f8aa1bab8e5728dfc6839df3")]
    [InlineData("many", "c29a64ad36e8616567440eba865ea875117b6f7e758cbff191100078e95d72b4",
        "3213cbe9fc12638ded71ee7a9c6190fa37a8d2cb908c04c412ac2abc775939df")]
    public void SameInEveryLanguage(string name, string whole, string incremental)
    {
        byte[] first = Edited(name), second = Edited(name, true);
        Assert.Equal(whole, Convert.ToHexString(SHA256.HashData(first)).ToLowerInvariant());
        Assert.Equal(incremental, Convert.ToHexString(SHA256.HashData(second)).ToLowerInvariant());
        PdfReader one = new(first), two = new(second);
        Assert.Equal(EditorPagesTests.Texts(one), EditorPagesTests.Texts(two));
        Assert.Equal(EditorPagesTests.Outline(one.GetOutline()), EditorPagesTests.Outline(two.GetOutline()));
        Assert.Equal(EditorPagesTests.Fields(one), EditorPagesTests.Fields(two));
        Assert.Equal(AssemblerTagsTests.Tree(one), AssemblerTagsTests.Tree(two));
    }

    [Fact]
    public void FieldsGetNamesThatAreFree()
    {
        var reader = new PdfReader(Edited("fields"));
        Assert.Equal(new[]
        {
            "choice 0+3+4", "choice_2 2+1", "group.first 0", "group.inner.second 3", "group.inner.third 4", "group_2.first 2",
            "group_2.inner.third 1", "name 0", "name_2 1", "name_3 2", "nowhere ", "signed 0", "unsigned 3",
        }, EditorPagesTests.Fields(reader).Split(", ").OrderBy(f => f, StringComparer.Ordinal));
        var form = (PdfDictionary)reader.Resolve(reader.Catalog.Get("AcroForm"));
        var resources = (PdfDictionary)reader.Resolve(form.Get("DR"));
        Assert.Superset(new HashSet<string> { "Helv", "My Font", "Unused", "My Font_2" },
            ((PdfDictionary)reader.Resolve(resources.Get("Font"))).Keys.ToHashSet());
        Assert.Equal(new PdfInteger(3), form.Get("SigFlags"));
        var editor = new Editor(reader); // and now they can be filled in
        editor.SetField("name_3", "Bea");
        Assert.Equal("Bea", new PdfReader(editor.ToBytes()).GetFields().Single(f => f.Name == "name_3").Value);
    }

    [Fact]
    public void FieldsOfInsertedPagesAreFlattenedToo()
    {
        var reader = new PdfReader(Edited("flat"));
        Assert.False(reader.Catalog.ContainsKey("AcroForm"));
        Assert.Empty(reader.GetFields());
        Assert.Equal(TextExtractor.PageContent(reader, reader.Pages[0]), TextExtractor.PageContent(reader, reader.Pages[3]));
        Assert.DoesNotContain(Enumerable.Range(0, 4).SelectMany(i => reader.GetAnnotations(i)), a => a.Subtype == "Widget");
    }

    [Fact]
    public void TagsArePutWhereThePagesAre()
    {
        var reader = new PdfReader(Edited("tagged"));
        AssemblerTagsTests.Check(reader);
        Assert.Equal("Document[Heading=H1[0.0] Body=P[0.1 4.0] Unknown=Other[] Table[TR[TH#h1[0.2] TH#h2[0.3]] TR[TD[0.4] TD[3.0]] "
            + "TR[TD[3.1] TD[]]] Note#n1[3.2] Figure[3.0x Caption[3.1x]] Link[0@] P[0.0x] Heading_3=H2[1.0] "
            + "Table[Caption_2=P[1.3] TR[TH#h1_2[1.1] TD[1.2]]] Note[1.0x] Unknown_2=P[2.0] Body=P[4.2 Form[4@]]]",
            AssemblerTagsTests.Tree(reader));
        Assert.Equal(new[] { "de", "de", "en", "de-AT" },
            reader.GetStructure()[0].Children.Select(e => e.Language).Skip(8).Take(4));
    }

    [Fact]
    public void CopiesOfTheDocumentsOwnPages()
    {
        var reader = new PdfReader(Edited("own"));
        Assert.Equal(new[] { "Page 2", "Page 3", "Page 4", "Page 5", "Page 6", "Page 5", "Page 1" }, EditorPagesTests.Texts(reader));
        Assert.Equal(new[] { "ii", "A-7", "A-8", "A-9", "B", "", "" }, reader.GetPageLabels());
        Assert.EndsWith(", One 6", EditorPagesTests.Outline(reader.GetOutline()));
        // The copies use the images of the document, and links on them open its pages.
        byte[] source = new SharedObjectsTests.Pdf { Pages = 2 }
            .Put(5, SharedObjectsTests.Stream("/Type/XObject/Subtype/Image/Width 100/Height 100/BitsPerComponent 8/ColorSpace/DeviceGray",
                new string('x', 10_000)))
            .Put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/Resources<</XObject<</I 5 0 R>>>>/Annots[6 0 R 7 0 R]>>")
            .Put(6, "<</Subtype/Link/Rect[0 0 1 1]/Dest[11 0 R/Fit]>>")
            .Put(7, "<</Subtype/Link/Rect[0 0 1 1]/Dest[10 0 R/Fit]>>").Bytes();
        var editor = new Editor(new PdfReader(source));
        for (int i = 0; i < 5; i++)
        {
            editor.InsertPages(2, editor.Reader, new[] { 0 });
        }
        byte[] output = editor.ToBytes();
        Assert.True(output.Length < source.Length + 4000);
        var copied = new PdfReader(output);
        List<PdfReference?> pages = copied.PageReferences.ToList();
        IEnumerable<int> Links(int page) => ((PdfArray)copied.Resolve(copied.Pages[page].Get("Annots")))
            .Select(link => pages.IndexOf((PdfReference)((PdfArray)((PdfDictionary)copied.Resolve(link)).Get("Dest")!)[0]));
        Assert.Equal(new[] { 1, 0 }, Links(0));
        Assert.Equal(new[] { 1, 2 }, Links(2)); // of several copies, they open the first
        Assert.Equal(new[] { 1, 2 }, Links(6));
    }

    [Fact]
    public void SeveralInsertions()
    {
        var reader = new PdfReader(Edited("many"));
        Assert.Equal(new[] { "100", "Page 1", "Page 2", "Page 1", "Page 4", "Page 3", "Page 4", "Report", "Page 5", "Page 6", "", "" },
            EditorPagesTests.Texts(reader).Select(text => text.Split('\n')[0]));
        Assert.Equal("One 1 (Two 2 (Two A 2, Two B 5), Three 2), Four , One 3", EditorPagesTests.Outline(reader.GetOutline()));
        Assert.Equal(new[] { "Document", "Sect", "Sect", "Document", "P" }, // by their pages
            reader.GetStructure()[0].Children.Select(e => e.Type));
    }

    [Fact]
    public void WithoutWhatComesAlong()
    {
        var editor = new Editor(Read("tags/report.pdf"));
        editor.InsertPages(0, Read("page-tree.pdf"), bookmarks: false, forms: false, tags: false);
        var reader = new PdfReader(editor.ToBytes());
        Assert.Equal(9, reader.Pages.Count);
        Assert.Empty(reader.GetOutline());
        Assert.Equal("name", Assert.Single(reader.GetFields()).Name);
        Assert.Equal(Read("tags/report.pdf").GetStructure()[0].Children.Select(e => e.Type), reader.GetStructure()[0].Children.Select(e => e.Type));
    }

    [Fact]
    public void IntoAPlainDocument()
    {
        // It has no form, outline or tags: it gets the first two. What its pages inherit is not for the new ones.
        var editor = new Editor(new SharedObjectsTests.Pdf
        {
            Pages = 2, Tree = "/CropBox[0 0 5 5]/Rotate 90/Resources<</Font<</F 1>>>>",
        }.Open());
        editor.InsertPages(1, new SharedObjectsTests.Pdf().Put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 50 60]>>").Open());
        editor.InsertPages(3, Read("page-tree.pdf"));
        EditPage page = editor.Page(1);
        page.DrawText("on the bare page", 1, 1);
        Assert.Equal((50.0, 60.0, 0), (page.Width, page.Height, page.Rotation));
        var reader = new PdfReader(editor.ToBytes());
        PdfDictionary bare = reader.Pages[1];
        Assert.Equal(PdfArray.Of(0, 0, 50, 60), bare.Get("CropBox"));
        Assert.Equal(new PdfInteger(0), bare.Get("Rotate"));
        Assert.False(((PdfDictionary)bare.Get("Resources")!).ContainsKey("Font"));
        Assert.False(reader.Catalog.ContainsKey("StructTreeRoot"));
        Assert.Equal(3, reader.GetOutline()[0].Page);
        Assert.Equal(4, reader.GetFields().Count);
    }

    [Fact]
    public void SigningAnInsertedPage()
    {
        var document = new Document();
        document.AddPage().DrawText("contract", 72, 700);
        var editor = new Editor(new PdfReader(document.ToBytes()));
        editor.InsertPages(1, Read("form-fields.pdf"), new[] { 0 });
        editor.Sign(EditorPagesTests.MakeSigner(), new SignatureOptions
        {
            Field = "name", Page = 1, Rect = (300, 20, 100, 50), Time = SignatureTests.Time,
        });
        var reader = new PdfReader(editor.ToBytes());
        Assert.Equal("name", reader.GetSignatures()[0].Name);
        Assert.True(reader.GetSignatures()[0].Valid);
        Assert.Contains(reader.GetFields(), f => f.Name == "name_2");
    }

    [Fact]
    public void LongValuesAndManyCallsAreQuick()
    {
        byte[] data = AssemblerTests.Sharing(2000);
        var clock = System.Diagnostics.Stopwatch.StartNew();
        var editor = new Editor(new PdfReader(data));
        editor.InsertPages(1, editor.Reader);
        editor.InsertPages(5, new PdfReader(data));
        Assert.True(editor.ToBytes().Length < 8 * data.Length);
        var many = new Editor(Read("page-tree.pdf"));
        PdfReader reader = Read("page-tree.pdf");
        for (int i = 0; i < 3000; i++)
        {
            many.InsertPages(1, reader, new[] { 5 });
        }
        Assert.Equal(3006, new PdfReader(many.ToBytes()).Pages.Count);
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(10));
    }

    [Fact]
    public void WhatIsRefused()
    {
        var editor = new Editor(Read("page-tree.pdf"));
        PdfReader other = Read("page-tree.pdf");
        Assert.Throws<ArgumentOutOfRangeException>(() => editor.InsertPages(-1, other));
        Assert.Throws<ArgumentOutOfRangeException>(() => editor.InsertPages(7, other));
        Assert.Throws<ArgumentOutOfRangeException>(() => editor.InsertPages(0, other, new[] { 6 }));
        Assert.Throws<ArgumentOutOfRangeException>(() => editor.InsertPages(0, other, new[] { -1 }));
        Assert.Equal(6, editor.PageCount);
        editor.InsertPages(0, new SharedObjectsTests.Pdf().Put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 0 9]>>").Open());
        Assert.Equal("page 0 has an empty media box", // it can be there, but not be drawn on
            Assert.Throws<PdfSyntaxException>(() => editor.Page(0)).Message);
        Assert.Equal(7, new PdfReader(editor.ToBytes()).Pages.Count);
        editor.Page(1).Redact(0, 0, 10, 10);
        Assert.Equal("pages cannot be inserted and redacted in one edit: save, then redact",
            Assert.Throws<InvalidOperationException>(() => editor.ToBytes()).Message);
    }
}
