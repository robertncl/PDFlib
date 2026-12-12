using System.IO.Compression;
using System.Runtime.CompilerServices;
using System.Text;

namespace PdfLib.Tests;

internal static class TestUtil
{
    public static byte[] B(string latin1) => Encoding.Latin1.GetBytes(latin1);

    public static PdfString Str(string latin1) => new(B(latin1));

    public static PdfObject Parse(string latin1) => new Parser(B(latin1)).ParseObject();

    public static byte[] Zlib(byte[] data)
    {
        using var output = new MemoryStream();
        using (var zlib = new ZLibStream(output, CompressionLevel.Optimal, leaveOpen: true))
        {
            zlib.Write(data);
        }
        return output.ToArray();
    }

    public static string TestData(string name, [CallerFilePath] string source = "") =>
        Path.Combine(Path.GetDirectoryName(source)!, "..", "..", "..", "testdata", name);
}
