using System.Security.Cryptography;

namespace PdfLib;

/// <summary>
/// Signatures that quantum computers are not expected to break, as certificates, keys and CMS have
/// them: ML-DSA (RFC 9881 and 9882) and SLH-DSA (RFC 9909 and 9814), without a context and without
/// hashing the message first.
/// </summary>
internal static class PostQuantum
{
    /// <summary>The parameter sets, by the identifier that both keys and signatures have.</summary>
    internal static readonly Dictionary<string, IScheme> Schemes =
        MlDsa.Sets.Concat<IScheme>(SlhDsa.Sets).ToDictionary(scheme => scheme.Oid);

    /// <summary>A parameter set.</summary>
    internal interface IScheme
    {
        string Name { get; }

        string Oid { get; }

        int PublicSize { get; }

        int SignatureSize { get; }

        /// <summary>The bits of strength that a message digest must have against collisions.</summary>
        int Strength { get; }

        /// <summary>The digest of the signed attributes' content that the standards name.</summary>
        string Digest { get; }

        /// <summary>About how many microseconds a check takes in Python.</summary>
        int Work { get; }

        /// <summary>How many random bytes a signature takes.</summary>
        int RandomSize { get; }

        /// <summary>The private key that a PKCS #8 file holds: its own bytes, and the public key.</summary>
        PrivateKey ReadPrivate(byte[] data);

        byte[] Sign(byte[] privateKey, byte[] message, byte[] random);

        bool Verify(byte[] publicKey, byte[] message, byte[] signature);
    }

    /// <summary>A public key.</summary>
    internal sealed record PublicKey(IScheme Scheme, byte[] Data)
    {
        /// <summary>The key of a SubjectPublicKeyInfo, or null if it is of another kind, or damaged.</summary>
        internal static PublicKey? Of(Asn1.Node spki)
        {
            Asn1.Node algorithm = spki.Child(0, Asn1.Sequence);
            byte[] bits = spki.Child(1, Asn1.BitString).Content;
            if (!Schemes.TryGetValue(algorithm.Child(0, Asn1.Oid).ToOid(), out IScheme? scheme)
                || algorithm.Children().Count != 1 || bits.Length != scheme.PublicSize + 1 || bits[0] != 0)
            {
                return null;
            }
            return new PublicKey(scheme, bits[1..]);
        }

        internal bool Verify(byte[] message, byte[] signature) => Scheme.Verify(Data, message, signature);
    }

    /// <summary>A private key and its public key.</summary>
    internal sealed record PrivateKey(IScheme Scheme, byte[] Data, byte[] PublicKey)
    {
        internal static PrivateKey FromDer(byte[] der)
        {
            try
            {
                Asn1.Node node = Asn1.Parse(der);
                if (!Schemes.TryGetValue(node.Child(1, Asn1.Sequence).Child(0, Asn1.Oid).ToOid(), out IScheme? scheme))
                {
                    throw new ArgumentException("not an ML-DSA or SLH-DSA key");
                }
                return scheme.ReadPrivate(node.Child(2).ToOctets());
            }
            catch (Asn1.Asn1Exception)
            {
                throw new ArgumentException("not an unencrypted PKCS #8 private key");
            }
        }

        internal byte[] Sign(byte[] message)
        {
            // Random, so that faults while signing tell less (FIPS 204, 3.4; FIPS 205, 9.2).
            byte[] signature = Scheme.Sign(Data, message, RandomNumberGenerator.GetBytes(Scheme.RandomSize));
            if (!Scheme.Verify(PublicKey, message, signature))
            {
                throw new InvalidOperationException("a signature failed a self-check");
            }
            return signature;
        }
    }

    internal static void CheckDigest(IScheme scheme, string digest)
    {
        int strength = digest switch
        {
            "SHA-256" or "SHAKE128" => 128,
            "SHA-384" => 192,
            _ => 256,
        };
        if (strength < scheme.Strength)
        {
            throw new ArgumentException($"{digest} is too weak for a key of {scheme.Name}");
        }
    }
}
