package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class TrustTest {

    record Case(String name, Map<String, List<String>> parts, String expected) {
    }

    /** The items and cases of a file of shared cases. */
    record Shared(Map<String, byte[]> items, List<Case> cases) {
        static Shared read(String file) {
            Map<String, byte[]> items = new HashMap<>();
            List<Case> cases = new ArrayList<>();
            try {
                for (String line : Files.readAllLines(Path.of("..", "testdata", file), StandardCharsets.UTF_8)) {
                    if (line.startsWith("item ")) {
                        String[] parts = line.split(" ");
                        items.put(parts[1], Base64.getDecoder().decode(parts[2]));
                    } else if (line.startsWith("case ")) {
                        String[] parts = line.substring(5).split(" \\| ");
                        Map<String, List<String>> given = new HashMap<>();
                        for (String part : Arrays.asList(parts).subList(1, parts.length)) {
                            List<String> words = Arrays.asList(part.split(" "));
                            given.put(words.get(0), words.subList(1, words.size()));
                        }
                        cases.add(new Case(parts[0], given, ""));
                    } else if (line.startsWith("= ")) {
                        Case last = cases.remove(cases.size() - 1);
                        cases.add(new Case(last.name(), last.parts(), line.substring(2)));
                    }
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return new Shared(items, cases);
        }

        Stream<DynamicTest> tests() {
            return cases.stream().map(c -> DynamicTest.dynamicTest(c.name(),
                    () -> assertEquals(c.expected(), describe(check(c.parts(), items)))));
        }
    }

    private static final Shared SHARED = Shared.read("trust.txt");
    private static final Map<String, byte[]> ITEMS = SHARED.items();
    private static final List<Case> CASES = SHARED.cases();

    private static List<byte[]> given(Map<String, List<String>> parts, String part, Map<String, byte[]> items) {
        return parts.getOrDefault(part, List.of()).stream().map(items::get).toList();
    }

    private static byte[] signed(byte[] key, List<byte[]> certificates) {
        Document doc = new Document();
        doc.addPage();
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        editor.sign(Signer.fromDer(key, certificates, null), new SignatureOptions());
        return editor.toBytes(true);
    }

    private static TrustInfo check(Map<String, List<String>> parts, Map<String, byte[]> items) {
        PdfReader reader = new PdfReader(parts.containsKey("file") ? given(parts, "file", items).get(0)
                : signed(items.get(parts.getOrDefault("key", List.of("key")).get(0)), given(parts, "sign", items)));
        SignatureInfo signature = reader.getSignatures()
                .get(Integer.parseInt(parts.getOrDefault("signature", List.of("0")).get(0)));
        return reader.checkTrust(signature, TrustOptions.of(given(parts, "trust", items))
                .certificates(given(parts, "with", items)).ocspResponses(given(parts, "ocsp", items))
                .crls(given(parts, "crls", items)).allowSha1(parts.containsKey("sha1"))
                .time(LocalDate.parse(parts.get("time").get(0)).atStartOfDay().atOffset(ZoneOffset.UTC)));
    }

    private static String or(String text) {
        return text == null || text.isEmpty() ? "-" : text;
    }

    private static String names(List<CertificateInfo> certificates) {
        return or(certificates.stream().map(CertificateInfo::commonName).collect(Collectors.joining(", ")));
    }

    private static String describe(TrustInfo t) {
        return String.join(" | ", t.trusted() ? "trusted" : "not trusted", or(t.problem()),
                t.time().toLocalDate().toString(), t.proven() ? "proven" : "-", or(t.timestampProblem()),
                names(t.chain()), t.revocation().name().toLowerCase(Locale.ROOT), names(t.unchecked()));
    }

    @TestFactory
    Stream<DynamicTest> sharedCases() {
        return SHARED.tests();
    }

    private static final OffsetDateTime TIME = OffsetDateTime.parse("2025-06-02T00:00:00Z");

    private static TrustInfo ofSigner(TrustOptions options, String... certificates) {
        List<byte[]> chain = Arrays.stream(certificates).map(ITEMS::get).toList();
        PdfReader reader = new PdfReader(signed(ITEMS.get("key"), chain));
        return reader.checkTrust(reader.getSignatures().get(0), options);
    }

    @Test
    void waysToGiveCertificatesAndTimes() {
        assertEquals(74, CASES.size());
        CertificateInfo root = CertificateInfo.fromDer(ITEMS.get("root"));
        assertEquals(OffsetDateTime.parse("2020-01-01T00:00:00Z"), root.notBefore());
        assertEquals(OffsetDateTime.parse("2060-01-01T00:00:00Z"), root.notAfter());
        String pem = "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder().encodeToString(ITEMS.get("root"))
                + "\n-----END CERTIFICATE-----\n";
        assertTrue(ofSigner(TrustOptions.ofPem(pem).time(TIME), "signer", "ca").trusted());
        TrustInfo now = ofSigner(TrustOptions.ofPem(pem), "signer", "ca");
        assertFalse(now.trusted());
        assertEquals(ZoneOffset.UTC, now.time().getOffset());
        assertThrows(IllegalArgumentException.class, () -> TrustOptions.ofPem(""));
    }

    @Test
    void damagedListsAndAnswersProveNothing() {
        PdfReader reader = new PdfReader(signed(ITEMS.get("key"), List.of(ITEMS.get("signer"), ITEMS.get("ca"))));
        SignatureInfo signature = reader.getSignatures().get(0);
        for (String name : List.of("crl", "crl-revoked", "ocsp", "ocsp-delegate")) {
            byte[] data = ITEMS.get(name);
            for (int i = 35; i < data.length; i += 7) { // what is before is not signed
                byte[] damaged = data.clone();
                damaged[i] ^= 1;
                TrustOptions options = TrustOptions.of(List.of(ITEMS.get("ca"))).time(TIME);
                List<byte[]> given = List.of(damaged, Arrays.copyOf(data, i));
                TrustInfo trust = reader.checkTrust(signature,
                        name.startsWith("crl") ? options.crls(given) : options.ocspResponses(given));
                assertEquals(Revocation.UNKNOWN, trust.revocation(), name + " " + i);
                assertTrue(trust.trusted(), name + " " + i);
            }
        }
    }

    @Test
    void tooManyIssuers() {
        List<byte[]> imposters = new ArrayList<>();
        for (int i = 0; i < 1100; i++) {
            byte[] der = ITEMS.get("imposter").clone();
            der[der.length - 2] = (byte) (i >> 8);
            der[der.length - 1] = (byte) i;
            imposters.add(der);
        }
        TrustInfo trust = ofSigner(TrustOptions.of(List.of(ITEMS.get("root"))).certificates(imposters).time(TIME),
                "signer");
        assertEquals("the certificates take too long to check", trust.problem());
    }
}
