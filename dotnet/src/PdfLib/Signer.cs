using System.Numerics;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace PdfLib;

/// <summary>
/// What makes a signature: the signer's certificate (first), the certificates of its issuers, and
/// either the RSA private key of the signer's certificate or a function that signs with it. The
/// digest is SHA-256, SHA-384 or SHA-512.
/// </summary>
public sealed class Signer
{
    internal const string Data = "1.2.840.113549.1.7.1";
    internal const string SignedData = "1.2.840.113549.1.7.2";
    internal const string ContentType = "1.2.840.113549.1.9.3";
    internal const string MessageDigest = "1.2.840.113549.1.9.4";
    internal const string SigningCertificateV2 = "1.2.840.113549.1.9.16.2.47";

    /// <summary>Digest name -> (OID, OID of RSA with that digest).</summary>
    internal static readonly Dictionary<string, (string Oid, string RsaOid)> Digests = new()
    {
        ["SHA-1"] = ("1.3.14.3.2.26", "1.2.840.113549.1.1.5"),
        ["SHA-256"] = ("2.16.840.1.101.3.4.2.1", "1.2.840.113549.1.1.11"),
        ["SHA-384"] = ("2.16.840.1.101.3.4.2.2", "1.2.840.113549.1.1.12"),
        ["SHA-512"] = ("2.16.840.1.101.3.4.2.3", "1.2.840.113549.1.1.13"),
    };

    private readonly Func<byte[], byte[]> _sign;
    private readonly int _size;

    private Signer(IReadOnlyList<CertificateInfo> certificates, string digest, Func<byte[], byte[]> sign)
    {
        if (certificates.Count == 0)
        {
            throw new ArgumentException("no certificate given");
        }
        Certificates = certificates.ToList();
        Digest = DigestName(digest);
        if (Certificate.RsaModulus is not BigInteger modulus)
        {
            throw new ArgumentException("only RSA keys can sign for now");
        }
        _size = (int)((modulus.GetBitLength() + 7) / 8);
        _sign = sign;
    }

    /// <summary>The signer's certificate.</summary>
    public CertificateInfo Certificate => Certificates[0];

    /// <summary>Every certificate the signature carries, the signer's first.</summary>
    public IReadOnlyList<CertificateInfo> Certificates { get; }

    /// <summary>The digest: SHA-256, SHA-384 or SHA-512.</summary>
    public string Digest { get; }

    /// <summary>
    /// A signer from PEM text: an RSA private key (PKCS #1 or unencrypted PKCS #8) and the
    /// certificates, the signer's first.
    /// </summary>
    public static Signer FromPem(string key, string certificates, string digest = "SHA-256")
    {
        byte[]? der = null;
        foreach (var (label, block) in Asn1.PemBlocks(key))
        {
            if (label is "PRIVATE KEY" or "RSA PRIVATE KEY")
            {
                der = block;
                break;
            }
            if (label == "ENCRYPTED PRIVATE KEY")
            {
                throw new ArgumentException("the private key is encrypted: decrypt it first, for example with "
                    + "'openssl pkey -in key.pem -out plain.pem'");
            }
        }
        if (der is null)
        {
            throw new ArgumentException("no private key in the PEM text");
        }
        var certs = Asn1.PemBlocks(certificates).Where(b => b.Label is "CERTIFICATE" or "X509 CERTIFICATE")
            .Select(b => b.Der).ToList();
        return FromDer(der, certs, digest);
    }

    /// <summary>A signer from DER: the private key and the certificates, the signer's first.</summary>
    public static Signer FromDer(byte[] key, IEnumerable<byte[]> certificates, string digest = "SHA-256") =>
        WithKey(RsaKey(key), Parse(certificates), digest);

    /// <summary>
    /// A signer from a certificate that has its RSA private key (from a PKCS #12 file, say), and the
    /// certificates of its issuers.
    /// </summary>
    public static Signer FromCertificate(X509Certificate2 certificate, IEnumerable<X509Certificate2>? chain = null,
        string digest = "SHA-256")
    {
        RSA key = certificate.GetRSAPrivateKey()
            ?? throw new ArgumentException("the certificate has no RSA private key");
        var ders = new List<byte[]> { certificate.RawData };
        ders.AddRange((chain ?? Array.Empty<X509Certificate2>()).Select(c => c.RawData));
        return WithKey(key, Parse(ders), digest);
    }

    /// <summary>
    /// A signer whose key is elsewhere, such as in a hardware token: <paramref name="sign"/> gets
    /// the bytes to sign and returns their RSA PKCS #1 v1.5 signature with <paramref name="digest"/>
    /// (it hashes them itself). The certificates are DER-encoded, the signer's first.
    /// </summary>
    public static Signer External(IEnumerable<byte[]> certificates, Func<byte[], byte[]> sign, string digest = "SHA-256") =>
        new(Parse(certificates), digest, sign);

    private static Signer WithKey(RSA key, IReadOnlyList<CertificateInfo> certificates, string digest)
    {
        string name = DigestName(digest);
        var algorithm = new HashAlgorithmName(name.Replace("-", ""));
        var signer = new Signer(certificates, digest, data => key.SignData(data, algorithm, RSASignaturePadding.Pkcs1));
        byte[] modulus = key.ExportParameters(false).Modulus!;
        if (new BigInteger(modulus, isUnsigned: true, isBigEndian: true) != signer.Certificate.RsaModulus)
        {
            throw new ArgumentException("the private key does not belong to the first certificate");
        }
        return signer;
    }

    private static List<CertificateInfo> Parse(IEnumerable<byte[]> certificates) =>
        certificates.Select(CertificateInfo.FromDer).ToList();

    private static RSA RsaKey(byte[] der)
    {
        try
        {
            Asn1.Node node = Asn1.Parse(der);
            RSA rsa = RSA.Create();
            if (node.Child(1).Tag == Asn1.Sequence) // PKCS #8 PrivateKeyInfo (RFC 5208)
            {
                if (node.Child(1).Child(0, Asn1.Oid).ToOid() != CertificateInfo.Rsa)
                {
                    throw new ArgumentException("only RSA keys can sign for now");
                }
                rsa.ImportPkcs8PrivateKey(node.Raw, out _);
            }
            else // PKCS #1 RSAPrivateKey
            {
                rsa.ImportRSAPrivateKey(node.Raw, out _);
            }
            return rsa;
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or CryptographicException)
        {
            throw new ArgumentException("not an RSA private key (PKCS #1 or unencrypted PKCS #8)");
        }
    }

    internal static string DigestName(string name)
    {
        string key = name.ToUpperInvariant().Replace('_', '-');
        if (!key.StartsWith("SHA-", StringComparison.Ordinal))
        {
            int at = key.IndexOf("SHA", StringComparison.Ordinal);
            if (at >= 0)
            {
                key = key[..at] + "SHA-" + key[(at + 3)..];
            }
        }
        if (key is not ("SHA-256" or "SHA-384" or "SHA-512"))
        {
            throw new ArgumentException($"the digest is SHA-256, SHA-384 or SHA-512, not '{name}'");
        }
        return key;
    }

    internal static byte[] Hash(string digest, params byte[][] parts)
    {
        using IncrementalHash hash = IncrementalHash.CreateHash(new HashAlgorithmName(digest.Replace("-", "")));
        foreach (byte[] part in parts)
        {
            hash.AppendData(part);
        }
        return hash.GetHashAndReset();
    }

    /// <summary>The signed attributes, as the SET that is signed (RFC 5652, 5.4).</summary>
    internal byte[] Attributes(byte[] digestValue)
    {
        CertificateInfo cert = Certificate;
        byte[] algorithm = Digest == "SHA-256" ? Array.Empty<byte>() : Asn1.Seq(Asn1.ObjectId(Digests[Digest].Oid));
        byte[] issuerSerial = Asn1.Seq(Asn1.Seq(Asn1.Tlv(0xA4, cert.IssuerRaw)), cert.SerialRaw);
        byte[] essCertId = Asn1.Seq(algorithm, Asn1.Octets(Hash(Digest, cert.Der)), issuerSerial);
        return Asn1.SetOf(
            Asn1.Seq(Asn1.ObjectId(ContentType), Asn1.SetOf(Asn1.ObjectId(Data))),
            Asn1.Seq(Asn1.ObjectId(MessageDigest), Asn1.SetOf(Asn1.Octets(digestValue))),
            Asn1.Seq(Asn1.ObjectId(SigningCertificateV2), Asn1.SetOf(Asn1.Seq(Asn1.Seq(essCertId)))));
    }

    /// <summary>
    /// The CMS SignedData of a detached signature; without <paramref name="signature"/>, signs the
    /// attributes (with one, only builds the message, to learn its size).
    /// </summary>
    internal byte[] Cms(byte[] digestValue, byte[]? signature = null)
    {
        byte[] attributes = Attributes(digestValue);
        if (signature is null)
        {
            signature = _sign(attributes);
            if (signature is null || signature.Length != _size)
            {
                throw new ArgumentException(
                    $"the signature is {signature?.Length ?? 0} bytes, not the {_size} of the key");
            }
        }
        CertificateInfo cert = Certificate;
        byte[] digestAlgorithm = Asn1.Seq(Asn1.ObjectId(Digests[Digest].Oid));
        byte[] signerInfo = Asn1.Seq(
            Asn1.Int(1),
            Asn1.Seq(cert.IssuerRaw, cert.SerialRaw),
            digestAlgorithm,
            Asn1.Tlv(0xA0, Asn1.Parse(attributes).Content), // [0] IMPLICIT: the SET's content
            Asn1.Seq(Asn1.ObjectId(CertificateInfo.Rsa), Asn1.Null()),
            Asn1.Octets(signature));
        byte[] signedData = Asn1.Seq(
            Asn1.Int(1),
            Asn1.SetOf(digestAlgorithm),
            Asn1.Seq(Asn1.ObjectId(Data)),
            Asn1.Tlv(0xA0, Asn1.SortedContent(Certificates.Select(c => c.Der))),
            Asn1.SetOf(signerInfo));
        return Asn1.Seq(Asn1.ObjectId(SignedData), Asn1.Tlv(0xA0, signedData));
    }

    /// <summary>The size of the CMS message: it does not depend on the bytes signed.</summary>
    internal int ContentsSize() => Cms(new byte[Hash(Digest).Length], new byte[_size]).Length;
}
