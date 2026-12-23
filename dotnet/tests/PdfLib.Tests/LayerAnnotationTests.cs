using System.Security.Cryptography;

namespace PdfLib.Tests;

/// <summary>Annotations, links and form fields in layers, and changing an existing file's layers.</summary>
[Collection("RandomBytes")] // tests that encrypt share SecurityHandler.RandomBytes, so they run one at a time
public class LayerAnnotationTests
{
    // The same in the Python and Java suites.
    private const string SampleSha256 = "249827f668a13506600198d76feccbeebb79682587f4534d9720d712deacdb71";

    // LayersTests.Sample() changed by Changes(); its bytes, saved whole.
    private const string ChangedSha256 = "d553c41d040ae0eacf0dc95617deee7b625442b10e39f309085e8edc51ea230e";

    private static Document Sample()
    {
        var doc = new Document();
        Layer notes = doc.AddLayer("Notes");
        Layer form = doc.AddLayer("Form", visible: false);
        Page page = doc.AddPage(300, 300);
        Page other = doc.AddPage(300, 300);
        page.AddNote(20, 260, "Outside");
        using (page.Layer(notes))
        {
            page.AddNote(60, 260, "Inside", author: "A");
            page.AddLink(20, 200, 100, 20, "https://example.com");
            page.AddPageLink(20, 170, 100, 20, other);
            page.AddHighlight(20, 140, 100, 20);
            using (page.Layer(form))
            {
                page.AddTextField("name", 20, 100, 120, 20, "Ada");
                page.AddCheckbox("agree", 150, 100);
                page.AddRadioGroup("size", new[] { ("S", 20.0, 60.0), ("L", 50.0, 60.0) }, "L");
                page.AddComboBox("color", 150, 60, 100, 20, new[] { "Red", "Green" }, "Green");
            }
            page.AddStamp(150, 20, 120, 30, "Approved");
        }
        page.AddLink(20, 20, 100, 20, "https://example.org");
        return doc;
    }

    private static void Changes(Editor editor)
    {
        editor.SetLayerVisible(1, true); // Draft
        editor.SetLayerVisible(4, true); // Français, which hides English
        editor.SetLayerLocked(2, false); // Grid
        editor.SetLayerLocked(0, true); // Notes
        editor.SetLayerVisible(0, false);
    }

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    private static string? Oc(PdfReader reader, PdfDictionary d) =>
        d.Get("OC") is PdfObject reference
            ? ((PdfString)((PdfDictionary)reader.Resolve(reference)!).Get("Name")!).ToText()
            : null;

    private static List<string> Found(PdfReader reader, int page) =>
        reader.GetAnnotations(page).Select(a => $"{a.Subtype} {a.Contents ?? "null"} {Oc(reader, a.Dictionary) ?? "null"}")
            .ToList();

    private static PdfDictionary Config(PdfReader reader) =>
        (PdfDictionary)reader.Resolve(((PdfDictionary)reader.Resolve(reader.Catalog.Get("OCProperties"))!).Get("D"))!;

    private static byte[] WithLayers(string baseState)
    {
        var writer = new PdfWriter("1.5");
        PdfReference pages = writer.Reserve();
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 100, 100)));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        PdfReference a = writer.Add(new PdfDictionary().Set("Type", new PdfName("OCG")).Set("Name", PdfString.Text("A")));
        PdfReference b = writer.Add(new PdfDictionary().Set("Type", new PdfName("OCG")).Set("Name", PdfString.Text("B")));
        PdfReference on = writer.Add(PdfArray.Of(a)); // an indirect array
        PdfReference config = writer.Add(new PdfDictionary().Set("BaseState", new PdfName(baseState)).Set("ON", on)
            .Set("Locked", PdfArray.Of(b)).Set("Order", PdfArray.Of(a, b)));
        PdfReference properties = writer.Add(new PdfDictionary().Set("OCGs", PdfArray.Of(a, b,
            new PdfDictionary().Set("Type", new PdfName("OCG")).Set("Name", PdfString.Text("Direct")))).Set("D", config));
        return writer.ToBytes(writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages)
            .Set("OCProperties", properties)));
    }

    [Fact]
    public void SampleIsIdenticalAcrossLanguages() => Assert.Equal(SampleSha256, Sha256(Sample().ToBytes()));

    [Fact]
    public void AnnotationsAndFieldsGoInTheOpenLayer()
    {
        var reader = new PdfReader(Sample().ToBytes());
        Assert.Equal(new[]
        {
            "Link null Notes", "Link null Notes", "Link null null", "Text Outside null", "Text Inside Notes",
            "Highlight null Notes", "Stamp Approved Notes", "Widget null Form", "Widget null Form", "Widget null Form",
            "Widget null Form", "Widget null Form",
        }, Found(reader, 0));
        Assert.Equal(new[] { "name", "agree", "size", "color" }, reader.GetFields().Select(f => f.Name));
    }

    [Fact]
    public void EditorAnnotationsGoInTheLayerOpenWhereTheyAreAdded()
    {
        var doc = new Document();
        doc.AddPage();
        foreach (bool incremental in new[] { false, true })
        {
            var editor = new Editor(new PdfReader(doc.ToBytes()));
            Layer over = editor.AddLayer("Over");
            Layer under = editor.AddLayer("Under", visible: false);
            EditPage page = editor.Page(0);
            using (page.Layer(over))
            {
                page.AddNote(10, 10, "over");
                using (page.Under.Layer(under))
                {
                    page.Under.AddLink(10, 50, 20, 20, "https://example.com");
                    page.Under.AddTextField("f", 10, 100, 50, 20);
                }
                page.Under.AddNote(10, 150, "under, no layer");
            }
            var reader = new PdfReader(editor.ToBytes(incremental));
            Assert.Equal(new[] { "Link null Under", "Text over Over", "Text under, no layer null", "Widget null Under" },
                Found(reader, 0));
        }
    }

    [Fact]
    public void EditorChangesExistingLayers()
    {
        byte[] data = LayersTests.Sample().ToBytes();
        foreach (bool incremental in new[] { false, true })
        {
            var editor = new Editor(new PdfReader(data));
            Changes(editor);
            byte[] output = editor.ToBytes(incremental);
            if (!incremental)
            {
                Assert.Equal(ChangedSha256, Sha256(output));
            }
            Assert.Equal(new[]
            {
                new LayerInfo("Notes", false, true), new LayerInfo("Draft", true, false, true),
                new LayerInfo("Grid", true, false, null, 0), new LayerInfo("English", false),
                new LayerInfo("Français", true), new LayerInfo("Screen only", true, false, false),
            }, new PdfReader(output).GetLayers());
        }
    }

    [Fact]
    public void ShowingALayerOfARadioGroupHidesTheOthers()
    {
        var editor = new Editor(new PdfReader(LayersTests.Sample().ToBytes()));
        editor.SetLayerVisible(4, true);
        editor.SetLayerVisible(3, true); // English again: Français hides
        var reader = new PdfReader(editor.ToBytes());
        Assert.Equal(new[] { true, false }, reader.GetLayers().Skip(3).Take(2).Select(l => l.Visible));
        var off = ((PdfArray)reader.Resolve(Config(reader).Get("OFF"))!)
            .Select(r => ((PdfString)((PdfDictionary)reader.Resolve(r)!).Get("Name")!).ToText());
        Assert.Equal(new[] { "Draft", "Français" }, off);
    }

    [Fact]
    public void BaseStateOff()
    {
        byte[] data = WithLayers("OFF");
        Assert.Equal(new[] { true, false, false }, new PdfReader(data).GetLayers().Select(l => l.Visible));
        var editor = new Editor(new PdfReader(data));
        editor.SetLayerVisible(0, false);
        editor.SetLayerVisible(1, true);
        editor.SetLayerLocked(1, false);
        var reader = new PdfReader(editor.ToBytes());
        Assert.Equal(new[] { new LayerInfo("A", false), new LayerInfo("B", true), new LayerInfo("Direct", false) },
            reader.GetLayers());
        Assert.False(Config(reader).ContainsKey("OFF"));
        Assert.False(Config(reader).ContainsKey("Locked"));
    }

    [Fact]
    public void ChangesAreIdempotentAndLayersCanAlsoBeAdded()
    {
        var editor = new Editor(new PdfReader(WithLayers("ON")));
        for (int i = 0; i < 2; i++)
        {
            editor.SetLayerVisible(0, false);
            editor.SetLayerLocked(0, true);
        }
        Layer added = editor.AddLayer("Added", visible: false);
        using (editor.Page(0).Layer(added))
        {
            editor.Page(0).AddNote(10, 10, "in Added");
        }
        var reader = new PdfReader(editor.ToBytes());
        Assert.Equal(new[]
        {
            new LayerInfo("A", false, true), new LayerInfo("B", true, true), new LayerInfo("Direct", true),
            new LayerInfo("Added", false),
        }, reader.GetLayers());
        var groups = (PdfArray)((PdfDictionary)reader.Resolve(reader.Catalog.Get("OCProperties"))!).Get("OCGs")!;
        Assert.Equal(PdfArray.Of(groups[0], groups[3]), Config(reader).Get("OFF"));
        Assert.Equal(PdfArray.Of(groups[1], groups[0]), Config(reader).Get("Locked"));
    }

    [Fact]
    public void Checks()
    {
        var editor = new Editor(new PdfReader(WithLayers("ON")));
        Assert.Contains("3 layers", Assert.Throws<ArgumentOutOfRangeException>(() => editor.SetLayerVisible(3, true)).Message);
        Assert.Throws<ArgumentOutOfRangeException>(() => editor.SetLayerLocked(-1, true));
        Assert.Contains("direct object", Assert.Throws<ArgumentException>(() => editor.SetLayerVisible(2, false)).Message);
        var doc = new Document();
        doc.AddPage();
        var empty = new Editor(new PdfReader(doc.ToBytes()));
        Assert.Contains("0 layers", Assert.Throws<ArgumentOutOfRangeException>(() => empty.SetLayerVisible(0, true)).Message);
    }

    [Fact]
    public void Permissions()
    {
        var doc = new Document();
        doc.AddLayer("A");
        doc.AddPage();
        doc.Encrypt("", "owner", Permission.Print);
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        editor.SetLayerVisible(0, false);
        Assert.Throws<PdfPermissionException>(() => editor.ToBytes());
    }
}
