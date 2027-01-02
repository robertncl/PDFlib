using System.Buffers.Binary;
using System.Security.Cryptography;

namespace PdfLib;

/// <summary>
/// SLH-DSA, the stateless hash-based digital signature standard (FIPS 205), whose safety rests on
/// that of hash functions alone: signing and verifying. Signing with one of the sets for small
/// signatures (128s, 192s, 256s) takes millions of hashes.
/// </summary>
internal static class SlhDsa
{
    private const int WotsHash = 0;
    private const int WotsPk = 1;
    private const int TreeNode = 2;
    private const int ForsTree = 3;
    private const int ForsRoots = 4;
    private const int WotsPrf = 5;
    private const int ForsPrf = 6;

    internal static readonly Parameters[] Sets = MakeSets();

    private static Parameters[] MakeSets()
    {
        var shapes = new (string Name, int N, int H, int D, int A, int K, int M)[]
        {
            ("128s", 16, 63, 7, 12, 14, 30), ("128f", 16, 66, 22, 6, 33, 34), ("192s", 24, 63, 7, 14, 17, 39),
            ("192f", 24, 66, 22, 8, 33, 42), ("256s", 32, 64, 8, 14, 22, 47), ("256f", 32, 68, 17, 9, 35, 49),
        };
        return new[] { ("SHA2", 20), ("SHAKE", 26) }.SelectMany(family => shapes.Select((s, i) =>
            new Parameters($"SLH-DSA-{family.Item1}-{s.Name}",
                "2.16.840.1.101.3.4.3." + (family.Item2 + i).ToString(System.Globalization.CultureInfo.InvariantCulture),
                s.N, s.H, s.D, s.A, s.K, s.M))).ToArray();
    }

    /// <summary>A parameter set (Table 2).</summary>
    internal sealed record Parameters(string Name, string Oid, int N, int H, int D, int A, int K, int M) : PostQuantum.IScheme
    {
        internal bool Shake { get; } = Name.Contains("SHAKE", StringComparison.Ordinal);

        internal int Chains => (2 * N) + 3;

        /// <summary>Of each tree of the hypertree.</summary>
        internal int Height => H / D;

        public int PublicSize => 2 * N;

        public int SignatureSize => (1 + (K * (1 + A)) + H + (D * Chains)) * N;

        public int Strength => 8 * N;

        public string Digest => Shake // RFC 9814, 4
            ? N == 16 ? "SHAKE128" : "SHAKE256"
            : N == 16 ? "SHA-256" : "SHA-512";

        public int Work => (8 * D * Chains) + (K * A);

        public int RandomSize => N;

        public PostQuantum.PrivateKey ReadPrivate(byte[] data)
        {
            if (data.Length != 4 * N)
            {
                throw new ArgumentException("the private key has a wrong size");
            }
            return new PostQuantum.PrivateKey(this, data, data[(2 * N)..]);
        }

        /// <summary>slh_sign (Algorithm 22), without a context.</summary>
        public byte[] Sign(byte[] privateKey, byte[] message, byte[] random) =>
            SignInternal(this, privateKey, Asn1.Concat(new byte[2], message), random);

        /// <summary>slh_verify (Algorithm 24), without a context.</summary>
        public bool Verify(byte[] publicKey, byte[] message, byte[] signature) =>
            VerifyInternal(this, publicKey, Asn1.Concat(new byte[2], message), signature);
    }

    /// <summary>
    /// The functions of section 11, for one public seed. Addresses (4.2) are made of a head (layer and
    /// tree), a type and three words, in the short form for SHA-2 (11.2).
    /// </summary>
    private sealed class Hashes
    {
        private readonly Parameters _p;
        private readonly byte[] _seed;
        private readonly byte[] _start; // the seed, filled up to a whole block for SHA-256
        private readonly byte[] _wideStart;

        internal Hashes(Parameters p, byte[] seed)
        {
            _p = p;
            _seed = seed;
            _start = seed.Concat(new byte[p.Shake ? 0 : 64 - p.N]).ToArray();
            _wideStart = p.Shake || p.N == 16 ? _start : seed.Concat(new byte[128 - p.N]).ToArray();
        }

        internal Parameters P => _p;

        /// <summary>The address of a type in a tree, with its three words still to be set.</summary>
        internal byte[] Address(int layer, ulong tree, int type)
        {
            var output = new byte[_p.Shake ? 32 : 22];
            output[_p.Shake ? 3 : 0] = (byte)layer;
            BinaryPrimitives.WriteUInt64BigEndian(output.AsSpan(_p.Shake ? 8 : 1), tree);
            output[^13] = (byte)type;
            return output;
        }

        /// <summary>F and PRF, or (with <paramref name="wide"/>) H and T: the address gets its words first.</summary>
        internal byte[] Hash(bool wide, byte[] address, int a, int b, int c, ReadOnlySpan<byte> first,
            ReadOnlySpan<byte> second = default)
        {
            Span<byte> words = address.AsSpan(address.Length - 12);
            BinaryPrimitives.WriteInt32BigEndian(words, a);
            BinaryPrimitives.WriteInt32BigEndian(words[4..], b);
            BinaryPrimitives.WriteInt32BigEndian(words[8..], c);
            if (_p.Shake)
            {
                Keccak shake = Keccak.Shake256();
                shake.Update(_seed);
                shake.Update(address);
                shake.Update(first);
                shake.Update(second);
                return shake.Squeeze(_p.N);
            }
            byte[] start = wide ? _wideStart : _start;
            var data = new byte[start.Length + address.Length + first.Length + second.Length];
            start.CopyTo(data, 0);
            address.CopyTo(data, start.Length);
            first.CopyTo(data.AsSpan(start.Length + address.Length));
            second.CopyTo(data.AsSpan(start.Length + address.Length + first.Length));
            return (start.Length == 64 ? SHA256.HashData(data) : SHA512.HashData(data))[.._p.N];
        }

        /// <summary>
        /// The message's digest (Algorithm 19, lines 5 to 10): for the FORS trees, and a tree and a leaf of the hypertree.
        /// </summary>
        internal (byte[] Digest, ulong Tree, int Leaf) Message(byte[] r, byte[] root, byte[] data)
        {
            byte[] digest;
            if (_p.Shake)
            {
                digest = Keccak.Shake256(_p.M, r, _seed, root, data);
            }
            else
            {
                string name = _p.N == 16 ? "SHA-256" : "SHA-512";
                digest = Pss.Mgf1(name, Asn1.Concat(r, _seed, Signer.Hash(name, r, _seed, root, data)), _p.M);
            }
            int first = ((_p.K * _p.A) + 7) / 8;
            int second = first + ((_p.H - _p.Height + 7) / 8);
            ulong tree = digest[first..second].Aggregate(0UL, (sum, b) => (sum << 8) | b);
            int leaf = digest[second..].Aggregate(0, (sum, b) => (sum << 8) | b);
            int bits = _p.H - _p.Height;
            return (digest[..first], bits == 64 ? tree : tree & ((1UL << bits) - 1), leaf & ((1 << _p.Height) - 1));
        }

        /// <summary>chain (Algorithm 5).</summary>
        internal byte[] Chain(byte[] x, int start, int end, byte[] address, int leaf, int i)
        {
            for (int j = start; j < end; j++)
            {
                x = Hash(false, address, leaf, i, j, x);
            }
            return x;
        }

        /// <summary>
        /// The root of a tree, from a leaf and the nodes beside the way up; <paramref name="first"/> is the number
        /// of the tree's first leaf.
        /// </summary>
        internal byte[] Climb(byte[] node, ReadOnlySpan<byte> path, int height, byte[] address, int pair, int index, int first)
        {
            index += first;
            for (int j = 0; j < height; j++)
            {
                ReadOnlySpan<byte> beside = path.Slice(j * _p.N, _p.N);
                bool right = (index & 1) != 0;
                index >>= 1;
                node = right ? Hash(true, address, pair, j + 1, index, beside, node)
                    : Hash(true, address, pair, j + 1, index, node, beside);
            }
            return node;
        }

        /// <summary>A tree's root, writing the nodes beside the way from the leaf <paramref name="index"/> to it.</summary>
        internal byte[] Tree(byte[][] leaves, byte[] address, int pair, int first, int index, MemoryStream path)
        {
            for (int height = 1; leaves.Length > 1; height++)
            {
                path.Write(leaves[index ^ 1]);
                first >>= 1;
                index >>= 1;
                var above = new byte[leaves.Length / 2][];
                for (int i = 0; i < above.Length; i++)
                {
                    above[i] = Hash(true, address, pair, height, first + i, leaves[2 * i], leaves[(2 * i) + 1]);
                }
                leaves = above;
            }
            return leaves[0];
        }
    }

    /// <summary>base_2b (Algorithm 4).</summary>
    private static int[] Digits(byte[] data, int bits, int count)
    {
        var output = new int[count];
        int at = 0;
        int held = 0;
        int total = 0;
        for (int i = 0; i < count; i++)
        {
            for (; held < bits; held += 8)
            {
                total = (total << 8) | data[at++];
            }
            held -= bits;
            output[i] = (total >> held) & ((1 << bits) - 1);
            total &= (1 << held) - 1;
        }
        return output;
    }

    /// <summary>How far along each chain the signature of <paramref name="message"/> is (Algorithm 7, lines 1 to 7).</summary>
    private static int[] Steps(Parameters p, byte[] message)
    {
        int[] digits = Digits(message, 4, 2 * p.N);
        int checksum = digits.Sum(digit => 15 - digit);
        return digits.Concat(new[] { checksum >> 8, (checksum >> 4) & 15, checksum & 15 }).ToArray();
    }

    /// <summary>slh_verify_internal (Algorithm 20).</summary>
    internal static bool VerifyInternal(Parameters p, byte[] publicKey, byte[] message, byte[] signature)
    {
        int n = p.N;
        if (publicKey.Length != p.PublicSize || signature.Length != p.SignatureSize)
        {
            return false;
        }
        byte[] root = publicKey[n..];
        var hashes = new Hashes(p, publicKey[..n]);
        (byte[] digest, ulong tree, int leaf) = hashes.Message(signature[..n], root, message);
        int at = n;
        // The FORS public key (Algorithm 17).
        byte[] trees = hashes.Address(0, tree, ForsTree);
        int[] indices = Digits(digest, p.A, p.K);
        var roots = new byte[p.K][];
        for (int i = 0; i < p.K; i++)
        {
            int first = i << p.A;
            byte[] leafNode = hashes.Hash(false, trees, leaf, 0, first + indices[i], signature.AsSpan(at, n));
            roots[i] = hashes.Climb(leafNode, signature.AsSpan(at + n, p.A * n), p.A, trees, leaf, indices[i], first);
            at += (p.A + 1) * n;
        }
        byte[] node = hashes.Hash(true, hashes.Address(0, tree, ForsRoots), leaf, 0, 0, Asn1.Concat(roots));
        // The hypertree (Algorithms 13, 11 and 8).
        for (int layer = 0; layer < p.D; layer++)
        {
            int[] steps = Steps(p, node);
            byte[] chained = hashes.Address(layer, tree, WotsHash);
            var ends = new byte[steps.Length][];
            for (int i = 0; i < steps.Length; i++)
            {
                ends[i] = hashes.Chain(signature[at..(at + n)], steps[i], 15, chained, leaf, i);
                at += n;
            }
            node = hashes.Hash(true, hashes.Address(layer, tree, WotsPk), leaf, 0, 0, Asn1.Concat(ends));
            node = hashes.Climb(node, signature.AsSpan(at, p.Height * n), p.Height, hashes.Address(layer, tree, TreeNode),
                0, leaf, 0);
            at += p.Height * n;
            leaf = (int)(tree & ((1UL << p.Height) - 1));
            tree >>= p.Height;
        }
        return node.AsSpan().SequenceEqual(root);
    }

    /// <summary>
    /// The root of a tree of the hypertree, writing the signature of <paramref name="message"/> with its key
    /// <paramref name="leaf"/> (Algorithms 6, 7, 9 and 10).
    /// </summary>
    private static byte[] Xmss(Hashes hashes, byte[] secret, int layer, ulong tree, int leaf, byte[] message,
        MemoryStream output)
    {
        Parameters p = hashes.P;
        byte[] chained = hashes.Address(layer, tree, WotsHash);
        byte[] prf = hashes.Address(layer, tree, WotsPrf);
        byte[] compressed = hashes.Address(layer, tree, WotsPk);
        int[] steps = Steps(p, message);
        var leaves = new byte[1 << p.Height][];
        for (int pair = 0; pair < leaves.Length; pair++)
        {
            var ends = new byte[p.Chains][];
            for (int i = 0; i < ends.Length; i++)
            {
                byte[] x = hashes.Hash(false, prf, pair, i, 0, secret);
                int done = 0;
                if (pair == leaf)
                {
                    done = steps[i];
                    x = hashes.Chain(x, 0, done, chained, pair, i);
                    output.Write(x);
                }
                ends[i] = hashes.Chain(x, done, 15, chained, pair, i);
            }
            leaves[pair] = hashes.Hash(true, compressed, pair, 0, 0, Asn1.Concat(ends));
        }
        return hashes.Tree(leaves, hashes.Address(layer, tree, TreeNode), 0, 0, leaf, output);
    }

    /// <summary>slh_sign_internal (Algorithm 19). <paramref name="random"/> is n bytes, or null to sign without.</summary>
    internal static byte[] SignInternal(Parameters p, byte[] privateKey, byte[] message, byte[]? random)
    {
        int n = p.N;
        byte[] secret = privateKey[..n];
        byte[] prf = privateKey[n..(2 * n)];
        byte[] seed = privateKey[(2 * n)..(3 * n)];
        var hashes = new Hashes(p, seed);
        byte[] data = Asn1.Concat(random ?? seed, message);
        byte[] r = p.Shake ? Keccak.Shake256(n, prf, data)
            : (n == 16 ? HMACSHA256.HashData(prf, data) : HMACSHA512.HashData(prf, data))[..n];
        (byte[] digest, ulong tree, int leaf) = hashes.Message(r, privateKey[(3 * n)..], message);
        using var output = new MemoryStream(p.SignatureSize);
        output.Write(r);
        // FORS (Algorithms 14 to 17).
        byte[] trees = hashes.Address(0, tree, ForsTree);
        byte[] secrets = hashes.Address(0, tree, ForsPrf);
        int[] indices = Digits(digest, p.A, p.K);
        var roots = new byte[p.K][];
        for (int i = 0; i < p.K; i++)
        {
            int first = i << p.A;
            var leaves = new byte[1 << p.A][];
            for (int j = 0; j < leaves.Length; j++)
            {
                byte[] x = hashes.Hash(false, secrets, leaf, 0, first + j, secret);
                if (j == indices[i])
                {
                    output.Write(x);
                }
                leaves[j] = hashes.Hash(false, trees, leaf, 0, first + j, x);
            }
            roots[i] = hashes.Tree(leaves, trees, leaf, first, indices[i], output);
        }
        byte[] node = hashes.Hash(true, hashes.Address(0, tree, ForsRoots), leaf, 0, 0, Asn1.Concat(roots));
        // The hypertree (Algorithm 12).
        for (int layer = 0; layer < p.D; layer++)
        {
            node = Xmss(hashes, secret, layer, tree, leaf, node, output);
            leaf = (int)(tree & ((1UL << p.Height) - 1));
            tree >>= p.Height;
        }
        return output.ToArray();
    }
}
