using System.Numerics;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace PdfLib;

/// <summary>
/// What makes a signature: the signer's certificate (first), the certificates of its issuers, and
/// either the private key of the signer's certificate or a function that signs with it. The key is
/// RSA, EC on P-256, P-384 or P-521, ML-DSA (FIPS 204) or SLH-DSA (FIPS 205); the digest is SHA-256,
/// SHA-384 or SHA-512, and for the last two kinds of keys SHAKE128 or SHAKE256 too. Without one it is
/// SHA-256, or what the standards name for an ML-DSA or SLH-DSA key. ECDSA signatures made from a key
/// given here use the deterministic nonces of RFC 6979, so signing the same bytes twice gives the
/// same file. An RSA key signs with PKCS #1 v1.5, or with RSA-PSS (RFC 8017, 8.1)
/// after <see cref="WithPss"/> or if the certificate says its key is for that only; RSA-PSS takes a
/// random salt, so each signature is different. So are those of ML-DSA and SLH-DSA, which are large:
/// from 2,420 to 4,627 bytes, and from 7,856 to 49,856.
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
        ["SHA3-256"] = ("2.16.840.1.101.3.4.2.8", "2.16.840.1.101.3.4.3.14"),
        ["SHA3-384"] = ("2.16.840.1.101.3.4.2.9", "2.16.840.1.101.3.4.3.15"),
        ["SHA3-512"] = ("2.16.840.1.101.3.4.2.10", "2.16.840.1.101.3.4.3.16"),
        ["SHAKE128"] = ("2.16.840.1.101.3.4.2.11", ""),
        ["SHAKE256"] = ("2.16.840.1.101.3.4.2.12", ""),
    };

    private readonly Func<byte[], byte[]> _sign;
    private readonly int _size;

    private readonly Func<byte[], byte[]> _signPss; // the same, for RSA-PSS

    private Signer(IReadOnlyList<CertificateInfo> certificates, string? digest, Func<byte[], byte[]> sign,
        Func<byte[], byte[]>? signPss = null, bool pss = false)
    {
        if (certificates.Count == 0)
        {
            throw new ArgumentException("no certificate given");
        }
        Certificates = certificates.ToList();
        Digest = DigestFor(certificates, digest);
        CertificateInfo cert = Certificate;
        if (cert.RsaModulus is BigInteger modulus)
        {
            _size = (int)((modulus.GetBitLength() + 7) / 8);
            _sign = sign;
        }
        else if (cert.EcCurve is Ec.Curve curve)
        {
            _size = Ec.MaxSignatureSize(curve); // DER: the longest it can be
            _sign = data => sign(data) is byte[] signature ? Ec.NormalizeSignature(curve, signature) : null!;
        }
        else if (cert.PqKey is PostQuantum.PublicKey pq)
        {
            PostQuantum.CheckDigest(pq.Scheme, Digest);
            _size = pq.Scheme.SignatureSize;
            _sign = sign;
        }
        else
        {
            throw new ArgumentException("the certificate's key is not RSA, EC on P-256, P-384 or P-521, ML-DSA or SLH-DSA");
        }
        if (pss && cert.RsaModulus is null)
        {
            throw new ArgumentException("RSA-PSS needs an RSA key");
        }
        _signPss = signPss ?? sign;
        IsPss = pss || cert.PssOnly;
        if (IsPss)
        {
            Pss.Parameters p = Pss.Of(Digest);
            if (!Pss.Allowed(cert, p))
            {
                throw new ArgumentException($"the certificate does not let its key sign with {Digest}");
            }
            if ((cert.RsaModulus!.Value.GetBitLength() + 6) / 8 < 2 * p.Salt + 2)
            {
                throw new ArgumentException("the RSA key is too short for this digest");
            }
        }
    }

    /// <summary>
    /// This signer, making RSA-PSS signatures (RFC 8017, 8.1): MGF1 of the same digest, and a salt
    /// as long as the digest. The function of an <see cref="External"/> signer must then sign that way.
    /// </summary>
    /// <exception cref="ArgumentException">The key is not an RSA key, or too short for the digest.</exception>
    public Signer WithPss() => new(Certificates, Digest, _sign, _signPss, true);

    /// <summary>Whether signatures are RSA-PSS.</summary>
    public bool IsPss { get; }

    /// <summary>The signer's certificate.</summary>
    public CertificateInfo Certificate => Certificates[0];

    /// <summary>Every certificate the signature carries, the signer's first.</summary>
    public IReadOnlyList<CertificateInfo> Certificates { get; }

    /// <summary>The digest: SHA-256, SHA-384, SHA-512, SHAKE128 or SHAKE256.</summary>
    public string Digest { get; }

    /// <summary>
    /// A signer from PEM text: a private key (RSA in PKCS #1, EC in SEC 1, or any in unencrypted
    /// PKCS #8) and the certificates, the signer's first.
    /// </summary>
    public static Signer FromPem(string key, string certificates, string? digest = null)
    {
        byte[]? der = null;
        foreach (var (label, block) in Asn1.PemBlocks(key))
        {
            if (label is "PRIVATE KEY" or "RSA PRIVATE KEY" or "EC PRIVATE KEY")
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
    public static Signer FromDer(byte[] key, IEnumerable<byte[]> certificates, string? digest = null)
    {
        List<CertificateInfo> certs = Parse(certificates);
        if (certs.Count > 0 && certs[0].EcCurve is not null)
        {
            Ec.Key ec;
            try
            {
                ec = Ec.Key.FromDer(key);
            }
            catch (ArgumentException e)
            {
                throw new ArgumentException($"the private key does not belong to the first certificate ({e.Message})");
            }
            return WithEcKey(ec, certs, digest);
        }
        if (certs.Count > 0 && certs[0].PqKey is PostQuantum.PublicKey own)
        {
            PostQuantum.PrivateKey pq;
            try
            {
                pq = PostQuantum.PrivateKey.FromDer(key);
            }
            catch (ArgumentException e)
            {
                throw new ArgumentException($"the private key does not belong to the first certificate ({e.Message})");
            }
            if (pq.Scheme != own.Scheme || !pq.PublicKey.AsSpan().SequenceEqual(own.Data))
            {
                throw new ArgumentException("the private key does not belong to the first certificate");
            }
            return new Signer(certs, digest, pq.Sign);
        }
        return WithKey(RsaKey(key), certs, digest);
    }

    private static Signer WithEcKey(Ec.Key key, IReadOnlyList<CertificateInfo> certificates, string? digest)
    {
        string name = DigestFor(certificates, digest);
        CertificateInfo cert = certificates[0];
        if (!ReferenceEquals(key.Curve, cert.EcCurve) || key.PublicPoint() != cert.EcPoint)
        {
            throw new ArgumentException("the private key does not belong to the first certificate");
        }
        return new Signer(certificates, name, data => key.Sign(name, data));
    }

    /// <summary>
    /// A signer from a certificate that has its private key, RSA or EC (from a PKCS #12 file, say), and
    /// the certificates of its issuers. An EC key that can be exported signs with the nonces of RFC
    /// 6979; one that cannot (in a token, say) signs through .NET, with random nonces.
    /// </summary>
    public static Signer FromCertificate(X509Certificate2 certificate, IEnumerable<X509Certificate2>? chain = null,
        string? digest = null)
    {
        var ders = new List<byte[]> { certificate.RawData };
        ders.AddRange((chain ?? Array.Empty<X509Certificate2>()).Select(c => c.RawData));
        List<CertificateInfo> certs = Parse(ders);
        if (certificate.GetECDsaPrivateKey() is ECDsa ecdsa)
        {
            Ec.Curve curve = certs[0].EcCurve
                ?? throw new ArgumentException("the certificate's key is neither RSA nor EC on P-256, P-384 or P-521");
            byte[]? d = null;
            try
            {
                d = ecdsa.ExportParameters(true).D;
            }
            catch (CryptographicException)
            {
                // not exportable: sign through .NET
            }
            if (d is not null)
            {
                return WithEcKey(new Ec.Key(curve, new BigInteger(d, isUnsigned: true, isBigEndian: true)), certs, digest);
            }
            string name = DigestFor(certs, digest);
            var hash = new HashAlgorithmName(name.Replace("-", ""));
            return new Signer(certs, name,
                data => ecdsa.SignData(data, hash, DSASignatureFormat.Rfc3279DerSequence));
        }
        RSA key = certificate.GetRSAPrivateKey()
            ?? throw new ArgumentException("the certificate has no RSA or EC private key");
        return WithKey(key, certs, digest);
    }

    /// <summary>
    /// A signer whose key is elsewhere, such as in a hardware token: <paramref name="sign"/> gets
    /// the bytes to sign and returns their signature with <paramref name="digest"/> (it hashes them
    /// itself): RSA PKCS #1 v1.5 for an RSA certificate; for an EC certificate ECDSA, either DER or r
    /// and s side by side (as PKCS #11 gives it); for an ML-DSA or SLH-DSA certificate a signature of the
    /// bytes themselves ("pure", without a context). The certificates are DER-encoded, the signer's first.
    /// </summary>
    public static Signer External(IEnumerable<byte[]> certificates, Func<byte[], byte[]> sign, string? digest = null) =>
        new(Parse(certificates), digest, sign);

    private static Signer WithKey(RSA key, IReadOnlyList<CertificateInfo> certificates, string? digest)
    {
        string name = DigestFor(certificates, digest);
        var algorithm = new HashAlgorithmName(name.Replace("-", ""));
        var signer = new Signer(certificates, digest, data => key.SignData(data, algorithm, RSASignaturePadding.Pkcs1),
            data => key.SignData(data, algorithm, RSASignaturePadding.Pss));
        byte[] modulus = key.ExportParameters(false).Modulus!;
        if (new BigInteger(modulus, isUnsigned: true, isBigEndian: true) != signer.Certificate.RsaModulus)
        {
            throw new ArgumentException("the private key does not belong to the first certificate");
        }
        return signer;
    }

    private static List<CertificateInfo> Parse(IEnumerable<byte[]> certificates) =>
        certificates.Select(CertificateInfo.FromDer).ToList();

    internal static RSA RsaKey(byte[] der)
    {
        try
        {
            Asn1.Node node = Asn1.Parse(der);
            RSA rsa = RSA.Create();
            if (node.Child(1).Tag == Asn1.Sequence) // PKCS #8 PrivateKeyInfo (RFC 5208)
            {
                string kind = node.Child(1).Child(0, Asn1.Oid).ToOid();
                if (kind is not (CertificateInfo.Rsa or CertificateInfo.RsassaPss))
                {
                    throw new ArgumentException(
                        "the private key does not belong to the first certificate (not an RSA key)");
                }
                if (kind == CertificateInfo.RsassaPss) // the same key: read it as any other
                {
                    rsa.ImportRSAPrivateKey(node.Child(2).ToOctets(), out _);
                }
                else
                {
                    rsa.ImportPkcs8PrivateKey(node.Raw, out _);
                }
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

    /// <summary>The digest to sign with: what <paramref name="name"/> says, or what suits the first certificate's key.</summary>
    private static string DigestFor(IReadOnlyList<CertificateInfo> certificates, string? name)
    {
        PostQuantum.PublicKey? pq = certificates.Count > 0 ? certificates[0].PqKey : null;
        if (name is null)
        {
            return pq?.Scheme.Digest ?? "SHA-256";
        }
        string shake = name.ToUpperInvariant().Replace("-", "").Replace("_", "");
        return pq is not null && shake is ("SHAKE128" or "SHAKE256") ? shake : DigestName(name);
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

    internal static IncrementalHash CreateHash(string digest) =>
        IncrementalHash.CreateHash(new HashAlgorithmName(digest.Replace("-", "")));

    internal static byte[] Hash(string digest, params byte[][] parts)
    {
        if (Keccak.Named(digest) is Keccak keccak)
        {
            foreach (byte[] part in parts)
            {
                keccak.Update(part);
            }
            return keccak.Digest();
        }
        using IncrementalHash hash = CreateHash(digest);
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
    internal byte[] Cms(byte[] digestValue, byte[]? signature = null, TimestampAuthority? timestamp = null)
    {
        byte[] attributes = Attributes(digestValue);
        CertificateInfo cert = Certificate;
        if (signature is null)
        {
            signature = (IsPss ? _signPss : _sign)(attributes);
            int length = signature?.Length ?? 0;
            if (cert.EcCurve is null && length != _size)
            {
                throw new ArgumentException($"the signature is {length} bytes, not the {_size} of the key");
            }
            if (signature is null || length > _size)
            {
                throw new ArgumentException($"the signature is {length} bytes, more than the {_size} allowed");
            }
        }
        byte[] signatureAlgorithm = IsPss ? Pss.Algorithm(Digest) : cert.RsaModulus is not null
            ? Asn1.Seq(Asn1.ObjectId(CertificateInfo.Rsa), Asn1.Null())
            : cert.PqKey is not null ? Asn1.Seq(Asn1.ObjectId(cert.PqKey.Scheme.Oid))
            : Asn1.Seq(Asn1.ObjectId(Ec.EcdsaWith[Digest]));
        byte[] unsigned = Array.Empty<byte>();
        if (timestamp is not null) // the authority stamps the signature value (RFC 3161, appendix A)
        {
            byte[] token = timestamp.Stamp(signature);
            unsigned = Asn1.Tlv(0xA1, Asn1.Seq(Asn1.ObjectId(Signatures.SignatureTimeStamp), Asn1.SetOf(token)));
        }
        byte[] digestAlgorithm = Asn1.Seq(Asn1.ObjectId(Digests[Digest].Oid));
        byte[] signerInfo = Asn1.Seq(
            Asn1.Int(1),
            Asn1.Seq(cert.IssuerRaw, cert.SerialRaw),
            digestAlgorithm,
            Asn1.Tlv(0xA0, Asn1.Parse(attributes).Content), // [0] IMPLICIT: the SET's content
            signatureAlgorithm,
            Asn1.Octets(signature),
            unsigned);
        byte[] signedData = Asn1.Seq(
            Asn1.Int(1),
            Asn1.SetOf(digestAlgorithm),
            Asn1.Seq(Asn1.ObjectId(Data)),
            Asn1.Tlv(0xA0, Asn1.SortedContent(Certificates.Select(c => c.Der))),
            Asn1.SetOf(signerInfo));
        return Asn1.Seq(Asn1.ObjectId(SignedData), Asn1.Tlv(0xA0, signedData));
    }

    /// <summary>
    /// The largest size of the CMS message: it does not depend on the bytes signed (an ECDSA
    /// signature may be a few bytes shorter, and is padded).
    /// </summary>
    internal int ContentsSize(TimestampAuthority? timestamp = null) =>
        Cms(new byte[Hash(Digest).Length], new byte[_size]).Length + (timestamp is null ? 0 : timestamp.Size + 64);
}
