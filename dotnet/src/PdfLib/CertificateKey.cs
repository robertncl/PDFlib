using System.Numerics;
using System.Security.Cryptography;

namespace PdfLib;

/// <summary>
/// A private key and its certificate, to open documents encrypted for that certificate (the
/// public-key security handler, ISO 32000-2, 7.6.5): <c>new PdfReader(data, key)</c>. The key is
/// an RSA private key (PKCS #1 or unencrypted PKCS #8) or an EC one on P-256, P-384 or P-521 (SEC 1
/// or unencrypted PKCS #8).
/// </summary>
public sealed class CertificateKey
{
    /// <summary>How often a document can have the private key used: once is enough, but any file can name a certificate.</summary>
    private const int MaxTries = 64;
    private const int MaxContent = 4096; // bytes in an envelope, which holds 24 and padding

    private readonly RSA? _key;
    private readonly Ec.Key? _ec;

    private CertificateKey(RSA key, CertificateInfo certificate)
    {
        RSAParameters parameters = key.ExportParameters(false);
        if (new BigInteger(parameters.Modulus, isUnsigned: true, isBigEndian: true) != certificate.RsaModulus
            || new BigInteger(parameters.Exponent, isUnsigned: true, isBigEndian: true) != certificate.RsaExponent)
        {
            throw new ArgumentException("the private key does not belong to the certificate");
        }
        _key = key;
        Certificate = certificate;
    }

    private CertificateKey(Ec.Key ec, CertificateInfo certificate)
    {
        if (!ReferenceEquals(ec.Curve, certificate.EcCurve) || ec.PublicPoint() != certificate.EcPoint)
        {
            throw new ArgumentException("the private key does not belong to the certificate");
        }
        _ec = ec;
        Certificate = certificate;
    }

    /// <summary>The certificate.</summary>
    public CertificateInfo Certificate { get; }

    /// <summary>From PEM text: the private key, and the certificate (the first in the text).</summary>
    public static CertificateKey FromPem(string key, string certificate)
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
        foreach (var (label, block) in Asn1.PemBlocks(certificate))
        {
            if (label is "CERTIFICATE" or "X509 CERTIFICATE")
            {
                return FromDer(der, CertificateInfo.FromDer(block));
            }
        }
        throw new ArgumentException("no certificate given");
    }

    /// <summary>From DER: the private key and its certificate.</summary>
    public static CertificateKey FromDer(byte[] key, CertificateInfo certificate)
    {
        if (certificate.EcCurve is null)
        {
            return new CertificateKey(Signer.RsaKey(key), certificate);
        }
        Ec.Key ec;
        try
        {
            ec = Ec.Key.FromDer(key);
        }
        catch (ArgumentException e)
        {
            throw new ArgumentException($"the private key does not belong to the certificate ({e.Message})");
        }
        return new CertificateKey(ec, certificate);
    }

    /// <inheritdoc/>
    public override string ToString() => $"CertificateKey[{Certificate.Subject}]";

    /// <summary>Whether a RecipientIdentifier names this key's certificate.</summary>
    private bool IsFor(Asn1.Node rid)
    {
        if (rid.Tag == Asn1.Sequence) // issuerAndSerialNumber
        {
            return rid.Child(0).Raw.AsSpan().SequenceEqual(Certificate.IssuerRaw)
                && rid.Child(1).Raw.AsSpan().SequenceEqual(Certificate.SerialRaw);
        }
        if (rid.Tag == 0xA0) // [0] RecipientKeyIdentifier, for key agreement
        {
            return Certificate.KeyId is not null && rid.Child(0).ToOctets().AsSpan().SequenceEqual(Certificate.KeyId);
        }
        return rid.Tag == 0x80 && Certificate.KeyId is not null && rid.Content.AsSpan().SequenceEqual(Certificate.KeyId);
    }

    /// <summary>RSAES-PKCS1-v1_5 decryption (RFC 8017, 7.2.2); null if the data was not encrypted for this key.</summary>
    private byte[]? Decrypt(byte[] data)
    {
        try
        {
            return _key!.Decrypt(data, RSAEncryptionPadding.Pkcs1);
        }
        catch (CryptographicException)
        {
            return null;
        }
    }

    /// <summary>
    /// RSAES-OAEP decryption (RFC 8017, 7.1.2) with the parameters of RFC 4055, 4.1; null as above.
    /// The platform does it if one digest is used for all and there is no label.
    /// </summary>
    private byte[]? OaepDecrypt(Asn1.Node algorithm, byte[] data)
    {
        string? digest = "SHA-1";
        string? mask = "SHA-1";
        byte[] label = Array.Empty<byte>();
        List<Asn1.Node> given = algorithm.Children();
        foreach (Asn1.Node part in given.Count > 1 ? given[1].Children() : new List<Asn1.Node>())
        {
            Asn1.Node inner = part.Child(0, Asn1.Sequence);
            string kind = inner.Child(0, Asn1.Oid).ToOid();
            if (part.Tag == 0xA0)
            {
                digest = Signatures.DigestByOid(kind);
            }
            else if (part.Tag == 0xA1 && kind == Pss.Mgf1Oid)
            {
                mask = Signatures.DigestByOid(inner.Child(1, Asn1.Sequence).Child(0, Asn1.Oid).ToOid());
            }
            else if (part.Tag == 0xA2 && kind == "1.2.840.113549.1.1.9") // pSpecified
            {
                label = inner.Child(1).ToOctets();
            }
            else
            {
                return null;
            }
        }
        if (digest is null || mask is null)
        {
            return null;
        }
        if (digest == mask && label.Length == 0 && digest.StartsWith("SHA-", StringComparison.Ordinal))
        {
            try
            {
                return _key!.Decrypt(data, RSAEncryptionPadding.CreateOaep(new HashAlgorithmName(digest.Replace("-", ""))));
            }
            catch (CryptographicException)
            {
                return null;
            }
        }
        byte[] empty = Signer.Hash(digest, label);
        int size = empty.Length;
        if (Raw(data) is not byte[] em || em.Length < 2 * size + 2)
        {
            return null;
        }
        byte[] db = em[(1 + size)..];
        byte[] seed = Xor(em[1..(1 + size)], Pss.Mgf1(mask, db, size));
        db = Xor(db, Pss.Mgf1(mask, seed, db.Length));
        int one = Array.FindIndex(db, size, b => b != 0);
        return em[0] == 0 && db.AsSpan(0, size).SequenceEqual(empty) && one >= 0 && db[one] == 1 ? db[(one + 1)..] : null;
    }

    private static byte[] Xor(byte[] a, byte[] b) => a.Zip(b, (x, y) => (byte)(x ^ y)).ToArray();

    /// <summary>The encoded message in <paramref name="data"/>, blinded against timing; null if it is not of the key's size.</summary>
    private byte[]? Raw(byte[] data)
    {
        RSAParameters k = _key!.ExportParameters(true);
        static BigInteger Int(byte[] b) => new(b, isUnsigned: true, isBigEndian: true);
        BigInteger n = Int(k.Modulus!), e = Int(k.Exponent!), p = Int(k.P!), q = Int(k.Q!);
        BigInteger c = Int(data);
        if (data.Length != k.Modulus!.Length || c >= n)
        {
            return null;
        }
        BigInteger r;
        do
        {
            r = Int(RandomNumberGenerator.GetBytes(data.Length)) % n;
        }
        while (!BigInteger.GreatestCommonDivisor(r, n).IsOne);
        BigInteger blinded = c * BigInteger.ModPow(r, e, n) % n;
        BigInteger m1 = BigInteger.ModPow(blinded, Int(k.DP!), p), m2 = BigInteger.ModPow(blinded, Int(k.DQ!), q);
        BigInteger h = Int(k.InverseQ!) * ((m1 - m2) % p) % p;
        BigInteger m = (m2 + (h.Sign < 0 ? h + p : h) * q) * Inverse(r, n) % n;
        byte[] raw = m.ToByteArray(isUnsigned: true, isBigEndian: true);
        var em = new byte[data.Length];
        raw.CopyTo(em, em.Length - raw.Length);
        return em;
    }

    private static BigInteger Inverse(BigInteger a, BigInteger n)
    {
        BigInteger r0 = n, r1 = a, t0 = 0, t1 = 1;
        while (!r1.IsZero)
        {
            BigInteger q = r0 / r1;
            (r0, r1) = (r1, r0 - q * r1);
            (t0, t1) = (t1, t0 - q * t1);
        }
        return t0.Sign < 0 ? t0 + n : t0;
    }

    /// <summary>The envelope's key as a RecipientInfo has it for this key; null if it is for others.</summary>
    private byte[]? EncryptedKey(Asn1.Node recipient)
    {
        if (_ec is null) // KeyTransRecipientInfo
        {
            return recipient.Tag == Asn1.Sequence && IsFor(recipient.Child(1)) ? recipient.Child(3).ToOctets() : null;
        }
        return recipient.Tag != 0xA1 ? null // [1] KeyAgreeRecipientInfo
            : recipient.Children()[^1].Children().FirstOrDefault(item => IsFor(item.Child(0)))?.Child(1).ToOctets();
    }

    /// <summary>The envelope's key, decrypted; null if it was made in a way that is not supported.</summary>
    private byte[]? ContentKey(Asn1.Node recipient, byte[] encrypted)
    {
        if (_ec is null)
        {
            Asn1.Node transport = recipient.Child(2, Asn1.Sequence);
            return transport.Child(0, Asn1.Oid).ToOid() switch
            {
                CertificateInfo.Rsa => Decrypt(encrypted),
                Recipients.RsaesOaep => OaepDecrypt(transport, encrypted),
                _ => null,
            };
        }
        List<Asn1.Node> parts = recipient.Children();
        byte[]? material = parts[2].Tag == 0xA1 ? parts[2].Child(0).ToOctets() : null; // [1]
        Asn1.Node algorithm = parts[^2];
        string? digest = Recipients.Ecdh.GetValueOrDefault(algorithm.Child(0, Asn1.Oid).ToOid());
        Asn1.Node wrap = algorithm.Child(1, Asn1.Sequence);
        int size = Recipients.AesWrap.GetValueOrDefault(wrap.Child(0, Asn1.Oid).ToOid());
        Asn1.Node originator = parts[1].Child(0);
        if (digest is null || size == 0 || originator.Tag != 0xA1) // [1] OriginatorPublicKey
        {
            return null;
        }
        byte[] bits = originator.Child(1, Asn1.BitString).Content;
        Ec.Point point;
        try
        {
            point = Ec.DecodePoint(_ec.Curve, bits.Skip(1).ToArray());
        }
        catch (ArgumentException)
        {
            return null;
        }
        byte[] shared = Ec.SharedSecret(_ec.Curve, _ec.D, point);
        return Recipients.Unwrap(Recipients.AgreedKey(digest, shared, wrap.Raw, material, size), encrypted);
    }

    /// <summary>
    /// The contents of the first of these CMS EnvelopedData that was made for this key, and holds a seed and
    /// permissions; null if there is none.
    /// </summary>
    internal byte[]? OpenEnvelopes(IEnumerable<byte[]> envelopes)
    {
        int tries = MaxTries;
        foreach (byte[] der in envelopes)
        {
            if (OpenEnvelope(der, ref tries) is { Length: >= 24 } content)
            {
                return content;
            }
        }
        return null;
    }

    /// <summary>The contents of a CMS EnvelopedData (RFC 5652, 6), if it was made for this key; null if not.</summary>
    internal byte[]? OpenEnvelope(byte[] der)
    {
        int tries = MaxTries;
        return OpenEnvelope(der, ref tries);
    }

    /// <summary>The same; <paramref name="tries"/> is how often the private key may still be used.</summary>
    private byte[]? OpenEnvelope(byte[] der, ref int tries)
    {
        byte[]? contentKey = null;
        int size;
        byte[] iv, data;
        try
        {
            Asn1.Node info = Asn1.Parse(der);
            if (info.Child(0, Asn1.Oid).ToOid() != Recipients.EnvelopedData)
            {
                return null;
            }
            List<Asn1.Node> parts = info.Child(1, 0xA0).Child(0, Asn1.Sequence).Children();
            int i = parts[1].Tag == 0xA0 ? 2 : 1; // [0] originatorInfo
            foreach (Asn1.Node recipient in parts[i].Children())
            {
                if (EncryptedKey(recipient) is not byte[] encrypted)
                {
                    continue;
                }
                if (tries == 0)
                {
                    return null;
                }
                tries--;
                contentKey = ContentKey(recipient, encrypted);
                if (contentKey is not null)
                {
                    break;
                }
            }
            if (contentKey is null)
            {
                return null;
            }
            Asn1.Node content = parts[i + 1];
            Asn1.Node algorithm = content.Child(1, Asn1.Sequence);
            size = Recipients.AesCbc.GetValueOrDefault(algorithm.Child(0, Asn1.Oid).ToOid());
            iv = algorithm.Child(1).ToOctets();
            Asn1.Node body = content.Child(2);
            data = body.Tag == 0x80 ? body.Content : body.Children().SelectMany(kid => kid.ToOctets()).ToArray();
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
        {
            return null;
        }
        if (size == 0 || contentKey.Length != size || iv.Length != 16 || data.Length is 0 or > MaxContent
            || data.Length % 16 != 0)
        {
            return null;
        }
        byte[] plain = SecurityHandler.CbcDecrypt(contentKey, iv, data);
        int pad = plain[^1];
        if (pad is < 1 or > 16 || plain[^pad..].Any(b => b != pad))
        {
            return null;
        }
        return plain[..^pad];
    }
}

/// <summary>
/// Encryption for certificates: the public-key security handler (ISO 32000-2, 7.6.5),
/// Adobe.PubSec with SubFilter adbe.pkcs7.s5. The file key is the SHA-256 of a random seed and of
/// the "recipients": CMS EnvelopedData objects (RFC 5652, 6), each of which carries the seed and
/// the permissions of its recipients. Its contents are encrypted with AES-256-CBC; reading also
/// takes AES-128 and AES-192.
/// </summary>
/// <remarks>
/// The envelope's key is encrypted for each recipient by what its certificate has: an RSA key takes
/// it with RSAES-PKCS1-v1_5 or RSAES-OAEP (RFC 8017); an EC key agrees on a key to wrap it with
/// (ECDH with a one-time key, RFC 5753, and AES key wrap, RFC 3394).
/// </remarks>
internal static class Recipients
{
    internal const string Data = "1.2.840.113549.1.7.1";
    internal const string EnvelopedData = "1.2.840.113549.1.7.3";
    internal const string Aes256Cbc = "2.16.840.1.101.3.4.1.42";

    internal static readonly Dictionary<string, int> AesCbc = new()
    {
        ["2.16.840.1.101.3.4.1.2"] = 16, ["2.16.840.1.101.3.4.1.22"] = 24, ["2.16.840.1.101.3.4.1.42"] = 32,
    };

    internal const string RsaesOaep = "1.2.840.113549.1.1.7";
    private const string Aes256Wrap = "2.16.840.1.101.3.4.1.45";

    internal static readonly Dictionary<string, int> AesWrap = new()
    {
        ["2.16.840.1.101.3.4.1.5"] = 16, ["2.16.840.1.101.3.4.1.25"] = 24, [Aes256Wrap] = 32,
    };

    /// <summary>The key agreement of each digest (RFC 5753, 7.1.4), and the one with cofactor, the same on these curves.</summary>
    internal static readonly Dictionary<string, string> Ecdh = new()
    {
        ["1.3.133.16.840.63.0.2"] = "SHA-1", ["1.3.132.1.11.1"] = "SHA-256", ["1.3.132.1.11.2"] = "SHA-384",
        ["1.3.132.1.11.3"] = "SHA-512", ["1.3.133.16.840.63.0.3"] = "SHA-1", ["1.3.132.1.14.1"] = "SHA-256",
        ["1.3.132.1.14.2"] = "SHA-384", ["1.3.132.1.14.3"] = "SHA-512",
    };

    /// <summary>
    /// The key-wrapping key (RFC 5753, 7.2): the X9.63 KDF of the shared secret and of how it is
    /// used. <paramref name="wrap"/> is the key wrap's AlgorithmIdentifier.
    /// </summary>
    internal static byte[] AgreedKey(string digest, byte[] shared, byte[] wrap, byte[]? material, int size)
    {
        byte[] info = Asn1.Seq(wrap, material is null ? Array.Empty<byte>() : Asn1.Tlv(0xA0, Asn1.Octets(material)),
            Asn1.Tlv(0xA2, Asn1.Octets(new byte[] { 0, 0, (byte)(size * 8 >> 8), (byte)(size * 8) })));
        var output = new List<byte>();
        for (byte counter = 1; output.Count < size; counter++)
        {
            output.AddRange(Signer.Hash(digest, shared, new byte[] { 0, 0, 0, counter }, info));
        }
        return output.Take(size).ToArray();
    }

    /// <summary>AES key wrap (RFC 3394, 2.2.1).</summary>
    internal static byte[] Wrap(byte[] key, byte[] data)
    {
        byte[] output = Asn1.Concat(new byte[8], data);
        byte[] block = Enumerable.Repeat((byte)0xA6, 16).ToArray();
        int n = data.Length / 8;
        for (int t = 0; t < 6 * n; t++)
        {
            int at = 8 + t % n * 8;
            Array.Copy(output, at, block, 8, 8);
            block = SecurityHandler.CbcEncrypt(key, new byte[16], block);
            block[7] ^= (byte)(t + 1); // at most 24
            Array.Copy(block, 8, output, at, 8);
        }
        Array.Copy(block, output, 8);
        return output;
    }

    /// <summary>The inverse (2.2.2); null if <paramref name="data"/> was not wrapped with <paramref name="key"/>.</summary>
    internal static byte[]? Unwrap(byte[] key, byte[] data)
    {
        if (data.Length is not (24 or 32 or 40)) // an AES key and 8 bytes
        {
            return null;
        }
        byte[] output = (byte[])data.Clone();
        byte[] block = data[..16];
        int n = data.Length / 8 - 1;
        for (int t = 6 * n - 1; t >= 0; t--)
        {
            int at = 8 + t % n * 8;
            Array.Copy(output, at, block, 8, 8);
            block[7] ^= (byte)(t + 1);
            block = SecurityHandler.CbcDecrypt(key, new byte[16], block);
            Array.Copy(block, 8, output, at, 8);
        }
        return block.Take(8).All(b => b == 0xA6) ? output[8..] : null;
    }

    /// <summary>RSAES-OAEP encryption (RFC 8017, 7.1.1) with SHA-256 and no label.</summary>
    private static byte[] OaepEncrypt(CertificateInfo cert, byte[] message)
    {
        int size = (int)((cert.RsaModulus!.Value.GetBitLength() + 7) / 8);
        if (size < message.Length + 66)
        {
            throw new ArgumentException($"the RSA key of '{cert.Subject}' is too short for OAEP");
        }
        byte[] seed = SecurityHandler.RandomBytes(32);
        byte[] db = Asn1.Concat(Signer.Hash("SHA-256"), new byte[size - message.Length - 66], new byte[] { 1 }, message);
        byte[] masked = db.Zip(Pss.Mgf1("SHA-256", seed, db.Length), (a, b) => (byte)(a ^ b)).ToArray();
        byte[] maskedSeed = seed.Zip(Pss.Mgf1("SHA-256", masked, seed.Length), (a, b) => (byte)(a ^ b)).ToArray();
        return RsaPublic(cert, Asn1.Concat(new byte[1], maskedSeed, masked));
    }

    /// <summary>A RecipientInfo (RFC 5652, 6.2) that gives <paramref name="key"/> to <paramref name="cert"/>.</summary>
    private static byte[] Recipient(CertificateInfo cert, byte[] key, bool oaep)
    {
        byte[] name = Asn1.Seq(cert.IssuerRaw, cert.SerialRaw);
        if (cert.EcCurve is not Ec.Curve curve)
        {
            byte[] sha256 = Asn1.Seq(Asn1.ObjectId(Signer.Digests["SHA-256"].Oid), Asn1.Null());
            byte[] algorithm = oaep
                ? Asn1.Seq(Asn1.ObjectId(RsaesOaep), Asn1.Seq(Asn1.Tlv(0xA0, sha256),
                    Asn1.Tlv(0xA1, Asn1.Seq(Asn1.ObjectId(Pss.Mgf1Oid), sha256))))
                : Asn1.Seq(Asn1.ObjectId(CertificateInfo.Rsa), Asn1.Null());
            return Asn1.Seq(Asn1.Int(0), name, algorithm, Asn1.Octets(oaep ? OaepEncrypt(cert, key) : RsaEncrypt(cert, key)));
        }
        string agreement = "1.3.132.1.11." + (curve.Name == "P-256" ? 1 : curve.Name == "P-384" ? 2 : 3);
        Ec.Key once = Ec.Key.FromRandom(curve, SecurityHandler.RandomBytes(curve.Size + 8));
        byte[] wrap = Asn1.Seq(Asn1.ObjectId(Aes256Wrap));
        byte[] agreed = AgreedKey(Ecdh[agreement], Ec.SharedSecret(curve, once.D, cert.EcPoint!.Value), wrap, null, 32);
        return Asn1.Tlv(0xA1, Asn1.Concat(
            Asn1.Int(3),
            Asn1.Tlv(0xA0, Asn1.Tlv(0xA1, Asn1.Concat(Asn1.Seq(Asn1.ObjectId(Ec.EcPublicKey)),
                Asn1.Tlv(Asn1.BitString, Asn1.Concat(new byte[1], Ec.EncodePoint(curve, once.PublicPoint())))))),
            Asn1.Seq(Asn1.ObjectId(agreement), wrap),
            Asn1.Seq(Asn1.Seq(name, Asn1.Octets(Wrap(agreed, key))))));
    }

    /// <summary>RSAES-PKCS1-v1_5 encryption (RFC 8017, 7.2.1).</summary>
    internal static byte[] RsaEncrypt(CertificateInfo cert, byte[] message)
    {
        int size = (int)((cert.RsaModulus!.Value.GetBitLength() + 7) / 8);
        int needed = size - 3 - message.Length;
        var padding = new List<byte>();
        while (padding.Count < needed) // nonzero random bytes
        {
            padding.AddRange(SecurityHandler.RandomBytes(needed - padding.Count).Where(b => b != 0));
        }
        return RsaPublic(cert, SecurityHandler.Concat(new byte[] { 0, 2 }, padding.ToArray(), new byte[] { 0 }, message));
    }

    /// <summary>The public operation on an encoded message as long as the modulus.</summary>
    private static byte[] RsaPublic(CertificateInfo cert, byte[] em)
    {
        byte[] c = BigInteger.ModPow(new BigInteger(em, isUnsigned: true, isBigEndian: true), cert.RsaExponent!.Value,
            cert.RsaModulus!.Value)
            .ToByteArray(isUnsigned: true, isBigEndian: true);
        var output = new byte[em.Length];
        c.CopyTo(output, em.Length - c.Length);
        return output;
    }

    /// <summary>A CMS EnvelopedData (RFC 5652, 6) of <paramref name="content"/> for <paramref name="certificates"/>, AES-256-CBC.</summary>
    internal static byte[] Envelope(IReadOnlyList<CertificateInfo> certificates, byte[] content, bool oaep = false)
    {
        byte[] key = SecurityHandler.RandomBytes(32);
        byte[] iv = SecurityHandler.RandomBytes(16);
        byte[][] recipients = certificates.Select(cert => Recipient(cert, key, oaep)).ToArray();
        int version = certificates.Any(cert => cert.EcCurve is not null) ? 2 : 0; // RFC 5652, 6.1
        int pad = 16 - content.Length % 16;
        byte[] padded = SecurityHandler.Concat(content, Enumerable.Repeat((byte)pad, pad).ToArray());
        byte[] encrypted = SecurityHandler.CbcEncrypt(key, iv, padded);
        byte[] enveloped = Asn1.Seq(Asn1.Int(version), Asn1.SetOf(recipients),
            Asn1.Seq(Asn1.ObjectId(Data), Asn1.Seq(Asn1.ObjectId(Aes256Cbc), Asn1.Octets(iv)), Asn1.Tlv(0x80, encrypted)));
        return Asn1.Seq(Asn1.ObjectId(EnvelopedData), Asn1.Tlv(0xA0, enveloped));
    }

    /// <summary>Certificates to encrypt for, each with an RSA key for encryption or an EC key: CertificateInfo or DER.</summary>
    internal static List<CertificateInfo> RecipientCertificates(IEnumerable<object> items)
    {
        var output = new List<CertificateInfo>();
        foreach (object item in items)
        {
            output.Add(item switch
            {
                CertificateInfo info => info,
                byte[] der => CertificateInfo.FromDer(der),
                _ => throw new ArgumentException("a certificate is a CertificateInfo or its DER encoding"),
            });
        }
        if (output.Count == 0)
        {
            throw new ArgumentException("no certificate given");
        }
        foreach (CertificateInfo cert in output)
        {
            if (cert.EcCurve is null && (cert.PssOnly || cert.RsaModulus is not { } modulus || cert.RsaExponent is not { } exponent
                || !Signatures.RsaSupported(modulus, exponent)))
            {
                throw new ArgumentException("only certificates with RSA keys, or EC keys on P-256, P-384 or P-521, "
                    + $"can be recipients, not '{cert.Subject}'");
            }
        }
        return output;
    }
}
