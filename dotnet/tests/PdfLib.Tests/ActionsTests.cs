using System.Diagnostics;
using Xunit;
using static PdfLib.Tests.SharedObjectsTests;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Actions of links, bookmarks, pages and documents: written, listed, and changed in existing files.</summary>
public class ActionsTests
{
    // Built the same way in the Python and Java suites.
    private const string NewSha256 = "b08a0037355f56b011db27dc0e6b6625d7de7f3938a2d1491bd653ca5d302738";
    private const string UpdateSha256 = "b887ac32fad4ea15233adc571cdff9142f8c3843dbcfd4f8f92aaae1c7923f41";

    private const string FormUri = "https://example.com/form";

    private static byte[] Made()
    {
        var doc = new Document();
        Page first = doc.AddPage(400, 400);
        Page second = doc.AddPage(400, 400);
        Layer plan = doc.AddLayer("Plan", visible: false);
        Layer notes = doc.AddLayer("Notes");
        first.AddLink(10, 10, 80, 12, "https://example.com/", "home");
        var actions = new[]
        {
            PdfAction.GoTo(second), PdfAction.GoTo(second, 300), PdfAction.GoToFile("annex/b.pdf", 2),
            PdfAction.GoToFile("\u00e9.pdf", top: 100.5, newWindow: true), PdfAction.Launch("notes.txt", newWindow: false),
            PdfAction.Named("Print"), PdfAction.JavaScript("app.alert('\u20ac');"),
            PdfAction.SubmitForm(FormUri, "xfdf", new[] { "name", "address.city" }, includeEmpty: true),
            PdfAction.SubmitForm(FormUri, "html", new[] { "secret" }, exclude: true),
            PdfAction.SubmitForm(FormUri), PdfAction.ResetForm(), PdfAction.ResetForm(new[] { "a", "b" }, exclude: true),
            PdfAction.Hide(new[] { "name" }), PdfAction.Hide(new[] { "name", "address.city" }, hidden: false),
            PdfAction.SetLayers(show: new[] { plan }, hide: new[] { notes })
                .Then(PdfAction.Named("NextPage"), PdfAction.SetLayers(toggle: new[] { plan })),
            PdfAction.Uri("https://example.com/a").Then(PdfAction.JavaScript("1;").Then(PdfAction.JavaScript("2;"))),
        };
        for (int i = 0; i < actions.Length; i++)
        {
            first.AddActionLink(10, 30 + 20 * i, 80, 12, actions[i], i > 0 ? $"action {i}" : null);
        }
        first.OnOpen = PdfAction.JavaScript("opened();");
        second.OnOpen = second.OnClose = PdfAction.GoTo(first);
        doc.OpenAction = PdfAction.GoTo(second, 200).Then(PdfAction.Named("Print"));
        doc.AddScript("tools", "function opened() {}");
        doc.AddScript("a script", "var x = 1;");
        Bookmark top = doc.AddBookmark("Second", second);
        top.Add("Web", PdfAction.Uri("https://example.com/"));
        doc.AddBookmark("Print", PdfAction.Named("Print"));
        return doc.ToBytes();
    }

    private static byte[] Edited(bool incremental)
    {
        var editor = new Editor(new PdfReader(Made()));
        EditPage page = editor.Page(1);
        page.AddActionLink(10, 10, 50, 10, PdfAction.GoTo(editor.Page(0), 50));
        page.AddActionLink(10, 30, 50, 10, PdfAction.SetLayers(hide: new[] { editor.AddLayer("New") }));
        page.OnClose = PdfAction.JavaScript("closed();");
        editor.OpenAction = PdfAction.GoTo(page);
        editor.AddScript("tools", "function opened() { return 1; }"); // in place of the one it has
        editor.AddScript("b", "2;");
        return editor.ToBytes(incremental);
    }

    private static List<string> Listed(byte[] data) => new PdfReader(data).GetActions().Select(a =>
        a.Place + (a.Page is null ? "" : $" {a.Page}") + (a.Name is null ? "" : " " + a.Name) + $", {a.Trigger}: {a.Kind}"
        + (a.Value is null ? "" : " " + a.Value) + (a.Target is null ? "" : $" -> {a.Target}")).ToList();

    private static readonly string[] New =
    {
        "document, open: GoTo -> 1", "document, open: Named Print", "script a script, open: JavaScript var x = 1;",
        "script tools, open: JavaScript function opened() {}", "page 0, open: JavaScript opened();",
        "annotation 0, click: URI https://example.com/", "annotation 0, click: GoTo -> 1", "annotation 0, click: GoTo -> 1",
        "annotation 0, click: GoToR annex/b.pdf -> 2", "annotation 0, click: GoToR \u00e9.pdf -> 0",
        "annotation 0, click: Launch notes.txt", "annotation 0, click: Named Print",
        "annotation 0, click: JavaScript app.alert('\u20ac');", "annotation 0, click: SubmitForm " + FormUri,
        "annotation 0, click: SubmitForm " + FormUri, "annotation 0, click: SubmitForm " + FormUri,
        "annotation 0, click: ResetForm", "annotation 0, click: ResetForm", "annotation 0, click: Hide",
        "annotation 0, click: Hide", "annotation 0, click: SetOCGState", "annotation 0, click: Named NextPage",
        "annotation 0, click: SetOCGState", "annotation 0, click: URI https://example.com/a",
        "annotation 0, click: JavaScript 1;", "annotation 0, click: JavaScript 2;", "page 1, open: GoTo -> 0",
        "page 1, close: GoTo -> 0", "bookmark Web, click: URI https://example.com/", "bookmark Print, click: Named Print",
    };

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(NewSha256, Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(Made())).ToLowerInvariant());
        Assert.Equal(UpdateSha256, Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(Edited(true))).ToLowerInvariant());
    }

    [Fact]
    public void WrittenAndListed()
    {
        byte[] data = Made();
        Assert.Equal(New, Listed(data));
        var reader = new PdfReader(data);
        List<string> actions = ((PdfArray)reader.Resolve(reader.Pages[0].Get("Annots")))
            .Select(item => ((PdfDictionary)reader.Resolve(item)).Get("A")!.ToString()!).Skip(1).ToList();
        Assert.EndsWith("/XYZ null 300 null] >>", actions[1]);
        Assert.Equal("<< /S /GoToR /F << /Type /Filespec /F (annex/b.pdf) /UF (annex/b.pdf) >> /D [2 /Fit] >>", actions[2]);
        Assert.EndsWith("/D [0 /XYZ null 100.5 null] /NewWindow true >>", actions[3]);
        Assert.Equal("<< /S /SubmitForm /F << /Type /Filespec /FS /URL /F (https://example.com/form) >> "
            + "/Fields [(name) (address.city)] /Flags 34 >>", actions[7]);
        Assert.EndsWith("/Fields [(secret)] /Flags 5 >>", actions[8]);
        Assert.DoesNotContain("Flags", actions[9]);
        Assert.Equal(new[]
        {
            "<< /S /ResetForm >>", "<< /S /ResetForm /Fields [(a) (b)] /Flags 1 >>",
            "<< /S /Hide /T [(name)] /H true >>", "<< /S /Hide /T [(name) (address.city)] /H false >>",
        }, actions.GetRange(10, 4));
        var groups = (PdfArray)((PdfDictionary)reader.Resolve(reader.Catalog.Get("OCProperties"))).Get("OCGs")!;
        Assert.Equal($"<< /S /SetOCGState /State [/ON {groups[0]} /OFF {groups[1]}] /Next [<< /S /Named /N /NextPage >> "
            + $"<< /S /SetOCGState /State [/Toggle {groups[0]}] >>] >>", actions[14]);
    }

    [Fact]
    public void OtherReaders()
    {
        using var document = UglyToad.PdfPig.PdfDocument.Open(Made());
        var links = document.GetPage(1).GetAnnotations().ToList();
        Assert.Equal(17, links.Count);
        Assert.Equal("https://example.com/", ((UglyToad.PdfPig.Actions.UriAction)links[0].Action!).Uri);
        Assert.Equal(2, ((UglyToad.PdfPig.Actions.GoToAction)links[1].Action!).Destination.PageNumber);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public void Editing(bool incremental)
    {
        List<string> got = Listed(Edited(incremental));
        Assert.Equal(new[]
        {
            "document, open: GoTo -> 1", "script a script, open: JavaScript var x = 1;", "script b, open: JavaScript 2;",
            "script tools, open: JavaScript function opened() { return 1; }", "page 0, open: JavaScript opened();",
        }, got.Take(5));
        Assert.Equal(New[5..^4], got.ToArray()[5..^6]);
        Assert.Equal(new[]
        {
            "page 1, open: GoTo -> 0", "page 1, close: JavaScript closed();", "annotation 1, click: GoTo -> 0",
            "annotation 1, click: SetOCGState", New[^2], New[^1],
        }, got.TakeLast(6));
    }

    [Fact]
    public void ADeletedPage()
    {
        var editor = new Editor(new PdfReader(Made()));
        editor.OpenAction = PdfAction.GoTo(editor.Page(1));
        editor.DeletePage(1);
        Assert.Throws<InvalidOperationException>(() => editor.ToBytes());
        editor.OpenAction = null;
        Assert.Equal("script a script, open: JavaScript var x = 1;", Listed(editor.ToBytes())[0]); // that of the file is gone
    }

    [Fact]
    public void WhatIsRefused()
    {
        var doc = new Document();
        var other = new Document();
        Page page = doc.AddPage();
        Page foreign = other.AddPage();
        doc.AddScript("a", "1");
        foreach (Action wrong in new Action[]
        {
            () => PdfAction.Uri("a b\n"), () => PdfAction.Named("Quit"), () => PdfAction.JavaScript(""), () => PdfAction.Launch(""),
            () => PdfAction.GoToFile("a.pdf", -1), () => PdfAction.GoTo(page, double.NaN), () => PdfAction.SubmitForm("x", "doc"),
            () => PdfAction.SubmitForm("\u00e9"), () => PdfAction.ResetForm(Array.Empty<string>()),
            () => PdfAction.ResetForm(exclude: true), () => PdfAction.Hide(Array.Empty<string>()), () => PdfAction.SetLayers(),
            () => page.AddActionLink(0, 0, 1, 1, null!),
            () => page.AddActionLink(0, 0, 1, 1, PdfAction.Uri("a").Then(PdfAction.GoTo(foreign))),
            () => page.AddActionLink(0, 0, 1, 1, PdfAction.SetLayers(show: new[] { other.AddLayer("x") })),
            () => doc.OpenAction = PdfAction.GoTo(foreign), () => page.OnOpen = PdfAction.GoTo(foreign),
            () => doc.AddScript("", "1"), () => doc.AddScript("b", ""), () => doc.AddScript("a", "2"),
        })
        {
            Assert.ThrowsAny<ArgumentException>(wrong);
        }
    }

    [Fact]
    public void Permissions()
    {
        var doc = new Document();
        doc.AddPage();
        doc.Encrypt("", "owner", Permission.Annotate);
        byte[] data = doc.ToBytes();
        var links = new Editor(new PdfReader(data));
        links.Page(0).AddActionLink(0, 0, 9, 9, PdfAction.Named("Print"));
        Assert.Equal(new[] { "annotation 0, click: Named Print" }, Listed(links.ToBytes()));
        foreach (Action<Editor> change in new Action<Editor>[]
        {
            e => e.OpenAction = PdfAction.Named("Print"), e => e.AddScript("a", "1"),
            e => e.Page(0).OnOpen = PdfAction.Named("Print"),
        })
        {
            var editor = new Editor(new PdfReader(data));
            change(editor);
            Assert.Throws<PdfPermissionException>(() => editor.ToBytes());
        }
    }

    private static Document Archived(Action<Document> change)
    {
        var doc = new Document { PdfA = "2b" };
        doc.AddPage();
        change(doc);
        return doc;
    }

    [Fact]
    public void PdfaAndPdfua()
    {
        foreach (var (message, change) in new (string, Action<Document>)[]
        {
            ("scripts", d => d.AddScript("a", "1")),
            ("opening and closing", d => d.Pages[0].OnClose = PdfAction.Uri("a")),
            ("Launch", d => d.OpenAction = PdfAction.Named("NextPage").Then(PdfAction.Launch("a"))),
            ("Print", d => d.AddBookmark("a", PdfAction.Uri("a")).Add("b", PdfAction.Named("Print"))),
            ("JavaScript", d => d.Pages[0].AddActionLink(0, 0, 1, 1, PdfAction.JavaScript("1"))),
        })
        {
            Document refused = Archived(change);
            Assert.Contains(message, Assert.Throws<InvalidOperationException>(() => refused.ToBytes()).Message);
        }
        Assert.Equal(2, Listed(Archived(d => d.Pages[0].AddActionLink(0, 0, 1, 1,
            PdfAction.GoToFile("a.pdf").Then(PdfAction.SubmitForm("b")))).ToBytes()).Count);
        var doc = new Document { PdfUa = true, Language = "en" };
        doc.Info.Title = "Title";
        Page page = doc.AddPage();
        page.AddActionLink(0, 0, 1, 1, PdfAction.GoToFile("annex.pdf")); // its path describes it
        Assert.Equal("annex.pdf", new PdfReader(doc.ToBytes()).GetAnnotations(0)[0].Contents);
        page.AddActionLink(0, 0, 1, 1, PdfAction.Named("Print"));
        Assert.Contains("description, for each link", Assert.Throws<InvalidOperationException>(() => doc.ToBytes()).Message);
    }

    [Fact]
    public void WhatFilesHave()
    {
        Pdf pdf = new Pdf
        {
            Catalog = "/OpenAction[10 0 R/Fit]/AA<</WP<</S/JavaScript/JS(p)>>>>/Names<</Dests 7 0 R/JavaScript<</Kids[<</Names[(s)3 0 R]>>]"
                + ">>>>/AcroForm<</Fields[20 0 R 22 0 R 26 0 R]>>/Outlines<</First 24 0 R>>",
            Page = "/Annots[21 0 R 23 0 R<</Subtype/Link/A<</S/GoToR/F<</F(o.pdf)>>/D(n)>>>>]/AA<</C<</S/URI/URI(y)>>>>",
        }.Put(3, "<</S/JavaScript/JS 4 0 R/Next 5 0 R>>").Put(4, Stream("", "app.alert(1);"))
            .Put(5, "<</S/Launch/Win<</F(cmd.exe)>>/Next[3 0 R 6 0 R]>>")
            .Put(6, "<</S/GoTo/D(there)/Next<</S/ImportData/F(\\\\\\\\host\\\\a.fdf)>>>>").Put(7, "<</Names[(there)[10 0 R/Fit]]>>")
            .Put(20, "<</T(a)/Kids[21 0 R]>>")
            .Put(21, "<</Parent 20 0 R/T(b)/FT/Tx/Subtype/Widget/AA<</K 3 0 R/E<</S/URI/URI(x)>>>>/A<</S/ResetForm>>>>")
            .Put(22, "<</T(c)/FT/Tx/Kids[23 0 R]/AA<</C<</S/JavaScript/JS(sum)>>>>>>").Put(23, "<</Parent 22 0 R/Subtype/Widget>>")
            .Put(26, "<</T(d)/FT/Tx/Subtype/Widget/AA<</F<</S/JavaScript/JS(no)>>>>>>") // on no page
            .Put(24, "<</Title(t)/A<</S/Rendition/JS(r)>>/First 25 0 R>>").Put(25, "<</Title(u)/Dest[10 0 R/Fit]/Next 24 0 R>>");
        var fromThree = new[] { "JavaScript app.alert(1);", "Launch cmd.exe", "GoTo -> 0", "ImportData \\\\host\\a.fdf" };
        IEnumerable<string> expected = new[] { "document, open: GoTo -> 0", "document, will_print: JavaScript p" }
            .Concat(fromThree.Select(x => "script s, open: " + x))
            .Concat(new[] { "page 0, close: URI y", "field 0 a.b, click: ResetForm", "field 0 a.b, enter: URI x" })
            .Concat(fromThree.Select(x => "field 0 a.b, keystroke: " + x))
            .Concat(new[]
            {
                "annotation 0, click: GoToR o.pdf", "field c, calculate: JavaScript sum", "field d, format: JavaScript no",
                "bookmark t, click: Rendition r",
            });
        Assert.Equal(expected, Listed(pdf.Bytes()));
    }

    [Fact]
    public void AScriptThatCannotBeRead()
    {
        PdfActionInfo action = Assert.Single(new Pdf { Catalog = "/OpenAction 3 0 R" }.Put(3, "<</S/JavaScript/JS 4 0 R>>")
            .Put(4, Stream("/Filter/Unknown", "x")).Open().GetActions());
        Assert.Equal(("JavaScript", null), (action.Kind, action.Value));
    }

    [Fact]
    public void ScriptsOfTheSameName()
    {
        var editor = new Editor(new Pdf { Catalog = "/Names<</JavaScript<</Kids[3 0 R 3 0 R<</Names[(b)5 0 R]>>]>>>>" }
            .Put(3, "<</Names[(a)4 0 R(a)5 0 R(c)5 0 R]>>").Put(4, "<</S/JavaScript/JS(4)>>").Put(5, "<</S/JavaScript/JS(5)>>").Open());
        editor.AddScript("bb", "6");
        Assert.Equal(new[] { "a4", "b5", "bb6", "c5" }, new PdfReader(editor.ToBytes()).GetActions().Select(a => a.Name + a.Value));
    }

    [Fact]
    public void HostileActionsAreQuick()
    {
        const int many = 20_000;
        var watch = Stopwatch.StartNew();
        Pdf Shared(string next) => new Pdf
        {
            Catalog = "/OpenAction 3 0 R", Pages = 500, Page = "/Annots 6 0 R/AA<</O 3 0 R/C 3 0 R>>",
        }.Put(3, "<</S/JavaScript/JS 4 0 R/Next 5 0 R>>").Put(4, Stream("", new string('x', 100_000))).Put(5, next)
            .Put(6, "[" + string.Concat(Enumerable.Repeat("7 0 R ", many)) + "]")
            .Put(7, "<</Subtype/Link/A 3 0 R/AA<</E 3 0 R/X 3 0 R>>>>").Put(8, "[" + Refs(100, 100 + many) + "]")
            .Put(100, many, _ => "<</Subtype/Link/A 3 0 R>>").Put(11, "<</Type/Page/Parent 2 0 R/Annots 8 0 R>>");
        List<PdfActionInfo> actions = Shared("[3 0 R 1]").Open().GetActions();
        Assert.True(actions.Count > many);
        Assert.True(actions.TrueForAll(a => ReferenceEquals(a.Value, actions[0].Value))); // one copy of the script
        // Not cut short, which could hide a script: refused.
        Pdf chain = new Pdf
        {
            Catalog = "/OpenAction 5000 0 R",
            Page = "/Annots[" + string.Concat(Enumerable.Repeat("<</A 5000 0 R>>", 100)) + "]",
        }.Put(5000, many, i => $"<</S/URI/URI(a)/Next {5001 + i} 0 R>>").Put(5000 + many, "<</S/Named/N/Print/Next 5000 0 R>>");
        foreach (Pdf pdf in new[] { Shared("[" + string.Concat(Enumerable.Repeat("3 0 R 1 ", many)) + "]"), chain })
        {
            Assert.Contains("more than 500000 actions", Assert.Throws<PdfSyntaxException>(() => pdf.Open().GetActions()).Message);
        }
        Assert.True(watch.Elapsed < TimeSpan.FromSeconds(10), $"took {watch.Elapsed}");
    }
}
