package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.SignatureTest.SIGNING;
import static io.github.robertncl.pdflib.SignatureTest.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class PssTest {

    // The document signed with testdata/signing/pss-signature.bin, as in the Python and .NET suites.
    private static final String PSS_SHA256 = "3cd2e9c6739c65b3bd34875cb44dd8ddaa842383c5282243a278faed442b90fe";

    private static byte[] signed(Signer signer) {
        Editor editor = new Editor(new PdfReader(SignatureTest.contract()));
        editor.sign(signer, new SignatureOptions().time(SignatureTest.TIME));
        return editor.toBytes();
    }

    private static SignatureInfo check(byte[] data) {
        return new PdfReader(data).getSignatures().get(0);
    }

    @Test
    void sameInEveryLanguage() throws Exception {
        List<byte[]> certs = new ArrayList<>();
        for (CertificateInfo c : SignatureTest.signer().certificates()) {
            certs.add(c.der());
        }
        byte[] value = Files.readAllBytes(SIGNING.resolve("pss-signature.bin"));
        byte[] data = signed(Signer.external(certs, bytes -> value, "SHA-256").withPss());
        assertEquals(PSS_SHA256, SignatureTest.sha256(data));
        assertTrue(check(data).valid(), check(data).problem());
    }

    @Test
    void signAndVerify() throws Exception {
        for (String digest : List.of("SHA-256", "SHA-384", "SHA-512")) {
            Signer signer = Signer.fromPem(text("signer-key.pem"), text("signer.pem"), digest).withPss();
            assertTrue(signer.pss());
            byte[] data = signed(signer);
            assertFalse(Arrays.equals(data, signed(signer))); // the salt is random
            assertTrue(check(data).valid(), check(data).problem());
        }
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(new ByteArrayInputStream(Files.readAllBytes(SIGNING.resolve("signer.p12"))), "test".toCharArray());
        String alias = store.aliases().nextElement();
        Signer stored = Signer.of((PrivateKey) store.getKey(alias, "test".toCharArray()),
                List.of(store.getCertificateChain(alias)), "SHA-256").withPss();
        assertTrue(check(signed(stored)).valid());
    }

    @Test
    void signedByOpenSsl() throws Exception {
        for (String name : List.of("openssl-pss-signed.pdf", "openssl-pss-only-signed.pdf")) {
            byte[] data = Files.readAllBytes(SIGNING.resolve(name));
            assertTrue(check(data).valid(), check(data).problem());
            data[SignatureTest.indexOf(data, "Signed by OpenSSL")] ^= 0x20;
            assertFalse(check(data).intact() || check(data).valid());
        }
    }

    @Test
    void aKeyForPssOnly() throws Exception {
        String key = text("pss-signer-key.pem");
        String cert = text("pss-signer.pem");
        Signer signer = Signer.fromPem(key, cert);
        assertTrue(signer.pss());
        SignatureInfo sig = check(signed(signer));
        assertTrue(sig.valid(), sig.problem());
        assertEquals("Dan Example", sig.signer());
        assertThrows(IllegalArgumentException.class, () -> Signer.fromPem(key, cert, "SHA-384"));
        assertThrows(IllegalArgumentException.class,
                () -> new PdfWriter().encryptFor(List.of(signer.certificate()), -1));
        Signer ec = Signer.fromPem(text("ec-signer-key.pem"), text("ec-signer.pem"));
        assertThrows(IllegalArgumentException.class, ec::withPss);
    }
}
