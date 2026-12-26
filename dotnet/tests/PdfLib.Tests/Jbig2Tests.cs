using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class Jbig2Tests
{
    private const int Row = 7;

    /// <summary>All the images, the same in the Python and Java suites.</summary>
    private const string ImagesSha256 = "4e4196b17d46039e2413c80d4cc783ad95d0a76c162f961c17e11efe606d8000";

    private static readonly (string Name, string Source)[] Sources = { ("G", "generic-0"), ("T", "text-1"), ("M", "mmr") };

    private static string PathOf(string file) => TestData(Path.Combine("jbig2", file));

    private static string[] Names() => Directory.GetFiles(Path.GetDirectoryName(PathOf("mmr.jb2"))!, "*.jb2")
        .Select(path => Path.GetFileNameWithoutExtension(path)).OrderBy(name => name, StringComparer.Ordinal).ToArray();

    private static byte[] Data(string name) => File.ReadAllBytes(PathOf(name + ".jb2"));

    private static byte[] Globals(string name) =>
        File.Exists(PathOf(name + ".globals")) ? File.ReadAllBytes(PathOf(name + ".globals")) : Array.Empty<byte>();

    /// <summary>The image as PDFium decodes it.</summary>
    private static byte[] Raw(string name) => File.ReadAllBytes(PathOf(name + ".raw"));

    private static byte[] Decoded(byte[] data, byte[] shared, int maxSize) =>
        Jbig2.Decode(data, new Jbig2.Shared(shared, maxSize), maxSize);

    [Fact]
    public void LikePdfium()
    {
        var all = new List<byte>();
        foreach (string name in Names())
        {
            byte[] image = Decoded(Data(name), Globals(name), 1 << 20);
            Assert.True(Raw(name).AsSpan().SequenceEqual(image), name);
            Assert.Equal((53L, 37L), Jbig2.Size(Data(name)));
            all.AddRange(image);
        }
        Assert.Equal(25, Names().Length);
        Assert.Equal(ImagesSha256, Convert.ToHexString(SHA256.HashData(all.ToArray())).ToLowerInvariant());
    }

    private static void Damaged(byte[] data, byte[] shared)
    {
        try
        {
            Decoded(data, shared, 1 << 16);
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
            byte[] data = Data(name);
            byte[] shared = Globals(name);
            for (int i = 0; i < data.Length; i++)
            {
                data[i] ^= 0x5A;
                Damaged(data, shared);
                data[i] ^= 0x5A;
                Damaged(data[..i], shared);
            }
            for (int i = 0; i < shared.Length; i++)
            {
                shared[i] ^= 0x5A;
                Damaged(data, shared);
                shared[i] ^= 0x5A;
            }
        }
    }

    private static void Refused(string message, byte[] data, byte[] shared, int maxSize) =>
        Assert.Contains(message, Assert.Throws<PdfSyntaxException>(() => Decoded(data, shared, maxSize)).Message);

    /// <summary>The data with a width and a height at a place in it.</summary>
    private static byte[] Sized(byte[] data, int at, int size)
    {
        BinaryPrimitives.WriteInt32BigEndian(data.AsSpan(at), size);
        BinaryPrimitives.WriteInt32BigEndian(data.AsSpan(at + 4), size);
        return data;
    }

    [Fact]
    public void RefusedImages()
    {
        byte[] none = Array.Empty<byte>();
        Refused("larger than 100 bytes", Data("generic-0"), none, 100);
        Refused("the JBIG2 image is too large", Sized(Data("generic-0"), 11, 65535), none, 1 << 30);
        // regions of 16,000 x 16,000 in a few bytes
        Refused("data is cut off", Sized(Data("generic-0"), 41, 16000), none, 1 << 20);
        Refused("the JBIG2 image is too large", Sized(Data("halftone-mmr"), 59, 16000), Globals("halftone-mmr"), 1 << 20);
        Refused("has no page", none, none, 100);
        Refused("a symbol that does not exist", Data("text-0"), none, 1 << 20); // its globals are missing
    }

    /// <summary>A segment with the long form of the count of others it refers to, all of them number 1.</summary>
    private static byte[] Segment(int number, int kind, byte[] data, int refers)
    {
        int marks = (refers + 8) / 8;
        var output = new byte[14 + marks + refers + data.Length];
        BinaryPrimitives.WriteInt32BigEndian(output, number);
        output[4] = (byte)kind;
        BinaryPrimitives.WriteUInt32BigEndian(output.AsSpan(5), 7u << 29 | (uint)refers);
        output.AsSpan(9 + marks, refers + 1).Fill(1);
        BinaryPrimitives.WriteInt32BigEndian(output.AsSpan(10 + marks + refers), data.Length);
        data.CopyTo(output, 14 + marks + refers);
        return output;
    }

    [Fact]
    public void SmallDataCannotAskForMuchMemory()
    {
        // a Huffman table for all numbers, each with a line of its own, in 2 bits
        var table = new byte[5009];
        BinaryPrimitives.WriteInt32BigEndian(table.AsSpan(1), int.MinValue);
        BinaryPrimitives.WriteInt32BigEndian(table.AsSpan(5), int.MaxValue);
        byte[] none = Array.Empty<byte>();
        Refused("has a bad Huffman table", none, Segment(0, 53, table, 0), 1 << 20);
        Refused("has too many segments", new byte[11 << 17], none, 1 << 20);
        // 5 symbols, listed 1,048,580 times by a text region
        Refused("has too many symbols", Segment(9, 6, new byte[23], 209716), Globals("text-0"), 1 << 20);
    }

    // -- in PDF files

    [Fact]
    public void SharedSegmentsAreDecodedOnce()
    {
        var reader = new PdfReader(Sample());
        var entry = new PdfReference(9); // the JBIG2Globals of the image T
        Jbig2.Shared? found = reader.SharedSegments(entry);
        Assert.NotNull(found);
        Assert.Same(found, reader.SharedSegments(entry));
        ((PdfStream)reader.Resolve(entry)).Data = Array.Empty<byte>();
        Assert.NotSame(found, reader.SharedSegments(entry));
        Assert.Null(reader.SharedSegments(null));
    }

    private static byte[] Sample() => File.ReadAllBytes(PathOf("sample.pdf"));

    /// <summary>The samples of a PNG, read by putting it in a PDF.</summary>
    private static byte[] Samples(PageImage image)
    {
        Assert.Equal("png", image.Format);
        return new PdfReader(Sample()).DecodeStream(Image.FromBytes(image.Data).XObject);
    }

    [Fact]
    public void ImagesComeBackAsPng()
    {
        var images = new PdfReader(Sample()).GetImages(0).ToDictionary(image => image.Name);
        Assert.Equal(4, images.Count);
        foreach (var (name, source) in Sources)
        {
            Assert.Equal("JBIG2Decode", images[name].Filter);
            Assert.Equal(Raw(source), Samples(images[name]));
        }
        Assert.Equal("raw", images["W"].Format);
    }

    [Fact]
    public void RedactionBlanksPixels()
    {
        var editor = new Editor(new PdfReader(Sample()));
        for (int i = 0; i < 4; i++)
        {
            editor.Page(0).Redact(30.5, 30.5 + 100 * i, 19, 9); // pixels 10 to 20 across and 22 to 27 down
        }
        byte[] output = editor.ToBytes();
        Assert.DoesNotContain("JBIG2Decode", Encoding.Latin1.GetString(output));
        var images = new PdfReader(output).GetImages(0).ToDictionary(image => image.Name);
        Assert.Equal(3, images.Count); // W's pixels are not where the PDF says, so it is gone
        foreach (var (name, source) in Sources)
        {
            byte[] expected = Raw(source);
            for (int y = 22; y < 27; y++)
            {
                for (int x = 10; x < 20; x++)
                {
                    expected[y * Row + x / 8] &= (byte)~(0x80 >> x % 8);
                }
            }
            Assert.Equal(expected, Samples(images[name + "R1"]));
        }
    }
}
