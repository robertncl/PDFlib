package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Files choose the keys, the certificates and the number of the signatures they are checked with, so all of it has a
 * limit. The Python and .NET tests build the same files and expect the same results.
 */
class SignatureLimitsTest {

    private static final Path SIGNING = Path.of("..", "testdata", "signing");
    private static final byte[] SHA256 = Asn1.sequence(Asn1.oid("2.16.840.1.101.3.4.2.1"), Asn1.nul());
    private static final byte[] RSA = Asn1.sequence(Asn1.oid("1.2.840.113549.1.1.1"), Asn1.nul());
    private static final byte[] SIGNED_DATA = Asn1.oid("1.2.840.113549.1.7.2");
    private static final byte[] DATA = Asn1.sequence(Asn1.oid("1.2.840.113549.1.7.1"));
    private static final String UNREADABLE = "the signature cannot be read: ";
    private static final String CHANGED = "the document was changed after it was signed";

    /** Signature fields that share their Contents. Each signs one byte less of the file than the one before. */
    private static String signedFile(byte[] contents, int fields, String extra) {
        String hexed = HexFormat.of().formatHex(contents);
        int first = 17;
        int second = first + hexed.length() + 2;
        StringBuilder out = new StringBuilder("%PDF-1.7\n9 0 obj\n<").append(hexed).append(">\nendobj\n")
                .append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [")
                .append(IntStream.range(0, fields).mapToObj(i -> 10 + i + " 0 R").collect(Collectors.joining(" ")))
                .append("] >> >>\nendobj\n2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")
                .append("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] >>\nendobj\n");
        List<Integer> lengths = new ArrayList<>();
        for (int i = 0; i < fields; i++) {
            out.append(10 + i).append(" 0 obj\n<< /FT /Sig /T (S").append(i)
                    .append(") /V << /SubFilter /adbe.pkcs7.detached /ByteRange [0 ").append(first).append(' ')
                    .append(second).append(' ');
            lengths.add(out.length());
            out.append("0000000000] /Contents 9 0 R ").append(extra).append(">> >>\nendobj\n");
        }
        out.append("trailer\n<< /Root 1 0 R /Size ").append(10 + fields).append(" >>\nstartxref\n0\n%%EOF\n");
        for (int i = 0; i < fields; i++) {
            out.replace(lengths.get(i), lengths.get(i) + 10,
                    String.format(Locale.ROOT, "%010d", out.length() - second - i));
        }
        return out.toString();
    }

    private static List<SignatureInfo> signatures(String file) {
        return new PdfReader(file.getBytes(StandardCharsets.ISO_8859_1)).getSignatures();
    }

    /** 2^(bits - 1) + 1. */
    private static BigInteger odd(int bits) {
        return BigInteger.ONE.shiftLeft(bits - 1).or(BigInteger.ONE);
    }

    /** A CMS message without signed attributes, by a certificate with this RSA key; its signature is the number 1. */
    private static byte[] rsaMessage(BigInteger n, BigInteger e) {
        byte[] when = Asn1.tlv(0x17, "200101000000Z".getBytes(StandardCharsets.US_ASCII));
        byte[] key = Asn1.sequence(RSA, Asn1.tlv(Asn1.BIT_STRING,
                Asn1.concat(new byte[1], Asn1.sequence(Asn1.integer(n), Asn1.integer(e)))));
        byte[] name = Asn1.sequence();
        byte[] cert = Asn1.sequence(Asn1.sequence(Asn1.integer(1), RSA, name, Asn1.sequence(when, when), name, key),
                RSA, Asn1.tlv(Asn1.BIT_STRING, new byte[1]));
        byte[] signature = new byte[(n.bitLength() + 7) / 8];
        signature[signature.length - 1] = 1;
        byte[] info = Asn1.sequence(Asn1.integer(1), Asn1.sequence(name, Asn1.integer(1)), SHA256, RSA,
                Asn1.octets(signature));
        return message(cert, Asn1.setOf(info));
    }

    private static byte[] message(byte[] certificates, byte[] infos) {
        return Asn1.sequence(SIGNED_DATA, Asn1.tlv(0xA0, Asn1.sequence(Asn1.integer(1), Asn1.setOf(SHA256), DATA,
                Asn1.tlv(0xA0, certificates), infos)));
    }

    private static String problem(byte[] contents) {
        List<SignatureInfo> found = signatures(signedFile(contents, 1, ""));
        assertEquals(1, found.size());
        assertFalse(found.get(0).valid());
        return found.get(0).problem();
    }

    private static byte[] repeat(byte[] part, int times) {
        byte[][] parts = new byte[times][];
        Arrays.fill(parts, part);
        return Asn1.concat(parts);
    }

    @Test
    void fieldsThatShareASignature() throws Exception {
        PdfReader reader = new PdfReader(Files.readAllBytes(SIGNING.resolve("openssl-signed.pdf")));
        PdfDictionary form = (PdfDictionary) reader.resolve(reader.getCatalog().get("AcroForm"));
        PdfArray fields = (PdfArray) reader.resolve(form.get("Fields"));
        PdfObject value = ((PdfDictionary) reader.resolve(fields.get(0))).get("V");
        for (int i = 0; i < 3000; i++) {
            fields.add(new PdfDictionary().put("FT", new PdfName("Sig"))
                    .put("T", new PdfString(("Copy" + i).getBytes(StandardCharsets.US_ASCII))).put("V", value));
        }
        long start = System.nanoTime();
        List<SignatureInfo> found = reader.getSignatures();
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
        assertEquals(3001, found.size());
        assertEquals("Copy2999", found.get(3000).name());
        for (SignatureInfo sig : found) {
            assertTrue(sig.valid());
            assertSame(found.get(0).signerCertificate(), sig.signerCertificate());
            assertEquals("Test", sig.reason());
        }
    }

    @Test
    void theWorkOfAllSignaturesHasALimit() {
        // The largest key there is, and a signature that is quick to check in fact.
        List<SignatureInfo> found = signatures(signedFile(rsaMessage(odd(16384), odd(64)), 300, ""));
        List<String> expected = new ArrayList<>(Collections.nCopies(232, CHANGED));
        expected.addAll(Collections.nCopies(68,
                "not checked: the signatures of this document take too long to check"));
        assertEquals(expected, found.stream().map(SignatureInfo::problem).toList());
        assertTrue(found.stream().noneMatch(s -> s.valid() || s.intact()));
        assertNotNull(found.get(231).signerCertificate());
        assertNull(found.get(232).signerCertificate());
        assertEquals("S232", found.get(232).name());
    }

    @ParameterizedTest
    @CsvSource({"1024, 256, true", "1024, 257, false", "3072, 256, true", "3073, 65, false", "3073, 64, true",
        "16384, 64, true", "16385, 17, false", "2048, 1, false"})
    void rsaKeysWithLargeNumbers(int bits, int exponentBits, boolean supported) {
        BigInteger e = exponentBits == 1 ? BigInteger.ONE : odd(exponentBits);
        assertEquals(supported ? CHANGED : "the size of the signer's RSA key is not supported",
                problem(rsaMessage(odd(bits), e)));
    }

    @Test
    void messagesMadeToTakeLong() {
        long start = System.nanoTime();
        byte[] arc = new byte[128];
        Arrays.fill(arc, (byte) 0x81);
        arc[127] = 1;
        assertEquals(UNREADABLE + "not CMS signed data", problem(Asn1.sequence(Asn1.tlv(Asn1.OID, arc))));
        byte[] arcs = new byte[300_001];
        Arrays.fill(arcs, (byte) 0x81);
        arcs[300_000] = 1;
        assertEquals(UNREADABLE + "not an object identifier", problem(Asn1.sequence(Asn1.tlv(Asn1.OID, arcs))));
        assertEquals(UNREADABLE + "an element has too many parts",
                problem(message(repeat(new byte[] {5, 0}, 100_001), new byte[0])));
        byte[] nested = Asn1.octets(new byte[300_000]);
        for (int i = 0; i < 60; i++) {
            nested = Asn1.sequence(nested);
        }
        assertEquals(UNREADABLE + "expected tag 0x06, found 0x30", problem(nested));
        assertEquals(UNREADABLE + "an element is missing", problem(new byte[] {0x30, 0}));
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
    }

    @Test
    void byteRangesAndDatesThatGoOn() {
        String data = signedFile(new byte[] {0x30, 0}, 1, "/M (D:20200102030405+" + "x".repeat(5000) + "0530) ");
        assertEquals(OffsetDateTime.parse("2020-01-02T03:04:05Z"), signatures(data).get(0).signingTime());
        data = data.substring(0, data.indexOf("/ByteRange")) + "/ByteRange [0 " + "7 ".repeat(5000) + "] "
                + data.substring(data.indexOf("/Contents"));
        SignatureInfo sig = signatures(data).get(0);
        List<Long> numbers = new ArrayList<>(Collections.nCopies(100, 7L));
        numbers.set(0, 0L);
        assertEquals(numbers, sig.byteRange());
        assertEquals("the byte range is not two parts that start at the beginning of the file", sig.problem());
    }

    @Test
    void elementsAreReadWhenAskedFor() {
        HexFormat hex = HexFormat.of();
        Asn1.Node node = Asn1.parse(hex.parseHex("3080040261622480040163040164000030030201050000FFFF"));
        assertEquals("3080040261622480040163040164000030030201050000", hex.formatHex(node.raw()));
        assertEquals("04026162248004016304016400003003020105", hex.formatHex(node.content()));
        assertEquals(3, node.children().size());
        assertEquals("6162", hex.formatHex(node.child(0).toOctets()));
        assertEquals("6364", hex.formatHex(node.child(1).toOctets()));
        assertEquals("24800401630401640000", hex.formatHex(node.child(1).raw()));
        assertEquals(BigInteger.valueOf(5), node.child(2).child(0, Asn1.INTEGER).toBigInteger());
        Asn1.Node broken = Asn1.parse(hex.parseHex("30050500040900")); // its second part ends outside it
        for (int i = 0; i < 2; i++) {
            assertEquals("the data ends inside an element",
                    assertThrows(Asn1.Asn1Exception.class, broken::children).getMessage());
        }
    }

    @Test
    void aPrivateKeyIsNotUsedWithoutEnd() throws Exception {
        CertificateKey key = CertificateKey.fromPem(Files.readString(SIGNING.resolve("recipient-a-key.pem")),
                Files.readString(SIGNING.resolve("recipient-a.pem")));
        CertificateInfo cert = key.certificate();
        byte[] content = "x".repeat(24).getBytes(StandardCharsets.US_ASCII);
        byte[] made = Recipients.envelope(List.of(cert), content, false);
        assertArrayEquals(content, key.openEnvelope(envelope(made, cert, 63)));
        assertNull(key.openEnvelope(envelope(made, cert, 64)));
        assertArrayEquals(content, key.openEnvelopes(List.of(envelope(made, cert, 40), envelope(made, cert, 3))));
        assertNull(key.openEnvelopes(List.of(new byte[] {0x30, 0}, envelope(made, cert, 80), envelope(made, cert, 0))));
        assertNull(key.openEnvelope(Recipients.envelope(List.of(cert), new byte[5000], false)));
    }

    /** The envelope, with this many useless keys for the certificate before the real one. */
    private static byte[] envelope(byte[] made, CertificateInfo cert, int before) {
        Asn1.Node info = Asn1.parse(made);
        Asn1.Node enveloped = info.child(1).child(0);
        byte[] one = new byte[256];
        one[255] = 1;
        byte[] useless = Asn1.sequence(Asn1.integer(0), Asn1.sequence(cert.issuerRaw, cert.serialRaw), RSA,
                Asn1.octets(one));
        return Asn1.sequence(info.child(0).raw(), Asn1.tlv(0xA0, Asn1.sequence(enveloped.child(0).raw(),
                Asn1.tlv(Asn1.SET, Asn1.concat(repeat(useless, before), enveloped.child(1).content())),
                enveloped.child(2).raw())));
    }
}
