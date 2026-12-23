package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.SignatureTest.SIGNING;
import static io.github.robertncl.pdflib.SignatureTest.text;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

class RecipientsTest {

    /** The same bytes in the Python and .NET suites. */
    static final String FOR_CERTIFICATES_SHA256 = "b733bbc7ae165ff1cb87245e76f62986fb32732878893dbdadba006c0215361e";

    static CertificateInfo eve() throws Exception {
        return LtvTest.certificate("recipient-a.pem");
    }

    static CertificateInfo fay() throws Exception {
        return LtvTest.certificate("recipient-b.pem");
    }

    static CertificateKey key(String name) throws Exception {
        return CertificateKey.fromPem(text("recipient-" + name + "-key.pem"), text("recipient-" + name + ".pem"));
    }

    static byte[] forCertificates() throws Exception {
        Document doc = new Document();
        doc.addPage().drawText("Secret for Eve and Fay", 72, 700);
        doc.getInfo().setTitle("Private papers");
        doc.encryptFor(List.of(eve()), Permission.PRINT | Permission.FILL_FORMS);
        doc.encryptFor(List.of(fay()), Permission.ALL);
        return doc.toBytes();
    }

    static PdfDictionary encryptDictionary(PdfReader reader) {
        return (PdfDictionary) reader.resolve(reader.getTrailer().get("Encrypt"));
    }

    static List<PdfObject> recipients(PdfReader reader) {
        PdfDictionary cf = (PdfDictionary) encryptDictionary(reader).get("CF");
        return ((PdfArray) ((PdfDictionary) cf.get("DefaultCryptFilter")).get("Recipients")).items();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        IntFunction<byte[]> original = SecurityHandler.randomBytes;
        SecurityHandler.randomBytes = SecurityTest.deterministicRandom();
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(forCertificates());
            assertEquals(FOR_CERTIFICATES_SHA256, HexFormat.of().formatHex(hash));
        } finally {
            SecurityHandler.randomBytes = original;
        }
    }

    @Test
    void eachRecipientOpensItWithItsPermissions() throws Exception {
        byte[] data = forCertificates();
        String raw = new String(data, StandardCharsets.ISO_8859_1);
        assertFalse(raw.contains("Secret") || raw.contains("Private"));
        PdfReader eve = new PdfReader(data, key("a"));
        assertTrue(eve.isEncrypted());
        assertEquals("Secret for Eve and Fay", eve.extractText(0).strip());
        assertEquals("Private papers", ((PdfString) eve.getInfo().get("Title")).toText());
        assertEquals(Permission.PRINT | Permission.FILL_FORMS, eve.getPermissions());
        assertEquals(Permission.ALL, new PdfReader(data, key("b")).getPermissions());
        PdfDictionary encrypt = encryptDictionary(eve);
        assertEquals(new PdfName("Adobe.PubSec"), encrypt.get("Filter"));
        assertEquals(new PdfName("adbe.pkcs7.s5"), encrypt.get("SubFilter"));
        assertEquals(2, recipients(eve).size());
        assertTrue(assertThrows(PdfPasswordException.class, () -> new PdfReader(data)).getMessage()
                .contains("open it with a CertificateKey"));
        CertificateKey other = CertificateKey.fromPem(text("signer-key.pem"), text("signer.pem"));
        assertTrue(assertThrows(PdfPasswordException.class, () -> new PdfReader(data, other)).getMessage()
                .contains("not encrypted for this certificate"));
        Document password = new Document();
        password.addPage();
        password.encrypt("user", null, Permission.ALL);
        byte[] withPassword = password.toBytes();
        assertTrue(assertThrows(PdfPasswordException.class, () -> new PdfReader(withPassword, key("a")))
                .getMessage().contains("with a password"));
    }

    @Test
    void oneEnvelopeForSeveralCertificates() throws Exception {
        Document doc = new Document();
        doc.addPage().drawText("Both", 72, 700);
        doc.encryptFor(List.of(eve(), fay().getEncoded()), Permission.PRINT);
        byte[] data = doc.toBytes();
        for (String name : List.of("a", "b")) {
            PdfReader reader = new PdfReader(data, key(name));
            assertEquals("Both", reader.extractText(0).strip());
            assertEquals(Permission.PRINT, reader.getPermissions());
            assertEquals(1, recipients(reader).size());
        }
    }

    @Test
    void editingKeepsTheEncryption() throws Exception {
        byte[] data = forCertificates();
        Editor editor = new Editor(new PdfReader(data, key("b")));
        editor.page(0).drawText("Added", 72, 650);
        for (boolean incremental : new boolean[] {true, false}) {
            byte[] out = editor.toBytes(incremental);
            assertFalse(new String(out, StandardCharsets.ISO_8859_1).contains("Added"));
            PdfReader reader = new PdfReader(out, key("a"));
            assertTrue(reader.extractText(0).contains("Added"));
            assertEquals(Permission.PRINT | Permission.FILL_FORMS, reader.getPermissions());
        }
        Editor eve = new Editor(new PdfReader(data, key("a")));
        eve.page(0).drawText("x", 0, 0);
        assertTrue(assertThrows(PdfPermissionException.class, () -> eve.toBytes(false)).getMessage()
                .contains("change its content"));
    }

    @Test
    void writerAndBadRecipients() throws Exception {
        PdfWriter writer = new PdfWriter("1.6");
        assertThrows(IllegalStateException.class, () -> writer.encryptFor(List.of(eve()), Permission.ALL));
        Document doc = new Document();
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> doc.encryptFor(List.of(LtvTest.certificate("pss-signer.pem")), Permission.ALL)).getMessage()
                .contains("only certificates with RSA keys"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> CertificateKey.fromPem(text("signer-key.pem"), text("recipient-a.pem"))).getMessage()
                .contains("does not belong"));
        doc.addPage();
        doc.encrypt("pw", null, Permission.ALL);
        doc.encryptFor(List.of(eve()), Permission.ALL);
        assertEquals(Permission.ALL, new PdfReader(doc.toBytes(), key("a")).getPermissions());
        doc.encrypt("pw", null, Permission.ALL);
        assertTrue(new PdfReader(doc.toBytes(), "pw").isEncrypted());
    }

    @Test
    void documentsFromPyHanko() throws Exception {
        String[][] cases = {{"pyhanko-rc4-40.pdf", "V2", "5"}, {"pyhanko-rc4-or-aes128.pdf", "AESV2", "16"},
            {"pyhanko-aes256.pdf", "AESV3", "32"}};
        for (String[] c : cases) {
            byte[] data = Files.readAllBytes(SIGNING.resolve(c[0]));
            PdfReader reader = new PdfReader(data, key("a"));
            assertEquals("Made by pyHanko", reader.extractText(0).strip());
            assertEquals(Permission.PRINT | Permission.FILL_FORMS, reader.getPermissions());
            assertThrows(PdfPasswordException.class, () -> new PdfReader(data, key("b")));
        }
    }

    @Test
    void recipientsInTheEncryptionDictionary() throws Exception {
        // SubFilter adbe.pkcs7.s4: RC4, and the recipients in the encryption dictionary (made by test_recipients.py).
        PdfReader old = new PdfReader(Files.readAllBytes(SIGNING.resolve("pdflib-s4.pdf")), key("a"));
        assertEquals("Old style", old.extractText(0).strip());
        assertEquals(Permission.PRINT, old.getPermissions());
    }

    @Test
    void damagedEnvelopesAreRefused() throws Exception {
        byte[] content = "x".repeat(24).getBytes(StandardCharsets.US_ASCII);
        byte[] made = Recipients.envelope(List.of(eve()), content, false);
        CertificateKey k = key("a");
        assertArrayEquals(content, k.openEnvelope(made));
        int opened = 0;
        for (int i = 0; i < made.length; i++) {
            byte[] damaged = made.clone();
            damaged[i] ^= 0x55;
            byte[] out = k.openEnvelope(damaged);
            opened += out != null && java.util.Arrays.equals(out, content) ? 1 : 0;
        }
        assertTrue(opened < made.length / 2);
        assertNull(k.openEnvelope(new byte[0]));
        assertNull(k.openEnvelope(new byte[] {0x30, 0}));
    }

    // -- elliptic curves and OAEP

    /** The same bytes in the Python and .NET suites. */
    private static final String FOR_CURVES_SHA256 = "43e1d09523f1180001417ffe4270bcff6998a992928c825186099a38a04e8498";

    private static CertificateKey signerKey(String name) throws Exception {
        return CertificateKey.fromPem(text(name + "-key.pem"), text(name + ".pem"));
    }

    private static byte[] forCurves() throws Exception {
        Document doc = new Document();
        doc.addPage().drawText("Secret for four", 72, 700);
        doc.encryptFor(List.of(eve(), signerKey("ec-signer").certificate()), Permission.PRINT, true);
        doc.encryptFor(List.of(signerKey("recipient-c").certificate(), signerKey("ec521-signer").certificate()),
                Permission.ALL);
        return doc.toBytes();
    }

    @Test
    void curvesIdenticalAcrossLanguages() throws Exception {
        IntFunction<byte[]> original = SecurityHandler.randomBytes;
        SecurityHandler.randomBytes = SecurityTest.deterministicRandom();
        try {
            assertEquals(FOR_CURVES_SHA256,
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(forCurves())));
        } finally {
            SecurityHandler.randomBytes = original;
        }
    }

    @Test
    void curvesAndOaep() throws Exception {
        byte[] data = forCurves();
        for (String name : List.of("recipient-a", "ec-signer", "recipient-c", "ec521-signer")) {
            PdfReader reader = new PdfReader(data, signerKey(name));
            assertEquals("Secret for four", reader.extractText(0).strip());
            assertEquals(name.equals("recipient-a") || name.equals("ec-signer") ? Permission.PRINT : Permission.ALL,
                    reader.getPermissions());
        }
        CertificateKey fay = key("b");
        assertThrows(PdfPasswordException.class, () -> new PdfReader(data, fay));
        String gus = text("recipient-c.pem");
        for (String other : List.of(text("ec-signer-key.pem"), text("recipient-a-key.pem"))) {
            assertThrows(IllegalArgumentException.class, () -> CertificateKey.fromPem(other, gus));
        }
    }

    @Test
    void envelopesFromOpenSsl() throws Exception {
        String[][] made = {{"ecdh", "recipient-c"}, {"cofactor", "ec521-signer"}, {"oaep", "recipient-a"},
            {"label", "recipient-a"}};
        for (String[] item : made) {
            byte[] envelope = java.nio.file.Files.readAllBytes(SIGNING.resolve("envelope-" + item[0] + ".der"));
            CertificateKey key = signerKey(item[1]);
            assertArrayEquals("twenty-four bytes here!!".getBytes(StandardCharsets.US_ASCII),
                    key.openEnvelope(envelope), item[0]);
            assertNull(key("b").openEnvelope(envelope));
            assertNull(signerKey("ec-signer").openEnvelope(envelope));
            for (int i = 0; i < envelope.length; i += 7) { // never an exception
                byte[] damaged = envelope.clone();
                damaged[i] ^= 0x55;
                key.openEnvelope(damaged);
            }
        }
    }
}
