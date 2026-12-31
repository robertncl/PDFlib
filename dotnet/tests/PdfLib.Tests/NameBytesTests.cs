using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.SharedObjectsTests;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>
/// Names whose bytes are not UTF-8 (7.3.5). They are kept as they are: content streams name resources by the same bytes.
/// </summary>
public class NameBytesTests
{
    /// <summary>What a name is in a file, and its value.</summary>
    private static readonly Dictionary<string, string> Names = new()
    {
        ["/Caf#E9"] = "Caf\udce9",
        ["/#CB#CE#CC#E5"] = "\udccb\udcce\udccc\udce5",
        ["/#C3#A9#E9"] = "é\udce9",
        ["/#E2#82A"] = "\udce2\udc82A", // cut short
        ["/#E2#82#AC"] = "€",
        ["/#C0#AF"] = "\udcc0\udcaf", // a long form
        ["/#ED#A0#80"] = "\udced\udca0\udc80", // half of a surrogate pair
        ["/#ED#9F#BF"] = "\ud7ff",
        ["/#E0#9F#BF"] = "\udce0\udc9f\udcbf",
        ["/#F0#90#82#80"] = "\ud800\udc80",
        ["/#F0#8F#BF#BF"] = "\udcf0\udc8f\udcbf\udcbf",
        ["/#F4#8F#BF#BF"] = "\udbff\udfff",
        ["/#F4#90#80#80"] = "\udcf4\udc90\udc80\udc80",
        ["/#F0#90#82"] = "\udcf0\udc90\udc82",
        ["/#FF#80"] = "\udcff\udc80",
    };

    private const string Image = "/Subtype/Image/Width 1/Height 1/BitsPerComponent 8/ColorSpace/DeviceGray";

    private static PdfReader File() => new Pdf
    {
        Catalog = "/AcroForm<</Fields[24 0 R]>>",
        Page = "/Contents 20 0 R/Annots[24 0 R]"
            + "/Resources<</XObject<</\u00cb\u00ce\u00cc\u00e5 21 0 R/\u00c3\u00a9 22 0 R/\u00e9 23 0 R>>>>",
    }
        .Put(20, Stream("", "q 9 0 0 9 0 0 cm /\u00cb\u00ce\u00cc\u00e5 Do Q /\u00c3\u00a9 Do /#E9 Do"))
        .Put(21, Stream(Image, "a")).Put(22, Stream(Image, "b")).Put(23, Stream(Image, "c"))
        .Put(24, "<</Type/Annot/Subtype/Widget/FT/Btn/T(c)/Rect[9 9 20 20]/AS/Off/P 10 0 R"
            + "/AP<</N<</\u00e9 25 0 R/Off 25 0 R>>>>>>")
        .Put(25, Stream("/Subtype/Form/BBox[0 0 1 1]"))
        .Open();

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    [Fact]
    public void BytesAreKept()
    {
        foreach (var (raw, value) in Names)
        {
            Assert.Equal(new PdfName(value), Parse(raw));
            Assert.Equal(raw, Encoding.Latin1.GetString(new PdfName(value).ToBytes()));
        }
    }

    [Fact]
    public void TwoNamesStayTwoKeys()
    {
        var d = (PdfDictionary)Parse("<</#E9 1/#C3#A9 2>>");
        Assert.Equal(2, d.Count);
        Assert.Equal("<< /#E9 1 /#C3#A9 2 >>", Encoding.Latin1.GetString(d.ToBytes()));
    }

    [Fact]
    public void ResourcesAfterAMergeAndAnEdit()
    {
        var editor = new Editor(File());
        editor.Info.Title = "t";
        byte[] merged = Assembler.Merge(new[] { File() });
        foreach (byte[] data in new[] { merged, editor.ToBytes() })
        {
            foreach (string name in new[] { "/#CB#CE#CC#E5 ", "/#C3#A9 ", "/#E9 " })
            {
                Assert.Contains(name, Encoding.Latin1.GetString(data));
            }
            var images = new PdfReader(data).GetImages(0);
            Assert.Equal(new[] { "\u00cb\u00ce\u00cc\u00e5", "é", "é" }, images.Select(i => i.Name)); // as Latin-1
            Assert.Equal(File().GetImages(0).Select(i => i.Data.ToArray()), images.Select(i => i.Data.ToArray()));
        }
        Assert.Equal("2e9eeb56cbd95c306b0dceb47cbc50d667cf738a459945b0a78054fcc2805b6c", Sha256(merged));
    }

    [Fact]
    public void TheStateOfACheckBox()
    {
        Assert.Equal(new[] { "é" }, File().GetFields()[0].Options);
        foreach (bool text in new[] { false, true })
        {
            var edited = new Editor(File());
            if (text)
            {
                edited.SetField("c", "é");
            }
            else
            {
                edited.SetField("c", true);
            }
            byte[] data = edited.ToBytes();
            Assert.Contains("/V /#E9", Encoding.Latin1.GetString(data));
            Assert.Contains("/AS /#E9", Encoding.Latin1.GetString(data));
            Assert.Equal("é", new PdfReader(data).GetFields()[0].Value);
        }
        var editor = new Editor(File());
        Assert.Contains("it has: é, Off", Assert.Throws<ArgumentException>(() => editor.SetField("c", "è")).Message);
        editor.SetField("c", "é");
        Assert.Equal("66401664fe9bd6452aaedd4c22411c4cbb2fcd77eb57946b3a84ea7565d7bec4", Sha256(editor.ToBytes()));
    }

    [Fact]
    public void TheFontOfAField()
    {
        PdfReader reader = new Pdf
        {
            Catalog = "/AcroForm<</Fields[24 0 R]/DR<</Font<</F\u00e9 25 0 R>>>>>>",
            Page = "/Annots[24 0 R]",
        }
            .Put(24, "<</Type/Annot/Subtype/Widget/FT/Tx/T(t)/Rect[9 9 99 30]/DA(/#46\u00e9 9 Tf 0 g)>>")
            .Put(25, "<</Type/Font/Subtype/Type1/BaseFont/Courier>>")
            .Open();
        var editor = new Editor(reader);
        editor.SetField("t", "x");
        string output = Encoding.Latin1.GetString(editor.ToBytes());
        Assert.Contains("/BaseFont /Courier", output);
        Assert.Contains("/F#E9 9 Tf", output);
        Assert.DoesNotContain("Helvetica", output);
    }
}
