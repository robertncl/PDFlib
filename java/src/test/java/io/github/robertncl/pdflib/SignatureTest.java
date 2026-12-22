package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature;
import org.junit.jupiter.api.Test;

class SignatureTest {

    static final Path SIGNING = Path.of("..", "testdata", "signing");
    static final String SIGNED_SHA256 = "3d1df98e1efaac5eea9996d285cb88bf0e801d34fe15d60e8a04e2d5fea9486c";
    static final OffsetDateTime TIME = OffsetDateTime.of(2026, 12, 14, 12, 0, 0, 0, ZoneOffset.UTC);

    static String text(String name) throws Exception {
        return Files.readString(SIGNING.resolve(name));
    }

    static Signer signer() throws Exception {
        return Signer.fromPem(text("signer-key.pem"), text("signer.pem") + text("ca.pem"));
    }

    static byte[] contract() {
        Document doc = new Document();
        Page page = doc.addPage();
        page.drawText("Contract", 72, 720);
        page.addTextField("name", 72, 650, 200, 20, "Ann");
        return doc.toBytes();
    }

    static byte[] signedContract() throws Exception {
        Editor editor = new Editor(new PdfReader(contract()));
        editor.sign(signer(), new SignatureOptions().rect(72, 560, 220, 60).reason("I agree").location("Hanoi")
                .time(TIME));
        return editor.toBytes(true);
    }

    static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    static int indexOf(byte[] data, String text) {
        return new String(data, StandardCharsets.ISO_8859_1).indexOf(text);
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(SIGNED_SHA256, sha256(signedContract()));
    }

    @Test
    void signAndVerify() throws Exception {
        byte[] original = contract();
        byte[] data = signedContract();
        assertArrayEquals(original, Arrays.copyOf(data, original.length));
        List<SignatureInfo> sigs = new PdfReader(data).getSignatures();
        assertEquals(1, sigs.size());
        SignatureInfo sig = sigs.get(0);
        assertTrue(sig.valid() && sig.intact() && sig.coversDocument());
        assertNull(sig.problem());
        assertEquals("Signature1", sig.name());
        assertEquals("Ann Example", sig.signer());
        assertEquals("I agree", sig.reason());
        assertEquals("Hanoi", sig.location());
        assertEquals(TIME, sig.signingTime());
        assertEquals(data.length, sig.signedLength());
        assertEquals("O=PDFlib tests, CN=Ann Example", sig.signerCertificate().subject());
        assertEquals("O=PDFlib tests, CN=PDFlib Test CA", sig.signerCertificate().issuer());
        assertEquals(0x1234, sig.signerCertificate().serialNumber().intValue());
        assertEquals(2, sig.certificates().size());
        // PDFBox, an independent reader, finds the signature and the bytes it covers.
        try (PDDocument pdf = Loader.loadPDF(data)) {
            List<PDSignature> found = pdf.getSignatureDictionaries();
            assertEquals(1, found.size());
            PDSignature s = found.get(0);
            assertEquals("ETSI.CAdES.detached", s.getSubFilter());
            assertEquals("I agree", s.getReason());
            int[] range = s.getByteRange();
            assertEquals(data.length, range[2] + range[3]);
            byte[] contents = s.getContents(data);
            assertEquals(0x30, contents[0] & 0xFF);
            assertEquals(3, pdf.getDocumentCatalog().getAcroForm().getCOSObject()
                    .getInt(org.apache.pdfbox.cos.COSName.SIG_FLAGS));
        }
    }

    @Test
    void fixtureSignedByOpenSsl() throws Exception {
        byte[] data = Files.readAllBytes(SIGNING.resolve("openssl-signed.pdf"));
        SignatureInfo sig = new PdfReader(data).getSignatures().get(0);
        assertTrue(sig.valid() && sig.coversDocument(), sig.problem());
        assertEquals("Ann Example", sig.signer());
        assertEquals("Test", sig.reason());
        data[indexOf(data, "Signed by OpenSSL")] ^= 0x20;
        sig = new PdfReader(data).getSignatures().get(0);
        assertFalse(sig.intact() || sig.valid());
    }

    @Test
    void changesAfterSigning() throws Exception {
        byte[] data = signedContract();
        byte[] tampered = data.clone();
        tampered[indexOf(data, "Contract") + 1] = '0';
        SignatureInfo sig = new PdfReader(tampered).getSignatures().get(0);
        assertFalse(sig.intact() || sig.valid());
        assertEquals("the document was changed after it was signed", sig.problem());
        Editor editor = new Editor(new PdfReader(data));
        editor.page(0).drawText("Added later", 72, 500);
        byte[] updated = editor.toBytes(true);
        sig = new PdfReader(updated).getSignatures().get(0);
        assertTrue(sig.valid());
        assertFalse(sig.coversDocument());
        assertEquals(data.length, sig.signedLength());
        byte[] forged = data.clone();
        int end = indexOf(data, "/Contents <") + "/Contents <".length();
        while (forged[end] != '>') {
            end++;
        }
        forged[end - 1] = (byte) (forged[end - 1] == '0' ? '1' : '0');
        sig = new PdfReader(forged).getSignatures().get(0);
        assertTrue(sig.intact());
        assertFalse(sig.valid());
        assertEquals("the signature does not match the signer's certificate", sig.problem());
    }

    @Test
    void twoSignaturesAndEmptyField() throws Exception {
        Editor editor = new Editor(new PdfReader(signedContract()));
        editor.sign(signer(), new SignatureOptions().field("Approval").rect(320, 560, 220, 60).reason("Approved")
                .time(TIME.plusHours(1)));
        byte[] second = editor.toBytes(true);
        List<SignatureInfo> sigs = new PdfReader(second).getSignatures();
        assertEquals("Signature1", sigs.get(0).name());
        assertTrue(sigs.get(0).valid() && !sigs.get(0).coversDocument());
        assertEquals("Approval", sigs.get(1).name());
        assertTrue(sigs.get(1).valid() && sigs.get(1).coversDocument());
        Editor again = new Editor(new PdfReader(second));
        assertThrows(IllegalArgumentException.class, () -> again.sign(signer(), new SignatureOptions().field("Approval")));
        assertThrows(IllegalArgumentException.class, () -> again.sign(signer(), new SignatureOptions().field("name")));

        PdfWriter w = new PdfWriter();
        PdfReference pages = w.reserve();
        PdfReference page = w.reserve();
        PdfReference field = w.add(new PdfDictionary().put("FT", new PdfName("Sig"))
                .put("T", new PdfString("Sign here".getBytes(StandardCharsets.US_ASCII)))
                .put("Type", new PdfName("Annot")).put("Subtype", new PdfName("Widget"))
                .put("Rect", PdfArray.of(100, 100, 300, 150)).put("P", page).put("F", 4));
        w.set(page, new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 400, 400)).put("Annots", new PdfArray(List.of(field))));
        w.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", new PdfArray(List.of(page)))
                .put("Count", 1));
        PdfReference root = w.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages)
                .put("AcroForm", new PdfDictionary().put("Fields", new PdfArray(List.of(field)))));
        Editor empty = new Editor(new PdfReader(w.toBytes(root, null)));
        empty.sign(signer(), new SignatureOptions().field("Sign here").reason("Seen").time(TIME));
        PdfReader reader = new PdfReader(empty.toBytes(true));
        SignatureInfo sig = reader.getSignatures().get(0);
        assertTrue(sig.valid());
        assertEquals("Sign here", sig.name());
        assertEquals("Seen", sig.reason());
    }

    @Test
    void signEncryptedDocument() throws Exception {
        Document doc = new Document();
        doc.addPage().drawText("Secret contract", 72, 720);
        doc.encrypt("user", "owner", Permission.ALL);
        Editor editor = new Editor(new PdfReader(doc.toBytes(), "user"));
        editor.sign(signer(), new SignatureOptions().rect(72, 560, 220, 60).reason("Agreed").time(TIME));
        byte[] signed = editor.toBytes(true);
        assertTrue(indexOf(signed, "Agreed") < 0);
        SignatureInfo sig = new PdfReader(signed, "owner").getSignatures().get(0);
        assertTrue(sig.valid());
        assertEquals("Agreed", sig.reason());
        try (PDDocument pdf = Loader.loadPDF(signed, "user")) {
            assertEquals("Agreed", pdf.getSignatureDictionaries().get(0).getReason());
        }
        Document limited = new Document();
        limited.addPage();
        limited.encrypt("user", "owner", Permission.PRINT | Permission.FILL_FORMS);
        Editor user = new Editor(new PdfReader(limited.toBytes(), "user"));
        user.sign(signer());
        assertThrows(PdfPermissionException.class, user::toBytes);
    }

    @Test
    void signers() throws Exception {
        Editor a = new Editor(new PdfReader(contract()));
        a.sign(Signer.fromPem(text("signer-key-pkcs1.pem"), text("signer.pem") + text("ca.pem")),
                new SignatureOptions().time(TIME));
        Editor b = new Editor(new PdfReader(contract()));
        b.sign(signer(), new SignatureOptions().time(TIME));
        byte[] expected = b.toBytes();
        assertArrayEquals(expected, a.toBytes());

        // A key store (PKCS #12), as most signing keys come.
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(new ByteArrayInputStream(Files.readAllBytes(SIGNING.resolve("signer.p12"))), "test".toCharArray());
        String alias = store.aliases().nextElement();
        PrivateKey key = (PrivateKey) store.getKey(alias, "test".toCharArray());
        List<Certificate> chain = Arrays.asList(store.getCertificateChain(alias));
        Editor c = new Editor(new PdfReader(contract()));
        c.sign(Signer.of(key, chain, "SHA-256"), new SignatureOptions().time(TIME));
        assertArrayEquals(expected, c.toBytes());

        // A signer whose key is elsewhere gets the bytes to sign.
        List<byte[]> ders = List.of(CertificateInfo.fromDer(chain.get(0).getEncoded()).getEncoded(),
                chain.get(1).getEncoded());
        Editor d = new Editor(new PdfReader(contract()));
        d.sign(Signer.external(ders, data -> {
            try {
                java.security.Signature s = java.security.Signature.getInstance("SHA256withRSA");
                s.initSign(key);
                s.update(data);
                return s.sign();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "SHA-256"), new SignatureOptions().time(TIME));
        assertArrayEquals(expected, d.toBytes());

        assertThrows(IllegalArgumentException.class,
                () -> Signer.fromPem(text("other-key.pem"), text("signer.pem")));
        assertThrows(IllegalArgumentException.class, () -> Signer.fromPem(
                "-----BEGIN ENCRYPTED PRIVATE KEY-----\nAAAA\n-----END ENCRYPTED PRIVATE KEY-----", text("signer.pem")));
        assertThrows(IllegalArgumentException.class, () -> Signer.fromPem(text("signer-key.pem"), ""));
        assertThrows(IllegalArgumentException.class,
                () -> Signer.fromPem(text("signer-key.pem"), text("signer.pem"), "MD5"));
        Editor bad = new Editor(new PdfReader(contract()));
        bad.sign(Signer.external(ders, data -> new byte[5], "SHA-256"));
        assertThrows(IllegalArgumentException.class, bad::toBytes);
    }

    @Test
    void digests() throws Exception {
        for (String digest : new String[] {"SHA-384", "sha512"}) {
            Editor editor = new Editor(new PdfReader(contract()));
            editor.sign(Signer.fromPem(text("signer-key.pem"), text("signer.pem"), digest),
                    new SignatureOptions().time(TIME));
            assertTrue(new PdfReader(editor.toBytes()).getSignatures().get(0).valid());
        }
    }

    @Test
    void checks() throws Exception {
        Editor editor = new Editor(new PdfReader(contract()));
        editor.sign(signer());
        assertThrows(IllegalStateException.class, () -> editor.sign(signer()));
        editor.flattenFields();
        assertThrows(IllegalStateException.class, editor::toBytes);
        Editor other = new Editor(new PdfReader(contract()));
        assertThrows(IllegalArgumentException.class, () -> other.sign(signer(), new SignatureOptions().field("a.b")));
        assertThrows(IllegalArgumentException.class, () -> new SignatureOptions().rect(0, 0, 0, 10));
        assertThrows(IndexOutOfBoundsException.class, () -> other.sign(signer(), new SignatureOptions().page(3)));
    }

    @Test
    void pdfDates() {
        OffsetDateTime time = OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.ofHoursMinutes(-5, -30));
        assertEquals("D:20260102030405-05'30'", Signatures.pdfDate(time));
        assertEquals(time, Signatures.parsePdfDate("D:20260102030405-05'30'"));
        assertEquals(OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC), Signatures.parsePdfDate("D:2026"));
        assertNull(Signatures.parsePdfDate("D:20261399"));
        assertNull(Signatures.parsePdfDate("nonsense"));
        // zones past 14 hours, year 0, and digits that are not ASCII
        for (String bad : List.of("D:20260102030405+15'00'", "D:20260102030405-9900", "D:00000101", "D:202\u0666")) {
            assertNull(Signatures.parsePdfDate(bad));
        }
        assertEquals(OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC),
                Signatures.parsePdfDate("D:2026\u00b2\u00b2"));
    }
}
