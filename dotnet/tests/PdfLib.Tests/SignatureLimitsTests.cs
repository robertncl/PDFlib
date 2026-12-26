using System.Diagnostics;
using System.Numerics;
using System.Text;
using static PdfLib.Tests.SignatureTests;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>
/// Files choose the keys, the certificates and the number of the signatures they are checked with, so all of it has a
/// limit. The Python and Java tests build the same files and expect the same results.
/// </summary>
[Collection("RandomBytes")] // tests that encrypt share SecurityHandler.RandomBytes, so they run one at a time
public class SignatureLimitsTests
{
    private const string Unreadable = "the signature cannot be read: ";
    private const string Changed = "the document was changed after it was signed";
    private static readonly byte[] Sha256 = Asn1.Seq(Asn1.ObjectId("2.16.840.1.101.3.4.2.1"), Asn1.Null());
    private static readonly byte[] Rsa = Asn1.Seq(Asn1.ObjectId("1.2.840.113549.1.1.1"), Asn1.Null());

    /// <summary>Signature fields that share their Contents. Each signs one byte less of the file than the one before.</summary>
    private static string SignedFile(byte[] contents, int fields = 1, string extra = "")
    {
        string hexed = Convert.ToHexString(contents).ToLowerInvariant();
        int first = 17, second = first + hexed.Length + 2;
        var output = new StringBuilder("%PDF-1.7\n9 0 obj\n<").Append(hexed).Append(">\nendobj\n")
            .Append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [")
            .AppendJoin(' ', Enumerable.Range(10, fields).Select(i => $"{i} 0 R"))
            .Append("] >> >>\nendobj\n2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")
            .Append("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] >>\nendobj\n");
        var lengths = new List<int>();
        for (int i = 0; i < fields; i++)
        {
            output.Append($"{10 + i} 0 obj\n<< /FT /Sig /T (S{i}) /V << /SubFilter /adbe.pkcs7.detached /ByteRange [0 {first} {second} ");
            lengths.Add(output.Length);
            output.Append("0000000000] /Contents 9 0 R ").Append(extra).Append(">> >>\nendobj\n");
        }
        output.Append($"trailer\n<< /Root 1 0 R /Size {10 + fields} >>\nstartxref\n0\n%%EOF\n");
        char[] file = output.ToString().ToCharArray();
        for (int i = 0; i < fields; i++)
        {
            $"{file.Length - second - i:D10}".CopyTo(0, file, lengths[i], 10);
        }
        return new string(file);
    }

    private static IReadOnlyList<SignatureInfo> Signatures(string file) =>
        new PdfReader(Encoding.Latin1.GetBytes(file)).GetSignatures();

    /// <summary>2^(bits - 1) + 1.</summary>
    private static BigInteger Odd(int bits) => (BigInteger.One << (bits - 1)) | BigInteger.One;

    /// <summary>A CMS message without signed attributes, by a certificate with this RSA key; its signature is the number 1.</summary>
    private static byte[] RsaMessage(BigInteger n, BigInteger e)
    {
        byte[] when = Asn1.Tlv(0x17, Encoding.ASCII.GetBytes("200101000000Z"));
        byte[] key = Asn1.Seq(Rsa, Asn1.Tlv(Asn1.BitString, Asn1.Concat(new byte[1], Asn1.Seq(Asn1.Int(n), Asn1.Int(e)))));
        byte[] name = Asn1.Seq();
        byte[] cert = Asn1.Seq(Asn1.Seq(Asn1.Int(1), Rsa, name, Asn1.Seq(when, when), name, key), Rsa,
            Asn1.Tlv(Asn1.BitString, new byte[1]));
        byte[] signature = new byte[(n.GetBitLength() + 7) / 8];
        signature[^1] = 1;
        return Message(cert, Asn1.SetOf(Asn1.Seq(Asn1.Int(1), Asn1.Seq(name, Asn1.Int(1)), Sha256, Rsa, Asn1.Octets(signature))));
    }

    private static byte[] Message(byte[] certificates, byte[] infos) =>
        Asn1.Seq(Asn1.ObjectId("1.2.840.113549.1.7.2"), Asn1.Tlv(0xA0, Asn1.Seq(Asn1.Int(1), Asn1.SetOf(Sha256),
            Asn1.Seq(Asn1.ObjectId("1.2.840.113549.1.7.1")), Asn1.Tlv(0xA0, certificates), infos)));

    private static string? Problem(byte[] contents)
    {
        SignatureInfo sig = Assert.Single(Signatures(SignedFile(contents)));
        Assert.False(sig.Valid);
        return sig.Problem;
    }

    private static byte[] Repeat(byte[] part, int times) => Enumerable.Repeat(part, times).SelectMany(p => p).ToArray();

    [Fact]
    public void FieldsThatShareASignature()
    {
        var reader = PdfReader.Open(TestData("signing/openssl-signed.pdf"));
        var form = (PdfDictionary)reader.Resolve(reader.Catalog.Get("AcroForm"))!;
        var fields = (PdfArray)reader.Resolve(form.Get("Fields"))!;
        PdfObject value = ((PdfDictionary)reader.Resolve(fields[0])!).Get("V")!;
        for (int i = 0; i < 3000; i++)
        {
            fields.Add(new PdfDictionary().Set("FT", new PdfName("Sig"))
                .Set("T", new PdfString(Encoding.ASCII.GetBytes($"Copy{i}"))).Set("V", value));
        }
        var watch = Stopwatch.StartNew();
        IReadOnlyList<SignatureInfo> found = reader.GetSignatures();
        Assert.True(watch.Elapsed.TotalSeconds < 5);
        Assert.Equal(3001, found.Count);
        Assert.Equal("Copy2999", found[3000].Name);
        Assert.All(found, sig =>
        {
            Assert.True(sig.Valid);
            Assert.Same(found[0].SignerCertificate, sig.SignerCertificate);
            Assert.Equal("Test", sig.Reason);
        });
    }

    [Fact]
    public void TheWorkOfAllSignaturesHasALimit()
    {
        // The largest key there is, and a signature that is quick to check in fact.
        IReadOnlyList<SignatureInfo> found = Signatures(SignedFile(RsaMessage(Odd(16384), Odd(64)), 300));
        Assert.Equal(Enumerable.Repeat(Changed, 232)
            .Concat(Enumerable.Repeat("not checked: the signatures of this document take too long to check", 68)),
            found.Select(s => s.Problem));
        Assert.DoesNotContain(found, s => s.Valid || s.Intact);
        Assert.NotNull(found[231].SignerCertificate);
        Assert.Null(found[232].SignerCertificate);
        Assert.Equal("S232", found[232].Name);
    }

    [Theory]
    [InlineData(1024, 256, true)]
    [InlineData(1024, 257, false)]
    [InlineData(3072, 256, true)]
    [InlineData(3073, 65, false)]
    [InlineData(3073, 64, true)]
    [InlineData(16384, 64, true)]
    [InlineData(16385, 17, false)]
    [InlineData(2048, 1, false)]
    public void RsaKeysWithLargeNumbers(int bits, int exponentBits, bool supported)
    {
        Assert.Equal(supported ? Changed : "the size of the signer's RSA key is not supported",
            Problem(RsaMessage(Odd(bits), Odd(exponentBits))));
    }

    [Fact]
    public void MessagesMadeToTakeLong()
    {
        var watch = Stopwatch.StartNew();
        byte[] arc = Repeat(new byte[] { 0x81 }, 127).Append((byte)1).ToArray();
        Assert.Equal(Unreadable + "not CMS signed data", Problem(Asn1.Seq(Asn1.Tlv(Asn1.Oid, arc))));
        byte[] arcs = Repeat(new byte[] { 0x81 }, 300_000).Append((byte)1).ToArray();
        Assert.Equal(Unreadable + "not an object identifier", Problem(Asn1.Seq(Asn1.Tlv(Asn1.Oid, arcs))));
        Assert.Equal(Unreadable + "an element has too many parts",
            Problem(Message(Repeat(new byte[] { 5, 0 }, 100_001), Array.Empty<byte>())));
        byte[] nested = Asn1.Octets(new byte[300_000]);
        for (int i = 0; i < 60; i++)
        {
            nested = Asn1.Seq(nested);
        }
        Assert.Equal(Unreadable + "expected tag 0x06, found 0x30", Problem(nested));
        Assert.Equal(Unreadable + "an element is missing", Problem(new byte[] { 0x30, 0 }));
        Assert.True(watch.Elapsed.TotalSeconds < 5);
    }

    [Fact]
    public void ByteRangesAndDatesThatGoOn()
    {
        string data = SignedFile(new byte[] { 0x30, 0 }, extra: "/M (D:20200102030405+" + new string('x', 5000) + "0530) ");
        Assert.Equal(new DateTimeOffset(2020, 1, 2, 3, 4, 5, TimeSpan.Zero), Signatures(data)[0].SigningTime);
        data = data[..data.IndexOf("/ByteRange", StringComparison.Ordinal)] + "/ByteRange [0 "
            + string.Concat(Enumerable.Repeat("7 ", 5000)) + "] " + data[data.IndexOf("/Contents", StringComparison.Ordinal)..];
        SignatureInfo sig = Signatures(data)[0];
        Assert.Equal(Enumerable.Repeat(7L, 99).Prepend(0L), sig.ByteRange);
        Assert.Equal("the byte range is not two parts that start at the beginning of the file", sig.Problem);
    }

    [Fact]
    public void ElementsAreReadWhenAskedFor()
    {
        Asn1.Node node = Asn1.Parse(Convert.FromHexString("3080040261622480040163040164000030030201050000FFFF"));
        Assert.Equal("3080040261622480040163040164000030030201050000", Convert.ToHexString(node.Raw));
        Assert.Equal("04026162248004016304016400003003020105", Convert.ToHexString(node.Content));
        Assert.Equal(3, node.Children().Count);
        Assert.Equal("ab"u8.ToArray(), node.Child(0).ToOctets());
        Assert.Equal("cd"u8.ToArray(), node.Child(1).ToOctets());
        Assert.Equal("24800401630401640000", Convert.ToHexString(node.Child(1).Raw));
        Assert.Equal(5, node.Child(2).Child(0, Asn1.Integer).ToBigInteger());
        Asn1.Node broken = Asn1.Parse(Convert.FromHexString("30050500040900")); // its second part ends outside it
        for (int i = 0; i < 2; i++)
        {
            Assert.Equal("the data ends inside an element", Assert.Throws<Asn1.Asn1Exception>(broken.Children).Message);
        }
    }

    [Fact]
    public void APrivateKeyIsNotUsedWithoutEnd()
    {
        CertificateKey key = CertificateKey.FromPem(Text("recipient-a-key.pem"),
            Text("recipient-a.pem"));
        CertificateInfo cert = key.Certificate;
        byte[] content = Repeat("x"u8.ToArray(), 24);
        byte[] made = Recipients.Envelope(new[] { cert }, content, false);

        // The envelope, with this many useless keys for the certificate before the real one.
        byte[] Envelope(int before)
        {
            Asn1.Node info = Asn1.Parse(made), enveloped = info.Child(1).Child(0);
            byte[] one = new byte[256];
            one[^1] = 1;
            byte[] useless = Asn1.Seq(Asn1.Int(0), Asn1.Seq(cert.IssuerRaw, cert.SerialRaw), Rsa, Asn1.Octets(one));
            return Asn1.Seq(info.Child(0).Raw, Asn1.Tlv(0xA0, Asn1.Seq(enveloped.Child(0).Raw,
                Asn1.Tlv(Asn1.Set, Asn1.Concat(Repeat(useless, before), enveloped.Child(1).Content)), enveloped.Child(2).Raw)));
        }

        Assert.Equal(content, key.OpenEnvelope(Envelope(63)));
        Assert.Null(key.OpenEnvelope(Envelope(64)));
        Assert.Equal(content, key.OpenEnvelopes(new[] { Envelope(40), Envelope(3) }));
        Assert.Null(key.OpenEnvelopes(new[] { new byte[] { 0x30, 0 }, Envelope(80), Envelope(0) }));
        Assert.Null(key.OpenEnvelope(Recipients.Envelope(new[] { cert }, new byte[5000], false)));
    }
}
