package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.SignatureTest.SIGNING;
import static io.github.robertncl.pdflib.SignatureTest.TIME;
import static io.github.robertncl.pdflib.SignatureTest.contract;
import static io.github.robertncl.pdflib.SignatureTest.sha256;
import static io.github.robertncl.pdflib.SignatureTest.text;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class LtvTest {

    /** The same bytes in the Python and .NET suites. */
    static final String LTV_SHA256 = "114541331384446c76066ac0f23295a7cf7bb41c6b0020d394b3b2e0723bc96b";

    static CertificateInfo certificate(String name) throws Exception {
        String pem = text(name).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        return CertificateInfo.fromDer(Base64.getDecoder().decode(pem));
    }

    static byte[] bytes(String name) throws Exception {
        return Files.readAllBytes(SIGNING.resolve(name));
    }

    static byte[] signed() throws Exception {
        Editor editor = new Editor(new PdfReader(contract()));
        editor.sign(Signer.fromPem(text("ltv-signer-key.pem"), text("ltv-signer.pem") + text("ltv-ca.pem")),
                new SignatureOptions().reason("I agree").time(TIME));
        return editor.toBytes(true);
    }

    static byte[] withDss() throws Exception {
        Editor editor = new Editor(new PdfReader(signed()));
        editor.addValidationData(List.of(certificate("ltv-signer.pem"), certificate("ltv-ca.pem").getEncoded()),
                List.of(bytes("ltv-ocsp.der")), List.of(bytes("ltv.crl")));
        return editor.toBytes(true);
    }

    static List<String> names(ValidationData data) {
        return data.certificates().stream().map(CertificateInfo::commonName).toList();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(LTV_SHA256, sha256(withDss()));
    }

    @Test
    void certificateUrlsAndOcspRequests() throws Exception {
        CertificateInfo signer = certificate("ltv-signer.pem");
        CertificateInfo ca = certificate("ltv-ca.pem");
        assertEquals(List.of("http://ocsp.pdflib.test/"), signer.ocspUrls());
        assertEquals(List.of("http://ca.pdflib.test/ltv-ca.cer"), signer.caIssuersUrls());
        assertEquals(List.of("http://crl.pdflib.test/ltv.crl"), signer.crlUrls());
        assertTrue(ca.ocspUrls().isEmpty() && ca.crlUrls().isEmpty() && ca.caIssuersUrls().isEmpty());
        assertTrue(signer.isIssuedBy(ca) && !ca.isIssuedBy(signer) && ca.isIssuedBy(ca));
        assertArrayEquals(bytes("ltv-ocsp-request.der"), signer.ocspRequest(ca)); // OpenSSL's
        assertFalse(Arrays.equals(signer.ocspRequest(ca), signer.ocspRequest(ca, "SHA-256")));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> signer.ocspRequest(signer))
                .getMessage().contains("did not issue"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> signer.ocspRequest(ca, "MD5"))
                .getMessage().contains("SHA-1"));
    }

    @Test
    void addAndRead() throws Exception {
        byte[] before = signed();
        byte[] data = withDss();
        assertArrayEquals(before, Arrays.copyOf(data, before.length));
        PdfReader reader = new PdfReader(data);
        ValidationData found = reader.getValidationData();
        assertEquals(List.of("Dan Example", "PDFlib Test LTV CA"), names(found));
        assertEquals(1, found.ocspResponses().size());
        assertArrayEquals(bytes("ltv-ocsp.der"), found.ocspResponses().get(0));
        assertArrayEquals(bytes("ltv.crl"), found.crls().get(0));
        SignatureInfo sig = reader.getSignatures().get(0);
        assertTrue(sig.valid() && !sig.coversDocument());
        PdfDictionary dss = (PdfDictionary) reader.resolve(reader.getCatalog().get("DSS"));
        assertEquals(new PdfName("DSS"), dss.get("Type"));
        ValidationData none = new PdfReader(before).getValidationData();
        assertTrue(none.certificates().isEmpty() && none.ocspResponses().isEmpty() && none.crls().isEmpty());
    }

    @Test
    void mergeKeepsWhatIsThere() throws Exception {
        byte[] first = withDss();
        Editor editor = new Editor(new PdfReader(first));
        byte[] crl = bytes("ltv.crl");
        editor.addValidationData(List.of(certificate("ltv-ca.pem").getEncoded(), certificate("tsa.pem")),
                List.of(bytes("ltv-ocsp.der")), List.of(crl, crl));
        byte[] second = editor.toBytes(true);
        PdfReader reader = new PdfReader(second);
        ValidationData found = reader.getValidationData();
        assertEquals(List.of("Dan Example", "PDFlib Test LTV CA", "PDFlib Test TSA"), names(found));
        assertEquals(1, found.ocspResponses().size());
        assertEquals(1, found.crls().size());
        PdfReader old = new PdfReader(first);
        PdfDictionary oldDss = (PdfDictionary) old.resolve(old.getCatalog().get("DSS"));
        PdfDictionary newDss = (PdfDictionary) reader.resolve(reader.getCatalog().get("DSS"));
        assertEquals(((PdfArray) oldDss.get("Certs")).items(),
                ((PdfArray) newDss.get("Certs")).items().subList(0, 2));
        assertEquals(oldDss.get("OCSPs"), newDss.get("OCSPs"));
        editor = new Editor(new PdfReader(second));
        editor.addValidationData(List.of(certificate("ltv-signer.pem")), List.of(), List.of());
        byte[] third = editor.toBytes(true);
        assertEquals(names(found), names(new PdfReader(third).getValidationData()));
        assertEquals(names(found), names(new PdfReader(new Editor(new PdfReader(third)).toBytes()).getValidationData()));
    }

    @Test
    void badItemsAreRefused() throws Exception {
        Editor editor = new Editor(new PdfReader(contract()));
        byte[] ocsp = bytes("ltv-ocsp.der");
        byte[] crl = bytes("ltv.crl");
        assertEquals("not an OCSP response", assertThrows(IllegalArgumentException.class,
                () -> editor.addValidationData(List.of(), List.of(crl), List.of())).getMessage());
        assertEquals("the OCSP response is not successful (status 1)", assertThrows(IllegalArgumentException.class,
                () -> editor.addValidationData(List.of(), List.of(HexFormat.of().parseHex("30030a0101")), List.of()))
                .getMessage());
        assertEquals("not a certificate revocation list", assertThrows(IllegalArgumentException.class,
                () -> editor.addValidationData(List.of(), List.of(), List.of(ocsp))).getMessage());
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> editor.addValidationData(List.of(ocsp), List.of(), List.of())).getMessage().contains("X.509"));
        assertTrue(new PdfReader(editor.toBytes()).getValidationData().certificates().isEmpty());
    }

    @Test
    void hostileDss() throws Exception {
        byte[] data = withDss();
        PdfReader hostile = new PdfReader(data);
        PdfDictionary dss = (PdfDictionary) hostile.resolve(hostile.getCatalog().get("DSS"));
        PdfObject one = ((PdfArray) dss.get("OCSPs")).items().get(0);
        dss.put("OCSPs", new PdfArray(new ArrayList<>(Collections.nCopies(Validation.MAX_ITEMS + 10, one))));
        dss.put("CRLs", new PdfArray(List.of(new PdfInteger(1), new PdfName("x"), PdfNull.INSTANCE)));
        ValidationData found = hostile.getValidationData();
        assertEquals(1, found.ocspResponses().size());
        assertTrue(found.crls().isEmpty());
        assertNotEquals(0, found.certificates().size());
    }
}
