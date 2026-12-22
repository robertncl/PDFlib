using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

[Collection("RandomBytes")]
public class PdfaTests
{
    private const string PdfaSha256 = "13e17fc26127cac785408d923ecb7b73bfad6a556b7cb1582d83082e0b64ea01";
    private const string IccSha256 = "bed0acb8cd91666ba651e6a0b1e3f5c8c5e85d4c06d74d65628effbfe57a57eb";

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    private static byte[] Sample(bool objectStreams = false)
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        var doc = new Document { ObjectStreams = objectStreams, PdfA = "2u", Tagged = true, Language = "en" };
        doc.Info.Title = "Hello & <world>";
        doc.Info.Author = "Ann Example";
        doc.Info.Subject = "Привет";
        Page page = doc.AddPage();
        using (page.Mark("H1"))
        {
            page.DrawText("Hello, world!", 72, 760, font, 24);
        }
        page.DrawTextBox("Привет 中文 ÄZ", 72, 720, 300, font, 12);
        page.DrawRect(72, 600, 100, 50, new Color(0, 0, 1), new Color(0.9, 0.9, 1));
        using (page.Mark("Figure", "A photo"))
        {
            page.DrawImage(Image.Open(TestData("rgb.jpg")), 300, 600, width: 100);
        }
        page.AddNote(72, 560, "Hello");
        page.AddLink(72, 500, 100, 20, "https://example.com");
        var table = new Table(1, 1) { Font = font, HeaderFont = font };
        table.AddHeaderRow("Hello", "Привет");
        table.AddRow("中文", "ÄZ");
        page.DrawTable(table, 72, 480, 300);
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(IccSha256, Sha256(Pdfa.SrgbProfile()));
        Assert.Equal(PdfaSha256, Sha256(Sample()));
    }

    [Fact]
    public void MetadataOutputIntentAndIdentifier()
    {
        byte[] data = Sample();
        var reader = new PdfReader(data);
        PdfDictionary catalog = reader.Catalog;
        var metadata = (PdfStream)reader.Resolve(catalog["Metadata"])!;
        Assert.Null(metadata.Dictionary["Filter"]);
        string xmp = Encoding.UTF8.GetString(metadata.Data);
        Assert.Contains("<pdfaid:part>2</pdfaid:part>", xmp);
        Assert.Contains("<pdfaid:conformance>U</pdfaid:conformance>", xmp);
        Assert.Contains("<rdf:li xml:lang=\"x-default\">Hello &amp; &lt;world&gt;</rdf:li>", xmp);
        System.Xml.Linq.XDocument.Parse(xmp[(xmp.IndexOf("?>") + 2)..xmp.LastIndexOf("<?xpacket")]);
        var intent = (PdfDictionary)((PdfArray)catalog["OutputIntents"]!)[0];
        Assert.Equal("GTS_PDFA1", ((PdfName)intent["S"]!).Value);
        Assert.Equal(Pdfa.SrgbProfile(), ((PdfStream)reader.Resolve(intent["DestOutputProfile"])!).Data);
        int end = Encoding.Latin1.GetString(data).LastIndexOf("trailer");
        byte[] digest = MD5.HashData(data.AsSpan(0, end).ToArray());
        var id = (PdfArray)reader.Trailer["ID"]!;
        Assert.Equal(digest, ((PdfString)id[0]).Value.ToArray());
        Assert.Equal(digest, ((PdfString)id[1]).Value.ToArray());
        Assert.NotNull(new PdfReader(Sample(objectStreams: true)).Trailer["ID"]);
        // PdfPig, an independent reader, finds the XMP and the text.
        using var pdf = PdfDocument.Open(data);
        Assert.True(pdf.TryGetXmpMetadata(out var xmpMetadata));
        Assert.Contains("pdfaid:part", Encoding.UTF8.GetString(xmpMetadata.GetXmlBytes().ToArray()));
        Assert.Contains("Hello", pdf.GetPage(1).Text);
    }

    [Fact]
    public void RefusesWhatPdfaDoesNotAllow()
    {
        var d = new Document { PdfA = "2B" };
        d.AddPage().DrawText("Hello", 72, 700);
        Assert.Contains("use a TrueTypeFont instead of Helvetica", Assert.Throws<InvalidOperationException>(() => d.ToBytes()).Message);
        var encrypted = new Document { PdfA = "2B" };
        encrypted.AddPage();
        encrypted.Encrypt("secret");
        Assert.Throws<InvalidOperationException>(() => encrypted.ToBytes());
        var fields = new Document { PdfA = "2B" };
        fields.AddPage().AddTextField("name", 72, 700, 100, 20);
        Assert.Throws<InvalidOperationException>(() => fields.ToBytes());
        var freeText = new Document { PdfA = "2B" };
        freeText.AddPage().AddFreeText(72, 700, 100, 20, "Hi");
        Assert.Throws<InvalidOperationException>(() => freeText.ToBytes());
        var big = new Document { PdfA = "2B" };
        big.AddPage(20000, 100);
        Assert.Throws<InvalidOperationException>(() => big.ToBytes());
        var v20 = new Document("2.0") { PdfA = "2B" };
        v20.AddPage();
        Assert.Throws<InvalidOperationException>(() => v20.ToBytes());
        byte[] cmyk = Convert.FromHexString("ffd8ffc0001408000100010401110002110003110004110000ffd9");
        var image = new Document { PdfA = "2B" };
        image.AddPage().DrawImage(Image.FromBytes(cmyk), 0, 0);
        Assert.Throws<InvalidOperationException>(() => image.ToBytes());
        Assert.Throws<ArgumentException>(() => new Document { PdfA = "1b" });
        Assert.Equal("3B", new Document { PdfA = "3b" }.PdfA);
        var plain = new Document();
        plain.AddPage().AddLink(0, 0, 10, 10, "https://example.com");
        Assert.DoesNotContain("/F 4", Encoding.Latin1.GetString(plain.ToBytes()));
    }

    [Fact]
    public void LevelA()
    {
        var doc = new Document { PdfA = "2a", Tagged = true };
        doc.AddPage().DrawText("Hello", 72, 700, TrueTypeFont.Open(TestData("font.ttf")));
        Assert.Contains("tagged document and its language", Assert.Throws<InvalidOperationException>(() => doc.ToBytes()).Message);
        doc.Language = "en";
        Assert.Equal("0dd6543b391cde6baf8a03b3ee4fb828e740e3f1318392ee6286b7a93355c348", Sha256(doc.ToBytes()));
    }
}
