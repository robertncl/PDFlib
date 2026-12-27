using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Small pages and their text: the cases of testdata/page-text.txt and program-text.txt, which the Python and
/// Java suites read too. And what redaction leaves of it: those of testdata/redacted-text.txt.</summary>
[Collection("TextExtractor")]
public class PageTextTests
{
    private static SharedObjectsTests.Pdf Empty() => new()
    {
        Page = "/Contents 5 0 R/Resources<</Font<<" + string.Concat(Enumerable.Range(0, 10).Select(i => $"/F{i} {20 + i} 0 R")) + ">>>>",
    };

    [Theory]
    [InlineData("page-text.txt")]
    [InlineData("program-text.txt")]
    [InlineData("redacted-text.txt")]
    public void PageText(string file)
    {
        string name = "";
        SharedObjectsTests.Pdf pdf = Empty();
        PdfReader? reader = null;
        double[]? area = null;
        int count = 0;
        foreach (string line in File.ReadLines(TestData(file)))
        {
            string[] parts = line.Split(' ', 2);
            string rest = parts.Length > 1 ? parts[1] : "";
            if (parts[0] == "=")
            {
                name = rest;
                pdf = Empty();
            }
            else if (parts[0] == "@")
            {
                area = rest.Split(' ').Select(number => double.Parse(number, CultureInfo.InvariantCulture)).ToArray();
            }
            else if (parts[0] == ">" && area is not null)
            {
                var editor = new Editor(pdf.Open());
                editor.Page(0).Redact(area[0], area[1], area[2], area[3], noFill: true);
                reader = new PdfReader(editor.ToBytes());
                string content = Encoding.Latin1.GetString(TextExtractor.PageContent(reader, reader.Pages[0]));
                Assert.Equal($"{name}: {rest}", $"{name}: {content.Replace('\n', ' ').Trim()}");
                count++;
            }
            else if (parts[0] == ">")
            {
                string text = Regex.Replace(rest.Replace("\\n", "\n"), @"\\u([0-9A-F]{4})",
                    found => ((char)int.Parse(found.Groups[1].Value, NumberStyles.HexNumber)).ToString());
                reader = pdf.Open();
                Assert.Equal($"{name}: {text}", $"{name}: {reader.ExtractText(0)}");
                count++;
            }
            else if (parts[0] == "!") // the work that the programs of the fonts count as
            {
                Assert.Equal($"{name}: {rest}", $"{name}: {TextExtractor.Extract(reader!, reader!.Pages[0]).ProgramWork}");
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
