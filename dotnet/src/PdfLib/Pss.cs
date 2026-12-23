using System.Numerics;

namespace PdfLib;

/// <summary>RSASSA-PSS (RFC 8017, 8.1), checked, and its parameters in ASN.1 (RFC 4055, 3.1).</summary>
internal static class Pss
{
    internal const string Mgf1Oid = "1.2.840.113549.1.1.8";
    private const int MaxRsaBits = 16384;

    /// <summary>The digest, that of MGF1 and the salt's length.</summary>
    internal sealed record Parameters(string Digest, string Mask, int Salt);

    /// <summary>The parameters used for signing: one digest for all, and a salt as long as it.</summary>
    internal static Parameters Of(string digest) => new(digest, digest, Signer.Hash(digest).Length);

    /// <summary>The AlgorithmIdentifier of signatures with <c>Of(digest)</c>.</summary>
    internal static byte[] Algorithm(string digest)
    {
        byte[] hashed = Asn1.Seq(Asn1.ObjectId(Signer.Digests[digest].Oid), Asn1.Null());
        return Asn1.Seq(Asn1.ObjectId(CertificateInfo.RsassaPss), Asn1.Seq(
            Asn1.Tlv(0xA0, hashed), Asn1.Tlv(0xA1, Asn1.Seq(Asn1.ObjectId(Mgf1Oid), hashed)),
            Asn1.Tlv(0xA2, Asn1.Int(Of(digest).Salt))));
    }

    /// <summary>RSASSA-PSS-params; null for others than this class can check.</summary>
    internal static Parameters? Read(Asn1.Node node)
    {
        string? digest = "SHA-1";
        string? mask = "SHA-1";
        BigInteger salt = 20;
        BigInteger trailer = 1;
        try
        {
            if (node.Tag != Asn1.Sequence)
            {
                return null;
            }
            foreach (Asn1.Node part in node.Children())
            {
                switch (part.Tag)
                {
                    case 0xA0:
                        digest = Signatures.DigestByOid(part.Child(0, Asn1.Sequence).Child(0, Asn1.Oid).ToOid());
                        break;
                    case 0xA1:
                        Asn1.Node function = part.Child(0, Asn1.Sequence);
                        if (function.Child(0, Asn1.Oid).ToOid() != Mgf1Oid)
                        {
                            return null;
                        }
                        mask = Signatures.DigestByOid(function.Child(1, Asn1.Sequence).Child(0, Asn1.Oid).ToOid());
                        break;
                    case 0xA2:
                        salt = part.Child(0, Asn1.Integer).ToBigInteger();
                        break;
                    case 0xA3:
                        trailer = part.Child(0, Asn1.Integer).ToBigInteger();
                        break;
                    default:
                        return null;
                }
            }
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
        {
            return null;
        }
        if (digest is null || mask is null || salt.Sign < 0 || salt > MaxRsaBits || !trailer.IsOne)
        {
            return null;
        }
        return new Parameters(digest, mask, (int)salt);
    }

    /// <summary>Whether the key of <paramref name="cert"/> may be used with <paramref name="p"/> (RFC 4055, 3.3).</summary>
    internal static bool Allowed(CertificateInfo cert, Parameters p) =>
        !cert.PssOnly || cert.PssAny || (cert.PssParameters is { } named && named.Digest == p.Digest
            && named.Mask == p.Mask && p.Salt >= named.Salt);

    /// <summary>The mask generation function MGF1 (RFC 8017, B.2.1).</summary>
    internal static byte[] Mgf1(string digest, byte[] seed, int length)
    {
        byte[] output = new byte[length];
        int counter = 0;
        for (int at = 0; at < length; counter++)
        {
            byte[] part = Signer.Hash(digest, seed,
                new[] { (byte)(counter >> 24), (byte)(counter >> 16), (byte)(counter >> 8), (byte)counter });
            int n = Math.Min(part.Length, length - at);
            Array.Copy(part, 0, output, at, n);
            at += n;
        }
        return output;
    }

    /// <summary>Checks a signature (RFC 8017, 8.1.2 and 9.1.2).</summary>
    internal static bool Verify(BigInteger n, BigInteger e, Parameters p, byte[] message, byte[] signature)
    {
        if (n.Sign <= 0 || n.GetBitLength() > MaxRsaBits || e.GetBitLength() > MaxRsaBits || e < 3)
        {
            return false;
        }
        int bits = (int)n.GetBitLength() - 1;
        int size = (bits + 7) / 8;
        byte[] value = Signer.Hash(p.Digest, message);
        if (signature.Length != (bits + 8) / 8 || size < value.Length + p.Salt + 2)
        {
            return false;
        }
        var s = new BigInteger(signature, isUnsigned: true, isBigEndian: true);
        if (s >= n)
        {
            return false;
        }
        BigInteger m = BigInteger.ModPow(s, e, n);
        if (m.GetBitLength() > bits)
        {
            return false;
        }
        byte[] raw = m.ToByteArray(isUnsigned: true, isBigEndian: true);
        byte[] em = new byte[size];
        raw.CopyTo(em, size - raw.Length);
        int split = size - value.Length - 1;
        byte[] h = em[split..^1];
        byte[] db = Mgf1(p.Mask, h, split);
        for (int i = 0; i < split; i++)
        {
            db[i] ^= em[i];
        }
        db[0] &= (byte)(0xFF >> (8 * size - bits));
        int zeros = split - p.Salt - 1;
        return em[^1] == 0xBC && db.Take(zeros).All(b => b == 0) && db[zeros] == 1
            && h.AsSpan().SequenceEqual(Signer.Hash(p.Digest, new byte[8], value, db[(zeros + 1)..]));
    }
}
