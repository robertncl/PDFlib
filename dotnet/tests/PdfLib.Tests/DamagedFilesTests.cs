using System.Buffers.Binary;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using static PdfLib.Tests.TestUtil;
using Pdf = PdfLib.Tests.SharedObjectsTests.Pdf;

namespace PdfLib.Tests;

/// <summary>
/// Damaged data is read as far as it goes, and as far in .NET as in Python and Java; and what a file only claims to
/// hold does not cost as if it did.
/// </summary>
public class DamagedFilesTests
{
    /// <summary>The digest of the images of every kind below, decoded; the Python and Java suites expect the same.</summary>
    private const string ConversionsSha256 = "733dd38a15f7831eb2174873796c1f375ccbc604954a0b4b29d78d4e0a74fa4a";

    private static byte[] Latin(string text) => Encoding.Latin1.GetBytes(text);

    private static string Hex(byte[] data) => Convert.ToHexString(data).ToLowerInvariant();

    private static byte[] Inflate(byte[] data) => Filters.Decode(data, new PdfName("FlateDecode"));

    /// <summary>zlib data of blocks that are not compressed, which is the same for every zlib.</summary>
    private static byte[] Stored(params byte[][] blocks)
    {
        var output = new List<byte> { 0x78, 1 };
        uint a = 1, b = 0;
        for (int i = 0; i < blocks.Length; i++)
        {
            int size = blocks[i].Length;
            output.AddRange(new[] { (byte)(i == blocks.Length - 1 ? 1 : 0), (byte)size, (byte)(size >> 8), (byte)~size, (byte)(~size >> 8) });
            output.AddRange(blocks[i]);
            foreach (byte value in blocks[i])
            {
                a = (a + value) % 65521;
                b = (b + a) % 65521;
            }
        }
        return output.Concat(new[] { (byte)(b >> 8), (byte)b, (byte)(a >> 8), (byte)a }).ToArray();
    }

    private static byte[] Changed(byte[] data, int at, int bits = 1)
    {
        var output = (byte[])data.Clone();
        output[at] ^= (byte)bits;
        return output;
    }

    [Fact]
    public void FlateDataIsReadUpToTheDamage()
    {
        byte[] first = Enumerable.Range(0, 10_000).Select(i => (byte)(i % 251)).ToArray();
        byte[] whole = first.Concat(Latin("more")).ToArray();
        byte[] data = Stored(first, Latin("more"));
        Assert.Equal(whole, Inflate(data));
        Assert.Equal(whole, Inflate(data.Concat(Latin("\r\n")).ToArray()));
        Assert.Equal(whole, Inflate(Changed(data, data.Length - 1))); // a wrong checksum
        Assert.Equal(whole, Inflate(data[..^3]));
        Assert.Equal(first.Concat(Latin("mo")), Inflate(data[..^6]));
        Assert.Equal(first, Inflate(Changed(data, data.Length - 10))); // a wrong length of the second block
        // The same with compressed text, in which a changed bit shows at once.
        data = Convert.FromHexString("78da55cf310e80300805d0dd5330ea06b4c5f61e3d820e1ae3fd471370f8ac2f1f3e3031cd83d6e7"
            + "7a4fe28de6bd0892382952752a48c3a9a641736b68dadc0cad446e4f0db1afa359d40eb41ed709a762fedfc87f68643fb8e83aa7");
        string text = string.Concat(Enumerable.Range(0, 12).Select(i => $"{i} 0 Td (line {i * i}) Tj\n"));
        Assert.Equal(text, Encoding.Latin1.GetString(Inflate(data)));
        Assert.Equal(text[..150], Encoding.Latin1.GetString(Inflate(Changed(data, 69, 0x40))));
    }

    [Fact]
    public void FlateDataThatIsDamagedFromTheStart()
    {
        foreach (byte[] data in new[] { Changed(Stored(Latin("abc")), 0), Changed(Stored(Latin("abc")), 4),
            new byte[] { 0x78, 0x9C, 0xFF, 0xFF }, Latin("no zlib data") })
        {
            Assert.Contains("corrupt FlateDecode data", Assert.Throws<PdfSyntaxException>(() => Inflate(data)).Message);
        }
        Assert.Empty(Inflate(Array.Empty<byte>()));
        Assert.Empty(Inflate(new byte[] { 0x78 }));
    }

    /// <summary>A PNG with its compressed data changed; its chunks have a checksum of 0, which is not read.</summary>
    private static Image Png(Func<byte[], byte[]> change)
    {
        byte[] source = File.ReadAllBytes(TestData("adam7-rgb.png"));
        var png = new List<byte>(source[..8]);
        for (int at = 8; at < source.Length;)
        {
            int size = BinaryPrimitives.ReadInt32BigEndian(source.AsSpan(at));
            byte[] kind = source[(at + 4)..(at + 8)];
            byte[] body = source[(at + 8)..(at + 8 + size)];
            body = kind.SequenceEqual("IDAT"u8.ToArray()) ? change(body) : body;
            var length = new byte[4];
            BinaryPrimitives.WriteInt32BigEndian(length, body.Length);
            png.AddRange(length.Concat(kind).Concat(body).Concat(new byte[4]));
            at += 12 + size;
        }
        return Image.FromBytes(png.ToArray());
    }

    [Fact]
    public void PngDataWithAWrongChecksum()
    {
        byte[] whole = Inflate(Png(data => data).XObject.Data);
        Assert.Equal(whole, Inflate(Png(data => Changed(data, data.Length - 1)).XObject.Data)); // all pixels are there
        Assert.Throws<ImageFormatException>(() => Png(data => data[..(data.Length / 2)]));
        Assert.Throws<ImageFormatException>(() => Png(data => Changed(data, 2, ~data[2])));
    }

    private static string Picture(string space, int width, int height, int bits, string decode = "", string? data = null)
    {
        int components = space switch { "/DeviceRGB" => 3, "/DeviceCMYK" => 4, _ => 1 };
        data ??= string.Concat(Enumerable.Range(0, (width * components * bits + 7) / 8 * height)
            .Select(i => (char)((i * i + 41 * i) % 251)));
        return $"<</Type/XObject/Subtype/Image/Width {width}/Height {height}/BitsPerComponent {bits}/ColorSpace{space}{decode}"
            + $"/Length {data.Length}>>stream\n{data}\nendstream";
    }

    private static IReadOnlyList<PageImage> Images(params string[] pictures) =>
        new Pdf
        {
            Page = "/Resources<</XObject<<"
                + string.Concat(Enumerable.Range(0, pictures.Length).Select(i => $"/Im{i} {5001 + i} 0 R")) + ">>>>",
        }.Put(5001, pictures.Length, i => pictures[i]).Open().GetImages(0);

    [Fact]
    public void ImagesOfEveryKindAsPng()
    {
        string colors = string.Concat(Enumerable.Range(0, 200).Select(i => $"{(37 * i + 11) % 256:X2}"));
        var pictures = new List<string>();
        foreach (int bits in new[] { 1, 2, 4, 8, 16 })
        {
            foreach (string space in new[] { "/DeviceGray", "/DeviceRGB", "/DeviceCMYK", $"[/Indexed/DeviceCMYK 40<{colors}>]" })
            {
                int n = space switch { "/DeviceRGB" => 3, "/DeviceCMYK" => 4, _ => 1 };
                foreach (string range in new[] { "", "1 0 ", "0.25 0.75 ", "1 -0.5 " })
                {
                    pictures.Add(Picture(space, 13, 3, bits,
                        range == "" ? "" : "/Decode[" + string.Concat(Enumerable.Repeat(range, n)) + "]"));
                }
            }
        }
        IReadOnlyList<PageImage> found = Images(pictures.ToArray());
        Assert.Equal(Enumerable.Range(0, 80).Select(i => i < 76 ? "png" : "raw"), found.Select(im => im.Format)); // no 16-bit indexes
        Assert.Equal(ConversionsSha256, Hex(SHA256.HashData(
            found.SelectMany(im => im.Format == "png" ? PageImageTests.PngParts(im.Data) : im.Data).ToArray())));
    }

    [Fact]
    public void AColorTableWithTooHighAnEnd()
    {
        PageImage image = Images(Picture($"[/Indexed/DeviceGray {long.MaxValue}<102030>]", 4, 1, 2, data: "\u001B"))[0];
        Assert.Equal("00000004" + "00000001" + "0203000000" + "101010202020303030000000" + "001b",
            Hex(PageImageTests.PngParts(image.Data)));
    }

    [Fact]
    public void ImagesThatClaimToBeHuge()
    {
        IReadOnlyList<PageImage> found = Images(
            Picture("/DeviceGray", 9, 100_000_000, 1, data: "abcd"), // rows of 2 bytes
            Picture("/DeviceRGB", 30_000, 3000, 1, data: "abcd"), // 32 MiB, but 258 MiB with 8 bits
            Picture("/DeviceGray", 100_000, 3000, 1, "/Decode[0 0.5]", "abcd"), // so is this
            Picture("/DeviceGray", int.MaxValue, int.MaxValue, 16, data: "abcd"));
        Assert.Equal(4, found.Count);
        Assert.All(found, image => Assert.Equal(("raw", "abcd"), (image.Format, Encoding.Latin1.GetString(image.Data))));
    }

    [Fact]
    public void SavingAFileWithADamagedHeader()
    {
        byte[] data = new Pdf().Bytes();
        Latin("\u00B1\u00FF7").CopyTo(data, 5);
        var editor = new Editor(new PdfReader(data));
        editor.Page(0).DrawLine(0, 0, 9, 9, 1, Paint.Rgb(0, 0, 0));
        Assert.Equal(Latin("%PDF-1.7\n%"), editor.ToBytes()[..10]);
        Assert.Equal(data, editor.ToBytes(incremental: true)[..data.Length]);
    }

    [Fact]
    public void DamagedJpeg2000Data()
    {
        // A changed byte makes the register of the arithmetic decoder overflow.
        byte[] data = File.ReadAllBytes(TestData("jpeg2000/bypass-lossy.jp2"));
        data[4735] = 255;
        Assert.Equal("a569d350d853114d7b570881bc01f8d3e609d5ffd9a68ae1751e5358586887b4",
            Hex(SHA256.HashData(Filters.Decode(data, new PdfName("JPXDecode")))));
    }

    /// <summary>The cases of testdata/damaged-files.txt, which says how they are written.</summary>
    [Fact]
    public void DamagedFiles()
    {
        string? name = null;
        var data = new StringBuilder();
        var pages = new List<string>();
        var objects = new List<string>();
        int count = 0;
        foreach (string line in File.ReadLines(TestData("damaged-files.txt")).Append("= end"))
        {
            string[] parts = line.Split(' ', 2);
            string rest = parts.Length > 1 ? parts[1] : "";
            if (parts[0] == "=")
            {
                if (name is not null)
                {
                    DamagedFile(name, data.ToString(), objects, pages);
                    count++;
                }
                name = rest;
                data.Clear();
                pages.Clear();
                objects.Clear();
            }
            else if (name is not null && parts[0] == "|")
            {
                data.Append(Regex.Replace(rest, @"\\u([0-9A-F]{4})",
                    found => ((char)int.Parse(found.Groups[1].Value, NumberStyles.HexNumber)).ToString())).Append('\n');
            }
            else if (name is not null && parts[0] == "?")
            {
                objects.Add(rest);
            }
            else if (name is not null && parts[0] == ">")
            {
                pages.Add(rest);
            }
        }
        Assert.True(count > 10);
    }

    private static void DamagedFile(string name, string data, List<string> objects, List<string> pages)
    {
        var reader = new PdfReader(Latin(data));
        Assert.Equal($"{name}: {string.Join("|", pages)}",
            $"{name}: {string.Join("|", Enumerable.Range(0, reader.Pages.Count).Select(reader.ExtractText))}");
        Assert.Equal(pages.Count, reader.Pages.Count);
        foreach (string text in objects)
        {
            int number = int.Parse(text[..text.IndexOf(' ')], CultureInfo.InvariantCulture);
            using var output = new MemoryStream();
            reader.Get(number).WriteTo(output);
            Assert.Equal($"{name}: {text}", $"{name}: {number} {Encoding.Latin1.GetString(output.ToArray())}");
        }
        Assert.True(reader.IsRepaired);
        var saved = new PdfReader(new Editor(reader).ToBytes());
        Assert.Equal(pages, Enumerable.Range(0, saved.Pages.Count).Select(saved.ExtractText));
        Assert.False(saved.IsRepaired && pages.Count > 0);
    }

    [Fact]
    public void AFileWithoutAHeader()
    {
        Assert.Equal("1.7", new PdfReader(Latin("1 0 obj<</Type/Catalog/Pages<<>>>>endobj")).Version);
        foreach (string data in new[] { "", "no PDF", "1 0 object", new string(' ', 1025) + "%PDF-1.7" })
        {
            Assert.Contains("not a PDF file", Assert.Throws<PdfSyntaxException>(() => new PdfReader(Latin(data))).Message);
        }
    }
}
