using System.Security.Cryptography;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class EditorTaggingTests
{
    // Built the same way in the Python and Java suites.
    private const string WholeSha256 = "16bb08844bbd97f3fd254350892b07cc96a2d683124c38ad069549722c9cd1c4";
    private const string IncrementalSha256 = "df267bf89a73bd8cd212aaa67b85ef8c4dccd874f630ff2ddcb3d780c692d496";

    private static byte[] TaggedDocument()
    {
        var doc = new Document { Tagged = true };
        doc.AddRole("Chapter", "Sect");
        for (int i = 0; i < 3; i++)
        {
            Page page = doc.AddPage();
            using (doc.Group("Chapter"))
            {
                using (page.Mark("H1"))
                {
                    page.DrawText($"Page {i + 1}", 72, 720, size: 20);
                }
                page.DrawText("body", 72, 690);
            }
        }
        return doc.ToBytes();
    }

    private static byte[] Edited(bool incremental)
    {
        var editor = new Editor(new PdfReader(TaggedDocument())) { Tagged = true };
        editor.AddRole("Stamp", "Note");
        EditPage page = editor.Page(1);
        using (editor.Group("Chapter"))
        {
            using (page.Mark("Stamp"))
            {
                page.DrawText("added two", 72, 600);
            }
            using (page.Under.Mark("Figure", "background"))
            {
                page.Under.DrawRect(0, 0, 100, 100, fill: Paint.Rgb(0.9, 0.9, 1), noStroke: true);
            }
            using (page.Mark("Link"))
            {
                page.DrawText("link", 72, 580);
                page.AddLink(72, 577, 30, 12, "https://example.com", "Example");
            }
        }
        editor.Page(0).DrawText("first page", 72, 600);
        page.Under.AddNote(300, 300, "a note");
        EditPage last = editor.Page(2);
        last.AddTextField("name", 72, 500, 200, 20, "v", new FieldOptions { Tooltip = "Name" });
        var table = new Table(1, 1);
        table.AddHeaderRow("a", "b");
        table.AddRow("1", "2");
        last.DrawTable(table, 72, 400, 200);
        return editor.ToBytes(incremental);
    }

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    [Fact]
    public void SameInEveryLanguage()
    {
        Assert.Equal(WholeSha256, Sha256(Edited(false)));
        Assert.Equal(IncrementalSha256, Sha256(Edited(true)));
        var reader = new PdfReader(Edited(true));
        Assert.Equal("Page 1\nbody\nfirst page\nPage 2\nbody\nadded two\nlink\nPage 3\nbody\na\tb\n1\t2",
            reader.StructureText(reader.GetStructure()[0]));
    }

    [Fact]
    public void Refusals()
    {
        var doc = new Document();
        doc.AddPage();
        var untagged = new Editor(new PdfReader(doc.ToBytes()));
        Assert.Throws<InvalidOperationException>(() => untagged.Tagged = true);
        Assert.Throws<InvalidOperationException>(() => untagged.Page(0).Mark("P"));
        var late = new Editor(new PdfReader(TaggedDocument()));
        late.Page(0).DrawText("x", 1, 1);
        Assert.Throws<InvalidOperationException>(() => late.Tagged = true);
        var editor = new Editor(new PdfReader(TaggedDocument())) { Tagged = true };
        Assert.Throws<ArgumentException>(() => editor.AddRole("Chapter", "Part"));
        StructureGroup group = editor.Group("Sect");
        Assert.Throws<InvalidOperationException>(() => editor.ToBytes());
        group.Dispose();
        editor.Page(0).Under.Mark("P");
        Assert.Throws<InvalidOperationException>(() => editor.ToBytes());
    }

    [Fact]
    public void EmbeddedFontInAFieldAddedUnder()
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        var editor = new Editor(new PdfReader(TaggedDocument()));
        editor.Page(0).Under.AddTextField("f", 72, 500, 200, 20, "Hello", new FieldOptions { Font = font });
        Assert.Equal("Hello", new PdfReader(editor.ToBytes()).GetFields()[0].Value);
    }
}
