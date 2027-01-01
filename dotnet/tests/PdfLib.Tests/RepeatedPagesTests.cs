using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Pages that the page tree lists more than once, as some files do to show a page again: each time is a page.</summary>
public class RepeatedPagesTests
{
    /// <summary>Pages 10, 11, 10, then in a node of its own 10, 12 and 12, which lack contents. The tree has loops too.</summary>
    private static readonly byte[] Sample = File.ReadAllBytes(TestData("repeated-pages.pdf"));

    private static string Texts(byte[] data)
    {
        var reader = new PdfReader(data);
        return string.Join("|", Enumerable.Range(0, reader.Pages.Count)
            .Select(i => string.Join(" ", reader.ExtractText(i).Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries))));
    }

    private static byte[] Edited(string name, bool incremental = false)
    {
        var editor = new Editor(new PdfReader(Sample));
        switch (name)
        {
            case "draw":
                editor.Page(2).DrawText("Mark", 20, 20);
                editor.Page(0).Rotate(90);
                break;
            case "repeat":
                editor.DeletePage(2);
                break;
            case "first":
                editor.DeletePage(0);
                break;
            case "move":
                editor.MovePage(3, 0);
                break;
            case "flatten":
                editor.FlattenFields();
                break;
            case "fill":
                editor.SetField("name", "New");
                break;
            case "insert":
                editor.InsertPages(0, editor.Reader, new[] { 2, 0 });
                break;
            case "link":
                editor.Page(1).AddPageLink(0, 0, 9, 9, editor.Page(3));
                break;
        }
        return editor.ToBytes(incremental);
    }

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    [Fact]
    public void Reading()
    {
        var reader = new PdfReader(Sample);
        Assert.Equal("First|Second|First|First||", Texts(Sample));
        Assert.Equal(new int?[] { 10, 11, null, null, 12, null }, reader.PageReferences.Select(r => r?.Number));
        Assert.Equal(new[] { 2, 0, 2, 2, 0, 0 }, Enumerable.Range(0, 6).Select(i => reader.GetAnnotations(i).Count));
        Assert.Equal(new int?[] { 0, 1 }, reader.GetOutline().Select(item => item.Page));
        Assert.Equal(0, reader.GetFields()[0].Widgets[0].Page);
    }

    [Theory]
    [InlineData("draw", "First|Second|First Mark|First||", "5a70c1820bd4c0db85a34f3c77cd80dde5768aaaf603fd4cfd30abece3a7fd2a",
        "c2e531f10ab406bfb389eec6a4975e5bfcd2ccfedf48a8bcb6e021a2fd4a5aca")]
    [InlineData("repeat", "First|Second|First||", "4f54c79be58b515b5f37b1f15c356e7c8725cedf0d60c68999b410be3f2adad6",
        "e7ec380b91dce2df539b27ed262c6df01bc5005e19fdf39120b98b1735cfb784")]
    [InlineData("first", "Second|First|First||", "0fae1bf7f587e314024f8888194bf98b35a413d2a602e59b0564d40a85e27170",
        "327311718b45eede6da9644b6ef99160a92aa2bc5042b0191031ceb12b599f7d")]
    [InlineData("move", "First|First|Second|First||", "193fe93244771d13fc4257a0da9982749bf61c9bec06cbe1723f6e7a641dc0f7",
        "70b493ffa0aad246cbf2466602ba0ebe5d4ba4dbf24b1071f3cfdd9b9478e07b")]
    [InlineData("flatten", "First Value|Second|First Value|First Value||", "07229f58ceabf511f3e5bb73694dec872251ca4809df533bf2f2caa79ec80e76",
        "2f23a89e568cb7158e0257f71d2b512ec69eca734caa5c461601caa62f425bee")]
    [InlineData("fill", "First|Second|First|First||", "2964d4a23dff6714eac414575c8f2290b4f5ec6cf0ff84d0fcb9eb91ac78dd7b",
        "d5e3abd5008110989cce3496e545d0c4e4c2fd35e41e078928f647b5889cd4cd")]
    [InlineData("insert", "First|First|First|Second|First|First||", "f4c72882d232596ca4645a2e29ef0ead32b22fdef4df1c95fab1e89be609694a",
        "2448f00c80a007e6831abef148b4d7cefa9fee9f51f38d261102304472e1afd0")]
    [InlineData("link", "First|Second|First|First||", "9920a07273bd88c349b20110f32be0adb3268a101ce72028b15949f9e9ca46cc",
        "7dc48d667f806c26c1a18e583a4244be3aedde831b7456dcbe5ac11490ee37a5")]
    public void WhatIsDoneToOneIsNotDoneToTheOthers(string name, string expected, string whole, string update)
    {
        byte[] data = Edited(name);
        Assert.Equal(expected, Texts(data));
        Assert.Equal(expected, Texts(Edited(name, true)));
        Assert.Equal(whole, Sha256(data));
        Assert.Equal(update, Sha256(Edited(name, true)));
        Assert.Equal(name == "fill", new PdfReader(data).PageReferences.Contains(null));
    }

    [Fact]
    public void TheRestOfTheDocument()
    {
        Assert.Equal(new long[] { 90, 0, 0, 0, 90, 90 }, new PdfReader(Edited("draw")).Pages
            .Select(page => page.Get("Rotate") is PdfInteger i ? i.Value : 0)); // the last two inherited it
        var reader = new PdfReader(Edited("repeat")); // the first one keeps its tags and bookmark
        Assert.Equal(new[] { true, true, false, false, false }, reader.Pages.Select(page => page.ContainsKey("StructParents")));
        Assert.Equal(new int?[] { 0, 1 }, reader.GetStructure()[0].Children.Select(kid => ((StructureContent)kid.Kids[0]).Page));
        Assert.Equal(new int?[] { 0, 1 }, reader.GetOutline().Select(item => item.Page));
        Assert.Equal(new int?[] { 0 }, new PdfReader(Edited("first")).GetOutline().Select(item => item.Page));
    }

    [Fact]
    public void Redaction()
    {
        var editor = new Editor(new PdfReader(Sample));
        editor.Page(2).Redact(0, 50, 200, 50);
        Assert.Equal("First|Second||First||", Texts(editor.ToBytes()));
        editor.Page(0).Redact(0, 50, 200, 50);
        editor.Page(3).Redact(0, 50, 200, 50);
        byte[] data = editor.ToBytes();
        Assert.Equal("|Second||||", Texts(data));
        Assert.DoesNotContain("(First)", Encoding.Latin1.GetString(data));
    }

    [Fact]
    public void Merging()
    {
        byte[] data = Assembler.Merge(new[] { new PdfReader(Sample) });
        Assert.Equal("First|Second|First|First||", Texts(data));
        Assert.Equal("7b37bcd4cfabf219bcf1a4248f86dd33a5834be280c7953286280c993deb74b8", Sha256(data));
    }

    [Fact]
    public void RepeatedPagesHaveALimit()
    {
        PdfReader reader = new SharedObjectsTests.Pdf().Put(2, $"<</Type/Pages/Kids[{string.Concat(Enumerable.Repeat("10 0 R ", 2_000))}]>>")
            .Put(10, $"<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/X[{string.Concat(Enumerable.Repeat("0 ", 9_000))}]>>").Open();
        Assert.Contains("the pages that the page tree lists again have more than 10000000 entries",
            Assert.Throws<PdfSyntaxException>(() => reader.Pages).Message);
    }
}
