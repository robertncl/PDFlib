using System.Numerics;

namespace PdfLib;

/// <summary>
/// ML-DSA, the module-lattice-based digital signature standard (FIPS 204), which quantum computers
/// are not expected to break: keys, signing and verifying. Polynomials are arrays of 256 numbers
/// modulo <c>Q</c>. Products are made of their transforms (7.5). As the other private keys of this
/// library, the key must not be used where others can measure how long signing takes.
/// </summary>
internal static class MlDsa
{
    private const int Q = 8380417;
    private const int D = 13; // bits dropped from t
    private const int Half = 1 << (D - 1);
    private static readonly int[] Zetas = MakeZetas();

    internal static readonly Parameters[] Sets =
    {
        new("ML-DSA-44", "2.16.840.1.101.3.4.3.17", 4, 4, 2, 39, 128, 1 << 17, (Q - 1) / 88, 80),
        new("ML-DSA-65", "2.16.840.1.101.3.4.3.18", 6, 5, 4, 49, 192, 1 << 19, (Q - 1) / 32, 55),
        new("ML-DSA-87", "2.16.840.1.101.3.4.3.19", 8, 7, 2, 60, 256, 1 << 19, (Q - 1) / 32, 75),
    };

    /// <summary>A parameter set (Table 1).</summary>
    internal sealed record Parameters(string Name, string Oid, int K, int L, int Eta, int Tau, int Strength, int Gamma1,
        int Gamma2, int Omega) : PostQuantum.IScheme
    {
        internal int Beta => Tau * Eta;

        public int PublicSize => 32 + (320 * K);

        internal int PrivateSize => 128 + (32 * (((K + L) * Bits(2 * Eta)) + (D * K)));

        public int SignatureSize => (Strength / 4) + (32 * L * Bits(Gamma1)) + Omega + K;

        public string Digest => "SHA-512"; // RFC 9882, 3.3

        public int Work => 2500 + (100 * K * L);

        public int RandomSize => 32;

        /// <summary>A seed, the key made of it, or both (RFC 9881, 6).</summary>
        public PostQuantum.PrivateKey ReadPrivate(byte[] data)
        {
            Asn1.Node inner = Asn1.Parse(data);
            byte[]? seed = null;
            byte[]? expanded = null;
            if (inner.Tag == 0x80)
            {
                seed = inner.Content;
            }
            else if (inner.Tag == Asn1.Sequence)
            {
                seed = inner.Child(0).ToOctets();
                expanded = inner.Child(1).ToOctets();
            }
            else
            {
                expanded = inner.ToOctets();
            }
            if ((seed is not null && seed.Length != 32) || (expanded is not null && expanded.Length != PrivateSize))
            {
                throw new ArgumentException("the private key has a wrong size");
            }
            if (seed is null)
            {
                return new PostQuantum.PrivateKey(this, expanded!, PublicKeyOf(this, expanded!));
            }
            (byte[] publicKey, byte[] privateKey) = Generate(this, seed);
            if (expanded is not null && !expanded.AsSpan().SequenceEqual(privateKey))
            {
                throw new ArgumentException("the private key is not the one that its seed makes");
            }
            return new PostQuantum.PrivateKey(this, privateKey, publicKey);
        }

        /// <summary>ML-DSA.Sign (Algorithm 2), without a context.</summary>
        public byte[] Sign(byte[] privateKey, byte[] message, byte[] random) =>
            SignInternal(this, privateKey, Asn1.Concat(new byte[2], message), random);

        /// <summary>ML-DSA.Verify (Algorithm 3), without a context.</summary>
        public bool Verify(byte[] publicKey, byte[] message, byte[] signature) =>
            VerifyInternal(this, publicKey, Asn1.Concat(new byte[2], message), signature);
    }

    private static int[] MakeZetas()
    {
        var powers = new int[256];
        powers[0] = 1;
        for (int i = 1; i < 256; i++)
        {
            powers[i] = (int)(powers[i - 1] * 1753L % Q);
        }
        var zetas = new int[256];
        for (int i = 0; i < 256; i++)
        {
            int reversed = 0;
            for (int bit = 0; bit < 8; bit++)
            {
                reversed |= ((i >> bit) & 1) << (7 - bit);
            }
            zetas[i] = powers[reversed];
        }
        return zetas;
    }

    private static int Bits(int n) => 32 - BitOperations.LeadingZeroCount((uint)n);

    private static int Mod(long x)
    {
        int r = (int)(x % Q);
        return r < 0 ? r + Q : r;
    }

    /// <summary>NTT (Algorithm 41). The numbers can be negative.</summary>
    private static int[] Ntt(int[] w)
    {
        var output = (int[])w.Clone();
        int m = 0;
        for (int length = 128; length > 0; length >>= 1)
        {
            for (int start = 0; start < 256; start += 2 * length)
            {
                long z = Zetas[++m];
                for (int j = start; j < start + length; j++)
                {
                    int t = (int)(z * output[j + length] % Q);
                    output[j + length] = output[j] - t;
                    output[j] += t;
                }
            }
        }
        for (int j = 0; j < 256; j++)
        {
            output[j] = Mod(output[j]);
        }
        return output;
    }

    /// <summary>The inverse of the NTT (Algorithm 42), in place. Sums stay under 256 Q, which an int holds.</summary>
    private static void InverseNtt(int[] w)
    {
        int m = 256;
        for (int length = 1; length < 256; length <<= 1)
        {
            for (int start = 0; start < 256; start += 2 * length)
            {
                long z = Zetas[--m];
                for (int j = start; j < start + length; j++)
                {
                    int t = w[j];
                    int u = w[j + length];
                    w[j] = t + u;
                    w[j + length] = (int)(z * ((long)u - t) % Q);
                }
            }
        }
        for (int j = 0; j < 256; j++)
        {
            w[j] = Mod(w[j] * 8347681L);
        }
    }

    /// <summary>SimpleBitPack (Algorithm 16), into <paramref name="output"/> at <paramref name="at"/>.</summary>
    private static void Pack(int[] w, int bits, byte[] output, ref int at)
    {
        ulong buffer = 0;
        int held = 0;
        foreach (int x in w)
        {
            buffer |= (ulong)(uint)x << held;
            for (held += bits; held >= 8; held -= 8)
            {
                output[at++] = (byte)buffer;
                buffer >>= 8;
            }
        }
    }

    /// <summary>SimpleBitUnpack (Algorithm 18).</summary>
    private static int[] Unpack(byte[] data, int at, int bits)
    {
        var output = new int[256];
        ulong buffer = 0;
        int held = 0;
        for (int i = 0; i < 256; i++)
        {
            for (; held < bits; held += 8)
            {
                buffer |= (ulong)data[at++] << held;
            }
            output[i] = (int)(buffer & ((1UL << bits) - 1));
            buffer >>= bits;
            held -= bits;
        }
        return output;
    }

    /// <summary>Each number taken from <paramref name="top"/>, as BitPack and BitUnpack have them (Algorithms 17 and 19).</summary>
    private static int[] From(int top, int[] w) => Array.ConvertAll(w, x => top - x);

    /// <summary>x mod± Q, with x from 0 to Q - 1.</summary>
    private static int Centered(int x) => x > Q / 2 ? x - Q : x;

    private static int Norm(int[][] vector) => vector.Max(w => w.Max(x => Math.Abs(Centered(x))));

    /// <summary>Decompose (Algorithm 36), of r from 0 to Q - 1.</summary>
    private static (int High, int Low) Decompose(int r, int gamma2)
    {
        int low = r % (2 * gamma2);
        if (low > gamma2)
        {
            low -= 2 * gamma2;
        }
        return r - low == Q - 1 ? (0, low - 1) : ((r - low) / (2 * gamma2), low);
    }

    /// <summary>SampleInBall (Algorithm 29).</summary>
    private static int[] SampleInBall(Parameters p, byte[] seed)
    {
        Keccak stream = Keccak.Shake256();
        stream.Update(seed);
        ulong signs = System.Buffers.Binary.BinaryPrimitives.ReadUInt64LittleEndian(stream.Squeeze(8));
        var c = new int[256];
        for (int i = 256 - p.Tau; i < 256; i++)
        {
            int j;
            do
            {
                j = stream.Squeeze(1)[0];
            }
            while (j > i);
            c[i] = c[j];
            c[j] = (signs & 1) != 0 ? -1 : 1;
            signs >>= 1;
        }
        return c;
    }

    /// <summary>ExpandA and RejNTTPoly (Algorithms 32 and 30).</summary>
    private static int[][][] Matrix(Parameters p, byte[] rho)
    {
        var output = new int[p.K][][];
        for (int r = 0; r < p.K; r++)
        {
            output[r] = new int[p.L][];
            for (int s = 0; s < p.L; s++)
            {
                Keccak stream = Keccak.Shake128();
                stream.Update(rho);
                stream.Update(new[] { (byte)s, (byte)r });
                var poly = new int[256];
                int found = 0;
                while (found < 256)
                {
                    byte[] block = stream.Squeeze(168);
                    for (int i = 0; i < 168 && found < 256; i += 3)
                    {
                        int z = block[i] | (block[i + 1] << 8) | ((block[i + 2] & 0x7F) << 16);
                        if (z < Q)
                        {
                            poly[found++] = z;
                        }
                    }
                }
                output[r][s] = poly;
            }
        }
        return output;
    }

    /// <summary>RejBoundedPoly (Algorithm 31).</summary>
    private static int[] Bounded(Parameters p, byte[] seed, int number)
    {
        Keccak stream = Keccak.Shake256();
        stream.Update(seed);
        stream.Update(new[] { (byte)number, (byte)(number >> 8) });
        var output = new int[256];
        int found = 0;
        while (found < 256)
        {
            int both = stream.Squeeze(1)[0];
            int z = both & 15;
            for (int i = 0; i < 2 && found < 256; i++, z = both >> 4)
            {
                if (p.Eta == 2 && z < 15)
                {
                    output[found++] = 2 - (z % 5);
                }
                else if (p.Eta == 4 && z < 9)
                {
                    output[found++] = 4 - z;
                }
            }
        }
        return output;
    }

    /// <summary>The matrix times the vector, all transformed (Algorithm 48).</summary>
    private static int[][] Product(int[][][] matrix, int[][] vector)
    {
        var output = new int[matrix.Length][];
        for (int r = 0; r < output.Length; r++)
        {
            output[r] = new int[256];
            for (int i = 0; i < 256; i++)
            {
                long total = 0;
                for (int s = 0; s < vector.Length; s++)
                {
                    total += (long)matrix[r][s][i] * vector[s][i];
                }
                output[r][i] = (int)(total % Q);
            }
        }
        return output;
    }

    /// <summary>A transformed polynomial times each of a transformed vector, not transformed any more.</summary>
    private static int[][] Times(int[] c, int[][] vector) => Array.ConvertAll(vector, w =>
    {
        var output = new int[256];
        for (int i = 0; i < 256; i++)
        {
            output[i] = (int)((long)c[i] * w[i] % Q);
        }
        InverseNtt(output);
        return output;
    });

    /// <summary>The challenge (Algorithm 7, line 15): the hash of mu and w1Encode (Algorithm 28) of w1.</summary>
    private static byte[] Challenge(Parameters p, byte[] mu, int[][] w1)
    {
        int bits = Bits(((Q - 1) / (2 * p.Gamma2)) - 1);
        var output = new byte[32 * bits * p.K];
        int at = 0;
        foreach (int[] w in w1)
        {
            Pack(w, bits, output, ref at);
        }
        return Keccak.Shake256(p.Strength / 4, mu, output);
    }

    /// <summary>The public and the private key that a seed of 32 bytes makes (Algorithm 6).</summary>
    internal static (byte[] PublicKey, byte[] PrivateKey) Generate(Parameters p, byte[] seed)
    {
        byte[] expanded = Keccak.Shake256(128, seed, new[] { (byte)p.K, (byte)p.L });
        int[][] s = Enumerable.Range(0, p.L + p.K).Select(i => Bounded(p, expanded[32..96], i)).ToArray();
        return Keys(p, expanded[..32], expanded[96..], s);
    }

    /// <summary>The keys of these parts (Algorithm 6 from line 5); <paramref name="s"/> is s1 and s2.</summary>
    private static (byte[] PublicKey, byte[] PrivateKey) Keys(Parameters p, byte[] rho, byte[] key, int[][] s)
    {
        int[][] t = Product(Matrix(p, rho), Array.ConvertAll(s[..p.L], Ntt));
        var publicKey = new byte[p.PublicSize];
        var privateKey = new byte[p.PrivateSize];
        rho.CopyTo(publicKey, 0);
        rho.CopyTo(privateKey, 0);
        key.CopyTo(privateKey, 32);
        int at = 32;
        int bits = Bits(2 * p.Eta);
        int low = 128 + (32 * bits * s.Length);
        for (int r = 0; r < p.K; r++)
        {
            InverseNtt(t[r]);
            var high = new int[256];
            var rest = new int[256];
            for (int i = 0; i < 256; i++)
            {
                int x = Mod((long)t[r][i] + s[p.L + r][i]);
                high[i] = (x + Half - 1) >> D;
                rest[i] = Half - (x - (high[i] << D));
            }
            Pack(high, 23 - D, publicKey, ref at);
            Pack(rest, D, privateKey, ref low);
        }
        Keccak.Shake256(64, publicKey).CopyTo(privateKey, 64);
        at = 128;
        foreach (int[] w in s)
        {
            Pack(From(p.Eta, w), bits, privateKey, ref at);
        }
        return (publicKey, privateKey);
    }

    /// <summary>s1, s2 and t0 of a private key (Algorithm 25).</summary>
    private static int[][] Secrets(Parameters p, byte[] data)
    {
        int bits = Bits(2 * p.Eta);
        var output = new int[p.L + (2 * p.K)][];
        int at = 128;
        for (int i = 0; i < output.Length; i++)
        {
            bool last = i >= p.L + p.K;
            output[i] = From(last ? Half : p.Eta, Unpack(data, at, last ? D : bits));
            at += 32 * (last ? D : bits);
        }
        return output;
    }

    /// <summary>The public key that belongs to a private key.</summary>
    internal static byte[] PublicKeyOf(Parameters p, byte[] privateKey)
    {
        int[][] s = Secrets(p, privateKey)[..(p.L + p.K)];
        (byte[] publicKey, byte[] same) = Keys(p, privateKey[..32], privateKey[32..64], s);
        if (!same.AsSpan().SequenceEqual(privateKey) || s.Any(w => w.Any(x => Math.Abs(x) > p.Eta)))
        {
            throw new ArgumentException("the private key is not consistent");
        }
        return publicKey;
    }

    /// <summary>ML-DSA.Sign_internal (Algorithm 7). <paramref name="random"/> is 32 bytes, zeros to sign without.</summary>
    internal static byte[] SignInternal(Parameters p, byte[] privateKey, byte[] formatted, byte[] random)
    {
        int[][] s = Array.ConvertAll(Secrets(p, privateKey), Ntt);
        int[][] s1 = s[..p.L];
        int[][] s2 = s[p.L..(p.L + p.K)];
        int[][] t0 = s[(p.L + p.K)..];
        int[][][] matrix = Matrix(p, privateKey[..32]);
        byte[] mu = Keccak.Shake256(64, privateKey[64..128], formatted);
        byte[] rho = Keccak.Shake256(64, privateKey[32..64], random, mu);
        int bits = Bits(p.Gamma1);
        for (int kappa = 0; ; kappa += p.L)
        {
            var y = new int[p.L][];
            for (int r = 0; r < p.L; r++) // ExpandMask (Algorithm 34)
            {
                int number = kappa + r;
                y[r] = From(p.Gamma1, Unpack(
                    Keccak.Shake256(32 * bits, rho, new[] { (byte)number, (byte)(number >> 8) }), 0, bits));
            }
            int[][] w = Product(matrix, Array.ConvertAll(y, Ntt));
            foreach (int[] poly in w)
            {
                InverseNtt(poly);
            }
            byte[] challenge = Challenge(p, mu, Array.ConvertAll(w,
                poly => Array.ConvertAll(poly, x => Decompose(x, p.Gamma2).High)));
            int[] c = Ntt(SampleInBall(p, challenge));
            int[][] z = Times(c, s1);
            for (int r = 0; r < p.L; r++)
            {
                for (int i = 0; i < 256; i++)
                {
                    z[r][i] = Mod((long)z[r][i] + y[r][i]);
                }
            }
            int[][] cs2 = Times(c, s2);
            int low = 0;
            for (int r = 0; r < p.K; r++)
            {
                for (int i = 0; i < 256; i++)
                {
                    w[r][i] = Mod((long)w[r][i] - cs2[r][i]);
                    low = Math.Max(low, Math.Abs(Decompose(w[r][i], p.Gamma2).Low));
                }
            }
            if (Norm(z) >= p.Gamma1 - p.Beta || low >= p.Gamma2 - p.Beta)
            {
                continue;
            }
            int[][] ct0 = Times(c, t0);
            if (Norm(ct0) >= p.Gamma2 || Hints(p, w, ct0) is not byte[] hints)
            {
                continue;
            }
            var output = new byte[p.SignatureSize];
            challenge.CopyTo(output, 0);
            int at = challenge.Length;
            foreach (int[] poly in z)
            {
                Pack(From(p.Gamma1, Array.ConvertAll(poly, Centered)), bits, output, ref at);
            }
            hints.CopyTo(output, at);
            return output;
        }
    }

    /// <summary>MakeHint and HintBitPack (Algorithms 39 and 20), or null if there are too many hints.</summary>
    private static byte[]? Hints(Parameters p, int[][] w, int[][] ct0)
    {
        var output = new byte[p.Omega + p.K];
        int count = 0;
        for (int r = 0; r < p.K; r++)
        {
            for (int i = 0; i < 256; i++)
            {
                if (Decompose(Mod((long)w[r][i] + ct0[r][i]), p.Gamma2).High != Decompose(w[r][i], p.Gamma2).High)
                {
                    if (count == p.Omega)
                    {
                        return null;
                    }
                    output[count++] = (byte)i;
                }
            }
            output[p.Omega + r] = (byte)count;
        }
        return output;
    }

    /// <summary>HintBitUnpack (Algorithm 21), or null if they are not written as they must be.</summary>
    private static bool[][]? ReadHints(Parameters p, ReadOnlySpan<byte> data)
    {
        var output = new bool[p.K][];
        int index = 0;
        for (int r = 0; r < p.K; r++)
        {
            output[r] = new bool[256];
            int end = data[p.Omega + r];
            if (end < index || end > p.Omega)
            {
                return null;
            }
            for (int first = index; index < end; index++)
            {
                if (index > first && data[index - 1] >= data[index])
                {
                    return null;
                }
                output[r][data[index]] = true;
            }
        }
        for (; index < p.Omega; index++)
        {
            if (data[index] != 0)
            {
                return null;
            }
        }
        return output;
    }

    /// <summary>ML-DSA.Verify_internal (Algorithm 8).</summary>
    internal static bool VerifyInternal(Parameters p, byte[] publicKey, byte[] formatted, byte[] signature)
    {
        if (publicKey.Length != p.PublicSize || signature.Length != p.SignatureSize)
        {
            return false;
        }
        int at = p.Strength / 4;
        byte[] challenge = signature[..at];
        int bits = Bits(p.Gamma1);
        var z = new int[p.L][];
        for (int r = 0; r < p.L; r++)
        {
            z[r] = From(p.Gamma1, Unpack(signature, at, bits));
            at += 32 * bits;
            if (z[r].Any(x => Math.Abs(x) >= p.Gamma1 - p.Beta))
            {
                return false;
            }
        }
        if (ReadHints(p, signature.AsSpan(at)) is not bool[][] hints)
        {
            return false;
        }
        byte[] mu = Keccak.Shake256(64, Keccak.Shake256(64, publicKey), formatted);
        int[] c = Ntt(SampleInBall(p, challenge));
        int steps = (Q - 1) / (2 * p.Gamma2);
        int[][] w1 = Product(Matrix(p, publicKey[..32]), Array.ConvertAll(z, Ntt));
        for (int r = 0; r < p.K; r++)
        {
            int[] t1 = Ntt(Array.ConvertAll(Unpack(publicKey, 32 + (320 * r), 23 - D), x => x << D));
            for (int i = 0; i < 256; i++)
            {
                w1[r][i] = Mod(w1[r][i] - ((long)c[i] * t1[i]));
            }
            InverseNtt(w1[r]);
            for (int i = 0; i < 256; i++) // UseHint (Algorithm 40)
            {
                (int high, int low) = Decompose(w1[r][i], p.Gamma2);
                w1[r][i] = hints[r][i] ? (high + (low > 0 ? 1 : steps - 1)) % steps : high;
            }
        }
        return Challenge(p, mu, w1).AsSpan().SequenceEqual(challenge);
    }
}
