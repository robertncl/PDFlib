package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.SignatureTest.SIGNING;
import static io.github.robertncl.pdflib.SignatureTest.TIME;
import static io.github.robertncl.pdflib.SignatureTest.contract;
import static io.github.robertncl.pdflib.SignatureTest.indexOf;
import static io.github.robertncl.pdflib.SignatureTest.sha256;
import static io.github.robertncl.pdflib.SignatureTest.text;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class EcdsaTest {

    /** The same document signed the same way in the Python and .NET suites. */
    static final String EC_SIGNED_SHA256 = "4236b63a1aeb87d1fa8f079ea5c2d2a25179fbad532f936acddc6b9fa9e3c085";

    static String ecCerts() throws Exception {
        return text("ec-signer.pem") + text("ec-ca.pem");
    }

    static byte[] ecSigned(Signer signer) {
        Editor editor = new Editor(new PdfReader(contract()));
        editor.sign(signer, new SignatureOptions().rect(72, 560, 220, 60).reason("I agree").time(TIME));
        return editor.toBytes(true);
    }

    static byte[] ecSigned() throws Exception {
        return ecSigned(Signer.fromPem(text("ec-signer-key.pem"), ecCerts()));
    }

    /** The signed bytes and the CMS message (without its padding) of the last signature. */
    static byte[][] signedParts(byte[] data) {
        String s = new String(data, java.nio.charset.StandardCharsets.ISO_8859_1);
        int at = s.lastIndexOf("/ByteRange [0 ");
        String[] numbers = s.substring(at + 14, s.indexOf(']', at)).trim().split(" +");
        int a = Integer.parseInt(numbers[0]);
        int b = Integer.parseInt(numbers[1]);
        int c = Integer.parseInt(numbers[2]);
        byte[] signed = new byte[a + c];
        System.arraycopy(data, 0, signed, 0, a);
        System.arraycopy(data, b, signed, a, c);
        byte[] cms = HexFormat.of().parseHex(s.substring(a + 1, b - 1));
        return new byte[][] {signed, Asn1.parse(cms).raw(), cms};
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(EC_SIGNED_SHA256, sha256(ecSigned()));
    }

    @Test
    void rfc6979Vector() {
        // RFC 6979, A.2.5: P-256, SHA-256, the message "sample".
        Ec.Key key = new Ec.Key(Ec.curveByOid("1.2.840.10045.3.1.7"),
                new BigInteger("C9AFA9D845BA75166B5C215767B1D6934E50C3DB36E89B127B8A622B120F6721", 16));
        Asn1.Node node = Asn1.parse(key.sign("SHA-256", "sample".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        assertEquals(new BigInteger("EFD48B2AACB6A8FD1140DD9CD45E81D69D2C877B56AAF991C34D0EA84EAF3716", 16),
                node.child(0).toBigInteger());
        assertEquals(new BigInteger("F7CB1C942D657C41D436C7A1B6E29F65F3E900DBB9AFF4064DC4AB2F843ACDA8", 16),
                node.child(1).toBigInteger());
        assertEquals(new BigInteger("60FED4BA255A9D31C961EB74C6356D68C049B8923B61FA6CE669622E60F29FB6", 16),
                key.publicPoint().x());
    }

    @Test
    void signAndVerify() throws Exception {
        String[][] cases = {
            {"ec-signer-key.pem", "ec-signer.pem", "SHA-256", "Bao Example", "SHA256withECDSA"},
            {"ec-signer-key.pem", "ec-signer.pem", "SHA-512", "Bao Example", "SHA512withECDSA"},
            {"ec521-signer-key.pem", "ec521-signer.pem", "SHA-384", "Chi Example", "SHA384withECDSA"},
        };
        for (String[] c : cases) {
            byte[] data = ecSigned(Signer.fromPem(text(c[0]), text(c[1]) + text("ec-ca.pem"), c[2]));
            SignatureInfo sig = new PdfReader(data).getSignatures().get(0);
            assertTrue(sig.valid() && sig.intact() && sig.coversDocument(), sig.problem());
            assertNull(sig.problem());
            assertEquals(c[3], sig.signer());
            // The Contents are padded with zeros when the signature is shorter than it can be.
            byte[][] parts = signedParts(data);
            for (int i = parts[1].length; i < parts[2].length; i++) {
                assertEquals(0, parts[2][i]);
            }
            // Java's own ECDSA, an independent implementation, accepts the signature of the attributes.
            Asn1.Node info = Asn1.parse(parts[1]).child(1).child(0).children().get(4).child(0);
            byte[] attributes = info.child(3).raw().clone();
            attributes[0] = Asn1.SET;
            X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(Files.newInputStream(SIGNING.resolve(c[1])));
            java.security.Signature jca = java.security.Signature.getInstance(c[4]);
            jca.initVerify(cert.getPublicKey());
            jca.update(attributes);
            assertTrue(jca.verify(info.child(5).toOctets()));
            // A change in the signed bytes is found.
            byte[] changed = data.clone();
            changed[indexOf(data, "Contract")] ^= 0x20;
            SignatureInfo bad = new PdfReader(changed).getSignatures().get(0);
            assertFalse(bad.intact() || bad.valid());
        }
    }

    @Test
    void verifiesJavaSignatures() throws Exception {
        // Java's ECDSA has random nonces: its signatures verify, though they differ every time.
        PrivateKey key = pkcs8("ec-signer-key.pem");
        List<byte[]> ders = certificates();
        Signer signer = Signer.external(ders, data -> {
            try {
                java.security.Signature s = java.security.Signature.getInstance("SHA256withECDSA");
                s.initSign(key);
                s.update(data);
                return s.sign();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "SHA-256");
        SignatureInfo sig = new PdfReader(ecSigned(signer)).getSignatures().get(0);
        assertTrue(sig.valid(), sig.problem());
    }

    static PrivateKey pkcs8(String name) throws Exception {
        byte[] der = Asn1.pemBlocks(text(name)).get(0).der();
        return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    static List<byte[]> certificates() throws Exception {
        return List.of(Asn1.pemBlocks(text("ec-signer.pem")).get(0).der(), Asn1.pemBlocks(text("ec-ca.pem")).get(0).der());
    }

    @Test
    void keyFormsAndExternalSigners() throws Exception {
        byte[] expected = ecSigned();
        assertArrayEquals(expected, ecSigned(Signer.fromPem(text("ec-signer-key-sec1.pem"), ecCerts())));
        // A key Java holds, as a key store gives it: its scalar is read, so the nonces are RFC 6979's.
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        List<java.security.cert.Certificate> chain = List.of(
                factory.generateCertificate(Files.newInputStream(SIGNING.resolve("ec-signer.pem"))),
                factory.generateCertificate(Files.newInputStream(SIGNING.resolve("ec-ca.pem"))));
        assertArrayEquals(expected, ecSigned(Signer.of(pkcs8("ec-signer-key.pem"), chain, "SHA-256")));
        // A token may give r and s side by side rather than DER.
        Ec.Key key = Ec.Key.fromDer(Asn1.pemBlocks(text("ec-signer-key.pem")).get(0).der());
        Signer raw = Signer.external(certificates(), data -> {
            Asn1.Node node = Asn1.parse(key.sign("SHA-256", data));
            byte[] out = new byte[64];
            for (int i = 0; i < 2; i++) {
                byte[] v = node.child(i).toBigInteger().toByteArray();
                int n = Math.min(v.length, 32);
                System.arraycopy(v, v.length - n, out, 32 * i + 32 - n, n);
            }
            return out;
        }, "SHA-256");
        assertArrayEquals(expected, ecSigned(raw));

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> Signer.fromPem(text("ec521-signer-key.pem"), ecCerts())).getMessage().contains("does not belong"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> Signer.fromPem(text("signer-key.pem"), ecCerts())).getMessage().contains("does not belong"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> Signer.fromPem(text("ec-signer-key.pem"), text("signer.pem"))).getMessage()
                .contains("does not belong"));
        Editor bad = new Editor(new PdfReader(contract()));
        bad.sign(Signer.external(certificates(), data -> new byte[5], "SHA-256"));
        assertTrue(assertThrows(IllegalArgumentException.class, bad::toBytes).getMessage().contains("neither DER"));
    }

    @Test
    void fixtureSignedByOpenssl() throws Exception {
        byte[] data = Files.readAllBytes(SIGNING.resolve("openssl-ec-signed.pdf"));
        SignatureInfo sig = new PdfReader(data).getSignatures().get(0);
        assertTrue(sig.valid(), sig.problem());
        assertEquals("Bao Example", sig.signer());
        byte[] tampered = data.clone();
        tampered[indexOf(data, "Signed by OpenSSL")] ^= 0x20;
        sig = new PdfReader(tampered).getSignatures().get(0);
        assertFalse(sig.valid() || sig.intact());
    }

    @Test
    void pointsAndCurves() throws Exception {
        Ec.Curve c = Ec.curveByOid("1.2.840.10045.3.1.7");
        Ec.Key key = Ec.Key.fromDer(Asn1.pemBlocks(text("ec-signer-key.pem")).get(0).der());
        Ec.Point p = key.publicPoint();
        byte[] x = Arrays.copyOfRange(p.x().toByteArray(), p.x().toByteArray().length - 32, p.x().toByteArray().length);
        byte[] compressed = new byte[33];
        compressed[0] = (byte) (p.y().testBit(0) ? 3 : 2);
        System.arraycopy(x, 0, compressed, 1, 32);
        assertEquals(p, Ec.decodePoint(c, compressed));
        PublicKey jca = CertificateFactory.getInstance("X.509")
                .generateCertificate(Files.newInputStream(SIGNING.resolve("ec-signer.pem"))).getPublicKey();
        assertEquals(((java.security.interfaces.ECPublicKey) jca).getW().getAffineX(), p.x());
        byte[] off = new byte[65];
        off[0] = 4;
        System.arraycopy(x, 0, off, 1, 32);
        byte[] y = p.y().flipBit(0).toByteArray();
        System.arraycopy(y, Math.max(0, y.length - 32), off, 65 - Math.min(32, y.length), Math.min(32, y.length));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Ec.decodePoint(c, off)).getMessage()
                .contains("not on the curve"));
        assertFalse(Ec.verify(c, p, "SHA-256", new byte[1], Ec.encodeSignature(BigInteger.ZERO, BigInteger.ONE)));
        assertFalse(Ec.verify(c, p, "SHA-256", new byte[1], Ec.encodeSignature(c.n(), BigInteger.ONE)));
        assertFalse(Ec.verify(c, p, "SHA-256", new byte[1], new byte[] {0x30, 0}));
    }
}
