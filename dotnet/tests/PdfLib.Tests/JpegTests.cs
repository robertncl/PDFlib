using System.Security.Cryptography;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class JpegTests
{
    private static readonly string[] Names =
    {
        "cmyk", "gray", "gray-progressive", "rgb", "ycc-420-progressive", "ycc-420-restarts", "ycc-422", "ycc-444", "ycck",
    };

    /// <summary>All the samples, the same in the Python and Java suites.</summary>
    private const string SamplesSha256 = "7bb0cf77c1f6cd81131e1b17abd46dd37f0a7b64ed0f2e4838f3333747e009ed";

    private static byte[] JpegFile(string name) => File.ReadAllBytes(TestData(Path.Combine("jpeg", name + ".jpg")));

    private static byte[] Samples(string name) => Filters.Decode(JpegFile(name), new PdfName("DCTDecode"));

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        byte[] all = Names.SelectMany(Samples).ToArray();
        Assert.Equal(SamplesSha256, Convert.ToHexString(SHA256.HashData(all)).ToLowerInvariant());
    }

    [Fact]
    public void LikeLibjpeg()
    {
        foreach (string name in Names)
        {
            byte[] decoded = Samples(name);
            byte[] reference = File.ReadAllBytes(TestData(Path.Combine("jpeg", name + ".raw")));
            Assert.Equal(reference.Length, decoded.Length);
            Assert.True(decoded.Zip(reference, (a, b) => Math.Abs(a - b)).Max() <= 3, name);
        }
    }

    [Fact]
    public void Damage()
    {
        foreach (string name in Names)
        {
            byte[] data = JpegFile(name);
            for (int i = 2; i < data.Length; i += 5)
            {
                byte[] damaged = (byte[])data.Clone();
                damaged[i] ^= 0x5A;
                try
                {
                    Jpeg.Decode(damaged, null, 1 << 20);
                }
                catch (Exception e) when (e is PdfSyntaxException or PdfUnsupportedException)
                {
                    // refused
                }
            }
        }
        byte[] gray = JpegFile("gray");
        Assert.Contains("larger than 100 bytes", Assert.Throws<PdfSyntaxException>(() => Jpeg.Decode(gray, null, 100)).Message);
        int frame = gray.AsSpan().IndexOf(new byte[] { 0xFF, 0xC0 });
        gray[frame + 5] = gray[frame + 7] = 0x3a;
        Assert.Contains("too little data for its size",
            Assert.Throws<PdfSyntaxException>(() => Jpeg.Decode(gray, null, 1 << 28)).Message);
    }

    // -- in PDF files

    private static byte[] PageWith(string name, bool wrongSize = false)
    {
        var doc = new Document();
        Image image = Image.FromBytes(JpegFile(name));
        if (wrongSize) // the same number of samples, but in rows of another length
        {
            image.XObject.Dictionary.Set("Width", 35).Set("Height", 45);
        }
        doc.AddPage(300, 300).DrawImage(image, 10, 10, 90, 70); // 2 points a pixel
        return doc.ToBytes();
    }

    private static byte[] Redacted(byte[] data)
    {
        var editor = new Editor(new PdfReader(data));
        editor.Page(0).Redact(30, 30, 20, 10); // pixels 10 to 20 across and 20 to 25 down
        return editor.ToBytes();
    }

    /// <summary>The samples of a PNG, read by putting it in a PDF.</summary>
    private static byte[] PngSamples(byte[] png) => new PdfReader(PageWith("gray")).DecodeStream(Image.FromBytes(png).XObject);

    [Fact]
    public void ImagesDecoded()
    {
        var reader = new PdfReader(PageWith("ycc-444"));
        Assert.Equal("jpg", reader.GetImages(0)[0].Format);
        PageImage image = reader.GetImages(0, decode: true)[0];
        Assert.Equal("png", image.Format);
        Assert.Equal(Samples("ycc-444"), PngSamples(image.Data));
        Assert.Equal("jpg", new PdfReader(PageWith("ycc-444", wrongSize: true)).GetImages(0, decode: true)[0].Format);
    }

    [Fact]
    public void Redaction()
    {
        PageImage image = new PdfReader(Redacted(PageWith("ycc-420-progressive"))).GetImages(0)[0];
        Assert.Equal("FlateDecode", image.Filter);
        byte[] expected = Samples("ycc-420-progressive");
        for (int y = 20; y < 25; y++)
        {
            Array.Clear(expected, (45 * y + 10) * 3, 30);
        }
        Assert.Equal(expected, PngSamples(image.Data));
        // One of another size than the PDF says is removed: its pixels are not where the PDF says.
        Assert.Empty(new PdfReader(Redacted(PageWith("ycc-444", wrongSize: true))).GetImages(0));
    }
}
