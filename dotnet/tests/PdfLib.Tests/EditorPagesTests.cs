using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Pages moved, deleted and added in an existing document.</summary>
public class EditorPagesTests
{
    private static byte[] Pages => File.ReadAllBytes(TestData("page-tree.pdf"));

    private static Editor Open() => new(new PdfReader(Pages));

    private static byte[] Edited(string name, bool incremental)
    {
        Editor editor = Open();
        switch (name)
        {
            case "delete":
                editor.DeletePage(1);
                break;
            case "move":
                editor.MovePage(0, 5);
                editor.MovePage(3, 1);
                break;
            case "select":
                editor.SelectPages(new[] { 5, 2, 0 });
                editor.Page(1).DrawText("drawn", 20, 100);
                break;
            case "insert":
                EditPage first = editor.InsertPage(0);
                first.DrawText("cover", 72, 700);
                first.AddPageLink(72, 690, 40, 20, editor.Page(3));
                first.AddTextField("new", 72, 600, 100, 20, "typed");
                editor.InsertPage(7, 100.5, 50).Rotate(90);
                break;
            default:
                editor.Tagged = true;
                editor.DeletePage(2);
                editor.InsertPage(1, 200, 100).DrawText("new second", 20, 50);
                editor.MovePage(4, 0);
                break;
        }
        return editor.ToBytes(incremental);
    }

    // Built the same way in the Python and Java suites: the edits of Edited, whole and incremental.
    [Theory]
    [InlineData("delete", "6f6029ae0b6f24bcf70539809a08417dacdec24708c539332c79e03d0aff4ee9",
        "95ef3451d602d7caa121d80f513de3a21a3b798c3489d4d4effab70a88f35a6e")]
    [InlineData("move", "cd602fef51bf66d4cf5620c4c102334039c7d92b791df8e86c0d5dc0d8bed6fd",
        "c1f39ba445f6bec79bea6d4b126ee18172f81c56ee7d1d92f785fa9685d3808f")]
    [InlineData("select", "fcc85fb293020dc63647d762f5d516b37c6899f9e3b78af36b8ef75957771298",
        "83d287300f8aa1765c0b7ce02e95c53c15f82e97bbaf04a4ebb29f581b11305b")]
    [InlineData("insert", "a226fe1bf4d75ffe687ecc0f18e8d98d8a3f2c406a5e10e7d925084ba8851b3e",
        "8d96896dbefc680584a2bdca68b73cec25420c7570e7ca9025ed11a2e1e9ba61")]
    [InlineData("tagged", "08c32a4a3951243887be90624963a2349abeba64720d19482483294fd3be9a36",
        "b94f3190ec369aeebc7ddd01b9b51fd26c162846825f210aa551534282a7acf4")]
    public void SameInEveryLanguage(string name, string whole, string incremental)
    {
        Assert.Equal(whole, Convert.ToHexString(SHA256.HashData(Edited(name, false))).ToLowerInvariant());
        Assert.Equal(incremental, Convert.ToHexString(SHA256.HashData(Edited(name, true))).ToLowerInvariant());
    }

    internal static List<string> Texts(PdfReader reader) =>
        Enumerable.Range(0, reader.Pages.Count).Select(i => reader.ExtractText(i)).ToList();

    internal static string Fields(PdfReader reader) =>
        string.Join(", ", reader.GetFields().Select(f => $"{f.Name} {string.Join("+", f.Widgets.Select(w => w.Page))}"));

    internal static string Outline(IEnumerable<OutlineItem> items) => string.Join(", ",
        items.Select(i => $"{i.Title} {i.Page}" + (i.Children.Count > 0 ? $" ({Outline(i.Children)})" : "")));

    private static List<string> Parts(PdfReader reader) =>
        reader.GetStructure()[0].Children.Select(e => reader.StructureText(e)).ToList();

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public void Delete(bool incremental)
    {
        byte[] data = Edited("delete", incremental);
        var reader = new PdfReader(data);
        Assert.Equal(new[] { "Page 1", "Page 3", "Page 4", "Page 5", "Page 6" }, Texts(reader));
        Assert.Equal(new[] { "i", "A-7", "A-8", "A-9", "B" }, reader.GetPageLabels());
        Assert.Equal("both 1, group.b 1", Fields(reader));
        Assert.Equal("One 0 (Two 1 (Two B 1)), Four ", Outline(reader.GetOutline()));
        Assert.Equal(new[] { "Page 1", "Page 3", "Page 4" }, Parts(reader));
        Assert.False(reader.Catalog.ContainsKey("OpenAction"));
        string text = Encoding.Latin1.GetString(data);
        Assert.Equal(incremental, text.Contains("a note on page two"));
        Assert.Equal(incremental, text.StartsWith(Encoding.Latin1.GetString(Pages), StringComparison.Ordinal));
    }

    [Fact]
    public void PagesKeepWhatTheyHad()
    {
        var reader = new PdfReader(Edited("move", false));
        Assert.Equal(new[] { "Page 2", "Page 5", "Page 3", "Page 4", "Page 6", "Page 1" }, Texts(reader));
        Assert.Equal(new[] { "ii", "A-9", "A-7", "A-8", "B", "i" }, reader.GetPageLabels());
        Assert.Equal("both 0+2, group.a 0, group.b 2, own 0", Fields(reader));
        Assert.Equal("One 5 (Two 0 (Two A 0, Two B 2), Three 0), Four ", Outline(reader.GetOutline()));
        Assert.Equal(new[] { "Page 2 Page 3", "Page 4", "Page 1" }, Parts(reader));
        var editor = new Editor(reader);
        Assert.Equal(new double[] { 0, 0, 210, 310 }, editor.Page(0).Box);
        Assert.Equal(new double[] { 0, 0, 400, 400 }, editor.Page(4).Box);
        Assert.Equal(new[] { 0, 270, 90, 90, 270, 90 }, Enumerable.Range(0, 6).Select(i => editor.Page(i).Rotation));
        Assert.IsType<PdfReference>(reader.Pages[0].Get("Resources"));
    }

    [Fact]
    public void SelectInsertAndTag()
    {
        var selected = new PdfReader(Edited("select", false));
        Assert.Equal(new[] { "Page 6", "Page 3\ndrawn", "Page 1" }, Texts(selected));
        Assert.Equal(new[] { "B", "A-7", "i" }, selected.GetPageLabels());
        var inserted = new PdfReader(Edited("insert", true));
        Assert.Equal(new[] { "cover", "Page 1", "Page 2", "Page 3", "Page 4", "Page 5", "Page 6", "" }, Texts(inserted));
        Assert.Equal(new[] { "", "i", "ii", "A-7", "A-8", "A-9", "B", "" }, inserted.GetPageLabels());
        var editor = new Editor(inserted);
        Assert.Equal(new[] { 0, 0, 595.28, 841.89 }, editor.Page(0).Box);
        Assert.Equal(0, editor.Page(0).Rotation);
        Assert.Contains("new 0", Fields(inserted));
        Assert.Equal(new[] { "Page 1", "new second", "Page 2", "Page 4" }, Parts(new PdfReader(Edited("tagged", false))));
    }

    [Fact]
    public void IndexIsTheCurrentPlace()
    {
        Editor editor = Open();
        EditPage third = editor.Page(2);
        EditPage added = editor.InsertPage(0);
        Assert.Equal((7, 3, 0), (editor.PageCount, third.Index, added.Index));
        Assert.Same(third, editor.Page(3));
        editor.MovePage(3, 6);
        Assert.Equal(6, third.Index);
        editor.DeletePage(6);
        Assert.Throws<InvalidOperationException>(() => third.Index);
        editor.DeletePage(0);
        Assert.Equal(new[] { "Page 1", "Page 2", "Page 4", "Page 5", "Page 6" }, Texts(new PdfReader(editor.ToBytes())));
    }

    [Fact]
    public void PutBackChangesNothing()
    {
        Editor editor = Open();
        editor.MovePage(1, 4);
        editor.InsertPage(2);
        editor.DeletePage(2);
        editor.MovePage(4, 1);
        Assert.Equal(Open().ToBytes(), editor.ToBytes());
    }

    [Fact]
    public void WrongArguments()
    {
        Editor editor = Open();
        foreach (Action wrong in new Action[]
        {
            () => editor.DeletePage(6), () => editor.DeletePage(-1), () => editor.MovePage(0, 6), () => editor.MovePage(6, 0),
            () => editor.InsertPage(7), () => editor.Page(6), () => editor.SelectPages(new[] { 0, 6 }),
        })
        {
            Assert.Throws<ArgumentOutOfRangeException>(wrong);
        }
        Assert.Throws<ArgumentException>(() => editor.SelectPages(new[] { 1, 1 }));
        Assert.Throws<ArgumentException>(() => editor.InsertPage(0, 0, 10));
        Assert.Throws<ArgumentException>(() => editor.InsertPage(0, double.NaN, 10));
        editor.SelectPages(Array.Empty<int>());
        Assert.Throws<InvalidOperationException>(() => editor.ToBytes());
    }

    [Fact]
    public void WhatADeletedPageWasNeededFor()
    {
        Editor linked = Open();
        linked.Page(0).AddPageLink(0, 0, 10, 10, linked.Page(2));
        linked.DeletePage(2);
        Assert.Throws<InvalidOperationException>(() => linked.ToBytes());
        Editor tagged = Open();
        tagged.Tagged = true;
        tagged.Page(2).DrawText("tagged", 10, 10);
        Assert.Throws<InvalidOperationException>(() => tagged.DeletePage(2));
        Assert.Throws<InvalidOperationException>(() => tagged.SelectPages(new[] { 0 }));
    }

    internal static Signer MakeSigner() => Signer.FromPem(SignatureTests.Text("signer-key.pem"),
        SignatureTests.Text("signer.pem") + SignatureTests.Text("ca.pem"));

    [Fact]
    public void Signing()
    {
        var editor = new Editor(new PdfReader(SignatureTests.Contract()));
        editor.InsertPage(0);
        editor.Sign(MakeSigner(), new SignatureOptions { Page = 1, Rect = (72, 560, 220, 60), Time = SignatureTests.Time });
        editor.MovePage(1, 0);
        Assert.Throws<InvalidOperationException>(() => editor.DeletePage(0));
        var reader = new PdfReader(editor.ToBytes(incremental: true));
        Assert.True(reader.GetSignatures()[0].Valid);
        Assert.Contains("Signature1 0", Fields(reader));

        var signed = new Editor(new SharedObjectsTests.Pdf { Catalog = "/AcroForm<</Fields[5 0 R]>>", Pages = 2 }
            .Put(5, "<</Subtype/Widget/Rect[0 0 9 9]/FT/Sig/T(here)>>")
            .Put(11, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]/Annots[5 0 R]>>").Open());
        signed.Sign(MakeSigner(), new SignatureOptions { Field = "here", Time = SignatureTests.Time });
        signed.DeletePage(1);
        Assert.Throws<InvalidOperationException>(() => signed.ToBytes());

        var certify = new Editor(new PdfReader(SignatureTests.Contract()));
        certify.Sign(MakeSigner(), new SignatureOptions { Time = SignatureTests.Time, Certify = Certification.Annotations });
        var certified = new Editor(new PdfReader(certify.ToBytes()));
        certified.InsertPage(0);
        Assert.Throws<PdfPermissionException>(() => certified.ToBytes(incremental: true));
        Assert.Equal(2, new PdfReader(certified.ToBytes()).Pages.Count);
    }

    [Theory]
    [InlineData(Permission.Modify, true)]
    [InlineData(Permission.Assemble, true)]
    [InlineData(Permission.Print | Permission.Annotate, false)]
    public void Permissions(Permission permission, bool allowed)
    {
        var doc = new Document();
        doc.AddPage();
        doc.AddPage();
        doc.AddPage();
        doc.Encrypt("user", "owner", permission);
        byte[] data = doc.ToBytes();
        foreach (string password in new[] { "user", "owner" })
        {
            var editor = new Editor(new PdfReader(data, password));
            editor.MovePage(0, 2);
            editor.DeletePage(1);
            if (allowed || password == "owner")
            {
                Assert.Equal(2, new PdfReader(editor.ToBytes(), "user").Pages.Count);
            }
            else
            {
                Assert.Throws<PdfPermissionException>(() => editor.ToBytes());
            }
        }
    }

    [Theory]
    [InlineData("10 0 R")]
    [InlineData("<</Type/Pages/Kids[10 0 R]/Count 1>>")]
    public void DamagedPageTree(string tree)
    {
        var editor = new Editor(new SharedObjectsTests.Pdf().Put(1, $"<</Type/Catalog/Pages {tree}>>").Open());
        editor.InsertPage(1, 100, 100);
        foreach (bool incremental in new[] { false, true })
        {
            var reader = new PdfReader(editor.ToBytes(incremental));
            Assert.Equal(2, reader.Pages.Count);
            Assert.Equal(new PdfName("Page"), reader.Pages[0].Get("Type"));
        }
    }

    [Theory]
    [InlineData("/Type/Pages/Kids[1 0 R 10 0 R]/Count 2")]
    [InlineData("/Type/Pages/Kids[1 0 R]/Count 1")]
    [InlineData("/Kids[[1 0 R]]")]
    public void TheCatalogIsNoPage(string tree)
    {
        var editor = new Editor(new SharedObjectsTests.Pdf().Put(2, $"<<{tree}>>").Open());
        Assert.Single(editor.Reader.Pages); // if the tree has none, the one that it does not name
        editor.InsertPage(0, 100, 100);
        editor.DeletePage(1);
        PdfDictionary page = Assert.Single(new PdfReader(editor.ToBytes()).Pages);
        Assert.Equal(PdfArray.Of(0, 0, 100, 100), page.Get("MediaBox"));
    }

    private static string Refs(int first) => string.Join(" ", Enumerable.Range(first, 1200).Select(i => $"{i} 0 R"));

    [Fact]
    public void LoopsAndSharedLists()
    {
        var editor = new Editor(new SharedObjectsTests.Pdf
        {
            Catalog = "/Outlines 5 0 R/AcroForm<</Fields[7 0 R]>>/Names<</Dests 20 0 R>>/StructTreeRoot 22 0 R", Pages = 2,
        }.Put(5, "<</First 6 0 R/Last 6 0 R>>").Put(6, "<</Title(a)/Next 6 0 R/First 6 0 R/Dest[10 0 R/Fit]>>")
            .Put(7, "<</T(f)/Kids[7 0 R 8 0 R]>>").Put(8, "<</Subtype/Widget/P 10 0 R/Parent 7 0 R/Kids[7 0 R]>>")
            .Put(20, "<</Kids[20 0 R 21 0 R]>>").Put(21, "<</Names[(a)[10 0 R/Fit](b)[11 0 R/Fit]]/Kids[20 0 R]>>")
            .Put(22, "<</K[23 0 R 22 0 R]/ParentTree 24 0 R>>").Put(23, "<</S/P/Pg 10 0 R/K[0 23 0 R 22 0 R]>>")
            .Put(24, "<</Kids[24 0 R]/Nums[0 23 0 R]>>").Open());
        editor.MovePage(0, 1);
        editor.DeletePage(1);
        var reader = new PdfReader(editor.ToBytes());
        Assert.Single(reader.Pages);
        Assert.Empty(reader.GetOutline());

        // 1,200 fields that each have the same 1,200 kids: too many to go through.
        var many = new Editor(new SharedObjectsTests.Pdf { Catalog = $"/AcroForm<</Fields[{Refs(4000)}]>>", Pages = 2 }
            .Put(5, $"[{Refs(2000)}]").Put(2000, 1200, _ => "<</Subtype/Widget>>").Put(4000, 1200, _ => "<</T(f)/Kids 5 0 R>>").Open());
        many.DeletePage(0);
        Assert.Contains("too many to delete pages", Assert.Throws<PdfSyntaxException>(() => many.ToBytes()).Message);
    }

    /// <summary>Object 4, the page's content, is not where the file says, and object 1 is there twice.</summary>
    [Fact]
    public void ACatalogThatARepairLoses()
    {
        byte[] data = File.ReadAllBytes(TestData("lost-catalog.pdf"));
        foreach (Action<Editor> edit in new Action<Editor>[] { _ => { }, e => e.InsertPage(0), e => e.Page(0).DrawLine(0, 0, 9, 9) })
        {
            var editor = new Editor(new PdfReader(data));
            edit(editor);
            for (int i = 0; i < 2; i++)
            {
                Assert.Equal("the document catalog is missing", Assert.Throws<PdfSyntaxException>(() => editor.ToBytes()).Message);
            }
        }
    }

    /// <summary>
    /// Repairing the first file, which reading page 1 does, its object turns out to be a stream that comes
    /// later; the trailer of the second names page 1 as the catalog, and there is no page tree.
    /// </summary>
    [Theory]
    [InlineData("lost-page.pdf", "nothing", "First|Second", "248939c619b79ceb227d8d7df2792c841ac2859d5b0031f982282aedba0341b5")]
    [InlineData("lost-page.pdf", "insert", "|First|Second", "4b590ebfcc3968d42480b1c79fb807501dd7b397070807a7554b1f2eff330796")]
    [InlineData("lost-page.pdf", "lost", "Second", "d73239566373afb3e9adff63cc1c256496d1b4bbf27a30396cc490d72f32a405")]
    [InlineData("lost-page.pdf", "other", "First", "dc19df6fa4a7cc29499eb40bc26a07a607c0f1ac0e7ab36875fa610fee1649cb")]
    [InlineData("lost-page.pdf", "draw", "First Mark|Second", "60931a4b7843e081b726c96e2091ba68e5cb3b1018da4ed0f22576a2b4d498ec")]
    [InlineData("lost-page.pdf", "copy", "First|Second|First", "bef71fc5b97e0c1bb745cb4235e9c1de184ffefcbd9d5aecc2975f54bf97f32a")]
    [InlineData("page-as-catalog.pdf", "nothing", "First|Second", "96de144b74329e18522334876293e4b0656c334a42c6b61f231d6141c07a435a")]
    [InlineData("page-as-catalog.pdf", "insert", "|First|Second", "560dec62c6712dcde41cf2a5b274199497f77e614a0662c0a72d2b69fc14ccb8")]
    [InlineData("page-as-catalog.pdf", "lost", "Second", "3b19e6f6b3f31616f4fd5f5cdb0333a83627b9e1fcba13083c45553b4720a351")]
    [InlineData("page-as-catalog.pdf", "other", "First", "2fd2b035678f3e79c31e46592861905fe5fa0aed2786f1e98576598d97498a30")]
    [InlineData("page-as-catalog.pdf", "draw", "First Mark|Second", "8991562392d72815eca2d487427bc9a096a3c43b71c5643138a89344d3a1934f")]
    [InlineData("page-as-catalog.pdf", "copy", "First|Second|First", "13d0ef61d5ad27b39f81c1c23d2425ce9b67fa67867b5d86e2c613dd173bb66d")]
    public void APageThatLosesItsObjectStays(string file, string name, string texts, string hash)
    {
        foreach (bool readBefore in new[] { false, true })
        {
            var reader = new PdfReader(File.ReadAllBytes(TestData(file)));
            if (readBefore)
            {
                Assert.Contains("First", reader.ExtractText(0));
            }
            var editor = new Editor(reader);
            switch (name)
            {
                case "insert":
                    editor.InsertPage(0);
                    break;
                case "lost":
                    editor.DeletePage(0);
                    break;
                case "other":
                    editor.DeletePage(1);
                    break;
                case "draw":
                    editor.Page(0).DrawText("Mark", 20, 20);
                    break;
                case "copy":
                    editor.InsertPages(2, reader, new[] { 0 });
                    break;
            }
            for (int i = 0; i < 2; i++)
            {
                byte[] data = editor.ToBytes();
                var output = new PdfReader(data);
                Assert.Equal(texts, string.Join("|", Enumerable.Range(0, output.Pages.Count).Select(page =>
                    string.Join(" ", output.ExtractText(page).Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries)))));
                Assert.Equal(new PdfName("Catalog"), output.Catalog.Get("Type"));
                Assert.Equal(hash, Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(data)).ToLowerInvariant());
            }
        }
    }

    /// <summary>Nothing can be added to such a file, and the catalog is not taken for a new object.</summary>
    [Fact]
    public void TheCatalogHasTheHighestObjectNumber()
    {
        byte[] data = System.Text.Encoding.Latin1.GetBytes("%PDF-1.7 2147483647 0 obj<</Type/Catalog/Pages 2 0 R>>endobj 2 0 obj<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2/MediaBox[0 0 9 9]>>endobj "
            + "3 0 obj<</Type/Page/Parent 2 0 R>>endobj 4 0 obj<</Type/Page/Parent 2 0 R>>endobj trailer<</Root 2147483647 0 R>>");
        foreach (Action<Editor> edit in new Action<Editor>[] { e => { }, e => e.DeletePage(0), e => e.MovePage(0, 1) })
        {
            var editor = new Editor(new PdfReader(data));
            edit(editor);
            Assert.Contains("leave no room for new objects", Assert.Throws<PdfSyntaxException>(() => editor.ToBytes()).Message);
        }
    }
}
