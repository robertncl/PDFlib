using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

[Collection("RandomBytes")] // tests that encrypt share SecurityHandler.RandomBytes, so they run one at a time
public class PssTests
{
    // The document signed with testdata/signing/pss-signature.bin, as in the Python and Java suites.
    private const string PssSha256 = "3cd2e9c6739c65b3bd34875cb44dd8ddaa842383c5282243a278faed442b90fe";

    private static byte[] Fixture(string name) => File.ReadAllBytes(TestData(Path.Combine("signing", name)));

    private static byte[] Signed(Signer signer)
    {
        var editor = new Editor(new PdfReader(SignatureTests.Contract()));
        editor.Sign(signer, new SignatureOptions { Time = SignatureTests.Time });
        return editor.ToBytes();
    }

    private static SignatureInfo Check(byte[] data) => Assert.Single(new PdfReader(data).GetSignatures());

    private static Signer MakeSigner(string digest = "SHA-256") => Signer.FromPem(SignatureTests.Text("signer-key.pem"),
        SignatureTests.Text("signer.pem") + SignatureTests.Text("ca.pem"), digest);

    [Fact]
    public void SameInEveryLanguage()
    {
        byte[] value = Fixture("pss-signature.bin");
        byte[] data = Signed(Signer.External(MakeSigner().Certificates.Select(c => c.Der), _ => value).WithPss());
        Assert.Equal(PssSha256, Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant());
        Assert.True(Check(data).Valid, Check(data).Problem);
    }

    [Theory]
    [InlineData("SHA-256")]
    [InlineData("SHA-384")]
    [InlineData("SHA-512")]
    public void SignAndVerify(string digest)
    {
        Signer signer = MakeSigner(digest).WithPss();
        Assert.True(signer.IsPss);
        byte[] data = Signed(signer);
        Assert.NotEqual(data, Signed(signer)); // the salt is random
        Assert.True(Check(data).Valid, Check(data).Problem);
    }

    [Fact]
    public void SignWithACertificateFromAStore()
    {
        using var certificate = new X509Certificate2(Fixture("signer.p12"), "test");
        Assert.True(Check(Signed(Signer.FromCertificate(certificate).WithPss())).Valid);
    }

    [Theory]
    [InlineData("openssl-pss-signed.pdf")]
    [InlineData("openssl-pss-only-signed.pdf")]
    public void SignedByOpenSsl(string name)
    {
        byte[] data = Fixture(name);
        Assert.True(Check(data).Valid, Check(data).Problem);
        data[SignatureTests.IndexOf(data, "Signed by OpenSSL")] ^= 0x20;
        Assert.False(Check(data).Intact || Check(data).Valid);
    }

    [Fact]
    public void AKeyForPssOnly()
    {
        string key = SignatureTests.Text("pss-signer-key.pem");
        string cert = SignatureTests.Text("pss-signer.pem");
        Signer signer = Signer.FromPem(key, cert);
        Assert.True(signer.IsPss);
        SignatureInfo sig = Check(Signed(signer));
        Assert.True(sig.Valid, sig.Problem);
        Assert.Equal("Dan Example", sig.Signer);
        Assert.Throws<ArgumentException>(() => Signer.FromPem(key, cert, "SHA-384"));
        Assert.Throws<ArgumentException>(() => new PdfWriter().EncryptFor(new object[] { signer.Certificate }));
        Signer ec = Signer.FromPem(SignatureTests.Text("ec-signer-key.pem"), SignatureTests.Text("ec-signer.pem"));
        Assert.Throws<ArgumentException>(() => ec.WithPss());
    }
}
