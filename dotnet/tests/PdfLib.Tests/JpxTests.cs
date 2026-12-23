using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class JpxTests
{
    /// <summary>OpenJPEG has floating-point numbers of 32 bits.</summary>
    private static readonly string[] Lossy = { "bypass-lossy", "lossy", "lossy-gray", "tiles" };

    /// <summary>All the samples, the same in the Python and Java suites.</summary>
    private const string SamplesSha256 = "7e0ec721ba5d71e17981a8e22538b518f736fdc0fba3bb2c6f4d33d51320865a";

    private static string PathOf(string file) => TestData(Path.Combine("jpeg2000", file));

    private static string[] Names() => Directory.GetFiles(Path.GetDirectoryName(PathOf("rgb.jp2"))!, "*.jp2")
        .Select(path => Path.GetFileNameWithoutExtension(path)).OrderBy(name => name, StringComparer.Ordinal).ToArray();

    private static byte[] Jp2(string name) => File.ReadAllBytes(PathOf(name + ".jp2"));

    /// <summary>The samples as OpenJPEG decodes them.</summary>
    private static byte[] Raw(string name) => File.ReadAllBytes(PathOf(name + ".raw"));

    [Fact]
    public void LikeOpenjpeg()
    {
        var all = new List<byte>();
        foreach (string name in Names())
        {
            byte[] samples = Filters.Decode(Jp2(name), new PdfName("JPXDecode"));
            byte[] reference = Raw(name);
            Assert.Equal(reference.Length, samples.Length);
            Assert.True(samples.Zip(reference, (a, b) => Math.Abs(a - b)).Max() <= (Lossy.Contains(name) ? 1 : 0), name);
            all.AddRange(samples);
        }
        Assert.Equal(35, Names().Length);
        Assert.Equal(SamplesSha256, Convert.ToHexString(SHA256.HashData(all.ToArray())).ToLowerInvariant());
    }

    [Fact]
    public void Size()
    {
        Assert.Equal(new Jpx.Info(61, 47, 3, 8, true), Jpx.Size(Jp2("rgba")));
        Assert.Equal(new Jpx.Info(61, 47, 3, 8, true), Jpx.Size(Jp2("palette")));
        Assert.Equal(new Jpx.Info(61, 47, 1, 16, true), Jpx.Size(Jp2("deep")));
        byte[] data = Jp2("rgb-unmixed");
        data[42] = 3; // 4 bits, so scaled
        Assert.Equal(new Jpx.Info(61, 47, 3, 8, false), Jpx.Size(data));
    }

    private static void Damaged(byte[] data)
    {
        try
        {
            Jpx.Decode(data, 1 << 20);
        }
        catch (Exception e) when (e is PdfSyntaxException or PdfUnsupportedException)
        {
            // refused
        }
    }

    [Fact]
    public void Damage()
    {
        foreach (string name in Names())
        {
            byte[] data = Jp2(name);
            for (int i = 0; i < data.Length; i += i < 260 ? 3 : 101)
            {
                data[i] ^= 0x5A;
                Damaged(data);
                data[i] ^= 0x5A;
                Damaged(data[..i]);
            }
        }
    }

    private static void Refused(string message, byte[] data, int maxSize) =>
        Assert.Contains(message, Assert.ThrowsAny<PdfException>(() => Jpx.Decode(data, maxSize)).Message);

    [Fact]
    public void RefusedImages()
    {
        Refused("larger than 100 bytes", Jp2("rgb-unmixed"), 100);
        byte[] large = Jp2("rgb-unmixed");
        foreach (int at in new[] { 8, 12, 24, 28 })
        {
            BinaryPrimitives.WriteInt32BigEndian(large.AsSpan(at), 15000);
        }
        Refused("too little data for its size", large, 1 << 30);
        byte[] deep = Jp2("rgb-unmixed");
        deep[42] = 0x17;
        Refused("more than 16 bits", deep, 1 << 20);
        Refused("not a JPEG 2000 image", Array.Empty<byte>(), 1 << 20);
    }

    // -- in PDF files

    private static PdfReader Sample() => new(File.ReadAllBytes(PathOf("sample.pdf")));

    /// <summary>The samples of a PNG, read by putting it in a PDF.</summary>
    private static byte[] Samples(PageImage image)
    {
        Assert.Equal("png", image.Format);
        return Sample().DecodeStream(Image.FromBytes(image.Data).XObject);
    }

    [Fact]
    public void ImagesDecoded()
    {
        Assert.All(Sample().GetImages(0), image => Assert.Equal("jp2", image.Format));
        var images = Sample().GetImages(0, decode: true).ToDictionary(image => image.Name);
        Assert.Equal(4, images.Count);
        Assert.Equal(Raw("rgb"), Samples(images["C"]));
        Assert.Equal(Raw("layers-cut"), Samples(images["G"]));
        Assert.Equal(Raw("deep"), Samples(images["D"]));
        Assert.Equal("jp2", images["W"].Format);
    }

    [Fact]
    public void RedactionBlanksPixels()
    {
        var editor = new Editor(Sample());
        for (int i = 0; i < 4; i++)
        {
            editor.Page(0).Redact(30.5, 30.5 + 100 * i, 19, 9); // pixels 10 to 20 across and 32 to 37 down
        }
        byte[] output = editor.ToBytes();
        Assert.DoesNotContain("JPXDecode", Encoding.Latin1.GetString(output));
        var images = new PdfReader(output).GetImages(0).ToDictionary(image => image.Name);
        Assert.Equal(2, images.Count); // of 16 bits, or with its pixels not where the PDF says: gone
        foreach (var (name, source, n) in new[] { ("CR1", "rgb", 3), ("GR1", "layers-cut", 1) })
        {
            byte[] expected = Raw(source);
            for (int y = 32; y < 37; y++)
            {
                Array.Clear(expected, (61 * y + 10) * n, 10 * n);
            }
            Assert.Equal(expected, Samples(images[name]));
        }
    }
}
