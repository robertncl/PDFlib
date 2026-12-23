using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.SignatureTests;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

[Collection("RandomBytes")] // tests that encrypt share SecurityHandler.RandomBytes, so they run one at a time
public class RecipientsTests
{
    /// <summary>The same bytes in the Python and Java suites.</summary>
    private const string ForCertificatesSha256 = "b733bbc7ae165ff1cb87245e76f62986fb32732878893dbdadba006c0215361e";

    private static CertificateInfo Eve => LtvTests.Certificate("recipient-a.pem");

    private static CertificateInfo Fay => LtvTests.Certificate("recipient-b.pem");

    private static CertificateKey Key(string name) =>
        CertificateKey.FromPem(Text($"recipient-{name}-key.pem"), Text($"recipient-{name}.pem"));

    private static byte[] ForCertificates()
    {
        var doc = new Document();
        doc.AddPage().DrawText("Secret for Eve and Fay", 72, 700);
        doc.Info.Title = "Private papers";
        doc.EncryptFor(new object[] { Eve }, Permission.Print | Permission.FillForms);
        doc.EncryptFor(new object[] { Fay });
        return doc.ToBytes();
    }

    private static PdfDictionary EncryptDictionary(PdfReader reader) => (PdfDictionary)reader.Resolve(reader.Trailer.Get("Encrypt"));

    private static PdfArray RecipientsOf(PdfReader reader) =>
        (PdfArray)((PdfDictionary)((PdfDictionary)EncryptDictionary(reader).Get("CF")!).Get("DefaultCryptFilter")!).Get("Recipients")!;

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Func<int, byte[]> original = SecurityHandler.RandomBytes;
        SecurityHandler.RandomBytes = SecurityTests.DeterministicRandom();
        try
        {
            Assert.Equal(ForCertificatesSha256, Convert.ToHexString(SHA256.HashData(ForCertificates())).ToLowerInvariant());
        }
        finally
        {
            SecurityHandler.RandomBytes = original;
        }
    }

    [Fact]
    public void EachRecipientOpensItWithItsPermissions()
    {
        byte[] data = ForCertificates();
        string raw = Encoding.Latin1.GetString(data);
        Assert.DoesNotContain("Secret", raw);
        Assert.DoesNotContain("Private", raw);
        var eve = new PdfReader(data, Key("a"));
        Assert.True(eve.IsEncrypted);
        Assert.Equal("Secret for Eve and Fay", eve.ExtractText(0).Trim());
        Assert.Equal("Private papers", ((PdfString)eve.Info!.Get("Title")!).ToText());
        Assert.Equal(Permission.Print | Permission.FillForms, eve.Permissions);
        Assert.Equal(Permission.All, new PdfReader(data, Key("b")).Permissions);
        PdfDictionary encrypt = EncryptDictionary(eve);
        Assert.Equal(new PdfName("Adobe.PubSec"), encrypt.Get("Filter"));
        Assert.Equal(new PdfName("adbe.pkcs7.s5"), encrypt.Get("SubFilter"));
        Assert.Equal(2, RecipientsOf(eve).Count);
        Assert.Contains("open it with a CertificateKey", Assert.Throws<PdfPasswordException>(() => new PdfReader(data)).Message);
        CertificateKey other = CertificateKey.FromPem(Text("signer-key.pem"), Text("signer.pem"));
        Assert.Contains("not encrypted for this certificate",
            Assert.Throws<PdfPasswordException>(() => new PdfReader(data, other)).Message);
        var password = new Document();
        password.AddPage();
        password.Encrypt("user");
        byte[] withPassword = password.ToBytes();
        Assert.Contains("with a password", Assert.Throws<PdfPasswordException>(() => new PdfReader(withPassword, Key("a"))).Message);
    }

    [Fact]
    public void OneEnvelopeForSeveralCertificates()
    {
        var doc = new Document();
        doc.AddPage().DrawText("Both", 72, 700);
        doc.EncryptFor(new object[] { Eve, Fay.GetEncoded() }, Permission.Print);
        byte[] data = doc.ToBytes();
        foreach (string name in new[] { "a", "b" })
        {
            var reader = new PdfReader(data, Key(name));
            Assert.Equal("Both", reader.ExtractText(0).Trim());
            Assert.Equal(Permission.Print, reader.Permissions);
            Assert.Single(RecipientsOf(reader));
        }
    }

    [Fact]
    public void EditingKeepsTheEncryption()
    {
        byte[] data = ForCertificates();
        var editor = new Editor(new PdfReader(data, Key("b")));
        editor.Page(0).DrawText("Added", 72, 650);
        foreach (bool incremental in new[] { true, false })
        {
            byte[] output = editor.ToBytes(incremental);
            Assert.DoesNotContain("Added", Encoding.Latin1.GetString(output));
            var reader = new PdfReader(output, Key("a"));
            Assert.Contains("Added", reader.ExtractText(0));
            Assert.Equal(Permission.Print | Permission.FillForms, reader.Permissions);
        }
        var eve = new Editor(new PdfReader(data, Key("a")));
        eve.Page(0).DrawText("x", 0, 0);
        Assert.Contains("change its content", Assert.Throws<PdfPermissionException>(() => eve.ToBytes()).Message);
    }

    [Fact]
    public void WriterAndBadRecipients()
    {
        var writer = new PdfWriter("1.6");
        Assert.Throws<InvalidOperationException>(() => writer.EncryptFor(new object[] { Eve }));
        var doc = new Document();
        Assert.Contains("only certificates with RSA keys", Assert.Throws<ArgumentException>(
            () => doc.EncryptFor(new object[] { LtvTests.Certificate("pss-signer.pem") })).Message);
        Assert.Contains("does not belong", Assert.Throws<ArgumentException>(
            () => CertificateKey.FromPem(Text("signer-key.pem"), Text("recipient-a.pem"))).Message);
        doc.AddPage();
        doc.Encrypt("pw");
        doc.EncryptFor(new object[] { Eve });
        Assert.Equal(Permission.All, new PdfReader(doc.ToBytes(), Key("a")).Permissions);
        doc.Encrypt("pw");
        Assert.True(new PdfReader(doc.ToBytes(), "pw").IsEncrypted);
    }

    [Theory]
    [InlineData("pyhanko-rc4-40.pdf")]
    [InlineData("pyhanko-rc4-or-aes128.pdf")]
    [InlineData("pyhanko-aes256.pdf")]
    public void DocumentsFromPyHanko(string name)
    {
        byte[] data = File.ReadAllBytes(TestData(Path.Combine("signing", name)));
        var reader = new PdfReader(data, Key("a"));
        Assert.Equal("Made by pyHanko", reader.ExtractText(0).Trim());
        Assert.Equal(Permission.Print | Permission.FillForms, reader.Permissions);
        Assert.Throws<PdfPasswordException>(() => new PdfReader(data, Key("b")));
    }

    [Fact]
    public void RecipientsInTheEncryptionDictionary()
    {
        // SubFilter adbe.pkcs7.s4: RC4, and the recipients in the encryption dictionary (made by test_recipients.py).
        var old = new PdfReader(File.ReadAllBytes(TestData(Path.Combine("signing", "pdflib-s4.pdf"))), Key("a"));
        Assert.Equal("Old style", old.ExtractText(0).Trim());
        Assert.Equal(Permission.Print, old.Permissions);
    }

    [Fact]
    public void DamagedEnvelopesAreRefused()
    {
        byte[] content = Encoding.ASCII.GetBytes(new string('x', 24));
        byte[] made = Recipients.Envelope(new[] { Eve }, content);
        CertificateKey k = Key("a");
        Assert.Equal(content, k.OpenEnvelope(made));
        int opened = 0;
        for (int i = 0; i < made.Length; i++)
        {
            byte[] damaged = (byte[])made.Clone();
            damaged[i] ^= 0x55;
            byte[]? output = k.OpenEnvelope(damaged);
            opened += output is not null && output.AsSpan().SequenceEqual(content) ? 1 : 0;
        }
        Assert.True(opened < made.Length / 2);
        Assert.Null(k.OpenEnvelope(Array.Empty<byte>()));
        Assert.Null(k.OpenEnvelope(new byte[] { 0x30, 0 }));
    }

    // -- elliptic curves and OAEP

    /// <summary>The same bytes in the Python and Java suites.</summary>
    private const string ForCurvesSha256 = "43e1d09523f1180001417ffe4270bcff6998a992928c825186099a38a04e8498";

    private static CertificateKey SignerKey(string name) => CertificateKey.FromPem(Text($"{name}-key.pem"), Text($"{name}.pem"));

    private static byte[] ForCurves()
    {
        var doc = new Document();
        doc.AddPage().DrawText("Secret for four", 72, 700);
        doc.EncryptFor(new object[] { Eve, LtvTests.Certificate("ec-signer.pem") }, Permission.Print, oaep: true);
        doc.EncryptFor(new object[] { LtvTests.Certificate("recipient-c.pem"), LtvTests.Certificate("ec521-signer.pem") });
        return doc.ToBytes();
    }

    [Fact]
    public void CurvesIdenticalAcrossLanguages()
    {
        Func<int, byte[]> original = SecurityHandler.RandomBytes;
        SecurityHandler.RandomBytes = SecurityTests.DeterministicRandom();
        try
        {
            Assert.Equal(ForCurvesSha256, Convert.ToHexString(SHA256.HashData(ForCurves())).ToLowerInvariant());
        }
        finally
        {
            SecurityHandler.RandomBytes = original;
        }
    }

    [Fact]
    public void CurvesAndOaep()
    {
        byte[] data = ForCurves();
        foreach (string name in new[] { "recipient-a", "ec-signer", "recipient-c", "ec521-signer" })
        {
            var reader = new PdfReader(data, SignerKey(name));
            Assert.Equal("Secret for four", reader.ExtractText(0).Trim());
            Assert.Equal(name is "recipient-a" or "ec-signer" ? Permission.Print : Permission.All, reader.Permissions);
        }
        Assert.Throws<PdfPasswordException>(() => new PdfReader(data, Key("b")));
        foreach (string other in new[] { "ec-signer-key.pem", "recipient-a-key.pem" })
        {
            Assert.Throws<ArgumentException>(() => CertificateKey.FromPem(Text(other), Text("recipient-c.pem")));
        }
    }

    [Theory]
    [InlineData("ecdh", "recipient-c")]
    [InlineData("cofactor", "ec521-signer")]
    [InlineData("oaep", "recipient-a")]
    [InlineData("label", "recipient-a")]
    public void EnvelopesFromOpenSsl(string name, string recipient)
    {
        byte[] made = File.ReadAllBytes(TestData(Path.Combine("signing", $"envelope-{name}.der")));
        CertificateKey key = SignerKey(recipient);
        Assert.Equal("twenty-four bytes here!!", Encoding.ASCII.GetString(key.OpenEnvelope(made)!));
        Assert.Null(Key("b").OpenEnvelope(made));
        Assert.Null(SignerKey("ec-signer").OpenEnvelope(made));
        for (int i = 0; i < made.Length; i += 7) // never an exception
        {
            byte[] damaged = (byte[])made.Clone();
            damaged[i] ^= 0x55;
            key.OpenEnvelope(damaged);
        }
    }
}
