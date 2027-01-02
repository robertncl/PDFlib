package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** ML-DSA and SLH-DSA (FIPS 204 and 205), SHA-3 and SHAKE. */
class PostQuantumTest {

    private static final TrustTest.Shared SHARED = TrustTest.Shared.read("post-quantum.txt");
    private static final Map<String, byte[]> ITEMS = SHARED.items();
    private static final OffsetDateTime TIME = OffsetDateTime.parse("2025-06-01T12:00:00Z");

    private static List<String[]> vectors(String kind) throws IOException {
        Path file = Path.of("..", "testdata", "post-quantum.txt");
        try (Stream<String> lines = Files.lines(file, StandardCharsets.UTF_8)) {
            return lines.filter(line -> line.startsWith(kind + " ")).map(line -> line.split(" ")).toList();
        }
    }

    private static byte[] hex(String text) {
        return text.equals("-") ? new byte[0] : HexFormat.of().parseHex(text);
    }

    private static String sha256(byte[] data) {
        return HexFormat.of().formatHex(Signer.hash("SHA-256", data));
    }

    private static PostQuantum.Scheme scheme(String name) {
        return PostQuantum.SCHEMES.values().stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow();
    }

    private static boolean verify(PostQuantum.Scheme p, byte[] publicKey, byte[] message, byte[] signature) {
        return p instanceof MlDsa.Parameters ml ? MlDsa.verifyInternal(ml, publicKey, message, signature)
                : SlhDsa.verifyInternal((SlhDsa.Parameters) p, publicKey, message, signature);
    }

    private static byte[] signed(Signer signer, SignatureOptions options) {
        Document doc = new Document();
        doc.addPage();
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        editor.sign(signer, options.time(TIME));
        return editor.toBytes(true);
    }

    private static byte[] signed(Signer signer) {
        return signed(signer, new SignatureOptions());
    }

    private static Signer signer(String key, String certificate) {
        return Signer.fromDer(ITEMS.get(key), List.of(ITEMS.get(certificate)), null);
    }

    @TestFactory
    Stream<DynamicTest> sharedCases() {
        assertEquals(22, SHARED.cases().size());
        return SHARED.tests();
    }

    @Test
    void digests() throws IOException {
        List<String[]> found = vectors("digest");
        assertEquals(50, found.size());
        for (String[] v : found) {
            byte[] data = hex(v[2]);
            int third = data.length / 3;
            assertEquals(v[3], HexFormat.of().formatHex(Signer.hash(v[1], Arrays.copyOf(data, third),
                    Arrays.copyOfRange(data, third, data.length))), v[1] + " " + data.length);
        }
    }

    @Test
    void keysOfNist() throws IOException {
        List<String[]> found = vectors("key");
        assertEquals(3, found.size());
        for (String[] v : found) {
            MlDsa.Parameters p = (MlDsa.Parameters) scheme(v[1]);
            MlDsa.Keys keys = MlDsa.generate(p, hex(v[2]));
            assertEquals(v[3], sha256(keys.publicKey()));
            assertEquals(v[4], sha256(keys.privateKey()));
            assertArrayEquals(keys.publicKey(), MlDsa.publicKey(p, keys.privateKey()));
        }
    }

    @TestFactory
    Stream<DynamicTest> signaturesOfNist() throws IOException {
        List<String[]> found = vectors("sign");
        assertEquals(15, found.size());
        return found.stream().map(v -> DynamicTest.dynamicTest(v[1], () -> {
            PostQuantum.Scheme p = scheme(v[1]);
            byte[] key = hex(v[2]);
            byte[] data = hex(v[3]);
            byte[] signature = p instanceof MlDsa.Parameters ml ? MlDsa.signInternal(ml, key, data, new byte[32])
                    : SlhDsa.signInternal((SlhDsa.Parameters) p, key, data, null);
            assertEquals(v[4], sha256(signature));
            assertEquals(p.signatureSize(), signature.length);
            byte[] publicKey = p instanceof MlDsa.Parameters ml ? MlDsa.publicKey(ml, key)
                    : Arrays.copyOfRange(key, key.length / 2, key.length);
            assertTrue(verify(p, publicKey, data, signature));
            assertFalse(verify(p, publicKey, Arrays.copyOf(data, data.length + 1), signature));
            assertFalse(verify(p, publicKey, data, Arrays.copyOf(signature, signature.length + 1)));
            assertFalse(verify(p, Arrays.copyOf(publicKey, publicKey.length - 1), data, signature));
            for (int i = 0; i < signature.length; i += signature.length / 9) {
                byte[] changed = signature.clone();
                changed[i] ^= 64;
                assertFalse(verify(p, publicKey, data, changed), "byte " + i);
            }
        }));
    }

    @Test
    void signaturesThatNistChanged() throws IOException {
        List<String[]> found = vectors("verify");
        assertEquals(5, found.size());
        for (String[] v : found) {
            assertEquals(v[5].equals("good"), verify(scheme(v[1]), hex(v[2]), hex(v[3]), hex(v[4])),
                    String.join(" ", Arrays.copyOfRange(v, 6, v.length)));
        }
    }

    /** Another way to write the same hints would be another signature that is good (FIPS 204, D.3). */
    @Test
    void hintsAreWrittenInOneWay() {
        MlDsa.Parameters p = (MlDsa.Parameters) scheme("ML-DSA-44");
        MlDsa.Keys keys = MlDsa.generate(p, new byte[32]);
        byte[] message = {'x'};
        byte[] signature = p.sign(keys.privateKey(), message, new byte[32]);
        assertTrue(p.verify(keys.publicKey(), message, signature));
        int hints = signature.length - 84;
        int ends = signature.length - 4;
        assertTrue(signature[ends] >= 2 && signature[ends + 3] < 80);
        byte[] swapped = signature.clone();
        swapped[hints] = signature[hints + 1];
        swapped[hints + 1] = signature[hints];
        byte[] twice = signature.clone();
        twice[hints + 1] = signature[hints];
        byte[] unused = signature.clone();
        unused[hints + 79] = 1;
        byte[] back = signature.clone();
        back[ends] = (byte) (signature[ends + 1] + 1);
        byte[] tooMany = signature.clone();
        tooMany[ends + 3] = 81;
        for (byte[] changed : List.of(swapped, twice, unused, back, tooMany)) {
            assertFalse(p.verify(keys.publicKey(), message, changed));
        }
    }

    @TestFactory
    Stream<DynamicTest> theSameDocumentFromEachLibrary() throws IOException {
        List<String[]> found = vectors("document");
        assertEquals(4, found.size());
        return found.stream().map(v -> DynamicTest.dynamicTest(v[1], () -> {
            PostQuantum.PrivateKey key = PostQuantum.PrivateKey.fromDer(ITEMS.get(v[2]));
            byte[] random = key.scheme() instanceof MlDsa.Parameters ? new byte[32] : null; // without random bytes
            byte[] data = signed(Signer.external(List.of(ITEMS.get(v[1])),
                    message -> key.scheme().sign(key.data(), message, random), null));
            assertEquals(v[3] + " " + v[4], data.length + " " + sha256(data));
        }));
    }

    private static String digestOf(String item, String digest) {
        return Signer.external(List.of(ITEMS.get(item)), data -> data, digest).digest();
    }

    @Test
    void digestOfTheSigner() {
        assertEquals("SHA-512", digestOf("ml-dsa-44", null));
        assertEquals("SHA-512", digestOf("ml-dsa-87", null));
        assertEquals("SHA-256", digestOf("slh-dsa-sha2-128f", null));
        assertEquals("SHAKE128", digestOf("slh-dsa-shake-128f", null));
        assertEquals("SHA-256", digestOf("rsa", null));
        assertEquals("SHA-384", digestOf("ml-dsa-65", "sha384"));
        assertEquals("SHAKE256", digestOf("ml-dsa-87", "shake-256"));
        assertEquals(List.of("SHA-256", "SHA-512", "SHA-512", "SHAKE128", "SHAKE256", "SHAKE256"),
                SlhDsa.SETS.stream().filter(p -> p.name().endsWith("s")).map(SlhDsa.Parameters::digest).toList());
        for (String[] weak : new String[][] {{"ml-dsa-65", "SHA-256"}, {"ml-dsa-87", "SHA-384"},
                {"ml-dsa-65", "SHAKE128"}}) {
            assertEquals(weak[1] + " is too weak for a key of " + weak[0].toUpperCase(java.util.Locale.ROOT),
                    assertThrows(IllegalArgumentException.class, () -> digestOf(weak[0], weak[1])).getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> digestOf("rsa", "SHAKE256"));
        assertThrows(IllegalArgumentException.class, () -> digestOf("ml-dsa-44", "SHA3-256"));
    }

    @Test
    void otherDigests() {
        for (String digest : List.of("SHA-256", "SHA-384", "SHAKE128", "SHAKE256")) {
            SignatureInfo info = new PdfReader(signed(Signer.fromDer(ITEMS.get("ml-dsa-44-seed"),
                    List.of(ITEMS.get("ml-dsa-44")), digest))).getSignatures().get(0);
            assertTrue(info.valid());
            assertEquals(digest, info.digest());
        }
    }

    @Test
    void signaturesAreRandom() {
        Signer signer = signer("ml-dsa-44-seed", "ml-dsa-44");
        byte[] first = signed(signer);
        byte[] second = signed(signer);
        assertEquals(first.length, second.length);
        assertFalse(Arrays.equals(first, second));
        assertTrue(new PdfReader(first).getSignatures().get(0).valid());
        assertTrue(new PdfReader(second).getSignatures().get(0).valid());
    }

    @Test
    void changedDocuments() {
        byte[] data = signed(signer("ml-dsa-65-key", "ml-dsa-65"), new SignatureOptions().reason("Agreed"));
        SignatureInfo info = new PdfReader(data).getSignatures().get(0);
        assertTrue(info.valid() && info.intact() && info.coversDocument());
        assertEquals("Ann Example", info.signer());
        byte[] changed = new String(data, StandardCharsets.ISO_8859_1).replace("(Agreed)", "(Denied)")
                .getBytes(StandardCharsets.ISO_8859_1);
        info = new PdfReader(changed).getSignatures().get(0);
        assertFalse(info.intact());
        assertEquals("the document was changed after it was signed", info.problem());
    }

    @Test
    void certifyingAndSigningTwice() {
        byte[] first = signed(signer("slh-dsa-sha2-128f-key", "slh-dsa-sha2-128f"),
                new SignatureOptions().certify(Certification.FORM_FILLING));
        Editor editor = new Editor(new PdfReader(first));
        editor.sign(signer("ml-dsa-44-seed", "ml-dsa-44"), new SignatureOptions().time(TIME));
        PdfReader reader = new PdfReader(editor.toBytes(true));
        assertEquals(List.of(true, true), reader.getSignatures().stream().map(SignatureInfo::valid).toList());
        assertTrue(reader.changesSince(reader.getSignatures().get(0)).stream().allMatch(DocumentChange::allowed));
    }

    private static void refused(String problem, byte[] key, String certificate) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> Signer.fromDer(key, List.of(ITEMS.get(certificate)), null)).getMessage();
        assertEquals("the private key does not belong to the first certificate"
                + (problem.isEmpty() ? "" : " (" + problem + ")"), message);
    }

    private static byte[] pkcs8(String scheme, byte[] inner) {
        return Asn1.sequence(Asn1.integer(0), Asn1.sequence(Asn1.oid(scheme(scheme).oid())), Asn1.octets(inner));
    }

    @Test
    void badPrivateKeys() {
        refused("the private key is not consistent", ITEMS.get("ml-dsa-44-inconsistent"), "ml-dsa-44");
        refused("the private key is not the one that its seed makes", ITEMS.get("ml-dsa-44-not-the-seeds"),
                "ml-dsa-44");
        refused("", ITEMS.get("ml-dsa-65-key"), "ml-dsa-44");
        refused("", ITEMS.get("slh-dsa-sha2-128f-key"), "ml-dsa-44");
        byte[] seed = ITEMS.get("ml-dsa-44-seed");
        refused("not an unencrypted PKCS #8 private key", Arrays.copyOf(seed, seed.length - 1), "ml-dsa-44");
        refused("not an unencrypted PKCS #8 private key", new byte[0], "ml-dsa-44");
        for (byte[] inner : List.of(Asn1.tlv(0x80, new byte[31]), Asn1.octets(new byte[2559]),
                Asn1.sequence(Asn1.octets(new byte[33]), Asn1.octets(new byte[2560])))) {
            refused("the private key has a wrong size", pkcs8("ML-DSA-44", inner), "ml-dsa-44");
        }
        refused("the private key has a wrong size", pkcs8("SLH-DSA-SHA2-128f", new byte[63]), "slh-dsa-sha2-128f");
        refused("not an ML-DSA or SLH-DSA key", Asn1.sequence(Asn1.integer(0), Asn1.sequence(Asn1.oid("1.2.3")),
                Asn1.octets(new byte[0])), "ml-dsa-44");
    }

    /** SLH-DSA keys have the root of their tree in them: the check of what was signed finds a wrong one. */
    @Test
    void privateKeyWithWrongRootSignsNothing() {
        byte[] data = new byte[64];
        data[63] = 1;
        PostQuantum.PrivateKey key = PostQuantum.PrivateKey.fromDer(pkcs8("SLH-DSA-SHA2-128f", data));
        assertThrows(IllegalStateException.class, () -> key.sign(new byte[] {'x'}));
    }

    @Test
    void whatCertificatesCannotDo() {
        assertThrows(IllegalArgumentException.class, () -> digestOf("odd-key", null));
        Signer signer = Signer.external(List.of(ITEMS.get("ml-dsa-44")), data -> new byte[2419], null);
        assertEquals("RSA-PSS needs an RSA key",
                assertThrows(IllegalArgumentException.class, signer::withPss).getMessage());
        assertEquals("the signature is 2419 bytes, not the 2420 of the key",
                assertThrows(IllegalArgumentException.class, () -> signed(signer)).getMessage());
    }

    @Test
    void workIsCounted() {
        assertEquals(List.of(4100L, 5500L, 8100L, 6358L), Stream.of("ml-dsa-44", "ml-dsa-65", "ml-dsa-87",
                "slh-dsa-sha2-128f").map(i -> Signatures.keyWork(CertificateInfo.fromDer(ITEMS.get(i)))).toList());
    }

    /** As a key store of a Java that knows these keys gives them. */
    private record StoredKey(String getAlgorithm, byte[] getEncoded) implements PrivateKey {
        @Override
        public String getFormat() {
            return "PKCS#8";
        }
    }

    @Test
    void keysOfKeyStores() throws Exception {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        var certificate = factory.generateCertificate(new java.io.ByteArrayInputStream(ITEMS.get("ml-dsa-44")));
        Signer signer = Signer.of(new StoredKey("ML-DSA", ITEMS.get("ml-dsa-44-both")), List.of(certificate), null);
        assertTrue(new PdfReader(signed(signer)).getSignatures().get(0).valid());
        assertThrows(IllegalArgumentException.class,
                () -> Signer.of(new StoredKey("ML-DSA", ITEMS.get("ml-dsa-65-key")), List.of(certificate), null));
    }
}
