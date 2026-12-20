using System.Numerics;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using static PdfLib.Tests.SignatureTests;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class EcdsaTests
{
    /// <summary>The same document signed the same way in the Python and Java suites.</summary>
    private const string EcSignedSha256 = "4236b63a1aeb87d1fa8f079ea5c2d2a25179fbad532f936acddc6b9fa9e3c085";

    private static string EcCerts() => Text("ec-signer.pem") + Text("ec-ca.pem");

    private static byte[] EcSigned(Signer signer)
    {
        var editor = new Editor(new PdfReader(Contract()));
        editor.Sign(signer, new SignatureOptions { Rect = (72, 560, 220, 60), Reason = "I agree", Time = Time });
        return editor.ToBytes(incremental: true);
    }

    private static byte[] EcSigned() => EcSigned(Signer.FromPem(Text("ec-signer-key.pem"), EcCerts()));

    private static List<byte[]> Certificates() => new()
    {
        Asn1.PemBlocks(Text("ec-signer.pem"))[0].Der, Asn1.PemBlocks(Text("ec-ca.pem"))[0].Der,
    };

    /// <summary>The CMS message of the last signature, with its padding.</summary>
    private static byte[] Cms(byte[] data)
    {
        string s = Encoding.Latin1.GetString(data);
        int at = s.LastIndexOf("/ByteRange [0 ", StringComparison.Ordinal);
        string[] numbers = s[(at + 14)..s.IndexOf(']', at)].Trim().Split(' ', StringSplitOptions.RemoveEmptyEntries);
        int a = int.Parse(numbers[0]), b = int.Parse(numbers[1]);
        return Convert.FromHexString(s[(a + 1)..(b - 1)]);
    }

    [Fact]
    public void IdenticalAcrossLanguages() =>
        Assert.Equal(EcSignedSha256, Convert.ToHexString(SHA256.HashData(EcSigned())).ToLowerInvariant());

    [Fact]
    public void Rfc6979Vector()
    {
        // RFC 6979, A.2.5: P-256, SHA-256, the message "sample".
        var key = new Ec.Key(Ec.CurveByOid("1.2.840.10045.3.1.7")!,
            BigInteger.Parse("0C9AFA9D845BA75166B5C215767B1D6934E50C3DB36E89B127B8A622B120F6721", System.Globalization.NumberStyles.HexNumber));
        Asn1.Node node = Asn1.Parse(key.Sign("SHA-256", Encoding.ASCII.GetBytes("sample")));
        Assert.Equal(BigInteger.Parse("0EFD48B2AACB6A8FD1140DD9CD45E81D69D2C877B56AAF991C34D0EA84EAF3716", System.Globalization.NumberStyles.HexNumber),
            node.Child(0).ToBigInteger());
        Assert.Equal(BigInteger.Parse("0F7CB1C942D657C41D436C7A1B6E29F65F3E900DBB9AFF4064DC4AB2F843ACDA8", System.Globalization.NumberStyles.HexNumber),
            node.Child(1).ToBigInteger());
        Assert.Equal(BigInteger.Parse("060FED4BA255A9D31C961EB74C6356D68C049B8923B61FA6CE669622E60F29FB6", System.Globalization.NumberStyles.HexNumber),
            key.PublicPoint().X);
    }

    [Theory]
    [InlineData("ec-signer-key.pem", "ec-signer.pem", "SHA-256", "Bao Example")]
    [InlineData("ec-signer-key.pem", "ec-signer.pem", "SHA-512", "Bao Example")]
    [InlineData("ec521-signer-key.pem", "ec521-signer.pem", "SHA-384", "Chi Example")]
    public void SignAndVerify(string keyFile, string certFile, string digest, string name)
    {
        byte[] data = EcSigned(Signer.FromPem(Text(keyFile), Text(certFile) + Text("ec-ca.pem"), digest));
        SignatureInfo sig = new PdfReader(data).GetSignatures()[0];
        Assert.True(sig.Valid && sig.Intact && sig.CoversDocument, sig.Problem);
        Assert.Equal(name, sig.Signer);
        // The Contents are padded with zeros when the signature is shorter than it can be.
        byte[] cms = Cms(data);
        byte[] der = Asn1.Parse(cms).Raw;
        Assert.All(cms[der.Length..], b => Assert.Equal(0, b));
        // .NET's own ECDSA, an independent implementation, accepts the signature of the attributes.
        Asn1.Node info = Asn1.Parse(der).Child(1).Child(0).Children()[4].Child(0);
        byte[] attributes = (byte[])info.Child(3).Raw.Clone();
        attributes[0] = Asn1.Set;
        using var cert = X509Certificate2.CreateFromPem(Text(certFile));
        using ECDsa ecdsa = cert.GetECDsaPublicKey()!;
        Assert.True(ecdsa.VerifyData(attributes, info.Child(5).ToOctets(), new HashAlgorithmName(digest.Replace("-", "")),
            DSASignatureFormat.Rfc3279DerSequence));
        // A change in the signed bytes is found.
        byte[] changed = (byte[])data.Clone();
        changed[IndexOf(data, "Contract")] ^= 0x20;
        SignatureInfo bad = new PdfReader(changed).GetSignatures()[0];
        Assert.False(bad.Intact || bad.Valid);
    }

    [Fact]
    public void KeyFormsAndExternalSigners()
    {
        byte[] expected = EcSigned();
        Assert.Equal(expected, EcSigned(Signer.FromPem(Text("ec-signer-key-sec1.pem"), EcCerts())));
        // A certificate with its key, as a PKCS #12 file gives it: the key is exported, so the nonces are RFC 6979's.
        using var withKey = X509Certificate2.CreateFromPem(Text("ec-signer.pem"), Text("ec-signer-key.pem"));
        using var ca = X509Certificate2.CreateFromPem(Text("ec-ca.pem"));
        Assert.Equal(expected, EcSigned(Signer.FromCertificate(withKey, new[] { ca })));
        // .NET's ECDSA has random nonces: its signatures verify, though they differ every time.
        using ECDsa net = withKey.GetECDsaPrivateKey()!;
        var random = Signer.External(Certificates(), data => net.SignData(data, HashAlgorithmName.SHA256));
        Assert.True(new PdfReader(EcSigned(random)).GetSignatures()[0].Valid);
        // A token may give r and s side by side rather than DER (as .NET's default format is).
        Ec.Key key = Ec.Key.FromDer(Asn1.PemBlocks(Text("ec-signer-key.pem"))[0].Der);
        var raw = Signer.External(Certificates(), data =>
        {
            Asn1.Node node = Asn1.Parse(key.Sign("SHA-256", data));
            var output = new byte[64];
            for (int i = 0; i < 2; i++)
            {
                byte[] v = node.Child(i).ToBigInteger().ToByteArray(isUnsigned: true, isBigEndian: true);
                v.CopyTo(output, 32 * i + 32 - v.Length);
            }
            return output;
        });
        Assert.Equal(expected, EcSigned(raw));

        Assert.Contains("does not belong", Assert.Throws<ArgumentException>(
            () => Signer.FromPem(Text("ec521-signer-key.pem"), EcCerts())).Message);
        Assert.Contains("does not belong", Assert.Throws<ArgumentException>(
            () => Signer.FromPem(Text("signer-key.pem"), EcCerts())).Message);
        Assert.Contains("does not belong", Assert.Throws<ArgumentException>(
            () => Signer.FromPem(Text("ec-signer-key.pem"), Text("signer.pem"))).Message);
        var bad = new Editor(new PdfReader(Contract()));
        bad.Sign(Signer.External(Certificates(), data => new byte[5]));
        Assert.Contains("neither DER", Assert.Throws<ArgumentException>(() => bad.ToBytes()).Message);
    }

    [Fact]
    public void FixtureSignedByOpenssl()
    {
        byte[] data = File.ReadAllBytes(TestData(Path.Combine("signing", "openssl-ec-signed.pdf")));
        SignatureInfo sig = new PdfReader(data).GetSignatures()[0];
        Assert.True(sig.Valid, sig.Problem);
        Assert.Equal("Bao Example", sig.Signer);
        byte[] tampered = (byte[])data.Clone();
        tampered[IndexOf(data, "Signed by OpenSSL")] ^= 0x20;
        sig = new PdfReader(tampered).GetSignatures()[0];
        Assert.False(sig.Valid || sig.Intact);
    }

    [Fact]
    public void PointsAndCurves()
    {
        Ec.Curve c = Ec.CurveByOid("1.2.840.10045.3.1.7")!;
        Ec.Point p = Ec.Key.FromDer(Asn1.PemBlocks(Text("ec-signer-key.pem"))[0].Der).PublicPoint();
        byte[] x = new byte[32];
        byte[] xv = p.X.ToByteArray(isUnsigned: true, isBigEndian: true);
        xv.CopyTo(x, 32 - xv.Length);
        byte[] compressed = new[] { (byte)(p.Y.IsEven ? 2 : 3) }.Concat(x).ToArray();
        Assert.Equal(p, Ec.DecodePoint(c, compressed));
        byte[] y = new byte[32];
        byte[] yv = (p.Y ^ 1).ToByteArray(isUnsigned: true, isBigEndian: true);
        yv.CopyTo(y, 32 - yv.Length);
        byte[] off = new byte[] { 4 }.Concat(x).Concat(y).ToArray();
        Assert.Contains("not on the curve", Assert.Throws<ArgumentException>(() => Ec.DecodePoint(c, off)).Message);
        Assert.False(Ec.Verify(c, p, "SHA-256", new byte[1], Ec.EncodeSignature(0, 1)));
        Assert.False(Ec.Verify(c, p, "SHA-256", new byte[1], Ec.EncodeSignature(c.N, 1)));
        Assert.False(Ec.Verify(c, p, "SHA-256", new byte[1], new byte[] { 0x30, 0 }));
    }
}
