using System.Numerics;
using System.Security.Cryptography;

namespace PdfLib;

/// <summary>
/// A private key and its certificate, to open documents encrypted for that certificate (the
/// public-key security handler, ISO 32000-2, 7.6.5): <c>new PdfReader(data, key)</c>. The key is
/// an RSA private key (PKCS #1 or unencrypted PKCS #8).
/// </summary>
public sealed class CertificateKey
{
    private readonly RSA _key;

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

    /// <summary>The certificate.</summary>
    public CertificateInfo Certificate { get; }

    /// <summary>From PEM text: the private key, and the certificate (the first in the text).</summary>
    public static CertificateKey FromPem(string key, string certificate)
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
    public static CertificateKey FromDer(byte[] key, CertificateInfo certificate) =>
        new(Signer.RsaKey(key), certificate);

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
        return rid.Tag == 0x80 && Certificate.KeyId is not null && rid.Content.AsSpan().SequenceEqual(Certificate.KeyId);
    }

    /// <summary>RSAES-PKCS1-v1_5 decryption (RFC 8017, 7.2.2); null if the data was not encrypted for this key.</summary>
    private byte[]? Decrypt(byte[] data)
    {
        try
        {
            return _key.Decrypt(data, RSAEncryptionPadding.Pkcs1);
        }
        catch (CryptographicException)
        {
            return null;
        }
    }

    /// <summary>The contents of a CMS EnvelopedData (RFC 5652, 6), if it was made for this key; null if not.</summary>
    internal byte[]? OpenEnvelope(byte[] der)
    {
        byte[]? encrypted = null;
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
                if (recipient.Tag != Asn1.Sequence || !IsFor(recipient.Child(1)))
                {
                    continue; // not a KeyTransRecipientInfo, or not for this key
                }
                if (recipient.Child(2, Asn1.Sequence).Child(0, Asn1.Oid).ToOid() != CertificateInfo.Rsa)
                {
                    continue;
                }
                encrypted = recipient.Child(3).ToOctets();
                break;
            }
            if (encrypted is null)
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
        byte[]? contentKey = Decrypt(encrypted);
        if (size == 0 || contentKey is null || contentKey.Length != size || iv.Length != 16 || data.Length == 0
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
/// the permissions of its recipients, encrypted for each of them with RSA (RSAES-PKCS1-v1_5,
/// RFC 8017). The envelopes' contents are encrypted with AES-256-CBC; reading also takes AES-128
/// and AES-192.
/// </summary>
internal static class Recipients
{
    internal const string Data = "1.2.840.113549.1.7.1";
    internal const string EnvelopedData = "1.2.840.113549.1.7.3";
    internal const string Aes256Cbc = "2.16.840.1.101.3.4.1.42";

    internal static readonly Dictionary<string, int> AesCbc = new()
    {
        ["2.16.840.1.101.3.4.1.2"] = 16, ["2.16.840.1.101.3.4.1.22"] = 24, ["2.16.840.1.101.3.4.1.42"] = 32,
    };

    /// <summary>RSAES-PKCS1-v1_5 encryption (RFC 8017, 7.2.1).</summary>
    internal static byte[] RsaEncrypt(CertificateInfo cert, byte[] message)
    {
        BigInteger n = cert.RsaModulus!.Value;
        int size = (int)((n.GetBitLength() + 7) / 8);
        int needed = size - 3 - message.Length;
        var padding = new List<byte>();
        while (padding.Count < needed) // nonzero random bytes
        {
            padding.AddRange(SecurityHandler.RandomBytes(needed - padding.Count).Where(b => b != 0));
        }
        byte[] em = SecurityHandler.Concat(new byte[] { 0, 2 }, padding.ToArray(), new byte[] { 0 }, message);
        byte[] c = BigInteger.ModPow(new BigInteger(em, isUnsigned: true, isBigEndian: true), cert.RsaExponent!.Value, n)
            .ToByteArray(isUnsigned: true, isBigEndian: true);
        var output = new byte[size];
        c.CopyTo(output, size - c.Length);
        return output;
    }

    /// <summary>A CMS EnvelopedData (RFC 5652, 6) of <paramref name="content"/> for <paramref name="certificates"/>, AES-256-CBC.</summary>
    internal static byte[] Envelope(IReadOnlyList<CertificateInfo> certificates, byte[] content)
    {
        byte[] key = SecurityHandler.RandomBytes(32);
        byte[] iv = SecurityHandler.RandomBytes(16);
        byte[][] recipients = certificates.Select(cert => Asn1.Seq(Asn1.Int(0), Asn1.Seq(cert.IssuerRaw, cert.SerialRaw),
            Asn1.Seq(Asn1.ObjectId(CertificateInfo.Rsa), Asn1.Null()), Asn1.Octets(RsaEncrypt(cert, key)))).ToArray();
        int pad = 16 - content.Length % 16;
        byte[] padded = SecurityHandler.Concat(content, Enumerable.Repeat((byte)pad, pad).ToArray());
        byte[] encrypted = SecurityHandler.CbcEncrypt(key, iv, padded);
        byte[] enveloped = Asn1.Seq(Asn1.Int(0), Asn1.SetOf(recipients),
            Asn1.Seq(Asn1.ObjectId(Data), Asn1.Seq(Asn1.ObjectId(Aes256Cbc), Asn1.Octets(iv)), Asn1.Tlv(0x80, encrypted)));
        return Asn1.Seq(Asn1.ObjectId(EnvelopedData), Asn1.Tlv(0xA0, enveloped));
    }

    /// <summary>Certificates to encrypt for, each with an RSA key: CertificateInfo or DER.</summary>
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
            if (cert.RsaModulus is null || cert.PssOnly)
            {
                throw new ArgumentException($"only certificates with RSA keys can be recipients, not '{cert.Subject}'");
            }
        }
        return output;
    }
}
