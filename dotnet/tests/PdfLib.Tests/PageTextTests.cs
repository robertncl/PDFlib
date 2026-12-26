using System.Globalization;
using System.Text.RegularExpressions;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Small pages and their text: the cases of testdata/page-text.txt, which the Python and Java suites read too.</summary>
[Collection("TextExtractor")]
public class PageTextTests
{
    private static SharedObjectsTests.Pdf Empty() => new()
    {
        Page = "/Contents 5 0 R/Resources<</Font<<" + string.Concat(Enumerable.Range(0, 10).Select(i => $"/F{i} {20 + i} 0 R")) + ">>>>",
    };

    [Fact]
    public void PageText()
    {
        string name = "";
        SharedObjectsTests.Pdf pdf = Empty();
        int count = 0;
        foreach (string line in File.ReadLines(TestData("page-text.txt")))
        {
            string[] parts = line.Split(' ', 2);
            string rest = parts.Length > 1 ? parts[1] : "";
            if (parts[0] == "=")
            {
                name = rest;
                pdf = Empty();
            }
            else if (parts[0] == ">")
            {
                string text = Regex.Replace(rest.Replace("\\n", "\n"), @"\\u([0-9A-F]{4})",
                    found => ((char)int.Parse(found.Groups[1].Value, NumberStyles.HexNumber)).ToString());
                Assert.Equal($"{name}: {text}", $"{name}: {pdf.Open().ExtractText(0)}");
                count++;
            }
            else if (int.TryParse(parts[0], out int number))
            {
                int start = rest.IndexOf("stream ", StringComparison.Ordinal);
                string data = start >= 0 ? rest[(start + 7)..] : "";
                string entries = start > 0 ? rest[2..(start - 3)] : "";
                pdf.Put(number, start < 0 ? rest : $"<<{entries}/Length {data.Length}>>stream\n{data}\nendstream");
            }
        }
        Assert.True(count > 0);
    }
}
