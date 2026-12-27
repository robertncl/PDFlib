package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.ParserTest.b;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.function.IntFunction;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SecurityTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** Same as the Python and .NET suites' encrypted sample. */
    static final String ENCRYPTED_SAMPLE_SHA256 = "62aea2cd93801c193412c0b5253dba417ab95628501e46d3ada04bd5a4001ac4";

    static final int NO_COPY = Permission.ALL & ~Permission.COPY;

    static String content(PdfReader reader) {
        PdfStream stream = (PdfStream) reader.resolve(reader.getPages().get(0).get("Contents"));
        return new String(reader.decodeStream(stream), StandardCharsets.ISO_8859_1);
    }

    @Test
    void rc4Vector() {
        assertEquals("bbf316e8d940af0ad3", HexFormat.of().formatHex(SecurityHandler.rc4(b("Key"), b("Plaintext"))));
    }

    /** PDFBox wrote the first five with copying not allowed; pypdf wrote the last two allowing everything. */
    @ParameterizedTest
    @CsvSource({
        "rc4-40.pdf, user, false", "rc4-128.pdf, user, false", "aes-128.pdf, user, false",
        "aes-256.pdf, user, false", "aes-256-no-user-password.pdf, '', false",
        "rc4-40-r2.pdf, user, true", "aes-256-r5.pdf, user, true",
    })
    void fixturesOpenWithEitherPassword(String name, String user, boolean pypdf) throws Exception {
        byte[] data = Files.readAllBytes(TESTDATA.resolve(name));
        String expected = pypdf ? "BT /F1 12 Tf (Hi) Tj ET" : "(Secret text) Tj";
        for (String password : new String[] {user, "owner"}) {
            PdfReader reader = new PdfReader(data, password);
            assertTrue(reader.isEncrypted());
            assertFalse(reader.isRepaired());
            assertEquals(new PdfString(b("Secret title")), reader.getInfo().get("Title"));
            assertTrue(content(reader).contains(expected));
            int permissions = password.equals("owner") || pypdf ? Permission.ALL : NO_COPY;
            assertEquals(permissions, reader.getPermissions());
            for (int number : reader.getObjectNumbers()) { // object streams and the xref stream included
                reader.get(number);
            }
        }
        assertThrows(PdfPasswordException.class, () -> new PdfReader(data, "wrong"));
        if (!user.isEmpty()) {
            assertThrows(PdfPasswordException.class, () -> new PdfReader(data));
        }
    }

    @Test
    void copyingPagesOfAnEncryptedDocument() throws Exception {
        Assembler out = new Assembler();
        out.addPages(new PdfReader(TESTDATA.resolve("aes-128.pdf"), "user"));
        PdfReader reader = new PdfReader(out.toBytes());
        assertFalse(reader.isEncrypted());
        assertTrue(content(reader).contains("(Secret text) Tj"));
    }

    static Document secretDocument(String user, String owner, int permissions) {
        Document doc = new Document();
        doc.addPage(300, 200).drawText("Top secret", 20, 150);
        doc.encrypt(user, owner, permissions);
        return doc;
    }

    @Test
    void encryptedDocumentRoundTrip() throws Exception {
        byte[] data = secretDocument("user", "owner", Permission.PRINT | Permission.COPY).toBytes();
        String raw = new String(data, StandardCharsets.ISO_8859_1);
        assertFalse(raw.contains("Top secret"));
        assertTrue(raw.contains("/Filter /Standard") && raw.contains("/R 6"));
        PdfReader user = new PdfReader(data, "user");
        assertTrue(content(user).contains("(Top secret) Tj"));
        assertEquals(Permission.PRINT | Permission.COPY, user.getPermissions());
        assertEquals(Permission.ALL, new PdfReader(data, "owner").getPermissions());
        assertThrows(PdfPasswordException.class, () -> new PdfReader(data));
        PdfDictionary adbe = (PdfDictionary) ((PdfDictionary) user.getCatalog().get("Extensions")).get("ADBE");
        assertEquals(new PdfInteger(8), adbe.get("ExtensionLevel"));
    }

    @Test
    void noUserPasswordAndRandomOwnerPassword() {
        byte[] data = secretDocument("", null, Permission.ALL).toBytes();
        assertTrue(content(new PdfReader(data)).contains("(Top secret) Tj"));
        assertThrows(PdfPasswordException.class, () -> new PdfReader(data, "owner"));
    }

    @Test
    void unicodePassword() {
        byte[] data = secretDocument("pässwörd ✓", null, Permission.ALL).toBytes();
        assertTrue(content(new PdfReader(data, "pässwörd ✓")).contains("(Top secret) Tj"));
        assertThrows(PdfPasswordException.class, () -> new PdfReader(data, "passwort"));
    }

    /** PDFBox, an independent implementation, opens our files and sees the permissions. */
    @Test
    void pdfBoxOpensOurFiles() throws Exception {
        byte[] data = secretDocument("user", "owner", Permission.PRINT).toBytes();
        try (PDDocument doc = Loader.loadPDF(data, "user")) {
            assertEquals("Top secret", new PDFTextStripper().getText(doc).strip());
            assertFalse(doc.getCurrentAccessPermission().isOwnerPermission());
            assertTrue(doc.getCurrentAccessPermission().canPrint());
            assertFalse(doc.getCurrentAccessPermission().canExtractContent());
        }
        try (PDDocument doc = Loader.loadPDF(data, "owner")) {
            assertTrue(doc.getCurrentAccessPermission().isOwnerPermission());
        }
        assertThrows(InvalidPasswordException.class, () -> Loader.loadPDF(data, "wrong"));
    }

    @Test
    void signatureContentsAndIdentityCryptFilterStayPlain() {
        PdfWriter writer = new PdfWriter();
        PdfReference pages = writer.reserve();
        PdfReference signature = writer.add(new PdfDictionary().put("Type", new PdfName("Sig"))
                .put("ByteRange", PdfArray.of(0, 1, 2, 3))
                .put("Contents", new PdfString(b("SIGNATURE-BYTES")))
                .put("Name", new PdfString(b("SIGNER-NAME"))));
        PdfReference plain = writer.add(new PdfStream(b("PLAIN-STREAM"), new PdfDictionary()
                .put("Filter", PdfArray.of(new PdfName("Crypt")))
                .put("DecodeParms", PdfArray.of(new PdfDictionary().put("Name", new PdfName("Identity"))))));
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 10, 10)).put("Sig", signature).put("Plain", plain));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page)).put("Count", 1));
        PdfReference root = writer.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages));
        writer.encrypt("", null, Permission.ALL);
        byte[] data = writer.toBytes(root, null);
        String raw = new String(data, StandardCharsets.ISO_8859_1);
        assertTrue(raw.contains("SIGNATURE-BYTES") && raw.contains("PLAIN-STREAM"));
        assertFalse(raw.contains("SIGNER-NAME"));
        PdfReader reader = new PdfReader(data);
        PdfDictionary sig = (PdfDictionary) reader.get(signature);
        assertEquals(new PdfString(b("SIGNATURE-BYTES")), sig.get("Contents"));
        assertEquals(new PdfString(b("SIGNER-NAME")), sig.get("Name"));
        assertArrayEquals(b("PLAIN-STREAM"), reader.decodeStream((PdfStream) reader.get(plain)));
    }

    @Test
    void writerChecks() {
        assertThrows(IllegalStateException.class, () -> new PdfWriter("1.6").encrypt("user", null, Permission.ALL));
        PdfWriter writer = new PdfWriter("2.0");
        PdfReference pages = writer.reserve();
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", new PdfArray()).put("Count", 0));
        PdfReference root = writer.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages));
        writer.encrypt("", null, Permission.ALL);
        assertFalse(new PdfReader(writer.toBytes(root, null)).getCatalog().containsKey("Extensions"));
    }

    static byte[] replace(byte[] data, String from, String to) {
        String text = new String(data, StandardCharsets.ISO_8859_1);
        return text.replace(from, to).getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void unsupportedHandlers() {
        byte[] data = secretDocument("", null, Permission.ALL).toBytes();
        assertThrows(PdfUnsupportedException.class, () -> new PdfReader(replace(data, "/Filter /Standard", "/Filter /Adobe.PK")));
        assertThrows(PdfUnsupportedException.class, () -> new PdfReader(replace(data, "/R 6", "/R 7")));
    }

    /** Repeatable "random" bytes: SHA-256 of a counter. The Python and .NET suites use the same. */
    static IntFunction<byte[]> deterministicRandom() {
        int[] counter = {0};
        return n -> {
            byte[] out = new byte[0];
            try {
                while (out.length < n) {
                    MessageDigest sha = MessageDigest.getInstance("SHA-256");
                    sha.update(b("pdflib test random "));
                    sha.update(new byte[] {(byte) (counter[0] >>> 24), (byte) (counter[0] >>> 16),
                        (byte) (counter[0] >>> 8), (byte) counter[0]});
                    out = SecurityHandler.concat(out, sha.digest());
                    counter[0]++;
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return java.util.Arrays.copyOf(out, n);
        };
    }

    @Test
    void encryptedSampleIsIdenticalAcrossLanguages() throws Exception {
        IntFunction<byte[]> original = SecurityHandler.randomBytes;
        SecurityHandler.randomBytes = deterministicRandom();
        try {
            byte[] data = secretDocument("user", "owner", Permission.PRINT).toBytes();
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
            assertEquals(ENCRYPTED_SAMPLE_SHA256, HexFormat.of().formatHex(hash));
        } finally {
            SecurityHandler.randomBytes = original;
        }
    }

    /** testdata/make_encrypted_variants.py says what each of them is. */
    @ParameterizedTest
    @CsvSource(textBlock = """
        saslprep.pdf, \u2168 \u00aa\u00a0b\u00adc|IX a bc|owner
        indirect-entries.pdf, |owner
        attachments-only.pdf, user|owner
        rc4-short-key.pdf, |owner
        pdfdoc-password.pdf, \u20ac5 \u201cx\u201d|\u00a05 \u008dx\u008e|owner
        """)
    void unusualEncryption(String name, String passwords) throws Exception {
        byte[] data = Files.readAllBytes(TESTDATA.resolve("encrypted").resolve(name));
        for (String password : passwords.split("\\|", -1)) {
            PdfReader reader = new PdfReader(data, password);
            assertEquals("Secret", reader.extractText(0));
            assertEquals("Secret title", ((PdfString) reader.getInfo().get("Title")).toText());
            assertFalse(reader.isRepaired());
            Editor editor = new Editor(reader);
            editor.page(0).addNote(9, 9, "More");
            PdfReader saved = new PdfReader(editor.toBytes(true), password);
            assertEquals("Secret", saved.extractText(0));
            assertEquals("More", saved.getAnnotations(0).get(0).contents());
        }
        assertEquals("the password does not open this document",
                assertThrows(PdfPasswordException.class, () -> new PdfReader(data, "wrong")).getMessage());
    }

    @Test
    void encryptedAttachments() throws Exception {
        byte[] data = Files.readAllBytes(TESTDATA.resolve("encrypted").resolve("attachments-only.pdf"));
        for (String password : new String[] {"user", "owner"}) {
            assertEquals("0.txt its own filter, 1.txt the filter of EFF, 2.txt not encrypted",
                    new PdfReader(data, password).getAttachments().stream()
                            .map(file -> file.name() + " " + new String(file.data(), StandardCharsets.ISO_8859_1))
                            .collect(java.util.stream.Collectors.joining(", ")));
        }
        PdfReader reader = new PdfReader(data);
        for (Executable refused : new Executable[] {
            reader::getAttachments, reader::getAttachments, () -> new Editor(reader).toBytes()}) {
            assertEquals("this attachment is encrypted: open the document with its password",
                    assertThrows(PdfPasswordException.class, refused).getMessage());
        }
        assertEquals("Secret", reader.extractText(0));
        assertFalse(reader.isRepaired());
    }

    /** So that programs that prepare it open the file, and those that do not, with the plain characters. */
    @Test
    void aPasswordIsWrittenAsSaslprepMakesIt() {
        byte[] data = secretDocument("\u2168\u00ad\u3000\u00aa", null, Permission.ALL).toBytes();
        for (String password : new String[] {"\u2168\u00ad\u3000\u00aa", "IX a", "\u2168 a"}) {
            assertTrue(new PdfReader(data, password).isEncrypted());
        }
        assertThrows(PdfPasswordException.class, () -> new PdfReader(data, "IX  a"));
    }
}
