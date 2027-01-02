using System.Globalization;
using System.Numerics;
using System.Security.Cryptography;

namespace PdfLib;

/// <summary>
/// ECDSA over the NIST prime curves P-256, P-384 and P-521 (FIPS 186-4, 6; SEC 1 v2), with
/// deterministic nonces (RFC 6979), so that the same key and message always give the same
/// signature, in every language.
/// </summary>
/// <remarks>
/// Points are kept in Jacobian coordinates (X, Y, Z), the affine point being (X/Z², Y/Z³); Z = 0
/// is the point at infinity. All three curves have a = -3 and cofactor 1. Scalar multiplication is
/// a Montgomery ladder over a fixed number of bits, on the secret scalar plus a random multiple of
/// the group order. BigInteger is not constant-time, so a signer that must resist timing attacks on
/// shared hardware should keep its key in a token (<see cref="Signer.External"/>).
/// </remarks>
internal static class Ec
{
    internal const string EcPublicKey = "1.2.840.10045.2.1";

    /// <summary>ecdsa-with-SHA1/256/384/512 (RFC 5758, 3.2) by digest name.</summary>
    internal static readonly Dictionary<string, string> EcdsaWith = new()
    {
        ["SHA-1"] = "1.2.840.10045.4.1",
        ["SHA-256"] = "1.2.840.10045.4.3.2",
        ["SHA-384"] = "1.2.840.10045.4.3.3",
        ["SHA-512"] = "1.2.840.10045.4.3.4",
        ["SHA3-256"] = "2.16.840.1.101.3.4.3.10",
        ["SHA3-384"] = "2.16.840.1.101.3.4.3.11",
        ["SHA3-512"] = "2.16.840.1.101.3.4.3.12",
    };

    internal sealed record Curve(string Name, string Oid, BigInteger P, BigInteger B, BigInteger Gx, BigInteger Gy,
        BigInteger N)
    {
        /// <summary>Bytes in a coordinate or a scalar.</summary>
        internal int Size => (int)((P.GetBitLength() + 7) / 8);

        internal int Bits => (int)N.GetBitLength();
    }

    internal readonly record struct Point(BigInteger X, BigInteger Y);

    private static BigInteger Hex(string value) => BigInteger.Parse("0" + value, NumberStyles.HexNumber, CultureInfo.InvariantCulture);

    internal static readonly Curve[] Curves =
    {
        new("P-256", "1.2.840.10045.3.1.7",
            Hex("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff"),
            Hex("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b"),
            Hex("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"),
            Hex("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"),
            Hex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")),
        new("P-384", "1.3.132.0.34",
            Hex("fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffeffffffff0000000000000000ffffffff"),
            Hex("b3312fa7e23ee7e4988e056be3f82d19181d9c6efe8141120314088f5013875ac656398d8a2ed19d2a85c8edd3ec2aef"),
            Hex("aa87ca22be8b05378eb1c71ef320ad746e1d3b628ba79b9859f741e082542a385502f25dbf55296c3a545e3872760ab7"),
            Hex("3617de4a96262c6f5d9e98bf9292dc29f8f41dbd289a147ce9da3113b5f0b8c00a60b1ce1d7e819d7a431d7c90ea0e5f"),
            Hex("ffffffffffffffffffffffffffffffffffffffffffffffffc7634d81f4372ddf581a0db248b0a77aecec196accc52973")),
        new("P-521", "1.3.132.0.35",
            (BigInteger.One << 521) - 1,
            Hex("51953eb9618e1c9a1f929a21a0b68540eea2da725b99b315f3b8b489918ef109e156193951ec7e937b1652c0bd3bb1bf07"
                + "3573df883d2c34f1ef451fd46b503f00"),
            Hex("c6858e06b70404e9cd9e3ecb662395b4429c648139053fb521f828af606b4d3dbaa14b5e77efe75928fe1dc127a2ffa8de"
                + "3348b3c1856a429bf97e7e31c2e5bd66"),
            Hex("11839296a789a3bc0045c8a5fb42c7d1bd998f54449579b446817afbd17273e662c97ee72995ef42640c550b9013fad076"
                + "1353c7086a272c24088be94769fd16650"),
            Hex("1fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffa51868783bf2f966b7fcc0148f709a5d"
                + "03bb5c9b8899c47aebb6fb71e91386409")),
    };

    internal static Curve? CurveByOid(string oid) => Curves.FirstOrDefault(c => c.Oid == oid);

    // -- point arithmetic: (X, Y, Z) ------------------------------------------------------

    private static readonly (BigInteger X, BigInteger Y, BigInteger Z) Infinity = (BigInteger.One, BigInteger.One, BigInteger.Zero);

    private static BigInteger Mod(BigInteger a, BigInteger m)
    {
        BigInteger r = BigInteger.Remainder(a, m);
        return r.Sign < 0 ? r + m : r;
    }

    private static (BigInteger X, BigInteger Y, BigInteger Z) Twice(Curve c, (BigInteger X, BigInteger Y, BigInteger Z) pt)
    {
        var (x, y, z) = pt;
        if (z.IsZero || y.IsZero)
        {
            return Infinity;
        }
        BigInteger p = c.P;
        BigInteger delta = Mod(z * z, p);
        BigInteger gamma = Mod(y * y, p);
        BigInteger beta = Mod(x * gamma, p);
        BigInteger alpha = Mod(3 * (x - delta) * (x + delta), p); // a = -3
        BigInteger x3 = Mod(alpha * alpha - 8 * beta, p);
        BigInteger z3 = Mod((y + z) * (y + z) - gamma - delta, p);
        BigInteger y3 = Mod(alpha * (4 * beta - x3) - 8 * gamma * gamma, p);
        return (x3, y3, z3);
    }

    private static (BigInteger X, BigInteger Y, BigInteger Z) Add(Curve c, (BigInteger X, BigInteger Y, BigInteger Z) a,
        (BigInteger X, BigInteger Y, BigInteger Z) b)
    {
        if (a.Z.IsZero)
        {
            return b;
        }
        if (b.Z.IsZero)
        {
            return a;
        }
        BigInteger p = c.P;
        BigInteger z1z1 = Mod(a.Z * a.Z, p);
        BigInteger z2z2 = Mod(b.Z * b.Z, p);
        BigInteger u1 = Mod(a.X * z2z2, p);
        BigInteger u2 = Mod(b.X * z1z1, p);
        BigInteger s1 = Mod(a.Y * b.Z * z2z2, p);
        BigInteger s2 = Mod(b.Y * a.Z * z1z1, p);
        BigInteger h = Mod(u2 - u1, p);
        BigInteger r = Mod(s2 - s1, p);
        if (h.IsZero)
        {
            return r.IsZero ? Twice(c, a) : Infinity;
        }
        BigInteger hh = Mod(h * h, p);
        BigInteger hhh = Mod(h * hh, p);
        BigInteger v = Mod(u1 * hh, p);
        BigInteger x3 = Mod(r * r - hhh - 2 * v, p);
        BigInteger y3 = Mod(r * (v - x3) - s1 * hhh, p);
        BigInteger z3 = Mod(a.Z * b.Z * h, p);
        return (x3, y3, z3);
    }

    /// <summary>k·pt by a Montgomery ladder over <paramref name="bits"/> bits of k.</summary>
    private static (BigInteger X, BigInteger Y, BigInteger Z) Multiply(Curve c, BigInteger k,
        (BigInteger X, BigInteger Y, BigInteger Z) pt, int bits)
    {
        var r0 = Infinity;
        var r1 = pt;
        for (int i = bits - 1; i >= 0; i--)
        {
            if (!((k >> i) & 1).IsZero)
            {
                r0 = Add(c, r0, r1);
                r1 = Twice(c, r1);
            }
            else
            {
                r1 = Add(c, r0, r1);
                r0 = Twice(c, r0);
            }
        }
        return r0;
    }

    private static Point? Affine(Curve c, (BigInteger X, BigInteger Y, BigInteger Z) pt)
    {
        if (pt.Z.IsZero)
        {
            return null;
        }
        BigInteger zi = BigInteger.ModPow(pt.Z, c.P - 2, c.P);
        BigInteger zi2 = Mod(zi * zi, c.P);
        return new Point(Mod(pt.X * zi2, c.P), Mod(pt.Y * zi2 * zi, c.P));
    }

    /// <summary>k·pt for a secret k: the ladder runs on k + m·n, m random, over a fixed number of bits.</summary>
    private static (BigInteger X, BigInteger Y, BigInteger Z) SecretMultiply(Curve c, BigInteger k,
        (BigInteger X, BigInteger Y, BigInteger Z) pt)
    {
        BigInteger m = new BigInteger(RandomNumberGenerator.GetBytes(8), isUnsigned: true) | (BigInteger.One << 64);
        return Multiply(c, k + m * c.N, pt, c.Bits + 66);
    }

    private static (BigInteger X, BigInteger Y, BigInteger Z) Generator(Curve c) => (c.Gx, c.Gy, BigInteger.One);

    /// <summary>ECDH (SEC 1, 3.3.1): the x coordinate of d·point. The cofactor is 1.</summary>
    internal static byte[] SharedSecret(Curve c, BigInteger d, Point point) =>
        FixedBytes(Affine(c, SecretMultiply(c, d, (point.X, point.Y, BigInteger.One)))!.Value.X, c.Size);

    /// <summary>The uncompressed SEC 1 encoding (2.3.3).</summary>
    internal static byte[] EncodePoint(Curve c, Point point) =>
        Asn1.Concat(new byte[] { 4 }, FixedBytes(point.X, c.Size), FixedBytes(point.Y, c.Size));

    private static byte[] FixedBytes(BigInteger value, int size)
    {
        byte[] raw = value.ToByteArray(isUnsigned: true, isBigEndian: true);
        var output = new byte[size];
        raw.CopyTo(output, size - raw.Length);
        return output;
    }

    private static BigInteger Rhs(Curve c, BigInteger x) => Mod(x * x * x - 3 * x + c.B, c.P);

    internal static bool OnCurve(Curve c, BigInteger x, BigInteger y) =>
        x.Sign >= 0 && x < c.P && y.Sign >= 0 && y < c.P && Mod(y * y, c.P) == Rhs(c, x);

    private static BigInteger Unsigned(ReadOnlySpan<byte> data) => new(data, isUnsigned: true, isBigEndian: true);

    /// <summary>A point from its SEC 1 encoding (2.3.4): uncompressed or compressed.</summary>
    internal static Point DecodePoint(Curve c, byte[] data)
    {
        int size = c.Size;
        BigInteger x, y;
        if (data.Length == 1 + 2 * size && data[0] == 4)
        {
            x = Unsigned(data.AsSpan(1, size));
            y = Unsigned(data.AsSpan(1 + size));
        }
        else if (data.Length == 1 + size && data[0] is 2 or 3)
        {
            x = Unsigned(data.AsSpan(1));
            // p ≡ 3 (mod 4) for all three curves, so a square root is a power.
            y = BigInteger.ModPow(Rhs(c, x), (c.P + 1) >> 2, c.P);
            if (y.IsEven != ((data[0] & 1) == 0))
            {
                y = Mod(c.P - y, c.P);
            }
        }
        else
        {
            throw new ArgumentException("bad EC point");
        }
        if (!OnCurve(c, x, y))
        {
            throw new ArgumentException("the EC point is not on the curve");
        }
        return new Point(x, y);
    }

    /// <summary>The named curve of EC parameters (RFC 5480, 2.1.1): only named curves are used.</summary>
    internal static Curve CurveOf(Asn1.Node parameters)
    {
        if (parameters.Tag != Asn1.Oid)
        {
            throw new ArgumentException("only named EC curves are supported");
        }
        return CurveByOid(parameters.ToOid())
            ?? throw new ArgumentException($"the EC curve {parameters.ToOid()} is not supported (P-256, P-384 or P-521 are)");
    }

    /// <summary>An EC private key: SEC 1 ECPrivateKey (RFC 5915), on its own or inside PKCS #8.</summary>
    internal sealed class Key
    {
        internal Key(Curve curve, BigInteger d)
        {
            if (!(d.Sign > 0 && d < curve.N))
            {
                throw new ArgumentException("the EC private key is out of range");
            }
            Curve = curve;
            D = d;
        }

        internal Curve Curve { get; }

        internal BigInteger D { get; }

        /// <summary>A key from random bytes, 8 more than a scalar has (FIPS 186-4, B.4.1).</summary>
        internal static Key FromRandom(Curve curve, byte[] data) => new(curve, Unsigned(data) % (curve.N - 1) + 1);

        internal static Key FromDer(byte[] der)
        {
            Curve? curve = null;
            BigInteger d;
            try
            {
                Asn1.Node node = Asn1.Parse(der);
                if (node.Child(1).Tag == Asn1.Sequence) // PKCS #8 PrivateKeyInfo
                {
                    Asn1.Node algorithm = node.Child(1);
                    if (algorithm.Child(0, Asn1.Oid).ToOid() != EcPublicKey)
                    {
                        throw new ArgumentException("not an EC key");
                    }
                    curve = CurveOf(algorithm.Child(1));
                    node = Asn1.Parse(node.Child(2).ToOctets());
                }
                if (node.Child(0, Asn1.Integer).ToBigInteger() != 1)
                {
                    throw new Asn1.Asn1Exception("bad version");
                }
                d = Unsigned(node.Child(1, Asn1.OctetString).Content);
                foreach (Asn1.Node extra in node.Children().Skip(2))
                {
                    if (extra.Tag == 0xA0) // [0] parameters
                    {
                        Curve named = CurveOf(extra.Child(0));
                        if (curve is not null && !ReferenceEquals(named, curve))
                        {
                            throw new ArgumentException("the EC key names two curves");
                        }
                        curve = named;
                    }
                }
            }
            catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
            {
                throw new ArgumentException("not an EC private key (SEC 1 or unencrypted PKCS #8)");
            }
            if (curve is null)
            {
                throw new ArgumentException("the EC private key does not name its curve");
            }
            return new Key(curve, d);
        }

        internal Point PublicPoint() => Affine(Curve, SecretMultiply(Curve, D, Generator(Curve)))!.Value;

        /// <summary>The DER ECDSA-Sig-Value (r, s) of <paramref name="message"/> hashed with <paramref name="digest"/>.</summary>
        internal byte[] Sign(string digest, byte[] message)
        {
            Curve c = Curve;
            byte[] h = Signer.Hash(digest, message);
            BigInteger e = Bits2Int(h, c.N);
            foreach (BigInteger k in Nonces(c.N, D, h, digest))
            {
                BigInteger r = Mod(Affine(c, SecretMultiply(c, k, Generator(c)))!.Value.X, c.N);
                if (r.IsZero)
                {
                    continue;
                }
                BigInteger s = Mod(BigInteger.ModPow(k, c.N - 2, c.N) * (e + r * D), c.N);
                if (s.IsZero)
                {
                    continue;
                }
                byte[] signature = EncodeSignature(r, s);
                if (!Verify(c, PublicPoint(), digest, message, signature)) // a fault must not leak the key
                {
                    throw new InvalidOperationException("ECDSA signing failed a self-check");
                }
                return signature;
            }
            throw new InvalidOperationException("unreachable");
        }
    }

    /// <summary>The leftmost bits of <paramref name="data"/>, as many as <paramref name="n"/> has (RFC 6979, 2.3.2).</summary>
    internal static BigInteger Bits2Int(byte[] data, BigInteger n)
    {
        BigInteger value = Unsigned(data);
        long extra = data.Length * 8L - n.GetBitLength();
        return extra > 0 ? value >> (int)extra : value;
    }

    private static byte[] Fixed(BigInteger value, int size)
    {
        byte[] raw = value.ToByteArray(isUnsigned: true, isBigEndian: true);
        var output = new byte[size];
        int copy = Math.Min(raw.Length, size);
        Array.Copy(raw, raw.Length - copy, output, size - copy, copy);
        return output;
    }

    /// <summary>The candidate nonces k of RFC 6979, 3.2, in order.</summary>
    private static IEnumerable<BigInteger> Nonces(BigInteger n, BigInteger x, byte[] h, string digest)
    {
        var algorithm = new HashAlgorithmName(digest.Replace("-", ""));
        byte[] Mac(byte[] key, params byte[][] parts)
        {
            using var mac = IncrementalHash.CreateHMAC(algorithm, key);
            foreach (byte[] part in parts)
            {
                mac.AppendData(part);
            }
            return mac.GetHashAndReset();
        }

        int size = (int)((n.GetBitLength() + 7) / 8);
        byte[] seed = Asn1.Concat(Fixed(x, size), Fixed(Mod(Bits2Int(h, n), n), size));
        int hlen = Signer.Hash(digest).Length;
        byte[] v = Enumerable.Repeat((byte)1, hlen).ToArray();
        byte[] k = new byte[hlen];
        k = Mac(k, v, new byte[] { 0 }, seed);
        v = Mac(k, v);
        k = Mac(k, v, new byte[] { 1 }, seed);
        v = Mac(k, v);
        while (true)
        {
            var t = new List<byte>();
            while (t.Count * 8 < n.GetBitLength())
            {
                v = Mac(k, v);
                t.AddRange(v);
            }
            BigInteger candidate = Bits2Int(t.ToArray(), n);
            if (candidate.Sign > 0 && candidate < n)
            {
                yield return candidate;
            }
            k = Mac(k, v, new byte[] { 0 });
            v = Mac(k, v);
        }
    }

    internal static byte[] EncodeSignature(BigInteger r, BigInteger s) => Asn1.Seq(Asn1.Int(r), Asn1.Int(s));

    /// <summary>The longest DER (r, s) on curve <paramref name="c"/>: both as long as the order allows.</summary>
    internal static int MaxSignatureSize(Curve c) =>
        EncodeSignature((c.N - 1) | (BigInteger.One << (c.Bits - 1)), c.N - 1).Length;

    /// <summary>A signature as DER: DER is kept, and r ‖ s, as tokens give it, is encoded.</summary>
    internal static byte[] NormalizeSignature(Curve c, byte[] signature)
    {
        if (DecodeSignature(signature) is not null)
        {
            return signature;
        }
        int size = c.Size;
        if (signature.Length == 2 * size)
        {
            return EncodeSignature(Unsigned(signature.AsSpan(0, size)), Unsigned(signature.AsSpan(size)));
        }
        throw new ArgumentException("the ECDSA signature is neither DER nor r and s");
    }

    private static (BigInteger R, BigInteger S)? DecodeSignature(byte[] signature)
    {
        try
        {
            Asn1.Node node = Asn1.Parse(signature);
            if (node.Tag != Asn1.Sequence || node.Raw.Length != signature.Length || node.Children().Count != 2)
            {
                return null;
            }
            return (node.Child(0, Asn1.Integer).ToBigInteger(), node.Child(1, Asn1.Integer).ToBigInteger());
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
        {
            return null;
        }
    }

    /// <summary>ECDSA verification (SEC 1, 4.1.4) of a DER signature.</summary>
    internal static bool Verify(Curve c, Point point, string digest, byte[] message, byte[] signature)
    {
        if (DecodeSignature(signature) is not var (r, s))
        {
            return false;
        }
        if (r.Sign <= 0 || r >= c.N || s.Sign <= 0 || s >= c.N)
        {
            return false;
        }
        BigInteger e = Bits2Int(Signer.Hash(digest, message), c.N);
        BigInteger w = BigInteger.ModPow(s, c.N - 2, c.N);
        var total = Add(c, Multiply(c, Mod(e * w, c.N), Generator(c), c.Bits),
            Multiply(c, Mod(r * w, c.N), (point.X, point.Y, BigInteger.One), c.Bits));
        Point? affine = Affine(c, total);
        return affine is not null && Mod(affine.Value.X, c.N) == r;
    }
}
