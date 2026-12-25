package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.SignatureTest.SIGNING;
import static io.github.robertncl.pdflib.SignatureTest.TIME;
import static io.github.robertncl.pdflib.SignatureTest.contract;
import static io.github.robertncl.pdflib.SignatureTest.indexOf;
import static io.github.robertncl.pdflib.SignatureTest.sha256;
import static io.github.robertncl.pdflib.SignatureTest.signer;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class TimestampTest {

    /** The same bytes in the Python and .NET suites (see make_timestamps.py). */
    static final String STAMPED_SHA256 = "ebf07f977200e0d96094897617bf13ad3d6228ab18716341f291a7b4e34ee335";

    /** A time stamp authority that answers with the answer recorded by make_timestamps.py. */
    static Function<byte[], byte[]> recorded(String name) {
        return request -> {
            try {
                return Files.readAllBytes(SIGNING.resolve(name));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    static byte[][] stamped() throws Exception {
        Editor editor = new Editor(new PdfReader(contract()));
        editor.sign(signer(), new SignatureOptions().rect(72, 560, 220, 60).reason("I agree").time(TIME)
                .timestamp(new TimestampAuthority(recorded("tsa-signature.tsr"))));
        byte[] signed = editor.toBytes(true);
        editor = new Editor(new PdfReader(signed));
        editor.timestamp(new TimestampAuthority(recorded("tsa-document.tsr"), "SHA-384"));
        return new byte[][] {signed, editor.toBytes(true)};
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(STAMPED_SHA256, sha256(stamped()[1]));
    }

    @Test
    void readTimeStamps() throws Exception {
        byte[][] both = stamped();
        byte[] data = both[1];
        assertArrayEquals(both[0], Arrays.copyOf(data, both[0].length));
        List<SignatureInfo> sigs = new PdfReader(data).getSignatures();
        SignatureInfo signature = sigs.get(0);
        SignatureInfo document = sigs.get(1);
        assertTrue(signature.valid() && !signature.coversDocument());
        assertEquals(TIME, signature.signingTime());
        TimestampInfo stamp = signature.timestamp();
        assertTrue(stamp.valid() && stamp.intact());
        assertNull(stamp.problem());
        assertEquals("PDFlib Test TSA", stamp.authority());
        assertEquals("1.2.3.4.1", stamp.policy());
        assertEquals("SHA-256", stamp.digest());
        assertEquals(ZoneOffset.UTC, stamp.time().getOffset());
        assertTrue(stamp.time().isAfter(TIME));
        assertEquals("Timestamp1", document.name());
        assertEquals("ETSI.RFC3161", document.subFilter());
        assertTrue(document.valid() && document.intact() && document.coversDocument(), document.problem());
        assertEquals("PDFlib Test TSA", document.signer());
        assertEquals("SHA-384", document.timestamp().digest());
        assertEquals(document.timestamp().time(), document.signingTime());
        assertEquals("PDFlib Test TSA", document.signerCertificate().commonName());
    }

    @Test
    void changesAreFound() throws Exception {
        byte[] data = stamped()[1];
        byte[] changed = data.clone();
        changed[indexOf(data, "Contract")] ^= 0x20;
        List<SignatureInfo> sigs = new PdfReader(changed).getSignatures();
        assertFalse(sigs.get(0).valid() || sigs.get(1).valid() || sigs.get(1).intact());
        assertEquals("the time stamp is for other data", sigs.get(1).problem());
    }

    @Test
    void request() {
        Asn1.Node request = Asn1.parse(new TimestampAuthority(r -> null, "SHA-512", 8192, "1.2.3.4.5")
                .request("data".getBytes(StandardCharsets.US_ASCII)));
        List<Asn1.Node> parts = request.children();
        assertEquals(4, parts.size());
        assertEquals(1, parts.get(0).toBigInteger().intValue());
        assertEquals("2.16.840.1.101.3.4.2.3", parts.get(1).child(0).child(0).toOid());
        assertArrayEquals(Signer.hash("SHA-512", "data".getBytes(StandardCharsets.US_ASCII)), parts.get(1).child(1).content());
        assertEquals("1.2.3.4.5", parts.get(2).toOid());
        assertArrayEquals(new byte[] {1, 1, (byte) 0xFF}, parts.get(3).raw());
        TimestampAuthority plain = new TimestampAuthority(r -> null);
        assertArrayEquals(plain.request(new byte[] {1}), plain.request(new byte[] {1}));
        assertEquals(3, Asn1.parse(plain.request(new byte[] {1})).children().size());
    }

    static byte[] signWith(TimestampAuthority authority) throws Exception {
        Editor editor = new Editor(new PdfReader(contract()));
        editor.sign(signer(), new SignatureOptions().time(TIME).timestamp(authority));
        return editor.toBytes();
    }

    @Test
    void badAnswers() throws Exception {
        byte[] refused = Asn1.sequence(Asn1.sequence(Asn1.integer(2),
                Asn1.sequence(Asn1.tlv(0x0C, "bad request".getBytes(StandardCharsets.UTF_8)))));
        assertEquals("the time stamp authority refused the request (status 2: bad request)",
                assertThrows(IllegalArgumentException.class, () -> signWith(new TimestampAuthority(r -> refused)))
                        .getMessage());
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> signWith(new TimestampAuthority(r -> new byte[] {1, 2, 3}))).getMessage().contains("cannot be read"));
        assertEquals("the time stamp authority's answer cannot be used: the time stamp is for other data",
                assertThrows(IllegalArgumentException.class,
                        () -> signWith(new TimestampAuthority(recorded("tsa-document.tsr")))).getMessage());
        assertThrows(IllegalArgumentException.class, () -> new TimestampAuthority(r -> null, "SHA-256", 10, null));
        assertThrows(IllegalArgumentException.class, () -> new TimestampAuthority(r -> null, "MD5"));
        Editor editor = new Editor(new PdfReader(contract()));
        editor.timestamp(new TimestampAuthority(recorded("tsa-document.tsr")));
        assertThrows(IllegalStateException.class, () -> editor.sign(signer(), new SignatureOptions()));
        Editor small = new Editor(new PdfReader(contract()));
        small.timestamp(new TimestampAuthority(r -> null, "SHA-256", 300, null));
        assertThrows(IllegalArgumentException.class, small::toBytes);
    }
}
