using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Object streams that hold far more than their file, and damaged objects that many others name.</summary>
public class ReaderLimitsTests
{
    private static string Times(string text, int count) => string.Concat(Enumerable.Repeat(text, count));

    private static string Join(int count, Func<int, string> part) => string.Concat(Enumerable.Range(0, count).Select(part));

    /// <summary>What RunLengthDecode makes a text of.</summary>
    private static string Literal(string text) =>
        string.Concat(text.Chunk(128).Select(part => (char)(part.Length - 1) + new string(part)));

    /// <summary>What RunLengthDecode makes <paramref name="times"/> times 128 of a character of.</summary>
    private static string Run(char c, int times) => Times("\u0081" + c, times);

    private static string ObjectStream(int count, int first, string data) =>
        $"<</Type/ObjStm/N {count}/First {first}/Filter/RunLengthDecode/Length {data.Length}>>stream\n{data}\nendstream";

    public static TheoryData<string, int> TooMuch => new()
    {
        { Literal("[") + Run('/', 1600) + Literal("]"), 4 }, // an array of 204,800 names, 217,601 with one for each 16 bytes
        { Literal(new string('(', 128)) + Run('(', 799) + Run(')', 800), 4 }, // parentheses in a string
        { Literal("(") + Run('a', 24_576) + Literal(")"), 6 }, // a string of 3 MB
    };

    [Theory]
    [MemberData(nameof(TooMuch), DisableDiscoveryEnumeration = true)]
    public void WhatObjectStreamsHoldIsLimited(string data, int readable)
    {
        // As much as 1,048,576 objects, and 4 for each byte of the file.
        string header = Join(8, i => $"{100 + i} 0 ");
        var pdf = new SharedObjectsTests.Pdf().Put(4, ObjectStream(8, header.Length, Literal(header) + data));
        for (int i = 0; i < 8; i++)
        {
            pdf.In(100 + i, 4, i);
        }
        PdfReader reader = pdf.Open();
        PdfObject first = reader.Get(100);
        for (int i = 0; i < readable; i++)
        {
            Assert.Equal(first, reader.Get(100 + i));
        }
        for (int i = readable; i < 8; i++)
        {
            Assert.Equal("the object streams hold too much for the size of the file",
                Assert.Throws<PdfSyntaxException>(() => reader.Get(100 + i)).Message);
        }
        Assert.Equal(first, reader.Get(100 + readable - 1)); // what was read stays
    }

    [Fact]
    public void ObjectStreamsThatDoNotFitInMemoryTogether()
    {
        // Each is 33 MB, and 64 MB are kept. So all of the first is read when it is needed again, and it is not
        // decoded 500 times.
        var pdf = new SharedObjectsTests.Pdf();
        for (int k = 0; k < 2; k++)
        {
            string header = Join(500, i => $"{1000 + 2 * i + k} {2 * i} ");
            string values = string.Join(" ", Enumerable.Range(0, 500).Select(i => (i + k) % 10));
            pdf.Put(4 + k, ObjectStream(500, header.Length, Literal(header + values) + Run(' ', 270_000)));
        }
        for (int i = 0; i < 1000; i++)
        {
            pdf.In(1000 + i, 4 + i % 2, i / 2);
        }
        PdfReader reader = pdf.Open();
        for (int i = 0; i < 1000; i++)
        {
            Assert.Equal(new PdfInteger((i / 2 + i % 2) % 10), reader.Get(1000 + i));
        }
    }

    [Fact]
    public void ADamagedObjectIsReadOnce()
    {
        PdfReader reader = new SharedObjectsTests.Pdf().Put(5000, "[" + Times("1 ", 100_000) + "(")
            .Put(6000, 2000, i => "<</Length 5000 0 R>>stream\nabc\nendstream").Open();
        for (int i = 0; i < 2000; i++)
        {
            Assert.Equal(B("abc"), ((PdfStream)reader.Get(6000 + i)).Data);
        }
        var error = Assert.Throws<PdfSyntaxException>(() => reader.Get(5000));
        Assert.Matches(@"^unterminated string \(at byte \d+\)$", error.Message);
        for (int i = 0; i < 1000; i++)
        {
            var again = Assert.Throws<PdfSyntaxException>(() => reader.Get(5000));
            Assert.Equal((error.Message, error.Offset), (again.Message, again.Offset));
        }
        Assert.True(reader.IsRepaired); // in case its offset was wrong
    }

    [Fact]
    public void ADamagedObjectStreamIsDecodedOnce()
    {
        string header = Join(999, i => $"{1000 + i} 0 ");
        var pdf = new SharedObjectsTests.Pdf().Put(4, ObjectStream(1000, header.Length, Literal(header) + Run('a', 200_000)));
        for (int i = 0; i < 1000; i++)
        {
            pdf.In(1000 + i, 4, i);
        }
        PdfReader reader = pdf.Open();
        for (int i = 0; i < 1000; i++)
        {
            Assert.StartsWith("expected an integer, found 'aaaaaaaaaaaaaaaaaaaa'",
                Assert.Throws<PdfSyntaxException>(() => reader.Get(1000 + i)).Message);
        }
    }

    [Theory] // The length of the object stream is in it. So the length cannot be read while the stream is, but it can be later.
    [InlineData(4, 100)]
    [InlineData(100, 4)]
    public void AnObjectThatCouldNotBeReadYet(int one, int other)
    {
        PdfReader reader = new SharedObjectsTests.Pdf()
            .Put(4, "<</Type/ObjStm/N 1/First 5/Length 100 0 R>>stream\n100 0 8\nendstream").In(100, 4, 0).Open();
        reader.Get(one);
        reader.Get(other);
        Assert.Equal(new PdfInteger(8), reader.Get(100));
        Assert.Equal(B("100 0 8"), ((PdfStream)reader.Get(4)).Data);
    }

    [Fact]
    public void AnObjectStreamWithAFilterThatDoesNotExist()
    {
        PdfReader reader = new SharedObjectsTests.Pdf()
            .Put(4, "<</Type/ObjStm/N 2/First 8/Filter/Nope/Length 11>>stream\n7 0 8 2 1 2\nendstream").In(7, 4, 0).In(8, 4, 1).Open();
        foreach (int number in new[] { 7, 7, 8 })
        {
            Assert.Contains("Nope", Assert.Throws<PdfUnsupportedException>(() => reader.Get(number)).Message);
        }
    }
}
