using System.Globalization;
using System.Text;
using Xunit;

namespace PdfLib.Tests;

/// <summary>ML-DSA and SLH-DSA (FIPS 204 and 205), SHA-3 and SHAKE.</summary>
public class PostQuantumTests
{
    private static readonly (Dictionary<string, byte[]> Items, Dictionary<string, TrustTests.Case> Cases) Shared =
        TrustTests.Read("post-quantum.txt");

    private static readonly DateTimeOffset Time = new(2025, 6, 1, 12, 0, 0, TimeSpan.Zero);

    private static List<string[]> Vectors(string kind) => File.ReadLines(TestUtil.TestData("post-quantum.txt"))
        .Where(line => line.StartsWith(kind + " ", StringComparison.Ordinal)).Select(line => line.Split(' ')).ToList();

    private static TheoryData<string> NamesOf(IEnumerable<string> names)
    {
        var data = new TheoryData<string>();
        foreach (string name in names)
        {
            data.Add(name);
        }
        return data;
    }

    public static TheoryData<string> CaseNames() => NamesOf(Shared.Cases.Keys);

    public static TheoryData<string> SignNames() => NamesOf(Vectors("sign").Select(v => v[1]));

    public static TheoryData<string> DocumentNames() => NamesOf(Vectors("document").Select(v => v[1]));

    private static byte[] Hex(string text) => text == "-" ? Array.Empty<byte>() : Convert.FromHexString(text);

    private static string Hex(byte[] data) => Convert.ToHexString(data).ToLowerInvariant();

    private static string Sha256(byte[] data) => Hex(Signer.Hash("SHA-256", data));

    private static PostQuantum.IScheme Scheme(string name) => PostQuantum.Schemes.Values.Single(s => s.Name == name);

    private static bool Verify(PostQuantum.IScheme p, byte[] publicKey, byte[] message, byte[] signature) =>
        p is MlDsa.Parameters ml ? MlDsa.VerifyInternal(ml, publicKey, message, signature)
            : SlhDsa.VerifyInternal((SlhDsa.Parameters)p, publicKey, message, signature);

    private static byte[] Signed(Signer signer, string? reason = null, Certification? certify = null)
    {
        var doc = new Document();
        doc.AddPage();
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        editor.Sign(signer, new SignatureOptions { Time = Time, Reason = reason, Certify = certify });
        return editor.ToBytes(incremental: true);
    }

    private static Signer SignerOf(string key, string certificate, string? digest = null) =>
        Signer.FromDer(Shared.Items[key], new[] { Shared.Items[certificate] }, digest);

    [Theory]
    [MemberData(nameof(CaseNames))]
    public void SharedCases(string name) => Assert.Equal(Shared.Cases[name].Expected,
        TrustTests.Describe(TrustTests.Check(Shared.Cases[name].Parts, Shared.Items)));

    [Fact]
    public void Digests()
    {
        List<string[]> found = Vectors("digest");
        Assert.Equal(50, found.Count);
        foreach (string[] v in found)
        {
            byte[] data = Hex(v[2]);
            int third = data.Length / 3;
            Assert.Equal(v[3], Hex(Signer.Hash(v[1], data[..third], data[third..])));
        }
    }

    [Fact]
    public void KeysOfNist()
    {
        List<string[]> found = Vectors("key");
        Assert.Equal(3, found.Count);
        foreach (string[] v in found)
        {
            var p = (MlDsa.Parameters)Scheme(v[1]);
            (byte[] publicKey, byte[] privateKey) = MlDsa.Generate(p, Hex(v[2]));
            Assert.Equal(v[3], Sha256(publicKey));
            Assert.Equal(v[4], Sha256(privateKey));
            Assert.Equal(publicKey, MlDsa.PublicKeyOf(p, privateKey));
        }
    }

    [Theory]
    [MemberData(nameof(SignNames))]
    public void SignaturesOfNist(string name)
    {
        string[] v = Vectors("sign").Single(found => found[1] == name);
        PostQuantum.IScheme p = Scheme(name);
        byte[] key = Hex(v[2]);
        byte[] data = Hex(v[3]);
        byte[] signature = p is MlDsa.Parameters ml ? MlDsa.SignInternal(ml, key, data, new byte[32])
            : SlhDsa.SignInternal((SlhDsa.Parameters)p, key, data, null);
        Assert.Equal(v[4], Sha256(signature));
        Assert.Equal(p.SignatureSize, signature.Length);
        byte[] publicKey = p is MlDsa.Parameters set ? MlDsa.PublicKeyOf(set, key) : key[(key.Length / 2)..];
        Assert.True(Verify(p, publicKey, data, signature));
        Assert.False(Verify(p, publicKey, data.Append((byte)0).ToArray(), signature));
        Assert.False(Verify(p, publicKey, data, signature.Append((byte)0).ToArray()));
        Assert.False(Verify(p, publicKey[..^1], data, signature));
        for (int i = 0; i < signature.Length; i += signature.Length / 9)
        {
            byte[] changed = (byte[])signature.Clone();
            changed[i] ^= 64;
            Assert.False(Verify(p, publicKey, data, changed), $"byte {i}");
        }
    }

    [Fact]
    public void SignaturesThatNistChanged()
    {
        List<string[]> found = Vectors("verify");
        Assert.Equal(5, found.Count);
        foreach (string[] v in found)
        {
            Assert.True(v[5] == "good" == Verify(Scheme(v[1]), Hex(v[2]), Hex(v[3]), Hex(v[4])), string.Join(' ', v[6..]));
        }
    }

    /// <summary>Another way to write the same hints would be another signature that is good (FIPS 204, D.3).</summary>
    [Fact]
    public void HintsAreWrittenInOneWay()
    {
        var p = (MlDsa.Parameters)Scheme("ML-DSA-44");
        (byte[] publicKey, byte[] privateKey) = MlDsa.Generate(p, new byte[32]);
        byte[] message = { (byte)'x' };
        byte[] signature = p.Sign(privateKey, message, new byte[32]);
        Assert.True(p.Verify(publicKey, message, signature));
        int hints = signature.Length - 84;
        int ends = signature.Length - 4;
        Assert.True(signature[ends] >= 2 && signature[ends + 3] < 80);
        byte[] Changed(params (int At, int Value)[] bytes)
        {
            byte[] changed = (byte[])signature.Clone();
            foreach (var (at, value) in bytes)
            {
                changed[at] = (byte)value;
            }
            return changed;
        }

        foreach (byte[] changed in new[]
        {
            Changed((hints, signature[hints + 1]), (hints + 1, signature[hints])), // not in order
            Changed((hints + 1, signature[hints])), // twice
            Changed((hints + 79, 1)), // unused
            Changed((ends, signature[ends + 1] + 1)), // ends before it begins
            Changed((ends + 3, 81)), // too many
        })
        {
            Assert.False(p.Verify(publicKey, message, changed));
        }
    }

    [Theory]
    [MemberData(nameof(DocumentNames))]
    public void TheSameDocumentFromEachLibrary(string name)
    {
        string[] v = Vectors("document").Single(found => found[1] == name);
        PostQuantum.PrivateKey key = PostQuantum.PrivateKey.FromDer(Shared.Items[v[2]]);
        byte[] data = Signed(Signer.External(new[] { Shared.Items[name] }, // without random bytes
            message => key.Scheme is SlhDsa.Parameters p
                ? SlhDsa.SignInternal(p, key.Data, new byte[2].Concat(message).ToArray(), null)
                : key.Scheme.Sign(key.Data, message, new byte[32])));
        Assert.Equal($"{v[3]} {v[4]}", $"{data.Length.ToString(CultureInfo.InvariantCulture)} {Sha256(data)}");
    }

    private static string DigestOf(string item, string? digest = null) =>
        Signer.External(new[] { Shared.Items[item] }, data => data, digest).Digest;

    [Fact]
    public void DigestOfTheSigner()
    {
        Assert.Equal("SHA-512", DigestOf("ml-dsa-44"));
        Assert.Equal("SHA-512", DigestOf("ml-dsa-87"));
        Assert.Equal("SHA-256", DigestOf("slh-dsa-sha2-128f"));
        Assert.Equal("SHAKE128", DigestOf("slh-dsa-shake-128f"));
        Assert.Equal("SHA-256", DigestOf("rsa"));
        Assert.Equal("SHA-384", DigestOf("ml-dsa-65", "sha384"));
        Assert.Equal("SHAKE256", DigestOf("ml-dsa-87", "shake-256"));
        Assert.Equal(new[] { "SHA-256", "SHA-512", "SHA-512", "SHAKE128", "SHAKE256", "SHAKE256" },
            SlhDsa.Sets.Where(p => p.Name.EndsWith('s')).Select(p => p.Digest));
        foreach (var (item, digest) in new[] { ("ml-dsa-65", "SHA-256"), ("ml-dsa-87", "SHA-384"), ("ml-dsa-65", "SHAKE128") })
        {
            Assert.Equal($"{digest} is too weak for a key of {item.ToUpperInvariant()}",
                Assert.Throws<ArgumentException>(() => DigestOf(item, digest)).Message);
        }
        Assert.Throws<ArgumentException>(() => DigestOf("rsa", "SHAKE256"));
        Assert.Throws<ArgumentException>(() => DigestOf("ml-dsa-44", "SHA3-256"));
    }

    [Theory]
    [InlineData("SHA-256")]
    [InlineData("SHA-384")]
    [InlineData("SHAKE128")]
    [InlineData("SHAKE256")]
    public void OtherDigests(string digest)
    {
        SignatureInfo info = new PdfReader(Signed(SignerOf("ml-dsa-44-seed", "ml-dsa-44", digest))).GetSignatures()[0];
        Assert.True(info.Valid);
        Assert.Equal(digest, info.Digest);
    }

    [Fact]
    public void SignaturesAreRandom()
    {
        Signer signer = SignerOf("ml-dsa-44-seed", "ml-dsa-44");
        byte[] first = Signed(signer);
        byte[] second = Signed(signer);
        Assert.Equal(first.Length, second.Length);
        Assert.NotEqual(first, second);
        Assert.True(new PdfReader(first).GetSignatures()[0].Valid);
        Assert.True(new PdfReader(second).GetSignatures()[0].Valid);
    }

    [Fact]
    public void ChangedDocuments()
    {
        byte[] data = Signed(SignerOf("ml-dsa-65-key", "ml-dsa-65"), reason: "Agreed");
        SignatureInfo info = new PdfReader(data).GetSignatures()[0];
        Assert.True(info.Valid && info.Intact && info.CoversDocument);
        Assert.Equal("Ann Example", info.Signer);
        byte[] changed = Encoding.Latin1.GetBytes(
            Encoding.Latin1.GetString(data).Replace("(Agreed)", "(Denied)", StringComparison.Ordinal));
        info = new PdfReader(changed).GetSignatures()[0];
        Assert.False(info.Intact);
        Assert.Equal("the document was changed after it was signed", info.Problem);
    }

    [Fact]
    public void CertifyingAndSigningTwice()
    {
        byte[] first = Signed(SignerOf("slh-dsa-sha2-128f-key", "slh-dsa-sha2-128f"), certify: Certification.FormFilling);
        var editor = new Editor(new PdfReader(first));
        editor.Sign(SignerOf("ml-dsa-44-seed", "ml-dsa-44"), new SignatureOptions { Time = Time });
        var reader = new PdfReader(editor.ToBytes(incremental: true));
        Assert.Equal(new[] { true, true }, reader.GetSignatures().Select(s => s.Valid));
        Assert.All(reader.ChangesSince(reader.GetSignatures()[0]), change => Assert.True(change.Allowed));
    }

    private static void Refused(string problem, byte[] key, string certificate) =>
        Assert.Equal("the private key does not belong to the first certificate" + (problem.Length == 0 ? "" : $" ({problem})"),
            Assert.Throws<ArgumentException>(() => Signer.FromDer(key, new[] { Shared.Items[certificate] })).Message);

    private static byte[] Pkcs8(string scheme, byte[] inner) =>
        Asn1.Seq(Asn1.Int(0), Asn1.Seq(Asn1.ObjectId(Scheme(scheme).Oid)), Asn1.Octets(inner));

    [Fact]
    public void BadPrivateKeys()
    {
        Refused("the private key is not consistent", Shared.Items["ml-dsa-44-inconsistent"], "ml-dsa-44");
        Refused("the private key is not the one that its seed makes", Shared.Items["ml-dsa-44-not-the-seeds"], "ml-dsa-44");
        Refused("", Shared.Items["ml-dsa-65-key"], "ml-dsa-44");
        Refused("", Shared.Items["slh-dsa-sha2-128f-key"], "ml-dsa-44");
        Refused("not an unencrypted PKCS #8 private key", Shared.Items["ml-dsa-44-seed"][..^1], "ml-dsa-44");
        Refused("not an unencrypted PKCS #8 private key", Array.Empty<byte>(), "ml-dsa-44");
        foreach (byte[] inner in new[]
        {
            Asn1.Tlv(0x80, new byte[31]), Asn1.Octets(new byte[2559]),
            Asn1.Seq(Asn1.Octets(new byte[33]), Asn1.Octets(new byte[2560])),
        })
        {
            Refused("the private key has a wrong size", Pkcs8("ML-DSA-44", inner), "ml-dsa-44");
        }
        Refused("the private key has a wrong size", Pkcs8("SLH-DSA-SHA2-128f", new byte[63]), "slh-dsa-sha2-128f");
        Refused("not an ML-DSA or SLH-DSA key",
            Asn1.Seq(Asn1.Int(0), Asn1.Seq(Asn1.ObjectId("1.2.3")), Asn1.Octets(Array.Empty<byte>())), "ml-dsa-44");
    }

    /// <summary>SLH-DSA keys have the root of their tree in them: the check of what was signed finds a wrong one.</summary>
    [Fact]
    public void PrivateKeyWithWrongRootSignsNothing()
    {
        var data = new byte[64];
        data[63] = 1;
        PostQuantum.PrivateKey key = PostQuantum.PrivateKey.FromDer(Pkcs8("SLH-DSA-SHA2-128f", data));
        Assert.Throws<InvalidOperationException>(() => key.Sign(new[] { (byte)'x' }));
    }

    [Fact]
    public void WhatCertificatesCannotDo()
    {
        Assert.Throws<ArgumentException>(() => DigestOf("odd-key"));
        Signer signer = Signer.External(new[] { Shared.Items["ml-dsa-44"] }, _ => new byte[2419]);
        Assert.Equal("RSA-PSS needs an RSA key", Assert.Throws<ArgumentException>(signer.WithPss).Message);
        Assert.Equal("the signature is 2419 bytes, not the 2420 of the key",
            Assert.Throws<ArgumentException>(() => Signed(signer)).Message);
    }

    [Fact]
    public void WorkIsCounted() => Assert.Equal(new long[] { 4100, 5500, 8100, 6358 },
        new[] { "ml-dsa-44", "ml-dsa-65", "ml-dsa-87", "slh-dsa-sha2-128f" }
            .Select(i => Signatures.KeyWork(CertificateInfo.FromDer(Shared.Items[i]))));
}
