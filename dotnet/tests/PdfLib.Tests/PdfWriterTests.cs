using System.Text;
using System.Text.RegularExpressions;
using UglyToad.PdfPig;

namespace PdfLib.Tests;

public class PdfWriterTests
{
    private static (PdfWriter Writer, PdfReference Root, PdfReference Info) OnePageDocument()
    {
        var writer = new PdfWriter();
        var pages = writer.Reserve();
        var content = writer.Add(new PdfStream(Encoding.ASCII.GetBytes("0 0 m 100 100 l S")));
        var page = writer.Add(new PdfDictionary()
            .Set("Type", new PdfName("Page"))
            .Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 612, 792))
            .Set("Contents", content));
        writer.Set(pages, new PdfDictionary()
            .Set("Type", new PdfName("Pages"))
            .Set("Kids", PdfArray.Of(page))
            .Set("Count", 1));
        var root = writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages));
        var info = writer.Add(new PdfDictionary()
            .Set("Title", PdfString.Text("Test"))
            .Set("Producer", PdfString.Text("pdflib")));
        return (writer, root, info);
    }

    [Fact]
    public void FileStructure()
    {
        var (writer, root, info) = OnePageDocument();
        string data = Encoding.Latin1.GetString(writer.ToBytes(root, info));

        Assert.StartsWith("%PDF-1.7\n%", data);
        Assert.EndsWith("%%EOF\n", data);

        var match = Regex.Match(data, "startxref\n(\\d+)\n%%EOF\n$");
        Assert.True(match.Success);
        int startxref = int.Parse(match.Groups[1].Value);
        const string header = "xref\n0 6\n";
        Assert.StartsWith(header + "0000000000 65535 f\r\n", data[startxref..]);

        // Every in-use entry is 20 bytes and points at "<n> 0 obj".
        int table = startxref + header.Length;
        for (int number = 1; number <= 5; number++)
        {
            string entry = data.Substring(table + number * 20, 20);
            Assert.EndsWith(" 00000 n\r\n", entry);
            int offset = int.Parse(entry[..10]);
            Assert.StartsWith($"{number} 0 obj\n", data[offset..]);
        }

        Assert.Contains("trailer\n<< /Size 6 /Root 4 0 R /Info 5 0 R >>", data);
        Assert.Contains("<< /Length 17 >>\nstream\n0 0 m 100 100 l S\nendstream", data);
    }

    [Fact]
    public void VersionHeader()
    {
        var writer = new PdfWriter("2.0");
        var root = writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")));
        Assert.StartsWith("%PDF-2.0\n", Encoding.Latin1.GetString(writer.ToBytes(root)));
        Assert.Throws<ArgumentException>(() => new PdfWriter("3.0"));
    }

    [Fact]
    public void UnsetReservationIsAnError()
    {
        var writer = new PdfWriter();
        writer.Reserve();
        var root = writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")));
        var error = Assert.Throws<InvalidOperationException>(() => writer.ToBytes(root));
        Assert.Contains("never set", error.Message);
    }

    [Fact]
    public void ForeignReferenceIsAnError()
    {
        var writer = new PdfWriter();
        Assert.Throws<ArgumentException>(() => writer.ToBytes(new PdfReference(1)));
        Assert.Throws<ArgumentException>(() => writer.Set(new PdfReference(9), 1));
    }

    [Fact]
    public void WriteToStream()
    {
        var (writer, root, info) = OnePageDocument();
        using var output = new MemoryStream();
        writer.Write(output, root, info);
        Assert.Equal(writer.ToBytes(root, info), output.ToArray());
    }

    /// <summary>Cross-checks the output with PdfPig, a separately written PDF reader.</summary>
    [Fact]
    public void IndependentReaderAcceptsOutput()
    {
        var (writer, root, info) = OnePageDocument();
        using var document = PdfDocument.Open(writer.ToBytes(root, info));
        Assert.Equal(1, document.NumberOfPages);
        var page = document.GetPage(1);
        Assert.Equal(612, page.Width);
        Assert.Equal(792, page.Height);
        Assert.Equal("Test", document.Information.Title);
        Assert.Equal(3, page.Operations.Count); // m, l, S
    }
}
