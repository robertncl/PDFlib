using System.Globalization;
using Xunit;

namespace PdfLib.Tests;

public class TrustTests
{
    internal sealed record Case(Dictionary<string, string[]> Parts, string Expected);

    private static readonly (Dictionary<string, byte[]> Items, Dictionary<string, Case> Cases) Shared = Read("trust.txt");
    private static readonly Dictionary<string, byte[]> Items = Shared.Items;
    private static readonly Dictionary<string, Case> Cases = Shared.Cases;

    /// <summary>The items and cases of a file of shared cases.</summary>
    internal static (Dictionary<string, byte[]> Items, Dictionary<string, Case> Cases) Read(string file)
    {
        var items = new Dictionary<string, byte[]>();
        var cases = new Dictionary<string, Case>();
        string last = "";
        foreach (string line in File.ReadAllLines(TestUtil.TestData(file)))
        {
            if (line.StartsWith("item ", StringComparison.Ordinal))
            {
                string[] parts = line.Split(' ');
                items[parts[1]] = Convert.FromBase64String(parts[2]);
            }
            else if (line.StartsWith("case ", StringComparison.Ordinal))
            {
                string[] parts = line[5..].Split(" | ");
                last = parts[0];
                cases.Add(last, new Case(parts.Skip(1).Select(part => part.Split(' '))
                    .ToDictionary(words => words[0], words => words[1..]), ""));
            }
            else if (line.StartsWith("= ", StringComparison.Ordinal))
            {
                cases[last] = cases[last] with { Expected = line[2..] };
            }
        }
        return (items, cases);
    }

    public static TheoryData<string> Names()
    {
        var names = new TheoryData<string>();
        foreach (string name in Cases.Keys)
        {
            names.Add(name);
        }
        return names;
    }

    private static byte[] Signed(byte[] key, IEnumerable<byte[]> certificates)
    {
        var doc = new Document();
        doc.AddPage();
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        editor.Sign(Signer.FromDer(key, certificates));
        return editor.ToBytes(incremental: true);
    }

    internal static TrustInfo Check(Dictionary<string, string[]> parts, Dictionary<string, byte[]> items)
    {
        byte[][] Given(string part) => parts.TryGetValue(part, out string[]? names)
            ? names.Select(name => items[name]).ToArray() : Array.Empty<byte[]>();
        var reader = new PdfReader(parts.ContainsKey("file") ? Given("file")[0] : Signed(items[parts.TryGetValue("key", out string[]? key) ? key[0] : "key"], Given("sign")));
        int index = parts.TryGetValue("signature", out string[]? at) ? int.Parse(at[0], CultureInfo.InvariantCulture) : 0;
        return reader.CheckTrust(reader.GetSignatures()[index], new TrustOptions(Given("trust"))
        {
            Certificates = Given("with"),
            OcspResponses = Given("ocsp"),
            Crls = Given("crls"),
            AllowSha1 = parts.ContainsKey("sha1"),
            Time = DateTimeOffset.Parse(parts["time"][0], CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal),
        });
    }

    private static string Or(string? text) => string.IsNullOrEmpty(text) ? "-" : text;

    private static string Common(IEnumerable<CertificateInfo> certificates) =>
        Or(string.Join(", ", certificates.Select(c => c.CommonName)));

    internal static string Describe(TrustInfo t) => string.Join(" | ", t.Trusted ? "trusted" : "not trusted",
        Or(t.Problem), t.Time.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture), t.Proven ? "proven" : "-",
        Or(t.TimestampProblem), Common(t.Chain), t.Revocation.ToString().ToLowerInvariant(), Common(t.Unchecked));

    [Theory]
    [MemberData(nameof(Names))]
    public void SharedCases(string name) => Assert.Equal(Cases[name].Expected, Describe(Check(Cases[name].Parts, Items)));

    private static readonly DateTimeOffset Time = new(2025, 6, 2, 0, 0, 0, TimeSpan.Zero);

    private static TrustInfo OfSigner(TrustOptions options, params string[] certificates)
    {
        var reader = new PdfReader(Signed(Items["key"], certificates.Select(name => Items[name])));
        return reader.CheckTrust(reader.GetSignatures()[0], options);
    }

    [Fact]
    public void WaysToGiveCertificatesAndTimes()
    {
        Assert.Equal(74, Cases.Count);
        CertificateInfo root = CertificateInfo.FromDer(Items["root"]);
        Assert.Equal(new DateTimeOffset(2020, 1, 1, 0, 0, 0, TimeSpan.Zero), root.NotBefore);
        Assert.Equal(new DateTimeOffset(2060, 1, 1, 0, 0, 0, TimeSpan.Zero), root.NotAfter);
        string pem = $"-----BEGIN CERTIFICATE-----\n{Convert.ToBase64String(Items["root"])}\n-----END CERTIFICATE-----\n";
        TrustOptions trusted = TrustOptions.FromPem(pem);
        TrustInfo now = OfSigner(trusted, "signer", "ca");
        Assert.False(now.Trusted);
        Assert.Equal(TimeSpan.Zero, now.Time.Offset);
        Assert.True(OfSigner(new TrustOptions(new[] { Items["root"] }) { Time = Time }, "signer", "ca").Trusted);
        Assert.Throws<ArgumentException>(() => TrustOptions.FromPem(""));
    }

    [Fact]
    public void DamagedListsAndAnswersProveNothing()
    {
        var reader = new PdfReader(Signed(Items["key"], new[] { Items["signer"], Items["ca"] }));
        SignatureInfo signature = reader.GetSignatures()[0];
        foreach (string name in new[] { "crl", "crl-revoked", "ocsp", "ocsp-delegate" })
        {
            byte[] data = Items[name];
            for (int i = 35; i < data.Length; i += 7) // what is before is not signed
            {
                byte[] damaged = (byte[])data.Clone();
                damaged[i] ^= 1;
                byte[][] given = { damaged, data[..i] };
                bool list = name.StartsWith("crl", StringComparison.Ordinal);
                TrustInfo trust = reader.CheckTrust(signature, new TrustOptions(new[] { Items["ca"] })
                {
                    Time = Time,
                    Crls = list ? given : Array.Empty<byte[]>(),
                    OcspResponses = list ? Array.Empty<byte[]>() : given,
                });
                Assert.Equal(Revocation.Unknown, trust.Revocation);
                Assert.True(trust.Trusted);
            }
        }
    }

    [Fact]
    public void TooManyIssuers()
    {
        var imposters = Enumerable.Range(0, 1100)
            .Select(i => Items["imposter"][..^2].Concat(new[] { (byte)(i >> 8), (byte)i }).ToArray());
        TrustInfo trust = OfSigner(
            new TrustOptions(new[] { Items["root"] }) { Certificates = imposters, Time = Time }, "signer");
        Assert.Equal("the certificates take too long to check", trust.Problem);
    }
}
