using System.Security.Cryptography;
using System.Text;

namespace PdfLib.Tests;

public class CertificationTests
{
    // The same document in the Python and Java suites: certified, filled in, and signed again.
    private const string CertifiedSha256 = "36e6ab7a7a1706cd5ede6c4b2991c64ac568d3753098ba685d30c6a40b344b8d";
    private const string SecondSha256 = "fff5615c3cfc1d14055a1edcd181b8a76749dd50b74ea9d1e2abe0dc81ef9865";

    private static Signer MakeSigner() => Signer.FromPem(SignatureTests.Text("signer-key.pem"),
        SignatureTests.Text("signer.pem") + SignatureTests.Text("ca.pem"));

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    private static byte[] Certified(Certification? level)
    {
        var editor = new Editor(new PdfReader(SignatureTests.Contract()));
        editor.Sign(MakeSigner(), new SignatureOptions
        {
            Rect = (72, 560, 220, 60), Time = SignatureTests.Time, Certify = level,
        });
        return editor.ToBytes();
    }

    [Fact]
    public void CertifyThenSign()
    {
        byte[] data = Certified(Certification.FormFilling);
        Assert.Equal(CertifiedSha256, Sha256(data));
        var editor = new Editor(new PdfReader(data));
        editor.SetField("name", "Bao");
        editor.Sign(MakeSigner(), new SignatureOptions { Time = SignatureTests.Time });
        byte[] second = editor.ToBytes(incremental: true);
        Assert.Equal(SecondSha256, Sha256(second));
        var sigs = new PdfReader(second).GetSignatures();
        Assert.True(sigs[0].Valid && sigs[1].Valid);
        Assert.Equal(Certification.FormFilling, sigs[0].Certification);
        Assert.Null(sigs[1].Certification);
    }

    [Theory]
    [InlineData(Certification.NoChanges)]
    [InlineData(Certification.FormFilling)]
    [InlineData(Certification.Annotations)]
    public void UpdatesKeepToTheCertification(Certification level)
    {
        byte[] data = Certified(level);
        Assert.Equal(level, new PdfReader(data).GetSignatures()[0].Certification);
        var changes = new (Certification? Needs, Action<Editor> Make)[]
        {
            (null, e => e.Page(0).DrawText("x", 72, 72)),
            (null, e => e.Page(0).Rotate(90)),
            (null, e => e.FlattenFields()),
            (null, e => e.Page(0).AddTextField("more", 72, 72, 50, 20)),
            (Certification.Annotations, e => e.Page(0).AddNote(72, 72, "x")),
            (Certification.FormFilling, e => e.SetField("name", "x")),
            (Certification.FormFilling, e => e.Sign(MakeSigner())),
        };
        foreach (var (needs, make) in changes)
        {
            var editor = new Editor(new PdfReader(data));
            make(editor);
            if (level >= needs)
            {
                Assert.True(new PdfReader(editor.ToBytes(incremental: true)).GetSignatures()[0].Valid);
            }
            else
            {
                Assert.Throws<PdfPermissionException>(() => editor.ToBytes(incremental: true));
            }
        }
    }

    [Fact]
    public void MustBeTheFirstSignature()
    {
        var editor = new Editor(new PdfReader(Certified(null)));
        Assert.Throws<ArgumentException>(
            () => editor.Sign(MakeSigner(), new SignatureOptions { Certify = Certification.NoChanges }));
    }

    [Fact]
    public void ASwappedCertificateIsNoticed()
    {
        string text = Encoding.Latin1.GetString(Certified(null)).Replace(
            Convert.ToHexString(Encoding.ASCII.GetBytes("Ann Example")), Convert.ToHexString(Encoding.ASCII.GetBytes("Bob Example")));
        SignatureInfo sig = Assert.Single(new PdfReader(Encoding.Latin1.GetBytes(text)).GetSignatures());
        Assert.True(sig.Intact && !sig.Valid);
        Assert.Equal("the signature names another certificate as its signer's", sig.Problem);
    }
}
