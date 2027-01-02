package io.github.robertncl.pdflib;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Signatures that quantum computers are not expected to break, as certificates, keys and CMS have
 * them: ML-DSA (RFC 9881 and 9882) and SLH-DSA (RFC 9909 and 9814), without a context and without
 * hashing the message first.
 */
final class PostQuantum {

    private static final SecureRandom RANDOM = new SecureRandom();

    /** A parameter set. */
    interface Scheme {
        String name();

        /** The identifier that both keys and signatures have. */
        String oid();

        int publicSize();

        int signatureSize();

        /** The bits of strength that a message digest must have against collisions. */
        int strength();

        /** The digest of the signed attributes' content that the standards name. */
        String digest();

        /** About how many microseconds a check takes in Python. */
        int work();

        /** How many random bytes a signature takes. */
        int randomSize();

        /** The private key that a PKCS #8 file holds: its own bytes, and the public key. */
        PrivateKey readPrivate(byte[] data);

        byte[] sign(byte[] privateKey, byte[] message, byte[] random);

        boolean verify(byte[] publicKey, byte[] message, byte[] signature);
    }

    /** The parameter sets by identifier. */
    static final Map<String, Scheme> SCHEMES = new HashMap<>();
    private static final Map<String, Integer> STRENGTHS = Map.of(
            "SHA-256", 128, "SHA-384", 192, "SHA-512", 256, "SHAKE128", 128, "SHAKE256", 256);

    static {
        for (Scheme scheme : MlDsa.SETS) {
            SCHEMES.put(scheme.oid(), scheme);
        }
        for (Scheme scheme : SlhDsa.SETS) {
            SCHEMES.put(scheme.oid(), scheme);
        }
    }

    private PostQuantum() {
    }

    /** A public key. */
    record PublicKey(Scheme scheme, byte[] data) {

        /** The key of a SubjectPublicKeyInfo, or null if it is of another kind, or damaged. */
        static PublicKey of(Asn1.Node spki) {
            Asn1.Node algorithm = spki.child(0, Asn1.SEQUENCE);
            Scheme scheme = SCHEMES.get(algorithm.child(0, Asn1.OID).toOid());
            byte[] bits = spki.child(1, Asn1.BIT_STRING).content();
            if (scheme == null || algorithm.children().size() != 1 || bits.length != scheme.publicSize() + 1
                    || bits[0] != 0) {
                return null;
            }
            return new PublicKey(scheme, Arrays.copyOfRange(bits, 1, bits.length));
        }

        boolean verify(byte[] message, byte[] signature) {
            return scheme.verify(data, message, signature);
        }
    }

    /** A private key and its public key. */
    record PrivateKey(Scheme scheme, byte[] data, byte[] publicKey) {

        static PrivateKey fromDer(byte[] der) {
            try {
                Asn1.Node node = Asn1.parse(der);
                Scheme scheme = SCHEMES.get(node.child(1, Asn1.SEQUENCE).child(0, Asn1.OID).toOid());
                if (scheme == null) {
                    throw new IllegalArgumentException("not an ML-DSA or SLH-DSA key");
                }
                return scheme.readPrivate(node.child(2).toOctets());
            } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
                throw new IllegalArgumentException("not an unencrypted PKCS #8 private key");
            }
        }

        byte[] sign(byte[] message) {
            // Random, so that faults while signing tell less (FIPS 204, 3.4; FIPS 205, 9.2).
            byte[] random = new byte[scheme.randomSize()];
            RANDOM.nextBytes(random);
            byte[] signature = scheme.sign(data, message, random);
            if (!scheme.verify(publicKey, message, signature)) {
                throw new IllegalStateException("a signature failed a self-check");
            }
            return signature;
        }
    }

    static void checkDigest(Scheme scheme, String digest) {
        if (STRENGTHS.get(digest) < scheme.strength()) {
            throw new IllegalArgumentException(digest + " is too weak for a key of " + scheme.name());
        }
    }
}
