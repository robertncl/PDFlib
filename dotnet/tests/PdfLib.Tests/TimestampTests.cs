using System.Numerics;
using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.SignatureTests;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class TimestampTests
{
    /// <summary>The same bytes in the Python and Java suites (see make_timestamps.py).</summary>
    private const string StampedSha256 = "ebf07f977200e0d96094897617bf13ad3d6228ab18716341f291a7b4e34ee335";

    /// <summary>A time stamp authority that answers with the answer recorded by make_timestamps.py.</summary>
    private static Func<byte[], byte[]> Recorded(string name) =>
        _ => File.ReadAllBytes(TestData(Path.Combine("signing", name)));

    private static Signer RsaSigner() => Signer.FromPem(Text("signer-key.pem"), Text("signer.pem") + Text("ca.pem"));

    private static (byte[] Signed, byte[] Stamped) Stamped()
    {
        var editor = new Editor(new PdfReader(Contract()));
        editor.Sign(RsaSigner(), new SignatureOptions
        {
            Rect = (72, 560, 220, 60), Reason = "I agree", Time = Time,
            Timestamp = new TimestampAuthority(Recorded("tsa-signature.tsr")),
        });
        byte[] signed = editor.ToBytes(incremental: true);
        editor = new Editor(new PdfReader(signed));
        editor.Timestamp(new TimestampAuthority(Recorded("tsa-document.tsr"), "SHA-384"));
        return (signed, editor.ToBytes(incremental: true));
    }

    [Fact]
    public void IdenticalAcrossLanguages() =>
        Assert.Equal(StampedSha256, Convert.ToHexString(SHA256.HashData(Stamped().Stamped)).ToLowerInvariant());

    [Fact]
    public void ReadTimeStamps()
    {
        var (signed, data) = Stamped();
        Assert.Equal(signed, data[..signed.Length]);
        var sigs = new PdfReader(data).GetSignatures();
        SignatureInfo signature = sigs[0], document = sigs[1];
        Assert.True(signature.Valid && !signature.CoversDocument);
        Assert.Equal(Time, signature.SigningTime);
        TimestampInfo stamp = signature.Timestamp!;
        Assert.True(stamp.Valid && stamp.Intact);
        Assert.Null(stamp.Problem);
        Assert.Equal("PDFlib Test TSA", stamp.Authority);
        Assert.Equal("1.2.3.4.1", stamp.Policy);
        Assert.Equal("SHA-256", stamp.Digest);
        Assert.Equal(TimeSpan.Zero, stamp.Time!.Value.Offset);
        Assert.True(stamp.Time > Time);
        Assert.Equal("Timestamp1", document.Name);
        Assert.Equal("ETSI.RFC3161", document.SubFilter);
        Assert.True(document.Valid && document.Intact && document.CoversDocument, document.Problem);
        Assert.Equal("PDFlib Test TSA", document.Signer);
        Assert.Equal("SHA-384", document.Timestamp!.Digest);
        Assert.Equal(document.Timestamp.Time, document.SigningTime);
        Assert.Equal("PDFlib Test TSA", document.SignerCertificate!.CommonName);
    }

    [Fact]
    public void ChangesAreFound()
    {
        byte[] data = Stamped().Stamped;
        byte[] changed = (byte[])data.Clone();
        changed[IndexOf(data, "Contract")] ^= 0x20;
        var sigs = new PdfReader(changed).GetSignatures();
        Assert.False(sigs[0].Valid || sigs[1].Valid || sigs[1].Intact);
        Assert.Equal("the time stamp is for other data", sigs[1].Problem);
    }

    [Fact]
    public void Request()
    {
        byte[] data = Encoding.ASCII.GetBytes("data");
        Asn1.Node request = Asn1.Parse(new TimestampAuthority(_ => null!, "SHA-512", policy: "1.2.3.4.5").Request(data));
        var parts = request.Children();
        Assert.Equal(4, parts.Count);
        Assert.Equal(BigInteger.One, parts[0].ToBigInteger());
        Assert.Equal("2.16.840.1.101.3.4.2.3", parts[1].Child(0).Child(0).ToOid());
        Assert.Equal(SHA512.HashData(data), parts[1].Child(1).Content);
        Assert.Equal("1.2.3.4.5", parts[2].ToOid());
        Assert.Equal(new byte[] { 1, 1, 0xFF }, parts[3].Raw);
        var plain = new TimestampAuthority(_ => null!);
        Assert.Equal(plain.Request(new byte[] { 1 }), plain.Request(new byte[] { 1 }));
        Assert.Equal(3, Asn1.Parse(plain.Request(new byte[] { 1 })).Children().Count);
    }

    private static byte[] SignWith(TimestampAuthority authority)
    {
        var editor = new Editor(new PdfReader(Contract()));
        editor.Sign(RsaSigner(), new SignatureOptions { Time = Time, Timestamp = authority });
        return editor.ToBytes();
    }

    [Fact]
    public void BadAnswers()
    {
        byte[] refused = Asn1.Seq(Asn1.Seq(Asn1.Int(2), Asn1.Seq(Asn1.Tlv(0x0C, Encoding.UTF8.GetBytes("bad request")))));
        Assert.Equal("the time stamp authority refused the request (status 2: bad request)",
            Assert.Throws<InvalidOperationException>(() => SignWith(new TimestampAuthority(_ => refused))).Message);
        Assert.Contains("cannot be read", Assert.Throws<InvalidOperationException>(
            () => SignWith(new TimestampAuthority(_ => new byte[] { 1, 2, 3 }))).Message);
        Assert.Equal("the time stamp authority's answer cannot be used: the time stamp is for other data",
            Assert.Throws<InvalidOperationException>(
                () => SignWith(new TimestampAuthority(Recorded("tsa-document.tsr")))).Message);
        Assert.Throws<ArgumentException>(() => new TimestampAuthority(_ => null!, size: 10));
        Assert.Throws<ArgumentException>(() => new TimestampAuthority(_ => null!, "MD5"));
        var editor = new Editor(new PdfReader(Contract()));
        editor.Timestamp(new TimestampAuthority(Recorded("tsa-document.tsr")));
        Assert.Throws<InvalidOperationException>(() => editor.Sign(RsaSigner()));
    }
}
