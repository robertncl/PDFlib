using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

[Collection("RandomBytes")] // tests that encrypt share SecurityHandler.RandomBytes, so they run one at a time
public class SecurityTests
{
    /// <summary>Same as the Python and Java suites' encrypted sample.</summary>
    private const string EncryptedSampleSha256 = "62aea2cd93801c193412c0b5253dba417ab95628501e46d3ada04bd5a4001ac4";

    private const Permission NoCopy = Permission.All & ~Permission.Copy;

    private static string Content(PdfReader reader) =>
        Encoding.Latin1.GetString(reader.DecodeStream((PdfStream)reader.Resolve(reader.Pages[0]["Contents"])));

    [Fact]
    public void Rc4Vector()
    {
        Assert.Equal("bbf316e8d940af0ad3", Convert.ToHexString(SecurityHandler.Rc4(B("Key"), B("Plaintext"))).ToLowerInvariant());
    }

    /// <summary>PDFBox wrote the first five with copying not allowed; pypdf wrote the last two allowing everything.</summary>
    [Theory]
    [InlineData("rc4-40.pdf", "user", false)]
    [InlineData("rc4-128.pdf", "user", false)]
    [InlineData("aes-128.pdf", "user", false)]
    [InlineData("aes-256.pdf", "user", false)]
    [InlineData("aes-256-no-user-password.pdf", "", false)]
    [InlineData("rc4-40-r2.pdf", "user", true)]
    [InlineData("aes-256-r5.pdf", "user", true)]
    public void FixturesOpenWithEitherPassword(string name, string user, bool pypdf)
    {
        byte[] data = File.ReadAllBytes(TestData(name));
        string expected = pypdf ? "BT /F1 12 Tf (Hi) Tj ET" : "(Secret text) Tj";
        foreach (string password in new[] { user, "owner" })
        {
            var reader = new PdfReader(data, password);
            Assert.True(reader.IsEncrypted);
            Assert.False(reader.IsRepaired);
            Assert.Equal(new PdfString(B("Secret title")), reader.Info!["Title"]);
            Assert.Contains(expected, Content(reader));
            Assert.Equal(password == "owner" || pypdf ? Permission.All : NoCopy, reader.Permissions);
            foreach (int number in reader.ObjectNumbers) // object streams and the xref stream included
            {
                reader.Get(number);
            }
        }
        Assert.Throws<PdfPasswordException>(() => new PdfReader(data, "wrong"));
        if (user.Length > 0)
        {
            Assert.Throws<PdfPasswordException>(() => new PdfReader(data));
        }
    }

    [Fact]
    public void CopyingPagesOfAnEncryptedDocument()
    {
        var output = new Assembler();
        output.AddPages(PdfReader.Open(TestData("aes-128.pdf"), "user"));
        var reader = new PdfReader(output.ToBytes());
        Assert.False(reader.IsEncrypted);
        Assert.Contains("(Secret text) Tj", Content(reader));
    }

    private static Document SecretDocument(string user = "", string? owner = null, Permission permissions = Permission.All)
    {
        var doc = new Document();
        doc.AddPage(300, 200).DrawText("Top secret", 20, 150);
        doc.Encrypt(user, owner, permissions);
        return doc;
    }

    [Fact]
    public void EncryptedDocumentRoundTrip()
    {
        byte[] data = SecretDocument("user", "owner", Permission.Print | Permission.Copy).ToBytes();
        string raw = Encoding.Latin1.GetString(data);
        Assert.DoesNotContain("Top secret", raw);
        Assert.Contains("/Filter /Standard", raw);
        Assert.Contains("/R 6", raw);
        var user = new PdfReader(data, "user");
        Assert.Contains("(Top secret) Tj", Content(user));
        Assert.Equal(Permission.Print | Permission.Copy, user.Permissions);
        Assert.Equal(Permission.All, new PdfReader(data, "owner").Permissions);
        Assert.Throws<PdfPasswordException>(() => new PdfReader(data));
        var adbe = (PdfDictionary)((PdfDictionary)user.Catalog["Extensions"]!)["ADBE"]!;
        Assert.Equal(new PdfInteger(8), adbe["ExtensionLevel"]);
    }

    [Fact]
    public void NoUserPasswordAndRandomOwnerPassword()
    {
        byte[] data = SecretDocument().ToBytes();
        Assert.Contains("(Top secret) Tj", Content(new PdfReader(data)));
        Assert.Throws<PdfPasswordException>(() => new PdfReader(data, "owner"));
    }

    [Fact]
    public void UnicodePassword()
    {
        byte[] data = SecretDocument("pässwörd ✓").ToBytes();
        Assert.Contains("(Top secret) Tj", Content(new PdfReader(data, "pässwörd ✓")));
        Assert.Throws<PdfPasswordException>(() => new PdfReader(data, "passwort"));
    }

    /// <summary>PdfPig, an independent implementation, opens our files.</summary>
    [Fact]
    public void PdfPigOpensOurFiles()
    {
        byte[] data = SecretDocument("user", "owner", Permission.Print).ToBytes();
        foreach (string password in new[] { "user", "owner" })
        {
            using var pdf = PdfDocument.Open(data, new ParsingOptions { Password = password });
            Assert.Equal("Top secret", string.Join(" ", pdf.GetPage(1).GetWords().Select(w => w.Text)));
        }
        Assert.ThrowsAny<Exception>(() => PdfDocument.Open(data, new ParsingOptions { Password = "wrong" }).GetPage(1));
    }

    [Fact]
    public void SignatureContentsAndIdentityCryptFilterStayPlain()
    {
        var writer = new PdfWriter();
        PdfReference pages = writer.Reserve();
        PdfReference signature = writer.Add(new PdfDictionary().Set("Type", new PdfName("Sig"))
            .Set("ByteRange", PdfArray.Of(0, 1, 2, 3))
            .Set("Contents", new PdfString(B("SIGNATURE-BYTES")))
            .Set("Name", new PdfString(B("SIGNER-NAME"))));
        PdfReference plain = writer.Add(new PdfStream(B("PLAIN-STREAM"), new PdfDictionary()
            .Set("Filter", PdfArray.Of(new PdfName("Crypt")))
            .Set("DecodeParms", PdfArray.Of(new PdfDictionary().Set("Name", new PdfName("Identity"))))));
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 10, 10)).Set("Sig", signature).Set("Plain", plain));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        PdfReference root = writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages));
        writer.Encrypt();
        byte[] data = writer.ToBytes(root);
        string raw = Encoding.Latin1.GetString(data);
        Assert.Contains("SIGNATURE-BYTES", raw);
        Assert.Contains("PLAIN-STREAM", raw);
        Assert.DoesNotContain("SIGNER-NAME", raw);
        var reader = new PdfReader(data);
        var sig = (PdfDictionary)reader.Get(signature);
        Assert.Equal(new PdfString(B("SIGNATURE-BYTES")), sig["Contents"]);
        Assert.Equal(new PdfString(B("SIGNER-NAME")), sig["Name"]);
        Assert.Equal(B("PLAIN-STREAM"), reader.DecodeStream((PdfStream)reader.Get(plain)));
    }

    [Fact]
    public void WriterChecks()
    {
        Assert.Throws<InvalidOperationException>(() => new PdfWriter("1.6").Encrypt("user"));
        var writer = new PdfWriter("2.0");
        PdfReference pages = writer.Reserve();
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", new PdfArray()).Set("Count", 0));
        PdfReference root = writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages));
        writer.Encrypt();
        Assert.False(new PdfReader(writer.ToBytes(root)).Catalog.ContainsKey("Extensions"));
    }

    private static byte[] Replace(byte[] data, string from, string to) =>
        Encoding.Latin1.GetBytes(Encoding.Latin1.GetString(data).Replace(from, to, StringComparison.Ordinal));

    [Fact]
    public void UnsupportedHandlers()
    {
        byte[] data = SecretDocument().ToBytes();
        Assert.Throws<PdfUnsupportedException>(() => new PdfReader(Replace(data, "/Filter /Standard", "/Filter /Adobe.PK")));
        Assert.Throws<PdfUnsupportedException>(() => new PdfReader(Replace(data, "/R 6", "/R 7")));
    }

    /// <summary>Repeatable "random" bytes: SHA-256 of a counter. The Python and Java suites use the same.</summary>
    internal static Func<int, byte[]> DeterministicRandom()
    {
        int counter = 0;
        return n =>
        {
            var output = new List<byte>();
            while (output.Count < n)
            {
                byte[] block = Encoding.ASCII.GetBytes("pdflib test random ")
                    .Concat(new[] { (byte)(counter >> 24), (byte)(counter >> 16), (byte)(counter >> 8), (byte)counter }).ToArray();
                output.AddRange(SHA256.HashData(block));
                counter++;
            }
            return output.Take(n).ToArray();
        };
    }

    [Fact]
    public void EncryptedSampleIsIdenticalAcrossLanguages()
    {
        Func<int, byte[]> original = SecurityHandler.RandomBytes;
        SecurityHandler.RandomBytes = DeterministicRandom();
        try
        {
            byte[] data = SecretDocument("user", "owner", Permission.Print).ToBytes();
            Assert.Equal(EncryptedSampleSha256, Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant());
        }
        finally
        {
            SecurityHandler.RandomBytes = original;
        }
    }

    /// <summary>testdata/make_encrypted_variants.py says what each of them is.</summary>
    [Theory]
    [InlineData("saslprep.pdf", "\u2168 \u00aa\u00a0b\u00adc", "IX a bc", "owner")]
    [InlineData("indirect-entries.pdf", "", "owner")]
    [InlineData("attachments-only.pdf", "user", "owner")]
    [InlineData("rc4-short-key.pdf", "", "owner")]
    [InlineData("pdfdoc-password.pdf", "\u20ac5 \u201cx\u201d", "\u00a05 \u008dx\u008e", "owner")]
    public void UnusualEncryption(string name, params string[] passwords)
    {
        byte[] data = File.ReadAllBytes(TestData("encrypted/" + name));
        foreach (string password in passwords)
        {
            var reader = new PdfReader(data, password);
            Assert.Equal("Secret", reader.ExtractText(0));
            Assert.Equal("Secret title", ((PdfString)reader.Info!["Title"]).ToText());
            Assert.False(reader.IsRepaired);
            var editor = new Editor(reader);
            editor.Page(0).AddNote(9, 9, "More");
            var saved = new PdfReader(editor.ToBytes(incremental: true), password);
            Assert.Equal("Secret", saved.ExtractText(0));
            Assert.Equal("More", saved.GetAnnotations(0)[0].Contents);
        }
        Assert.Equal("the password does not open this document",
            Assert.Throws<PdfPasswordException>(() => new PdfReader(data, "wrong")).Message);
    }

    [Fact]
    public void EncryptedAttachments()
    {
        byte[] data = File.ReadAllBytes(TestData("encrypted/attachments-only.pdf"));
        foreach (string password in new[] { "user", "owner" })
        {
            Assert.Equal("0.txt its own filter, 1.txt the filter of EFF, 2.txt not encrypted", string.Join(", ",
                new PdfReader(data, password).GetAttachments().Select(file => $"{file.Name} {Encoding.Latin1.GetString(file.Data)}")));
        }
        var reader = new PdfReader(data);
        foreach (Func<object> refused in new Func<object>[]
            { reader.GetAttachments, reader.GetAttachments, () => new Editor(reader).ToBytes() })
        {
            Assert.Equal("this attachment is encrypted: open the document with its password",
                Assert.Throws<PdfPasswordException>(refused).Message);
        }
        Assert.Equal("Secret", reader.ExtractText(0));
        Assert.False(reader.IsRepaired);
    }

    /// <summary>So that programs that prepare it open the file, and those that do not, with the plain characters.</summary>
    [Fact]
    public void APasswordIsWrittenAsSaslprepMakesIt()
    {
        byte[] data = SecretDocument("\u2168\u00ad\u3000\u00aa", null, Permission.All).ToBytes();
        foreach (string password in new[] { "\u2168\u00ad\u3000\u00aa", "IX a", "\u2168 a" })
        {
            Assert.True(new PdfReader(data, password).IsEncrypted);
        }
        Assert.Throws<PdfPasswordException>(() => new PdfReader(data, "IX  a"));
    }
}
