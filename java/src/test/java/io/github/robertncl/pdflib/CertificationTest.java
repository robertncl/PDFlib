package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class CertificationTest {

    // The same document in the Python and .NET suites: certified, filled in, and signed again.
    private static final String CERTIFIED_SHA256 = "36e6ab7a7a1706cd5ede6c4b2991c64ac568d3753098ba685d30c6a40b344b8d";
    private static final String SECOND_SHA256 = "fff5615c3cfc1d14055a1edcd181b8a76749dd50b74ea9d1e2abe0dc81ef9865";

    private static byte[] certified(Certification level) throws Exception {
        Editor editor = new Editor(new PdfReader(SignatureTest.contract()));
        editor.sign(SignatureTest.signer(), new SignatureOptions().rect(72, 560, 220, 60).time(SignatureTest.TIME)
                .certify(level));
        return editor.toBytes();
    }

    @Test
    void certifyThenSign() throws Exception {
        byte[] data = certified(Certification.FORM_FILLING);
        assertEquals(CERTIFIED_SHA256, SignatureTest.sha256(data));
        Editor editor = new Editor(new PdfReader(data));
        editor.setField("name", "Bao");
        editor.sign(SignatureTest.signer(), new SignatureOptions().time(SignatureTest.TIME));
        byte[] second = editor.toBytes(true);
        assertEquals(SECOND_SHA256, SignatureTest.sha256(second));
        List<SignatureInfo> sigs = new PdfReader(second).getSignatures();
        assertTrue(sigs.get(0).valid() && sigs.get(1).valid());
        assertEquals(Certification.FORM_FILLING, sigs.get(0).certification());
        assertNull(sigs.get(1).certification());
    }

    private record Change(Certification needs, Consumer<Editor> make) {
    }

    @Test
    void updatesKeepToTheCertification() throws Exception {
        Signer signer = SignatureTest.signer();
        List<Change> changes = List.of(
                new Change(null, e -> e.page(0).drawText("x", 72, 72)),
                new Change(null, e -> e.page(0).rotate(90)),
                new Change(null, Editor::flattenFields),
                new Change(null, e -> e.page(0).addTextField("more", 72, 72, 50, 20, "")),
                new Change(Certification.ANNOTATIONS, e -> e.page(0).addNote(72, 72, "x")),
                new Change(Certification.FORM_FILLING, e -> e.setField("name", "x")),
                new Change(Certification.FORM_FILLING, e -> e.sign(signer)));
        for (Certification level : Certification.values()) {
            byte[] data = certified(level);
            assertEquals(level, new PdfReader(data).getSignatures().get(0).certification());
            for (Change change : changes) {
                Editor editor = new Editor(new PdfReader(data));
                change.make().accept(editor);
                if (change.needs() != null && level.compareTo(change.needs()) >= 0) {
                    assertTrue(new PdfReader(editor.toBytes(true)).getSignatures().get(0).valid());
                } else {
                    assertThrows(PdfPermissionException.class, () -> editor.toBytes(true));
                }
            }
        }
    }

    @Test
    void mustBeTheFirstSignature() throws Exception {
        Editor editor = new Editor(new PdfReader(SignatureTest.signedContract()));
        Signer signer = SignatureTest.signer();
        assertThrows(IllegalArgumentException.class,
                () -> editor.sign(signer, new SignatureOptions().certify(Certification.NO_CHANGES)));
    }

    @Test
    void aSwappedCertificateIsNoticed() throws Exception {
        HexFormat hex = HexFormat.of().withUpperCase();
        String text = new String(SignatureTest.signedContract(), StandardCharsets.ISO_8859_1).replace(
                hex.formatHex("Ann Example".getBytes(StandardCharsets.US_ASCII)),
                hex.formatHex("Bob Example".getBytes(StandardCharsets.US_ASCII)));
        SignatureInfo sig = new PdfReader(text.getBytes(StandardCharsets.ISO_8859_1)).getSignatures().get(0);
        assertTrue(sig.intact());
        assertFalse(sig.valid());
        assertEquals("the signature names another certificate as its signer's", sig.problem());
    }
}
