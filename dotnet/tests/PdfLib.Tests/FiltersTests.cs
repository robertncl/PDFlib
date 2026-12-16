using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class FiltersTests
{
    private static byte[] Run(byte[] data, params string[] names)
    {
        PdfObject filters = names.Length == 1
            ? new PdfName(names[0])
            : new PdfArray(names.Select(n => (object?)new PdfName(n)));
        return Filters.Decode(data, filters);
    }

    private static PdfDictionary Parms(params (string Key, int Value)[] entries)
    {
        var d = new PdfDictionary();
        foreach (var (key, value) in entries)
        {
            d.Set(key, value);
        }
        return d;
    }

    private static byte[] Bytes(params int[] values) => values.Select(v => (byte)v).ToArray();

    [Fact]
    public void NoFilter()
    {
        Assert.Equal(B("raw"), Filters.Decode(B("raw"), null));
    }

    [Fact]
    public void FlateWithAPresetDictionaryIsAnError()
    {
        // The header's FDICT bit asks for a dictionary, which PDF does not define. .NET's zlib
        // reports it with a ZLibException, an IOException, not InvalidDataException.
        byte[] data = { 0x78, 0x3f, 0x33, 0x50, 0x30, 0x50, 0x00 };
        Assert.Throws<PdfSyntaxException>(() => Run(data, "FlateDecode"));
    }

    [Fact]
    public void Flate()
    {
        Assert.Equal(B("hello hello hello"), Run(Zlib(B("hello hello hello")), "FlateDecode"));
        Assert.Equal(B("abc"), Run(Zlib(B("abc")), "Fl"));
        Assert.Throws<PdfSyntaxException>(() => Run(B("not zlib data"), "FlateDecode"));
    }

    [Fact]
    public void TruncatedFlateGivesWhatDecoded()
    {
        byte[] original = B(string.Concat(Enumerable.Repeat("0123456789", 200)));
        byte[] packed = Zlib(original);
        byte[] result = Run(packed[..^20], "FlateDecode");
        Assert.InRange(result.Length, 1, original.Length - 1);
        Assert.Equal(original[..result.Length], result);
    }

    [Fact]
    public void AsciiHex()
    {
        Assert.Equal(B("Hello"), Run(B("48 65 6c6C 6f>"), "ASCIIHexDecode"));
        Assert.Equal(Bytes(0x70), Run(B("7>"), "AHx"));
        Assert.Equal(Array.Empty<byte>(), Run(Array.Empty<byte>(), "ASCIIHexDecode"));
        Assert.Throws<PdfSyntaxException>(() => Run(B("4X>"), "ASCIIHexDecode"));
    }

    [Fact]
    public void Ascii85()
    {
        Assert.Equal(B("Man is distinguished"), Run(B("9jqo^BlbD-BleB1DJ+*+F(f,q~>"), "ASCII85Decode"));
        Assert.Equal(B("\0\0\0\0abc"), Run(B("z@:E^~>"), "A85"));
        Assert.Equal(B("Man "), Run(B("<~9jqo^~>"), "ASCII85Decode"));
        Assert.Equal(B("Man "), Run(B("9jq o^\n~>"), "ASCII85Decode"));
        Assert.Equal(Array.Empty<byte>(), Run(B("~>"), "ASCII85Decode"));
        Assert.Throws<PdfSyntaxException>(() => Run(B("9jqo^v~>"), "ASCII85Decode"));
    }

    [Fact]
    public void RunLength()
    {
        Assert.Equal(B("abzzzz"), Run(Bytes(1, 'a', 'b', 253, 'z', 128, 'i', 'g'), "RunLengthDecode"));
    }

    [Fact]
    public void FilterChain()
    {
        string hex = Convert.ToHexString(Zlib(B("chained"))).ToLowerInvariant();
        Assert.Equal(B("chained"), Run(B(hex + ">"), "ASCIIHexDecode", "FlateDecode"));
    }

    [Theory]
    [InlineData("DCTDecode")]
    [InlineData("JPXDecode")]
    [InlineData("JBIG2Decode")]
    public void UnsupportedFilters(string name)
    {
        Assert.Throws<PdfUnsupportedException>(() => Run(Array.Empty<byte>(), name));
    }

    [Fact]
    public void CryptFilterPassesDataThrough()
    {
        // The reader decrypts before decoding, so Crypt has nothing left to do.
        Assert.Equal(B("already decrypted"), Run(B("already decrypted"), "Crypt"));
    }

    [Fact]
    public void PngPredictors()
    {
        // Two rows of three bytes, one row per PNG filter type (shared vectors).
        var p = Parms(("Predictor", 12), ("Columns", 3));
        byte[] expected = Bytes(1, 2, 3, 4, 5, 6);
        Assert.Equal(expected, Filters.ApplyPredictor(Bytes(0, 1, 2, 3, 0, 4, 5, 6), p));
        Assert.Equal(expected, Filters.ApplyPredictor(Bytes(1, 1, 1, 1, 1, 4, 1, 1), p));
        Assert.Equal(expected, Filters.ApplyPredictor(Bytes(2, 1, 2, 3, 2, 3, 3, 3), p));
        Assert.Equal(Bytes(2, 4, 5, 5, 7, 8), Filters.ApplyPredictor(Bytes(3, 2, 3, 3, 3, 4, 3, 2), p));
        Assert.Equal(expected, Filters.ApplyPredictor(Bytes(4, 1, 1, 1, 4, 3, 1, 1), p));
    }

    [Fact]
    public void PngPaethWithMultibytePixels()
    {
        Assert.Equal(Bytes(10, 20, 11, 21, 15, 25, 20, 30), Filters.ApplyPredictor(
            Bytes(4, 10, 20, 1, 1, 4, 5, 5, 5, 5), Parms(("Predictor", 15), ("Colors", 2), ("Columns", 2))));
    }

    [Fact]
    public void TiffPredictor()
    {
        Assert.Equal(Bytes(10, 20, 11, 21, 5, 5, 7, 7), Filters.ApplyPredictor(
            Bytes(10, 20, 1, 1, 5, 5, 2, 2), Parms(("Predictor", 2), ("Colors", 2), ("Columns", 2))));
    }

    [Fact]
    public void PredictorThroughFlate()
    {
        Assert.Equal(Bytes(1, 2, 3, 4, 5, 6), Filters.Decode(Zlib(Bytes(2, 1, 2, 3, 2, 3, 3, 3)),
            new PdfName("FlateDecode"), Parms(("Predictor", 12), ("Columns", 3))));
    }

    [Fact]
    public void BadPngFilterType()
    {
        Assert.Throws<PdfSyntaxException>(() =>
            Filters.ApplyPredictor(Bytes(7, 0, 0, 0), Parms(("Predictor", 12), ("Columns", 3))));
    }

    [Fact]
    public void FlateOutputIsCapped()
    {
        byte[] bomb = Zlib(new byte[1 << 20]); // about 1 KB that inflates to 1 MiB
        Assert.Equal(1 << 20, Filters.Decode(bomb, new PdfName("FlateDecode"), null, 1 << 20).Length);
        var e = Assert.Throws<PdfSyntaxException>(() => Filters.Decode(bomb, new PdfName("FlateDecode"), null, (1 << 20) - 1));
        Assert.Contains("exceeds", e.Message);
    }

    [Fact]
    public void EveryFilterInAChainIsCapped()
    {
        byte[] chained = Zlib(Zlib(new byte[4096]));
        var names = PdfArray.Of(new PdfName("FlateDecode"), new PdfName("FlateDecode"));
        Assert.Equal(new byte[4096], Filters.Decode(chained, names, null, 4096));
        Assert.Throws<PdfSyntaxException>(() => Filters.Decode(chained, names, null, 4095));
    }

    [Fact]
    public void RunLengthAndAscii85OutputIsCapped()
    {
        byte[] runs = Enumerable.Repeat(new byte[] { 0x81, 0 }, 100).SelectMany(x => x).ToArray(); // 12800 bytes
        Assert.Throws<PdfSyntaxException>(() => Filters.Decode(runs, new PdfName("RunLengthDecode"), null, 1000));
        byte[] zeros = B(new string('z', 300) + "~>"); // 1200 bytes
        Assert.Throws<PdfSyntaxException>(() => Filters.Decode(zeros, new PdfName("ASCII85Decode"), null, 1000));
    }

    [Fact]
    public void PngPredictorWithHugeColumnsGivesNothing()
    {
        var parms = Parms(("Predictor", 12), ("Colors", 32), ("BitsPerComponent", 16), ("Columns", 1 << 24));
        Assert.Empty(Filters.ApplyPredictor(Bytes(0, 0), parms));
    }
}
