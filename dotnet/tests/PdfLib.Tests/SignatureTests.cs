using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using UglyToad.PdfPig;
using UglyToad.PdfPig.AcroForms;
using UglyToad.PdfPig.AcroForms.Fields;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

[Collection("RandomBytes")] // tests that encrypt share SecurityHandler.RandomBytes, so they run one at a time
public class SignatureTests
{
    private const string SignedSha256 = "3d1df98e1efaac5eea9996d285cb88bf0e801d34fe15d60e8a04e2d5fea9486c";
    internal static readonly DateTimeOffset Time = new(2026, 12, 14, 12, 0, 0, TimeSpan.Zero);

    internal static string Text(string name) => File.ReadAllText(TestData(Path.Combine("signing", name)));

    internal static Signer MakeSigner() => Signer.FromPem(Text("signer-key.pem"), Text("signer.pem") + Text("ca.pem"));

    internal static byte[] Contract()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        page.DrawText("Contract", 72, 720);
        page.AddTextField("name", 72, 650, 200, 20, "Ann");
        return doc.ToBytes();
    }

    private static byte[] SignedContract()
    {
        var editor = new Editor(new PdfReader(Contract()));
        editor.Sign(MakeSigner(), new SignatureOptions
        {
            Rect = (72, 560, 220, 60), Reason = "I agree", Location = "Hanoi", Time = Time,
        });
        return editor.ToBytes(incremental: true);
    }

    internal static int IndexOf(byte[] data, string text) => Encoding.Latin1.GetString(data).IndexOf(text, StringComparison.Ordinal);

    [Fact]
    public void IdenticalAcrossLanguages() =>
        Assert.Equal(SignedSha256, Convert.ToHexString(SHA256.HashData(SignedContract())).ToLowerInvariant());

    [Fact]
    public void SignAndVerify()
    {
        byte[] original = Contract();
        byte[] data = SignedContract();
        Assert.Equal(original, data[..original.Length]);
        SignatureInfo sig = Assert.Single(new PdfReader(data).GetSignatures());
        Assert.True(sig.Valid && sig.Intact && sig.CoversDocument);
        Assert.Null(sig.Problem);
        Assert.Equal(("Signature1", "Ann Example", "I agree", "Hanoi"), (sig.Name, sig.Signer, sig.Reason, sig.Location));
        Assert.Equal(Time, sig.SigningTime);
        Assert.Equal(data.Length, sig.SignedLength);
        Assert.Equal("O=PDFlib tests, CN=Ann Example", sig.SignerCertificate!.Subject);
        Assert.Equal("O=PDFlib tests, CN=PDFlib Test CA", sig.SignerCertificate.Issuer);
        Assert.Equal(0x1234, (int)sig.SignerCertificate.SerialNumber);
        Assert.Equal(2, sig.Certificates.Count);
        // PdfPig, an independent reader, finds the signature field.
        using var pdf = PdfDocument.Open(data);
        Assert.True(pdf.TryGetForm(out AcroForm? form));
        Assert.Contains(form!.Fields, f => f.FieldType == AcroFieldType.Signature);
        Assert.Contains("Contract", pdf.GetPage(1).Text);
    }

    [Fact]
    public void FixtureSignedByOpenSsl()
    {
        byte[] data = File.ReadAllBytes(TestData(Path.Combine("signing", "openssl-signed.pdf")));
        SignatureInfo sig = Assert.Single(new PdfReader(data).GetSignatures());
        Assert.True(sig.Valid && sig.CoversDocument, sig.Problem);
        Assert.Equal(("Ann Example", "Test"), (sig.Signer, sig.Reason));
        data[IndexOf(data, "Signed by OpenSSL")] ^= 0x20;
        sig = Assert.Single(new PdfReader(data).GetSignatures());
        Assert.False(sig.Intact || sig.Valid);
    }

    [Fact]
    public void ChangesAfterSigning()
    {
        byte[] data = SignedContract();
        byte[] tampered = (byte[])data.Clone();
        tampered[IndexOf(data, "Contract") + 1] = (byte)'0';
        SignatureInfo sig = new PdfReader(tampered).GetSignatures()[0];
        Assert.False(sig.Intact || sig.Valid);
        Assert.Equal("the document was changed after it was signed", sig.Problem);
        var editor = new Editor(new PdfReader(data));
        editor.Page(0).DrawText("Added later", 72, 500);
        sig = new PdfReader(editor.ToBytes(incremental: true)).GetSignatures()[0];
        Assert.True(sig.Valid);
        Assert.False(sig.CoversDocument);
        Assert.Equal(data.Length, sig.SignedLength);
        byte[] forged = (byte[])data.Clone();
        int end = IndexOf(data, "/Contents <") + "/Contents <".Length;
        while (forged[end] != '>')
        {
            end++;
        }
        forged[end - 1] = (byte)(forged[end - 1] == '0' ? '1' : '0');
        sig = new PdfReader(forged).GetSignatures()[0];
        Assert.True(sig.Intact);
        Assert.False(sig.Valid);
        Assert.Equal("the signature does not match the signer's certificate", sig.Problem);
    }

    [Fact]
    public void TwoSignaturesAndEmptyField()
    {
        var editor = new Editor(new PdfReader(SignedContract()));
        editor.Sign(MakeSigner(), new SignatureOptions
        {
            Field = "Approval", Rect = (320, 560, 220, 60), Reason = "Approved", Time = Time.AddHours(1),
        });
        byte[] second = editor.ToBytes(incremental: true);
        var sigs = new PdfReader(second).GetSignatures();
        Assert.Equal(new[] { ("Signature1", true, false), ("Approval", true, true) },
            sigs.Select(s => (s.Name, s.Valid, s.CoversDocument)));
        var again = new Editor(new PdfReader(second));
        Assert.Throws<ArgumentException>(() => again.Sign(MakeSigner(), new SignatureOptions { Field = "Approval" }));
        Assert.Throws<ArgumentException>(() => again.Sign(MakeSigner(), new SignatureOptions { Field = "name" }));

        var w = new PdfWriter();
        PdfReference pages = w.Reserve();
        PdfReference page = w.Reserve();
        PdfReference field = w.Add(new PdfDictionary().Set("FT", new PdfName("Sig"))
            .Set("T", new PdfString(Encoding.ASCII.GetBytes("Sign here")))
            .Set("Type", new PdfName("Annot")).Set("Subtype", new PdfName("Widget"))
            .Set("Rect", PdfArray.Of(100, 100, 300, 150)).Set("P", page).Set("F", 4));
        w.Set(page, new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 400, 400)).Set("Annots", PdfArray.Of(field)));
        w.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        PdfReference root = w.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages)
            .Set("AcroForm", new PdfDictionary().Set("Fields", PdfArray.Of(field))));
        var empty = new Editor(new PdfReader(w.ToBytes(root)));
        empty.Sign(MakeSigner(), new SignatureOptions { Field = "Sign here", Reason = "Seen", Time = Time });
        SignatureInfo sig = Assert.Single(new PdfReader(empty.ToBytes(incremental: true)).GetSignatures());
        Assert.True(sig.Valid);
        Assert.Equal(("Sign here", "Seen"), (sig.Name, sig.Reason));
    }

    [Fact]
    public void SignEncryptedDocument()
    {
        var doc = new Document();
        doc.AddPage().DrawText("Secret contract", 72, 720);
        doc.Encrypt("user", "owner", Permission.All);
        var editor = new Editor(new PdfReader(doc.ToBytes(), "user"));
        editor.Sign(MakeSigner(), new SignatureOptions { Rect = (72, 560, 220, 60), Reason = "Agreed", Time = Time });
        byte[] signed = editor.ToBytes(incremental: true);
        Assert.True(IndexOf(signed, "Agreed") < 0);
        SignatureInfo sig = new PdfReader(signed, "owner").GetSignatures()[0];
        Assert.True(sig.Valid);
        Assert.Equal("Agreed", sig.Reason);
        var limited = new Document();
        limited.AddPage();
        limited.Encrypt("user", "owner", Permission.Print | Permission.FillForms);
        var user = new Editor(new PdfReader(limited.ToBytes(), "user"));
        user.Sign(MakeSigner());
        Assert.Throws<PdfPermissionException>(() => user.ToBytes());
    }

    [Fact]
    public void Signers()
    {
        var a = new Editor(new PdfReader(Contract()));
        a.Sign(Signer.FromPem(Text("signer-key-pkcs1.pem"), Text("signer.pem") + Text("ca.pem")), new SignatureOptions { Time = Time });
        var b = new Editor(new PdfReader(Contract()));
        b.Sign(MakeSigner(), new SignatureOptions { Time = Time });
        byte[] expected = b.ToBytes();
        Assert.Equal(expected, a.ToBytes());

        // A certificate with its key, from a PKCS #12 file, as most signing keys come.
        var store = new X509Certificate2Collection();
        store.Import(TestData(Path.Combine("signing", "signer.p12")), "test", X509KeyStorageFlags.Exportable);
        X509Certificate2 mine = store.Single(c => c.HasPrivateKey);
        var c = new Editor(new PdfReader(Contract()));
        c.Sign(Signer.FromCertificate(mine, store.Where(x => !x.HasPrivateKey)), new SignatureOptions { Time = Time });
        Assert.Equal(expected, c.ToBytes());

        // A signer whose key is elsewhere gets the bytes to sign.
        RSA key = mine.GetRSAPrivateKey()!;
        var ders = new List<byte[]> { mine.RawData, store.Single(x => !x.HasPrivateKey).RawData };
        var d = new Editor(new PdfReader(Contract()));
        d.Sign(Signer.External(ders, data => key.SignData(data, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1)),
            new SignatureOptions { Time = Time });
        Assert.Equal(expected, d.ToBytes());

        Assert.Throws<ArgumentException>(() => Signer.FromPem(Text("other-key.pem"), Text("signer.pem")));
        Assert.Throws<ArgumentException>(() => Signer.FromPem(
            "-----BEGIN ENCRYPTED PRIVATE KEY-----\nAAAA\n-----END ENCRYPTED PRIVATE KEY-----", Text("signer.pem")));
        Assert.Throws<ArgumentException>(() => Signer.FromPem(Text("signer-key.pem"), ""));
        Assert.Throws<ArgumentException>(() => Signer.FromPem(Text("signer-key.pem"), Text("signer.pem"), "MD5"));
        var bad = new Editor(new PdfReader(Contract()));
        bad.Sign(Signer.External(ders, _ => new byte[5]));
        Assert.Throws<ArgumentException>(() => bad.ToBytes());
    }

    [Theory]
    [InlineData("SHA-384")]
    [InlineData("sha512")]
    public void Digests(string digest)
    {
        var editor = new Editor(new PdfReader(Contract()));
        editor.Sign(Signer.FromPem(Text("signer-key.pem"), Text("signer.pem"), digest), new SignatureOptions { Time = Time });
        Assert.True(new PdfReader(editor.ToBytes()).GetSignatures()[0].Valid);
    }

    [Fact]
    public void Checks()
    {
        var editor = new Editor(new PdfReader(Contract()));
        editor.Sign(MakeSigner());
        Assert.Throws<InvalidOperationException>(() => editor.Sign(MakeSigner()));
        editor.FlattenFields();
        Assert.Throws<InvalidOperationException>(() => editor.ToBytes());
        var other = new Editor(new PdfReader(Contract()));
        Assert.Throws<ArgumentException>(() => other.Sign(MakeSigner(), new SignatureOptions { Field = "a.b" }));
        Assert.Throws<ArgumentException>(() => new SignatureOptions { Rect = (0, 0, 0, 10) });
        Assert.Throws<ArgumentOutOfRangeException>(() => other.Sign(MakeSigner(), new SignatureOptions { Page = 3 }));
    }

    [Fact]
    public void PdfDates()
    {
        var time = new DateTimeOffset(2026, 1, 2, 3, 4, 5, new TimeSpan(-5, -30, 0));
        Assert.Equal("D:20260102030405-05'30'", Signatures.PdfDate(time));
        Assert.Equal(time, Signatures.ParsePdfDate("D:20260102030405-05'30'"));
        Assert.Equal(new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero), Signatures.ParsePdfDate("D:2026"));
        Assert.Null(Signatures.ParsePdfDate("D:20261399"));
        Assert.Null(Signatures.ParsePdfDate("nonsense"));
        // zones past 14 hours, year 0, and digits that are not ASCII
        foreach (string bad in new[] { "D:20260102030405+15'00'", "D:20260102030405-9900", "D:00000101", "D:202\u0666" })
        {
            Assert.Null(Signatures.ParsePdfDate(bad));
        }
        Assert.Equal(new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero), Signatures.ParsePdfDate("D:2026\u00b2\u00b2"));
    }
}
